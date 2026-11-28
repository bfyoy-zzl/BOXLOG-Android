package com.boxlog.app.recorder

/** 归一化坐标点（0f..1f），原点在左上角，x 向右、y 向下。 */
data class FocusPoint(val x: Float, val y: Float)

/**
 * 屏幕点击坐标 → 相机缓冲区归一化坐标的映射。
 *
 * 预览里看到的画面经历了三步变换（顺序不能颠倒）：
 * 1. 相机缓冲区按 `Center-Crop` 等比放大铺满整个预览窗口（多出来的部分被裁掉）；
 * 2. 叠加用户设置的「画面旋转」（0/90/180/270，顺时针）；
 * 3. 最后做水平镜像（shader 里乘在**旋转后**的 x 上）。
 *
 * 所以反解必须按相反顺序：先撤销镜像 → 再撤销旋转 → 最后把「被裁掉的两侧」补回来。
 * 只要其中一步搞错，点画面左边却对焦到右边（尤其 90°/270° 与镜像组合时）。
 *
 * 纯 Kotlin 实现，不依赖 Android，可直接 JVM 单测。
 */
object FocusMapping {

    /** 合法旋转角只有 0/90/180/270；其他值（含上一个版本遗留的 -1）按 0 处理。 */
    fun normalizeRotation(degrees: Int): Int {
        val normalized = ((degrees % 360) + 360) % 360
        return if (normalized % 90 == 0) normalized else 0
    }

    /**
     * @param tapX 视口内归一化横坐标（0 = 左边缘）
     * @param tapY 视口内归一化纵坐标（0 = 上边缘）
     * @param rotationDegrees 用户叠加的画面旋转（0/90/180/270）
     * @param mirror 画面是否水平镜像
     * @param viewAspect 预览窗口的宽高比（宽/高）
     * @param imageAspect 相机画面**摆正后**的宽高比（宽/高）
     */
    fun mapTapToImage(
        tapX: Float,
        tapY: Float,
        rotationDegrees: Int,
        mirror: Boolean,
        viewAspect: Float,
        imageAspect: Float
    ): FocusPoint {
        val rotation = normalizeRotation(rotationDegrees)
        val safeView = if (viewAspect.isFinite() && viewAspect > 0f) viewAspect else 1f
        val safeImage = if (imageAspect.isFinite() && imageAspect > 0f) imageAspect else 1f

        // 手动转 90/270 后画面宽高互换，铺满逻辑必须用「显示后的比例」
        val displayAspect = if (rotation % 180 == 0) safeImage else 1f / safeImage

        // Center-Crop 反解：把窗口归一化坐标换成「被显示图像」的归一化坐标
        // 以视口高度 = 1 为基准，图像等比放大到刚好盖住视口
        val scale = maxOf(safeView / displayAspect, 1f)
        val displayedWidth = displayAspect * scale
        val displayedHeight = scale

        val tapXc = tapX.coerceIn(0f, 1f)
        val tapYc = tapY.coerceIn(0f, 1f)
        val imageX = ((tapXc * safeView) + (displayedWidth - safeView) / 2f) / displayedWidth
        val imageY = ((tapYc * 1f) + (displayedHeight - 1f) / 2f) / displayedHeight

        // 1) 撤销镜像（镜像作用在旋转后的显示坐标上）
        val unMirroredX = if (mirror) 1f - imageX else imageX
        val unMirroredY = imageY

        // 2) 撤销旋转：显示坐标 → 相机缓冲区坐标
        //    正向「顺时针转 90°」= (u,v) -> (1-v, u)，其余档位按同一规则推导
        val sourceX: Float
        val sourceY: Float
        when (rotation) {
            90 -> {
                sourceX = unMirroredY
                sourceY = 1f - unMirroredX
            }

            180 -> {
                sourceX = 1f - unMirroredX
                sourceY = 1f - unMirroredY
            }

            270 -> {
                sourceX = 1f - unMirroredY
                sourceY = unMirroredX
            }

            else -> {
                sourceX = unMirroredX
                sourceY = unMirroredY
            }
        }

        return FocusPoint(
            x = sourceX.coerceIn(0f, 1f),
            y = sourceY.coerceIn(0f, 1f)
        )
    }
}
