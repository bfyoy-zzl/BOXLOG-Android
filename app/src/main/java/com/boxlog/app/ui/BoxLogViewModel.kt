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
import com.boxlog.app.model.CommandType
import com.boxlog.app.model.RecordingRecord
import com.boxlog.app.model.RecordingSnapshot
import com.boxlog.app.model.ScanEvent
import com.boxlog.app.model.ScanFeedback
import com.boxlog.app.model.SessionConfig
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
import com.boxlog.app.update.UpdateConfig
import com.boxlog.app.update.UpdateInfo
import kotlinx.coroutines.Dispatchers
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
    /** 今日已录单数 */
    val todayCount: Int = 0,
    /** 今日异常单数 */
    val todayAbnormal: Int = 0,
    /** 最近一次扫码的视觉反馈（驱动边框闪烁与大号胶囊） */
    val scanFeedback: ScanFeedback? = null,
    val timeline: List<String> = emptyList()
)

/**
 * 更新检查/下载的界面状态。
 *
 * [UpdateConfig.ENABLED] 为 false 时始终是初始值，界面不会露出任何更新入口。
 */
data class UpdateUiState(
    val checking: Boolean = false,
    val downloading: Boolean = false,
    val progress: Int = 0,
    val available: UpdateInfo? = null,
    val autoCheck: Boolean = true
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
        // 提示方式跟随配置实时切换（语音 / 极速音效 / 静音），无需重启
        viewModelScope.launch {
            config.collect { announcer.setMode(it.audioFeedbackMode) }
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
                autoCheck = updateManager.autoCheckEnabled
            )
            checkForUpdate(manual = false)
        }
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
                    // 相机是异步绑定的，isTorchAvailable 必须持续刷新，否则补光按钮永远灰着
                    val torchAvailable = recorder.isTorchAvailable()
                    if (available != _uiState.value.storageBytes ||
                        battery != _uiState.value.batteryPercent ||
                        rotation != _uiState.value.rotationDegrees ||
                        mirror != _uiState.value.mirrorEnabled ||
                        torchAvailable != _uiState.value.torchAvailable
                    ) {
                        _uiState.value = _uiState.value.copy(
                            storageBytes = available,
                            batteryPercent = battery,
                            rotationDegrees = rotation,
                            mirrorEnabled = mirror,
                            torchAvailable = torchAvailable
                        )
                    }
                }
            }
        }
    }

    /** 退后台 / 来电：立即安全封存已落盘内容，不丢片 */
    fun suspendWork(reason: String) {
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
        _uiState.value = _uiState.value.copy(
            stationId = configStore.current.stationId,
            rotationDegrees = recorder.currentRotationDegrees(),
            mirrorEnabled = recorder.currentMirror(),
            torchAvailable = recorder.isTorchAvailable()
        )
        return true
    }

    fun pauseWork() {
        stateMachine.pauseWork()
        recorder.stop()
        monitor.stop()
        // 暂停后灯必须灭、定焦解除，否则镜头会一直烤着并被锁在近处
        _uiState.value = _uiState.value.copy(torchOn = false, focusLocked = false)
        refreshHistory()
    }

    /**
     * 底部「结束录制」：手动保存本单后回到等待扫码（**不截尾**、不受 3 秒防误扫限制）。
     *
     * 与扫码 STOP 走两条不同入口，避免把「人按的按钮」当成「扫到的指令」。
     */
    fun finishRecording(): Boolean {
        val saved = stateMachine.manualStopRecording()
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

    // ------------------------------------------------------------ 检查更新

    /** 当前安装版本号（设置页「关于与更新」展示） */
    fun currentVersion(): String = UpdateConfig.currentVersion

    /**
     * 检查更新。
     *
     * @param manual 用户手动点击：跳过 24 小时冷却，并在失败/已最新时给出提示
     */
    fun checkForUpdate(manual: Boolean) {
        if (!UpdateConfig.ENABLED) return
        val state = _updateState.value
        if (state.checking || state.downloading) return
        viewModelScope.launch {
            _updateState.value = _updateState.value.copy(checking = true)
            val result = updateManager.checkLatest(force = manual)
            _updateState.value = _updateState.value.copy(checking = false)
            result.onSuccess { info ->
                if (info != null) {
                    _updateState.value = _updateState.value.copy(available = info, progress = 0)
                } else if (manual) {
                    appendTimeline("已是最新版本 ${UpdateConfig.currentVersion}")
                }
            }.onFailure {
                if (manual) appendTimeline("检查更新失败，请检查网络后重试")
            }
        }
    }

    /** 下载并调起系统安装器 */
    fun downloadUpdate() {
        val info = _updateState.value.available ?: return
        if (_updateState.value.downloading) return
        viewModelScope.launch {
            _updateState.value = _updateState.value.copy(downloading = true, progress = 0)
            val result = updateManager.downloadApk(info) { percent ->
                _updateState.value = _updateState.value.copy(progress = percent)
            }
            _updateState.value = _updateState.value.copy(downloading = false)
            result.onSuccess { file ->
                if (!updateManager.canInstallPackages()) {
                    runCatching { app.startActivity(updateManager.unknownSourcesSettingsIntent()) }
                    appendTimeline("请先允许本应用安装未知来源应用，再点一次更新")
                    return@onSuccess
                }
                runCatching { app.startActivity(updateManager.installIntent(file)) }
                    .onFailure {
                        appendTimeline("无法调起安装器，请到发布页手动下载")
                    }
            }.onFailure {
                appendTimeline("更新包下载失败，请稍后重试")
            }
        }
    }

    /** 「自动检查更新」开关（仅总开关打开时可见） */
    fun setAutoCheckUpdates(enabled: Boolean) {
        updateManager.autoCheckEnabled = enabled
        _updateState.value = _updateState.value.copy(autoCheck = enabled)
    }

    fun dismissUpdate() {
        _updateState.value = _updateState.value.copy(available = null, progress = 0)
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
        }
        stateMachine.onScan(event)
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
