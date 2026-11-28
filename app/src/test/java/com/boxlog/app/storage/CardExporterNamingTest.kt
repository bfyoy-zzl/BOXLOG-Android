package com.boxlog.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PNG 落盘文件名的兜底规则。
 *
 * 名字来自网页（`BOXLOG-command-cards-page-1.png`），但一旦带上 `/`、`:` 或
 * 超长，写 `Download/BoxLog/` 就会失败或者把文件写到别的目录去——
 * 这里把规则钉死，改实现时不会悄悄退化。
 */
class CardExporterNamingTest {

    @Test
    fun testKeepsPlainPngName() {
        assertEquals(
            "BOXLOG-command-cards-page-1.png",
            CardExporter.safePngName("BOXLOG-command-cards-page-1.png")
        )
    }

    @Test
    fun testAppendsMissingSuffix() {
        assertEquals("BOXLOG-指令码.png", CardExporter.safePngName("BOXLOG-指令码"))
    }

    @Test
    fun testStripsPathSeparators() {
        assertEquals("evil.png", CardExporter.safePngName("../../evil.png"))
        assertEquals("win.png", CardExporter.safePngName("C:\\temp\\win.png"))
    }

    @Test
    fun testReplacesIllegalCharacters() {
        val name = CardExporter.safePngName("a:b*c?d\"e<f>g|h.png")
        assertEquals("a_b_c_d_e_f_g_h.png", name)
    }

    @Test
    fun testBlankFallsBackToDefault() {
        assertEquals("BOXLOG-command-cards.png", CardExporter.safePngName("   "))
        assertEquals("BOXLOG-command-cards.png", CardExporter.safePngName("/"))
    }

    @Test
    fun testVeryLongNameIsTruncated() {
        val name = CardExporter.safePngName("x".repeat(300) + ".png")
        assertTrue("超长名应被截断", name.length <= 96)
        assertTrue(name.endsWith(".png"))
        assertFalse(name.contains("/"))
    }
}
