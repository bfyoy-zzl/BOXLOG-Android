package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 9.3 截尾核心算法必测用例。
 */
class DelayRingBufferTest {

    private class CapturingWriter : SegmentWriter {
        val samples = mutableListOf<EncodedSample>()
        var finished = false

        override fun onSample(sample: EncodedSample) {
            samples.add(sample)
        }

        override fun finish() {
            finished = true
        }

        fun videoSamples(): List<EncodedSample> = samples.filter { it.track == TrackType.VIDEO }
        fun audioSamples(): List<EncodedSample> = samples.filter { it.track == TrackType.AUDIO }
    }

    private val frameDurationUs = 33_333L

    private fun videoSample(index: Int, fps: Int = 30): EncodedSample {
        val pts = index * frameDurationUs
        return EncodedSample(
            track = TrackType.VIDEO,
            ptsUs = pts,
            data = ByteArray(16) { index.toByte() },
            isKeyFrame = index % fps == 0,
            durationUs = frameDurationUs
        )
    }

    private fun audioSample(index: Int): EncodedSample = EncodedSample(
        track = TrackType.AUDIO,
        ptsUs = index * frameDurationUs,
        data = ByteArray(8) { 7 },
        durationUs = frameDurationUs
    )

    @Test
    fun testTrimTail2Seconds_discardsLast2000msFrames() {
        val writer = CapturingWriter()
        val buffer = DelayRingBuffer(trimTailUs = 2_000_000L, writer = writer)

        // 10 秒 / 300 帧视频 + 对应音频，每秒 1 个关键帧
        for (i in 0 until 300) {
            buffer.push(videoSample(i))
            buffer.push(audioSample(i))
        }
        buffer.stopAndDiscardTail()

        val video = writer.videoSamples()
        assertTrue("必须有落盘视频帧", video.isNotEmpty())
        val writtenDurationUs = video.last().ptsUs - video.first().ptsUs + frameDurationUs
        assertTrue(
            "落盘时长应约 8s，实际 ${writtenDurationUs / 1000.0}ms",
            writtenDurationUs in 7_800_000L..8_200_000L
        )
        // 末尾 2 秒（i >= 240，pts >= 8s）全部丢弃
        assertTrue("末尾 2 秒帧不得落盘", video.last().ptsUs < 8_000_000L)
        assertTrue(writer.finished)
    }

    @Test
    fun testFirstOutputFrame_isAlwaysKeyFrame() {
        val writer = CapturingWriter()
        val buffer = DelayRingBuffer(trimTailUs = 500_000L, writer = writer)

        // 前 6 帧为非关键帧，第 6 帧（index = 6）才是关键帧
        for (i in 0 until 60) {
            val isKey = i == 6 || i == 36
            val pts = i * frameDurationUs
            buffer.push(
                EncodedSample(
                    track = TrackType.VIDEO,
                    ptsUs = pts,
                    data = byteArrayOf(9),
                    isKeyFrame = isKey,
                    durationUs = frameDurationUs
                )
            )
            buffer.push(audioSample(i))
        }
        buffer.stopAndDiscardTail()

        val video = writer.videoSamples()
        assertTrue(video.isNotEmpty())
        assertTrue("第 1 个落盘视频帧必须是关键帧", video.first().isKeyFrame)
        assertEquals(6L * frameDurationUs, video.first().ptsUs)
    }

    @Test
    fun testAudioBeforeFirstKeyFrame_isDropped() {
        val writer = CapturingWriter()
        val buffer = DelayRingBuffer(trimTailUs = 200_000L, writer = writer)

        // 先来音频，再来关键帧
        for (i in 0 until 3) buffer.push(audioSample(i))
        for (i in 0 until 20) {
            buffer.push(
                EncodedSample(
                    track = TrackType.VIDEO,
                    ptsUs = i * frameDurationUs,
                    data = byteArrayOf(1),
                    isKeyFrame = i == 0,
                    durationUs = frameDurationUs
                )
            )
        }
        buffer.stopAndDiscardTail()

        assertTrue(
            "早于首个关键帧的音频必须丢弃",
            writer.audioSamples().all { it.ptsUs >= videoSample(0).ptsUs }
        )
    }

    @Test
    fun testShortRecording_doesNotProduceEmptyFile() {
        val writer = CapturingWriter()
        // 3 秒延迟窗口，总时长恰好 3.0 秒 => 一帧都不会提前落盘
        val buffer = DelayRingBuffer(trimTailUs = 3_000_000L, writer = writer)

        for (i in 0 until 90) { // 90 * 33333us ≈ 3.0s
            buffer.push(videoSample(i))
            buffer.push(audioSample(i))
        }
        assertEquals(0, buffer.writtenVideoFrameCount)

        buffer.stopAndDiscardTail()

        val video = writer.videoSamples()
        assertTrue("短录像必须至少落盘 1 个 GOP，不能产生 0 字节文件", video.isNotEmpty())
        assertTrue(video.first().isKeyFrame)
        val gopDurationUs = video.last().ptsUs - video.first().ptsUs + frameDurationUs
        assertTrue("保留的 GOP 应大于 0", gopDurationUs > 0)
        assertTrue("最多保留 1 个 GOP（约 1 秒）", gopDurationUs <= 1_100_000L)
        assertTrue(writer.finished)
    }

    @Test
    fun testBufferedSamplesAreDiscarded_onStop() {
        val writer = CapturingWriter()
        val buffer = DelayRingBuffer(trimTailUs = 2_000_000L, writer = writer)

        for (i in 0 until 120) buffer.push(videoSample(i))
        val bufferedBeforeStop = buffer.bufferedSampleCount
        assertTrue("停止前应有尾部帧滞留内存", bufferedBeforeStop > 0)

        buffer.stopAndDiscardTail()

        assertEquals(0, buffer.bufferedSampleCount)
        // 落盘帧 + 丢弃帧 = 输入帧
        assertEquals(120, writer.videoSamples().size + bufferedBeforeStop)
    }

    @Test
    fun testZeroTrimTail_writesEveryFrameImmediately() {
        val writer = CapturingWriter()
        val buffer = DelayRingBuffer(trimTailUs = 0L, writer = writer)

        for (i in 0 until 120) {
            buffer.push(videoSample(i))
            buffer.push(audioSample(i))
            // 不截尾时不允许有任何滞留：每推一帧就应该已经落盘
            assertEquals("trimTail=0 时队列必须随时为空", 0, buffer.bufferedSampleCount)
        }
        assertEquals(120, writer.videoSamples().size)
        assertEquals(120, writer.audioSamples().size)

        buffer.stopAndDiscardTail()

        assertEquals(0, buffer.bufferedSampleCount)
        // 停止不丢尾帧：视频一帧不少，最后一帧就是刚推入的那帧
        assertEquals(120, writer.videoSamples().size)
        assertEquals(119L * frameDurationUs, writer.videoSamples().last().ptsUs)
        assertTrue(writer.finished)
    }

    @Test
    fun testZeroTrimTail_audioAheadOfVideoStillFlushed() {
        val writer = CapturingWriter()
        val buffer = DelayRingBuffer(trimTailUs = 0L, writer = writer)

        buffer.push(videoSample(0))
        // 音频 pts 略超最新视频帧：不截尾时也必须立刻落盘，不能被差值判断压住
        buffer.push(audioSample(1))
        assertEquals(1, writer.audioSamples().size)

        buffer.push(videoSample(1))
        buffer.push(audioSample(2))
        buffer.stopAndDiscardTail()

        assertEquals(2, writer.videoSamples().size)
        assertEquals(2, writer.audioSamples().size)
    }

    @Test
    fun testZeroTrimTail_keepsLongerThanTrimmedVariant() {
        val trimmed = CapturingWriter()
        val trimmedBuffer = DelayRingBuffer(trimTailUs = 2_000_000L, writer = trimmed)
        val full = CapturingWriter()
        val fullBuffer = DelayRingBuffer(trimTailUs = 0L, writer = full)

        for (i in 0 until 300) {
            trimmedBuffer.push(videoSample(i))
            fullBuffer.push(videoSample(i))
        }
        trimmedBuffer.stopAndDiscardTail()
        fullBuffer.stopAndDiscardTail()

        assertTrue(
            "不截尾保存的帧数必须多于截尾 2 秒",
            full.videoSamples().size > trimmed.videoSamples().size
        )
        assertEquals(300, full.videoSamples().size)
    }
}
