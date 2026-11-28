package com.boxlog.app.ui.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.boxlog.app.BuildConfig
import com.boxlog.app.model.AudioFeedbackMode
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.model.VideoResolution
import com.boxlog.app.storage.CommandCardSpec
import com.boxlog.app.ui.BoxLogViewModel
import com.boxlog.app.ui.theme.PanelDark
import com.boxlog.app.ui.theme.RecordRed
import com.boxlog.app.ui.theme.SuccessGreen
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.TextPrimary
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.theme.WarnAmber
import com.boxlog.app.update.UpdateAction
import com.boxlog.app.update.UpdateFormat
import com.boxlog.app.update.UpdateUiState
import java.util.Locale

/**
 * 设置页：按**使用频率从高到低**排 6 张卡片。
 *
 * 常用设置 → 画面与水印 → 扫码与防误触 → 省电与存储 → 工位指令码 → 关于与更新。
 * 所有时长面向用户一律显示「秒」，不再出现 2000 ms 这种内部单位。
 */
@Composable
fun SettingsScreen(
    viewModel: BoxLogViewModel,
    modifier: Modifier = Modifier
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var stationDraft by remember(config.stationId) { mutableStateOf(config.stationId) }
    // 指令卡：三份成品版式，预览与下载共用同一份选择
    var cardPreset by remember { mutableStateOf(CommandCardSpec.presets.first()) }
    var showDesigner by remember {
        // 调试包可用 `--ez open_designer true` 直接弹设计器，便于无人值守截图核对版式
        mutableStateOf(
            BuildConfig.DEBUG && (context as? android.app.Activity)
                ?.intent?.getBooleanExtra("open_designer", false) == true
        )
    }
    val cardBusy by viewModel.cardBusy.collectAsStateWithLifecycle()
    val cardPreview by viewModel.cardPreview.collectAsStateWithLifecycle()
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---------------------------------------------------- 1. 常用设置
        SectionCard("常用设置") {
            OutlinedTextField(
                value = stationDraft,
                onValueChange = {
                    stationDraft = it
                    viewModel.updateConfig { c -> c.copy(stationId = it.ifBlank { "工位01" }) }
                },
                label = { Text("工位名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(14.dp))
            ItemTitle("提示方式")
            Spacer(Modifier.height(8.dp))
            ChoiceRow {
                AudioFeedbackMode.entries.forEach { mode ->
                    FilterChip(
                        selected = config.audioFeedbackMode == mode,
                        onClick = {
                            viewModel.updateConfig { c -> c.copy(audioFeedbackMode = mode) }
                        },
                        label = { Text(mode.label) }
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            SwitchRow(
                title = "录制环境音",
                subtitle = "关闭后仅录画面，不录声音",
                checked = config.recordAudio
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(recordAudio = checked) }
            }
            SliderRow(
                title = "保存截尾时长",
                subtitle = "自动裁掉扫停止码的最后几秒",
                valueText = formatSeconds(config.trimTailMs, decimals = 1),
                value = config.trimTailMs.toFloat(),
                range = 1000f..3000f,
                steps = 3
            ) { value ->
                viewModel.updateConfig { c -> c.copy(trimTailMs = value.toLong()) }
            }
        }

        // ---------------------------------------------------- 2. 画面与水印
        SectionCard("画面与水印") {
            ItemTitle("画面旋转")
            Spacer(Modifier.height(8.dp))
            ChoiceRow {
                listOf(0, 90, 180, 270).forEach { degrees ->
                    FilterChip(
                        selected = config.rotationOverride == degrees,
                        onClick = { viewModel.setViewRotation(degrees) },
                        label = { Text("$degrees°") }
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            SwitchRow(
                title = "左右镜像",
                subtitle = "画面左右翻转，水印文字保持正向",
                checked = config.mirrorFlip
            ) { checked ->
                viewModel.setMirrorEnabled(checked)
            }
            TextButton(onClick = { viewModel.resetOrientation() }) {
                Text("恢复默认")
            }
            ItemTitle("水印开关")
            Spacer(Modifier.height(2.dp))
            Text(
                "实时生效，异常标签始终显示",
                color = TextSecondary,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(6.dp))
            SwitchRow(
                title = "工位",
                subtitle = "",
                checked = config.showStationWatermark
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(showStationWatermark = checked) }
            }
            SwitchRow(
                title = "单号",
                subtitle = "",
                checked = config.showWaybillWatermark
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(showWaybillWatermark = checked) }
            }
            SwitchRow(
                title = "时间",
                subtitle = "",
                checked = config.showTimeWatermark
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(showTimeWatermark = checked) }
            }
            Spacer(Modifier.height(6.dp))
            ItemTitle("画质")
            Spacer(Modifier.height(8.dp))
            ChoiceRow {
                VideoResolution.entries.forEach { resolution ->
                    FilterChip(
                        selected = config.videoResolution == resolution,
                        onClick = {
                            viewModel.updateConfig { c -> c.copy(videoResolution = resolution) }
                        },
                        label = { Text(resolution.label) }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            ItemTitle("画幅")
            Spacer(Modifier.height(8.dp))
            ChoiceRow {
                listOf(2 to "4:3", 1 to "16:9").forEach { (mode, label) ->
                    FilterChip(
                        selected = config.captureAspect == mode,
                        onClick = {
                            viewModel.updateConfig { c -> c.copy(captureAspect = mode) }
                        },
                        label = { Text(label) }
                    )
                }
            }
            Text("重开工作后生效", color = TextSecondary, fontSize = 11.sp)
        }

        // ---------------------------------------------------- 3. 扫码与防误触
        SectionCard("扫码与防误触") {
            SwitchRow(
                title = "异常码自动停录",
                subtitle = "关闭时只打标签，继续录像",
                checked = config.autoStopOnAbnormal
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(autoStopOnAbnormal = checked) }
            }
            SwitchRow(
                title = "兼容小众单号",
                subtitle = "识别非常规/海外仓单号，仍拦截商品码",
                checked = config.looseWaybillMode
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(looseWaybillMode = checked) }
            }
            SliderRow(
                title = "防误扫保护",
                subtitle = "开录前几秒忽略停止码",
                valueText = formatSeconds(config.minRecordDurationMs),
                value = config.minRecordDurationMs.toFloat(),
                range = 1000f..8000f,
                steps = 6
            ) { value ->
                viewModel.updateConfig { c -> c.copy(minRecordDurationMs = value.toLong()) }
            }
            SliderRow(
                title = "防连扫冷却",
                subtitle = "同一指令码短时间不重复触发",
                valueText = formatSeconds(config.commandCooldownMs),
                value = config.commandCooldownMs.toFloat(),
                range = 1000f..8000f,
                steps = 6
            ) { value ->
                viewModel.updateConfig { c -> c.copy(commandCooldownMs = value.toLong()) }
            }
            SliderRow(
                title = "续录有效时间",
                subtitle = "",
                valueText = "${config.appendExpireMinutes} 分钟",
                value = config.appendExpireMinutes.toFloat(),
                range = 5f..120f,
                steps = 22
            ) { value ->
                viewModel.updateConfig { c -> c.copy(appendExpireMinutes = value.toInt()) }
            }
        }

        // ---------------------------------------------------- 4. 省电与存储
        SectionCard("省电与存储") {
            SliderRow(
                title = "自动息屏省电",
                subtitle = "",
                valueText = if (config.dimScreenTimeoutSec == 0) {
                    "关闭"
                } else {
                    "${config.dimScreenTimeoutSec} 秒"
                },
                value = config.dimScreenTimeoutSec.toFloat(),
                range = 0f..120f,
                steps = 11
            ) { value ->
                viewModel.updateConfig { c -> c.copy(dimScreenTimeoutSec = value.toInt()) }
            }
            Spacer(Modifier.height(4.dp))
            ItemTitle("录像保留天数")
            Spacer(Modifier.height(8.dp))
            ChoiceRow {
                listOf(7, 15, 30, 60, 0).forEach { days ->
                    FilterChip(
                        selected = config.retentionDays == days,
                        onClick = {
                            viewModel.updateConfig { c -> c.copy(retentionDays = days) }
                        },
                        label = { Text(if (days == 0) "永不" else "$days 天") }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            SwitchRow(
                title = "清理时保留异常录像",
                subtitle = "自动清理不会删除带异常标签的取证视频",
                checked = config.protectAbnormalFromCleanup
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(protectAbnormalFromCleanup = checked) }
            }
            OutlinedButton(
                onClick = {
                    viewModel.cleanupNow()
                    Toast.makeText(context, "正在清理过期录像…", Toast.LENGTH_SHORT).show()
                }
            ) { Text("立即清理") }
        }

        // ---------------------------------------------------- 5. 工位指令码
        SectionCard("工位指令码") {
            Text(
                "打印后贴在桌面，扫一下就停止 / 打标 / 续录。下面三份是成品版式，可直接预览、下载或分享。",
                color = TextSecondary,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(12.dp))
            ItemTitle("版式")
            Spacer(Modifier.height(8.dp))
            ChoiceRow {
                CommandCardSpec.presets.forEach { preset ->
                    FilterChip(
                        selected = cardPreset.id == preset.id,
                        onClick = { cardPreset = preset },
                        label = { Text(preset.title) }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(cardPreset.description, color = TextSecondary, fontSize = 11.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                cardPreset.subtitle + " · 二维码 H 级容错",
                color = TextSecondary,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { viewModel.previewCommandCards(cardPreset) },
                    enabled = !cardBusy,
                    modifier = Modifier.weight(1f)
                ) { Text(if (cardBusy) "读取中…" else "预览 PDF") }
                OutlinedButton(
                    onClick = {
                        viewModel.exportCommandCards(cardPreset) { file, path ->
                            if (file == null || path == null) {
                                Toast.makeText(context, "保存失败，请检查存储空间", Toast.LENGTH_LONG)
                                    .show()
                            } else {
                                Toast.makeText(context, "已保存到 $path", Toast.LENGTH_LONG).show()
                                runCatching { context.startActivity(viewModel.shareCommandCards(file)) }
                            }
                        }
                    },
                    enabled = !cardBusy,
                    modifier = Modifier.weight(1f)
                ) { Text("导出 / 分享") }
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { showDesigner = true },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Filled.Tune,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("自定义排版设计器")
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "要别的纸张或配色就用设计器：改完点「打印」存成 PDF，或「导出 PNG」存图片，不用等应用更新。",
                color = TextSecondary,
                fontSize = 11.sp
            )
        }

        // ---------------------------------------------------- 6. 关于与更新
        SectionCard("关于与更新") {
            LabelWithValue(
                "当前版本",
                "v${viewModel.currentVersion()} (${viewModel.currentVersionCode()})"
            )

            if (viewModel.updateEnabled) {
                Spacer(Modifier.height(10.dp))
                SwitchRow(
                    title = "自动检查更新",
                    subtitle = "启动时静默检查一次，24 小时内不重复；只读 GitHub 版本信息，不上传任何数据",
                    checked = updateState.autoCheck
                ) { viewModel.setAutoCheckUpdates(it) }

                Spacer(Modifier.height(6.dp))
                UpdateActionRow(
                    state = updateState,
                    onCheck = { viewModel.checkForUpdate(manual = true) },
                    onAction = { viewModel.handleUpdateAction(it) },
                    onOpenDialog = { viewModel.showUpdateDialog() }
                )

                // 状态反馈：正在检查 / 已最新 / 无版本 / 检查失败 都写在这一行
                val hint = when {
                    updateState.error != null -> updateState.error
                    updateState.message != null -> updateState.message
                    else -> updateState.available?.let { "发现新版本 ${it.version}" }
                }
                if (!hint.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        hint,
                        color = if (updateState.error != null) RecordRed else TextSecondary,
                        fontSize = 12.sp
                    )
                }

                updateState.available?.let { info ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "更新包 ${info.sizeText} · 全程应用内下载，不跳浏览器",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    "上次检查：${UpdateFormat.lastCheck(updateState.lastCheckAt)}",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            } else {
                Spacer(Modifier.height(6.dp))
                Text(
                    "BOXLOG 开箱取证录像 · 本地存储，不上传",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }

    if (showDesigner) {
        CommandCardDesignerDialog(onDismiss = { showDesigner = false })
    }

    val preview = cardPreview
    if (preview != null) {
        PdfPreviewDialog(
            file = preview,
            onDismiss = { viewModel.dismissCardPreview() },
            onSave = {
                viewModel.saveCommandCards(preview) { path ->
                    Toast.makeText(
                        context,
                        if (path != null) "已保存到 $path" else "保存失败，请检查存储空间",
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            onShare = {
                runCatching { context.startActivity(viewModel.shareCommandCards(preview)) }
            }
        )
    }
}

/**
 * 「关于与更新」的操作区：按状态显示 检查 / 下载 / 取消 / 安装 / 去开启权限。
 *
 * 所有按钮都只改 ViewModel 状态，不直接跳浏览器。
 */
@Composable
private fun UpdateActionRow(
    state: UpdateUiState,
    onCheck: () -> Unit,
    onAction: (UpdateAction) -> Unit,
    onOpenDialog: () -> Unit
) {
    if (state.downloading) {
        Column(Modifier.fillMaxWidth()) {
            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0, 100) / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = TechBlue
            )
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    state.progressText,
                    color = TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onAction(UpdateAction.CancelDownload) }) {
                    Text("取消下载", color = RecordRed, fontSize = 13.sp)
                }
            }
        }
        return
    }

    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when {
            // 包已下好：直接装，或先去给权限
            state.readyApk != null -> {
                Button(
                    onClick = {
                        onAction(
                            if (state.needsInstallPermission) UpdateAction.OpenPermission
                            else UpdateAction.Install
                        )
                    },
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                        containerColor = if (state.needsInstallPermission) WarnAmber else SuccessGreen,
                        contentColor = Color(0xFF06231A)
                    )
                ) {
                    Text(
                        if (state.needsInstallPermission) "去开启安装权限" else "立即安装",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                OutlinedButton(onClick = onOpenDialog) { Text("详情", fontSize = 13.sp) }
            }

            // 有新版本没下：下载
            state.available != null -> {
                Button(onClick = { onAction(UpdateAction.Download) }) {
                    Text(
                        "下载并安装 ${state.available?.version}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                OutlinedButton(onClick = onOpenDialog) { Text("详情", fontSize = 13.sp) }
            }

            else -> {
                Button(
                    onClick = onCheck,
                    enabled = !state.checking,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (state.checking) "正在检查…" else "检查更新", fontSize = 13.sp)
                }
            }
        }
    }
}

/** 面向用户的时长文案：整数不带小数点，其余保留一位 */
internal fun formatSeconds(ms: Long, decimals: Int = 0): String {
    val seconds = ms / 1000.0
    return if (decimals <= 0) {
        "${Math.round(seconds)} 秒"
    } else {
        String.format(Locale.CHINA, "%.${decimals}f 秒", seconds)
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PanelDark)
            .padding(16.dp)
    ) {
        Text(title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun ItemTitle(title: String) {
    Text(title, color = TextPrimary, fontSize = 14.sp)
}

@Composable
private fun ChoiceRow(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        content()
    }
}

@Composable
private fun LabelWithValue(title: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = TextSecondary, fontSize = 13.sp)
        Text(value, color = WarnAmber, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SliderRow(
    title: String,
    subtitle: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit
) {
    Spacer(Modifier.height(6.dp))
    LabelWithValue(title, valueText)
    if (subtitle.isNotEmpty()) {
        Text(subtitle, color = TextSecondary, fontSize = 11.sp)
    }
    Slider(
        value = value.coerceIn(range.start, range.endInclusive),
        onValueChange = onChange,
        valueRange = range,
        steps = steps
    )
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontSize = 14.sp)
            if (subtitle.isNotEmpty()) {
                Text(subtitle, color = TextSecondary, fontSize = 11.sp)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
