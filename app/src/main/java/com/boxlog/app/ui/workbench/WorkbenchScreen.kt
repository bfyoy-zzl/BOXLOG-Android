package com.boxlog.app.ui.workbench

import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.view.Surface as AndroidSurface
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.boxlog.app.DiagDriver
import com.boxlog.app.model.AppState
import com.boxlog.app.model.CommandType
import com.boxlog.app.model.ScanFeedback
import com.boxlog.app.model.ScanFeedbackKind
import com.boxlog.app.model.WorkbenchStatusText
import com.boxlog.app.model.ZoomLevels
import com.boxlog.app.ui.BoxLogViewModel
import com.boxlog.app.ui.WorkbenchUiState
import com.boxlog.app.ui.theme.PanelDark
import com.boxlog.app.ui.theme.RecordRed
import com.boxlog.app.ui.theme.SuccessGreen
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.TextPrimary
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.theme.WarnAmber
import kotlinx.coroutines.delay

/** 扫码反馈配色：运单绿 / 异常琥珀 / 作废红 */
private val FeedbackGreen = Color(0xFF22C55E)
private val FeedbackAmber = Color(0xFFFFB300)
private val FeedbackRed = Color(0xFFEF4444)
private val FeedbackNeutral = Color(0xFF64748B)

/**
 * 主录像工作台：全屏镜头 + 顶部状态条 + 右上角悬浮控制卡 + 底部主按钮 + 低功耗伪息屏。
 *
 * 版面原则：镜头尽量大，常驻控件只留"开始/暂停"这一个主按钮；
 * 补光 / 定焦 / 息屏这类高频但非核心的操作收进右上角悬浮小卡片。
 * 画面旋转与镜像属于"装机时调一次"的设置，统一放在设置页，避免作业中误触。
 */
@Composable
fun WorkbenchScreen(
    viewModel: BoxLogViewModel,
    uiState: WorkbenchUiState,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val config by viewModel.config.collectAsStateWithLifecycle()
    var surface by remember { mutableStateOf<AndroidSurface?>(null) }
    var showManualDialog by remember { mutableStateOf(false) }
    // 录像中点「停止工作」：先确认，防止误触直接退出
    var showStopConfirm by remember { mutableStateOf(false) }
    // 胶囊里的「作废」会丢文件，必须二次确认
    var showCancelConfirm by remember { mutableStateOf(false) }
    var lastInteraction by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // 手动息屏与自动息屏分开：手动点"息屏"后必须由用户点击唤醒，
    // 不能被自动息屏的倒计时逻辑覆盖（否则会"黑一下就变亮"）。
    var manualDim by remember { mutableStateOf(false) }
    var autoDim by remember { mutableStateOf(false) }
    val dimmed = manualDim || autoDim
    // 预览区实际像素尺寸：点击对焦要把它换算成相机缓冲区的归一化坐标
    var previewSize by remember { mutableStateOf(IntSize.Zero) }

    // 后置多焦段：档位完全由相机自报的区间决定（超广角 / 2x 有没有都不写死）
    val zoomLevels = remember(uiState.zoomMinRatio, uiState.zoomMaxRatio) {
        ZoomLevels.levels(uiState.zoomMinRatio, uiState.zoomMaxRatio)
    }
    val showZoomBar = !uiState.cameraFront && !dimmed && zoomLevels.size > 1 &&
        (uiState.state == AppState.WAITING_WAYBILL || uiState.state == AppState.RECORDING)

    // 扫码反馈：边框一次性闪 350ms，胶囊停留约 1.2s 后淡出
    val flashAlpha = remember { Animatable(0f) }
    val capsuleAlpha = remember { Animatable(0f) }
    var capsuleText by remember { mutableStateOf("") }
    var capsuleKind by remember { mutableStateOf(ScanFeedbackKind.WAYBILL) }

    // 调试自检：MIUI 拦截 adb 注入点击，这里用与按钮完全相同的代码路径跑一遍固定动作。
    // Release 包里 pending 恒为 false。
    LaunchedEffect(Unit) {
        if (!DiagDriver.pending) return@LaunchedEffect
        DiagDriver.pending = false
        delay(1_200)
        viewModel.resetOrientation()
        delay(600)
        // 先只开预览让相机出暖帧，再录单，避免成片开头几秒是黑的
        viewModel.startWork(lifecycleOwner) { surface }
        delay(3_000)
        viewModel.manualRecord(null, lifecycleOwner) { surface }
        delay(DiagDriver.STEP_DELAY_MS)
        viewModel.setViewRotation(90)
        delay(DiagDriver.STEP_DELAY_MS)
        viewModel.setViewRotation(0)
        viewModel.setMirrorEnabled(true)
        delay(DiagDriver.STEP_DELAY_MS)
        viewModel.pauseWork()
    }

    // 进入工作台刷新今日计数（切换 Tab 回来也会重新拉一次）
    LaunchedEffect(Unit) { viewModel.refreshTodayStats() }

    LaunchedEffect(uiState.scanFeedback?.timestampMs) {
        val feedback = uiState.scanFeedback ?: return@LaunchedEffect
        // 切 Tab 回来会重新进入组合，旧的粘性值不该再弹一次
        if (!ScanFeedback.isFresh(feedback.timestampMs, System.currentTimeMillis())) {
            return@LaunchedEffect
        }
        capsuleText = feedback.label
        capsuleKind = feedback.kind
        flashAlpha.snapTo(1f)
        flashAlpha.animateTo(0f, tween(durationMillis = 350))
    }

    LaunchedEffect(uiState.scanFeedback?.timestampMs) {
        val feedback = uiState.scanFeedback ?: return@LaunchedEffect
        if (!ScanFeedback.isFresh(feedback.timestampMs, System.currentTimeMillis())) {
            return@LaunchedEffect
        }
        if (feedback.label != capsuleText) capsuleText = feedback.label
        capsuleAlpha.snapTo(0f)
        capsuleAlpha.animateTo(1f, tween(durationMillis = 110))
        delay(900)
        capsuleAlpha.animateTo(0f, tween(durationMillis = 260))
    }

    // 伪息屏时把窗口亮度压到最低，退出时恢复系统亮度
    LaunchedEffect(dimmed) {
        val window = activity?.window ?: return@LaunchedEffect
        val params = window.attributes
        params.screenBrightness = if (dimmed) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = params
    }

    // 退后台 / 被系统回收：立即安全封存
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> viewModel.suspendWork("应用退到后台")
                Lifecycle.Event.ON_START -> viewModel.syncTime()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(config.dimScreenTimeoutSec, uiState.state) {
        while (true) {
            delay(1_000)
            val active = uiState.state == AppState.RECORDING ||
                uiState.state == AppState.WAITING_WAYBILL
            autoDim = active && config.dimScreenTimeoutSec > 0 &&
                System.currentTimeMillis() - lastInteraction > config.dimScreenTimeoutSec * 1000L
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { previewSize = it }
            .pointerInput(Unit) {
                detectTapGestures {
                    lastInteraction = System.currentTimeMillis()
                    if (manualDim) manualDim = false
                }
            }
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                SurfaceView(context).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            surface = holder.surface
                            viewModel.attachDisplaySurface(holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int
                        ) {
                            // 运行时窗口尺寸变化（分屏/折叠）也要让 GL 视口跟上，
                            // 否则录制中仍按旧尺寸铺满 → 拉伸。
                            viewModel.updateDisplaySize(width, height)
                            if (!viewModel.isRecorderRunning()) {
                                viewModel.attachDisplaySurface(holder.surface)
                            }
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            surface = null
                        }
                    })
                }
            }
        )

        // 点击画面任意位置对焦。
        // 伪息屏时上层黑色遮罩会先吃掉点击（只唤醒、不对焦），这里再用 enabled 兜一层。
        CameraFocusLayer(
            locked = uiState.focusLocked,
            enabled = !dimmed,
            onTap = { normX, normY ->
                lastInteraction = System.currentTimeMillis()
                viewModel.focusAtViewPoint(
                    normX = normX,
                    normY = normY,
                    viewWidth = previewSize.width,
                    viewHeight = previewSize.height
                )
            },
            modifier = Modifier.fillMaxSize()
        )

        // 扫码成功：预览四周一次性高亮边框（非侵入式，不遮挡画面内容）
        Box(
            modifier = Modifier
                .fillMaxSize()
                .border(
                    width = 3.dp,
                    color = capsuleKind.accent().copy(alpha = flashAlpha.value),
                    shape = RoundedCornerShape(2.dp)
                )
        )

        // 顶部状态条
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCC0A0C10))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(11.dp)
                        .clip(CircleShape)
                        .background(stateColor(uiState.state))
                )
                Spacer(Modifier.size(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = uiState.waybill ?: stateLabel(uiState.state),
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        // 工位名为空时省略前缀与分隔符，绝不留下 " · 00:12.3"
                        text = WorkbenchStatusText.subtitle(
                            stationId = uiState.stationId,
                            elapsedMs = uiState.elapsedMs,
                            sequence = uiState.sequence
                        ),
                        color = TextSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    // 今日计数单独一行，右列窄，绝不挤占左侧运单号
                    Text(
                        text = "今日 ${uiState.todayCount} 单 · 异常 ${uiState.todayAbnormal}",
                        color = if (uiState.todayAbnormal > 0) WarnAmber else TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = if (uiState.todayAbnormal > 0) FontWeight.Bold else FontWeight.Normal
                    )
                    Text(
                        text = "${formatBytes(uiState.storageBytes)} 可用 · " +
                            if (uiState.batteryPercent in 0..100) {
                                "电量 ${uiState.batteryPercent}%"
                            } else {
                                "电量 --"
                            },
                        color = if (uiState.batteryPercent in 0..20) WarnAmber else TextSecondary,
                        fontSize = 10.sp,
                        maxLines = 1
                    )
                }
            }

            if (uiState.tags.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    uiState.tags.forEach { tag ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(WarnAmber)
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(
                                tag,
                                color = Color(0xFF1A1A1A),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // 扫码确认胶囊：画面中上方，1.2 秒淡出，不遮挡中心拆包区
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 132.dp)
                .graphicsLayer {
                    alpha = capsuleAlpha.value
                    translationY = (1f - capsuleAlpha.value) * -16f
                }
        ) {
            Surface(
                color = capsuleKind.accent().copy(alpha = 0.88f),
                shape = RoundedCornerShape(50)
            ) {
                Text(
                    text = capsuleText,
                    color = Color(0xFF10130F),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp)
                )
            }
        }

        // 右上角悬浮控制卡：补光 / 定焦 / 息屏。
        // 前置没有闪光灯、定焦镜头没有 AF —— 按真实能力隐藏，而不是灰着让人反复点。
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 82.dp, end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End
        ) {
            if (uiState.cameraHasFlash) {
                FloatingAction(
                    icon = Icons.Filled.FlashOn,
                    label = if (uiState.torchOn) "补光 开" else "补光 关",
                    active = uiState.torchOn,
                    enabled = uiState.torchAvailable
                ) {
                    lastInteraction = System.currentTimeMillis()
                    viewModel.toggleTorch()
                }
            }
            if (uiState.cameraSupportsFocus) {
                FloatingAction(
                    icon = Icons.Filled.CenterFocusStrong,
                    label = if (uiState.focusLocked) "定焦 开" else "定焦 关",
                    active = uiState.focusLocked
                ) {
                    lastInteraction = System.currentTimeMillis()
                    viewModel.toggleFocusLock()
                }
            }
            FloatingAction(
                icon = Icons.Filled.DarkMode,
                label = "息屏"
            ) {
                manualDim = true
                lastInteraction = System.currentTimeMillis()
            }
        }

        // 底部：按工作状态切换的三态操作栏
        //
        // 高度全部固定为 ActionBarHeight，三态之间只换内容不换尺寸，
        // 避免「开始工作 ↔ 结束录制」来回点的时候整块 UI 上下跳动。
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color(0xE60A0C10))
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            uiState.timeline.takeLast(2).forEach { line ->
                Text(
                    line,
                    color = TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (uiState.timeline.isNotEmpty()) Spacer(Modifier.height(8.dp))

            // 焦段胶囊条：紧贴操作栏上方（录像中位于快捷打标条之上），居中且极简，
            // 只占一行高度，绝不侵入中心拆包区。
            if (showZoomBar) {
                ZoomBar(
                    levels = zoomLevels,
                    currentRatio = uiState.zoomRatio,
                    onSelect = { ratio ->
                        lastInteraction = System.currentTimeMillis()
                        viewModel.setZoomRatio(ratio)
                    }
                )
            }

            // 录像中才出现的快捷打标胶囊：与扫码指令完全等价，作废需二次确认
            AnimatedVisibility(
                visible = uiState.state == AppState.RECORDING,
                enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
                exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut()
            ) {
                QuickTagBar(
                    activeTags = uiState.tags,
                    onTag = { type ->
                        lastInteraction = System.currentTimeMillis()
                        viewModel.triggerCommand(type)
                    },
                    onCancelRequest = {
                        lastInteraction = System.currentTimeMillis()
                        showCancelConfirm = true
                    }
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(ActionBarHeight)
            ) {
                AnimatedContent(
                    targetState = uiState.state,
                    transitionSpec = {
                        fadeIn(tween(140)) togetherWith fadeOut(tween(90))
                    },
                    modifier = Modifier.fillMaxSize(),
                    label = "workbench-action-bar"
                ) { state ->
                    when (state) {
                        // A. 空闲 / 异常停录：只留一个全宽主按钮
                        AppState.IDLE_STOPPED, AppState.ERROR_HALTED -> StartWorkButton(
                            modifier = Modifier.fillMaxSize(),
                            label = if (state == AppState.ERROR_HALTED) "重新开始工作" else "开始工作",
                            onClick = {
                                lastInteraction = System.currentTimeMillis()
                                viewModel.startWork(lifecycleOwner) { surface }
                            }
                        )

                        // B. 等待扫码：1:1:1 —— 左降权的停止工作 + 两个人工兜底
                        AppState.WAITING_WAYBILL -> WaitingWaybillActions(
                            modifier = Modifier.fillMaxSize(),
                            onStopWork = {
                                lastInteraction = System.currentTimeMillis()
                                viewModel.stopWork()
                            },
                            onNoCode = {
                                lastInteraction = System.currentTimeMillis()
                                // 直接以 NOCODE+时间 开录，不弹窗
                                viewModel.manualRecord(null, lifecycleOwner) { surface }
                            },
                            onManualInput = {
                                lastInteraction = System.currentTimeMillis()
                                showManualDialog = true
                            }
                        )

                        // C. 录像中：1:2 —— 左降权停止工作（带确认）+ 右高权重结束录制
                        AppState.RECORDING -> RecordingActions(
                            modifier = Modifier.fillMaxSize(),
                            onStopWork = {
                                lastInteraction = System.currentTimeMillis()
                                showStopConfirm = true
                            },
                            onFinish = {
                                lastInteraction = System.currentTimeMillis()
                                viewModel.finishRecording()
                            }
                        )
                    }
                }
            }
        }

        if (dimmed) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = {
                            manualDim = false
                            autoDim = false
                            lastInteraction = System.currentTimeMillis()
                        })
                    }
            ) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = uiState.waybill ?: "省电模式",
                        color = Color(0xFF2A2F38),
                        fontSize = 30.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF3A1414))
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            text = formatDuration(uiState.elapsedMs),
                            color = Color(0xFF2A2F38),
                            fontSize = 22.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Spacer(Modifier.height(24.dp))
                    Text(
                        text = "轻触屏幕唤醒",
                        color = Color(0xFF1E232B),
                        fontSize = 13.sp
                    )
                }
            }
        }
    }

    if (showManualDialog) {
        ManualRecordDialog(
            recording = uiState.state == AppState.RECORDING,
            onDismiss = { showManualDialog = false },
            onConfirm = { code ->
                showManualDialog = false
                viewModel.manualRecord(code, lifecycleOwner) { surface }
            }
        )
    }

    if (showStopConfirm) {
        AlertDialog(
            onDismissRequest = { showStopConfirm = false },
            title = { Text("正在录像") },
            text = { Text("当前正在录像，是否保存并停止工作？") },
            confirmButton = {
                TextButton(onClick = {
                    showStopConfirm = false
                    viewModel.stopWork()
                }) { Text("保存并停止") }
            },
            dismissButton = {
                TextButton(onClick = { showStopConfirm = false }) { Text("继续录像") }
            }
        )
    }

    if (showCancelConfirm) {
        AlertDialog(
            onDismissRequest = { showCancelConfirm = false },
            title = { Text("作废本单") },
            text = { Text("将丢弃当前这一单的录像文件，且无法恢复。确定作废？") },
            confirmButton = {
                TextButton(onClick = {
                    showCancelConfirm = false
                    viewModel.cancelCurrent()
                }) { Text("作废", color = RecordRed) }
            },
            dismissButton = {
                TextButton(onClick = { showCancelConfirm = false }) { Text("取消") }
            }
        )
    }
}

private fun ScanFeedbackKind.accent(): Color = when (this) {
    ScanFeedbackKind.WAYBILL -> FeedbackGreen
    ScanFeedbackKind.ABNORMAL -> FeedbackAmber
    ScanFeedbackKind.CANCEL -> FeedbackRed
    ScanFeedbackKind.NEUTRAL -> FeedbackNeutral
}

private fun android.content.Context.findActivity(): android.app.Activity? {
    var current: android.content.Context? = this
    while (current is android.content.ContextWrapper) {
        if (current is android.app.Activity) return current
        current = current.baseContext
    }
    return current as? android.app.Activity
}

/** 悬浮小卡片：半透明、拇指可点、不遮挡镜头中心 */
@Composable
private fun FloatingAction(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        color = if (active) TechBlue.copy(alpha = 0.92f) else Color(0xB30A0C10),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
            .size(width = 62.dp, height = 54.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(20.dp))
            Spacer(Modifier.height(2.dp))
            Text(
                label,
                color = Color.White,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 底部操作栏固定高度：三态共用，切换只换内容不换尺寸 */
private val ActionBarHeight = 60.dp

/**
 * 焦段胶囊条：`0.6x / 1x / 2x` 居中一排，当前档用科技蓝实心高亮。
 *
 * 只有一档时上层已经把它藏掉（没有可选项，留着纯挡画面）。
 * 点击直接下发 `setZoomRatio`，录像中也不中断。
 */
@Composable
private fun ZoomBar(
    levels: List<ZoomLevels.Level>,
    currentRatio: Float,
    onSelect: (Float) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xB30A0C10))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            levels.forEach { level ->
                val selected = ZoomLevels.isActive(level, currentRatio)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) TechBlue else Color.Transparent)
                        .clickable { onSelect(level.ratio) }
                        .padding(horizontal = 16.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = level.label,
                        color = if (selected) Color.White else Color(0xFFB6C0CC),
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/** 状态 A：全宽「开始工作」 */
@Composable
private fun StartWorkButton(
    modifier: Modifier = Modifier,
    label: String,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(containerColor = TechBlue)
    ) {
        Icon(Icons.Filled.PlayArrow, contentDescription = null)
        Spacer(Modifier.size(8.dp))
        Text(label, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

/** 状态 B：1 : 1 : 1 —— 左侧「停止工作」降权，右侧两个人工兜底 */
@Composable
private fun WaitingWaybillActions(
    modifier: Modifier = Modifier,
    onStopWork: () -> Unit,
    onNoCode: () -> Unit,
    onManualInput: () -> Unit
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryAction("停止工作", Modifier.weight(1f).fillMaxHeight(), onStopWork)
        FlatAction("无单先录", Modifier.weight(1f).fillMaxHeight(), onNoCode)
        Button(
            onClick = onManualInput,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = TechBlue),
            contentPadding = PaddingValues(horizontal = 4.dp)
        ) {
            Text("手动录单", fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

/** 状态 C：1 : 2 —— 左降权停止工作（带确认），右高权重结束录制 */
@Composable
private fun RecordingActions(
    modifier: Modifier = Modifier,
    onStopWork: () -> Unit,
    onFinish: () -> Unit
) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryAction("停止工作", Modifier.weight(1f).fillMaxHeight(), onStopWork)
        Button(
            onClick = onFinish,
            modifier = Modifier.weight(2f).fillMaxHeight(),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = SuccessGreen,
                contentColor = Color(0xFF06231A)
            ),
            contentPadding = PaddingValues(horizontal = 8.dp)
        ) {
            Text(
                "结束录制 · 保存本单",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
    }
}

/** 次要动作：深灰底 + 描边，刻意压低视觉权重（误触也损失最小） */
@Composable
private fun SecondaryAction(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF2B3442)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color(0xFF12161D),
            contentColor = Color(0xFF93A0B0)
        ),
        contentPadding = PaddingValues(horizontal = 6.dp)
    ) {
        Text(text, fontSize = 14.sp, maxLines = 1)
    }
}

/** 高频兜底：比次要动作亮一档，但仍不抢主按钮的对比度 */
@Composable
private fun FlatAction(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF33415C)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color(0xFF1B2432),
            contentColor = Color.White
        ),
        contentPadding = PaddingValues(horizontal = 6.dp)
    ) {
        Text(text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** 录像中的快捷打标条：与扫指令码等价，作废单独走二次确认 */
@Composable
private fun QuickTagBar(
    activeTags: List<String>,
    onTag: (CommandType) -> Unit,
    onCancelRequest: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        QuickTagChip("异常", activeTags.contains("异常"), Modifier.weight(1f)) {
            onTag(CommandType.FLAG_ABNORMAL)
        }
        QuickTagChip("少件", activeTags.contains("少件"), Modifier.weight(1f)) {
            onTag(CommandType.FLAG_MISSING)
        }
        QuickTagChip("破损", activeTags.contains("破损"), Modifier.weight(1f)) {
            onTag(CommandType.FLAG_DAMAGED)
        }
        QuickTagChip("错发", activeTags.contains("错发"), Modifier.weight(1f)) {
            onTag(CommandType.FLAG_WRONG)
        }
        QuickTagChip("作废", active = false, modifier = Modifier.weight(1f), danger = true) {
            onCancelRequest()
        }
    }
}

@Composable
private fun QuickTagChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    val background = when {
        danger -> Color(0x33EF4444)
        active -> WarnAmber.copy(alpha = 0.92f)
        else -> Color(0x2EFFFFFF)
    }
    val foreground = when {
        danger -> Color(0xFFFCA5A5)
        active -> Color(0xFF1A1A1A)
        else -> Color(0xFFE5E7EB)
    }
    Surface(
        color = background,
        shape = RoundedCornerShape(50),
        modifier = modifier
            .height(28.dp)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            Text(
                label,
                color = foreground,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ManualRecordDialog(
    recording: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit
) {
    var code by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val canSubmit = code.isNotBlank()

    fun submit() {
        if (!canSubmit) return
        onConfirm(code.trim())
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = PanelDark,
        contentColor = TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)
        ) {
            Text("手动录单", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.uppercase() },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
                placeholder = { Text("输入或粘贴运单号", color = TextSecondary, fontSize = 14.sp) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                trailingIcon = {
                    if (code.isNotEmpty()) {
                        IconButton(onClick = { code = "" }) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = "清空",
                                tint = TextSecondary
                            )
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() })
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = { submit() },
                enabled = canSubmit,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    if (recording) "切换到此单" else "开始录像",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        // 面板一升起就聚焦并拉起键盘，单手打完直接回车。
        // 等一小会儿再请求焦点：sheet 还在做入场动画时焦点拿不到窗口。
        LaunchedEffect(Unit) {
            delay(180)
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }
}

internal fun stateColor(state: AppState): Color = when (state) {
    AppState.IDLE_STOPPED -> Color(0xFF5A6472)
    AppState.WAITING_WAYBILL -> SuccessGreen
    AppState.RECORDING -> RecordRed
    AppState.ERROR_HALTED -> WarnAmber
}

internal fun stateLabel(state: AppState): String = when (state) {
    AppState.IDLE_STOPPED -> "未开始工作"
    AppState.WAITING_WAYBILL -> "等待扫码"
    AppState.RECORDING -> "录制中"
    AppState.ERROR_HALTED -> "异常停录"
}

internal fun formatDuration(ms: Long): String = WorkbenchStatusText.duration(ms)

internal fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "--"
    bytes >= 1024L * 1024 * 1024 -> "%.1fGB".format(bytes / 1024.0 / 1024 / 1024)
    else -> "%dMB".format(bytes / 1024 / 1024)
}
