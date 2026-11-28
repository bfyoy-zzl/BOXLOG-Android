package com.boxlog.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 下载缓存目录的落盘规则：`.part` 命名、残包清理、完整包复用 */
class UpdateCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun testApkFileNameIsSanitized() {
        assertEquals("boxlog-v1.1.0.apk", UpdateConfig.apkFileName("v1.1.0"))
        // tag 里带 `/` 会写到别的目录，必须压成 `-`
        assertEquals("boxlog-1.2.0-evil.apk", UpdateConfig.apkFileName("1.2.0/evil"))
        assertEquals("boxlog-1.0.0.apk", UpdateConfig.apkFileName("  1.0.0  "))
        assertEquals("boxlog-unknown.apk", UpdateConfig.apkFileName(""))
        assertEquals("boxlog-unknown.apk", UpdateConfig.apkFileName("中文版本"))
    }

    @Test
    fun testPartAndApkPaths() {
        val cache = tmp.newFolder("cache")
        val apk = UpdateCache.apkFile(cache, "v1.1.0")
        assertEquals(File(File(cache, "updates"), "boxlog-v1.1.0.apk"), apk)
        assertEquals(
            File(File(cache, "updates"), "boxlog-v1.1.0.apk.part"),
            UpdateCache.partFile(apk)
        )
    }

    @Test
    fun testCleanOthersRemovesOldApksAndParts() {
        val dir = tmp.newFolder("updates")
        val keep = File(dir, "boxlog-v1.1.0.apk").apply { writeText("new") }
        val oldApk = File(dir, "boxlog-v1.0.0.apk").apply { writeText("old") }
        val brokenPart = File(dir, "boxlog-v1.1.0.apk.part").apply { writeText("half") }
        val unrelated = File(dir, "log.txt").apply { writeText("keep me") }

        val removed = UpdateCache.cleanOthers(dir, keep.name)

        assertTrue("至少删掉旧包与残包", removed >= 2)
        assertTrue("当前目标包必须保留", keep.exists())
        assertTrue("旧包要清掉", !oldApk.exists())
        assertTrue("残包要清掉", !brokenPart.exists())
        // 非 apk 文件不归它管
        assertTrue(unrelated.exists())
    }

    @Test
    fun testCleanOthersOnMissingDirIsSafe() {
        assertEquals(0, UpdateCache.cleanOthers(File(tmp.root, "nope"), "x.apk"))
    }

    @Test
    fun testExistingRejectsSizeMismatch() {
        val cache = tmp.newFolder("cache2")
        val dir = UpdateCache.dir(cache).apply { mkdirs() }
        File(dir, UpdateConfig.apkFileName("v1.1.0")).writeText("12345")

        // 声明的字节数和本地不一致 = 上次下载被截断，必须重下
        assertNull(UpdateCache.existing(cache, "v1.1.0", 99L))
        assertNotNull(UpdateCache.existing(cache, "v1.1.0", 5L))
        // 服务端没给 size（0）时，只要文件非空就认
        assertNotNull(UpdateCache.existing(cache, "v1.1.0", 0L))
    }

    @Test
    fun testExistingRejectsEmptyFile() {
        val cache = tmp.newFolder("cache3")
        val dir = UpdateCache.dir(cache).apply { mkdirs() }
        File(dir, UpdateConfig.apkFileName("v1.1.0")).createNewFile()

        assertNull("0 字节的包不能当成下载完成", UpdateCache.existing(cache, "v1.1.0", 0L))
        assertNull(UpdateCache.existing(cache, "v9.9.9", 0L))
    }
}
