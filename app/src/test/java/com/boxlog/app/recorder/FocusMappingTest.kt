package com.boxlog.app.recorder

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 屏幕点击 → 相机缓冲区坐标的映射校验。
 *
 * 这里的每个用例都对应一个真会出现的事故：旋转错一档 → 点左边对焦到右边；
 * 镜像没反解 → 点左右颠倒；Center-Crop 漏算 → 对焦点整体偏向画面边缘。
 */
class FocusMappingTest {

    private val eps = 0.001f

    private fun assertPoint(expectedX: Float, expectedY: Float, actual: FocusPoint) {
        assertEquals("x", expectedX, actual.x, eps)
        assertEquals("y", expectedY, actual.y, eps)
    }

    /** 视口与画面同比例、无旋转无镜像：点哪就是哪 */
    @Test
    fun testIdentityWhenNoRotationNoMirror() {
        val point = FocusMapping.mapTapToImage(
            tapX = 0.25f,
            tapY = 0.75f,
            rotationDegrees = 0,
            mirror = false,
            viewAspect = 0.75f,
            imageAspect = 0.75f
        )
        assertPoint(0.25f, 0.75f, point)
    }

    /** 水平镜像：屏幕左侧的点落在画面右侧 */
    @Test
    fun testMirrorFlipsHorizontal() {
        val point = FocusMapping.mapTapToImage(
            tapX = 0.2f,
            tapY = 0.4f,
            rotationDegrees = 0,
            mirror = true,
            viewAspect = 0.75f,
            imageAspect = 0.75f
        )
        assertPoint(0.8f, 0.4f, point)
    }

    /** 顺时针转 90°：屏幕右上角 = 画面左上角 */
    @Test
    fun testRotation90Corners() {
        val topRight = FocusMapping.mapTapToImage(
            tapX = 1f,
            tapY = 0f,
            rotationDegrees = 90,
            mirror = false,
            viewAspect = 4f / 3f,
            imageAspect = 0.75f
        )
        assertPoint(0f, 0f, topRight)

        val bottomRight = FocusMapping.mapTapToImage(
            tapX = 1f,
            tapY = 1f,
            rotationDegrees = 90,
            mirror = false,
            viewAspect = 4f / 3f,
            imageAspect = 0.75f
        )
        // (0,0) → 顺时针 90° → (1,0)，反解回左上
        assertPoint(1f, 0f, bottomRight)
    }

    @Test
    fun testRotation180IsPointSymmetric() {
        val point = FocusMapping.mapTapToImage(
            tapX = 0.1f,
            tapY = 0.2f,
            rotationDegrees = 180,
            mirror = false,
            viewAspect = 0.75f,
            imageAspect = 0.75f
        )
        assertPoint(0.9f, 0.8f, point)
    }

    @Test
    fun testRotation270Corners() {
        // 270°（= 逆时针 90°）：屏幕右上角 = 画面右下角
        val topRight = FocusMapping.mapTapToImage(
            tapX = 1f,
            tapY = 0f,
            rotationDegrees = 270,
            mirror = false,
            viewAspect = 4f / 3f,
            imageAspect = 0.75f
        )
        assertPoint(1f, 1f, topRight)
    }

    /** 90° + 镜像同时生效：先反镜像再反旋转，顺序错了会落在对角线上 */
    @Test
    fun testRotation90WithMirror() {
        val point = FocusMapping.mapTapToImage(
            tapX = 1f,
            tapY = 0f,
            rotationDegrees = 90,
            mirror = true,
            viewAspect = 4f / 3f,
            imageAspect = 0.75f
        )
        // 画面左下 → 顺 90° 到左上 → 再镜像到右上（正是被点中的位置）
        assertPoint(0f, 1f, point)
    }

    /**
     * Center-Crop 反解：竖屏窗口装 3:4 画面时，左右各裁掉约 1/6，
     * 点屏幕左边缘应对应画面 0.167 而不是 0。
     */
    @Test
    fun testCenterCropCompensated() {
        val left = FocusMapping.mapTapToImage(
            tapX = 0f,
            tapY = 0.5f,
            rotationDegrees = 0,
            mirror = false,
            viewAspect = 0.5f,
            imageAspect = 0.75f
        )
        assertPoint(1f / 6f, 0.5f, left)

        val right = FocusMapping.mapTapToImage(
            tapX = 1f,
            tapY = 0.5f,
            rotationDegrees = 0,
            mirror = false,
            viewAspect = 0.5f,
            imageAspect = 0.75f
        )
        assertPoint(5f / 6f, 0.5f, right)

        // 正中点无论怎么裁都必须还是正中
        val center = FocusMapping.mapTapToImage(
            tapX = 0.5f,
            tapY = 0.5f,
            rotationDegrees = 0,
            mirror = false,
            viewAspect = 0.5f,
            imageAspect = 0.75f
        )
        assertPoint(0.5f, 0.5f, center)
    }

    /** 90° 后画面宽高互换，裁剪方向也跟着换 */
    @Test
    fun testRotationSwapsDisplayAspect() {
        // 画面 3:4，转 90° 后显示成 4:3；窗口做成 1:1 时画面左右各被裁掉 1/8
        val tap = FocusMapping.mapTapToImage(
            tapX = 0f,
            tapY = 0.5f,
            rotationDegrees = 90,
            mirror = false,
            viewAspect = 1f,
            imageAspect = 0.75f
        )
        // 屏幕左边缘 = 显示帧的 x=0.125；反解旋转后落在画面「下边缘偏中」：
        // 显示 (0.125, 0.5) → 缓冲区 (y=0.5, 1-x=0.875)
        assertEquals(0.5f, tap.x, eps)
        assertEquals(0.875f, tap.y, eps)
    }

    @Test
    fun testRotationNormalization() {
        assertEquals(0, FocusMapping.normalizeRotation(-1))
        assertEquals(270, FocusMapping.normalizeRotation(-90))
        assertEquals(90, FocusMapping.normalizeRotation(450))
        assertEquals(180, FocusMapping.normalizeRotation(-180))
        assertEquals(0, FocusMapping.normalizeRotation(45))
    }

    /** 非法比例也要给出可用结果，不能返回 NaN 把对焦点算崩 */
    @Test
    fun testInvalidAspectFallsBack() {
        val point = FocusMapping.mapTapToImage(
            tapX = 0.5f,
            tapY = 0.5f,
            rotationDegrees = 0,
            mirror = false,
            viewAspect = 0f,
            imageAspect = Float.NaN
        )
        assertEquals(true, point.x.isFinite())
        assertEquals(true, point.y.isFinite())
        assertPoint(0.5f, 0.5f, point)
    }

    /** 越界点击要被夹到 [0,1]，不能让 CameraX 收到非法测光点 */
    @Test
    fun testOutOfRangeTapClamped() {
        val point = FocusMapping.mapTapToImage(
            tapX = -0.4f,
            tapY = 1.8f,
            rotationDegrees = 0,
            mirror = false,
            viewAspect = 0.75f,
            imageAspect = 0.75f
        )
        assertEquals(0f, point.x, eps)
        assertEquals(1f, point.y, eps)
    }
}
