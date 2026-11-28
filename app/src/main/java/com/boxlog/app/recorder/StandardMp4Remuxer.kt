package com.boxlog.app.recorder

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * 把录制过程中写出的 fMP4 分片重封装成**标准 MP4**（moov 前置 + 完整样本表）。
 *
 * 目的：fMP4（moof/trun）虽然能抗强杀，但系统相册、部分 ROM 播放器、微信预览
 * 对它的时长与索引支持很差，表现为「没有时长 / 无法播放」。重封装后输出的是
 * 教科书式的 MP4：ftyp + moov(stbl 全表) + mdat，兼容性最好。
 *
 * 两点与播放体验直接相关：
 * 1. `stts` 用**相邻帧真实间隔**推导每帧时长，而不是写死 30fps，
 *    否则起拍阶段帧间隔不均时整条时间线会被抹平，播放器在第 1 秒追帧卡顿；
 * 2. 音视频按约 1 秒交错写入 mdat，并用 `stsc/stco` 描述多个 chunk，
 *    播放器起播时不需要跨越整个文件去找音轨，避免首秒缓冲。
 *
 * 只搬运样本数据，不重新编码，画质无损。
 */
internal class StandardMp4Remuxer(
    private val source: File,
    private val videoConfig: AvcCodecConfig,
    private val audioConfig: AacCodecConfig?,
    private val videoSamples: List<SampleRef>,
    private val audioSamples: List<SampleRef>,
    private val chunkTargetUs: Long = SampleInterleaver.DEFAULT_CHUNK_US
) {

    private val hasAudio: Boolean = audioConfig != null && audioSamples.isNotEmpty()

    /** 视频每帧真实时长（timescale = 90kHz） */
    private val videoDurations: LongArray = FrameTiming.durations(
        ptsTs = videoSamples.map { it.ptsTs },
        defaultTs = FrameTiming.DEFAULT_VIDEO_FRAME_TS,
        maxTs = FrameTiming.MAX_VIDEO_FRAME_TS
    )

    /** 音频每帧真实时长（timescale = 采样率） */
    private val audioDurations: LongArray = FrameTiming.durations(
        ptsTs = audioSamples.map { it.ptsTs },
        defaultTs = FrameTiming.DEFAULT_AUDIO_FRAME_TS,
        maxTs = maxOf(FrameTiming.DEFAULT_AUDIO_FRAME_TS, (audioConfig?.sampleRate ?: 44_100).toLong())
    )

    private val chunks: List<Mp4Chunk> = SampleInterleaver.plan(
        video = videoSamples,
        audio = audioSamples,
        chunkTargetUs = chunkTargetUs
    )

    fun writeTo(target: File) {
        val ftyp = buildFtypBox()
        val videoBytes = videoSamples.sumOf { it.size }
        val audioBytes = audioSamples.sumOf { it.size }
        val chunkSizes = SampleInterleaver.chunkSizes(chunks, videoSamples, audioSamples)

        // moov 大小只与样本/chunk 数量有关，先用占位偏移量出尺寸，再用真实偏移重建
        val probe = buildMoov(LongArray(chunks.size))
        val dataStart = ftyp.size.toLong() + probe.size.toLong() + 8L
        val offsets = LongArray(chunks.size)
        var cursor = dataStart
        for (i in chunks.indices) {
            offsets[i] = cursor
            cursor += chunkSizes[i]
        }
        val moov = buildMoov(offsets)
        check(moov.size == probe.size) { "moov 尺寸不稳定" }
        check(cursor == dataStart + videoBytes + audioBytes) { "chunk 大小总和与样本总大小不一致" }

        RandomAccessFile(source, "r").use { src ->
            RandomAccessFile(target, "rw").use { out ->
                out.setLength(0)
                out.write(ftyp)
                out.write(moov)
                val mdatHeader = ByteArrayOutputStream().apply {
                    u32(8L + videoBytes + audioBytes)
                    fourCC("mdat")
                }.toByteArray()
                out.write(mdatHeader)
                // 按 chunk 顺序交错搬运：视频/音频每约 1 秒切换一次
                for (chunk in chunks) {
                    val samples = if (chunk.isVideo) videoSamples else audioSamples
                    for (i in chunk.firstSampleIndex until chunk.firstSampleIndex + chunk.sampleCount) {
                        copySample(src, out, samples[i])
                    }
                }
                out.fd.sync()
            }
        }
    }

    private fun copySample(src: RandomAccessFile, out: RandomAccessFile, sample: SampleRef) {
        val buffer = ByteArray(64 * 1024)
        src.seek(sample.offset)
        var remaining = sample.size
        while (remaining > 0) {
            val read = src.read(buffer, 0, minOf(buffer.size, remaining))
            if (read <= 0) break
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    // ------------------------------------------------------------ moov

    private fun buildMoov(chunkOffsets: LongArray): ByteArray {
        val movieMs = maxOf(
            durationMs(videoSamples, videoDurations, Fmp4SegmentWriter.VIDEO_TIMESCALE),
            durationMs(audioSamples, audioDurations, Fmp4SegmentWriter.AUDIO_TIMESCALE)
        )
        val children = mutableListOf(
            buildMvhd(movieMs, if (hasAudio) 3 else 2),
            buildVideoTrak(movieMs, chunkOffsets)
        )
        if (hasAudio) {
            children.add(buildAudioTrak(movieMs, chunkOffsets))
        }
        return box("moov", *children.toTypedArray())
    }

    private fun durationMs(samples: List<SampleRef>, durations: LongArray, timescale: Int): Long {
        if (samples.isEmpty()) return 0L
        return lastEndTs(samples, durations) * 1000L / timescale
    }

    private fun lastEndTs(samples: List<SampleRef>, durations: LongArray): Long =
        if (samples.isEmpty()) 0L else samples.last().ptsTs + durations.last()

    /** 轨道媒体时长 = 所有样本时长之和（mdhd 语义，与首帧 pts 偏移无关） */
    private fun mediaDurationTs(samples: List<SampleRef>, durations: LongArray): Long =
        if (samples.isEmpty()) 0L else durations.sum()

    private fun buildMvhd(durationMs: Long, nextTrackId: Int): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0); b.u32(0)
        b.u32(1000)
        b.u32(durationMs)
        b.u32(0x00010000L)
        b.u16(0x0100)
        b.u16(0)
        b.u64(0)
        writeUnityMatrixTo(b)
        repeat(6) { b.u32(0) }
        b.u32(nextTrackId.toLong())
        return fullBox("mvhd", 0, 0, b.toByteArray())
    }

    private fun buildTkhd(
        trackId: Int,
        width: Int,
        height: Int,
        durationMs: Long,
        isAudio: Boolean
    ): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0); b.u32(0)
        b.u32(trackId.toLong())
        b.u32(0)
        b.u32(durationMs)
        b.u64(0)
        b.u16(0)
        b.u16(0)
        b.u16(if (isAudio) 0x0100 else 0)
        b.u16(0)
        writeUnityMatrixTo(b)
        b.u32(if (isAudio) 0L else (width.toLong() shl 16))
        b.u32(if (isAudio) 0L else (height.toLong() shl 16))
        return fullBox("tkhd", 0, 0x000003, b.toByteArray())
    }

    private fun buildMdhd(timescale: Int, durationTs: Long): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0); b.u32(0)
        b.u32(timescale.toLong())
        b.u32(durationTs)
        b.u16(0x55C4)
        b.u16(0)
        return fullBox("mdhd", 0, 0, b.toByteArray())
    }

    private fun buildVideoTrak(movieMs: Long, chunkOffsets: LongArray): ByteArray {
        val vmhd = fullBox(
            "vmhd", 0, 1,
            ByteArrayOutputStream().apply { u16(0); zeros(6) }.toByteArray()
        )
        val stsd = fullBox(
            "stsd", 0, 0,
            ByteArrayOutputStream().apply { u32(1) }.toByteArray(),
            buildAvc1SampleEntry(videoConfig)
        )
        val stbl = box(
            "stbl",
            stsd,
            buildStts(videoSamples, videoDurations),
            buildStss(videoSamples),
            buildStsc(chunks.filter { it.isVideo }),
            buildStsz(videoSamples),
            buildStco(chunkOffsetsFor(TrackType.VIDEO, chunkOffsets))
        )
        val minf = box("minf", vmhd, buildDinfBox(), stbl)
        val mdia = box(
            "mdia",
            buildMdhd(Fmp4SegmentWriter.VIDEO_TIMESCALE, mediaDurationTs(videoSamples, videoDurations)),
            buildHdlrBox("vide", "VideoHandler"),
            minf
        )
        return box(
            "trak",
            buildTkhd(
                Fmp4SegmentWriter.VIDEO_TRACK_ID,
                videoConfig.width,
                videoConfig.height,
                movieMs,
                isAudio = false
            ),
            mdia
        )
    }

    private fun buildAudioTrak(movieMs: Long, chunkOffsets: LongArray): ByteArray {
        val config = audioConfig ?: error("无音频配置")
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
            "stbl",
            stsd,
            buildStts(audioSamples, audioDurations),
            buildStsc(chunks.filter { !it.isVideo }),
            buildStsz(audioSamples),
            buildStco(chunkOffsetsFor(TrackType.AUDIO, chunkOffsets))
        )
        val minf = box("minf", smhd, buildDinfBox(), stbl)
        val mdia = box(
            "mdia",
            buildMdhd(config.sampleRate, mediaDurationTs(audioSamples, audioDurations)),
            buildHdlrBox("soun", "SoundHandler"),
            minf
        )
        return box(
            "trak",
            buildTkhd(
                Fmp4SegmentWriter.AUDIO_TRACK_ID,
                0,
                0,
                movieMs,
                isAudio = true
            ),
            mdia
        )
    }

    /** 某条轨道的 chunk 偏移（按 chunk 全局顺序过滤） */
    private fun chunkOffsetsFor(track: TrackType, chunkOffsets: LongArray): List<Long> =
        chunks.indices.filter { chunks[it].track == track }.map { chunkOffsets[it] }

    /**
     * 合并连续相同时长的样本，压缩 stts。
     *
     * 时长来自真实帧间隔，因此起拍阶段的不均匀间隔会被如实记录（多出几个 entry），
     * 而不是被抹平成固定帧率。
     */
    private fun buildStts(samples: List<SampleRef>, durations: LongArray): ByteArray {
        val counts = ArrayList<Int>()
        val deltas = ArrayList<Long>()
        for (index in samples.indices) {
            val duration = durations.getOrElse(index) { FrameTiming.DEFAULT_VIDEO_FRAME_TS }
            val last = deltas.size - 1
            if (last >= 0 && deltas[last] == duration) {
                counts[last] = counts[last] + 1
            } else {
                counts.add(1)
                deltas.add(duration)
            }
        }
        val b = ByteArrayOutputStream()
        b.u32(counts.size.toLong())
        for (i in counts.indices) {
            b.u32(counts[i].toLong())
            b.u32(deltas[i])
        }
        return fullBox("stts", 0, 0, b.toByteArray())
    }

    private fun buildStss(samples: List<SampleRef>): ByteArray {
        val keys = samples.indices.filter { samples[it].isKeyFrame }.map { it + 1 }
        val b = ByteArrayOutputStream()
        b.u32(keys.size.toLong())
        keys.forEach { b.u32(it.toLong()) }
        return fullBox("stss", 0, 0, b.toByteArray())
    }

    /**
     * 样本 → chunk 映射表。
     *
     * 交错写入后每条轨道有多个 chunk，只有「每 chunk 样本数相同」的连续片段能合并成一条
     * entry（last chunk 往往更短，会自然产生第二条 entry）。
     */
    private fun buildStsc(trackChunks: List<Mp4Chunk>): ByteArray {
        val entries = ArrayList<Pair<Int, Int>>() // firstChunk(1-based) to samplesPerChunk
        trackChunks.forEachIndexed { index, chunk ->
            val firstChunk = index + 1
            val last = entries.size - 1
            if (last >= 0 && entries[last].second == chunk.sampleCount) return@forEachIndexed
            entries.add(firstChunk to chunk.sampleCount)
        }
        val b = ByteArrayOutputStream()
        b.u32(entries.size.toLong())
        for ((firstChunk, samplesPerChunk) in entries) {
            b.u32(firstChunk.toLong())
            b.u32(samplesPerChunk.toLong())
            b.u32(1) // sample_description_index
        }
        return fullBox("stsc", 0, 0, b.toByteArray())
    }

    private fun buildStsz(samples: List<SampleRef>): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(0) // sample_size = 0 → 使用样本表
        b.u32(samples.size.toLong())
        samples.forEach { b.u32(it.size.toLong()) }
        return fullBox("stsz", 0, 0, b.toByteArray())
    }

    private fun buildStco(chunkOffsets: List<Long>): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(chunkOffsets.size.toLong())
        chunkOffsets.forEach { b.u32(it) }
        return fullBox("stco", 0, 0, b.toByteArray())
    }
}
