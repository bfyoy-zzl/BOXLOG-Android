package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/**
 * 标准 MP4 重封装的结构测试。
 *
 * 回归重点（正是「第 1 秒卡顿」的两个根因）：
 * 1. `stts` 必须按**真实帧间隔**推导，而不是写死 30fps —— 起拍阶段 15fps → 30fps 时，
 *    写死 3000 会把 1.3 秒的内容压成 1.0 秒，播放器在第 1 秒追帧；
 * 2. 音视频必须**交错**写进 mdat（多 chunk + 多 stco/stsc 表项），
 *    不能把音频整体堆在文件末尾，否则起播要跨越大段文件寻址。
 */
class StandardMp4RemuxerTest {

    // ------------------------------------------------------------ 夹具

    private class Fixture(
        val source: File,
        val video: List<SampleRef>,
        val audio: List<SampleRef>,
        val videoBytes: Long,
        val audioBytes: Long
    )

    private fun tempFile(prefix: String): File = File(
        System.getProperty("java.io.tmpdir"),
        "boxlog_${prefix}_${System.nanoTime()}.mp4"
    )

    /**
     * 造一个「视频样本在前、音频样本在后」的源文件（与真实 fMP4 落盘顺序一致），
     * 每个样本用唯一首字节标记，便于在重封装结果里核对 chunk 位置。
     */
    private fun buildFixture(): Fixture {
        val videoPts = ArrayList<Long>()
        var pts = 0L
        for (i in 0 until VIDEO_FRAMES) {
            videoPts.add(pts)
            // 前 9 个间隔 = 6000（15fps），之后 3000（30fps）：模拟起拍阶段帧率爬升
            pts += if (i < 9) 6_000L else 3_000L
        }
        val videoPayloads = videoPts.indices.map { index ->
            val size = 60 + (index % 5) * 7
            ByteArray(size) { (0x20 + index).toByte() }
        }
        val audioPts = (0 until AUDIO_FRAMES).map { it * 1_024L }
        val audioPayloads = audioPts.indices.map { index ->
            val size = 24 + (index % 3) * 4
            ByteArray(size) { (0x80 + index).toByte() }
        }

        val source = tempFile("remux_src")
        val video = ArrayList<SampleRef>()
        val audio = ArrayList<SampleRef>()
        RandomAccessFile(source, "rw").use { raf ->
            raf.setLength(0)
            var offset = 0L
            videoPayloads.forEachIndexed { index, payload ->
                raf.write(payload)
                video.add(SampleRef(offset, payload.size, videoPts[index], 3_000L, index % 15 == 0))
                offset += payload.size
            }
            audioPayloads.forEachIndexed { index, payload ->
                raf.write(payload)
                audio.add(SampleRef(offset, payload.size, audioPts[index], 1_024L, true))
                offset += payload.size
            }
        }
        return Fixture(
            source = source,
            video = video,
            audio = audio,
            videoBytes = videoPayloads.sumOf { it.size }.toLong(),
            audioBytes = audioPayloads.sumOf { it.size }.toLong()
        )
    }

    private fun remux(fixture: Fixture): ByteArray {
        val target = tempFile("remux_out")
        StandardMp4Remuxer(
            source = fixture.source,
            videoConfig = AvcCodecConfig(1080, 1440, SPS, PPS),
            audioConfig = AacCodecConfig.forAacLc(44_100, 1),
            videoSamples = fixture.video,
            audioSamples = fixture.audio
        ).writeTo(target)
        val bytes = target.readBytes()
        target.delete()
        fixture.source.delete()
        return bytes
    }

    // ------------------------------------------------------------ 用例

    /** stts 必须记录真实帧间隔：9 帧 × 6000 + 21 帧 × 3000 */
    @Test
    fun testSttsUsesRealFrameIntervals() {
        val bytes = remux(buildFixture())
        val stts = firstIndexOf(bytes, "stts")
        assertTrue("必须存在 stts", stts > 0)

        val entries = readStts(bytes, stts)
        assertEquals("15fps → 30fps 应压缩成两组时长", 2, entries.size)
        assertEquals(SimpleEntry(9, 6_000L), entries[0])
        assertEquals(SimpleEntry(21, 3_000L), entries[1])

        val total = entries.sumOf { it.count * it.durationTs }
        assertEquals("总时长必须是真实 1.3 秒（117000/90000）", 117_000L, total)

        // mdhd 语义是「媒体时长」= 所有样本时长之和，必须与 stts 对齐
        val mdhd = firstIndexOf(bytes, "mdhd")
        assertEquals(90_000, readU32(bytes, mdhd + 16))
        assertEquals(117_000L, readU32(bytes, mdhd + 20).toLong())
    }

    /** 同一份样本若被写死成 30fps，4 帧只有 12000ts，而真实是 24000ts，时间线直接缩短一半 */
    @Test
    fun testFixedFrameRateWouldShortenTimeline() {
        val durations = FrameTiming.durations(
            ptsTs = listOf(0L, 6_000L, 12_000L, 18_000L),
            defaultTs = 3_000L,
            maxTs = FrameTiming.MAX_VIDEO_FRAME_TS
        )
        assertEquals(listOf(6_000L, 6_000L, 6_000L, 6_000L), durations.toList())
        assertEquals("真实时长", 24_000L, durations.sum())
        assertEquals("写死 30fps 时的时长", 12_000L, 3_000L * 4)
    }

    /** 时长推导的边界：异常巨大间隔要收敛，最后一帧沿用前一帧 */
    @Test
    fun testDurationClampAndLastFrameFallback() {
        val durations = FrameTiming.durations(
            ptsTs = listOf(0L, 3_000L, 3_000L, 3_000L + 5_000_000L, 3_000L + 5_003_000L),
            defaultTs = 3_000L,
            maxTs = 90_000L
        )
        assertEquals("正常间隔原样保留", 3_000L, durations[0])
        assertEquals("重复时间戳回退到上一帧时长", 3_000L, durations[1])
        assertEquals("断流巨大的间隔按 1 秒上限收敛", 90_000L, durations[2])
        assertEquals(3_000L, durations[3])
        assertEquals("最后一帧沿用前一帧", 3_000L, durations[4])
    }

    /** mdat 必须是交错的：第一个音频 chunk 出现在视频数据中间而不是文件末尾 */
    @Test
    fun testMdatIsInterleaved() {
        val fixture = buildFixture()
        val bytes = remux(fixture)
        val mdat = topLevelBoxes(bytes).first { it.type == "mdat" }
        val dataStart = mdat.offset + 8L

        val videoStco = firstIndexOf(bytes, "stco")
        val audioStco = indexOf(bytes, "stco", videoStco + 4)
        val videoOffsets = readStco(bytes, videoStco)
        val audioOffsets = readStco(bytes, audioStco)

        assertTrue("视频应有多个 chunk，实际 ${videoOffsets.size}", videoOffsets.size > 1)
        assertTrue("音频应有多个 chunk，实际 ${audioOffsets.size}", audioOffsets.size > 1)
        assertEquals("第一个视频 chunk 必须紧跟 mdat 头", dataStart, videoOffsets.first())

        val total = fixture.videoBytes + fixture.audioBytes
        assertTrue(
            "音频不能堆在文件末尾：首个音频 chunk 应在文件前半段，实际偏移 ${audioOffsets.first()}",
            audioOffsets.first() - dataStart < total / 2
        )
        assertTrue(
            "视频 chunk 偏移必须严格递增",
            videoOffsets.zipWithNext().all { (left, right) -> right > left }
        )
        assertTrue(
            "音频 chunk 偏移必须严格递增",
            audioOffsets.zipWithNext().all { (left, right) -> right > left }
        )
        assertEquals(
            "同一段字节不能被两个 chunk 重复引用",
            (videoOffsets + audioOffsets).size,
            (videoOffsets + audioOffsets).distinct().size
        )
    }

    /** 用 stsc/stco 反推每个 chunk 的首样本，核对 mdat 里确实按该顺序摆放 */
    @Test
    fun testChunkTablesPointToRightSamples() {
        val fixture = buildFixture()
        val bytes = remux(fixture)

        val videoStsc = firstIndexOf(bytes, "stsc")
        val audioStsc = indexOf(bytes, "stsc", videoStsc + 4)
        val videoChunkSizes = expandStsc(bytes, videoStsc)
        val audioChunkSizes = expandStsc(bytes, audioStsc)
        assertEquals(
            "stsc 展开的样本总数必须等于视频样本数",
            fixture.video.size,
            videoChunkSizes.sum()
        )
        assertEquals(fixture.audio.size, audioChunkSizes.sum())

        val videoOffsets = readStco(bytes, firstIndexOf(bytes, "stco"))
        val audioOffsets = readStco(bytes, indexOf(bytes, "stco", firstIndexOf(bytes, "stco") + 4))
        assertEquals(videoChunkSizes.size, videoOffsets.size)
        assertEquals(audioChunkSizes.size, audioOffsets.size)

        // 每个 chunk 的首字节应等于该 chunk 首样本的标记值
        var sampleIndex = 0
        videoChunkSizes.forEachIndexed { chunk, count ->
            val marker = bytes[videoOffsets[chunk].toInt()].toInt() and 0xFF
            assertEquals("视频 chunk $chunk 首样本错位", 0x20 + sampleIndex, marker)
            sampleIndex += count
        }
        sampleIndex = 0
        audioChunkSizes.forEachIndexed { chunk, count ->
            val marker = bytes[audioOffsets[chunk].toInt()].toInt() and 0xFF
            assertEquals("音频 chunk $chunk 首样本错位", 0x80 + sampleIndex, marker)
            sampleIndex += count
        }
    }

    /** 交错后 stsc 仍要能用一个 entry 覆盖「每 chunk 样本数相同」的连续片段 */
    @Test
    fun testStscEntriesStayCompact() {
        val bytes = remux(buildFixture())
        val stsc = firstIndexOf(bytes, "stsc")
        val entryCount = readU32(bytes, stsc + 8)
        assertTrue("stsc entry 数不应膨胀到 chunk 数：$entryCount", entryCount in 1..4)
    }

    // ------------------------------------------------------------ 解析工具

    private data class SimpleEntry(val count: Int, val durationTs: Long)

    private data class Box(val type: String, val offset: Int, val size: Int)

    private fun topLevelBoxes(bytes: ByteArray): List<Box> {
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

    private fun firstIndexOf(bytes: ByteArray, type: String): Int = indexOf(bytes, type, 0)

    private fun indexOf(bytes: ByteArray, type: String, from: Int): Int {
        val needle = type.toByteArray(Charsets.US_ASCII)
        outer@ for (i in from..bytes.size - needle.size) {
            for (j in needle.indices) if (bytes[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** 入参为 box type 在字节流中的位置 */
    private fun readStts(bytes: ByteArray, typePos: Int): List<SimpleEntry> {
        val count = readU32(bytes, typePos + 8)
        return (0 until count).map { index ->
            val base = typePos + 12 + index * 8
            SimpleEntry(readU32(bytes, base), readU32(bytes, base + 4).toLong())
        }
    }

    private fun readStco(bytes: ByteArray, typePos: Int): List<Long> {
        val count = readU32(bytes, typePos + 8)
        return (0 until count).map { index ->
            readU32(bytes, typePos + 12 + index * 4).toLong()
        }
    }

    /** 按 stsc 展开出每个 chunk 的样本数（依赖 stco 的 chunk 总数） */
    private fun expandStsc(bytes: ByteArray, typePos: Int): List<Int> {
        val entryCount = readU32(bytes, typePos + 8)
        val entries = (0 until entryCount).map { index ->
            val base = typePos + 12 + index * 12
            readU32(bytes, base) to readU32(bytes, base + 4)
        }
        val stcoPos = indexOf(bytes, "stco", typePos + 4)
        val chunkCount = if (stcoPos > 0) readU32(bytes, stcoPos + 8) else 0
        val sizes = IntArray(chunkCount)
        var entryIndex = 0
        for (chunk in 1..chunkCount) {
            while (entryIndex + 1 < entries.size && chunk >= entries[entryIndex + 1].first) entryIndex++
            sizes[chunk - 1] = entries[entryIndex].second
        }
        return sizes.toList()
    }

    companion object {
        private const val VIDEO_FRAMES = 30
        private const val AUDIO_FRAMES = 57
        private val SPS = byteArrayOf(
            0x67, 0x42, 0x00, 0x1F, 0xE9.toByte(), 0x01, 0x40, 0x7B, 0x20, 0x11
        )
        private val PPS = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    }
}
