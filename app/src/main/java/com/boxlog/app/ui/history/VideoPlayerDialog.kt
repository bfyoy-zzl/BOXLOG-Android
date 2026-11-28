package com.boxlog.app.ui.history

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.boxlog.app.storage.VideoRepository
import com.boxlog.app.ui.theme.TechBlue
import com.boxlog.app.ui.theme.WarnAmber
import kotlinx.coroutines.delay
import kotlin.math.max

/** 倍速档位：客服核查长视频时 1.5x / 2x 能省一半时间 */
private val SPEED_STEPS = listOf(1f, 1.5f, 2f)

/** 快进/快退步长 */
private const val SEEK_STEP_MS = 3_000L

/**
 * 内置播放器（Media3 ExoPlayer）。
 *
 * 换掉 VideoView 的原因：VideoView 用的是 MediaPlayer + SurfaceView，
 * 起播要等解码器与渲染管道就绪，实测首个 1 秒会先"追帧"再正常播放；
 * ExoPlayer 的加载/解码流水线更激进，且支持精确 seek 与倍速。
 *
 * 控件只有一套且常驻底部：进度条行 + 操作按钮行 + 书签芯片 + 文件名。
 * 点击视频画面本身即播放/暂停（播放结束后点击从 0 重播）。
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerDialog(
    item: VideoRepository.Item,
    uri: Uri,
    onDismiss: () -> Unit,
    onShare: () -> Unit
) {
    val context = LocalContext.current

    var isPlaying by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var speed by remember { mutableFloatStateOf(1f) }

    // 拖动中：Slider 自己走，不让 ticker 把手指按住的位置刷回去
    var dragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(0L) }

    val exoPlayer = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = true
            prepare()
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        ended = false
                        durationMs = exoPlayer.duration.coerceAtLeast(0L)
                    }

                    Player.STATE_ENDED -> {
                        ended = true
                        isPlaying = false
                        positionMs = exoPlayer.duration.coerceAtLeast(0L)
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            // 严格释放：不留后台解码线程与音频焦点
            exoPlayer.release()
        }
    }

    // 播放进度轮询：200ms 一次足够顺滑，又不至于每帧都重排
    LaunchedEffect(exoPlayer) {
        while (true) {
            if (!dragging) {
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                val d = exoPlayer.duration
                if (d > 0L && d != durationMs) durationMs = d
            }
            delay(200)
        }
    }

    fun seekTo(targetMs: Long) {
        val upper = if (durationMs > 0L) durationMs else Long.MAX_VALUE
        val target = targetMs.coerceIn(0L, upper)
        exoPlayer.seekTo(target)
        positionMs = target
        if (target < upper) ended = false
    }

    fun togglePlay() {
        if (ended || exoPlayer.playbackState == Player.STATE_ENDED) {
            // 播放结束后点击 = 从头重播
            exoPlayer.seekTo(0L)
            positionMs = 0L
            ended = false
            exoPlayer.play()
        } else if (exoPlayer.isPlaying) {
            exoPlayer.pause()
        } else {
            exoPlayer.play()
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

            // 播放区：全宽贴边，占满标题栏与控制栏之间的全部空间
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(Color.Black)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            // 控制条由 Compose 统一绘制，PlayerView 自己的那套全部关掉
                            useController = false
                            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            setShutterBackgroundColor(android.graphics.Color.BLACK)
                            player = exoPlayer
                        }
                    },
                    update = { view -> view.player = exoPlayer }
                )
                // 点击画面切换播放/暂停（盖在 PlayerView 上，避免与 View 的触摸分发抢事件）
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(exoPlayer) {
                            detectTapGestures { togglePlay() }
                        }
                )
            }

            // ---------- 唯一一套常驻控制栏 ----------
            Column(Modifier.padding(horizontal = 16.dp)) {
                Spacer(Modifier.height(8.dp))

                // 进度条行：当前时间 + 可拖动进度 + 总时长
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatClock(if (dragging) dragPositionMs else positionMs),
                        color = Color(0xFF9BA6B5),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Slider(
                        value = (if (dragging) dragPositionMs else positionMs)
                            .toFloat()
                            .coerceIn(0f, max(1f, durationMs.toFloat())),
                        onValueChange = { value ->
                            dragging = true
                            dragPositionMs = value.toLong()
                        },
                        onValueChangeFinished = {
                            seekTo(dragPositionMs)
                            dragging = false
                        },
                        valueRange = 0f..max(1f, durationMs.toFloat()),
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                    )
                    Text(
                        formatClock(durationMs),
                        color = Color(0xFF9BA6B5),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                Spacer(Modifier.height(4.dp))

                // 操作按钮行：三键严格居中，倍速胶囊固定靠右。
                // 外层 Column 已有 16dp 内边距，这里不再叠加，否则两侧会变成 32dp。
                Box(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { seekTo(positionMs - SEEK_STEP_MS) }) {
                            Icon(
                                Icons.Filled.FastRewind,
                                contentDescription = "后退 3 秒",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Surface(
                            color = TechBlue,
                            shape = CircleShape,
                            modifier = Modifier
                                .size(56.dp)
                                .clickable { togglePlay() }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Filled.Pause
                                    else Icons.Filled.PlayArrow,
                                    contentDescription = if (isPlaying) "暂停" else "播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                        }
                        IconButton(onClick = { seekTo(positionMs + SEEK_STEP_MS) }) {
                            Icon(
                                Icons.Filled.FastForward,
                                contentDescription = "前进 3 秒",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                    Surface(
                        color = Color(0xFF1E2530),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .clickable {
                                val index = SPEED_STEPS.indexOf(speed).let { if (it < 0) 0 else it }
                                speed = SPEED_STEPS[(index + 1) % SPEED_STEPS.size]
                                exoPlayer.setPlaybackSpeed(speed)
                            }
                    ) {
                        Text(
                            text = formatSpeed(speed),
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }

                if (item.record.bookmarks.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("异常书签", color = WarnAmber, fontSize = 13.sp)
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item.record.bookmarks.forEach { bookmark ->
                            AssistChip(
                                onClick = {
                                    seekTo(bookmark.offsetSec * 1000L)
                                    exoPlayer.play()
                                },
                                label = { Text("${bookmark.offsetSec}s ${bookmark.label}") }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))
                Text(
                    "文件：${item.videoFile.name}",
                    color = Color(0xFF5A6472),
                    fontSize = 11.sp
                )
                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

/** 毫秒 → mm:ss */
private fun formatClock(ms: Long): String {
    val safe = if (ms > 0L) ms else 0L
    val totalSec = safe / 1000
    return "%02d:%02d".format(totalSec / 60, totalSec % 60)
}

/** 倍速文案：1.0x / 1.5x / 2.0x */
private fun formatSpeed(speed: Float): String = "%.1fx".format(speed)
