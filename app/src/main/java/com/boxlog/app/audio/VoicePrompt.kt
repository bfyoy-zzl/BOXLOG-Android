package com.boxlog.app.audio

/**
 * 预置离线语音。
 *
 * 每一条对应 `res/raw/` 下同名的 mp3：开机就 [android.media.SoundPool] 载入内存，
 * 命中后直接播放，不再走 TTS 的排队与合成，因此没有 4~5 秒的等待。
 */
enum class VoicePrompt(val assetName: String) {
    /** 开始工作，请扫描面单 */
    START_WORK("voice_start_work"),

    /** 开始录像 */
    START_RECORD("voice_start_record"),

    /** 保存成功 */
    SAVE_SUCCESS("voice_save_success"),

    /** 已标记异常 */
    FLAG_ABNORMAL("voice_flag_abnormal"),

    /** 已标记少件 */
    FLAG_MISSING("voice_flag_missing"),

    /** 已标记破损 */
    FLAG_DAMAGED("voice_flag_damaged"),

    /** 已标记错发 */
    FLAG_WRONG("voice_flag_wrong"),

    /** 续录上一单 */
    APPEND_RECORD("voice_append_record"),

    /** 已作废 */
    CANCEL_RECORD("voice_cancel_record"),

    /** 无历史单号 */
    NO_HISTORY("voice_no_history"),

    /** 录像已中断，请检查 */
    WARNING("voice_warning"),

    /** 已暂停工作 */
    PAUSE_WORK("voice_pause_work")
}
