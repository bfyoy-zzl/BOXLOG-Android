package com.boxlog.app.model

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 后置多焦段档位推算 + 夹紧。
 *
 * 档位**不能写死**：同样的 App 装在不同机器上，超广角有的有（0.5x / 0.6x）、
 * 有的没有；长焦有的 2x 是光学、有的靠裁切。所以只按相机自报的
 * `ZoomState.minZoomRatio / maxZoomRatio` 动态生成：
 *
 * - `min <= 0.65` → 出一个"超广角"档（比例取 `max(0.6, min)`，标签固定 `0.6x`）；
 * - 永远有 `1x`；
 * - `max >= 2.0` → 出一个 `2x` 档；
 * - 只剩一个档位时由 UI 自动隐藏整条栏（没有可选项，留着只是挡画面）。
 *
 * 纯计算、无 Android 依赖，可直接 JVM 单测。
 */
object ZoomLevels {

    /** 一个可点的焦段档 */
    data class Level(val ratio: Float, val label: String)

    /** 保存到配置里的焦段范围：比任何手机都宽，只用来挡住 0 / 负数 / NaN */
    const val MIN_SAVED_ZOOM = 0.5f
    const val MAX_SAVED_ZOOM = 10f

    /** 出超广角档的上限（0.5x / 0.6x 都能覆盖到这个阈值） */
    const val ULTRA_WIDE_THRESHOLD = 0.65f

    /** 超广角档的标称比例与标签 */
    const val ULTRA_WIDE_RATIO = 0.6f
    const val ULTRA_WIDE_LABEL = "0.6x"

    /** 出长焦档的下限 */
    const val TELE_THRESHOLD = 2.0f
    const val TELE_RATIO = 2.0f
    const val TELE_LABEL = "2x"

    const val NORMAL_RATIO = 1.0f
    const val NORMAL_LABEL = "1x"

    /**
     * 把任意目标比例夹进 `[min, max]`。
     *
     * 非有限值（NaN / Infinity）与负值一律回落到 1x：CameraX 对非法比例会直接抛
     * `IllegalArgumentException`，绝不能让它跑进 `setZoomRatio`。
     */
    fun clamp(ratio: Float, min: Float, max: Float): Float {
        val lo = if (min.isFinite() && min > 0f) min else NORMAL_RATIO
        val hi = if (max.isFinite() && max >= lo) max else lo
        if (!ratio.isFinite()) return lo.coerceAtLeast(1f).coerceAtMost(hi)
        return ratio.coerceIn(lo, hi)
    }

    /**
     * 按相机真实能力生成档位表（已去重、按比例升序）。
     *
     * @return 长度 >= 1；长度为 1 时调用方应隐藏整条焦段栏
     */
    fun levels(minZoomRatio: Float, maxZoomRatio: Float): List<Level> {
        val lo = if (minZoomRatio.isFinite() && minZoomRatio > 0f) {
            minZoomRatio
        } else {
            NORMAL_RATIO
        }
        val hi = if (maxZoomRatio.isFinite() && maxZoomRatio >= lo) {
            maxZoomRatio
        } else {
            lo
        }

        val result = mutableListOf<Level>()
        if (lo <= ULTRA_WIDE_THRESHOLD) {
            // 0.6x 只在真机支持时才行：设备最小 0.65 就取 0.65，绝不硬拉超范围
            result += Level(
                ratio = maxOf(ULTRA_WIDE_RATIO, lo).coerceAtMost(hi),
                label = ULTRA_WIDE_LABEL
            )
        }
        result += Level(ratio = NORMAL_RATIO.coerceIn(lo, hi), label = NORMAL_LABEL)
        if (hi >= TELE_THRESHOLD) {
            result += Level(ratio = TELE_RATIO.coerceIn(lo, hi), label = TELE_LABEL)
        }
        // 极端机型（如 min=max=0.6）会让两档重合，去重避免出现两个一模一样的按钮
        return result.distinctBy { (it.ratio * 100f).roundToInt() }
    }

    /** 当前比例是否落在某个档位上（用于高亮） */
    fun isActive(level: Level, currentRatio: Float): Boolean =
        abs(level.ratio - currentRatio) < 0.011f

    /** 档位标签：`0.6x` / `1x` / `2x`（整数不带小数点） */
    fun label(ratio: Float): String {
        if (!ratio.isFinite() || ratio <= 0f) return NORMAL_LABEL
        val rounded = (ratio * 10f).roundToInt()
        return if (rounded % 10 == 0) "${rounded / 10}x" else "${rounded / 10f}x"
    }
}
