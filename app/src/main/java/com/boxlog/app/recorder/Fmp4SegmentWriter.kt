package com.boxlog.app.recorder

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fragmented MP4（fMP4）分片封装写入器。
 *
 * - 构造时立即写出 `ftyp + moov`（含 mvex/trex），文件头先落盘；
 * - 之后每个视频 IDR 关键帧封一个独立的 `moof + mdat` 分片；
 * - 进程被杀时，已写完的分片仍可被播放器解析；
 * - 正常结束时回填 mvhd/tkhd/mdhd 时长，避免系统相册显示 0 秒、判定损坏。
 *
 * 写盘策略：**编码线程只做顺序 write（进页缓存），绝不做 fd.sync**。
 * 每 2 秒左右由专用单线程把页缓存异步刷盘，`finish()` 收尾时再同步一次。
 * 之前每个分片都在持锁的编码线程里 `fd.sync()`，首个分片刷盘会把
 * `BoxLogVideoDrain` / `BoxLogAudio` 卡住几十毫秒，直接表现为「第 1 秒掉帧卡顿」。
 *
 * 纯 Kotlin 实现（不依赖 MediaMuxer / MediaCodec），可直接在 JVM 单元测试中验证结构。
 */
class Fmp4SegmentWriter(
    private val file: File,
    private val videoConfig: AvcCodecConfig,
    private val audioConfig: AacCodecConfig? = null
) : SegmentWriter {

    private class Pending(
        val ptsTs: Long,
        var durationTs: Long,
        val data: ByteArray,
        val isKeyFrame: Boolean
    )

    private val raf: RandomAccessFile
    private var position: Long = 0L
    private var finished = false
    private var sequenceNumber = 0

    /** 统一时间基准（微秒）：首帧视频 pts，保证每个文件音视频都从 0 开始 */
    private var timeBaseUs: Long = -1L

    private val videoFragment = ArrayList<Pending>()
    private val audioFragment = ArrayList<Pending>()

    /** 最近一帧视频：下一帧到达时用两者间隔回填它的真实时长 */
    private var lastVideoPending: Pending? = null

    private var lastVideoEndTs = 0L
    private var lastAudioEndTs = 0L

    /** 异步刷盘：只在写入器自己的线程里做 fd.sync，不阻塞编码线程 */
    private val syncExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "BoxLogMp4Sync").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val syncPending = AtomicBoolean(false)
    private var lastSyncAtMs = 0L

    /** 每个样本在文件中的位置，供结束时重封装标准 MP4 */
    private val videoSampleRefs = ArrayList<SampleRef>()
    private val audioSampleRefs = ArrayList<SampleRef>()

    // moov 内时长字段的文件绝对偏移，finish 时回填
    private var mvhdDurationPos = -1L
    private var videoTkhdDurationPos = -1L
    private var videoMdhdDurationPos = -1L
    private var audioTkhdDurationPos = -1L
    private var audioMdhdDurationPos = -1L

    var writtenSampleCount: Int = 0
        private set

    var writtenVideoSampleCount: Int = 0
        private set

    val durationMs: Long get() = lastVideoEndTs * 1000L / VIDEO_TIMESCALE

    var fragmentCount: Int = 0
        private set

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        writeInitSegment()
    }

    // ------------------------------------------------------------ 样本入口

    @Synchronized
    override fun onSample(sample: EncodedSample) {
        if (finished) return

        if (sample.track == TrackType.VIDEO) {
            if (timeBaseUs < 0L) timeBaseUs = sample.ptsUs
            val ptsTs = relTs(sample.ptsUs, VIDEO_TIMESCALE)
            // 上一帧的真实时长 = 本帧 pts - 上一帧 pts。
            // 起拍阶段编码器出帧不均匀（首关键帧前 AE 未收敛），写死 30fps 会让 stts/trun
            // 与真实采集时刻错开，播放器在第 1 秒追帧 → 卡顿。异常大的间隔按上限收敛。
            lastVideoPending?.let { previous ->
                previous.durationTs = FrameTiming.resolve(
                    deltaTs = ptsTs - previous.ptsTs,
                    previousTs = previous.durationTs,
                    defaultTs = DEFAULT_VIDEO_FRAME_TS,
                    maxTs = FrameTiming.MAX_VIDEO_FRAME_TS
                )
                lastVideoEndTs = previous.ptsTs + previous.durationTs
            }
            // 分片必须从 IDR 开始；只有当前分片已有视频帧时才切分片，
            // 避免出现「只有音频」的畸形分片导致播放器黑屏
            if (sample.isKeyFrame && videoFragment.isNotEmpty()) {
                flushFragment()
            }
            val durationTs = sample.durationUs.takeIf { it > 0L }?.let {
                (it * VIDEO_TIMESCALE / 1_000_000L).coerceAtLeast(1L)
            } ?: DEFAULT_VIDEO_FRAME_TS
            val pending = Pending(ptsTs, durationTs, toAvcCLengthPrefixed(sample.data), sample.isKeyFrame)
            videoFragment.add(pending)
            lastVideoPending = pending
            lastVideoEndTs = ptsTs + durationTs
        } else {
            if (timeBaseUs < 0L) return // 时间基准未建立前的音频直接丢弃
            val ptsTs = relTs(sample.ptsUs, AUDIO_TIMESCALE)
            val durationTs = if (sample.durationUs > 0L) {
                (sample.durationUs * AUDIO_TIMESCALE / 1_000_000L).coerceAtLeast(1L)
            } else {
                AAC_FRAME_TS
            }
            audioFragment.add(Pending(ptsTs, durationTs, sample.data, true))
            lastAudioEndTs = ptsTs + durationTs
        }
    }

    @Synchronized
    override fun finish() {
        if (finished) return
        flushFragment()
        finished = true
        // 收尾：等异步刷盘任务结束（最多 300ms），再同步一次并关闭文件
        syncExecutor.shutdown()
        runCatching { syncExecutor.awaitTermination(300L, TimeUnit.MILLISECONDS) }
        patchDurations()
        runCatching { raf.fd.sync() }
        runCatching { raf.close() }
        // 正常结束时重封装为标准 MP4：fMP4 抗强杀，标准 MP4 保证相册/播放器兼容
        remuxToStandardMp4()
    }

    private fun remuxToStandardMp4() {
        if (videoSampleRefs.isEmpty()) return
        val tmp = File(file.parentFile, "${file.name}.remux")
        try {
            StandardMp4Remuxer(
                source = file,
                videoConfig = videoConfig,
                audioConfig = audioConfig?.takeIf { audioSampleRefs.isNotEmpty() },
                videoSamples = videoSampleRefs.toList(),
                audioSamples = audioSampleRefs.toList()
            ).writeTo(tmp)
            if (tmp.length() <= 1024L) {
                tmp.delete()
                return
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            // 重封装失败时保留 fMP4 原文件，保证数据不丢
        }
    }

    private fun relTs(ptsUs: Long, timescale: Int): Long {
        val base = if (timeBaseUs < 0L) 0L else timeBaseUs
        val relative = (ptsUs - base).coerceAtLeast(0L)
        return relative * timescale / 1_000_000L
    }

    // ------------------------------------------------------------ 分片写入

    private fun flushFragment() {
        if (videoFragment.isEmpty() && audioFragment.isEmpty()) return
        val video = videoFragment.toList()
        val audio = audioFragment.toList()
        videoFragment.clear()
        audioFragment.clear()

        sequenceNumber++
        val videoBytes = video.sumOf { it.data.size }
        val audioBytes = audio.sumOf { it.data.size }

        val moofSize = buildMoof(sequenceNumber, video, audio, 0, 0).size
        val videoDataOffset = moofSize + 8
        val audioDataOffset = videoDataOffset + videoBytes
        val moof = buildMoof(sequenceNumber, video, audio, videoDataOffset, audioDataOffset)

        write(moof)
        val mdatHeader = ByteArrayOutputStream(8).apply {
            u32((8 + videoBytes + audioBytes).toLong())
            fourCC("mdat")
        }
        write(mdatHeader.toByteArray())
        var cursor = position
        video.forEach { sample ->
            write(sample.data)
            videoSampleRefs.add(
                SampleRef(cursor, sample.data.size, sample.ptsTs, sample.durationTs, sample.isKeyFrame)
            )
            cursor += sample.data.size
        }
        audio.forEach { sample ->
            write(sample.data)
            audioSampleRefs.add(
                SampleRef(cursor, sample.data.size, sample.ptsTs, sample.durationTs, sample.isKeyFrame)
            )
            cursor += sample.data.size
        }
        // 关键：这里**不做同步 fd.sync**。分片数据已进页缓存（进程被杀不丢），
        // 刷盘交给专用线程按 2 秒节流异步完成，避免首个分片把编码线程卡住。
        requestAsyncSync()

        writtenSampleCount += video.size + audio.size
        writtenVideoSampleCount += video.size
        fragmentCount++
    }

    /**
     * 请求异步刷盘，2 秒节流 + 同一时刻最多一个任务。
     *
     * 只影响「断电级」持久性；进程被杀时页缓存仍在，fMP4 照样可播，
     * 因此完全没必要让编码线程等待 fsync。
     */
    private fun requestAsyncSync() {
        val now = System.nanoTime() / 1_000_000L
        if (now - lastSyncAtMs < SYNC_INTERVAL_MS) return
        lastSyncAtMs = now
        if (finished) return
        if (!syncPending.compareAndSet(false, true)) return
        runCatching {
            syncExecutor.execute {
                syncPending.set(false)
                runCatching { if (!finished) raf.fd.sync() }
            }
        }
    }

    private fun buildMoof(
        sequence: Int,
        video: List<Pending>,
        audio: List<Pending>,
        videoDataOffset: Int,
        audioDataOffset: Int
    ): ByteArray {
        val mfhd = fullBox(
            "mfhd", 0, 0,
            ByteArrayOutputStream().apply { u32(sequence.toLong()) }.toByteArray()
        )
        val trafs = ArrayList<ByteArray>(2)
        if (video.isNotEmpty()) {
            trafs.add(buildTraf(VIDEO_TRACK_ID, video, videoDataOffset, isVideo = true))
        }
        if (audio.isNotEmpty()) {
            trafs.add(buildTraf(AUDIO_TRACK_ID, audio, audioDataOffset, isVideo = false))
        }
        return box("moof", mfhd, *trafs.toTypedArray())
    }

    private fun buildTraf(
        trackId: Int,
        samples: List<Pending>,
        dataOffset: Int,
        isVideo: Boolean
    ): ByteArray {
        val tfhd = fullBox(
            "tfhd", 0, 0x020000,
            ByteArrayOutputStream().apply { u32(trackId.toLong()) }.toByteArray()
        )
        val tfdt = fullBox(
            "tfdt", 1, 0,
            ByteArrayOutputStream().apply { u64(samples.first().ptsTs) }.toByteArray()
        )
        val trunBody = ByteArrayOutputStream()
        trunBody.u32(samples.size.toLong())
        trunBody.u32(dataOffset.toLong())
        for (sample in samples) {
            trunBody.u32(sample.durationTs)
            trunBody.u32(sample.data.size.toLong())
            trunBody.u32(sampleFlags(isVideo, sample.isKeyFrame))
            trunBody.u32(0L) // composition time offset
        }
        val trun = fullBox("trun", 1, 0x000F01, trunBody.toByteArray())
        return box("traf", tfhd, tfdt, trun)
    }

    private fun sampleFlags(isVideo: Boolean, isKeyFrame: Boolean): Long = when {
        !isVideo -> 0x0200_0000L
        isKeyFrame -> 0x0200_0000L
        else -> 0x0101_0000L
    }

    // ------------------------------------------------------------ 初始化段

    private fun writeInitSegment() {
        val ftyp = buildFtyp()
        write(ftyp)

        val moovStart = position
        val hasAudio = audioConfig != null

        val mvhd = buildMvhd(nextTrackId = if (hasAudio) 3 else 2)
        val videoTkhd = buildTkhd(VIDEO_TRACK_ID, videoConfig.width, videoConfig.height, false)
        val videoMdhd = buildMdhd(VIDEO_TIMESCALE)
        val videoTrak = box(
            "trak",
            videoTkhd,
            box("mdia", videoMdhd, buildHdlr("vide", "VideoHandler"), buildVideoMinf())
        )

        val children = mutableListOf(mvhd, videoTrak)
        var audioTrak: ByteArray? = null
        var audioTkhd: ByteArray? = null
        if (audioConfig != null) {
            audioTkhd = buildTkhd(AUDIO_TRACK_ID, 0, 0, true)
            audioTrak = box(
                "trak",
                audioTkhd,
                box(
                    "mdia",
                    buildMdhd(audioConfig.sampleRate),
                    buildHdlr("soun", "SoundHandler"),
                    buildAudioMinf(audioConfig)
                )
            )
            children.add(audioTrak)
            val mvexChildren = mutableListOf(
                buildTrex(VIDEO_TRACK_ID), buildTrex(AUDIO_TRACK_ID)
            )
            children.add(box("mvex", *mvexChildren.toTypedArray()))
        } else {
            children.add(box("mvex", buildTrex(VIDEO_TRACK_ID)))
        }

        val moov = box("moov", *children.toTypedArray())
        write(moov)
        raf.fd.sync()

        // 计算时长字段偏移：box header(8) + version/flags(4) + 字段前字节数
        mvhdDurationPos = moovStart + 8 + 24
        var cursor = moovStart + 8 + mvhd.size
        videoTkhdDurationPos = cursor + 8 + 28
        videoMdhdDurationPos = cursor + 8 + videoTkhd.size + 8 + 24
        if (audioTrak != null && audioTkhd != null) {
            cursor += videoTrak.size
            audioTkhdDurationPos = cursor + 8 + 28
            audioMdhdDurationPos = cursor + 8 + audioTkhd.size + 8 + 24
        }
    }

    private fun buildFtyp(): ByteArray {
        val body = ByteArrayOutputStream()
        body.fourCC("isom")
        body.u32(512)
        body.fourCC("isom")
        body.fourCC("iso5")
        body.fourCC("iso6")
        body.fourCC("mp41")
        return box("ftyp", body.toByteArray())
    }

    private fun buildMvhd(nextTrackId: Int): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0); b.u32(0)
        b.u32(1000)
        b.u32(0)
        b.u32(0x00010000L) // rate 1.0
        b.u16(0x0100)      // volume 1.0
        b.u16(0)
        b.u64(0)
        writeUnityMatrix(b)
        repeat(6) { b.u32(0) }
        b.u32(nextTrackId.toLong())
        return fullBox("mvhd", 0, 0, b.toByteArray())
    }

    private fun buildTkhd(trackId: Int, width: Int, height: Int, isAudio: Boolean): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0); b.u32(0)
        b.u32(trackId.toLong())
        b.u32(0)
        b.u32(0) // duration，finish 时回填
        b.u64(0)
        b.u16(0)
        b.u16(0)
        b.u16(if (isAudio) 0x0100 else 0)
        b.u16(0)
        writeUnityMatrix(b)
        b.u32(if (isAudio) 0L else (width.toLong() shl 16))
        b.u32(if (isAudio) 0L else (height.toLong() shl 16))
        return fullBox("tkhd", 0, 0x000003, b.toByteArray())
    }

    private fun buildMdhd(timescale: Int): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0); b.u32(0)
        b.u32(timescale.toLong())
        b.u32(0) // duration，finish 时回填
        b.u16(0x55C4)
        b.u16(0)
        return fullBox("mdhd", 0, 0, b.toByteArray())
    }

    private fun buildHdlr(handlerType: String, name: String): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0)
        b.fourCC(handlerType)
        b.zeros(12)
        b.write(name.toByteArray(Charsets.UTF_8))
        b.u8(0)
        return fullBox("hdlr", 0, 0, b.toByteArray())
    }

    private fun buildDinf(): ByteArray {
        val url = fullBox("url ", 0, 1)
        val dref = fullBox(
            "dref", 0, 0,
            ByteArrayOutputStream().apply { u32(1) }.toByteArray(), url
        )
        return box("dinf", dref)
    }

    private fun emptyTable(type: String): ByteArray =
        fullBox(type, 0, 0, ByteArrayOutputStream().apply { u32(0) }.toByteArray())

    private fun buildVideoMinf(): ByteArray {
        val vmhd = fullBox(
            "vmhd", 0, 1,
            ByteArrayOutputStream().apply { u16(0); zeros(6) }.toByteArray()
        )
        val stsd = fullBox(
            "stsd", 0, 0,
            ByteArrayOutputStream().apply { u32(1) }.toByteArray(),
            buildAvc1SampleEntry()
        )
        val stbl = box(
            "stbl", stsd,
            emptyTable("stts"), emptyTable("stsc"), emptyTable("stsz"), emptyTable("stco")
        )
        return box("minf", vmhd, buildDinf(), stbl)
    }

    private fun buildAudioMinf(config: AacCodecConfig): ByteArray {
        val smhd = fullBox(
            "smhd", 0, 0,
            ByteArrayOutputStream().apply { u16(0); u16(0) }.toByteArray()
        )
        val stsd = fullBox(
            "stsd", 0, 0,
            ByteArrayOutputStream().apply { u32(1) }.toByteArray(),
            buildMp4aSampleEntry(config)
        )
        val stbl = box(
            "stbl", stsd,
            emptyTable("stts"), emptyTable("stsc"), emptyTable("stsz"), emptyTable("stco")
        )
        return box("minf", smhd, buildDinf(), stbl)
    }

    /**
     * VisualSampleEntry（avc1）。
     *
     * 字段顺序严格按 ISO/IEC 14496-12：reserved[6] + data_reference_index(2)
     * + pre_defined(2) + reserved(2) + pre_defined[3](12) + width(2) + height(2) …
     * 少写任何一个 reserved 都会让解析器读错宽高，导致视频无法播放。
     */
    private fun buildAvc1SampleEntry(): ByteArray {
        val b = ByteArrayOutputStream()
        b.zeros(6)          // reserved
        b.u16(1)            // data_reference_index
        b.u16(0)            // pre_defined
        b.u16(0)            // reserved
        b.u32(0)            // pre_defined[0]
        b.u32(0)            // pre_defined[1]
        b.u32(0)            // pre_defined[2]
        b.u16(videoConfig.width)
        b.u16(videoConfig.height)
        b.u32(0x00480000L)  // horizresolution 72dpi
        b.u32(0x00480000L)  // vertresolution 72dpi
        b.u32(0)            // reserved
        b.u16(1)            // frame_count
        b.zeros(32)         // compressorname
        b.u16(0x0018)       // depth
        b.u16(0xFFFF)       // pre_defined = -1
        val pasp = box(
            "pasp",
            ByteArrayOutputStream().apply { u32(1); u32(1) }.toByteArray()
        )
        return box("avc1", b.toByteArray(), buildAvcC(), pasp)
    }

    private fun buildAvcC(): ByteArray {
        val sps = videoConfig.sps
        val pps = videoConfig.pps
        val b = ByteArrayOutputStream()
        b.u8(1)
        b.u8(if (sps.size > 3) sps[1].toInt() and 0xFF else 0x42)
        b.u8(if (sps.size > 3) sps[2].toInt() and 0xFF else 0x00)
        b.u8(if (sps.size > 3) sps[3].toInt() and 0xFF else 0x1F)
        b.u8(0xFF) // lengthSizeMinusOne = 3
        b.u8(0xE1) // numOfSequenceParameterSets = 1
        b.u16(sps.size)
        b.write(sps)
        b.u8(1)    // numOfPictureParameterSets
        b.u16(pps.size)
        b.write(pps)
        return box("avcC", b.toByteArray())
    }

    private fun buildMp4aSampleEntry(config: AacCodecConfig): ByteArray {
        val b = ByteArrayOutputStream()
        b.zeros(6)
        b.u16(1)
        b.u64(0)
        b.u16(config.channelCount)
        b.u16(16)
        b.u16(0)
        b.u16(0)
        b.u32(config.sampleRate.toLong() shl 16)
        b.write(buildEsds(config))
        return box("mp4a", b.toByteArray())
    }

    private fun buildEsds(config: AacCodecConfig): ByteArray {
        val decoderSpecific = descriptor(0x05, config.audioSpecificConfig)
        val decoderConfigBody = ByteArrayOutputStream().apply {
            u8(0x40)
            u8(0x15)
            u24(0)
            u32(128_000)
            u32(128_000)
            write(decoderSpecific)
        }
        val decoderConfig = descriptor(0x04, decoderConfigBody.toByteArray())
        val slConfig = descriptor(0x06, byteArrayOf(0x02))
        val esBody = ByteArrayOutputStream().apply {
            u16(1)
            u8(0)
            write(decoderConfig)
            write(slConfig)
        }
        return fullBox("esds", 0, 0, descriptor(0x03, esBody.toByteArray()))
    }

    private fun descriptor(tag: Int, payload: ByteArray): ByteArray {
        val size = payload.size
        val b = ByteArrayOutputStream(5 + size)
        b.u8(tag)
        b.u8(0x80 or ((size ushr 21) and 0x7F))
        b.u8(0x80 or ((size ushr 14) and 0x7F))
        b.u8(0x80 or ((size ushr 7) and 0x7F))
        b.u8(size and 0x7F)
        b.write(payload)
        return b.toByteArray()
    }

    private fun buildTrex(trackId: Int): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(trackId.toLong())
        b.u32(1)
        b.u32(0)
        b.u32(0)
        b.u32(0)
        return fullBox("trex", 0, 0, b.toByteArray())
    }

    private fun writeUnityMatrix(b: ByteArrayOutputStream) {
        b.u32(0x00010000L); b.u32(0); b.u32(0)
        b.u32(0); b.u32(0x00010000L); b.u32(0)
        b.u32(0); b.u32(0); b.u32(0x40000000L)
    }

    // ------------------------------------------------------------ 时长回填

    private fun patchDurations() {
        val videoMs = lastVideoEndTs * 1000L / VIDEO_TIMESCALE
        val audioMs = lastAudioEndTs * 1000L / AUDIO_TIMESCALE
        val movieMs = maxOf(videoMs, audioMs)

        patchU32(mvhdDurationPos, movieMs)
        patchU32(videoTkhdDurationPos, movieMs)
        patchU32(videoMdhdDurationPos, lastVideoEndTs)
        if (audioConfig != null) {
            patchU32(audioTkhdDurationPos, movieMs)
            patchU32(audioMdhdDurationPos, lastAudioEndTs)
        }
    }

    private fun patchU32(offset: Long, value: Long) {
        if (offset < 0) return
        val saved = position
        position = offset
        write(
            byteArrayOf(
                ((value ushr 24) and 0xFF).toByte(),
                ((value ushr 16) and 0xFF).toByte(),
                ((value ushr 8) and 0xFF).toByte(),
                (value and 0xFF).toByte()
            )
        )
        position = saved
        raf.seek(position)
    }

    // ------------------------------------------------------------ 底层写

    private fun write(bytes: ByteArray) {
        raf.seek(position)
        raf.write(bytes)
        position += bytes.size
    }

    // ------------------------------------------------------------ NALU 处理

    /**
     * Annex-B（00 00 00 01 前缀）转 AVCC（4 字节长度前缀）；已是 AVCC 则原样返回。
     */
    internal fun toAvcCLengthPrefixed(data: ByteArray): ByteArray {
        val isAnnexB = data.size >= 4 &&
            data[0] == 0.toByte() && data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte()))
        if (!isAnnexB) return data

        val nals = splitAnnexB(data)
        if (nals.isEmpty()) return data
        val out = ByteArrayOutputStream(data.size + nals.size * 4)
        for (nal in nals) {
            out.u32(nal.size.toLong())
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                starts.add(i)
                i += 3
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return emptyList()
        val nals = ArrayList<ByteArray>(starts.size)
        for (index in starts.indices) {
            val payloadStart = starts[index] + 3
            val nextStart = if (index + 1 < starts.size) starts[index + 1] else data.size
            var end = nextStart
            while (end > payloadStart && data[end - 1] == 0.toByte()) end--
            if (end > payloadStart) nals.add(data.copyOfRange(payloadStart, end))
        }
        return nals
    }

    companion object {
        const val VIDEO_TRACK_ID = 1
        const val AUDIO_TRACK_ID = 2
        const val VIDEO_TIMESCALE = 90_000
        const val AUDIO_TIMESCALE = 44_100
        const val DEFAULT_VIDEO_FRAME_TS = FrameTiming.DEFAULT_VIDEO_FRAME_TS
        const val AAC_FRAME_TS = 1_024L

        /** 异步刷盘最小间隔（毫秒）：越短越费闪存，越长断电风险窗口越大 */
        private const val SYNC_INTERVAL_MS = 2_000L
    }
}
