package app.gamanga.desktop.ui.settings

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.backup.MihonCandidate
import app.gamanga.desktop.data.backup.MihonImportChoice
import app.gamanga.desktop.data.backup.MihonImportMode
import app.gamanga.desktop.data.backup.MihonImportPreview
import app.gamanga.desktop.data.backup.MihonImportProgress
import app.gamanga.desktop.data.backup.MihonImportReport
import app.gamanga.desktop.data.backup.MihonImportRow
import app.gamanga.desktop.data.backup.MihonProgressConflictPolicy
import app.gamanga.desktop.data.backup.MihonRowStatus
import app.gamanga.desktop.data.backup.includes
import app.gamanga.desktop.data.backup.titleMatchRank
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Mihon / Tachiyomi（含 SY / Komikku）备份导入向导。
 */
@Composable
fun MihonImportDialog(
    preview: MihonImportPreview,
    busy: Boolean,
    result: MihonImportReport?,
    progress: MihonImportProgress? = null,
    onDismiss: () -> Unit,
    onSearch: (alias: String, title: String) -> Flow<MihonCandidate>,
    onImport: (List<MihonImportChoice>, MihonImportMode, MihonProgressConflictPolicy) -> Unit,
    onCancelImport: () -> Unit = {},
    onNavigateToPluginSources: (() -> Unit)? = null,
) {
    val rows = remember(preview) {
        mutableStateListOf<RowState>().apply {
            preview.rows.forEach { r ->
                add(
                    RowState(
                        row = r,
                        selected = r.status != MihonRowStatus.UNKNOWN_SOURCE,
                        alias = r.alias,
                    ),
                )
            }
        }
    }
    val scope = rememberCoroutineScope()
    var showOnlyUnresolved by remember { mutableStateOf(false) }
    var filterQuery by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(MihonImportMode.SHELF_ONLY) }
    var progressPolicy by remember { mutableStateOf(MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER) }
    val searchJobs = remember { mutableMapOf<String, Job>() }
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()

    fun cancelSearches() {
        searchJobs.values.toList().forEach { it.cancel() }
        searchJobs.clear()
        rows.forEach { it.searching = false }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape && !busy) {
                    cancelSearches()
                    onDismiss()
                    true
                } else {
                    false
                }
            }
            .background(Color(0x33000000))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !busy,
                onClick = {
                    cancelSearches()
                    onDismiss()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        val dialogWidth = minOf(800.dp, maxWidth - Tokens.Space.Xxl * 2)
        val dialogHeight = minOf(660.dp, maxHeight - Tokens.Space.Xxl * 2)
        Column(
            Modifier
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .width(dialogWidth)
                .height(dialogHeight)
                .shadow(
                    elevation = 26.dp,
                    shape = RoundedCornerShape(Tokens.Radius.Drawer),
                    clip = false,
                    ambientColor = Color(0x0A000000),
                    spotColor = Color(0x14000000),
                )
                .clip(RoundedCornerShape(Tokens.Radius.Drawer))
                .background(Tokens.Color.BgElevatedSolid)
                .padding(Tokens.Space.Xxl),
        ) {
            val modeRows = rows.filter { mode.includes(it.row) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    MixText(
                        "导入 Mihon / Tachiyomi 备份",
                        color = Tokens.Color.TextPrimary,
                        fontSize = Tokens.Type.Subtitle.size,
                        style = Tokens.Type.Subtitle.toTextStyle(),
                    )
                    Spacer(Modifier.height(4.dp))
                    MixText(
                        "共 ${modeRows.size} 部 · 可直接导入 " +
                            "${modeRows.count { it.row.status == MihonRowStatus.READY }}" +
                            " · 需要换源 ${modeRows.count { it.row.status == MihonRowStatus.UNKNOWN_SOURCE }}" +
                            " · 已在书架 ${modeRows.count { it.row.status == MihonRowStatus.IN_LIBRARY }}" +
                            " · 备份内 ${modeRows.sumOf { it.row.chapterCount }} 章" +
                            "（已读 ${modeRows.sumOf { it.row.readCount }}）",
                        color = Tokens.Color.TextTertiary,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                }
                if (result == null) {
                    SmallAction(
                        text = if (showOnlyUnresolved) "显示全部" else "只看需要换源",
                        enabled = !busy,
                    ) { showOnlyUnresolved = !showOnlyUnresolved }
                }
            }

            Spacer(Modifier.height(Tokens.Space.Sm))

            if (result == null) {
                val onlineCount = preview.availableOnlineSourceCount
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                        .background(
                            if (onlineCount > 0) Tokens.Color.BgSunken.copy(alpha = 0.6f)
                            else Tokens.Color.Warning.copy(alpha = 0.12f),
                        )
                        .padding(horizontal = Tokens.Space.Md, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MixText(
                        if (onlineCount > 0) {
                            "当前可用 V2 在线插件源：$onlineCount 个 · 支持按别称并发搜索换源与自动匹配"
                        } else {
                            "当前未安装可用的在线插件源，请先前往「扩展 → 插件源」安装插件后再进行换源搜索"
                        },
                        color = if (onlineCount > 0) Tokens.Color.TextSecondary else Tokens.Color.Warning,
                        fontSize = Tokens.Type.Micro.size,
                        style = Tokens.Type.Micro.toTextStyle(),
                        modifier = Modifier.weight(1f),
                    )
                    if (onlineCount == 0 && onNavigateToPluginSources != null) {
                        Spacer(Modifier.width(Tokens.Space.Sm))
                        SmallAction("前往插件源", enabled = !busy) {
                            cancelSearches()
                            onDismiss()
                            onNavigateToPluginSources()
                        }
                    }
                }

                Spacer(Modifier.height(Tokens.Space.Sm))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModeChip(
                        text = "只恢复书架",
                        selected = mode == MihonImportMode.SHELF_ONLY,
                        enabled = !busy,
                    ) { mode = MihonImportMode.SHELF_ONLY }
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    ModeChip(
                        text = "书架 + 观看历史",
                        selected = mode == MihonImportMode.SHELF_AND_HISTORY,
                        enabled = !busy,
                    ) { mode = MihonImportMode.SHELF_AND_HISTORY }
                    Spacer(Modifier.width(Tokens.Space.Md))
                    MixText(
                        when (mode) {
                            MihonImportMode.SHELF_ONLY -> "仅恢复书架内作品（含阅读进度与分类）"
                            MihonImportMode.SHELF_AND_HISTORY -> "含仅阅读历史作品（保留未入书架状态）"
                        },
                        color = Tokens.Color.TextTertiary,
                        fontSize = Tokens.Type.Micro.size,
                        style = Tokens.Type.Micro.toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(Tokens.Space.Sm))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    ModeChip(
                        text = "保留已有进度",
                        selected = progressPolicy == MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER,
                        enabled = !busy,
                    ) { progressPolicy = MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER }
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    ModeChip(
                        text = "覆盖已有进度",
                        selected = progressPolicy == MihonProgressConflictPolicy.OVERWRITE_EXISTING,
                        enabled = !busy,
                    ) { progressPolicy = MihonProgressConflictPolicy.OVERWRITE_EXISTING }
                    Spacer(Modifier.width(Tokens.Space.Md))
                    Box(
                        Modifier
                            .weight(1f)
                            .height(30.dp)
                            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                            .background(Tokens.Color.BgSunken)
                            .padding(horizontal = Tokens.Space.Md),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (filterQuery.isEmpty()) {
                            MixText(
                                "筛选标题 / 原源名 / 分类…",
                                color = Tokens.Color.TextTertiary,
                                fontSize = Tokens.Type.Micro.size,
                                style = Tokens.Type.Micro.toTextStyle(),
                            )
                        }
                        BasicTextField(
                            value = filterQuery,
                            onValueChange = { if (!busy) filterQuery = it },
                            enabled = !busy,
                            singleLine = true,
                            textStyle = Tokens.Type.Caption.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                            cursorBrush = SolidColor(Tokens.Color.Indicator),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            Spacer(Modifier.height(Tokens.Space.Md))

            if (result != null) {
                ImportReport(result)
            } else {
                val q = filterQuery.trim().lowercase()
                val visible = modeRows.filter { state ->
                    val passStatus = !showOnlyUnresolved || state.row.status == MihonRowStatus.UNKNOWN_SOURCE
                    val passQuery = q.isEmpty() ||
                        state.row.title.lowercase().contains(q) ||
                        state.alias.lowercase().contains(q) ||
                        (state.row.sourceName?.lowercase()?.contains(q) == true) ||
                        state.row.categoryNames.any { it.lowercase().contains(q) }
                    passStatus && passQuery
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().padding(end = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
                    ) {
                        items(visible, key = { it.row.entryKey }) { state ->
                            ImportRow(
                                state = state,
                                busy = busy,
                                onToggle = { if (!busy) state.selected = !state.selected },
                                onAlias = { if (!busy) state.alias = it },
                                onSearch = {
                                    if (busy || state.searching) return@ImportRow
                                    state.searching = true
                                    state.error = null
                                    state.candidates = emptyList()
                                    state.expanded = false
                                    val jobKey = state.row.entryKey
                                    searchJobs.remove(jobKey)?.cancel()
                                    searchJobs[jobKey] = scope.launch {
                                        val seen = HashSet<String>()
                                        val acc = ArrayList<MihonCandidate>()
                                        try {
                                            onSearch(state.alias, state.row.title).collect { c ->
                                                if (seen.add(c.source.name + ":" + c.sourceId)) {
                                                    acc += c
                                                    val kw = state.alias
                                                    state.candidates = acc.sortedWith(
                                                        compareByDescending<MihonCandidate> {
                                                            titleMatchRank(kw, it.title)
                                                        }
                                                            .thenByDescending { it.score }
                                                            .thenBy { it.title.length },
                                                    )
                                                }
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            state.error = "搜索失败：${e.message ?: e::class.simpleName}"
                                        } finally {
                                            state.searching = false
                                            searchJobs.remove(jobKey)
                                        }
                                        if (acc.isEmpty() && state.error == null) {
                                            state.error = "没搜到，换个更短的别称再试"
                                        }
                                    }
                                },
                                onPick = { c ->
                                    if (!busy) {
                                        state.picked = c
                                        state.selected = true
                                        state.candidates = emptyList()
                                        state.error = null
                                    }
                                },
                                onExpand = { state.expanded = !state.expanded },
                            )
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        style = ScrollbarStyle(
                            minimalHeight = 32.dp,
                            thickness = 6.dp,
                            shape = RoundedCornerShape(3.dp),
                            hoverDurationMillis = 200,
                            unhoverColor = Tokens.Color.TextTertiary.copy(alpha = 0.28f),
                            hoverColor = Tokens.Color.TextSecondary.copy(alpha = 0.55f),
                        ),
                    )
                }

                Spacer(Modifier.height(Tokens.Space.Md))
                if (busy && progress != null) {
                    ImportProgressRow(progress)
                    Spacer(Modifier.height(Tokens.Space.Sm))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val chosen = modeRows.count { it.selected }
                    SmallAction("全选", enabled = !busy) { modeRows.forEach { it.selected = true } }
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    SmallAction("全不选", enabled = !busy) { modeRows.forEach { it.selected = false } }
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    SmallAction("只选可直接导入", enabled = !busy) {
                        modeRows.forEach { it.selected = it.row.status != MihonRowStatus.UNKNOWN_SOURCE }
                    }
                    Spacer(Modifier.weight(1f))
                    MixText(
                        "已选 $chosen 部",
                        color = Tokens.Color.TextSecondary,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                    Spacer(Modifier.width(Tokens.Space.Md))
                    SmallAction(
                        text = if (busy) "取消导入" else "取消",
                        enabled = true,
                    ) {
                        if (busy) {
                            onCancelImport()
                        } else {
                            cancelSearches()
                            onDismiss()
                        }
                    }
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    PrimaryAction(
                        text = if (busy) "导入中…" else "开始导入",
                        enabled = !busy && chosen > 0,
                    ) {
                        cancelSearches()
                        onImport(
                            modeRows.filter { it.selected }.map { s ->
                                MihonImportChoice(
                                    url = s.row.url,
                                    alias = s.alias.trim().ifBlank { s.row.alias },
                                    source = s.picked?.source ?: s.row.source,
                                    sourceId = s.picked?.sourceId ?: s.row.sourceId,
                                    pickedTitle = s.picked?.title,
                                    pickedCover = s.picked?.coverUrl,
                                    entryKey = s.row.entryKey,
                                )
                            },
                            mode,
                            progressPolicy,
                        )
                    }
                }
            }

            if (result != null) {
                Spacer(Modifier.height(Tokens.Space.Lg))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    PrimaryAction(text = "完成", enabled = true) { onDismiss() }
                }
            }
        }
    }
}

private class RowState(
    val row: MihonImportRow,
    selected: Boolean,
    alias: String,
) {
    var selected by mutableStateOf(selected)
    var alias by mutableStateOf(alias)
    var picked by mutableStateOf<MihonCandidate?>(null)
    var searching by mutableStateOf(false)
    var candidates by mutableStateOf<List<MihonCandidate>>(emptyList())
    var expanded by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

private const val CANDIDATE_PREVIEW = 4

@Composable
private fun ImportRow(
    state: RowState,
    busy: Boolean,
    onToggle: () -> Unit,
    onAlias: (String) -> Unit,
    onSearch: () -> Unit,
    onPick: (MihonCandidate) -> Unit,
    onExpand: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(Tokens.Color.BgSunken.copy(alpha = 0.5f))
            .padding(horizontal = Tokens.Space.Md, vertical = Tokens.Space.Md),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CheckDot(state.selected, enabled = !busy, onClick = onToggle)
            Spacer(Modifier.width(Tokens.Space.Md))
            Column(Modifier.weight(1f)) {
                MixText(
                    state.row.title,
                    color = Tokens.Color.TextPrimary,
                    fontSize = Tokens.Type.Body.size,
                    style = Tokens.Type.Body.toTextStyle(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusBadge(state.row.status)
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    val metaParts = buildList {
                        state.row.sourceName?.let { add("原源：$it") }
                        add("${state.row.chapterCount} 章 · 已读 ${state.row.readCount}")
                        if (state.row.bookmarkCount > 0) add("书签 ${state.row.bookmarkCount}")
                        if (state.row.categoryNames.isNotEmpty()) add(state.row.categoryNames.take(2).joinToString("/"))
                        if (state.row.hasCoverImage) add("含封面图")
                        state.picked?.let { add("已选「${it.title}」") }
                    }
                    MixText(
                        metaParts.joinToString(" · "),
                        color = Tokens.Color.TextTertiary,
                        fontSize = Tokens.Type.Micro.size,
                        style = Tokens.Type.Micro.toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(Tokens.Space.Sm))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .weight(1f)
                    .height(34.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgSunken)
                    .padding(horizontal = Tokens.Space.Md),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (state.alias.isEmpty()) {
                    MixText(
                        "搜索用别称（可改）",
                        color = Tokens.Color.TextTertiary,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                }
                BasicTextField(
                    value = state.alias,
                    onValueChange = onAlias,
                    enabled = !busy,
                    singleLine = true,
                    textStyle = Tokens.Type.Caption.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                    cursorBrush = SolidColor(Tokens.Color.Indicator),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.width(Tokens.Space.Sm))
            SearchButton(
                searching = state.searching,
                found = state.candidates.size,
                enabled = !busy && !state.searching,
                onClick = onSearch,
            )
        }

        state.error?.let {
            Spacer(Modifier.height(Tokens.Space.Xs))
            MixText(
                it,
                color = Tokens.Color.Danger,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
        }

        if (state.candidates.isNotEmpty()) {
            Spacer(Modifier.height(Tokens.Space.Xs))
            val shown = if (state.expanded) state.candidates else state.candidates.take(CANDIDATE_PREVIEW)
            shown.forEach { c -> CandidateRow(c, enabled = !busy) { onPick(c) } }
            if (state.candidates.size > CANDIDATE_PREVIEW) {
                val rest = state.candidates.size - CANDIDATE_PREVIEW
                SmallAction(
                    text = if (state.expanded) "收起" else "显示全部 ${state.candidates.size} 个（还有 $rest 个）",
                    enabled = !busy,
                ) { onExpand() }
            }
        }
    }
}

@Composable
private fun SearchButton(searching: Boolean, found: Int, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val text = when {
        searching && found > 0 -> "已找到 $found"
        searching -> "搜索中"
        else -> "搜索"
    }
    Row(
        Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(
                when {
                    searching -> Tokens.Color.AccentSoft
                    hovered && enabled -> Tokens.Color.HoverNeutral
                    else -> Color.Transparent
                },
            )
            .border(
                1.dp,
                if (searching) Tokens.Color.Indicator.copy(alpha = 0.45f)
                else Tokens.Color.BorderHairline,
                RoundedCornerShape(Tokens.Radius.Capsule),
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = Tokens.Space.Md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (searching) {
            InlineSpinner()
            Spacer(Modifier.width(6.dp))
        }
        MixText(
            text,
            color = when {
                searching -> Tokens.Color.AccentText
                hovered && enabled -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
        )
    }
}

@Composable
private fun ModeChip(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(
                when {
                    selected -> Tokens.Color.Accent
                    hovered && enabled -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.BgSunken
                },
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = Tokens.Space.Md),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text,
            color = when {
                selected -> Tokens.Color.OnAccent
                !enabled -> Tokens.Color.TextTertiary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.toTextStyle(),
        )
    }
}

@Composable
private fun ImportProgressRow(p: MihonImportProgress) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            InlineSpinner(11.dp)
            Spacer(Modifier.width(6.dp))
            MixText(
                "正在导入 ${p.done}/${p.total}：《${p.title}》",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .background(Tokens.Color.BgSunken),
        ) {
            val ratio = if (p.total <= 0) 0f else (p.done.toFloat() / p.total).coerceIn(0f, 1f)
            Box(
                Modifier
                    .fillMaxWidth(ratio)
                    .height(4.dp)
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.Indicator),
            )
        }
    }
}

@Composable
private fun InlineSpinner(size: Dp = 12.dp) {
    val reduced = LocalReduceMotion.current
    val angle = if (reduced) {
        0f
    } else {
        val transition = rememberInfiniteTransition(label = "searchSpin")
        val animated by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(800, easing = LinearEasing)),
            label = "searchAngle",
        )
        animated
    }
    val spinnerColor = Tokens.Color.Indicator
    Canvas(Modifier.size(size).graphicsLayer { rotationZ = angle }) {
        drawArc(
            color = spinnerColor,
            startAngle = -90f,
            sweepAngle = 270f,
            useCenter = false,
            style = Stroke(width = this.size.minDimension * 0.16f, cap = StrokeCap.Round),
        )
    }
}

@Composable
private fun StatusBadge(status: MihonRowStatus) {
    val (text, color) = when (status) {
        MihonRowStatus.READY -> "可直接导入" to Tokens.Color.Success
        MihonRowStatus.IN_LIBRARY -> "已在书架" to Tokens.Color.TextSecondary
        MihonRowStatus.UNKNOWN_SOURCE -> "需要换源" to Tokens.Color.Warning
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        MixText(text, color = color, fontSize = Tokens.Type.Micro.size, style = Tokens.Type.Micro.toTextStyle())
    }
}

@Composable
private fun CheckDot(checked: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val tint = if (checked) Tokens.Color.Indicator else Tokens.Color.TextTertiary
    Box(
        Modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(if (checked) Tokens.Color.Accent else Color.Transparent)
            .border(1.5.dp, tint, CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            val checkInk = Tokens.Color.OnAccent
            Canvas(Modifier.size(11.dp)) {
                val p = androidx.compose.ui.graphics.Path().apply {
                    moveTo(size.width * 0.12f, size.height * 0.55f)
                    lineTo(size.width * 0.42f, size.height * 0.82f)
                    lineTo(size.width * 0.9f, size.height * 0.2f)
                }
                drawPath(
                    p,
                    color = checkInk,
                    style = Stroke(width = 2f, cap = StrokeCap.Round),
                )
            }
        }
    }
}

@Composable
private fun ImportReport(result: MihonImportReport) {
    Column(Modifier.fillMaxWidth()) {
        MixText(
            "导入完成",
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Subtitle.size,
            style = Tokens.Type.Subtitle.toTextStyle(),
        )
        Spacer(Modifier.height(Tokens.Space.Sm))
        MixText(
            "新入架/更新 ${result.mangaImported} 部（${result.chaptersImported} 章），" +
                "回填观看历史 ${result.historyRestored} 章" +
                (if (result.coversRestored > 0) "，还原封面 ${result.coversRestored} 张" else ""),
            color = Tokens.Color.TextSecondary,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.toTextStyle(),
        )
        Spacer(Modifier.height(4.dp))
        MixText(
            when (result.mode) {
                MihonImportMode.SHELF_ONLY -> "本次恢复了书架里的作品（含阅读记录与分类）"
                MihonImportMode.SHELF_AND_HISTORY -> "本次恢复了书架 + 观看历史（历史作品保持未入书架）"
            },
            color = Tokens.Color.TextTertiary,
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.toTextStyle(),
        )
        if (result.skipped.isNotEmpty()) {
            Spacer(Modifier.height(Tokens.Space.Md))
            MixText(
                "跳过 ${result.skipped.size} 部",
                color = Tokens.Color.Warning,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
            )
            Spacer(Modifier.height(Tokens.Space.Xs))
            LazyColumn(Modifier.heightIn(max = 240.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(result.skipped) { s ->
                    MixText(
                        "· ${s.title}：${s.reason}",
                        color = Tokens.Color.TextTertiary,
                        fontSize = Tokens.Type.Micro.size,
                        style = Tokens.Type.Micro.toTextStyle(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SmallAction(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    MixText(
        text,
        color = when {
            !enabled -> Tokens.Color.TextTertiary
            hovered -> Tokens.Color.AccentText
            else -> Tokens.Color.TextSecondary
        },
        fontSize = Tokens.Type.Caption.size,
        style = Tokens.Type.Caption.toTextStyle(),
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

@Composable
private fun PrimaryAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(if (enabled) Tokens.Color.Accent else Tokens.Color.BgSunken)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = Tokens.Space.Lg),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text,
            color = if (enabled) Tokens.Color.OnAccent else Tokens.Color.TextTertiary,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.toTextStyle(),
        )
    }
}

@Composable
private fun CandidateRow(candidate: MihonCandidate, enabled: Boolean = true, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(if (hovered && enabled) Tokens.Color.HoverNeutral else Color.Transparent)
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = Tokens.Space.Sm, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MixText(
            "用这本",
            color = if (enabled) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
            fontSize = Tokens.Type.Micro.size,
            style = Tokens.Type.Micro.toTextStyle(),
        )
        Spacer(Modifier.width(Tokens.Space.Sm))
        MixText(
            candidate.label(sourceNameOf(candidate.source)),
            color = Tokens.Color.TextSecondary,
            fontSize = Tokens.Type.Micro.size,
            style = Tokens.Type.Micro.toTextStyle(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
