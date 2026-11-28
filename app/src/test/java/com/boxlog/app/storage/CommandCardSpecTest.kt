package com.boxlog.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 预制指令卡的命名与打包校验。
 *
 * 应用只做「复制 + 预览 + 下载」，所以规格层唯一的风险就是**名字对不上**：
 * 一旦 asset 名和 [CommandCardSpec] 写的不一致，用户点预览就会直接失败。
 * 这里连 assets 文件本身一起校验，改错名字会在跑单测时立刻暴露。
 */
class CommandCardSpecTest {

    @Test
    fun testThreePresets() {
        val presets = CommandCardSpec.presets
        assertEquals(3, presets.size)
        assertEquals(
            listOf("bw_thermal", "industrial_a4", "fullcolor_a4"),
            presets.map { it.id }
        )
        assertEquals("id 不能重复", 3, presets.map { it.id }.toSet().size)
        assertEquals("文件名不能重复", 3, presets.map { it.fileName }.toSet().size)
        assertEquals("资产名不能重复", 3, presets.map { it.assetName }.toSet().size)
    }

    @Test
    fun testPresetTitles() {
        assertEquals(
            listOf("黑白省墨-热敏", "工业高反差-A4", "全彩卡片-A4"),
            CommandCardSpec.presets.map { it.title }
        )
    }

    @Test
    fun testFileNamesAreUserFriendly() {
        CommandCardSpec.presets.forEach { preset ->
            assertTrue("${preset.fileName} 应以 .pdf 结尾", preset.fileName.endsWith(".pdf"))
            assertTrue("${preset.fileName} 应带 BOXLOG 前缀", preset.fileName.startsWith("BOXLOG_"))
            assertTrue("${preset.fileName} 含中文版式名", preset.fileName.any { it.code > 0x4E00 })
        }
        assertEquals(
            "BOXLOG_黑白省墨版_热敏纸130x76.pdf",
            CommandCardSpec.byId("bw_thermal")?.fileName
        )
    }

    @Test
    fun testAssetPaths() {
        val thermal = CommandCardSpec.byId("bw_thermal")!!
        assertEquals(
            "command_cards/bw_thermal_130x76.pdf",
            CommandCardSpec.assetPath(thermal)
        )
        assertEquals(
            "command_cards/industrial_a4_7in1.pdf",
            CommandCardSpec.assetPath(CommandCardSpec.byId("industrial_a4")!!)
        )
        assertEquals(
            "command_cards/fullcolor_a4_7in1.pdf",
            CommandCardSpec.assetPath(CommandCardSpec.byId("fullcolor_a4")!!)
        )
    }

    @Test
    fun testSubtitleMatchesPageCount() {
        assertEquals("7 页 · 130×76mm", CommandCardSpec.byId("bw_thermal")?.subtitle)
        assertEquals("1 页 · 210×297mm", CommandCardSpec.byId("industrial_a4")?.subtitle)
        assertEquals("1 页 · 210×297mm", CommandCardSpec.byId("fullcolor_a4")?.subtitle)
    }

    @Test
    fun testUnknownIdReturnsNull() {
        assertNull(CommandCardSpec.byId("nope"))
        assertNotNull(CommandCardSpec.byId("fullcolor_a4"))
    }

    /** 三个 PDF 与排版设计器都必须真的打进 assets，且 PDF 头正确 */
    @Test
    fun testBundledAssetsExist() {
        val assetsRoot = locateAssetsRoot()
        CommandCardSpec.presets.forEach { preset ->
            val file = File(assetsRoot, CommandCardSpec.assetPath(preset))
            assertTrue("缺少资产 ${preset.assetName}", file.exists())
            assertTrue("${preset.assetName} 太小，可能是空文件", file.length() > 10_000L)
            val header = file.inputStream().use { input ->
                val buffer = ByteArray(4)
                input.read(buffer)
                String(buffer, Charsets.US_ASCII)
            }
            assertEquals("${preset.assetName} 不是有效 PDF", "%PDF", header)
        }

        // 设计器是网页，走同一套 assets，漏打包会让「自定义排版设计器」直接白屏
        val designer = File(assetsRoot, CommandCardSpec.DESIGNER_ASSET)
        assertTrue("缺少手机端排版设计器 ${CommandCardSpec.DESIGNER_ASSET}", designer.exists())
        assertTrue("设计器内容为空", designer.length() > 10_000L)

        val html = designer.readText()
        assertTrue("设计器缺少 savePng 桥调用", html.contains("BoxLogBridge.savePng"))
        assertTrue("设计器缺少 printPage 桥调用", html.contains("BoxLogBridge.printPage"))
        // WebView 加载用的 file:// 地址必须和实际路径一致
        assertTrue(
            "DESIGNER_URL 与 assets 路径不一致",
            CommandCardSpec.DESIGNER_URL.endsWith(CommandCardSpec.DESIGNER_ASSET)
        )
    }

    /** 单测工作目录在不同环境可能是模块目录或仓库根目录，两种都试一次 */
    private fun locateAssetsRoot(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 assets 目录：${candidates.map { it.absolutePath }}")
    }
}
