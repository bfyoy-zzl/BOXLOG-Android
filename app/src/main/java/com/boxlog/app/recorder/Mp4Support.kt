package com.boxlog.app.recorder

import java.io.ByteArrayOutputStream

// ------------------------------------------------------------------ 基础写字节工具

internal fun ByteArrayOutputStream.u8(value: Int) {
    write(value and 0xFF)
}

internal fun ByteArrayOutputStream.u16(value: Int) {
    write((value ushr 8) and 0xFF)
    write(value and 0xFF)
}

internal fun ByteArrayOutputStream.u24(value: Int) {
    write((value ushr 16) and 0xFF)
    write((value ushr 8) and 0xFF)
    write(value and 0xFF)
}

internal fun ByteArrayOutputStream.u32(value: Long) {
    write(((value ushr 24) and 0xFF).toInt())
    write(((value ushr 16) and 0xFF).toInt())
    write(((value ushr 8) and 0xFF).toInt())
    write((value and 0xFF).toInt())
}

internal fun ByteArrayOutputStream.u64(value: Long) {
    u32((value ushr 32) and 0xFFFFFFFFL)
    u32(value and 0xFFFFFFFFL)
}

internal fun ByteArrayOutputStream.fourCC(code: String) {
    require(code.length == 4) { "FourCC 必须为 4 字符: $code" }
    write(code.toByteArray(Charsets.US_ASCII))
}

internal fun ByteArrayOutputStream.zeros(count: Int) {
    repeat(count) { write(0) }
}

/** 构造 `size + type + body` 的普通 box */
internal fun box(type: String, vararg bodies: ByteArray): ByteArray {
    val bodySize = bodies.sumOf { it.size }
    val out = ByteArrayOutputStream(8 + bodySize)
    out.u32((8 + bodySize).toLong())
    out.fourCC(type)
    bodies.forEach { out.write(it) }
    return out.toByteArray()
}

/** 构造带 version/flags 的 full box */
internal fun fullBox(type: String, version: Int, flags: Int, vararg bodies: ByteArray): ByteArray {
    val header = ByteArrayOutputStream(4)
    header.u8(version)
    header.u24(flags)
    return box(type, header.toByteArray(), *bodies)
}

internal fun ByteArray.toByteArrayOutput(): ByteArrayOutputStream =
    ByteArrayOutputStream(size).also { it.write(this) }

// ------------------------------------------------------------------ 编码器配置

/** H.264 轨道配置（SPS/PPS 由 MediaCodec 的 csd-0 / csd-1 提供） */
class AvcCodecConfig(
    val width: Int,
    val height: Int,
    val sps: ByteArray,
    val pps: ByteArray
) {
    companion object {
        /** 去掉 Annex-B 起始码，得到裸 SPS / PPS */
        fun stripStartCode(data: ByteArray): ByteArray {
            var offset = 0
            while (offset + 3 < data.size) {
                val isFourByte = data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
                    data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()
                val isThreeByte = data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
                    data[offset + 2] == 1.toByte()
                when {
                    isFourByte -> {
                        offset += 4
                        break
                    }

                    isThreeByte -> {
                        offset += 3
                        break
                    }

                    else -> offset++
                }
            }
            return data.copyOfRange(offset, data.size)
        }

        fun fromCsd(csd0: ByteArray, csd1: ByteArray?, width: Int, height: Int): AvcCodecConfig {
            val sps = stripStartCode(csd0)
            val pps = csd1?.let { stripStartCode(it) } ?: ByteArray(0)
            return AvcCodecConfig(width, height, sps, pps)
        }
    }
}

/** AAC-LC 轨道配置 */
class AacCodecConfig(
    val sampleRate: Int = 44_100,
    val channelCount: Int = 1,
    val audioSpecificConfig: ByteArray
) {
    companion object {
        /** 由采样率与声道数推导 2 字节 AudioSpecificConfig（AAC-LC，AOT=2） */
        fun forAacLc(sampleRate: Int = 44_100, channelCount: Int = 1): AacCodecConfig {
            val frequencyIndex = when (sampleRate) {
                96_000 -> 0
                88_200 -> 1
                64_000 -> 2
                48_000 -> 3
                44_100 -> 4
                32_000 -> 5
                24_000 -> 6
                22_050 -> 7
                16_000 -> 8
                12_000 -> 9
                11_025 -> 10
                8_000 -> 11
                else -> 4
            }
            val objectType = 2 // AAC-LC
            val channelConfig = channelCount.coerceIn(1, 7)
            val value = (objectType shl 11) or (frequencyIndex shl 7) or (channelConfig shl 3)
            val asc = byteArrayOf(((value ushr 8) and 0xFF).toByte(), (value and 0xFF).toByte())
            return AacCodecConfig(sampleRate, channelCount, asc)
        }
    }
}

// ------------------------------------------------------------------ 共享的初始化 box

internal fun buildFtypBox(): ByteArray {
    val body = ByteArrayOutputStream()
    body.fourCC("isom")
    body.u32(512)
    body.fourCC("isom")
    body.fourCC("iso5")
    body.fourCC("iso6")
    body.fourCC("mp41")
    return box("ftyp", body.toByteArray())
}

/**
 * VisualSampleEntry（avc1）。
 *
 * 字段顺序严格按 ISO/IEC 14496-12：reserved[6] + data_reference_index(2)
 * + pre_defined(2) + reserved(2) + pre_defined[3](12) + width(2) + height(2) …
 * 少写任何一个 reserved 都会让解析器读错宽高，导致视频无法播放。
 */
internal fun buildAvc1SampleEntry(config: AvcCodecConfig): ByteArray {
    val b = ByteArrayOutputStream()
    b.zeros(6)
    b.u16(1)
    b.u16(0)
    b.u16(0)
    b.u32(0)
    b.u32(0)
    b.u32(0)
    b.u16(config.width)
    b.u16(config.height)
    b.u32(0x00480000L)
    b.u32(0x00480000L)
    b.u32(0)
    b.u16(1)
    b.zeros(32)
    b.u16(0x0018)
    b.u16(0xFFFF)
    val pasp = box("pasp", ByteArrayOutputStream().apply { u32(1); u32(1) }.toByteArray())
    return box("avc1", b.toByteArray(), buildAvcCBox(config), pasp)
}

internal fun buildAvcCBox(config: AvcCodecConfig): ByteArray {
    val sps = config.sps
    val pps = config.pps
    val b = ByteArrayOutputStream()
    b.u8(1)
    b.u8(if (sps.size > 3) sps[1].toInt() and 0xFF else 0x42)
    b.u8(if (sps.size > 3) sps[2].toInt() and 0xFF else 0x00)
    b.u8(if (sps.size > 3) sps[3].toInt() and 0xFF else 0x1F)
    b.u8(0xFF)
    b.u8(0xE1)
    b.u16(sps.size)
    b.write(sps)
    b.u8(1)
    b.u16(pps.size)
    b.write(pps)
    return box("avcC", b.toByteArray())
}

internal fun buildMp4aSampleEntry(config: AacCodecConfig): ByteArray {
    val b = ByteArrayOutputStream()
    b.zeros(6)
    b.u16(1)
    b.u64(0)
    b.u16(config.channelCount)
    b.u16(16)
    b.u16(0)
    b.u16(0)
    b.u32(config.sampleRate.toLong() shl 16)
    b.write(buildEsdsBox(config))
    return box("mp4a", b.toByteArray())
}

internal fun buildEsdsBox(config: AacCodecConfig): ByteArray {
    val decoderSpecific = mp4Descriptor(0x05, config.audioSpecificConfig)
    val decoderConfigBody = ByteArrayOutputStream().apply {
        u8(0x40)
        u8(0x15)
        u24(0)
        u32(128_000)
        u32(128_000)
        write(decoderSpecific)
    }
    val decoderConfig = mp4Descriptor(0x04, decoderConfigBody.toByteArray())
    val slConfig = mp4Descriptor(0x06, byteArrayOf(0x02))
    val esBody = ByteArrayOutputStream().apply {
        u16(1)
        u8(0)
        write(decoderConfig)
        write(slConfig)
    }
    return fullBox("esds", 0, 0, mp4Descriptor(0x03, esBody.toByteArray()))
}

internal fun mp4Descriptor(tag: Int, payload: ByteArray): ByteArray {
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

internal fun writeUnityMatrixTo(b: ByteArrayOutputStream) {
    b.u32(0x00010000L); b.u32(0); b.u32(0)
    b.u32(0); b.u32(0x00010000L); b.u32(0)
    b.u32(0); b.u32(0); b.u32(0x40000000L)
}

internal fun buildDinfBox(): ByteArray {
    val url = fullBox("url ", 0, 1)
    val dref = fullBox(
        "dref", 0, 0,
        ByteArrayOutputStream().apply { u32(1) }.toByteArray(), url
    )
    return box("dinf", dref)
}

internal fun emptySampleTable(type: String): ByteArray =
    fullBox(type, 0, 0, ByteArrayOutputStream().apply { u32(0) }.toByteArray())

internal fun buildHdlrBox(handlerType: String, name: String): ByteArray {
    val b = ByteArrayOutputStream()
    b.u32(0)
    b.fourCC(handlerType)
    b.zeros(12)
    b.write(name.toByteArray(Charsets.UTF_8))
    b.u8(0)
    return fullBox("hdlr", 0, 0, b.toByteArray())
}

/** 单个已写入文件的样本（偏移、大小、时间戳），用于结束时重封装标准 MP4 */
internal data class SampleRef(
    val offset: Long,
    val size: Int,
    val ptsTs: Long,
    val durationTs: Long,
    val isKeyFrame: Boolean
)
