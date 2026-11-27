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
 * 只搬运样本数据，不重新编码，画质无损。
 */
internal class StandardMp4Remuxer(
    private val source: File,
    private val videoConfig: AvcCodecConfig,
    private val audioConfig: AacCodecConfig?,
    private val videoSamples: List<SampleRef>,
    private val audioSamples: List<SampleRef>
) {

    private val hasAudio: Boolean = audioConfig != null && audioSamples.isNotEmpty()

    fun writeTo(target: File) {
        val ftyp = buildFtypBox()
        val videoBytes = videoSamples.sumOf { it.size }
        val audioBytes = audioSamples.sumOf { it.size }

        // moov 大小只与样本数量有关，先用占位偏移量出尺寸，再用真实偏移重建
        val probe = buildMoov(videoOffset = 0L, audioOffset = 0L)
        val videoOffset = ftyp.size.toLong() + probe.size.toLong() + 8L
        val audioOffset = videoOffset + videoBytes
        val moov = buildMoov(videoOffset, audioOffset)
        check(moov.size == probe.size) { "moov 尺寸不稳定" }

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
                copySamples(src, out, videoSamples)
                copySamples(src, out, audioSamples)
                out.fd.sync()
            }
        }
    }

    private fun copySamples(src: RandomAccessFile, out: RandomAccessFile, samples: List<SampleRef>) {
        val buffer = ByteArray(64 * 1024)
        for (sample in samples) {
            src.seek(sample.offset)
            var remaining = sample.size
            while (remaining > 0) {
                val read = src.read(buffer, 0, minOf(buffer.size, remaining))
                if (read <= 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
    }

    // ------------------------------------------------------------ moov

    private fun buildMoov(videoOffset: Long, audioOffset: Long): ByteArray {
        val movieMs = maxOf(
            durationMs(videoSamples, Fmp4SegmentWriter.VIDEO_TIMESCALE),
            durationMs(audioSamples, Fmp4SegmentWriter.AUDIO_TIMESCALE)
        )
        val children = mutableListOf(
            buildMvhd(movieMs, if (hasAudio) 3 else 2),
            buildVideoTrak(movieMs, videoOffset)
        )
        if (hasAudio) {
            children.add(buildAudioTrak(movieMs, audioOffset))
        }
        return box("moov", *children.toTypedArray())
    }

    private fun durationMs(samples: List<SampleRef>, timescale: Int): Long {
        if (samples.isEmpty()) return 0L
        val last = samples.last()
        return (last.ptsTs + last.durationTs) * 1000L / timescale
    }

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

    private fun buildVideoTrak(movieMs: Long, dataOffset: Long): ByteArray {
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
            buildStts(videoSamples),
            buildStss(videoSamples),
            buildStsc(videoSamples.size),
            buildStsz(videoSamples),
            buildStco(dataOffset)
        )
        val minf = box("minf", vmhd, buildDinfBox(), stbl)
        val mdia = box(
            "mdia",
            buildMdhd(Fmp4SegmentWriter.VIDEO_TIMESCALE, lastEndTs(videoSamples)),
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

    private fun buildAudioTrak(movieMs: Long, dataOffset: Long): ByteArray {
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
            buildStts(audioSamples),
            buildStsc(audioSamples.size),
            buildStsz(audioSamples),
            buildStco(dataOffset)
        )
        val minf = box("minf", smhd, buildDinfBox(), stbl)
        val mdia = box(
            "mdia",
            buildMdhd(config.sampleRate, lastEndTs(audioSamples)),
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

    private fun lastEndTs(samples: List<SampleRef>): Long =
        if (samples.isEmpty()) 0L else samples.last().ptsTs + samples.last().durationTs

    /** 合并连续相同时长的样本，压缩 stts */
    private fun buildStts(samples: List<SampleRef>): ByteArray {
        val counts = ArrayList<Int>()
        val deltas = ArrayList<Long>()
        for (sample in samples) {
            val index = deltas.size - 1
            if (index >= 0 && deltas[index] == sample.durationTs) {
                counts[index] = counts[index] + 1
            } else {
                counts.add(1)
                deltas.add(sample.durationTs)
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

    /** 每轨单 chunk：first_chunk = 1，samples_per_chunk = N */
    private fun buildStsc(sampleCount: Int): ByteArray {
        val b = ByteArrayOutputStream()
        if (sampleCount <= 0) {
            b.u32(0)
        } else {
            b.u32(1)
            b.u32(1)
            b.u32(sampleCount.toLong())
            b.u32(1)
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

    private fun buildStco(dataOffset: Long): ByteArray {
        val b = ByteArrayOutputStream()
        b.u32(1)
        b.u32(dataOffset)
        return fullBox("stco", 0, 0, b.toByteArray())
    }
}
