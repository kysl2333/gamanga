package app.gamanga.desktop.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.shell.FavoriteActiveTint
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlin.math.roundToInt

internal sealed interface ShelfDropTarget {
    data class Category(val categoryId: String, val label: String) : ShelfDropTarget
    data object FavoriteDock : ShelfDropTarget
}

internal data class ShelfDragPayload(
    val mangaId: String,
    val title: String,
    val coverUri: String?,
    val source: SourceId,
    val coverColorArgb: Long,
    val isFavorite: Boolean,
)

internal fun shouldStartShelfDrag(delta: Offset, thresholdPx: Float): Boolean =
    delta.getDistance() >= thresholdPx

internal fun resolveShelfDropTarget(
    pointerInRoot: Offset,
    targets: Map<ShelfDropTarget, Rect>,
    expandPx: Float = 10f,
    currentHovered: ShelfDropTarget? = null,
    hysteresisPx: Float = 14f,
): ShelfDropTarget? {
    val pad = expandPx.coerceAtLeast(0f)
    val extraPad = hysteresisPx.coerceAtLeast(0f)
    var bestTarget: ShelfDropTarget? = null
    var bestDistSq = Float.POSITIVE_INFINITY
    for ((target, bounds) in targets) {
        if (bounds.width <= 0f || bounds.height <= 0f) continue
        val effectivePad = if (target == currentHovered) pad + extraPad else pad
        if (pointerInRoot.x < bounds.left - effectivePad || pointerInRoot.x > bounds.right + effectivePad ||
            pointerInRoot.y < bounds.top - effectivePad || pointerInRoot.y > bounds.bottom + effectivePad
        ) {
            continue
        }
        val dx = pointerInRoot.x - bounds.center.x
        val dy = pointerInRoot.y - bounds.center.y
        val distSq = dx * dx + dy * dy
        if (distSq < bestDistSq) {
            bestDistSq = distSq
            bestTarget = target
        }
    }
    return bestTarget
}

internal class ShelfDragDropController {
    var activeDrag by mutableStateOf<ShelfDragPayload?>(null)
        private set
    var pointerInRoot by mutableStateOf(Offset.Zero)
        private set
    var hoveredTarget by mutableStateOf<ShelfDropTarget?>(null)
        private set

    private val targets = LinkedHashMap<ShelfDropTarget, Rect>()

    val isDragging: Boolean
        get() = activeDrag != null

    fun registerTarget(target: ShelfDropTarget, boundsInRoot: Rect) {
        if (boundsInRoot.width <= 0f || boundsInRoot.height <= 0f) {
            targets.remove(target)
            if (hoveredTarget == target) {
                hoveredTarget = null
            }
            return
        }
        targets[target] = boundsInRoot
    }

    fun unregisterTarget(target: ShelfDropTarget) {
        targets.remove(target)
        if (hoveredTarget == target) {
            hoveredTarget = null
        }
    }

    fun unregisterAllCategoryTargets() {
        targets.keys.removeAll { it is ShelfDropTarget.Category }
        if (hoveredTarget is ShelfDropTarget.Category) {
            hoveredTarget = null
        }
    }

    fun beginDrag(payload: ShelfDragPayload, startInRoot: Offset) {
        activeDrag = payload
        pointerInRoot = startInRoot
        hoveredTarget = null
    }

    fun updateDrag(positionInRoot: Offset, expandPx: Float) {
        if (activeDrag == null) return
        pointerInRoot = positionInRoot
        hoveredTarget = resolveShelfDropTarget(
            pointerInRoot = positionInRoot,
            targets = targets,
            expandPx = expandPx,
            currentHovered = hoveredTarget,
        )
    }

    fun finishDrag(): Pair<ShelfDragPayload, ShelfDropTarget?>? {
        val payload = activeDrag ?: return null
        val target = hoveredTarget
        activeDrag = null
        hoveredTarget = null
        pointerInRoot = Offset.Zero
        return payload to target
    }

    fun cancelDrag() {
        activeDrag = null
        hoveredTarget = null
        pointerInRoot = Offset.Zero
    }
}

internal val LocalShelfDragDrop = staticCompositionLocalOf<ShelfDragDropController?> { null }

@Composable
internal fun ShelfDragGhostOverlay(controller: ShelfDragDropController) {
    val payload = controller.activeDrag ?: return
    val hoveredTarget = controller.hoveredTarget
    val pointer = controller.pointerInRoot
    val density = LocalDensity.current
    val reduced = LocalReduceMotion.current
    var ghostSize by remember { mutableStateOf(IntSize.Zero) }

    // CONSTRAINT: 浮层绝不挂载任何 clickable/pointerInput，避免拦截拖拽释放事件；
    // 固定 148dp 宽度避免气泡文案在作品名与「松手收藏 / 放入分类」间切换时引起水平坐标跳动。
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val maxW = constraints.maxWidth.toFloat()
        val maxH = constraints.maxHeight.toFloat()
        val marginPx = with(density) { 8.dp.toPx() }
        val fixedW = with(density) { 148.dp.toPx() }
        val fallbackH = with(density) { 126.dp.toPx() }
        val anchorY = with(density) { 28.dp.toPx() }
        val ghostW = fixedW
        val ghostH = if (ghostSize.height > 0) ghostSize.height.toFloat() else fallbackH
        val maxX = (maxW - ghostW - marginPx).coerceAtLeast(marginPx)
        val maxY = (maxH - ghostH - marginPx).coerceAtLeast(marginPx)
        val x = (pointer.x - ghostW / 2f).coerceIn(marginPx, maxX).roundToInt()
        val y = (pointer.y - anchorY).coerceIn(marginPx, maxY).roundToInt()

        val cardShape = RoundedCornerShape(Tokens.Radius.Card)
        val cardBorderColorState = rememberPacedColorState(
            targetValue = when (hoveredTarget) {
                is ShelfDropTarget.Category -> Tokens.Color.Accent
                ShelfDropTarget.FavoriteDock -> FavoriteActiveTint
                null -> Tokens.Color.BorderHairline
            },
            durationMs = 120,
            reduced = reduced,
        )

        Column(
            modifier = Modifier
                .offset { IntOffset(x, y) }
                .width(148.dp)
                .onSizeChanged { ghostSize = it },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier
                    .size(width = 72.dp, height = 96.dp)
                    .softDropShadow(
                        elevation = Tokens.Elevation.Overlay,
                        cornerRadius = Tokens.Radius.Card,
                        color = Color(0x28000000),
                    )
                    .clip(cardShape)
                    .background(Color(payload.coverColorArgb))
                    .drawWithContent {
                        drawContent()
                        val strokePx = 1.5.dp.toPx()
                        val half = strokePx / 2f
                        val r = (Tokens.Radius.Card.toPx() - half).coerceAtLeast(0f)
                        drawRoundRect(
                            color = cardBorderColorState.value,
                            topLeft = Offset(half, half),
                            size = Size(size.width - strokePx, size.height - strokePx),
                            cornerRadius = CornerRadius(r, r),
                            style = Stroke(width = strokePx),
                        )
                    },
            ) {
                val uri = payload.coverUri
                if (uri != null) {
                    RemoteImage(
                        url = uri,
                        contentDescription = payload.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                        mediaAccess = CoverCache.mediaAccessFor(uri, payload.source),
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            val pillShape = RoundedCornerShape(Tokens.Radius.Capsule)
            val pillBgState = rememberPacedColorState(
                targetValue = when (hoveredTarget) {
                    is ShelfDropTarget.Category -> Tokens.Color.Accent
                    ShelfDropTarget.FavoriteDock -> FavoriteActiveTint
                    null -> Tokens.Color.BgElevatedSolid
                },
                durationMs = 120,
                reduced = reduced,
            )
            val pillTextColor by rememberPacedColorState(
                targetValue = when (hoveredTarget) {
                    is ShelfDropTarget.Category -> Tokens.Color.OnAccent
                    ShelfDropTarget.FavoriteDock -> Color.White
                    null -> Tokens.Color.TextPrimary
                },
                durationMs = 120,
                reduced = reduced,
            )
            val pillBorderState = rememberPacedColorState(
                targetValue = if (hoveredTarget == null) Tokens.Color.BorderHairline else Tokens.Color.BorderHairline.copy(alpha = 0f),
                durationMs = 120,
                reduced = reduced,
            )
            val pillText = when (hoveredTarget) {
                is ShelfDropTarget.Category -> "放入「${hoveredTarget.label}」"
                ShelfDropTarget.FavoriteDock -> if (payload.isFavorite) "已在收藏" else "松手收藏"
                null -> payload.title
            }
            Box(
                Modifier
                    .widthIn(max = 148.dp)
                    .softDropShadow(
                        elevation = Tokens.Elevation.Overlay,
                        cornerRadius = Tokens.Radius.Capsule,
                        color = Color(0x20000000),
                    )
                    .clip(pillShape)
                    .drawBehind { drawRect(pillBgState.value) }
                    .drawWithContent {
                        drawContent()
                        val strokePx = 1.dp.toPx()
                        val half = strokePx / 2f
                        val r = ((size.height / 2f) - half).coerceAtLeast(0f)
                        drawRoundRect(
                            color = pillBorderState.value,
                            topLeft = Offset(half, half),
                            size = Size(size.width - strokePx, size.height - strokePx),
                            cornerRadius = CornerRadius(r, r),
                            style = Stroke(width = strokePx),
                        )
                    }
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                MixText(
                    text = pillText,
                    color = pillTextColor,
                    fontSize = Tokens.Type.Micro.size,
                    style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
