package com.boxlog.app.scanner

import com.boxlog.app.model.CommandType
import com.boxlog.app.model.ScanEvent
import com.boxlog.app.model.SessionConfig

/** 与 ML Kit 解耦的码制枚举，保证过滤逻辑 100% 可在 JVM 单元测试 */
enum class BarcodeFormatKind {
    QR_CODE,
    CODE_128,
    CODE_39,
    OTHER
}

/**
 * 三层过滤漏斗：码制白名单 -> 黑名单拦截 -> 运单白名单放行。
 *
 * 纯 Kotlin 实现，无 Android 依赖，便于全量单元测试。
 */
class BarcodeFilterEngine(
    private val configProvider: () -> SessionConfig = { SessionConfig.DEFAULT }
) {

    fun normalize(rawValue: String): String = rawValue.trim().uppercase()

    /**
     * @param rawValue 扫码原始内容
     * @param format 码制（已由 ML Kit 限定为 CODE_128 / CODE_39 / QR_CODE）
     */
    fun classify(rawValue: String, format: BarcodeFormatKind): ScanEvent {
        val normalized = normalize(rawValue)
        if (normalized.isEmpty()) return ScanEvent.Ignored

        return when (format) {
            // 第一层：指令码专用通道，仅认 BOXLOG:CMD: 前缀
            BarcodeFormatKind.QR_CODE ->
                CommandType.fromNormalized(normalized)
                    ?.let { ScanEvent.Command(it) }
                    ?: ScanEvent.Ignored

            // 第二层：运单号通道
            BarcodeFormatKind.CODE_128,
            BarcodeFormatKind.CODE_39 -> classifyWaybill(normalized)

            // 其它码制一律不认（SDK 侧已白名单限定，此处兜底）
            BarcodeFormatKind.OTHER -> ScanEvent.Ignored
        }
    }

    private fun classifyWaybill(normalized: String): ScanEvent {
        // 黑名单：协议头
        if (PROTOCOL_HEADER.containsMatchIn(normalized)) return ScanEvent.Ignored
        // 黑名单：69 开头 13 位商品条码
        if (PRODUCT_69.matches(normalized)) return ScanEvent.Ignored
        // 黑名单：三段码 / 含分隔符
        if (SEPARATOR.containsMatchIn(normalized)) return ScanEvent.Ignored
        // 黑名单：非法长度
        if (normalized.length < MIN_LENGTH || normalized.length > MAX_LENGTH) return ScanEvent.Ignored

        val loose = configProvider().looseWaybillMode
        val accepted = if (loose) {
            LOOSE_WAYBILL.matches(normalized)
        } else {
            STRICT_WAYBILL_PATTERNS.any { it.matches(normalized) }
        }
        return if (accepted) ScanEvent.Waybill(normalized) else ScanEvent.Ignored
    }

    companion object {
        const val MIN_LENGTH = 10
        const val MAX_LENGTH = 24

        private val PROTOCOL_HEADER =
            Regex("^(https?://|www\\.|weixin://)", RegexOption.IGNORE_CASE)

        private val PRODUCT_69 = Regex("^69\\d{11}$")

        private val SEPARATOR = Regex("[-_\\s]")

        /** 严格模式：主流快递单号格式 */
        val STRICT_WAYBILL_PATTERNS: List<Regex> = listOf(
            Regex("^SF\\d{12,13}$"),                 // 顺丰
            Regex("^YT\\d{13}$"),                    // 圆通
            Regex("^JT\\d{13}$"),                    // 极兔
            Regex("^JD[A-Z0-9]{11,13}$"),            // 京东
            Regex("^DP[A-Z]?\\d{11,13}$"),           // 德邦
            Regex("^[A-Z]{2}\\d{9}CN$"),             // 邮政 / EMS
            Regex("^(?:CN|DN|KY)\\d{11,14}$"),       // 菜鸟 / 丹鸟 / 跨越
            Regex("^(?!69\\d{11}$)\\d{12,16}$")      // 纯数字兜底
        )

        /** 宽松模式：小众 / 海外仓单号 */
        val LOOSE_WAYBILL = Regex("^(?!69\\d{11}$)[A-Z0-9]{10,20}$")
    }
}
