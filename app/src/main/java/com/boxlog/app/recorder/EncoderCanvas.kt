package com.boxlog.app.recorder

import kotlin.math.roundToInt

/**
 * 录制画布（编码分辨率）推算。
 *
 * **铁律：画布尺寸必须等于"相机缓冲区旋转之后"的尺寸。**
 *
 * 相机缓冲区（例如 1440×1080）被 GL 按 `rotation` 旋转后，有效尺寸会变成
 * 1080×1440。只有当编码画布正好等于这个尺寸时，纹理采样坐标与画布像素才是
 * 1:1 映射 —— 既不裁剪，也不可能拉伸。
 *
 * 一旦画布比例与"旋转后的缓冲区比例"不一致（例如缓冲区是 4:3、画布是 9:16），
 * 采样坐标就要强行拉伸去填满画布，成片必然变形。历史上多次出现"画面被拉长"，
 * 根因都是这里对不上。
 *
 * 纯计算、无 Android 依赖，可直接 JVM 单测。
 */
object EncoderCanvas {

    /** 画布短边目标像素（竖屏宽度） */
    const val TARGET_SHORT_SIDE = 1080

    /**
     * @param bufferWidth 相机缓冲区宽（**真实尺寸**，不是设置里选的比例）
     * @param bufferHeight 相机缓冲区高
     * @param rotationDegrees 画面顺时针旋转角，90/270 时宽高互换
     * @param targetShortSide 短边目标像素
     * @return 编码画布 (width, height)，宽高均为偶数
     */
    fun canvasFor(
        bufferWidth: Int,
        bufferHeight: Int,
        rotationDegrees: Int,
        targetShortSide: Int = TARGET_SHORT_SIDE
    ): Pair<Int, Int> {
        if (bufferWidth <= 0 || bufferHeight <= 0) {
            return even(targetShortSide) to even(targetShortSide * 4 / 3)
        }
        val normalized = ((rotationDegrees % 360) + 360) % 360
        val swapped = normalized % 180 != 0
        val rotatedWidth = if (swapped) bufferHeight else bufferWidth
        val rotatedHeight = if (swapped) bufferWidth else bufferHeight
        val shortSide = minOf(rotatedWidth, rotatedHeight).coerceAtLeast(1)
        val scale = targetShortSide.toFloat() / shortSide
        return even((rotatedWidth * scale).roundToInt()) to
            even((rotatedHeight * scale).roundToInt())
    }

    /**
     * 旋转的**奇偶性**（0 或 90）。
     *
     * 画布是按某个奇偶性建好的（例如横屏缓冲区 + 90° → 画布竖屏）。
     * 之后无论用户怎么点旋转，都只能在同一奇偶性内变化（θ 或 θ+180），
     * 否则画布与画面轴对不上，画面立刻变形。
     */
    fun rotationParity(rotationDegrees: Int): Int =
        if (((rotationDegrees % 360) + 360) % 360 % 180 == 0) 0 else 90

    /**
     * 把任意角度收敛到与 [parity] 相同的奇偶性。
     *
     * 奇偶性一致时原样返回；不一致时只偏 90°（不是 180°），
     * 因为"偏 180°"改变的是奇偶性以外的东西——那恰好是画面被掰歪的原因。
     */
    fun snapToParity(rotationDegrees: Int, parity: Int): Int {
        val normalized = ((rotationDegrees % 360) + 360) % 360
        if (rotationParity(normalized) == rotationParity(parity)) return normalized
        return (normalized + 90) % 360
    }

    /**
     * 自动摆正角度。
     *
     * - 缓冲区仍是传感器方向（横屏）→ 顺时针转 `sensor − display` 度即可摆正；
     * - 缓冲区**已经是竖屏**（相机 HAL 自己转过了）→ 只需 0/180 校正，
     *   绝不能再转 90°。
     *
     * 纯计算，便于在没有设备的 CI 上校验方向逻辑。
     */
    fun autoRotation(
        sensorOrientation: Int,
        displayRotation: Int,
        bufferWidth: Int,
        bufferHeight: Int
    ): Int {
        if (bufferHeight > bufferWidth && sensorOrientation % 180 != 0) return 0
        return ((sensorOrientation - displayRotation) % 360 + 360) % 360
    }

    private fun even(value: Int): Int = (value - (value % 2)).coerceAtLeast(2)
}
