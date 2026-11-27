package com.boxlog.app.model

/**
 * 7 个工位指令码协议。
 *
 * 所有指令码均为 QR_CODE 通道专用，内容以 `BOXLOG:CMD:` 开头，解析前统一 trim + 大写。
 */
enum class CommandType(
    /** 完整二维码内容 */
    val code: String,
    /** 归档文件名后缀（异常类指令才有），同时作为角标与书签标签 */
    val tagSuffix: String?,
    /** 触发后的语音播报文本 */
    val announceText: String,
    /** 是否为异常类指令（默认仅打标签不停录） */
    val isAbnormalFlag: Boolean = false
) {
    STOP(
        code = "BOXLOG:CMD:STOP",
        tagSuffix = null,
        announceText = "保存成功"
    ),
    FLAG_ABNORMAL(
        code = "BOXLOG:CMD:FLAG:ABNORMAL",
        tagSuffix = "异常",
        announceText = "已标记异常",
        isAbnormalFlag = true
    ),
    FLAG_MISSING(
        code = "BOXLOG:CMD:FLAG:MISSING",
        tagSuffix = "少件",
        announceText = "已标记少件",
        isAbnormalFlag = true
    ),
    FLAG_DAMAGED(
        code = "BOXLOG:CMD:FLAG:DAMAGED",
        tagSuffix = "破损",
        announceText = "已标记破损",
        isAbnormalFlag = true
    ),
    FLAG_WRONG(
        code = "BOXLOG:CMD:FLAG:WRONG",
        tagSuffix = "错发",
        announceText = "已标记错发",
        isAbnormalFlag = true
    ),
    APPEND(
        code = "BOXLOG:CMD:APPEND",
        tagSuffix = null,
        announceText = "续录上一单，开始录像"
    ),
    CANCEL(
        code = "BOXLOG:CMD:CANCEL",
        tagSuffix = null,
        announceText = "已作废，请重新扫描"
    );

    companion object {
        const val PREFIX = "BOXLOG:CMD:"

        private val BY_CODE: Map<String, CommandType> =
            entries.associateBy { it.code }

        /** 按标准化后的文本解析指令码，非指令码返回 null */
        fun fromNormalized(normalized: String): CommandType? = BY_CODE[normalized]

        /** 是否为 BOXLOG 指令码前缀 */
        fun hasCommandPrefix(normalized: String): Boolean = normalized.startsWith(PREFIX)
    }
}
