package com.boxlog.app.storage

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 规范目录与文件名生成器。
 *
 * - 目录：`Movies/BoxLog/YYYYMMDD/`
 * - 正常首单：`SF1012345678901_143022.mp4`
 * - 续录第二段：`SF1012345678901_143510_02.mp4`
 * - 多异常标签：`YT7312345678901_151205_破损_少件.mp4`
 * - 录制中临时文件：`.SF1012345678901_143022.tmp.mp4`
 */
object FileNamingHelper {

    const val VIDEO_EXTENSION = ".mp4"
    const val BOOKMARK_EXTENSION = ".json"
    const val ROOT_FOLDER = "BoxLog"

    private val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("HHmmss")
    private val VIDEO_NAME_PATTERN = Regex("^(.+)_(\\d{6})(?:_(\\d{2,}))?(.*)$")

    data class ParsedVideoName(
        val waybill: String,
        val timeStamp: String,
        val sequence: Int,
        val tags: List<String>
    )

    fun parseVideoFileName(fileName: String): ParsedVideoName {
        val stem = fileName.removeSuffix(VIDEO_EXTENSION)
        val match = VIDEO_NAME_PATTERN.find(stem)
        if (match == null) {
            return ParsedVideoName(stem.substringBefore('_'), "", 1, emptyList())
        }
        val suffix = match.groupValues[4]
        return ParsedVideoName(
            waybill = match.groupValues[1],
            timeStamp = match.groupValues[2],
            sequence = match.groupValues[3].toIntOrNull() ?: 1,
            tags = suffix.split('_').map { it.trim() }.filter { it.isNotEmpty() }
        )
    }

    /** `20261126` */
    fun dayFolderName(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        DAY_FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** `143022` */
    fun timeStamp(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        TIME_FORMAT.format(Instant.ofEpochMilli(epochMs).atZone(zone))

    /** 去除文件名非法字符，保留字母数字（单号本身仅含 A-Z0-9） */
    fun sanitize(raw: String): String {
        val sb = StringBuilder()
        for (c in raw.trim()) {
            if (c.isLetterOrDigit()) sb.append(c) else sb.append('_')
        }
        return sb.toString().replace(Regex("_{2,}"), "_").trim('_')
    }

    /**
     * 生成正式文件名。
     *
     * @param sequence 同单第几段，1 = 首段（不加序号后缀）
     * @param tags 异常标签，按触发顺序排列
     */
    fun buildFileName(
        waybill: String,
        epochMs: Long,
        sequence: Int = 1,
        tags: List<String> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault()
    ): String {
        val sb = StringBuilder()
        sb.append(sanitize(waybill)).append('_').append(timeStamp(epochMs, zone))
        if (sequence > 1) sb.append('_').append(sequence.toString().padStart(2, '0'))
        tags.map { sanitize(it) }.filter { it.isNotEmpty() }
            .forEach { sb.append('_').append(it) }
        sb.append(VIDEO_EXTENSION)
        return sb.toString()
    }

    /** 录制中的临时文件名（隐藏文件 + `.tmp.mp4`，异常中断也易识别清理） */
    fun buildTempFileName(
        waybill: String,
        epochMs: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): String = ".${sanitize(waybill)}_${timeStamp(epochMs, zone)}.tmp$VIDEO_EXTENSION"

    /** `Movies/BoxLog/YYYYMMDD/` */
    fun dayFolder(rootDir: File, epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): File =
        File(rootDir, dayFolderName(epochMs, zone))

    fun buildVideoFile(
        rootDir: File,
        waybill: String,
        epochMs: Long,
        sequence: Int = 1,
        tags: List<String> = emptyList(),
        zone: ZoneId = ZoneId.systemDefault()
    ): File = File(
        dayFolder(rootDir, epochMs, zone),
        buildFileName(waybill, epochMs, sequence, tags, zone)
    )

    fun buildTempFile(
        rootDir: File,
        waybill: String,
        epochMs: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): File = File(dayFolder(rootDir, epochMs, zone), buildTempFileName(waybill, epochMs, zone))

    /** 同名 `.json` 书签文件 */
    fun bookmarkFileFor(videoFile: File): File =
        File(videoFile.parentFile, videoFile.name.substringBeforeLast('.') + BOOKMARK_EXTENSION)

    fun bookmarkFileName(videoFileName: String): String =
        videoFileName.substringBeforeLast('.') + BOOKMARK_EXTENSION
}
