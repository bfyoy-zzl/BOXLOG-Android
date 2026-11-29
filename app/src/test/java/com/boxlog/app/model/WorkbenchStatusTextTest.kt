package com.boxlog.app.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 工作台状态条副标题：工位为空时不能留下前导 `·` 或空的一节。
 */
class WorkbenchStatusTextTest {

    @Test
    fun testStationPrefixKeptWhenPresent() {
        assertEquals(
            "工位01 · 00:12.3",
            WorkbenchStatusText.subtitle(stationId = "工位01", elapsedMs = 12_300, sequence = 0)
        )
    }

    @Test
    fun testBlankStationOmitsPrefixAndSeparator() {
        assertEquals(
            "00:12.3",
            WorkbenchStatusText.subtitle(stationId = "", elapsedMs = 12_300, sequence = 0)
        )
        // 只有空白也算空，且要 trim 掉
        assertEquals(
            "00:00.0",
            WorkbenchStatusText.subtitle(stationId = "   ", elapsedMs = 0, sequence = 0)
        )
    }

    @Test
    fun testSequenceSuffixOnlyFromSecondSegment() {
        assertEquals(
            "工位01 · 00:05.0",
            WorkbenchStatusText.subtitle(stationId = "工位01", elapsedMs = 5_000, sequence = 1)
        )
        assertEquals(
            "工位01 · 00:05.0 · 第 2 段",
            WorkbenchStatusText.subtitle(stationId = "工位01", elapsedMs = 5_000, sequence = 2)
        )
        assertEquals(
            "00:05.0 · 第 3 段",
            WorkbenchStatusText.subtitle(stationId = "", elapsedMs = 5_000, sequence = 3)
        )
    }

    @Test
    fun testStationIsTrimmed() {
        assertEquals(
            "A区3号 · 00:01.0",
            WorkbenchStatusText.subtitle(stationId = "  A区3号 ", elapsedMs = 1_000, sequence = 0)
        )
    }

    @Test
    fun testDurationFormatting() {
        assertEquals("00:00.0", WorkbenchStatusText.duration(0))
        assertEquals("00:00.9", WorkbenchStatusText.duration(999))
        assertEquals("01:00.0", WorkbenchStatusText.duration(60_000))
        assertEquals("10:05.4", WorkbenchStatusText.duration(605_400))
        // 负数（时钟回拨/初值）不能打印成 "-1:59.9"
        assertEquals("00:00.0", WorkbenchStatusText.duration(-1_000))
    }
}
