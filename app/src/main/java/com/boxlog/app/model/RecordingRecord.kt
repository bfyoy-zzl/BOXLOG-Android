package com.boxlog.app.model

/** 单个异常指令落下的秒级书签 */
data class Bookmark(
    val code: String,
    val label: String,
    val offsetSec: Int
)

/**
 * 视频文件 + 异常书签元数据模型，对应同目录同名 `.json` 文件。
 */
data class RecordingRecord(
    val waybill: String,
    val stationId: String,
    val videoFile: String,
    val startedAtEpochMs: Long,
    val durationSec: Int,
    val trimTailMs: Long,
    val tags: List<String>,
    val bookmarks: List<Bookmark>,
    /** 同一单号第几段（1 = 无序号后缀） */
    val sequence: Int = 1,
    /** 录制结束时间（毫秒），用于历史列表排序 */
    val endedAtEpochMs: Long = startedAtEpochMs + durationSec * 1000L
) {
    val hasAbnormalTags: Boolean get() = tags.isNotEmpty()
}
