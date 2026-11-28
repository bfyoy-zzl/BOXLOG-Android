package com.boxlog.app.storage

import java.io.File

/**
 * 今日录像计数（总单数 / 带异常标签的单数）。
 *
 * 只做文件遍历 + 读取同名 `.json` 书签，不解析视频时长，
 * 因此既能在工作台每秒刷新时保持轻量，也能在 JVM 单测里用临时目录直接验证。
 */
object TodayStats {

    fun compute(rootDir: File, todayKey: String, bookmarkStore: BookmarkJsonStore): Pair<Int, Int> {
        val dayDir = File(rootDir, todayKey)
        val videos = dayDir.listFiles { file ->
            file.isFile && file.name.endsWith(".mp4") && !file.name.startsWith(".")
        } ?: return 0 to 0

        var total = 0
        var abnormal = 0
        for (video in videos) {
            total++
            if (tagsOf(video, bookmarkStore).isNotEmpty()) abnormal++
        }
        return total to abnormal
    }

    /**
     * 优先读书签 JSON（权威），缺失时回落到文件名里的标签后缀。
     * 这样即使 JSON 写入失败，异常单也不会被统计成正常单。
     */
    private fun tagsOf(video: File, bookmarkStore: BookmarkJsonStore): List<String> {
        val json = FileNamingHelper.bookmarkFileFor(video)
        if (json.exists()) {
            val record = runCatching { bookmarkStore.read(json) }.getOrNull()
            if (record != null) return record.tags
        }
        return FileNamingHelper.parseVideoFileName(video.name).tags
    }
}
