package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 交错排布算法本身的单测（不涉及文件 IO） */
class SampleInterleaverTest {

    private fun ref(ptsTs: Long, size: Int = 100): SampleRef =
        SampleRef(offset = 0L, size = size, ptsTs = ptsTs, durationTs = 3_000L, isKeyFrame = false)

    /** 1 秒视频（30 帧）+ 1 秒音频，两者从 0 开始：必须先出视频 chunk，再出音频 chunk */
    @Test
    fun testPlanAlternatesByTime() {
        val video = (0 until 30).map { ref(it * 3_000L) }
        val audio = (0 until 43).map { ref(it * 1_024L) }
        val chunks = SampleInterleaver.plan(video, audio)

        assertTrue("必须切成多个 chunk", chunks.size >= 2)
        assertEquals(TrackType.VIDEO, chunks.first().track)
        assertEquals(0, chunks.first().firstSampleIndex)
        // 第一个视频 chunk 覆盖约 1 秒（90kHz 下 30 帧）
        assertEquals(30, chunks.first().sampleCount)
        assertEquals(30, chunks.sumOf { if (it.isVideo) it.sampleCount else 0 })
        assertEquals(43, chunks.sumOf { if (!it.isVideo) it.sampleCount else 0 })
    }

    /** 时间上更早的轨道先写：音频提前 0.5 秒开始时，第一个 chunk 必须是音频 */
    @Test
    fun testEarlierTrackGoesFirst() {
        val video = (0 until 10).map { ref(45_000L + it * 3_000L) }
        val audio = (0 until 20).map { ref(it * 1_024L) }
        val chunks = SampleInterleaver.plan(video, audio)
        assertEquals(TrackType.AUDIO, chunks.first().track)
    }

    /** 只有视频（录音被关掉）时按 1 秒切 chunk：30 + 15 */
    @Test
    fun testVideoOnlyPlan() {
        val video = (0 until 45).map { ref(it * 3_000L) }
        val chunks = SampleInterleaver.plan(video, emptyList())
        assertEquals(45, chunks.sumOf { it.sampleCount })
        assertTrue(chunks.all { it.isVideo })
        assertEquals(listOf(0, 30), chunks.map { it.firstSampleIndex })
        assertEquals(listOf(30, 15), chunks.map { it.sampleCount })
    }

    /** 空轨道直接返回空计划，重封装时不会写出畸形表 */
    @Test
    fun testEmptyTracks() {
        assertTrue(SampleInterleaver.plan(emptyList(), emptyList()).isEmpty())
    }

    /** chunk 大小 = 其中样本大小之和 */
    @Test
    fun testChunkSizesSumMatchesSamples() {
        val video = (0 until 10).map { ref(it * 3_000L, 50) }
        val audio = (0 until 10).map { ref(it * 1_024L, 20) }
        val chunks = SampleInterleaver.plan(video, audio)
        val sizes = SampleInterleaver.chunkSizes(chunks, video, audio)
        assertEquals(10 * 50L + 10 * 20L, sizes.sum())
    }
}
