package com.boxlog.app.storage

import com.boxlog.app.model.Bookmark
import com.boxlog.app.model.RecordingRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 9.4 归档命名与书签 JSON 必测用例。
 */
class FileNamingAndBookmarkTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun epochAt(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    @Test
    fun testNormalFileName() {
        val epoch = epochAt(2026, 11, 26, 14, 30, 22)
        assertEquals(
            "SF1012345678901_143022.mp4",
            FileNamingHelper.buildFileName("SF1012345678901", epoch, sequence = 1, zone = zone)
        )
    }

    @Test
    fun testAppendFileName_usesTwoDigitSequence() {
        val epoch = epochAt(2026, 11, 26, 14, 35, 10)
        assertEquals(
            "SF1012345678901_143510_02.mp4",
            FileNamingHelper.buildFileName("SF1012345678901", epoch, sequence = 2, zone = zone)
        )
        assertEquals(
            "SF1012345678901_144010_03.mp4",
            FileNamingHelper.buildFileName(
                "SF1012345678901",
                epochAt(2026, 11, 26, 14, 40, 10),
                sequence = 3,
                zone = zone
            )
        )
    }

    @Test
    fun testAbnormalTagsAppendedInTriggerOrder() {
        val epoch = epochAt(2026, 11, 26, 15, 12, 5)
        assertEquals(
            "YT7312345678901_151205_破损_少件.mp4",
            FileNamingHelper.buildFileName(
                "YT7312345678901",
                epoch,
                sequence = 1,
                tags = listOf("破损", "少件"),
                zone = zone
            )
        )
    }

    @Test
    fun testTempFileName_isHiddenAndMarkedTmp() {
        val epoch = epochAt(2026, 11, 26, 14, 30, 22)
        assertEquals(
            ".SF1012345678901_143022.tmp.mp4",
            FileNamingHelper.buildTempFileName("SF1012345678901", epoch, zone)
        )
    }

    @Test
    fun testDayFolder_andResolvedPaths() {
        val epoch = epochAt(2026, 11, 26, 14, 30, 22)
        val root = File("/tmp/BoxLog")
        assertEquals("20261126", FileNamingHelper.dayFolderName(epoch, zone))
        assertEquals(
            File(root, "20261126").path,
            FileNamingHelper.dayFolder(root, epoch, zone).path
        )
        assertEquals(
            File(File(root, "20261126"), "SF1012345678901_143022.mp4").path,
            FileNamingHelper.buildVideoFile(root, "SF1012345678901", epoch, zone = zone).path
        )
    }

    @Test
    fun testFileNameParsing_restoresSequenceAndTags() {
        val parsed = FileNamingHelper.parseVideoFileName("YT7312345678901_151205_03_破损_少件.mp4")
        assertEquals("YT7312345678901", parsed.waybill)
        assertEquals("151205", parsed.timeStamp)
        assertEquals(3, parsed.sequence)
        assertEquals(listOf("破损", "少件"), parsed.tags)
    }

    @Test
    fun testBookmarkJson_matchesSchemaExactly() {
        val record = RecordingRecord(
            waybill = "YT7312345678901",
            stationId = "工位01",
            videoFile = "YT7312345678901_151205_破损_少件.mp4",
            startedAtEpochMs = 1_795_588_325_000L,
            durationSec = 58,
            trimTailMs = 2_000L,
            tags = listOf("破损", "少件"),
            bookmarks = listOf(
                Bookmark("BOXLOG:CMD:FLAG:DAMAGED", "破损", 14),
                Bookmark("BOXLOG:CMD:FLAG:MISSING", "少件", 37)
            )
        )
        val store = BookmarkJsonStore()
        val json = store.toJson(record)

        @Suppress("UNCHECKED_CAST")
        val root = MiniJson.parse(json) as Map<String, Any?>
        assertEquals(
            listOf(
                "waybill", "stationId", "videoFile", "startedAtEpochMs",
                "durationSec", "trimTailMs", "tags", "bookmarks", "sequence", "endedAtEpochMs"
            ),
            root.keys.toList()
        )
        assertEquals("YT7312345678901", root["waybill"])
        assertEquals("工位01", root["stationId"])
        assertEquals("YT7312345678901_151205_破损_少件.mp4", root["videoFile"])
        assertEquals(1_795_588_325_000L, root["startedAtEpochMs"] as Long)
        assertEquals(58L, root["durationSec"] as Long)
        assertEquals(2_000L, root["trimTailMs"] as Long)
        assertEquals(listOf("破损", "少件"), root["tags"])
        assertEquals(1L, root["sequence"])
        assertEquals(record.endedAtEpochMs, root["endedAtEpochMs"])

        @Suppress("UNCHECKED_CAST")
        val bookmarks = root["bookmarks"] as List<Map<String, Any?>>
        assertEquals(2, bookmarks.size)
        assertEquals(
            listOf("code", "label", "offsetSec"),
            bookmarks.first().keys.toList()
        )
        assertEquals("BOXLOG:CMD:FLAG:DAMAGED", bookmarks[0]["code"])
        assertEquals("破损", bookmarks[0]["label"])
        assertEquals(14L, bookmarks[0]["offsetSec"] as Long)

        // 反序列化字段完全一致
        val restored = store.fromJson(json)
        assertEquals(record.waybill, restored.waybill)
        assertEquals(record.stationId, restored.stationId)
        assertEquals(record.videoFile, restored.videoFile)
        assertEquals(record.startedAtEpochMs, restored.startedAtEpochMs)
        assertEquals(record.durationSec, restored.durationSec)
        assertEquals(record.trimTailMs, restored.trimTailMs)
        assertEquals(record.tags, restored.tags)
        assertEquals(record.bookmarks, restored.bookmarks)
        assertEquals(record.sequence, restored.sequence)
        assertEquals(record.endedAtEpochMs, restored.endedAtEpochMs)
    }

    @Test
    fun testBookmarkJson_roundTripThroughFile() {
        val dir = File(System.getProperty("java.io.tmpdir"), "boxlog_test_${System.nanoTime()}")
        val videoFile = File(dir, "SF1012345678901_143022.mp4")
        val record = RecordingRecord(
            waybill = "SF1012345678901",
            stationId = "工位01",
            videoFile = videoFile.name,
            startedAtEpochMs = 1_795_588_325_000L,
            durationSec = 12,
            trimTailMs = 2_000L,
            tags = listOf("少件"),
            bookmarks = listOf(Bookmark("BOXLOG:CMD:FLAG:MISSING", "少件", 5))
        )
        val store = BookmarkJsonStore()
        val jsonFile = store.writeBesideVideo(videoFile, record)

        assertEquals("SF1012345678901_143022.json", jsonFile.name)
        assertTrue(jsonFile.exists())
        assertEquals(record, store.read(jsonFile))
        dir.deleteRecursively()
    }
}
