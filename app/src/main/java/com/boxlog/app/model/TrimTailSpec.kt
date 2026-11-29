package com.boxlog.app.model

import java.util.Locale
import kotlin.math.roundToLong

/**
 * 「保存截尾时长」的档位、吸附与文案（纯逻辑，可直接 JVM 单测）。
 *
 * 取值范围 `0..3000ms`，按 500ms 一档，共 7 档：
 * `0 / 0.5 / 1.0 / 1.5 / 2.0 / 2.5 / 3.0 秒`。
 * `0` 表示**不截尾**：收到停止信号时把队列里的帧全部写完，末尾画面一帧不丢。
 */
object TrimTailSpec {

    /** 全部合法档位（毫秒），首档 0 = 不截尾 */
    val LEVELS_MS: List<Long> =
        (SessionConfig.MIN_TRIM_TAIL_MS..SessionConfig.MAX_TRIM_TAIL_MS step SessionConfig.TRIM_TAIL_STEP_MS)
            .toList()

    /** Compose `Slider.steps`：端点数减 2（端点是 0 和 3000 本身） */
    val SLIDER_STEPS: Int = (LEVELS_MS.size - 2).coerceAtLeast(0)

    /** 是否真的会丢弃尾部画面 */
    fun isTrimming(ms: Long): Boolean = ms > 0L

    /**
     * 吸附到最近的档位：滑块的浮点值可能落在 499.9999 这种位置，
     * 直接 `toLong()` 会变成 499 而掉出档位，必须按档宽四舍五入。
     */
    fun snap(ms: Long): Long {
        val step = SessionConfig.TRIM_TAIL_STEP_MS
        val clamped = ms.coerceIn(SessionConfig.MIN_TRIM_TAIL_MS, SessionConfig.MAX_TRIM_TAIL_MS)
        val snapped = ((clamped + step / 2) / step) * step
        return snapped.coerceIn(SessionConfig.MIN_TRIM_TAIL_MS, SessionConfig.MAX_TRIM_TAIL_MS)
    }

    /** 滑块浮点值 → 档位毫秒 */
    fun snap(value: Float): Long =
        if (value.isNaN()) SessionConfig.DEFAULT.trimTailMs else snap(value.roundToLong())

    /**
     * 展示文案：0 档要明确写出「不截尾」，否则用户以为 0 秒是异常值；
     * 其余保持一位小数（`2.0 秒`），与滑块档距一致。
     */
    fun label(ms: Long): String = if (ms <= 0L) {
        "0 秒（不截尾）"
    } else {
        String.format(Locale.CHINA, "%.1f 秒", ms / 1000.0)
    }
}
