package com.boxlog.app.ui.settings

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import java.io.File

/**
 * 内置 PDF 预览：用系统自带的 [PdfRenderer] 把每一页渲染成 Bitmap，不引第三方库。
 *
 * 资源释放是硬约束：每页的 [PdfRenderer.Page] 用完立即 close，
 * 弹窗销毁时依次关闭 renderer 与 ParcelFileDescriptor，否则文件句柄会一直泄漏。
 */
@Composable
fun PdfPreviewDialog(
    file: File,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit
) {
    val opened = remember(file) {
        runCatching {
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            descriptor to PdfRenderer(descriptor)
        }
    }
    val descriptor = opened.getOrNull()?.first
    val renderer = opened.getOrNull()?.second

    DisposableEffect(renderer) {
        onDispose {
            runCatching { renderer?.close() }
            runCatching { descriptor?.close() }
        }
    }

    val pageCount = remember(renderer) { renderer?.pageCount?.coerceAtLeast(1) ?: 0 }
    val pagerState = rememberPagerState(pageCount = { pageCount.coerceAtLeast(1) })
    val scope = rememberCoroutineScope()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Column(modifier = Modifier.fillMaxSize().background(Color(0xFF12151A))) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "指令卡预览",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        file.name,
                        color = Color(0xFF8E9AAA),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (pageCount > 1) {
                    IconButton(
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(
                                    (pagerState.currentPage - 1).coerceAtLeast(0)
                                )
                            }
                        },
                        enabled = pagerState.currentPage > 0
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowLeft,
                            contentDescription = "上一页",
                            tint = if (pagerState.currentPage > 0) Color.White else Color(0xFF3A424E)
                        )
                    }
                    Text(
                        "${pagerState.currentPage + 1} / $pageCount",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    IconButton(
                        onClick = {
                            scope.launch {
                                pagerState.animateScrollToPage(
                                    (pagerState.currentPage + 1).coerceAtMost(pageCount - 1)
                                )
                            }
                        },
                        enabled = pagerState.currentPage < pageCount - 1
                    ) {
                        Icon(
                            Icons.Filled.KeyboardArrowRight,
                            contentDescription = "下一页",
                            tint = if (pagerState.currentPage < pageCount - 1) Color.White
                            else Color(0xFF3A424E)
                        )
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "关闭", tint = Color.White)
                }
            }

            if (renderer == null) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("PDF 打开失败，请重新生成", color = Color(0xFF8E9AAA), fontSize = 13.sp)
                }
            } else {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                ) { index ->
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        val widthPx = with(LocalDensity.current) { maxWidth.toPx() }.toInt()
                        PdfPageImage(
                            renderer = renderer,
                            index = index,
                            targetWidthPx = widthPx.coerceAtLeast(1)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = onSave, modifier = Modifier.weight(1f)) {
                    Text("保存到下载")
                }
                Button(onClick = onShare, modifier = Modifier.weight(1f)) {
                    Text("分享 / 打印")
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PdfPageImage(renderer: PdfRenderer, index: Int, targetWidthPx: Int) {
    var bitmap by remember(index, targetWidthPx) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(index, targetWidthPx) {
        bitmap = runCatching { renderPage(renderer, index, targetWidthPx) }.getOrNull()
    }

    DisposableEffect(index, targetWidthPx) {
        onDispose {
            val current = bitmap
            bitmap = null
            runCatching { if (current != null && !current.isRecycled) current.recycle() }
        }
    }

    val current = bitmap
    if (current == null) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            CircularProgressIndicator(color = Color(0xFF8E9AAA), modifier = Modifier.size(28.dp))
        }
    } else {
        Image(
            bitmap = current.asImageBitmap(),
            contentDescription = "第 ${index + 1} 页",
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** 渲染单页：width 由屏幕宽度决定，高度按页面比例算，渲染完立刻关掉 Page */
private fun renderPage(renderer: PdfRenderer, index: Int, targetWidthPx: Int): Bitmap {
    val page = renderer.openPage(index)
    try {
        val scale = targetWidthPx.toFloat() / page.width
        val height = (page.height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(targetWidthPx, height, Bitmap.Config.ARGB_8888)
        // PdfRenderer 不画背景，透明底在深色弹窗里会变成黑块
        bitmap.eraseColor(android.graphics.Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        return bitmap
    } finally {
        page.close()
    }
}
