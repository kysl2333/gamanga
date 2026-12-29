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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import app.gamanga.desktop.ui.theme.crispCapsuleSurface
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
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import app.gamanga.desktop.ui.theme.popoverEnterMotion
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

internal fun reorderShelfCategoryIds(
    currentIds: List<String>,
    draggedId: String,
    targetIndex: Int,
): List<String> {
    val fromIndex = currentIds.indexOf(draggedId)
    if (fromIndex < 0) return currentIds
    val clampedTarget = targetIndex.coerceIn(0, currentIds.lastIndex)
    if (fromIndex == clampedTarget) return currentIds
    val mutable = currentIds.toMutableList()
    val moved = mutable.removeAt(fromIndex)
    mutable.add(clampedTarget, moved)
    return mutable
}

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
    onReorderCategories: ((List<String>) -> Unit)? = null,
    showUpdateFeedButton: Boolean = true,
    registerDropTargets: Boolean = true,
) {
    var draggingCategoryId by remember { mutableStateOf<String?>(null) }
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var dragInitialOrder by remember { mutableStateOf<List<String>>(emptyList()) }
    var localCategoryOrder by remember { mutableStateOf(categories.map { it.id }) }
    LaunchedEffect(categories, draggingCategoryId) {
        if (draggingCategoryId == null) {
            localCategoryOrder = categories.map { it.id }
        }
    }
    val orderedCategories = remember(categories, localCategoryOrder) {
        val byId = categories.associateBy { it.id }
        val sorted = localCategoryOrder.mapNotNull { byId[it] }
        val remaining = categories.filter { it.id !in localCategoryOrder }
        sorted + remaining
    }
    val categoryCounts = remember(allItems, orderedCategories, categoryMap) {
        orderedCategories.associate { cat ->
            cat.id to allItems.count { cat.id in categoryMap[it.entry.id].orEmpty() }
        }
    }
    val uncategorizedCount = remember(allItems, categoryMap) {
        allItems.count { categoryMap[it.entry.id].isNullOrEmpty() }
    }
    val orderedPills = remember(allItems.size, orderedCategories, categoryCounts, uncategorizedCount, selected) {
        orderedShelfCategoryPills(
            allCount = allItems.size,
            categories = orderedCategories,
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

    val canonicalPills = remember(allItems.size, orderedCategories, categoryCounts, uncategorizedCount) {
        orderedShelfCategoryPills(
            allCount = allItems.size,
            categories = orderedCategories,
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
    val dragThresholdPx = remember(density) { with(density) { 6.dp.toPx() } }
    val measuredWidths = remember { mutableStateMapOf<String, Int>() }
    val expandProgressState = rememberPacedFloatState(
        targetValue = if (expanded && hasStack) 1f else 0f,
        durationMs = if (expanded && hasStack) Tokens.Motion.ExpandEnterMs else Tokens.Motion.ExpandExitMs,
        easing = Tokens.Motion.SectionEasing,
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
    val latestOrderedPills by rememberUpdatedState(orderedPills)
    val latestExpandedXByKey by rememberUpdatedState(expandedXByKey)
    val latestSelected by rememberUpdatedState(selected)
    val latestOnReorderCategories by rememberUpdatedState(onReorderCategories)
    val latestHandlePillTap by rememberUpdatedState(::handlePillTap)
    val restPeekPx = with(density) { (peekCount * 6).dp.toPx() }
    val hoverBreathPx = with(density) { if (hasStack) 6.dp.toPx() else 0f }
    val collapsedWidthPx = primaryWidthPx + restPeekPx + hoverBreathPx
    val scrollState = rememberScrollState()

    val selectedCategoryForRemove = remember(selected, orderedCategories) {
        val catFilter = selected as? ShelfCategoryFilter.Category ?: return@remember null
        orderedCategories.firstOrNull { it.id == catFilter.id }
    }
    DisposableEffect(dragController) {
        onDispose {
            dragController?.unregisterOwner("inline")
        }
    }

    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .weight(1f)
                .horizontalScroll(scrollState, enabled = expanded && hasStack && draggingCategoryId == null),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                val showStackBack by remember(hasStack, primaryWidthPx) {
                    derivedStateOf {
                        hasStack && primaryWidthPx > 0f && (1f - expandProgressState.value * 1.9f) > 0.01f
                    }
                }
                if (showStackBack) {
                    val primaryWidthDp = with(density) { primaryWidthPx.toDp() }
                    val stackBackBg = Tokens.Color.BgElevatedSolid
                    val stackBackBorder = Tokens.Color.BorderHairline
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
                                .crispCapsuleSurface(
                                    bgProvider = { stackBackBg },
                                    borderProvider = { stackBackBorder },
                                )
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
                            durationMs = if (expanded && hasStack) Tokens.Motion.ExpandEnterMs else Tokens.Motion.ExpandExitMs,
                            easing = Tokens.Motion.SectionEasing,
                            reduced = reduced,
                        )
                        val clickable by remember(isPrimary, expanded) {
                            derivedStateOf {
                                isPrimary || (expanded && ((expandProgressState.value - 0.08f) / 0.72f) > 0.5f)
                            }
                        }
                        val categoryFilter = pill.filter as? ShelfCategoryFilter.Category
                        val isDraggingThisPill = categoryFilter != null && draggingCategoryId == categoryFilter.id
                        val canDragReorder = categoryFilter != null &&
                            selected != categoryFilter &&
                            expanded &&
                            !isDragging &&
                            orderedCategories.size > 1 &&
                            onReorderCategories != null
                        val dropTarget = categoryFilter?.let { ShelfDropTarget.Category(it.id, pill.label) }
                        val canAcceptDrop = registerDropTargets && isDragging && dropTarget != null && (isPrimary || expanded)
                        val isDropAvailable = canAcceptDrop
                        val isDropHovered = dropTarget != null && hoveredDropTarget == dropTarget
                        var baseBounds by remember { mutableStateOf<Rect?>(null) }
                        val pillCoordsRef = remember { arrayOfNulls<LayoutCoordinates>(1) }
                        DisposableEffect(dragController, dropTarget, canAcceptDrop) {
                            if (!canAcceptDrop && dropTarget != null) {
                                dragController?.unregisterTarget(dropTarget, owner = "inline")
                            }
                            onDispose {
                                if (dropTarget != null) {
                                    dragController?.unregisterTarget(dropTarget, owner = "inline")
                                }
                            }
                        }
                        LaunchedEffect(dragController, dropTarget, canAcceptDrop, baseBounds) {
                            val bounds = baseBounds
                            if (dragController != null && dropTarget != null && canAcceptDrop && bounds != null) {
                                snapshotFlow { animXState.value }.collect { x ->
                                    // CONSTRAINT: baseBounds 在 graphicsLayer 之前采集，叠加 animX 得到胶囊真实屏幕热区，
                                    // 且仅在漫画拖拽期采集以消除普通点击展开时的额外协程唤醒。
                                    dragController.registerTarget(dropTarget, bounds.translate(x, 0f), owner = "inline")
                                }
                            }
                        }
                        CategoryFilterChip(
                            label = pill.label,
                            count = pill.count,
                            active = pill.filter == selected,
                            enabled = clickable && draggingCategoryId == null,
                            enableBuiltInClick = !canDragReorder,
                            isDropAvailable = isDropAvailable,
                            isDropHovered = isDropHovered || isDraggingThisPill,
                            onClick = { handlePillTap(pill.filter) },
                            modifier = Modifier
                                .wrapContentWidth(align = Alignment.Start, unbounded = true)
                                .zIndex(
                                    when {
                                        isDraggingThisPill -> 100f
                                        isPrimary -> 50f
                                        else -> (40 - rank).toFloat()
                                    },
                                )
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
                                    translationX = if (isDraggingThisPill) {
                                        (expandedXByKey[pill.key] ?: 0f) + dragOffsetX
                                    } else {
                                        animXState.value
                                    }
                                    if (isDraggingThisPill && !reduced) {
                                        scaleX = 1.04f
                                        scaleY = 1.04f
                                    }
                                    alpha = if (isPrimary || isDraggingThisPill) {
                                        1f
                                    } else {
                                        ((expandProgressState.value - 0.08f) / 0.72f).coerceIn(0f, 1f)
                                    }
                                }
                                // CONSTRAINT: pointerInput 必须放在 graphicsLayer 之后并基于 localToRoot 差分计算位移，
                                // 否则命中区停留在 x=0 被首位胶囊遮挡且平移自身会产生坐标震荡。
                                .onGloballyPositioned { coords -> pillCoordsRef[0] = coords }
                                .then(
                                    if (canDragReorder) {
                                        val catId = categoryFilter.id
                                        Modifier
                                            .pointerHoverIcon(PointerIcon.Hand)
                                            .pointerInput(catId, expanded, orderedCategories.size, dragThresholdPx) {
                                                awaitEachGesture {
                                                    val downEvent = awaitPointerEvent(PointerEventPass.Main)
                                                    if (downEvent.type != PointerEventType.Press) return@awaitEachGesture
                                                    if (!downEvent.buttons.isPrimaryPressed || downEvent.buttons.isSecondaryPressed) {
                                                        return@awaitEachGesture
                                                    }
                                                    val down = downEvent.changes.firstOrNull() ?: return@awaitEachGesture
                                                    if (down.isConsumed || !down.pressed) return@awaitEachGesture
                                                    val pointerId = down.id
                                                    val startRootX = pillCoordsRef[0]
                                                        ?.takeIf { it.isAttached }
                                                        ?.localToRoot(down.position)?.x
                                                        ?: down.position.x
                                                    var lastRootX = startRootX
                                                    var dragging = false
                                                    var finished = false
                                                    var pendingVisibleIds: List<String>? = null
                                                    try {
                                                        while (true) {
                                                            val event = awaitPointerEvent(PointerEventPass.Main)
                                                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                                            val curRootX = pillCoordsRef[0]
                                                                ?.takeIf { it.isAttached }
                                                                ?.localToRoot(change.position)?.x
                                                                ?: change.position.x
                                                            if (!change.pressed) {
                                                                if (dragging) {
                                                                    change.consume()
                                                                    finished = true
                                                                    val committed = localCategoryOrder
                                                                    val initial = dragInitialOrder
                                                                    draggingCategoryId = null
                                                                    dragOffsetX = 0f
                                                                    if (committed != initial) {
                                                                        latestOnReorderCategories?.invoke(committed)
                                                                    }
                                                                } else if (!change.isConsumed) {
                                                                    change.consume()
                                                                    latestHandlePillTap(pill.filter)
                                                                }
                                                                break
                                                            }
                                                            val deltaRootX = curRootX - lastRootX
                                                            lastRootX = curRootX
                                                            if (!dragging) {
                                                                if (change.isConsumed) break
                                                                if (abs(curRootX - startRootX) >= dragThresholdPx) {
                                                                    dragging = true
                                                                    change.consume()
                                                                    draggingCategoryId = catId
                                                                    dragOffsetX = curRootX - startRootX
                                                                    dragInitialOrder = localCategoryOrder
                                                                }
                                                            } else {
                                                                change.consume()
                                                                dragOffsetX += deltaRootX
                                                                val curXMap = latestExpandedXByKey
                                                                val myX = curXMap[pill.key] ?: continue
                                                                val myW = (measuredWidths[pill.key] ?: 0).toFloat()
                                                                val draggedCenter = myX + dragOffsetX + myW * 0.5f
                                                                val customPills = latestOrderedPills.filter {
                                                                    it.filter is ShelfCategoryFilter.Category && it.filter != latestSelected
                                                                }
                                                                val visibleIds = customPills.map { (it.filter as ShelfCategoryFilter.Category).id }
                                                                if (pendingVisibleIds != null) {
                                                                    if (visibleIds != pendingVisibleIds) continue
                                                                    pendingVisibleIds = null
                                                                }
                                                                val currentIdx = visibleIds.indexOf(catId)
                                                                if (currentIdx < 0) continue
                                                                var targetCustomIdx = currentIdx
                                                                for (i in customPills.indices) {
                                                                    if (i == currentIdx) continue
                                                                    val sibling = customPills[i]
                                                                    val sibX = curXMap[sibling.key] ?: continue
                                                                    val sibW = (measuredWidths[sibling.key] ?: 0).toFloat()
                                                                    val sibCenter = sibX + sibW * 0.5f
                                                                    if (i < currentIdx && draggedCenter < sibCenter) {
                                                                        targetCustomIdx = i
                                                                        break
                                                                    }
                                                                    if (i > currentIdx && draggedCenter > sibCenter) {
                                                                        targetCustomIdx = i
                                                                    }
                                                                }
                                                                if (targetCustomIdx != currentIdx) {
                                                                    val targetCatId = (customPills[targetCustomIdx].filter as ShelfCategoryFilter.Category).id
                                                                    val targetOrderIdx = localCategoryOrder.indexOf(targetCatId)
                                                                    if (targetOrderIdx >= 0) {
                                                                        val deltaX = if (targetCustomIdx > currentIdx) {
                                                                            var span = 0f
                                                                            for (k in (currentIdx + 1)..targetCustomIdx) {
                                                                                span += (measuredWidths[customPills[k].key] ?: 0).toFloat() + pillGapPx
                                                                            }
                                                                            span
                                                                        } else {
                                                                            val sibX = curXMap[customPills[targetCustomIdx].key] ?: myX
                                                                            -(myX - sibX)
                                                                        }
                                                                        localCategoryOrder = reorderShelfCategoryIds(
                                                                            currentIds = localCategoryOrder,
                                                                            draggedId = catId,
                                                                            targetIndex = targetOrderIdx,
                                                                        )
                                                                        pendingVisibleIds = visibleIds.toMutableList().apply {
                                                                            val moved = removeAt(currentIdx)
                                                                            add(targetCustomIdx, moved)
                                                                        }
                                                                        dragOffsetX -= deltaX
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    } finally {
                                                        if (dragging && !finished) {
                                                            localCategoryOrder = dragInitialOrder
                                                            draggingCategoryId = null
                                                            dragOffsetX = 0f
                                                        }
                                                    }
                                                }
                                            }
                                    } else {
                                        Modifier
                                    }
                                ),
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = isDragging && selectedCategoryForRemove != null && registerDropTargets,
                enter = Tokens.Motion.popoverEnter(reduced),
                exit = Tokens.Motion.popoverExit(reduced),
            ) {
                val cat = selectedCategoryForRemove
                if (cat != null) {
                    CategoryRemoveDropChip(
                        categoryId = cat.id,
                        categoryLabel = cat.name,
                        owner = "inline",
                        dragController = dragController,
                        hoveredDropTarget = hoveredDropTarget,
                    )
                }
            }
            AnimatedVisibility(
                visible = (expanded || !hasStack) && !isDragging,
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
 * 接管 [ShelfDropTarget.Category] 与 [ShelfDropTarget.RemoveFromCategory] 命中热区，使任意滚动位置都能归类或移出。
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
    val selectedCategoryForRemove = remember(selected, categories) {
        val catFilter = selected as? ShelfCategoryFilter.Category ?: return@remember null
        categories.firstOrNull { it.id == catFilter.id }
    }
    val scrollState = rememberScrollState()
    DisposableEffect(dragController) {
        onDispose {
            dragController?.unregisterOwner("floating")
        }
    }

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
        val floatingBg = Tokens.Color.BgElevatedSolid.copy(alpha = 0.96f)
        val floatingBorder = Tokens.Color.BorderHairline
        Row(
            Modifier
                .softDropShadow(
                    elevation = 14.dp,
                    cornerRadius = Tokens.Radius.Capsule,
                    offsetY = 4.dp,
                    color = Color(0x20000000),
                )
                .crispCapsuleSurface(
                    bgProvider = { floatingBg },
                    borderProvider = { floatingBorder },
                )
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
                                dragController?.unregisterTarget(dropTarget, owner = "floating")
                            }
                        }
                        LaunchedEffect(dragController, dropTarget, bounds) {
                            val rect = bounds
                            if (dragController != null && rect != null) {
                                dragController.registerTarget(dropTarget, rect, owner = "floating")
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
                if (selectedCategoryForRemove != null) {
                    CategoryRemoveDropChip(
                        categoryId = selectedCategoryForRemove.id,
                        categoryLabel = selectedCategoryForRemove.name,
                        owner = "floating",
                        dragController = dragController,
                        hoveredDropTarget = hoveredDropTarget,
                    )
                }
            }
        }
    }
}

@Composable
private fun CategoryRemoveDropChip(
    categoryId: String,
    categoryLabel: String,
    owner: String,
    dragController: ShelfDragDropController?,
    hoveredDropTarget: ShelfDropTarget?,
) {
    val reduced = LocalReduceMotion.current
    val dropTarget = remember(categoryId, categoryLabel) {
        ShelfDropTarget.RemoveFromCategory(categoryId, categoryLabel)
    }
    val isHovered = hoveredDropTarget == dropTarget
    var bounds by remember { mutableStateOf<Rect?>(null) }
    DisposableEffect(dragController, dropTarget, owner) {
        onDispose {
            dragController?.unregisterTarget(dropTarget, owner = owner)
        }
    }
    LaunchedEffect(dragController, dropTarget, owner, bounds) {
        val rect = bounds
        if (dragController != null && rect != null) {
            dragController.registerTarget(dropTarget, rect, owner = owner)
        }
    }
    val bgState = rememberPacedColorState(
        targetValue = if (isHovered) Tokens.Color.Danger else Tokens.Color.BgElevatedSolid,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val borderState = rememberPacedColorState(
        targetValue = if (isHovered) Tokens.Color.Danger else Tokens.Color.Danger.copy(alpha = 0.62f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        Modifier
            .height(30.dp)
            .onGloballyPositioned { coords -> bounds = coords.boundsInRoot() }
            .crispCapsuleSurface(
                bgProvider = { bgState.value },
                borderProvider = { borderState.value },
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = DockIcons.Trash,
            contentDescription = "移出当前分类",
            tint = if (isHovered) Color.White else Tokens.Color.Danger,
            modifier = Modifier.size(13.dp),
        )
        MixText(
            text = "移出",
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (isHovered) FontWeight.SemiBold else FontWeight.Medium,
            ),
            color = if (isHovered) Color.White else Tokens.Color.Danger,
        )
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
    enableBuiltInClick: Boolean = true,
    isDropAvailable: Boolean = false,
    isDropHovered: Boolean = false,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val accentFilled = active || isDropHovered
    val bgState = rememberPacedColorState(
        targetValue = when {
            accentFilled -> Tokens.Color.Accent
            !isDropAvailable && hovered && enabled -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val borderColorState = rememberPacedColorState(
        targetValue = when {
            accentFilled -> Tokens.Color.Accent
            isDropAvailable -> Tokens.Color.Indicator.copy(alpha = 0.65f)
            else -> Tokens.Color.BorderHairline
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        modifier
            .height(30.dp)
            .crispCapsuleSurface(
                bgProvider = { bgState.value },
                borderProvider = { borderColorState.value },
            )
            .then(
                if (enabled && !isDropAvailable) {
                    if (enableBuiltInClick) {
                        Modifier
                            .hoverable(interaction)
                            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
                    } else {
                        Modifier.hoverable(interaction)
                    }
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
    val borderHairline = Tokens.Color.BorderHairline
    Box(
        Modifier
            .size(30.dp)
            .crispCapsuleSurface(
                bgProvider = { bgState.value },
                borderProvider = { borderHairline },
            )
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
    val borderHairline = Tokens.Color.BorderHairline
    Row(
        Modifier
            .height(30.dp)
            .crispCapsuleSurface(
                bgProvider = { bgState.value },
                borderProvider = { borderHairline },
            )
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
        val dialogShape = RoundedCornerShape(Tokens.Radius.Dialog)
        // CONSTRAINT: 弹窗外层直接用 Column + clip + background(PanelCanvas)，避免 Material3 Surface 内部
        // graphicsLayer 与外层 popoverEnterMotion(ModulateAlpha) 嵌套时在 Skia 丢失外层画布底色。
        Column(
            Modifier
                .width(448.dp)
                .popoverEnterMotion(reduced = LocalReduceMotion.current, offsetYDp = 8f)
                .softDropShadow(
                    elevation = 22.dp,
                    cornerRadius = Tokens.Radius.Dialog,
                    offsetY = 8.dp,
                    color = Color(0x24000000),
                )
                .clip(dialogShape)
                .background(Tokens.Color.PanelCanvas)
                .padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
                Box(Modifier.fillMaxWidth()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 36.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        MixText(
                            "管理书架分类",
                            style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                            color = Tokens.Color.TextPrimary,
                            textAlign = TextAlign.Center,
                        )
                        MixText(
                            "共 ${categories.size} 个自定义分类 · 支持新建、重命名与删除",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Box(Modifier.align(Alignment.TopEnd)) {
                        DialogCloseIconButton(onClick = onDismiss)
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
                    val listState = rememberLazyListState()
                    Box(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxWidth().padding(end = 10.dp),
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
                        VerticalScrollbar(
                            adapter = rememberScrollbarAdapter(listState),
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        )
                    }
                }

                errorMsg?.let { msg ->
                    MixText(msg, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CategoryPrimaryPillButton(
                        text = "完成",
                        enabled = true,
                        onClick = onDismiss,
                        minWidth = 112.dp,
                    )
                }
            }
        }

    pendingDeleteCategory?.let { target ->
        val count = categoryCounts[target.id] ?: 0
        Dialog(
            onDismissRequest = { pendingDeleteCategory = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            val confirmShape = RoundedCornerShape(Tokens.Radius.Dialog)
            Column(
                Modifier
                    .width(360.dp)
                    .popoverEnterMotion(reduced = LocalReduceMotion.current, offsetYDp = 8f)
                    .softDropShadow(
                        elevation = 22.dp,
                        cornerRadius = Tokens.Radius.Dialog,
                        offsetY = 8.dp,
                        color = Color(0x24000000),
                    )
                    .clip(confirmShape)
                    .background(Tokens.Color.PanelCanvas)
                    .padding(horizontal = 24.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MixText(
                    "删除分类「${target.name}」？",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                    textAlign = TextAlign.Center,
                )
                MixText(
                    if (count > 0) "该分类下有 $count 部漫画，仅移出此分类，书架漫画不受影响。"
                    else "删除后不可恢复。",
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                    textAlign = TextAlign.Center,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CategorySecondaryPillButton(
                        text = "取消",
                        onClick = { pendingDeleteCategory = null },
                        minWidth = 96.dp,
                    )
                    CategoryDangerPillButton(
                        text = "删除分类",
                        onClick = {
                            if (editingId == target.id) editingId = null
                            pendingDeleteCategory = null
                            onDelete(target.id)
                        },
                        minWidth = 104.dp,
                    )
                }
            }
        }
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
    minWidth: Dp = 64.dp,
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
            .widthIn(min = minWidth)
            .height(36.dp)
            .pressScale(interaction, reduced)
            .clip(RoundedCornerShape(Tokens.Radius.PanelControl))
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
private fun CategorySecondaryPillButton(
    text: String,
    onClick: () -> Unit,
    minWidth: Dp = 64.dp,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard) else Tokens.Color.PanelCard,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .widthIn(min = minWidth)
            .height(36.dp)
            .pressScale(interaction, reduced)
            .clip(RoundedCornerShape(Tokens.Radius.PanelControl))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = Tokens.Color.TextPrimary,
        )
    }
}

@Composable
private fun CategoryDangerPillButton(
    text: String,
    onClick: () -> Unit,
    minWidth: Dp = 64.dp,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.DangerHover else Tokens.Color.Danger,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .widthIn(min = minWidth)
            .height(36.dp)
            .pressScale(interaction, reduced)
            .clip(RoundedCornerShape(Tokens.Radius.PanelControl))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
            color = Color.White,
        )
    }
}

@Composable
internal fun AssignCategoryDialog(
    title: String,
    subtitle: String? = null,
    categories: List<MangaCategory>,
    initialSelectedIds: Set<String>,
    onCreateCategory: (String) -> Result<MangaCategory>,
    onSave: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedIds by remember(initialSelectedIds) { mutableStateOf(initialSelectedIds) }
    var draftName by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    fun submitCreateAndSelect() {
        if (draftName.isBlank()) return
        onCreateCategory(draftName).fold(
            onSuccess = { created ->
                selectedIds = selectedIds + created.id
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
        val dialogShape = RoundedCornerShape(Tokens.Radius.Dialog)
        Column(
            Modifier
                .width(420.dp)
                .popoverEnterMotion(reduced = LocalReduceMotion.current, offsetYDp = 8f)
                .softDropShadow(
                    elevation = 22.dp,
                    cornerRadius = Tokens.Radius.Dialog,
                    offsetY = 8.dp,
                    color = Color(0x24000000),
                )
                .clip(dialogShape)
                .background(Tokens.Color.PanelCanvas)
                .padding(horizontal = 22.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.fillMaxWidth()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 36.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    MixText(
                        text = title,
                        style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                        color = Tokens.Color.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        MixText(
                            text = subtitle,
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
                Box(Modifier.align(Alignment.TopEnd)) {
                    DialogCloseIconButton(onClick = onDismiss)
                }
            }

            if (categories.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(104.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                        .background(Tokens.Color.PanelCard),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        MixText(
                            "当前还没有自定义分类",
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.TextSecondary,
                        )
                        MixText(
                            "在下方输入名称即可快速新建并勾选",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                }
            } else {
                val listState = rememberLazyListState()
                Box(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxWidth().padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(categories, key = { it.id }) { cat ->
                            val checked = cat.id in selectedIds
                            val reduced = LocalReduceMotion.current
                            val rowInteraction = remember { MutableInteractionSource() }
                            val rowHovered by rowInteraction.collectIsHoveredAsState()
                            val rowBgState = rememberPacedColorState(
                                targetValue = when {
                                    checked -> Tokens.Color.AccentSoft.compositeOver(Tokens.Color.PanelCard)
                                    rowHovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard)
                                    else -> Tokens.Color.PanelCard
                                },
                                durationMs = Tokens.Motion.HoverMs,
                                reduced = reduced,
                            )
                            val checkBgState = rememberPacedColorState(
                                targetValue = if (checked) Tokens.Color.Accent else Tokens.Color.BgSunken,
                                durationMs = Tokens.Motion.HoverMs,
                                reduced = reduced,
                            )
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                                    .drawBehind { drawRect(rowBgState.value) }
                                    .hoverable(rowInteraction)
                                    .clickable(interactionSource = rowInteraction, indication = null) {
                                        selectedIds = if (checked) selectedIds - cat.id else selectedIds + cat.id
                                    }
                                    .padding(horizontal = 14.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                val checkBorderColor = Tokens.Color.BorderHairline
                                Box(
                                    Modifier
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .drawBehind {
                                            drawCircle(checkBgState.value)
                                            if (!checked) {
                                                drawCircle(
                                                    color = checkBorderColor,
                                                    radius = size.minDimension / 2f - 0.75.dp.toPx(),
                                                    style = Stroke(width = 1.5.dp.toPx()),
                                                )
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (checked) {
                                        val checkTint = Tokens.Color.OnAccent
                                        Canvas(Modifier.size(11.dp)) {
                                            val strokePx = 1.8.dp.toPx()
                                            val mid = Offset(size.width * 0.42f, size.height * 0.78f)
                                            drawLine(
                                                color = checkTint,
                                                start = Offset(size.width * 0.16f, size.height * 0.52f),
                                                end = mid,
                                                strokeWidth = strokePx,
                                                cap = StrokeCap.Round,
                                            )
                                            drawLine(
                                                color = checkTint,
                                                start = mid,
                                                end = Offset(size.width * 0.86f, size.height * 0.24f),
                                                strokeWidth = strokePx,
                                                cap = StrokeCap.Round,
                                            )
                                        }
                                    }
                                }
                                MixText(
                                    text = cat.name,
                                    style = Tokens.Type.Body.toTextStyle().copy(
                                        fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                    color = if (checked) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    )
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
                    placeholder = "新建分类并勾选，回车快速添加…",
                    modifier = Modifier
                        .weight(1f)
                        .onPreviewKeyEvent { e ->
                            if (e.type == KeyEventType.KeyDown && (e.key == Key.Enter || e.key == Key.NumPadEnter)) {
                                submitCreateAndSelect()
                                true
                            } else {
                                false
                            }
                        },
                )
                CategoryPrimaryPillButton(
                    text = "新建",
                    enabled = draftName.isNotBlank(),
                    onClick = ::submitCreateAndSelect,
                )
            }

            errorMsg?.let { msg ->
                MixText(
                    msg,
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.Danger,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CategorySecondaryPillButton(
                    text = "取消",
                    onClick = onDismiss,
                    minWidth = 96.dp,
                )
                CategoryPrimaryPillButton(
                    text = "保存",
                    enabled = true,
                    onClick = { onSave(selectedIds) },
                    minWidth = 108.dp,
                )
            }
        }
    }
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
