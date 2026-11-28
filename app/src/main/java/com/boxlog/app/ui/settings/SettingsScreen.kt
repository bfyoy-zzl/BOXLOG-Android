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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.boxlog.app.model.AudioFeedbackMode
import com.boxlog.app.model.SessionConfig
import com.boxlog.app.model.VideoResolution
import com.boxlog.app.ui.BoxLogViewModel
import com.boxlog.app.ui.theme.PanelDark
import com.boxlog.app.ui.theme.TextPrimary
import com.boxlog.app.ui.theme.TextSecondary
import com.boxlog.app.ui.theme.WarnAmber

@Composable
fun SettingsScreen(
    viewModel: BoxLogViewModel,
    modifier: Modifier = Modifier
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var stationDraft by remember(config.stationId) { mutableStateOf(config.stationId) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("工位配置", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)

        SectionCard {
            OutlinedTextField(
                value = stationDraft,
                onValueChange = {
                    stationDraft = it
                    viewModel.updateConfig { c -> c.copy(stationId = it.ifBlank { "工位01" }) }
                },
                label = { Text("工位号") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(12.dp))
            LabelWithValue("截尾时长（保存时丢弃的尾部）", "${config.trimTailMs} ms")
            Slider(
                value = config.trimTailMs.toFloat(),
                onValueChange = { value ->
                    viewModel.updateConfig { c -> c.copy(trimTailMs = value.toLong()) }
                },
                valueRange = 1000f..3000f,
                steps = 3
            )
            LabelWithValue("开录保护（前 N 秒忽略停止码）", "${config.minRecordDurationMs} ms")
            Slider(
                value = config.minRecordDurationMs.toFloat(),
                onValueChange = { value ->
                    viewModel.updateConfig { c -> c.copy(minRecordDurationMs = value.toLong()) }
                },
                valueRange = 1000f..8000f,
                steps = 6
            )
            LabelWithValue("指令冷却", "${config.commandCooldownMs} ms")
            Slider(
                value = config.commandCooldownMs.toFloat(),
                onValueChange = { value ->
                    viewModel.updateConfig { c -> c.copy(commandCooldownMs = value.toLong()) }
                },
                valueRange = 1000f..8000f,
                steps = 6
            )
            LabelWithValue("续录有效窗口", "${config.appendExpireMinutes} 分钟")
            Slider(
                value = config.appendExpireMinutes.toFloat(),
                onValueChange = { value ->
                    viewModel.updateConfig { c -> c.copy(appendExpireMinutes = value.toInt()) }
                },
                valueRange = 5f..120f,
                steps = 22
            )
        }

        SectionCard {
            SwitchRow(
                title = "异常码自动停录",
                subtitle = "关闭时仅添加异常标签，不停止录像",
                checked = config.autoStopOnAbnormal
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(autoStopOnAbnormal = checked) }
            }
            SwitchRow(
                title = "宽松运单匹配",
                subtitle = "适配小众 / 海外仓单号；69 商品码仍会被拦截",
                checked = config.looseWaybillMode
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(looseWaybillMode = checked) }
            }
            SwitchRow(
                title = "录制环境音",
                subtitle = "麦克风不可用时仍保存视频",
                checked = config.recordAudio
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(recordAudio = checked) }
            }
            SwitchRow(
                title = "清理时保留异常视频",
                subtitle = "自动清理不会删除带异常标签的取证视频",
                checked = config.protectAbnormalFromCleanup
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(protectAbnormalFromCleanup = checked) }
            }
            Spacer(Modifier.height(10.dp))
            LabelWithValue("省电伪息屏", if (config.dimScreenTimeoutSec == 0) "关闭" else "${config.dimScreenTimeoutSec} 秒")
            Slider(
                value = config.dimScreenTimeoutSec.toFloat(),
                onValueChange = { value ->
                    viewModel.updateConfig { c -> c.copy(dimScreenTimeoutSec = value.toInt()) }
                },
                valueRange = 0f..120f,
                steps = 11
            )
        }

        SectionCard {
            Text("录制分辨率", color = TextPrimary, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            Text("录制画幅", color = TextPrimary, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    2 to "4:3（默认）",
                    1 to "16:9"
                ).forEach { (mode, label) ->
                    FilterChip(
                        selected = config.captureAspect == mode,
                        onClick = {
                            viewModel.updateConfig { c -> c.copy(captureAspect = mode) }
                        },
                        label = { Text(label) }
                    )
                }
            }
            Text(
                "修改后重新开始工作生效。",
                color = TextSecondary,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(6.dp))
            SwitchRow(
                title = "完整显示画面",
                subtitle = "完整保留画面，多余区域留黑边",
                checked = config.letterboxFit
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(letterboxFit = checked) }
            }
            Spacer(Modifier.height(12.dp))
            Text("自动清理", color = TextPrimary, fontSize = 14.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    viewModel.cleanupNow()
                    Toast.makeText(context, "正在清理过期录像…", Toast.LENGTH_SHORT).show()
                }
            ) { Text("立即清理过期录像") }
        }

        Text("画面设置", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        SectionCard {
            Text(
                "画面旋转",
                color = TextPrimary,
                fontSize = 14.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "只旋转画面本身，App 界面固定竖屏；90°/270° 自动按等比裁剪铺满，不会拉伸。",
                color = TextSecondary,
                fontSize = 11.sp
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(0, 90, 180, 270).forEach { degrees ->
                    FilterChip(
                        selected = config.rotationOverride == degrees,
                        onClick = {
                            viewModel.setViewRotation(degrees)
                        },
                        label = { Text("$degrees°") }
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            SwitchRow(
                title = "左右镜像",
                subtitle = "画面左右翻转，水印文字保持正向",
                checked = config.mirrorFlip
            ) { checked ->
                viewModel.setMirrorEnabled(checked)
            }
            TextButton(onClick = { viewModel.resetOrientation() }) {
                Text("恢复默认（0° / 不镜像）")
            }
        }

        Text("水印内容", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        SectionCard {
            Text(
                "分项开关，关掉哪项就不画哪项（不留空行）；异常标签角标始终显示，修改后立即生效。",
                color = TextSecondary,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(8.dp))
            SwitchRow(
                title = "工位水印",
                subtitle = "成片左上角显示工位号",
                checked = config.showStationWatermark
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(showStationWatermark = checked) }
            }
            SwitchRow(
                title = "单号水印",
                subtitle = "成片左上角显示运单号",
                checked = config.showWaybillWatermark
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(showWaybillWatermark = checked) }
            }
            SwitchRow(
                title = "时间水印",
                subtitle = "成片左下角显示精确到秒的时间戳",
                checked = config.showTimeWatermark
            ) { checked ->
                viewModel.updateConfig { c -> c.copy(showTimeWatermark = checked) }
            }
        }

        Text("提示方式", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        SectionCard {
            Text(
                "语音播报适合单人作业；极速音效用短提示音，连续扫件时不拖节奏。",
                color = TextSecondary,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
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
        }

        Text("指令码中心", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        SectionCard {
            Text(
                "生成 A4 指令码打印图，用于打标、停录和续录。",
                color = TextSecondary,
                fontSize = 12.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        viewModel.exportCommandCards(asPdf = true)
                        Toast.makeText(context, "正在生成 PDF…", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("导出 PDF") }
                OutlinedButton(
                    onClick = {
                        viewModel.exportCommandCards(asPdf = false)
                        Toast.makeText(context, "正在生成 PNG…", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("导出 PNG") }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PanelDark)
            .padding(16.dp)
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
            Text(subtitle, color = TextSecondary, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange
        )
    }
    Spacer(Modifier.height(6.dp))
}
