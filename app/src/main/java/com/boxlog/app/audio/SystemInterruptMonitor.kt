package com.boxlog.app.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import java.io.File

/**
 * 硬件与系统中断监控：来电、存储空间、电量、温度。
 *
 * 只上报事件，具体「封存已落盘内容」由状态机 + 录制器决定。
 */
class SystemInterruptMonitor(private val context: Context) {

    enum class Kind { CALL, STORAGE_LOW, BATTERY_LOW, THERMAL, ERROR }

    data class Interrupt(
        val kind: Kind,
        val message: String,
        /** true = 致命异常，进入 ERROR_HALTED */
        val fatal: Boolean
    )

    private val handler = Handler(Looper.getMainLooper())
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val batteryManager =
        context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private var listener: ((Interrupt) -> Unit)? = null
    private var lastAudioMode: Int = AudioManager.MODE_NORMAL
    private var lowStorageNotified = false
    private var lowBatteryNotified = false
    private var thermalWarningActive = false
    private var lastThermalNotificationMs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            checkStorage()
            checkBattery()
            checkThermal()
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_LOW) {
                listener?.invoke(Interrupt(Kind.BATTERY_LOW, "电量过低", fatal = false))
            }
        }
    }

    fun start(onInterrupt: (Interrupt) -> Unit) {
        listener = onInterrupt
        context.registerReceiver(
            batteryReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
            }
        )
        handler.post(ticker)
    }

    fun stop() {
        handler.removeCallbacks(ticker)
        listener = null
        runCatching { context.unregisterReceiver(batteryReceiver) }
    }

    /** 当前可写存储剩余字节 */
    fun availableStorageBytes(): Long {
        val dir = storageRoot()
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)
    }

    /** 录像根目录：应用专属外部 Movies/BoxLog */
    fun storageRoot(): File {
        val base = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MOVIES)
            ?: File(context.filesDir, "Movies")
        return File(base, "BoxLog").apply { mkdirs() }
    }

    /** 当前电量百分比，未知返回 -1 */
    fun batteryPercent(): Int =
        batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1

    private fun checkStorage() {
        val available = availableStorageBytes()
        if (available in 1 until MIN_FREE_BYTES) {
            if (!lowStorageNotified) {
                lowStorageNotified = true
                listener?.invoke(
                    Interrupt(
                        Kind.STORAGE_LOW,
                        "剩余空间不足 1GB（${available / 1024 / 1024}MB）",
                        fatal = true
                    )
                )
            }
        } else if (available >= MIN_FREE_BYTES) {
            lowStorageNotified = false
        }
    }

    private fun checkBattery() {
        val bm = batteryManager ?: return
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        if (level in 1..LOW_BATTERY_PERCENT && !charging) {
            if (!lowBatteryNotified) {
                lowBatteryNotified = true
                listener?.invoke(Interrupt(Kind.BATTERY_LOW, "电量低于 10%", fatal = false))
            }
        } else if (level > LOW_BATTERY_PERCENT || charging) {
            lowBatteryNotified = false
        }
    }

    private fun checkThermal() {
        val pm = powerManager ?: return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val severe = when (pm.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_SEVERE,
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> true
                else -> false
            }
            if (!severe) {
                thermalWarningActive = false
                return
            }
            val now = SystemClock.uptimeMillis()
            if (!thermalWarningActive ||
                now - lastThermalNotificationMs >= THERMAL_NOTIFICATION_COOLDOWN_MS
            ) {
                thermalWarningActive = true
                lastThermalNotificationMs = now
                listener?.invoke(
                    Interrupt(Kind.THERMAL, "设备温度过高，请暂停工作", fatal = false)
                )
            }
        }
    }

    /** 由 UI 层周期调用，用于识别来电占用音频通道 */
    fun checkCallState() {
        val manager = audioManager ?: return
        val mode = manager.mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
            if (lastAudioMode == AudioManager.MODE_NORMAL) {
                listener?.invoke(Interrupt(Kind.CALL, "检测到来电", fatal = false))
            }
        }
        lastAudioMode = mode
    }

    companion object {
        const val MIN_FREE_BYTES = 1024L * 1024L * 1024L
        private const val LOW_BATTERY_PERCENT = 10
        private const val POLL_INTERVAL_MS = 5_000L
        private const val THERMAL_NOTIFICATION_COOLDOWN_MS = 60_000L
    }
}
