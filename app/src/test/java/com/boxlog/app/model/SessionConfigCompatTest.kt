package com.boxlog.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配置向后兼容：老版本落盘的字段（尤其是 `rotationOverride = -1`）不能把新语义带歪。
 */
class SessionConfigCompatTest {

    @Test
    fun testDefaultsAreSafe() {
        val config = SessionConfig()
        assertEquals("默认跟随自动摆正", 0, config.rotationOverride)
        assertFalse("默认不镜像", config.mirrorFlip)
        assertEquals(AudioFeedbackMode.VOICE, config.audioFeedbackMode)
        assertTrue(config.showStationWatermark)
        assertTrue(config.showWaybillWatermark)
        assertTrue(config.showTimeWatermark)
    }

    @Test
    fun testLegacyAutoRotationMigratesToZero() {
        // 旧配置用 -1 表示"自动"，新语义里 0 才是自动，不能留 -1 让渲染管线猜
        assertEquals(0, SessionConfig(rotationOverride = -1).normalized().rotationOverride)
    }

    @Test
    fun testIllegalRotationFallsBackToZero() {
        listOf(45, 91, -90, 720, 360).forEach { angle ->
            assertEquals(
                "非法角度 $angle 必须收敛为 0",
                0,
                SessionConfig(rotationOverride = angle).normalized().rotationOverride
            )
        }
    }

    @Test
    fun testFourRotationAnglesAreKept() {
        listOf(0, 90, 180, 270).forEach { angle ->
            assertEquals(angle, SessionConfig(rotationOverride = angle).normalized().rotationOverride)
        }
    }

    @Test
    fun testAudioModeFromNameIsBackwardCompatible() {
        // 旧配置没有该字段 → null → 语音播报
        assertEquals(AudioFeedbackMode.VOICE, AudioFeedbackMode.fromName(null))
        // 枚举被改名 / 写入脏值 → 仍要能启动
        assertEquals(AudioFeedbackMode.VOICE, AudioFeedbackMode.fromName("WHATEVER"))
        assertEquals(AudioFeedbackMode.BEEP_FAST, AudioFeedbackMode.fromName("BEEP_FAST"))
        assertEquals(AudioFeedbackMode.MUTE, AudioFeedbackMode.fromName("MUTE"))
    }

    @Test
    fun testWatermarkSwitchesSurviveNormalization() {
        val config = SessionConfig(
            showStationWatermark = false,
            showWaybillWatermark = true,
            showTimeWatermark = false
        ).normalized()
        assertFalse(config.showStationWatermark)
        assertTrue(config.showWaybillWatermark)
        assertFalse(config.showTimeWatermark)
    }

    @Test
    fun testTrimTailIsClamped() {
        assertEquals(
            SessionConfig.MAX_TRIM_TAIL_MS,
            SessionConfig(trimTailMs = 99_000L).normalized().trimTailMs
        )
        assertEquals(
            SessionConfig.MIN_TRIM_TAIL_MS,
            SessionConfig(trimTailMs = 0L).normalized().trimTailMs
        )
    }
}
