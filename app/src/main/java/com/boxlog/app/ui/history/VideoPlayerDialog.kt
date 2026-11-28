package com.boxlog.app.ui.history

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.boxlog.app.storage.VideoRepository
import com.boxlog.app.ui.theme.WarnAmber
import kotlinx.coroutines.delay
import kotlin.math.max

/**
 * 内置播放器：异常书签进度条打点，点击书签直接跳到对应秒数。
 *
 * 播放区占满标题栏与进度条之间的全部空间（不再写死 320dp），并按视频真实宽高比
 * 等比铺满，既不会出现「画面缩在屏幕上半部分」，也不会把画面拉扁。
 */
@Composable
fun VideoPlayerDialog(
    item: VideoRepository.Item,
    uri: Uri,
    onDismiss: () -> Unit,
    onShare: () -> Unit
) {
    var videoView by remember { mutableStateOf<VideoView?>(null) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    // 真实宽高比，onPrepared 之前用 16:9 占位
    var videoAspect by remember { mutableFloatStateOf(16f / 9f) }

    DisposableEffect(Unit) {
        onDispose {
            videoView?.stopPlayback()
        }
    }

    LaunchedEffect(videoView, durationMs) {
        while (true) {
            delay(300)
            val view = videoView ?: continue
            if (view.isPlaying) {
                positionMs = view.currentPosition.toLong()
                durationMs = view.duration.toLong().coerceAtLeast(1L)
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            // 标题栏
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        item.record.waybill,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        "${item.record.durationSec}s · ${item.record.tags.joinToString(" / ")}",
                        color = Color(0xFF9BA6B5),
                        fontSize = 12.sp
                    )
                }
                IconButton(onClick = onShare) {
                    Icon(Icons.Filled.Share, contentDescription = "分享", tint = Color.White)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "关闭", tint = Color.White)
                }
            }

            // 播放区：全宽 + 剩余高度，按视频比例居中铺满
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                val aspect = if (videoAspect > 0f) videoAspect else 16f / 9f
                val fitWidth = minOf(maxWidth, maxHeight * aspect)
                AndroidView(
                    modifier = Modifier
                        .width(fitWidth)
                        .height(fitWidth / max(aspect, 0.01f)),
                    factory = { context ->
                        VideoView(context).apply {
                            setVideoURI(uri)
                            val controller = MediaController(context)
                            controller.setAnchorView(this)
                            setMediaController(controller)
                            setOnPreparedListener { mp ->
                                durationMs = mp.duration.toLong().coerceAtLeast(1L)
                                if (mp.videoWidth > 0 && mp.videoHeight > 0) {
                                    videoAspect = mp.videoWidth.toFloat() / mp.videoHeight
                                }
                                mp.isLooping = false
                                start()
                            }
                            videoView = this
                        }
                    }
                )
            }

            // 进度条 / 书签 / 文件信息
            Column(Modifier.padding(horizontal = 16.dp)) {
                Spacer(Modifier.height(8.dp))
                Slider(
                    value = positionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                    onValueChange = { value ->
                        positionMs = value.toLong()
                        videoView?.seekTo(value.toInt())
                    },
                    valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f)
                )
                Text(
                    "${positionMs / 1000}s / ${durationMs / 1000}s",
                    color = Color(0xFF9BA6B5),
                    fontSize = 12.sp
                )

                if (item.record.bookmarks.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text("异常书签", color = WarnAmber, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item.record.bookmarks.forEach { bookmark ->
                            AssistChip(
                                onClick = {
                                    positionMs = bookmark.offsetSec * 1000L
                                    videoView?.seekTo(bookmark.offsetSec * 1000)
                                },
                                label = { Text("${bookmark.offsetSec}s ${bookmark.label}") }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    Text(
                        "文件：${item.videoFile.name}",
                        color = Color(0xFF5A6472),
                        fontSize = 11.sp
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}
