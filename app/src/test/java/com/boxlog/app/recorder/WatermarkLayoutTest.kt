package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 水印三分项开关的版面逻辑。
 *
 * 关键约束：关掉某项就**少一行**，绝不留空行占位 —— 否则成片左上角会出现一块空白，
 * 看上去像水印"渲染残缺"。
 */
class WatermarkLayoutTest {

    @Test
    fun testAllEnabledDrawsWaybillThenStationThenTime() {
        val plan = WatermarkLayout.plan(
            waybill = "SF1012345678901",
            stationId = "工位01",
            showWaybill = true,
            showStation = true,
            showTime = true
        )
        assertEquals(2, plan.lines.size)
        assertEquals("SF1012345678901", plan.lines[0].text)
        assertTrue("单号用主字号", plan.lines[0].primary)
        assertEquals("工位01", plan.lines[1].text)
        assertFalse("工位用副字号", plan.lines[1].primary)
        assertTrue(plan.showTime)
    }

    @Test
    fun testStationOffLeavesNoBlankLine() {
        val plan = WatermarkLayout.plan(
            waybill = "SF1012345678901",
            stationId = "工位01",
            showWaybill = true,
            showStation = false,
            showTime = true
        )
        assertEquals("关掉工位后只剩单号一行", 1, plan.lines.size)
        assertEquals("SF1012345678901", plan.lines[0].text)
        assertTrue(plan.lines[0].primary)
    }

    @Test
    fun testWaybillOffPromotesStationToPrimary() {
        val plan = WatermarkLayout.plan(
            waybill = "SF1012345678901",
            stationId = "工位01",
            showWaybill = false,
            showStation = true,
            showTime = true
        )
        assertEquals(1, plan.lines.size)
        assertEquals("工位01", plan.lines[0].text)
        assertTrue("只剩工位时它要顶上第一行并用主字号", plan.lines[0].primary)
    }

    @Test
    fun testTimeOffRemovesTimestampOnly() {
        val plan = WatermarkLayout.plan(
            waybill = "SF1012345678901",
            stationId = "工位01",
            showWaybill = true,
            showStation = true,
            showTime = false
        )
        assertEquals(2, plan.lines.size)
        assertFalse(plan.showTime)
    }

    @Test
    fun testAllOffIsEmpty() {
        val plan = WatermarkLayout.plan(
            waybill = "SF1012345678901",
            stationId = "工位01",
            showWaybill = false,
            showStation = false,
            showTime = false
        )
        assertTrue("三个开关全关时不该画任何东西", plan.isEmpty)
        assertEquals(0, plan.lines.size)
    }

    @Test
    fun testEmptyWaybillDoesNotReserveLine() {
        // 还没扫到单号时，单号位置不能留一行空白
        val plan = WatermarkLayout.plan(
            waybill = null,
            stationId = "工位01",
            showWaybill = true,
            showStation = true,
            showTime = true
        )
        assertEquals(1, plan.lines.size)
        assertEquals("工位01", plan.lines[0].text)
    }

    @Test
    fun testBlankStationIsNotDrawn() {
        val plan = WatermarkLayout.plan(
            waybill = null,
            stationId = "   ",
            showWaybill = true,
            showStation = true,
            showTime = false
        )
        assertTrue(plan.isEmpty)
    }

    /** 清空工位名后：有单号时只画单号，工位不占行、也不留空行 */
    @Test
    fun testBlankStationKeepsOnlyWaybillLine() {
        val plan = WatermarkLayout.plan(
            waybill = "SF1012345678901",
            stationId = "",
            showWaybill = true,
            showStation = true,
            showTime = true
        )
        assertEquals("只剩单号一行", 1, plan.lines.size)
        assertEquals("SF1012345678901", plan.lines[0].text)
        assertTrue(plan.lines[0].primary)
        assertTrue("时间戳仍然要画", plan.showTime)
        assertFalse("不能留下空行占位", plan.isEmpty)
    }

    @Test
    fun testBlankStationAndAllTextOffIsEmpty() {
        val plan = WatermarkLayout.plan(
            waybill = null,
            stationId = "",
            showWaybill = true,
            showStation = true,
            showTime = false
        )
        assertTrue(plan.isEmpty)
    }

    @Test
    fun testSignatureChangesWhenSwitchChanges() {
        // 内容指纹变化才会触发位图重绘；开关必须进指纹，否则改了开关画面不更新
        val on = WatermarkLayout.plan("SF1", "工位01", showWaybill = true, showStation = true, showTime = true)
        val stationOff = WatermarkLayout.plan("SF1", "工位01", showWaybill = true, showStation = false, showTime = true)
        val timeOff = WatermarkLayout.plan("SF1", "工位01", showWaybill = true, showStation = true, showTime = false)

        assertNotEquals(
            on.signature(emptyList(), "2026-11-28 09:00:00"),
            stationOff.signature(emptyList(), "2026-11-28 09:00:00")
        )
        assertNotEquals(
            on.signature(emptyList(), "2026-11-28 09:00:00"),
            timeOff.signature(emptyList(), "2026-11-28 09:00:00")
        )
    }

    @Test
    fun testSignatureStableForSameContent() {
        val a = WatermarkLayout.plan("SF1", "工位01", true, true, true)
        val b = WatermarkLayout.plan("SF1", "工位01", true, true, true)
        assertEquals(
            a.signature(listOf("破损"), "2026-11-28 09:00:00"),
            b.signature(listOf("破损"), "2026-11-28 09:00:00")
        )
    }
}
