package com.boxlog.app.update

import java.util.Locale

/** GitHub Release 里解析出的更新信息 */
data class UpdateInfo(
    val version: String,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long,
    val publishedAt: String = ""
) {
    /** 供界面展示的包体大小，例如 `45.2 MB` */
    val sizeText: String get() = UpdateFormat.bytes(sizeBytes)
}

/** 一次检查的结果。区分「已最新」和「仓库还没发版」，才能给出准确文案。 */
sealed interface UpdateCheck {

    /** 有新版本可装 */
    data class Found(val info: UpdateInfo) : UpdateCheck

    /** 已是最新（含同版本） */
    data object UpToDate : UpdateCheck

    /** 仓库还没有发布任何 release（HTTP 404） */
    data object NoRelease : UpdateCheck

    /** 有 release，但没有挂 `.apk` 附件 */
    data object NoApk : UpdateCheck

    /** 自动检查关闭 / 还在 24 小时冷却内，本次什么都没做 */
    data object Skipped : UpdateCheck
}

/** 纯格式化工具：不依赖 Android，可直接单测 */
object UpdateFormat {

    fun bytes(value: Long): String = when {
        value <= 0L -> "大小未知"
        value < 1024L -> "$value B"
        value < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", value / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", value / (1024.0 * 1024.0))
    }

    /** `18.4 MB / 45.2 MB (41%)` */
    fun progress(downloaded: Long, total: Long, percent: Int): String =
        if (total <= 0L) {
            "${bytes(downloaded)} (${percent.coerceIn(0, 100)}%)"
        } else {
            "${bytes(downloaded)} / ${bytes(total)} (${percent.coerceIn(0, 100)}%)"
        }

    /** 把 ISO8601 的 `2026-11-28T06:12:33Z` 压成 `2026-11-28`，取不到就返回空串 */
    fun dateOnly(iso: String): String {
        val raw = iso.trim()
        if (raw.length < 10) return ""
        val head = raw.take(10)
        return if (head[4] == '-' && head[7] == '-') head else ""
    }

    /** 上次检查时间：刚刚 / N 分钟前 / N 小时前 / N 天前 / 从未检查 */
    fun lastCheck(atMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (atMs <= 0L) return "从未检查"
        val minutes = (nowMs - atMs).coerceAtLeast(0L) / 60_000L
        return when {
            minutes < 1L -> "刚刚"
            minutes < 60L -> "$minutes 分钟前"
            minutes < 24L * 60L -> "${minutes / 60L} 小时前"
            else -> "${minutes / (24L * 60L)} 天前"
        }
    }
}
