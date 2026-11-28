package com.boxlog.app.state

import com.boxlog.app.model.AppState
import com.boxlog.app.model.Bookmark
import com.boxlog.app.model.CommandType
import com.boxlog.app.model.RecordingSnapshot
import com.boxlog.app.model.SessionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 9.2 状态机与防误触必测用例。
 */
class RecordingStateMachineTest {

    private class FakeClock(var now: Long = 1_000_000L) : MonotonicClock {
        override fun nowMs(): Long = now
        fun advance(ms: Long) {
            now += ms
        }
    }

    private class SinkRecorder : RecordingSink {
        val states = mutableListOf<AppState>()
        val started = mutableListOf<RecordingSnapshot>()
        val finished = mutableListOf<RecordingSnapshot>()
        val tags = mutableListOf<String>()
        val bookmarks = mutableListOf<Bookmark>()
        val announcements = mutableListOf<String>()

        override fun onStateChanged(state: AppState) {
            states.add(state)
        }

        override fun onRecordingStarted(snapshot: RecordingSnapshot) {
            started.add(snapshot)
        }

        override fun onRecordingFinished(snapshot: RecordingSnapshot) {
            finished.add(snapshot)
        }

        override fun onTagAdded(label: String, bookmark: Bookmark) {
            tags.add(label)
            bookmarks.add(bookmark)
        }

        override fun onAnnounce(text: String) {
            announcements.add(text)
        }
    }

    private val clock = FakeClock()
    private val sink = SinkRecorder()

    private fun machine(config: SessionConfig = SessionConfig.DEFAULT) =
        RecordingStateMachine(configProvider = { config }, clock = clock, sink = sink)

    private fun RecordingStateMachine.startRecording(waybill: String = "SF1012345678901") {
        startWork()
        onWaybill(waybill)
    }

    @Test
    fun testStartWork_entersWaitingWaybill() {
        val sm = machine()
        assertTrue(sm.startWork())
        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertTrue(sink.announcements.any { it.contains("开始工作") })
    }

    @Test
    fun testSameWaybillDuringRecording_isIgnored() {
        val sm = machine()
        sm.startRecording()
        clock.advance(5_000)

        sm.onWaybill("SF1012345678901")

        assertEquals(AppState.RECORDING, sm.state)
        assertTrue("同单不应触发保存", sink.finished.isEmpty())
        assertEquals(1, sink.started.size)
    }

    @Test
    fun testNewWaybillDuringRecording_switchesSeamlessly() {
        val sm = machine()
        sm.startRecording("SF1012345678901")
        clock.advance(4_000)

        sm.onWaybill("YT7312345678901")

        assertEquals(AppState.RECORDING, sm.state)
        assertEquals("YT7312345678901", sm.currentWaybill)
        assertEquals(1, sink.finished.size)
        assertEquals("SF1012345678901", sink.finished.first().waybill)
        assertTrue(sink.finished.first().trimTail)
        assertEquals(2, sink.started.size)
    }

    @Test
    fun testStopWithin3Seconds_isIgnored() {
        val sm = machine()
        sm.startRecording()

        clock.advance(2_500)
        sm.onCommand(CommandType.STOP)

        assertEquals(AppState.RECORDING, sm.state)
        assertTrue(sink.finished.isEmpty())

        clock.advance(600) // 累计 3100ms
        sm.onCommand(CommandType.STOP)

        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertEquals(1, sink.finished.size)
        assertTrue(sink.finished.first().trimTail)
        assertTrue(sink.announcements.contains("保存成功"))
    }

    @Test
    fun testCancelWithin3Seconds_isAllowed() {
        val sm = machine()
        sm.startRecording()

        clock.advance(1_000)
        sm.onCommand(CommandType.CANCEL)

        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertEquals(1, sink.finished.size)
        assertTrue("作废必须删除临时文件", sink.finished.first().discard)
        assertNull("作废不更新上一单", sm.lastWaybill)
        assertTrue(sink.announcements.contains("已作废，请重新扫描"))
    }

    @Test
    fun testAbnormalFlags_defaultKeepRecordingAndStackTags() {
        val sm = machine()
        sm.startRecording()

        clock.advance(5_000)
        sm.onCommand(CommandType.FLAG_DAMAGED)
        assertEquals(AppState.RECORDING, sm.state)
        assertEquals(listOf("破损"), sm.currentTags)

        clock.advance(1_000)
        sm.onCommand(CommandType.FLAG_MISSING)
        assertEquals(AppState.RECORDING, sm.state)
        assertEquals(listOf("破损", "少件"), sm.currentTags)

        // 同标签 3 秒内重复扫被冷却忽略
        clock.advance(1_000)
        sm.onCommand(CommandType.FLAG_DAMAGED)

        assertEquals(listOf("破损", "少件"), sm.currentTags)
        assertEquals(2, sink.bookmarks.size)
        assertEquals(listOf("破损", "少件"), sink.bookmarks.map { it.label })
        assertEquals(listOf(5, 6), sink.bookmarks.map { it.offsetSec })
        assertTrue(sink.finished.isEmpty())
    }

    @Test
    fun testAbnormalFlags_sameLabelAfterCooldown_keepsSingleTagWithNewBookmark() {
        val sm = machine()
        sm.startRecording()

        clock.advance(5_000)
        sm.onCommand(CommandType.FLAG_DAMAGED)
        clock.advance(3_500)
        sm.onCommand(CommandType.FLAG_DAMAGED)

        assertEquals(listOf("破损"), sm.currentTags)
        assertEquals(2, sink.bookmarks.size)
        assertEquals(listOf(5, 8), sink.bookmarks.map { it.offsetSec })
    }

    @Test
    fun testAbnormalFlags_autoStopWhenConfigEnabled() {
        val sm = machine(SessionConfig.DEFAULT.copy(autoStopOnAbnormal = true))
        sm.startRecording()
        clock.advance(4_000)

        sm.onCommand(CommandType.FLAG_DAMAGED)

        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertEquals(1, sink.finished.size)
        assertEquals(listOf("破损"), sink.finished.first().tags)
        assertTrue(sink.finished.first().trimTail)
    }

    @Test
    fun testAppendCommand_reusesLastWaybillWithin30Min() {
        val sm = machine()
        sm.startRecording("SF1012345678901")
        clock.advance(5_000)
        sm.onCommand(CommandType.STOP)
        assertEquals(AppState.WAITING_WAYBILL, sm.state)

        clock.advance(10 * 60 * 1000L)
        sm.onCommand(CommandType.APPEND)

        assertEquals(AppState.RECORDING, sm.state)
        assertEquals("SF1012345678901", sm.currentWaybill)
        assertEquals("续录第二段", 2, sm.currentSequence)
        assertEquals(2, sink.started.size)
        assertEquals(2, sink.started.last().sequence)
        assertTrue(sink.announcements.contains("续录上一单，开始录像"))

        // 31 分钟后 APPEND 全部失效
        clock.advance(4_000)
        sm.onCommand(CommandType.STOP)
        clock.advance(31 * 60 * 1000L)
        val startedBefore = sink.started.size
        sm.onCommand(CommandType.APPEND)

        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertEquals(startedBefore, sink.started.size)
        assertTrue(sink.announcements.contains("无历史单号，请扫描面单"))
    }

    @Test
    fun testAppendCommand_withoutHistory_repeatedScanIsCooledDown() {
        val sm = machine()
        sm.startWork()

        sm.onCommand(CommandType.APPEND)
        val count = sink.announcements.count { it == "无历史单号，请扫描面单" }
        sm.onCommand(CommandType.APPEND)

        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertTrue(sink.started.isEmpty())
        assertEquals(1, count)
        assertEquals(1, sink.announcements.count { it == "无历史单号，请扫描面单" })
    }

    @Test
    fun testSequenceIncrements_onRepeatedSameWaybill() {
        val sm = machine()
        sm.startRecording("SF1012345678901")
        clock.advance(4_000)
        sm.onCommand(CommandType.STOP)

        sm.onWaybill("SF1012345678901")
        assertEquals(2, sm.currentSequence)
    }

    @Test
    fun testInterrupt_savesWithoutTrimming_andHalts() {
        val sm = machine()
        sm.startRecording()
        clock.advance(8_000)

        sm.onRecordingInterrupted("存储空间不足", fatal = true)

        assertEquals(AppState.ERROR_HALTED, sm.state)
        assertEquals(1, sink.finished.size)
        assertFalse("中断封存必须保留全部已落盘内容", sink.finished.first().trimTail)
    }

    // ------------------------------------------------ 手动「结束录制」入口

    @Test
    fun testManualStop_withinOneSecond_stillSavesWithoutTrimming() {
        val sm = machine()
        sm.startRecording()

        // 3 秒防误扫只对扫码 STOP 生效；手动按钮握在手里，1 秒内也必须能存
        clock.advance(1_000)
        val saved = sm.manualStopRecording()

        assertTrue("1 秒内手动结束必须真正保存", saved)
        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertEquals(1, sink.finished.size)
        assertFalse(
            "手动结束默认不截尾，末尾细节不能被裁掉",
            sink.finished.first().trimTail
        )
        assertEquals(1_000L, sink.finished.first().durationMs)
        assertTrue(sink.announcements.contains("保存成功"))
    }

    @Test
    fun testManualStop_returnsToWaitingForNextWaybill() {
        val sm = machine()
        sm.startRecording("SF1012345678901")
        clock.advance(4_000)

        sm.manualStopRecording()

        // 状态 C → 状态 B：按钮组要立刻变回「停止工作 / 无单先录 / 手动录单」
        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertNull(sm.currentWaybill)
        assertEquals("SF1012345678901", sm.lastWaybill)

        // 回到等待扫码后应能直接扫下一单
        sm.onWaybill("YT7312345678901")
        assertEquals(AppState.RECORDING, sm.state)
        assertEquals("YT7312345678901", sm.currentWaybill)
    }

    @Test
    fun testManualStop_keepsTagsAndBookmarks() {
        val sm = machine()
        sm.startRecording()

        clock.advance(2_000)
        sm.onCommand(CommandType.FLAG_DAMAGED)
        clock.advance(1_000)

        sm.manualStopRecording()

        val snapshot = sink.finished.single()
        assertEquals(listOf("破损"), snapshot.tags)
        assertEquals(listOf("破损"), snapshot.bookmarks.map { it.label })
        assertFalse(snapshot.trimTail)
        assertFalse("手动结束不是作废，不能删文件", snapshot.discard)
    }

    @Test
    fun testManualStop_whenNotRecording_isNoOp() {
        val sm = machine()

        assertFalse("待机时手动结束应当无效", sm.manualStopRecording())
        assertEquals(AppState.IDLE_STOPPED, sm.state)
        assertTrue(sink.finished.isEmpty())

        sm.startWork()
        assertFalse("等待扫码时手动结束应当无效", sm.manualStopRecording())
        assertEquals(AppState.WAITING_WAYBILL, sm.state)
        assertTrue(sink.finished.isEmpty())
    }

    @Test
    fun testPauseWork_whileRecording_savesAndStops() {
        val sm = machine()
        sm.startRecording()
        clock.advance(4_000)

        sm.pauseWork()

        assertEquals(AppState.IDLE_STOPPED, sm.state)
        assertEquals(1, sink.finished.size)
    }
}
