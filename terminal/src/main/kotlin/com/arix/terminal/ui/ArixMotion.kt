package com.arix.terminal.ui

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// ============================================================
// ArixMotion —— 动效令牌 + **抗「动画缩放=0」**的持续型指示器
// ============================================================

/**
 * 一次性转场用的时长/曲线。对齐主 App 的 FAST 档（Telegram 式短促线性，手表上省电又跟手）；
 * 换页那种要走「位移 + 缩放 + 淡出」的组合动作用 PAGE 档（340ms + FastOutSlowIn），
 * 与主 App MainActivity 的换页 transitionSpec 是同一组数。
 */
object ArixMotion {
    const val FAST_MS = 150
    const val PAGE_MS = 340
    const val FADE_MS = 200

    fun <T> fast(easing: Easing = LinearEasing): TweenSpec<T> = tween(FAST_MS, easing = easing)
    fun <T> page(easing: Easing = FastOutSlowInEasing): TweenSpec<T> = tween(PAGE_MS, easing = easing)
    fun <T> fade(): TweenSpec<T> = tween(FADE_MS, easing = LinearEasing)
}

/**
 * 手推帧的循环相位（0f..1f，每 [periodMs] 走一圈）。
 *
 * **为什么不用 infiniteTransition / animate*AsState**：手表上「系统动画缩放 = 0」极其常见
 * （Android 11 的省电模式默认就关，用户自己在开发者选项里关的也不少）。这时 Compose 的
 * tween/infiniteRepeatable 会**直接跳到终值**——转圈指示器变成一个静止的圈，进度条变成一条不动的线，
 * 观感上等于「卡死了」。本项目在唤醒流光那里已经栽过一次。
 *
 * withFrameNanos 是 Choreographer 的原始帧回调，不经动画时长缩放这一层，所以照转不误。
 * 凡是「必须一直动」的东西（转圈、不定长进度条、呼吸、跑马灯）一律走这里。
 */
@Composable
fun rememberFramePhase(periodMs: Int): State<Float> {
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(periodMs) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                if (last != 0L) {
                    val dt = (now - last) / 1_000_000f
                    phase.floatValue = (phase.floatValue + dt / periodMs) % 1f
                }
                last = now
            }
        }
    }
    return phase
}

/**
 * 不定长进度条。替代 M3 的 `LinearProgressIndicator()` 无参重载——那个走 infiniteRepeatable，
 * 动画缩放=0 时是一条死线（见 [rememberFramePhase]）。
 *
 * 画法：一段长度 35% 的亮条在轨道上来回跑，两端用圆头，观感与 M3 的接近。
 */
@Composable
fun ArixLinearIndeterminate(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    height: Dp = 4.dp,
) {
    val phase by rememberFramePhase(1400)
    Canvas(modifier.fillMaxWidth().height(height)) {
        val h = size.height
        val r = h / 2f
        drawRoundRect(
            color = trackColor,
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        val seg = size.width * 0.35f
        // 三角波：0→1→0，让亮条跑到头再原路跑回来，不用做两段式的 M3 双头动画
        val t = if (phase < 0.5f) phase * 2f else (1f - phase) * 2f
        val x = (size.width + seg) * t - seg
        val left = x.coerceAtLeast(0f)
        val right = (x + seg).coerceAtMost(size.width)
        if (right > left) {
            drawRoundRect(
                color = color,
                topLeft = Offset(left, 0f),
                size = Size(right - left, h),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
            )
        }
    }
}

/**
 * 定长进度条。这个不需要帧回调（值本身就在变），但也别用 M3 那个带内置动画的：
 * 缩放=0 时它的补间同样失效，直接按当前值画反而处处一致。
 */
@Composable
fun ArixLinearProgress(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    height: Dp = 4.dp,
) {
    val p = progress.coerceIn(0f, 1f)
    Canvas(modifier.fillMaxWidth().height(height)) {
        val r = size.height / 2f
        drawRoundRect(color = trackColor, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r))
        if (p > 0f) {
            drawRoundRect(
                color = color,
                size = Size(size.width * p, size.height),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
            )
        }
    }
}

/**
 * 转圈指示器。替代 M3 的 `CircularProgressIndicator()`——同样的原因（见 [rememberFramePhase]）。
 * 参考主 App ToolActivityPanel 里 ToolActivityTicker 的那颗，做法一致。
 */
@Composable
fun ArixSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
    strokeWidth: Dp = 2.dp,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val phase by rememberFramePhase(900)
    Canvas(modifier.size(size)) {
        val sw = strokeWidth.toPx()
        val inset = sw / 2f
        drawArc(
            color = color,
            startAngle = phase * 360f,
            sweepAngle = 90f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = Size(this.size.width - sw, this.size.height - sw),
            style = Stroke(width = sw, cap = StrokeCap.Round),
        )
    }
}

/** 一行「转圈 + 说明」，长任务的加载态到处要用。 */
@Composable
fun ArixLoadingDot(modifier: Modifier = Modifier, size: Dp = 14.dp) {
    Box(modifier) { ArixSpinner(size = size, strokeWidth = 2.dp) }
}
