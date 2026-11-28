package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 守住「投影链路不许出现多余镜像」。
 *
 * 背景：`orthoM` 的 bottom/top 曾写反，导致 MVP 的 2x2 行列式为 -1，
 * 整幅画面被垂直翻转（观感 = 180° 旋转 + 左右镜像），真机上必须手动「镜像 + 180°」才正常。
 * 这组用例把该约束钉死：任意传感器旋转、屏幕旋转、手动补转组合下，行列式必须恒为正。
 */
class CameraMvpTest {

    private val buffer = 1600 to 1200 // 小米 14 竖屏：横缓冲
    private val portraitCanvas = 1080 to 1440
    private val landscapeCanvas = 1920 to 1080

    private fun mvpFor(
        textureRotation: Int,
        surfaceRotation: Int,
        manual: Int,
        surface: Pair<Int, Int>,
        bufferSize: Pair<Int, Int> = buffer
    ): FloatArray {
        val (bw, bh) = bufferSize
        val viewport = CameraFit.viewportRotation(
            textureRotationDegrees = textureRotation,
            surfaceRotationDegrees = surfaceRotation,
            manualRotationDegrees = manual
        )
        val crop = CameraFit.centerCropRect(bw, bh, surface.first, surface.second, viewport)
        return CameraMvp.build(
            captureWidth = bw.toFloat(),
            captureHeight = bh.toFloat(),
            crop = crop,
            viewportRotation = viewport,
            textureRotationDegrees = textureRotation
        )
    }

    /** 把一条四边形顶点（NDC）投到屏幕坐标 */
    private fun project(mvp: FloatArray, x: Float, y: Float): FloatArray {
        val cx = mvp[0] * x + mvp[4] * y + mvp[12]
        val cy = mvp[1] * x + mvp[5] * y + mvp[13]
        val cw = mvp[3] * x + mvp[7] * y + mvp[15]
        return floatArrayOf(cx / cw, cy / cw)
    }

    /** 四个角点投影后的有向面积；镜像会让符号翻转 */
    private fun signedArea(mvp: FloatArray): Float {
        val corners = listOf(
            floatArrayOf(-1f, -1f),
            floatArrayOf(1f, -1f),
            floatArrayOf(1f, 1f),
            floatArrayOf(-1f, 1f)
        )
        var area = 0f
        for (i in corners.indices) {
            val a = project(mvp, corners[i][0], corners[i][1])
            val b = project(mvp, corners[(i + 1) % corners.size][0], corners[(i + 1) % corners.size][1])
            area += a[0] * b[1] - b[0] * a[1]
        }
        return area / 2f
    }

    @Test
    fun testMvpDeterminantIsPositiveForEveryRotation() {
        val rotations = listOf(0, 90, 180, 270)
        val surfaces = listOf(portraitCanvas, landscapeCanvas, 1200 to 2296, 2400 to 1080)
        for (textureRotation in rotations) {
            for (surfaceRotation in rotations) {
                for (manual in listOf(0, 90, 180, 270)) {
                    for (surface in surfaces) {
                        val mvp = mvpFor(textureRotation, surfaceRotation, manual, surface)
                        val det = MatrixMath.determinant2x2(mvp)
                        assertTrue(
                            "出现镜像：textureRotation=$textureRotation surfaceRotation=$surfaceRotation " +
                                "manual=$manual surface=$surface det=$det",
                            det > 0f
                        )
                    }
                }
            }
        }
    }

    @Test
    fun testProjectedQuadKeepsWindingForEveryRotation() {
        val rotations = listOf(0, 90, 180, 270)
        for (textureRotation in rotations) {
            for (surfaceRotation in rotations) {
                for (manual in listOf(0, 90, 180, 270)) {
                    val mvp = mvpFor(textureRotation, surfaceRotation, manual, portraitCanvas)
                    val area = signedArea(mvp)
                    assertTrue(
                        "四边形绕向被翻转：textureRotation=$textureRotation " +
                            "surfaceRotation=$surfaceRotation manual=$manual area=$area",
                        area > 0f
                    )
                }
            }
        }
    }

    @Test
    fun testFourByFourSamplePointsStayInsideClipSpace() {
        // 裁剪后整块缓冲区必须刚好铺满视口：四个角落在 NDC 的四个角上
        val mvp = mvpFor(textureRotation = 270, surfaceRotation = 0, manual = 0, surface = portraitCanvas)
        val area = signedArea(mvp)
        assertEquals("满幅场景的投影面积应为 4（NDC 2x2）", 4f, area, 0.001f)
        for (corner in listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)) {
            val p = project(mvp, corner.first, corner.second)
            assertEquals(1f, abs(p[0]), 0.001f)
            assertEquals(1f, abs(p[1]), 0.001f)
        }
    }

    @Test
    fun testManualRotationBy180IsExactlyHalfTurn() {
        // 手动 180° 必须等价于把画面绕中心转半圈：p -> -p
        for (textureRotation in listOf(0, 90, 180, 270)) {
            val base = mvpFor(textureRotation, 0, 0, portraitCanvas)
            val turned = mvpFor(textureRotation, 0, 180, portraitCanvas)
            for (corner in listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)) {
                val a = project(base, corner.first, corner.second)
                val b = project(turned, corner.first, corner.second)
                assertEquals("manual=180 后 x 应取反（texRot=$textureRotation）", -a[0], b[0], 0.001f)
                assertEquals("manual=180 后 y 应取反（texRot=$textureRotation）", -a[1], b[1], 0.001f)
            }
        }
    }

    @Test
    fun testCropAspectMatchesTargetSoNoStretch() {
        // 不拉伸的充要条件：按视口旋转后的裁剪区宽高比 == 目标画布宽高比
        val targets = listOf(portraitCanvas, landscapeCanvas, 1200 to 2296, 2400 to 1080)
        for (viewport in listOf(0, 90, 180, 270)) {
            for (target in targets) {
                val crop = CameraFit.centerCropRect(1600, 1200, target.first, target.second, viewport)
                val rotated = viewport % 180 != 0
                val cropW = if (rotated) crop.height else crop.width
                val cropH = if (rotated) crop.width else crop.height
                assertEquals(
                    "viewport=$viewport target=$target 裁剪区与画布比例不一致 → 必然拉伸",
                    target.first.toFloat() / target.second.toFloat(),
                    cropW / cropH,
                    0.002f
                )
            }
        }
    }

    @Test
    fun testDevicePortraitCaseUsesFullBufferWithoutCrop() {
        // 小米 14 竖屏：1600x1200 缓冲、view 270、画布 1080x1440（同为 3:4）→ 应零裁切
        val viewport = CameraFit.viewportRotation(270, 0, 0)
        val crop = CameraFit.centerCropRect(1600, 1200, 1080, 1440, viewport)
        assertTrue("3:4 画布不应裁掉画面：$crop", CameraFit.isFullCrop(crop, 1600, 1200))
    }

    @Test(expected = IllegalArgumentException::class)
    fun testOrthoRejectsInvertedVerticalBounds() {
        // 故意把 bottom/top 写反时必须立刻炸掉，而不是悄悄把画面翻过来
        MatrixMath.orthoM(FloatArray(16), 0, -1f, 1f, 1f, -1f, 0f, 1f)
    }

    @Test
    fun testOrthoWithCorrectOrderHasPositiveDeterminant() {
        val m = FloatArray(16)
        MatrixMath.orthoM(m, 0, -540f, 540f, -720f, 720f, 0f, 1f)
        val det = MatrixMath.determinant2x2(m)
        assertTrue("正序正交投影行列式必须为正，实际 $det", det > 0f)
    }

    // ---------------------------------------------------------------- 四档手动旋转

    private val manualAngles = listOf(0, 90, 180, 270)

    @Test
    fun testManualRotationEntersViewportUnchanged() {
        // 手动角必须原样叠加到视口旋转上，不能被"收敛到 0/180"的旧逻辑吞掉
        for (manual in manualAngles) {
            val viewport = CameraFit.viewportRotation(
                textureRotationDegrees = 270,
                surfaceRotationDegrees = 0,
                manualRotationDegrees = manual
            )
            assertEquals("manual=$manual 的视口角不对", (270 + manual) % 360, viewport)
        }
    }

    @Test
    fun testManualRotationCropAspectMatchesCanvasForAllAngles() {
        // 不拉伸的充要条件：按视口旋转后的裁剪区宽高比 == 目标画布宽高比
        val canvas = portraitCanvas
        for (manual in manualAngles) {
            val viewport = CameraFit.viewportRotation(270, 0, manual)
            val crop = CameraFit.centerCropRect(1600, 1200, canvas.first, canvas.second, viewport)
            val rotated = viewport % 180 != 0
            val cropW = if (rotated) crop.height else crop.width
            val cropH = if (rotated) crop.width else crop.height
            assertEquals(
                "manual=$manual viewport=$viewport 裁剪区与画布比例不一致 → 拉伸",
                canvas.first.toFloat() / canvas.second.toFloat(),
                cropW / cropH,
                0.003f
            )
            assertTrue("裁剪区越界：$crop", crop.left >= -0.01f && crop.top >= -0.01f)
            assertTrue(
                "裁剪区越界：$crop",
                crop.right <= 1600.01f && crop.bottom <= 1200.01f
            )
        }
    }

    @Test
    fun testQuarterTurnCropsWhileHalfTurnKeepsFullFrame() {
        // 90/270：画面转成横的，要铺满竖屏画布只能裁两侧 —— 这是"真的转了"的证据。
        // 0/180：转完仍是 3:4，满幅不裁。
        val canvas = portraitCanvas
        for (manual in listOf(0, 180)) {
            val viewport = CameraFit.viewportRotation(270, 0, manual)
            val crop = CameraFit.centerCropRect(1600, 1200, canvas.first, canvas.second, viewport)
            assertTrue("manual=$manual 不该裁切：$crop", CameraFit.isFullCrop(crop, 1600, 1200))
        }
        for (manual in listOf(90, 270)) {
            val viewport = CameraFit.viewportRotation(270, 0, manual)
            val crop = CameraFit.centerCropRect(1600, 1200, canvas.first, canvas.second, viewport)
            val area = crop.width * crop.height
            assertTrue(
                "manual=$manual 应该裁掉一部分（否则说明角度没生效）：$crop",
                area < 1600f * 1200f - 1f
            )
            // 裁剪只能是"收窄"，不能超出缓冲区
            assertTrue("裁剪不应放大：$crop", crop.width <= 1600.01f && crop.height <= 1200.01f)
        }
    }

    @Test
    fun testManualRotationFillsCanvasWithoutMirrorForAllAngles() {
        // 裁剪是靠"投影范围小于缓冲区"实现的：四边形在 NDC 上会按比例溢出屏幕，
        // 溢出比例必须精确等于 缓冲区/裁剪区，才说明既没留黑边也没被拉伸。
        val (bw, bh) = buffer
        for (manual in manualAngles) {
            val viewport = CameraFit.viewportRotation(270, 0, manual)
            val crop = CameraFit.centerCropRect(bw, bh, portraitCanvas.first, portraitCanvas.second, viewport)
            val cropW = if (viewport % 180 != 0) crop.height else crop.width
            val cropH = if (viewport % 180 != 0) crop.width else crop.height
            val expectedArea = 4f * (bw / cropW) * (bh / cropH)

            val mvp = mvpFor(textureRotation = 270, surfaceRotation = 0, manual = manual, surface = portraitCanvas)
            assertEquals(
                "manual=$manual 的缩放比例与裁剪区不一致",
                expectedArea,
                signedArea(mvp),
                0.01f
            )
            assertTrue(
                "manual=$manual 画面没盖满屏幕（会露黑边），面积=${signedArea(mvp)}",
                signedArea(mvp) >= 4f - 0.01f
            )
            assertTrue(
                "manual=$manual 引入了镜像，det=${MatrixMath.determinant2x2(mvp)}",
                MatrixMath.determinant2x2(mvp) > 0f
            )
        }
    }

    @Test
    fun testLandscapeCanvasWithQuarterTurnHasNoStretch() {
        // 横屏工位：1920x1080 画布 + 90° 手动旋转，同样只能等比裁剪
        for (manual in manualAngles) {
            val viewport = CameraFit.viewportRotation(270, 90, manual)
            val crop = CameraFit.centerCropRect(1600, 1200, landscapeCanvas.first, landscapeCanvas.second, viewport)
            val rotated = viewport % 180 != 0
            val cropW = if (rotated) crop.height else crop.width
            val cropH = if (rotated) crop.width else crop.height
            assertEquals(
                "manual=$manual surfaceRotation=90 裁剪比例与画布不一致",
                landscapeCanvas.first.toFloat() / landscapeCanvas.second.toFloat(),
                cropW / cropH,
                0.003f
            )
        }
    }
}
