package com.boxlog.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「保存截尾时长」档位：0 秒（不截尾）必须是合法档，且不能被吸附逻辑抹掉。
 */
class TrimTailSpecTest {

    @Test
    fun testLevelsAreSevenStepsFromZeroToThreeSeconds() {
        assertEquals(
            listOf(0L, 500L, 1000L, 1500L, 2000L, 2500L, 3000L),
            TrimTailSpec.LEVELS_MS
        )
        // 7 个端点 → steps = 5（Compose 的语义）
        assertEquals(5, TrimTailSpec.SLIDER_STEPS)
    }

    @Test
    fun testZeroMeansNoTrim() {
        assertFalse(TrimTailSpec.isTrimming(0L))
        assertTrue(TrimTailSpec.isTrimming(500L))
        assertEquals("0 秒（不截尾）", TrimTailSpec.label(0L))
        assertEquals("2.0 秒", TrimTailSpec.label(2000L))
    }

    @Test
    fun testSnapKeepsZero() {
        // 关键回归：0 不能被"向上兜底"成 1000 或吸附到 500
        assertEquals(0L, TrimTailSpec.snap(0L))
        assertEquals(0L, TrimTailSpec.snap(240L))
        assertEquals(500L, TrimTailSpec.snap(260L))
        assertEquals(2000L, TrimTailSpec.snap(2000L))
    }

    @Test
    fun testSnapRoundsFloatNoiseUpToLevel() {
        // 滑块浮点残值 2499.9998 → 曾经 toLong() 掉成 2499，现在按档宽四舍五入
        assertEquals(2500L, TrimTailSpec.snap(2499.9998f))
        assertEquals(3000L, TrimTailSpec.snap(2999.9998f))
        assertEquals(0L, TrimTailSpec.snap(0.0001f))
    }

    @Test
    fun testSnapClampsInvalidValues() {
        assertEquals(SessionConfig.MIN_TRIM_TAIL_MS, TrimTailSpec.snap(-5000L))
        assertEquals(SessionConfig.MAX_TRIM_TAIL_MS, TrimTailSpec.snap(99_000L))
        assertEquals(0L, TrimTailSpec.snap(-1f))
        // NaN 用默认值兜底，不能抛异常也不能产生非法值
        assertEquals(SessionConfig.DEFAULT.trimTailMs, TrimTailSpec.snap(Float.NaN))
    }

    @Test
    fun testEveryLevelSurvivesSnap() {
        TrimTailSpec.LEVELS_MS.forEach { ms ->
            assertEquals(ms, TrimTailSpec.snap(ms))
            assertEquals(ms, TrimTailSpec.snap(ms.toFloat()))
        }
    }
}
