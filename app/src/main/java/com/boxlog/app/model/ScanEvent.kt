package com.boxlog.app.model

/**
 * 扫码解析结果。
 *
 * 三层过滤漏斗的最终输出只有三种：运单号、指令码、忽略。
 */
sealed interface ScanEvent {

    /** 合法运单号（已标准化为 trim + 大写） */
    data class Waybill(val code: String) : ScanEvent

    /** 工位指令码 */
    data class Command(val type: CommandType) : ScanEvent

    /** 隐私二维码、69 商品码、三段码、协议链接等一律忽略 */
    data object Ignored : ScanEvent
}
