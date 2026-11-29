package com.boxlog.app.recorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.boxlog.app.model.CameraFacing
import com.boxlog.app.model.RecordingRecord
import com.boxlog.app.model.RecordingSnapshot
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.model.ZoomLevels
import com.boxlog.app.storage.BookmarkJsonStore
import com.boxlog.app.storage.CrashLog
import com.boxlog.app.storage.FileNamingHelper
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 录制生命周期与切单调度。
 *
 * 编码器在「工作模式」下常开，每个运单只切换 Fmp4SegmentWriter + DelayRingBuffer，
 * 因此切单时画面/编码不中断，衔接间隔远小于 500ms。
 */
class VideoRecorderController(
    private val context: Context,
    private val overlay: WatermarkOverlay,
    private val rootDir: File,
    private val configProvider: () -> SessionConfig,
    private val bookmarkStore: BookmarkJsonStore,
    private val onSessionSaved: (RecordingRecord) -> Unit,
    private val onError: (String) -> Unit,
    /**
     * 管线级失败（相机出图 / 编码器 / GL 初始化）：录制已不可能继续，
     * 界面必须回落到空闲，否则按钮会卡在「暂停工作」而画面是黑的。
     */
    private val onPipelineFailed: (String) -> Unit = onError
) {

    private val glThread = HandlerThread("BoxLogGl").apply { start() }
    private val glHandler = Handler(glThread.looper)
    /** 定焦轮询 / 主线程回调统一走这里（CameraX 的对焦回调也在主线程） */
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BoxLogAudio").apply { isDaemon = true }
    }

    private val glPipeline = GlWatermarkPipeline(overlay) { message -> diag(message) }
    private val lock = Any()

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var inputSurface: Surface? = null
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile private var running = false
    @Volatile private var videoConfig: AvcCodecConfig? = null
    @Volatile private var audioConfig: AacCodecConfig? = null

    @Volatile private var audioPtsAnchorUs: Long = -1L

    /** 最近一帧视频的 pts：开新单时用它把音频时钟对齐到当前帧时钟 */
    @Volatile private var latestVideoPtsUs: Long = -1L

    /** 音频时钟（anchor + 累计采样数）的读写锁，避免开新单对齐时撕裂 */
    private val audioClockLock = Any()

    /** 当前手动画面旋转角（0/90/180/270）；0 = 跟随自动摆正 */
    @Volatile private var appliedRotation: Int = 0

    /** 当前实际生效的水平镜像 */
    @Volatile private var appliedMirror: Boolean = false

    // 上一次看到的配置快照：只响应"配置变化"，不让旧配置覆盖用户刚做的操作
    private var lastConfigRotation: Int? = null
    private var lastConfigMirror: Boolean? = null

    /** 后置相机的传感器方向（绑定后写入） */
    @Volatile private var sensorOrientation: Int = 90

    /** CameraX 为当前预览给出的实际旋转角（顺时针，-1 表示尚未收到） */
    @Volatile private var cameraTransformRotation: Int = -1

    /** CameraX 对本次缓冲区给出的裁剪矩形（通常为全缓冲区） */
    @Volatile private var cameraTransformCrop: Rect? = null

    /** CameraX 是否把相机变换直接写进了输出缓冲区 */
    @Volatile private var cameraHasTransform: Boolean = true

    /** 扫码分析流实际分辨率，用于日志比对 */
    @Volatile private var analysisSize: String = ""

    /** 当前绑定的相机；补光灯 / 手动对焦都要通过它下发 */
    @Volatile private var camera: Camera? = null

    /** 当前绑定镜头的真实能力（前置 / 闪光灯 / AF / 变焦区间），UI 靠它决定显隐 */
    @Volatile private var capabilities: CameraCapabilities = CameraCapabilities()

    /** 当前生效的变焦比例（1f = 未变焦） */
    @Volatile private var appliedZoom: Float = 1f

    /** 用户期望的补光灯状态：相机尚未绑定时先记下，绑定后自动补发 */
    @Volatile private var torchRequested: Boolean = false

    /** 是否处于锁定对焦（定焦）状态 */
    @Volatile private var focusLocked: Boolean = false

    /**
     * 相机上报的**最新一帧**真实焦距（屈光度 1/m）。
     *
     * 锁焦不能再靠"AF_MODE_AUTO 假装停住"——小米 / 高通等 HAL 会自己重新搜索。
     * 只有拿到这个值后用 `CONTROL_AF_MODE_OFF + LENS_FOCUS_DISTANCE` 物理断开对焦闭环，
     * 镜头才真的不动。-1 表示还没拿到（相机尚未出帧）。
     */
    @Volatile private var lastLensFocusDistance: Float = -1f

    /** 最新一帧的 `CONTROL_AF_STATE`，用来判断"已经合焦"，避免取到拉风箱途中的中间值 */
    @Volatile private var lastAfState: Int = -1

    /** 当前真正下发给硬件的屈光度；-1 = 未锁定 */
    @Volatile private var lockedFocusDistance: Float = -1f

    /** 管线代次：热重建时自增，旧的后台线程据此静默退出，不会误报"管线失败" */
    @Volatile private var pipelineEpoch: Int = 0

    /** 热重建窗口：期间 GL 回调一律跳过，避免已释放的管线抛异常误判为失败 */
    @Volatile private var pipelineRestarting: Boolean = false

    /** 工作台扫码分析器：热重建要原样复用，不能重新 new 一个（ML Kit 会重复占资源） */
    private var workbenchAnalyzer: ImageAnalysis.Analyzer? = null

    /** 最近一次对焦点的缓冲区归一化坐标：定焦按钮直接复用它，不必让用户再点一次 */
    @Volatile private var lastFocusNormX: Float = 0.5f
    @Volatile private var lastFocusNormY: Float = 0.5f

    /** 相机缓冲区真实尺寸（对焦点的归一化坐标用） */
    @Volatile private var bufferWidthPx: Int = 1440
    @Volatile private var bufferHeightPx: Int = 1080

    /** 屏幕预览的 Surface 提供者（GL 初始化后才用得上） */
    private var displaySurfaceProvider: () -> Surface? = { null }

    /**
     * 工作台自己的两个相机用例 + 生命周期。
     *
     * 扫码反查要临时把后置主摄完整让出去（CameraX 不允许同一个 LifecycleOwner 上绑两个
     * Preview / ImageAnalysis），所以必须留着引用，反查关掉后原样绑回来。
     */
    private var workbenchPreview: Preview? = null
    private var workbenchAnalysis: ImageAnalysis? = null
    private var workbenchLifecycleOwner: LifecycleOwner? = null

    /** true = 相机已让给扫码反查；此时 running 仍为 true，业务状态与编码管线都不变 */
    @Volatile private var cameraPausedForLookup: Boolean = false

    /** 当前编码画布尺寸（竖屏） */
    @Volatile private var canvasWidth: Int = 1080
    @Volatile private var canvasHeight: Int = 1440

    /** GL 帧渲染异常只上报一次，避免刷屏 */
    @Volatile private var glFailureReported: Boolean = false

    /** 管线失败只收尾、回调一次，避免多线程重复保存和重复切换状态 */
    @Volatile private var pipelineFailureReported: Boolean = false

    /** 麦克风或音频编码不可用：视频仍按纯视频轨道保存 */
    @Volatile private var audioFailed: Boolean = false

    private var audioSamplesWritten: Long = 0L

    private class Session(
        val waybill: String,
        val sequence: Int,
        val startedAtEpochMs: Long,
        val tempFile: File,
        var writer: Fmp4SegmentWriter?,
        var ringBuffer: DelayRingBuffer?,
        var audioTrackEnabled: Boolean = false
    )

    private var session: Session? = null

    /** 当前单号（水印显示用） */
    @Volatile var watermarkWaybill: String? = null
    /** 当前异常标签（水印角标用） */
    @Volatile var watermarkTags: List<String> = emptyList()
    /** 时间是否可信（NTP 校准成功） */
    @Volatile var watermarkTimeTrusted: Boolean = true
    /** 用于水印的当前时间基准 */
    @Volatile var watermarkEpochMsProvider: () -> Long = { System.currentTimeMillis() }

    val isRunning: Boolean get() = running

    // ------------------------------------------------------------ 启动 / 停止

    fun start(
        lifecycleOwner: LifecycleOwner,
        displaySurfaceProvider: () -> Surface?,
        analyzer: ImageAnalysis.Analyzer
    ) {
        if (running) return
        this.displaySurfaceProvider = displaySurfaceProvider
        // 热重建（换画幅 / 画质）要原样复用同一个 analyzer 与 LifecycleOwner
        this.workbenchAnalyzer = analyzer
        cameraTransformRotation = -1
        cameraTransformCrop = null
        cameraHasTransform = true
        glFailureReported = false
        pipelineFailureReported = false
        audioFailed = false
        videoConfig = null
        audioConfig = null
        audioPtsAnchorUs = -1L
        latestVideoPtsUs = -1L
        audioSamplesWritten = 0L
        analysisSize = ""
        lastLensFocusDistance = -1f
        lastAfState = -1
        lockedFocusDistance = -1f
        pipelineRestarting = false
        pipelineEpoch++
        // 绑定前先把"上次焦段"放到 UI 能读到的位置：等相机真正出流大约 1 秒，
        // 这期间焦段栏不该先显示 1x 再跳到保存值
        appliedZoom = configProvider().zoomRatio
        // 编码器不能在这里建：画布尺寸必须等相机给出**真实缓冲区尺寸**后才能定，
        // 提前用"设置里选的比例"建画布正是历史上画面被拉伸的根源。
        runCatching { File(context.filesDir, "camera_pipeline.log").writeText("") }
        diag("start displayRotation=${displayRotationDegrees()} manual=${configProvider().rotationOverride}")
        running = true
        startCamera(lifecycleOwner, analyzer)
    }

    /**
     * 拿到相机真实分辨率后建立编码器与 GL 管线。
     *
     * 顺序不能变：先按真实缓冲区尺寸算画布 → 建编码器 → 初始化 GL（同时定死
     * SurfaceTexture 的缓冲区尺寸）→ 最后才 provideSurface 给相机。
     */
    private fun startEncoderAndGl(bufferWidth: Int, bufferHeight: Int) {
        bufferWidthPx = bufferWidth
        bufferHeightPx = bufferHeight
        val config = configProvider().normalized()
        val rotation = resolveRotation(bufferWidth, bufferHeight)
        val (canvasW, canvasH) = EncoderCanvas.canvasFor(
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            rotationDegrees = rotation,
            targetShortSide = config.videoResolution.height
        )
        canvasWidth = canvasW
        canvasHeight = canvasH
        appliedRotation = manualRotationFor(config.rotationOverride)
        appliedMirror = config.mirrorFlip

        // 水印位图必须与画布同尺寸，否则贴图会被二次拉伸
        overlay.setCanvasSize(canvasW, canvasH)

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, canvasW, canvasH
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, config.videoResolution.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SEC)
        }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        encoder.start()
        videoEncoder = encoder
        inputSurface = surface

        glPipeline.initGl(
            encoderSurface = surface,
            width = canvasW,
            height = canvasH,
            captureWidth = bufferWidth,
            captureHeight = bufferHeight
        )
        glPipeline.setDisplayRotation(displayRotationDegrees())
        glPipeline.setTransformation(
            rotationDegrees = cameraTransformRotation.takeIf { it >= 0 } ?: rotation,
            cropRect = cameraTransformCrop,
            hasCameraTransform = cameraHasTransform
        )
        glPipeline.setManualRotation(appliedRotation)
        glPipeline.setMirror(appliedMirror)
        displaySurfaceProvider()?.let { glPipeline.setDisplaySurface(it) }
        glPipeline.setFrameAvailableListener(glHandler) { safeGlFrame() }

        diag(
            "encoder prepared buffer=${bufferWidth}x${bufferHeight} " +
                "canvas=${canvasW}x$canvasH rotation=$rotation " +
                "manual=${appliedRotation} mirror=$appliedMirror " +
                "transformRotation=$cameraTransformRotation " +
                "transformCrop=$cameraTransformCrop hasCameraTransform=$cameraHasTransform"
        )

        // 新管线就绪：允许 GL 帧继续渲染（热重建期间被抑制）
        pipelineRestarting = false
        val epoch = ++pipelineEpoch
        startVideoDrainThread(encoder, epoch)
        if (config.recordAudio) startAudioPipeline(epoch)
    }

    /**
     * 画布方向只由**相机自动方向**决定。
     *
     * 用户的"画面旋转"是叠加在自动方向之上的显示旋转（在固定画布内完成），
     * 绝不能参与画布尺寸计算 —— 否则选 90° 时画布会被建成横的，画面立刻变形。
     */
    private fun resolveRotation(bufferWidth: Int, bufferHeight: Int): Int =
        cameraTransformRotation.takeIf { it >= 0 }
            ?: autoRotationDegrees(bufferWidth, bufferHeight)

    /**
     * 手动画面旋转。合法值只有 0/90/180/270，其余（含旧配置的 -1）一律按 0 处理。
     */
    private fun manualRotationFor(override: Int): Int {
        val normalized = ((override % 360) + 360) % 360
        return if (normalized % 90 == 0) normalized else 0
    }

    /** 单帧渲染：异常只上报一次并落盘，绝不让 GL 线程崩溃 */
    private fun safeGlFrame() {
        // 热重建窗口内旧 GL 管线已被释放，此时到达的帧必须直接丢掉
        if (pipelineRestarting || !running) return
        try {            // 预览表面可能晚于管线就绪（SurfaceView 还没 create），这里补挂一次，
            // 否则会出现"录制正常但屏幕全黑"。
            if (!glPipeline.hasDisplaySurface()) {
                displaySurfaceProvider()?.let { glPipeline.setDisplaySurface(it) }
            }
            glPipeline.drawFrame {
                syncRotationFromConfig()
                renderWatermark()
            }
        } catch (t: Throwable) {
            if (pipelineRestarting) return
            if (!glFailureReported) {
                glFailureReported = true
                failPipeline("画面渲染已停止", t, "GL 帧渲染")
            }
        }
    }

    /** 严重管线失败：保留已写出的内容，释放资源，并让界面退出录制状态。 */
    private fun failPipeline(message: String, error: Throwable? = null, tag: String = "录制管线") {
        if (!running || pipelineFailureReported) return
        pipelineFailureReported = true
        pipelineRestarting = false
        running = false
        error?.let { CrashLog.record(context, tag, it) }
        synchronized(lock) {
            session?.let { finishSessionInternal(it, trimTail = false, record = null) }
            session = null
        }
        watermarkWaybill = null
        watermarkTags = emptyList()
        releaseInternal()
        onPipelineFailed(message)
    }

    fun setDisplaySurface(surface: Surface?) {
        glHandler.post {
            glPipeline.setDisplayRotation(displayRotationDegrees())
            glPipeline.setDisplaySurface(surface)
        }
    }

    /**
     * 预览窗口尺寸变化（录制期间也要跟随）。
     *
     * 不跟随的话，GL 视口仍是旧宽高，画面会被按错误比例铺进新窗口 → 拉伸。
     */
    fun updateDisplaySize(width: Int, height: Int) {
        glHandler.post { glPipeline.updateDisplaySize(width, height) }
    }

    // ------------------------------------------------------------ 补光 / 定焦

    /** 设备是否有可用的闪光灯（前置没有；没有就置灰按钮，而不是点了没反应） */
    fun isTorchAvailable(): Boolean = runCatching {
        val info = camera?.cameraInfo ?: return@runCatching false
        info.lensFacing != CameraSelector.LENS_FACING_FRONT && info.hasFlashUnit()
    }.getOrDefault(false)

    fun isTorchEnabled(): Boolean = torchRequested

    fun isFocusLocked(): Boolean = focusLocked

    /**
     * 补光灯开关。相机尚未绑定时先记下意图，绑定后自动补发，
     * 避免"先点补光、再开始工作"时灯不亮。
     */
    fun setTorchEnabled(enabled: Boolean) {
        torchRequested = enabled
        val cam = camera ?: return
        if (!isTorchAvailable()) return
        runCatching { cam.cameraControl.enableTorch(enabled) }
        diag("torch -> $enabled")
    }

    /**
     * 锁定对焦（定焦）总开关。
     *
     * 开启：用**最近一次点击的对焦点**（没点过就是画面中心）触发一次 AF，
     * 合焦后按相机上报的真实 `LENS_FOCUS_DISTANCE` 把 `CONTROL_AF_MODE` 钉成 `OFF`，
     * 物理断开对焦马达 —— 手在镜头前晃动也不会再拉风箱；
     * 关闭：清掉 capture request 覆写并交还连续自动对焦。
     */
    fun setFocusLocked(locked: Boolean) {
        focusLocked = locked
        val cam = camera ?: return
        if (locked) {
            focusAt(lastFocusNormX, lastFocusNormY, lockAfterFocus = true)
        } else {
            releaseFocusLock(cam)
            diag("focus unlocked, distance reset")
        }
    }

    /**
     * 点击画面任意位置对焦（归一化坐标 0f..1f，原点左上）。
     *
     * 已锁定定焦时点击新位置 = 重定焦：先撤掉上一轮的 `AF_MODE_OFF`（否则 HAL 不响应
     * AF_TRIGGER），对新的点做单次合焦，拿到新的屈光度后再重新钉死。
     *
     * @param lockAfterFocus true = 单次对焦后锁定（定焦）；false = 3 秒后自动恢复连续对焦
     * @return 相机已就绪并成功下发了对焦请求
     */
    fun focusAt(normX: Float, normY: Float, lockAfterFocus: Boolean): Boolean {
        val cam = camera ?: return false
        val x = normX.coerceIn(0f, 1f)
        val y = normY.coerceIn(0f, 1f)
        lastFocusNormX = x
        lastFocusNormY = y

        // 锁焦状态下重新点按：必须先撤掉 AF_MODE_OFF 覆写，否则单次 AF 触发不会生效
        if (lockAfterFocus) clearFocusRequestOptions(cam)

        // 坐标已是「相机缓冲区归一化坐标」，SurfaceOrientedMeteringPointFactory
        // 只做一次归一化换算，不会再叠加旋转，正好对上
        val factory = SurfaceOrientedMeteringPointFactory(
            bufferWidthPx.toFloat(),
            bufferHeightPx.toFloat()
        )
        val point = factory.createPoint(x * bufferWidthPx, y * bufferHeightPx)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).apply {
            if (lockAfterFocus) {
                disableAutoCancel()
            } else {
                setAutoCancelDuration(FOCUS_AUTO_CANCEL_SEC, TimeUnit.SECONDS)
            }
        }.build()

        return runCatching {
            val future = cam.cameraControl.startFocusAndMetering(action)
            if (lockAfterFocus) {
                future.addListener(
                    {
                        val ok = runCatching { future.get().isFocusSuccessful }.getOrDefault(false)
                        diag("focus converged at (${fmt(x)}, ${fmt(y)}) success=$ok, waiting distance")
                        freezeAutoFocus(cam)
                    },
                    ContextCompat.getMainExecutor(context)
                )
            } else {
                diag("focus tap at (${fmt(x)}, ${fmt(y)}) autoCancel=${FOCUS_AUTO_CANCEL_SEC}s")
            }
            true
        }.getOrElse {
            CrashLog.record(context, "对焦", it)
            false
        }
    }

    /**
     * 合焦后断开自动对焦马达。
     *
     * 先确认机型是否支持 `CONTROL_AF_MODE_OFF`（小米 14 等主流机型都支持）；
     * 支持就等 `LENS_FOCUS_DISTANCE` 稳定后下发 `AF_MODE_OFF + 该屈光度`，
     * 不支持才降级回 `CONTROL_AF_MODE_AUTO`（只能让 HAL 不再主动搜索，效果弱一些）。
     */
    private fun freezeAutoFocus(cam: Camera) {
        if (!focusLocked) return
        if (!supportsAfOff()) {
            diag("CONTROL_AF_MODE_OFF unsupported, fallback CONTROL_AF_MODE_AUTO")
            applyAutoAfFallback(cam)
            return
        }
        awaitFocusDistanceThenLock(cam, attempt = 0)
    }

    /**
     * 轮询等待真实焦距。
     *
     * `startFocusAndMetering` 的回调比 `onCaptureCompleted` 早上报，此时拿到的可能还是
     * 上一帧的旧值；所以要等到「AF 状态已合焦」或「等够 600ms」，且距离 >= 0 才下发。
     */
    private fun awaitFocusDistanceThenLock(cam: Camera, attempt: Int) {
        if (!focusLocked) return
        val distance = lastLensFocusDistance
        val settled = lastAfState == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
            lastAfState == CameraMetadata.CONTROL_AF_STATE_PASSIVE_FOCUSED
        when {
            distance >= 0f && (settled || attempt >= FOCUS_SETTLE_MAX_ATTEMPTS) ->
                applyManualFocus(cam, distance)

            attempt >= FOCUS_SETTLE_MAX_ATTEMPTS -> {
                diag("focus distance unavailable after ${attempt * FOCUS_POLL_INTERVAL_MS}ms, " +
                    "fallback CONTROL_AF_MODE_AUTO")
                applyAutoAfFallback(cam)
            }

            else -> mainHandler.postDelayed(
                { awaitFocusDistanceThenLock(cam, attempt + 1) },
                FOCUS_POLL_INTERVAL_MS
            )
        }
    }

    /** 真的把对焦马达关掉：`AF_MODE_OFF` + 固定屈光度，之后任何物体移动都不会改变焦点 */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyManualFocus(cam: Camera, distance: Float) {
        if (!focusLocked) return
        val diopter = distance.coerceAtLeast(0f)
        runCatching {
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_OFF
                )
                .setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, diopter)
                .build()
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options)
            lockedFocusDistance = diopter
            diag(
                "focus locked afMode=CONTROL_AF_MODE_OFF " +
                    "LENS_FOCUS_DISTANCE=${fmt(diopter)} (≈${formatFocusMeters(diopter)})"
            )
        }.onFailure { CrashLog.record(context, "定焦锁定", it) }
    }

    /** 低端机不支持 AF_MODE_OFF 时的降级：AUTO 模式 + 无 AF_TRIGGER，镜头停在原位 */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun applyAutoAfFallback(cam: Camera) {
        runCatching {
            val options = CaptureRequestOptions.Builder()
                .setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_AUTO
                )
                .build()
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options)
            lockedFocusDistance = -1f
            diag("focus locked (soft) afMode=CONTROL_AF_MODE_AUTO")
        }.onFailure { CrashLog.record(context, "定焦降级", it) }
    }

    /** 后置摄像头是否支持物理关闭自动对焦（决定能否真正锁死） */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun supportsAfOff(): Boolean = runCatching {
        val info = camera?.cameraInfo ?: return@runCatching false
        val modes = Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        modes?.contains(CameraMetadata.CONTROL_AF_MODE_OFF) == true
    }.getOrDefault(false)

    /**
     * 每帧采集真实焦距。
     *
     * 只读 capture result、不加任何请求，开销可以忽略；但它是「真正锁死焦点」的前提：
     * `LENS_FOCUS_DISTANCE` 只有相机自己知道，必须从回调里取。
     */
    private val focusProbe = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            runCatching {
                result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { if (it >= 0f) lastLensFocusDistance = it }
                result.get(CaptureResult.CONTROL_AF_STATE)?.let { lastAfState = it }
            }
        }
    }

    /** 撤掉 AF / 焦距覆写，让下一次 startFocusAndMetering 能重新触发 */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun clearFocusRequestOptions(cam: Camera) {
        lockedFocusDistance = -1f
        runCatching { Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions() }
            .onFailure { CrashLog.record(context, "清除定焦覆写", it) }
    }

    /** 解除定焦：清掉 capture request 覆写，回落到 CameraX 的连续自动对焦 */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun releaseFocusLock(cam: Camera) {
        lockedFocusDistance = -1f
        lastAfState = -1
        runCatching { Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions() }
            .onFailure { CrashLog.record(context, "解除定焦", it) }
        runCatching { cam.cameraControl.cancelFocusAndMetering() }
    }

    /**
     * 相机画面**摆正后**的宽高比（宽/高）。
     *
     * 屏幕点击坐标换算成相机坐标时要用它做 Center-Crop 反解：缓冲区是 4:3 横的，
     * 摆正后就是 3:4 竖的，比例搞反会让对焦点整体偏到画面另一边。
     */
    fun uprightImageAspect(): Float {
        val w = bufferWidthPx
        val h = bufferHeightPx
        if (w <= 0 || h <= 0) return DEFAULT_UPRIGHT_ASPECT
        val auto = cameraTransformRotation.takeIf { it >= 0 } ?: autoRotationDegrees(w, h)
        return if (auto % 180 == 0) w.toFloat() / h else h.toFloat() / w
    }

    private fun fmt(value: Float): String = String.format(java.util.Locale.US, "%.3f", value)

    /** 屈光度换算成焦距，日志里比"3.7 屈光度"直观 */
    private fun formatFocusMeters(diopter: Float): String =
        if (diopter <= 0f) "无穷远"
        else String.format(java.util.Locale.US, "%.2fm", 1f / diopter)

    private fun resetCameraControls() {
        torchRequested = false
        focusLocked = false
        lockedFocusDistance = -1f
        val cam = camera ?: return
        runCatching { cam.cameraControl.enableTorch(false) }
        // 定焦锁定会往 capture request 里塞 AF_MODE 覆写，退出时必须清掉，
        // 否则下次开始工作时镜头仍然被钉在旧位置上
        releaseFocusLock(cam)
    }

    /** 当前手动画面旋转角（0/90/180/270） */
    fun currentRotationDegrees(): Int = appliedRotation

    /** 当前是否处于镜像状态 */
    fun currentMirror(): Boolean = appliedMirror

    /** 手动画面旋转：接受 0/90/180/270，非法值归零 */
    fun applyRotationNow(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        val safe = if (normalized % 90 == 0) normalized else 0
        appliedRotation = safe
        glHandler.post { glPipeline.setManualRotation(safe) }
        diag("manual rotation -> $safe")
    }

    /** 水平镜像开关：立刻生效，水印文字不受影响 */
    fun applyMirrorNow(enabled: Boolean) {
        appliedMirror = enabled
        glHandler.post { glPipeline.setMirror(enabled) }
    }

    /** 回到 0°（跟随相机自动摆正） */
    fun resetRotationToAuto() {
        appliedRotation = 0
        glHandler.post { glPipeline.setManualRotation(0) }
        diag("manual rotation reset to auto")
    }

    /** 取景自检信息：取景分辨率 · 画布 · 旋转角 · 是否 1:1 · 识别分辨率 */
    fun cameraInfo(): String {
        val capture = runCatching { glPipeline.captureInfo() }.getOrDefault("")
        if (capture.isEmpty()) return ""
        return if (analysisSize.isEmpty()) capture else "$capture · 识别 $analysisSize"
    }

    /**
     * 配置里的手动角度 / 镜像 / 比例变了就实时跟随，不用重启录制。
     *
     * 只在**配置值本身发生变化**时才下发：如果每帧都拿配置去覆盖控制器状态，
     * 用户刚点下的"镜像/旋转"会被还没落盘的旧配置立刻抹掉（按钮亮了、画面没动）。
     */
    private fun syncRotationFromConfig() {
        val config = configProvider()
        if (lastConfigMirror != config.mirrorFlip) {
            lastConfigMirror = config.mirrorFlip
            if (config.mirrorFlip != appliedMirror) {
                appliedMirror = config.mirrorFlip
                glPipeline.setMirror(appliedMirror)
            }
        }
        val safe = manualRotationFor(config.rotationOverride)
        if (lastConfigRotation != safe) {
            lastConfigRotation = safe
            if (safe != appliedRotation) {
                appliedRotation = safe
                glPipeline.setManualRotation(safe)
            }
        }
    }

    /**
     * 自动方向，返回值只可能是 0/90/180/270，且**奇偶性与缓冲区方向一致**：
     * - 缓冲区仍是传感器方向（横屏）→ 顺时针转 `sensor - 屏幕旋转` 度摆正（副产物是竖屏画布）；
     * - 缓冲区已经是竖屏（相机 HAL 自己转过）→ 只需 0/180 校正，绝不再转 90。
     *
     * 奇偶性必须与缓冲区方向一致，否则画布轴和画面轴错开，成片会被拉成"细长条"。
     */
    private fun autoRotationDegrees(captureWidth: Int, captureHeight: Int): Int =
        EncoderCanvas.autoRotation(
            sensorOrientation = sensorOrientation,
            displayRotation = displayRotationDegrees(),
            bufferWidth = captureWidth,
            bufferHeight = captureHeight
        )

    fun stop() {
        running = false
        cameraPausedForLookup = false
        synchronized(lock) {
            session?.let { finishSessionInternal(it, trimTail = false, record = null) }
            session = null
        }
        releaseInternal()
    }

    // ------------------------------------------------------------ 扫码反查的相机礼让

    /**
     * 把工作台相机临时让给扫码反查。
     *
     * 只 `unbind` 工作台自己的 Preview / ImageAnalysis，**不** 调 [stop]、不碰编码器、
     * 不改业务状态——`WAITING_WAYBILL` 与扫码监听原样保留，查询关掉后绑回来即可继续待扫。
     * 不这么做的话，CameraX 会因为同一个 LifecycleOwner 上出现第二个 Preview 而抛异常，
     * 反查的预览拿不到帧，用户看到的就是黑屏。
     *
     * @return true = 相机通道已让出（调用方需要在反查结束后调 [resumeCameraAfterLookup]）
     */
    fun pauseCameraForLookup(): Boolean {
        if (!running) return false
        if (cameraPausedForLookup) return true
        val provider = cameraProvider ?: return false
        val preview = workbenchPreview ?: return false
        val analysis = workbenchAnalysis ?: return false
        cameraPausedForLookup = true
        runCatching { provider.unbind(preview, analysis) }
            .onFailure { diag("camera unbind for lookup failed: ${it.message}") }
        // 让出通道前收灯：镜头马上会被另一个 LifecycleCamera 接管
        val previous = camera
        camera = null
        if (previous != null) runCatching { previous.cameraControl.enableTorch(false) }
        diag("camera paused for lookup")
        return true
    }

    /**
     * 反查关闭后把工作台相机绑回来，恢复待扫预览。
     *
     * 必须在反查自己的 use case **已经 unbind 之后**调用，否则 CameraX 会报
     * "Attempting to bind more than one use case of the same type"。
     *
     * @param rebind false = 业务已离开「等待扫码」（用户在此期间停了工作），只清标记不重绑
     */
    fun resumeCameraAfterLookup(rebind: Boolean = true) {
        if (!cameraPausedForLookup) return
        cameraPausedForLookup = false
        if (!rebind || !running) return
        val provider = cameraProvider ?: return
        val preview = workbenchPreview ?: return
        val analysis = workbenchAnalysis ?: return
        val owner = workbenchLifecycleOwner ?: return
        runCatching {
            val bound = provider.bindToLifecycle(
                owner,
                // 反查关掉后按**当前配置**的镜头绑回来，前置工位不能又变回后置
                resolveSelector(provider, configProvider().cameraFacing),
                preview,
                analysis
            )
            camera = bound
            refreshCapabilities(bound)
            val caps = capabilities
            if (torchRequested && caps.hasFlash) {
                bound.cameraControl.enableTorch(true)
            }
            if (focusLocked && caps.supportsAutoFocus) {
                focusAt(lastFocusNormX, lastFocusNormY, lockAfterFocus = true)
            }
            restoreZoom(caps)
        }.onFailure { diag("camera resume after lookup failed: ${it.message}") }
        diag("camera resumed after lookup")
    }

    // ------------------------------------------------------------ 画幅 / 画质热重建

    /**
     * 按**最新配置**无感重建相机绑定与编码画布（换 4:3 / 16:9、换画质时用）。
     *
     * 为什么必须真重建：画幅是向 CameraX 申请流的 `AspectRatioStrategy`，绑定时就定了；
     * 画布尺寸又只能由真实缓冲区尺寸推出。二者都变不了"只改一个参数"，只能解绑重绑。
     *
     * 约束（避免破坏业务）：
     * - 只在「已开始工作但未录像」时允许（session == null），录制中重建会丢帧；
     * - **不改业务状态、不播报**：`running` 只在重建窗口内短暂置 false，随后恢复；
     * - 复用 `stop()` 的释放路径，音视频后台线程按代次自然退出，不会误报管线失败；
     * - 保留用户的补光 / 定焦意图，重绑后自动补发。
     *
     * @return true = 已发起重建
     */
    fun rebuildPipeline(): Boolean {
        if (!running) return false
        if (cameraPausedForLookup) return false
        val owner = workbenchLifecycleOwner ?: return false
        val analyzer = workbenchAnalyzer ?: return false
        synchronized(lock) { if (session != null) return false }

        val config = configProvider().normalized()
        val keepTorch = torchRequested
        val keepFocusLocked = focusLocked
        val keepX = lastFocusNormX
        val keepY = lastFocusNormY

        diag(
            "pipeline rebuild start aspect=${config.captureAspect} " +
                "resolution=${config.videoResolution.name}"
        )

        // 先标记重建窗口：旧管线释放期间到达的 GL 帧与旧的编解码线程都要被静默丢弃
        pipelineRestarting = true
        pipelineEpoch++
        running = false
        releaseInternal()

        torchRequested = keepTorch
        focusLocked = keepFocusLocked
        lastFocusNormX = keepX
        lastFocusNormY = keepY
        running = true

        return runCatching {
            startCamera(owner, analyzer)
            true
        }.getOrElse {
            pipelineRestarting = false
            running = false
            CrashLog.record(context, "画幅重建", it)
            onPipelineFailed("画面重建失败，请重新开始工作")
            false
        }
    }

    // ------------------------------------------------------------ 录制会话

    fun beginSession(waybill: String, sequence: Int, startedAtEpochMs: Long) {
        synchronized(lock) {
            if (session != null) return
            val temp = FileNamingHelper.buildTempFile(rootDir, waybill, startedAtEpochMs)
            temp.parentFile?.mkdirs()
            val newSession = Session(waybill, sequence, startedAtEpochMs, temp, null, null)
            session = newSession
            watermarkWaybill = waybill
            watermarkTags = emptyList()
            // 先切音频时钟：新文件的音频从当前帧时钟开始，避免每个文件开头音画偏移
            realignAudioClock()
            attachWriterIfPossible(newSession)
            // 编码器是常开的，等下个 GOP 才有关键帧的话，新单开头会先"空等"最多 1 秒。
            // 主动请求一次 IDR，让新单的首帧立刻成为可解码起点。
            requestSyncFrame()
        }
    }

    /** 请求编码器立刻输出一个关键帧（IDR），缩短新单首帧的等待 */
    private fun requestSyncFrame() {
        val encoder = videoEncoder ?: return
        runCatching {
            encoder.setParameters(
                Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            )
            diag("request sync frame")
        }
    }

    /**
     * 把音频时钟对齐到当前帧时钟。
     *
     * 音频 pts 一直是 `anchor + 累计采样数`，切单时必须把累计采样数清零并重设基准，
     * 否则新文件的音频会带着上一个文件的时间轴，ring buffer 与写入器都要靠
     * 「第一个视频帧 pts」做归一化，偏差会直接变成开头几帧的音画不同步。
     */
    private fun realignAudioClock() {
        if (audioEncoder == null) return
        val anchor = latestVideoPtsUs
        synchronized(audioClockLock) {
            if (anchor >= 0L) audioPtsAnchorUs = anchor
            audioSamplesWritten = 0L
        }
    }

    fun updateTags(tags: List<String>) {
        watermarkTags = tags
    }

    /** 正常结束：截尾并归档 */
    fun finishSession(snapshot: RecordingSnapshot) {
        synchronized(lock) {
            val current = session ?: return
            session = null
            finishSessionInternal(current, trimTail = snapshot.trimTail, record = snapshot)
            watermarkWaybill = null
            watermarkTags = emptyList()
        }
    }

    private fun finishSessionInternal(
        s: Session,
        trimTail: Boolean,
        record: RecordingSnapshot?
    ) {
        try {
            val buffer = s.ringBuffer
            val writer = s.writer
            if (record?.discard == true) {
                buffer?.abort()
                s.tempFile.delete()
                return
            }
            if (trimTail) buffer?.stopAndDiscardTail() else buffer?.abort()
            s.writer = null

            // 只有文件头、没有视频样本时不是有效录像，不能归档成可播放文件。
            if (writer == null || writer.writtenVideoSampleCount == 0 || s.tempFile.length() <= 8L) {
                s.tempFile.delete()
                return
            }

            val tags = record?.tags ?: watermarkTags
            val (finalFile, finalSequence) = uniqueFinalFile(
                dayDir = FileNamingHelper.dayFolder(rootDir, s.startedAtEpochMs),
                waybill = s.waybill,
                startedAtEpochMs = s.startedAtEpochMs,
                sequence = s.sequence,
                tags = tags
            )
            finalFile.parentFile?.mkdirs()
            if (!s.tempFile.renameTo(finalFile)) {
                s.tempFile.copyTo(finalFile, overwrite = true)
                s.tempFile.delete()
            }

            // 以实际写入文件的样本时长为准；状态机时长包含已被截掉的尾部，不能直接采用。
            val actualDurationMs = writer.durationMs.takeIf { it > 0L } ?: run {
                val estimated = record?.durationMs ?: 0L
                (estimated - if (record?.trimTail == true) configProvider().trimTailMs else 0L)
                    .coerceAtLeast(0L)
            }
            val durationSec = if (actualDurationMs > 0L) {
                ((actualDurationMs + 500L) / 1000L).toInt().coerceAtLeast(1)
            } else {
                0
            }
            val recordingRecord = RecordingRecord(
                waybill = s.waybill,
                stationId = configProvider().stationId,
                videoFile = finalFile.name,
                startedAtEpochMs = s.startedAtEpochMs,
                durationSec = durationSec,
                trimTailMs = configProvider().trimTailMs,
                tags = tags,
                bookmarks = record?.bookmarks ?: emptyList(),
                sequence = finalSequence
            )
            // 普通与异常录像都保存元数据，历史页不再需要把普通录像时长兜底成 0。
            bookmarkStore.writeBesideVideo(finalFile, recordingRecord)
            onSessionSaved(recordingRecord)
        } catch (t: Throwable) {
            CrashLog.record(context, "封包保存", t)
            onError("录像保存失败，请检查存储空间")
        }
    }

    /**
     * 同名单号绝不覆盖：若目标文件已存在则自动递增序号（`_02`、`_03`…）。
     */
    private fun uniqueFinalFile(
        dayDir: File,
        waybill: String,
        startedAtEpochMs: Long,
        sequence: Int,
        tags: List<String>
    ): Pair<File, Int> {
        dayDir.mkdirs()
        var seq = sequence.coerceAtLeast(1)
        var file = File(
            dayDir,
            FileNamingHelper.buildFileName(waybill, startedAtEpochMs, seq, tags)
        )
        while (file.exists()) {
            seq++
            file = File(
                dayDir,
                FileNamingHelper.buildFileName(waybill, startedAtEpochMs, seq, tags)
            )
        }
        return file to seq
    }

    private fun attachWriterIfPossible(target: Session) {
        val vConfig = videoConfig ?: return
        if (target.writer != null) return
        // 正常录音时等音轨配置就绪；麦克风失败或关闭录音则立即写纯视频。
        if (configProvider().recordAudio && !audioFailed && audioConfig == null) return
        val aConfig = audioConfig?.takeIf { configProvider().recordAudio && !audioFailed }
        val writer = Fmp4SegmentWriter(target.tempFile, vConfig, aConfig)
        target.audioTrackEnabled = aConfig != null
        target.writer = writer
        target.ringBuffer = DelayRingBuffer(configProvider().trimTailUs, writer)
    }

    // ------------------------------------------------------------ 视频编码

    private fun startVideoDrainThread(encoder: MediaCodec, epoch: Int) {
        Thread({
            val info = MediaCodec.BufferInfo()
            var formatKnown = false
            // 代次不一致说明管线已被热重建替换：老线程安静退出，绝不能上报管线失败
            while (running && epoch == pipelineEpoch) {
                try {
                    when (val index = encoder.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!formatKnown) {
                                videoConfig = buildVideoConfig(encoder.outputFormat)
                                formatKnown = true
                                synchronized(lock) {
                                    session?.let { attachWriterIfPossible(it) }
                                }
                            }
                        }

                        else -> {
                            if (index >= 0) {
                                val buffer = encoder.getOutputBuffer(index)
                                if (buffer != null && info.size > 0 &&
                                    (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                                ) {
                                    buffer.position(info.offset)
                                    buffer.limit(info.offset + info.size)
                                    val data = ByteArray(info.size)
                                    buffer.get(data)
                                    val keyFrame =
                                        (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val sample = EncodedSample(
                                        track = TrackType.VIDEO,
                                        ptsUs = info.presentationTimeUs,
                                        data = data,
                                        isKeyFrame = keyFrame
                                    )
                                    if (audioPtsAnchorUs < 0L) {
                                        audioPtsAnchorUs = info.presentationTimeUs
                                    }
                                    latestVideoPtsUs = info.presentationTimeUs
                                    synchronized(lock) {
                                        session?.ringBuffer?.push(sample)
                                    }
                                }
                                encoder.releaseOutputBuffer(index, false)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (epoch != pipelineEpoch) break
                    failPipeline("视频编码已停止", t, "视频编码")
                    break
                }
            }
        }, "BoxLogVideoDrain").apply { isDaemon = true }.start()
    }

    private fun buildVideoConfig(format: MediaFormat): AvcCodecConfig {
        val csd0 = format.getByteBuffer("csd-0")?.let { buffer ->
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } ?: ByteArray(0)
        val csd1 = format.getByteBuffer("csd-1")?.let { buffer ->
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        }
        // 轨道宽高必须与编码画布一致（竖屏 3:4 = 1080×1440），否则播放器显示的画幅会错
        return AvcCodecConfig.fromCsd(csd0, csd1, canvasWidth, canvasHeight)
    }

    // ------------------------------------------------------------ 音频管线

    private fun startAudioPipeline(epoch: Int) {
        audioExecutor.execute {
            try {
                val record = buildAudioRecord()
                if (record == null) {
                    if (epoch != pipelineEpoch) return@execute
                    audioFailed = true
                    audioConfig = null
                    synchronized(lock) { session?.let { attachWriterIfPossible(it) } }
                    onError("麦克风不可用，本次使用静音录像")
                    return@execute
                }
                audioRecord = record
                record.startRecording()

                val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    AUDIO_SAMPLE_RATE,
                    AUDIO_CHANNELS
                ).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_FRAME_BYTES * 4)
                }
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                if (epoch != pipelineEpoch) {
                    // 期间管线被热重建替换：这一个音频实例已经过时，立刻收拾干净
                    runCatching { record.stop() }
                    runCatching { record.release() }
                    runCatching { encoder.stop() }
                    runCatching { encoder.release() }
                    return@execute
                }
                audioEncoder = encoder
                audioConfig = AacCodecConfig.forAacLc(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS)
                synchronized(lock) { session?.let { attachWriterIfPossible(it) } }
                audioSamplesWritten = 0L

                val pcm = ShortArray(AAC_FRAME_BYTES / 2)
                val info = MediaCodec.BufferInfo()
                while (running && epoch == pipelineEpoch) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read <= 0) continue
                    feedAudioEncoder(encoder, pcm, read)
                    drainAudioEncoder(encoder, info)
                }
                runCatching { record.stop() }
                encoder.stop()
                encoder.release()
            } catch (t: Throwable) {
                // 老代次的线程被打断属于正常收尾，不能把新管线标记成"音频失败"
                if (epoch != pipelineEpoch) return@execute
                audioFailed = true
                audioConfig = null
                runCatching { audioRecord?.release() }
                audioRecord = null
                runCatching { audioEncoder?.release() }
                audioEncoder = null
                if (running) {
                    CrashLog.record(context, "音频编码", t)
                    onError("环境音录制已停止，视频仍会继续保存")
                }
                synchronized(lock) { session?.let { attachWriterIfPossible(it) } }
            }
        }
    }

    private fun buildAudioRecord(): AudioRecord? {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null
        val minBuffer = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBuffer * 2, AAC_FRAME_BYTES * 8)
        return try {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (t: Throwable) {
            null
        }
    }

    private fun feedAudioEncoder(encoder: MediaCodec, pcm: ShortArray, read: Int) {
        val inputIndex = encoder.dequeueInputBuffer(10_000)
        if (inputIndex < 0) return
        val buffer = encoder.getInputBuffer(inputIndex) ?: return
        buffer.clear()
        val byteCount = read * 2
        val bytes = ByteArray(byteCount)
        for (i in 0 until read) {
            val v = pcm[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        buffer.put(bytes)
        val ptsUs = nextAudioPtsUs(read)
        encoder.queueInputBuffer(inputIndex, 0, byteCount, ptsUs, 0)
    }

    /**
     * 音频 pts = 基准 + 已累计采样数换算的时间。
     *
     * 与 [realignAudioClock] 共用一把锁：切单瞬间不能出现「新基准 + 旧采样数」的错位。
     */
    private fun nextAudioPtsUs(samples: Int): Long = synchronized(audioClockLock) {
        val anchor = audioPtsAnchorUs
        val pts = if (anchor < 0L) 0L else anchor + audioSamplesWritten * 1_000_000L / AUDIO_SAMPLE_RATE
        audioSamplesWritten += samples
        pts
    }

    private fun drainAudioEncoder(encoder: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = encoder.outputFormat
                    val asc = format.getByteBuffer("csd-0")?.let { buffer ->
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    }
                    audioConfig = if (asc != null && asc.isNotEmpty()) {
                        AacCodecConfig(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS, asc)
                    } else {
                        AacCodecConfig.forAacLc(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS)
                    }
                    synchronized(lock) { session?.let { attachWriterIfPossible(it) } }
                }

                index >= 0 -> {
                    val buffer = encoder.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buffer.get(data)
                        val sample = EncodedSample(
                            track = TrackType.AUDIO,
                            ptsUs = info.presentationTimeUs,
                            data = data
                        )
                        synchronized(lock) { session?.ringBuffer?.push(sample) }
                    }
                    encoder.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    // ------------------------------------------------------------ 镜头（前后摄 / 变焦）

    /**
     * 按配置选后置或前置；设备没有该镜头时**安全回落后置**。
     *
     * 前置在某些平板上可能不存在（或不可动态添加），直接 bind 会抛
     * `IllegalArgumentException`，表现为"点开始工作直接失败"。
     */
    private fun resolveSelector(
        provider: ProcessCameraProvider,
        facing: CameraFacing
    ): CameraSelector {
        val wanted = if (facing == CameraFacing.FRONT) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        val available = runCatching { provider.hasCamera(wanted) }.getOrDefault(false)
        if (available) return wanted
        diag("camera facing=$facing unavailable, fallback to BACK")
        return CameraSelector.DEFAULT_BACK_CAMERA
    }

    /**
     * 重读当前镜头的真实能力。
     *
     * `zoomState` 是 StateFlow 的 value，绑定瞬间可能是 null，因此这里既在绑定时调、
     * 也被 [cameraCapabilities] 在 ticker 里反复调用 —— 一旦相机报出区间，
     * 焦段栏下一拍就会出现，不需要用户重开工作。
     */
    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun refreshCapabilities(cam: Camera? = camera) {
        if (cam == null) {
            capabilities = CameraCapabilities()
            return
        }
        val info = cam.cameraInfo
        val front = runCatching { info.lensFacing == CameraSelector.LENS_FACING_FRONT }
            .getOrDefault(false)
        val flash = runCatching { info.hasFlashUnit() }.getOrDefault(false)
        val supportsAf = runCatching {
            val modes = Camera2CameraInfo.from(info)
                .getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            // 只有 [OFF] 的机型是定焦镜头：此时定焦按钮无意义
            modes?.any { it != CameraMetadata.CONTROL_AF_MODE_OFF } == true
        }.getOrDefault(!front)
        val zoom = runCatching { info.zoomState.value }.getOrNull()
        capabilities = CameraCapabilities(
            isFront = front,
            hasFlash = flash && !front,
            supportsAutoFocus = supportsAf,
            minZoomRatio = zoom?.minZoomRatio ?: 1f,
            maxZoomRatio = zoom?.maxZoomRatio ?: 1f,
            bound = true
        )
    }

    /** UI 每秒读一次：既拿能力也顺手把 `zoomState` 补上新值 */
    fun cameraCapabilities(): CameraCapabilities {
        refreshCapabilities()
        return capabilities
    }

    /** 当前是前置镜头（未绑定时按配置推断，避免 UI 闪一下后置的按钮） */
    fun isFrontCamera(): Boolean {
        val caps = capabilities
        return if (caps.bound) caps.isFront else configProvider().cameraFacing == CameraFacing.FRONT
    }

    /** 当前生效的变焦比例 */
    fun currentZoomRatio(): Float = appliedZoom

    /**
     * 后置多焦段切换。
     *
     * 直接走 `CameraControl.setZoomRatio`：**不重启相机、不重建画布**，
     * 录像中切换也不会断流（这是"无缝变焦"与"换画幅"最本质的区别）。
     *
     * @return 夹紧后真正下发的比例（调用方据此落盘，保证配置与实际一致）
     */
    fun setZoomRatio(ratio: Float): Float {
        val cam = camera
        val caps = capabilities
        val target = if (cam == null || !caps.bound) {
            // 还没绑定：只挡非法值，等绑定后由 restoreZoom 再按真机区间夹一次
            ZoomLevels.clamp(ratio, ZoomLevels.MIN_SAVED_ZOOM, ZoomLevels.MAX_SAVED_ZOOM)
        } else {
            ZoomLevels.clamp(ratio, caps.minZoomRatio, caps.maxZoomRatio)
        }
        appliedZoom = target
        if (cam != null) {
            runCatching { cam.cameraControl.setZoomRatio(target) }
                .onFailure { diag("setZoomRatio($target) failed: ${it.message}") }
            diag("zoom -> $target (range ${caps.minZoomRatio}..${caps.maxZoomRatio})")
        }
        return target
    }

    /**
     * 绑定就绪后恢复上次焦段。
     *
     * 前置一律回 1x：自拍本来就不需要裁切放大，沿用一个 2x 会让画面糊成一片。
     */
    private fun restoreZoom(caps: CameraCapabilities) {
        val requested = if (caps.isFront) ZoomLevels.NORMAL_RATIO else configProvider().zoomRatio
        val target = ZoomLevels.clamp(requested, caps.minZoomRatio, caps.maxZoomRatio)
        appliedZoom = target
        val cam = camera ?: return
        runCatching { cam.cameraControl.setZoomRatio(target) }
            .onFailure { diag("restoreZoom($target) failed: ${it.message}") }
        diag("zoom restored $target (requested=$requested range=${caps.minZoomRatio}..${caps.maxZoomRatio})")
    }

    // ------------------------------------------------------------ 相机

    @SuppressLint("UnsafeOptInUsageError")
    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera(
        lifecycleOwner: LifecycleOwner,
        analyzer: ImageAnalysis.Analyzer
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                // 前后摄由设置决定；设备没有前置时安全回落后置，绝不因此开不了工
                val selector = resolveSelector(provider, configProvider().cameraFacing)
                // 传感器方向要先拿到：它决定了相机缓冲区是横的还是竖的（前置通常是 270）
                sensorOrientation = runCatching {
                    val info = selector.filter(provider.availableCameraInfos).firstOrNull()
                    info?.let {
                        Camera2CameraInfo.from(it)
                            .getCameraCharacteristic(CameraCharacteristics.SENSOR_ORIENTATION)
                    } ?: 90
                }.getOrDefault(90)

                val targetRotation = displaySurfaceRotation()
                diag(
                    "camera bound sensorRotationDegrees=$sensorOrientation " +
                        "facing=${configProvider().cameraFacing} " +
                        "displayRotation=${displayRotationDegrees()} " +
                        "targetRotation=$targetRotation captureAspect=${configProvider().captureAspect}"
                )
                val aspectStrategy = aspectStrategyFor(configProvider().captureAspect)
                val previewBuilder = Preview.Builder()
                    .setTargetRotation(targetRotation)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspectStrategy)
                            .build()
                    )
                // 挂一个轻量 session 回调：持续记录每帧的真实焦距与 AF 状态。
                // 定焦要拿这个值做 CONTROL_AF_MODE_OFF + LENS_FOCUS_DISTANCE，
                // 没有它就只能"假装"锁定，小米等 HAL 会自己重新搜索焦点。
                Camera2Interop.Extender(previewBuilder)
                    .setSessionCaptureCallback(focusProbe)
                val preview = previewBuilder.build()
                preview.setSurfaceProvider { request ->
                    val bufferWidth = request.resolution.width
                    val bufferHeight = request.resolution.height
                    // 这是 CameraX 已经按缓冲区 + 屏幕计算好的角度，直接采用可避免
                    // 部分机型 SENSOR_ORIENTATION 与实际出图方向不一致造成的侧躺。
                    request.setTransformationInfoListener(
                        java.util.concurrent.Executor { command -> command.run() }
                    ) { info ->
                        val degrees = ((info.rotationDegrees % 360) + 360) % 360
                        val crop = Rect(info.cropRect)
                        cameraTransformRotation = degrees
                        cameraTransformCrop = crop
                        cameraHasTransform = info.hasCameraTransform()
                        diag(
                            "TransformationInfo rotationDegrees=$degrees " +
                                "cropRect=$crop " +
                                "hasCameraTransform=${info.hasCameraTransform()} " +
                                "mirroring=${info.isMirroring()}"
                        )
                        if (videoEncoder != null) {
                            glHandler.post {
                                glPipeline.setTransformation(
                                    rotationDegrees = degrees,
                                    cropRect = crop,
                                    hasCameraTransform = info.hasCameraTransform()
                                )
                            }
                        }
                    }
                    diag("SurfaceRequest resolution=${bufferWidth}x$bufferHeight")
                    glHandler.post {
                        try {
                            if (!running) return@post
                            if (videoEncoder == null) {
                                // 画布尺寸只能由**真实缓冲区尺寸**决定，这里才知道
                                startEncoderAndGl(bufferWidth, bufferHeight)
                            }
                            if (!running) return@post
                            request.provideSurface(
                                glPipeline.cameraSurface,
                                ContextCompat.getMainExecutor(context)
                            ) { }
                        } catch (t: Throwable) {
                            failPipeline("画面管线启动失败", t, "相机输出表面")
                        }
                    }
                }
                val analysis = ImageAnalysis.Builder()
                    .setTargetRotation(targetRotation)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspectStrategy)
                            .build()
                    )
                    .build()
                analysis.setAnalyzer(analysisExecutor, analyzer)
                provider.unbindAll()
                val bound = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                // 留着引用：扫码反查要让出/收回相机时必须精确解绑这两个用例
                workbenchPreview = preview
                workbenchAnalysis = analysis
                workbenchLifecycleOwner = lifecycleOwner
                cameraPausedForLookup = false
                // 保存 Camera 引用：补光灯 / 定焦 / 变焦都挂在 CameraControl 上
                camera = bound
                // 能力必须每次绑定时重读：换镜头后闪光灯 / AF / 变焦区间全都变了
                refreshCapabilities(bound)
                val caps = capabilities
                if (caps.isFront) {
                    // 前置没有闪光灯、多数没有 AF：把意图一并清掉，
                    // 否则一旦切回后置会自动把灯点亮 / 把焦点钉死，用户以为见鬼
                    torchRequested = false
                    focusLocked = false
                    lockedFocusDistance = -1f
                    lastAfState = -1
                    diag("front camera bound: torch/focus intent cleared")
                }
                runCatching {
                    if (torchRequested && caps.hasFlash) {
                        bound.cameraControl.enableTorch(true)
                    }
                    if (focusLocked && caps.supportsAutoFocus) {
                        focusAt(lastFocusNormX, lastFocusNormY, lockAfterFocus = true)
                    }
                }
                // 后置恢复上次焦段；前置统一回 1x（自拍不需要裁切放大）
                restoreZoom(caps)
                diag(
                    "camera bound hasFlashUnit=${caps.hasFlash} front=${caps.isFront} " +
                        "af=${caps.supportsAutoFocus} zoom=${caps.minZoomRatio}..${caps.maxZoomRatio} " +
                        "appliedZoom=$appliedZoom"
                )

                // 记录分析流真实尺寸：它和预览同属相机输出，可反推相机是否横屏出图
                runCatching {
                    val info = analysis.resolutionInfo
                    if (info != null) {
                        analysisSize = "${info.resolution.width}×${info.resolution.height}"
                        diag("ImageAnalysis resolution=$analysisSize")
                    }
                }
            } catch (t: Throwable) {
                failPipeline("相机启动失败", t, "相机启动")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * 取景框比例 → CameraX 分辨率策略。
     *
     * 必须让**相机流本身**就是所选比例（默认 4:3）：只改 GL 里的裁剪系数不叫"改比例"，
     * 那样相机还是 16:9、画布也是 16:9，圈到 4:3 只能靠裁掉两侧，用户看到的是"没生效"。
     */
    private fun aspectStrategyFor(captureAspect: Int): AspectRatioStrategy =
        if (captureAspect == 1) {
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        } else {
            AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        }

    /**
     * 屏幕当前旋转角度（兼容 API 26）。
     *
     * **只能用 DisplayManager 读**：`Context.getDisplay()` 在非视觉 Context（Application、
     * Service）上会抛 `UnsupportedOperationException: Tried to obtain display from a Context
     * not associated with one`，而 Kotlin 的 `?.` 拦不住异常本身。录制器拿的是 Application
     * Context，一旦抛出来就把整个管线初始化打断——表现正是"点开始工作后预览全黑，
     * 时间线报相机输出表面异常"。这里再兜一层 runCatching，任何机型读不到都退回 0°。
     */
    private fun displaySurfaceRotation(): Int = runCatching {
        context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.rotation
    }.getOrNull() ?: Surface.ROTATION_0

    private fun displayRotationDegrees(): Int =
        when (displaySurfaceRotation()) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BoxLogScan").apply { isDaemon = true }
    }

    // ------------------------------------------------------------ 水印

    private fun renderWatermark(): Boolean {
        val config = configProvider()
        val now = watermarkEpochMsProvider()
        return overlay.render(
            waybill = watermarkWaybill,
            stationId = config.stationId,
            tags = watermarkTags,
            epochMs = now,
            timeTrusted = watermarkTimeTrusted,
            showStation = config.showStationWatermark,
            showWaybill = config.showWaybillWatermark,
            showTime = config.showTimeWatermark
        )
    }

    // ------------------------------------------------------------ 释放

    private fun releaseInternal() {
        running = false
        cameraPausedForLookup = false
        workbenchPreview = null
        workbenchAnalysis = null
        workbenchLifecycleOwner = null
        // 统一收灯、解除定焦：暂停/退出后镜头不能继续烤着，也不能保持锁定焦点
        runCatching { resetCameraControls() }
        camera = null
        capabilities = CameraCapabilities()
        appliedZoom = 1f
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null
        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null
        runCatching { cameraProvider?.unbindAll() }
        glHandler.post {
            glPipeline.release()
            inputSurface?.release()
            inputSurface = null
        }
    }

    private fun diag(message: String) {
        Log.i(TAG, message)
        runCatching {
            val file = File(context.filesDir, "camera_pipeline.log")
            file.appendText("${System.currentTimeMillis()} $message\n")
        }
    }

    companion object {
        private const val TAG = "BOXLOG_CAMERA"
        private const val FRAME_RATE = 30
        private const val KEY_FRAME_INTERVAL_SEC = 1

        /** 普通点击对焦后多久恢复连续自动对焦（秒） */
        private const val FOCUS_AUTO_CANCEL_SEC = 3L

        /** 合焦后等待真实焦距的轮询间隔与上限（12 × 50ms = 600ms） */
        private const val FOCUS_POLL_INTERVAL_MS = 50L
        private const val FOCUS_SETTLE_MAX_ATTEMPTS = 12

        /** 缓冲区尺寸未知时的兜底画面比例（3:4 竖屏） */
        private const val DEFAULT_UPRIGHT_ASPECT = 3f / 4f

        const val AUDIO_SAMPLE_RATE = 44_100
        const val AUDIO_CHANNELS = 1
        private const val AUDIO_BITRATE = 128_000
        private const val AAC_FRAME_BYTES = 2048
    }
}
