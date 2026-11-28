package com.boxlog.app.state

import com.boxlog.app.model.AppState
import com.boxlog.app.model.Bookmark
import com.boxlog.app.model.CommandType
import com.boxlog.app.model.RecordingSnapshot
import com.boxlog.app.model.ScanEvent
import com.boxlog.app.model.SessionConfig

/**
 * 核心状态机：防抖、3 秒开录保护、指令冷却、30 分钟续录过期、异常打标。
 *
 * 严格遵循规范 3.2 的状态转移约束表，不依赖 Android 框架，便于注入假时钟做单元测试。
 */
class RecordingStateMachine(
    private val configProvider: () -> SessionConfig = { SessionConfig.DEFAULT },
    private val clock: MonotonicClock = SystemUptimeClock,
    private val sink: RecordingSink = RecordingSink.NO_OP
) {

    private class MutableSession(
        val waybill: String,
        val sequence: Int,
        val startedAtMs: Long
    ) {
        val tags = mutableListOf<String>()
        val bookmarks = mutableListOf<Bookmark>()
    }

    var state: AppState = AppState.IDLE_STOPPED
        private set

    private var current: MutableSession? = null

    /** 上一单（续录码的唯一依据） */
    var lastWaybill: String? = null
        private set
    private var lastEndedAtMs: Long = 0L

    /** 每个单号已保存的段数，用于生成 `_02`、`_03` 序号 */
    private val sequenceCounters = mutableMapOf<String, Int>()

    /** 每个指令码最近一次生效时间（冷却判定） */
    private val lastTriggeredAt = mutableMapOf<CommandType, Long>()

    private val config: SessionConfig get() = configProvider()

    val currentWaybill: String? get() = current?.waybill
    val currentSequence: Int get() = current?.sequence ?: 0
    val currentTags: List<String> get() = current?.tags?.toList() ?: emptyList()
    val isRecording: Boolean get() = state == AppState.RECORDING

    /** 当前单已录时长（毫秒） */
    fun currentElapsedMs(): Long {
        val session = current ?: return 0L
        return (clock.nowMs() - session.startedAtMs).coerceAtLeast(0L)
    }

    /** 最近一单结束距今毫秒，无历史单返回 null */
    fun msSinceLastEnded(): Long? =
        if (lastWaybill == null) null else clock.nowMs() - lastEndedAtMs

    // ---------------------------------------------------------------- 工作模式

    /** 点击“开始工作” */
    fun startWork(): Boolean {
        if (state == AppState.RECORDING) return false
        if (state == AppState.WAITING_WAYBILL) return true
        transitionTo(AppState.WAITING_WAYBILL)
        sink.onAnnounce("开始工作，请在镜头下扫描面单")
        return true
    }

    /** 点击“暂停工作”：录制中则安全封存后回到待机 */
    fun pauseWork() {
        if (state == AppState.RECORDING) {
            finishCurrent(trimTail = true, announce = null)
        }
        current = null
        transitionTo(AppState.IDLE_STOPPED)
        sink.onAnnounce("已暂停工作")
    }

    /**
     * 底部「结束录制」按钮：手动保存本单，回到等待扫码。
     *
     * 与扫码 [CommandType.STOP] 的三点区别：
     * - **不截尾**（`trimTail = false`）：手动结束是人看过画面的判断，末尾往往正是要看的关键动作；
     * - **不受 `minRecordDurationMs`（3 秒防误扫）限制**：按钮握在手里，1 秒内也能存；
     * - 不参与指令冷却，连点也不会被吞。
     *
     * @return 是否真的保存了（不在录制中返回 false）
     */
    fun manualStopRecording(): Boolean {
        if (state != AppState.RECORDING) return false
        if (current == null) return false
        finishCurrent(trimTail = false, announce = CommandType.STOP.announceText)
        return true
    }

    // ---------------------------------------------------------------- 扫码入口

    fun onScan(event: ScanEvent) {
        when (event) {
            is ScanEvent.Waybill -> onWaybill(event.code)
            is ScanEvent.Command -> onCommand(event.type)
            ScanEvent.Ignored -> Unit
        }
    }

    /** 运单号处理 */
    fun onWaybill(code: String) {
        val normalized = code.trim().uppercase()
        if (normalized.isEmpty()) return
        when (state) {
            AppState.WAITING_WAYBILL -> startRecording(normalized, append = false)

            AppState.RECORDING -> {
                val session = current ?: return
                // 同单号重复扫描：静默忽略，防止翻转包裹误切单
                if (session.waybill == normalized) return
                // 合法新运单：先把上一单截尾封包，再无缝开新单
                finishCurrent(trimTail = true, announce = null)
                startRecording(normalized, append = false)
            }

            // 待机 / 致命异常状态不响应运单
            else -> Unit
        }
    }

    /** 指令码处理 */
    fun onCommand(type: CommandType) {
        if (isCoolingDown(type)) return

        when (type) {
            CommandType.STOP -> handleStop()
            CommandType.CANCEL -> handleCancel()
            CommandType.APPEND -> handleAppend()
            else -> if (type.isAbnormalFlag) handleAbnormalFlag(type)
        }
    }

    /** 来电 / 退后台 / 空间不足等中断 */
    fun onRecordingInterrupted(reason: String, fatal: Boolean = false) {
        if (state == AppState.RECORDING) {
            // 中断时不做截尾，已落盘内容全部封存，绝不丢片
            finishCurrent(trimTail = false, announce = null)
        }
        current = null
        transitionTo(if (fatal) AppState.ERROR_HALTED else AppState.IDLE_STOPPED)
        sink.onAnnounce("录像已中断，请检查")
    }

    /** 从致命异常恢复 */
    fun resetFromError() {
        if (state == AppState.ERROR_HALTED) {
            transitionTo(AppState.IDLE_STOPPED)
        }
    }

    // ---------------------------------------------------------------- 指令实现

    private fun handleStop() {
        val session = current ?: return
        val elapsed = clock.nowMs() - session.startedAtMs
        // 开录 3 秒内忽略 STOP，防手滑误扫；不消耗冷却
        if (elapsed < config.minRecordDurationMs) return
        markTriggered(CommandType.STOP)
        finishCurrent(trimTail = true, announce = CommandType.STOP.announceText)
    }

    private fun handleCancel() {
        if (state != AppState.RECORDING) return
        val session = current ?: return
        markTriggered(CommandType.CANCEL)
        val snapshot = buildSnapshot(session, discard = true, trimTail = false)
        current = null
        transitionTo(AppState.WAITING_WAYBILL)
        sink.onRecordingFinished(snapshot)
        sink.onAnnounce(CommandType.CANCEL.announceText)
    }

    private fun handleAppend() {
        if (state != AppState.WAITING_WAYBILL) return
        markTriggered(CommandType.APPEND)
        val previous = lastWaybill
        val withinWindow = previous != null &&
            clock.nowMs() - lastEndedAtMs <= config.appendExpireMs
        if (previous != null && withinWindow) {
            startRecording(previous, append = true)
        } else {
            sink.onAnnounce("无历史单号，请扫描面单")
        }
    }

    private fun handleAbnormalFlag(type: CommandType) {
        if (state != AppState.RECORDING) return
        val session = current ?: return
        val label = type.tagSuffix ?: return
        markTriggered(type)

        val offsetSec = ((clock.nowMs() - session.startedAtMs) / 1000L).toInt().coerceAtLeast(0)
        if (session.tags.none { it == label }) {
            session.tags.add(label)
        }
        val bookmark = Bookmark(code = type.code, label = label, offsetSec = offsetSec)
        if (session.bookmarks.none { it.code == bookmark.code && it.offsetSec == offsetSec }) {
            session.bookmarks.add(bookmark)
        }
        sink.onTagAdded(label, bookmark)
        sink.onAnnounce(type.announceText)

        // 默认只打标签不停录；仅当工位显式开启 autoStopOnAbnormal 才截尾保存
        if (config.autoStopOnAbnormal) {
            finishCurrent(trimTail = true, announce = null)
        }
    }

    // ---------------------------------------------------------------- 内部工具

    private fun startRecording(waybill: String, append: Boolean) {
        val nextSequence = (sequenceCounters[waybill] ?: 0) + 1
        val session = MutableSession(waybill, nextSequence, clock.nowMs())
        current = session
        transitionTo(AppState.RECORDING)
        sink.onRecordingStarted(buildSnapshot(session, trimTail = true))
        sink.onAnnounce(
            if (append) CommandType.APPEND.announceText else "开始录像"
        )
    }

    private fun finishCurrent(trimTail: Boolean, announce: String?) {
        val session = current ?: return
        val now = clock.nowMs()
        val snapshot = buildSnapshot(session, discard = false, trimTail = trimTail, nowMs = now)
        sequenceCounters[session.waybill] = session.sequence
        lastWaybill = session.waybill
        lastEndedAtMs = now
        current = null
        transitionTo(AppState.WAITING_WAYBILL)
        sink.onRecordingFinished(snapshot)
        announce?.let(sink::onAnnounce)
    }

    private fun buildSnapshot(
        session: MutableSession,
        trimTail: Boolean,
        discard: Boolean = false,
        nowMs: Long = clock.nowMs()
    ): RecordingSnapshot = RecordingSnapshot(
        waybill = session.waybill,
        sequence = session.sequence,
        startedAtElapsedMs = session.startedAtMs,
        durationMs = (nowMs - session.startedAtMs).coerceAtLeast(0L),
        tags = session.tags.toList(),
        bookmarks = session.bookmarks.toList(),
        trimTail = trimTail,
        discard = discard
    )

    private fun transitionTo(next: AppState) {
        if (state == next) return
        state = next
        sink.onStateChanged(next)
    }

    private fun isCoolingDown(type: CommandType): Boolean {
        val cooldown = config.commandCooldownMs
        if (cooldown <= 0L) return false
        val last = lastTriggeredAt[type] ?: return false
        return clock.nowMs() - last < cooldown
    }

    private fun markTriggered(type: CommandType) {
        lastTriggeredAt[type] = clock.nowMs()
    }
}
