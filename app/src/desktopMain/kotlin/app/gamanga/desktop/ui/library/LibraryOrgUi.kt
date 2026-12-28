package app.gamanga.desktop.ui.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.gamanga.desktop.data.TagFilterMode
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.model.SmartCollection
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.ToolbarIconToggleButton
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import kotlin.math.min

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

/** 构造抽屉右侧非对称有机大弧度轮廓（按容器宽高比例缩放并设上限）。 */
@Composable
private fun rememberLibraryFilterDrawerShape(): Shape {
    val density = LocalDensity.current
    return remember(density) {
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
            cubicTo(
                w - topX * 0.30f, 0f,
                w, topY * 0.28f,
                w, topY,
            )
            cubicTo(
                w, topY + (midRightEndY - topY) * 0.35f,
                w * 0.992f, topY + (midRightEndY - topY) * 0.72f,
                w * 0.985f, midRightEndY,
            )
            cubicTo(
                w * 0.965f, h - botY * 0.30f,
                w - botX * 0.28f, h,
                (w - botX).coerceAtLeast(0f), h,
            )
            lineTo(0f, h)
            close()
        }
    }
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
    val shadowWidth = 26.dp
    // CONSTRAINT: 非纯白浅色主题下 BgBase 与 PanelCanvas 同色，提亮抽屉底色为 PanelCard 以维持外深内浅层次。
    val isBrightDrawer = !Tokens.Color.IsDark && Tokens.Color.PanelCanvas == Tokens.Color.BgBase
    val drawerBg = if (isBrightDrawer) Tokens.Color.PanelCard else Tokens.Color.PanelCanvas
    val drawerCardBg = if (isBrightDrawer) Tokens.Color.BgBase else Tokens.Color.PanelCard
    // CONSTRAINT: 悬停色参与 rememberPacedColorState 与实色底互插值，浅色下须预合成成实色（alpha = 1f），
    // 避免半透明纯黑与亮色实底在 Oklab 过渡中段产生暗灰闪烁。
    val drawerHoverBg = if (Tokens.Color.IsDark) {
        Tokens.Color.HoverNeutral
    } else {
        Color.Black.copy(alpha = 0.055f).compositeOver(drawerBg)
    }
    val drawerChipHoverBg = if (Tokens.Color.IsDark) {
        Tokens.Color.HoverNeutral
    } else {
        Color.Black.copy(alpha = 0.085f).compositeOver(drawerBg)
    }

    var tagManageMode by remember { mutableStateOf(false) }
    var pendingDeleteTag by remember { mutableStateOf<MangaTag?>(null) }
    val dragState = remember { TagDragReorderState() }

    LaunchedEffect(tags.isEmpty()) {
        if (tags.isEmpty()) tagManageMode = false
    }
    LaunchedEffect(tags, dragState.draggingTagId) {
        dragState.syncTags(tags)
    }
    LaunchedEffect(tagManageMode) {
        dragState.onManageModeChanged(tagManageMode)
    }

    val drawerShape = rememberLibraryFilterDrawerShape()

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
                val closeBgState = rememberPacedColorState(
                    targetValue = if (closeHovered) drawerHoverBg else drawerHoverBg.copy(alpha = 0f),
                    durationMs = Tokens.Motion.HoverMs,
                    reduced = reduced,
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
                            .drawBehind { drawRect(closeBgState.value) }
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
                        val orderedCollections = remember(smartCollections) {
                            orderSmartCollectionsForDrawer(smartCollections)
                        }
                        Column(
                            Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            orderedCollections.forEach { sc ->
                                key(sc.id) {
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
                }

                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 2.dp)
                        .height(1.dp)
                        .background(Tokens.Color.BorderHairline),
                )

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
                            dragState.orderedTags.forEach { tag ->
                                key(tag.id) {
                                    DisposableEffect(tag.id) {
                                        onDispose { dragState.removeChipBounds(tag.id) }
                                    }
                                    val selected = tag.id in selectedTagIds
                                    val isDragging = dragState.isDragging(tag.id)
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
                                                dragState.updateChipBounds(tag.id, coords.boundsInParent())
                                            }
                                            // CONSTRAINT: 仅在 graphicsLayer 做平移与微缩放，阴影改由 DrawerTagChip 以胶囊形状绘制，
                                            // 避免默认 RectangleShape 的 shadowElevation 在 Skia 上产生矩形灰框残影。
                                            .graphicsLayer {
                                                if (isDragging) {
                                                    translationX = dragState.dragDelta.x
                                                    translationY = dragState.dragDelta.y
                                                    val s = if (reduced) 1f else 1.03f
                                                    scaleX = s
                                                    scaleY = s
                                                }
                                            }
                                            .then(
                                                if (tagManageMode) {
                                                    Modifier
                                                        .pointerHoverIcon(PointerIcon.Hand)
                                                        .pointerInput(tag.id, tagManageMode) {
                                                            detectDragGestures(
                                                                onDragStart = { dragState.startDrag(tag.id) },
                                                                onDragEnd = {
                                                                    dragState.finishDrag(tag.id)?.let(onReorderTags)
                                                                },
                                                                onDragCancel = {
                                                                    dragState.cancelDrag(tag.id, tags)
                                                                },
                                                                onDrag = { change, dragAmount ->
                                                                    change.consume()
                                                                    dragState.dragBy(tag.id, dragAmount)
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
                dragState.removeChipBounds(target.id)
                onDeleteTag(target.id)
                pendingDeleteTag = null
            },
        )
    }
}
