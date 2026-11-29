package com.boxlog.app.audio

/**
 * 播报文本 → 预置语音的映射表。
 *
 * 纯 Kotlin、不碰 Android，所以能直接 JVM 单测。两条规则：
 * 1. **精确命中**优先，覆盖语音文件本身的短文案；
 * 2. 状态机里的句子比语音文件长（如「已作废，请重新扫描」），用**前缀**兜底，
 *    按前缀长度从长到短匹配，避免「续录上一单，开始录像」被「开始录像」抢走。
 *
 * 没有命中就返回 `null`，交给系统 TTS 念原文——临时性的动态提示仍能出声。
 */
object VoiceScript {

    /** 归一化时允许出现在句尾、但不影响语义的标点 */
    private const val TRAILING_PUNCTUATION = "。．.!！?？,，、;；:： "

    private val EXACT: Map<String, VoicePrompt> = mapOf(
        "开始工作，请扫描面单" to VoicePrompt.START_WORK,
        "开始录像" to VoicePrompt.START_RECORD,
        "保存成功" to VoicePrompt.SAVE_SUCCESS,
        "已标记异常" to VoicePrompt.FLAG_ABNORMAL,
        "已标记少件" to VoicePrompt.FLAG_MISSING,
        "已标记破损" to VoicePrompt.FLAG_DAMAGED,
        "已标记错发" to VoicePrompt.FLAG_WRONG,
        "续录上一单" to VoicePrompt.APPEND_RECORD,
        "已作废" to VoicePrompt.CANCEL_RECORD,
        "无历史单号" to VoicePrompt.NO_HISTORY,
        "录像已中断，请检查" to VoicePrompt.WARNING,
        "已暂停工作" to VoicePrompt.PAUSE_WORK
    )

    /** 长句兜底：按前缀长度降序，保证更具体的规则先命中 */
    private val PREFIX: List<Pair<String, VoicePrompt>> = listOf(
        "开始工作" to VoicePrompt.START_WORK,
        "录像已中断" to VoicePrompt.WARNING,
        "无历史单号" to VoicePrompt.NO_HISTORY,
        "续录上一单" to VoicePrompt.APPEND_RECORD,
        "已标记异常" to VoicePrompt.FLAG_ABNORMAL,
        "已标记少件" to VoicePrompt.FLAG_MISSING,
        "已标记破损" to VoicePrompt.FLAG_DAMAGED,
        "已标记错发" to VoicePrompt.FLAG_WRONG,
        "保存成功" to VoicePrompt.SAVE_SUCCESS,
        "开始录像" to VoicePrompt.START_RECORD,
        "已作废" to VoicePrompt.CANCEL_RECORD,
        "已暂停工作" to VoicePrompt.PAUSE_WORK
    ).sortedByDescending { it.first.length }

    /** 命中预置语音返回对应 Key，未命中返回 null（调用方转 TTS 兜底） */
    fun match(text: String): VoicePrompt? {
        val message = normalize(text)
        if (message.isEmpty()) return null
        EXACT[message]?.let { return it }
        return PREFIX.firstOrNull { message.startsWith(it.first) }?.second
    }

    /** 去掉首尾空白与句尾标点，避免「保存成功。」这类细微差异漏掉预置语音 */
    internal fun normalize(text: String): String = text.trim().trimEnd { it in TRAILING_PUNCTUATION }
}
