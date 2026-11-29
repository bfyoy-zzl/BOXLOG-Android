package com.boxlog.app.ui

import android.app.Application
import android.content.Intent
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import com.boxlog.app.audio.SystemInterruptMonitor
import com.boxlog.app.audio.VoiceAnnouncer
import com.boxlog.app.clock.NtpClock
import com.boxlog.app.data.ConfigStore
import com.boxlog.app.model.AppState
import com.boxlog.app.model.Bookmark
import com.boxlog.app.model.CameraFacing
import com.boxlog.app.model.CommandType
import com.boxlog.app.model.LookupPolicy
import com.boxlog.app.model.RecordingRecord
import com.boxlog.app.model.RecordingSnapshot
import com.boxlog.app.model.ScanEvent
import com.boxlog.app.model.ScanFeedback
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.model.VideoResolution
import com.boxlog.app.recorder.FocusMapping
import com.boxlog.app.recorder.VideoRecorderController
import com.boxlog.app.recorder.WatermarkOverlay
import com.boxlog.app.scanner.BarcodeFilterEngine
import com.boxlog.app.scanner.MlKitScanAnalyzer
import com.boxlog.app.state.RecordingSink
import com.boxlog.app.state.RecordingStateMachine
import com.boxlog.app.storage.BookmarkJsonStore
import com.boxlog.app.storage.CardExporter
import com.boxlog.app.storage.CardPreset
import com.boxlog.app.storage.CommandCardGenerator
import com.boxlog.app.storage.CrashLog
import com.boxlog.app.storage.FileNamingHelper
import com.boxlog.app.storage.VideoRepository
import com.boxlog.app.update.GitHubUpdateManager
import com.boxlog.app.update.UpdateAction
import com.boxlog.app.update.UpdateCheck
import com.boxlog.app.update.UpdateConfig
import com.boxlog.app.update.UpdateUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WorkbenchUiState(
    val state: AppState = AppState.IDLE_STOPPED,
    val waybill: String? = null,
    val sequence: Int = 0,
    val elapsedMs: Long = 0L,
    val tags: List<String> = emptyList(),
    val stationId: String = "工位01",
    val storageBytes: Long = 0L,
    val batteryPercent: Int = -1,
    /** 当前手动画面旋转角：0/90/180/270（0 = 跟随自动摆正） */
    val rotationDegrees: Int = 0,
    /** 画面是否处于水平镜像状态 */
    val mirrorEnabled: Boolean = false,
    /** 补光灯是否开启 */
    val torchOn: Boolean = false,
    /** 设备是否有闪光灯（没有就把按钮置灰） */
    val torchAvailable: Boolean = false,
    /** 是否锁定对焦 */
    val focusLocked: Boolean = false,
    /** 当前是否前置镜头（前置隐藏焦段栏、补光、定焦） */
    val cameraFront: Boolean = false,
    /** 当前镜头是否有闪光灯（前置 / 无灯设备隐藏「补光」） */
    val cameraHasFlash: Boolean = true,
    /** 当前镜头是否支持自动对焦（定焦镜头隐藏「定焦」） */
    val cameraSupportsFocus: Boolean = true,
    /** 相机自报的变焦区间（1x~1x 表示定焦机，焦段栏自动隐藏） */
    val zoomMinRatio: Float = 1f,
    val zoomMaxRatio: Float = 1f,
    /** 当前生效的焦段 */
    val zoomRatio: Float = 1f,
    /** 今日已录单数 */
    val todayCount: Int = 0,
    /** 今日异常单数 */
    val todayAbnormal: Int = 0,
    /** 最近一次扫码的视觉反馈（驱动边框闪烁与大号胶囊） */
    val scanFeedback: ScanFeedback? = null,
    val timeline: List<String> = emptyList()
)

/**
 * 全局编排：状态机 <- 扫码 / 中断，状态机 -> 录制器 / 播报 / UI。
 */
class BoxLogViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application
    private val mainHandler = Handler(Looper.getMainLooper())

    val configStore = ConfigStore(app).also { it.bootstrap() }
    private val bookmarkStore = BookmarkJsonStore()
    private val announcer = VoiceAnnouncer(app)
    private val ntp = NtpClock()
    private val monitor = SystemInterruptMonitor(app)
    private val overlay = WatermarkOverlay(1080, 1440)
    private val filter = BarcodeFilterEngine { configStore.current }
    private val cardGenerator = CommandCardGenerator(app)

    val rootDir: File = File(
        app.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: app.filesDir,
        "BoxLog"
    ).apply { mkdirs() }

    val repository = VideoRepository(app, rootDir, bookmarkStore)

    private var sessionStartedAtEpochMs: Long = 0L

    private val _uiState = MutableStateFlow(WorkbenchUiState(stationId = configStore.current.stationId))
    val uiState: StateFlow<WorkbenchUiState> = _uiState.asStateFlow()

    private val _history = MutableStateFlow<List<VideoRepository.Item>>(emptyList())
    val history: StateFlow<List<VideoRepository.Item>> = _history.asStateFlow()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    /** 指令卡预览文件：非 null 时设置页弹出预览弹窗 */
    private val _cardPreview = MutableStateFlow<File?>(null)
    val cardPreview: StateFlow<File?> = _cardPreview.asStateFlow()

    /** 指令卡正在生成 / 保存（按钮置灰用） */
    private val _cardBusy = MutableStateFlow(false)
    val cardBusy: StateFlow<Boolean> = _cardBusy.asStateFlow()

    private val updateManager = GitHubUpdateManager(app)

    private val _updateState = MutableStateFlow(UpdateUiState())
    val updateState: StateFlow<UpdateUiState> = _updateState.asStateFlow()

    /** 正在跑的下载任务，取消时直接 cancel（下载循环每 64KB 检查一次协程状态） */
    private var downloadJob: Job? = null

    val config: StateFlow<SessionConfig> = configStore.configFlow.stateIn(
        viewModelScope, SharingStarted.Eagerly, configStore.current
    )

    private val recorder: VideoRecorderController = VideoRecorderController(
        context = app,
        overlay = overlay,
        rootDir = rootDir,
        configProvider = { configStore.current },
        bookmarkStore = bookmarkStore,
        onSessionSaved = { record ->
            mainHandler.post {
                _events.tryEmit("已保存 ${record.waybill}")
                refreshHistory()
            }
        },        onError = { message -> mainHandler.post { appendTimeline(message) } },
        onPipelineFailed = { message ->
            // 管线级失败：录制已经不可能继续，必须把界面拉回空闲，
            // 否则按钮卡在「暂停工作」、画面全黑，用户以为还在录。
            // 录制器自身在失败分支里已经 release，这里不用再 stop。
            mainHandler.post {
                appendTimeline("$message，请重新开始工作")
                runCatching { monitor.stop() }
                runCatching { stateMachine.onRecordingInterrupted(message, fatal = false) }
                refreshHistory()
            }
        }
    )

    private val sink = object : RecordingSink {
        override fun onStateChanged(state: AppState) {
            mainHandler.post {
                _uiState.value = _uiState.value.copy(state = state)
            }
        }

        override fun onRecordingStarted(snapshot: RecordingSnapshot) {
            sessionStartedAtEpochMs = ntp.nowEpochMs()
            recorder.beginSession(snapshot.waybill, snapshot.sequence, sessionStartedAtEpochMs)
            recorder.updateTags(snapshot.tags)
            mainHandler.post {
                _uiState.value = _uiState.value.copy(
                    waybill = snapshot.waybill,
                    sequence = snapshot.sequence,
                    elapsedMs = 0L,
                    tags = snapshot.tags
                )
                appendTimeline("开始录像 ${snapshot.waybill}")
            }
        }

        override fun onRecordingFinished(snapshot: RecordingSnapshot) {
            recorder.finishSession(snapshot)
            mainHandler.post {
                _uiState.value = _uiState.value.copy(
                    waybill = null,
                    elapsedMs = 0L,
                    tags = emptyList(),
                    sequence = 0
                )
            }
        }

        override fun onTagAdded(label: String, bookmark: Bookmark) {
            val tags = _uiState.value.tags.toMutableList().apply {
                if (!contains(label)) add(label)
            }
            recorder.updateTags(tags)
            mainHandler.post {
                _uiState.value = _uiState.value.copy(tags = tags)
                appendTimeline("标记 $label @ ${bookmark.offsetSec}s")
            }
        }

        override fun onAnnounce(text: String) {
            announcer.speak(text)
        }
    }

    private val stateMachine = RecordingStateMachine(
        configProvider = { configStore.current },
        sink = sink
    )

    init {
        ntp.sync()
        recorder.watermarkEpochMsProvider = { ntp.nowEpochMs() }
        recorder.watermarkTimeTrusted = ntp.synced
        ticker()
        refreshHistory()
        // 提示方式与音量跟随配置实时切换（语音 / 极速音效 / 静音），无需重启
        viewModelScope.launch {
            config.collect {
                announcer.setMode(it.audioFeedbackMode)
                announcer.setVolume(it.audioVolume)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = configStore.awaitReady() ?: return@launch
            runCatching {
                repository.cleanupExpired(
                    loaded.retentionDays,
                    loaded.protectAbnormalFromCleanup
                )
            }
        }
        // 启动静默检查一次（24 小时冷却）。总开关关闭时这里什么都不做，不联网。
        if (UpdateConfig.ENABLED) {
            _updateState.value = _updateState.value.copy(
                autoCheck = updateManager.autoCheckEnabled,
                lastCheckAt = updateManager.lastCheckAtMs
            )
            // 上次下完但没装成（进程被杀 / 没给安装权限）：先把包接回来，再谈检查
            restorePendingApk()
            checkForUpdate(manual = false)
        }
    }

    /** 从 `cache/updates/` 恢复已下载的安装包，避免用户重下一次几十 MB */
    private fun restorePendingApk() {
        val pending = updateManager.pendingApk() ?: return
        _updateState.value = _updateState.value.copy(
            readyApk = pending.second,
            needsInstallPermission = !updateManager.canInstallPackages()
        )
    }

    private fun ticker() {
        viewModelScope.launch {
            var tick = 0
            while (isActive) {
                delay(200)
                tick++
                val state = stateMachine.state
                if (state == AppState.RECORDING) {
                    _uiState.value = _uiState.value.copy(
                        elapsedMs = stateMachine.currentElapsedMs()
                    )
                }
                if (tick % 5 == 0) {
                    recorder.watermarkTimeTrusted = ntp.synced
                    val available = monitor.availableStorageBytes()
                    val battery = monitor.batteryPercent()
                    val rotation = recorder.currentRotationDegrees()
                    val mirror = recorder.currentMirror()
                    // 相机是异步绑定的，补光/定焦/变焦区间必须持续刷新，
                    // 否则前置切回来以后按钮还是老样子
                    val caps = recorder.cameraCapabilities()
                    val torchAvailable = recorder.isTorchAvailable()
                    val zoom = recorder.currentZoomRatio()
                    val current = _uiState.value
                    if (available != current.storageBytes ||
                        battery != current.batteryPercent ||
                        rotation != current.rotationDegrees ||
                        mirror != current.mirrorEnabled ||
                        torchAvailable != current.torchAvailable ||
                        caps.isFront != current.cameraFront ||
                        caps.hasFlash != current.cameraHasFlash ||
                        caps.supportsAutoFocus != current.cameraSupportsFocus ||
                        caps.minZoomRatio != current.zoomMinRatio ||
                        caps.maxZoomRatio != current.zoomMaxRatio ||
                        zoom != current.zoomRatio
                    ) {
                        _uiState.value = current.copy(
                            storageBytes = available,
                            batteryPercent = battery,
                            rotationDegrees = rotation,
                            mirrorEnabled = mirror,
                            torchAvailable = torchAvailable,
                            cameraFront = caps.isFront,
                            cameraHasFlash = caps.hasFlash,
                            cameraSupportsFocus = caps.supportsAutoFocus,
                            zoomMinRatio = caps.minZoomRatio,
                            zoomMaxRatio = caps.maxZoomRatio,
                            zoomRatio = zoom
                        )
                    }
                }
            }
        }
    }

    /** 退后台 / 来电：立即安全封存已落盘内容，不丢片 */
    fun suspendWork(reason: String) {
        clearScanFeedback()
        if (stateMachine.state == AppState.RECORDING) {
            stateMachine.onRecordingInterrupted(reason, fatal = false)
            recorder.stop()
            monitor.stop()
            refreshHistory()
        }
    }

    /** 切回前台重新校准取证时间 */
    fun syncTime() {
        ntp.sync()
        mainHandler.postDelayed({
            recorder.watermarkTimeTrusted = ntp.synced
        }, 2_000)
    }

    // ------------------------------------------------------------ 工作模式

    fun startWork(lifecycleOwner: LifecycleOwner, surfaceProvider: () -> Surface?): Boolean {
        if (monitor.availableStorageBytes() in 1 until SystemInterruptMonitor.MIN_FREE_BYTES) {
            appendTimeline("存储空间不足 1GB，无法开始工作")
            return false
        }
        if (!recorder.isRunning) {
            // 相机 / 编码器 / 权限相关的失败一律就地拦下，绝不把主线程带走
            val started = runCatching {
                val analyzer = MlKitScanAnalyzer(filter) { event ->
                    mainHandler.post { handleScan(event) }
                }
                recorder.start(
                    lifecycleOwner = lifecycleOwner,
                    displaySurfaceProvider = surfaceProvider,
                    analyzer = analyzer
                )
                monitor.start { interrupt ->
                    mainHandler.post {
                        appendTimeline(interrupt.message)
                        if (interrupt.kind == SystemInterruptMonitor.Kind.CALL ||
                            interrupt.kind == SystemInterruptMonitor.Kind.STORAGE_LOW ||
                            interrupt.kind == SystemInterruptMonitor.Kind.ERROR
                        ) {
                            stateMachine.onRecordingInterrupted(interrupt.message, interrupt.fatal)
                        }
                    }
                }
            }
            if (started.isFailure) {
                val t = started.exceptionOrNull()
                CrashLog.record(app, "开始工作", t ?: RuntimeException("未知失败"))
                appendTimeline("开始工作失败，请检查相机权限后重试")
                return false
            }
        }
        stateMachine.startWork()
        val caps = recorder.cameraCapabilities()
        _uiState.value = _uiState.value.copy(
            stationId = configStore.current.stationId,
            rotationDegrees = recorder.currentRotationDegrees(),
            mirrorEnabled = recorder.currentMirror(),
            torchAvailable = recorder.isTorchAvailable(),
            cameraFront = caps.isFront,
            cameraHasFlash = caps.hasFlash,
            cameraSupportsFocus = caps.supportsAutoFocus,
            zoomMinRatio = caps.minZoomRatio,
            zoomMaxRatio = caps.maxZoomRatio,
            zoomRatio = recorder.currentZoomRatio()
        )
        return true
    }

    fun pauseWork() {
        stateMachine.pauseWork()
        recorder.stop()
        monitor.stop()
        clearScanFeedback()
        // 暂停后灯必须灭、定焦解除，否则镜头会一直烤着并被锁在近处
        _uiState.value = _uiState.value.copy(torchOn = false, focusLocked = false)
        refreshHistory()
    }

    // ------------------------------------------------------------ 扫码反查

    /**
     * 打开扫码反查前先让出工作台相机。
     *
     * 只在 [AppState.WAITING_WAYBILL]（相机已开、还没录单）时需要：录像中不允许反查，
     * 空闲态相机本来就没占用。让出过程**不改业务状态、不播报、不碰编码器**。
     *
     * @return true = 相机已让出，反查结束必须调 [resumeCameraAfterLookup]
     */
    fun pauseCameraForLookup(): Boolean {
        if (!LookupPolicy.shouldYieldCamera(stateMachine.state)) return false
        return recorder.pauseCameraForLookup()
    }

    /** 反查关闭后把工作台相机绑回来；状态已离开「等待扫码」时只清标记，不重绑 */
    fun resumeCameraAfterLookup() {
        recorder.resumeCameraAfterLookup(
            rebind = LookupPolicy.shouldResumeCamera(stateMachine.state)
        )
    }

    /** 录像中禁止反查，其余状态（空闲 / 异常停录 / 等待扫码）都放行 */
    fun canOpenWaybillLookup(): Boolean = LookupPolicy.canOpen(stateMachine.state)

    /**
     * 底部「结束录制」：手动保存本单后回到等待扫码（**不截尾**、不受 3 秒防误扫限制）。
     *
     * 与扫码 STOP 走两条不同入口，避免把「人按的按钮」当成「扫到的指令」。
     */
    fun finishRecording(): Boolean {
        val saved = stateMachine.manualStopRecording()
        clearScanFeedback()
        if (saved) refreshHistory()
        return saved
    }

    /** 底部「停止工作」：录制中先把本单不截尾存下来，再退出工作回到待机 */
    fun stopWork() {
        if (stateMachine.state == AppState.RECORDING) {
            stateMachine.manualStopRecording()
        }
        pauseWork()
    }

    /** 工作台快捷胶囊：直接复用指令码逻辑，与扫码完全等价（冷却/打标/作废都一样） */
    fun triggerCommand(type: CommandType) {
        stateMachine.onCommand(type)
    }

    fun attachDisplaySurface(surface: Surface?) {
        recorder.setDisplaySurface(surface)
    }

    /** 预览窗口尺寸变化：录制中也要同步，避免视口按旧尺寸把画面拉伸 */
    fun updateDisplaySize(width: Int, height: Int) {
        recorder.updateDisplaySize(width, height)
    }

    /** 手动录单：空闲时启动；录制中切换到新单。 */
    fun manualRecord(
        waybill: String?,
        lifecycleOwner: LifecycleOwner,
        surfaceProvider: () -> Surface?
    ) {
        val code = waybill?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            val stamp = SimpleDateFormat("HHmmss", Locale.CHINA).format(Date())
            "NOCODE$stamp"
        }
        when (stateMachine.state) {
            AppState.RECORDING -> stateMachine.onWaybill(code)
            AppState.WAITING_WAYBILL -> stateMachine.onWaybill(code)
            AppState.IDLE_STOPPED, AppState.ERROR_HALTED -> {
                if (startWork(lifecycleOwner, surfaceProvider)) {
                    stateMachine.onWaybill(code)
                }
            }
        }
    }

    // ------------------------------------------------------------ 画面与镜头

    /**
     * 设置画面旋转（0/90/180/270）。
     *
     * 90/270 会由渲染管线交换有效视口宽高做等比 Center-Crop，录制中切换也立即生效。
     */
    fun setViewRotation(degrees: Int) {
        val normalized = ((degrees % 360) + 360) % 360
        val safe = if (normalized % 90 == 0) normalized else 0
        recorder.applyRotationNow(safe)
        configStore.update { it.copy(rotationOverride = safe) }
        _uiState.value = _uiState.value.copy(rotationDegrees = safe)
        appendTimeline("画面旋转至 ${safe}°")
    }

    /** 水平镜像开关：左右翻转画面（水印文字不翻转） */
    fun setMirrorEnabled(enabled: Boolean) {
        recorder.applyMirrorNow(enabled)
        configStore.update { it.copy(mirrorFlip = enabled) }
        _uiState.value = _uiState.value.copy(mirrorEnabled = enabled)
        appendTimeline(if (enabled) "画面已左右镜像" else "已取消镜像")
    }

    /** 恢复默认取景：0° + 不镜像 */
    fun resetOrientation() {
        configStore.update { it.copy(rotationOverride = 0, mirrorFlip = false) }
        recorder.applyMirrorNow(false)
        recorder.resetRotationToAuto()
        _uiState.value = _uiState.value.copy(rotationDegrees = 0, mirrorEnabled = false)
        appendTimeline("已恢复默认取景方向")
    }

    /** 补光灯开关（无闪光灯设备直接忽略） */
    fun toggleTorch() {
        if (!recorder.isTorchAvailable()) {
            appendTimeline("当前设备没有可用闪光灯")
            return
        }
        val next = !_uiState.value.torchOn
        recorder.setTorchEnabled(next)
        _uiState.value = _uiState.value.copy(torchOn = next)
        appendTimeline(if (next) "补光灯已开启" else "补光灯已关闭")
    }

    /** 锁定对焦（定焦）：避免镜头在包裹与桌面之间反复拉风箱 */
    fun toggleFocusLock() {
        // 定焦镜头 / 前置无 AF：按下去也不会有反应，直接说明原因
        if (!_uiState.value.cameraSupportsFocus) {
            appendTimeline("当前镜头不支持自动对焦")
            return
        }
        val next = !_uiState.value.focusLocked
        recorder.setFocusLocked(next)
        _uiState.value = _uiState.value.copy(focusLocked = next)
        appendTimeline(if (next) "已锁定对焦" else "已恢复自动对焦")
    }

    /**
     * 预览单击对焦：先按当前的画面旋转/镜像把视口坐标换算回相机缓冲区坐标，
     * 再下发给录制器。换算错了就会"点左边、对右边"。
     *
     * @return 相机是否已就绪（没开始工作时返回 false，界面也不该画对焦框）
     */
    fun focusAtViewPoint(
        normX: Float,
        normY: Float,
        viewWidth: Int,
        viewHeight: Int
    ): Boolean {
        if (viewWidth <= 0 || viewHeight <= 0) return false
        val point = FocusMapping.mapTapToImage(
            tapX = normX,
            tapY = normY,
            rotationDegrees = recorder.currentRotationDegrees(),
            mirror = recorder.currentMirror(),
            viewAspect = viewWidth.toFloat() / viewHeight,
            imageAspect = recorder.uprightImageAspect()
        )
        // 已锁定定焦时，点击只是把锁定点挪过去，不解除锁定
        val locked = _uiState.value.focusLocked
        return recorder.focusAt(point.x, point.y, lockAfterFocus = locked)
    }

    fun stopCurrent() {
        stateMachine.onCommand(CommandType.STOP)
    }

    fun cancelCurrent() {
        stateMachine.onCommand(CommandType.CANCEL)
    }

    // ------------------------------------------------------------ 历史

    // ------------------------------------------------------------ 历史与统计

    fun refreshHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            _history.value = repository.listAll()
            refreshTodayStatsBlocking()
        }
    }

    /** 今日已录 / 异常计数（工作台顶部与每次保存后刷新） */
    fun refreshTodayStats() {
        viewModelScope.launch(Dispatchers.IO) { refreshTodayStatsBlocking() }
    }

    private suspend fun refreshTodayStatsBlocking() {
        val stats = runCatching { repository.todayStats() }.getOrDefault(0 to 0)
        withContext(Dispatchers.Main) {
            if (stats != (_uiState.value.todayCount to _uiState.value.todayAbnormal)) {
                _uiState.value = _uiState.value.copy(
                    todayCount = stats.first,
                    todayAbnormal = stats.second
                )
            }
        }
    }

    fun searchByWaybill(waybill: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val trimmed = waybill.trim()
            _history.value = if (trimmed.isEmpty()) {
                repository.listAll()
            } else {
                repository.findByWaybill(trimmed).ifEmpty { repository.search(trimmed) }
            }
        }
    }

    fun deleteItem(item: VideoRepository.Item) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.delete(item)
            _history.value = repository.listAll()
            refreshTodayStatsBlocking()
        }
    }

    fun shareIntent(item: VideoRepository.Item): Intent = repository.shareIntent(item)

    fun playIntent(item: VideoRepository.Item): Intent = repository.playIntent(item)

    fun videoUri(item: VideoRepository.Item): android.net.Uri = repository.playbackUri(item)

    /** 立即执行过期清理 */
    fun cleanupNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val removed = repository.cleanupExpired(
                configStore.current.retentionDays,
                configStore.current.protectAbnormalFromCleanup
            )
            _history.value = repository.listAll()
            refreshTodayStatsBlocking()
            mainHandler.post { appendTimeline("已清理 $removed 个过期录像") }
        }
    }

    // ------------------------------------------------------------ 设置

    fun updateConfig(transform: (SessionConfig) -> SessionConfig) {
        configStore.update(transform)
        _uiState.value = _uiState.value.copy(stationId = configStore.current.stationId)
    }

    /**
     * 设置页「画幅」：4:3 / 16:9。
     *
     * 画幅决定的是**相机流的比例**，必须在绑定时就把 `AspectRatioStrategy` 定下来，
     * 所以「已开始工作但还没录单」时改它要热重建一次取景（业务状态不变、不播报）。
     */
    fun setCaptureAspect(mode: Int) {
        if (configStore.current.captureAspect == mode) return
        updateConfig { it.copy(captureAspect = mode) }
        rebuildPipelineForCaptureConfig("画幅")
    }

    /** 设置页「画质」：换分辨率会同时改画布尺寸与码率，处理方式与画幅一致 */
    fun setVideoResolution(resolution: VideoResolution) {
        if (configStore.current.videoResolution == resolution) return
        updateConfig { it.copy(videoResolution = resolution) }
        rebuildPipelineForCaptureConfig("画质")
    }

    /**
     * 设置页「摄像头」：后置 / 前置。
     *
     * 换镜头等于换一套流与画布（前置传感器方向、缓冲区比例都可能不同），
     * 所以和画幅一样必须重绑；`WAITING_WAYBILL` 下无感热重建，录像中在 UI 层已禁用。
     */
    fun setCameraFacing(facing: CameraFacing) {
        if (configStore.current.cameraFacing == facing) return
        updateConfig { it.copy(cameraFacing = facing) }
        val front = facing == CameraFacing.FRONT
        // 前置没有补光/定焦：状态立刻归位，不等下一轮 ticker；
        // 切回后置时保留当前焦段显示，真正的合法区间由绑定后的 restoreZoom 决定
        _uiState.value = if (front) {
            _uiState.value.copy(
                cameraFront = true,
                cameraHasFlash = false,
                torchOn = false,
                focusLocked = false,
                zoomRatio = 1f,
                zoomMinRatio = 1f,
                zoomMaxRatio = 1f
            )
        } else {
            _uiState.value.copy(
                cameraFront = false,
                cameraHasFlash = true,
                torchOn = false,
                focusLocked = false
            )
        }
        rebuildPipelineForCaptureConfig("摄像头")
        appendTimeline(if (front) "已切换到前置镜头" else "已切换到后置镜头")
    }

    /**
     * 工作台焦段切换：立即生效并落盘（下次开工自动恢复）。
     *
     * 不走热重建 —— `setZoomRatio` 只是给 `CameraControl` 下参数，录像中切也不断流。
     */
    fun setZoomRatio(ratio: Float) {
        val applied = recorder.setZoomRatio(ratio)
        configStore.update { it.copy(zoomRatio = applied) }
        _uiState.value = _uiState.value.copy(zoomRatio = applied)
    }

    /**
     * 按新配置**无感重建**取景与编码画布。
     *
     * 只在 `WAITING_WAYBILL`（已开始工作、等待扫码）做：此时没有会话在写文件，
     * 重建不丢任何录像；`IDLE_STOPPED` 本来没开相机，等下次「开始工作」自然生效；
     * `RECORDING` 在 UI 层已禁用，这里再兜一层防手快。
     */
    private fun rebuildPipelineForCaptureConfig(name: String) {
        if (stateMachine.state != AppState.WAITING_WAYBILL) return
        if (!recorder.isRunning) return
        val ok = runCatching { recorder.rebuildPipeline() }.getOrElse {
            CrashLog.record(app, "画幅重建", it)
            false
        }
        appendTimeline(
            if (ok) "$name 已切换，取景正在重建" else "$name 已保存，下次开始工作时生效"
        )
    }

    /** 设置页「提示音量」：立即落盘并让播报器换档（滑块松手时还会调 [previewAudio] 试听） */    fun setAudioVolume(percent: Int) {
        updateConfig { it.copy(audioVolume = percent) }
        announcer.setVolume(configStore.current.audioVolume)
    }

    /** 试听当前音量与当前提示方式（语音念「开始录像」/ 极速音效响一声 / 静音不出声） */
    fun previewAudio() {
        announcer.setVolume(configStore.current.audioVolume)
        announcer.preview()
    }

    fun exportCommandCards(preset: CardPreset, onReady: (File?, String?) -> Unit) {
        if (_cardBusy.value) return
        _cardBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val file = runCatching { cardGenerator.prepare(preset) }.getOrNull()
            val savedPath = file?.let { runCatching { CardExporter.saveToDownloads(app, it) }.getOrNull() }
            withContext(Dispatchers.Main) {
                _cardBusy.value = false
                if (savedPath != null) appendTimeline("指令卡已保存：$savedPath")
                onReady(file, savedPath)
            }
        }
    }

    /** 取出选中版式的 PDF，成功后置位 [cardPreview] 打开预览弹窗 */
    fun previewCommandCards(preset: CardPreset) {
        if (_cardBusy.value) return
        _cardBusy.value = true
        viewModelScope.launch(Dispatchers.IO) {
            val file = runCatching { cardGenerator.prepare(preset) }.getOrNull()
            withContext(Dispatchers.Main) {
                _cardBusy.value = false
                if (file == null) {
                    appendTimeline("指令卡生成失败，请检查存储空间")
                } else {
                    _cardPreview.value = file
                }
            }
        }
    }

    fun dismissCardPreview() {
        _cardPreview.value = null
    }

    /** 保存到系统下载目录；回调给出面向用户的真实路径 */
    fun saveCommandCards(file: File, onResult: (String?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val path = runCatching { CardExporter.saveToDownloads(app, file) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (path != null) appendTimeline("指令卡已保存：$path")
                onResult(path)
            }
        }
    }

    fun shareCommandCards(file: File): Intent = CardExporter.shareIntent(app, file)

    fun todayFolderName(): String =
        FileNamingHelper.dayFolderName(System.currentTimeMillis())

    // ------------------------------------------------------------ 在线更新

    /** 更新总开关（设置页据此决定是否露出更新区块） */
    val updateEnabled: Boolean get() = UpdateConfig.ENABLED

    /** 当前安装版本号（设置页「关于与更新」展示） */
    fun currentVersion(): String = UpdateConfig.currentVersion

    /** 当前安装 versionCode */
    fun currentVersionCode(): Long = UpdateConfig.currentVersionCode

    /**
     * 检查更新。
     *
     * @param manual 用户手动点击：跳过 24 小时冷却与开关判断，并给出明确反馈
     */
    fun checkForUpdate(manual: Boolean) {
        if (!UpdateConfig.ENABLED) return
        val state = _updateState.value
        if (state.checking || state.downloading) return
        viewModelScope.launch {
            _updateState.value = _updateState.value.copy(
                checking = true,
                message = if (manual) "正在检查…" else null
            )
            val result = updateManager.checkLatest(force = manual)
            val checkedAt = updateManager.lastCheckAtMs
            result.fold(
                onSuccess = { outcome -> applyCheckOutcome(outcome, manual, checkedAt) },
                onFailure = { error ->
                    val reason = error.message?.takeIf { it.isNotBlank() } ?: "请检查网络后重试"
                    _updateState.value = _updateState.value.copy(
                        checking = false,
                        lastCheckAt = checkedAt,
                        message = if (manual) "检查更新失败：$reason" else null
                    )
                    if (manual) appendTimeline("检查更新失败：$reason")
                }
            )
        }
    }

    private fun applyCheckOutcome(outcome: UpdateCheck, manual: Boolean, checkedAt: Long) {
        val current = _updateState.value
        when (outcome) {
            is UpdateCheck.Found -> {
                // 之前下过同版本的包就直接接回来，省一次几十 MB 的下载
                val ready = updateManager.downloadedApk(outcome.info.version, outcome.info.sizeBytes)
                val sameVersion = current.available?.version == outcome.info.version
                _updateState.value = current.copy(
                    checking = false,
                    available = outcome.info,
                    readyApk = ready ?: current.readyApk,
                    lastCheckAt = checkedAt,
                    message = "发现新版本 ${outcome.info.version}",
                    error = null,
                    needsInstallPermission = (ready ?: current.readyApk) != null &&
                        !updateManager.canInstallPackages(),
                    // 手动检查一定弹；自动检查时用户已经点过「稍后」的同版本不再骚扰
                    dialogDismissed = if (manual) false else current.dialogDismissed && sameVersion
                )
                appendTimeline("发现新版本 ${outcome.info.version}")
            }

            UpdateCheck.UpToDate -> {
                _updateState.value = current.copy(
                    checking = false,
                    lastCheckAt = checkedAt,
                    message = if (manual) "已是最新版本 ${UpdateConfig.currentVersion}" else null
                )
                if (manual) appendTimeline("已是最新版本 ${UpdateConfig.currentVersion}")
            }

            UpdateCheck.NoRelease -> {
                _updateState.value = current.copy(
                    checking = false,
                    lastCheckAt = checkedAt,
                    message = if (manual) "发布页还没有可用的版本" else null
                )
            }

            UpdateCheck.NoApk -> {
                _updateState.value = current.copy(
                    checking = false,
                    lastCheckAt = checkedAt,
                    message = if (manual) "新版本还没上传安装包，请稍后再试" else null
                )
            }

            UpdateCheck.Skipped -> {
                _updateState.value = current.copy(checking = false)
            }
        }
    }

    /** 下载（可重复调用：失败后按钮就是「重试」） */
    fun downloadUpdate() {
        if (!UpdateConfig.ENABLED) return
        val info = _updateState.value.available ?: return
        if (_updateState.value.downloading) return
        downloadJob?.cancel()
        downloadJob = viewModelScope.launch {
            _updateState.value = _updateState.value.copy(
                downloading = true,
                progress = 0,
                downloadedBytes = 0L,
                totalBytes = info.sizeBytes,
                readyApk = null,
                error = null,
                needsInstallPermission = false,
                message = null
            )
            try {
                val file = updateManager.downloadApk(info) { downloaded, total, percent ->
                    // 回调来自 IO 线程；StateFlow 本身线程安全
                    _updateState.value = _updateState.value.copy(
                        progress = percent,
                        downloadedBytes = downloaded,
                        totalBytes = total
                    )
                }
                val problem = updateManager.verifyApk(file)
                if (problem != null) {
                    runCatching { file.delete() }
                    _updateState.value = _updateState.value.copy(
                        downloading = false,
                        progress = 0,
                        downloadedBytes = 0L,
                        error = problem
                    )
                    appendTimeline(problem)
                    return@launch
                }
                _updateState.value = _updateState.value.copy(
                    downloading = false,
                    progress = 100,
                    downloadedBytes = file.length(),
                    totalBytes = file.length(),
                    readyApk = file,
                    error = null
                )
                appendTimeline("更新包已下载 ${info.version}")
                // 下载完直接推进到安装；录制中则不打扰，留给用户点「立即安装」
                launchInstall()
            } catch (cancel: CancellationException) {
                _updateState.value = _updateState.value.copy(
                    downloading = false,
                    progress = 0,
                    downloadedBytes = 0L,
                    totalBytes = info.sizeBytes,
                    message = "已取消下载"
                )
            } catch (t: Throwable) {
                _updateState.value = _updateState.value.copy(
                    downloading = false,
                    progress = 0,
                    downloadedBytes = 0L,
                    error = t.message?.takeIf { it.isNotBlank() } ?: "下载失败，请重试"
                )
            }
        }
    }

    /** 取消下载：半截包由下载器自己删掉 */
    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        val state = _updateState.value
        if (state.downloading) {
            _updateState.value = state.copy(
                downloading = false,
                progress = 0,
                downloadedBytes = 0L,
                totalBytes = state.available?.sizeBytes ?: 0L,
                message = "已取消下载"
            )
        }
    }

    /**
     * 拉起系统安装器。
     *
     * - 没给「安装未知应用」权限 → 弹窗提示 + 「去开启」，包留在 [UpdateUiState.readyApk]；
     * - 正在录像 → 不打断，仅提示停录后再装；
     * - 其余情况直接 startActivity，全程不跳浏览器。
     */
    fun installUpdate() {
        launchInstall()
    }

    private fun launchInstall() {
        val apk = _updateState.value.readyApk ?: return
        val problem = updateManager.verifyApk(apk)
        if (problem != null) {
            runCatching { apk.delete() }
            _updateState.value = _updateState.value.copy(
                readyApk = null,
                needsInstallPermission = false,
                error = problem
            )
            appendTimeline(problem)
            return
        }
        if (!updateManager.canInstallPackages()) {
            _updateState.value = _updateState.value.copy(
                needsInstallPermission = true,
                error = null
            )
            return
        }
        if (!isIdleForInstall()) {
            _updateState.value = _updateState.value.copy(
                needsInstallPermission = false,
                error = null,
                message = "安装包已就绪，结束录像后再安装"
            )
            appendTimeline("安装包已就绪，结束录像后再安装")
            return
        }
        val launched = runCatching { app.startActivity(updateManager.installIntent(apk)) }
        _updateState.value = _updateState.value.copy(
            needsInstallPermission = false,
            error = if (launched.isFailure) "无法调起系统安装器，请稍后重试" else null
        )
        if (launched.isFailure) appendTimeline("无法调起系统安装器")
    }

    /** 去系统设置开「允许安装未知应用」 */
    fun openInstallPermissionSettings() {
        val opened = runCatching { app.startActivity(updateManager.unknownSourcesSettingsIntent()) }
        if (opened.isFailure) {
            _updateState.value = _updateState.value.copy(
                error = "无法打开系统设置，请手动到「设置 → 应用 → 特殊权限」开启"
            )
        }
    }

    /** 弹窗主按钮的统一入口，避免 UI 层写一堆 when */
    fun handleUpdateAction(action: UpdateAction) {
        when (action) {
            UpdateAction.Download, UpdateAction.Retry -> downloadUpdate()
            UpdateAction.CancelDownload -> cancelDownload()
            UpdateAction.Install -> installUpdate()
            UpdateAction.OpenPermission -> openInstallPermissionSettings()
        }
    }

    /**
     * 回到前台时调用。
     *
     * 主要用途：用户在系统设置里打开「允许安装未知应用」后返回，这里立刻检测到已授权
     * 并直接拉起安装器——不需要重新下载。
     */
    fun onAppResumed() {
        if (!UpdateConfig.ENABLED) return
        val state = _updateState.value
        if (state.readyApk != null && state.needsInstallPermission &&
            updateManager.canInstallPackages()
        ) {
            _updateState.value = state.copy(needsInstallPermission = false, error = null)
            launchInstall()
            return
        }
        checkForUpdate(manual = false)
    }

    /** 只有空闲 / 异常停录时才允许弹窗、装包，绝不打断录制 */
    private fun isIdleForInstall(): Boolean =
        stateMachine.state == AppState.IDLE_STOPPED || stateMachine.state == AppState.ERROR_HALTED

    /** 「自动检查更新」开关 */
    fun setAutoCheckUpdates(enabled: Boolean) {
        updateManager.autoCheckEnabled = enabled
        _updateState.value = _updateState.value.copy(autoCheck = enabled)
        if (enabled) checkForUpdate(manual = false)
    }

    /** 用户点「稍后」：只关弹窗，保留 available / readyApk，设置页仍可继续 */
    fun dismissUpdate() {
        _updateState.value = _updateState.value.copy(dialogDismissed = true)
    }

    /** 从设置页重新打开更新弹窗 */
    fun showUpdateDialog() {
        if (_updateState.value.available == null) return
        _updateState.value = _updateState.value.copy(dialogDismissed = false)
    }

    private fun appendTimeline(text: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
        val timeline = (_uiState.value.timeline + "$stamp  $text").takeLast(30)
        _uiState.value = _uiState.value.copy(timeline = timeline)
    }

    /** 扫码统一入口：先出视觉反馈，再交给状态机 */
    fun handleScan(event: ScanEvent) {
        feedbackFor(event)?.let { feedback ->
            _uiState.value = _uiState.value.copy(scanFeedback = feedback)
            // 一次性事件：过一会儿自动清空，避免切 Tab 回来被 LaunchedEffect 重放
            scheduleFeedbackClear(feedback.timestampMs)
        }
        stateMachine.onScan(event)
    }

    /** 到点清掉这次反馈；期间如果又扫了新码（时间戳变了）就不动新值 */
    private fun scheduleFeedbackClear(timestampMs: Long) {
        mainHandler.postDelayed({
            if (_uiState.value.scanFeedback?.timestampMs == timestampMs) {
                _uiState.value = _uiState.value.copy(scanFeedback = null)
            }
        }, ScanFeedback.MAX_DISPLAY_AGE_MS)
    }

    /** 停录 / 暂停 / 退后台时立即清掉，别让旧提示留到下次进工作台 */
    private fun clearScanFeedback() {
        if (_uiState.value.scanFeedback != null) {
            _uiState.value = _uiState.value.copy(scanFeedback = null)
        }
    }

    fun applyScanEvent(event: ScanEvent) = handleScan(event)

    /**
     * 反馈只描述"扫到了什么"，是否真的生效由状态机决定。
     *
     * 因此反馈文案在派发**之前**按当前状态推导：已录同一单号不提示、
     * 开录保护期内的停止码提示"已忽略"，避免界面与实际动作对不上。
     */
    private fun feedbackFor(event: ScanEvent): ScanFeedback? = ScanFeedback.from(
        event = event,
        state = stateMachine.state,
        currentWaybill = stateMachine.currentWaybill,
        elapsedMs = stateMachine.currentElapsedMs(),
        minRecordDurationMs = configStore.current.minRecordDurationMs,
        nowMs = System.currentTimeMillis()
    )

    fun isRecorderRunning(): Boolean = recorder.isRunning

    override fun onCleared() {
        super.onCleared()
        recorder.stop()
        monitor.stop()
        announcer.release()
        overlay.release()
    }
}
