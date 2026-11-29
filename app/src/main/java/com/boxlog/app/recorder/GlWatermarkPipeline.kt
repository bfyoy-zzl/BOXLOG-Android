package com.boxlog.app.recorder

import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import android.graphics.Matrix as CropMatrix

/**
 * 相机 → 纹理 → 水印 → 编码器输入 Surface / 屏幕预览。
 *
 * 方向处理遵循 CameraX 官方模型：
 * - `SurfaceTexture.getTransformMatrix()` 是**底层纹理变换基准**，直接交给 shader 采样，
 *   不在 UV 上再叠加传感器旋转；
 * - 顶点用独立 MVP 完成摆正、视口旋转和 Center-Crop；
 * - 编码画布与屏幕预览各算一套 MVP / 裁剪，互不共用比例假设。
 *
 * 所有 GL 操作均在调用方提供的 GL 线程执行。
 */
class GlWatermarkPipeline(
    private val overlay: WatermarkOverlay,
    private val onDiagnostic: (String) -> Unit = {}
) {

    private data class TargetGeometry(
        val mvp: FloatArray,
        val crop: CameraFit.Rect,
        val viewportRotation: Int
    )

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var displayEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTextureId = 0
    private var overlayTextureId = 0

    private var cameraProgram = 0
    private var overlayProgram = 0
    private var cameraPosLoc = 0
    private var cameraTexLoc = 0
    private var cameraMvpLoc = 0
    private var cameraMatrixLoc = 0
    private var cameraSamplerLoc = 0
    private var cameraMirrorLoc = 0
    private var overlayPosLoc = 0
    private var overlayTexLoc = 0
    private var overlaySamplerLoc = 0

    private val textureMatrix = FloatArray(16)

    private var encoderWidth = 1080
    private var encoderHeight = 1440
    private var captureWidth = 1440
    private var captureHeight = 1080
    private var displayWidth = 1080
    private var displayHeight = 1920

    /** CameraX 为本次预览给出的目标旋转角（顺时针） */
    private var requestRotationDegrees = 0
    /** CameraX 给出的缓冲区裁剪；全缓冲区时由本类按目标做 Center-Crop */
    private var requestCropRect: Rect? = null
    private var hasCameraTransform = true
    /** 用户手动补转，只用于 ±180 校正 */
    private var manualRotationDegrees = 0
    /** 屏幕 Surface 的物理旋转角 */
    private var displaySurfaceRotationDegrees = 0
    /** 从 stMatrix 提取的、纹理本身已含的旋转 */
    private var textureRotationDegrees = 0

    private var mirrorEnabled = false

    /**
     * 纹理本身是否已带水平镜像（前置摄像头常见）。
     *
     * 由每帧的 `SurfaceTexture.getTransformMatrix()` 行列式判定：< 0 就说明 HAL
     * 输出的是镜像画面。渲染时要把这一层默认镜像**抵消掉**，否则成片里的单号
     * 文字会左右翻反；用户主动打开「左右镜像」时才保留反字效果。
     */
    private var textureMirrored = false
    private var letterboxEnabled = false

    private var encoderGeometry: TargetGeometry? = null
    private var displayGeometry: TargetGeometry? = null
    private var geometryDirty = true
    private var firstFrameLogged = false

    private var displaySurfaceRef: Surface? = null
    /** UI 线程上报、待 GL 线程生效的预览尺寸 */
    @Volatile private var pendingDisplaySize: IntArray? = null
    private var initialized = false

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_VERTICES)
            position(0)
        }

    private val quadTexCoords: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_TEX_COORDS)
            position(0)
        }

    private val overlayTexCoords: FloatBuffer = ByteBuffer
        .allocateDirect(TEX_COORDS_BITMAP.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(TEX_COORDS_BITMAP)
            position(0)
        }

    lateinit var surfaceTexture: SurfaceTexture
        private set

    lateinit var cameraSurface: Surface
        private set

    fun initGl(
        encoderSurface: Surface,
        width: Int,
        height: Int,
        captureWidth: Int = width,
        captureHeight: Int = height
    ) {
        encoderWidth = width
        encoderHeight = height
        this.captureWidth = captureWidth
        this.captureHeight = captureHeight
        // 换镜头 / 热重建后纹理来源变了，检测结果必须重新按新 stMatrix 判定，
        // 否则前置的镜像标记会带到后置上，画面被莫名翻反
        textureMirrored = false

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]

        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            eglConfig,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0
        )

        encoderEglSurface = createWindowSurface(encoderSurface)
        EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)

        setupTextures()
        setupPrograms()
        uploadOverlay()
        geometryDirty = true

        cameraSurface = Surface(surfaceTexture)
        // 必须与 CameraX 请求的真实缓冲区一致；尺寸不符时图形层会先缩放，纹理已变形。
        surfaceTexture.setDefaultBufferSize(captureWidth, captureHeight)
        initialized = true

        diag(
            "GL init encoder=${encoderWidth}x${encoderHeight} " +
                "buffer=${captureWidth}x${captureHeight}"
        )
    }

    fun setDisplaySurface(surface: Surface?) {
        if (!initialized) return
        if (surface != null && surface === displaySurfaceRef &&
            displayEglSurface != EGL14.EGL_NO_SURFACE
        ) {
            return
        }
        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            EGL14.eglDestroySurface(eglDisplay, displayEglSurface)
            displayEglSurface = EGL14.EGL_NO_SURFACE
        }
        displaySurfaceRef = surface
        if (surface != null) {
            displayEglSurface = createWindowSurface(surface)
            val size = IntArray(2)
            EGL14.eglQuerySurface(eglDisplay, displayEglSurface, EGL14.EGL_WIDTH, size, 0)
            displayWidth = size[0].coerceAtLeast(1)
            EGL14.eglQuerySurface(eglDisplay, displayEglSurface, EGL14.EGL_HEIGHT, size, 1)
            displayHeight = size[1].coerceAtLeast(1)
            geometryDirty = true
            diag("display surface size=${displayWidth}x${displayHeight}")
        }
    }

    fun hasDisplaySurface(): Boolean = displayEglSurface != EGL14.EGL_NO_SURFACE

    /**
     * 预览窗口尺寸变化（运行时旋转、折叠屏展开、分屏等）。
     *
     * 只在 UI 线程记下待生效尺寸，真正的 EGL 查询与几何重算放到 GL 线程的 [drawFrame]，
     * 避免跨线程碰 EGL。录制期间窗口变化如果不跟随，预览会被按旧尺寸的视口拉伸。
     */
    fun updateDisplaySize(width: Int, height: Int) {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        if (w == displayWidth && h == displayHeight) return
        pendingDisplaySize = intArrayOf(w, h)
    }

    private fun applyPendingDisplaySize() {
        val pending = pendingDisplaySize ?: return
        pendingDisplaySize = null
        var w = pending[0]
        var h = pending[1]
        // 以 EGL 窗口表面的真实尺寸为准，拿不到再用视图上报值兜底
        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            val size = IntArray(2)
            EGL14.eglQuerySurface(eglDisplay, displayEglSurface, EGL14.EGL_WIDTH, size, 0)
            EGL14.eglQuerySurface(eglDisplay, displayEglSurface, EGL14.EGL_HEIGHT, size, 1)
            if (size[0] > 0 && size[1] > 0) {
                w = size[0]
                h = size[1]
            }
        }
        if (w == displayWidth && h == displayHeight) return
        displayWidth = w
        displayHeight = h
        geometryDirty = true
        diag("display size changed to ${w}x$h reported=${pending[0]}x${pending[1]}")
    }

    /** CameraX 的 TransformationInfo：目标旋转与缓冲区裁剪 */
    fun setTransformation(rotationDegrees: Int, cropRect: Rect?, hasCameraTransform: Boolean) {
        val normalized = normalize(rotationDegrees)
        val changed = normalized != requestRotationDegrees ||
            cropRect != requestCropRect ||
            hasCameraTransform != this.hasCameraTransform
        requestRotationDegrees = normalized
        requestCropRect = cropRect?.let { Rect(it) }
        this.hasCameraTransform = hasCameraTransform
        if (changed) {
            geometryDirty = true
            diag(
                "TransformationInfo rotationDegrees=$normalized " +
                    "cropRect=${cropRect ?: "null"} hasCameraTransform=$hasCameraTransform"
            )
        }
    }

    /** 屏幕物理旋转（Surface.ROTATION_* 转换后的 0/90/180/270） */
    fun setDisplayRotation(degrees: Int) {
        val normalized = normalize(degrees)
        if (normalized == displaySurfaceRotationDegrees) return
        displaySurfaceRotationDegrees = normalized
        geometryDirty = true
        diag("display rotation changed to $normalized")
    }

    /**
     * 手动画面旋转：接受 0 / 90 / 180 / 270。
     *
     * 90/270 会让有效视口长宽互换：`CameraFit.centerCropRect` 按旋转后的视口
     * 计算裁剪区，`CameraMvp` 的投影范围同步交换，因此仍然只是等比 Center-Crop，
     * 不会把画面拉扁。非法角度一律回落到 0，绝不静默改角度。
     */
    fun setManualRotation(degrees: Int) {
        val normalized = normalize(degrees)
        val safe = if (normalized % 90 == 0) normalized else 0
        if (safe == manualRotationDegrees) return
        manualRotationDegrees = safe
        geometryDirty = true
        diag("manual rotation=$safe")
    }

    fun setMirror(enabled: Boolean) {
        if (mirrorEnabled == enabled) return
        mirrorEnabled = enabled
        geometryDirty = true
        diag("mirror=$enabled")
    }

    fun isMirrored(): Boolean = mirrorEnabled

    /** 前置默认镜像是否正在被抵消（诊断用） */
    fun isTextureMirrored(): Boolean = textureMirrored

    /**
     * 实际下发给 shader 的镜像符号。
     *
     * 纹理已镜像（前置）时，输出要再翻一次才能得到正向不反字；
     * 用户主动打开「左右镜像」则把这一层抵消掉，最终呈现镜像画面。
     * 两者用异或组合：`用户镜像 xor 纹理镜像`。
     */
    private fun effectiveMirror(): Boolean = mirrorEnabled != textureMirrored

    /** 保留接口：新管线固定使用 Center-Crop，不再做留边画幅。 */
    fun setLetterbox(enabled: Boolean) {
        if (letterboxEnabled == enabled) return
        letterboxEnabled = enabled
        geometryDirty = true
        diag("letterbox=$enabled（新管线仅记录，画幅统一 Center-Crop）")
    }

    fun captureInfo(): String {
        if (!initialized) return "取景未就绪"
        return buildString {
            append("取景 ").append(captureWidth).append('×').append(captureHeight)
            append(" · 画布 ").append(encoderWidth).append('×').append(encoderHeight)
            append(" · 纹理 ").append(textureRotationDegrees).append('°')
            append(" · 视口 ").append(displayGeometry?.viewportRotation ?: requestRotationDegrees)
                .append('°')
        }
    }

    fun captureSize(): Pair<Int, Int> = captureWidth to captureHeight

    fun setFrameAvailableListener(handler: Handler, listener: (Long) -> Unit) {
        if (!initialized) return
        surfaceTexture.setOnFrameAvailableListener({ st ->
            listener(st.timestamp)
        }, handler)
    }

    fun drawFrame(watermarkNeedsUpdate: () -> Boolean) {
        if (!initialized || encoderEglSurface == EGL14.EGL_NO_SURFACE) return

        EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(textureMatrix)
        val detectedRotation = CameraFit.textureRotationFromMatrix(textureMatrix)
        if (detectedRotation != textureRotationDegrees) {
            textureRotationDegrees = detectedRotation
            geometryDirty = true
        }
        // 前置默认镜像：行列式 < 0 → 纹理本身是反的，渲染层必须再翻一次抵消
        val detectedMirror = CameraFit.textureIsMirrored(textureMatrix)
        if (detectedMirror != textureMirrored) {
            textureMirrored = detectedMirror
            geometryDirty = true
            diag("textureMirror=$detectedMirror（前置默认镜像已自动抵消）")
        }
        if (watermarkNeedsUpdate()) uploadOverlay()

        applyPendingDisplaySize()

        if (geometryDirty) {
            encoderGeometry = buildGeometry(encoderWidth, encoderHeight, surfaceRotation = 0)
            displayGeometry = buildGeometry(displayWidth, displayHeight, displaySurfaceRotationDegrees)
            geometryDirty = false
            // 每次几何重算都留痕：方向/镜像是否真正落到渲染上，只看这一行就够
            diag(
                "geometry manual=$manualRotationDegrees mirror=$mirrorEnabled " +
                    "textureRotation=$textureRotationDegrees textureMirror=$textureMirrored " +
                    "effectiveMirror=${effectiveMirror()} " +
                    "encoderViewport=${encoderGeometry?.viewportRotation} " +
                    "encoderCrop=${encoderGeometry?.crop} " +
                    "displayViewport=${displayGeometry?.viewportRotation} " +
                    "displayCrop=${displayGeometry?.crop}"
            )
        }

        if (!firstFrameLogged) {
            firstFrameLogged = true
            val enc = encoderGeometry
            val disp = displayGeometry
            diag(
                "firstFrame buffer=${captureWidth}x${captureHeight} " +
                    "previewSurface=${displayWidth}x${displayHeight} " +
                    "encoderCanvas=${encoderWidth}x${encoderHeight} " +
                    "displayRotation=$displaySurfaceRotationDegrees " +
                    "requestRotation=$requestRotationDegrees " +
                    "textureRotation=$textureRotationDegrees " +
                    "requestCrop=${requestCropRect ?: "null"} " +
                    "encoderViewport=${enc?.viewportRotation} encoderCrop=${enc?.crop} " +
                    "displayViewport=${disp?.viewportRotation} displayCrop=${disp?.crop} " +
                    "stMatrix=${matrixToText(textureMatrix)}"
            )
        }

        val encoderTarget = encoderGeometry ?: return
        drawToEncoder(encoderTarget)

        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            drawToDisplay(displayGeometry)
            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
        }
    }

    private fun drawToEncoder(geometry: TargetGeometry) {
        GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
        clearCanvas()
        drawCamera(geometry.mvp)
        // 水印与角标画在已摆正的编码画布上，和相机使用同一最终坐标系。
        drawOverlay()
        EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
    }

    private fun drawToDisplay(geometry: TargetGeometry?) {
        if (geometry == null) return
        EGL14.eglMakeCurrent(eglDisplay, displayEglSurface, displayEglSurface, eglContext)
        GLES20.glViewport(0, 0, displayWidth, displayHeight)
        clearCanvas()
        drawCamera(geometry.mvp)

        // 水印画布按编码画布比例等比装入屏幕，避免被屏幕比例拉扁。
        val canvasAspect = encoderWidth.toFloat() / encoderHeight.toFloat()
        val overlayRect = CameraFit.contain(displayWidth, displayHeight, canvasAspect)
        GLES20.glViewport(
            overlayRect.x,
            overlayRect.y,
            overlayRect.width,
            overlayRect.height
        )
        drawOverlay()
        EGL14.eglSwapBuffers(eglDisplay, displayEglSurface)
    }

    private fun buildGeometry(
        surfaceWidth: Int,
        surfaceHeight: Int,
        surfaceRotation: Int
    ): TargetGeometry {
        val viewport = CameraFit.viewportRotation(
            textureRotationDegrees = textureRotationDegrees,
            surfaceRotationDegrees = surfaceRotation,
            manualRotationDegrees = manualRotationDegrees,
            hasCameraTransform = hasCameraTransform,
            requestRotationDegrees = requestRotationDegrees
        )

        val crop = resolveCrop(surfaceWidth, surfaceHeight, viewport)

        // 矩阵合成放在纯逻辑层（CameraMvp），单测才能守住「不含多余镜像」这条约束。
        val mvp = CameraMvp.build(
            captureWidth = captureWidth.toFloat(),
            captureHeight = captureHeight.toFloat(),
            crop = crop,
            viewportRotation = viewport,
            textureRotationDegrees = textureRotationDegrees
        )
        return TargetGeometry(mvp = mvp, crop = crop, viewportRotation = viewport)
    }

    private fun resolveCrop(
        surfaceWidth: Int,
        surfaceHeight: Int,
        viewportRotation: Int
    ): CameraFit.Rect {
        val provided = requestCropRect
        if (provided != null) {
            val rect = CameraFit.Rect(
                provided.left.toFloat(),
                provided.top.toFloat(),
                provided.right.toFloat(),
                provided.bottom.toFloat()
            )
            if (!CameraFit.isFullCrop(rect, captureWidth, captureHeight)) {
                return rect
            }
        }
        return CameraFit.centerCropRect(
            bufferWidth = captureWidth,
            bufferHeight = captureHeight,
            surfaceWidth = surfaceWidth,
            surfaceHeight = surfaceHeight,
            viewportRotation = viewportRotation
        )
    }

    private fun drawCamera(mvp: FloatArray) {
        GLES20.glUseProgram(cameraProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(cameraSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(cameraMvpLoc, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(cameraMatrixLoc, 1, false, textureMatrix, 0)
        GLES20.glUniform1f(cameraMirrorLoc, if (effectiveMirror()) -1f else 1f)
        bindQuad(cameraPosLoc, cameraTexLoc, quadTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glUseProgram(0)
    }

    private fun drawOverlay() {
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(overlayProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
        GLES20.glUniform1i(overlaySamplerLoc, 0)
        bindQuad(overlayPosLoc, overlayTexLoc, overlayTexCoords)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glUseProgram(0)
    }

    private fun bindQuad(posLoc: Int, texLoc: Int, texBuffer: FloatBuffer) {
        quadVertices.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadVertices)
        texBuffer.position(0)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texBuffer)
    }

    private fun clearCanvas() {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    private fun setupTextures() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        surfaceTexture = SurfaceTexture(oesTextureId)

        val overlayTextures = IntArray(1)
        GLES20.glGenTextures(1, overlayTextures, 0)
        overlayTextureId = overlayTextures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun uploadOverlay() {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlay.bitmap(), 0)
    }

    private fun setupPrograms() {
        val cameraVertex = compileShader(GLES20.GL_VERTEX_SHADER, CAMERA_VERTEX_SHADER)
        val cameraFragment = compileShader(GLES20.GL_FRAGMENT_SHADER, CAMERA_FRAGMENT_SHADER)
        cameraProgram = linkProgram(cameraVertex, cameraFragment)
        cameraPosLoc = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
        cameraTexLoc = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")
        cameraMvpLoc = GLES20.glGetUniformLocation(cameraProgram, "uMvp")
        cameraMatrixLoc = GLES20.glGetUniformLocation(cameraProgram, "uTexMatrix")
        cameraSamplerLoc = GLES20.glGetUniformLocation(cameraProgram, "sTexture")
        cameraMirrorLoc = GLES20.glGetUniformLocation(cameraProgram, "uMirror")

        val overlayVertex = compileShader(GLES20.GL_VERTEX_SHADER, OVERLAY_VERTEX_SHADER)
        val overlayFragment = compileShader(GLES20.GL_FRAGMENT_SHADER, OVERLAY_FRAGMENT_SHADER)
        overlayProgram = linkProgram(overlayVertex, overlayFragment)
        overlayPosLoc = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
        overlayTexLoc = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
        overlaySamplerLoc = GLES20.glGetUniformLocation(overlayProgram, "sTexture")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Shader 编译失败: " + GLES20.glGetShaderInfoLog(shader)
        }
        return shader
    }

    private fun linkProgram(vertexShader: Int, fragmentShader: Int): Int {
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            "Program 链接失败: " + GLES20.glGetProgramInfoLog(program)
        }
        return program
    }

    private fun createWindowSurface(surface: Surface): EGLSurface = EGL14.eglCreateWindowSurface(
        eglDisplay,
        eglConfig,
        surface,
        intArrayOf(EGL14.EGL_NONE),
        0
    )

    fun release() {
        if (!initialized && eglDisplay == EGL14.EGL_NO_DISPLAY) return
        // 纹理/着色器必须在解绑 EGLContext **之前**删除，否则 GL 调用会被静默丢弃。
        // 画幅热重建会反复 initGl，不删就会一路累积显存。
        deleteGlObjects()
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
        }
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (displayEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, displayEglSurface)
            displayEglSurface = EGL14.EGL_NO_SURFACE
        }
        if (::cameraSurface.isInitialized) cameraSurface.release()
        if (::surfaceTexture.isInitialized) surfaceTexture.release()
        displaySurfaceRef = null
        encoderGeometry = null
        displayGeometry = null
        firstFrameLogged = false
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, eglContext)
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        initialized = false
    }

    /** 释放纹理与着色器程序；调用时当前 EGLContext 必须仍然有效 */
    private fun deleteGlObjects() {
        if (eglContext == EGL14.EGL_NO_CONTEXT) return
        runCatching {
            if (oesTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            if (overlayTextureId != 0) GLES20.glDeleteTextures(1, intArrayOf(overlayTextureId), 0)
            if (cameraProgram != 0) GLES20.glDeleteProgram(cameraProgram)
            if (overlayProgram != 0) GLES20.glDeleteProgram(overlayProgram)
        }
        oesTextureId = 0
        overlayTextureId = 0
        cameraProgram = 0
        overlayProgram = 0
        initialized = false
    }

    private fun diag(message: String) = onDiagnostic("[GL] $message")

    private fun matrixToText(matrix: FloatArray): String = matrix.joinToString(
        prefix = "[", postfix = "]", separator = ", "
    ) { String.format(Locale.US, "%.4f", it) }

    private fun normalize(degrees: Int): Int = ((degrees % 360) + 360) % 360

    companion object {
        /** 顶点为屏幕 NDC；纹理坐标交给 stMatrix，不再叠加方向变换。 */
        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        /** Bitmap 第 0 行在顶部，v 轴与相机 OES 纹理相反 */
        private val TEX_COORDS_BITMAP = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )

        private const val CAMERA_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMvp;
            uniform mat4 uTexMatrix;
            uniform float uMirror;
            varying vec2 vTexCoord;
            void main() {
                vec4 position = uMvp * aPosition;
                position.x *= uMirror;
                gl_Position = position;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val CAMERA_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private const val OVERLAY_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        private const val OVERLAY_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}
