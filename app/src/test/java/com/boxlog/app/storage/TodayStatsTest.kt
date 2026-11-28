package com.boxlog.app.storage

import com.boxlog.app.model.RecordingRecord
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 今日统计：只扫当日目录，异常判定以书签 JSON 为准、缺失时回落到文件名后缀。
 */
class TodayStatsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val store = BookmarkJsonStore()
    private val todayKey = "20261128"

    @Test
    fun testCountsTodayVideosAndAbnormalOnes() {
        val root = tmp.newFolder("BoxLog")
        val day = File(root, todayKey).apply { mkdirs() }

        // 1) 有书签 JSON，标签为破损
        val abnormalVideo = File(day, "SF1000000000001_120000.mp4").apply { writeBytes(ByteArray(16)) }
        store.writeBesideVideo(
            abnormalVideo,
            record(waybill = "SF1000000000001", videoName = abnormalVideo.name, tags = listOf("破损"))
        )

        // 2) 正常单，无 JSON
        File(day, "SF1000000000002_120100.mp4").writeBytes(ByteArray(16))

        // 3) 无 JSON，但文件名带异常后缀（JSON 写失败时的兜底）
        File(day, "SF1000000000003_120200_异常.mp4").writeBytes(ByteArray(16))

        // 4) 临时文件不能算一单
        File(day, ".SF1000000000004_120300.tmp.mp4").writeBytes(ByteArray(8))

        val (total, abnormal) = TodayStats.compute(root, todayKey, store)
        assertEquals(3, total)
        assertEquals(2, abnormal)
    }

    @Test
    fun testMissingDayDirectoryReturnsZero() {
        val root = tmp.newFolder("BoxLog")
        assertEquals(0 to 0, TodayStats.compute(root, todayKey, store))
    }

    @Test
    fun testOtherDaysAreNotCounted() {
        val root = tmp.newFolder("BoxLog")
        val day = File(root, todayKey).apply { mkdirs() }
        File(day, "SF1000000000005_090000.mp4").writeBytes(ByteArray(16))
        File(root, "20261127").apply { mkdirs() }
            .resolve("SF1000000000006_090000.mp4").writeBytes(ByteArray(16))

        val (total, abnormal) = TodayStats.compute(root, todayKey, store)
        assertEquals(1, total)
        assertEquals(0, abnormal)
    }

    private fun record(waybill: String, videoName: String, tags: List<String>) = RecordingRecord(
        waybill = waybill,
        stationId = "工位01",
        videoFile = videoName,
        startedAtEpochMs = 1_763_000_000_000L,
        durationSec = 12,
        trimTailMs = 2000L,
        tags = tags,
        bookmarks = emptyList()
    )
}
