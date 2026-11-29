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

    @Test
    fun testAudioVolumeDefaultsToFullAndConvertsToGain() {
        val config = SessionConfig()
        assertEquals("默认满音量", 100, config.audioVolume)
        assertEquals(1f, config.audioGain, 0.0001f)
        assertEquals(SessionConfig.MAX_AUDIO_VOLUME, SessionConfig.DEFAULT.audioVolume)
    }

    @Test
    fun testAudioVolumeIsClampedToRange() {
        // 0 / 负数不能真的变"静音一半"——静音有独立开关，这里收到 10
        assertEquals(
            SessionConfig.MIN_AUDIO_VOLUME,
            SessionConfig(audioVolume = 0).normalized().audioVolume
        )
        assertEquals(
            SessionConfig.MIN_AUDIO_VOLUME,
            SessionConfig(audioVolume = -30).normalized().audioVolume
        )
        assertEquals(
            SessionConfig.MAX_AUDIO_VOLUME,
            SessionConfig(audioVolume = 250).normalized().audioVolume
        )
    }

    @Test
    fun testAudioVolumeGainMatchesPercent() {
        listOf(10, 25, 50, 75, 100).forEach { percent ->
            val config = SessionConfig(audioVolume = percent).normalized()
            assertEquals(percent, config.audioVolume)
            assertEquals(percent / 100f, config.audioGain, 0.0001f)
        }
    }

    /** 滑块按 5% 递进：范围内每个档位都必须原样保留，不会被 normalized 改写 */
    @Test
    fun testAudioVolumeStepValuesSurviveNormalization() {
        val step = SessionConfig.AUDIO_VOLUME_STEP
        (SessionConfig.MIN_AUDIO_VOLUME..SessionConfig.MAX_AUDIO_VOLUME step step).forEach { v ->
            assertEquals(v, SessionConfig(audioVolume = v).normalized().audioVolume)
        }
    }

    // ------------------------------------------------------------ 工位名可为空

    /** 清空工位后必须原样保存空串，不能又被兜回 "工位01" */
    @Test
    fun testBlankStationIdSurvivesNormalization() {
        assertEquals("", SessionConfig(stationId = "").normalized().stationId)
        assertEquals("", SessionConfig(stationId = "   ").normalized().stationId)
    }

    @Test
    fun testStationIdIsTrimmedButNotEmpty() {
        assertEquals("A区3号", SessionConfig(stationId = "  A区3号  ").normalized().stationId)
    }

    @Test
    fun testDefaultStationIdOnlyWhenKeyMissing() {
        // 键不存在（首次安装）→ 默认名
        assertEquals("工位01", SessionConfig.stationIdOrDefault(null))
        // 用户主动清空 → 空串，绝不能"帮忙"填回来
        assertEquals("", SessionConfig.stationIdOrDefault(""))
        assertEquals("工位02", SessionConfig.stationIdOrDefault("工位02"))
        assertEquals("工位01", SessionConfig.DEFAULT.stationId)
    }

    // ------------------------------------------------------------ 镜头与焦段

    /** 旧配置没有镜头字段：必须回落成"后置 + 1x"，与升级前完全一致 */
    @Test
    fun testCameraFacingDefaultsToBack() {
        assertEquals(CameraFacing.BACK, SessionConfig().cameraFacing)
        assertEquals(CameraFacing.BACK, CameraFacing.fromName(null))
        // 枚举被改名 / 写入脏值 → 仍要能启动
        assertEquals(CameraFacing.BACK, CameraFacing.fromName("WHATEVER"))
        assertEquals(CameraFacing.FRONT, CameraFacing.fromName("FRONT"))
    }

    @Test
    fun testZoomRatioDefaultsToOne() {
        assertEquals(1f, SessionConfig().zoomRatio, 0.0001f)
        assertEquals(1f, SessionConfig.DEFAULT.zoomRatio, 0.0001f)
    }

    /** 用户选的 0.6x / 2x 必须原样保留，不能被 normalized 抹成 1x */
    @Test
    fun testZoomRatioSurvivesNormalization() {
        listOf(0.5f, 0.6f, 1f, 2f, 3f, 5f).forEach { ratio ->
            assertEquals(
                "焦段 $ratio 必须原样保留",
                ratio,
                SessionConfig(zoomRatio = ratio).normalized().zoomRatio,
                0.0001f
            )
        }
    }

    /** 非法焦段（0 / 负数 / NaN）会让 CameraX 抛异常，必须在配置层就挡掉 */
    @Test
    fun testIllegalZoomRatioIsClamped() {
        assertEquals(
            ZoomLevels.MIN_SAVED_ZOOM,
            SessionConfig(zoomRatio = 0f).normalized().zoomRatio,
            0.0001f
        )
        assertEquals(
            ZoomLevels.MIN_SAVED_ZOOM,
            SessionConfig(zoomRatio = -2f).normalized().zoomRatio,
            0.0001f
        )
        assertEquals(
            ZoomLevels.MAX_SAVED_ZOOM,
            SessionConfig(zoomRatio = 99f).normalized().zoomRatio,
            0.0001f
        )
        val nan = SessionConfig(zoomRatio = Float.NaN).normalized().zoomRatio
        assertTrue("NaN 必须收敛成合法值", nan.isFinite() && nan > 0f)
    }

    @Test
    fun testCameraFacingSurvivesNormalization() {
        assertEquals(
            CameraFacing.FRONT,
            SessionConfig(cameraFacing = CameraFacing.FRONT).normalized().cameraFacing
        )
        assertEquals(
            CameraFacing.BACK,
            SessionConfig(cameraFacing = CameraFacing.BACK).normalized().cameraFacing
        )
    }

    @Test
    fun testTrimTailZeroIsLegal() {
        // 0 = 不截尾：normalized() 绝不能把它抬回 1000
        assertEquals(0L, SessionConfig(trimTailMs = 0L).normalized().trimTailMs)
        assertEquals(0L, SessionConfig(trimTailMs = 0L).normalized().trimTailUs)
        assertEquals(0L, SessionConfig.MIN_TRIM_TAIL_MS)
        // 默认值仍是 2 秒，老用户升级后行为不变
        assertEquals(2000L, SessionConfig.DEFAULT.trimTailMs)
    }

    @Test
    fun testTrimTailClampsToRange() {
        assertEquals(0L, SessionConfig(trimTailMs = -3000L).normalized().trimTailMs)
        assertEquals(3000L, SessionConfig(trimTailMs = 99_000L).normalized().trimTailMs)
        // 500ms 一档的中间值原样保留
        assertEquals(1500L, SessionConfig(trimTailMs = 1500L).normalized().trimTailMs)
    }
}
