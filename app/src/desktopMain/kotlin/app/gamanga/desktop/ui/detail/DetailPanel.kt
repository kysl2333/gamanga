package app.gamanga.desktop.ui.detail

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import app.gamanga.desktop.ui.common.CopyTitleIconButton
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.DownloadStatus
import app.gamanga.desktop.data.DownloadTask
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.domainOf
import app.gamanga.desktop.source.formatLocalChapterDisplayName
import app.gamanga.desktop.source.resolveChapterKinds
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ChapterRow
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.chapterRows
import app.gamanga.desktop.ui.rowIndexOfChapter
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.MenuSeparator
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.delay

private val DockSafeInset = 96.dp
private val NarrowPanelWidth = 720.dp
private val ProgressRailWidth = 172.dp
private val PanelSidePadding = 28.dp

internal val LocalBangumiSearch = staticCompositionLocalOf<((String) -> Unit)?> { null }

private fun Modifier.verticalFadingEdge(
    showTop: Boolean,
    showBottom: Boolean,
    edgeHeight: Dp = 18.dp,
): Modifier {
    if (!showTop && !showBottom) return this
    return this
        // CONSTRAINT: BlendMode.DstIn 必须配合 Offscreen 合成层，否则会把透明混合直接穿透到窗口背景。
        .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        .drawWithContent {
            drawContent()
            val edgePx = edgeHeight.toPx().coerceAtMost(size.height * 0.35f)
            if (edgePx <= 0f) return@drawWithContent
            if (showTop) {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black),
                        startY = 0f,
                        endY = edgePx,
                    ),
                    topLeft = Offset.Zero,
                    size = Size(size.width, edgePx),
                    blendMode = BlendMode.DstIn,
                )
            }
            if (showBottom) {
                val startY = (size.height - edgePx).coerceAtLeast(0f)
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color.Black, Color.Transparent),
                        startY = startY,
                        endY = size.height,
                    ),
                    topLeft = Offset(0f, startY),
                    size = Size(size.width, edgePx),
                    blendMode = BlendMode.DstIn,
                )
            }
        }
}

/** 二级详情面板：封面与元信息、阅读进度、话/卷章节 5 列网格与右键多选操作。 */
@Composable
internal fun DetailPanel(
    state: DetailHostState,
    manga: SourceManga,
    sourceType: SourceType,
    repository: LibraryRepository,
    downloadTasks: Map<String, DownloadTask>,
    panelWidth: Dp,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
) {
    val chapters = state.chapters
    val cachedPageCounts = state.cachedPageCounts
    val chapterDesc = state.chapterDesc
    val downloadMode = state.downloadMode
    val downloadSelected = state.downloadSelected
    val loading = state.loading
    val localId = "${sourceType.name.lowercase()}:${manga.sourceId}"

    val libraryItems by repository.libraryItems.collectAsState()
    val favoriteItems by repository.favoriteItems.collectAsState()
    val allTags by repository.tags.collectAsState()
    val mangaTagMap by repository.mangaTagMap.collectAsState()
    val inShelf = libraryItems.any { it.entry.id == localId }
    val isFavorite = favoriteItems.any { it.entry.id == localId }
    val currentTagIds = mangaTagMap[localId].orEmpty()
    val currentTags = remember(allTags, currentTagIds) {
        allTags.filter { it.id in currentTagIds }
    }
    var tagEditorOpen by remember(localId) { mutableStateOf(false) }
    val progressTick by repository.progressVersion.collectAsState()
    val saved = remember(localId, chapters.size, inShelf, progressTick) {
        repository.progressOf(localId)
    }
    val chapterStates = remember(localId, chapters.size, inShelf, progressTick) {
        repository.chaptersOf(localId).associateBy { it.id }
    }

    val kindChapters = remember(chapters) { resolveChapterKinds(chapters) }
    val volumeCount = kindChapters.count { !it.navigationOnly && it.kind == ChapterKind.VOLUME }
    val extraCount = kindChapters.count { !it.navigationOnly && it.kind == ChapterKind.EXTRA }
    val chapterCount = kindChapters.count { !it.navigationOnly } - volumeCount - extraCount
    val hasVolume = volumeCount > 0 && chapterCount > 0
    val savedChapterIsVolume = saved?.let { p ->
        kindChapters.firstOrNull { "$localId#${it.id}" == p.chapterId }?.kind == ChapterKind.VOLUME
    } == true
    var userPickedTab by remember(localId) { mutableStateOf(false) }
    var showVolumes by remember(localId) {
        mutableStateOf(repository.detailChapterShowVolumes(localId) ?: savedChapterIsVolume)
    }
    LaunchedEffect(localId, hasVolume, savedChapterIsVolume) {
        if (!hasVolume) {
            showVolumes = false
        } else if (!userPickedTab) {
            showVolumes = repository.detailChapterShowVolumes(localId) ?: savedChapterIsVolume
        }
    }

    val baseChapters = remember(kindChapters, showVolumes, hasVolume) {
        when {
            !hasVolume -> kindChapters
            showVolumes -> kindChapters.filter { it.kind == ChapterKind.VOLUME || it.navigationOnly }
            else -> kindChapters.filter { it.kind != ChapterKind.VOLUME || it.navigationOnly }
        }
    }
    val savedIndex = saved?.let { p -> kindChapters.indexOfFirst { "$localId#${it.id}" == p.chapterId } } ?: -1
    val startAt = savedIndex.coerceAtLeast(0)
    val uniqueDisplayChapters = remember(baseChapters, chapterDesc) {
        // CONSTRAINT: 源站可能解析出重复章节 id，必须先 distinctBy 再分段与定位，防 LazyVerticalGrid key 冲突与下标漂移。
        val ordered = if (chapterDesc) baseChapters.asReversed() else baseChapters
        ordered.distinctBy { it.id }
    }
    val savedDisplayIndex = remember(uniqueDisplayChapters, saved, localId) {
        val targetId = saved?.chapterId ?: return@remember -1
        uniqueDisplayChapters.indexOfFirst { "$localId#${it.id}" == targetId }
    }
    val segmentUnitLabel = if (showVolumes || (volumeCount > 0 && chapterCount == 0)) "卷" else "话"
    val chapterSegments = remember(uniqueDisplayChapters, chapterDesc) {
        buildChapterSegments(
            chapters = uniqueDisplayChapters,
            descending = chapterDesc,
        )
    }
    val savedSegmentIndex = remember(chapterSegments, savedDisplayIndex) {
        segmentIndexForDisplay(chapterSegments, savedDisplayIndex)
    }
    var userPickedSegment by remember(localId, showVolumes, chapterDesc) { mutableStateOf(false) }
    var selectedSegmentIndex by remember(localId, showVolumes, chapterDesc) {
        mutableStateOf(defaultSegmentIndex(chapterSegments, savedDisplayIndex))
    }
    LaunchedEffect(localId, showVolumes, chapterDesc, chapterSegments.size, savedDisplayIndex) {
        if (chapterSegments.isEmpty()) {
            selectedSegmentIndex = 0
        } else if (!userPickedSegment) {
            selectedSegmentIndex = defaultSegmentIndex(chapterSegments, savedDisplayIndex)
        } else if (selectedSegmentIndex !in chapterSegments.indices) {
            selectedSegmentIndex = selectedSegmentIndex.coerceIn(0, chapterSegments.lastIndex)
        }
    }
    val safeSegmentIndex = if (chapterSegments.isEmpty()) 0 else selectedSegmentIndex.coerceIn(0, chapterSegments.lastIndex)
    val activeSegment = chapterSegments.getOrNull(safeSegmentIndex)
    val fullChapterRows = remember(uniqueDisplayChapters) {
        chapterRows(uniqueDisplayChapters)
    }
    val fullGaps = remember(fullChapterRows) {
        fullChapterRows.filterIsInstance<ChapterRow.Gap>()
    }
    val chapterRowList = remember(fullChapterRows, activeSegment) {
        if (activeSegment == null) fullChapterRows
        else sliceChapterRows(fullChapterRows, activeSegment.startInclusive, activeSegment.endExclusive)
    }
    val savedIndexInVisible = remember(savedDisplayIndex, activeSegment) {
        when {
            savedDisplayIndex < 0 -> -1
            activeSegment == null -> savedDisplayIndex
            activeSegment.containsDisplayIndex(savedDisplayIndex) -> savedDisplayIndex - activeSegment.startInclusive
            else -> -1
        }
    }
    val savedRowIndex = remember(chapterRowList, savedIndexInVisible) {
        rowIndexOfChapter(chapterRowList, savedIndexInVisible)
    }

    val gridState = rememberLazyGridState()
    var pendingLocateToSaved by remember(localId, showVolumes, chapterDesc) { mutableStateOf(true) }
    var locateRequestNonce by remember(localId) { mutableStateOf(0) }
    var segmentScrollNonce by remember(localId) { mutableStateOf(0) }
    LaunchedEffect(localId, showVolumes, chapterDesc, selectedSegmentIndex, savedRowIndex, locateRequestNonce) {
        if (pendingLocateToSaved && savedRowIndex >= 0) {
            gridState.scrollToItem(savedRowIndex)
            pendingLocateToSaved = false
        }
    }
    LaunchedEffect(segmentScrollNonce) {
        if (segmentScrollNonce > 0) {
            gridState.scrollToItem(0)
        }
    }

    val reduced = LocalReduceMotion.current
    val floatDriver = remember { CoverFloatDriver() }
    LaunchedEffect(floatDriver) { floatDriver.runLoop() }
    val panelInteraction = remember { MutableInteractionSource() }
    val panelHovered by panelInteraction.collectIsHoveredAsState()
    LaunchedEffect(panelHovered, reduced) {
        if (reduced) floatDriver.snapReset()
        else if (!panelHovered) floatDriver.reset()
    }

    var menuChapterId by remember { mutableStateOf<String?>(null) }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }
    var coverHint by remember { mutableStateOf<String?>(null) }
    var coverHintFailed by remember { mutableStateOf(false) }
    LaunchedEffect(coverHint) {
        if (coverHint != null) {
            delay(4000)
            coverHint = null
        }
    }

    val isLocal = sourceType == SourceType.LOCAL
    val readCount = chapterStates.values.count { it.read }
    val downloadedCount = downloadTasks.values.count {
        it.mangaId == localId && it.status == DownloadStatus.COMPLETED
    }
    val percent = when {
        chapters.isEmpty() -> 0
        readCount > 0 -> readCount * 100 / chapters.size
        savedIndex >= 0 -> (savedIndex + 1) * 100 / chapters.size
        else -> 0
    }
    val narrow = panelWidth < NarrowPanelWidth
    val coverWidth = (panelWidth * 0.22f).coerceIn(180.dp, 240.dp)

    fun targetFor(startIdx: Int) = ReaderTarget(
        type = sourceType,
        sourceMangaId = manga.sourceId,
        title = manga.title,
        chapters = kindChapters,
        startIndex = startIdx.coerceIn(0, kindChapters.lastIndex.coerceAtLeast(0)),
        localMangaId = localId,
        coverUrl = manga.coverUrl,
    )

    Box(
        Modifier
            .fillMaxSize()
            .hoverable(panelInteraction)
            .pointerInput(floatDriver, reduced) {
                if (reduced) return@pointerInput
                awaitPointerEventScope {
                    while (true) {
                        val e = awaitPointerEvent()
                        if (e.type != PointerEventType.Move) continue
                        val p = e.changes.firstOrNull()?.position ?: continue
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        if (w <= 0f || h <= 0f) continue
                        floatDriver.moveTo(p.x / w * 2f - 1f, p.y / h * 2f - 1f)
                    }
                }
            }
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = PanelSidePadding)
                .padding(top = 10.dp, bottom = DockSafeInset)
        ) {
            val onSearchBangumi = LocalBangumiSearch.current
            val pureLocalMode = app.gamanga.desktop.core.AppModeStore.settings.collectAsState().value.pureLocalMode
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                DetailBackButton(onClick = { state.close() })
                Spacer(Modifier.width(12.dp))
                MixText(
                    text = manga.title,
                    style = Tokens.Type.Subtitle.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (loading) {
                    Spacer(Modifier.width(10.dp))
                    SmoothLoadingArc(
                        size = 18.dp,
                        color = Tokens.Color.Indicator,
                        strokeWidth = 2.dp,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    DetailHeaderIconButton(
                        icon = if (isFavorite) DockIcons.HeartFilled else DockIcons.Heart,
                        tooltip = if (isFavorite) "取消收藏" else "收藏作品",
                        active = isFavorite,
                        activeTint = app.gamanga.desktop.ui.shell.FavoriteActiveTint,
                        hoverTint = app.gamanga.desktop.ui.shell.FavoriteActiveTint,
                        onClick = {
                            repository.setFavoriteForSourceManga(
                                type = sourceType,
                                manga = manga,
                                favorite = !isFavorite,
                            )
                        },
                    )
                    if (onSearchBangumi != null && manga.title.isNotBlank()) {
                        DetailHeaderIconButton(
                            icon = DockIcons.Bangumi,
                            tooltip = "在 Bangumi 推荐页搜索",
                            iconSize = 19.dp,
                            onClick = {
                                state.close()
                                onSearchBangumi(manga.title)
                            },
                        )
                    }
                    if (!isLocal && !pureLocalMode) {
                        DetailHeaderIconButton(
                            icon = DockIcons.Globe,
                            tooltip = "在浏览器查看",
                            onClick = {
                                onOpenBrowser(browserUrl(sourceType, manga.sourceId), domainOf(sourceType))
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            Row(Modifier.fillMaxWidth()) {
                DetailCover(
                    manga = manga,
                    sourceType = sourceType,
                    width = coverWidth,
                    floatX = { floatDriver.x },
                    floatY = { floatDriver.y },
                    reloadKey = state.coverReloadKey,
                    onSaved = { name ->
                        coverHint = "已保存封面：$name"
                        coverHintFailed = false
                    },
                    onFailed = { msg ->
                        coverHint = msg
                        coverHintFailed = true
                    },
                )
                Spacer(Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    MixText(
                        text = listOfNotNull(sourceNameOf(sourceType), manga.status).joinToString(" · "),
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MixText(
                            text = manga.title,
                            style = Tokens.Type.Title.toTextStyle(),
                            color = Tokens.Color.TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (manga.title.isNotBlank()) {
                            CopyTitleIconButton(
                                title = manga.title,
                                buttonSize = 24.dp,
                                iconSize = 13.dp,
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    MixText(
                        text = listOfNotNull(manga.author, manga.year?.toString()).joinToString(" · ").ifBlank { "-" },
                        style = Tokens.Type.Body.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    Spacer(Modifier.height(6.dp))
                    app.gamanga.desktop.ui.library.DetailTagBar(
                        tags = currentTags,
                        bangumiSubjectId = remember(localId, tagEditorOpen) { repository.bangumiSubjectIdOf(localId) },
                        onEdit = { tagEditorOpen = true },
                    )
                    manga.description?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(10.dp))
                        MixText(
                            text = it,
                            style = Tokens.Type.Body.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    DetailActions(
                        inShelf = inShelf,
                        hasChapters = chapters.isNotEmpty(),
                        loading = loading,
                        downloadMode = downloadMode,
                        continueLabel = if (savedIndex >= 0) "继续阅读 · ${kindChapters[savedIndex].name}" else "开始阅读",
                        isLocal = isLocal,
                        showMigrate = !isLocal && !pureLocalMode,
                        onRead = { onRead(targetFor(startAt)) },
                        onAdd = { state.addToShelf() },
                        onRemove = { state.removeFromShelf() },
                        onDownload = { state.enterDownloadMode() },
                        onCancelDownload = { state.exitDownloadMode() },
                        onMigrate = { state.requestMigrate() },
                    )
                    if (fullGaps.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        MixText(
                            text = "缺 ${fullGaps.size} 处章节：" +
                                fullGaps.joinToString("、") { it.text.removePrefix("此处缺失 ") },
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    state.hint?.let {
                        Spacer(Modifier.height(8.dp))
                        MixText(text = it, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.AccentText)
                    }
                    coverHint?.let {
                        Spacer(Modifier.height(8.dp))
                        MixText(
                            text = it,
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = if (coverHintFailed) Tokens.Color.Danger else Tokens.Color.TextSecondary,
                        )
                    }
                }
                if (!narrow) {
                    Spacer(Modifier.width(20.dp))
                    ProgressRail(
                        percent = percent,
                        chapterLabel = if (savedIndex >= 0) kindChapters[savedIndex].name else "未开始",
                        total = chapters.size,
                        readCount = readCount,
                        downloadedCount = downloadedCount,
                        isLocal = isLocal,
                        modifier = Modifier.width(ProgressRailWidth),
                    )
                }
            }

            if (narrow) {
                Spacer(Modifier.height(16.dp))
                ProgressRail(
                    percent = percent,
                    chapterLabel = if (savedIndex >= 0) kindChapters[savedIndex].name else "未开始",
                    total = chapters.size,
                    readCount = readCount,
                    downloadedCount = downloadedCount,
                    compact = true,
                    isLocal = isLocal,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.height(20.dp))

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                MixText(
                    text = when {
                        loading && chapters.isEmpty() -> "章节加载中…"
                        chapters.any { it.navigationOnly } -> "章节目录未取全"
                        volumeCount > 0 && chapterCount > 0 -> "$chapterCount 话 · $volumeCount 卷"
                        volumeCount > 0 -> "$volumeCount 卷"
                        extraCount > 0 -> "章节 $chapterCount 话 · $extraCount 番外"
                        else -> "章节 $chapterCount 话"
                    },
                    style = Tokens.Type.Subtitle.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                )
                if (hasVolume) {
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    ChapterKindSwitch(
                        showVolumes = showVolumes,
                        onChange = { next ->
                            userPickedTab = true
                            showVolumes = next
                            repository.setDetailChapterShowVolumesAsync(localId, next)
                        },
                    )
                }
                if (state.chapterNotice != null && !loading) {
                    Spacer(Modifier.width(Tokens.Space.Sm))
                    MixText(
                        text = state.chapterNotice!!,
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                }
                Spacer(Modifier.weight(1f))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!loading) {
                        DetailHeaderIconButton(
                            icon = DockIcons.Refresh,
                            tooltip = "刷新章节",
                            iconSize = 16.dp,
                            onClick = { state.reload() },
                        )
                    }
                    // CONSTRAINT: 正倒序仅影响显示顺序；传给 ReaderTarget 必须始终是升序 chapters 列表。
                    DetailHeaderIconButton(
                        icon = if (chapterDesc) DockIcons.SortDesc else DockIcons.SortAsc,
                        tooltip = if (chapterDesc) "当前倒序，点击切换正序" else "当前正序，点击切换倒序",
                        iconSize = 16.dp,
                        onClick = { state.toggleOrder() },
                    )
                }
            }
            if (chapterSegments.size > 1) {
                ChapterSegmentBar(
                    segments = chapterSegments,
                    selectedIndex = safeSegmentIndex,
                    savedSegmentIndex = savedSegmentIndex,
                    unitLabel = segmentUnitLabel,
                    onSelect = { idx ->
                        if (idx != safeSegmentIndex) {
                            userPickedSegment = true
                            pendingLocateToSaved = false
                            selectedSegmentIndex = idx
                            segmentScrollNonce++
                        }
                    },
                    onLocateCurrent = {
                        if (savedSegmentIndex >= 0) {
                            userPickedSegment = true
                            selectedSegmentIndex = savedSegmentIndex
                            pendingLocateToSaved = true
                            locateRequestNonce++
                        }
                    },
                )
            }
            if (downloadMode) {
                DownloadToolbar(
                    selectedCount = downloadSelected.size,
                    showDownload = !isLocal,
                    onSelectAll = { state.selectAll() },
                    onClearSelection = { state.clearSelection() },
                    onSelectAllUncached = { state.selectAllUncached() },
                    onMarkRead = { state.markSelectedRead(true) },
                    onMarkUnread = { state.markSelectedRead(false) },
                    onStart = { state.startDownload() },
                    onCancel = { state.exitDownloadMode() },
                )
            }
            Spacer(Modifier.height(10.dp))

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    chapterRowList.isNotEmpty() -> LazyVerticalGrid(
                        columns = GridCells.Fixed(5),
                        state = gridState,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalFadingEdge(
                                showTop = gridState.canScrollBackward,
                                showBottom = gridState.canScrollForward,
                            ),
                        horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
                        verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
                        contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp, end = 10.dp),
                    ) {
                        itemsIndexed(
                            items = chapterRowList,
                            key = { _, row -> row.key },
                            span = { _, row ->
                                if (row is ChapterRow.Gap) GridItemSpan(maxLineSpan) else GridItemSpan(1)
                            },
                        ) { i, row ->
                            when (row) {
                                is ChapterRow.Gap -> Box(
                                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    MixText(
                                        text = row.text,
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        color = Tokens.Color.TextTertiary,
                                    )
                                }

                                is ChapterRow.Item -> {
                                    val ch = row.chapter
                                    val st = chapterStates["$localId#${ch.id}"]
                                    val dlTask = downloadTasks["$localId#${ch.id}"]
                                    val pages = if (ch.pageCount > 0) ch.pageCount else cachedPageCounts[ch.id] ?: 0
                                    ChapterCell(
                                        chapter = ch,
                                        displayName = if (sourceType == SourceType.LOCAL) {
                                            formatLocalChapterDisplayName(ch.name)
                                        } else {
                                            ch.name
                                        },
                                        current = i == savedRowIndex,
                                        opened = (st?.lastOpenedAt ?: 0L) > 0L,
                                        read = st?.read == true,
                                        dlTask = dlTask,
                                        pages = pages,
                                        downloadMode = downloadMode,
                                        checked = ch.id in downloadSelected,
                                        onToggle = { state.toggleSelected(ch.id) },
                                        onOpen = { onRead(targetFor(kindChapters.indexOfFirst { it.id == ch.id })) },
                                        onContext = { windowPoint ->
                                            menuAnchor = windowPoint
                                            menuChapterId = ch.id
                                        },
                                        onRetry = { state.retryDownload("$localId#${ch.id}") },
                                        menu = {
                                            if (menuChapterId == ch.id) {
                                                WindowMenu(
                                                    position = menuAnchor,
                                                    onDismiss = { menuChapterId = null },
                                                ) {
                                                    MenuItemRow("开始阅读", DockIcons.Play, false) {
                                                        menuChapterId = null
                                                        onRead(targetFor(kindChapters.indexOfFirst { it.id == ch.id }))
                                                    }
                                                    MenuSeparator()
                                                    MenuItemRow("标记已读", DockIcons.Check, false) {
                                                        menuChapterId = null
                                                        repository.setChapterRead("$localId#${ch.id}", true, ch.name, ch.index)
                                                    }
                                                    MenuItemRow("标记未读", DockIcons.Pick, false) {
                                                        menuChapterId = null
                                                        repository.setChapterRead("$localId#${ch.id}", false, ch.name, ch.index)
                                                    }
                                                    MenuSeparator()
                                                    MenuItemRow("多选章节", DockIcons.Pick, false) {
                                                        menuChapterId = null
                                                        state.enterMultiSelect(ch.id)
                                                    }
                                                    if (sourceType != SourceType.LOCAL) {
                                                        MenuItemRow("下载本章", DockIcons.Download, false) {
                                                            menuChapterId = null
                                                            state.enqueueChapter(ch)
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    loading -> ChapterSkeleton()

                    else -> MixText(
                        text = "章节列表还没取到",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                    )
                }
                if (chapterRowList.isNotEmpty()) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(gridState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(10.dp),
                    )
                }
            }
        }
    }
    if (tagEditorOpen) {
        app.gamanga.desktop.ui.library.TagEditorDialog(
            mangaTitle = manga.title,
            allTags = allTags,
            initialTagIds = currentTagIds,
            initialBangumiId = remember(localId) { repository.bangumiSubjectIdOf(localId) },
            onDismiss = { tagEditorOpen = false },
            onSaveTags = { selectedIds, newNames, bangumiId ->
                repository.ensureGhostMangaRow(sourceType, manga)
                repository.setMangaTags(localId, selectedIds)
                if (newNames.isNotEmpty()) repository.addMangaTagsByNames(localId, newNames)
                if (bangumiId != null) repository.setBangumiSubjectId(localId, bangumiId)
                tagEditorOpen = false
            },
        )
    }
}
