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
import android.hardware.camera2.CameraCharacteristics
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.boxlog.app.model.RecordingRecord
import com.boxlog.app.model.RecordingSnapshot
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.storage.BookmarkJsonStore
import com.boxlog.app.storage.CrashLog
import com.boxlog.app.storage.FileNamingHelper
import java.io.File
import java.util.concurrent.Executors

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

    /** 当前手动补转角（0/180）；自动方向由纹理矩阵负责 */
    @Volatile private var appliedRotation: Int = 0

    /** 当前实际生效的水平镜像 */
    @Volatile private var appliedMirror: Boolean = false

    /** 当前实际生效的"完整留边" */
    @Volatile private var appliedLetterbox: Boolean = false

    // 上一次看到的配置快照：只响应"配置变化"，不让旧配置覆盖用户刚做的操作
    private var lastConfigRotation: Int? = null
    private var lastConfigMirror: Boolean? = null
    private var lastConfigLetterbox: Boolean? = null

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

    /** 启动时请求的旋转角：-1 = 自动（等真实缓冲区尺寸再判定） */
    @Volatile private var requestedRotation: Int = -1

    /** 屏幕预览的 Surface 提供者（GL 初始化后才用得上） */
    private var displaySurfaceProvider: () -> Surface? = { null }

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
        analyzer: ImageAnalysis.Analyzer,
        rotationDegrees: Int
    ) {
        if (running) return
        this.displaySurfaceProvider = displaySurfaceProvider
        requestedRotation = rotationDegrees
        cameraTransformRotation = -1
        cameraTransformCrop = null
        cameraHasTransform = true
        glFailureReported = false
        pipelineFailureReported = false
        audioFailed = false
        videoConfig = null
        audioConfig = null
        audioPtsAnchorUs = -1L
        audioSamplesWritten = 0L
        analysisSize = ""
        // 编码器不能在这里建：画布尺寸必须等相机给出**真实缓冲区尺寸**后才能定，
        // 提前用"设置里选的比例"建画布正是历史上画面被拉伸的根源。
        runCatching { File(context.filesDir, "camera_pipeline.log").writeText("") }
        diag("start requestedRotation=$rotationDegrees displayRotation=${displayRotationDegrees()}")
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
        appliedLetterbox = config.letterboxFit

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
        glPipeline.setLetterbox(appliedLetterbox)
        displaySurfaceProvider()?.let { glPipeline.setDisplaySurface(it) }
        glPipeline.setFrameAvailableListener(glHandler) { safeGlFrame() }

        diag(
            "encoder prepared buffer=${bufferWidth}x${bufferHeight} " +
                "canvas=${canvasW}x$canvasH rotation=$rotation " +
                "manual=${appliedRotation} mirror=$appliedMirror " +
                "transformRotation=$cameraTransformRotation " +
                "transformCrop=$cameraTransformCrop hasCameraTransform=$cameraHasTransform"
        )

        startVideoDrainThread(encoder)
        if (config.recordAudio) startAudioPipeline()
    }

    /**
     * 启动时的方向判定。
     *
     * 先算出与缓冲区同轴的自动角度，再用它把用户的手动值收敛过去：
     * 手动值只允许在同一奇偶性内变化（±180），否则画布会变成横的、画面被掰歪。
     */
    private fun resolveRotation(bufferWidth: Int, bufferHeight: Int): Int {
        // CameraX 的 TransformationInfo 已经包含目标方向、缓冲区和屏幕方向，
        // 比单看 SENSOR_ORIENTATION 更可靠；拿不到时才回退到传感器推算。
        val auto = cameraTransformRotation.takeIf { it >= 0 }
            ?: autoRotationDegrees(bufferWidth, bufferHeight)
        val override = requestedRotation
        if (override < 0) return auto
        return EncoderCanvas.snapToParity(override, EncoderCanvas.rotationParity(auto))
    }

    /** 手动补转只允许 0/180；真正的自动方向由纹理矩阵和 TransformationInfo 处理。 */
    private fun manualRotationFor(override: Int): Int {
        if (override < 0) return 0
        val normalized = ((override % 360) + 360) % 360
        return if (normalized % 180 == 0) normalized else (normalized + 90) % 360
    }

    /** 单帧渲染：异常只上报一次并落盘，绝不让 GL 线程崩溃 */
    private fun safeGlFrame() {
        try {
            // 预览表面可能晚于管线就绪（SurfaceView 还没 create），这里补挂一次，
            // 否则会出现"录制正常但屏幕全黑"。
            if (!glPipeline.hasDisplaySurface()) {
                displaySurfaceProvider()?.let { glPipeline.setDisplaySurface(it) }
            }
            glPipeline.drawFrame {
                syncRotationFromConfig()
                renderWatermark()
            }
        } catch (t: Throwable) {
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

    /** 当前画面旋转角（顺时针） */
    fun currentRotationDegrees(): Int = appliedRotation

    /** 当前是否处于镜像状态 */
    fun currentMirror(): Boolean = appliedMirror

    /** 手动补转：只翻 180°，自动方向由 CameraX 纹理矩阵负责 */
    fun applyRotationNow(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        val safe = if (normalized % 180 == 0) normalized else (normalized + 90) % 360
        appliedRotation = safe
        glHandler.post { glPipeline.setManualRotation(safe) }
        diag("manual rotation -> $safe")
    }

    /** 水平镜像开关：立刻生效，水印文字不受影响 */
    fun applyMirrorNow(enabled: Boolean) {
        appliedMirror = enabled
        glHandler.post { glPipeline.setMirror(enabled) }
    }

    /** 交回自动方向：清除手动 180°，纹理矩阵会恢复系统方向 */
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
        if (lastConfigLetterbox != config.letterboxFit) {
            lastConfigLetterbox = config.letterboxFit
            if (config.letterboxFit != appliedLetterbox) {
                appliedLetterbox = config.letterboxFit
                glPipeline.setLetterbox(appliedLetterbox)
            }
        }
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
        synchronized(lock) {
            session?.let { finishSessionInternal(it, trimTail = false, record = null) }
            session = null
        }
        releaseInternal()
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
            attachWriterIfPossible(newSession)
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

    private fun startVideoDrainThread(encoder: MediaCodec) {
        Thread({
            val info = MediaCodec.BufferInfo()
            var formatKnown = false
            while (running) {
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
                                    synchronized(lock) {
                                        session?.ringBuffer?.push(sample)
                                    }
                                }
                                encoder.releaseOutputBuffer(index, false)
                            }
                        }
                    }
                } catch (t: Throwable) {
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

    private fun startAudioPipeline() {
        audioExecutor.execute {
            try {
                val record = buildAudioRecord()
                if (record == null) {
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
                audioEncoder = encoder
                audioConfig = AacCodecConfig.forAacLc(AUDIO_SAMPLE_RATE, AUDIO_CHANNELS)
                synchronized(lock) { session?.let { attachWriterIfPossible(it) } }
                audioSamplesWritten = 0L

                val pcm = ShortArray(AAC_FRAME_BYTES / 2)
                val info = MediaCodec.BufferInfo()
                while (running) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read <= 0) continue
                    feedAudioEncoder(encoder, pcm, read)
                    drainAudioEncoder(encoder, info)
                }
                runCatching { record.stop() }
                encoder.stop()
                encoder.release()
            } catch (t: Throwable) {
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
        val ptsUs = if (audioPtsAnchorUs < 0) 0L else {
            audioPtsAnchorUs + audioSamplesWritten * 1_000_000L / AUDIO_SAMPLE_RATE
        }
        encoder.queueInputBuffer(inputIndex, 0, byteCount, ptsUs, 0)
        audioSamplesWritten += read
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
                val selector = CameraSelector.DEFAULT_BACK_CAMERA
                // 传感器方向要先拿到：它决定了相机缓冲区是横的还是竖的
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
                        "displayRotation=${displayRotationDegrees()} " +
                        "targetRotation=$targetRotation captureAspect=${configProvider().captureAspect}"
                )
                val aspectStrategy = aspectStrategyFor(configProvider().captureAspect)
                val preview = Preview.Builder()
                    .setTargetRotation(targetRotation)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspectStrategy)
                            .build()
                    )
                    .build()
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
                provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)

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
            timeTrusted = watermarkTimeTrusted
        )
    }

    // ------------------------------------------------------------ 释放

    private fun releaseInternal() {
        running = false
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
        const val AUDIO_SAMPLE_RATE = 44_100
        const val AUDIO_CHANNELS = 1
        private const val AUDIO_BITRATE = 128_000
        private const val AAC_FRAME_BYTES = 2048
    }
}
