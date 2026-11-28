package com.boxlog.app.ui.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.boxlog.app.storage.CardExporter
import com.boxlog.app.storage.CommandCardSpec

/**
 * 指令码「排版设计器」：把随包的手机端排版器（assets/editor/boxlog_editor_mobile.html）
 * 跑在 WebView 里，用户在手机上改纸张、配色、卡片文案，改完直接出图或打印。
 *
 * 网页与系统之间只留两个口子（[DesignerBridge]）：
 * - `BoxLogBridge.printPage(jobName)` → 系统 [PrintManager]，可「另存为 PDF」也可无线打印，
 *   纸张尺寸由网页里的 `@page { size: 宽mm 高mm }` 决定，多页照样分页；
 * - `BoxLogBridge.savePng(dataUrl, fileName)` → 解码 PNG 落 `Download/BoxLog/`，随后拉起分享面板。
 *
 * 两个调用都是网页主动发起的，所以桥方法里一律**不碰 UI 线程的耗时操作**：
 * 打印切主线程调起（打印框架要求），PNG 落盘丢到工作线程。
 */
@Composable
fun CommandCardDesignerDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = onDismiss)

    // WebView 后面挂着一整个渲染进程与合成层，native 内存远大于普通 View。
    // 这里由 Composable 自己持有实例，退出弹窗即销毁，反复进出设置页也不会越用越胀。
    val webView = remember(context) { createDesignerWebView(context) }

    DisposableEffect(webView) {
        onDispose {
            runCatching { webView.stopLoading() }
            runCatching { webView.removeJavascriptInterface(BRIDGE_NAME) }
            runCatching { webView.webChromeClient = null }
            runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
            runCatching { webView.destroy() }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            // 由我们自己处理状态栏 / 键盘内边距
            decorFitsSystemWindows = false
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(DesignerBg)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(DesignerSurface)
                    .statusBarsPadding()
                    .padding(start = 4.dp, end = 14.dp, top = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "返回",
                        tint = Color.White
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "指令码排版设计器",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "改完点「打印」存成 PDF，或「导出 PNG」存图片 · 全程离线",
                        color = DesignerMuted,
                        fontSize = 11.sp
                    )
                }
            }

            AndroidView(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .navigationBarsPadding()
                    // 网页里有输入框，键盘弹出时把网页整体压上去，别挡住正在编辑的卡片
                    .imePadding(),
                factory = { webView },
                // 真正的销毁在 DisposableEffect 里做，这里只把桥摘掉，
                // 防止 WebView 已被回收还留着 JS 引用。
                onRelease = { view ->
                    runCatching { view.removeJavascriptInterface(BRIDGE_NAME) }
                }
            )
        }
    }
}

// ---------------------------------------------------------------- WebView 装配

@SuppressLint("SetJavaScriptEnabled")
private fun createDesignerWebView(context: Context): WebView = WebView(context).apply {
    setBackgroundColor(DesignerBg.toArgb())
    isVerticalScrollBarEnabled = false
    overScrollMode = View.OVER_SCROLL_NEVER

    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        allowFileAccess = true
        cacheMode = WebSettings.LOAD_DEFAULT
        loadWithOverviewMode = true
        useWideViewPort = true
        // 设计器自带缩放按钮，系统双指缩放会把算好的「适配窗口」比例打乱
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        mediaPlaybackRequiresUserGesture = true
    }

    webChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
            Log.w(TAG, "${msg.message()} @${msg.lineNumber()}")
            return true
        }
    }

    webViewClient = object : WebViewClient() {
        // 页面内所有跳转都不该发生；打印与导出走桥，别让 WebView 自己开浏览器
        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean {
            val scheme = request?.url?.scheme ?: return false
            return scheme != "file" && scheme != "about" && scheme != "data"
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            view?.evaluateJavascript(DESIGNER_LAYOUT_SCRIPT, null)
        }
    }

    addJavascriptInterface(DesignerBridge(context, this), BRIDGE_NAME)
    loadUrl(CommandCardSpec.DESIGNER_URL)
}

// ------------------------------------------------------------------- JS 桥

private class DesignerBridge(
    private val context: Context,
    private val webView: WebView
) {

    /** 系统打印：用户可选「另存为 PDF」或直接送打印机，多页由 WebView 自己分 */
    @JavascriptInterface
    fun printPage(jobName: String) {
        val name = jobName.trim().ifBlank { "BOXLOG-指令码" }
        Handler(Looper.getMainLooper()).post {
            val activity = context.findActivity()
            if (activity == null) {
                toast(context, "当前环境无法调起打印")
                return@post
            }
            runCatching {
                val manager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
                manager.print(
                    name,
                    webView.createPrintDocumentAdapter(name),
                    PrintAttributes.Builder().build()
                )
            }.onFailure {
                toast(context, "调起打印失败：${it.message}")
            }
        }
    }

    /**
     * 网页 `canvas.toDataURL("image/png")` 的结果直接扔过来。
     *
     * 这个方法跑在 WebView 的 JavaBridge 线程上，不是主线程也不是任意 IO 线程，
     * 所以解码 + 落盘自己起线程，Toast / 分享再切回主线程。
     */
    @JavascriptInterface
    fun savePng(base64DataUrl: String, fileName: String) {
        Thread({
            val bytes = decodeDataUrl(base64DataUrl)
            if (bytes == null) {
                Handler(Looper.getMainLooper()).post {
                    toast(context, "导出失败：图片数据为空")
                }
                return@Thread
            }
            val result = runCatching { CardExporter.savePng(context, fileName, bytes) }.getOrNull()
            Handler(Looper.getMainLooper()).post {
                if (result == null || !result.ok) {
                    toast(context, "保存失败，请检查存储空间")
                    return@post
                }
                toast(
                    context,
                    result.displayPath?.let { "已保存到 $it" } ?: "已生成 ${result.fileName}"
                )
                val cache = result.cache
                if (cache != null && cache.exists()) {
                    runCatching {
                        context.startActivity(CardExporter.sharePngIntent(context, cache))
                    }
                }
            }
        }, "BoxLogPngExport").start()
    }
}

private fun decodeDataUrl(dataUrl: String): ByteArray? {
    val base64 = dataUrl.substringAfter("base64,", "")
    if (base64.isBlank()) return null
    return runCatching { Base64.decode(base64, Base64.DEFAULT) }
        .getOrNull()
        ?.takeIf { it.isNotEmpty() }
}

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

private fun Context.findActivity(): android.app.Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is android.app.Activity) return current
        current = current.baseContext
    }
    return current as? android.app.Activity
}

// ------------------------------------------------------------------- 常量

private const val TAG = "BOXLOG_DESIGNER"
private const val BRIDGE_NAME = "BoxLogBridge"

private val DesignerBg = Color(0xFF0B0F17)
private val DesignerSurface = Color(0xFF141A24)
private val DesignerMuted = Color(0xFF94A3B8)

/**
 * WebView 里的 `height: 100dvh` 在 Chromium 108 以下不被识别，
 * `.app-shell` 会退化成 auto 高度 → 预览区 `clientHeight` 为 0 →
 * 设计器算出 140px 的兜底高度，卡片被缩成一条看不清的细线。
 *
 * 这里补一条 `100vh` 兜底（新内核仍然用 dvh），并在布局稳定后补发 resize，
 * 让设计器按真实可视高度重算「适配窗口」缩放。
 */
private const val DESIGNER_LAYOUT_SCRIPT =
    "(function(){" +
        "function fit(){" +
        "var h=window.innerHeight||document.documentElement.clientHeight||0;" +
        "var shell=document.getElementById('app-shell');" +
        "if(h>0&&shell){" +
        "document.documentElement.style.setProperty('height',h+'px','important');" +
        "document.body.style.setProperty('height',h+'px','important');" +
        "shell.style.setProperty('height',h+'px','important');" +
        "}" +
        "var el=document.getElementById('preview-scroll');" +
        "if(!el||el.clientHeight<=60)return;" +
        "window.dispatchEvent(new Event('resize'));" +
        "}" +
        "fit();setTimeout(fit,400);setTimeout(fit,1200);" +
        "})();"
