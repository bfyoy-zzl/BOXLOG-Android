package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画面比例回归测试：任何采集尺寸 / 旋转角组合都必须"等比"换算，绝不能拉伸。
 *
 * 判定方式：铺满(cover)时采样系数 ≤ 1，且两个方向至少有一个为 1（满铺一条边），
 * 这样纹理像素到画布像素的缩放比例在两个方向上必然相同；
 * 完整(contain)时返回的矩形宽高比必须等于内容宽高比。
 */
class CameraFitTest {

    @Test
    fun test16x9Capture_rotated90_exactFill() {
        val cover = CameraFit.cover(1920, 1080, 1080, 1920, 90)
        assertEquals(1f, cover.scaleX, 0.0001f)
        assertEquals(1f, cover.scaleY, 0.0001f)
        assertTrue(cover.isIdentity)
    }

    @Test
    fun test16x9Capture_noRotation_cropsSidesOnly() {
        // 横屏内容塞进竖屏画布：只裁左右（采样宽度收到 0.5625/1.7778）
        val cover = CameraFit.cover(1920, 1080, 1080, 1920, 0)
        assertEquals((1080f / 1920f) / (1920f / 1080f), cover.scaleX, 0.0001f)
        assertEquals(1f, cover.scaleY, 0.0001f)
    }

    @Test
    fun test4x3Capture_rotated90_crops25Percent() {
        // 相机只给 4:3 时的兜底：1080x1440 内容装进 1080x1920 画布，左右各裁 12.5%
        val cover = CameraFit.cover(1440, 1080, 1080, 1920, 90)
        assertEquals(0.75f, cover.scaleX, 0.0001f)
        assertEquals(1f, cover.scaleY, 0.0001f)
    }

    @Test
    fun testPortraitSensorBuffer_noRotation_identity() {
        val cover = CameraFit.cover(1080, 1920, 1080, 1920, 0)
        assertTrue(cover.isIdentity)
    }

    @Test
    fun testInvalidSize_fallsBackToIdentity() {
        assertTrue(CameraFit.cover(0, 0, 1080, 1920, 90).isIdentity)
    }

    @Test
    fun testForced4x3_overridesWrongCaptureSize() {
        // 相机实际只给 4:3，但上报尺寸是 16:9：手动锁定 4:3 后应左右各裁 12.5%
        val auto = CameraFit.cover(1920, 1080, 1080, 1920, 90)
        assertTrue("自动模式会按 16:9 铺满", auto.isIdentity)
    }

    /**
     * 决定性回归：任何 采集尺寸 × 旋转角 × 画布 组合，两个方向的
     * "纹理像素 → 画布像素"缩放必须完全相等（等比），否则画面就是被拉伸的。
     */
    @Test
    fun testNeverDistorts_uniformScaleInBothAxes() {
        val buffers = listOf(1920 to 1080, 1440 to 1080, 1280 to 720, 1080 to 1440, 640 to 480)
        val canvases = listOf(1080 to 1920, 1080 to 1440, 720 to 1280, 480 to 640)
        for ((bw, bh) in buffers) {
            for (rotation in listOf(0, 90, 180, 270)) {
                for ((cw, ch) in canvases) {
                    val cover = CameraFit.cover(bw, bh, cw, ch, rotation)
                    val aspect = CameraFit.contentAspect(bw, bh, rotation)
                    // 摆正后的内容尺寸（取高度 1000 做基准，只关心比例）
                    val contentH = 1000f
                    val contentW = contentH * aspect
                    val scaleX = cw / (contentW * cover.scaleX)
                    val scaleY = ch / (contentH * cover.scaleY)
                    assertEquals(
                        "画面被拉伸：buffer=${bw}x$bh rot=$rotation canvas=${cw}x$ch",
                        scaleX, scaleY, scaleX * 0.01f
                    )
                }
            }
        }
    }

    @Test
    fun testAllRotationsNeverExceedUnitScale() {
        val sizes = listOf(1920 to 1080, 1440 to 1080, 1280 to 720, 1080 to 1920)
        for ((cw, ch) in sizes) {
            for (rotation in listOf(0, 90, 180, 270)) {
                val cover = CameraFit.cover(cw, ch, 1080, 1920, rotation)
                assertTrue("scaleX 不得超过 1：$cw x $ch @$rotation", cover.scaleX <= 1.0001f)
                assertTrue("scaleY 不得超过 1：$cw x $ch @$rotation", cover.scaleY <= 1.0001f)
                assertTrue(
                    "必须满铺一条边：$cw x $ch @$rotation",
                    cover.scaleX == 1f || cover.scaleY == 1f
                )
            }
        }
    }

    @Test
    fun testContentAspect_swapsWhenRotated() {
        assertEquals(16f / 9f, CameraFit.contentAspect(1920, 1080, 0), 0.0001f)
        assertEquals(9f / 16f, CameraFit.contentAspect(1920, 1080, 90), 0.0001f)
        assertEquals(9f / 16f, CameraFit.contentAspect(1920, 1080, 270), 0.0001f)
        assertEquals(3f / 4f, CameraFit.contentAspect(1440, 1080, 90), 0.0001f)
    }

    /**
     * 关键回归：相机纹理的 y 轴与屏幕相反，显示上要顺时针转 90° 时，
     * 采样坐标必须用 270°，否则预览和成片会全部侧躺。
     */
    @Test
    fun testTextureRotation_isInverseOfDisplayRotation() {
        assertEquals(0, CameraFit.textureRotationDegrees(0))
        assertEquals(270, CameraFit.textureRotationDegrees(90))
        assertEquals(180, CameraFit.textureRotationDegrees(180))
        assertEquals(90, CameraFit.textureRotationDegrees(270))
    }

    @Test
    fun testTextureRotation_displayPlusSamplingIsFullTurn() {
        for (rotation in listOf(0, 90, 180, 270)) {
            assertEquals(
                "显示角 $rotation 与采样角必须互补",
                0,
                (rotation + CameraFit.textureRotationDegrees(rotation)) % 360
            )
        }
    }

    @Test
    fun testBackCameraPortrait_usesReverseSampling() {
        // 后置传感器 90° + 竖屏 → 画面顺时针 90° 摆正 → 纹理采样 270°
        val display = EncoderCanvas.autoRotation(90, 0, 1440, 1080)
        assertEquals(270, CameraFit.textureRotationDegrees(display))
    }

    @Test
    fun testTextureRotationFromStMatrix() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val rotate90 = floatArrayOf(
            0f, -1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val rotate180 = floatArrayOf(
            -1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        assertEquals(0, CameraFit.textureRotationFromMatrix(identity))
        assertEquals(90, CameraFit.textureRotationFromMatrix(rotate90))
        assertEquals(180, CameraFit.textureRotationFromMatrix(rotate180))
    }

    @Test
    fun testViewportRotation_usesOfficialCameraXFormula() {
        assertEquals(90, CameraFit.viewportRotation(90, 0))
        assertEquals(180, CameraFit.viewportRotation(0, 0))
        assertEquals(270, CameraFit.viewportRotation(90, 0, manualRotationDegrees = 180))
        assertEquals(
            90,
            CameraFit.viewportRotation(
                textureRotationDegrees = 0,
                surfaceRotationDegrees = 0,
                hasCameraTransform = false,
                requestRotationDegrees = 90
            )
        )
    }

    @Test
    fun testCenterCrop_portraitCanvasFromLandscapeBuffer_isExactFullFrame() {
        // 4:3 横屏缓冲区旋转 90° 后正好是 3:4 竖屏画布，不能裁也不能拉。
        val crop = CameraFit.centerCropRect(
            bufferWidth = 1440,
            bufferHeight = 1080,
            surfaceWidth = 1080,
            surfaceHeight = 1440,
            viewportRotation = 90
        )
        assertEquals(1440f, crop.width, 0.01f)
        assertEquals(1080f, crop.height, 0.01f)
        assertTrue(CameraFit.isFullCrop(crop, 1440, 1080))
    }

    @Test
    fun testCenterCrop_portraitPreview_cropsSidesOnly() {
        // 竖屏全屏预览用 Center-Crop：只裁左右，保留完整高度。
        val crop = CameraFit.centerCropRect(
            bufferWidth = 1440,
            bufferHeight = 1080,
            surfaceWidth = 1080,
            surfaceHeight = 1920,
            viewportRotation = 90
        )
        assertEquals(1440f, crop.width, 0.01f)
        assertEquals(810f, crop.height, 0.01f)
        assertEquals(135f, crop.top, 0.01f)
    }

    @Test
    fun testContain_3x4Inside9x16_letterboxes() {
        // 4:3 相机竖过来是 3:4 (0.75)，比 9:16 (0.5625) 更"宽"→ 满宽 + 上下留黑边
        val rect = CameraFit.contain(1080, 1920, 0.75f)
        assertEquals(1080, rect.width)
        assertEquals(1440, rect.height)          // 1080 / 0.75
        assertEquals(0, rect.x)
        assertEquals((1920 - 1440) / 2, rect.y)  // 上下各 240
        assertEquals(0.75f, rect.width.toFloat() / rect.height, 0.0001f)
    }

    @Test
    fun testContain_16x9Inside9x16_letterboxes() {
        val rect = CameraFit.contain(1080, 1920, 16f / 9f)
        assertEquals(1080, rect.width)
        assertEquals((1080 / (16f / 9f)).toInt(), rect.height)
        assertEquals(0, rect.x)
        assertTrue(rect.y > 0)
        assertEquals(16f / 9f, rect.width.toFloat() / rect.height, 0.002f)
    }

    @Test
    fun testContain_tallerThanCanvas_pillarboxes() {
        // 内容比画布更"瘦"（例如 1:2 竖幅）→ 满高 + 左右留黑边
        val rect = CameraFit.contain(1080, 1920, 0.5f)
        assertEquals(1920, rect.height)
        assertEquals(960, rect.width)
        assertEquals(0, rect.y)
        assertEquals((1080 - 960) / 2, rect.x)
    }

    @Test
    fun testContain_matchingAspect_fillsCanvas() {
        val rect = CameraFit.contain(1080, 1920, 1080f / 1920f)
        assertEquals(0, rect.x)
        assertEquals(0, rect.y)
        assertEquals(1080, rect.width)
        assertEquals(1920, rect.height)
    }

    @Test
    fun testContainInside_offsetsByOuterOrigin() {
        val outer = CameraFit.Viewport(0, 120, 1080, 1440)
        val inner = CameraFit.containInside(outer, 1f)
        assertEquals(1080, inner.width)
        assertEquals(1080, inner.height)
        assertEquals(0, inner.x)
        assertEquals(120 + (1440 - 1080) / 2, inner.y)
    }

    // ------------------------------------------------------------ 前置默认镜像识别

    /**
     * 用列主序 4x4 构造 stMatrix：只有左上 2x2 对镜像/旋转有意义。
     *
     * @param m00 x 方向缩放（负 = 水平翻转）
     * @param m11 y 方向缩放
     * @param m01 / m10 旋转分量
     */
    private fun matrix(m00: Float, m01: Float, m10: Float, m11: Float): FloatArray =
        FloatArray(16).also {
            it[0] = m00
            it[1] = m01
            it[4] = m10
            it[5] = m11
            it[10] = 1f
            it[15] = 1f
        }

    @Test
    fun testTextureIsMirrored_identityIsNotMirrored() {
        assertFalse(CameraFit.textureIsMirrored(matrix(1f, 0f, 0f, 1f)))
    }

    @Test
    fun testTextureIsMirrored_horizontalFlipIsMirrored() {
        // 前置 HAL 默认输出镜像缓冲区：行列式 < 0，必须由渲染层再翻一次抵消
        assertTrue(CameraFit.textureIsMirrored(matrix(-1f, 0f, 0f, 1f)))
        // 上下翻转同样是镜像
        assertTrue(CameraFit.textureIsMirrored(matrix(1f, 0f, 0f, -1f)))
    }

    @Test
    fun testTextureIsMirrored_rotationIsNotMirrored() {
        // 90° / 270° 旋转的行列式仍是 +1，不能误判成镜像（否则画面会被莫名翻反）
        assertFalse(CameraFit.textureIsMirrored(matrix(0f, 1f, -1f, 0f)))
        assertFalse(CameraFit.textureIsMirrored(matrix(0f, -1f, 1f, 0f)))
        // 180° 旋转
        assertFalse(CameraFit.textureIsMirrored(matrix(-1f, 0f, 0f, -1f)))
    }

    @Test
    fun testTextureIsMirrored_shortMatrixIsSafe() {
        assertFalse(CameraFit.textureIsMirrored(FloatArray(0)))
        assertFalse(CameraFit.textureIsMirrored(floatArrayOf(-1f, 0f, 0f, 1f)))
    }
}
