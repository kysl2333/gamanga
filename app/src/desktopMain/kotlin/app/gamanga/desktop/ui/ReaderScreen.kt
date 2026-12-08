package app.gamanga.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.ChapterEdge
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.model.fitHeightColumnWidth
import app.gamanga.desktop.model.lastSpreadStart
import app.gamanga.desktop.model.pageChapterEdge
import app.gamanga.desktop.model.spreadCount
import app.gamanga.desktop.model.wheelPageTurnTarget
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.reader.PageSpread
import app.gamanga.desktop.ui.reader.ReaderBar
import app.gamanga.desktop.ui.reader.ReaderBottomGroup
import app.gamanga.desktop.ui.reader.ReaderBottomInset
import app.gamanga.desktop.ui.reader.ReaderChapterPanel
import app.gamanga.desktop.ui.reader.ReaderChromeAnimMs
import app.gamanga.desktop.ui.reader.ReaderChromeEasing
import app.gamanga.desktop.ui.reader.ReaderChromeExitMs
import app.gamanga.desktop.ui.reader.ReaderCornerInset
import app.gamanga.desktop.ui.reader.ReaderFullscreen
import app.gamanga.desktop.ui.reader.ReaderFullscreenButton
import app.gamanga.desktop.ui.reader.ReaderPanelMotion
import app.gamanga.desktop.ui.reader.ReaderPrefetch
import app.gamanga.desktop.ui.reader.ReaderScrollController
import app.gamanga.desktop.ui.reader.ReaderSettingsPanel
import app.gamanga.desktop.ui.reader.ReaderViewportMotion
import app.gamanga.desktop.ui.reader.VISIBLE_IMAGE_SETTLE_MILLIS
import app.gamanga.desktop.ui.reader.loadChapterPages
import app.gamanga.desktop.ui.reader.readerPageVisible
import app.gamanga.desktop.ui.reader.readerVerticalDragAndTap
import app.gamanga.desktop.ui.reader.readerWheelInput
import app.gamanga.desktop.ui.reader.zoomBy
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** 阅读器入口参数：源站漫画与起始章节。 */
data class ReaderTarget(
    val type: SourceType,
    val sourceMangaId: String,
    val title: String,
    val chapters: List<SourceChapter>,
    val startIndex: Int,
    /** 已入书架时的本地 id；null 表示书架外试读。 */
    val localMangaId: String? = null,
    val coverUrl: String? = null,
)

@Composable
fun ReaderScreen(
    target: ReaderTarget,
    repository: LibraryRepository,
    onClose: () -> Unit,
    onReturnToShelf: () -> Unit = onClose,
    onOpenBrowser: () -> Unit,
    onOpenLogin: (() -> Unit)? = null,
    downloadManager: DownloadManager = AppGraph.downloadManager,
) {
    val adapter = remember(target.type) { Sources.of(target.type) }
    val detail = rememberDetailHostState(repository, downloadManager)
    var index by remember { mutableIntStateOf(target.startIndex.coerceIn(0, target.chapters.lastIndex)) }
    val initialIndex = remember { target.startIndex.coerceIn(0, target.chapters.lastIndex) }
    val savedPage = remember(target.localMangaId, initialIndex) {
        val localId = target.localMangaId ?: return@remember 0
        val progress = repository.progressOf(localId) ?: return@remember 0
        val initialChapter = target.chapters.getOrNull(initialIndex) ?: return@remember 0
        // CONSTRAINT: 必须核对 chapterId，否则从目录打开任意新话都会错误恢复上次退出的页码。
        if (progress.chapterId == "$localId#${initialChapter.id}") progress.page else 0
    }
    var pages by remember { mutableStateOf<List<PageImage>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var currentPage by remember { mutableIntStateOf(if (index == initialIndex) savedPage else 0) }
    var pageIndex by remember { mutableIntStateOf(0) }
    var reloadKey by remember { mutableIntStateOf(0) }

    val sSeq = remember { intArrayOf(0) }
    fun sLog(msg: String) {
        if (SCROLL_LOG) AppLog.i("Scroll", "#${++sSeq[0]} $msg")
    }

    // CONSTRAINT: LazyListState 必须在阅读器整个生命周期保持唯一实例，绝不能以 index 为 remember key；
    // 长生命周期滚动协程与手势只捕获首帧实例，重建 state 会导致换话后滚动完全失效并误触跳话。
    val listState = remember { LazyListState() }
    val focus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val chapter = target.chapters.getOrNull(index)

    var settings by remember {
        mutableStateOf(
            ReaderSettings(
                mode = ReaderMode.of(repository.getPref(ReaderSettings.KEY_MODE)),
                zoom = repository.getPref(ReaderSettings.KEY_ZOOM)?.toFloatOrNull()
                    ?.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX) ?: 1f,
                direction = ReaderDirection.of(repository.getPref(ReaderSettings.KEY_DIRECTION)),
            )
        )
    }
    var zoomPrefJob by remember { mutableStateOf<Job?>(null) }
    fun updateSettings(next: ReaderSettings) {
        val prev = settings
        settings = next
        if (next.mode != prev.mode) repository.setPrefAsync(ReaderSettings.KEY_MODE, next.mode.name)
        if (next.direction != prev.direction) repository.setPrefAsync(ReaderSettings.KEY_DIRECTION, next.direction.name)
        if (next.zoom != prev.zoom) {
            zoomPrefJob?.cancel()
            zoomPrefJob = scope.launch {
                delay(ZOOM_PREF_DEBOUNCE_MS)
                repository.setPrefAsync(ReaderSettings.KEY_ZOOM, next.zoom.toString())
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            zoomPrefJob?.cancel()
            runCatching { repository.setPref(ReaderSettings.KEY_ZOOM, settings.zoom.toString()) }
        }
    }

    val zoomDeltas = remember { Channel<Float>(Channel.UNLIMITED) }
    LaunchedEffect(Unit) {
        for (first in zoomDeltas) {
            var acc = first
            while (true) {
                val r = zoomDeltas.tryReceive()
                if (r.isSuccess) acc += r.getOrNull() ?: 0f else break
            }
            if (acc != 0f) updateSettings(zoomBy(settings, acc))
        }
    }

    var lastChapterJumpAt by remember { mutableStateOf(0L) }
    var chapterToast by remember { mutableStateOf<String?>(null) }
    var showEndPanel by remember { mutableStateOf(false) }
    var chromeVisible by remember { mutableStateOf(true) }
    var settingsOpen by remember { mutableStateOf(false) }
    var chaptersOpen by remember { mutableStateOf(false) }
    val chromeAnimMs = ReaderChromeAnimMs
    val chromeExitMs = ReaderChromeExitMs

    val composeWindow = LocalComposeWindow.current
    var fullscreen by remember(composeWindow) {
        mutableStateOf(ReaderFullscreen.isFullscreen(composeWindow))
    }
    LaunchedEffect(chromeVisible) {
        if (!chromeVisible) {
            settingsOpen = false
            chaptersOpen = false
        }
    }
    fun toggleFullscreen() {
        val w = composeWindow ?: return
        fullscreen = ReaderFullscreen.toggle(w, !fullscreen)
    }

    val barCoverUrl = remember(target.coverUrl, target.localMangaId) {
        val remote = target.coverUrl ?: target.localMangaId?.let { repository.coverUrlOf(it) }
        CoverCache.localUri(remote) ?: remote
    }

    fun jumpChapter(delta: Int, edge: ChapterEdge) {
        val next = index + delta
        sLog("JUMP chapter delta=$delta from=$index to=$next pos=${listState.firstVisibleItemIndex}")
        if (next !in target.chapters.indices) {
            if (edge == ChapterEdge.NEXT) showEndPanel = true else chapterToast = "已经是第一话了"
            return
        }
        if (System.currentTimeMillis() - lastChapterJumpAt < CHAPTER_JUMP_COOLDOWN_MS) return
        lastChapterJumpAt = System.currentTimeMillis()
        index = next
        pageIndex = 0
        chapterToast = (if (delta > 0) "下一话" else "上一话") + " · " + target.chapters.getOrNull(next)?.name.orEmpty()
    }

    val pagesEmptyState by rememberUpdatedState(pages.isEmpty())
    val jumpChapterState by rememberUpdatedState(::jumpChapter)
    val scrollController = remember(listState) {
        ReaderScrollController(
            listState = listState,
            isEmpty = { pagesEmptyState },
            smoothWheel = { true },
            onScrollUp = { showEndPanel = false },
            onJumpChapter = { delta, edge -> jumpChapterState(delta, edge) },
            log = ::sLog,
        )
    }
    LaunchedEffect(scrollController) { scrollController.runLoop() }
    DisposableEffect(scrollController) {
        onDispose { scrollController.stopAll() }
    }

    LaunchedEffect(chapterToast) {
        if (chapterToast != null) {
            delay(CHAPTER_TOAST_MS)
            chapterToast = null
        }
    }
    LaunchedEffect(scrollController.edgeAccum) {
        if (scrollController.edgeAccum != 0f) {
            delay(EDGE_HINT_MS)
            if (scrollController.edgeAccum != 0f) scrollController.edgeAccum = 0f
        }
    }

    val ratioPrefKey = chapter?.id?.let { "reader.ratio.$it" }
    var learnedRatio by remember(index) {
        mutableFloatStateOf(ratioPrefKey?.let { repository.getPref(it) }?.toFloatOrNull() ?: 0f)
    }

    LaunchedEffect(index) {
        pageIndex = if (index == initialIndex) savedPage else 0
        showEndPanel = false
        scrollController.stopAll(clearEdge = true)
        focus.requestFocus()
    }

    LaunchedEffect(index, reloadKey) {
        loading = true
        error = null
        pages = emptyList()
        scrollController.stopAll(clearEdge = true)
        // CONSTRAINT: 加载路径绝不能调用 suspend 的 scrollToItem / withFrameNanos；
        // 单页/双页下 LazyColumn 未挂载会导致永久挂起，必须使用非挂起的 requestScrollToItem。
        listState.requestScrollToItem(0)
        loadChapterPages(
            load = {
                val localId = target.localMangaId
                val chId = chapter?.id
                val localKey = if (localId != null && chId != null) "$localId#$chId" else null
                val local = if (localKey != null) {
                    runCatching { downloadManager.localPages(localKey) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val list = local.ifEmpty {
                    withContext(Dispatchers.IO) { adapter?.pages(chId.orEmpty()) ?: emptyList() }
                }
                if (list.isNotEmpty()) {
                    val probe = (if (index == initialIndex) savedPage else 0).coerceIn(0, list.lastIndex)
                    // CONSTRAINT: 比例探测必须限时，避免首图网络阻塞导致顶部加载条永不消失。
                    val bmp = withTimeoutOrNull(1500) {
                        ImageCache.load(list[probe].url, list[probe].requestHeaders(), foreground = true)
                    }
                    if (bmp != null && bmp.height > 0) {
                        val real = bmp.width.toFloat() / bmp.height
                        val stale = learnedRatio <= 0f || abs(real - learnedRatio) > real * 0.03f
                        if (real in 0.2f..3.0f && stale) {
                            AppLog.i(
                                "Reader",
                                "ratio probe: chapter=${chapter?.id} real=${"%.3f".format(real)} " +
                                    "prev=${"%.3f".format(learnedRatio)} page=$probe/${list.size}",
                            )
                            learnedRatio = real
                            ratioPrefKey?.let { repository.setPref(it, real.toString()) }
                        }
                    }
                }
                list
            },
            onSuccess = { list ->
                sLog("pages SET size=${list.size} first=${list.firstOrNull()?.url?.takeLast(24)}")
                pages = list
                val localId = target.localMangaId
                val chId = chapter?.id
                if (localId != null && chId != null && list.isNotEmpty()) {
                    repository.updateChapterPageCountAsync("$localId#$chId", list.size)
                }
            },
            onError = { msg -> error = msg },
        )
        loading = false
        val restoreTo = if (index == initialIndex) savedPage else 0
        sLog("chapter RESTORE to=$restoreTo pages=${pages.size} mode=${settings.mode} ratio=%.3f".format(learnedRatio))
        currentPage = restoreTo
        listState.requestScrollToItem(restoreTo.coerceIn(0, maxOf(0, pages.lastIndex)))
    }

    LaunchedEffect(chapter?.id, currentPage) {
        var counted = 0
        var pending = 0
        try {
            while (counted < READING_SECONDS_PER_PAGE) {
                delay(1_000)
                counted++
                pending++
                if (pending >= 10) {
                    repository.addReadingSeconds(pending)
                    pending = 0
                }
            }
        } finally {
            if (pending > 0) repository.addReadingSeconds(pending)
        }
    }

    LaunchedEffect(chapter?.id, target.localMangaId) {
        val localId = target.localMangaId
        val chapterId = chapter?.id
        if (localId != null && chapterId != null) {
            // CONSTRAINT: 必须同步补齐 manga/chapter 记录后再允许后续进度写入，确保历史查询 JOIN 命中。
            repository.ensureReadingRows(
                mangaId = localId,
                title = target.title,
                source = target.type,
                sourceMangaId = target.sourceMangaId,
                coverUrl = target.coverUrl,
                chapterId = "$localId#$chapterId",
                chapterName = chapter.name,
                chapterIndex = index,
            )
            repository.setChapterOpenedAsync("$localId#$chapterId")
        }
    }

    // CONSTRAINT: 切模式页码对齐与页码收集必须留在同一 effect 按顺序执行，
    // 否则页模式收集器先读旧 pageIndex=0 会把 currentPage 冲成 0。
    var lastMode by remember { mutableStateOf(settings.mode) }
    LaunchedEffect(index, pages.size, settings.mode) {
        val localId = target.localMangaId
        val chapterId = chapter?.id
        fun record(page: Int) {
            if (page != currentPage) {
                sLog("record page=$page (was $currentPage) mode=${settings.mode} firstVisible=${listState.firstVisibleItemIndex}")
            }
            currentPage = page
            if (localId != null && chapterId != null) {
                repository.saveProgressAsync(
                    ReadingProgress(localId, "$localId#$chapterId", page, pages.size),
                    markChapterRead = pages.isNotEmpty() && page >= maxOf(0, pages.size - READ_DONE_TAIL),
                )
            }
        }
        val modeChanged = lastMode != settings.mode
        lastMode = settings.mode
        if (modeChanged) scrollController.stopAll(clearEdge = true)
        val safe = currentPage.coerceIn(0, maxOf(0, pages.lastIndex))
        if (settings.mode == ReaderMode.VERTICAL) {
            if (modeChanged) {
                sLog("mode SYNC mode=${settings.mode} safe=$safe currentPage=$currentPage pages=${pages.size}")
                listState.scrollToItem(safe)
                withFrameNanos { }
                listState.scrollToItem(safe)
                sLog("mode SYNC done firstVisible=${listState.firstVisibleItemIndex}")
            }
            snapshotFlow { listState.firstVisibleItemIndex }.collect { record(it) }
        } else {
            if (modeChanged) pageIndex = safe
            snapshotFlow { pageIndex }.collect { record(it) }
        }
    }

    val visibleOnly = target.type == SourceType.COPYMANGA
    val imageLoadDelay = if (visibleOnly) VISIBLE_IMAGE_SETTLE_MILLIS else 0L
    ReaderPrefetch(pages = pages, mode = settings.mode, listState = listState, visibleOnly = visibleOnly) { pageIndex }

    val rtl = settings.direction == ReaderDirection.RTL && settings.mode != ReaderMode.VERTICAL
    val currentSettings by rememberUpdatedState(settings)
    // CONSTRAINT: 边界下标必须调用时现算，避免被长生命周期手势闭包捕获空章时的 0。
    fun lastStartNow() = lastSpreadStart(pages.size, spreadCount(currentSettings.mode))
    fun lastPageNow() = (pages.size - 1).coerceAtLeast(0)

    fun stepVerticalPage(delta: Int) {
        if (pages.isEmpty()) return
        val targetIndex = (listState.firstVisibleItemIndex + delta).coerceIn(0, lastPageNow())
        scrollController.animateToItem(scope, targetIndex)
    }

    fun goPrev() {
        if (settings.mode == ReaderMode.VERTICAL) {
            if (pages.isEmpty()) return
            if (listState.firstVisibleItemIndex == 0 && !listState.canScrollBackward) {
                jumpChapter(-1, ChapterEdge.PREV)
                return
            }
            stepVerticalPage(-1)
        } else {
            if (pageIndex <= 0) {
                jumpChapter(-1, ChapterEdge.PREV)
                return
            }
            pageIndex = wheelPageTurnTarget(pageIndex, pages.size, spreadCount(currentSettings.mode), forward = false)
        }
    }

    fun goNext() {
        if (settings.mode == ReaderMode.VERTICAL) {
            if (pages.isEmpty()) return
            if (!listState.canScrollForward) {
                jumpChapter(+1, ChapterEdge.NEXT)
                return
            }
            stepVerticalPage(+1)
        } else {
            if (pageIndex >= lastStartNow()) {
                jumpChapter(+1, ChapterEdge.NEXT)
                return
            }
            pageIndex = wheelPageTurnTarget(pageIndex, pages.size, spreadCount(currentSettings.mode), forward = true)
        }
    }

    fun wheelPageTurn(forward: Boolean) {
        if (pages.isEmpty()) return
        val edge = pageChapterEdge(pageIndex, lastStartNow(), forward)
        if (edge == ChapterEdge.NONE) {
            scrollController.edgeAccum = 0f
            if (forward) goNext() else goPrev()
            return
        }
        scrollController.chargePageEdge(edge, forward)
    }

    Box(
        Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && (settingsOpen || chaptersOpen)) {
                settingsOpen = false
                chaptersOpen = false
                focus.requestFocus()
                true
            } else {
                false
            }
        }
    ) {
        ReaderViewportMotion(
            visible = chromeVisible,
            reducedMotion = false,
            modifier = Modifier
                .fillMaxSize()
                .background(Tokens.Color.ReaderBg)
                .readerWheelInput(
                    controller = scrollController,
                    mode = currentSettings.mode,
                    pagesCount = pages.size,
                    onZoomStep = { zoomDeltas.trySend(it) },
                    onPageWheel = ::wheelPageTurn,
                ),
            toolbar = {
                ReaderBar(
                    title = target.title,
                    chapterName = chapter?.name ?: "-",
                    index = index,
                    total = target.chapters.size,
                    page = currentPage,
                    pageCount = pages.size,
                    onJumpPage = { n ->
                        val targetPage = (n - 1).coerceIn(0, maxOf(0, pages.lastIndex))
                        if (settings.mode == ReaderMode.VERTICAL) {
                            scrollController.animateToItem(scope, targetPage)
                        } else {
                            pageIndex = if (settings.mode == ReaderMode.DOUBLE) (targetPage / 2) * 2 else targetPage
                        }
                    },
                    onBrowser = onOpenBrowser,
                    onClose = onClose,
                    onDoubleClickDrag = ::toggleFullscreen,
                    coverUrl = barCoverUrl,
                    onOpenDetail = {
                        detail.open(
                            SourceManga(
                                sourceId = target.sourceMangaId,
                                title = target.title,
                                coverUrl = barCoverUrl,
                            ),
                            target.type,
                        )
                    },
                )
            },
            progress = {
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(Tokens.ReaderChrome.LoadingHeight))
            },
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .focusRequester(focus)
                    .focusable()
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            Key.Escape -> {
                                if (settingsOpen || chaptersOpen) {
                                    settingsOpen = false
                                    chaptersOpen = false
                                } else {
                                    onClose()
                                }
                                true
                            }
                            Key.DirectionLeft, Key.PageUp, Key.DirectionUp -> {
                                if (rtl) goNext() else goPrev()
                                true
                            }
                            Key.DirectionRight, Key.PageDown, Key.DirectionDown, Key.Spacebar -> {
                                if (rtl) goPrev() else goNext()
                                true
                            }
                            Key.Equals, Key.Plus -> {
                                updateSettings(zoomBy(settings, +ReaderSettings.ZOOM_STEP))
                                true
                            }
                            Key.Minus -> {
                                updateSettings(zoomBy(settings, -ReaderSettings.ZOOM_STEP))
                                true
                            }
                            Key.Zero -> {
                                updateSettings(settings.copy(zoom = 1f))
                                true
                            }
                            Key.LeftBracket -> {
                                if (index > 0) index--
                                true
                            }
                            Key.RightBracket -> {
                                if (index < target.chapters.lastIndex) index++
                                true
                            }
                            else -> false
                        }
                    }
            ) {
                when {
                    error != null -> Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("取图失败", color = Tokens.Color.ReaderError, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        Text(error!!, color = Tokens.Color.ReaderTextSoft, fontSize = 13.sp)
                        if (error!!.contains("quota", ignoreCase = true)) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Komiic 今日图片额度已用完。在下方「用浏览器查看」里登录账号后关闭，" +
                                    "登录态会自动保存，额度按账号重新计算。",
                                color = Tokens.Color.ReaderTextSecondary,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(420.dp),
                            )
                        }
                        if (!error!!.contains("quota", ignoreCase = true) && error!!.contains("HTTP 404")) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "源站可能已改版、改了这本书的地址。回「浏览」重新搜索这本书再打开即可。",
                                color = Tokens.Color.ReaderTextSecondary,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(420.dp),
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { reloadKey++ }) { Text("重试") }
                            if (onOpenLogin != null && error!!.contains("quota", ignoreCase = true)) {
                                Button(onClick = onOpenLogin) { Text("登录提额度") }
                            }
                            Button(onClick = onOpenBrowser) { Text("用浏览器查看") }
                        }
                    }

                    pages.isEmpty() && !loading -> Text(
                        "该话没有图片",
                        color = Tokens.Color.ReaderTextSoft,
                        modifier = Modifier.align(Alignment.Center),
                    )

                    settings.mode == ReaderMode.VERTICAL -> BoxWithConstraints(Modifier.fillMaxSize()) {
                        // CONSTRAINT: 列宽与 item 占位高度必须共用同一比例（含 learnedRatio），避免布局重测跳动。
                        val ratio = pages.firstOrNull()
                            ?.takeIf { it.width > 0 && it.height > 0 }
                            ?.let { it.width.toFloat() / it.height }
                            ?: learnedRatio.takeIf { it > 0f }
                            ?: 0.7f
                        val fitWidth = fitHeightColumnWidth(maxWidth.value, maxHeight.value, ratio)
                        val targetWidth = (fitWidth * settings.zoom).dp
                        val hScroll = rememberScrollState()
                        val needsHScroll = targetWidth > maxWidth
                        Box(
                            Modifier
                                .fillMaxSize()
                                .then(if (needsHScroll) Modifier.horizontalScroll(hScroll) else Modifier)
                                .then(if (needsHScroll) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                                .readerVerticalDragAndTap(
                                    controller = scrollController,
                                    hScroll = hScroll,
                                    needsHScroll = needsHScroll,
                                    onTapPrev = { stepVerticalPage(-1) },
                                    onTapNext = { stepVerticalPage(+1) },
                                    onTapCenter = { chromeVisible = !chromeVisible },
                                    onDragStartLog = { downY ->
                                        sLog(
                                            "drag START y=%.0f pos=%d/%d off=%d canBack=%b canFwd=%b ratio=%.3f".format(
                                                downY,
                                                listState.firstVisibleItemIndex,
                                                pages.size,
                                                listState.firstVisibleItemScrollOffset,
                                                listState.canScrollBackward,
                                                listState.canScrollForward,
                                                learnedRatio,
                                            )
                                        )
                                    },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier.width(targetWidth).fillMaxHeight(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                itemsIndexed(pages, key = { i, page -> "$i:${page.url}" }) { i, page ->
                                    val itemRatio = when {
                                        page.width > 0 && page.height > 0 -> page.width.toFloat() / page.height
                                        learnedRatio > 0f -> learnedRatio
                                        else -> 0.7f
                                    }
                                    RemoteImage(
                                        url = page.url,
                                        contentDescription = "第 ${i + 1} 页",
                                        modifier = Modifier.fillMaxWidth(),
                                        contentScale = ContentScale.FillWidth,
                                        filterQuality = FilterQuality.Medium,
                                        headers = page.requestHeaders(),
                                        dynamicRatio = true,
                                        fallbackRatio = itemRatio,
                                        loadEnabled = !visibleOnly || readerPageVisible(listState, i, page.url),
                                        loadDelayMillis = imageLoadDelay,
                                        onRatioKnown = { real ->
                                            // CONSTRAINT: 仅在顶部区域学习占位比例，滑到中后段再改会导致整列高度变化引发跳页。
                                            if (learnedRatio <= 0f &&
                                                listState.firstVisibleItemIndex <= 2 &&
                                                real in 0.2f..3.0f
                                            ) {
                                                learnedRatio = real
                                                ratioPrefKey?.let { repository.setPref(it, real.toString()) }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    settings.mode == ReaderMode.SINGLE -> PageSpread(
                        pages = pages,
                        startIndex = pageIndex,
                        count = 1,
                        rtl = settings.direction == ReaderDirection.RTL,
                        zoom = settings.zoom,
                        loadDelayMillis = imageLoadDelay,
                        onTapNext = { pageIndex = (pageIndex + 1).coerceAtMost(lastStartNow()) },
                        onTapPrev = { pageIndex = (pageIndex - 1).coerceAtLeast(0) },
                        onTapCenter = { chromeVisible = !chromeVisible },
                    )

                    else -> PageSpread(
                        pages = pages,
                        startIndex = pageIndex,
                        count = 2,
                        rtl = settings.direction == ReaderDirection.RTL,
                        zoom = settings.zoom,
                        loadDelayMillis = imageLoadDelay,
                        onTapNext = { pageIndex = (pageIndex + 2).coerceAtMost(lastStartNow()) },
                        onTapPrev = { pageIndex = (pageIndex - 2).coerceAtLeast(0) },
                        onTapCenter = { chromeVisible = !chromeVisible },
                    )
                }

                chapterToast?.let { msg ->
                    Text(
                        msg,
                        color = Tokens.Color.ReaderText,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                            .background(Tokens.Color.ReaderScrim, RoundedCornerShape(6.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }

                if (scrollController.edgeAccum != 0f) {
                    Text(
                        if (scrollController.edgeAccum < 0f) "再往上滚就切至上一话" else "再往下滚就切至下一话",
                        color = Tokens.Color.ReaderText,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .background(Tokens.Color.ReaderScrim, RoundedCornerShape(8.dp))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }

                if (showEndPanel) {
                    Column(
                        Modifier
                            .align(Alignment.Center)
                            .background(Tokens.Color.ReaderPanel, RoundedCornerShape(10.dp))
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("已读完 · 已是最后一话", color = Tokens.Color.ReaderText, fontSize = 15.sp)
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { showEndPanel = false; reloadKey++ }) { Text("重读本话") }
                            Button(onClick = onReturnToShelf) { Text("返回书架") }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(tween(chromeExitMs)),
            exit = fadeOut(tween(chromeExitMs)),
        ) {
            Box(Modifier.fillMaxSize()) {
                if (settingsOpen || chaptersOpen) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                settingsOpen = false
                                chaptersOpen = false
                            }
                    )
                }
                AnimatedVisibility(
                    visible = chromeVisible,
                    enter = slideInVertically(
                        animationSpec = tween(chromeAnimMs, easing = ReaderChromeEasing),
                        initialOffsetY = { it },
                    ) + fadeIn(tween(chromeAnimMs)),
                    exit = slideOutVertically(
                        animationSpec = tween(chromeExitMs, easing = ReaderChromeEasing),
                        targetOffsetY = { it },
                    ) + fadeOut(tween(chromeExitMs)),
                    modifier = Modifier.align(Alignment.BottomCenter),
                ) {
                    Column(
                        Modifier.padding(bottom = ReaderBottomInset),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ReaderPanelMotion(
                            settingsOpen = settingsOpen,
                            chaptersOpen = chaptersOpen,
                            reducedMotion = false,
                            chapters = {
                                ReaderChapterPanel(
                                    chapters = target.chapters,
                                    currentIndex = index,
                                    onSelect = { selected ->
                                        scrollController.stopAll(clearEdge = true)
                                        index = selected
                                        pageIndex = 0
                                        currentPage = 0
                                        if (settings.mode == ReaderMode.VERTICAL) listState.requestScrollToItem(0)
                                        chaptersOpen = false
                                        focus.requestFocus()
                                    },
                                )
                            },
                            settings = {
                                ReaderSettingsPanel(
                                    settings = settings,
                                    onSettings = ::updateSettings,
                                )
                            },
                        )
                        ReaderBottomGroup(
                            canPrev = index > 0,
                            canNext = index < target.chapters.lastIndex,
                            settingsOpen = settingsOpen,
                            onPrev = { if (index > 0) index-- },
                            onNext = { if (index < target.chapters.lastIndex) index++ },
                            onToggleSettings = { settingsOpen = !settingsOpen; chaptersOpen = false },
                            chaptersOpen = chaptersOpen,
                            onToggleChapters = { chaptersOpen = !chaptersOpen; settingsOpen = false },
                        )
                    }
                }
                ReaderFullscreenButton(
                    fullscreen = fullscreen,
                    onToggle = ::toggleFullscreen,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = ReaderCornerInset, bottom = ReaderCornerInset),
                )
            }
        }

        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = { newTarget ->
                detail.close()
                index = newTarget.startIndex.coerceIn(0, target.chapters.lastIndex)
            },
            onOpenBrowser = { _, _ -> onOpenBrowser() },
        )
    }
}

private const val READ_DONE_TAIL = 3
private const val READING_SECONDS_PER_PAGE = 60
private val SCROLL_LOG: Boolean = System.getProperty("gamanga.scrolllog") == "1"
private const val CHAPTER_TOAST_MS = 2_000L
private const val EDGE_HINT_MS = 2_500L
private const val CHAPTER_JUMP_COOLDOWN_MS = 800L
private const val ZOOM_PREF_DEBOUNCE_MS = 400L
