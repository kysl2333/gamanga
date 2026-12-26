package app.gamanga.desktop.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.delay
import kotlin.math.floor

private const val SPINNER_FRAME_MS = 42L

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
    color: Color = Tokens.Color.Indicator,
    strokeWidth: Dp = 3.dp,
) {
    val reduceMotion = LocalReduceMotion.current
    var angle by remember { mutableFloatStateOf(0f) }
    // CONSTRAINT: 限帧至约 24fps 并响应减弱动效；无上限 infiniteTransition 会在高刷屏上逼迫透明窗口每帧全窗重绘并推高 GPU 占用。
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val stepDeg = 360f * (SPINNER_FRAME_MS / 900f)
        while (true) {
            delay(SPINNER_FRAME_MS)
            angle = (angle + stepDeg) % 360f
        }
    }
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
    color: Color = Tokens.Color.Indicator,
    strokeWidth: Dp = 2.dp,
) {
    val reduceMotion = LocalReduceMotion.current
    var phase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val stepPhase = 4f * (SPINNER_FRAME_MS / 5000f)
        while (true) {
            delay(SPINNER_FRAME_MS)
            phase = (phase + stepPhase) % 4f
        }
    }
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

/**
 * 阅读器漫画页专用双层精致加载环：极淡底轨 + 主题色追尾弧与渐隐尾迹，保持低帧率与减弱动效兼容。
 */
@Composable
fun ReaderPageLoadingIndicator(
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    color: Color = Tokens.Color.Indicator,
    trackColor: Color = Tokens.Color.BorderHairline,
    strokeWidth: Dp = 2.6.dp,
) {
    val reduceMotion = LocalReduceMotion.current
    var phase by remember { mutableFloatStateOf(0f) }
    // CONSTRAINT: Throttle animation updates to ~24fps to avoid excessive GPU repaints on low-end GPUs.
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val stepPhase = 4f * (SPINNER_FRAME_MS / 4600f)
        while (true) {
            delay(SPINNER_FRAME_MS)
            phase = (phase + stepPhase) % 4f
        }
    }
    Canvas(modifier.size(size)) {
        val stroke = strokeWidth.toPx()
        val diameter = minOf(this.size.width, this.size.height)
        if (diameter <= stroke) return@Canvas
        val inset = stroke / 2f
        val left = (this.size.width - diameter) / 2f + inset
        val top = (this.size.height - diameter) / 2f + inset
        val arcSize = Size(diameter - stroke, diameter - stroke)
        val topLeft = Offset(left, top)
        drawArc(
            color = trackColor.copy(alpha = 0.55f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = stroke * 0.85f, cap = StrokeCap.Round),
        )
        if (reduceMotion) {
            drawArc(
                color = color.copy(alpha = 0.85f),
                startAngle = -90f,
                sweepAngle = 120f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            return@Canvas
        }
        val cycleIndex = floor(phase).toInt().coerceIn(0, 3)
        val t = (phase - cycleIndex).coerceIn(0f, 1f)
        val head = SmoothArcEasing.transform((t / 0.66f).coerceIn(0f, 1f))
        val tail = SmoothArcEasing.transform(((t - 0.26f) / 0.74f).coerceIn(0f, 1f))
        val baseSpin = phase * 90f
        val stepOffset = cycleIndex * 270f
        val startAngle = (baseSpin + stepOffset + tail * 270f - 90f) % 360f
        val sweepAngle = 24f + (head - tail).coerceAtLeast(0f) * 230f
        // 尾迹层 + 主弧层，形成柔和渐隐追尾感而不依赖昂贵的 SweepGradient shader 每帧重建
        drawArc(
            color = color.copy(alpha = 0.28f),
            startAngle = (startAngle - sweepAngle * 0.35f),
            sweepAngle = sweepAngle * 0.55f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = stroke * 0.9f, cap = StrokeCap.Round),
        )
        drawArc(
            color = color,
            startAngle = startAngle,
            sweepAngle = sweepAngle,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}
