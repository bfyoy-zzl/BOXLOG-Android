package com.boxlog.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.boxlog.app.model.AudioFeedbackMode
import com.boxlog.app.model.CameraFacing
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.model.VideoResolution
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private val Context.configDataStore: DataStore<Preferences> by preferencesDataStore("boxlog_config")

/**
 * 画面渲染管线的代次，用于升级时丢弃旧的手动方向/画幅设置。
 *
 * 7：修正正交投影 bottom/top 写反导致的整幅画面垂直镜像，
 * 升级时把手动补转与镜像复位，避免旧的补偿值把已摆正的画面再翻反。
 * 8：画面旋转语义改为「0 = 自动、0/90/180/270 手动」，不再有 -1，
 * 升级时把 -1 与历史补偿角度统一复位为 0，避免旧值把新语义解释歪。
 */
private const val PIPELINE_VERSION = 8

/**
 * 工位配置持久化（DataStore Preferences）。
 *
 * 同时暴露一个内存快照 [current]，供扫码过滤 / 状态机等同步路径零延迟读取。
 */
class ConfigStore(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = CompletableDeferred<SessionConfig?>()

    @Volatile
    var current: SessionConfig = SessionConfig.DEFAULT
        private set

    val configFlow: Flow<SessionConfig> = context.configDataStore.data.map { prefs -> prefs.toConfig() }

    fun bootstrap() {
        scope.launch {
            val loaded = runCatching {
                context.configDataStore.edit { prefs ->
                    val version = prefs[Keys.PIPELINE_VERSION] ?: 0
                    if (version < PIPELINE_VERSION) {
                        prefs[Keys.ROTATION_OVERRIDE] = 0
                        prefs[Keys.MIRROR_FLIP] = false
                        prefs[Keys.CAPTURE_ASPECT] = 2
                        prefs[Keys.PIPELINE_VERSION] = PIPELINE_VERSION
                    }
                }
                configFlow.first().normalized()
            }.getOrNull()
            if (loaded != null) current = loaded
            ready.complete(loaded)
        }
    }

    suspend fun awaitReady(): SessionConfig? = ready.await()

    fun update(transform: (SessionConfig) -> SessionConfig) {
        val next = transform(current).normalized()
        current = next
        scope.launch {
            context.configDataStore.edit { prefs ->
                prefs[Keys.STATION_ID] = next.stationId
                prefs[Keys.TRIM_TAIL_MS] = next.trimTailMs
                prefs[Keys.MIN_RECORD_DURATION_MS] = next.minRecordDurationMs
                prefs[Keys.COMMAND_COOLDOWN_MS] = next.commandCooldownMs
                prefs[Keys.APPEND_EXPIRE_MINUTES] = next.appendExpireMinutes
                prefs[Keys.AUTO_STOP_ON_ABNORMAL] = next.autoStopOnAbnormal
                prefs[Keys.LOOSE_WAYBILL_MODE] = next.looseWaybillMode
                prefs[Keys.VIDEO_RESOLUTION] = next.videoResolution.name
                prefs[Keys.RECORD_AUDIO] = next.recordAudio
                prefs[Keys.RETENTION_DAYS] = next.retentionDays
                prefs[Keys.PROTECT_ABNORMAL] = next.protectAbnormalFromCleanup
                prefs[Keys.DIM_SCREEN_TIMEOUT_SEC] = next.dimScreenTimeoutSec
                prefs[Keys.ROTATION_OVERRIDE] = next.rotationOverride
                prefs[Keys.MIRROR_FLIP] = next.mirrorFlip
                prefs[Keys.CAPTURE_ASPECT] = next.captureAspect
                prefs[Keys.AUDIO_FEEDBACK_MODE] = next.audioFeedbackMode.name
                prefs[Keys.AUDIO_VOLUME] = next.audioVolume
                prefs[Keys.CAMERA_FACING] = next.cameraFacing.name
                prefs[Keys.ZOOM_RATIO] = next.zoomRatio
                prefs[Keys.SHOW_STATION_WATERMARK] = next.showStationWatermark
                prefs[Keys.SHOW_WAYBILL_WATERMARK] = next.showWaybillWatermark
                prefs[Keys.SHOW_TIME_WATERMARK] = next.showTimeWatermark
                prefs[Keys.PIPELINE_VERSION] = PIPELINE_VERSION
            }
        }
    }

    private fun Preferences.toConfig(): SessionConfig {
        val defaults = SessionConfig.DEFAULT
        return SessionConfig(
            // 工位名允许为空：只有键缺失（从未配置）才回落 "工位01"，
            // 用户主动清空后必须原样读出空串，否则永远删不掉默认名
            stationId = SessionConfig.stationIdOrDefault(this[Keys.STATION_ID]),
            trimTailMs = this[Keys.TRIM_TAIL_MS] ?: defaults.trimTailMs,
            minRecordDurationMs = this[Keys.MIN_RECORD_DURATION_MS] ?: defaults.minRecordDurationMs,
            commandCooldownMs = this[Keys.COMMAND_COOLDOWN_MS] ?: defaults.commandCooldownMs,
            appendExpireMinutes = this[Keys.APPEND_EXPIRE_MINUTES] ?: defaults.appendExpireMinutes,
            autoStopOnAbnormal = this[Keys.AUTO_STOP_ON_ABNORMAL] ?: defaults.autoStopOnAbnormal,
            looseWaybillMode = this[Keys.LOOSE_WAYBILL_MODE] ?: defaults.looseWaybillMode,
            videoResolution = VideoResolution.fromName(this[Keys.VIDEO_RESOLUTION]),
            recordAudio = this[Keys.RECORD_AUDIO] ?: defaults.recordAudio,
            retentionDays = this[Keys.RETENTION_DAYS] ?: defaults.retentionDays,
            protectAbnormalFromCleanup = this[Keys.PROTECT_ABNORMAL]
                ?: defaults.protectAbnormalFromCleanup,
            dimScreenTimeoutSec = this[Keys.DIM_SCREEN_TIMEOUT_SEC]
                ?: defaults.dimScreenTimeoutSec,
            rotationOverride = this[Keys.ROTATION_OVERRIDE] ?: defaults.rotationOverride,
            mirrorFlip = this[Keys.MIRROR_FLIP] ?: defaults.mirrorFlip,
            captureAspect = this[Keys.CAPTURE_ASPECT] ?: defaults.captureAspect,
            audioFeedbackMode = AudioFeedbackMode.fromName(this[Keys.AUDIO_FEEDBACK_MODE]),
            // 旧配置没有这个键 → 默认满音量，与升级前听感一致
            audioVolume = this[Keys.AUDIO_VOLUME] ?: defaults.audioVolume,
            // 旧配置没有镜头字段 → 后置 + 1x（与升级前完全一致）
            cameraFacing = CameraFacing.fromName(this[Keys.CAMERA_FACING]),
            zoomRatio = this[Keys.ZOOM_RATIO] ?: defaults.zoomRatio,
            showStationWatermark = this[Keys.SHOW_STATION_WATERMARK]
                ?: defaults.showStationWatermark,
            showWaybillWatermark = this[Keys.SHOW_WAYBILL_WATERMARK]
                ?: defaults.showWaybillWatermark,
            showTimeWatermark = this[Keys.SHOW_TIME_WATERMARK]
                ?: defaults.showTimeWatermark
        )
    }

    private object Keys {
        val PIPELINE_VERSION = intPreferencesKey("render_pipeline_version")
        val STATION_ID = stringPreferencesKey("station_id")
        val TRIM_TAIL_MS = longPreferencesKey("trim_tail_ms")
        val MIN_RECORD_DURATION_MS = longPreferencesKey("min_record_duration_ms")
        val COMMAND_COOLDOWN_MS = longPreferencesKey("command_cooldown_ms")
        val APPEND_EXPIRE_MINUTES = intPreferencesKey("append_expire_minutes")
        val AUTO_STOP_ON_ABNORMAL = booleanPreferencesKey("auto_stop_on_abnormal")
        val LOOSE_WAYBILL_MODE = booleanPreferencesKey("loose_waybill_mode")
        val VIDEO_RESOLUTION = stringPreferencesKey("video_resolution")
        val RECORD_AUDIO = booleanPreferencesKey("record_audio")
        val RETENTION_DAYS = intPreferencesKey("retention_days")
        val PROTECT_ABNORMAL = booleanPreferencesKey("protect_abnormal_from_cleanup")
        val DIM_SCREEN_TIMEOUT_SEC = intPreferencesKey("dim_screen_timeout_sec")
        val ROTATION_OVERRIDE = intPreferencesKey("rotation_override")
        val MIRROR_FLIP = booleanPreferencesKey("mirror_flip")
        val CAPTURE_ASPECT = intPreferencesKey("capture_aspect")
        val AUDIO_FEEDBACK_MODE = stringPreferencesKey("audio_feedback_mode")
        val AUDIO_VOLUME = intPreferencesKey("audio_volume")
        val CAMERA_FACING = stringPreferencesKey("camera_facing")
        val ZOOM_RATIO = floatPreferencesKey("zoom_ratio")
        val SHOW_STATION_WATERMARK = booleanPreferencesKey("show_station_watermark")
        val SHOW_WAYBILL_WATERMARK = booleanPreferencesKey("show_waybill_watermark")
        val SHOW_TIME_WATERMARK = booleanPreferencesKey("show_time_watermark")
    }
}
