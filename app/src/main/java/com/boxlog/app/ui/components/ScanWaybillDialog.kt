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
import com.boxlog.app.scanner.BarcodeFilterEngine
import com.boxlog.app.scanner.MlKitScanAnalyzer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun ScanWaybillDialog(
    onDismiss: () -> Unit,
    onWaybill: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val disposed = remember { AtomicBoolean(false) }
    val delivered = remember { AtomicBoolean(false) }
    val providerState = remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val previewState = remember { mutableStateOf<Preview?>(null) }
    val analysisState = remember { mutableStateOf<ImageAnalysis?>(null) }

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
                            val preview = Preview.Builder().build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }
                            val analyzer = MlKitScanAnalyzer(BarcodeFilterEngine()) { event ->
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
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                runCatching {
                    val provider = providerState.value ?: future.get()
                    val useCases = listOfNotNull(previewState.value, analysisState.value)
                    if (useCases.isNotEmpty()) provider.unbind(*useCases.toTypedArray())
                }
            }, ContextCompat.getMainExecutor(context))
            executor.shutdownNow()
        }
    }
}
