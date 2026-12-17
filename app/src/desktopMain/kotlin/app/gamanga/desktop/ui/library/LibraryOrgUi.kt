package app.gamanga.desktop.ui.library

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.data.FavoriteFilter
import app.gamanga.desktop.data.ReadStatusFilter
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.data.TagFilterMode
import app.gamanga.desktop.data.cleanTagName
import app.gamanga.desktop.data.normalizeTagKey
import app.gamanga.desktop.model.MangaCategory
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.model.SmartCollection
import kotlin.math.min
import app.gamanga.desktop.source.BangumiClient
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.ToolbarIconToggleButton
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.launch

/** 主页标签与智能合集筛选抽屉开关按钮（白底纯图标 + 激活态仅图标变色 + 水滴提示气泡）。 */
@Composable
internal fun LibraryFilterToggleButton(
    expanded: Boolean,
    hasActiveFilter: Boolean,
    onClick: () -> Unit,
) {
    ToolbarIconToggleButton(
        icon = DockIcons.Tag,
        tooltip = if (expanded) "收起筛选栏" else "标签与智能合集筛选",
        active = expanded || hasActiveFilter,
        onClick = onClick,
        size = 32.dp,
        iconSize = 15.dp,
        showDot = hasActiveFilter && !expanded,
    )
}

/** 主页左侧挤推式标签与智能合集筛选抽屉。 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun LibraryFilterDrawer(
    smartCollections: List<SmartCollection>,
    activeSmartCollectionId: String?,
    tags: List<MangaTag>,
    selectedTagIds: Set<String>,
    tagMode: TagFilterMode,
    canSaveSmartCollection: Boolean,
    onSelectSmartCollection: (SmartCollection?) -> Unit,
    onDeleteSmartCollection: (String) -> Unit,
    onToggleTag: (String) -> Unit,
    onDeleteTag: (String) -> Unit,
    onReorderTags: (List<String>) -> Unit,
    onToggleTagMode: () -> Unit,
    onClearTags: () -> Unit,
    onOpenSaveSmartCollection: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeFilterCount = (if (activeSmartCollectionId != null) 1 else 0) + selectedTagIds.size
    val reduced = LocalReduceMotion.current
    val density = LocalDensity.current
    val shadowWidth = 26.dp
    // 非纯白浅色主题（BgBase 与 PanelCanvas 同为 #F6F6F8）提亮抽屉底色为纯白 PanelCard，
    // 纯白主题（#F4F4F5 on #FFFFFF）与深色主题（#1C1C1F on #121214）沿用 PanelCanvas 以保持清晰层级。
    val isBrightDrawer = !Tokens.Color.IsDark && Tokens.Color.PanelCanvas == Tokens.Color.BgBase
    val drawerBg = if (isBrightDrawer) Tokens.Color.PanelCard else Tokens.Color.PanelCanvas
    val drawerCardBg = if (isBrightDrawer) Tokens.Color.BgBase else Tokens.Color.PanelCard
    // 5 套主题下均与 drawerBg / drawerCardBg 保持清晰悬停层次（避免纯白 HoverNeutral=#F4F4F5 与抽屉底色重合）
    val drawerHoverBg = if (Tokens.Color.IsDark) Tokens.Color.HoverNeutral else Color.Black.copy(alpha = 0.055f)
    val drawerChipHoverBg = if (Tokens.Color.IsDark) Tokens.Color.HoverNeutral else Color.Black.copy(alpha = 0.085f)

    var tagManageMode by remember { mutableStateOf(false) }
    var pendingDeleteTag by remember { mutableStateOf<MangaTag?>(null) }
    val orderedTags = remember { mutableStateListOf<MangaTag>() }
    var draggingTagId by remember { mutableStateOf<String?>(null) }
    var dragDelta by remember { mutableStateOf(Offset.Zero) }
    val chipBounds = remember { mutableStateMapOf<String, Rect>() }

    LaunchedEffect(tags.isEmpty()) {
        if (tags.isEmpty()) tagManageMode = false
    }
    LaunchedEffect(tags, draggingTagId) {
        if (draggingTagId == null) {
            orderedTags.clear()
            orderedTags.addAll(tags)
        }
    }
    LaunchedEffect(tagManageMode) {
        if (!tagManageMode) {
            draggingTagId = null
            dragDelta = Offset.Zero
        }
    }

    // 动森风格非对称有机大弧度右侧轮廓：右上饱满圆弧 + 右缘微丰盈有机曲线 + 右下大幅收弧
    val drawerShape = remember(density) {
        GenericShape { size, _ ->
            val w = size.width
            val h = size.height
            val topX = min(w * 0.34f, with(density) { 64.dp.toPx() })
            val topY = min(h * 0.12f, with(density) { 68.dp.toPx() })
            val botX = min(w * 0.56f, with(density) { 108.dp.toPx() })
            val botY = min(h * 0.22f, with(density) { 128.dp.toPx() })
            val midRightEndY = (h - botY).coerceAtLeast(topY + 1f)

            moveTo(0f, 0f)
            lineTo((w - topX).coerceAtLeast(0f), 0f)
            // 右上饱满有机弧
            cubicTo(
                w - topX * 0.30f, 0f,
                w, topY * 0.28f,
                w, topY,
            )
            // 右侧微弧线过渡（温和自然，避免呆板直线）
            cubicTo(
                w, topY + (midRightEndY - topY) * 0.35f,
                w * 0.992f, topY + (midRightEndY - topY) * 0.72f,
                w * 0.985f, midRightEndY,
            )
            // 右下动森风大扫弧
            cubicTo(
                w * 0.965f, h - botY * 0.30f,
                w - botX * 0.28f, h,
                (w - botX).coerceAtLeast(0f), h,
            )
            lineTo(0f, h)
            close()
        }
    }

    Box(
        modifier
            .fillMaxHeight()
            .padding(top = 18.dp, bottom = 18.dp, end = shadowWidth),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .shadow(
                    elevation = if (Tokens.Color.IsDark) 24.dp else 22.dp,
                    shape = drawerShape,
                    clip = false,
                    ambientColor = Color.Black.copy(alpha = if (Tokens.Color.IsDark) 0.48f else 0.14f),
                    spotColor = Color.Black.copy(alpha = if (Tokens.Color.IsDark) 0.56f else 0.22f),
                )
                .clip(drawerShape)
                .background(drawerBg)
                .padding(top = 66.dp, bottom = 78.dp, start = 16.dp, end = 20.dp),
        ) {
                // 顶栏：标题 + 简洁计数 + 重置/收起
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MixText(
                        text = "筛选",
                        style = Tokens.Type.Subtitle.toTextStyle().copy(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Tokens.Color.TextPrimary,
                    )
                    if (activeFilterCount > 0) {
                        MixText(
                            text = "· $activeFilterCount",
                            style = Tokens.Type.Caption.toTextStyle().copy(
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = Tokens.Color.AccentText,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (activeFilterCount > 0) {
                        DrawerInlineAction(
                            text = "重置",
                            color = Tokens.Color.TextSecondary,
                            hoverBg = drawerHoverBg,
                            reduced = reduced,
                            onClick = {
                                if (activeSmartCollectionId != null) onSelectSmartCollection(null)
                                if (selectedTagIds.isNotEmpty()) onClearTags()
                            },
                        )
                    }
                    val closeInteraction = remember { MutableInteractionSource() }
                    val closeHovered by closeInteraction.collectIsHoveredAsState()
                    val closeBg by animateColorAsState(
                        targetValue = if (closeHovered) drawerHoverBg else drawerHoverBg.copy(alpha = 0f),
                        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
                        label = "drawerCloseBg",
                    )
                    TooltipArea(
                        tooltip = { OrgTooltipBubble("收起筛选栏") },
                        delayMillis = 350,
                        tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 20.dp)),
                    ) {
                        Box(
                            Modifier
                                .size(28.dp)
                                .pressScale(closeInteraction, reduced)
                                .clip(CircleShape)
                                .background(closeBg)
                                .hoverable(closeInteraction)
                                .clickable(interactionSource = closeInteraction, indication = null, onClick = onClose),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = DockIcons.Close,
                                contentDescription = "收起筛选栏",
                                tint = if (closeHovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    // 分组 1：智能合集（外深内浅无边框层次，选中态纯白卡 + 左侧细指示条）
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MixText(
                                text = "智能合集",
                                style = Tokens.Type.Micro.toTextStyle().copy(
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.4.sp,
                                ),
                                color = Tokens.Color.TextTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            DrawerInlineAction(
                                text = if (canSaveSmartCollection && activeSmartCollectionId == null) "+ 存当前" else "+ 新建",
                                color = Tokens.Color.AccentText,
                                hoverBg = drawerHoverBg,
                                reduced = reduced,
                                onClick = onOpenSaveSmartCollection,
                            )
                        }
                        if (smartCollections.isEmpty()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Tokens.Radius.Control))
                                    .background(drawerCardBg)
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                            ) {
                                MixText(
                                    text = "点击「+ 新建」按阅读状态、收藏、分类或标签自动归类",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                )
                            }
                        } else {
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                smartCollections.forEach { sc ->
                                    val selected = activeSmartCollectionId == sc.id
                                    SmartCollectionRow(
                                        label = sc.name,
                                        selected = selected,
                                        selectedBg = drawerCardBg,
                                        hoverBg = drawerHoverBg,
                                        reduced = reduced,
                                        onClick = { onSelectSmartCollection(if (selected) null else sc) },
                                        onDelete = { onDeleteSmartCollection(sc.id) },
                                    )
                                }
                            }
                        }
                    }

                    // 分组间极细淡色分隔线（直接使用 BorderHairline，不放大 alpha）
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 2.dp)
                            .height(1.dp)
                            .background(Tokens.Color.BorderHairline),
                    )

                    // 分组 2：标签多选筛选 + 分段 AND/OR 切换
                    Column(
                        Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MixText(
                                text = "标签",
                                style = Tokens.Type.Micro.toTextStyle().copy(
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.4.sp,
                                ),
                                color = Tokens.Color.TextTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            if (!tagManageMode && selectedTagIds.size >= 2) {
                                TagModeSegmented(
                                    mode = tagMode,
                                    trackBg = drawerCardBg,
                                    reduced = reduced,
                                    onToggle = onToggleTagMode,
                                )
                            }
                            if (!tagManageMode && selectedTagIds.isNotEmpty()) {
                                DrawerInlineAction(
                                    text = "清空",
                                    color = Tokens.Color.AccentText,
                                    hoverBg = drawerHoverBg,
                                    reduced = reduced,
                                    onClick = onClearTags,
                                )
                            }
                            if (tags.isNotEmpty()) {
                                DrawerInlineAction(
                                    text = if (tagManageMode) "完成" else "管理",
                                    color = if (tagManageMode) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                                    hoverBg = drawerHoverBg,
                                    reduced = reduced,
                                    onClick = { tagManageMode = !tagManageMode },
                                )
                            }
                        }
                        if (tags.isEmpty()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(Tokens.Radius.Control))
                                    .background(drawerCardBg)
                                    .padding(horizontal = 12.dp, vertical = 12.dp),
                            ) {
                                MixText(
                                    text = "暂无标签，可在漫画详情页或右键菜单添加",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                )
                            }
                        } else {
                            if (tagManageMode) {
                                MixText(
                                    text = "拖动标签调整顺序，点击 × 删除",
                                    style = Tokens.Type.Micro.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                    modifier = Modifier.padding(horizontal = 2.dp),
                                )
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                orderedTags.forEach { tag ->
                                    key(tag.id) {
                                        val selected = tag.id in selectedTagIds
                                        val isDragging = draggingTagId == tag.id
                                        val dragShadowPx = if (Tokens.Color.IsDark) 10f else 6f
                                        DrawerTagChip(
                                            label = tag.name,
                                            selected = selected,
                                            unselectedBg = drawerCardBg,
                                            hoverBg = drawerChipHoverBg,
                                            manageMode = tagManageMode,
                                            dragging = isDragging,
                                            reduced = reduced,
                                            onClick = { onToggleTag(tag.id) },
                                            onRequestDelete = { pendingDeleteTag = tag },
                                            modifier = Modifier
                                                .zIndex(if (isDragging) 10f else 0f)
                                                .onGloballyPositioned { coords ->
                                                    chipBounds[tag.id] = coords.boundsInParent()
                                                }
                                                .graphicsLayer {
                                                    if (isDragging) {
                                                        translationX = dragDelta.x
                                                        translationY = dragDelta.y
                                                        val s = if (reduced) 1f else 1.04f
                                                        scaleX = s
                                                        scaleY = s
                                                        shadowElevation = dragShadowPx
                                                    }
                                                }
                                                .then(
                                                    if (tagManageMode) {
                                                        Modifier
                                                            .pointerHoverIcon(PointerIcon.Hand)
                                                            .pointerInput(tag.id, tagManageMode) {
                                                                detectDragGestures(
                                                                    onDragStart = {
                                                                        draggingTagId = tag.id
                                                                        dragDelta = Offset.Zero
                                                                    },
                                                                    onDragEnd = {
                                                                        if (draggingTagId == tag.id) {
                                                                            onReorderTags(orderedTags.map { it.id })
                                                                            draggingTagId = null
                                                                            dragDelta = Offset.Zero
                                                                        }
                                                                    },
                                                                    onDragCancel = {
                                                                        if (draggingTagId == tag.id) {
                                                                            orderedTags.clear()
                                                                            orderedTags.addAll(tags)
                                                                            draggingTagId = null
                                                                            dragDelta = Offset.Zero
                                                                        }
                                                                    },
                                                                    onDrag = { change, dragAmount ->
                                                                        change.consume()
                                                                        if (draggingTagId != tag.id) return@detectDragGestures
                                                                        dragDelta += dragAmount
                                                                        val currentRect = chipBounds[tag.id] ?: return@detectDragGestures
                                                                        val center = currentRect.center + dragDelta
                                                                        val targetId = chipBounds.entries.firstOrNull { (otherId, rect) ->
                                                                            otherId != tag.id && rect.contains(center)
                                                                        }?.key
                                                                        if (targetId != null) {
                                                                            val fromIdx = orderedTags.indexOfFirst { it.id == tag.id }
                                                                            val toIdx = orderedTags.indexOfFirst { it.id == targetId }
                                                                            if (fromIdx != -1 && toIdx != -1 && fromIdx != toIdx) {
                                                                                val targetRect = chipBounds[targetId]
                                                                                val moved = orderedTags.removeAt(fromIdx)
                                                                                orderedTags.add(toIdx, moved)
                                                                                if (targetRect != null) {
                                                                                    dragDelta -= (targetRect.center - currentRect.center)
                                                                                }
                                                                            }
                                                                        }
                                                                    },
                                                                )
                                                            }
                                                    } else {
                                                        Modifier
                                                    },
                                                ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        pendingDeleteTag?.let { target ->
            DeleteTagConfirmDialog(
                tagName = target.name,
                onDismiss = { pendingDeleteTag = null },
                onConfirm = {
                    onDeleteTag(target.id)
                    pendingDeleteTag = null
                },
            )
        }
    }

@Composable
private fun DrawerInlineAction(
    text: String,
    color: Color,
    hoverBg: Color,
    reduced: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = if (hovered) hoverBg else hoverBg.copy(alpha = 0f),
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "drawerInlineActionBg",
    )
    MixText(
        text = text,
        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
        color = if (hovered && color == Tokens.Color.TextSecondary) Tokens.Color.TextPrimary else color,
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(bg)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SmartCollectionRow(
    label: String,
    selected: Boolean,
    selectedBg: Color,
    hoverBg: Color,
    reduced: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val showDelete = selected || hovered
    val bg by animateColorAsState(
        targetValue = when {
            selected -> selectedBg
            hovered -> hoverBg
            else -> hoverBg.copy(alpha = 0f)
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "scRowBg",
    )
    val deleteAlpha by animateFloatAsState(
        targetValue = if (showDelete) 1f else 0f,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "scRowDelAlpha",
    )
    // 固定 38.dp 高度 + 常驻 22.dp 删除槽位（仅改变透明度与点击态），彻底杜绝 hover 时整行撑高导致下方标签区抖动
    Row(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(bg)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .width(3.dp)
                .height(14.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .background(
                    if (selected) Tokens.Color.Indicator else Tokens.Color.Indicator.copy(alpha = 0f),
                ),
        )
        MixText(
            text = label,
            style = Tokens.Type.Body.toTextStyle().copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                fontSize = 13.sp,
            ),
            color = if (selected) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val delInteraction = remember { MutableInteractionSource() }
        val delHovered by delInteraction.collectIsHoveredAsState()
        // 保持 TooltipArea 节点常驻以平滑播放 deleteAlpha 淡入淡出，仅在 showDelete 时绘制气泡
        TooltipArea(
            tooltip = {
                if (showDelete) OrgTooltipBubble("删除合集")
            },
            delayMillis = 400,
            tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 20.dp)),
        ) {
            Box(
                Modifier
                    .size(22.dp)
                    .graphicsLayer { alpha = deleteAlpha }
                    .clip(CircleShape)
                    .background(if (showDelete && delHovered) hoverBg else hoverBg.copy(alpha = 0f))
                    .hoverable(delInteraction, enabled = showDelete)
                    .clickable(
                        interactionSource = delInteraction,
                        indication = null,
                        enabled = showDelete,
                        onClick = onDelete,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Close,
                    contentDescription = "删除合集",
                    tint = if (delHovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                    modifier = Modifier.size(10.dp),
                )
            }
        }
    }
}

@Composable
private fun TagModeSegmented(
    mode: TagFilterMode,
    trackBg: Color,
    reduced: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(trackBg)
            .clickable(onClick = onToggle)
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(TagFilterMode.AND to "且", TagFilterMode.OR to "或").forEach { (m, text) ->
            val active = mode == m
            val bg by animateColorAsState(
                targetValue = if (active) Tokens.Color.Accent else Tokens.Color.Accent.copy(alpha = 0f),
                animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
                label = "tagModeSegBg",
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(bg)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = text,
                    style = Tokens.Type.Micro.toTextStyle().copy(
                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                    ),
                    color = if (active) Tokens.Color.OnAccent else Tokens.Color.TextTertiary,
                )
            }
        }
    }
}

@Composable
private fun DrawerTagChip(
    label: String,
    selected: Boolean,
    unselectedBg: Color,
    hoverBg: Color,
    manageMode: Boolean,
    dragging: Boolean,
    reduced: Boolean,
    onClick: () -> Unit,
    onRequestDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            !manageMode && selected -> Tokens.Color.Accent
            dragging || hovered -> hoverBg
            else -> unselectedBg
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "drawerTagBg",
    )
    val fg = when {
        !manageMode && selected -> Tokens.Color.OnAccent
        dragging || hovered -> Tokens.Color.TextPrimary
        else -> Tokens.Color.TextSecondary
    }
    Row(
        modifier
            .then(if (!manageMode) Modifier.pressScale(interaction, reduced) else Modifier)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(bg)
            .hoverable(interaction)
            .then(
                if (!manageMode) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = null,
                        onClick = onClick,
                    )
                } else {
                    Modifier
                },
            )
            .padding(
                start = 12.dp,
                end = if (manageMode) 6.dp else 12.dp,
                top = 6.dp,
                bottom = 6.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (!manageMode && selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = fg,
            maxLines = 1,
        )
        if (manageMode) {
            val closeInteraction = remember { MutableInteractionSource() }
            val closeHovered by closeInteraction.collectIsHoveredAsState()
            Box(
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(if (closeHovered) hoverBg else Color.Transparent)
                    .hoverable(closeInteraction)
                    .clickable(
                        interactionSource = closeInteraction,
                        indication = null,
                        onClick = onRequestDelete,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Close,
                    contentDescription = "删除标签「$label」",
                    tint = if (closeHovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                    modifier = Modifier.size(9.dp),
                )
            }
        }
    }
}

@Composable
private fun dialogInsetSurfaceColor(): Color =
    if (!Tokens.Color.IsDark && Tokens.Color.PanelCanvas == Tokens.Color.BgBase) {
        Tokens.Color.BgBase
    } else {
        Tokens.Color.BgSunken
    }

@Composable
private fun DeleteTagConfirmDialog(
    tagName: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val insetBg = dialogInsetSurfaceColor()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Card)
        Column(
            Modifier
                .width(340.dp)
                .shadow(Tokens.Elevation.Overlay, shape)
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MixText(
                text = "删除标签",
                style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                color = Tokens.Color.TextPrimary,
            )
            MixText(
                text = "确定删除标签「$tagName」吗？该标签将从所有漫画中移除，此操作无法撤销。",
                style = Tokens.Type.Body.toTextStyle(),
                color = Tokens.Color.TextSecondary,
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrgPillChip(
                    label = "取消",
                    selected = false,
                    accent = false,
                    unselectedBg = insetBg,
                    onClick = onDismiss,
                )
                Spacer(Modifier.width(8.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.Danger)
                        .clickable(onClick = onConfirm)
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    MixText(
                        text = "确认删除",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun OrgTooltipBubble(text: String) {
    Surface(
        shape = RoundedCornerShape(Tokens.Radius.Control),
        color = Tokens.Color.BgElevatedSolid,
        shadowElevation = Tokens.Elevation.Card,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Micro.toTextStyle(),
            color = Tokens.Color.TextPrimary,
            modifier = Modifier
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Control))
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun OrgPillChip(
    label: String,
    selected: Boolean,
    accent: Boolean,
    onClick: () -> Unit,
    unselectedBg: Color = Tokens.Color.PanelCard,
    trailingClose: (() -> Unit)? = null,
) {
    val reduced = LocalReduceMotion.current
    val bgTarget = when {
        selected && accent -> Tokens.Color.Accent
        selected -> Tokens.Color.AccentHover
        else -> unselectedBg
    }
    val fgTarget = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary
    val bg by animateColorAsState(
        targetValue = bgTarget,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "orgPillBg",
    )
    val fg by animateColorAsState(
        targetValue = fgTarget,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "orgPillFg",
    )
    Row(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = fg,
            maxLines = 1,
        )
        if (trailingClose != null) {
            Icon(
                imageVector = DockIcons.Close,
                contentDescription = "删除合集",
                tint = fg.copy(alpha = 0.85f),
                modifier = Modifier.size(11.dp).clickable(onClick = trailingClose),
            )
        }
    }
}

/** 新建/保存智能合集弹窗：支持直接配置阅读状态、收藏状态、分类与标签规则。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SaveSmartCollectionDialog(
    initialRule: SmartCollectionRule,
    categories: List<MangaCategory>,
    tags: List<MangaTag>,
    onDismiss: () -> Unit,
    onSave: (name: String, rule: SmartCollectionRule, pinned: Boolean) -> String?,
) {
    var name by remember { mutableStateOf("") }
    var pinned by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val insetBg = dialogInsetSurfaceColor()
    var readStatus by remember(initialRule) { mutableStateOf(initialRule.readStatus) }
    var favorite by remember(initialRule) { mutableStateOf(initialRule.favorite) }
    var selectedCategoryIds by remember(initialRule) {
        mutableStateOf(initialRule.includeAllCategoryIds + initialRule.includeAnyCategoryIds)
    }
    var selectedTagIds by remember(initialRule) {
        mutableStateOf(initialRule.includeAllTagIds + initialRule.includeAnyTagIds)
    }
    var tagMode by remember(initialRule) {
        mutableStateOf(
            if (initialRule.includeAnyTagIds.isNotEmpty() && initialRule.includeAllTagIds.isEmpty()) {
                TagFilterMode.OR
            } else {
                TagFilterMode.AND
            },
        )
    }

    val builtRule = remember(readStatus, favorite, selectedCategoryIds, selectedTagIds, tagMode, initialRule.excludeTagIds) {
        SmartCollectionRule(
            favorite = favorite,
            readStatus = readStatus,
            includeAllCategoryIds = selectedCategoryIds,
            includeAllTagIds = if (tagMode == TagFilterMode.AND) selectedTagIds else emptySet(),
            includeAnyTagIds = if (tagMode == TagFilterMode.OR) selectedTagIds else emptySet(),
            excludeTagIds = initialRule.excludeTagIds,
        )
    }
    val summary = remember(builtRule) {
        buildList {
            if (builtRule.favorite == FavoriteFilter.ONLY_FAVORITE) add("仅收藏")
            if (builtRule.favorite == FavoriteFilter.NOT_FAVORITE) add("未收藏")
            if (builtRule.readStatus != ReadStatusFilter.ALL) add(
                when (builtRule.readStatus) {
                    ReadStatusFilter.ALL -> ""
                    ReadStatusFilter.UNREAD -> "未读"
                    ReadStatusFilter.READING -> "在读"
                    ReadStatusFilter.COMPLETED -> "已读完"
                },
            )
            val catCount = builtRule.includeAllCategoryIds.size + builtRule.includeAnyCategoryIds.size
            if (catCount > 0) add("分类 $catCount 个")
            if (builtRule.includeAllTagIds.isNotEmpty()) add("标签 ${builtRule.includeAllTagIds.size} 个（且）")
            if (builtRule.includeAnyTagIds.isNotEmpty()) add("标签 ${builtRule.includeAnyTagIds.size} 个（或）")
            if (builtRule.excludeTagIds.isNotEmpty()) add("排除 ${builtRule.excludeTagIds.size} 个标签")
        }.joinToString(" · ").ifBlank { "全部书架（未限定条件）" }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Card)
        Column(
            Modifier
                .width(420.dp)
                .heightIn(max = 580.dp)
                .shadow(Tokens.Elevation.Overlay, shape)
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MixText(
                text = "新建智能合集",
                style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                color = Tokens.Color.TextPrimary,
            )
            MixText(
                text = "当前规则：$summary",
                style = Tokens.Type.Caption.toTextStyle(),
                color = Tokens.Color.TextSecondary,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val inputShape = RoundedCornerShape(Tokens.Radius.Control)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(inputShape)
                        .background(insetBg)
                        .border(
                            1.dp,
                            if (errorText != null) Tokens.Color.Danger else Tokens.Color.BorderHairline,
                            inputShape,
                        )
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (name.isEmpty()) {
                        MixText(
                            text = "合集名称，例如：待补长篇 / 收藏在读",
                            style = Tokens.Type.Body.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                    BasicTextField(
                        value = name,
                        onValueChange = {
                            name = it
                            if (errorText != null) errorText = null
                        },
                        singleLine = true,
                        textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                        cursorBrush = SolidColor(Tokens.Color.AccentText),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (errorText != null) {
                    MixText(
                        text = errorText!!,
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.Danger,
                    )
                }
            }

            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 阅读状态
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MixText(
                        text = "阅读状态",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextTertiary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            ReadStatusFilter.ALL to "不限",
                            ReadStatusFilter.UNREAD to "未读",
                            ReadStatusFilter.READING to "在读",
                            ReadStatusFilter.COMPLETED to "已读完",
                        ).forEach { (value, label) ->
                            OrgPillChip(
                                label = label,
                                selected = readStatus == value,
                                accent = true,
                                unselectedBg = insetBg,
                                onClick = { readStatus = value },
                            )
                        }
                    }
                }

                // 收藏状态
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MixText(
                        text = "收藏状态",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.TextTertiary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            FavoriteFilter.ALL to "不限",
                            FavoriteFilter.ONLY_FAVORITE to "仅收藏",
                            FavoriteFilter.NOT_FAVORITE to "未收藏",
                        ).forEach { (value, label) ->
                            OrgPillChip(
                                label = label,
                                selected = favorite == value,
                                accent = true,
                                unselectedBg = insetBg,
                                onClick = { favorite = value },
                            )
                        }
                    }
                }

                // 分类
                if (categories.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MixText(
                            text = "所属分类（可选）",
                            style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.TextTertiary,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            categories.forEach { cat ->
                                val picked = cat.id in selectedCategoryIds
                                OrgPillChip(
                                    label = cat.name,
                                    selected = picked,
                                    accent = true,
                                    unselectedBg = insetBg,
                                    onClick = {
                                        selectedCategoryIds = if (picked) selectedCategoryIds - cat.id else selectedCategoryIds + cat.id
                                    },
                                )
                            }
                        }
                    }
                }

                // 标签
                if (tags.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MixText(
                                text = "包含标签（可选）",
                                style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                color = Tokens.Color.TextTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            if (selectedTagIds.size >= 2) {
                                TagModeSegmented(
                                    mode = tagMode,
                                    trackBg = insetBg,
                                    reduced = LocalReduceMotion.current,
                                    onToggle = {
                                        tagMode = if (tagMode == TagFilterMode.AND) TagFilterMode.OR else TagFilterMode.AND
                                    },
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            tags.forEach { tag ->
                                val picked = tag.id in selectedTagIds
                                OrgPillChip(
                                    label = tag.name,
                                    selected = picked,
                                    accent = true,
                                    unselectedBg = insetBg,
                                    onClick = {
                                        selectedTagIds = if (picked) selectedTagIds - tag.id else selectedTagIds + tag.id
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().clickable { pinned = !pinned },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val checkShape = RoundedCornerShape(4.dp)
                Box(
                    Modifier
                        .size(16.dp)
                        .clip(checkShape)
                        .background(if (pinned) Tokens.Color.Accent else insetBg)
                        .then(
                            if (!pinned) Modifier.border(1.dp, Tokens.Color.BorderHairline, checkShape)
                            else Modifier
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (pinned) {
                        Icon(
                            imageVector = DockIcons.Check,
                            contentDescription = null,
                            tint = Tokens.Color.OnAccent,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
                MixText(
                    text = "固定到筛选栏顶部",
                    style = Tokens.Type.Body.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrgPillChip(
                    label = "取消",
                    selected = false,
                    accent = false,
                    unselectedBg = insetBg,
                    onClick = onDismiss,
                )
                Spacer(Modifier.width(8.dp))
                OrgPillChip(
                    label = "保存",
                    selected = name.isNotBlank(),
                    accent = true,
                    unselectedBg = insetBg,
                    onClick = {
                        val trimmed = name.trim()
                        if (trimmed.isEmpty()) {
                            errorText = "请输入合集名称"
                        } else {
                            errorText = onSave(trimmed, builtRule, pinned)
                        }
                    },
                )
            }
        }
    }
}

/** 详情页统一纯净标签栏（纯图标编辑按钮 + Tooltip）。 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DetailTagBar(
    tags: List<MangaTag>,
    bangumiSubjectId: Int?,
    onEdit: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        tags.forEach { tag ->
            Box(
                Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.PanelCard)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                MixText(
                    text = tag.name,
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                    maxLines = 1,
                )
            }
        }
        if (bangumiSubjectId != null) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.PanelCard)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                MixText(
                    text = "BGM #$bangumiSubjectId",
                    style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 11.sp),
                    color = Tokens.Color.TextTertiary,
                    maxLines = 1,
                )
            }
        }
        val editLabel = if (tags.isEmpty()) "添加标签" else "编辑标签"
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val reduced = LocalReduceMotion.current
        val iconBg by animateColorAsState(
            targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.PanelCard,
            animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
            label = "editTagIconBg",
        )
        TooltipArea(
            tooltip = { OrgTooltipBubble(editLabel) },
            delayMillis = 350,
            tooltipPlacement = TooltipPlacement.CursorPoint(offset = DpOffset(0.dp, 20.dp)),
        ) {
            Box(
                Modifier
                    .size(24.dp)
                    .pressScale(interaction, reduced)
                    .clip(CircleShape)
                    .background(iconBg)
                    .hoverable(interaction)
                    .clickable(interactionSource = interaction, indication = null, onClick = onEdit),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Tag,
                    contentDescription = editLabel,
                    tint = if (hovered) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

/** 编辑标签 + Bangumi 匹配弹窗（支持热度排序标签导入）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TagEditorDialog(
    mangaTitle: String,
    allTags: List<MangaTag>,
    initialTagIds: Set<String>,
    initialBangumiId: Int?,
    onDismiss: () -> Unit,
    onSaveTags: (selectedIds: Set<String>, newTagNames: List<String>, bangumiSubjectId: Int?) -> Unit,
) {
    var selectedIds by remember(initialTagIds) { mutableStateOf(initialTagIds) }
    var pendingNewNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var newTagInput by remember { mutableStateOf("") }
    var matchedBangumiId by remember(initialBangumiId) { mutableStateOf(initialBangumiId) }

    var bgmQuery by remember(mangaTitle) { mutableStateOf(BangumiClient.searchTitle(mangaTitle)) }
    var bgmLoading by remember { mutableStateOf(false) }
    var bgmError by remember { mutableStateOf<String?>(null) }
    var bgmResults by remember { mutableStateOf<List<BangumiClient.Item>>(emptyList()) }
    var bgmPicked by remember { mutableStateOf<BangumiClient.Item?>(null) }
    val scope = rememberCoroutineScope()

    fun commitNewTagInput() {
        val parts = newTagInput.split(',', '，', ';', '；').mapNotNull(::cleanTagName)
        if (parts.isEmpty()) return
        val nextIds = selectedIds.toMutableSet()
        val nextNew = pendingNewNames.toMutableList()
        parts.forEach { cleaned ->
            val key = normalizeTagKey(cleaned)
            val existing = allTags.firstOrNull { it.normalizedName == key }
            if (existing != null) nextIds.add(existing.id)
            else if (nextNew.none { normalizeTagKey(it) == key }) nextNew.add(cleaned)
        }
        selectedIds = nextIds
        pendingNewNames = nextNew
        newTagInput = ""
    }

    fun importBgmTag(raw: String) {
        val cleaned = cleanTagName(raw) ?: return
        val key = normalizeTagKey(cleaned)
        val existing = allTags.firstOrNull { it.normalizedName == key }
        if (existing != null) {
            selectedIds = selectedIds + existing.id
        } else if (pendingNewNames.none { normalizeTagKey(it) == key }) {
            pendingNewNames = pendingNewNames + cleaned
        }
    }

    fun searchBgm() {
        val kw = bgmQuery.trim()
        if (kw.isEmpty()) return
        bgmLoading = true
        bgmError = null
        bgmPicked = null
        scope.launch {
            try {
                bgmResults = BangumiClient.search(keyword = kw, sort = "match").items.take(8)
                if (bgmResults.isEmpty()) bgmError = "未找到匹配的 Bangumi 条目"
            } catch (e: BangumiClient.AuthException) {
                bgmError = e.message
            } catch (e: BangumiClient.NetworkException) {
                bgmError = e.message
            } catch (e: Throwable) {
                bgmError = "搜索失败：${e.message ?: "请稍后重试"}"
            } finally {
                bgmLoading = false
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Card)
        Column(
            Modifier
                .width(560.dp)
                .heightIn(max = 640.dp)
                .shadow(Tokens.Elevation.Overlay, shape)
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MixText(
                    text = "编辑标签 · $mangaTitle",
                    style = Tokens.Type.Subtitle.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = DockIcons.Close,
                    contentDescription = "关闭",
                    tint = Tokens.Color.TextTertiary,
                    modifier = Modifier.size(16.dp).clickable(onClick = onDismiss),
                )
            }

            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .background(Tokens.Color.PanelCard)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    ) {
                        if (newTagInput.isEmpty()) {
                            MixText(
                                text = "输入新标签（逗号分隔或回车添加）",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                        BasicTextField(
                            value = newTagInput,
                            onValueChange = { newTagInput = it },
                            singleLine = true,
                            textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                            cursorBrush = SolidColor(Tokens.Color.AccentText),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                                        commitNewTagInput()
                                        true
                                    } else false
                                },
                        )
                    }
                    OrgPillChip(
                        label = "添加",
                        selected = newTagInput.isNotBlank(),
                        accent = true,
                        onClick = ::commitNewTagInput,
                    )
                }

                if (pendingNewNames.isNotEmpty()) {
                    MixText(
                        text = "待新增标签",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pendingNewNames.forEach { name ->
                            OrgPillChip(
                                label = name,
                                selected = true,
                                accent = true,
                                onClick = { pendingNewNames = pendingNewNames - name },
                                trailingClose = { pendingNewNames = pendingNewNames - name },
                            )
                        }
                    }
                }

                if (allTags.isNotEmpty()) {
                    MixText(
                        text = "已有标签",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        allTags.forEach { tag ->
                            val selected = tag.id in selectedIds
                            OrgPillChip(
                                label = tag.name,
                                selected = selected,
                                accent = false,
                                onClick = {
                                    selectedIds = if (selected) selectedIds - tag.id else selectedIds + tag.id
                                },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(2.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                        .background(Tokens.Color.PanelCanvas)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            imageVector = DockIcons.Bangumi,
                            contentDescription = null,
                            tint = Tokens.Color.TextSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                        MixText(
                            text = "Bangumi 标签匹配",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.TextPrimary,
                        )
                        if (matchedBangumiId != null) {
                            MixText(
                                text = "已绑定 #$matchedBangumiId",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.AccentText,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(Tokens.Radius.Control))
                                .background(Tokens.Color.PanelCard)
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                            BasicTextField(
                                value = bgmQuery,
                                onValueChange = { bgmQuery = it },
                                singleLine = true,
                                textStyle = Tokens.Type.Caption.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                                cursorBrush = SolidColor(Tokens.Color.AccentText),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        OrgPillChip(
                            label = if (bgmLoading) "搜索中…" else "搜索",
                            selected = !bgmLoading && bgmQuery.isNotBlank(),
                            accent = false,
                            onClick = { if (!bgmLoading) searchBgm() },
                        )
                    }

                    bgmError?.let {
                        MixText(text = it, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
                    }

                    if (bgmPicked != null) {
                        val picked = bgmPicked!!
                        MixText(
                            text = "已选：${picked.title}（点击标签导入）",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                        val displayTags = remember(picked) {
                            if (picked.tagCounts.isNotEmpty()) picked.tagCounts.take(18)
                            else picked.tags.take(18).map { it to 0 }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            displayTags.forEach { (tagName, count) ->
                                val label = if (count > 0) "$tagName · $count" else tagName
                                OrgPillChip(
                                    label = label,
                                    selected = false,
                                    accent = false,
                                    onClick = { importBgmTag(tagName) },
                                )
                            }
                        }
                    } else if (bgmResults.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            bgmResults.forEach { item ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                                        .background(Tokens.Color.PanelCard)
                                        .clickable {
                                            bgmPicked = item
                                            matchedBangumiId = item.id
                                        }
                                        .padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MixText(
                                        text = item.title,
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                        color = Tokens.Color.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    item.score?.let { score ->
                                        MixText(
                                            text = "%.1f".format(score),
                                            style = Tokens.Type.Caption.toTextStyle(),
                                            color = Tokens.Color.AccentText,
                                            modifier = Modifier.widthIn(min = 28.dp),
                                        )
                                    }
                                    MixText(
                                        text = "#${item.id}",
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        color = Tokens.Color.TextTertiary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrgPillChip(label = "取消", selected = false, accent = false, onClick = onDismiss)
                Spacer(Modifier.width(8.dp))
                OrgPillChip(
                    label = "保存",
                    selected = true,
                    accent = true,
                    onClick = {
                        if (newTagInput.isNotBlank()) commitNewTagInput()
                        onSaveTags(selectedIds, pendingNewNames, matchedBangumiId)
                    },
                )
            }
        }
    }
}
