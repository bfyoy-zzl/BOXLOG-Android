package com.boxlog.app.scanner

import android.os.SystemClock
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.boxlog.app.model.ScanEvent
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage

/**
 * CameraX ImageAnalysis 适配器。
 *
 * 码制白名单在 SDK 侧硬限定为 CODE_128 / CODE_39 / QR_CODE，零售商品条码
 * （EAN_13 / EAN_8 / UPC_A / UPC_E / ITF）根本无法被识别，从源头杜绝误切单。
 *
 * 出帧节流交给 [ScanThrottle]：默认 150ms 才送一帧去识别，长时工作不烫手；
 * 同码 800ms 防抖仍然保留，避免一帧里多个相同条码被重复上报。
 */
class MlKitScanAnalyzer(
    private val filter: BarcodeFilterEngine,
    private val throttle: ScanThrottle = ScanThrottle(),
    private val elapsedRealtime: () -> Long = { SystemClock.elapsedRealtime() },
    private val onEvent: (ScanEvent) -> Unit
) : ImageAnalysis.Analyzer {

    private val scanner: BarcodeScanner = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(
                Barcode.FORMAT_CODE_128,
                Barcode.FORMAT_CODE_39,
                Barcode.FORMAT_QR_CODE
            )
            .build()
    )

    private var lastRaw: String = ""
    private var lastAtMs: Long = 0L

    @ExperimentalGetImage
    override fun analyze(image: ImageProxy) {
        // 未到节流间隔：立刻释放这一帧。不 close 会把 ImageAnalysis 的缓冲区占死。
        if (!throttle.shouldAnalyze(elapsedRealtime())) {
            image.close()
            return
        }
        val mediaImage = image.image
        if (mediaImage == null) {
            image.close()
            return
        }
        val input = InputImage.fromMediaImage(mediaImage, image.imageInfo.rotationDegrees)
        scanner.process(input)
            .addOnSuccessListener { barcodes ->
                for (barcode in barcodes) {
                    val raw = barcode.rawValue ?: continue
                    val event = filter.classify(raw, barcode.format.toKind())
                    if (event == ScanEvent.Ignored) continue
                    val now = System.currentTimeMillis()
                    // 同一内容 800ms 内只上报一次，避免连续帧抖动
                    if (raw == lastRaw && now - lastAtMs < SAME_CODE_DEDUPE_MS) continue
                    lastRaw = raw
                    lastAtMs = now
                    onEvent(event)
                }
            }
            .addOnCompleteListener { image.close() }
    }

    fun close() {
        scanner.close()
    }

    private fun Int.toKind(): BarcodeFormatKind = when (this) {
        Barcode.FORMAT_QR_CODE -> BarcodeFormatKind.QR_CODE
        Barcode.FORMAT_CODE_128 -> BarcodeFormatKind.CODE_128
        Barcode.FORMAT_CODE_39 -> BarcodeFormatKind.CODE_39
        else -> BarcodeFormatKind.OTHER
    }

    companion object {
        private const val SAME_CODE_DEDUPE_MS = 800L
    }
}
