package com.boxlog.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 播报文案 → 预置语音的映射。
 *
 * 这里钉死两件事：
 * 1. 状态机真正喊出来的那几句都要命中预置语音（否则又退回 4~5 秒的 TTS）；
 * 2. 每条 [VoicePrompt] 都真的有对应的 mp3 打进了 res/raw，且总量可控。
 */
class VoiceScriptTest {

    /** 语音文件里的短文案 */
    @Test
    fun testExactClipsAreMapped() {
        val expected = mapOf(
            "开始工作，请扫描面单" to VoicePrompt.START_WORK,
            "开始录像" to VoicePrompt.START_RECORD,
            "保存成功" to VoicePrompt.SAVE_SUCCESS,
            "已标记异常" to VoicePrompt.FLAG_ABNORMAL,
            "已标记少件" to VoicePrompt.FLAG_MISSING,
            "已标记破损" to VoicePrompt.FLAG_DAMAGED,
            "已标记错发" to VoicePrompt.FLAG_WRONG,
            "续录上一单" to VoicePrompt.APPEND_RECORD,
            "已作废" to VoicePrompt.CANCEL_RECORD,
            "无历史单号" to VoicePrompt.NO_HISTORY,
            "录像已中断，请检查" to VoicePrompt.WARNING,
            "已暂停工作" to VoicePrompt.PAUSE_WORK
        )
        expected.forEach { (text, prompt) ->
            assertEquals("「$text」应命中 $prompt", prompt, VoiceScript.match(text))
        }
        assertEquals(expected.size, VoicePrompt.entries.size)
    }

    /** 状态机实际播报的长句（比语音文件长，靠前缀兜底） */
    @Test
    fun testStateMachineSentencesAreMapped() {
        val expected = mapOf(
            "开始工作，请在镜头下扫描面单" to VoicePrompt.START_WORK,
            "保存成功" to VoicePrompt.SAVE_SUCCESS,
            "续录上一单，开始录像" to VoicePrompt.APPEND_RECORD,
            "已作废，请重新扫描" to VoicePrompt.CANCEL_RECORD,
            "无历史单号，请扫描面单" to VoicePrompt.NO_HISTORY,
            "录像已中断，请检查" to VoicePrompt.WARNING,
            "开始录像" to VoicePrompt.START_RECORD,
            "已暂停工作" to VoicePrompt.PAUSE_WORK
        )
        expected.forEach { (text, prompt) ->
            assertEquals("「$text」应命中 $prompt", prompt, VoiceScript.match(text))
        }
    }

    /** 「续录上一单，开始录像」不能因为含「开始录像」就被判成开始录像 */
    @Test
    fun testLongerPrefixWins() {
        assertEquals(VoicePrompt.APPEND_RECORD, VoiceScript.match("续录上一单，开始录像"))
        assertEquals(VoicePrompt.START_RECORD, VoiceScript.match("开始录像"))
    }

    @Test
    fun testTrimsWhitespaceAndTrailingPunctuation() {
        assertEquals(VoicePrompt.SAVE_SUCCESS, VoiceScript.match("  保存成功。 "))
        assertEquals(VoicePrompt.FLAG_WRONG, VoiceScript.match("已标记错发！"))
        assertEquals(VoicePrompt.CANCEL_RECORD, VoiceScript.match("已作废，"))
    }

    /** 动态文案不预设语音，必须返回 null 让 TTS 念原文 */
    @Test
    fun testUnknownTextFallsBackToTts() {
        assertNull(VoiceScript.match("已保存 SF1012345678901"))
        assertNull(VoiceScript.match("存储空间不足 1GB，无法开始工作"))
        assertNull(VoiceScript.match(""))
        assertNull(VoiceScript.match("   "))
        assertNull(VoiceScript.match("。，"))
    }

    @Test
    fun testPromptNamesAreStableAndUnique() {
        val names = VoicePrompt.entries.map { it.assetName }
        assertEquals("assetName 不能重复", names.size, names.toSet().size)
        names.forEach { name ->
            assertTrue("$name 应以 voice_ 开头", name.startsWith("voice_"))
            assertTrue("$name 必须是小写+下划线，否则 R.raw 生成不了", name.matches(Regex("[a-z0-9_]+")))
        }
    }

    /** 12 条语音必须真的打进 res/raw，且总大小在 300KB 以内 */
    @Test
    fun testBundledVoiceFilesExist() {
        val rawDir = locateRawDir()
        var total = 0L
        VoicePrompt.entries.forEach { prompt ->
            val file = File(rawDir, prompt.assetName + ".mp3")
            assertTrue("缺少语音文件 ${file.name}", file.exists())
            assertTrue("${file.name} 太小，可能是空文件", file.length() > 2_000L)
            val header = file.inputStream().use { input ->
                val buffer = ByteArray(3)
                input.read(buffer)
                buffer
            }
            val isId3 = header[0] == 'I'.code.toByte() &&
                header[1] == 'D'.code.toByte() &&
                header[2] == '3'.code.toByte()
            val isFrameSync = header[0] == 0xFF.toByte() && (header[1].toInt() and 0xE0) == 0xE0
            assertTrue("${file.name} 不是有效 MP3", isId3 || isFrameSync)
            total += file.length()
        }
        assertNotNull(total)
        assertTrue("语音总量 ${total / 1024}KB 超过 300KB", total <= 300L * 1024)
    }

    /** 单测工作目录可能是模块目录或仓库根目录 */
    private fun locateRawDir(): File {
        val candidates = listOf(
            File("src/main/res/raw"),
            File("app/src/main/res/raw")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("找不到 res/raw：${candidates.map { it.absolutePath }}")
    }
}
