package app.gamanga.desktop.ui.detail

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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softAnimatedDropShadow
import kotlin.math.PI
import kotlin.math.cos
import kotlinx.coroutines.delay
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.DownloadStatus
import app.gamanga.desktop.data.DownloadTask
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlin.math.roundToInt

private val ChapterCellHeight = 58.dp

@Composable
internal fun ChapterSkeleton() {
    val reduced = LocalReduceMotion.current
    // CONSTRAINT: 骨架屏呼吸透明度在父节点 graphicsLayer 中读取并节流到 ~24 FPS，
    // 避免 144–240Hz 显示器上每帧全窗重绘及 15 个骨架格重组。
    val alphaState = remember { mutableFloatStateOf(0.72f) }
    LaunchedEffect(reduced) {
        if (reduced) {
            alphaState.floatValue = 0.72f
            return@LaunchedEffect
        }
        val periodMs = (Tokens.Motion.SkeletonMs * 2).coerceAtLeast(400).toFloat()
        val startNs = System.nanoTime()
        while (true) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000f
            val phase = ((elapsedMs % periodMs) / periodMs) * (2.0 * PI)
            val t = (0.5 - 0.5 * cos(phase)).toFloat()
            alphaState.floatValue = 0.45f + 0.55f * t
            delay(42L)
        }
    }
    Column(
        modifier = Modifier.graphicsLayer {
            alpha = alphaState.floatValue
            // CONSTRAINT: 骨架块彼此不重叠，使用 ModulateAlpha 避免 alpha < 1 触发离屏 saveLayer 分配。
            compositingStrategy = CompositingStrategy.ModulateAlpha
        },
        verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
    ) {
        repeat(3) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
            ) {
                repeat(5) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(ChapterCellHeight)
                            .clip(RoundedCornerShape(Tokens.Radius.Card))
                            .background(Tokens.Color.BgSunken),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DownloadToolbar(
    selectedCount: Int,
    showDownload: Boolean = true,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onSelectAllUncached: () -> Unit,
    onMarkRead: () -> Unit,
    onMarkUnread: () -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextAction(text = "全选", onClick = onSelectAll)
            TextAction(text = "取消全选", onClick = onClearSelection)
            if (showDownload) {
                TextAction(text = "全选未缓存", onClick = onSelectAllUncached)
            }
            Spacer(Modifier.weight(1f))
            MixText(
                text = "已选 $selectedCount 话",
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                color = Tokens.Color.TextSecondary,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextAction(text = "取消", onClick = onCancel)
            TextAction(text = "标记未读", onClick = onMarkUnread)
            TextAction(text = "标记已读", onClick = onMarkRead)
            if (showDownload) {
                TextAction(text = "开始下载", onClick = onStart, idleColor = Tokens.Color.AccentText)
            }
        }
    }
}

@Composable
internal fun ChapterKindSwitch(
    showVolumes: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val trackWidth = 78.dp
    val trackHeight = 26.dp
    val inset = 2.dp
    val thumbWidth = (trackWidth - inset * 2) / 2
    val thumbProgressState = rememberPacedFloatState(
        targetValue = if (showVolumes) 1f else 0f,
        durationMs = Tokens.Motion.HoverMs,
    )
    val pill = RoundedCornerShape(percent = 50)
    Box(
        Modifier
            .width(trackWidth)
            .height(trackHeight)
            .clip(pill)
            .background(Tokens.Color.BgSunken),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .offset { IntOffset((inset.toPx() + thumbWidth.toPx() * thumbProgressState.value).roundToInt(), 0) }
                .width(thumbWidth)
                .height(trackHeight - inset * 2)
                .background(Tokens.Color.BgElevatedSolid, pill)
                .border(1.dp, Tokens.Color.BorderHairline, pill),
        )
        val leftInteraction = remember { MutableInteractionSource() }
        val rightInteraction = remember { MutableInteractionSource() }
        Row(Modifier.fillMaxSize()) {
            Box(
                Modifier.weight(1f).fillMaxHeight().clickable(
                    interactionSource = leftInteraction,
                    indication = null,
                ) { onChange(false) },
                contentAlignment = Alignment.Center,
            ) { ChapterKindText("话", !showVolumes) }
            Box(
                Modifier.weight(1f).fillMaxHeight().clickable(
                    interactionSource = rightInteraction,
                    indication = null,
                ) { onChange(true) },
                contentAlignment = Alignment.Center,
            ) { ChapterKindText("卷", showVolumes) }
        }
    }
}

@Composable
private fun ChapterKindText(text: String, selected: Boolean) {
    val colorState = rememberPacedColorState(
        targetValue = if (selected) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
        durationMs = Tokens.Motion.HoverMs,
    )
    MixText(
        text = text,
        style = Tokens.Type.Caption.toTextStyle().copy(
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
        ),
        color = colorState.value,
        maxLines = 1,
    )
}

@Composable
internal fun ChapterCell(
    chapter: SourceChapter,
    current: Boolean,
    opened: Boolean,
    read: Boolean,
    dlTask: DownloadTask?,
    pages: Int,
    downloadMode: Boolean,
    checked: Boolean,
    onToggle: () -> Unit,
    onOpen: () -> Unit,
    onContext: (Offset) -> Unit,
    onRetry: () -> Unit,
    menu: @Composable () -> Unit,
    displayName: String = chapter.name,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(Tokens.Radius.Control)
    val originInWindow = remember { object { var value: IntOffset = IntOffset.Zero } }
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (hovered && !downloadMode) 1f else 0f,
        durationMs = Tokens.Motion.HoverMs,
    )
    val outlineState = rememberPacedColorState(
        targetValue = when {
            current -> Tokens.Color.Indicator.copy(alpha = 0.50f)
            hovered && !downloadMode -> Tokens.Color.TextTertiary.copy(alpha = 0.45f)
            else -> Tokens.Color.BorderHairline
        },
        durationMs = Tokens.Motion.HoverMs,
    )
    // 外层容器固定不动以承接 hover/点击命中区，内层承载上浮位移与阴影，
    // 防止鼠标停在底边 1px 临界点时因卡片上移导致命中丢失→回落→再次命中的循环闪动。
    Box(
        Modifier
            .fillMaxWidth()
            .height(ChapterCellHeight)
            .onGloballyPositioned { coords ->
                val o = coords.localToWindow(Offset.Zero)
                originInWindow.value = IntOffset(o.x.roundToInt(), o.y.roundToInt())
            }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null) {
                if (downloadMode) onToggle() else onOpen()
            }
            // CONSTRAINT: 右键监听必须挂在 clickable 内层并 consume，否则右键按住会同时触发左键打开。
            .pointerInput(chapter.id) {
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type != PointerEventType.Press || !e.buttons.isSecondaryPressed) continue
                        val at = e.changes.first().position
                        val origin = originInWindow.value
                        onContext(Offset(origin.x + at.x, origin.y + at.y))
                        e.changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationY = -1.dp.toPx() * hoverProgressState.value
                }
                .softAnimatedDropShadow(
                    progressProvider = { hoverProgressState.value },
                    blurRadius = 8.dp,
                    cornerRadius = Tokens.Radius.Control,
                    restOffsetY = 1.5.dp,
                    hoverOffsetY = 4.dp,
                    restSpread = 0.dp,
                    hoverSpread = 0.5.dp,
                    restAlpha = 0.08f,
                    hoverAlpha = 0.22f,
                )
                .clip(shape)
                .background(Tokens.Color.BgElevatedSolid)
                .drawWithCache {
                    val strokePx = 1.dp.toPx()
                    val halfStroke = strokePx * 0.5f
                    val cornerPx = (Tokens.Radius.Control.toPx() - halfStroke).coerceAtLeast(0f)
                    val strokeStyle = Stroke(width = strokePx)
                    val borderTopLeft = Offset(halfStroke, halfStroke)
                    val borderSize = Size(
                        (size.width - strokePx).coerceAtLeast(0f),
                        (size.height - strokePx).coerceAtLeast(0f),
                    )
                    val borderCorner = CornerRadius(cornerPx, cornerPx)
                    onDrawWithContent {
                        drawContent()
                        val outline = outlineState.value
                        if (outline.alpha > 0.002f) {
                            drawRoundRect(
                                color = outline,
                                topLeft = borderTopLeft,
                                size = borderSize,
                                cornerRadius = borderCorner,
                                style = strokeStyle,
                            )
                        }
                    }
                }
                .padding(horizontal = 10.dp, vertical = 7.dp),
        ) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MixText(
                    text = displayName,
                    style = Tokens.Type.Body.toTextStyle().copy(
                        fontWeight = if (current) FontWeight.Medium else FontWeight.Normal
                    ),
                    color = when {
                        current -> Tokens.Color.AccentText
                        opened -> Tokens.Color.TextTertiary
                        else -> Tokens.Color.TextPrimary
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (read && !downloadMode) {
                    Spacer(Modifier.width(Tokens.Space.Xs))
                    ReadBadge()
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End,
            ) {
                if (current && !downloadMode) {
                    MixText(
                        text = "读到这",
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.AccentText,
                    )
                    Spacer(Modifier.width(4.dp))
                }
                when (dlTask?.status) {
                    DownloadStatus.COMPLETED -> MixText(
                        text = "已缓存",
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    DownloadStatus.DOWNLOADING -> MixText(
                        text = "${dlTask.downloadedPages}/${dlTask.pageCount}",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                        color = Tokens.Color.AccentText,
                    )
                    DownloadStatus.QUEUED -> MixText(
                        text = "等待中",
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                    )
                    DownloadStatus.FAILED -> MixText(
                        text = "失败·重试",
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.Danger,
                        modifier = Modifier.clickable(onClick = onRetry),
                    )
                    null -> Unit
                }
                if (pages > 0) {
                    if (dlTask != null) Spacer(Modifier.width(5.dp))
                    MixText(
                        text = "$pages 页",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                        color = Tokens.Color.TextSecondary,
                    )
                }
                if (downloadMode) {
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    SelectRing(checked = checked)
                }
            }
        }
        }
        menu()
    }
}

@Composable
private fun SelectRing(checked: Boolean) {
    val fillState = rememberPacedColorState(
        targetValue = if (checked) Tokens.Color.Indicator else Tokens.Color.Indicator.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
    )
    val strokeState = rememberPacedColorState(
        targetValue = if (checked) Tokens.Color.Indicator else Tokens.Color.TextTertiary,
        durationMs = Tokens.Motion.HoverMs,
    )
    Box(
        Modifier
            .size(16.dp)
            .clip(CircleShape)
            .drawWithCache {
                val sw = 1.5.dp.toPx()
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    val f = fillState.value
                    if (f.alpha > 0.004f) drawCircle(f)
                    drawCircle(
                        color = strokeState.value,
                        radius = (size.minDimension - sw) * 0.5f,
                        style = stroke,
                    )
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Icon(
                imageVector = DockIcons.Check,
                contentDescription = "已选中",
                tint = Tokens.Color.OnAccent,
                modifier = Modifier.size(10.dp),
            )
        }
    }
}

internal data class ChapterGroupTab(
    val groupKey: String?,
    val label: String,
)

/**
 * 推导章节分组标签页（仅当存在 >= 2 个非空分组时启用）；
 * 若同时存在未分组章节（如单行本/默认卷），补齐兜底标签确保零章节丢失。
 */
internal fun buildChapterGroupTabs(chapters: List<SourceChapter>): List<ChapterGroupTab> {
    val named = chapters.mapNotNull { it.group?.trim()?.takeIf { g -> g.isNotEmpty() } }.distinct()
    if (named.size < 2) return emptyList()
    val tabs = named.map { ChapterGroupTab(groupKey = it, label = it) }.toMutableList()
    val ungrouped = chapters.filter { !it.navigationOnly && it.group.isNullOrBlank() }
    if (ungrouped.isNotEmpty()) {
        val allVolumes = ungrouped.all { it.kind == ChapterKind.VOLUME }
        val baseLabel = if (allVolumes) "单行本" else "其他"
        val uniqueLabel = if (baseLabel !in named) baseLabel else "未分组"
        tabs.add(ChapterGroupTab(groupKey = null, label = uniqueLabel))
    }
    return tabs
}

internal fun filterChaptersForGroup(
    chapters: List<SourceChapter>,
    activeTab: ChapterGroupTab?,
): List<SourceChapter> {
    if (activeTab == null) return chapters
    val key = activeTab.groupKey
    return if (key == null) {
        chapters.filter { it.group.isNullOrBlank() || it.navigationOnly }
    } else {
        chapters.filter { it.group?.trim() == key || it.navigationOnly }
    }
}

@Composable
internal fun ChapterGroupBar(
    groups: List<ChapterGroupTab>,
    selectedGroupKey: String?,
    hasSavedChapter: Boolean,
    savedGroupKey: String?,
    onSelect: (ChapterGroupTab) -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val rowState = rememberLazyListState()
    val scrollStepPx = with(LocalDensity.current) { 64.dp.toPx() }
    val selectedIdx = groups.indexOfFirst { it.groupKey == selectedGroupKey }
    LaunchedEffect(selectedIdx, groups.size) {
        if (selectedIdx in groups.indices) {
            if (reduced) rowState.scrollToItem(selectedIdx)
            else rowState.animateScrollToItem(selectedIdx)
        }
    }
    LazyRow(
        state = rowState,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .pointerInput(rowState, scrollStepPx) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type != PointerEventType.Scroll) continue
                        if (event.changes.any { it.isConsumed }) continue
                        if (!rowState.canScrollBackward && !rowState.canScrollForward) continue
                        val delta = event.changes.firstOrNull()?.scrollDelta ?: continue
                        if (delta.x != 0f || delta.y == 0f) continue
                        event.changes.forEach { it.consume() }
                        rowState.dispatchRawDelta(delta.y * scrollStepPx)
                    }
                }
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(groups, key = { it.groupKey ?: "\u0000ungrouped" }) { tab ->
            ChapterSegmentPill(
                label = tab.label,
                selected = tab.groupKey == selectedGroupKey,
                hasProgress = hasSavedChapter && tab.groupKey == savedGroupKey,
                reduced = reduced,
                onClick = { onSelect(tab) },
            )
        }
    }
}

@Composable
internal fun ChapterSegmentBar(
    segments: List<ChapterSegment>,
    selectedIndex: Int,
    savedSegmentIndex: Int,
    unitLabel: String,
    onSelect: (Int) -> Unit,
    onLocateCurrent: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val rowState = rememberLazyListState()
    val scrollStepPx = with(LocalDensity.current) { 64.dp.toPx() }
    LaunchedEffect(selectedIndex, segments.size) {
        if (selectedIndex in segments.indices) {
            if (reduced) rowState.scrollToItem(selectedIndex)
            else rowState.animateScrollToItem(selectedIndex)
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            state = rowState,
            modifier = Modifier
                .weight(1f)
                .pointerInput(rowState, scrollStepPx) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.type != PointerEventType.Scroll) continue
                            if (event.changes.any { it.isConsumed }) continue
                            if (!rowState.canScrollBackward && !rowState.canScrollForward) continue
                            val delta = event.changes.firstOrNull()?.scrollDelta ?: continue
                            // CONSTRAINT: 仅在纵向滚轮且无横向分量时映射为横向滚动，避免与 LazyRow 原生横滑/Shift+滚轮双倍叠加。
                            if (delta.x != 0f || delta.y == 0f) continue
                            event.changes.forEach { it.consume() }
                            rowState.dispatchRawDelta(delta.y * scrollStepPx)
                        }
                    }
                },
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(segments, key = { it.index }) { segment ->
                ChapterSegmentPill(
                    label = segment.label,
                    selected = segment.index == selectedIndex,
                    hasProgress = segment.index == savedSegmentIndex,
                    reduced = reduced,
                    onClick = { onSelect(segment.index) },
                )
            }
        }
        if (savedSegmentIndex >= 0) {
            Spacer(Modifier.width(8.dp))
            TextAction(
                text = "定位到当前$unitLabel",
                onClick = onLocateCurrent,
                idleColor = Tokens.Color.AccentText,
            )
        }
    }
}

@Composable
private fun ChapterSegmentPill(
    label: String,
    selected: Boolean,
    hasProgress: Boolean,
    reduced: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgSunken)
            else -> Tokens.Color.BgSunken
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val fgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.OnAccent
            hovered -> Tokens.Color.TextPrimary
            else -> Tokens.Color.TextSecondary
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val fg = fgState.value
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier = Modifier
            .pressScale(interaction, reduced = reduced)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .then(
                if (selected) Modifier
                else Modifier.border(1.dp, Tokens.Color.BorderHairline, shape),
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (hasProgress) {
            Box(
                Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(if (selected) Tokens.Color.OnAccent else Tokens.Color.Indicator),
            )
        }
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                fontFeatureSettings = "tnum",
            ),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun ReadBadge() {
    // CONSTRAINT: 深色主题采用低眩光高对比翡翠绿（vs 深色卡片 ~4.6:1、vs 纯白勾 ~3.55:1），浅色主题沿用 UI 规范 Success 语义绿。
    val badgeBg = if (Tokens.Color.IsDark) Color(0xFF249B4E) else Tokens.Color.Success
    Box(
        Modifier
            .size(16.dp)
            .clip(CircleShape)
            .background(badgeBg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Check,
            contentDescription = "已读",
            tint = Color.White,
            modifier = Modifier.size(10.5.dp),
        )
    }
}
