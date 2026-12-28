package app.gamanga.desktop.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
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
    val angle = remember { mutableFloatStateOf(0f) }
    // CONSTRAINT: 限帧至约 24fps 并响应减弱动效；无上限 infiniteTransition 会在高刷屏上逼迫透明窗口每帧全窗重绘并推高 GPU 占用。
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val stepDeg = 360f * (SPINNER_FRAME_MS / 900f)
        while (true) {
            delay(SPINNER_FRAME_MS)
            angle.floatValue = (angle.floatValue + stepDeg) % 360f
        }
    }
    Spacer(
        modifier.size(size).drawWithCache {
            val stroke = strokeWidth.toPx()
            // CONSTRAINT: 按短边居中画圆，避免受非正方形约束拉伸为椭圆。
            val diameter = minOf(this.size.width, this.size.height)
            val valid = diameter > stroke
            val inset = stroke / 2f
            val topLeft = Offset((this.size.width - diameter) / 2f + inset, (this.size.height - diameter) / 2f + inset)
            val arcSize = Size((diameter - stroke).coerceAtLeast(0f), (diameter - stroke).coerceAtLeast(0f))
            val strokeStyle = Stroke(width = stroke, cap = StrokeCap.Round)
            onDrawBehind {
                if (!valid) return@onDrawBehind
                drawArc(
                    color = color,
                    startAngle = angle.floatValue,
                    sweepAngle = 270f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = strokeStyle,
                )
            }
        },
    )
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
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val stepPhase = 4f * (SPINNER_FRAME_MS / 5000f)
        while (true) {
            delay(SPINNER_FRAME_MS)
            phase.floatValue = (phase.floatValue + stepPhase) % 4f
        }
    }
    Spacer(
        modifier.size(size).drawWithCache {
            val stroke = strokeWidth.toPx()
            val diameter = minOf(this.size.width, this.size.height)
            val valid = diameter > stroke
            val inset = stroke / 2f
            val topLeft = Offset((this.size.width - diameter) / 2f + inset, (this.size.height - diameter) / 2f + inset)
            val arcSize = Size((diameter - stroke).coerceAtLeast(0f), (diameter - stroke).coerceAtLeast(0f))
            val strokeStyle = Stroke(width = stroke, cap = StrokeCap.Round)
            onDrawBehind {
                if (!valid) return@onDrawBehind
                val p = phase.floatValue
                val cycleIndex = floor(p).toInt().coerceIn(0, 3)
                val t = (p - cycleIndex).coerceIn(0f, 1f)
                val head = SmoothArcEasing.transform((t / 0.68f).coerceIn(0f, 1f))
                val tail = SmoothArcEasing.transform(((t - 0.28f) / 0.72f).coerceIn(0f, 1f))
                val baseSpin = p * 90f
                val stepOffset = cycleIndex * 270f
                val startAngle = (baseSpin + stepOffset + tail * 270f - 90f) % 360f
                val sweepAngle = 20f + (head - tail).coerceAtLeast(0f) * 270f
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = sweepAngle,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = strokeStyle,
                )
            }
        },
    )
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
    val phase = remember { mutableFloatStateOf(0f) }
    // CONSTRAINT: Throttle animation updates to ~24fps to avoid excessive GPU repaints on low-end GPUs.
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) return@LaunchedEffect
        val stepPhase = 4f * (SPINNER_FRAME_MS / 4600f)
        while (true) {
            delay(SPINNER_FRAME_MS)
            phase.floatValue = (phase.floatValue + stepPhase) % 4f
        }
    }
    Spacer(
        modifier.size(size).drawWithCache {
            val stroke = strokeWidth.toPx()
            val diameter = minOf(this.size.width, this.size.height)
            val valid = diameter > stroke
            val inset = stroke / 2f
            val topLeft = Offset((this.size.width - diameter) / 2f + inset, (this.size.height - diameter) / 2f + inset)
            val arcSize = Size((diameter - stroke).coerceAtLeast(0f), (diameter - stroke).coerceAtLeast(0f))
            val trackPaintColor = trackColor.copy(alpha = 0.55f)
            val reducedColor = color.copy(alpha = 0.85f)
            val trailColor = color.copy(alpha = 0.28f)
            val trackStroke = Stroke(width = stroke * 0.85f, cap = StrokeCap.Round)
            val trailStroke = Stroke(width = stroke * 0.9f, cap = StrokeCap.Round)
            val mainStroke = Stroke(width = stroke, cap = StrokeCap.Round)
            onDrawBehind {
                if (!valid) return@onDrawBehind
                drawArc(
                    color = trackPaintColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = trackStroke,
                )
                if (reduceMotion) {
                    drawArc(
                        color = reducedColor,
                        startAngle = -90f,
                        sweepAngle = 120f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = mainStroke,
                    )
                    return@onDrawBehind
                }
                val p = phase.floatValue
                val cycleIndex = floor(p).toInt().coerceIn(0, 3)
                val t = (p - cycleIndex).coerceIn(0f, 1f)
                val head = SmoothArcEasing.transform((t / 0.66f).coerceIn(0f, 1f))
                val tail = SmoothArcEasing.transform(((t - 0.26f) / 0.74f).coerceIn(0f, 1f))
                val baseSpin = p * 90f
                val stepOffset = cycleIndex * 270f
                val startAngle = (baseSpin + stepOffset + tail * 270f - 90f) % 360f
                val sweepAngle = 24f + (head - tail).coerceAtLeast(0f) * 230f
                drawArc(
                    color = trailColor,
                    startAngle = (startAngle - sweepAngle * 0.35f),
                    sweepAngle = sweepAngle * 0.55f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = trailStroke,
                )
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = sweepAngle,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = mainStroke,
                )
            }
        },
    )
}
