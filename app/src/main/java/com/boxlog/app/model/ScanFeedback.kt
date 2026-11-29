package com.boxlog.app.model

/** 扫码反馈的视觉分类，决定边框闪烁颜色与胶囊底色 */
enum class ScanFeedbackKind {
    /** 运单号 / 保存成功 / 续录：绿色 */
    WAYBILL,

    /** 异常类指令（异常 / 少件 / 破损 / 错发）：琥珀色 */
    ABNORMAL,

    /** 作废码：红色 */
    CANCEL,

    /** 被忽略、提示性信息：中性色 */
    NEUTRAL
}

/**
 * 一次扫码的视觉反馈事件。
 *
 * 与状态机解耦：这里只回答"用户刚刚扫到了什么、值不值得给一次确认"，
 * 具体是否真的开录/打标仍由 [RecordingStateMachine] 决定。
 *
 * 纯数据 + 纯函数，可直接 JVM 单测。
 */
data class ScanFeedback(
    val label: String,
    val kind: ScanFeedbackKind,
    val isCommand: Boolean,
    val timestampMs: Long
) {

    companion object {

        /**
         * 反馈的有效期：超过这个时间就不再补播。
         *
         * 反馈是"刚刚扫到"的一次性事件，`WorkbenchScreen` 切 Tab 回来重新进入组合时
         * 会重跑 `LaunchedEffect`，没有这道校验就会把几秒前的旧提示又弹一遍。
         */
        const val MAX_DISPLAY_AGE_MS = 1_500L

        /** 这条反馈是否还在展示窗口内：切回工作台时用它挡掉几秒前的旧提示 */
        fun isFresh(timestampMs: Long, nowMs: Long): Boolean =
            nowMs - timestampMs <= MAX_DISPLAY_AGE_MS

        /**
         * 按「当前状态 + 识别结果」推导反馈。
         *
         * 返回 null 表示这次扫描不会产生任何动作，也就不打扰用户
         * （例如已录同一单号时又扫到同一个面单、待机时扫到停止码）。
         */
        fun from(
            event: ScanEvent,
            state: AppState,
            currentWaybill: String?,
            elapsedMs: Long,
            minRecordDurationMs: Long,
            nowMs: Long
        ): ScanFeedback? = when (event) {
            is ScanEvent.Waybill -> waybillFeedback(event.code, state, currentWaybill, nowMs)
            is ScanEvent.Command -> commandFeedback(
                event.type,
                state,
                elapsedMs,
                minRecordDurationMs,
                nowMs
            )

            ScanEvent.Ignored -> null
        }

        private fun waybillFeedback(
            code: String,
            state: AppState,
            currentWaybill: String?,
            nowMs: Long
        ): ScanFeedback? = when (state) {
            AppState.WAITING_WAYBILL ->
                ScanFeedback("已开录 · $code", ScanFeedbackKind.WAYBILL, isCommand = false, nowMs)

            AppState.RECORDING -> when {
                // 同一面单被反复扫到：状态机会静默忽略，界面也不该闪"已开录"
                currentWaybill == code -> null
                else -> ScanFeedback(
                    "切换单号 · $code",
                    ScanFeedbackKind.WAYBILL,
                    isCommand = false,
                    nowMs
                )
            }

            else -> null
        }

        private fun commandFeedback(
            type: CommandType,
            state: AppState,
            elapsedMs: Long,
            minRecordDurationMs: Long,
            nowMs: Long
        ): ScanFeedback? = when (type) {
            CommandType.STOP -> when {
                state != AppState.RECORDING -> null
                // 开录保护期内停止码会被状态机忽略，这里如实说明，避免"显示保存成功其实没停"
                elapsedMs < minRecordDurationMs -> ScanFeedback(
                    "已忽略 · 开录保护中",
                    ScanFeedbackKind.NEUTRAL,
                    isCommand = true,
                    nowMs
                )

                else -> ScanFeedback("保存成功", ScanFeedbackKind.WAYBILL, isCommand = true, nowMs)
            }

            CommandType.CANCEL ->
                if (state == AppState.RECORDING) {
                    ScanFeedback("已作废", ScanFeedbackKind.CANCEL, isCommand = true, nowMs)
                } else {
                    null
                }

            CommandType.APPEND ->
                if (state == AppState.WAITING_WAYBILL) {
                    ScanFeedback("续录上一单", ScanFeedbackKind.WAYBILL, isCommand = true, nowMs)
                } else {
                    null
                }

            else ->
                if (type.isAbnormalFlag && state == AppState.RECORDING) {
                    ScanFeedback(type.announceText, ScanFeedbackKind.ABNORMAL, isCommand = true, nowMs)
                } else {
                    null
                }
        }
    }
}
