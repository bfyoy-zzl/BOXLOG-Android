package com.boxlog.app.model

/** 录制分辨率档位 */
enum class VideoResolution(
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val label: String
) {
    P1080_30FPS(1920, 1080, 3_000_000, "1080P 高清"),
    P720_30FPS(1280, 720, 1_800_000, "720P 省空间");

    companion object {
        fun fromName(name: String?): VideoResolution =
            entries.firstOrNull { it.name == name } ?: P1080_30FPS
    }
}

/**
 * 使用哪一颗摄像头。
 *
 * 只有两颗物理镜头可选：工位取证必须能看到包裹，前置只用于对镜自证 / 双人复核场景。
 */
enum class CameraFacing(val label: String) {
    BACK("后置镜头"),
    FRONT("前置镜头");

    companion object {
        /** 旧配置没有这个字段时回落后置，保证向后兼容 */
        fun fromName(name: String?): CameraFacing =
            entries.firstOrNull { it.name == name } ?: BACK
    }
}

/** 扫码/录制反馈的提示方式 */
enum class AudioFeedbackMode(val label: String) {
    /** 中文语音播报（默认） */
    VOICE("语音播报"),

    /** 极速音效：短促提示音，适合连续作业、不想被语音打断 */
    BEEP_FAST("极速音效"),

    /** 静音：只保留画面反馈 */
    MUTE("静音");

    companion object {
        /** 旧配置没有这个字段时回落到语音播报，保证向后兼容 */
        fun fromName(name: String?): AudioFeedbackMode =
            entries.firstOrNull { it.name == name } ?: VOICE
    }
}

/**
 * 工位配置（DataStore Preferences 持久化）。
 *
 * 所有字段在 [normalized] 中做范围收敛，避免脏配置导致取证失败。
 */
data class SessionConfig(
    val stationId: String = "工位01",
    /** 截尾窗口；0 = 不截尾（收到停止信号前的画面全部保留） */
    val trimTailMs: Long = 2000L,
    val minRecordDurationMs: Long = 3000L,
    val commandCooldownMs: Long = 3000L,
    val appendExpireMinutes: Int = 30,
    val autoStopOnAbnormal: Boolean = false,
    val looseWaybillMode: Boolean = false,
    val videoResolution: VideoResolution = VideoResolution.P1080_30FPS,
    val recordAudio: Boolean = true,
    val retentionDays: Int = 30,
    val protectAbnormalFromCleanup: Boolean = true,
    val dimScreenTimeoutSec: Int = 30,
    /**
     * 画面旋转（顺时针）：0/90/180/270。
     *
     * 0 = 跟随相机自动摆正；其余角度是在自动方向之上的额外旋转。
     * 90/270 由渲染管线交换有效视口宽高做等比 Center-Crop，不会拉伸。
     */
    val rotationOverride: Int = 0,
    /** 水平镜像：画面左右翻转（水印文字不翻转），与旋转可自由组合 */
    val mirrorFlip: Boolean = false,
    /** 相机取景框宽高比：0 = 跟随相机，1 = 16:9，2 = 4:3（默认） */
    val captureAspect: Int = 2,
    /** 反馈提示方式：语音 / 极速音效 / 静音（旧配置无此字段时按语音播报） */
    val audioFeedbackMode: AudioFeedbackMode = AudioFeedbackMode.VOICE,
    /** 使用哪颗摄像头（旧配置无此字段时按后置） */
    val cameraFacing: CameraFacing = CameraFacing.BACK,
    /**
     * 上次所选焦段（后置多焦段切换用）。
     *
     * 这里只保存"用户意图"，真正的合法区间由**绑定后的相机能力**决定：
     * 同一份配置换台设备（0.6x 超广角 / 无变焦）会被 [ZoomLevels.clamp] 收进该机范围。
     */
    val zoomRatio: Float = 1.0f,
    /** 提示音量百分比（10..100）：语音、提示音、TTS 兜底共用同一档音量 */
    val audioVolume: Int = MAX_AUDIO_VOLUME,
    /** 水印：工位号 */
    val showStationWatermark: Boolean = true,
    /** 水印：运单号 */
    val showWaybillWatermark: Boolean = true,
    /** 水印：时间戳 */
    val showTimeWatermark: Boolean = true
) {

    fun normalized(): SessionConfig = copy(
        // 工位名允许为空：清空后**不能**偷偷兜回 "工位01"，
        // 否则用户永远删不掉这个默认名（水印会自动少画一行，状态条也省略前缀）。
        // 只有"从未配置过"（字段缺失）才由 [DEFAULT] 给出 "工位01"。
        stationId = stationId.trim(),
        trimTailMs = trimTailMs.coerceIn(MIN_TRIM_TAIL_MS, MAX_TRIM_TAIL_MS),
        minRecordDurationMs = minRecordDurationMs.coerceIn(0L, 10_000L),
        commandCooldownMs = commandCooldownMs.coerceIn(0L, 10_000L),
        appendExpireMinutes = appendExpireMinutes.coerceIn(1, 240),
        retentionDays = if (retentionDays <= 0) 0 else retentionDays,
        dimScreenTimeoutSec = dimScreenTimeoutSec.coerceIn(0, 3600),
        rotationOverride = if (rotationOverride in VALID_ROTATIONS) rotationOverride else 0,
        // 画幅必须明确：老配置的 0（跟随相机）统一收敛到 4:3 默认值
        captureAspect = if (captureAspect in setOf(1, 2)) captureAspect else 2,
        // 音量为 0 等于静音，但静音有独立开关；这里收到 10 的下限，避免"调到 0 却还在响"
        audioVolume = audioVolume.coerceIn(MIN_AUDIO_VOLUME, MAX_AUDIO_VOLUME),
        // 焦段只做"不可能值"兜底：0 / 负数 / NaN 会让 CameraX 直接抛异常，
        // 真正能被该机接受的区间要到相机绑定后才知道（见 ZoomLevels.clamp）
        zoomRatio = ZoomLevels.clamp(zoomRatio, ZoomLevels.MIN_SAVED_ZOOM, ZoomLevels.MAX_SAVED_ZOOM)
    )

    /** 播放增益（0.1..1.0）：SoundPool / TTS 都用它 */
    val audioGain: Float get() = audioVolume / 100f

    /** 截尾窗口（微秒），环形缓冲直接使用 */
    val trimTailUs: Long get() = trimTailMs * 1000L

    /** 续录有效期（毫秒） */
    val appendExpireMs: Long get() = appendExpireMinutes * 60_000L

    companion object {
        const val MIN_TRIM_TAIL_MS = 0L
        const val MAX_TRIM_TAIL_MS = 3000L
        const val TRIM_TAIL_STEP_MS = 500L

        /** 提示音量下限：再低在车间基本听不见，不如直接切静音 */
        const val MIN_AUDIO_VOLUME = 10
        const val MAX_AUDIO_VOLUME = 100
        const val AUDIO_VOLUME_STEP = 5

        val DEFAULT = SessionConfig()

        /**
         * 读取已落盘的工位名。
         *
         * 只有"键不存在"（首次安装、从未写过）才给默认名 `工位01`；
         * 空串是用户的明确选择（清空工位），必须原样保留。
         */
        fun stationIdOrDefault(stored: String?): String = stored ?: DEFAULT.stationId

        val VALID_ROTATIONS = setOf(0, 90, 180, 270)
        /** 1 = 16:9，2 = 4:3（默认）；CameraX 未暴露 1:1 的流，暂不支持 */
        val VALID_ASPECTS = setOf(1, 2)

        /** captureAspect 对应的**相机取景框**宽高比；null = 自动 */
        fun aspectRatio(mode: Int): Float? = when (mode) {
            1 -> 16f / 9f
            2 -> 4f / 3f
            else -> null
        }
    }
}
