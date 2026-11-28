package com.boxlog.app

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.boxlog.app.model.AppState
import com.boxlog.app.ui.BoxLogViewModel
import com.boxlog.app.ui.history.HistoryScreen
import com.boxlog.app.ui.settings.SettingsScreen
import com.boxlog.app.ui.theme.BoxLogTheme
import com.boxlog.app.ui.theme.InkBlack
import com.boxlog.app.ui.theme.PanelDark
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.workbench.WorkbenchScreen
import com.boxlog.app.update.UpdateConfig
import com.boxlog.app.update.UpdateDialog

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 调试自检入口：只有 debug 包 + 显式 Intent 才会触发，正常运行永远走不到
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable && intent?.getBooleanExtra("diag_run", false) == true) {
            DiagDriver.pending = true
        }
        val startTab = if (debuggable) tabFromIntent(intent) else Tab.WORKBENCH
        setContent {
            BoxLogTheme {
                PermissionGate {
                    val viewModel: BoxLogViewModel = viewModel()
                    BoxLogRoot(viewModel, startTab)
                }
            }
        }
    }

    /** 仅调试包：`--es start_tab settings` 直接打开某个 Tab，便于无人值守截图核对布局 */
    private fun tabFromIntent(intent: android.content.Intent?): Tab =
        when (intent?.getStringExtra("start_tab")) {
            "settings" -> Tab.SETTINGS
            "history" -> Tab.HISTORY
            else -> Tab.WORKBENCH
        }
}

private enum class Tab(val label: String) {
    WORKBENCH("工作台"),
    HISTORY("历史"),
    SETTINGS("设置")
}

@Composable
private fun BoxLogRoot(viewModel: BoxLogViewModel, initialTab: Tab = Tab.WORKBENCH) {
    var tab by remember { mutableStateOf(initialTab) }
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()

    Scaffold(
        containerColor = InkBlack,
        bottomBar = {
            NavigationBar(containerColor = PanelDark) {
                Tab.entries.forEach { entry ->
                    NavigationBarItem(
                        selected = tab == entry,
                        onClick = { tab = entry },
                        icon = {
                            Icon(
                                imageVector = when (entry) {
                                    Tab.WORKBENCH -> Icons.Filled.Videocam
                                    Tab.HISTORY -> Icons.Filled.History
                                    Tab.SETTINGS -> Icons.Filled.Settings
                                },
                                contentDescription = entry.label
                            )
                        },
                        label = { Text(entry.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = TechBlue,
                            selectedTextColor = TechBlue,
                            unselectedIconColor = TextSecondary,
                            unselectedTextColor = TextSecondary
                        )
                    )
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding)) {
            when (tab) {
                Tab.WORKBENCH -> WorkbenchScreen(
                    viewModel = viewModel,
                    uiState = uiState,
                    modifier = Modifier.fillMaxSize()
                )

                Tab.HISTORY -> HistoryScreen(
                    viewModel = viewModel,
                    items = history,
                    modifier = Modifier.fillMaxSize()
                )

                Tab.SETTINGS -> SettingsScreen(
                    viewModel = viewModel,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    // 回到前台：主要用途是"从「允许安装未知应用」设置页返回后自动继续安装"
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onAppResumed()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 更新弹窗：只在空闲 / 异常停录时弹，绝不打断正在进行的录像
    val idle = uiState.state == AppState.IDLE_STOPPED || uiState.state == AppState.ERROR_HALTED
    if (UpdateConfig.ENABLED && idle && updateState.dialogVisible) {
        UpdateDialog(
            state = updateState,
            onAction = { viewModel.handleUpdateAction(it) },
            onDismiss = { viewModel.dismissUpdate() }
        )
    }
}

@Composable
private fun PermissionGate(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val required = remember { arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO) }
    var granted by remember {
        mutableStateOf(
            required.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
        )
    }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        granted = required.all { result[it] == true } ||
            required.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
    }

    if (granted) {
        content()
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(InkBlack),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "开箱录需要相机与麦克风权限",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "相机用于扫码与录像取证，麦克风用于录制客服口述；权限仅在本机使用。",
                color = TextSecondary,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(24.dp))
            Button(onClick = { launcher.launch(required) }) { Text("授予权限") }
        }
    }
}
