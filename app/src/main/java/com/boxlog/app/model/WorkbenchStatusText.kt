package com.boxlog.app.model

/**
 * 工作台顶部状态条的副标题排版（纯逻辑，可 JVM 单测）。
 *
 * 工位名允许为空：清空后既不能出现前导 `·`，也不能留下空的一节，
 * 否则状态条会变成" · 00:12.3"这种残破样子。
 */
object WorkbenchStatusText {

    private const val SEPARATOR = " · "

    /** 时长文案：`mm:ss.S`（十分之一秒） */
    fun duration(ms: Long): String {
        val safe = if (ms < 0) 0L else ms
        val totalSec = safe / 1000
        val minutes = totalSec / 60
        val seconds = totalSec % 60
        val tenth = (safe % 1000) / 100
        return "%02d:%02d.%d".format(minutes, seconds, tenth)
    }

    /**
     * 副标题：`工位01 · 00:12.3 · 第 2 段`
     *
     * 工位为空时省略该节与分隔符；段号 <= 1 时省略最后一段。
     */
    fun subtitle(stationId: String, elapsedMs: Long, sequence: Int): String {
        val parts = ArrayList<String>(3)
        val station = stationId.trim()
        if (station.isNotEmpty()) parts.add(station)
        parts.add(duration(elapsedMs))
        if (sequence > 1) parts.add("第 $sequence 段")
        return parts.joinToString(SEPARATOR)
    }
}
