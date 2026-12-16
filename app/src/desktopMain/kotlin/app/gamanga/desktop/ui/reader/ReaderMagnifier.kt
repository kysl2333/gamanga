package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 计算放大镜中心坐标，确保镜片在视口四周不越界裁切；视口过小时居中回退。
 */
internal fun computeMagnifierCenter(
    pointer: Offset,
    viewportWidth: Float,
    viewportHeight: Float,
    lensRadius: Float,
    margin: Float = 12f,
): Offset {
    if (viewportWidth <= 0f || viewportHeight <= 0f) return pointer
    val minX = lensRadius + margin
    val maxX = viewportWidth - lensRadius - margin
    val minY = lensRadius + margin
    val maxY = viewportHeight - lensRadius - margin
    val cx = if (minX > maxX) viewportWidth / 2f else pointer.x.coerceIn(minX, maxX)
    val cy = if (minY > maxY) viewportHeight / 2f else pointer.y.coerceIn(minY, maxY)
    return Offset(cx, cy)
}

/**
 * 全模式局部放大镜宿主：仅在按住鼠标右键时录制当前画面图层并绘制 2.2x 放大镜，常态零离屏开销。
 */
@Composable
internal fun ReaderMagnifierHost(
    enabled: Boolean = true,
    zoom: Float = 2.2f,
    lensDiameter: Dp = 220.dp,
    backdropColor: Color = Color(0xFF141416),
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var pointerPos by remember(enabled) { mutableStateOf<Offset?>(null) }
    val layer = rememberGraphicsLayer()
    val lensPath = remember { Path() }
    val density = LocalDensity.current
    val borderStroke = remember(density) { Stroke(width = with(density) { 1.8.dp.toPx() }) }

    Box(
        modifier
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull() ?: continue
                        if (event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed) {
                            pointerPos = change.position
                            event.changes.forEach { it.consume() }
                        } else if (pointerPos != null) {
                            pointerPos = null
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            }
            .drawWithContent {
                val ptr = if (enabled) pointerPos else null
                if (ptr == null) {
                    drawContent()
                    return@drawWithContent
                }
                layer.record {
                    this@drawWithContent.drawContent()
                }
                drawLayer(layer)

                val radius = lensDiameter.toPx() / 2f
                val center = computeMagnifierCenter(ptr, size.width, size.height, radius)
                val rect = Rect(
                    left = center.x - radius,
                    top = center.y - radius,
                    right = center.x + radius,
                    bottom = center.y + radius,
                )
                val corner = CornerRadius(24.dp.toPx(), 24.dp.toPx())
                lensPath.reset()
                lensPath.addRoundRect(RoundRect(rect, corner))

                // 镜片外柔和暗影
                drawRoundRect(
                    color = Color(0x55000000),
                    topLeft = Offset(rect.left, rect.top + 4.dp.toPx()),
                    size = rect.size,
                    cornerRadius = corner,
                )
                clipPath(lensPath) {
                    drawRect(backdropColor, topLeft = rect.topLeft, size = rect.size)
                    withTransform({
                        translate(left = center.x - ptr.x, top = center.y - ptr.y)
                        scale(scaleX = zoom, scaleY = zoom, pivot = ptr)
                    }) {
                        drawLayer(layer)
                    }
                }
                drawRoundRect(
                    color = Color(0xE6FFFFFF),
                    topLeft = rect.topLeft,
                    size = rect.size,
                    cornerRadius = corner,
                    style = borderStroke,
                )
                drawCircle(
                    color = Color(0x883B82F6),
                    radius = 2.5.dp.toPx(),
                    center = center,
                )
            }
    ) {
        content()
    }
}
