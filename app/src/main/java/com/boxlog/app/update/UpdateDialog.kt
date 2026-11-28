package com.boxlog.app.update

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.boxlog.app.ui.theme.PanelElevated
import com.boxlog.app.ui.theme.RecordRed
import com.boxlog.app.ui.theme.SuccessGreen
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.TextPrimary
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.theme.WarnAmber

/** 主按钮文案 */
internal val UpdateAction.label: String
    get() = when (this) {
        UpdateAction.Download -> "立即更新"
        UpdateAction.CancelDownload -> "取消下载"
        UpdateAction.Retry -> "重试"
        UpdateAction.Install -> "立即安装"
        UpdateAction.OpenPermission -> "去开启"
    }

/**
 * 发现新版本弹窗：版本号、包体大小、更新日志、实时下载进度、失败原因与重试。
 *
 * 全流程不出应用：下载在 [GitHubUpdateManager] 里完成，装包走系统安装器。
 * 关掉弹窗（「稍后」）不会丢掉 [UpdateUiState.available] / [UpdateUiState.readyApk]，
 * 设置页「关于与更新」里还能继续。
 */
@Composable
fun UpdateDialog(
    state: UpdateUiState,
    onAction: (UpdateAction) -> Unit,
    onDismiss: () -> Unit
) {
    val info = state.available ?: return
    AlertDialog(
        // 下载中不允许点外部消失，避免用户误以为下载被取消了（实际还在跑）
        onDismissRequest = { if (!state.downloading) onDismiss() },
        title = {
            Text("发现新版本 ${info.version}", fontWeight = FontWeight.Bold)
        },
        text = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "当前 ${UpdateConfig.currentVersion}",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Text("·", color = TextSecondary, fontSize = 12.sp)
                    Text(info.sizeText, color = TextSecondary, fontSize = 12.sp)
                    val date = UpdateFormat.dateOnly(info.publishedAt)
                    if (date.isNotEmpty()) {
                        Text("·", color = TextSecondary, fontSize = 12.sp)
                        Text(date, color = TextSecondary, fontSize = 12.sp)
                    }
                }

                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(PanelElevated)
                        .padding(10.dp)
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(info.notes, fontSize = 13.sp, color = TextPrimary)
                }

                if (state.downloading || state.readyApk != null) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(
                        progress = {
                            if (state.readyApk != null) 1f else state.progress.coerceIn(0, 100) / 100f
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = if (state.readyApk != null) SuccessGreen else TechBlue
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        when {
                            state.readyApk != null -> "下载完成，可以安装"
                            state.totalBytes > 0L -> state.progressText
                            else -> "正在连接…"
                        },
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }

                state.error?.let { reason ->
                    Spacer(Modifier.height(10.dp))
                    Text(reason, color = RecordRed, fontSize = 12.sp)
                }

                if (state.needsInstallPermission) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "需要开启「允许安装未知应用」权限：点「去开启」在系统设置里为本应用打开开关，" +
                            "返回后会自动继续安装。安装包已经下好了，不用重新下载。",
                        color = WarnAmber,
                        fontSize = 12.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onAction(state.primaryAction) }) {
                Text(state.primaryAction.label, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            if (!state.downloading) {
                TextButton(onClick = onDismiss) { Text("稍后") }
            }
        }
    )
}
