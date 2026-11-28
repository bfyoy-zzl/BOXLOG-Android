package com.boxlog.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Release JSON 解析 + 附件挑选 + 主机请求头策略。
 *
 * 全部走纯 JVM（MiniJson），不依赖 `org.json`（本地单测里它是桩实现，会静默返回 null）。
 */
class ReleaseJsonParserTest {

    private fun releaseJson(
        tag: String,
        body: String = "修复若干问题",
        assets: String = """{"name":"BOXLOG-1.1.0-release.apk",
            "browser_download_url":"https://github.com/o/r/releases/download/v1.1.0/app.apk",
            "size":47358754}""",
        publishedAt: String? = "2026-11-28T06:12:33Z"
    ): String = """
        {
          "tag_name": "$tag",
          "name": "BOXLOG $tag",
          "body": "$body",
          "published_at": ${if (publishedAt == null) "null" else "\"$publishedAt\""},
          "assets": [ $assets ]
        }
    """.trimIndent()

    // ------------------------------------------------------------ 基本判定

    @Test
    fun testNewerTagIsFound() {
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0"), "1.0.0")
        assertTrue(result is UpdateCheck.Found)
        val info = (result as UpdateCheck.Found).info
        assertEquals("v1.1.0", info.version)
        assertEquals(47_358_754L, info.sizeBytes)
        assertEquals("修复若干问题", info.notes)
        assertEquals("2026-11-28", UpdateFormat.dateOnly(info.publishedAt))
        assertEquals("45.2 MB", info.sizeText)
    }

    @Test
    fun testSameVersionIsUpToDate() {
        assertEquals(UpdateCheck.UpToDate, ReleaseJsonParser.parse(releaseJson("1.0.0"), "1.0.0"))
        assertEquals(UpdateCheck.UpToDate, ReleaseJsonParser.parse(releaseJson("v1.0.0"), "1.0.0"))
    }

    @Test
    fun testOlderTagIsUpToDate() {
        assertEquals(UpdateCheck.UpToDate, ReleaseJsonParser.parse(releaseJson("v0.9.9"), "1.0.0"))
    }

    @Test
    fun testVersionFromNameWhenTagMissing() {
        val json = """{"name":"v2.0.0","assets":[{"name":"a.apk","browser_download_url":"https://x/a.apk"}]}"""
        val result = ReleaseJsonParser.parse(json, "1.0.0")
        assertEquals("v2.0.0", (result as UpdateCheck.Found).info.version)
    }

    // ------------------------------------------------------------ 附件挑选

    @Test
    fun testNonApkAssetsAreIgnored() {
        val assets = """
            {"name":"notes.txt","browser_download_url":"https://x/notes.txt","size":10},
            {"name":"BOXLOG.apk.sha256","browser_download_url":"https://x/a.sha256","size":64},
            {"name":"BOXLOG-1.1.0.apk","browser_download_url":"https://x/app.apk","size":1000}
        """.trimIndent()
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0", assets = assets), "1.0.0")
        // 只认 .apk，且必须挑到那个真正可下载的
        assertEquals("https://x/app.apk", (result as UpdateCheck.Found).info.apkUrl)
        assertEquals(1000L, result.info.sizeBytes)
    }

    @Test
    fun testNoApkAsset() {
        val assets = """{"name":"notes.txt","browser_download_url":"https://x/notes.txt","size":10}"""
        assertEquals(
            UpdateCheck.NoApk,
            ReleaseJsonParser.parse(releaseJson("v1.1.0", assets = assets), "1.0.0")
        )
    }

    @Test
    fun testEmptyAssets() {
        assertEquals(
            UpdateCheck.NoApk,
            ReleaseJsonParser.parse("""{"tag_name":"v1.1.0","assets":[]}""", "1.0.0")
        )
        assertEquals(
            UpdateCheck.NoApk,
            ReleaseJsonParser.parse("""{"tag_name":"v1.1.0"}""", "1.0.0")
        )
    }

    @Test
    fun testReleaseApkPreferredOverDebug() {
        val assets = """
            {"name":"BOXLOG-1.1.0-debug.apk","browser_download_url":"https://x/debug.apk","size":100},
            {"name":"BOXLOG-1.1.0-release.apk","browser_download_url":"https://x/release.apk","size":200}
        """.trimIndent()
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0", assets = assets), "1.0.0")
        // 调试签名包绝不能覆盖到正式设备上
        assertEquals("https://x/release.apk", (result as UpdateCheck.Found).info.apkUrl)
    }

    @Test
    fun testOnlyDebugApkStillSelected() {
        val assets = """{"name":"app-debug.apk","browser_download_url":"https://x/debug.apk","size":100}"""
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0", assets = assets), "1.0.0")
        assertEquals("https://x/debug.apk", (result as UpdateCheck.Found).info.apkUrl)
    }

    @Test
    fun testAssetWithoutUrlIsSkipped() {
        val assets = """
            {"name":"BOXLOG-1.1.0.apk","browser_download_url":"","size":100},
            {"name":"BOXLOG-1.1.0-full.apk","browser_download_url":"https://x/full.apk","size":300}
        """.trimIndent()
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0", assets = assets), "1.0.0")
        assertEquals("https://x/full.apk", (result as UpdateCheck.Found).info.apkUrl)
    }

    @Test
    fun testZeroSizeDoesNotBlockDownload() {
        val assets = """{"name":"a.apk","browser_download_url":"https://x/a.apk"}"""
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0", assets = assets), "1.0.0")
        assertEquals(0L, (result as UpdateCheck.Found).info.sizeBytes)
    }

    // ------------------------------------------------------------ 文案兜底

    @Test
    fun testEmptyBodyFallsBackToHint() {
        val json = """{"tag_name":"v1.1.0","body":"","assets":[
            {"name":"a.apk","browser_download_url":"https://x/a.apk","size":1}]}"""
        val result = ReleaseJsonParser.parse(json, "1.0.0")
        assertTrue((result as UpdateCheck.Found).info.notes.isNotBlank())
    }

    @Test
    fun testMissingPublishedAtIsTolerated() {
        val result = ReleaseJsonParser.parse(releaseJson("v1.1.0", publishedAt = null), "1.0.0")
        assertEquals("", (result as UpdateCheck.Found).info.publishedAt)
        assertEquals("", UpdateFormat.dateOnly(""))
    }

    // ------------------------------------------------------------ 脏数据

    @Test
    fun testMalformedJsonThrows() {
        try {
            ReleaseJsonParser.parse("not a json", "1.0.0")
            fail("非 JSON 应当抛异常，交给上层转成「检查失败」")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }

    @Test
    fun testMissingTagThrows() {
        try {
            ReleaseJsonParser.parse("""{"body":"x","assets":[]}""", "1.0.0")
            fail("缺 tag 应当抛异常")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }

    @Test
    fun testJsonArrayIsRejected() {
        try {
            ReleaseJsonParser.parse("[]", "1.0.0")
            fail("顶层不是对象应当抛异常")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.isNotBlank())
        }
    }

    @Test
    fun testUnicodeNotesPreserved() {
        val result = ReleaseJsonParser.parse(
            releaseJson("v1.1.0", body = "新增：快捷打标胶囊\\n修复：首秒追帧"),
            "1.0.0"
        )
        val notes = (result as UpdateCheck.Found).info.notes
        assertTrue(notes.contains("快捷打标胶囊"))
        assertTrue(notes.contains("\n"))
    }

    // ------------------------------------------------------------ 主机头策略

    @Test
    fun testGitHubHostsGetAuthHeaders() {
        assertTrue(GitHubHostPolicy.shouldAttachGitHubHeaders("api.github.com"))
        assertTrue(GitHubHostPolicy.shouldAttachGitHubHeaders("github.com"))
        assertTrue(GitHubHostPolicy.shouldAttachGitHubHeaders("GitHub.com"))
    }

    @Test
    fun testCdnHostsStripAuthHeaders() {
        // 302 落到 S3 之后绝不能带 Authorization，否则会被判签名冲突直接 400
        assertEquals(false, GitHubHostPolicy.shouldAttachGitHubHeaders("objects.githubusercontent.com"))
        assertEquals(
            false,
            GitHubHostPolicy.shouldAttachGitHubHeaders("release-assets.githubusercontent.com")
        )
        assertEquals(false, GitHubHostPolicy.shouldAttachGitHubHeaders("github-cloud.s3.amazonaws.com"))
        assertTrue(GitHubHostPolicy.isCdn("objects.githubusercontent.com"))
        assertTrue(GitHubHostPolicy.isCdn("github-cloud.s3.amazonaws.com"))
        assertEquals(false, GitHubHostPolicy.isCdn("github.com"))
    }

    @Test
    fun testPickApkReturnsNullForEmptyList() {
        assertNull(ReleaseJsonParser.pickApk(null))
        assertNull(ReleaseJsonParser.pickApk(emptyList<Any>()))
    }
}
