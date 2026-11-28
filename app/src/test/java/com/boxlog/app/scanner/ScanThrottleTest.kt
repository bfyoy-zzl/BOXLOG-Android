package com.boxlog.app.scanner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫码抽帧节流：150ms 一帧，约 6~7fps。
 *
 * 长时录制时 ML Kit 是主要热源之一，这个节流器是"降温"的第一道闸。
 */
class ScanThrottleTest {

    @Test
    fun testFirstFrameIsAlwaysAccepted() {
        val throttle = ScanThrottle(150L)
        assertTrue("首帧必须送识别，否则扫码会慢半拍", throttle.shouldAnalyze(1_000L))
    }

    @Test
    fun testFramesInsideIntervalAreDropped() {
        val throttle = ScanThrottle(150L)
        assertTrue(throttle.shouldAnalyze(1_000L))
        assertFalse("1000→1100 只差 100ms，应丢弃", throttle.shouldAnalyze(1_100L))
        assertFalse("1000→1149 仍不足 150ms", throttle.shouldAnalyze(1_149L))
        assertTrue("1000→1150 正好满 150ms", throttle.shouldAnalyze(1_150L))
    }

    @Test
    fun testAcceptedFrameAdvancesWindow() {
        val throttle = ScanThrottle(150L)
        assertTrue(throttle.shouldAnalyze(0L))
        assertTrue(throttle.shouldAnalyze(150L))
        // 窗口是从"上一次被接受"起算，而不是从第一次调用起算
        assertFalse(throttle.shouldAnalyze(200L))
        assertTrue(throttle.shouldAnalyze(300L))
    }

    @Test
    fun testResetStartsFreshWindow() {
        val throttle = ScanThrottle(150L)
        assertTrue(throttle.shouldAnalyze(1_000L))
        assertFalse(throttle.shouldAnalyze(1_050L))
        throttle.reset()
        assertTrue("重置后第一帧必须放行", throttle.shouldAnalyze(1_060L))
    }

    @Test
    fun testNonPositiveIntervalDisablesThrottling() {
        val throttle = ScanThrottle(0L)
        repeat(5) { index ->
            assertTrue("interval<=0 等价于关闭节流，第 $index 帧也要放行", throttle.shouldAnalyze(index.toLong()))
        }
    }

    @Test
    fun testFramesFarApartInTimeAreAccepted() {
        // 相机卡顿后恢复：长间隔不能因为"差值是负数/溢出"被误判
        val throttle = ScanThrottle(150L)
        assertTrue(throttle.shouldAnalyze(0L))
        assertTrue(throttle.shouldAnalyze(60_000L))
        assertTrue(throttle.shouldAnalyze(120_000L))
    }
}
