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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.AppKeyDispatcher
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.ChapterEdge
import app.gamanga.desktop.model.KeyStrokeSpec
import app.gamanga.desktop.model.ReaderBgPreset
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderFilterPreset
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReaderVisualSettings
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.model.keyStrokeFromAwtEvent
import app.gamanga.desktop.model.keyStrokeFromComposeEvent
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.model.StripChapterChunk
import app.gamanga.desktop.model.StripFeedRow
import app.gamanga.desktop.model.WHEEL_SCROLL_PX_PER_LINE
import app.gamanga.desktop.model.buildColorMatrixValues
import app.gamanga.desktop.model.fitHeightColumnWidth
import app.gamanga.desktop.model.flattenStripFeed
import app.gamanga.desktop.model.READER_DISPLAY_MAX_PIXELS
import app.gamanga.desktop.model.READER_DISPLAY_MAX_SIDE
import app.gamanga.desktop.model.locateStripRow
import app.gamanga.desktop.model.planSpreads
import app.gamanga.desktop.model.spreadChapterEdge
import app.gamanga.desktop.model.spreadRangeForPage
import app.gamanga.desktop.model.shouldKeepEndPanelVisible
import app.gamanga.desktop.model.stepSpreadStart
import app.gamanga.desktop.model.trimStripChunks
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.formatLocalChapterDisplayName
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.reader.PageSpread
import app.gamanga.desktop.ui.reader.ReaderAutoScrollBar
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
import app.gamanga.desktop.ui.reader.ReaderMagnifierHost
import app.gamanga.desktop.ui.reader.ReaderPanelMotion
import app.gamanga.desktop.ui.reader.ReaderPrefetch
import app.gamanga.desktop.ui.reader.ReaderScrollController
import app.gamanga.desktop.ui.reader.ReaderSeekBar
import app.gamanga.desktop.ui.reader.ReaderSettingsPanel
import app.gamanga.desktop.ui.reader.ReaderViewportMotion
import app.gamanga.desktop.ui.reader.VISIBLE_IMAGE_SETTLE_MILLIS
import app.gamanga.desktop.ui.reader.loadChapterPages
import app.gamanga.desktop.ui.reader.readerPageVisible
import app.gamanga.desktop.ui.reader.readerVerticalDragAndTap
import app.gamanga.desktop.ui.reader.readerWheelInput
import app.gamanga.desktop.ui.reader.resolveScreenshotDir
import app.gamanga.desktop.ui.reader.saveReaderScreenshot
import app.gamanga.desktop.ui.reader.zoomBy
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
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
    var stripChunks by remember { mutableStateOf<List<StripChapterChunk>>(emptyList()) }
    var appendingNext by remember { mutableStateOf(false) }
    var streamSessionKey by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var currentPage by remember { mutableIntStateOf(if (index == initialIndex) savedPage else 0) }
    var pageIndex by remember { mutableIntStateOf(0) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var appendBlockedChId by remember(streamSessionKey, reloadKey) { mutableStateOf<String?>(null) }
    var chapterToast by remember { mutableStateOf<String?>(null) }
    var screenshotToastPath by remember { mutableStateOf<java.nio.file.Path?>(null) }
    var pendingJumpPage by remember { mutableStateOf<Int?>(null) }
    val shortcutBindings by ShortcutStore.bindings.collectAsState()
    var pageEditing by remember { mutableStateOf(false) }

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

    val mangaPrefKey = remember(target.localMangaId, target.type, target.sourceMangaId) {
        target.localMangaId ?: "${target.type.name}-${target.sourceMangaId}"
    }
    var bookmarks by remember(mangaPrefKey) { mutableStateOf(repository.bookmarksOf(mangaPrefKey)) }
    fun readGlobalSettings(): ReaderSettings = ReaderSettings(
        mode = ReaderMode.of(repository.getPref(ReaderSettings.KEY_MODE)),
        zoom = repository.getPref(ReaderSettings.KEY_ZOOM)?.toFloatOrNull()
            ?.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX) ?: 1f,
        direction = ReaderDirection.of(repository.getPref(ReaderSettings.KEY_DIRECTION)),
        coverOffset = repository.getPref(ReaderSettings.KEY_COVER_OFFSET) == "1",
    )
    var perManga by remember(mangaPrefKey) { mutableStateOf(repository.readerPrefOf(mangaPrefKey) != null) }
    var settings by remember(mangaPrefKey) {
        mutableStateOf(repository.readerPrefOf(mangaPrefKey) ?: readGlobalSettings())
    }
    val pageRatios = remember(index, pages) { mutableStateMapOf<Int, Float>() }
    val spreads = remember(pages, pageRatios.toMap(), settings.mode, settings.coverOffset) {
        if (settings.mode == ReaderMode.VERTICAL) return@remember emptyList()
        val ratioList = pages.indices.map { i ->
            val p = pages[i]
            if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
        }
        planSpreads(ratioList, settings.mode, settings.coverOffset)
    }
    var zoomPrefJob by remember { mutableStateOf<Job?>(null) }
    val latestSettings by rememberUpdatedState(settings)
    val latestPerManga by rememberUpdatedState(perManga)
    fun updateSettings(next: ReaderSettings) {
        val prev = settings
        settings = next
        if (next.coverOffset != prev.coverOffset && next.mode == ReaderMode.DOUBLE && pages.isNotEmpty()) {
            val ratioList = pages.indices.map { i ->
                val p = pages[i]
                if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
            }
            val newSpreads = planSpreads(ratioList, next.mode, next.coverOffset)
            val sp = spreadRangeForPage(newSpreads, pageIndex) ?: 0..0
            val rangeText = if (sp.first == sp.last) "第 ${sp.first + 1} 页（单页）" else "第 ${sp.first + 1}–${sp.last + 1} 页"
            chapterToast = (if (next.coverOffset) "首页单页已开启" else "首页单页已关闭") + " · 当前$rangeText"
        }
        if (perManga) {
            if (next.zoom == prev.zoom) {
                repository.saveMangaReaderPrefAsync(mangaPrefKey, next)
            } else {
                zoomPrefJob?.cancel()
                zoomPrefJob = scope.launch {
                    delay(ZOOM_PREF_DEBOUNCE_MS)
                    repository.saveMangaReaderPrefAsync(mangaPrefKey, next)
                }
            }
            return
        }
        if (next.mode != prev.mode) repository.setPrefAsync(ReaderSettings.KEY_MODE, next.mode.name)
        if (next.direction != prev.direction) repository.setPrefAsync(ReaderSettings.KEY_DIRECTION, next.direction.name)
        if (next.coverOffset != prev.coverOffset) {
            repository.setPrefAsync(ReaderSettings.KEY_COVER_OFFSET, if (next.coverOffset) "1" else "0")
        }
        if (next.zoom != prev.zoom) {
            zoomPrefJob?.cancel()
            zoomPrefJob = scope.launch {
                delay(ZOOM_PREF_DEBOUNCE_MS)
                repository.setPrefAsync(ReaderSettings.KEY_ZOOM, next.zoom.toString())
            }
        }
    }
    fun togglePerManga(enable: Boolean) {
        if (perManga == enable) return
        zoomPrefJob?.cancel()
        perManga = enable
        if (enable) {
            repository.saveMangaReaderPrefAsync(mangaPrefKey, settings)
        } else {
            repository.deleteMangaReaderPrefAsync(mangaPrefKey)
            settings = readGlobalSettings()
        }
    }
    fun readVisualSettings(): ReaderVisualSettings = ReaderVisualSettings(
        bgPreset = ReaderBgPreset.of(repository.getPref(ReaderVisualSettings.KEY_BG_PRESET)),
        filterPreset = ReaderFilterPreset.of(repository.getPref(ReaderVisualSettings.KEY_FILTER_PRESET)),
        brightness = repository.getPref(ReaderVisualSettings.KEY_BRIGHTNESS)?.toFloatOrNull()
            ?.coerceIn(ReaderVisualSettings.BRIGHTNESS_MIN, ReaderVisualSettings.BRIGHTNESS_MAX) ?: 1f,
        contrast = repository.getPref(ReaderVisualSettings.KEY_CONTRAST)?.toFloatOrNull()
            ?.coerceIn(ReaderVisualSettings.CONTRAST_MIN, ReaderVisualSettings.CONTRAST_MAX) ?: 1f,
    )
    var visual by remember { mutableStateOf(readVisualSettings()) }
    var visualPrefJob by remember { mutableStateOf<Job?>(null) }
    val latestVisual by rememberUpdatedState(visual)
    val activeColorFilter = remember(visual) {
        buildColorMatrixValues(visual)?.let { ColorFilter.colorMatrix(ColorMatrix(it)) }
    }
    fun updateVisual(next: ReaderVisualSettings) {
        val prev = visual
        visual = next
        if (next.bgPreset != prev.bgPreset) repository.setPrefAsync(ReaderVisualSettings.KEY_BG_PRESET, next.bgPreset.name)
        if (next.filterPreset != prev.filterPreset) repository.setPrefAsync(ReaderVisualSettings.KEY_FILTER_PRESET, next.filterPreset.name)
        if (next.brightness != prev.brightness || next.contrast != prev.contrast) {
            visualPrefJob?.cancel()
            visualPrefJob = scope.launch {
                delay(ZOOM_PREF_DEBOUNCE_MS)
                repository.setPrefAsync(ReaderVisualSettings.KEY_BRIGHTNESS, next.brightness.toString())
                repository.setPrefAsync(ReaderVisualSettings.KEY_CONTRAST, next.contrast.toString())
            }
        }
    }
    var autoNextChapter by remember {
        mutableStateOf(repository.getPref(ReaderVisualSettings.KEY_AUTO_NEXT) != "0")
    }
    var nextPrefetchedChapterId by remember(index) { mutableStateOf<String?>(null) }
    val savedAutoScrollSpeed = remember {
        repository.getPref(ReaderVisualSettings.KEY_AUTO_SCROLL_SPEED)?.toFloatOrNull()
            ?.coerceIn(ReaderScrollController.AUTO_SCROLL_MIN_PX, ReaderScrollController.AUTO_SCROLL_MAX_PX)
            ?: ReaderScrollController.AUTO_SCROLL_DEFAULT_PX
    }

    DisposableEffect(mangaPrefKey) {
        onDispose {
            zoomPrefJob?.cancel()
            visualPrefJob?.cancel()
            if (latestPerManga) {
                runCatching { repository.saveMangaReaderPref(mangaPrefKey, latestSettings) }
            } else {
                runCatching { repository.setPref(ReaderSettings.KEY_ZOOM, latestSettings.zoom.toString()) }
            }
            runCatching {
                repository.setPref(ReaderVisualSettings.KEY_BRIGHTNESS, latestVisual.brightness.toString())
                repository.setPref(ReaderVisualSettings.KEY_CONTRAST, latestVisual.contrast.toString())
            }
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
        val seamless = delta > 0 && settings.mode == ReaderMode.VERTICAL && autoNextChapter
        if (seamless) {
            val localId = target.localMangaId
            val currentCh = chapter
            if (localId != null && currentCh != null && pages.isNotEmpty()) {
                repository.saveProgressAsync(
                    ReadingProgress(localId, "$localId#${currentCh.id}", pages.lastIndex, pages.size),
                    markChapterRead = true,
                )
            }
        }
        index = next
        pageIndex = 0
        currentPage = 0
        streamSessionKey++
        val prefix = when {
            seamless -> "已衔接"
            delta > 0 -> "下一话"
            else -> "上一话"
        }
        chapterToast = "$prefix · " + target.chapters.getOrNull(next)?.name.orEmpty()
    }

    val pagesEmptyState by rememberUpdatedState(pages.isEmpty())
    val jumpChapterState by rememberUpdatedState(::jumpChapter)
    val autoNextState by rememberUpdatedState(autoNextChapter)
    val streamActiveState by rememberUpdatedState(settings.mode == ReaderMode.VERTICAL && autoNextChapter)
    val hasNextState by rememberUpdatedState(index + 1 < target.chapters.size)
    val nextReadyState by rememberUpdatedState(
        autoNextChapter &&
            settings.mode == ReaderMode.VERTICAL &&
            nextPrefetchedChapterId != null &&
            nextPrefetchedChapterId == target.chapters.getOrNull(index + 1)?.id
    )
    val scrollController = remember(listState) {
        ReaderScrollController(
            listState = listState,
            isEmpty = { pagesEmptyState },
            smoothWheel = { true },
            onScrollUp = { showEndPanel = false },
            onJumpChapter = { delta, edge -> jumpChapterState(delta, edge) },
            onAutoScrollReachEnd = {
                when {
                    hasNextState && autoNextState -> {
                        jumpChapterState(+1, ChapterEdge.NEXT)
                        true
                    }
                    !hasNextState -> {
                        showEndPanel = true
                        false
                    }
                    else -> false
                }
            },
            instantNextEdge = { nextReadyState },
            suppressNextEdge = { streamActiveState },
            log = ::sLog,
        ).apply { setAutoScrollSpeed(savedAutoScrollSpeed) }
    }
    LaunchedEffect(scrollController) { scrollController.runLoop() }
    LaunchedEffect(BossKeyTray.hidden) {
        if (BossKeyTray.hidden) scrollController.stopAutoScroll()
    }
    LaunchedEffect(streamSessionKey, pages.size, loading) {
        if (!loading && pages.isNotEmpty()) scrollController.notifyContentReady()
    }
    DisposableEffect(scrollController) {
        onDispose {
            scrollController.stopAutoScroll()
            scrollController.stopAll()
        }
    }

    LaunchedEffect(chapterToast) {
        if (chapterToast != null) {
            delay(CHAPTER_TOAST_MS)
            chapterToast = null
        }
    }
    LaunchedEffect(screenshotToastPath) {
        if (screenshotToastPath != null) {
            delay(4_500L)
            screenshotToastPath = null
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

    LaunchedEffect(streamSessionKey) {
        pageIndex = if (streamSessionKey == 0 && index == initialIndex) savedPage else 0
        showEndPanel = false
        scrollController.stopAll(clearEdge = true)
        focus.requestFocus()
    }

    LaunchedEffect(streamSessionKey, reloadKey) {
        loading = true
        error = null
        pages = emptyList()
        stripChunks = emptyList()
        appendingNext = false
        val restoreTo = pendingJumpPage?.also { pendingJumpPage = null }
            ?: if (streamSessionKey == 0 && reloadKey == 0 && index == initialIndex) savedPage else 0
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
                    val probe = restoreTo.coerceIn(0, list.lastIndex)
                    // CONSTRAINT: 比例探测必须限时，避免首图网络阻塞导致顶部加载条永不消失。
                    val bmp = withTimeoutOrNull(1500) {
                        ImageCache.load(
                            list[probe].url,
                            list[probe].requestHeaders(),
                            foreground = true,
                            maxSide = READER_DISPLAY_MAX_SIDE,
                            maxPixels = READER_DISPLAY_MAX_PIXELS,
                        )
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
                            ratioPrefKey?.let { repository.setPrefAsync(it, real.toString()) }
                        }
                    }
                }
                list
            },
            onSuccess = { list ->
                sLog("pages SET size=${list.size} first=${list.firstOrNull()?.url?.takeLast(24)}")
                pages = list
                stripChunks = if (chapter != null && list.isNotEmpty()) {
                    listOf(StripChapterChunk(index, chapter, list))
                } else {
                    emptyList()
                }
                val localId = target.localMangaId
                val chId = chapter?.id
                if (localId != null && chId != null && list.isNotEmpty()) {
                    repository.updateChapterPageCountAsync("$localId#$chId", list.size)
                }
            },
            onError = { msg -> error = msg },
        )
        loading = false
        sLog("chapter RESTORE to=$restoreTo pages=${pages.size} mode=${settings.mode} ratio=%.3f".format(learnedRatio))
        currentPage = restoreTo
        pageIndex = restoreTo.coerceIn(0, maxOf(0, pages.lastIndex))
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
                    repository.addReadingSecondsAsync(pending)
                    pending = 0
                }
            }
        } finally {
            if (pending > 0) repository.addReadingSecondsAsync(pending)
        }
    }

    LaunchedEffect(chapter?.id, target.localMangaId) {
        val localId = target.localMangaId
        val chapterId = chapter?.id
        if (localId != null && chapterId != null) {
            // CONSTRAINT: 与 setChapterOpenedAsync / saveProgressAsync 共用单线程 writeScope，先进先出确保外键先行落库。
            repository.ensureReadingRowsAsync(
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

    val streamActive = settings.mode == ReaderMode.VERTICAL && autoNextChapter
    LaunchedEffect(streamActive) {
        if (streamActive && scrollController.edgeAccum > 0f) {
            scrollController.edgeAccum = 0f
        }
    }
    val stripRows = remember(stripChunks, streamActive) {
        if (streamActive) flattenStripFeed(stripChunks) else emptyList()
    }
    val streamPageRows = remember(streamActive, stripRows) {
        if (streamActive) stripRows.filterIsInstance<StripFeedRow.Page>() else emptyList()
    }
    val streamPages = remember(streamPageRows) { streamPageRows.map { it.page } }
    val streamPageKeys = remember(streamPageRows) { streamPageRows.map { it.key } }
    val currentStripRows by rememberUpdatedState(stripRows)
    val currentStripChunks by rememberUpdatedState(stripChunks)
    val currentAutoNextChapter by rememberUpdatedState(autoNextChapter)

    LaunchedEffect(autoNextChapter, settings.mode) {
        if ((!autoNextChapter || settings.mode != ReaderMode.VERTICAL) && stripChunks.size > 1) {
            val active = stripChunks.firstOrNull { it.chapterIndex == index }
            if (active != null) {
                stripChunks = listOf(active)
                pages = active.pages
                if (settings.mode == ReaderMode.VERTICAL) {
                    listState.requestScrollToItem(currentPage.coerceIn(0, maxOf(0, active.pages.lastIndex)))
                }
            }
        }
    }

    // CONSTRAINT: 切模式页码对齐与页码收集必须留在同一 effect 按顺序执行，
    // 否则页模式收集器先读旧 pageIndex=0 会把 currentPage 冲成 0。
    var lastMode by remember { mutableStateOf(settings.mode) }
    LaunchedEffect(streamSessionKey, pages.size, settings.mode) {
        val localId = target.localMangaId
        fun recordForChapter(chIdx: Int, page: Int, chPages: List<PageImage>) {
            val ch = target.chapters.getOrNull(chIdx)
            if (page != currentPage) {
                sLog("record ch=$chIdx page=$page (was $currentPage) mode=${settings.mode} firstVisible=${listState.firstVisibleItemIndex}")
            }
            currentPage = page
            if (localId != null && ch != null) {
                repository.saveProgressAsync(
                    ReadingProgress(localId, "$localId#${ch.id}", page, chPages.size),
                    markChapterRead = chPages.isNotEmpty() && page >= maxOf(0, chPages.size - READ_DONE_TAIL),
                )
            }
        }
        val modeChanged = lastMode != settings.mode
        lastMode = settings.mode
        if (modeChanged) {
            scrollController.stopAll(clearEdge = true)
            if (settings.mode != ReaderMode.VERTICAL) scrollController.stopAutoScroll()
        }
        val safe = currentPage.coerceIn(0, maxOf(0, pages.lastIndex))
        if (settings.mode == ReaderMode.VERTICAL) {
            if (modeChanged) {
                val activeCh = chapter
                if (activeCh != null && pages.isNotEmpty() && currentStripChunks.none { it.chapterIndex == index }) {
                    stripChunks = listOf(StripChapterChunk(index, activeCh, pages))
                }
                val rowsNow = if (currentAutoNextChapter) flattenStripFeed(stripChunks) else emptyList()
                val targetItem = if (rowsNow.isNotEmpty()) {
                    rowsNow.indexOfFirst { it is StripFeedRow.Page && it.chapterIndex == index && it.pageIndex == safe }
                        .takeIf { it >= 0 } ?: safe
                } else {
                    safe
                }
                sLog("mode SYNC mode=${settings.mode} safe=$safe targetItem=$targetItem pages=${pages.size}")
                listState.scrollToItem(targetItem)
                withFrameNanos { }
                listState.scrollToItem(targetItem)
                sLog("mode SYNC done firstVisible=${listState.firstVisibleItemIndex}")
            }
            snapshotFlow {
                val rows = currentStripRows
                if (rows.isNotEmpty()) {
                    locateStripRow(rows, listState.firstVisibleItemIndex)
                        ?: (index to listState.firstVisibleItemIndex.coerceIn(0, maxOf(0, pages.lastIndex)))
                } else {
                    index to listState.firstVisibleItemIndex.coerceIn(0, maxOf(0, pages.lastIndex))
                }
            }.distinctUntilChanged().collect { (visChIdx, visPageIdx) ->
                if (visChIdx != index && visChIdx in target.chapters.indices) {
                    val prevCh = target.chapters.getOrNull(index)
                    val prevPages = pages
                    if (localId != null && prevCh != null && prevPages.isNotEmpty()) {
                        repository.saveProgressAsync(
                            ReadingProgress(localId, "$localId#${prevCh.id}", prevPages.lastIndex, prevPages.size),
                            markChapterRead = true,
                        )
                    }
                    val nextChunk = currentStripChunks.firstOrNull { it.chapterIndex == visChIdx }
                    if (nextChunk != null) {
                        pages = nextChunk.pages
                        index = visChIdx
                        currentPage = visPageIdx
                        if (localId != null) {
                            repository.saveProgressAsync(
                                ReadingProgress(localId, "$localId#${nextChunk.chapter.id}", visPageIdx, nextChunk.pages.size),
                                markChapterRead = nextChunk.pages.isNotEmpty() && visPageIdx >= maxOf(0, nextChunk.pages.size - READ_DONE_TAIL),
                            )
                        }
                        val (trimmed, removedRows) = trimStripChunks(currentStripChunks, visChIdx)
                        if (removedRows > 0) {
                            val curIdx = listState.firstVisibleItemIndex
                            val curOff = listState.firstVisibleItemScrollOffset
                            stripChunks = trimmed
                            listState.requestScrollToItem((curIdx - removedRows).coerceAtLeast(0), curOff)
                        }
                    }
                } else {
                    recordForChapter(index, visPageIdx, pages)
                }
            }
        } else {
            if (modeChanged) pageIndex = safe
            snapshotFlow { pageIndex }.collect { recordForChapter(index, it, pages) }
        }
    }

    val visibleOnly = target.type == SourceType.COPYMANGA
    val imageLoadDelay = if (visibleOnly) VISIBLE_IMAGE_SETTLE_MILLIS else 0L
    ReaderPrefetch(
        pages = if (streamActive && streamPages.isNotEmpty()) streamPages else pages,
        mode = settings.mode,
        listState = listState,
        visibleOnly = visibleOnly,
        isLocal = target.type == SourceType.LOCAL,
        maxDecodeSide = READER_DISPLAY_MAX_SIDE,
        maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
        pageKeys = if (streamActive && streamPageKeys.isNotEmpty()) streamPageKeys else null,
    ) { pageIndex }

    LaunchedEffect(streamSessionKey, reloadKey, settings.mode, autoNextChapter, listState) {
        if (settings.mode != ReaderMode.VERTICAL || !autoNextChapter) return@LaunchedEffect
        snapshotFlow {
            val rows = currentStripRows
            val chunks = currentStripChunks
            Triple(listState.firstVisibleItemIndex, rows.size, chunks.lastOrNull()?.chapterIndex)
        }.distinctUntilChanged().collect { (firstVis, rowCount, lastChIdx) ->
            if (loading || appendingNext || lastChIdx == null || rowCount == 0) return@collect
            val nextIdx = lastChIdx + 1
            val nextCh = target.chapters.getOrNull(nextIdx) ?: return@collect
            if (appendBlockedChId == nextCh.id) return@collect
            val isCopymanga = target.type == SourceType.COPYMANGA
            val threshold = if (isCopymanga) 2 else 4
            val remaining = (rowCount - 1) - firstVis
            if (remaining > threshold) return@collect
            val sessionAtStart = streamSessionKey
            appendingNext = true
            try {
                delay(if (isCopymanga) 350L else 150L)
                if (sessionAtStart != streamSessionKey || !currentAutoNextChapter || settings.mode != ReaderMode.VERTICAL) {
                    return@collect
                }
                val nextPages = runCatching {
                    val localId = target.localMangaId
                    val localKey = if (localId != null) "$localId#${nextCh.id}" else null
                    val local = if (localKey != null) {
                        runCatching { downloadManager.localPages(localKey) }.getOrDefault(emptyList())
                    } else {
                        emptyList()
                    }
                    local.ifEmpty {
                        withContext(Dispatchers.IO) { adapter?.pages(nextCh.id).orEmpty() }
                    }
                }.getOrElse { e ->
                    if (e is CancellationException) throw e
                    if (e is app.gamanga.desktop.source.CopyRestrictedException) {
                        chapterToast = e.message ?: "拷贝漫画已暂停自动请求"
                    }
                    emptyList()
                }
                if (sessionAtStart != streamSessionKey || !currentAutoNextChapter || settings.mode != ReaderMode.VERTICAL) {
                    return@collect
                }
                if (nextPages.isEmpty()) {
                    appendBlockedChId = nextCh.id
                    return@collect
                }
                val warmCount = if (isCopymanga) 1 else 2
                nextPages.take(warmCount).forEach { p ->
                    runCatching {
                        ImageCache.loadTiles(
                            url = p.url,
                            headers = p.requestHeaders(),
                            foreground = false,
                            maxSide = READER_DISPLAY_MAX_SIDE,
                            maxPixels = READER_DISPLAY_MAX_PIXELS,
                            allowVerticalTiling = true,
                        )
                    }
                }
                if (sessionAtStart != streamSessionKey || !currentAutoNextChapter || settings.mode != ReaderMode.VERTICAL) {
                    return@collect
                }
                if (currentStripChunks.none { it.chapterIndex == nextIdx }) {
                    stripChunks = currentStripChunks + StripChapterChunk(nextIdx, nextCh, nextPages)
                    nextPrefetchedChapterId = nextCh.id
                    target.localMangaId?.let { lid ->
                        repository.updateChapterPageCountAsync("$lid#${nextCh.id}", nextPages.size)
                    }
                }
            } finally {
                appendingNext = false
            }
        }
    }

    var verticalStepPx by remember { mutableFloatStateOf(WHEEL_SCROLL_PX_PER_LINE * 2f) }

    val rtl = settings.direction == ReaderDirection.RTL && settings.mode != ReaderMode.VERTICAL
    val currentSettings by rememberUpdatedState(settings)
    val currentSpreads by rememberUpdatedState(spreads)
    // CONSTRAINT: 边界下标必须调用时现算，避免被长生命周期手势闭包捕获空章时的 0。
    fun activeSpreadNow(): IntRange = spreadRangeForPage(currentSpreads, pageIndex) ?: 0..0

    fun goPrev() {
        showEndPanel = false
        if (currentSettings.mode == ReaderMode.VERTICAL) {
            if (pages.isEmpty()) return
            scrollController.enqueueWheel(-verticalStepPx)
        } else {
            if (pages.isEmpty()) return
            if (spreadChapterEdge(currentSpreads, pageIndex, forward = false) == ChapterEdge.PREV) {
                jumpChapter(-1, ChapterEdge.PREV)
                return
            }
            pageIndex = stepSpreadStart(currentSpreads, pageIndex, forward = false)
        }
    }

    fun goNext() {
        if (currentSettings.mode == ReaderMode.VERTICAL) {
            if (pages.isEmpty()) return
            scrollController.enqueueWheel(verticalStepPx)
        } else {
            if (pages.isEmpty()) return
            if (spreadChapterEdge(currentSpreads, pageIndex, forward = true) == ChapterEdge.NEXT) {
                jumpChapter(+1, ChapterEdge.NEXT)
                return
            }
            showEndPanel = false
            pageIndex = stepSpreadStart(currentSpreads, pageIndex, forward = true)
        }
    }

    fun jumpToPage(targetPage: Int) {
        showEndPanel = false
        val clamped = targetPage.coerceIn(0, maxOf(0, pages.lastIndex))
        if (settings.mode == ReaderMode.VERTICAL) {
            val targetRow = if (streamActive && stripRows.isNotEmpty()) {
                stripRows.indexOfFirst { it is StripFeedRow.Page && it.chapterIndex == index && it.pageIndex == clamped }
                    .takeIf { it >= 0 } ?: clamped
            } else {
                clamped
            }
            scrollController.jumpToItem(scope, targetRow)
        } else {
            pageIndex = spreadRangeForPage(currentSpreads, clamped)?.first ?: clamped
        }
    }

    val activeChapterId = chapter?.id.orEmpty()
    LaunchedEffect(pageIndex, currentPage, pages.size, settings.mode) {
        if (showEndPanel && !shouldKeepEndPanelVisible(showEndPanel, currentPage, pages.size)) {
            showEndPanel = false
        }
    }
    val isBookmarked = activeChapterId.isNotEmpty() &&
        bookmarks.any { it.chapterId == activeChapterId && it.page == currentPage }

    fun toggleCurrentBookmark() {
        val ch = chapter ?: return
        val added = repository.toggleBookmark(
            mangaId = mangaPrefKey,
            chapterId = ch.id,
            chapterName = ch.name,
            page = currentPage.coerceAtLeast(0),
        )
        bookmarks = repository.bookmarksOf(mangaPrefKey)
        chapterToast = if (added) "已添加书签 · ${ch.name} 第 ${currentPage + 1} 页" else "已取消书签"
    }

    fun captureCurrentScreenshot() {
        val ch = chapter ?: return
        if (pages.isEmpty()) return
        val sp = if (settings.mode == ReaderMode.DOUBLE) {
            spreadRangeForPage(currentSpreads, pageIndex) ?: 0..0
        } else {
            val p = currentPage.coerceIn(0, pages.lastIndex)
            p..p
        }
        val selectedPages = (sp.first..sp.last).mapNotNull { pages.getOrNull(it) }
        val pageLabel = if (sp.first == sp.last) "${sp.first + 1}" else "${sp.first + 1}-${sp.last + 1}"
        scope.launch {
            val result = saveReaderScreenshot(
                title = target.title,
                chapterName = ch.name,
                pageLabel = pageLabel,
                pages = selectedPages,
                rtl = settings.direction == ReaderDirection.RTL,
                allowVerticalTiling = settings.mode == ReaderMode.VERTICAL,
                outputDir = resolveScreenshotDir(repository),
            )
            result.fold(
                onSuccess = { path ->
                    chapterToast = null
                    screenshotToastPath = path
                },
                onFailure = { err ->
                    screenshotToastPath = null
                    chapterToast = "截图失败：${err.message ?: "未知错误"}"
                },
            )
        }
    }

    fun wheelPageTurn(forward: Boolean) {
        if (pages.isEmpty()) return
        val edge = spreadChapterEdge(currentSpreads, pageIndex, forward)
        if (edge == ChapterEdge.NONE) {
            scrollController.edgeAccum = 0f
            if (forward) goNext() else goPrev()
            return
        }
        scrollController.chargePageEdge(edge, forward)
    }

    fun handleReaderKey(
        stroke: KeyStrokeSpec?,
        isEscape: Boolean,
        rawAwtCode: Int? = null,
        rawComposeKey: Key? = null,
    ): Boolean {
        if (pageEditing || detail.selected != null) return false
        if (isEscape) {
            if (settingsOpen || chaptersOpen) {
                settingsOpen = false
                chaptersOpen = false
                focus.requestFocus()
            } else {
                onClose()
            }
            return true
        }
        val matchedAction = stroke?.let { s ->
            shortcutBindings.entries.firstOrNull { it.value == s }?.key
                ?: ShortcutStore.matchStroke(s)
        }
        if (matchedAction != null) {
            when (matchedAction) {
                ShortcutAction.BOSS_KEY -> return false
                ShortcutAction.NEXT_PAGE -> {
                    if (stroke.keyCode == "LEFT" || stroke.keyCode == "RIGHT") {
                        if (rtl) goPrev() else goNext()
                    } else {
                        goNext()
                    }
                    return true
                }
                ShortcutAction.PREV_PAGE -> {
                    if (stroke.keyCode == "LEFT" || stroke.keyCode == "RIGHT") {
                        if (rtl) goNext() else goPrev()
                    } else {
                        goPrev()
                    }
                    return true
                }
                ShortcutAction.NEXT_CHAPTER -> {
                    if (index < target.chapters.lastIndex) jumpChapter(+1, ChapterEdge.NEXT)
                    return true
                }
                ShortcutAction.PREV_CHAPTER -> {
                    if (index > 0) jumpChapter(-1, ChapterEdge.PREV)
                    return true
                }
                ShortcutAction.TOGGLE_AUTO_SCROLL -> {
                    if (settings.mode == ReaderMode.VERTICAL) {
                        if (scrollController.autoScrollEnabled) scrollController.toggleAutoScrollPause()
                        else scrollController.startAutoScroll()
                    } else if (stroke.keyCode == "SPACE") {
                        if (rtl) goPrev() else goNext()
                    }
                    return true
                }
                ShortcutAction.TOGGLE_FULLSCREEN -> {
                    toggleFullscreen()
                    return true
                }
                ShortcutAction.TOGGLE_BOOKMARK -> {
                    toggleCurrentBookmark()
                    return true
                }
                ShortcutAction.SCREENSHOT -> {
                    captureCurrentScreenshot()
                    return true
                }
            }
        }
        val isPageUp = rawAwtCode == java.awt.event.KeyEvent.VK_PAGE_UP ||
            rawAwtCode == java.awt.event.KeyEvent.VK_UP ||
            rawAwtCode == java.awt.event.KeyEvent.VK_KP_UP ||
            rawComposeKey == Key.PageUp ||
            rawComposeKey == Key.DirectionUp
        if (isPageUp) {
            if (rtl) goNext() else goPrev()
            return true
        }
        val isPageDown = rawAwtCode == java.awt.event.KeyEvent.VK_PAGE_DOWN ||
            rawAwtCode == java.awt.event.KeyEvent.VK_DOWN ||
            rawAwtCode == java.awt.event.KeyEvent.VK_KP_DOWN ||
            rawComposeKey == Key.PageDown ||
            rawComposeKey == Key.DirectionDown
        if (isPageDown) {
            if (rtl) goPrev() else goNext()
            return true
        }
        val isZoomIn = rawAwtCode == java.awt.event.KeyEvent.VK_EQUALS ||
            rawAwtCode == java.awt.event.KeyEvent.VK_PLUS ||
            rawAwtCode == java.awt.event.KeyEvent.VK_ADD ||
            rawComposeKey == Key.Equals ||
            rawComposeKey == Key.Plus
        if (isZoomIn) {
            updateSettings(zoomBy(settings, +ReaderSettings.ZOOM_STEP))
            return true
        }
        val isZoomOut = rawAwtCode == java.awt.event.KeyEvent.VK_MINUS ||
            rawAwtCode == java.awt.event.KeyEvent.VK_SUBTRACT ||
            rawComposeKey == Key.Minus
        if (isZoomOut) {
            updateSettings(zoomBy(settings, -ReaderSettings.ZOOM_STEP))
            return true
        }
        val isZoomReset = rawAwtCode == java.awt.event.KeyEvent.VK_0 ||
            rawAwtCode == java.awt.event.KeyEvent.VK_NUMPAD0 ||
            rawComposeKey == Key.Zero
        if (isZoomReset) {
            updateSettings(settings.copy(zoom = 1f))
            return true
        }
        return false
    }

    val latestAwtKeyHandler by rememberUpdatedState<(java.awt.event.KeyEvent) -> Boolean> { awtEvent ->
        handleReaderKey(
            stroke = keyStrokeFromAwtEvent(awtEvent),
            isEscape = awtEvent.keyCode == java.awt.event.KeyEvent.VK_ESCAPE,
            rawAwtCode = awtEvent.keyCode,
        )
    }

    DisposableEffect(composeWindow) {
        val w = composeWindow
        if (w == null) {
            onDispose { }
        } else {
            AppKeyDispatcher.registerWindowHandler(w) { e -> latestAwtKeyHandler(e) }
            onDispose { AppKeyDispatcher.unregisterWindowHandler(w) }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val awt = e.nativeKeyEvent as? java.awt.event.KeyEvent
                handleReaderKey(
                    stroke = keyStrokeFromComposeEvent(e),
                    isEscape = e.key == Key.Escape,
                    rawAwtCode = awt?.keyCode,
                    rawComposeKey = e.key,
                )
            }
    ) {
        ReaderViewportMotion(
            visible = chromeVisible,
            reducedMotion = false,
            modifier = Modifier
                .fillMaxSize()
                .background(Color(visual.bgPreset.argb))
                .readerWheelInput(
                    controller = scrollController,
                    mode = currentSettings.mode,
                    pagesCount = if (streamActive && stripRows.isNotEmpty()) stripRows.size else pages.size,
                    onZoomStep = { zoomDeltas.trySend(it) },
                    onPageWheel = ::wheelPageTurn,
                ),
            toolbar = {
                val rangeLabel = if (settings.mode == ReaderMode.DOUBLE && pages.isNotEmpty()) {
                    val sp = spreadRangeForPage(spreads, pageIndex) ?: 0..0
                    if (sp.first == sp.last) "${sp.first + 1}/${pages.size} · 单页"
                    else "${sp.first + 1}–${sp.last + 1}/${pages.size}"
                } else {
                    null
                }
                ReaderBar(
                    title = target.title,
                    chapterName = chapter?.let {
                        if (target.type == SourceType.LOCAL) formatLocalChapterDisplayName(it.name) else it.name
                    } ?: "-",
                    index = index,
                    total = target.chapters.size,
                    page = currentPage,
                    pageCount = pages.size,
                    onJumpPage = { n -> jumpToPage(n - 1) },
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
                    pageRangeLabel = rangeLabel,
                    onPageEditingChanged = { pageEditing = it },
                    showBrowser = target.type != SourceType.LOCAL,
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
            ) {
                ReaderMagnifierHost(
                    enabled = pages.isNotEmpty() && error == null && detail.selected == null && !settingsOpen && !chaptersOpen,
                    backdropColor = Color(visual.bgPreset.argb),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        val isLightBg = visual.bgPreset.isLight
                        val primaryInk = if (isLightBg) Tokens.Color.TextPrimary else Tokens.Color.ReaderText
                        val secondaryInk = if (isLightBg) Tokens.Color.TextSecondary else Tokens.Color.ReaderTextSecondary
                        val softInk = if (isLightBg) Tokens.Color.TextSecondary else Tokens.Color.ReaderTextSoft
                        val errorInk = if (isLightBg) Tokens.Color.Danger else Tokens.Color.ReaderError
                        val dividerColor = if (isLightBg) Tokens.Color.BorderHairline else Tokens.Color.ReaderPanelBorder
                        when {
                    error != null -> Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("取图失败", color = errorInk, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        Text(error!!, color = softInk, fontSize = 13.sp)
                        if (error!!.contains("quota", ignoreCase = true)) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Komiic 今日图片额度已用完。在下方「用浏览器查看」里登录账号后关闭，" +
                                    "登录态会自动保存，额度按账号重新计算。",
                                color = secondaryInk,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(420.dp),
                            )
                        }
                        if (!error!!.contains("quota", ignoreCase = true) && error!!.contains("HTTP 404")) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "源站可能已改版、改了这本书的地址。回「浏览」重新搜索这本书再打开即可。",
                                color = secondaryInk,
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
                        color = softInk,
                        modifier = Modifier.align(Alignment.Center),
                    )

                    settings.mode == ReaderMode.VERTICAL -> BoxWithConstraints(Modifier.fillMaxSize()) {
                        val viewportHeightPx = with(LocalDensity.current) { maxHeight.toPx() }
                        val tapScrollStepPx = (viewportHeightPx * 0.85f).coerceAtLeast(WHEEL_SCROLL_PX_PER_LINE * 1.5f)
                        verticalStepPx = tapScrollStepPx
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
                                    onTapPrev = { scrollController.enqueueWheel(-tapScrollStepPx) },
                                    onTapNext = { scrollController.enqueueWheel(tapScrollStepPx) },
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
                                modifier = Modifier
                                    .width(targetWidth)
                                    .fillMaxHeight(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                if (streamActive && stripRows.isNotEmpty()) {
                                    itemsIndexed(stripRows, key = { _, row -> row.key }) { _, row ->
                                        when (row) {
                                            is StripFeedRow.Divider -> Column(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 24.dp, vertical = 22.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                            ) {
                                                HorizontalDivider(color = dividerColor)
                                                Text(
                                                    text = "${row.prevChapterName ?: "上一话"} 已读完 · 接下来：${row.chapterName}",
                                                    color = primaryInk,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    textAlign = TextAlign.Center,
                                                )
                                                HorizontalDivider(color = dividerColor)
                                            }
                                            is StripFeedRow.Page -> {
                                                val itemRatio = when {
                                                    row.page.width > 0 && row.page.height > 0 -> row.page.width.toFloat() / row.page.height
                                                    learnedRatio > 0f -> learnedRatio
                                                    else -> 0.7f
                                                }
                                                // CONSTRAINT: Windows Skiko Direct3D 下 mipmap (Medium) 在连续平移时易闪烁彩色块，而 2×2 双线性 (Low)
                                                // 在非整数缩放漫画网点与细线滚动时易出现空间混叠闪烁；采用 FilterQuality.High (Mitchell 双三次) 兼顾无闪烁与平滑清晰。
                                                RemoteImage(
                                                    url = row.page.url,
                                                    contentDescription = "第 ${row.pageIndex + 1} 页",
                                                    modifier = Modifier.fillMaxWidth(),
                                                    contentScale = ContentScale.FillWidth,
                                                    filterQuality = FilterQuality.High,
                                                    headers = row.page.requestHeaders(),
                                                    dynamicRatio = true,
                                                    fallbackRatio = itemRatio,
                                                    allowVerticalTiling = true,
                                                    maxDecodeSide = READER_DISPLAY_MAX_SIDE,
                                                    maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
                                                    loadEnabled = !visibleOnly || readerPageVisible(listState, row.key),
                                                    loadDelayMillis = imageLoadDelay,
                                                    colorFilter = activeColorFilter,
                                                    onRatioKnown = { real ->
                                                        if (row.chapterIndex == index &&
                                                            learnedRatio <= 0f &&
                                                            row.pageIndex <= 2 &&
                                                            real in 0.2f..3.0f
                                                        ) {
                                                            learnedRatio = real
                                                            ratioPrefKey?.let { repository.setPrefAsync(it, real.toString()) }
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                } else {
                                    itemsIndexed(pages, key = { i, page -> "$i:${page.url}" }) { i, page ->
                                        val itemRatio = when {
                                            page.width > 0 && page.height > 0 -> page.width.toFloat() / page.height
                                            learnedRatio > 0f -> learnedRatio
                                            else -> 0.7f
                                        }
                                        // CONSTRAINT: 同上，使用 FilterQuality.High (Mitchell 双三次) 消除 Direct3D mipmap 伪影与双线性网点闪烁。
                                        RemoteImage(
                                            url = page.url,
                                            contentDescription = "第 ${i + 1} 页",
                                            modifier = Modifier.fillMaxWidth(),
                                            contentScale = ContentScale.FillWidth,
                                            filterQuality = FilterQuality.High,
                                            headers = page.requestHeaders(),
                                            dynamicRatio = true,
                                            fallbackRatio = itemRatio,
                                            allowVerticalTiling = true,
                                            maxDecodeSide = READER_DISPLAY_MAX_SIDE,
                                            maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
                                            loadEnabled = !visibleOnly || readerPageVisible(listState, i, page.url),
                                            loadDelayMillis = imageLoadDelay,
                                            colorFilter = activeColorFilter,
                                            onRatioKnown = { real ->
                                                // CONSTRAINT: 仅在顶部区域学习占位比例，滑到中后段再改会导致整列高度变化引发跳页。
                                                if (learnedRatio <= 0f &&
                                                    listState.firstVisibleItemIndex <= 2 &&
                                                    real in 0.2f..3.0f
                                                ) {
                                                    learnedRatio = real
                                                    ratioPrefKey?.let { repository.setPrefAsync(it, real.toString()) }
                                                }
                                            },
                                        )
                                    }
                                }
                                val tailChapterIdx = stripChunks.lastOrNull()?.chapterIndex ?: index
                                val tailNextCh = target.chapters.getOrNull(tailChapterIdx + 1)
                                if (pages.isNotEmpty() && (!streamActive || appendingNext || tailNextCh == null || appendBlockedChId == tailNextCh.id)) {
                                    item(key = "chapter-footer") {
                                        Column(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 24.dp, vertical = 28.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            HorizontalDivider(color = dividerColor)
                                            Spacer(Modifier.height(6.dp))
                                            when {
                                                tailNextCh != null && streamActive && appendingNext -> {
                                                    Text(
                                                        text = "正在加载下一话：${tailNextCh.name}…",
                                                        color = secondaryInk,
                                                        fontSize = 13.sp,
                                                        textAlign = TextAlign.Center,
                                                    )
                                                }
                                                tailNextCh != null -> {
                                                    Text(
                                                        text = "本话已读完 · 下一话：${tailNextCh.name}",
                                                        color = primaryInk,
                                                        fontSize = 14.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        textAlign = TextAlign.Center,
                                                    )
                                                    val statusText = if (streamActive) {
                                                        "下一话加载未完成，可点击下方按钮手动切换"
                                                    } else {
                                                        "已关闭自动衔接，点击按钮或继续下滚进入"
                                                    }
                                                    Text(
                                                        text = statusText,
                                                        color = secondaryInk,
                                                        fontSize = 12.sp,
                                                        textAlign = TextAlign.Center,
                                                    )
                                                    Spacer(Modifier.height(2.dp))
                                                    Button(onClick = { jumpChapter(+1, ChapterEdge.NEXT) }) {
                                                        Text("进入下一话")
                                                    }
                                                }
                                                else -> {
                                                    Text(
                                                        text = "已读完 · 已是最后一话",
                                                        color = primaryInk,
                                                        fontSize = 14.sp,
                                                        fontWeight = FontWeight.Medium,
                                                        textAlign = TextAlign.Center,
                                                    )
                                                    Spacer(Modifier.height(2.dp))
                                                    Button(onClick = onReturnToShelf) {
                                                        Text("返回书架")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        val activeSpread = spreadRangeForPage(spreads, pageIndex) ?: 0..0
                        PageSpread(
                            pages = pages,
                            startIndex = activeSpread.first,
                            count = activeSpread.last - activeSpread.first + 1,
                            rtl = settings.direction == ReaderDirection.RTL,
                            zoom = settings.zoom,
                            loadDelayMillis = imageLoadDelay,
                            knownRatios = pageRatios,
                            colorFilter = activeColorFilter,
                            onPageRatioKnown = { pIdx, realRatio ->
                                val p = pages.getOrNull(pIdx)
                                if (p != null && (p.width <= 0 || p.height <= 0)) {
                                    val prev = pageRatios[pIdx]
                                    if (prev == null || abs(prev - realRatio) > 0.01f) {
                                        pageRatios[pIdx] = realRatio
                                    }
                                }
                            },
                            onTapNext = { wheelPageTurn(forward = true) },
                            onTapPrev = { wheelPageTurn(forward = false) },
                            onTapCenter = { chromeVisible = !chromeVisible },
                        )
                    }
                        }
                    }
                }

                screenshotToastPath?.let { savedPath ->
                    val folderName = savedPath.parent?.fileName?.toString().orEmpty()
                    val locationHint = if (folderName.isNotEmpty()) "$folderName\\${savedPath.fileName}" else savedPath.fileName.toString()
                    Row(
                        Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 12.dp)
                            .background(Tokens.Color.ReaderScrim, RoundedCornerShape(8.dp))
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "已保存截图：$locationHint",
                            color = Tokens.Color.ReaderText,
                            fontSize = 13.sp,
                        )
                        Text(
                            text = "打开位置",
                            color = Tokens.Color.Accent,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.clickable {
                                val abs = savedPath.toAbsolutePath().normalize().toString()
                                scope.launch(Dispatchers.IO) {
                                    // CONSTRAINT: Windows explorer.exe /select, 必须与路径拆成独立参数，
                                    // 否则文件名含空格时 JDK 会把 "/select,..." 整体加引号导致 Explorer 退回 Documents。
                                    runCatching { ProcessBuilder("explorer.exe", "/select,", abs).start() }
                                }
                                screenshotToastPath = null
                            },
                        )
                    }
                } ?: chapterToast?.let { msg ->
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

                val showEdgeHint = scrollController.edgeAccum < 0f || (scrollController.edgeAccum > 0f && !streamActive)
                if (showEdgeHint) {
                    Text(
                        if (scrollController.edgeAccum < 0f) "继续翻页就切至上一话" else "继续翻页就切至下一话",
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
                                    formatName = { ch ->
                                        if (target.type == SourceType.LOCAL) formatLocalChapterDisplayName(ch.name) else ch.name
                                    },
                                    onSelect = { selected ->
                                        scrollController.stopAll(clearEdge = true)
                                        index = selected
                                        pageIndex = 0
                                        currentPage = 0
                                        streamSessionKey++
                                        if (settings.mode == ReaderMode.VERTICAL) listState.requestScrollToItem(0)
                                        chaptersOpen = false
                                        focus.requestFocus()
                                    },
                                    bookmarks = bookmarks,
                                    onSelectBookmark = { bm ->
                                        val bmIdx = target.chapters.indexOfFirst { it.id == bm.chapterId }
                                        if (bmIdx >= 0) {
                                            if (bmIdx == index) {
                                                jumpToPage(bm.page)
                                            } else {
                                                scrollController.stopAll(clearEdge = true)
                                                pendingJumpPage = bm.page
                                                index = bmIdx
                                                pageIndex = bm.page
                                                currentPage = bm.page
                                                streamSessionKey++
                                            }
                                        }
                                        chaptersOpen = false
                                        focus.requestFocus()
                                    },
                                    onDeleteBookmark = { bmId ->
                                        repository.deleteBookmark(bmId)
                                        bookmarks = repository.bookmarksOf(mangaPrefKey)
                                    },
                                )
                            },
                            settings = {
                                ReaderSettingsPanel(
                                    settings = settings,
                                    onSettings = ::updateSettings,
                                    perMangaEnabled = perManga,
                                    onTogglePerManga = ::togglePerManga,
                                    visual = visual,
                                    onVisual = ::updateVisual,
                                    autoNextChapter = autoNextChapter,
                                    onAutoNextChapter = { enabled ->
                                        autoNextChapter = enabled
                                        repository.setPrefAsync(ReaderVisualSettings.KEY_AUTO_NEXT, if (enabled) "1" else "0")
                                    },
                                    autoScrollEnabled = scrollController.autoScrollEnabled,
                                    onToggleAutoScroll = { enable ->
                                        if (enable) {
                                            scrollController.startAutoScroll()
                                            settingsOpen = false
                                        } else {
                                            scrollController.stopAutoScroll()
                                        }
                                    },
                                )
                            },
                        )
                        if (!settingsOpen && !chaptersOpen && !scrollController.autoScrollEnabled && pages.size > 1) {
                            ReaderSeekBar(
                                currentPage = currentPage,
                                pages = pages,
                                mode = settings.mode,
                                onSeekPage = ::jumpToPage,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                        }
                        ReaderBottomGroup(
                            canPrev = index > 0,
                            canNext = index < target.chapters.lastIndex,
                            settingsOpen = settingsOpen,
                            onPrev = { if (index > 0) jumpChapter(-1, ChapterEdge.PREV) },
                            onNext = { if (index < target.chapters.lastIndex) jumpChapter(+1, ChapterEdge.NEXT) },
                            onToggleSettings = { settingsOpen = !settingsOpen; chaptersOpen = false },
                            chaptersOpen = chaptersOpen,
                            onToggleChapters = { chaptersOpen = !chaptersOpen; settingsOpen = false },
                            showAutoScroll = settings.mode == ReaderMode.VERTICAL,
                            autoScrollActive = scrollController.autoScrollEnabled,
                            onToggleAutoScroll = {
                                if (scrollController.autoScrollEnabled) {
                                    scrollController.stopAutoScroll()
                                } else {
                                    settingsOpen = false
                                    chaptersOpen = false
                                    scrollController.startAutoScroll()
                                    focus.requestFocus()
                                }
                            },
                            bookmarked = isBookmarked,
                            onToggleBookmark = ::toggleCurrentBookmark,
                            onScreenshot = ::captureCurrentScreenshot,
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

        if (settings.mode == ReaderMode.VERTICAL &&
            scrollController.autoScrollEnabled &&
            !settingsOpen &&
            !chaptersOpen
        ) {
            ReaderAutoScrollBar(
                paused = scrollController.autoScrollPaused,
                speedPx = scrollController.autoScrollSpeedPx,
                onTogglePause = {
                    scrollController.toggleAutoScrollPause()
                    focus.requestFocus()
                },
                onSpeedDelta = { delta ->
                    scrollController.setAutoScrollSpeed(scrollController.autoScrollSpeedPx + delta)
                    repository.setPrefAsync(
                        ReaderVisualSettings.KEY_AUTO_SCROLL_SPEED,
                        scrollController.autoScrollSpeedPx.toString(),
                    )
                },
                onStop = {
                    scrollController.stopAutoScroll()
                    focus.requestFocus()
                },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (chromeVisible) ReaderBottomInset + 56.dp else ReaderBottomInset),
            )
        }

        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = { newTarget ->
                detail.close()
                index = newTarget.startIndex.coerceIn(0, target.chapters.lastIndex)
                pageIndex = 0
                currentPage = 0
                streamSessionKey++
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
