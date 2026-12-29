package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.abs
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.LOCKED_DOCK_ITEMS
import app.gamanga.desktop.core.isDockItemHidden
import app.gamanga.desktop.core.isLocalLibraryDockButtonVisible
import app.gamanga.desktop.core.orderedDockCandidatesFor
import app.gamanga.desktop.core.visibleDockItemsFor
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.NavItem
import app.gamanga.desktop.ui.shell.icon
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

@Composable
internal fun DockCustomizationCard(
    appMode: AppModeSettings,
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val candidates = remember(appMode.pureLocalMode, appMode.dockOrder) {
        orderedDockCandidatesFor(appMode)
    }
    // CONSTRAINT: dragOrder 必须保持单一 MutableState 实例（不可按 candidates 重建），
    // 否则外部 candidates 更新后 pointerInput 闭包会继续写入已废弃的旧状态槽，导致二次起拖原地回弹。
    var dragOrder by remember { mutableStateOf(candidates) }
    var lastSyncedCandidates by remember { mutableStateOf(candidates) }
    var draggingItem by remember { mutableStateOf<NavItem?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    if (lastSyncedCandidates != candidates && draggingItem == null) {
        lastSyncedCandidates = candidates
        dragOrder = candidates
    }

    val density = LocalDensity.current
    val rowHeightPx = with(density) { 46.dp.toPx() }
    val rowPitchPx = with(density) { 52.dp.toPx() }
    val handleZoneWidthPx = with(density) { 80.dp.toPx() }
    val dragThresholdPx = with(density) { 3.dp.toPx() }
    val currentDragOrder by rememberUpdatedState(dragOrder)
    val currentCandidates by rememberUpdatedState(candidates)
    val reduced = LocalReduceMotion.current

    val previewMode = remember(appMode, dragOrder) {
        appMode.copy(dockOrder = dragOrder.map { it.name })
    }
    val previewVisible = remember(previewMode) { visibleDockItemsFor(previewMode) }

    fun toggleVisibility(item: NavItem, visible: Boolean) {
        if (item in LOCKED_DOCK_ITEMS) return
        AppModeStore.update(repository) { current ->
            if (item == NavItem.HISTORY && current.pureLocalMode) {
                current.copy(pureLocalShowHistory = visible)
            } else {
                val nextHidden = current.dockHiddenItems.toMutableSet()
                if (visible) nextHidden.remove(item.name) else nextHidden.add(item.name)
                current.copy(dockHiddenItems = nextHidden)
            }
        }
        say(
            if (visible) "已在菜单栏显示「${item.label}」"
            else "已从菜单栏隐藏「${item.label}」",
            false,
        )
    }

    fun commitOrder(newOrder: List<NavItem>) {
        AppModeStore.update(repository) { current ->
            current.copy(dockOrder = newOrder.map { it.name })
        }
        say("已更新菜单栏图标排序", false)
    }
    val currentCommitOrder by rememberUpdatedState(::commitOrder)

    SettingsCard(cardKey = "general.dock") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = Tokens.Layout.SettingsCardPaddingH,
                    vertical = Tokens.Layout.SettingsStackRowPaddingV,
                ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    MixText(
                        text = "菜单栏定制",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 14.sp,
                        style = Tokens.Type.Body.copy(size = 14.sp, weight = FontWeight.SemiBold).toTextStyle(),
                    )
                    MixText(
                        text = "拖动行首把手调整图标顺序，右侧开关控制显隐，书架与设置常驻。",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.toTextStyle(),
                    )
                }

                SettingsButton(
                    onClick = {
                        AppModeStore.update(repository) { current ->
                            current.copy(
                                showRecommend = true,
                                dockHiddenItems = emptySet(),
                                dockOrder = emptyList(),
                                pureLocalShowHistory = false,
                            )
                        }
                        say("已恢复菜单栏默认图标与排序", false)
                    },
                ) {
                    MixText(
                        text = "恢复默认",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 12.sp,
                        style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                    )
                }
            }

            // 实时 Dock 胶囊预览
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Tokens.Color.BgBase)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(14.dp))
                    .padding(vertical = 12.dp, horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (previewMode.showRecommend) {
                        MiniDockCircle(icon = DockIcons.Sparkle, label = "推荐")
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                            .background(Tokens.Color.BgElevatedSolid)
                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        previewVisible.forEachIndexed { idx, item ->
                            val isActive = idx == 0
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(if (isActive) Tokens.Color.Accent else Color.Transparent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = item.icon,
                                    contentDescription = item.label,
                                    tint = if (isActive) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                    if (isLocalLibraryDockButtonVisible(previewMode)) {
                        MiniDockCircle(icon = DockIcons.Folder, label = "本地书库")
                    }
                }
            }

            // 顶部固定项：显示 Bangumi 推荐页（不可拖动，仅提供开关）
            FixedDockToggleRow(
                icon = DockIcons.Sparkle,
                title = "显示 Bangumi 推荐页",
                checked = appMode.showRecommend,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { it.copy(showRecommend = checked) }
                    say(
                        if (checked) "已显示 Bangumi 推荐页入口"
                        else "已隐藏 Bangumi 推荐页入口",
                        false,
                    )
                },
            )

            // 可拖拽排序 + 显隐开关列表
            // CONSTRAINT: 拖拽手势统一挂载在静止的外层 Column 坐标系中并立即消费 Press/Move，
            // 防止父级 verticalScroll 或行序重排抢占/取消手势导致抽搐回弹；换位采用 0.55 行距迟滞防边界抖动。
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(rowPitchPx, rowHeightPx, handleZoneWidthPx, dragThresholdPx) {
                        awaitEachGesture {
                            val downEvent = awaitPointerEvent(PointerEventPass.Main)
                            if (downEvent.type != PointerEventType.Press) return@awaitEachGesture
                            if (!downEvent.buttons.isPrimaryPressed || downEvent.buttons.isSecondaryPressed) {
                                return@awaitEachGesture
                            }
                            val down = downEvent.changes.firstOrNull() ?: return@awaitEachGesture
                            if (down.isConsumed || !down.pressed) return@awaitEachGesture
                            if (down.position.x > handleZoneWidthPx) return@awaitEachGesture

                            val startList = currentDragOrder
                            val hitIndex = (down.position.y / rowPitchPx).toInt()
                            if (hitIndex !in startList.indices) return@awaitEachGesture
                            val offsetInRow = down.position.y - hitIndex * rowPitchPx
                            if (offsetInRow < 0f || offsetInRow > rowHeightPx) return@awaitEachGesture

                            down.consume()
                            val pointerId = down.id
                            val item = startList[hitIndex]
                            val startY = down.position.y
                            var started = false
                            var latestOrder = startList

                            fun updatePosition(pointerY: Float) {
                                val visualTopY = pointerY - offsetInRow
                                val (nextOrder, nextOffsetY) = computeDockDragStep(
                                    order = latestOrder,
                                    item = item,
                                    visualTopY = visualTopY,
                                    rowPitchPx = rowPitchPx,
                                )
                                if (nextOrder !== latestOrder) {
                                    latestOrder = nextOrder
                                    dragOrder = nextOrder
                                }
                                dragOffsetY = nextOffsetY
                            }

                            var finished = false
                            try {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Main)
                                    val change = event.changes.firstOrNull { it.id == pointerId }
                                    if (change == null) {
                                        if (event.type == PointerEventType.Release && event.changes.none { it.pressed }) {
                                            finished = true
                                            break
                                        }
                                        continue
                                    }
                                    val localY = change.position.y
                                    if (!change.pressed) {
                                        if (started) {
                                            change.consume()
                                        }
                                        finished = true
                                        break
                                    }
                                    change.consume()
                                    if (!started) {
                                        if (abs(localY - startY) >= dragThresholdPx) {
                                            started = true
                                            draggingItem = item
                                            updatePosition(localY)
                                        }
                                    } else {
                                        updatePosition(localY)
                                    }
                                }
                            } finally {
                                draggingItem = null
                                dragOffsetY = 0f
                                if (finished && started) {
                                    if (latestOrder != currentCandidates) {
                                        currentCommitOrder(latestOrder)
                                    }
                                } else if (started) {
                                    dragOrder = currentCandidates
                                }
                            }
                        }
                    },
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                dragOrder.forEachIndexed { index, item ->
                    key(item) {
                        val isLocked = item in LOCKED_DOCK_ITEMS
                        val visible = !isDockItemHidden(item, appMode)
                        val isDragging = draggingItem == item
                        val interaction = remember { MutableInteractionSource() }
                        val hovered by interaction.collectIsHoveredAsState()

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .zIndex(if (isDragging) 2f else 0f),
                        ) {
                            Row(
                                modifier = Modifier
                                    .matchParentSize()
                                    .graphicsLayer {
                                        if (isDragging) {
                                            translationY = dragOffsetY
                                            val s = if (reduced) 1f else 1.015f
                                            scaleX = s
                                            scaleY = s
                                        }
                                    }
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(
                                        when {
                                            isDragging -> Tokens.Color.BgElevatedSolid
                                            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgBase)
                                            else -> Tokens.Color.BgBase
                                        }
                                    )
                                    .border(
                                        1.dp,
                                        if (isDragging) Tokens.Color.Accent else Tokens.Color.BorderHairline,
                                        RoundedCornerShape(12.dp),
                                    )
                                    .hoverable(interaction, enabled = draggingItem == null)
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                // 拖拽把手视觉指示
                                Box(
                                    modifier = Modifier
                                        .size(28.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .pointerHoverIcon(PointerIcon.Hand),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    MixText(
                                        text = "⋮⋮",
                                        color = if (isDragging) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                                        fontSize = 13.sp,
                                        style = Tokens.Type.Caption.copy(weight = FontWeight.Bold).toTextStyle(),
                                    )
                                }

                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.label,
                                tint = if (visible) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                                modifier = Modifier.size(18.dp),
                            )

                            if (item == NavItem.BROWSE) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MixText(
                                        text = item.label,
                                        color = if (visible) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                                        fontSize = 13.sp,
                                        style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.Medium).toTextStyle(),
                                    )
                                    MixText(
                                        text = "/",
                                        color = Tokens.Color.TextTertiary.copy(alpha = 0.6f),
                                        fontSize = 12.sp,
                                        style = Tokens.Type.Micro.toTextStyle(),
                                    )
                                    Icon(
                                        imageVector = DockIcons.Discover,
                                        contentDescription = NavItem.DISCOVER.label,
                                        tint = if (visible) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    MixText(
                                        text = NavItem.DISCOVER.label,
                                        color = if (visible) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                                        fontSize = 13.sp,
                                        style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.Medium).toTextStyle(),
                                    )
                                }
                            } else {
                                MixText(
                                    text = item.label,
                                    color = if (visible) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                                    fontSize = 13.sp,
                                    style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.Medium).toTextStyle(),
                                    modifier = Modifier.weight(1f),
                                )
                            }

                            if (isLocked) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                        .background(Tokens.Color.BgSunken)
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                ) {
                                    MixText(
                                        text = "常驻",
                                        color = Tokens.Color.TextTertiary,
                                        fontSize = 10.sp,
                                        style = Tokens.Type.Micro.toTextStyle(),
                                    )
                                }
                            } else if (item == NavItem.STATS && !visible) {
                                MixText(
                                    text = "仍可从书架小框进入",
                                    color = Tokens.Color.TextTertiary,
                                    fontSize = 10.sp,
                                    style = Tokens.Type.Micro.toTextStyle(),
                                )
                            }

                            // 辅助上下微调按钮（便于触控板/键盘点击微调）
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                OrderStepButton(
                                    label = "↑",
                                    enabled = index > 0,
                                    onClick = {
                                        if (index > 0) {
                                            val next = dragOrder.toMutableList()
                                            val moved = next.removeAt(index)
                                            next.add(index - 1, moved)
                                            dragOrder = next
                                            commitOrder(next)
                                        }
                                    },
                                )
                                OrderStepButton(
                                    label = "↓",
                                    enabled = index < dragOrder.lastIndex,
                                    onClick = {
                                        if (index < dragOrder.lastIndex) {
                                            val next = dragOrder.toMutableList()
                                            val moved = next.removeAt(index)
                                            next.add(index + 1, moved)
                                            dragOrder = next
                                            commitOrder(next)
                                        }
                                    },
                                )
                            }

                            Spacer(Modifier.width(2.dp))

                                SettingsSwitch(
                                    checked = visible,
                                    enabled = !isLocked,
                                    onCheckedChange = { checked -> toggleVisibility(item, checked) },
                                )
                            }
                        }
                    }
                }
            }

            // 底部固定项：显示本地书库快捷图标（不可拖动，仅提供开关）
            if (!appMode.pureLocalMode) {
                val localVisible = isLocalLibraryDockButtonVisible(appMode)
                FixedDockToggleRow(
                    icon = DockIcons.Folder,
                    title = "显示本地书库快捷图标",
                    checked = localVisible,
                    onCheckedChange = { checked -> toggleVisibility(NavItem.LOCAL_LIBRARY, checked) },
                )
            }
        }
    }
}

@Composable
private fun FixedDockToggleRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Tokens.Color.BgBase)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Spacer(Modifier.width(28.dp))
        Icon(
            imageVector = icon,
            contentDescription = title,
            tint = if (checked) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
            modifier = Modifier.size(18.dp),
        )
        MixText(
            text = title,
            color = if (checked) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
            fontSize = 13.sp,
            style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.Medium).toTextStyle(),
            modifier = Modifier.weight(1f),
        )
        SettingsSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun MiniDockCircle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Tokens.Color.TextSecondary,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun OrderStepButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (hovered && enabled) Tokens.Color.HoverNeutral else Color.Transparent)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .hoverable(interaction)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = if (enabled) Tokens.Color.TextSecondary else Tokens.Color.TextTertiary.copy(alpha = 0.35f),
            fontSize = 11.sp,
            style = Tokens.Type.Micro.toTextStyle(),
        )
    }
}

internal fun computeDockDragStep(
    order: List<NavItem>,
    item: NavItem,
    visualTopY: Float,
    rowPitchPx: Float,
    stepThresholdRatio: Float = 0.55f,
): Pair<List<NavItem>, Float> {
    var currentIndex = order.indexOf(item)
    if (currentIndex < 0 || rowPitchPx <= 0f) return order to 0f
    val clampedTopY = visualTopY.coerceIn(0f, order.lastIndex * rowPitchPx)
    var next = order
    while (currentIndex < next.lastIndex && clampedTopY > (currentIndex + stepThresholdRatio) * rowPitchPx) {
        val mutable = next.toMutableList()
        mutable.removeAt(currentIndex)
        mutable.add(currentIndex + 1, item)
        next = mutable
        currentIndex += 1
    }
    while (currentIndex > 0 && clampedTopY < (currentIndex - stepThresholdRatio) * rowPitchPx) {
        val mutable = next.toMutableList()
        mutable.removeAt(currentIndex)
        mutable.add(currentIndex - 1, item)
        next = mutable
        currentIndex -= 1
    }
    val offsetY = clampedTopY - currentIndex * rowPitchPx
    return next to offsetY
}
