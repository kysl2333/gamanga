package app.gamanga.desktop.ui.shell

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softCircleShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale

/** 收藏爱心激活态统一珊瑚红。 */
internal val FavoriteActiveTint = Color(0xFFE05263)

/** 统一多选状态机（书架 / 收藏 / 浏览历史共用）。 */
@Stable
internal class MultiSelectState {
    var active by mutableStateOf(false)
        private set

    var selectedIds by mutableStateOf<Set<String>>(emptySet())
        private set

    val count: Int
        get() = selectedIds.size

    fun enter(initialId: String? = null) {
        active = true
        selectedIds = if (initialId != null) setOf(initialId) else emptySet()
    }

    fun exit() {
        active = false
        selectedIds = emptySet()
    }

    fun toggleMode() {
        if (active) exit() else enter()
    }

    fun toggle(id: String) {
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }

    fun isAllSelected(allIds: Collection<String>): Boolean =
        allIds.isNotEmpty() && allIds.all { it in selectedIds }

    fun toggleSelectAll(allIds: Collection<String>) {
        selectedIds = if (isAllSelected(allIds)) emptySet() else allIds.toHashSet()
    }

    fun retainValid(validIds: Set<String>) {
        if (selectedIds.isEmpty()) return
        val next = selectedIds.filterTo(HashSet(selectedIds.size)) { it in validIds }
        if (next.size != selectedIds.size) selectedIds = next
    }
}

@Composable
internal fun rememberMultiSelectState(): MultiSelectState = remember { MultiSelectState() }

/** 多选浮层操作项描述。 */
@Immutable
internal data class MultiActionItem(
    val icon: ImageVector,
    val description: String,
    val enabled: Boolean = true,
    val danger: Boolean = false,
    val active: Boolean = false,
    val activeTint: Color? = null,
    val badge: String? = null,
    val onClick: () -> Unit,
)

/** 统一多选浮层操作条（浮于底栏 Dock 之上，共用入场/退场动效与圆钮气泡交互）。 */
@Composable
internal fun MultiSelectActionBar(
    visible: Boolean,
    actions: List<MultiActionItem>,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val appearState = rememberPacedFloatState(
        targetValue = if (visible) 1f else 0f,
        durationMs = 180,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val shown by remember(appearState) { derivedStateOf { appearState.value > 0.01f } }
    if (!visible && !shown) return
    Row(
        modifier
            .graphicsLayer {
                val a = appearState.value
                alpha = a
                translationY = (1f - a) * 8.dp.toPx()
            },
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        actions.forEach { action ->
            RoundAction(
                icon = action.icon,
                description = action.description,
                danger = action.danger,
                enabled = visible && action.enabled,
                active = action.active,
                activeTint = action.activeTint ?: Tokens.Color.AccentText,
                badge = action.badge,
                onClick = action.onClick,
            )
        }
    }
}

/**
 * 按钮上方圆滑水滴小气泡提示（悬停时淡入微抬，底部带平滑圆弧水滴尾尖；
 * 顶部空间不足时自动翻向按钮下方并反转水滴尾尖方向，避免窗口边缘裁剪与遮挡指针）。
 */
@Composable
internal fun TeardropTooltipBubble(
    text: String,
    visible: Boolean,
    gap: Dp = 10.dp,
) {
    val reduced = LocalReduceMotion.current
    val progressState = rememberPacedFloatState(
        targetValue = if (visible) 1f else 0f,
        durationMs = 140,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val shown by remember(progressState) { derivedStateOf { progressState.value > 0.01f } }
    if (!visible && !shown) return
    val density = LocalDensity.current
    val bubbleBg = if (Tokens.Color.IsDark) Tokens.Color.BgSunken else Tokens.Color.BgElevatedSolid
    val pillShape = RoundedCornerShape(999.dp)
    val gapPx = with(density) { gap.roundToPx() }
    val marginPx = with(density) { 8.dp.roundToPx() }
    var placeAbove by remember { mutableStateOf(true) }
    val positionProvider = remember(gapPx, marginPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
                val x = (anchorBounds.left + (anchorBounds.width - popupContentSize.width) / 2)
                    .coerceIn(marginPx, maxX)
                val aboveY = anchorBounds.top - popupContentSize.height - gapPx
                val fitsAbove = aboveY >= marginPx
                if (placeAbove != fitsAbove) placeAbove = fitsAbove
                val y = if (fitsAbove) {
                    aboveY
                } else {
                    (anchorBounds.bottom + gapPx).coerceAtMost(
                        (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx),
                    )
                }
                return IntOffset(x, y)
            }
        }
    }
    val tailPath = remember { Path() }
    Popup(
        popupPositionProvider = positionProvider,
        properties = PopupProperties(focusable = false),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.graphicsLayer {
                val p = progressState.value
                alpha = p
                val shiftDir = if (placeAbove) 1f else -1f
                translationY = (1f - p) * 4.dp.toPx() * shiftDir
                val scale = 0.94f + 0.06f * p
                scaleX = scale
                scaleY = scale
            },
        ) {
            if (!placeAbove) {
                Canvas(Modifier.size(width = 12.dp, height = 5.dp)) {
                    val w = size.width
                    val h = size.height
                    tailPath.reset()
                    tailPath.moveTo(0f, h)
                    tailPath.cubicTo(w * 0.28f, h, w * 0.36f, 0f, w * 0.5f, 0f)
                    tailPath.cubicTo(w * 0.64f, 0f, w * 0.72f, h, w, h)
                    tailPath.close()
                    drawPath(path = tailPath, color = bubbleBg)
                }
            }
            Box(
                Modifier
                    .softDropShadow(
                        elevation = 8.dp,
                        cornerRadius = 999.dp,
                        color = Color(0x22000000),
                    )
                    .clip(pillShape)
                    .background(bubbleBg)
                    .padding(horizontal = 11.dp, vertical = 5.dp),
            ) {
                MixText(
                    text = text,
                    color = Tokens.Color.TextPrimary,
                    style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                )
            }
            if (placeAbove) {
                Canvas(Modifier.size(width = 12.dp, height = 5.dp)) {
                    val w = size.width
                    val h = size.height
                    tailPath.reset()
                    tailPath.moveTo(0f, 0f)
                    tailPath.cubicTo(w * 0.28f, 0f, w * 0.36f, h, w * 0.5f, h)
                    tailPath.cubicTo(w * 0.64f, h, w * 0.72f, 0f, w, 0f)
                    tailPath.close()
                    drawPath(path = tailPath, color = bubbleBg)
                }
            }
        }
    }
}

/**
 * 52dp 圆形浮空按钮（多选操作条唯一实现）：
 * - 悬停轻微放大并弹出顶部圆滑水滴气泡说明；
 * - 按压轻缩，激活态平滑切换图标色并触发弹簧轻弹；
 * - 角标无底色，仅白字配柔影。
 */
@Composable
internal fun RoundAction(
    icon: ImageVector,
    description: String,
    danger: Boolean,
    enabled: Boolean,
    badge: String?,
    onClick: () -> Unit,
    active: Boolean = false,
    activeTint: Color = Tokens.Color.AccentText,
    showTooltip: Boolean = true,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var statePulse by remember { mutableStateOf(0) }
    var initialized by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (initialized) statePulse++ else initialized = true
    }

    val hoverScaleState = rememberPacedFloatState(
        targetValue = if (hovered && enabled && !reduced) 1.05f else 1f,
        durationMs = 140,
        reduced = reduced,
    )
    val iconPulse = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(statePulse, reduced) {
        if (statePulse > 0 && !reduced) {
            iconPulse.snapTo(0.82f)
            iconPulse.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = 0.52f,
                    stiffness = Spring.StiffnessMedium,
                ),
            )
        } else {
            iconPulse.snapTo(1f)
        }
    }
    val bgState = rememberPacedColorState(
        targetValue = when {
            danger -> Tokens.Color.Danger
            hovered && enabled -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = 140,
        reduced = reduced,
    )
    val iconTintState = rememberPacedColorState(
        targetValue = when {
            danger -> Color.White
            !enabled -> Tokens.Color.TextTertiary.copy(alpha = 0.55f)
            active -> activeTint
            hovered -> Tokens.Color.TextPrimary
            else -> Tokens.Color.TextSecondary
        },
        durationMs = 150,
        reduced = reduced,
    )

    Box(
        modifier = Modifier.hoverable(interaction),
        contentAlignment = Alignment.Center,
    ) {
        if (showTooltip && description.isNotBlank()) {
            TeardropTooltipBubble(
                text = description,
                visible = hovered,
            )
        }
        Box(
            Modifier
                .size(52.dp)
                .pressScale(interaction, reduced)
                .graphicsLayer {
                    val s = hoverScaleState.value
                    scaleX = s
                    scaleY = s
                }
                .softCircleShadow(
                    elevation = 6.dp,
                    color = Color(0x26000000),
                )
                .clip(CircleShape)
                .drawBehind { drawRect(bgState.value) }
                .border(1.dp, if (danger) Color.Transparent else Tokens.Color.BorderHairline, CircleShape)
                .clickable(
                    enabled = enabled,
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = iconTintState.value,
                modifier = Modifier
                    .size(21.dp)
                    .graphicsLayer {
                        val s = iconPulse.value
                        scaleX = s
                        scaleY = s
                    },
            )
            if (badge != null) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .graphicsLayer { translationX = 6.dp.toPx(); translationY = (-6).dp.toPx() }
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Color.Transparent)
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(
                        text = badge,
                        color = Color.White,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.copy(weight = FontWeight.SemiBold).toTextStyle()
                            .copy(
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color(0x66000000),
                                    offset = androidx.compose.ui.geometry.Offset(0f, 1f),
                                    blurRadius = 2f,
                                ),
                            ),
                    )
                }
            }
        }
    }
}

/**
 * 顶栏通用圆形图标切换按钮（书架筛选按钮、收藏多选按钮共用）：
 * - 始终保持洁净白底/卡片底与极细边框，不铺淡色激活底块；
 * - 激活态仅改变图标着色并附轻弹反馈，悬停弹出圆滑水滴提示气泡。
 */
@Composable
internal fun ToolbarIconToggleButton(
    icon: ImageVector,
    tooltip: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 34.dp,
    iconSize: Dp = 15.dp,
    showDot: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val pulse = remember { androidx.compose.animation.core.Animatable(1f) }
    var firstRender by remember { mutableStateOf(true) }
    LaunchedEffect(active) {
        if (firstRender) {
            firstRender = false
            return@LaunchedEffect
        }
        if (reduced) {
            pulse.snapTo(1f)
        } else {
            pulse.snapTo(if (active) 1.22f else 0.88f)
            pulse.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            )
        }
    }
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard) else Tokens.Color.PanelCard,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val tintState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.AccentText
            hovered -> Tokens.Color.TextPrimary
            else -> Tokens.Color.TextSecondary
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        modifier = modifier.hoverable(interaction),
        contentAlignment = Alignment.Center,
    ) {
        TeardropTooltipBubble(
            text = tooltip,
            visible = hovered,
            gap = 8.dp,
        )
        Box(
            Modifier
                .size(size)
                .pressScale(interaction, reduced)
                .clip(CircleShape)
                .drawBehind { drawRect(bgState.value) }
                .border(1.dp, Tokens.Color.BorderHairline, CircleShape)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = tooltip,
                tint = tintState.value,
                modifier = Modifier
                    .size(iconSize)
                    .graphicsLayer {
                        val s = pulse.value
                        scaleX = s
                        scaleY = s
                    },
            )
            if (showDot) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 5.dp, end = 5.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(Tokens.Color.AccentText),
                )
            }
        }
    }
}
