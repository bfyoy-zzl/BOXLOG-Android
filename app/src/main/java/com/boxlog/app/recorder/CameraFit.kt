package com.boxlog.app.recorder

import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 相机画面到编码画布的等比换算。
 *
 * 相机采集比例与编码画布比例几乎从不相等（16:9 采集 vs 9:16 竖屏画布），
 * 直接铺满会把画面拉伸。这里只做**等比**换算：
 * - [cover]：居中裁剪铺满（默认，画面不留黑边）；
 * - [contain]：完整装进画布（必要时留黑边）。
 *
 * 纯计算、无 Android 依赖，可直接 JVM 单测。
 */
object CameraFit {

    /** 浮点矩形（避免纯逻辑层依赖 Android RectF） */
    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
        val centerX: Float get() = (left + right) / 2f
        val centerY: Float get() = (top + bottom) / 2f
    }

    /** 纹理采样坐标在 x / y 方向需要乘的系数（1 表示不裁剪） */
    data class Cover(val scaleX: Float, val scaleY: Float) {
        val isIdentity: Boolean get() = scaleX == 1f && scaleY == 1f
    }

    /** 画布内的居中矩形（GL 视口，原点在左下角） */
    data class Viewport(val x: Int, val y: Int, val width: Int, val height: Int)

    /**
     * 从 `SurfaceTexture.getTransformMatrix()` 提取纹理已有的旋转角。
     *
     * 相机 OES 纹理矩阵本身可能已经包含传感器方向旋转，渲染时**不能再叠加一次**。
     * 这里按 CameraX 官方做法，把 (0, 1) 方向向量送入矩阵，归一化后取整查表。
     *
     * 返回 0/90/180/270；矩阵不是纯 90° 倍数时返回 0，并由调用方记录原始矩阵。
     */
    fun textureRotationFromMatrix(matrix: FloatArray): Int {
        if (matrix.size < 16) return 0
        // 列主序 4x4：方向向量 (0,1,0,0) 的 x/y 分量就是 m[4]/m[5]
        val x = matrix[4]
        val y = matrix[5]
        val length = hypot(x, y)
        if (length <= 0.000001f) return 0
        val sx = (x / length).roundToInt()
        val sy = (y / length).roundToInt()
        return when {
            sx == 0 && sy == 1 -> 0
            sx == 1 && sy == 0 -> 90
            sx == 0 && sy == -1 -> 180
            sx == -1 && sy == 0 -> 270
            else -> 0
        }
    }

    /**
     * 纹理矩阵是否已经带水平镜像（2×2 子阵行列式 < 0）。
     *
     * 前置摄像头的 HAL 常常直接输出镜像缓冲区（自拍预览习惯），此时 stMatrix
     * 的 `m00*m11 - m10*m01` 为负。画面里的文字会被左右翻反，所以必须由渲染层
     * **再翻一次抵消**；只有用户主动打开「左右镜像」时才允许最终是反的。
     *
     * 纯计算，可在 JVM 单测里用构造矩阵验证。
     */
    fun textureIsMirrored(matrix: FloatArray): Boolean {
        if (matrix.size < 16) return false
        val det = matrix[0] * matrix[5] - matrix[4] * matrix[1]
        return det < 0f
    }

    /**
     * 最终视口旋转角。
     *
     * 相机直连 Surface 时，纹理矩阵已经包含传感器方向，因此这里用 CameraX 官方公式
     * `180 - textureRotation + surfaceRotation`，再叠加用户手动 180°。
     */
    fun viewportRotation(
        textureRotationDegrees: Int,
        surfaceRotationDegrees: Int,
        manualRotationDegrees: Int = 0,
        hasCameraTransform: Boolean = true,
        requestRotationDegrees: Int = 0
    ): Int = if (hasCameraTransform) {
        normalize(180 - textureRotationDegrees + surfaceRotationDegrees + manualRotationDegrees)
    } else {
        normalize(requestRotationDegrees + manualRotationDegrees)
    }

    /**
     * 在相机缓冲区中计算目标视口对应的 Center-Crop 区域。
     *
     * 只做等比裁边，不改变像素宽高比。`viewportRotation` 为 90/270 时，
     * 目标视口的物理宽高先交换，与旋转后的有效画幅一致。
     */
    fun centerCropRect(
        bufferWidth: Int,
        bufferHeight: Int,
        surfaceWidth: Int,
        surfaceHeight: Int,
        viewportRotation: Int
    ): Rect {
        if (bufferWidth <= 0 || bufferHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
            return Rect(0f, 0f, bufferWidth.coerceAtLeast(1).toFloat(), bufferHeight.coerceAtLeast(1).toFloat())
        }
        val swapped = viewportRotation % 180 != 0
        val targetW = if (swapped) surfaceHeight.toFloat() else surfaceWidth.toFloat()
        val targetH = if (swapped) surfaceWidth.toFloat() else surfaceHeight.toFloat()
        val scale = minOf(bufferWidth / targetW, bufferHeight / targetH)
        val cropW = (targetW * scale).coerceAtMost(bufferWidth.toFloat())
        val cropH = (targetH * scale).coerceAtMost(bufferHeight.toFloat())
        val left = (bufferWidth - cropW) / 2f
        val top = (bufferHeight - cropH) / 2f
        return Rect(left, top, left + cropW, top + cropH)
    }

    /** 裁剪矩形是否等于整块缓冲区 */
    fun isFullCrop(rect: Rect, bufferWidth: Int, bufferHeight: Int): Boolean =
        rect.left <= 0.5f && rect.top <= 0.5f &&
            kotlin.math.abs(rect.width - bufferWidth) <= 1f &&
            kotlin.math.abs(rect.height - bufferHeight) <= 1f

    private fun normalize(degrees: Int): Int = ((degrees % 360) + 360) % 360

    /**
     * 画面摆正后（已旋转）在屏幕上的宽高比。
     *
     * 只接受**真实**采集尺寸：任何时候都不能拿"设置里选的比例"来覆盖它，
     * 否则一旦猜错，下面就会算出错误的采样系数，画面被拉去填满画布。
     *
     * @param captureWidth 相机缓冲区宽（传感器方向，未旋转）
     * @param captureHeight 相机缓冲区高
     * @param rotationDegrees 画面顺时针旋转角，90/270 时宽高互换
     */
    fun contentAspect(
        captureWidth: Int,
        captureHeight: Int,
        rotationDegrees: Int
    ): Float {
        if (captureWidth <= 0 || captureHeight <= 0) return 0f
        val swapped = rotationDegrees % 180 != 0
        return if (swapped) {
            captureHeight.toFloat() / captureWidth.toFloat()
        } else {
            captureWidth.toFloat() / captureHeight.toFloat()
        }
    }

    /**
     * 显示旋转角 → 纹理采样旋转角。
     *
     * 旧管线在 UV 上手工旋转，容易与 stMatrix 已含的旋转叠加。新管线不再使用这个函数；
     * 保留它只为兼容已有回归测试和排查旧版本行为。
     */
    fun textureRotationDegrees(rotationDegrees: Int): Int {
        val normalized = ((rotationDegrees % 360) + 360) % 360
        return (360 - normalized) % 360
    }

    /**
     * 等比铺满（cover）：采样区域按比例收窄，画面保持等比，绝不拉伸。
     *
     * @param viewWidth 编码画布宽
     * @param viewHeight 编码画布高
     */
    fun cover(
        captureWidth: Int,
        captureHeight: Int,
        viewWidth: Int,
        viewHeight: Int,
        rotationDegrees: Int
    ): Cover {
        if (viewWidth <= 0 || viewHeight <= 0) return Cover(1f, 1f)
        val aspect = contentAspect(captureWidth, captureHeight, rotationDegrees)
        if (aspect <= 0f) return Cover(1f, 1f)

        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        if (aspect > viewAspect) {
            // 内容更宽：左右裁掉，保留满高
            return Cover(viewAspect / aspect, 1f)
        }
        // 内容更高：上下裁掉，保留满宽
        return Cover(1f, aspect / viewAspect)
    }

    /**
     * 等比装下（contain）：返回内容在画布内的居中矩形，其余区域留黑。
     * 用于"完整显示画面、不许裁剪"的模式。
     */
    fun contain(viewWidth: Int, viewHeight: Int, aspect: Float): Viewport {
        if (viewWidth <= 0 || viewHeight <= 0 || aspect <= 0f) {
            return Viewport(0, 0, viewWidth.coerceAtLeast(0), viewHeight.coerceAtLeast(0))
        }
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        return if (aspect > viewAspect) {
            // 内容更宽：满宽，上下留边
            val height = (viewWidth / aspect).toInt().coerceIn(1, viewHeight)
            Viewport(0, (viewHeight - height) / 2, viewWidth, height)
        } else {
            // 内容更高：满高，左右留边
            val width = (viewHeight * aspect).toInt().coerceIn(1, viewWidth)
            Viewport((viewWidth - width) / 2, 0, width, viewHeight)
        }
    }

    /** 在 [outer] 内部再按 [aspect] 居中装下一个矩形（预览里套一层用） */
    fun containInside(outer: Viewport, aspect: Float): Viewport {
        val inner = contain(outer.width, outer.height, aspect)
        return Viewport(outer.x + inner.x, outer.y + inner.y, inner.width, inner.height)
    }
}
