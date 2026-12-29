package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import app.gamanga.desktop.model.ReaderRightClickAction
import app.gamanga.desktop.model.ReaderSettings
import kotlin.math.abs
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
import androidx.compose.ui.input.pointer.PointerEventType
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
 * 全模式鼠标右键手势宿主：
 * - [ReaderRightClickAction.MAGNIFIER]：仅在按住右键时录制当前画面图层并绘制 2.2× 放大镜，常态零离屏开销。
 * - [ReaderRightClickAction.DRAG_ZOOM]：按住右键上移放大、下移缩小，并以按下右键时的位置作为缩放锚点。
 * - [ReaderRightClickAction.OFF]：不拦截右键事件。
 */
@Composable
internal fun ReaderMagnifierHost(
    enabled: Boolean = true,
    action: ReaderRightClickAction = ReaderRightClickAction.MAGNIFIER,
    onSecondaryPress: () -> Unit = {},
    onDragZoomStart: () -> Unit = {},
    onDragZoomStepAt: (delta: Float, anchor: Offset) -> Unit = { _, _ -> },
    onDragZoomEnd: () -> Unit = {},
    zoom: Float = 2.2f,
    lensDiameter: Dp = 220.dp,
    backdropColor: Color = Color(0xFF141416),
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var pointerPos by remember(enabled, action) { mutableStateOf<Offset?>(null) }
    var dragZoomPos by remember(enabled, action) { mutableStateOf<Offset?>(null) }
    val latestOnSecondaryPress by rememberUpdatedState(onSecondaryPress)
    val latestOnDragZoomStart by rememberUpdatedState(onDragZoomStart)
    val latestOnDragZoom by rememberUpdatedState(onDragZoomStepAt)
    val latestOnDragZoomEnd by rememberUpdatedState(onDragZoomEnd)
    val layer = rememberGraphicsLayer()
    val lensPath = remember { Path() }
    val density = LocalDensity.current
    val borderStroke = remember(density) { Stroke(width = with(density) { 1.8.dp.toPx() }) }
    val dragRingStroke = remember(density) { Stroke(width = with(density) { 1.5.dp.toPx() }) }

    Box(
        modifier
            .pointerInput(enabled, action) {
                if (!enabled || action == ReaderRightClickAction.OFF) return@pointerInput
                var lastDragY: Float? = null
                var dragAnchorPos: Offset? = null
                var dragZoomActive = false
                try {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull() ?: continue
                            val secondaryOnly = event.buttons.isSecondaryPressed && !event.buttons.isPrimaryPressed
                            when (action) {
                                ReaderRightClickAction.MAGNIFIER -> {
                                    if (secondaryOnly) {
                                        if (event.type == PointerEventType.Press) {
                                            latestOnSecondaryPress()
                                        }
                                        pointerPos = change.position
                                        event.changes.forEach { it.consume() }
                                    } else if (pointerPos != null) {
                                        pointerPos = null
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                                ReaderRightClickAction.DRAG_ZOOM -> {
                                    if (secondaryOnly) {
                                        if (event.type == PointerEventType.Press || event.type == PointerEventType.Move) {
                                            if (event.type == PointerEventType.Press) {
                                                latestOnSecondaryPress()
                                            }
                                            val prevY = lastDragY
                                            val cur = change.position
                                            // CONSTRAINT: 锁定右键按下时的初始位置作为本次缩放锚点，
                                            // 避免向上拖拽放大时锚点随光标上移把画幅顶部不断向下顶出视口。
                                            val anchor = dragAnchorPos ?: cur.also {
                                                dragAnchorPos = it
                                                dragZoomPos = it
                                            }
                                            if (prevY == null) {
                                                lastDragY = cur.y
                                            } else if (event.type == PointerEventType.Move) {
                                                val dy = prevY - cur.y
                                                if (abs(dy) > 0.5f) {
                                                    if (!dragZoomActive) {
                                                        dragZoomActive = true
                                                        latestOnDragZoomStart()
                                                    }
                                                    lastDragY = cur.y
                                                    val delta = (dy / 45f) * ReaderSettings.ZOOM_STEP
                                                    latestOnDragZoom(delta, anchor)
                                                }
                                            }
                                            event.changes.forEach { it.consume() }
                                        }
                                    } else if (event.buttons.isSecondaryPressed) {
                                        // CONSTRAINT: 右键按住期间叠加左键仅暂停缩放并清零纵向采样点，
                                        // 不清空已锁定的 dragAnchorPos，防止松开左键后锚点中途跳变。
                                        lastDragY = null
                                    } else if (lastDragY != null || dragAnchorPos != null || dragZoomPos != null) {
                                        lastDragY = null
                                        dragAnchorPos = null
                                        dragZoomPos = null
                                        if (dragZoomActive) {
                                            dragZoomActive = false
                                            latestOnDragZoomEnd()
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                                ReaderRightClickAction.OFF -> Unit
                            }
                        }
                    }
                } finally {
                    if (dragZoomActive) {
                        dragZoomActive = false
                        dragZoomPos = null
                        latestOnDragZoomEnd()
                    }
                }
            }
            .drawWithContent {
                val dragPtr = if (enabled && action == ReaderRightClickAction.DRAG_ZOOM) dragZoomPos else null
                if (dragPtr != null) {
                    drawContent()
                    drawCircle(
                        color = Color(0x40000000),
                        radius = 12.dp.toPx(),
                        center = dragPtr,
                    )
                    drawCircle(
                        color = Color(0xE6FFFFFF),
                        radius = 12.dp.toPx(),
                        center = dragPtr,
                        style = dragRingStroke,
                    )
                    drawCircle(
                        color = Color(0xFF10B981),
                        radius = 2.5.dp.toPx(),
                        center = dragPtr,
                    )
                    return@drawWithContent
                }
                val ptr = if (enabled && action == ReaderRightClickAction.MAGNIFIER) pointerPos else null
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
