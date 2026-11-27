package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * fMP4 分片封装结构测试。
 *
 * 重点回归：avc1 采样条目字段顺序（曾因少写 reserved 导致整段视频无法播放）、
 * 时间基准归零、每 GOP 一片、结束回填时长、截断后仍有可解析的完整分片。
 */
class Fmp4SegmentWriterTest {

    private data class Box(val type: String, val offset: Int, val size: Int)

    private fun parseTopLevelBoxes(bytes: ByteArray): List<Box> {
        val boxes = mutableListOf<Box>()
        var offset = 0
        while (offset + 8 <= bytes.size) {
            val size = readU32(bytes, offset)
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (size < 8 || offset + size > bytes.size) break
            boxes.add(Box(type, offset, size))
            offset += size
        }
        return boxes
    }

    private fun readU32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun indexOfAscii(bytes: ByteArray, text: String, from: Int = 0): Int {
        val needle = text.toByteArray(Charsets.US_ASCII)
        outer@ for (i in from..bytes.size - needle.size) {
            for (j in needle.indices) {
                if (bytes[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun containsAscii(bytes: ByteArray, text: String): Boolean =
        indexOfAscii(bytes, text) >= 0

    private fun tempFile(): File = File(
        System.getProperty("java.io.tmpdir"),
        "boxlog_fmp4_${System.nanoTime()}.mp4"
    )

    private fun buildWriter(file: File): Fmp4SegmentWriter {
        val sps = byteArrayOf(
            0x67, 0x42, 0x00, 0x1F, 0xE9.toByte(), 0x01, 0x40, 0x7B, 0x20, 0x11,
            0x00, 0x00, 0x03, 0x00, 0x01, 0x00, 0x00, 0x03, 0x00, 0x32
        )
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        return Fmp4SegmentWriter(
            file = file,
            videoConfig = AvcCodecConfig(1920, 1080, sps, pps),
            audioConfig = AacCodecConfig.forAacLc(44_100, 1)
        )
    }

    private fun annexBNal(payloadSize: Int): ByteArray {
        val data = ByteArray(4 + payloadSize)
        data[0] = 0; data[1] = 0; data[2] = 0; data[3] = 1
        for (i in 4 until data.size) data[i] = (i % 200).toByte()
        return data
    }

    private fun feedFrames(writer: Fmp4SegmentWriter, frames: Int = 60) {
        for (i in 0 until frames) {
            writer.onSample(
                EncodedSample(
                    track = TrackType.VIDEO,
                    ptsUs = 1_600_000_000_000L + i * 33_333L, // 模拟巨大的系统时间戳
                    data = annexBNal(120),
                    isKeyFrame = i % 30 == 0,
                    durationUs = 33_333L
                )
            )
            if (i % 2 == 0) {
                writer.onSample(
                    EncodedSample(
                        track = TrackType.AUDIO,
                        ptsUs = 1_600_000_000_000L + i * 33_333L,
                        data = ByteArray(24),
                        durationUs = 23_219L
                    )
                )
            }
        }
    }

    @Test
    fun testInitSegmentWrittenBeforeAnySample() {
        val file = tempFile()
        buildWriter(file)

        val bytes = file.readBytes()
        val boxes = parseTopLevelBoxes(bytes)
        assertEquals(listOf("ftyp", "moov"), boxes.map { it.type })
        assertTrue(containsAscii(bytes, "mvex"))
        assertTrue(containsAscii(bytes, "trex"))
        assertTrue(containsAscii(bytes, "avcC"))
        assertTrue(containsAscii(bytes, "pasp"))
        assertTrue(containsAscii(bytes, "esds"))
        file.delete()
    }

    /** 回归用例：avc1 内 width/height 必须落在规范偏移上（box 起点 + 32 / + 34） */
    @Test
    fun testAvc1SampleEntryLayout() {
        val file = tempFile()
        buildWriter(file)
        val bytes = file.readBytes()

        val avc1 = indexOfAscii(bytes, "avc1")
        assertTrue("必须存在 avc1", avc1 > 0)
        val boxStart = avc1 - 4
        val width = ((bytes[boxStart + 32].toInt() and 0xFF) shl 8) or
            (bytes[boxStart + 33].toInt() and 0xFF)
        val height = ((bytes[boxStart + 34].toInt() and 0xFF) shl 8) or
            (bytes[boxStart + 35].toInt() and 0xFF)
        assertEquals("avc1.width 必须为 1920", 1920, width)
        assertEquals("avc1.height 必须为 1080", 1080, height)
        file.delete()
    }

    @Test
    fun testOneFragmentPerKeyFrame_andTimeBaseStartsAtZero() {
        val file = tempFile()
        val writer = buildWriter(file)
        // 90 帧 = 3 个 IDR，前两个 GOP 已落盘，第三个仍在内存
        feedFrames(writer, 90)

        // finish 之前文件是 fMP4 分片结构（强杀可播的关键）
        val bytes = file.readBytes()
        val boxes = parseTopLevelBoxes(bytes)
        assertEquals("ftyp", boxes[0].type)
        assertEquals("moov", boxes[1].type)
        assertEquals(2, boxes.count { it.type == "moof" })
        assertEquals(2, boxes.count { it.type == "mdat" })
        assertEquals(2, writer.fragmentCount)
        assertEquals(bytes.size, boxes.sumOf { it.size })

        // 首个分片的 tfdt 必须归零，避免播放器把超长系统时间当异常时长
        val firstMoof = boxes.first { it.type == "moof" }
        val fragment = bytes.copyOfRange(firstMoof.offset, firstMoof.offset + firstMoof.size)
        val tfdt = indexOfAscii(fragment, "tfdt")
        assertTrue(tfdt > 0)
        // tfdt: size(4) type(4) version+flags(4) baseMediaDecodeTime(8)
        val baseTime = ((fragment[tfdt + 8].toLong() and 0xFF) shl 56) or
            ((fragment[tfdt + 9].toLong() and 0xFF) shl 48) or
            ((fragment[tfdt + 10].toLong() and 0xFF) shl 40) or
            ((fragment[tfdt + 11].toLong() and 0xFF) shl 32) or
            ((fragment[tfdt + 12].toLong() and 0xFF) shl 24) or
            ((fragment[tfdt + 13].toLong() and 0xFF) shl 16) or
            ((fragment[tfdt + 14].toLong() and 0xFF) shl 8) or
            (fragment[tfdt + 15].toLong() and 0xFF)
        assertEquals("首个 tfdt 必须为 0", 0L, baseTime)
        file.delete()
    }

    /** finish 之后必须输出标准 MP4：ftyp + moov(完整样本表) + mdat，系统相册才认 */
    @Test
    fun testFinishProducesStandardMp4() {
        val file = tempFile()
        val writer = buildWriter(file)
        feedFrames(writer, 60)
        writer.finish()

        val bytes = file.readBytes()
        val boxes = parseTopLevelBoxes(bytes)
        assertEquals(
            "结束后必须只剩标准 MP4 结构",
            listOf("ftyp", "moov", "mdat"),
            boxes.map { it.type }
        )
        assertEquals(bytes.size, boxes.sumOf { it.size })

        val mvhd = indexOfAscii(bytes, "mvhd")
        assertTrue(mvhd > 0)
        val duration = readU32(bytes, mvhd + 4 + 4 + 4 + 4 + 4)
        assertTrue("mvhd.duration 必须为真实时长，实际 $duration ms", duration in 1_500..2_500)

        // 视频轨 stsz 样本数必须等于 60
        val stsz = indexOfAscii(bytes, "stsz")
        assertTrue(stsz > 0)
        val sampleCount = readU32(bytes, stsz + 12)
        assertEquals("视频 stsz 样本数", 60, sampleCount)
        assertEquals(60, writer.writtenVideoSampleCount)
        assertTrue("元数据时长必须与实际样本一致", writer.durationMs in 1_500..2_500)

        // stco 必须指向 mdat 的数据区起点
        val mdat = boxes.first { it.type == "mdat" }
        val stco = indexOfAscii(bytes, "stco")
        assertTrue(stco > 0)
        val chunkOffset = readU32(bytes, stco + 12)
        assertEquals("第一个 chunk 偏移必须落在 mdat 数据区", mdat.offset + 8, chunkOffset)
        file.delete()
    }

    @Test
    fun testTruncatedFile_stillHasValidHeaderAndFirstFragment() {
        val file = tempFile()
        val writer = buildWriter(file)
        feedFrames(writer, 60)

        // 模拟进程在第二个分片写入前被杀
        val bytes = file.readBytes()
        val boxes = parseTopLevelBoxes(bytes)
        val firstFragmentEnd = boxes[3].offset + boxes[3].size
        val truncated = bytes.copyOfRange(0, firstFragmentEnd)

        val parsed = parseTopLevelBoxes(truncated)
        assertEquals(listOf("ftyp", "moov", "moof", "mdat"), parsed.map { it.type })
        assertEquals(truncated.size, parsed.sumOf { it.size })
        writer.finish()
        file.delete()
    }

    @Test
    fun testAnnexBConvertedToLengthPrefixed() {
        val file = tempFile()
        val writer = buildWriter(file)
        val converted = writer.toAvcCLengthPrefixed(annexBNal(10))
        // 4 字节长度前缀 + 10 字节负载
        assertEquals(14, converted.size)
        assertEquals(10, readU32(converted, 0))
        writer.finish()
        file.delete()
    }
}
