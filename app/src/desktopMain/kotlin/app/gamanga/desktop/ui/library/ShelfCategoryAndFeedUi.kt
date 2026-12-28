package app.gamanga.desktop.ui.library

import androidx.compose.runtime.LaunchedEffect

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import app.gamanga.desktop.ui.theme.pressScale
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.ShelfCategoryFilter
import app.gamanga.desktop.data.formatUpdateDetectedTime
import app.gamanga.desktop.data.groupUpdateFeedByDay
import app.gamanga.desktop.model.MangaCategory
import app.gamanga.desktop.model.UpdateFeedEntry
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.search.SearchBarTopInset
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockReservedHeight
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

internal data class ShelfCategoryPill(
    val filter: ShelfCategoryFilter,
    val label: String,
    val count: Int,
) {
    val key: String
        get() = when (filter) {
            ShelfCategoryFilter.All -> "cat-all"
            ShelfCategoryFilter.Uncategorized -> "cat-uncategorized"
            is ShelfCategoryFilter.Category -> "cat-${filter.id}"
        }
}

internal data class ShelfPillTapOutcome(
    val nextFilter: ShelfCategoryFilter,
    val nextExpanded: Boolean,
)

internal fun orderedShelfCategoryPills(
    allCount: Int,
    categories: List<MangaCategory>,
    categoryCounts: Map<String, Int>,
    uncategorizedCount: Int,
    selected: ShelfCategoryFilter,
): List<ShelfCategoryPill> {
    val allPill = ShelfCategoryPill(ShelfCategoryFilter.All, "全部", allCount)
    val others = buildList {
        categories.forEach { cat ->
            add(ShelfCategoryPill(ShelfCategoryFilter.Category(cat.id), cat.name, categoryCounts[cat.id] ?: 0))
        }
        if (categories.isNotEmpty() && uncategorizedCount > 0) {
            add(ShelfCategoryPill(ShelfCategoryFilter.Uncategorized, "未分类", uncategorizedCount))
        }
    }
    if (selected == ShelfCategoryFilter.All) return listOf(allPill) + others
    val active = others.firstOrNull { it.filter == selected } ?: return listOf(allPill) + others
    return listOf(active, allPill) + others.filterNot { it.filter == selected }
}

internal fun reduceShelfPillTap(
    tapped: ShelfCategoryFilter,
    currentSelected: ShelfCategoryFilter,
    expanded: Boolean,
    hasMultiplePills: Boolean,
): ShelfPillTapOutcome {
    if (!hasMultiplePills) return ShelfPillTapOutcome(ShelfCategoryFilter.All, false)
    if (!expanded) {
        return ShelfPillTapOutcome(currentSelected, true)
    }
    return if (tapped == currentSelected) {
        ShelfPillTapOutcome(currentSelected, false)
    } else {
        ShelfPillTapOutcome(tapped, true)
    }
}

/**
 * 判断拖拽书架卡片时是否需要弹出顶部悬浮分类投放条：
 * 当处于拖拽态、开启了分类栏且存在自定义分类，同时行内分类条已滚出可见区时返回 true。
 */
internal fun shouldShowFloatingCategoryDropBar(
    isDragging: Boolean,
    showShelfCategories: Boolean,
    hasCategories: Boolean,
    inlineBarVisible: Boolean,
): Boolean = isDragging && showShelfCategories && hasCategories && !inlineBarVisible

@Composable
internal fun ShelfCategoryBar(
    allItems: List<LibraryRepository.ShelfItem>,
    categories: List<MangaCategory>,
    categoryMap: Map<String, Set<String>>,
    selected: ShelfCategoryFilter,
    hasUnreadUpdates: Boolean,
    onSelect: (ShelfCategoryFilter) -> Unit,
    onManageCategories: () -> Unit,
    onOpenUpdateFeed: () -> Unit,
    showUpdateFeedButton: Boolean = true,
    registerDropTargets: Boolean = true,
) {
    val categoryCounts = remember(allItems, categories, categoryMap) {
        categories.associate { cat ->
            cat.id to allItems.count { cat.id in categoryMap[it.entry.id].orEmpty() }
        }
    }
    val uncategorizedCount = remember(allItems, categoryMap) {
        allItems.count { categoryMap[it.entry.id].isNullOrEmpty() }
    }
    val orderedPills = remember(allItems.size, categories, categoryCounts, uncategorizedCount, selected) {
        orderedShelfCategoryPills(
            allCount = allItems.size,
            categories = categories,
            categoryCounts = categoryCounts,
            uncategorizedCount = uncategorizedCount,
            selected = selected,
        )
    }
    val hasStack = orderedPills.size > 1
    var expanded by remember { mutableStateOf(false) }
    var autoExpandedByDrag by remember { mutableStateOf(false) }
    val dragController = LocalShelfDragDrop.current
    val isDragging = dragController?.isDragging == true
    val hoveredDropTarget = dragController?.hoveredTarget
    LaunchedEffect(hasStack) {
        if (!hasStack) {
            expanded = false
            autoExpandedByDrag = false
        }
    }
    LaunchedEffect(isDragging, hasStack) {
        if (isDragging) {
            if (hasStack && !expanded) {
                autoExpandedByDrag = true
                expanded = true
            }
        } else if (autoExpandedByDrag) {
            expanded = false
            autoExpandedByDrag = false
        }
    }

    val canonicalPills = remember(allItems.size, categories, categoryCounts, uncategorizedCount) {
        orderedShelfCategoryPills(
            allCount = allItems.size,
            categories = categories,
            categoryCounts = categoryCounts,
            uncategorizedCount = uncategorizedCount,
            selected = ShelfCategoryFilter.All,
        )
    }
    val rankByKey = remember(orderedPills) {
        orderedPills.mapIndexed { idx, pill -> pill.key to idx }.toMap()
    }

    fun handlePillTap(tapped: ShelfCategoryFilter) {
        autoExpandedByDrag = false
        val outcome = reduceShelfPillTap(
            tapped = tapped,
            currentSelected = selected,
            expanded = expanded,
            hasMultiplePills = hasStack,
        )
        expanded = outcome.nextExpanded
        if (outcome.nextFilter != selected) onSelect(outcome.nextFilter)
    }

    val reduced = LocalReduceMotion.current
    val density = LocalDensity.current
    val pillGapPx = with(density) { 8.dp.toPx() }
    val measuredWidths = remember { mutableStateMapOf<String, Int>() }
    val expandProgressState = rememberPacedFloatState(
        targetValue = if (expanded && hasStack) 1f else 0f,
        durationMs = Tokens.Motion.DrawerMs,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val stackInteraction = remember { MutableInteractionSource() }
    val stackHovered by stackInteraction.collectIsHoveredAsState()
    val peekCount = (orderedPills.size - 1).coerceIn(0, 2)
    val peekStepDpState = rememberPacedFloatState(
        targetValue = if (!expanded && hasStack && stackHovered && !reduced) 9f else 6f,
        durationMs = Tokens.Motion.HoverMs,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val primaryKey = orderedPills.first().key
    val primaryWidthPx = (measuredWidths[primaryKey] ?: 0).toFloat()

    // 计算每个胶囊在展开态下的目标 X 坐标（按 orderedPills 顺序累计宽度）
    val expandedXByKey = remember(orderedPills, measuredWidths.toMap(), pillGapPx) {
        buildMap {
            var cursor = 0f
            orderedPills.forEach { pill ->
                put(pill.key, cursor)
                cursor += (measuredWidths[pill.key] ?: 0) + pillGapPx
            }
        }
    }
    val totalExpandedWidthPx = remember(orderedPills, measuredWidths.toMap(), pillGapPx) {
        if (orderedPills.isEmpty()) 0f
        else orderedPills.sumOf { measuredWidths[it.key] ?: 0 } + pillGapPx * (orderedPills.size - 1)
    }
    val restPeekPx = with(density) { (peekCount * 6).dp.toPx() }
    val hoverBreathPx = with(density) { if (hasStack) 6.dp.toPx() else 0f }
    val collapsedWidthPx = primaryWidthPx + restPeekPx + hoverBreathPx
    val scrollState = rememberScrollState()

    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .weight(1f)
                .horizontalScroll(scrollState, enabled = expanded && hasStack),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                Modifier
                    .layout { measurable, constraints ->
                        val wPx = if (primaryWidthPx <= 0f) {
                            null
                        } else {
                            (collapsedWidthPx + (totalExpandedWidthPx - collapsedWidthPx) * expandProgressState.value)
                                .coerceAtLeast(0f)
                                .roundToInt()
                                .coerceIn(constraints.minWidth, constraints.maxWidth)
                        }
                        val placeable = measurable.measure(
                            if (wPx != null) constraints.copy(minWidth = wPx, maxWidth = wPx) else constraints,
                        )
                        layout(placeable.width, placeable.height) {
                            placeable.placeRelative(0, 0)
                        }
                    }
                    .height(30.dp)
                    .hoverable(stackInteraction),
                contentAlignment = Alignment.CenterStart,
            ) {
                // 收起态叠层背板：始终与当前首位胶囊同宽并向右微偏移露边，确保无论哪个分类在首位都有清晰叠层感，
                // 悬停时随 peekStepDpState 微微向外探出，展开时平滑淡出由真实胶囊接管。
                val showStackBack by remember(hasStack, primaryWidthPx) {
                    derivedStateOf {
                        hasStack && primaryWidthPx > 0f && (1f - expandProgressState.value * 1.9f) > 0.01f
                    }
                }
                if (showStackBack) {
                    val primaryWidthDp = with(density) { primaryWidthPx.toDp() }
                    for (layer in peekCount downTo 1) {
                        Box(
                            Modifier
                                .width(primaryWidthDp)
                                .height(30.dp)
                                .zIndex((peekCount - layer).toFloat())
                                .graphicsLayer {
                                    val p = expandProgressState.value
                                    val stackBackAlpha = (1f - p * 1.9f).coerceIn(0f, 1f)
                                    translationX = layer * peekStepDpState.value.dp.toPx() * (1f - p)
                                    alpha = (if (layer == 1) 0.86f else 0.56f) * stackBackAlpha
                                }
                                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                .background(Tokens.Color.BgElevatedSolid)
                                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { handlePillTap(orderedPills.first().filter) },
                        )
                    }
                }

                // 真实胶囊按固定 canonicalPills 顺序保活，切换选中项或展开/折叠时每个胶囊平滑位移动画。
                canonicalPills.forEach { pill ->
                    key(pill.key) {
                        val rank = rankByKey[pill.key] ?: 0
                        val isPrimary = rank == 0
                        val targetX = if (isPrimary || !expanded || !hasStack) {
                            0f
                        } else {
                            expandedXByKey[pill.key] ?: 0f
                        }
                        val animXState = rememberPacedFloatState(
                            targetValue = targetX,
                            durationMs = Tokens.Motion.DrawerMs,
                            easing = Tokens.Motion.DrawerEasing,
                            reduced = reduced,
                        )
                        val clickable by remember(isPrimary, expanded) {
                            derivedStateOf {
                                isPrimary || (expanded && ((expandProgressState.value - 0.08f) / 0.72f) > 0.5f)
                            }
                        }
                        val categoryFilter = pill.filter as? ShelfCategoryFilter.Category
                        val dropTarget = categoryFilter?.let { ShelfDropTarget.Category(it.id, pill.label) }
                        val canAcceptDrop = registerDropTargets && dropTarget != null && (isPrimary || expanded)
                        val isDropAvailable = canAcceptDrop && isDragging
                        val isDropHovered = dropTarget != null && hoveredDropTarget == dropTarget
                        var baseBounds by remember { mutableStateOf<Rect?>(null) }
                        DisposableEffect(dragController, dropTarget, canAcceptDrop) {
                            if (!canAcceptDrop && dropTarget != null) {
                                dragController?.unregisterTarget(dropTarget)
                            }
                            onDispose {
                                if (dropTarget != null) {
                                    dragController?.unregisterTarget(dropTarget)
                                }
                            }
                        }
                        LaunchedEffect(dragController, dropTarget, canAcceptDrop, baseBounds) {
                            val bounds = baseBounds
                            if (dragController != null && dropTarget != null && canAcceptDrop && bounds != null) {
                                snapshotFlow { animXState.value }.collect { x ->
                                    // CONSTRAINT: baseBounds 在 graphicsLayer 之前采集，叠加 animX 得到胶囊真实屏幕热区。
                                    dragController.registerTarget(dropTarget, bounds.translate(x, 0f))
                                }
                            }
                        }
                        CategoryFilterChip(
                            label = pill.label,
                            count = pill.count,
                            active = pill.filter == selected,
                            enabled = clickable,
                            isDropAvailable = isDropAvailable,
                            isDropHovered = isDropHovered,
                            onClick = { handlePillTap(pill.filter) },
                            modifier = Modifier
                                .wrapContentWidth(align = Alignment.Start, unbounded = true)
                                .zIndex(if (isPrimary) 50f else (40 - rank).toFloat())
                                .onSizeChanged { sz ->
                                    if (sz.width > 0 && measuredWidths[pill.key] != sz.width) {
                                        measuredWidths[pill.key] = sz.width
                                    }
                                }
                                .then(
                                    if (dropTarget != null) {
                                        Modifier.onGloballyPositioned { coords ->
                                            baseBounds = coords.boundsInRoot()
                                        }
                                    } else {
                                        Modifier
                                    }
                                )
                                .graphicsLayer {
                                    translationX = animXState.value
                                    alpha = if (isPrimary) {
                                        1f
                                    } else {
                                        ((expandProgressState.value - 0.08f) / 0.72f).coerceIn(0f, 1f)
                                    }
                                },
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = expanded || !hasStack,
                enter = Tokens.Motion.popoverEnter(reduced),
                exit = Tokens.Motion.popoverExit(reduced),
            ) {
                CategoryManageIconChip(
                    icon = DockIcons.Sliders,
                    contentDescription = "管理分类",
                    onClick = onManageCategories,
                )
            }
        }
        if (showUpdateFeedButton) {
            CategoryActionChip(
                label = "更新流",
                icon = DockIcons.History,
                showGreenDot = hasUnreadUpdates,
                onClick = onOpenUpdateFeed,
            )
        }
    }
}

/**
 * 书架下滑隐藏行内分类栏后，拖拽漫画卡片时在顶部弹出的悬浮分类投放条。
 * 接管 [ShelfDropTarget.Category] 命中热区，使任意滚动位置都能将卡片拖入分类。
 */
@Composable
internal fun FloatingCategoryDropBar(
    visible: Boolean,
    allItems: List<LibraryRepository.ShelfItem>,
    categories: List<MangaCategory>,
    categoryMap: Map<String, Set<String>>,
    selected: ShelfCategoryFilter,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val dragController = LocalShelfDragDrop.current
    val hoveredDropTarget = dragController?.hoveredTarget
    val categoryCounts = remember(allItems, categories, categoryMap) {
        categories.associate { cat ->
            cat.id to allItems.count { cat.id in categoryMap[it.entry.id].orEmpty() }
        }
    }
    val scrollState = rememberScrollState()

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = if (reduced) fadeIn(tween(0))
        else fadeIn(tween(180, easing = Tokens.Motion.EmphasizedDecelerate)) +
            slideInVertically(tween(220, easing = Tokens.Motion.EmphasizedDecelerate)) { -it / 2 },
        exit = if (reduced) fadeOut(tween(0))
        else fadeOut(tween(130, easing = Tokens.Motion.EmphasizedAccelerate)) +
            slideOutVertically(tween(150, easing = Tokens.Motion.EmphasizedAccelerate)) { -it / 2 },
    ) {
        Row(
            Modifier
                .softDropShadow(
                    elevation = 14.dp,
                    cornerRadius = Tokens.Radius.Capsule,
                    offsetY = 4.dp,
                    color = Color(0x20000000),
                )
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .background(Tokens.Color.BgElevatedSolid.copy(alpha = 0.96f))
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MixText(
                text = "拖到分类",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
            )
            Row(
                Modifier.horizontalScroll(scrollState),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                categories.forEach { cat ->
                    key("floating-cat-${cat.id}") {
                        val dropTarget = ShelfDropTarget.Category(cat.id, cat.name)
                        val isDropHovered = hoveredDropTarget == dropTarget
                        var bounds by remember { mutableStateOf<Rect?>(null) }
                        DisposableEffect(dragController, dropTarget) {
                            onDispose {
                                dragController?.unregisterTarget(dropTarget)
                            }
                        }
                        LaunchedEffect(dragController, dropTarget, bounds) {
                            val rect = bounds
                            if (dragController != null && rect != null) {
                                dragController.registerTarget(dropTarget, rect)
                            }
                        }
                        CategoryFilterChip(
                            label = cat.name,
                            count = categoryCounts[cat.id] ?: 0,
                            active = selected == ShelfCategoryFilter.Category(cat.id),
                            enabled = false,
                            isDropAvailable = true,
                            isDropHovered = isDropHovered,
                            onClick = {},
                            modifier = Modifier.onGloballyPositioned { coords ->
                                bounds = coords.boundsInRoot()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CategoryFilterChip(
    label: String,
    count: Int,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isDropAvailable: Boolean = false,
    isDropHovered: Boolean = false,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val accentFilled = active || isDropHovered
    val capsuleShape = RoundedCornerShape(Tokens.Radius.Capsule)
    // CONSTRAINT: 胶囊位于固定 30.dp 高度与 horizontalScroll 裁剪容器内，拖拽悬停禁止放大 scale，
    // 避免左右圆弧被父裁剪裁成直线；同时对背景与边框颜色统一做平滑动画并禁用拖拽期间的 hoverable，消除左右晃动闪烁。
    val bgState = rememberPacedColorState(
        targetValue = when {
            accentFilled -> Tokens.Color.Accent
            !isDropAvailable && hovered && enabled -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val borderColor by rememberPacedColorState(
        targetValue = when {
            accentFilled -> Tokens.Color.Accent
            isDropAvailable -> Tokens.Color.Indicator.copy(alpha = 0.55f)
            else -> Tokens.Color.BorderHairline
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        modifier
            .height(30.dp)
            .clip(capsuleShape)
            .drawBehind { drawRect(bgState.value) }
            .border(
                1.dp,
                borderColor,
                capsuleShape,
            )
            .then(
                if (enabled && !isDropAvailable) {
                    Modifier
                        .hoverable(interaction)
                        .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (accentFilled) FontWeight.Medium else FontWeight.Normal,
            ),
            color = if (accentFilled) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
        )
        MixText(
            text = count.toString(),
            style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
            color = if (accentFilled) Tokens.Color.OnAccent.copy(alpha = 0.88f) else Tokens.Color.TextTertiary,
        )
    }
}

@Composable
private fun CategoryManageIconChip(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid) else Tokens.Color.BgElevatedSolid,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .drawBehind { drawRect(bgState.value) }
            .border(1.dp, Tokens.Color.BorderHairline, CircleShape)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun CategoryActionChip(
    label: String,
    icon: ImageVector,
    showGreenDot: Boolean,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid) else Tokens.Color.BgElevatedSolid,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, tint = Tokens.Color.TextSecondary, modifier = Modifier.size(13.dp))
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle(),
            color = Tokens.Color.TextPrimary,
        )
        if (showGreenDot) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(Tokens.Color.Success))
        }
    }
}

@Composable
internal fun CategoryManagerDialog(
    categories: List<MangaCategory>,
    categoryCounts: Map<String, Int> = emptyMap(),
    onCreate: (String) -> Result<MangaCategory>,
    onRename: (String, String) -> Result<Unit>,
    onDelete: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draftName by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editingName by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var pendingDeleteCategory by remember { mutableStateOf<MangaCategory?>(null) }

    fun submitCreate() {
        if (draftName.isBlank()) return
        onCreate(draftName).fold(
            onSuccess = {
                draftName = ""
                errorMsg = null
            },
            onFailure = { err -> errorMsg = err.message ?: "创建失败" },
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .width(448.dp)
                .softDropShadow(
                    elevation = 22.dp,
                    cornerRadius = Tokens.Radius.Dialog,
                    offsetY = 8.dp,
                    color = Color(0x24000000),
                ),
            shape = RoundedCornerShape(Tokens.Radius.Dialog),
            color = Tokens.Color.PanelCanvas,
        ) {
            Column(
                Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = DockIcons.Sliders,
                        contentDescription = null,
                        tint = Tokens.Color.AccentText,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        MixText(
                            "管理书架分类",
                            style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                            color = Tokens.Color.TextPrimary,
                        )
                        MixText(
                            "共 ${categories.size} 个自定义分类 · 支持新建、重命名与删除",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                    DialogCloseIconButton(onClick = onDismiss)
                }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactTextInput(
                        value = draftName,
                        onValueChange = { draftName = it; errorMsg = null },
                        placeholder = "输入新分类名称，回车快速创建…",
                        modifier = Modifier
                            .weight(1f)
                            .onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                                    submitCreate()
                                    true
                                } else {
                                    false
                                }
                            },
                    )
                    CategoryPrimaryPillButton(
                        text = "新建",
                        enabled = draftName.isNotBlank(),
                        onClick = ::submitCreate,
                    )
                }

                if (categories.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(112.dp)
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            MixText(
                                "还没有自定义分类",
                                style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                color = Tokens.Color.TextSecondary,
                            )
                            MixText(
                                "在上方输入名称即可创建，方便按题材或进度归类书架",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .height(minOf(276.dp, (categories.size * 52 + 6).dp)),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(categories, key = { it.id }) { cat ->
                            val isEditing = editingId == cat.id
                            val reduced = LocalReduceMotion.current
                            val rowInteraction = remember { MutableInteractionSource() }
                            val rowHovered by rowInteraction.collectIsHoveredAsState()
                            val rowBgState = rememberPacedColorState(
                                targetValue = if (rowHovered && !isEditing) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard) else Tokens.Color.PanelCard,
                                durationMs = Tokens.Motion.HoverMs,
                                reduced = reduced,
                            )
                            val count = categoryCounts[cat.id] ?: 0
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                                    .drawBehind { drawRect(rowBgState.value) }
                                    .hoverable(rowInteraction)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (isEditing) {
                                    fun commitRename() {
                                        onRename(cat.id, editingName).fold(
                                            onSuccess = {
                                                editingId = null
                                                errorMsg = null
                                            },
                                            onFailure = { err -> errorMsg = err.message ?: "重命名失败" },
                                        )
                                    }
                                    CompactTextInput(
                                        value = editingName,
                                        onValueChange = { editingName = it; errorMsg = null },
                                        placeholder = "分类名",
                                        containerColor = Tokens.Color.PanelCanvas,
                                        modifier = Modifier
                                            .weight(1f)
                                            .onPreviewKeyEvent { e ->
                                                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                                when (e.key) {
                                                    Key.Enter, Key.NumPadEnter -> { commitRename(); true }
                                                    Key.Escape -> { editingId = null; true }
                                                    else -> false
                                                }
                                            },
                                    )
                                    TextAction("保存", idleColor = Tokens.Color.AccentText, onClick = ::commitRename)
                                    TextAction("取消", onClick = { editingId = null })
                                } else {
                                    Box(
                                        Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(Tokens.Color.Indicator.copy(alpha = 0.72f)),
                                    )
                                    MixText(
                                        text = cat.name,
                                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                        color = Tokens.Color.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                            .background(Tokens.Color.BgSunken)
                                            .padding(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        MixText(
                                            text = "$count 本",
                                            style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                                            color = Tokens.Color.TextSecondary,
                                        )
                                    }
                                    TextAction("重命名", onClick = {
                                        editingId = cat.id
                                        editingName = cat.name
                                        errorMsg = null
                                    })
                                    CategoryDeleteTextAction(
                                        onClick = { pendingDeleteCategory = cat },
                                    )
                                }
                            }
                        }
                    }
                }

                errorMsg?.let { msg ->
                    MixText(msg, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CategoryPrimaryPillButton(
                        text = "完成",
                        enabled = true,
                        onClick = onDismiss,
                    )
                }
            }
        }
    }

    pendingDeleteCategory?.let { target ->
        val count = categoryCounts[target.id] ?: 0
        AlertDialog(
            onDismissRequest = { pendingDeleteCategory = null },
            shape = RoundedCornerShape(Tokens.Radius.Dialog),
            containerColor = Tokens.Color.PanelCanvas,
            titleContentColor = Tokens.Color.TextPrimary,
            textContentColor = Tokens.Color.TextSecondary,
            title = {
                MixText(
                    "删除分类「${target.name}」？",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                )
            },
            text = {
                MixText(
                    if (count > 0) "该分类下有 $count 部漫画，仅移出此分类，书架漫画不受影响。"
                    else "删除后不可恢复。",
                    style = Tokens.Type.Body.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                )
            },
            confirmButton = {
                TextAction("删除分类", danger = true, onClick = {
                    if (editingId == target.id) editingId = null
                    pendingDeleteCategory = null
                    onDelete(target.id)
                })
            },
            dismissButton = {
                TextAction("取消", onClick = { pendingDeleteCategory = null })
            },
        )
    }
}

@Composable
private fun CategoryDeleteTextAction(
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val color by rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.Danger else Tokens.Color.TextTertiary,
        durationMs = 160,
        reduced = reduced,
    )
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = 160,
        reduced = reduced,
    )
    Box(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Tokens.Space.Lg - Tokens.Space.Xs, vertical = Tokens.Space.Sm),
    ) {
        MixText(
            text = "删除",
            color = color,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.copy(weight = FontWeight.Medium).toTextStyle(),
        )
    }
}

@Composable
private fun DialogCloseIconButton(onClick: () -> Unit) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Close,
            contentDescription = "关闭",
            tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun CategoryPrimaryPillButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.BgSunken
            hovered -> Tokens.Color.AccentHover
            else -> Tokens.Color.Accent
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .drawBehind { drawRect(bgState.value) }
            .then(
                if (enabled) {
                    Modifier
                        .hoverable(interaction)
                        .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
            color = if (enabled) Tokens.Color.OnAccent else Tokens.Color.TextTertiary,
        )
    }
}

@Composable
internal fun AssignCategoryDialog(
    title: String,
    categories: List<MangaCategory>,
    initialSelectedIds: Set<String>,
    onCreateCategory: (String) -> Result<MangaCategory>,
    onSave: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedIds by remember(initialSelectedIds) { mutableStateOf(initialSelectedIds) }
    var draftName by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Tokens.Color.BgElevatedSolid,
        titleContentColor = Tokens.Color.TextPrimary,
        textContentColor = Tokens.Color.TextSecondary,
        title = {
            MixText(title, style = Tokens.Type.Subtitle.toTextStyle(), color = Tokens.Color.TextPrimary)
        },
        text = {
            Column(Modifier.width(380.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (categories.isEmpty()) {
                    MixText(
                        "当前还没有分类，可在下方输入名称直接新建。",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                } else {
                    LazyColumn(
                        Modifier
                            .fillMaxWidth()
                            .height(minOf(220.dp, (categories.size * 44 + 12).dp))
                            .clip(RoundedCornerShape(10.dp))
                            .background(Tokens.Color.BgSunken)
                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
                            .padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(categories, key = { it.id }) { cat ->
                            val checked = cat.id in selectedIds
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (checked) Tokens.Color.HoverNeutral else Tokens.Color.BgElevatedSolid)
                                    .clickable {
                                        selectedIds = if (checked) selectedIds - cat.id else selectedIds + cat.id
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { on ->
                                        selectedIds = if (on) selectedIds + cat.id else selectedIds - cat.id
                                    },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = Tokens.Color.Indicator,
                                        checkmarkColor = if (Tokens.Color.IsDark) Tokens.Color.BgElevatedSolid else Tokens.Color.OnAccent,
                                        uncheckedColor = Tokens.Color.TextTertiary,
                                    ),
                                )
                                MixText(
                                    text = cat.name,
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactTextInput(
                        value = draftName,
                        onValueChange = { draftName = it; errorMsg = null },
                        placeholder = "新建分类并勾选…",
                        modifier = Modifier.weight(1f),
                    )
                    TextAction(
                        text = "添加",
                        idleColor = Tokens.Color.AccentText,
                        enabled = draftName.isNotBlank(),
                        onClick = {
                            onCreateCategory(draftName).fold(
                                onSuccess = { created ->
                                    selectedIds = selectedIds + created.id
                                    draftName = ""
                                    errorMsg = null
                                },
                                onFailure = { err -> errorMsg = err.message ?: "创建失败" },
                            )
                        },
                    )
                }

                errorMsg?.let { msg ->
                    MixText(msg, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
                }
            }
        },
        confirmButton = {
            TextAction("确定", idleColor = Tokens.Color.AccentText, onClick = { onSave(selectedIds) })
        },
        dismissButton = {
            TextAction("取消", onClick = onDismiss)
        },
    )
}

@Composable
private fun CompactTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    containerColor: Color = Tokens.Color.PanelCard,
) {
    Row(
        modifier
            .height(36.dp)
            .clip(RoundedCornerShape(Tokens.Radius.PanelControl))
            .background(containerColor)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                MixText(placeholder, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.TextTertiary)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                cursorBrush = SolidColor(Tokens.Color.Indicator),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private const val FeedRevealStepMs = 55
private const val FeedRevealDurationMs = 460
private const val FeedMaxStagger = 10
private val FeedRevealEasing: Easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
private val FeedContentMaxWidth = Tokens.Layout.WideFrameMaxWidth
private val FeedPagePaddingH = Tokens.Layout.PagePaddingH
private val FeedCardHeight = 148.dp

@Composable
internal fun UpdateFeedScreen(
    entries: List<UpdateFeedEntry>,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onClear: () -> Unit,
    onOpenDetail: (UpdateFeedEntry) -> Unit,
    onRead: (UpdateFeedEntry) -> Unit,
) {
    val grouped = remember(entries) { groupUpdateFeedByDay(entries) }
    val gridState = rememberLazyGridState()
    val reduced = app.gamanga.desktop.ui.theme.LocalReduceMotion.current
    var entranceDone by remember(reduced) { mutableStateOf(reduced) }
    LaunchedEffect(entries.size, reduced) {
        if (reduced || entries.isEmpty()) {
            entranceDone = true
            return@LaunchedEffect
        }
        val last = (minOf(entries.size, FeedMaxStagger) - 1).coerceAtLeast(0)
        kotlinx.coroutines.delay(last.toLong() * FeedRevealStepMs + FeedRevealDurationMs + 80L)
        entranceDone = true
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Tokens.Color.BgBase),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = FeedContentMaxWidth)
                .fillMaxSize(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = FeedPagePaddingH,
                        end = FeedPagePaddingH,
                        // CONSTRAINT: 与书架网格保持同一顶部起始高度，避让顶部拖拽带与浮动搜索栏。
                        top = SearchBarTopInset + 64.dp,
                        bottom = Tokens.Space.Lg,
                    ),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Tokens.Space.Xs),
                ) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        MixText(
                            text = "更新流",
                            style = Tokens.Type.Title.toTextStyle(),
                            color = Tokens.Color.TextPrimary,
                        )
                        Spacer(Modifier.width(Tokens.Space.Md))
                        MixText(
                            text = if (entries.isEmpty()) "暂无更新记录" else "${entries.size} 条 · 按最近检测排序",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                            color = Tokens.Color.TextSecondary,
                            modifier = Modifier.padding(bottom = 3.dp),
                        )
                    }
                    MixText(
                        text = "点卡片查看详情 · 「开始阅读」直接进入最新章节",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
                ) {
                    if (entries.isNotEmpty()) {
                        FeedHeaderActionButton(
                            label = "清空记录",
                            primary = false,
                            enabled = !refreshing,
                            danger = true,
                            onClick = onClear,
                        )
                    }
                    FeedHeaderActionButton(
                        label = if (refreshing) "刷新中…" else "刷新更新",
                        primary = true,
                        enabled = !refreshing,
                        danger = false,
                        onClick = onRefresh,
                    )
                }
            }

            if (grouped.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = DockReservedHeight),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
                    ) {
                        MixText(
                            text = "暂无最近章节更新",
                            style = Tokens.Type.Subtitle.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                        MixText(
                            text = "点击右上「刷新更新」或在书架刷新章节后，新更新的话数会按时间显示在这里",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                }
                return@Column
            }

            val indexedGroups = remember(grouped) {
                var cursor = 0
                grouped.map { (bucket, list) ->
                    val start = cursor
                    cursor += list.size
                    Triple(bucket, list, start)
                }
            }

            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                state = gridState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(
                    start = FeedPagePaddingH,
                    end = FeedPagePaddingH,
                    top = Tokens.Space.Xs,
                    bottom = DockReservedHeight + Tokens.Space.Lg,
                ),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                indexedGroups.forEach { (bucket, list, startIdx) ->
                    item(
                        key = "bucket:${bucket.name}",
                        span = { GridItemSpan(maxLineSpan) },
                    ) {
                        MixText(
                            text = "${bucket.label} · ${list.size} 本",
                            style = Tokens.Type.Caption.toTextStyle().copy(
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = Tokens.Color.TextSecondary,
                            modifier = Modifier.padding(top = if (startIdx == 0) 0.dp else 8.dp, bottom = 2.dp),
                        )
                    }
                    itemsIndexed(
                        items = list,
                        key = { _, it -> "${bucket.name}:${it.mangaId}:${it.detectedAt}" },
                    ) { localIdx, item ->
                        UpdateFeedCard(
                            entry = item,
                            index = startIdx + localIdx,
                            entranceDone = entranceDone,
                            onClick = { onOpenDetail(item) },
                            onRead = { onRead(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedHeaderActionButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    danger: Boolean,
    onClick: () -> Unit,
) {
    val reduced = app.gamanga.desktop.ui.theme.LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(Tokens.Radius.Capsule)
    val bgState = rememberPacedColorState(
        targetValue = when {
            primary && hovered && enabled -> Tokens.Color.Accent.copy(alpha = 0.88f)
            primary -> Tokens.Color.Accent
            hovered && enabled -> Tokens.Color.BgSunken
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val fg = when {
        !enabled -> if (primary) Tokens.Color.OnAccent.copy(alpha = 0.65f) else Tokens.Color.TextTertiary
        primary -> Tokens.Color.OnAccent
        danger -> Tokens.Color.Danger
        else -> Tokens.Color.TextPrimary
    }
    Box(
        modifier = Modifier
            .pressScale(interaction, reduced)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction, enabled = enabled)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = fg,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            ),
        )
    }
}

@Composable
private fun UpdateFeedCard(
    entry: UpdateFeedEntry,
    index: Int,
    entranceDone: Boolean,
    onClick: () -> Unit,
    onRead: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = app.gamanga.desktop.ui.theme.LocalReduceMotion.current
    val liftState = rememberPacedFloatState(
        targetValue = if (hovered && !reduced) 3f else 0f,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val appear = remember { Animatable(if (entranceDone || reduced) 1f else 0f) }
    LaunchedEffect(reduced) {
        if (reduced) {
            appear.snapTo(1f)
        } else if (appear.value < 1f) {
            kotlinx.coroutines.delay(index.coerceAtMost(FeedMaxStagger - 1).coerceAtLeast(0).toLong() * FeedRevealStepMs)
            appear.animateTo(1f, tween(FeedRevealDurationMs, easing = FeedRevealEasing))
        }
    }

    var localCover by remember(entry.coverUrl) { mutableStateOf(CoverCache.peekLocalUri(entry.coverUrl)) }
    LaunchedEffect(entry.coverUrl, entry.source) {
        if (localCover == null && !entry.coverUrl.isNullOrBlank()) {
            localCover = CoverCache.resolve(entry.coverUrl, entry.source)
        }
    }
    val shape = RoundedCornerShape(Tokens.Radius.Card)
    Row(
        Modifier
            .fillMaxWidth()
            .height(FeedCardHeight)
            .graphicsLayer {
                alpha = appear.value
                translationY = (1f - appear.value) * 18.dp.toPx() - liftState.value.dp.toPx()
            }
            .softDropShadow(
                elevation = 6.dp,
                cornerRadius = Tokens.Radius.Card,
                offsetY = 2.dp,
                color = Color(0x14000000),
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .aspectRatio(3f / 4f)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .background(Tokens.Color.BgSunken),
        ) {
            val displayCover = localCover ?: entry.coverUrl?.takeIf {
                CoverCache.canFallbackToRawUri(it, entry.source)
            }
            RemoteImage(
                url = displayCover,
                contentDescription = entry.title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                mediaAccess = CoverCache.mediaAccessFor(displayCover, entry.source),
            )
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            MixText(
                text = entry.title,
                style = Tokens.Type.Subtitle.toTextStyle(),
                color = Tokens.Color.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.AccentSoft)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = "+${entry.addedCount} 话",
                        style = Tokens.Type.Micro.toTextStyle().copy(
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = Tokens.Color.AccentText,
                    )
                }
                val latest = entry.latestChapterName?.takeIf { it.isNotBlank() } ?: "共 ${entry.totalChapters} 话"
                MixText(
                    text = latest,
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(4.dp))
            MixText(
                text = "${sourceNameOf(entry.source)} · ${formatUpdateDetectedTime(entry.detectedAt)}",
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                color = Tokens.Color.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextAction(
                    text = "开始阅读",
                    idleColor = Tokens.Color.AccentText,
                    onClick = onRead,
                )
            }
        }
    }
}
