package com.boxlog.app.storage

import com.boxlog.app.model.Bookmark
import com.boxlog.app.model.RecordingRecord
import java.io.File

/**
 * 异常书签 JSON 读写（与视频同名同目录）。
 *
 * 字段顺序与规范 6.2 的 Schema 完全一致，多余字段一律不写入。
 */
class BookmarkJsonStore {

    fun toJson(record: RecordingRecord): String {
        val map = linkedMapOf<String, Any?>(
            "waybill" to record.waybill,
            "stationId" to record.stationId,
            "videoFile" to record.videoFile,
            "startedAtEpochMs" to record.startedAtEpochMs,
            "durationSec" to record.durationSec,
            "trimTailMs" to record.trimTailMs,
            "tags" to record.tags,
            "bookmarks" to record.bookmarks.map { bookmark ->
                linkedMapOf<String, Any?>(
                    "code" to bookmark.code,
                    "label" to bookmark.label,
                    "offsetSec" to bookmark.offsetSec
                )
            },
            "sequence" to record.sequence,
            "endedAtEpochMs" to record.endedAtEpochMs
        )
        return MiniJson.stringify(map)
    }

    @Suppress("UNCHECKED_CAST")
    fun fromJson(json: String): RecordingRecord {
        val root = MiniJson.parse(json) as? Map<String, Any?>
            ?: error("书签 JSON 根节点不是对象")
        val bookmarkList = (root["bookmarks"] as? List<Any?>).orEmpty().mapNotNull { item ->
            val map = item as? Map<String, Any?> ?: return@mapNotNull null
            Bookmark(
                code = map["code"] as? String ?: return@mapNotNull null,
                label = map["label"] as? String ?: "",
                offsetSec = (map["offsetSec"] as? Number)?.toInt() ?: 0
            )
        }
        val videoFile = root["videoFile"] as? String ?: ""
        val parsedName = FileNamingHelper.parseVideoFileName(videoFile)
        val startedAt = (root["startedAtEpochMs"] as? Number)?.toLong() ?: 0L
        val durationSec = (root["durationSec"] as? Number)?.toInt() ?: 0
        return RecordingRecord(
            waybill = root["waybill"] as? String ?: parsedName.waybill,
            stationId = root["stationId"] as? String ?: "",
            videoFile = videoFile,
            startedAtEpochMs = startedAt,
            durationSec = durationSec,
            trimTailMs = (root["trimTailMs"] as? Number)?.toLong() ?: 0L,
            tags = (root["tags"] as? List<Any?>).orEmpty().mapNotNull { it as? String },
            bookmarks = bookmarkList,
            sequence = (root["sequence"] as? Number)?.toInt() ?: parsedName.sequence,
            endedAtEpochMs = (root["endedAtEpochMs"] as? Number)?.toLong()
                ?: startedAt + durationSec * 1000L
        )
    }

    fun write(file: File, record: RecordingRecord) {
        file.parentFile?.mkdirs()
        file.writeText(toJson(record), Charsets.UTF_8)
    }

    fun read(file: File): RecordingRecord = fromJson(file.readText(Charsets.UTF_8))

    /** 写入视频同名 `.json`，返回书签文件 */
    fun writeBesideVideo(videoFile: File, record: RecordingRecord): File {
        val jsonFile = FileNamingHelper.bookmarkFileFor(videoFile)
        write(jsonFile, record)
        return jsonFile
    }
}
