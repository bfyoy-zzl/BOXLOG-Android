package com.boxlog.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 扫码视觉反馈：只描述"扫到了什么"，且文案必须与状态机真实动作对得上。
 */
class ScanFeedbackTest {

    private val now = 1_763_000_000_000L

    private fun feedback(
        event: ScanEvent,
        state: AppState,
        currentWaybill: String? = null,
        elapsedMs: Long = 0L,
        minDurationMs: Long = 3000L
    ) = ScanFeedback.from(event, state, currentWaybill, elapsedMs, minDurationMs, now)

    @Test
    fun testWaybillStartsRecordingWithGreenFeedback() {
        val fb = feedback(ScanEvent.Waybill("SF1012345678901"), AppState.WAITING_WAYBILL)
        assertEquals("已开录 · SF1012345678901", fb?.label)
        assertEquals(ScanFeedbackKind.WAYBILL, fb?.kind)
        assertEquals(false, fb?.isCommand)
        assertEquals(now, fb?.timestampMs)
    }

    @Test
    fun testSameWaybillWhileRecordingIsSilent() {
        assertNull(
            "同一面单被反复扫到不该再闪一次",
            feedback(
                ScanEvent.Waybill("SF1012345678901"),
                AppState.RECORDING,
                currentWaybill = "SF1012345678901"
            )
        )
    }

    @Test
    fun testDifferentWaybillWhileRecordingAnnouncesSwitch() {
        val fb = feedback(
            ScanEvent.Waybill("SF2000000000002"),
            AppState.RECORDING,
            currentWaybill = "SF1012345678901"
        )
        assertEquals("切换单号 · SF2000000000002", fb?.label)
        assertEquals(ScanFeedbackKind.WAYBILL, fb?.kind)
    }

    @Test
    fun testAbnormalFlagsUseAmber() {
        val fb = feedback(ScanEvent.Command(CommandType.FLAG_DAMAGED), AppState.RECORDING)
        assertEquals("已标记破损", fb?.label)
        assertEquals(ScanFeedbackKind.ABNORMAL, fb?.kind)
        assertEquals(true, fb?.isCommand)
    }

    @Test
    fun testCancelUsesRed() {
        val fb = feedback(ScanEvent.Command(CommandType.CANCEL), AppState.RECORDING)
        assertEquals("已作废", fb?.label)
        assertEquals(ScanFeedbackKind.CANCEL, fb?.kind)
    }

    @Test
    fun testStopInsideGuardIsExplainedNotCelebrated() {
        // 开录 3 秒内停止码会被状态机忽略，界面不能显示"保存成功"
        val fb = feedback(
            ScanEvent.Command(CommandType.STOP),
            AppState.RECORDING,
            elapsedMs = 1_200L,
            minDurationMs = 3000L
        )
        assertEquals("已忽略 · 开录保护中", fb?.label)
        assertEquals(ScanFeedbackKind.NEUTRAL, fb?.kind)
    }

    @Test
    fun testStopAfterGuardReportsSaved() {
        val fb = feedback(
            ScanEvent.Command(CommandType.STOP),
            AppState.RECORDING,
            elapsedMs = 8_000L,
            minDurationMs = 3000L
        )
        assertEquals("保存成功", fb?.label)
        assertEquals(ScanFeedbackKind.WAYBILL, fb?.kind)
    }

    @Test
    fun testCommandsOutsideRecordingAreSilent() {
        assertNull(feedback(ScanEvent.Command(CommandType.STOP), AppState.IDLE_STOPPED))
        assertNull(feedback(ScanEvent.Command(CommandType.FLAG_ABNORMAL), AppState.WAITING_WAYBILL))
        assertNull(feedback(ScanEvent.Command(CommandType.CANCEL), AppState.WAITING_WAYBILL))
        assertNull(feedback(ScanEvent.Command(CommandType.APPEND), AppState.RECORDING))
    }

    @Test
    fun testAppendInWaitingStateAnnouncesResume() {
        val fb = feedback(ScanEvent.Command(CommandType.APPEND), AppState.WAITING_WAYBILL)
        assertEquals("续录上一单", fb?.label)
        assertEquals(ScanFeedbackKind.WAYBILL, fb?.kind)
    }

    @Test
    fun testIgnoredEventNeverProducesFeedback() {
        assertNull(feedback(ScanEvent.Ignored, AppState.WAITING_WAYBILL))
    }

    /** 切 Tab 回来时旧反馈必须被挡掉，否则「已开录 · 单号」会重弹一次 */
    @Test
    fun testFreshnessWindow() {
        val now = 1_000_000L
        assertTrue(ScanFeedback.isFresh(now, now))
        assertTrue(ScanFeedback.isFresh(now - 500L, now))
        assertTrue(ScanFeedback.isFresh(now - ScanFeedback.MAX_DISPLAY_AGE_MS, now))
        assertFalse(ScanFeedback.isFresh(now - ScanFeedback.MAX_DISPLAY_AGE_MS - 1L, now))
        assertFalse(ScanFeedback.isFresh(now - 60_000L, now))
        // 时钟回拨（未来时间戳）不该把提示挡掉
        assertTrue(ScanFeedback.isFresh(now + 200L, now))
    }
}
