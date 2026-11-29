package com.boxlog.app.ui.history

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.boxlog.app.model.LookupPolicy
import com.boxlog.app.storage.FileNamingHelper
import com.boxlog.app.storage.VideoRepository
import com.boxlog.app.ui.BoxLogViewModel
import com.boxlog.app.ui.components.ScanWaybillDialog
import com.boxlog.app.ui.theme.PanelDark
import com.boxlog.app.ui.theme.RecordRed
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.theme.TextPrimary
import com.boxlog.app.ui.theme.WarnAmber
import com.boxlog.app.ui.workbench.formatDuration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class HistoryFilter(val label: String) {
    ALL("全部"),
    /** 异常件：包含 异常 / 少件 / 破损 / 错发 任意标签 */
    ABNORMAL("异常件"),
    TODAY("今日")
}

@Composable
fun HistoryScreen(
    viewModel: BoxLogViewModel,
    items: List<VideoRepository.Item>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(HistoryFilter.ALL) }
    var showScan by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<VideoRepository.Item?>(null) }

    val config by viewModel.config.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { viewModel.refreshHistory() }

    val today = remember { FileNamingHelper.dayFolderName(System.currentTimeMillis()) }
    val filtered = remember(items, query, filter, today) {
        items.filter { item ->
            val q = query.trim().uppercase()
            val matchQuery = q.isEmpty() ||
                item.record.waybill.uppercase().contains(q) ||
                item.record.waybill.takeLast(4).contains(q)
            val matchFilter = when (filter) {
                HistoryFilter.ALL -> true
                HistoryFilter.ABNORMAL -> item.hasAbnormal
                HistoryFilter.TODAY -> FileNamingHelper.dayFolderName(
                    item.record.startedAtEpochMs
                ) == today
            }
            matchQuery && matchFilter
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = {
                    query = it
                    viewModel.searchByWaybill(it)
                },
                modifier = Modifier.weight(1f),
                label = { Text("单号 / 后 4 位") },
                singleLine = true,
                trailingIcon = {
                    IconButton(onClick = {
                        if (viewModel.canOpenWaybillLookup()) {
                            // 已开始工作（WAITING_WAYBILL）时工作台占着后置主摄，
                            // 先让出通道再开反查自己的预览，否则两边抢相机 → 黑屏
                            viewModel.pauseCameraForLookup()
                            showScan = true
                        } else {
                            toast(context, LookupPolicy.BUSY_MESSAGE)
                        }
                    }) {
                        Icon(Icons.Filled.QrCodeScanner, contentDescription = "扫码反查")
                    }
                }
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            HistoryFilter.entries.forEach { option ->
                FilterChip(
                    selected = filter == option,
                    onClick = { filter = option },
                    label = { Text(option.label) }
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("暂无录像", color = TextSecondary)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filtered, key = { it.videoFile.absolutePath }) { item ->
                    HistoryCard(
                        item = item,
                        onPlay = { playing = item },
                        onShare = {
                            runCatching { context.startActivity(viewModel.shareIntent(item)) }
                                .onFailure { toast(context, "没有可分享的应用") }
                        },
                        onDelete = {
                            viewModel.deleteItem(item)
                            toast(context, "已删除 ${item.record.waybill}")
                        }
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    if (showScan) {
        ScanWaybillDialog(
            looseWaybillMode = config.looseWaybillMode,
            onDismiss = { showScan = false },
            onWaybill = { code ->
                showScan = false
                query = code
                viewModel.searchByWaybill(code)
            },
            // 反查自己的 use case 解绑完成后才把工作台相机绑回来
            onReleased = { viewModel.resumeCameraAfterLookup() }
        )
    }

    playing?.let { item ->
        VideoPlayerDialog(
            item = item,
            uri = viewModel.videoUri(item),
            onDismiss = { playing = null },
            onShare = {
                runCatching { context.startActivity(viewModel.shareIntent(item)) }
                    .onFailure { toast(context, "没有可分享的应用") }
            }
        )
    }
}

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

@Composable
private fun HistoryCard(
    item: VideoRepository.Item,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val record = item.record
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PanelDark)
            .clickable { onPlay() }
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = record.waybill,
                    color = TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "${timeFormat.format(Date(record.startedAtEpochMs))} · " +
                        "${formatDuration(record.durationSec * 1000L)} · " +
                        if (record.sequence > 1) "第 ${record.sequence} 段" else "首段",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
            IconButton(onClick = onPlay) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "播放", tint = TechBlue)
            }
            if (item.hasAbnormal) {
                // 异常视频把「一键分享」做成显眼按钮：值班交接时通常第一时间就要发出去
                IconButton(
                    onClick = onShare,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(TechBlue.copy(alpha = 0.20f))
                ) {
                    Icon(
                        Icons.Filled.Share,
                        contentDescription = "一键分享异常录像",
                        tint = TechBlue
                    )
                }
            } else {
                IconButton(onClick = onShare) {
                    Icon(Icons.Filled.Share, contentDescription = "分享", tint = TextSecondary)
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "删除", tint = RecordRed)
            }
        }

        if (record.tags.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                record.tags.forEach { tag ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(WarnAmber)
                            .padding(horizontal = 10.dp, vertical = 3.dp)
                    ) {
                        Text(tag, color = Color(0xFF1A1A1A), fontSize = 11.sp)
                    }
                }
            }
        }

        if (record.bookmarks.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = record.bookmarks.joinToString("  ") { "${it.offsetSec}s ${it.label}" },
                color = TextSecondary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}
