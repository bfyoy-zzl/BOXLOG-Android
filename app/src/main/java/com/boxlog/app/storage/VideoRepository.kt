package com.boxlog.app.storage

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.content.FileProvider
import com.boxlog.app.model.RecordingRecord
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地视频仓储：检索、扫码反查、按天自动清理、系统分享。
 */
class VideoRepository(
    private val context: Context,
    private val rootDir: File,
    private val bookmarkStore: BookmarkJsonStore = BookmarkJsonStore()
) {

    data class Item(
        val record: RecordingRecord,
        val videoFile: File,
        val bookmarkFile: File?
    ) {
        val hasAbnormal: Boolean get() = record.hasAbnormalTags
    }

    /** 全量扫描（按开始时间倒序） */
    fun listAll(): List<Item> {
        val dayDirs = rootDir.listFiles { file -> file.isDirectory } ?: return emptyList()
        val items = mutableListOf<Item>()
        for (dir in dayDirs) {
            val videos = dir.listFiles { file -> file.isFile && file.name.endsWith(".mp4") }
                ?: continue
            for (video in videos) {
                if (video.name.startsWith(".")) continue
                items += toItem(video)
            }
        }
        return items.sortedByDescending { it.record.startedAtEpochMs }
    }

    fun search(
        query: String = "",
        onlyAbnormal: Boolean = false,
        onlyToday: Boolean = false
    ): List<Item> {
        val trimmed = query.trim().uppercase()
        val today = SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(Date())
        return listAll().filter { item ->
            val matchQuery = trimmed.isEmpty() ||
                item.record.waybill.uppercase().contains(trimmed) ||
                item.record.waybill.takeLast(4).contains(trimmed)
            val matchAbnormal = !onlyAbnormal || item.hasAbnormal
            val matchToday = !onlyToday ||
                FileNamingHelper.dayFolderName(item.record.startedAtEpochMs) == today
            matchQuery && matchAbnormal && matchToday
        }
    }

    /** 扫码反查：返回该单号的所有分段（含续录） */
    fun findByWaybill(waybill: String): List<Item> {
        val normalized = waybill.trim().uppercase()
        if (normalized.isEmpty()) return emptyList()
        return listAll().filter { it.record.waybill.equals(normalized, ignoreCase = true) }
    }

    /**
     * 今日统计：当日目录下的视频总数 与 带异常标签的数量。
     *
     * 只扫当天目录 + 读同名 json，不解析视频，工作台每秒刷新也不会有负担。
     */
    fun todayStats(nowMs: Long = System.currentTimeMillis()): Pair<Int, Int> =
        TodayStats.compute(
            rootDir = rootDir,
            todayKey = FileNamingHelper.dayFolderName(nowMs),
            bookmarkStore = bookmarkStore
        )

    fun delete(item: Item): Boolean {
        val videoRemoved = runCatching {
            !item.videoFile.exists() || item.videoFile.delete()
        }.getOrDefault(false)
        if (!videoRemoved) return false
        runCatching { item.bookmarkFile?.delete() }
        return true
    }

    /** 按保留天数清理，异常视频可选择永远保留 */
    fun cleanupExpired(retentionDays: Int, protectAbnormal: Boolean): Int {
        if (retentionDays <= 0) return 0
        val expireBefore = System.currentTimeMillis() - retentionDays * 24L * 60L * 60L * 1000L
        var deleted = 0
        for (item in listAll()) {
            if (item.record.startedAtEpochMs >= expireBefore) continue
            if (protectAbnormal && item.hasAbnormal) continue
            if (delete(item)) deleted++
        }
        return deleted
    }

    fun playbackUri(item: Item): Uri = FileProvider.getUriForFile(
        context,
        "${context.packageName}.fileprovider",
        item.videoFile
    )

    fun shareIntent(item: Item): Intent {
        val uri = playbackUri(item)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, item.record.waybill)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(intent, "分享录像 ${item.record.waybill}")
    }

    fun playIntent(item: Item): Intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(playbackUri(item), "video/mp4")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** 视频 + 同名 json 组装成记录；缺失 json 时按文件名兜底推导 */
    private fun toItem(video: File): Item {
        val jsonFile = FileNamingHelper.bookmarkFileFor(video)
        if (jsonFile.exists()) {
            val record = runCatching { bookmarkStore.read(jsonFile) }.getOrNull()
            if (record != null) {
                val durationSec = record.durationSec.takeIf { it > 0 } ?: readDurationSec(video)
                return Item(
                    record.copy(
                        videoFile = video.name,
                        durationSec = durationSec,
                        endedAtEpochMs = record.startedAtEpochMs + durationSec * 1000L
                    ),
                    video,
                    jsonFile
                )
            }
        }
        return Item(fallbackRecord(video), video, null)
    }

    private fun fallbackRecord(video: File): RecordingRecord {
        val parsed = FileNamingHelper.parseVideoFileName(video.name)
        val startedAt = runCatching {
            val day = video.parentFile?.name ?: ""
            SimpleDateFormat("yyyyMMddHHmmss", Locale.CHINA)
                .parse("$day${parsed.timeStamp}")?.time
        }.getOrNull() ?: video.lastModified()
        val durationSec = readDurationSec(video)
        return RecordingRecord(
            waybill = parsed.waybill,
            stationId = "",
            videoFile = video.name,
            startedAtEpochMs = startedAt,
            durationSec = durationSec,
            trimTailMs = 0,
            tags = parsed.tags,
            bookmarks = emptyList(),
            sequence = parsed.sequence
        )
    }

    private fun readDurationSec(video: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(video.absolutePath)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            if (durationMs > 0L) ((durationMs + 500L) / 1000L).toInt().coerceAtLeast(1) else 0
        } catch (_: Throwable) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }
}
