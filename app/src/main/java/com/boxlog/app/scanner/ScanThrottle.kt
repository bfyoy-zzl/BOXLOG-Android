package com.boxlog.app.scanner

/**
 * 扫码抽帧节流。
 *
 * CameraX 以 30fps 出帧，但条码识别并不需要每帧都跑：默认 150ms 送一帧（约 6~7fps），
 * 既能保证"把面单放上去 0.2 秒内出结果"，又能把 ML Kit 的持续算力压下来，
 * 长时录制时机身温度明显更低。
 *
 * 时间由调用方注入（生产用 `SystemClock.elapsedRealtime()`），
 * 因此这个类不依赖 Android，可直接 JVM 单测。
 */
class ScanThrottle(private val intervalMs: Long = DEFAULT_INTERVAL_MS) {

    private var lastAcceptedMs: Long = UNSET

    /**
     * 该帧是否应该送去识别。
     *
     * 命中时会把内部时间戳推进到 [nowMs]；未命中返回 false，调用方必须立刻 close 掉该帧，
     * 否则 ImageAnalysis 的缓冲区会被占满、相机直接停流。
     */
    fun shouldAnalyze(nowMs: Long): Boolean {
        if (intervalMs <= 0L) return true
        if (lastAcceptedMs == UNSET) {
            lastAcceptedMs = nowMs
            return true
        }
        if (nowMs - lastAcceptedMs < intervalMs) return false
        lastAcceptedMs = nowMs
        return true
    }

    /** 时间戳被重置（例如重新开始工作时清零，避免沿用上一轮的时间基） */
    fun reset() {
        lastAcceptedMs = UNSET
    }

    companion object {
        /** 150ms ≈ 6~7fps，兼顾识别速度与功耗 */
        const val DEFAULT_INTERVAL_MS = 150L

        /** 用 Long.MIN_VALUE 做哨兵会让 `now - last` 溢出，这里显式区分"尚未接受过帧" */
        private const val UNSET = Long.MIN_VALUE
    }
}
