package com.boxlog.app.ui.components

import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.boxlog.app.model.ScanEvent
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.scanner.BarcodeFilterEngine
import com.boxlog.app.scanner.MlKitScanAnalyzer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 扫码反查：借用后置主摄扫一张面单，把单号回填给历史搜索。
 *
 * 相机通道是互斥的——宿主（工作台）如果正开着相机，必须先让出去，
 * 所以这里在自身 use case **unbind 完成之后**才回调 [onReleased]，
 * 由宿主决定要不要把自己那份绑回来。
 */
@Composable
fun ScanWaybillDialog(
    looseWaybillMode: Boolean,
    onDismiss: () -> Unit,
    onWaybill: (String) -> Unit,
    onReleased: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val disposed = remember { AtomicBoolean(false) }
    val delivered = remember { AtomicBoolean(false) }
    val providerState = remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val previewState = remember { mutableStateOf<Preview?>(null) }
    val analysisState = remember { mutableStateOf<ImageAnalysis?>(null) }
    // 过滤规则要跟设置页一致：开了「兼容小众单号」时反查也得能扫出海外仓 / 非常规单号
    val filter = remember(looseWaybillMode) {
        BarcodeFilterEngine {
            SessionConfig.DEFAULT.copy(looseWaybillMode = looseWaybillMode)
        }
    }

    /** 解绑本对话框自己的两个用例并停掉分析线程；失败也要保证 [onReleased] 会被调用 */
    fun unbindSelf(provider: ProcessCameraProvider) {
        runCatching {
            val useCases = listOfNotNull(previewState.value, analysisState.value)
            if (useCases.isNotEmpty()) provider.unbind(*useCases.toTypedArray())
        }
        runCatching { analysisState.value?.clearAnalyzer() }
        executor.shutdownNow()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("扫码反查") },
        text = {
            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(320.dp),
                factory = { ctx ->
                    PreviewView(ctx).also { previewView ->
                        val future = ProcessCameraProvider.getInstance(ctx)
                        future.addListener({
                            val provider = runCatching { future.get() }.getOrNull()
                                ?: return@addListener
                            providerState.value = provider
                            // 已经关掉了就别再建用例：分析线程可能已经被 unbindSelf 关停
                            if (disposed.get()) return@addListener
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val analyzer = MlKitScanAnalyzer(filter) { event ->
                                if (event is ScanEvent.Waybill && delivered.compareAndSet(false, true)) {
                                    onWaybill(event.code)
                                }
                            }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                                .also { it.setAnalyzer(executor, analyzer) }
                            previewState.value = preview
                            analysisState.value = analysis
                            if (disposed.get()) {
                                provider.unbind(preview, analysis)
                                return@addListener
                            }
                            runCatching {
                                // 反查**固定用后置**：它要扫的是贴在外箱上的面单，
                                // 不能跟着工位「前置镜头」设置跑偏
                                provider.bindToLifecycle(
                                    lifecycleOwner,
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    preview,
                                    analysis
                                )
                            }
                        }, ContextCompat.getMainExecutor(ctx))
                    }
                }
            )
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )

    DisposableEffect(Unit) {
        onDispose {
            disposed.set(true)
            val provider = providerState.value
            if (provider != null) {
                // provider 已就绪：同步解绑自己的用例，确认让出相机后再通知宿主恢复
                unbindSelf(provider)
                onReleased()
            } else {
                // 预览还没绑上就关了（比如秒退）：等 provider 回来再解绑，之后才恢复宿主
                val future = ProcessCameraProvider.getInstance(context)
                future.addListener({
                    runCatching { unbindSelf(future.get()) }
                    onReleased()
                }, ContextCompat.getMainExecutor(context))
            }
        }
    }
}
