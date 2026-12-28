package app.gamanga.desktop.ui.shell

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.core.filterHistoryForMode
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.HistoryEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.sourceNameOf
import androidx.compose.ui.graphics.TransformOrigin
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.delay

/**
 * 正常模式专用：右上角关闭键左侧圆形「更新流」图标按钮，视觉规格与 [TopHistoryDropdown] 保持一致。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TopUpdateFeedButton(
    active: Boolean,
    hasUnreadUpdates: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val btnBgState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.HoverNeutral
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val iconTint by rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.AccentText
            hovered -> Tokens.Color.TextPrimary
            else -> Tokens.Color.TextTertiary
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )

    TooltipArea(
        tooltip = {
            val tipShape = RoundedCornerShape(Tokens.Radius.Control)
            Box(
                modifier = Modifier
                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Control)
                    .clip(tipShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, tipShape),
            ) {
                Text(
                    text = "更新流",
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        },
        delayMillis = 300,
        modifier = modifier,
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .drawBehind { drawRect(btnBgState.value) }
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DockIcons.Bell,
                contentDescription = "更新流",
                tint = iconTint,
                modifier = Modifier.size(16.dp),
            )
            if (hasUnreadUpdates) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 6.dp, end = 6.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(Tokens.Color.Success),
                )
            }
        }
    }
}

/**
 * 纯本地看书模式专用：右上角圆形「历史」图标与纯白不透明 12dp 圆角下拉菜单。
 *
 * 仅在 UI 层过滤本地与局域网自建书库阅读记录，不删除数据库中的线上源历史；
 * 点击条目进入该书详情页，支持单条删除（6 秒可撤销）与清空当前列表。
 */
@Composable
internal fun TopHistoryDropdown(
    repository: LibraryRepository,
    onOpenDetail: (HistoryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val allEntries by repository.history.collectAsState()
    val localEntries = remember(allEntries) {
        filterHistoryForMode(allEntries, pureLocalMode = true)
    }
    var expanded by remember { mutableStateOf(false) }
    var removedForUndo by remember { mutableStateOf<HistoryEntry?>(null) }
    var undoNotice by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    LaunchedEffect(removedForUndo) {
        if (removedForUndo != null) {
            delay(6_000)
            removedForUndo = null
        }
    }
    LaunchedEffect(undoNotice) {
        if (undoNotice != null) {
            delay(3_500)
            undoNotice = null
        }
    }
    LaunchedEffect(expanded) {
        if (!expanded) {
            confirmClear = false
            undoNotice = null
        }
    }

    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val btnBgState = rememberPacedColorState(
        targetValue = when {
            expanded -> Tokens.Color.HoverNeutral
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val iconTint by rememberPacedColorState(
        targetValue = when {
            expanded -> Tokens.Color.AccentText
            hovered -> Tokens.Color.TextPrimary
            else -> Tokens.Color.TextTertiary
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )

    Box(modifier = modifier) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .drawBehind { drawRect(btnBgState.value) }
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) {
                    expanded = !expanded
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DockIcons.History,
                contentDescription = "阅读历史",
                tint = iconTint,
                modifier = Modifier.size(16.dp),
            )
        }

        if (expanded) {
            val menuShape = RoundedCornerShape(12.dp)
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(0, 40),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    Modifier
                        .popoverEnterMotion(
                            reduced = reduced,
                            transformOrigin = TransformOrigin(1f, 0f),
                            offsetYDp = -4f,
                        )
                        .width(348.dp)
                        .heightIn(max = 420.dp)
                        .softDropShadow(
                            elevation = 16.dp,
                            cornerRadius = 12.dp,
                            offsetY = 4.dp,
                            color = androidx.compose.ui.graphics.Color(0x20000000),
                        )
                        .clip(menuShape)
                        .background(Tokens.Color.BgElevatedSolid)
                        .border(1.dp, Tokens.Color.BorderHairline, menuShape),
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MixText(
                            text = "最近阅读",
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                            color = Tokens.Color.TextPrimary,
                        )
                        Spacer(Modifier.width(6.dp))
                        MixText(
                            text = "${localEntries.size}",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                            color = Tokens.Color.TextTertiary,
                        )
                        Spacer(Modifier.weight(1f))
                        if (localEntries.isNotEmpty()) {
                            if (confirmClear) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    MixText(
                                        text = "取消",
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        color = Tokens.Color.TextSecondary,
                                        modifier = Modifier.clickable { confirmClear = false },
                                    )
                                    MixText(
                                        text = "确认清空",
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                        color = Tokens.Color.Danger,
                                        modifier = Modifier.clickable {
                                            localEntries.forEach { repository.deleteProgress(it.mangaId) }
                                            confirmClear = false
                                            removedForUndo = null
                                        },
                                    )
                                }
                            } else {
                                MixText(
                                    text = "清空",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.Danger,
                                    modifier = Modifier.clickable { confirmClear = true },
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = Tokens.Color.BorderHairline)

                    if (localEntries.isEmpty()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            MixText(
                                text = "暂无本地或自建书库阅读记录",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                    } else {
                        LazyColumn(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false),
                        ) {
                            items(localEntries.take(24), key = { it.mangaId }) { entry ->
                                TopHistoryRow(
                                    entry = entry,
                                    onClick = {
                                        expanded = false
                                        onOpenDetail(entry)
                                    },
                                    onRemove = {
                                        repository.deleteProgress(entry.mangaId)
                                        undoNotice = null
                                        removedForUndo = entry
                                    },
                                )
                            }
                        }
                    }

                    removedForUndo?.let { undoEntry ->
                        HorizontalDivider(color = Tokens.Color.BorderHairline)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(Tokens.Color.BgBase)
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MixText(
                                text = "已移除《${undoEntry.title}》",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            MixText(
                                text = "撤销",
                                style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                color = Tokens.Color.AccentText,
                                modifier = Modifier.clickable {
                                    val result = repository.restoreHistory(undoEntry)
                                    removedForUndo = null
                                    when (result) {
                                        LibraryRepository.RestoreHistoryResult.RESTORED -> {
                                            undoNotice = null
                                        }
                                        LibraryRepository.RestoreHistoryResult.SKIPPED_NEWER_PROGRESS -> {
                                            app.gamanga.desktop.core.AppLog.i(
                                                "History",
                                                "跳过恢复历史（已有新进度）：${undoEntry.mangaId}",
                                            )
                                            undoNotice = "检测到更新的阅读进度，已保留最新进度"
                                        }
                                        LibraryRepository.RestoreHistoryResult.SKIPPED_MANGA_MISSING -> {
                                            app.gamanga.desktop.core.AppLog.i(
                                                "History",
                                                "跳过恢复历史（漫画已不在书库中）：${undoEntry.mangaId}",
                                            )
                                            undoNotice = "该漫画已不在书库中，无法恢复进度"
                                        }
                                    }
                                },
                            )
                        }
                    }

                    undoNotice?.let { noticeText ->
                        HorizontalDivider(color = Tokens.Color.BorderHairline)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(Tokens.Color.BgBase)
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MixText(
                                text = noticeText,
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TopHistoryRow(
    entry: HistoryEntry,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    val rowInteraction = remember { MutableInteractionSource() }
    val hovered by rowInteraction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val delInteraction = remember { MutableInteractionSource() }
    val delHovered by delInteraction.collectIsHoveredAsState()

    val sourceTag = if (entry.source.isLocal) "本地" else sourceNameOf(entry.source)
    val pageText = if (entry.totalPages > 0) {
        "第 ${entry.page + 1}/${entry.totalPages} 页"
    } else {
        "第 ${entry.page + 1} 页"
    }

    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind { drawRect(bgState.value) }
            .hoverable(rowInteraction)
            .clickable(interactionSource = rowInteraction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                MixText(
                    text = entry.title,
                    style = Tokens.Type.Body.toTextStyle().copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                    color = Tokens.Color.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Box(
                    Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Tokens.Color.BgBase)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    MixText(
                        text = sourceTag,
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                    )
                }
            }
            Spacer(Modifier.height(2.dp))
            MixText(
                text = "${entry.chapterName} · $pageText",
                style = Tokens.Type.Caption.toTextStyle(),
                color = Tokens.Color.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier
                .size(24.dp)
                .clip(CircleShape)
                .hoverable(delInteraction)
                .clickable(interactionSource = delInteraction, indication = null, onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DockIcons.Close,
                contentDescription = "删除历史记录",
                tint = if (delHovered) Tokens.Color.Danger else Tokens.Color.TextTertiary,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}
