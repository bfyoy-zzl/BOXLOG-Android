package com.boxlog.app.ui.workbench

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** 对焦框边长 */
private val FocusFrameSize = 64.dp

/** 普通点击对焦框的停留时间 */
private const val TAP_HOLD_MS = 1_200L

/** 锁焦提示停留时间（之后淡化成低透明度细框，不再挡画面） */
private const val LOCK_HOLD_MS = 2_000L

private const val LOCK_IDLE_ALPHA = 0.45f

private val FocusGreen = Color(0xFF22C55E)
private val LockAmber = Color(0xFFFFB300)

/**
 * 预览区「点击对焦」层：负责点击命中、坐标归一化与对焦框动画。
 *
 * 只做展示与手势，真正的对焦由调用方通过 [onTap] 交给录制器执行；
 * [onTap] 返回 false（相机未启动）时不画对焦框，避免"画了框却没对焦"。
 * 伪息屏时由上层遮罩拦下点击，这里额外用 [enabled] 兜一层，
 * 避免"唤醒的同时又对了一次焦"。
 */
@Composable
fun CameraFocusLayer(
    locked: Boolean,
    enabled: Boolean,
    onTap: (normX: Float, normY: Float) -> Boolean,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val currentOnTap by rememberUpdatedState(onTap)
    val currentLocked by rememberUpdatedState(locked)

    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var lastTapPx by remember { mutableStateOf<Offset?>(null) }
    var tapSeq by remember { mutableIntStateOf(0) }

    val framePx = with(density) { FocusFrameSize.toPx() }
    val halfPx = framePx / 2f

    Box(
        modifier = modifier
            .onSizeChanged { boxSize = it }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset ->
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    if (w <= 0f || h <= 0f) return@detectTapGestures
                    // 相机没启动时不下发、也不画框
                    if (!currentOnTap(offset.x / w, offset.y / h)) return@detectTapGestures
                    lastTapPx = offset
                    // 锁焦状态下点击是"把锁定点挪过去"，不再闪绿框
                    if (!currentLocked) tapSeq += 1
                }
            }
    ) {
        // 普通点击：绿色方框，缩放收敛后停 1.2 秒淡出
        if (!locked) {
            val seq = tapSeq
            val point = lastTapPx
            if (seq > 0 && point != null) {
                val frameScale = remember(seq) { Animatable(1.45f) }
                val frameAlpha = remember(seq) { Animatable(1f) }
                LaunchedEffect(seq) {
                    frameScale.snapTo(1.45f)
                    frameAlpha.snapTo(1f)
                    frameScale.animateTo(1f, tween(durationMillis = 170))
                    delay(TAP_HOLD_MS)
                    frameAlpha.animateTo(0f, tween(durationMillis = 240))
                    if (tapSeq == seq) tapSeq = 0
                }
                FocusFrame(
                    color = FocusGreen,
                    alphaValue = frameAlpha.value,
                    frameScale = frameScale.value,
                    modifier = Modifier.offset {
                        IntOffset(
                            (point.x - halfPx).roundToInt(),
                            (point.y - halfPx).roundToInt()
                        )
                    }
                )
            }
        }

        // 定焦锁定：琥珀色方框停在最后对焦点（没点过就画面正中），2 秒后淡化为细框
        if (locked) {
            val center = if (boxSize.width > 0 && boxSize.height > 0) {
                Offset(boxSize.width / 2f, boxSize.height / 2f)
            } else {
                Offset.Zero
            }
            val point = lastTapPx ?: center
            val lockAlpha = remember { Animatable(1f) }
            val labelAlpha = remember { Animatable(1f) }
            LaunchedEffect(point) {
                lockAlpha.snapTo(1f)
                labelAlpha.snapTo(1f)
                delay(LOCK_HOLD_MS)
                labelAlpha.animateTo(0f, tween(durationMillis = 400))
                lockAlpha.animateTo(LOCK_IDLE_ALPHA, tween(durationMillis = 400))
            }
            FocusFrame(
                color = LockAmber,
                alphaValue = lockAlpha.value,
                frameScale = 1f,
                modifier = Modifier.offset {
                    IntOffset(
                        (point.x - halfPx).roundToInt(),
                        (point.y - halfPx).roundToInt()
                    )
                }
            )
            if (labelAlpha.value > 0.01f) {
                Text(
                    text = "已锁焦",
                    color = LockAmber.copy(alpha = labelAlpha.value),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .width(80.dp)
                        .offset {
                            IntOffset(
                                (point.x - 40.dp.toPx()).roundToInt(),
                                (point.y + halfPx + 8.dp.toPx()).roundToInt()
                            )
                        }
                )
            }
        }
    }
}

/** 四角缺口对焦框：只有四个 L 形角线，不遮挡画面中心 */
@Composable
private fun FocusFrame(
    color: Color,
    alphaValue: Float,
    frameScale: Float,
    modifier: Modifier = Modifier
) {
    Canvas(
        modifier = modifier
            .size(FocusFrameSize)
            .graphicsLayer {
                scaleX = frameScale
                scaleY = frameScale
                alpha = alphaValue
            }
    ) {
        val side = size.minDimension
        val arm = side * 0.26f
        val stroke = 2.5.dp.toPx()
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
            drawLine(
                color = color,
                start = Offset(x1, y1),
                end = Offset(x2, y2),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
        // 左上
        line(0f, 0f, arm, 0f)
        line(0f, 0f, 0f, arm)
        // 右上
        line(side - arm, 0f, side, 0f)
        line(side, 0f, side, arm)
        // 左下
        line(0f, side - arm, 0f, side)
        line(0f, side, arm, side)
        // 右下
        line(side - arm, side, side, side)
        line(side, side - arm, side, side)
    }
}
