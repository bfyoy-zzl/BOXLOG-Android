package com.boxlog.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 语义化版本号比较：GitHub tag 形如 `v1.0.1`，本地版本形如 `1.0.0` */
class VersionComparatorTest {

    @Test
    fun testTagPrefixIsIgnored() {
        assertTrue(VersionComparator.isNewer("v1.0.1", "1.0.0"))
        assertEquals(0, VersionComparator.compare("v1.0.0", "1.0.0"))
        assertEquals(0, VersionComparator.compare("V1.0.0", "v1.0.0"))
    }

    @Test
    fun testNumericSegmentsNotLexicographic() {
        assertTrue("1.0.10 必须大于 1.0.9", VersionComparator.isNewer("1.0.10", "1.0.9"))
        assertTrue(VersionComparator.isNewer("1.10.0", "1.9.9"))
        assertTrue(VersionComparator.isNewer("2.0.0", "1.99.99"))
        assertEquals(-1, VersionComparator.compare("1.0.9", "1.0.10"))
    }

    @Test
    fun testMissingSegmentsAreZero() {
        assertEquals(0, VersionComparator.compare("1.0", "1.0.0"))
        assertEquals(0, VersionComparator.compare("1", "1.0.0"))
        assertTrue(VersionComparator.isNewer("1.0.1", "1.0"))
    }

    @Test
    fun testBuildMetadataAndPrereleaseSuffix() {
        assertEquals(0, VersionComparator.compare("1.2.0+3", "1.2.0"))
        assertEquals(0, VersionComparator.compare("1.2.0-beta1", "1.2.0"))
        assertTrue(VersionComparator.isNewer("1.2.1-rc2", "1.2.0"))
    }

    @Test
    fun testSameOrOlderIsNotNewer() {
        assertFalse(VersionComparator.isNewer("1.0.0", "1.0.0"))
        assertFalse(VersionComparator.isNewer("v0.9.9", "1.0.0"))
    }

    @Test
    fun testDirtyTagDoesNotCrash() {
        assertEquals(0, VersionComparator.compare("", "0"))
        assertTrue(VersionComparator.isNewer("v2.0.0-rc", "1.0.0"))
        assertEquals(0, VersionComparator.compare("abc", "0.0.0"))
    }

    @Test
    fun testEnabledFlagAndRepoConfig() {
        // 已正式启用：启动静默检查 + 设置页更新入口
        assertTrue(UpdateConfig.ENABLED)
        assertEquals("bfyoy-zzl", UpdateConfig.REPO_OWNER)
        assertEquals("BOXLOG-Android", UpdateConfig.REPO_NAME)
        // 公开库匿名访问，绝不把 token 写进版本库
        assertEquals("", UpdateConfig.GITHUB_TOKEN)
        assertTrue(UpdateConfig.apiLatestRelease.endsWith("/releases/latest"))
        assertEquals(
            "https://api.github.com/repos/bfyoy-zzl/BOXLOG-Android/releases/latest",
            UpdateConfig.apiLatestRelease
        )
    }
}
