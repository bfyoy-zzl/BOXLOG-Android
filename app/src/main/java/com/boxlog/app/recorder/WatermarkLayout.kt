package com.boxlog.app.recorder

/** 水印左上角的一行文字 */
data class WatermarkLine(val text: String, val primary: Boolean)

/**
 * 水印版面规划结果。
 *
 * [lines] 已经按"真正要画的顺序"排好，关掉某项就直接少一行，
 * 渲染时按下标计算 y 坐标，因此**不会留下空行占位**。
 */
data class WatermarkPlan(val lines: List<WatermarkLine>, val showTime: Boolean) {
    val isEmpty: Boolean get() = lines.isEmpty() && !showTime

    /** 内容指纹：任一开关变化都会改变它，从而触发位图重绘 */
    fun signature(tags: List<String>, timeText: String): String = buildString {
        lines.forEach { append(it.text).append(if (it.primary) '1' else '0').append('|') }
        append('#').append(if (showTime) "T" else "F")
        append('#').append(tags.joinToString(","))
        append('#').append(timeText)
    }
}

/**
 * 水印版面纯逻辑：决定左上角画哪几行、左下角时间戳要不要画。
 *
 * 三个独立开关（工位 / 单号 / 时间）都在这里收口，
 * 这样"关掉后不留空行"这条规则可以被 JVM 单测直接守住。
 */
object WatermarkLayout {

    fun plan(
        waybill: String?,
        stationId: String,
        showWaybill: Boolean,
        showStation: Boolean,
        showTime: Boolean
    ): WatermarkPlan {
        val code = waybill?.trim().orEmpty()
        val station = stationId.trim()
        val hasCode = showWaybill && code.isNotEmpty()
        val lines = buildList {
            if (hasCode) add(WatermarkLine(code, primary = true))
            // 只显示工位时，工位就顶到第一行并用主字号，避免"小字孤零零挂在上面"
            if (showStation && station.isNotEmpty()) {
                add(WatermarkLine(station, primary = !hasCode))
            }
        }
        return WatermarkPlan(lines = lines, showTime = showTime)
    }
}
