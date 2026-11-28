package com.boxlog.app.ui.workbench

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.view.Surface as AndroidSurface
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Rotate90DegreesCcw
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.boxlog.app.DiagDriver
import com.boxlog.app.model.AppState
import com.boxlog.app.ui.BoxLogViewModel
import com.boxlog.app.ui.WorkbenchUiState
import com.boxlog.app.ui.theme.RecordRed
import com.boxlog.app.ui.theme.SuccessGreen
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.theme.WarnAmber
import kotlinx.coroutines.delay

/**
 * 主录像工作台：全屏镜头 + 顶部状态条 + 右上角悬浮控制卡 + 底部主按钮 + 低功耗伪息屏。
 *
 * 版面原则：镜头尽量大，常驻控件只留"开始/暂停"这一个主按钮；
 * 旋转 / 镜像 / 息屏这类低频操作收进右上角悬浮小卡片，不再挤在底部一排。
 */
@Composable
fun WorkbenchScreen(
    viewModel: BoxLogViewModel,
    uiState: WorkbenchUiState,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val config by viewModel.config.collectAsStateWithLifecycle()
    var surface by remember { mutableStateOf<AndroidSurface?>(null) }
    var showManualDialog by remember { mutableStateOf(false) }
    var lastInteraction by remember { mutableLongStateOf(System.currentTimeMillis()) }
    // 手动息屏与自动息屏分开：手动点"息屏"后必须由用户点击唤醒，
    // 不能被自动息屏的倒计时逻辑覆盖（否则会"黑一下就变亮"）。
    var manualDim by remember { mutableStateOf(false) }
    var autoDim by remember { mutableStateOf(false) }
    val dimmed = manualDim || autoDim
    val activity = LocalContext.current.findActivity()

    // 调试自检：MIUI 拦截 adb 注入点击，这里用与"开始工作/镜像/旋转"按钮完全相同的
    // 代码路径跑一遍固定动作，便于外部抓图与核对成片。Release 包里 pending 恒为 false。
    LaunchedEffect(Unit) {
        if (!DiagDriver.pending) return@LaunchedEffect
        DiagDriver.pending = false
        delay(1_200)
        viewModel.resetOrientation()
        delay(600)
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        // 先只开预览让相机出暖帧，再录单，避免成片开头几秒是黑的
        viewModel.startWork(lifecycleOwner) { surface }
        delay(3_000)
        viewModel.manualRecord(null, lifecycleOwner) { surface }
        delay(DiagDriver.STEP_DELAY_MS)
        viewModel.toggleMirror()
        delay(DiagDriver.STEP_DELAY_MS)
        viewModel.rotateCamera()
        delay(DiagDriver.STEP_DELAY_MS)
        viewModel.pauseWork()
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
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
                Lifecycle.Event.ON_STOP -> {
                    viewModel.suspendWork("应用退到后台")
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                }

                Lifecycle.Event.ON_START -> viewModel.syncTime()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 只有工作期间锁定方向；空闲时恢复自动旋转，便于横屏工位使用。
    LaunchedEffect(uiState.state) {
        if (uiState.state == AppState.IDLE_STOPPED || uiState.state == AppState.ERROR_HALTED) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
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
                            // 运行时窗口尺寸变化（旋转/分屏/折叠）也要让 GL 视口跟上，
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
                        text = buildString {
                            append(uiState.stationId)
                            append(" · ")
                            append(formatDuration(uiState.elapsedMs))
                            if (uiState.sequence > 1) append(" · 第 ${uiState.sequence} 段")
                        },
                        color = TextSecondary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "${formatBytes(uiState.storageBytes)} 可用",
                        color = TextSecondary,
                        fontSize = 10.sp
                    )
                    Text(
                        text = if (uiState.batteryPercent in 0..100) {
                            "电量 ${uiState.batteryPercent}%"
                        } else {
                            "电量 --"
                        },
                        color = if (uiState.batteryPercent in 0..20) WarnAmber else TextSecondary,
                        fontSize = 10.sp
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

        // 右上角悬浮控制卡：旋转 / 镜像 / 息屏
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 82.dp, end = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End
        ) {
            FloatingAction(
                icon = Icons.Filled.Rotate90DegreesCcw,
                label = "旋转180°"
            ) {
                lastInteraction = System.currentTimeMillis()
                viewModel.rotateCamera()
            }
            FloatingAction(
                icon = Icons.Filled.Flip,
                label = "镜像 ${if (uiState.mirrorEnabled) "开" else "关"}",
                active = uiState.mirrorEnabled
            ) {
                lastInteraction = System.currentTimeMillis()
                viewModel.toggleMirror()
            }
            FloatingAction(
                icon = Icons.Filled.DarkMode,
                label = "息屏"
            ) {
                manualDim = true
                lastInteraction = System.currentTimeMillis()
            }
        }

        // 底部：工作开关与手动录单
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
            val working = uiState.state != AppState.IDLE_STOPPED &&
                uiState.state != AppState.ERROR_HALTED
            Button(
                onClick = {
                    lastInteraction = System.currentTimeMillis()
                    if (working) {
                        viewModel.pauseWork()
                        activity?.requestedOrientation =
                            ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    } else {
                        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
                        val started = viewModel.startWork(lifecycleOwner) { surface }
                        if (!started) {
                            activity?.requestedOrientation =
                                ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (working) RecordRed else TechBlue
                )
            ) {
                Icon(
                    imageVector = if (working) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null
                )
                Spacer(Modifier.size(8.dp))
                Text(
                    text = if (working) "暂停工作" else "开始工作",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    lastInteraction = System.currentTimeMillis()
                    showManualDialog = true
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
            ) {
                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("手动录单", fontSize = 14.sp)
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
                if (uiState.state == AppState.IDLE_STOPPED ||
                    uiState.state == AppState.ERROR_HALTED
                ) {
                    activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
                }
                viewModel.manualRecord(code, lifecycleOwner) { surface }
            }
        )
    }
}

/** 悬浮小卡片：半透明、拇指可点、不遮挡镜头中心 */
@Composable
private fun FloatingAction(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        color = if (active) TechBlue.copy(alpha = 0.92f) else Color(0xB30A0C10),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier
            .size(width = 62.dp, height = 54.dp)
            .clickable(onClick = onClick)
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

@Composable
private fun ManualRecordDialog(
    recording: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String?) -> Unit
) {
    var code by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动录单") },
        text = {
            Column {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.uppercase() },
                    label = { Text("运单号") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    "无单号先录：以 NOCODE+时间 作为临时单号，事后可在历史页反查。",
                    fontSize = 12.sp,
                    color = TextSecondary
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(code) }) {
                Text(if (recording) "切换到此单" else "开始录像")
            }
        },
        dismissButton = {
            TextButton(onClick = { onConfirm(null) }) { Text("无单号先录") }
        }
    )
}

private fun android.content.Context.findActivity(): Activity? {
    var context: android.content.Context? = this
    while (context is android.content.ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return context as? Activity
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

internal fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val m = totalSec / 60
    val s = totalSec % 60
    val tenth = (ms % 1000) / 100
    return "%02d:%02d.%d".format(m, s, tenth)
}

internal fun formatBytes(bytes: Long): String = when {
    bytes <= 0 -> "--"
    bytes >= 1024L * 1024 * 1024 -> "%.1fGB".format(bytes / 1024.0 / 1024 / 1024)
    else -> "%dMB".format(bytes / 1024 / 1024)
}
