package app.gamanga.desktop.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.floor

/**
 * 匀速旋转的加载弧线。
 *
 * 替代 [androidx.compose.material3.CircularProgressIndicator]：后者的
 * indeterminate 动画是分段变速的，在主线程繁忙（滚动+解码同时进行）时
 * 会呈现「转得很奇怪」的卡顿跳跃感（用户实测反馈）。这里用 Canvas 画
 * 一条 270° 圆头弧线，LinearEasing 匀速旋转，帧率掉时也只是变慢不会跳。
 */
@Composable
fun LoadingArc(
    modifier: Modifier = Modifier,
    size: Dp = 28.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = 3.dp,
) {
    val transition = rememberInfiniteTransition(label = "loading-arc")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
        label = "angle"
    )
    Canvas(modifier.size(size)) {
        val stroke = strokeWidth.toPx()
        // **必须按短边画圆**（实测圆形」）：
        // Canvas 的实际尺寸受父约束支配——调用方带 fillMaxWidth / 放在 Row 里被
        // 拉伸时，width ≠ height，直接拿 this.size 画弧就成了椭圆。取短边 + 居中，
        // 无论外面给什么约束都是正圆。
        val diameter = minOf(this.size.width, this.size.height)
        if (diameter <= stroke) return@Canvas
        val inset = stroke / 2f
        val left = (this.size.width - diameter) / 2f + inset
        val top = (this.size.height - diameter) / 2f + inset
        drawArc(
            color = color,
            startAngle = angle,
            sweepAngle = 270f,
            useCenter = false,
            topLeft = Offset(left, top),
            size = Size(diameter - stroke, diameter - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
    }
}

private val SmoothArcEasing = CubicBezierEasing(0.4f, 0.0f, 0.2f, 1.0f)

/**
 * 追尾式不封闭加载圈：前端先柔和加速伸出，后端略延迟再顺滑追上，周期衔接无跳变。
 */
@Composable
fun SmoothLoadingArc(
    modifier: Modifier = Modifier,
    size: Dp = 20.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = 2.dp,
) {
    val transition = rememberInfiniteTransition(label = "smooth-loading-arc")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 4f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 5000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    Canvas(modifier.size(size)) {
        val stroke = strokeWidth.toPx()
        val diameter = minOf(this.size.width, this.size.height)
        if (diameter <= stroke) return@Canvas
        val cycleIndex = floor(phase).toInt().coerceIn(0, 3)
        val t = (phase - cycleIndex).coerceIn(0f, 1f)
        val head = SmoothArcEasing.transform((t / 0.68f).coerceIn(0f, 1f))
        val tail = SmoothArcEasing.transform(((t - 0.28f) / 0.72f).coerceIn(0f, 1f))
        val baseSpin = phase * 90f
        val stepOffset = cycleIndex * 270f
        val startAngle = (baseSpin + stepOffset + tail * 270f - 90f) % 360f
        val sweepAngle = 20f + (head - tail).coerceAtLeast(0f) * 270f
        val inset = stroke / 2f
        val left = (this.size.width - diameter) / 2f + inset
        val top = (this.size.height - diameter) / 2f + inset
        drawArc(
            color = color,
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = Offset(left, top),
            size = Size(diameter - stroke, diameter - stroke),
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}
