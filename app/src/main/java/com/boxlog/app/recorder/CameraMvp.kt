package com.boxlog.app.recorder

/**
 * 相机四边形 MVP 的唯一生成处（纯逻辑，可 JVM 单测）。
 *
 * 与 CameraX 官方 OpenGL 渲染模型一致：
 * - 纹理旋转已由 `SurfaceTexture.getTransformMatrix()` 承担，这里只负责**摆正 + 裁剪**；
 * - Model：把 NDC 映射到缓冲区像素坐标，并抵消纹理里已含的旋转；
 * - View：把镜头对准裁剪区中心，`up` 决定画面朝上方向；
 * - Projection：正交投影到裁剪区（90°/270° 时宽高互换）。
 *
 * 约束：整条链路只允许旋转与等比缩放，**任何一步都不许引入镜像**，
 * 因此最终 MVP 的 2x2 子阵行列式必须恒为正（见 [MatrixMath.determinant2x2]）。
 */
object CameraMvp {

    /** viewport（显示旋转）0/90/180/270 对应的画面「上」方向 */
    fun upVector(viewportRotation: Int): FloatArray = when (((viewportRotation % 360) + 360) % 360) {
        90 -> UP_90
        180 -> UP_180
        270 -> UP_270
        else -> UP_0
    }

    /**
     * @param captureWidth  相机缓冲区宽（像素）
     * @param captureHeight 相机缓冲区高（像素）
     * @param crop          要显示的那块缓冲区区域（像素坐标，y 向下）
     * @param viewportRotation 视口旋转角（已在 [CameraFit.viewportRotation] 里算好，含手动补转）
     * @param textureRotationDegrees 从 stMatrix 反解出的纹理旋转角
     */
    fun build(
        captureWidth: Float,
        captureHeight: Float,
        crop: CameraFit.Rect,
        viewportRotation: Int,
        textureRotationDegrees: Int
    ): FloatArray {
        val viewport = ((viewportRotation % 360) + 360) % 360
        val rotate = FloatArray(16)
        val translateScale = FloatArray(16)
        val model = FloatArray(16)
        val view = FloatArray(16)
        val viewModel = FloatArray(16)
        val projection = FloatArray(16)

        // 世界坐标 = 相机缓冲区像素坐标；先抵消 stMatrix 已含的旋转。
        MatrixMath.setRotateM(
            rotate, 0,
            -(180 - textureRotationDegrees).toFloat(),
            0f, 0f, 1f
        )
        MatrixMath.identityM(translateScale, 0)
        MatrixMath.translateM(
            translateScale, 0,
            captureWidth / 2f, captureHeight / 2f, 0f
        )
        MatrixMath.scaleM(
            translateScale, 0,
            captureWidth / 2f, captureHeight / 2f, 1f
        )
        MatrixMath.multiplyMM(model, 0, translateScale, 0, rotate, 0)

        val up = upVector(viewport)
        MatrixMath.setLookAtM(
            view, 0,
            crop.centerX, crop.centerY, 1f,
            crop.centerX, crop.centerY, 0f,
            up[0], up[1], up[2]
        )

        var viewportWidth = crop.width
        var viewportHeight = crop.height
        if (viewport % 180 != 0) {
            viewportWidth = crop.height
            viewportHeight = crop.width
        }
        // 退化裁剪（极端比例/0 尺寸）时也不能让投影崩掉，下限保 1 像素
        viewportWidth = viewportWidth.coerceAtLeast(1f)
        viewportHeight = viewportHeight.coerceAtLeast(1f)

        // bottom 必须小于 top：写反会让 y 轴反向，整幅画面被镜像
        // （观感就是 180° 旋转 + 左右翻转），这是历史 bug 的根源。
        MatrixMath.orthoM(
            projection, 0,
            -viewportWidth / 2f,
            viewportWidth / 2f,
            -viewportHeight / 2f,
            viewportHeight / 2f,
            0f, 1f
        )

        MatrixMath.multiplyMM(viewModel, 0, view, 0, model, 0)
        val mvp = FloatArray(16)
        MatrixMath.multiplyMM(mvp, 0, projection, 0, viewModel, 0)
        return mvp
    }

    private val UP_0 = floatArrayOf(0f, -1f, 0f, 0f)
    private val UP_90 = floatArrayOf(1f, 0f, 0f, 0f)
    private val UP_180 = floatArrayOf(0f, 1f, 0f, 0f)
    private val UP_270 = floatArrayOf(-1f, 0f, 0f, 0f)
}
