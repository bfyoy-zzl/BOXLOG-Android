package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 录制画布回归测试。
 *
 * 铁律：画布尺寸 == 相机缓冲区"旋转之后"的尺寸。只要这条成立，
 * GL 里就是一次 1:1 映射，不可能出现拉伸。
 */
class EncoderCanvasTest {

    @Test
    fun testLandscape4x3_rotated90_givesPortrait3x4() {
        // 相机 1440×1080 + 90° → 画布 1080×1440
        val (w, h) = EncoderCanvas.canvasFor(1440, 1080, 90)
        assertEquals(1080, w)
        assertEquals(1440, h)
        assertEquals(3f / 4f, w.toFloat() / h, 0.0001f)
    }

    @Test
    fun testLandscape16x9_rotated90_givesPortrait9x16() {
        val (w, h) = EncoderCanvas.canvasFor(1920, 1080, 90)
        assertEquals(1080 to 1920, w to h)
    }

    @Test
    fun testLandscape_rotated270_sameAs90() {
        assertEquals(
            EncoderCanvas.canvasFor(1440, 1080, 90),
            EncoderCanvas.canvasFor(1440, 1080, 270)
        )
    }

    @Test
    fun testPortraitBuffer_noRotation_keepsPortrait() {
        // 相机 HAL 自己转过（缓冲区已是竖屏）→ 画布与缓冲区同尺寸
        val (w, h) = EncoderCanvas.canvasFor(1080, 1440, 0)
        assertEquals(1080 to 1440, w to h)
    }

    @Test
    fun testPortraitBuffer_rotated180_keepsPortrait() {
        val (w, h) = EncoderCanvas.canvasFor(1080, 1440, 180)
        assertEquals(1080 to 1440, w to h)
    }

    /**
     * 关键回归：画布比例必须等于"旋转后的缓冲区比例"。
     * 只要相等，采样就是 1:1，画面不可能被拉伸。
     */
    @Test
    fun testCanvasAspectAlwaysMatchesRotatedBuffer() {
        val buffers = listOf(1920 to 1080, 1440 to 1080, 1280 to 720, 1080 to 1440, 640 to 480)
        for ((bw, bh) in buffers) {
            for (rotation in listOf(0, 90, 180, 270)) {
                val (cw, ch) = EncoderCanvas.canvasFor(bw, bh, rotation)
                val swapped = rotation % 180 != 0
                val rotatedAspect =
                    if (swapped) bh.toFloat() / bw else bw.toFloat() / bh
                assertEquals(
                    "缓冲区 ${bw}x$bh 旋转 $rotation 后画布比例必须一致",
                    rotatedAspect,
                    cw.toFloat() / ch,
                    0.01f
                )
            }
        }
    }

    @Test
    fun test720pTarget_scalesBothDimensionsWithoutStretching() {
        val (w, h) = EncoderCanvas.canvasFor(1440, 1080, 90, targetShortSide = 720)
        assertEquals(720 to 960, w to h)
    }

    @Test
    fun testInvalidSize_fallsBackToSaneCanvas() {
        assertEquals(1080 to 1440, EncoderCanvas.canvasFor(0, 0, 90))
    }

    @Test
    fun testAlwaysEvenDimensions() {
        // 编码器要求宽高为偶数（H.264 4:2:0）
        for ((bw, bh) in listOf(1920 to 1080, 1280 to 720, 1440 to 1080, 1079 to 1919)) {
            for (rotation in listOf(0, 90, 180, 270)) {
                val (w, h) = EncoderCanvas.canvasFor(bw, bh, rotation)
                assertTrue("宽必须为偶数：$w", w % 2 == 0)
                assertTrue("高必须为偶数：$h", h % 2 == 0)
            }
        }
    }

    @Test
    fun testRotationParity() {
        assertEquals(0, EncoderCanvas.rotationParity(0))
        assertEquals(0, EncoderCanvas.rotationParity(180))
        assertEquals(90, EncoderCanvas.rotationParity(90))
        assertEquals(90, EncoderCanvas.rotationParity(270))
    }

    @Test
    fun testSnapToParity_neverBreaksCanvasAxis() {
        // 画布按 90° 奇偶性建立：只能落在 90/270
        assertEquals(90, EncoderCanvas.snapToParity(0, 90))
        assertEquals(90, EncoderCanvas.snapToParity(90, 90))
        assertEquals(270, EncoderCanvas.snapToParity(180, 90))
        assertEquals(270, EncoderCanvas.snapToParity(270, 90))
        // 画布按 0° 奇偶性建立：只能落在 0/180
        assertEquals(0, EncoderCanvas.snapToParity(0, 0))
        assertEquals(180, EncoderCanvas.snapToParity(90, 0))
        assertEquals(180, EncoderCanvas.snapToParity(180, 0))
        assertEquals(0, EncoderCanvas.snapToParity(270, 0))
    }

    @Test
    fun testSnapToParity_resultAlwaysKeepsParity() {
        for (parity in listOf(0, 90)) {
            for (requested in listOf(0, 90, 180, 270)) {
                val snapped = EncoderCanvas.snapToParity(requested, parity)
                assertEquals(
                    "请求 $requested 在 parity=$parity 下必须同奇偶",
                    EncoderCanvas.rotationParity(parity),
                    EncoderCanvas.rotationParity(snapped)
                )
            }
        }
    }

    // ------------------------------------------------------------ 自动摆正角度

    @Test
    fun testAutoRotation_backCameraPortraitScreen_is90() {
        // 后置传感器 90°、屏幕竖屏：缓冲区是横屏，需要顺时针转 90°
        assertEquals(
            90,
            EncoderCanvas.autoRotation(90, 0, bufferWidth = 1440, bufferHeight = 1080)
        )
    }

    @Test
    fun testAutoRotation_sensor0_stays0() {
        // 少数机型 SENSOR_ORIENTATION = 0：不需要旋转
        assertEquals(
            0,
            EncoderCanvas.autoRotation(0, 0, bufferWidth = 1440, bufferHeight = 1080)
        )
    }

    @Test
    fun testAutoRotation_bufferAlreadyPortrait_noExtra90() {
        // 相机 HAL 已经转过：缓冲区是竖屏时必须保持 0，否则会被再转一次变成侧躺
        assertEquals(
            0,
            EncoderCanvas.autoRotation(90, 0, bufferWidth = 1080, bufferHeight = 1440)
        )
    }

    @Test
    fun testAutoRotation_landscapeScreen_subtractsDisplayRotation() {
        assertEquals(
            0,
            EncoderCanvas.autoRotation(90, 90, bufferWidth = 1440, bufferHeight = 1080)
        )
        assertEquals(
            270,
            EncoderCanvas.autoRotation(270, 0, bufferWidth = 1440, bufferHeight = 1080)
        )
    }

    @Test
    fun testAutoRotation_canvasNeverStretchedAndNeverUpsideDown() {
        // 自动角度 + 画布必须始终 1:1（画布比例 == 旋转后缓冲区比例）
        val buffers = listOf(
            1920 to 1080, 1440 to 1080, 1080 to 1440, 1280 to 720, 640 to 480
        )
        for ((w, h) in buffers) {
            for (sensor in listOf(0, 90, 180, 270)) {
                val rotation = EncoderCanvas.autoRotation(sensor, 0, w, h)
                val (cw, ch) = EncoderCanvas.canvasFor(w, h, rotation)
                val swapped = rotation % 180 != 0
                val expected = if (swapped) h.toFloat() / w else w.toFloat() / h
                assertEquals(
                    "buffer ${w}x$h sensor=$sensor 画布比例必须等于旋转后缓冲区比例",
                    expected,
                    cw.toFloat() / ch,
                    0.01f
                )
            }
        }
    }
}
