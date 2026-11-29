package com.boxlog.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 焦段档位动态生成：档位只能来自相机自报的区间，任何机型组合都不许"多给"或"少给"档。
 */
class ZoomLevelsTest {

    // ------------------------------------------------------------ 档位生成

    /** 有超广角 + 2x 长焦：0.6x / 1x / 2x 三档 */
    @Test
    fun testUltraWideWideAndTele() {
        val levels = ZoomLevels.levels(minZoomRatio = 0.5f, maxZoomRatio = 10f)
        assertEquals(3, levels.size)
        assertEquals(listOf("0.6x", "1x", "2x"), levels.map { it.label })
        assertEquals(0.6f, levels[0].ratio, 0.0001f)
        assertEquals(1.0f, levels[1].ratio, 0.0001f)
        assertEquals(2.0f, levels[2].ratio, 0.0001f)
    }

    /** 最小 0.65 的机型：仍然给 0.6x 档，但下发值必须夹到 0.65，不能硬拉超范围 */
    @Test
    fun testUltraWideIsClampedToDeviceMinimum() {
        val levels = ZoomLevels.levels(minZoomRatio = 0.65f, maxZoomRatio = 8f)
        assertEquals(3, levels.size)
        assertEquals("0.6x", levels[0].label)
        assertEquals(0.65f, levels[0].ratio, 0.0001f)
    }

    /** 没有超广角：只有 1x / 2x 两档（仍要显示焦段栏） */
    @Test
    fun testNoUltraWide() {
        val levels = ZoomLevels.levels(minZoomRatio = 1f, maxZoomRatio = 5f)
        assertEquals(listOf("1x", "2x"), levels.map { it.label })
    }

    /** 完全不能变焦的定焦机：只剩 1x 一档 → UI 隐藏整条栏 */
    @Test
    fun testFixedFocusHasSingleLevelAndHidesBar() {
        val levels = ZoomLevels.levels(minZoomRatio = 1f, maxZoomRatio = 1f)
        assertEquals(1, levels.size)
        assertEquals("1x", levels.single().label)
        assertEquals(1f, levels.single().ratio, 0.0001f)
    }

    /** 只有超广角没有长焦：0.6x / 1x */
    @Test
    fun testUltraWideWithoutTele() {
        val levels = ZoomLevels.levels(minZoomRatio = 0.5f, maxZoomRatio = 1.5f)
        assertEquals(listOf("0.6x", "1x"), levels.map { it.label })
    }

    /** 脏数据（0 / NaN / 负数 / max<min）不能生成非法比例 */
    @Test
    fun testInvalidRangeFallsBackToSingleLevel() {
        listOf(
            0f to 0f,
            -1f to 3f,
            Float.NaN to 2f,
            2f to 1f
        ).forEach { (min, max) ->
            val levels = ZoomLevels.levels(min, max)
            assertTrue("min=$min max=$max 至少要有 1x", levels.isNotEmpty())
            levels.forEach { level ->
                assertTrue("比例必须为正: ${level.ratio}", level.ratio > 0f)
                assertTrue("比例必须有限: ${level.ratio}", level.ratio.isFinite())
            }
        }
    }

    /** 档位按比例升序，且不会出现重复档 */
    @Test
    fun testLevelsAreAscendingAndUnique() {
        listOf(
            0.5f to 10f,
            1f to 4f,
            0.6f to 0.6f,
            1f to 1f
        ).forEach { (min, max) ->
            val ratios = ZoomLevels.levels(min, max).map { it.ratio }
            assertEquals("min=$min max=$max 不允许重复档", ratios.distinct().size, ratios.size)
            assertEquals("min=$min max=$max 必须升序", ratios.sorted(), ratios)
        }
    }

    // ------------------------------------------------------------ 夹紧

    @Test
    fun testClampIntoDeviceRange() {
        assertEquals(0.6f, ZoomLevels.clamp(0.6f, 0.5f, 10f), 0.0001f)
        assertEquals(0.5f, ZoomLevels.clamp(0.1f, 0.5f, 10f), 0.0001f)
        assertEquals(10f, ZoomLevels.clamp(99f, 0.5f, 10f), 0.0001f)
        // 区间只有 1x 时任何目标值都被夹成 1x
        assertEquals(1f, ZoomLevels.clamp(2f, 1f, 1f), 0.0001f)
    }

    @Test
    fun testIllegalRatioFallsBackInsideRange() {
        listOf(Float.NaN, Float.POSITIVE_INFINITY, -3f, 0f).forEach { bad ->
            val clamped = ZoomLevels.clamp(bad, 0.6f, 8f)
            assertTrue("bad=$bad -> $clamped 必须落在区间内", clamped in 0.6f..8f)
        }
    }

    // ------------------------------------------------------------ 高亮与标签

    @Test
    fun testIsActiveWithinTolerance() {
        val level = ZoomLevels.Level(2f, "2x")
        assertTrue(ZoomLevels.isActive(level, 2f))
        assertTrue(ZoomLevels.isActive(level, 2.005f))
        assertFalse(ZoomLevels.isActive(level, 1f))
        assertFalse(ZoomLevels.isActive(level, 1.5f))
    }

    @Test
    fun testLabelFormatting() {
        assertEquals("0.6x", ZoomLevels.label(0.6f))
        assertEquals("1x", ZoomLevels.label(1f))
        assertEquals("2x", ZoomLevels.label(2f))
        assertEquals("3.5x", ZoomLevels.label(3.5f))
        assertEquals("1x", ZoomLevels.label(0f))
        assertEquals("1x", ZoomLevels.label(Float.NaN))
    }
}
