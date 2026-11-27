package com.boxlog.app.model

/** 录制分辨率档位 */
enum class VideoResolution(
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val label: String
) {
    P1080_30FPS(1920, 1080, 3_000_000, "1080P 省电优先"),
    P720_30FPS(1280, 720, 1_800_000, "720P 最省空间");

    companion object {
        fun fromName(name: String?): VideoResolution =
            entries.firstOrNull { it.name == name } ?: P1080_30FPS
    }
}

/**
 * 工位配置（DataStore Preferences 持久化）。
 *
 * 所有字段在 [normalized] 中做范围收敛，避免脏配置导致取证失败。
 */
data class SessionConfig(
    val stationId: String = "工位01",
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
    /** 画面方向覆盖：-1 = 自动（按 sensor 方向 + 屏幕旋转），0/90/180/270 = 手动校准 */
    val rotationOverride: Int = -1,
    /** 水平镜像：画面左右翻转（水印文字不翻转），与旋转可自由组合 */
    val mirrorFlip: Boolean = false,
    /** 相机取景框宽高比：0 = 跟随相机，1 = 16:9，2 = 4:3（默认），3 = 1:1 */
    val captureAspect: Int = 2,
    /** 完整显示：不裁剪画面，按内容比例居中装进画布（可能留黑边） */
    val letterboxFit: Boolean = false
) {

    fun normalized(): SessionConfig = copy(
        stationId = stationId.ifBlank { "工位01" },
        trimTailMs = trimTailMs.coerceIn(MIN_TRIM_TAIL_MS, MAX_TRIM_TAIL_MS),
        minRecordDurationMs = minRecordDurationMs.coerceIn(0L, 10_000L),
        commandCooldownMs = commandCooldownMs.coerceIn(0L, 10_000L),
        appendExpireMinutes = appendExpireMinutes.coerceIn(1, 240),
        retentionDays = if (retentionDays <= 0) 0 else retentionDays,
        dimScreenTimeoutSec = dimScreenTimeoutSec.coerceIn(0, 3600),
        rotationOverride = if (rotationOverride in VALID_ROTATIONS) rotationOverride else -1,
        // 画幅必须明确：老配置的 0（跟随相机）统一收敛到 4:3 默认值
        captureAspect = if (captureAspect in setOf(1, 2)) captureAspect else 2
    )

    /** 截尾窗口（微秒），环形缓冲直接使用 */
    val trimTailUs: Long get() = trimTailMs * 1000L

    /** 续录有效期（毫秒） */
    val appendExpireMs: Long get() = appendExpireMinutes * 60_000L

    companion object {
        const val MIN_TRIM_TAIL_MS = 1000L
        const val MAX_TRIM_TAIL_MS = 3000L
        const val TRIM_TAIL_STEP_MS = 500L

        val DEFAULT = SessionConfig()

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
