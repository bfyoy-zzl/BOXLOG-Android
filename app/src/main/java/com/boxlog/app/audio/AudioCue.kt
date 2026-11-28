package com.boxlog.app.audio

/**
 * 极速音效模式下的一次提示音类型。
 *
 * 只做语义分类，不碰 Android API —— 具体用 ToneGenerator 的哪种音由
 * [VoiceAnnouncer] 决定，这样分类逻辑可以 JVM 单测。
 */
enum class AudioCue {
    /** 开始录像 / 续录：清脆单短音 */
    START,

    /** 保存成功：双短音 */
    SUCCESS,

    /** 标记异常 / 少件 / 破损 / 错发：低沉提示音 */
    ABNORMAL,

    /** 作废 / 致命硬件告警：双长警示音 */
    WARNING,

    /** 无明确语义（开始工作、暂停等）：轻提示 */
    NEUTRAL;

    companion object {

        /**
         * 由播报文本反推音型。
         *
         * 顺序很重要："已标记异常" 里同时有"标记"和"异常"，必须先把
         * 作废/中断这类**警示**挑出去，再判断打标，否则异常标签会被播成警报音。
         */
        fun forMessage(text: String): AudioCue {
            val message = text.trim()
            if (message.isEmpty()) return NEUTRAL
            return when {
                WARNING_WORDS.any { message.contains(it) } -> WARNING
                message.contains("保存") -> SUCCESS
                message.contains("标记") -> ABNORMAL
                message.contains("开始") || message.contains("续录") -> START
                else -> NEUTRAL
            }
        }

        private val WARNING_WORDS = listOf("作废", "中断", "失败", "不足", "致命")
    }
}
