package com.boxlog.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 弹窗状态 -> 按钮语义 / 进度文案 的纯逻辑 */
class UpdateUiStateTest {

    private val info = UpdateInfo(
        version = "v1.1.0",
        notes = "修复",
        apkUrl = "https://x/app.apk",
        sizeBytes = 47_358_754L
    )

    @Test
    fun testIdleStateAsksDownload() {
        assertEquals(UpdateAction.Download, UpdateUiState().primaryAction)
        assertFalse(UpdateUiState().dialogVisible)
    }

    @Test
    fun testAvailableShowsDialog() {
        val state = UpdateUiState(available = info)
        assertTrue(state.dialogVisible)
        assertEquals(UpdateAction.Download, state.primaryAction)
    }

    @Test
    fun testDismissedHidesDialogButKeepsVersion() {
        val state = UpdateUiState(available = info, dialogDismissed = true)
        assertFalse("点过稍后就不再自动弹", state.dialogVisible)
        assertEquals("但版本信息要留着，设置页还能继续", info, state.available)
    }

    @Test
    fun testDownloadingAsksCancel() {
        assertEquals(
            UpdateAction.CancelDownload,
            UpdateUiState(available = info, downloading = true, progress = 41).primaryAction
        )
    }

    @Test
    fun testErrorAsksRetry() {
        assertEquals(
            UpdateAction.Retry,
            UpdateUiState(available = info, error = "下载不完整").primaryAction
        )
    }

    @Test
    fun testReadyAsksInstall() {
        assertEquals(
            UpdateAction.Install,
            UpdateUiState(available = info, readyApk = File("app.apk")).primaryAction
        )
    }

    @Test
    fun testReadyWithoutPermissionAsksToOpenSettings() {
        // 已下好但系统没给权限：先引导去开启，返回后不用重新下载
        assertEquals(
            UpdateAction.OpenPermission,
            UpdateUiState(
                available = info,
                readyApk = File("app.apk"),
                needsInstallPermission = true
            ).primaryAction
        )
    }

    @Test
    fun testProgressTextShowsBytesAndPercent() {
        val state = UpdateUiState(
            downloadedBytes = 18L * 1024 * 1024 + 400 * 1024,
            totalBytes = 47_358_754L,
            progress = 41
        )
        assertEquals("18.4 MB / 45.2 MB (41%)", state.progressText)
    }

    @Test
    fun testProgressTextWhenTotalUnknown() {
        val state = UpdateUiState(downloadedBytes = 1024L, totalBytes = 0L, progress = 0)
        assertEquals("1 KB (0%)", state.progressText)
    }

    @Test
    fun testFormatBytes() {
        assertEquals("大小未知", UpdateFormat.bytes(0))
        assertEquals("512 B", UpdateFormat.bytes(512))
        assertEquals("2 KB", UpdateFormat.bytes(2048))
        assertEquals("45.2 MB", UpdateFormat.bytes(47_358_754L))
    }

    @Test
    fun testDateOnlyRejectsGarbage() {
        assertEquals("2026-11-28", UpdateFormat.dateOnly("2026-11-28T06:12:33Z"))
        assertEquals("", UpdateFormat.dateOnly(""))
        assertEquals("", UpdateFormat.dateOnly("昨天"))
        assertEquals("", UpdateFormat.dateOnly("2026/11/28"))
    }

    @Test
    fun testLastCheckText() {
        val now = 1_800_000_000_000L
        assertEquals("从未检查", UpdateFormat.lastCheck(0L, now))
        assertEquals("刚刚", UpdateFormat.lastCheck(now - 30_000L, now))
        assertEquals("5 分钟前", UpdateFormat.lastCheck(now - 5 * 60_000L, now))
        assertEquals("3 小时前", UpdateFormat.lastCheck(now - 3 * 3_600_000L, now))
        assertEquals("2 天前", UpdateFormat.lastCheck(now - 2 * 86_400_000L, now))
        // 时钟回拨不能出现"-3 小时前"
        assertEquals("刚刚", UpdateFormat.lastCheck(now + 60_000L, now))
    }
}
