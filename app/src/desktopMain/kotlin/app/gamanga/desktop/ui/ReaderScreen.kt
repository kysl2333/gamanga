package app.gamanga.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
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
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.core.upscale.UpscaleNoticeKind
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.AntiMoireMode
import app.gamanga.desktop.core.AppKeyDispatcher
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.ui.theme.GamangaPalettes
import app.gamanga.desktop.core.translate.AiReasoningEffort
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.translate.AiTranslateCache
import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateMode
import app.gamanga.desktop.core.translate.AiTranslateResult
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.upscale.MangaUpscaleService
import app.gamanga.desktop.core.upscale.MangaUpscaleStore
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.core.upscale.UpscalePageStatus
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.ChapterEdge
import app.gamanga.desktop.model.GUIDED_WHEEL_MIN_INTERVAL_MS
import app.gamanga.desktop.model.PAGE_WHEEL_MIN_INTERVAL_MS
import app.gamanga.desktop.model.isPageWheelTurnDebounced
import app.gamanga.desktop.model.CropMode
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.GuidedDirectionMode
import app.gamanga.desktop.model.GuidedWheelMode
import app.gamanga.desktop.model.KeyStrokeSpec
import app.gamanga.desktop.model.ReaderBgPreset
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderFilterPreset
import app.gamanga.desktop.model.ReaderHudStore
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderRightClickAction
import app.gamanga.desktop.model.ReaderRotation
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReaderVisualSettings
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.model.detectWebtoonChapter
import app.gamanga.desktop.model.keyStrokeFromAwtEvent
import app.gamanga.desktop.model.keyStrokeFromComposeEvent
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceRestrictedException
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
import app.gamanga.desktop.model.spreadShiftPage
import app.gamanga.desktop.model.shouldKeepEndPanelVisible
import app.gamanga.desktop.model.stepSpreadStart
import app.gamanga.desktop.model.trimStripChunks
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.LocalMangaSource
import app.gamanga.desktop.model.ChapterJumpReason
import app.gamanga.desktop.model.evaluateStripChapterTransition
import app.gamanga.desktop.model.shouldMarkReadOnJump
import app.gamanga.desktop.plugin.PluginLifecycleState
import app.gamanga.desktop.plugin.PluginManager
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.formatLocalChapterDisplayName
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.source.resolveChapterKinds
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.reader.AiIslandPopover
import app.gamanga.desktop.ui.reader.PageBubbleOverlay
import app.gamanga.desktop.ui.reader.PageCoordinateBounds
import app.gamanga.desktop.ui.reader.PageTranslateSlot
import app.gamanga.desktop.ui.reader.ReaderRegionSelectOverlay
import app.gamanga.desktop.ui.reader.pageCoordinateBoundsOf
import app.gamanga.desktop.ui.reader.ReaderTranslateHost
import app.gamanga.desktop.ui.reader.PageSpread
import app.gamanga.desktop.ui.reader.ReaderAutoScrollBar
import app.gamanga.desktop.ui.reader.ReaderBar
import app.gamanga.desktop.ui.reader.ReaderBottomGroup
import app.gamanga.desktop.ui.reader.ReaderBottomInset
import app.gamanga.desktop.ui.reader.ReaderChapterPanel
import app.gamanga.desktop.ui.reader.adjacentChapterIndex
import app.gamanga.desktop.ui.reader.groupedChapterPosition
import app.gamanga.desktop.ui.reader.ReaderChromeAnimMs
import app.gamanga.desktop.ui.reader.ReaderChromeEasing
import app.gamanga.desktop.ui.reader.ReaderChromeExitMs
import app.gamanga.desktop.ui.reader.GuidedPanel
import app.gamanga.desktop.ui.reader.GuidedStepResult
import app.gamanga.desktop.ui.reader.GuidedViewService
import app.gamanga.desktop.ui.reader.buildGuidedSequence
import app.gamanga.desktop.ui.reader.stepGuidedPanel
import app.gamanga.desktop.ui.reader.ReaderCornerInset
import app.gamanga.desktop.ui.reader.ReaderFullscreen
import app.gamanga.desktop.ui.reader.ReaderFullscreenButton
import app.gamanga.desktop.ui.reader.ReaderMagnifierHost
import app.gamanga.desktop.ui.reader.ReaderPanelMotion
import app.gamanga.desktop.ui.reader.ReaderPrefetch
import app.gamanga.desktop.ui.reader.READER_CURSOR_IDLE_MS
import app.gamanga.desktop.ui.reader.READER_HIDDEN_CURSOR
import app.gamanga.desktop.ui.reader.shouldHideReaderCursor
import app.gamanga.desktop.ui.reader.ReaderScrollController
import app.gamanga.desktop.ui.reader.ReaderSeekBar
import app.gamanga.desktop.ui.reader.ReaderSettingsPanel
import app.gamanga.desktop.ui.reader.ReaderViewportMotion
import app.gamanga.desktop.ui.reader.ReaderWindows
import app.gamanga.desktop.ui.reader.ReaderZoomMath
import app.gamanga.desktop.ui.reader.VISIBLE_IMAGE_SETTLE_MILLIS
import app.gamanga.desktop.ui.reader.ReaderChapterLoadState
import app.gamanga.desktop.ui.reader.loadChapterPages
import app.gamanga.desktop.ui.reader.readerPageVisible
import app.gamanga.desktop.ui.reader.readerVerticalDragAndTap
import app.gamanga.desktop.ui.reader.readerWheelInput
import app.gamanga.desktop.ui.reader.resolveScreenshotDir
import app.gamanga.desktop.ui.reader.saveReaderScreenshot
import app.gamanga.desktop.ui.reader.zoomBy
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.PACED_ANIMATION_FRAME_MS
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

internal const val READER_PLACEHOLDER_RATIO_MIN = 0.2f
internal const val READER_PLACEHOLDER_RATIO_MAX = 3.0f

internal data class ProbedPageRatio(
    val fullRatio: Float,
    val isUltraTallWebtoon: Boolean,
    val placeholderRatioToLearn: Float?,
)

/**
 * 基于整页总宽高计算真实比例，并区分极长条漫比例与通用章节占位比例（[READER_PLACEHOLDER_RATIO_MIN]..[READER_PLACEHOLDER_RATIO_MAX]）。
 */
internal fun resolveProbedPageRatio(
    totalWidth: Int,
    totalHeight: Int,
    currentLearnedRatio: Float,
): ProbedPageRatio? {
    val fullRatio = computeFullPageAspectRatio(totalWidth, totalHeight) ?: return null
    val isUltraTall = fullRatio < READER_PLACEHOLDER_RATIO_MIN
    val inPlaceholderRange = fullRatio in READER_PLACEHOLDER_RATIO_MIN..READER_PLACEHOLDER_RATIO_MAX
    val stale = currentLearnedRatio <= 0f || abs(fullRatio - currentLearnedRatio) > fullRatio * 0.03f
    return ProbedPageRatio(
        fullRatio = fullRatio,
        isUltraTallWebtoon = isUltraTall,
        placeholderRatioToLearn = if (!isUltraTall && inPlaceholderRange && stale) fullRatio else null,
    )
}

/** 阅读器入口参数：源站漫画与起始章节。 */
data class ReaderTarget(
    val type: SourceId,
    val sourceMangaId: String,
    val title: String,
    val chapters: List<SourceChapter>,
    val startIndex: Int,
    /** 已入书架时的本地 id；null 表示书架外试读。 */
    val localMangaId: String? = null,
    val coverUrl: String? = null,
    /** 详情页当前的章节显示排序（true 为倒序），用于同步阅读器目录初始展示顺序。 */
    val chapterDescending: Boolean = false,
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
    onActiveChapterChanged: (String?) -> Unit = {},
) {
    val sourcesGeneration by Sources.generation.collectAsState()
    val adapter = remember(target.type, sourcesGeneration) { Sources.of(target.type) }
    val currentAdapter by rememberUpdatedState(adapter)
    val ticketRefreshGate = remember(target.type, target.sourceMangaId) { ChapterTicketRefreshGate() }
    val detail = rememberDetailHostState(repository, downloadManager)
    var targetChapters by remember(target.chapters) { mutableStateOf(target.chapters) }
    val resolvedChapters = remember(targetChapters) { resolveChapterKinds(targetChapters) }
    var index by remember { mutableIntStateOf(target.startIndex.coerceIn(0, resolvedChapters.lastIndex.coerceAtLeast(0))) }
    val initialIndex = remember { target.startIndex.coerceIn(0, resolvedChapters.lastIndex.coerceAtLeast(0)) }
    val savedPage = remember(target.localMangaId, initialIndex) {
        val localId = target.localMangaId ?: return@remember 0
        val progress = repository.progressOf(localId) ?: return@remember 0
        val initialChapter = resolvedChapters.getOrNull(initialIndex) ?: return@remember 0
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
    var chapterLoadState by remember {
        mutableStateOf(
            ReaderChapterLoadState(
                targetChapterId = resolvedChapters.getOrNull(initialIndex)?.id,
                pendingRestorePage = savedPage,
            )
        )
    }
    val observedMaxPageByChapter = remember { mutableMapOf<Int, Int>() }
    val shortcutBindings by ShortcutStore.bindings.collectAsState()
    val hudSettings by ReaderHudStore.settings.collectAsState()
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
    val chapter = resolvedChapters.getOrNull(index)
    val prevChapterIdx = adjacentChapterIndex(resolvedChapters, index, -1)
    val nextChapterIdx = adjacentChapterIndex(resolvedChapters, index, +1)
    val currentIsVolume = chapter?.kind == ChapterKind.VOLUME

    DisposableEffect(target.localMangaId, chapter?.id) {
        val activeId = target.localMangaId?.let { lid -> chapter?.id?.let { cid -> "$lid#$cid" } }
        onActiveChapterChanged(activeId)
        onDispose {
            onActiveChapterChanged(null)
        }
    }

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
        doublePageGapDp = repository.getPref(ReaderSettings.KEY_DOUBLE_PAGE_GAP)?.toIntOrNull()
            ?.let(ReaderSettings::normalizeDoublePageGap) ?: ReaderSettings.DEFAULT_DOUBLE_PAGE_GAP_DP,
        antiMoireMode = AntiMoireMode.of(repository.getPref(ReaderSettings.KEY_ANTI_MOIRE)),
        guidedView = repository.getPref(ReaderSettings.KEY_GUIDED_VIEW) == "1",
    )
    var perManga by remember(mangaPrefKey) { mutableStateOf(repository.readerPrefOf(mangaPrefKey) != null) }
    var settings by remember(mangaPrefKey) {
        mutableStateOf(repository.readerPrefOf(mangaPrefKey) ?: readGlobalSettings())
    }
    var spreadShiftOdd by remember(index) { mutableStateOf(false) }
    val pageRatios = remember(index, pages) { mutableStateMapOf<Int, Float>() }
    val spreads = remember(pages, pageRatios.toMap(), settings.mode, settings.coverOffset, spreadShiftOdd) {
        if (settings.mode == ReaderMode.VERTICAL) return@remember emptyList()
        val ratioList = pages.indices.map { i ->
            val p = pages[i]
            if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
        }
        planSpreads(ratioList, settings.mode, settings.coverOffset, shiftOdd = spreadShiftOdd)
    }
    var zoomPrefJob by remember { mutableStateOf<Job?>(null) }
    val latestSettings by rememberUpdatedState(settings)
    val latestPerManga by rememberUpdatedState(perManga)
    var autoWebtoonEnabled by remember {
        mutableStateOf(repository.getPref(ReaderCropSettings.KEY_AUTO_WEBTOON) == "1")
    }
    var autoWebtoonDismissed by remember(mangaPrefKey) {
        mutableStateOf(repository.getPref(ReaderCropSettings.KEY_AUTO_WEBTOON_DISMISSED_PREFIX + mangaPrefKey) == "1")
    }
    var autoWebtoonApplied by remember(mangaPrefKey) { mutableStateOf(false) }
    var autoWebtoonBannerPrevMode by remember(mangaPrefKey) { mutableStateOf<ReaderMode?>(null) }
    fun updateSettings(next: ReaderSettings) {
        val prev = settings
        settings = next
        if (autoWebtoonApplied && next.mode != ReaderMode.VERTICAL) {
            autoWebtoonDismissed = true
            autoWebtoonBannerPrevMode = null
            repository.setPrefAsync(ReaderCropSettings.KEY_AUTO_WEBTOON_DISMISSED_PREFIX + mangaPrefKey, "1")
        }
        if (next.coverOffset != prev.coverOffset && next.mode == ReaderMode.DOUBLE && pages.isNotEmpty()) {
            val ratioList = pages.indices.map { i ->
                val p = pages[i]
                if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
            }
            val newSpreads = planSpreads(ratioList, next.mode, next.coverOffset, shiftOdd = spreadShiftOdd)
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
        if (next.doublePageGapDp != prev.doublePageGapDp) {
            repository.setPrefAsync(
                ReaderSettings.KEY_DOUBLE_PAGE_GAP,
                ReaderSettings.normalizeDoublePageGap(next.doublePageGapDp).toString(),
            )
        }
        if (next.antiMoireMode != prev.antiMoireMode) {
            repository.setPrefAsync(
                ReaderSettings.KEY_ANTI_MOIRE,
                next.antiMoireMode.prefValue,
            )
        }
        if (next.guidedView != prev.guidedView) {
            repository.setPrefAsync(
                ReaderSettings.KEY_GUIDED_VIEW,
                if (next.guidedView) "1" else "0",
            )
        }
        if (next.zoom != prev.zoom) {
            zoomPrefJob?.cancel()
            zoomPrefJob = scope.launch {
                delay(ZOOM_PREF_DEBOUNCE_MS)
                repository.setPrefAsync(ReaderSettings.KEY_ZOOM, next.zoom.toString())
            }
        }
    }
    fun readGlobalCropSettings(): ReaderCropSettings {
        val legacyH = repository.getPref(ReaderCropSettings.KEY_CROP_MANUAL_H)?.toIntOrNull() ?: 0
        val legacyV = repository.getPref(ReaderCropSettings.KEY_CROP_MANUAL_V)?.toIntOrNull() ?: legacyH
        val top = repository.getPref(ReaderCropSettings.KEY_CROP_MANUAL_TOP)?.toIntOrNull() ?: legacyV
        val bottom = repository.getPref(ReaderCropSettings.KEY_CROP_MANUAL_BOTTOM)?.toIntOrNull() ?: top
        val left = repository.getPref(ReaderCropSettings.KEY_CROP_MANUAL_LEFT)?.toIntOrNull() ?: legacyH
        val right = repository.getPref(ReaderCropSettings.KEY_CROP_MANUAL_RIGHT)?.toIntOrNull() ?: left
        val lockV = repository.getPref(ReaderCropSettings.KEY_CROP_LOCK_V)?.let { it != "0" } ?: true
        val lockH = repository.getPref(ReaderCropSettings.KEY_CROP_LOCK_H)?.let { it != "0" } ?: true
        return ReaderCropSettings(
            mode = CropMode.of(repository.getPref(ReaderCropSettings.KEY_CROP_MODE)),
            manualTopPercent = top,
            manualBottomPercent = bottom,
            manualLeftPercent = left,
            manualRightPercent = right,
            lockVertical = lockV,
            lockHorizontal = lockH,
        ).normalized()
    }
    fun parseMangaCropPref(raw: String?): ReaderCropSettings? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split('|')
        return when {
            parts.size >= 7 -> ReaderCropSettings(
                mode = CropMode.of(parts[0]),
                manualTopPercent = parts[1].toIntOrNull() ?: 0,
                manualBottomPercent = parts[2].toIntOrNull() ?: 0,
                manualLeftPercent = parts[3].toIntOrNull() ?: 0,
                manualRightPercent = parts[4].toIntOrNull() ?: 0,
                lockVertical = parts[5] != "0",
                lockHorizontal = parts[6] != "0",
            ).normalized()
            parts.size >= 4 -> {
                val h = parts[1].toIntOrNull() ?: 0
                val v = parts[2].toIntOrNull() ?: h
                ReaderCropSettings(
                    mode = CropMode.of(parts[0]),
                    manualTopPercent = v,
                    manualBottomPercent = v,
                    manualLeftPercent = h,
                    manualRightPercent = h,
                    lockVertical = true,
                    lockHorizontal = true,
                ).normalized()
            }
            else -> null
        }
    }
    fun encodeMangaCropPref(c: ReaderCropSettings): String {
        val n = c.normalized()
        return "${n.mode.name}|${n.manualTopPercent}|${n.manualBottomPercent}|${n.manualLeftPercent}|${n.manualRightPercent}|${if (n.lockVertical) "1" else "0"}|${if (n.lockHorizontal) "1" else "0"}"
    }
    var crop by remember(mangaPrefKey) {
        val perMangaCrop = if (perManga) {
            parseMangaCropPref(repository.getPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + mangaPrefKey))
        } else {
            null
        }
        mutableStateOf(perMangaCrop ?: readGlobalCropSettings())
    }
    var rotation by remember(mangaPrefKey) {
        mutableStateOf(ReaderRotation.of(repository.getPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + mangaPrefKey)))
    }
    fun updateRotation(next: ReaderRotation, showToast: Boolean = false) {
        rotation = next
        repository.setPrefAsync(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + mangaPrefKey, next.degrees.toString())
        if (showToast) {
            chapterToast = if (next == ReaderRotation.DEG_0) "画面旋转已复位（0°）" else "画面已旋转至 ${next.label}"
        }
    }
    val aiSettings by AiTranslateStore.settings.collectAsState()
    val localOcrSettings by LocalOcrStore.settings.collectAsState()
    val upscaleSettings by MangaUpscaleStore.settings.collectAsState()
    val upscalePageStatus by MangaUpscaleService.pageStatus.collectAsState()
    val upscaleVramNotice by MangaUpscaleService.vramFallbackNotice.collectAsState()
    var upscaleRevision by remember { mutableIntStateOf(0) }
    var upscaleSwitchSeq by remember { mutableIntStateOf(0) }
    var upscaleDownscaleNotice by remember { mutableStateOf<String?>(null) }
    var upscaleVramNoticeBanner by remember { mutableStateOf<String?>(null) }
    var upscaleDownscaleNotifiedKey by remember(mangaPrefKey) { mutableStateOf<String?>(null) }
    var upscaleVramNotifiedKey by remember(mangaPrefKey) { mutableStateOf<String?>(null) }
    var igpuProtectionNotifiedKey by remember(mangaPrefKey) { mutableStateOf<String?>(null) }
    var gpuSafeModeNotified by remember { mutableStateOf(false) }
    val activeUpscaleModel = if (
        upscaleSettings.pluginEnabled &&
        upscaleSettings.enabled &&
        MangaUpscalePluginManager.isModelReady(upscaleSettings.model)
    ) {
        upscaleSettings.model
    } else {
        null
    }
    var translateOpen by remember { mutableStateOf(false) }
    var translateMinimized by remember { mutableStateOf(false) }
    var translateExpandedOffset by remember { mutableStateOf(Offset.Zero) }
    var translateCollapsedOffset by remember { mutableStateOf<Offset?>(null) }
    var translateActivePopover by remember { mutableStateOf<AiIslandPopover?>(null) }
    var translateRegionSelecting by remember { mutableStateOf(false) }
    var translateOverlayOnPage by remember { mutableStateOf(true) }
    var continuousSessionActive by remember { mutableStateOf(false) }
    // 本话级翻译持久化与按页独立并发状态（支持双页与提前预译独立并发，同话翻页保留，换话/关阅读器清空）
    val chapterTranslations = remember(index) { mutableStateMapOf<Int, AiTranslateResult>() }
    // CONSTRAINT: translateJobs 不可绑定 remember(index)，否则换话重组瞬间即丢弃旧 Map，导致旧话翻译协程全量逃逸泄漏。
    val translateJobs = remember { mutableStateMapOf<Int, Job>() }
    val translateJobTracks = remember { mutableStateMapOf<Int, app.gamanga.desktop.core.translate.TranslateJobTrack>() }
    val translatingPages = remember(index) { mutableStateMapOf<Int, Boolean>() }
    val pageTranslateTimedOut = remember(index) { mutableStateMapOf<Int, Boolean>() }
    val pageStreamingThinking = remember(index) { mutableStateMapOf<Int, String>() }
    val pageStreamingRaw = remember(index) { mutableStateMapOf<Int, String>() }
    val pageTranslateErrors = remember(index) { mutableStateMapOf<Int, String?>() }
    var readerRootOrigin by remember { mutableStateOf(Offset.Zero) }
    var readerViewportSize by remember { mutableStateOf(IntSize.Zero) }
    val pageBoundsInRoot = remember { HashMap<Int, PageCoordinateBounds>() }
    var verticalVisiblePages by remember(index) { mutableStateOf<List<Int>>(emptyList()) }

    fun visibleTranslatePagesNow(): List<Int> {
        if (pages.isEmpty()) return emptyList()
        return when (settings.mode) {
            ReaderMode.DOUBLE -> {
                val sp = spreadRangeForPage(spreads, pageIndex) ?: 0..0
                (sp.first..sp.last).filter { it in pages.indices }
            }
            ReaderMode.VERTICAL -> {
                val vis = verticalVisiblePages.filter { it in pages.indices }
                vis.ifEmpty { listOf(currentPage.coerceIn(0, pages.lastIndex)) }
            }
            ReaderMode.SINGLE -> listOf(currentPage.coerceIn(0, pages.lastIndex))
        }
    }

    fun nextPrefetchPagesNow(
        visible: List<Int>,
        cfg: AiTranslateSettings = aiSettings,
    ): List<Int> {
        val budget = app.gamanga.desktop.core.translate.computePrefetchBudget(
            isDoubleMode = settings.mode == ReaderMode.DOUBLE,
            isFreeMode = cfg.isFreeMode,
            prefetchNext = cfg.effectivePrefetchNext,
        )
        return app.gamanga.desktop.core.translate.computeContinuousPrefetchPages(
            visiblePages = visible,
            totalPages = pages.size,
            translatedPages = chapterTranslations.filterValues { !it.isPartial }.keys,
            translatingPages = translatingPages.keys,
            failedPages = pageTranslateErrors.filterValues { it != null }.keys,
            minAheadBuffer = budget.minAheadBuffer,
            replenishBatch = budget.replenishBatch,
        )
    }

    fun clearAllTranslateJobs() {
        translateJobs.values.forEach { it.cancel() }
        translateJobs.clear()
        translateJobTracks.clear()
    }

    DisposableEffect(index) {
        onDispose { clearAllTranslateJobs() }
    }

    LaunchedEffect(index) {
        pageBoundsInRoot.clear()
        MangaUpscaleService.clearCache()
        app.gamanga.desktop.ui.reader.InpaintPatchBitmapCache.clear()
        clearAllTranslateJobs()
        translatingPages.clear()
        pageTranslateTimedOut.clear()
        pageStreamingThinking.clear()
        pageStreamingRaw.clear()
        pageTranslateErrors.clear()
        translateRegionSelecting = false
    }

    LaunchedEffect(currentPage, pageIndex) {
        translateRegionSelecting = false
    }

    LaunchedEffect(
        aiSettings.provider,
        aiSettings.baseUrl,
        aiSettings.model,
        aiSettings.targetLang,
        aiSettings.thinkingEnabled,
        aiSettings.reasoningEffort,
        localOcrSettings.inpaintEnabled,
        localOcrSettings.detectorTier,
        localOcrSettings.recognizerTier,
    ) {
        pageTranslateErrors.clear()
    }

    LaunchedEffect(translateOpen, aiSettings.enabled, aiSettings.isReady) {
        if (translateOpen && aiSettings.enabled && aiSettings.isReady) {
            LocalOcrClient.onReaderTranslateOpened(aiSettings = aiSettings)
        } else if (LocalOcrClient.isRunning()) {
            if (activeUpscaleModel == null) {
                LocalOcrClient.shutdown()
            } else {
                LocalOcrClient.unload("ocr")
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (ReaderWindows.open.isEmpty()) {
                ReaderWindows.onAllReadersClosedCleanup()
            }
        }
    }

    fun cancelAiTranslate() {
        continuousSessionActive = false
        clearAllTranslateJobs()
        translatingPages.clear()
        pageTranslateTimedOut.clear()
    }

    fun cancelSinglePageTranslate(pageIdx: Int) {
        translateJobs.remove(pageIdx)?.cancel()
        translateJobTracks.remove(pageIdx)
        translatingPages.remove(pageIdx)
        pageTranslateTimedOut.remove(pageIdx)
        pageStreamingThinking.remove(pageIdx)
        pageStreamingRaw.remove(pageIdx)
        if (chapterTranslations[pageIdx]?.isPartial == true) {
            chapterTranslations.remove(pageIdx)
        }
        pageTranslateErrors[pageIdx] = "已超时取消，可点击重试"
    }

    fun launchSinglePageTranslate(
        pageIdx: Int,
        mode: AiTranslateMode,
        cropRect: CropRect?,
        bypassCache: Boolean,
        isPrefetch: Boolean = false,
        waitBeforeLlm: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        signalEnteredLlm: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        cfgOverride: AiTranslateSettings? = null,
    ) {
        val targetPage = pages.getOrNull(pageIdx) ?: run {
            signalEnteredLlm?.complete(Unit)
            return
        }
        val cfg = cfgOverride ?: aiSettings
        val ocrCfg = localOcrSettings
        val useLocalOcr = (mode == AiTranslateMode.FULL_PAGE || (mode == AiTranslateMode.REGION && cropRect != null)) &&
            LocalOcrClient.canActivate(aiSettings = cfg, ocrSettings = ocrCfg)
        val cacheModelKey = if (useLocalOcr) {
            "${cfg.model}|ocr:${ocrCfg.detectorTier.id}:${ocrCfg.recognizerTier.id}:${ocrCfg.inpaintEnabled}"
        } else {
            cfg.model
        }
        val cacheKey = AiTranslateCache.key(
            pageUrl = targetPage.url,
            mode = mode,
            crop = cropRect,
            targetLang = cfg.targetLang,
            model = cacheModelKey,
            effort = cfg.effectiveReasoningEffort,
            provider = cfg.provider.id,
            textDirection = cfg.textDirection,
            glossaryHash = cfg.glossaryCacheFingerprint(),
        )
        if (!bypassCache) {
            AiTranslateCache.get(cacheKey)?.let { cached ->
                pageTranslateErrors[pageIdx] = null
                chapterTranslations[pageIdx] = cached
                translateOverlayOnPage = true
                signalEnteredLlm?.complete(Unit)
                return
            }
        }
        translateJobs.remove(pageIdx)?.cancel()
        val track = app.gamanga.desktop.core.translate.TranslateJobTrack(isPrefetch = isPrefetch)
        translateJobTracks[pageIdx] = track
        translatingPages[pageIdx] = true
        pageTranslateTimedOut.remove(pageIdx)
        pageTranslateErrors[pageIdx] = null
        pageStreamingThinking[pageIdx] = ""
        pageStreamingRaw[pageIdx] = ""
        lateinit var selfJob: Job
        fun isCurrentJob(): Boolean = translateJobs[pageIdx] === selfJob
        fun isEffectivelyPrefetch(): Boolean = isPrefetch && !track.promotedToForeground.get()
        selfJob = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val slowWatcher = launch {
                delay(TRANSLATE_SLOW_TIMEOUT_MS)
                if (isCurrentJob() && translatingPages[pageIdx] == true) {
                    pageTranslateTimedOut[pageIdx] = true
                }
            }
            try {
                val pageHeaders = targetPage.requestHeaders()
                val reuseDisplayed = ImageCache.peekTiles(
                    url = targetPage.url,
                    headers = pageHeaders,
                    maxSide = READER_DISPLAY_MAX_SIDE,
                    maxPixels = READER_DISPLAY_MAX_PIXELS,
                    allowVerticalTiling = settings.mode == ReaderMode.VERTICAL,
                    mediaAccess = targetPage.mediaAccess,
                )?.takeIf { it.tiles.size == 1 }
                val payload = reuseDisplayed ?: withContext(Dispatchers.IO) {
                    ImageCache.loadTiles(
                        url = targetPage.url,
                        headers = pageHeaders,
                        foreground = !isPrefetch,
                        maxSide = READER_DISPLAY_MAX_SIDE,
                        maxPixels = READER_DISPLAY_MAX_PIXELS,
                        allowVerticalTiling = false,
                        mediaAccess = targetPage.mediaAccess,
                    )
                }
                val bmp = payload?.primary
                if (bmp == null) {
                    if (isCurrentJob()) {
                        pageTranslateErrors[pageIdx] = "当前页图片尚未加载完成，请稍后重试"
                    }
                    return@launch
                }
                val readingOrderRtl = settings.direction == ReaderDirection.RTL && settings.mode != ReaderMode.VERTICAL
                var ocrHandled = false
                if (useLocalOcr) {
                    val useMemOcr = withContext(Dispatchers.IO) {
                        app.gamanga.desktop.core.translate.LocalOcrNativeBridge.ensureLoaded() != null &&
                            app.gamanga.desktop.core.translate.LocalOcrNativeBridge.supportsMemoryApi()
                    }
                    val ocrReport = if (useMemOcr) {
                        val grgbOrPngBytes = app.gamanga.desktop.core.suspendRunCatching {
                            withContext(Dispatchers.Default) {
                                runCatching {
                                    AiTranslateClient.encodeBitmapToGrgbBytes(bmp, cropNormalized = cropRect)
                                }.getOrElse {
                                    AiTranslateClient.encodeBitmapToPngBytes(bmp, cropNormalized = cropRect)
                                }
                            }
                        }.getOrNull()
                        if (grgbOrPngBytes != null) {
                            LocalOcrClient.analyzePageMem(
                                imageBytes = grgbOrPngBytes,
                                ocrSettings = ocrCfg,
                                isPrefetch = isEffectivelyPrefetch(),
                                promotedToForeground = track.promotedToForeground,
                            ).getOrNull()
                        } else {
                            null
                        }
                    } else {
                        val tempPng = app.gamanga.desktop.core.suspendRunCatching {
                            withContext(Dispatchers.IO) {
                                AiTranslateClient.writeBitmapToTempPng(bmp, cropNormalized = cropRect)
                            }
                        }.getOrNull()
                        if (tempPng != null) {
                            try {
                                LocalOcrClient.analyzePage(
                                    imageFile = tempPng,
                                    ocrSettings = ocrCfg,
                                    isPrefetch = isEffectivelyPrefetch(),
                                    promotedToForeground = track.promotedToForeground,
                                ).getOrNull()
                            } finally {
                                runCatching { tempPng.delete() }
                            }
                        } else {
                            null
                        }
                    }
                    if (ocrReport != null) {
                        if (ocrReport.regions.isEmpty()) {
                            if (mode == AiTranslateMode.FULL_PAGE) {
                                ocrHandled = true
                                val emptyResult = app.gamanga.desktop.core.translate.AiTranslateResult(
                                    items = emptyList(),
                                    rawText = "本页未检测到需要翻译的对白气泡",
                                    elapsedMs = ocrReport.elapsedMs.coerceAtLeast(1L),
                                    model = "${cfg.model.trim()} + OCR(${ocrReport.providerUsed})",
                                )
                                if (isCurrentJob()) {
                                    AiTranslateCache.put(cacheKey, emptyResult)
                                    chapterTranslations[pageIdx] = emptyResult
                                    pageTranslateErrors[pageIdx] = null
                                }
                            }
                        } else if (ocrReport.regions.isNotEmpty()) {
                            ocrHandled = true
                            val remappedRegions = if (cropRect != null) {
                                ocrReport.regions.map { reg -> reg.copy(box = reg.box.remapFromCrop(cropRect)) }
                            } else {
                                ocrReport.regions
                            }
                            // CONSTRAINT: 将整页视觉精修与 LLM 网络请求异步并行，避免串行阻塞 TTFT，同时保证流式与终态 100% 一致零跳变。
                            val preRefinedDeferred = async(Dispatchers.Default) {
                                val rawSeedItems = remappedRegions.map { r ->
                                    app.gamanga.desktop.core.translate.AiTranslateItem(
                                        index = r.index,
                                        kind = r.kind,
                                        original = r.text,
                                        translated = r.text,
                                        box = r.box,
                                        inkColorArgb = r.inkColorArgb ?: app.gamanga.desktop.core.translate.AiTranslateItem.DEFAULT_BUBBLE_INK,
                                        isOval = r.isWhiteBubble && r.inpaintPatchPath == null,
                                        inpaintPatchPath = r.inpaintPatchPath,
                                        inkColorFromNative = r.inkColorArgb != null,
                                    )
                                }
                                refineOcrItems(rawSeedItems, bmp, cropRect).associateBy { it.index }
                            }
                            if (waitBeforeLlm != null) {
                                if (isPrefetch) {
                                    select {
                                        waitBeforeLlm.onAwait {}
                                        track.promotedSignal.onAwait {}
                                    }
                                } else {
                                    waitBeforeLlm.await()
                                }
                            }
                            signalEnteredLlm?.complete(Unit)
                            val res = AiTranslateClient.translateOcrRegionsStream(
                                settings = cfg,
                                regions = remappedRegions,
                                readingOrderRtl = readingOrderRtl,
                                ocrElapsedMs = ocrReport.elapsedMs,
                                providerLabel = ocrReport.providerUsed,
                                isPrefetch = isEffectivelyPrefetch(),
                                promotedToForeground = track.promotedToForeground,
                                onPartialItems = { partialItems ->
                                    scope.launch {
                                        val preRefinedByIndex = preRefinedDeferred.await()
                                        val styledPartial = applyStyleTemplate(partialItems, preRefinedByIndex)
                                        if (isCurrentJob() && styledPartial.isNotEmpty() && chapterTranslations[pageIdx]?.isPartial != false) {
                                            if (chapterTranslations[pageIdx]?.items != styledPartial) {
                                                chapterTranslations[pageIdx] = app.gamanga.desktop.core.translate.AiTranslateResult(
                                                    items = styledPartial,
                                                    rawText = "",
                                                    elapsedMs = 0L,
                                                    model = "${cfg.model.trim()} + OCR(${ocrReport.providerUsed})",
                                                    isPartial = true,
                                                )
                                                translateOverlayOnPage = true
                                            }
                                        }
                                    }
                                },
                                onProgress = { liveThink, liveRaw ->
                                    scope.launch {
                                        if (isCurrentJob()) {
                                            pageStreamingThinking[pageIdx] = liveThink
                                            pageStreamingRaw[pageIdx] = liveRaw
                                        }
                                    }
                                },
                            )
                            res.fold(
                                onSuccess = { ok ->
                                    val preRefinedByIndex = preRefinedDeferred.await()
                                    val refinedItems = withContext(Dispatchers.Default) {
                                        val hasUnmatched = ok.items.any { it.index !in preRefinedByIndex }
                                        if (!hasUnmatched) {
                                            applyStyleTemplate(ok.items, preRefinedByIndex).sortedBy { it.index }
                                        } else {
                                            refineOcrItems(ok.items, bmp, cropRect)
                                        }
                                    }
                                    val finalResult = ok.copy(items = refinedItems)
                                    if (isCurrentJob()) {
                                        if (!finalResult.usedFallbackModel && !finalResult.finishReason.equals("length", ignoreCase = true)) {
                                            AiTranslateCache.put(cacheKey, finalResult)
                                        }
                                        chapterTranslations[pageIdx] = finalResult
                                        translateOverlayOnPage = true
                                        pageTranslateErrors[pageIdx] = null
                                    }
                                },
                                onFailure = { err ->
                                    if (isCurrentJob()) {
                                        pageTranslateErrors[pageIdx] = err.message ?: "翻译失败"
                                    }
                                },
                            )
                        }
                    } else {
                        AppLog.w("LocalOcr", "本地 OCR 分析未返回结果，自动回退云端视觉翻译")
                    }
                }
                if (!ocrHandled) {
                    val jpegBytes = withContext(Dispatchers.Default) {
                        AiTranslateClient.encodeBitmapForTranslation(
                            bitmap = bmp,
                            cropNormalized = cropRect,
                            maxSide = if (cfg.isFreeMode) 1024 else 1280,
                            jpegQuality = if (cfg.isFreeMode) 76 else 82,
                        )
                    }
                    if (waitBeforeLlm != null) {
                        if (isPrefetch) {
                            select {
                                waitBeforeLlm.onAwait {}
                                track.promotedSignal.onAwait {}
                            }
                        } else {
                            waitBeforeLlm.await()
                        }
                    }
                    signalEnteredLlm?.complete(Unit)
                    // CONSTRAINT: 视觉直译增量气泡先按 index 缓存像素精修结果，防止流式矩形白块在终态集体跳变变形。
                    val refinedPartialCache = java.util.concurrent.ConcurrentHashMap<Int, app.gamanga.desktop.core.translate.AiTranslateItem>()
                    val partialCh = kotlinx.coroutines.channels.Channel<List<app.gamanga.desktop.core.translate.AiTranslateItem>>(
                        kotlinx.coroutines.channels.Channel.CONFLATED,
                    )
                    val partialRefineJob = scope.launch {
                        for (partialItems in partialCh) {
                            if (!isCurrentJob() || partialItems.isEmpty() || chapterTranslations[pageIdx]?.isPartial == false) {
                                continue
                            }
                            val styledPartial = withContext(Dispatchers.Default) {
                                val uncached = partialItems.filter { !refinedPartialCache.containsKey(it.index) }
                                if (uncached.isNotEmpty()) {
                                    AiTranslateClient.refineItemsWithBitmap(uncached, bmp, cropBounds = cropRect)
                                        .forEach { refinedPartialCache[it.index] = it }
                                }
                                applyStyleTemplate(partialItems, refinedPartialCache)
                            }
                            if (isCurrentJob() && styledPartial.isNotEmpty() && chapterTranslations[pageIdx]?.isPartial != false) {
                                if (chapterTranslations[pageIdx]?.items != styledPartial) {
                                    chapterTranslations[pageIdx] = app.gamanga.desktop.core.translate.AiTranslateResult(
                                        items = styledPartial,
                                        rawText = "",
                                        elapsedMs = 0L,
                                        model = cfg.model.trim(),
                                        isPartial = true,
                                    )
                                    translateOverlayOnPage = true
                                }
                            }
                        }
                    }
                    val res = try {
                        AiTranslateClient.translateImageStream(
                            settings = cfg,
                            jpegBytes = jpegBytes,
                            mode = mode,
                            readingOrderRtl = readingOrderRtl,
                            cropRect = cropRect,
                            isPrefetch = isEffectivelyPrefetch(),
                            promotedToForeground = track.promotedToForeground,
                            onPartialItems = { partialItems -> partialCh.trySend(partialItems) },
                            onProgress = { liveThink, liveRaw ->
                                scope.launch {
                                    if (isCurrentJob()) {
                                        pageStreamingThinking[pageIdx] = liveThink
                                        pageStreamingRaw[pageIdx] = liveRaw
                                    }
                                }
                            },
                        )
                    } finally {
                        partialCh.close()
                        partialRefineJob.cancel()
                    }
                    res.fold(
                        onSuccess = { ok ->
                            val refinedItems = withContext(Dispatchers.Default) {
                                val missing = ok.items.filter { !refinedPartialCache.containsKey(it.index) }
                                if (missing.isEmpty()) {
                                    applyStyleTemplate(ok.items, refinedPartialCache)
                                } else {
                                    AiTranslateClient.refineItemsWithBitmap(missing, bmp, cropBounds = cropRect)
                                        .forEach { refinedPartialCache[it.index] = it }
                                    applyStyleTemplate(ok.items, refinedPartialCache)
                                }
                            }
                            val finalResult = ok.copy(items = refinedItems)
                            if (isCurrentJob()) {
                                AiTranslateCache.put(cacheKey, finalResult)
                                chapterTranslations[pageIdx] = finalResult
                                translateOverlayOnPage = true
                                pageTranslateErrors[pageIdx] = null
                            }
                        },
                        onFailure = { err ->
                            if (isCurrentJob()) {
                                pageTranslateErrors[pageIdx] = err.message ?: "翻译失败"
                            }
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (isCurrentJob()) {
                    pageTranslateErrors[pageIdx] = e.message ?: "翻译失败"
                }
            } finally {
                signalEnteredLlm?.complete(Unit)
                slowWatcher.cancel()
                if (isCurrentJob()) {
                    if (chapterTranslations[pageIdx]?.isPartial == true) {
                        chapterTranslations.remove(pageIdx)
                    }
                    pageTranslateTimedOut.remove(pageIdx)
                    translatingPages.remove(pageIdx)
                    translateJobTracks.remove(pageIdx)
                    translateJobs.remove(pageIdx)
                }
            }
        }
        // CONSTRAINT: 无论协程在启动前还是运行中被取消，必须保证释放后继页的 LLM 进入门闩，防止双页/持续翻译死锁。
        selfJob.invokeOnCompletion { signalEnteredLlm?.complete(Unit) }
        translateJobs[pageIdx] = selfJob
        selfJob.start()
    }

    fun scheduleTranslatePages(
        visibleTargets: List<Int>,
        prefetchTargets: List<Int>,
        bypassCache: Boolean,
        cfg: AiTranslateSettings,
    ) {
        val orderedVisible = app.gamanga.desktop.ui.reader.orderTranslatePagesByPriority(visibleTargets, currentPage)
        var prevLlmGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        val fgEnteredGates = ArrayList<kotlinx.coroutines.CompletableDeferred<Unit>>(orderedVisible.size)
        orderedVisible.forEach { pIdx ->
            val nextGate = kotlinx.coroutines.CompletableDeferred<Unit>()
            fgEnteredGates.add(nextGate)
            launchSinglePageTranslate(
                pageIdx = pIdx,
                mode = AiTranslateMode.FULL_PAGE,
                cropRect = null,
                bypassCache = bypassCache,
                isPrefetch = false,
                waitBeforeLlm = if (cfg.isFreeMode) prevLlmGate else null,
                signalEnteredLlm = nextGate,
                cfgOverride = cfg,
            )
            if (cfg.isFreeMode) {
                prevLlmGate = nextGate
            }
        }
        val fgDoneGate = if (!cfg.isFreeMode && fgEnteredGates.isNotEmpty()) {
            kotlinx.coroutines.CompletableDeferred<Unit>().also { combined ->
                scope.launch {
                    try {
                        fgEnteredGates.forEach { it.await() }
                    } finally {
                        combined.complete(Unit)
                    }
                }
            }
        } else {
            prevLlmGate
        }
        var prefetchGate = fgDoneGate
        prefetchTargets.forEach { nextIdx ->
            if (chapterTranslations[nextIdx]?.isPartial != false && translatingPages[nextIdx] != true && pageTranslateErrors[nextIdx] == null) {
                val nextGate = kotlinx.coroutines.CompletableDeferred<Unit>()
                launchSinglePageTranslate(
                    pageIdx = nextIdx,
                    mode = AiTranslateMode.FULL_PAGE,
                    cropRect = null,
                    bypassCache = bypassCache,
                    isPrefetch = true,
                    waitBeforeLlm = prefetchGate,
                    signalEnteredLlm = nextGate,
                    cfgOverride = cfg,
                )
                if (cfg.isFreeMode) {
                    prefetchGate = nextGate
                }
            }
        }
    }

    fun runAiTranslate(
        mode: AiTranslateMode,
        targetPageIdx: Int? = null,
        cropRect: CropRect? = null,
        bypassCache: Boolean = false,
        cfgOverride: AiTranslateSettings? = null,
    ) {
        val visible = visibleTranslatePagesNow()
        if (visible.isEmpty()) return
        val cfg = cfgOverride ?: aiSettings
        if (!cfg.enabled || !cfg.isReady) {
            translateOpen = true
            translateMinimized = false
            return
        }
        translateOpen = true
        translateRegionSelecting = false

        if (mode == AiTranslateMode.REGION || targetPageIdx != null) {
            val pIdx = (targetPageIdx ?: visible.first()).coerceIn(0, pages.lastIndex)
            launchSinglePageTranslate(
                pageIdx = pIdx,
                mode = mode,
                cropRect = cropRect,
                bypassCache = bypassCache,
                isPrefetch = false,
                cfgOverride = cfg,
            )
            return
        }

        if (cfg.continuousTranslate) {
            continuousSessionActive = true
        }
        val prefetchTargets = if (cfg.continuousTranslate) {
            nextPrefetchPagesNow(app.gamanga.desktop.ui.reader.orderTranslatePagesByPriority(visible, currentPage), cfg)
        } else {
            emptyList()
        }
        scheduleTranslatePages(visible, prefetchTargets, bypassCache = bypassCache, cfg = cfg)
    }

    fun handleTranslateOptionChanged(nextSettings: AiTranslateSettings, clearWholeChapter: Boolean = false) {
        val visible = visibleTranslatePagesNow()
        val shouldRetranslate = app.gamanga.desktop.core.translate.shouldAutoRetranslateOnOptionChange(
            nextSettings = nextSettings,
            continuousSessionActive = continuousSessionActive,
            visiblePages = visible,
            translatedPages = chapterTranslations.filterValues { !it.isPartial }.keys,
            translatingPages = translatingPages.filterValues { it }.keys,
        )
        AiTranslateStore.save(nextSettings, repository)
        if (!nextSettings.enabled || !nextSettings.isReady) {
            continuousSessionActive = false
        }
        val startPage = if (clearWholeChapter) 0 else (visible.minOrNull() ?: currentPage).coerceIn(0, maxOf(0, pages.lastIndex))
        val affectedUrls = if (pages.isNotEmpty() && startPage in pages.indices) {
            pages.subList(startPage, pages.size).map { it.url }.toSet()
        } else {
            emptySet()
        }
        AiTranslateCache.removeByPageUrls(affectedUrls)
        val staleIndices = buildSet {
            chapterTranslations.keys.filterTo(this) { it >= startPage }
            translateJobs.keys.filterTo(this) { it >= startPage }
            translatingPages.keys.filterTo(this) { it >= startPage }
            pageTranslateTimedOut.keys.filterTo(this) { it >= startPage }
            pageStreamingThinking.keys.filterTo(this) { it >= startPage }
            pageStreamingRaw.keys.filterTo(this) { it >= startPage }
            pageTranslateErrors.keys.filterTo(this) { it >= startPage }
        }
        staleIndices.forEach { pIdx ->
            translateJobs.remove(pIdx)?.cancel()
            translateJobTracks.remove(pIdx)
            translatingPages.remove(pIdx)
            pageTranslateTimedOut.remove(pIdx)
            pageStreamingThinking.remove(pIdx)
            pageStreamingRaw.remove(pIdx)
            chapterTranslations.remove(pIdx)
            pageTranslateErrors.remove(pIdx)
        }
        if (shouldRetranslate) {
            runAiTranslate(
                mode = AiTranslateMode.FULL_PAGE,
                cropRect = null,
                bypassCache = true,
                cfgOverride = nextSettings,
            )
        }
    }

    val visibleTranslatePages = remember(pages.size, spreads, pageIndex, currentPage, verticalVisiblePages, settings.mode) {
        visibleTranslatePagesNow()
    }
    LaunchedEffect(upscaleSwitchSeq, upscalePageStatus, activeUpscaleModel, visibleTranslatePages) {
        val model = activeUpscaleModel ?: run {
            upscaleDownscaleNotice = null
            return@LaunchedEffect
        }
        val noticeKey = "${model.id}|$upscaleSwitchSeq"
        if (upscaleDownscaleNotifiedKey == noticeKey) return@LaunchedEffect
        val appliedDownscaled = visibleTranslatePages.mapNotNull { pIdx ->
            pages.getOrNull(pIdx)?.let { p ->
                upscalePageStatus[MangaUpscaleService.statusKey(p.url, model, p.requestHeaders())]
            }
        }.filterIsInstance<UpscalePageStatus.AppliedDownscaled>().firstOrNull()
        if (appliedDownscaled != null) {
            upscaleDownscaleNotifiedKey = noticeKey
            upscaleDownscaleNotice = "当前为高分辨率原图，已通过预降采样执行超分"
        }
    }
    LaunchedEffect(upscaleSwitchSeq, upscaleVramNotice, activeUpscaleModel) {
        val notice = upscaleVramNotice ?: run {
            upscaleVramNoticeBanner = null
            return@LaunchedEffect
        }
        val model = activeUpscaleModel
        if (notice.kind != UpscaleNoticeKind.GPU_SAFE_MODE) {
            if (model == null) {
                upscaleVramNoticeBanner = null
                upscaleVramNotifiedKey = null
                return@LaunchedEffect
            }
            if (notice.model != model) return@LaunchedEffect
        }
        val key = "${notice.model.id}|${notice.kind.name}|${notice.seq}|$upscaleSwitchSeq"
        if (upscaleVramNotifiedKey == key) return@LaunchedEffect
        upscaleVramNotifiedKey = key
        val availMb = notice.availableVramMb
        val minMb = LocalOcrClient.requiredMinVramMb(notice.model.range255, notice.model.isUltraLight)
        upscaleVramNoticeBanner = when (notice.kind) {
            UpscaleNoticeKind.GPU_THROTTLED ->
                "当前显卡运行高精度超分负载过高，已暂停以防驱动超时；建议切换「轻量（ArtCNN）」"
            UpscaleNoticeKind.IGPU_TRANSLATE_MUTEX ->
                "核显同时开启高精度超分与翻译，已暂停超分预读并错峰调度防驱动重置；建议切「轻量」更流畅"
            UpscaleNoticeKind.IGPU_ON_DEMAND ->
                "核显模式：高精度已启用 FP16 与单页温和预读，降低显存与驱动超时风险"
            UpscaleNoticeKind.GPU_SAFE_MODE ->
                "检测到上次显卡推理异常，已自动启用 CPU 安全模式（高精度超分已停用，可在设置中恢复）"
            UpscaleNoticeKind.VRAM_FALLBACK -> when {
                availMb != null && availMb < minMb ->
                    "当前系统可用显存不足（约 ${availMb} MB），超分辨率已自动切换为 CPU 兼容模式以防卡顿"
                else ->
                    "当前系统显存紧张，超分辨率已自动切换为 CPU 兼容模式以防卡顿"
            }
        }
    }
    LaunchedEffect(
        activeUpscaleModel,
        upscaleSwitchSeq,
        translateOpen,
        aiSettings.enabled,
        localOcrSettings.enabled,
    ) {
        if (activeUpscaleModel != UpscaleModelId.REAL_CUGAN_2X) return@LaunchedEffect
        val isIgpu = withContext(Dispatchers.IO) { LocalOcrClient.isIntegratedGpuDetected() }
        if (!isIgpu) return@LaunchedEffect
        val mixedTranslate = translateOpen && aiSettings.enabled && localOcrSettings.enabled
        val targetKind = if (mixedTranslate) {
            UpscaleNoticeKind.IGPU_TRANSLATE_MUTEX
        } else {
            UpscaleNoticeKind.IGPU_ON_DEMAND
        }
        val key = "${targetKind.name}|$upscaleSwitchSeq"
        if (igpuProtectionNotifiedKey == key) return@LaunchedEffect
        igpuProtectionNotifiedKey = key
        MangaUpscaleService.reportProtectionNotice(UpscaleModelId.REAL_CUGAN_2X, targetKind)
    }
    LaunchedEffect(upscaleSettings.pluginEnabled, upscaleSettings.enabled, upscaleSettings.model) {
        if (gpuSafeModeNotified) return@LaunchedEffect
        if (!upscaleSettings.pluginEnabled || !upscaleSettings.enabled || !upscaleSettings.model.requiresGpu) {
            return@LaunchedEffect
        }
        val safeMode = withContext(Dispatchers.IO) {
            LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode()
        }
        if (safeMode) {
            gpuSafeModeNotified = true
            MangaUpscaleService.reportProtectionNotice(upscaleSettings.model, UpscaleNoticeKind.GPU_SAFE_MODE)
        }
    }
    LaunchedEffect(upscaleDownscaleNotice) {
        if (upscaleDownscaleNotice != null) {
            delay(1_800L)
            upscaleDownscaleNotice = null
        }
    }
    LaunchedEffect(upscaleVramNoticeBanner) {
        if (upscaleVramNoticeBanner != null) {
            delay(3_800L)
            upscaleVramNoticeBanner = null
        }
    }
    LaunchedEffect(visibleTranslatePages, aiSettings.isFreeMode, aiSettings.translateTwoPages, settings.mode) {
        if (visibleTranslatePages.isEmpty() || translateJobs.isEmpty()) return@LaunchedEffect
        val activeJobPrefetchMap = translateJobs.keys.associateWith { pIdx ->
            translateJobTracks[pIdx]?.let { it.isPrefetch && !it.promotedToForeground.get() } ?: false
        }
        val plan = app.gamanga.desktop.core.translate.ReaderTranslateScheduler.planPageChangeActions(
            activeJobs = activeJobPrefetchMap,
            visiblePages = visibleTranslatePages,
            translatedPages = chapterTranslations.filterValues { !it.isPartial }.keys,
            isFreeMode = aiSettings.isFreeMode,
            isDoubleMode = settings.mode == ReaderMode.DOUBLE,
            prefetchNext = aiSettings.effectivePrefetchNext,
        )
        plan.promotePages.forEach { pIdx ->
            translateJobTracks[pIdx]?.promote()
        }
        plan.cancelPages.forEach { pIdx ->
            translateJobs.remove(pIdx)?.cancel()
            translateJobTracks.remove(pIdx)
            translatingPages.remove(pIdx)
            pageTranslateTimedOut.remove(pIdx)
            pageStreamingThinking.remove(pIdx)
            pageStreamingRaw.remove(pIdx)
            if (chapterTranslations[pIdx]?.isPartial == true) {
                chapterTranslations.remove(pIdx)
            }
        }
    }
    LaunchedEffect(
        index,
        visibleTranslatePages,
        translateOpen,
        aiSettings.enabled,
        aiSettings.isReady,
        aiSettings.continuousTranslate,
        aiSettings.translateTwoPages,
        continuousSessionActive,
        settings.mode,
    ) {
        if (!translateOpen || !aiSettings.enabled || !aiSettings.isReady || !aiSettings.continuousTranslate || !continuousSessionActive) {
            return@LaunchedEffect
        }
        val needCurrent = visibleTranslatePages.filter { pIdx ->
            chapterTranslations[pIdx]?.isPartial != false && translatingPages[pIdx] != true && pageTranslateErrors[pIdx] == null
        }
        val needPrefetch = nextPrefetchPagesNow(visibleTranslatePages)
        if (needCurrent.isEmpty() && needPrefetch.isEmpty()) return@LaunchedEffect
        val delayMs = app.gamanga.desktop.core.translate.ReaderTranslateScheduler.computeTurnPageDebounceMs(
            mode = settings.mode,
            hasNeedCurrent = needCurrent.isNotEmpty(),
        )
        delay(delayMs)
        val readyCurrent = needCurrent.filter { pIdx ->
            chapterTranslations[pIdx]?.isPartial != false && translatingPages[pIdx] != true && pageTranslateErrors[pIdx] == null
        }
        scheduleTranslatePages(readyCurrent, needPrefetch, bypassCache = false, cfg = aiSettings)
    }
    val translateActiveForUpscale = translateOpen && aiSettings.enabled && localOcrSettings.enabled
    LaunchedEffect(
        visibleTranslatePages,
        activeUpscaleModel,
        upscaleSettings.gpuAcceleration,
        upscaleRevision,
        upscaleVramNotice,
        translateActiveForUpscale,
        settings.mode,
        chapter?.id,
        pages,
    ) {
        val model = activeUpscaleModel ?: run {
            MangaUpscaleService.cancelPrefetchJobs()
            return@LaunchedEffect
        }
        if (MangaUpscaleService.isPrefetchBlocked(model, translateActive = translateActiveForUpscale)) {
            MangaUpscaleService.cancelPrefetchJobs()
            return@LaunchedEffect
        }
        if (visibleTranslatePages.isEmpty() || pages.isEmpty()) return@LaunchedEffect
        val allowTiling = settings.mode == ReaderMode.VERTICAL
        val pageSnapshots = pages.map { it.url to it.requestHeaders() }
        val pageMediaAccess = pages.map { it.mediaAccess }
        withContext(Dispatchers.IO) { LocalOcrClient.isIntegratedGpuDetected() }
        delay(if (allowTiling) 120L else 60L)
        // CONSTRAINT: 监听 ImageCache.decodeVersion 与超分状态变化，原图就绪即补齐后续预超分；
        // 核显高精度模式在非翻译态等当前可见页全部就绪后串行温和预取 1 页，开启翻译或触发熔断即暂停预读。
        kotlinx.coroutines.flow.combine(
            ImageCache.decodeVersion,
            MangaUpscaleService.pageStatus,
        ) { decodeVer, _ -> decodeVer }.conflate().collect {
            if (MangaUpscaleService.isPrefetchBlocked(model, translateActive = translateActiveForUpscale)) {
                MangaUpscaleService.cancelPrefetchJobs()
                return@collect
            }
            val integratedHeavy = !model.isUltraLight && model.range255 && LocalOcrClient.cachedIntegratedGpuDetected()
            val vramConstrained = LocalOcrClient.isUpscaleVramConstrained() ||
                MangaUpscaleService.vramFallbackNotice.value?.model == model
            if (integratedHeavy && vramConstrained) {
                MangaUpscaleService.cancelPrefetchJobs()
                return@collect
            }
            withContext(Dispatchers.Default) {
                val visibleTargets = visibleTranslatePages.mapNotNull { idx ->
                    pageSnapshots.getOrNull(idx)
                }.toSet()
                if (integratedHeavy) {
                    val allVisibleSettled = visibleTranslatePages.all { idx ->
                        val snap = pageSnapshots.getOrNull(idx) ?: return@all true
                        MangaUpscaleService.peek(snap.first, model, allowTiling, snap.second) != null ||
                            MangaUpscaleService.isTerminalSkippedOrFailed(snap.first, model, snap.second)
                    }
                    if (!allVisibleSettled) {
                        MangaUpscaleService.updatePrefetchWindow(
                            keepTargets = visibleTargets,
                            targets = emptyList(),
                            model = model,
                            gpuAcceleration = upscaleSettings.gpuAcceleration,
                            allowVerticalTiling = allowTiling,
                            maxSide = READER_DISPLAY_MAX_SIDE,
                            maxPixels = READER_DISPLAY_MAX_PIXELS,
                        )
                        return@withContext
                    }
                }
                val lookahead = if (vramConstrained || integratedHeavy) 1 else if (settings.mode == ReaderMode.DOUBLE) 4 else 2
                val cachedAhead = buildSet {
                    val anchor = visibleTranslatePages.max()
                    for (p in (anchor + 1) until (anchor + 1 + lookahead).coerceAtMost(pageSnapshots.size)) {
                        val snap = pageSnapshots.getOrNull(p)
                        val u = snap?.first
                        val h = snap?.second.orEmpty()
                        if (MangaUpscaleService.peek(u, model, allowTiling, h) != null ||
                            MangaUpscaleService.isTerminalSkippedOrFailed(u, model, h)
                        ) {
                            add(p)
                        }
                    }
                }
                val toPrefetch = MangaUpscaleService.computePrefetchPages(
                    visiblePages = visibleTranslatePages,
                    totalPages = pageSnapshots.size,
                    cachedPages = cachedAhead,
                    lookaheadCount = lookahead,
                )
                val candidateTargets = toPrefetch.mapNotNull { idx ->
                    pageSnapshots.getOrNull(idx)
                }.toSet()
                val readyTargets = toPrefetch.mapNotNull { nextIdx ->
                    val snap = pageSnapshots.getOrNull(nextIdx) ?: return@mapNotNull null
                    val mediaAccess = pageMediaAccess.getOrNull(nextIdx) ?: return@mapNotNull null
                    if (!ImageCache.hasTiles(
                            snap.first,
                            snap.second,
                            maxSide = READER_DISPLAY_MAX_SIDE,
                            maxPixels = READER_DISPLAY_MAX_PIXELS,
                            allowVerticalTiling = allowTiling,
                            mediaAccess = mediaAccess,
                        )
                    ) {
                        return@mapNotNull null
                    }
                    MangaUpscaleService.PrefetchTarget(snap.first, snap.second, mediaAccess)
                }
                MangaUpscaleService.updatePrefetchWindow(
                    keepTargets = visibleTargets + candidateTargets,
                    targets = readyTargets,
                    model = model,
                    gpuAcceleration = upscaleSettings.gpuAcceleration,
                    allowVerticalTiling = allowTiling,
                    maxSide = READER_DISPLAY_MAX_SIDE,
                    maxPixels = READER_DISPLAY_MAX_PIXELS,
                )
            }
        }
    }
    fun updateCrop(next: ReaderCropSettings) {
        val n = next.normalized()
        crop = n
        if (perManga) {
            repository.setPrefAsync(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + mangaPrefKey, encodeMangaCropPref(n))
        } else {
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_MODE, n.mode.name)
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_MANUAL_TOP, n.manualTopPercent.toString())
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_MANUAL_BOTTOM, n.manualBottomPercent.toString())
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_MANUAL_LEFT, n.manualLeftPercent.toString())
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_MANUAL_RIGHT, n.manualRightPercent.toString())
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_LOCK_V, if (n.lockVertical) "1" else "0")
            repository.setPrefAsync(ReaderCropSettings.KEY_CROP_LOCK_H, if (n.lockHorizontal) "1" else "0")
        }
    }

    fun togglePerManga(enable: Boolean) {
        if (perManga == enable) return
        zoomPrefJob?.cancel()
        perManga = enable
        if (enable) {
            repository.saveMangaReaderPrefAsync(mangaPrefKey, settings)
            repository.setPrefAsync(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + mangaPrefKey, encodeMangaCropPref(crop))
        } else {
            repository.deleteMangaReaderPrefAsync(mangaPrefKey)
            repository.setPrefAsync(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + mangaPrefKey, "")
            settings = readGlobalSettings()
            crop = readGlobalCropSettings()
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

    var lastZoomAnchor by remember { mutableStateOf<Offset?>(null) }
    var lastZoomAnchorSeq by remember { mutableStateOf(0L) }
    var lastZoomInputKind by remember {
        mutableStateOf(app.gamanga.desktop.ui.reader.ReaderZoomInputKind.STEP)
    }
    val liveZoomState = remember { app.gamanga.desktop.ui.reader.ReaderLiveZoomState(settings.zoom) }
    fun commitLiveDragZoomIfActive() {
        if (!liveZoomState.isDragZooming) return
        val finalZoom = liveZoomState.endDragZoom()
        if (abs(finalZoom - latestSettings.zoom) > 0.0001f) {
            lastZoomAnchor = liveZoomState.dragAnchor
            lastZoomInputKind = app.gamanga.desktop.ui.reader.ReaderZoomInputKind.DRAG
            lastZoomAnchorSeq++
            updateSettings(latestSettings.copy(zoom = finalZoom))
        }
    }
    LaunchedEffect(settings.mode, settings.guidedView) {
        if (settings.mode == ReaderMode.VERTICAL || settings.guidedView) {
            commitLiveDragZoomIfActive()
        }
    }
    LaunchedEffect(settings.zoom, index, settings.mode) {
        if (!liveZoomState.isDragZooming) {
            liveZoomState.syncFromSettings(settings.zoom)
        }
    }
    data class ZoomDeltaEvent(
        val delta: Float,
        val anchor: Offset?,
        val kind: app.gamanga.desktop.ui.reader.ReaderZoomInputKind,
    )
    val zoomDeltas = remember { Channel<ZoomDeltaEvent>(Channel.UNLIMITED) }
    LaunchedEffect(Unit) {
        var carryOver: ZoomDeltaEvent? = null
        while (true) {
            val first = carryOver ?: zoomDeltas.receive()
            carryOver = null
            var acc = first.delta
            var anchor = first.anchor
            val kind = first.kind
            // CONSTRAINT: 条漫模式右键拖拽缩放需重排 LazyColumn 列宽，按单帧合批高回报率鼠标事件，避免同帧重复重组。
            if (kind == app.gamanga.desktop.ui.reader.ReaderZoomInputKind.DRAG &&
                latestSettings.mode == ReaderMode.VERTICAL
            ) {
                withFrameNanos { }
            }
            while (true) {
                val r = zoomDeltas.tryReceive()
                if (r.isSuccess) {
                    val next = r.getOrNull() ?: continue
                    if (next.kind != kind) {
                        carryOver = next
                        break
                    }
                    acc += next.delta
                    anchor = next.anchor
                } else {
                    break
                }
            }
            if (acc != 0f) {
                lastZoomAnchor = anchor
                lastZoomInputKind = kind
                lastZoomAnchorSeq++
                updateSettings(zoomBy(settings, acc))
            }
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
            if (!translateMinimized) {
                translateActivePopover = null
            }
        }
    }
    fun toggleFullscreen() {
        val w = composeWindow ?: return
        fullscreen = ReaderFullscreen.toggle(w, !fullscreen)
    }

    var lastCenterTapAt by remember { mutableStateOf(0L) }
    var chromeBeforeFirstTap by remember { mutableStateOf(true) }
    /**
     * 阅读器中心点击优先级与速度判断：
     * - 单击零延迟立刻显示/隐藏菜单（响应优先）；
     * - 若在 240ms 内紧接着第二下快速双击，回滚刚才的菜单翻转并立刻切换全屏/还原窗口。
     */
    fun handleCenterTap() {
        val now = System.currentTimeMillis()
        if (lastCenterTapAt > 0L && now - lastCenterTapAt <= CENTER_DOUBLE_TAP_MS) {
            lastCenterTapAt = 0L
            chromeVisible = chromeBeforeFirstTap
            toggleFullscreen()
        } else {
            chromeBeforeFirstTap = chromeVisible
            lastCenterTapAt = now
            chromeVisible = !chromeVisible
        }
    }

    val barCoverUrl = remember(target.coverUrl, target.localMangaId) {
        val remote = target.coverUrl ?: target.localMangaId?.let { repository.coverUrlOf(it) }
        CoverCache.localUri(remote) ?: remote
    }

    val statsMangaId = remember(target.localMangaId, target.type, target.sourceMangaId) {
        target.localMangaId ?: target.type.mangaIdOf(target.sourceMangaId)
    }
    val sessionTracker = remember(statsMangaId) {
        app.gamanga.desktop.core.stats.ReadingSessionTracker(
            onFlush = { delta ->
                repository.recordReadingActivityAsync(
                    mangaId = delta.mangaId,
                    seconds = delta.seconds,
                    pagesRead = delta.pagesRead,
                    chaptersCompleted = delta.chaptersCompleted,
                    day = delta.day,
                    nowMs = delta.recordedAtMs,
                )
            },
        )
    }

    fun jumpChapter(
        delta: Int,
        edge: ChapterEdge,
        reason: ChapterJumpReason = ChapterJumpReason.MANUAL,
    ) {
        val next = adjacentChapterIndex(resolvedChapters, index, delta)
        sLog("JUMP chapter delta=$delta reason=$reason from=$index to=$next pos=${listState.firstVisibleItemIndex}")
        if (next < 0) {
            if (edge == ChapterEdge.NEXT) showEndPanel = true
            else chapterToast = if (currentIsVolume) "已经是第一卷了" else "已经是第一话了"
            return
        }
        if (System.currentTimeMillis() - lastChapterJumpAt < CHAPTER_JUMP_COOLDOWN_MS) return
        lastChapterJumpAt = System.currentTimeMillis()
        val seamless = delta > 0 && settings.mode == ReaderMode.VERTICAL && autoNextChapter
        val localId = target.localMangaId
        val currentCh = chapter
        if (
            currentCh != null &&
            chapterLoadState.canPersistProgress(currentCh.id, pages.size) &&
            shouldMarkReadOnJump(
                delta = delta,
                reason = reason,
                observedMaxPage = observedMaxPageByChapter[index],
                pageCount = pages.size,
                tailTolerance = READ_DONE_TAIL,
            )
        ) {
            if (localId != null) {
                repository.saveProgressAsync(
                    ReadingProgress(localId, "$localId#${currentCh.id}", pages.lastIndex, pages.size),
                    markChapterRead = true,
                )
            }
            sessionTracker.onChapterCompletedNaturally(currentCh.id)
        }
        index = next
        pageIndex = 0
        currentPage = 0
        streamSessionKey++
        val unitLabel = if (resolvedChapters.getOrNull(next)?.kind == ChapterKind.VOLUME) "卷" else "话"
        val prefix = when {
            seamless && reason != ChapterJumpReason.MANUAL -> "已衔接"
            delta > 0 -> "下一$unitLabel"
            else -> "上一$unitLabel"
        }
        chapterToast = "$prefix · " + resolvedChapters.getOrNull(next)?.name.orEmpty()
    }

    val pagesEmptyState by rememberUpdatedState(pages.isEmpty())
    val jumpChapterState by rememberUpdatedState(::jumpChapter)
    val autoNextState by rememberUpdatedState(autoNextChapter)
    val streamActiveState by rememberUpdatedState(settings.mode == ReaderMode.VERTICAL && autoNextChapter)
    val hasNextState by rememberUpdatedState(nextChapterIdx >= 0)
    val streamTailNextChapterIdState by rememberUpdatedState(
        run {
            val tailIdx = stripChunks.lastOrNull()?.chapterIndex ?: index
            val tailNextIdx = adjacentChapterIndex(resolvedChapters, tailIdx, +1)
            resolvedChapters.getOrNull(tailNextIdx)?.id
        }
    )
    val appendBlockedChIdState by rememberUpdatedState(appendBlockedChId)
    val nextReadyState by rememberUpdatedState(
        autoNextChapter &&
            settings.mode == ReaderMode.VERTICAL &&
            nextPrefetchedChapterId != null &&
            nextChapterIdx >= 0 &&
            nextPrefetchedChapterId == resolvedChapters.getOrNull(nextChapterIdx)?.id
    )
    val scrollController = remember(listState) {
        ReaderScrollController(
            listState = listState,
            isEmpty = { pagesEmptyState },
            smoothWheel = { true },
            onScrollUp = { showEndPanel = false },
            onJumpChapter = { delta, edge -> jumpChapterState(delta, edge, ChapterJumpReason.EDGE_REACHED) },
            onAutoScrollReachEnd = {
                when (
                    resolveAutoScrollEndAction(
                        streamActive = streamActiveState,
                        autoNextChapter = autoNextState,
                        hasNextForCurrent = hasNextState,
                        nextChapterIdForStreamTail = streamTailNextChapterIdState,
                        appendBlockedChapterId = appendBlockedChIdState,
                    )
                ) {
                    AutoScrollEndAction.WAIT_SEAMLESS_APPEND -> true
                    AutoScrollEndAction.JUMP_NEXT_CHAPTER -> {
                        jumpChapterState(+1, ChapterEdge.NEXT, ChapterJumpReason.AUTO_SCROLL_END)
                        true
                    }
                    AutoScrollEndAction.SHOW_END_PANEL_AND_STOP -> {
                        showEndPanel = true
                        false
                    }
                    AutoScrollEndAction.STOP_ONLY -> false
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
    LaunchedEffect(streamSessionKey, pages.size, stripChunks.size, loading, appendBlockedChId) {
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
    LaunchedEffect(autoWebtoonBannerPrevMode) {
        if (autoWebtoonBannerPrevMode != null) {
            delay(5_000L)
            autoWebtoonBannerPrevMode = null
        }
    }
    LaunchedEffect(pages, pageRatios.toMap(), autoWebtoonEnabled, perManga, autoWebtoonDismissed, autoWebtoonApplied) {
        if (!autoWebtoonEnabled || perManga || autoWebtoonDismissed || autoWebtoonApplied) return@LaunchedEffect
        if (settings.mode == ReaderMode.VERTICAL || pages.isEmpty()) return@LaunchedEffect
        val known = pages.indices.mapNotNull { i ->
            val p = pages[i]
            if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
        }
        if (detectWebtoonChapter(known, pages.size)) {
            autoWebtoonBannerPrevMode = settings.mode
            autoWebtoonApplied = true
            settings = settings.copy(mode = ReaderMode.VERTICAL)
        }
    }
    val edgeAccumActive = scrollController.edgeAccum != 0f
    LaunchedEffect(edgeAccumActive) {
        if (!edgeAccumActive) return@LaunchedEffect
        val expireNanos = EDGE_HINT_MS * 1_000_000L
        while (scrollController.edgeAccum != 0f) {
            val elapsed = System.nanoTime() - scrollController.lastEdgeUpdateNanos
            if (elapsed >= expireNanos) {
                scrollController.edgeAccum = 0f
                break
            }
            val remainMs = ((expireNanos - elapsed) / 1_000_000L).coerceIn(50L, 250L)
            delay(remainMs)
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

    val seenSourcesGeneration = remember { mutableStateOf(sourcesGeneration) }
    var awaitingStartupPlugins by remember { mutableStateOf(false) }
    LaunchedEffect(sourcesGeneration, target.type) {
        if (!target.type.isLocal && seenSourcesGeneration.value != sourcesGeneration) {
            seenSourcesGeneration.value = sourcesGeneration
            ticketRefreshGate.reset()
            if (!awaitingStartupPlugins) {
                if (pages.isNotEmpty()) pendingJumpPage = currentPage
                reloadKey++
            }
        }
    }

    val currentPagesForTicket by rememberUpdatedState(pages)
    val currentChapterForTicket by rememberUpdatedState(chapter)
    val currentPageForTicket by rememberUpdatedState(currentPage)
    LaunchedEffect(target.type, target.sourceMangaId) {
        if (target.type.isLocal) return@LaunchedEffect
        ImageCache.ticketExpired.collect { event ->
            val activeChapter = currentChapterForTicket ?: return@collect
            val activePages = currentPagesForTicket
            if (activePages.none { it.url == event.url && !it.ticket.isNullOrBlank() }) return@collect
            if (!ticketRefreshGate.tryAcquire(activeChapter.id)) return@collect
            try {
                app.gamanga.desktop.source.PageCache.invalidate(target.type, activeChapter.id)
                activePages.forEach { ImageCache.clearFailedUrl(it.url) }
                pendingJumpPage = currentPageForTicket
                reloadKey++
            } finally {
                ticketRefreshGate.release(activeChapter.id)
            }
        }
    }

    LaunchedEffect(streamSessionKey, reloadKey) {
        val loadingChapter = chapter
        val loadingChapterId = loadingChapter?.id
        val explicitJump = pendingJumpPage?.also { pendingJumpPage = null }
        val nextLoadState = chapterLoadState.beginLoad(
            chapterId = loadingChapterId,
            explicitRestorePage = explicitJump,
        )
        chapterLoadState = nextLoadState
        val thisGeneration = nextLoadState.generation

        loading = true
        error = null
        pages = emptyList()
        stripChunks = emptyList()
        appendingNext = false
        observedMaxPageByChapter.remove(index)
        scrollController.stopAll(clearEdge = true)
        // CONSTRAINT: 加载路径绝不能调用 suspend 的 scrollToItem / withFrameNanos；
        // 单页/双页下 LazyColumn 未挂载会导致永久挂起，必须使用非挂起的 requestScrollToItem。
        listState.requestScrollToItem(0)
        var loadedPages: List<PageImage>? = null
        loadChapterPages(
            load = {
                val localId = target.localMangaId
                val chId = loadingChapterId
                val localKey = if (localId != null && chId != null) "$localId#$chId" else null
                resolveChapterPagesWithLocalFirst(
                    localKey = localKey,
                    loadLocalPages = { key -> downloadManager.localPages(key) },
                    loadRemotePages = {
                        if (reloadKey > 0 && !chId.isNullOrBlank()) {
                            app.gamanga.desktop.source.PageCache.invalidate(target.type, chId)
                        }
                        var activeAdapter = currentAdapter ?: Sources.of(target.type)
                        val lifecycle = PluginManager.lifecycleState.value
                        if (activeAdapter == null &&
                            !target.type.isLocal &&
                            !target.type.isSelfHosted &&
                            (lifecycle == PluginLifecycleState.LOADING || lifecycle == PluginLifecycleState.IDLE)
                        ) {
                            // CONSTRAINT: 冷启动立即打开阅读器时主动按需优先装配目标插件，绕过批量启动并发排队，
                            // 避免等待其余慢插件且防止先闪现「该话没有图片」。
                            awaitingStartupPlugins = true
                            try {
                                withTimeoutOrNull(20_000L) {
                                    PluginManager.ensurePluginLoaded(target.type)
                                }
                            } finally {
                                awaitingStartupPlugins = false
                            }
                            activeAdapter = Sources.of(target.type)
                        }
                        activeAdapter?.pages(chId.orEmpty()) ?: emptyList()
                    },
                )
            },
            onSuccess = { list ->
                if (chapterLoadState.generation != thisGeneration || chapter?.id != loadingChapterId) return@loadChapterPages
                sLog("pages SET size=${list.size} first=${list.firstOrNull()?.url?.takeLast(24)}")
                loadedPages = list
                pages = list
                stripChunks = if (loadingChapter != null && list.isNotEmpty()) {
                    listOf(StripChapterChunk(index, loadingChapter, list))
                } else {
                    emptyList()
                }
                val localId = target.localMangaId
                if (localId != null && loadingChapterId != null && list.isNotEmpty()) {
                    repository.updateChapterPageCountAsync("$localId#$loadingChapterId", list.size)
                    val firstUrl = list.first().url
                    if (target.type.isLocal &&
                        (app.gamanga.desktop.source.LocalArchiveImageReader.isLocalArchiveUri(firstUrl) ||
                            app.gamanga.desktop.source.WebDavMediaReader.isWebDavMediaUri(firstUrl))
                    ) {
                        repository.backfillMangaCoverIfBlankAsync(localId, firstUrl)
                    }
                }
            },
            onError = { msg ->
                if (chapterLoadState.generation == thisGeneration) error = msg
            },
        )
        if (chapterLoadState.generation != thisGeneration) return@LaunchedEffect
        loading = false
        val readyList = loadedPages
        if (readyList != null && readyList.isNotEmpty()) {
            val restoreTo = chapterLoadState.resolveRestorePage(readyList.size)
            sLog("chapter RESTORE to=$restoreTo pages=${readyList.size} mode=${settings.mode} ratio=%.3f".format(learnedRatio))
            currentPage = restoreTo
            pageIndex = restoreTo
            observedMaxPageByChapter[index] = maxOf(observedMaxPageByChapter[index] ?: -1, restoreTo)
            listState.requestScrollToItem(restoreTo)
            chapterLoadState = chapterLoadState.markReady(loadingChapterId, thisGeneration, readyList.size)

            // CONSTRAINT: 首屏先发布页表与可见项，比例探测在当前章节作用域内异步运行；
            // 探测超时时以可取消租约保留同章短期单飞接管，离开该章/切会话/关窗立即释放并禁止迟到写入缓存。
            val probe = restoreTo.coerceIn(0, readyList.lastIndex)
            val probePage = readyList[probe]
            val retainLease = ImageCache.acquireRetainLease()
            try {
                val payload = withTimeoutOrNull(1500) {
                    ImageCache.loadTiles(
                        probePage.url,
                        probePage.requestHeaders(),
                        foreground = true,
                        maxSide = READER_DISPLAY_MAX_SIDE,
                        maxPixels = READER_DISPLAY_MAX_PIXELS,
                        allowVerticalTiling = settings.mode == ReaderMode.VERTICAL,
                        cancelOnNoWaiters = false,
                        mediaAccess = probePage.mediaAccess,
                        retainLease = retainLease,
                    )
                }
                val probed = payload?.let {
                    resolveProbedPageRatio(
                        totalWidth = it.totalWidth,
                        totalHeight = it.totalHeight,
                        currentLearnedRatio = learnedRatio,
                    )
                }
                if (probed != null &&
                    chapterLoadState.generation == thisGeneration &&
                    chapter?.id == loadingChapterId
                ) {
                    // CONSTRAINT: 首图比例探测必须读取 PageBitmapPayload 的整页总宽高，禁止取分片 primary 尺寸导致长条漫比例失真。
                    pageRatios[probe] = probed.fullRatio
                    val nextPlaceholder = probed.placeholderRatioToLearn
                    if (nextPlaceholder != null) {
                        AppLog.i(
                            "Reader",
                            "ratio probe: chapter=$loadingChapterId real=${"%.3f".format(nextPlaceholder)} " +
                                "prev=${"%.3f".format(learnedRatio)} page=$probe/${readyList.size}",
                        )
                        learnedRatio = nextPlaceholder
                        ratioPrefKey?.let { repository.setPrefAsync(it, nextPlaceholder.toString()) }
                    }
                }
                if (payload == null) {
                    snapshotFlow { chapter?.id to chapterLoadState.generation }
                        .first { (curId, curGen) -> curId != loadingChapterId || curGen != thisGeneration }
                }
            } finally {
                retainLease.release()
            }
        }
    }

    fun isCurrentReaderWindowFocused(expected: java.awt.Window?): Boolean {
        val active = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            ?: return false
        if (expected != null && active !== expected && active.owner !== expected) return false
        if (!active.isShowing || !active.isActive) return false
        if (active is java.awt.Frame && (active.extendedState and java.awt.Frame.ICONIFIED) != 0) {
            return false
        }
        return true
    }

    DisposableEffect(sessionTracker, composeWindow) {
        sessionTracker.onWindowFocusChanged(isCurrentReaderWindowFocused(composeWindow))
        val kfm = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val listener = java.beans.PropertyChangeListener { evt ->
            if (evt.propertyName == "activeWindow") {
                sessionTracker.onWindowFocusChanged(isCurrentReaderWindowFocused(composeWindow))
            }
        }
        kfm.addPropertyChangeListener("activeWindow", listener)
        onDispose {
            kfm.removePropertyChangeListener("activeWindow", listener)
            sessionTracker.flush()
        }
    }

    LaunchedEffect(sessionTracker, statsMangaId, chapter?.id) {
        val chId = chapter?.id ?: return@LaunchedEffect
        sessionTracker.onChapterEntered(statsMangaId, chId, currentPage)
    }

    LaunchedEffect(sessionTracker, currentPage) {
        sessionTracker.onPageChanged(currentPage)
    }

    LaunchedEffect(sessionTracker, settings.mode, listState) {
        if (settings.mode != ReaderMode.VERTICAL) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { sessionTracker.onUserInteraction() }
    }

    LaunchedEffect(sessionTracker, composeWindow) {
        while (true) {
            delay(1_000)
            val active = isCurrentReaderWindowFocused(composeWindow)
            sessionTracker.onWindowFocusChanged(active)
            if (active && scrollController.autoScrollEnabled && !scrollController.autoScrollPaused) {
                sessionTracker.onUserInteraction()
            }
            sessionTracker.tick()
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

    // 条漫模式下基于真实视口可见区域（而非仅 firstVisibleItemIndex）实时追踪当前入屏页，
    // 下一页只要进入视口超过 12% 即纳入待译列表，避免必须等上一页完全滚出顶边才启动下一页翻译。
    LaunchedEffect(settings.mode, index, pages.size, streamActive, listState) {
        if (settings.mode != ReaderMode.VERTICAL || pages.isEmpty()) {
            verticalVisiblePages = emptyList()
            return@LaunchedEffect
        }
        snapshotFlow {
            val layout = listState.layoutInfo
            val vpStart = layout.viewportStartOffset
            val vpEnd = layout.viewportEndOffset
            val vpHeight = (vpEnd - vpStart).coerceAtLeast(1)
            val rows = currentStripRows
            val scored = mutableListOf<Pair<Int, Int>>()
            layout.visibleItemsInfo.forEach { info ->
                val visTop = maxOf(info.offset, vpStart)
                val visBottom = minOf(info.offset + info.size, vpEnd)
                val overlap = (visBottom - visTop).coerceAtLeast(0)
                if (overlap <= 0) return@forEach
                val pageIdx = if (rows.isNotEmpty()) {
                    val loc = locateStripRow(rows, info.index)
                    if (loc != null && loc.first == index) loc.second else null
                } else {
                    info.index.takeIf { it in pages.indices }
                }
                if (pageIdx != null && pageIdx in pages.indices) {
                    scored += pageIdx to overlap
                }
            }
            if (scored.isEmpty()) {
                emptyList()
            } else {
                val threshold = (vpHeight * 0.12f).toInt().coerceAtLeast(1)
                val qualified = scored.filter { it.second >= threshold }.map { it.first }.distinct().sorted()
                qualified.ifEmpty { listOf(scored.maxBy { it.second }.first) }
            }
        }.distinctUntilChanged().collect { vis ->
            verticalVisiblePages = vis
        }
    }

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
    LaunchedEffect(streamSessionKey, chapterLoadState.readyGeneration, pages.isNotEmpty(), settings.mode) {
        val localId = target.localMangaId
        if (!chapterLoadState.canPersistProgress(chapter?.id, pages.size)) {
            return@LaunchedEffect
        }
        fun recordForChapter(chIdx: Int, page: Int, chPages: List<PageImage>) {
            val ch = resolvedChapters.getOrNull(chIdx)
            if (!chapterLoadState.canPersistProgress(ch?.id, chPages.size)) return
            val clampedPage = page.coerceIn(0, chPages.lastIndex)
            if (clampedPage != currentPage) {
                sLog("record ch=$chIdx page=$clampedPage (was $currentPage) mode=${settings.mode} firstVisible=${listState.firstVisibleItemIndex}")
            }
            currentPage = clampedPage
            observedMaxPageByChapter[chIdx] = maxOf(observedMaxPageByChapter[chIdx] ?: -1, clampedPage)
            if (ch != null) {
                val reachedTail = clampedPage >= maxOf(0, chPages.size - READ_DONE_TAIL)
                if (localId != null) {
                    repository.saveProgressAsync(
                        ReadingProgress(localId, "$localId#${ch.id}", clampedPage, chPages.size),
                        markChapterRead = reachedTail,
                    )
                }
                if (reachedTail) {
                    sessionTracker.onChapterCompletedNaturally(ch.id)
                }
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
            } else {
                // CONSTRAINT: 切章加载使用非挂起的 requestScrollToItem(restoreTo)，进入条漫采集前须等待至少一帧布局落地，
                // 若续读页大于 0 且首可见项仍停在 0，则主动对齐后再由 snapshotFlow 写库，防止首帧将进度覆写回 0。
                withFrameNanos { }
                if (safe > 0 && listState.firstVisibleItemIndex == 0) {
                    val rowsNow = if (currentAutoNextChapter) currentStripRows else emptyList()
                    val targetItem = if (rowsNow.isNotEmpty()) {
                        rowsNow.indexOfFirst { it is StripFeedRow.Page && it.chapterIndex == index && it.pageIndex == safe }
                            .takeIf { it >= 0 } ?: safe
                    } else {
                        safe
                    }
                    listState.scrollToItem(targetItem)
                    withFrameNanos { }
                }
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
                if (visChIdx != index && visChIdx in resolvedChapters.indices) {
                    val prevIdx = index
                    val prevCh = resolvedChapters.getOrNull(prevIdx)
                    val prevPages = pages
                    val decision = evaluateStripChapterTransition(
                        chunks = currentStripChunks,
                        fromChapterIndex = prevIdx,
                        toChapterIndex = visChIdx,
                        expectedNextChapterIndex = adjacentChapterIndex(resolvedChapters, prevIdx, +1),
                        observedMaxPage = observedMaxPageByChapter[prevIdx],
                        prevPageCount = prevPages.size,
                        tailTolerance = READ_DONE_TAIL,
                    )
                    if (prevCh != null && prevPages.isNotEmpty() && decision.shouldMarkPrevRead) {
                        if (localId != null) {
                            val prevPage = decision.prevProgressPage ?: prevPages.lastIndex
                            repository.saveProgressAsync(
                                ReadingProgress(localId, "$localId#${prevCh.id}", prevPage, prevPages.size),
                                markChapterRead = true,
                            )
                        }
                        sessionTracker.onChapterCompletedNaturally(prevCh.id)
                    }
                    val nextChunk = currentStripChunks.firstOrNull { it.chapterIndex == visChIdx }
                    if (nextChunk != null && nextChunk.pages.isNotEmpty()) {
                        val safeVisPage = visPageIdx.coerceIn(0, nextChunk.pages.lastIndex)
                        pages = nextChunk.pages
                        index = visChIdx
                        currentPage = safeVisPage
                        chapterLoadState = chapterLoadState.switchActiveStripChapter(
                            chapterId = nextChunk.chapter.id,
                            pageCount = nextChunk.pages.size,
                        )
                        observedMaxPageByChapter[visChIdx] = maxOf(
                            observedMaxPageByChapter[visChIdx] ?: -1,
                            safeVisPage,
                        )
                        val reachedTail = safeVisPage >= maxOf(0, nextChunk.pages.size - READ_DONE_TAIL)
                        if (localId != null) {
                            repository.saveProgressAsync(
                                ReadingProgress(localId, "$localId#${nextChunk.chapter.id}", safeVisPage, nextChunk.pages.size),
                                markChapterRead = reachedTail,
                            )
                        }
                        if (reachedTail) {
                            sessionTracker.onChapterCompletedNaturally(nextChunk.chapter.id)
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

    val readerPolicy = remember(target.type, sourcesGeneration) {
        SourceRegistry.capabilitiesOf(target.type).reader
    }
    val visibleOnly = readerPolicy.compactPrefetchOnly
    val imageLoadDelay = if (visibleOnly) VISIBLE_IMAGE_SETTLE_MILLIS else 0L
    var lastPageTurnAtMs by remember { mutableStateOf(0L) }
    var rapidPageTurn by remember { mutableStateOf(false) }
    val isLocalSource = target.type.isLocal
    ReaderPrefetch(
        pages = if (streamActive && streamPages.isNotEmpty()) streamPages else pages,
        mode = settings.mode,
        listState = listState,
        visibleOnly = visibleOnly,
        isLocal = isLocalSource,
        isSelfHosted = target.type.isSelfHosted,
        isQuotaLimited = readerPolicy.quotaLimitedPrefetch,
        maxDecodeSide = READER_DISPLAY_MAX_SIDE,
        maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
        pageKeys = if (streamActive && streamPageKeys.isNotEmpty()) streamPageKeys else null,
        onPageRatioKnown = if (!streamActive && settings.mode != ReaderMode.VERTICAL) {
            { pIdx, realRatio ->
                if (pages.getOrNull(pIdx) != null && realRatio in 0.1f..6.0f) {
                    val prev = pageRatios[pIdx]
                    if (prev == null || abs(prev - realRatio) > 0.005f) {
                        pageRatios[pIdx] = realRatio
                    }
                }
            }
        } else {
            null
        },
    ) { pageIndex }

    LaunchedEffect(streamSessionKey, reloadKey, settings.mode, autoNextChapter, listState, sourcesGeneration) {
        if (settings.mode != ReaderMode.VERTICAL || !autoNextChapter) return@LaunchedEffect
        snapshotFlow {
            val rows = currentStripRows
            val chunks = currentStripChunks
            StripAppendSignal(
                firstVisibleIndex = listState.firstVisibleItemIndex,
                rowCount = rows.size,
                lastChapterIndex = chunks.lastOrNull()?.chapterIndex,
                canScrollForward = listState.canScrollForward,
            )
        }.distinctUntilChanged().collect { (firstVis, rowCount, lastChIdx, canScrollForward) ->
            if (loading || appendingNext || lastChIdx == null || rowCount == 0) return@collect
            val nextIdx = adjacentChapterIndex(resolvedChapters, lastChIdx, +1)
            val nextCh = resolvedChapters.getOrNull(nextIdx) ?: return@collect
            if (appendBlockedChId == nextCh.id) return@collect
            val threshold = readerPolicy.webtoonAppendThreshold
            val remaining = (rowCount - 1) - firstVis
            if (remaining > threshold && canScrollForward) return@collect
            val sessionAtStart = streamSessionKey
            val generationAtStart = chapterLoadState.generation
            fun isAppendGenerationActive(): Boolean =
                sessionAtStart == streamSessionKey &&
                    generationAtStart == chapterLoadState.generation &&
                    currentAutoNextChapter &&
                    settings.mode == ReaderMode.VERTICAL
            appendingNext = true
            try {
                delay(readerPolicy.webtoonAppendDebounceMs)
                if (!isAppendGenerationActive()) return@collect
                val nextPages = try {
                    val localId = target.localMangaId
                    val localKey = if (localId != null) "$localId#${nextCh.id}" else null
                    resolveChapterPagesWithLocalFirst(
                        localKey = localKey,
                        loadLocalPages = { key -> downloadManager.localPages(key) },
                        loadRemotePages = { (currentAdapter ?: Sources.of(target.type))?.pages(nextCh.id).orEmpty() },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is SourceRestrictedException) {
                        chapterToast = e.message ?: "当前源已暂停自动请求"
                    }
                    emptyList()
                }
                if (!isAppendGenerationActive()) return@collect
                if (nextPages.isEmpty()) {
                    appendBlockedChId = nextCh.id
                    return@collect
                }
                val warmCount = readerPolicy.webtoonAppendWarmCount
                // CONSTRAINT: 下一话页表就绪后立即追加可呈现条目，不再等待首图预热完成；
                // 首图预热改为受当前条漫会话作用域控制的低优先级后台任务，避免短章触底卡顿或重开会话。
                if (currentStripChunks.lastOrNull()?.chapterIndex == lastChIdx &&
                    currentStripChunks.none { it.chapterIndex == nextIdx }
                ) {
                    appendStripChunkAndLaunchWarmup(
                        warmScope = this@LaunchedEffect,
                        nextPages = nextPages,
                        warmCount = warmCount,
                        isGenerationActive = ::isAppendGenerationActive,
                        onAppendChunk = {
                            stripChunks = currentStripChunks + StripChapterChunk(nextIdx, nextCh, nextPages)
                            nextPrefetchedChapterId = nextCh.id
                            target.localMangaId?.let { lid ->
                                repository.updateChapterPageCountAsync("$lid#${nextCh.id}", nextPages.size)
                            }
                        },
                        warmPage = { p ->
                            ImageCache.loadTiles(
                                url = p.url,
                                headers = p.requestHeaders(),
                                foreground = false,
                                maxSide = READER_DISPLAY_MAX_SIDE,
                                maxPixels = READER_DISPLAY_MAX_PIXELS,
                                allowVerticalTiling = true,
                                mediaAccess = p.mediaAccess,
                            )
                        },
                    )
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

    var guidedDirectionMode by remember {
        mutableStateOf(GuidedDirectionMode.of(repository.getPref(ReaderSettings.KEY_GUIDED_DIRECTION)))
    }
    var guidedWheelMode by remember {
        mutableStateOf(GuidedWheelMode.of(repository.getPref(ReaderSettings.KEY_GUIDED_WHEEL_MODE)))
    }
    val currentGuidedWheelMode by rememberUpdatedState(guidedWheelMode)
    var guidedDimMask by remember {
        mutableStateOf(repository.getPref(ReaderSettings.KEY_GUIDED_DIM_MASK) != "0")
    }
    var guidedFullPageFirst by remember {
        mutableStateOf(repository.getPref(ReaderSettings.KEY_GUIDED_FULL_PAGE_FIRST) != "0")
    }
    var rightClickAction by remember {
        mutableStateOf(ReaderRightClickAction.of(repository.getPref(ReaderSettings.KEY_RIGHT_CLICK_ACTION)))
    }
    val effectiveGuidedRtl = when (guidedDirectionMode) {
        GuidedDirectionMode.FOLLOW_READER -> settings.direction == ReaderDirection.RTL
        GuidedDirectionMode.RTL -> true
        GuidedDirectionMode.LTR -> false
    }
    // CONSTRAINT: 分镜状态按章节稳定持有单一 MutableState 实例，避免翻页重建状态对象导致滚轮/键盘闭包读到旧页空列表。
    var guidedPanels by remember(index) { mutableStateOf<List<GuidedPanel>>(emptyList()) }
    var guidedPanelsPageIndex by remember(index) { mutableIntStateOf(-1) }
    var guidedPanelIndex by remember(index) { mutableIntStateOf(0) }
    var guidedEnterFromLast by remember(index) { mutableStateOf(false) }
    var guidedEngineLabel by remember(index) { mutableStateOf("") }
    var guidedSuggestedRtl by remember(index) { mutableStateOf<Boolean?>(null) }
    var lastPageWheelStepMs by remember(index) { mutableStateOf(0L) }
    var lastPageWheelForward by remember(index) { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(settings.mode, settings.guidedView, effectiveGuidedRtl, guidedFullPageFirst, pageIndex, pages) {
        if (settings.mode != ReaderMode.SINGLE || !settings.guidedView || pageIndex !in pages.indices) {
            guidedPanels = emptyList()
            guidedPanelsPageIndex = -1
            guidedPanelIndex = 0
            guidedEnterFromLast = false
            guidedEngineLabel = ""
            guidedSuggestedRtl = null
            return@LaunchedEffect
        }
        if (guidedPanelsPageIndex != pageIndex) {
            guidedPanels = emptyList()
            guidedPanelIndex = 0
            guidedSuggestedRtl = null
        }
        val targetPageIdx = pageIndex
        val currentPageObj = pages[targetPageIdx]
        val result = GuidedViewService.detectPanels(currentPageObj, rtl = effectiveGuidedRtl)
        val seq = buildGuidedSequence(result.panels, fullPageFirst = guidedFullPageFirst)
        guidedPanels = seq
        guidedPanelsPageIndex = targetPageIdx
        guidedEngineLabel = result.engine
        guidedSuggestedRtl = result.suggestedRtl
        guidedPanelIndex = if (guidedEnterFromLast) {
            (seq.lastIndex).coerceAtLeast(0)
        } else {
            0
        }
        guidedEnterFromLast = false
        val nextPageObj = pages.getOrNull(targetPageIdx + 1)
        if (nextPageObj != null) {
            launch(Dispatchers.IO) {
                app.gamanga.desktop.core.suspendRunCatching {
                    GuidedViewService.detectPanels(nextPageObj, rtl = effectiveGuidedRtl)
                }
            }
        }
    }

    fun goPrev(stepPanels: Boolean = true, enterLastPanel: Boolean = true) {
        showEndPanel = false
        if (currentSettings.mode == ReaderMode.VERTICAL) {
            if (pages.isEmpty()) return
            scrollController.enqueueWheel(-verticalStepPx)
        } else {
            if (pages.isEmpty()) return
            if (stepPanels && currentSettings.mode == ReaderMode.SINGLE && currentSettings.guidedView &&
                guidedPanelsPageIndex == pageIndex && guidedPanels.size > 1
            ) {
                when (val step = stepGuidedPanel(guidedPanelIndex, guidedPanels.size, forward = false)) {
                    is GuidedStepResult.StayOnPage -> {
                        guidedPanelIndex = step.panelIndex
                        return
                    }
                    is GuidedStepResult.TurnPage -> Unit
                }
            }
            if (spreadChapterEdge(currentSpreads, pageIndex, forward = false) == ChapterEdge.PREV) {
                guidedEnterFromLast = false
                jumpChapter(-1, ChapterEdge.PREV, ChapterJumpReason.EDGE_REACHED)
                return
            }
            val prevPage = stepSpreadStart(currentSpreads, pageIndex, forward = false)
            guidedEnterFromLast = enterLastPanel &&
                prevPage != pageIndex &&
                currentSettings.mode == ReaderMode.SINGLE &&
                currentSettings.guidedView
            pageIndex = prevPage
        }
    }

    fun goNext(stepPanels: Boolean = true) {
        if (currentSettings.mode == ReaderMode.VERTICAL) {
            if (pages.isEmpty()) return
            scrollController.enqueueWheel(verticalStepPx)
        } else {
            if (pages.isEmpty()) return
            if (stepPanels && currentSettings.mode == ReaderMode.SINGLE && currentSettings.guidedView &&
                guidedPanelsPageIndex == pageIndex && guidedPanels.size > 1
            ) {
                when (val step = stepGuidedPanel(guidedPanelIndex, guidedPanels.size, forward = true)) {
                    is GuidedStepResult.StayOnPage -> {
                        guidedPanelIndex = step.panelIndex
                        return
                    }
                    is GuidedStepResult.TurnPage -> Unit
                }
            }
            guidedEnterFromLast = false
            if (spreadChapterEdge(currentSpreads, pageIndex, forward = true) == ChapterEdge.NEXT) {
                jumpChapter(+1, ChapterEdge.NEXT, ChapterJumpReason.EDGE_REACHED)
                return
            }
            showEndPanel = false
            pageIndex = stepSpreadStart(currentSpreads, pageIndex, forward = true)
        }
    }

    fun jumpToPage(targetPage: Int) {
        showEndPanel = false
        guidedEnterFromLast = false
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
        bookmarks.any {
            LibraryRepository.normalizeBookmarkChapterId(mangaPrefKey, it.chapterId) == activeChapterId &&
                it.page == currentPage
        }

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

    fun shiftDoublePageSpread(delta: Int) {
        if (settings.mode != ReaderMode.DOUBLE || pages.isEmpty()) return
        val ratioList = pages.indices.map { i ->
            val p = pages[i]
            if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
        }
        val currentSpreads = planSpreads(ratioList, settings.mode, settings.coverOffset, shiftOdd = spreadShiftOdd)
        val curRange = spreadRangeForPage(currentSpreads, currentPage)
        if (delta < 0 && currentPage == 0 && curRange != null && curRange.first == 0 && curRange.last == 0) {
            chapterToast = "已在首页单页"
            return
        }
        val nextShift = !spreadShiftOdd
        val nextTargetPage = spreadShiftPage(currentPage, pages.size, delta)
        val newSpreads = planSpreads(ratioList, settings.mode, settings.coverOffset, shiftOdd = nextShift)
        val sp = spreadRangeForPage(newSpreads, nextTargetPage) ?: 0..0
        spreadShiftOdd = nextShift
        pageIndex = sp.first
        currentPage = sp.first
        val rangeText = if (sp.first == sp.last) "第 ${sp.first + 1} 页（单页）" else "第 ${sp.first + 1}–${sp.last + 1} 页"
        val dirLabel = if (delta >= 0) "+1 页" else "-1 页"
        chapterToast = "双页偏移 $dirLabel · 当前$rangeText"
    }

    fun resetDoublePageSpread() {
        if (!spreadShiftOdd) return
        spreadShiftOdd = false
        if (settings.mode == ReaderMode.DOUBLE && pages.isNotEmpty()) {
            val ratioList = pages.indices.map { i ->
                val p = pages[i]
                if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else pageRatios[i]
            }
            val newSpreads = planSpreads(ratioList, settings.mode, settings.coverOffset, shiftOdd = false)
            val sp = spreadRangeForPage(newSpreads, currentPage) ?: 0..0
            pageIndex = sp.first
            currentPage = sp.first
            val rangeText = if (sp.first == sp.last) "第 ${sp.first + 1} 页（单页）" else "第 ${sp.first + 1}–${sp.last + 1} 页"
            chapterToast = "双页偏移已复位 · 当前$rangeText"
        }
    }

    fun wheelPageTurn(forward: Boolean, fromWheel: Boolean = false) {
        if (pages.isEmpty()) return
        val now = System.currentTimeMillis()
        val stepPanels = !fromWheel || currentGuidedWheelMode == GuidedWheelMode.STEP_PANEL
        val guidedWheelActive = stepPanels && currentSettings.mode == ReaderMode.SINGLE && currentSettings.guidedView
        // CONSTRAINT: 同向滚轮防抖覆盖普通单页/双页与分镜模式（反向 0ms 放行），
        // 避免高精度超分单帧卡顿造成积压事件或跨页瞬间连发两次滚轮导致连跳两页。
        val debounceMs = if (guidedWheelActive) GUIDED_WHEEL_MIN_INTERVAL_MS else PAGE_WHEEL_MIN_INTERVAL_MS
        if (fromWheel && isPageWheelTurnDebounced(lastPageWheelStepMs, lastPageWheelForward, now, forward, debounceMs)) {
            return
        }
        if (fromWheel) {
            lastPageWheelStepMs = now
            lastPageWheelForward = forward
        }
        rapidPageTurn = now - lastPageTurnAtMs in 1L..130L
        lastPageTurnAtMs = now
        if (guidedWheelActive && guidedPanelsPageIndex == pageIndex && guidedPanels.size > 1) {
            val step = stepGuidedPanel(guidedPanelIndex, guidedPanels.size, forward = forward)
            if (step is GuidedStepResult.StayOnPage) {
                scrollController.edgeAccum = 0f
                guidedPanelIndex = step.panelIndex
                return
            }
        }
        val edge = spreadChapterEdge(currentSpreads, pageIndex, forward)
        if (edge == ChapterEdge.NONE) {
            scrollController.edgeAccum = 0f
            if (forward) {
                goNext(stepPanels = stepPanels)
            } else {
                goPrev(stepPanels = stepPanels, enterLastPanel = stepPanels)
            }
            return
        }
        guidedEnterFromLast = false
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
            when {
                translateRegionSelecting -> {
                    translateRegionSelecting = false
                    focus.requestFocus()
                }
                translateOpen && !translateMinimized && translateActivePopover != null -> {
                    translateActivePopover = null
                    focus.requestFocus()
                }
                translateOpen -> {
                    cancelAiTranslate()
                    translateActivePopover = null
                    translateOpen = false
                    translateMinimized = false
                    focus.requestFocus()
                }
                settingsOpen || chaptersOpen -> {
                    settingsOpen = false
                    chaptersOpen = false
                    focus.requestFocus()
                }
                else -> onClose()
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
                        val horizontalRtl = rtl || (settings.mode == ReaderMode.VERTICAL && rotation.degrees == 90)
                        if (horizontalRtl) goPrev() else goNext()
                    } else {
                        goNext()
                    }
                    return true
                }
                ShortcutAction.PREV_PAGE -> {
                    if (stroke.keyCode == "LEFT" || stroke.keyCode == "RIGHT") {
                        val horizontalRtl = rtl || (settings.mode == ReaderMode.VERTICAL && rotation.degrees == 90)
                        if (horizontalRtl) goNext() else goPrev()
                    } else {
                        goPrev()
                    }
                    return true
                }
                ShortcutAction.NEXT_CHAPTER -> {
                    if (nextChapterIdx >= 0) jumpChapter(+1, ChapterEdge.NEXT)
                    return true
                }
                ShortcutAction.PREV_CHAPTER -> {
                    if (prevChapterIdx >= 0) jumpChapter(-1, ChapterEdge.PREV)
                    return true
                }
                ShortcutAction.SPREAD_SHIFT_PREV -> {
                    if (settings.mode == ReaderMode.DOUBLE) {
                        shiftDoublePageSpread(-1)
                        return true
                    }
                    return false
                }
                ShortcutAction.SPREAD_SHIFT_NEXT -> {
                    if (settings.mode == ReaderMode.DOUBLE) {
                        shiftDoublePageSpread(+1)
                        return true
                    }
                    return false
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
                ShortcutAction.ROTATE_CW -> {
                    updateRotation(rotation.rotateClockwise(), showToast = true)
                    return true
                }
                ShortcutAction.ROTATE_CCW -> {
                    updateRotation(rotation.rotateCounterClockwise(), showToast = true)
                    return true
                }
                ShortcutAction.AI_TRANSLATE -> {
                    settingsOpen = false
                    chaptersOpen = false
                    if (translateOpen && translateMinimized) {
                        translateMinimized = false
                    } else {
                        translateOpen = !translateOpen
                        if (!translateOpen) {
                            translateActivePopover = null
                            translateMinimized = false
                            translateRegionSelecting = false
                            cancelAiTranslate()
                        }
                    }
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
            lastZoomAnchor = null
            lastZoomInputKind = app.gamanga.desktop.ui.reader.ReaderZoomInputKind.STEP
            updateSettings(zoomBy(settings, +ReaderSettings.ZOOM_STEP))
            return true
        }
        val isZoomOut = rawAwtCode == java.awt.event.KeyEvent.VK_MINUS ||
            rawAwtCode == java.awt.event.KeyEvent.VK_SUBTRACT ||
            rawComposeKey == Key.Minus
        if (isZoomOut) {
            lastZoomAnchor = null
            lastZoomInputKind = app.gamanga.desktop.ui.reader.ReaderZoomInputKind.STEP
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

    val lastPointerActivityNs = remember { longArrayOf(System.nanoTime()) }
    var cursorHidden by remember { mutableStateOf(false) }
    val pointerOverlayOpen = chromeVisible || settingsOpen || chaptersOpen || translateOpen || detail.selected != null || showEndPanel || pageEditing
    LaunchedEffect(pointerOverlayOpen, pages.isNotEmpty(), error) {
        if (pointerOverlayOpen || pages.isEmpty() || error != null) {
            cursorHidden = false
            return@LaunchedEffect
        }
        lastPointerActivityNs[0] = System.nanoTime()
        while (true) {
            val idleMs = ((System.nanoTime() - lastPointerActivityNs[0]) / 1_000_000L).coerceAtLeast(0L)
            if (shouldHideReaderCursor(
                    idleMillis = idleMs,
                    hasPages = true,
                    hasError = false,
                    overlayOpen = false,
                )
            ) {
                cursorHidden = true
                delay(READER_CURSOR_IDLE_MS)
            } else {
                val remaining = (READER_CURSOR_IDLE_MS - idleMs).coerceAtLeast(100L)
                delay(remaining)
            }
        }
    }
    LaunchedEffect(composeWindow, cursorHidden) {
        val w = composeWindow ?: return@LaunchedEffect
        w.cursor = if (cursorHidden) READER_HIDDEN_CURSOR else java.awt.Cursor.getDefaultCursor()
    }
    DisposableEffect(composeWindow) {
        val w = composeWindow
        onDispose {
            if (w != null) {
                w.cursor = java.awt.Cursor.getDefaultCursor()
            }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .then(
                if (cursorHidden) {
                    Modifier.pointerHoverIcon(PointerIcon(READER_HIDDEN_CURSOR), overrideDescendants = true)
                } else {
                    Modifier
                },
            )
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        lastPointerActivityNs[0] = System.nanoTime()
                        if (cursorHidden) cursorHidden = false
                    }
                }
            }
            .onGloballyPositioned { coords ->
                readerRootOrigin = coords.positionInRoot()
                readerViewportSize = coords.size
            }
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
        val reduceMotion = LocalReduceMotion.current
        ReaderViewportMotion(
            visible = chromeVisible,
            reducedMotion = reduceMotion,
            modifier = Modifier
                .fillMaxSize()
                .background(Color(visual.bgPreset.argb)),
            toolbar = {
                val rangeLabel = if (settings.mode == ReaderMode.DOUBLE && pages.isNotEmpty()) {
                    val sp = spreadRangeForPage(spreads, pageIndex) ?: 0..0
                    if (sp.first == sp.last) "${sp.first + 1}/${pages.size} · 单页"
                    else "${sp.first + 1}–${sp.last + 1}/${pages.size}"
                } else {
                    null
                }
                val (groupIndex, groupTotal) = groupedChapterPosition(resolvedChapters, index)
                ReaderBar(
                    title = target.title,
                    chapterName = chapter?.let {
                        if (target.type.isLocal) formatLocalChapterDisplayName(it.name) else it.name
                    } ?: "-",
                    index = groupIndex,
                    total = groupTotal,
                    page = currentPage,
                    pageCount = pages.size,
                    onJumpPage = { n -> jumpToPage(n - 1) },
                    onBrowser = onOpenBrowser,
                    onClose = onClose,
                    onDoubleClickDrag = ::toggleFullscreen,
                    coverUrl = barCoverUrl,
                    coverMediaAccess = CoverCache.mediaAccessFor(barCoverUrl, target.type),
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
                    chromeVisible = chromeVisible,
                    onPageEditingChanged = { pageEditing = it },
                    showBrowser = !target.type.isLocal &&
                        app.gamanga.desktop.source.browserUrl(target.type, target.sourceMangaId) != null,
                    onCopyWebDavAddress = if (
                        target.type.isLocal &&
                        app.gamanga.desktop.source.WebDavLibrarySource.isWebDavMangaId(target.sourceMangaId)
                    ) {
                        {
                            val addr = app.gamanga.desktop.source.WebDavLibrarySource
                                .displayAddressForManga(target.sourceMangaId)
                            if (addr.isNullOrBlank()) {
                                chapterToast = "未找到 WebDAV 挂载配置"
                            } else {
                                runCatching {
                                    java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                        java.awt.datatransfer.StringSelection(addr),
                                        null,
                                    )
                                }.fold(
                                    onSuccess = { chapterToast = "已复制 WebDAV 地址" },
                                    onFailure = { chapterToast = "复制 WebDAV 地址失败" },
                                )
                            }
                        }
                    } else {
                        null
                    },
                    onOpenLocalFolder = if (
                        target.type.isLocal &&
                        !app.gamanga.desktop.source.WebDavLibrarySource.isWebDavMangaId(target.sourceMangaId) &&
                        !app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(target.sourceMangaId)
                    ) {
                        {
                            scope.launch {
                                val resolved = withContext(Dispatchers.IO) {
                                    LocalMangaSource.decodePathId(target.sourceMangaId)
                                        ?.toAbsolutePath()
                                        ?.normalize()
                                }
                                if (resolved == null) {
                                    chapterToast = "未找到本地漫画路径"
                                    return@launch
                                }
                                val result = withContext(Dispatchers.IO) {
                                    val isDir = java.nio.file.Files.isDirectory(resolved)
                                    val isFile = java.nio.file.Files.isRegularFile(resolved)
                                    if (!java.nio.file.Files.exists(resolved) || (!isDir && !isFile)) {
                                        0
                                    } else {
                                        runCatching {
                                            val abs = resolved.toString()
                                            if (app.gamanga.desktop.core.Win32FfmInterop.isWindows()) {
                                                // CONSTRAINT: Windows explorer.exe /select, 必须与路径拆成独立参数，
                                                // 否则路径含空格时会被整体加引号导致打开默认文档目录；含逗号的路径会导致 /select, 解析截断，回退打开父目录。
                                                when {
                                                    isDir -> ProcessBuilder("explorer.exe", abs).start()
                                                    !abs.contains(',') -> ProcessBuilder("explorer.exe", "/select,", abs).start()
                                                    else -> ProcessBuilder("explorer.exe", (resolved.parent ?: resolved).toString()).start()
                                                }
                                            } else {
                                                val targetDir = if (isDir) resolved.toFile() else (resolved.parent ?: resolved).toFile()
                                                java.awt.Desktop.getDesktop().open(targetDir)
                                            }
                                            1
                                        }.onFailure { err ->
                                            AppLog.w("Reader", "打开本地文件夹失败：${err.message}")
                                        }.getOrDefault(2)
                                    }
                                }
                                when (result) {
                                    0 -> chapterToast = "本地目录或文件不存在"
                                    2 -> chapterToast = "无法打开本地文件夹"
                                }
                            }
                        }
                    } else {
                        null
                    },
                )
            },
            progress = {
                if (loading) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(Tokens.ReaderChrome.LoadingHeight),
                        color = Tokens.Color.Indicator,
                        trackColor = Tokens.Color.BgSunken,
                    )
                }
            },
        ) {
            // CONSTRAINT: 滚轮与 Ctrl+滚轮缩放监听必须挂在 ReaderViewportMotion 的内容视口 Box 上，
            // 使 change.position 与单页/双页/条漫的 viewport 坐标系完全对齐，避免顶栏显示时锚点纵向偏移。
            Box(
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .readerWheelInput(
                        controller = scrollController,
                        mode = currentSettings.mode,
                        pagesCount = if (streamActive && stripRows.isNotEmpty()) stripRows.size else pages.size,
                        horizontalAxis = rotation.degrees == 90 || rotation.degrees == 270,
                        reverseHorizontal = rotation.degrees == 90,
                        onZoomStep = {
                            zoomDeltas.trySend(
                                ZoomDeltaEvent(it, null, app.gamanga.desktop.ui.reader.ReaderZoomInputKind.WHEEL),
                            )
                        },
                        onZoomStepAt = { delta, anchor ->
                            zoomDeltas.trySend(
                                ZoomDeltaEvent(delta, anchor, app.gamanga.desktop.ui.reader.ReaderZoomInputKind.WHEEL),
                            )
                        },
                        onPageWheel = { forward -> wheelPageTurn(forward, fromWheel = true) },
                    )
            ) {
                ReaderMagnifierHost(
                    enabled = pages.isNotEmpty() && error == null && detail.selected == null && !settingsOpen && !chaptersOpen,
                    action = rightClickAction,
                    onDragZoomStart = {
                        if (latestSettings.mode != ReaderMode.VERTICAL && !latestSettings.guidedView) {
                            liveZoomState.beginDragZoom(latestSettings.zoom)
                        }
                    },
                    onDragZoomStepAt = { delta, anchor ->
                        if (latestSettings.mode == ReaderMode.VERTICAL || latestSettings.guidedView) {
                            commitLiveDragZoomIfActive()
                            zoomDeltas.trySend(
                                ZoomDeltaEvent(delta, anchor, app.gamanga.desktop.ui.reader.ReaderZoomInputKind.DRAG),
                            )
                        } else if (liveZoomState.isDragZooming) {
                            liveZoomState.applyDragZoomDelta(delta, anchor)
                        } else {
                            zoomDeltas.trySend(
                                ZoomDeltaEvent(delta, anchor, app.gamanga.desktop.ui.reader.ReaderZoomInputKind.DRAG),
                            )
                        }
                    },
                    onDragZoomEnd = {
                        commitLiveDragZoomIfActive()
                    },
                    backdropColor = Color(visual.bgPreset.argb),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        val isLightBg = visual.bgPreset.isLight
                        val lightPaper = GamangaPalettes.SkyBlueLight
                        val primaryInk = if (isLightBg) lightPaper.textPrimary else Tokens.Color.ReaderText
                        val secondaryInk = if (isLightBg) lightPaper.textSecondary else Tokens.Color.ReaderTextSecondary
                        val softInk = if (isLightBg) lightPaper.textSecondary else Tokens.Color.ReaderTextSoft
                        val errorInk = if (isLightBg) Tokens.Color.Danger else Tokens.Color.ReaderError
                        val dividerColor = if (isLightBg) lightPaper.borderHairline else Tokens.Color.ReaderPanelBorder
                        when {
                    error != null -> Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("取图失败", color = errorInk, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(6.dp))
                        Text(error!!, color = softInk, fontSize = 13.sp)
                        val isChallengeError = app.gamanga.desktop.source.isBrowserChallengeError(error)
                        val isQuotaError = error!!.contains("quota", ignoreCase = true)
                        val canOpenChallengeBrowser = !target.type.isLocal &&
                            app.gamanga.desktop.source.browserUrl(target.type, target.sourceMangaId) != null
                        if (isChallengeError && canOpenChallengeBrowser) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "检测到站点人机验证或反爬盾：先点击「在浏览器中过盾」完成验证并关闭，再点「重试」即可自动复用会话。",
                                color = secondaryInk,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(420.dp),
                            )
                        }
                        if (isQuotaError) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "当前来源今日图片额度已用完，请登录后重试或稍后再试。",
                                color = secondaryInk,
                                fontSize = 12.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(420.dp),
                            )
                        }
                        if (!isChallengeError && !isQuotaError && error!!.contains("HTTP 404")) {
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
                        val actionBtnColors = ButtonDefaults.buttonColors(
                            containerColor = Tokens.Color.Accent,
                            contentColor = Tokens.Color.OnAccent,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { reloadKey++ }, colors = actionBtnColors) { Text("重试") }
                            if (onOpenLogin != null && isQuotaError) {
                                Button(onClick = onOpenLogin, colors = actionBtnColors) { Text("登录提额度") }
                            }
                            if (canOpenChallengeBrowser) {
                                Button(onClick = onOpenBrowser, colors = actionBtnColors) {
                                    Text(if (isChallengeError) "在浏览器中过盾" else "用浏览器查看")
                                }
                            }
                        }
                    }

                    pages.isEmpty() && !loading -> Text(
                        "该话没有图片",
                        color = softInk,
                        modifier = Modifier.align(Alignment.Center),
                    )

                    settings.mode == ReaderMode.VERTICAL -> BoxWithConstraints(Modifier.fillMaxSize()) {
                        val quarterTurn = rotation.degrees == 90 || rotation.degrees == 270
                        val reverseHorizontal = rotation.degrees == 90
                        val viewportExtentPx = with(LocalDensity.current) {
                            (if (quarterTurn) maxWidth else maxHeight).toPx()
                        }
                        val tapScrollStepPx = (viewportExtentPx * 0.85f).coerceAtLeast(WHEEL_SCROLL_PX_PER_LINE * 1.5f)
                        verticalStepPx = tapScrollStepPx
                        // CONSTRAINT: 列宽与 item 占位高度必须共用同一比例（含 learnedRatio）；
                        // 旋转 90°/270° 时改为横向 LazyRow 铺满视口高度（如同显示器物理横转 90°），鼠标可左右拖拽/滚轮滑览。
                        val ratio = pages.firstOrNull()
                            ?.takeIf { it.width > 0 && it.height > 0 }
                            ?.let { it.width.toFloat() / it.height }
                            ?: learnedRatio.takeIf { it > 0f }
                            ?: 0.7f
                        // CONSTRAINT: 条漫缩放以 20ms (~50 FPS) 节流指数插值驱动，并在协程步进内补偿主/副轴滚动；
                        // 避免高刷屏 144~240Hz Animatable 逐帧触发布局重排与 Mitchell 双三次大图重绘，同时严禁在 SideEffect 中调用
                        // LazyListState.dispatchRawDelta，防止 applyChanges 期间 SubcomposeLayout 重入组合崩溃。
                        val reduceMotionVertical = LocalReduceMotion.current
                        val verticalZoomState = remember { mutableFloatStateOf(settings.zoom) }
                        val displayVerticalZoom = verticalZoomState.floatValue
                        val fitWidth = fitHeightColumnWidth(maxWidth.value, maxHeight.value, ratio)
                        val targetWidth = (fitWidth * displayVerticalZoom).dp
                        val targetHeight = (maxHeight.value * displayVerticalZoom).dp
                        val crossScroll = rememberScrollState()
                        val density = LocalDensity.current
                        val viewportWpx = with(density) { maxWidth.toPx() }
                        val viewportHpx = with(density) { maxHeight.toPx() }
                        val fitWidthPx = with(density) { fitWidth.dp.toPx() }
                        val needsCrossScroll = if (quarterTurn) targetHeight > maxHeight else targetWidth > maxWidth
                        var crossScrollCentered by remember { mutableStateOf(false) }
                        var pendingCrossTarget by remember { mutableStateOf<Int?>(null) }
                        val verticalZoomSync = remember {
                            app.gamanga.desktop.ui.reader.VerticalZoomSyncState(displayVerticalZoom)
                        }
                        val latestQuarterTurn by rememberUpdatedState(quarterTurn)
                        val latestReverseHorizontal by rememberUpdatedState(reverseHorizontal)
                        val latestViewportWpx by rememberUpdatedState(viewportWpx)
                        val latestViewportHpx by rememberUpdatedState(viewportHpx)
                        val latestFitWidthPx by rememberUpdatedState(fitWidthPx)
                        val latestZoomAnchor by rememberUpdatedState(lastZoomAnchor)
                        val latestZoomInputKind by rememberUpdatedState(lastZoomInputKind)
                        fun applyVerticalZoomScroll(newZoom: Float) {
                            val oldZoom = verticalZoomSync.prevZoom
                            if (oldZoom > 0f && abs(newZoom - oldZoom) > 0.0005f) {
                                val qt = latestQuarterTurn
                                val anchor = latestZoomAnchor
                                val mainCursor = if (anchor != null) {
                                    if (qt) {
                                        if (latestReverseHorizontal) latestViewportWpx - anchor.x else anchor.x
                                    } else {
                                        anchor.y
                                    }
                                } else {
                                    (if (qt) latestViewportWpx else latestViewportHpx) / 2f
                                }
                                val mainDelta = verticalZoomSync.computeMainDelta(
                                    firstVisibleOffset = listState.firstVisibleItemScrollOffset,
                                    mainCursor = mainCursor,
                                    newZoom = newZoom,
                                )
                                verticalZoomSync.prevZoom = newZoom
                                if (abs(mainDelta) > 0.05f) {
                                    val consumed = listState.dispatchRawDelta(mainDelta)
                                    verticalZoomSync.recordMainConsumed(mainDelta, consumed)
                                }
                                val crossViewport = if (qt) latestViewportHpx else latestViewportWpx
                                val crossBase = if (qt) latestViewportHpx else latestFitWidthPx
                                val crossCursor = anchor?.let { if (qt) it.y else it.x } ?: (crossViewport / 2f)
                                val desiredCross = verticalZoomSync.computeCrossTarget(
                                    newZoom = newZoom,
                                    oldZoom = oldZoom,
                                    crossBase = crossBase,
                                    crossViewport = crossViewport,
                                    currentCrossScroll = crossScroll.value,
                                    pendingCrossTarget = pendingCrossTarget,
                                    crossCursor = crossCursor,
                                )
                                if (desiredCross != null) {
                                    crossScrollCentered = true
                                    val crossDelta = desiredCross - crossScroll.value
                                    if (crossScroll.maxValue > 0) {
                                        pendingCrossTarget = null
                                        if (abs(crossDelta) > 0.05f) {
                                            crossScroll.dispatchRawDelta(crossDelta)
                                        }
                                        verticalZoomSync.recordCrossScrollObserved(crossScroll.value)
                                    } else {
                                        pendingCrossTarget = kotlin.math.round(desiredCross).toInt()
                                    }
                                } else {
                                    pendingCrossTarget = null
                                }
                            } else {
                                verticalZoomSync.prevZoom = newZoom
                                verticalZoomSync.recordCrossScrollObserved(crossScroll.value)
                            }
                        }
                        val lastQuarterTurn = remember { booleanArrayOf(quarterTurn) }
                        LaunchedEffect(quarterTurn, settings.zoom, reduceMotionVertical) {
                            val target = settings.zoom
                            if (lastQuarterTurn[0] != quarterTurn) {
                                scrollController.interruptMotion()
                                crossScroll.scrollTo(0)
                                crossScrollCentered = false
                                pendingCrossTarget = null
                                verticalZoomState.floatValue = target
                                verticalZoomSync.reset(target, 0)
                                lastQuarterTurn[0] = quarterTurn
                                return@LaunchedEffect
                            }
                            if (reduceMotionVertical || latestZoomInputKind == app.gamanga.desktop.ui.reader.ReaderZoomInputKind.DRAG) {
                                verticalZoomState.floatValue = target
                                applyVerticalZoomScroll(target)
                            } else if (abs(verticalZoomState.floatValue - target) > 0.001f) {
                                val tau = when (latestZoomInputKind) {
                                    app.gamanga.desktop.ui.reader.ReaderZoomInputKind.WHEEL -> 0.048f
                                    else -> 0.036f
                                }
                                var lastNanos = System.nanoTime()
                                while (abs(verticalZoomState.floatValue - target) > 0.001f) {
                                    delay(PACED_ANIMATION_FRAME_MS)
                                    val now = System.nanoTime()
                                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0.004f, 0.064f)
                                    lastNanos = now
                                    val cur = verticalZoomState.floatValue
                                    val alpha = 1f - kotlin.math.exp(-dt / tau)
                                    val next = cur + (target - cur) * alpha
                                    val snapped = if (abs(target - next) <= 0.001f) target else next
                                    verticalZoomState.floatValue = snapped
                                    applyVerticalZoomScroll(snapped)
                                    if (snapped == target) break
                                }
                            } else {
                                verticalZoomSync.prevZoom = verticalZoomState.floatValue
                                verticalZoomSync.recordCrossScrollObserved(crossScroll.value)
                            }
                        }
                        LaunchedEffect(needsCrossScroll, crossScroll.maxValue, pendingCrossTarget) {
                            if (!needsCrossScroll) {
                                crossScrollCentered = false
                                pendingCrossTarget = null
                                if (crossScroll.value != 0) crossScroll.scrollTo(0)
                            } else if (crossScroll.maxValue > 0) {
                                val target = pendingCrossTarget
                                if (target != null) {
                                    crossScroll.scrollTo(target.coerceIn(0, crossScroll.maxValue))
                                    pendingCrossTarget = null
                                    crossScrollCentered = true
                                } else if (!crossScrollCentered) {
                                    crossScroll.scrollTo(crossScroll.maxValue / 2)
                                    crossScrollCentered = true
                                }
                            }
                        }
                        val stripContent: LazyListScope.() -> Unit = {
                            val pageModifier = if (quarterTurn) Modifier.fillMaxHeight() else Modifier.fillMaxWidth()
                            if (streamActive && stripRows.isNotEmpty()) {
                                itemsIndexed(stripRows, key = { _, row -> row.key }) { _, row ->
                                    when (row) {
                                        is StripFeedRow.Divider -> if (quarterTurn) {
                                            Row(
                                                Modifier
                                                    .fillMaxHeight()
                                                    .width(180.dp)
                                                    .padding(horizontal = 20.dp, vertical = 24.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            ) {
                                                VerticalDivider(color = dividerColor)
                                                Text(
                                                    text = "${row.prevChapterName ?: "上一话"} 已读完\n接下来：${row.chapterName}",
                                                    color = primaryInk,
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    textAlign = TextAlign.Center,
                                                    modifier = Modifier.weight(1f),
                                                )
                                                VerticalDivider(color = dividerColor)
                                            }
                                        } else {
                                            Column(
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
                                        }
                                        is StripFeedRow.Page -> {
                                            val itemRatio = when {
                                                row.page.width > 0 && row.page.height > 0 -> row.page.width.toFloat() / row.page.height
                                                learnedRatio > 0f -> learnedRatio
                                                else -> 0.7f
                                            }
                                            // CONSTRAINT: Windows Skiko Direct3D 下 mipmap (Medium) 在连续平移时易闪烁彩色块，而 2×2 双线性 (Low)
                                            // 在非整数缩放漫画网点与细线滚动时易出现空间混叠闪烁；采用 FilterQuality.High (Mitchell 双三次) 兼顾无闪烁与平滑清晰。
                                            Box(pageModifier) {
                                                RemoteImage(
                                                    url = row.page.url,
                                                    contentDescription = "第 ${row.pageIndex + 1} 页",
                                                    modifier = pageModifier
                                                        .onGloballyPositioned { coords ->
                                                            if (row.chapterIndex == index) {
                                                                pageBoundsInRoot[row.pageIndex] = pageCoordinateBoundsOf(coords)
                                                            }
                                                        },
                                                    contentScale = ContentScale.FillWidth,
                                                    filterQuality = FilterQuality.High,
                                                    headers = row.page.requestHeaders(),
                                                    dynamicRatio = true,
                                                    fallbackRatio = itemRatio,
                                                    allowVerticalTiling = true,
                                                    maxDecodeSide = READER_DISPLAY_MAX_SIDE,
                                                    maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
                                                    loadEnabled = readerPageVisible(listState, row.key),
                                                    loadDelayMillis = imageLoadDelay,
                                                    deferWhileFastScrolling = if (visibleOnly || isLocalSource) null else { { scrollController.isFastScrolling } },
                                                    isFastScrolling = { scrollController.isFastScrolling },
                                                    colorFilter = activeColorFilter,
                                                    cropSettings = crop,
                                                    rotationDegrees = rotation.degrees,
                                                    upscaleModel = activeUpscaleModel,
                                                    upscaleGpu = upscaleSettings.gpuAcceleration,
                                                    upscaleRevision = upscaleRevision,
                                                    antiMoireMode = currentSettings.antiMoireMode,
                                                    mediaAccess = row.page.mediaAccess,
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
                                                val stripItems = if (row.chapterIndex == index) chapterTranslations[row.pageIndex]?.items else null
                                                if (translateOverlayOnPage && !stripItems.isNullOrEmpty()) {
                                                    val effectiveCrop = if (crop.mode == CropMode.MANUAL) {
                                                        crop.manualCropRect() ?: CropRect.FULL
                                                    } else {
                                                        CropRect.FULL
                                                    }
                                                    PageBubbleOverlay(
                                                        items = stripItems,
                                                        textDirection = aiSettings.textDirection,
                                                        targetLang = aiSettings.targetLang,
                                                        crop = effectiveCrop,
                                                        rotationDegrees = rotation.degrees,
                                                        pageKey = row.chapterIndex to row.pageIndex,
                                                        modifier = Modifier.matchParentSize(),
                                                    )
                                                }
                                            }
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
                                    Box(pageModifier) {
                                        RemoteImage(
                                            url = page.url,
                                            contentDescription = "第 ${i + 1} 页",
                                            modifier = pageModifier
                                                .onGloballyPositioned { coords ->
                                                    pageBoundsInRoot[i] = pageCoordinateBoundsOf(coords)
                                                },
                                            contentScale = ContentScale.FillWidth,
                                            filterQuality = FilterQuality.High,
                                            headers = page.requestHeaders(),
                                            dynamicRatio = true,
                                            fallbackRatio = itemRatio,
                                            allowVerticalTiling = true,
                                            maxDecodeSide = READER_DISPLAY_MAX_SIDE,
                                            maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
                                            loadEnabled = readerPageVisible(listState, i, page.url),
                                            loadDelayMillis = imageLoadDelay,
                                            deferWhileFastScrolling = if (visibleOnly || isLocalSource) null else { { scrollController.isFastScrolling } },
                                            isFastScrolling = { scrollController.isFastScrolling },
                                            colorFilter = activeColorFilter,
                                            cropSettings = crop,
                                            rotationDegrees = rotation.degrees,
                                            upscaleModel = activeUpscaleModel,
                                            upscaleGpu = upscaleSettings.gpuAcceleration,
                                            upscaleRevision = upscaleRevision,
                                            antiMoireMode = currentSettings.antiMoireMode,
                                            mediaAccess = page.mediaAccess,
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
                                        val vertItems = chapterTranslations[i]?.items
                                        if (translateOverlayOnPage && !vertItems.isNullOrEmpty()) {
                                            val effectiveCrop = if (crop.mode == CropMode.MANUAL) {
                                                crop.manualCropRect() ?: CropRect.FULL
                                            } else {
                                                CropRect.FULL
                                            }
                                            PageBubbleOverlay(
                                                items = vertItems,
                                                textDirection = aiSettings.textDirection,
                                                targetLang = aiSettings.targetLang,
                                                crop = effectiveCrop,
                                                rotationDegrees = rotation.degrees,
                                                pageKey = i,
                                                modifier = Modifier.matchParentSize(),
                                            )
                                        }
                                    }
                                }
                            }
                            val tailChapterIdx = stripChunks.lastOrNull()?.chapterIndex ?: index
                            val tailNextIdx = adjacentChapterIndex(resolvedChapters, tailChapterIdx, +1)
                            val tailNextCh = if (tailNextIdx >= 0) resolvedChapters.getOrNull(tailNextIdx) else null
                            val tailUnit = if (resolvedChapters.getOrNull(tailChapterIdx)?.kind == ChapterKind.VOLUME) "卷" else "话"
                            if (pages.isNotEmpty() && (!streamActive || appendingNext || tailNextCh == null || appendBlockedChId == tailNextCh.id)) {
                                item(key = "chapter-footer") {
                                    Column(
                                        (if (quarterTurn) Modifier.fillMaxHeight().width(240.dp) else Modifier.fillMaxWidth())
                                            .padding(horizontal = 24.dp, vertical = 28.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                                    ) {
                                        if (!quarterTurn) {
                                            HorizontalDivider(color = dividerColor)
                                            Spacer(Modifier.height(6.dp))
                                        }
                                        when {
                                            tailNextCh != null && streamActive && appendingNext -> {
                                                Text(
                                                    text = "正在加载下一$tailUnit：${tailNextCh.name}…",
                                                    color = secondaryInk,
                                                    fontSize = 13.sp,
                                                    textAlign = TextAlign.Center,
                                                )
                                            }
                                            tailNextCh != null -> {
                                                Text(
                                                    text = "本${tailUnit}已读完 · 下一$tailUnit：${tailNextCh.name}",
                                                    color = primaryInk,
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    textAlign = TextAlign.Center,
                                                )
                                                val statusText = if (streamActive) {
                                                    "下一${tailUnit}加载未完成，可点击下方按钮手动切换"
                                                } else {
                                                    "已关闭自动衔接，点击按钮或继续滚动进入"
                                                }
                                                Text(
                                                    text = statusText,
                                                    color = secondaryInk,
                                                    fontSize = 12.sp,
                                                    textAlign = TextAlign.Center,
                                                )
                                                Spacer(Modifier.height(2.dp))
                                                Button(onClick = { jumpChapter(+1, ChapterEdge.NEXT, ChapterJumpReason.EDGE_REACHED) }) {
                                                    Text("进入下一$tailUnit")
                                                }
                                            }
                                            else -> {
                                                Text(
                                                    text = "已读完 · 已是最后一$tailUnit",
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
                        // CONSTRAINT: 手势监听必须挂在 crossScroll 外层的静止视口坐标系上，且禁用内置滚动识别器；
                        // 否则 crossScroll 滚动会反向偏移手势节点局部坐标，造成放大后拖动闪烁与回弹。
                        Box(
                            Modifier
                                .fillMaxSize()
                                .then(if (needsCrossScroll || quarterTurn) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                                .readerVerticalDragAndTap(
                                    controller = scrollController,
                                    hScroll = crossScroll,
                                    needsHScroll = needsCrossScroll,
                                    horizontalAxis = quarterTurn,
                                    reverseHorizontal = reverseHorizontal,
                                    onTapPrev = {
                                        scrollController.enqueueWheel(if (quarterTurn && reverseHorizontal) tapScrollStepPx else -tapScrollStepPx)
                                    },
                                    onTapNext = {
                                        scrollController.enqueueWheel(if (quarterTurn && reverseHorizontal) -tapScrollStepPx else tapScrollStepPx)
                                    },
                                    onTapCenter = ::handleCenterTap,
                                    onDragStartLog = { downPos ->
                                        sLog(
                                            "drag START pos0=%.0f horiz=%b rev=%b idx=%d/%d off=%d canBack=%b canFwd=%b ratio=%.3f".format(
                                                downPos,
                                                quarterTurn,
                                                reverseHorizontal,
                                                listState.firstVisibleItemIndex,
                                                pages.size,
                                                listState.firstVisibleItemScrollOffset,
                                                listState.canScrollBackward,
                                                listState.canScrollForward,
                                                learnedRatio,
                                            )
                                        )
                                    },
                                )
                                // CONSTRAINT: 始终保持副轴 Scroll 修饰符挂载（未超出视口时 maxValue == 0 自动居中无开销），
                                // 避免跨满屏临界点动态增删修饰符导致首帧重置到左侧 scroll=0 产生抽离跳变。
                                .then(
                                    if (quarterTurn) Modifier.verticalScroll(crossScroll, enabled = false)
                                    else Modifier.horizontalScroll(crossScroll, enabled = false)
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (quarterTurn) {
                                LazyRow(
                                    state = listState,
                                    reverseLayout = reverseHorizontal,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(targetHeight),
                                    verticalAlignment = Alignment.CenterVertically,
                                    content = stripContent,
                                )
                            } else {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier
                                        .width(targetWidth)
                                        .fillMaxHeight(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    content = stripContent,
                                )
                            }
                        }
                    }

                    else -> {
                        val activeSpread = spreadRangeForPage(spreads, pageIndex) ?: 0..0
                        val activeSpreadTranslations by remember(index, activeSpread) {
                            derivedStateOf {
                                buildMap {
                                    for (p in activeSpread) {
                                        chapterTranslations[p]?.items?.let { put(p, it) }
                                    }
                                }
                            }
                        }
                        PageSpread(
                            pages = pages,
                            startIndex = activeSpread.first,
                            count = activeSpread.last - activeSpread.first + 1,
                            rtl = settings.direction == ReaderDirection.RTL,
                            zoom = settings.zoom,
                            zoomAnchor = lastZoomAnchor,
                            zoomAnchorSeq = lastZoomAnchorSeq,
                            zoomInputKind = lastZoomInputKind,
                            liveZoomState = liveZoomState,
                            doublePageGapDp = settings.doublePageGapDp,
                            loadDelayMillis = if (visibleOnly) imageLoadDelay else if (rapidPageTurn) 45L else 0L,
                            knownRatios = pageRatios,
                            colorFilter = activeColorFilter,
                            cropSettings = crop,
                            rotationDegrees = rotation.degrees,
                            upscaleModel = activeUpscaleModel,
                            upscaleGpu = upscaleSettings.gpuAcceleration,
                            upscaleRevision = upscaleRevision,
                            antiMoireMode = settings.antiMoireMode,
                            guidedPanel = if (settings.mode == ReaderMode.SINGLE && settings.guidedView && guidedPanelsPageIndex == pageIndex) {
                                guidedPanels.getOrNull(guidedPanelIndex)
                            } else {
                                null
                            },
                            guidedDimMask = guidedDimMask,
                            onPageBoundsChanged = { pIdx, rect ->
                                pageBoundsInRoot[pIdx] = rect
                            },
                            pageTranslations = activeSpreadTranslations,
                            showTranslationOverlay = translateOverlayOnPage,
                            translateTextDirection = aiSettings.textDirection,
                            translateTargetLang = aiSettings.targetLang,
                            onPageRatioKnown = { pIdx, realRatio ->
                                if (pages.getOrNull(pIdx) != null && realRatio in 0.1f..6.0f) {
                                    val prev = pageRatios[pIdx]
                                    if (prev == null || abs(prev - realRatio) > 0.005f) {
                                        pageRatios[pIdx] = realRatio
                                    }
                                }
                            },
                            onTapNext = { wheelPageTurn(forward = true, fromWheel = false) },
                            onTapPrev = { wheelPageTurn(forward = false, fromWheel = false) },
                            onTapCenter = ::handleCenterTap,
                        )
                    }
                        }
                        if (visual.filterPreset == ReaderFilterPreset.WARM) {
                            PaperTextureOverlay(Modifier.fillMaxSize())
                        }
                    }
                }

                if (settings.mode == ReaderMode.SINGLE && settings.guidedView && guidedPanelsPageIndex == pageIndex && guidedPanels.size > 1 && !chromeVisible) {
                    val hasLeadingOverview = guidedPanels.firstOrNull()?.isFullPage() == true
                    val realPanelCount = if (hasLeadingOverview) (guidedPanels.size - 1).coerceAtLeast(1) else guidedPanels.size
                    val isOverviewStep = hasLeadingOverview && guidedPanelIndex == 0
                    val statusLabel = if (isOverviewStep) {
                        "整页预览 · 共 $realPanelCount 格"
                    } else {
                        val displayIdx = if (hasLeadingOverview) guidedPanelIndex else guidedPanelIndex + 1
                        "分镜 $displayIdx / $realPanelCount"
                    }
                    Row(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 14.dp)
                            .background(Tokens.Color.ReaderPanel.copy(alpha = 0.88f), RoundedCornerShape(999.dp))
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = statusLabel,
                            color = Tokens.Color.ReaderText,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        if (hasLeadingOverview) {
                            Text(
                                text = if (isOverviewStep) "进首格" else "整页",
                                color = Tokens.Color.ReaderTextMuted,
                                fontSize = 12.sp,
                                modifier = Modifier
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                    ) {
                                        guidedPanelIndex = if (isOverviewStep) 1.coerceAtMost(guidedPanels.lastIndex) else 0
                                    },
                            )
                        }
                        Text(
                            text = if (effectiveGuidedRtl) "右→左" else "左→右",
                            color = Tokens.Color.ReaderTextMuted,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    val nextDir = if (effectiveGuidedRtl) GuidedDirectionMode.LTR else GuidedDirectionMode.RTL
                                    guidedDirectionMode = nextDir
                                    repository.setPrefAsync(ReaderSettings.KEY_GUIDED_DIRECTION, nextDir.name)
                                    chapterToast = "分镜阅读顺序：${nextDir.label}"
                                },
                        )
                        Text(
                            text = "退出",
                            color = Tokens.Color.ReaderInkAccent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    updateSettings(settings.copy(guidedView = false))
                                },
                        )
                    }
                }

                if (showEndPanel) {
                    val endUnit = if (currentIsVolume) "卷" else "话"
                    Column(
                        Modifier
                            .align(Alignment.Center)
                            .background(Tokens.Color.ReaderPanel, RoundedCornerShape(10.dp))
                            .padding(horizontal = 24.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("已读完 · 已是最后一$endUnit", color = Tokens.Color.ReaderText, fontSize = 15.sp)
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { showEndPanel = false; reloadKey++ }) { Text("重读本$endUnit") }
                            Button(onClick = onReturnToShelf) { Text("返回书架") }
                        }
                    }
                }
            }
        }

        val showEdgeHint = scrollController.edgeAccum < 0f || (scrollController.edgeAccum > 0f && !streamActive)
        val edgeHintText = if (showEdgeHint) {
            val unit = if (currentIsVolume) "卷" else "话"
            if (scrollController.edgeAccum < 0f) "继续翻页就切至上一$unit" else "继续翻页就切至下一$unit"
        } else null
        val hasBottomBubble = screenshotToastPath != null ||
            autoWebtoonBannerPrevMode != null ||
            chapterToast != null ||
            edgeHintText != null ||
            upscaleVramNoticeBanner != null ||
            upscaleDownscaleNotice != null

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
                        val reduceMotion = LocalReduceMotion.current
                        val showSeekBarNow = hudSettings.showSeekBar &&
                            !settingsOpen &&
                            !chaptersOpen &&
                            !scrollController.autoScrollEnabled &&
                            pages.size > 1
                        Box(contentAlignment = Alignment.BottomCenter) {
                            ReaderPanelMotion(
                                settingsOpen = settingsOpen,
                                chaptersOpen = chaptersOpen,
                                reducedMotion = reduceMotion,
                                chapters = {
                                    ReaderChapterPanel(
                                        chapters = resolvedChapters,
                                        currentIndex = index,
                                        initialDescending = target.chapterDescending,
                                        formatName = { ch ->
                                            if (target.type.isLocal) formatLocalChapterDisplayName(ch.name) else ch.name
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
                                            val normalizedBmChId = LibraryRepository.normalizeBookmarkChapterId(mangaPrefKey, bm.chapterId)
                                            val bmIdx = resolvedChapters.indexOfFirst { it.id == normalizedBmChId }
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
                                        onRestoreBookmark = { bm ->
                                            repository.restoreBookmark(bm)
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
                                        spreadShiftOdd = spreadShiftOdd,
                                        onShiftSpread = ::shiftDoublePageSpread,
                                        onResetSpreadShift = ::resetDoublePageSpread,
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
                                        crop = crop,
                                        onCrop = ::updateCrop,
                                        autoWebtoonEnabled = autoWebtoonEnabled,
                                        onToggleAutoWebtoon = { enabled ->
                                            autoWebtoonEnabled = enabled
                                            repository.setPrefAsync(
                                                ReaderCropSettings.KEY_AUTO_WEBTOON,
                                                if (enabled) "1" else "0",
                                            )
                                        },
                                        rotation = rotation,
                                        onRotation = { next -> updateRotation(next, showToast = false) },
                                        hudSettings = hudSettings,
                                        onHudSettings = { next -> ReaderHudStore.update(repository) { next } },
                                        onResetHudToolbar = { ReaderHudStore.resetToolbar(repository) },
                                        rightClickAction = rightClickAction,
                                        onRightClickAction = { next ->
                                            rightClickAction = next
                                            repository.setPrefAsync(ReaderSettings.KEY_RIGHT_CLICK_ACTION, next.name)
                                        },
                                    )
                                },
                            )
                            val seekOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
                            androidx.compose.animation.AnimatedVisibility(
                                visible = showSeekBarNow,
                                enter = if (reduceMotion) {
                                    fadeIn(tween(Tokens.Motion.PopoverEnterReducedMs))
                                } else {
                                    fadeIn(tween(180, delayMillis = 55, easing = Tokens.Motion.EmphasizedDecelerate)) +
                                        androidx.compose.animation.scaleIn(
                                            initialScale = 0.96f,
                                            transformOrigin = seekOrigin,
                                            animationSpec = tween(200, delayMillis = 55, easing = Tokens.Motion.EmphasizedDecelerate),
                                        )
                                },
                                exit = if (reduceMotion) {
                                    fadeOut(tween(50))
                                } else {
                                    fadeOut(tween(120, easing = Tokens.Motion.EmphasizedAccelerate)) +
                                        androidx.compose.animation.scaleOut(
                                            targetScale = 0.96f,
                                            transformOrigin = seekOrigin,
                                            animationSpec = tween(130, easing = Tokens.Motion.EmphasizedAccelerate),
                                        )
                                },
                            ) {
                                ReaderSeekBar(
                                    currentPage = currentPage,
                                    pages = pages,
                                    mode = settings.mode,
                                    onSeekPage = ::jumpToPage,
                                    showThumbnail = hudSettings.showSeekThumbnail,
                                    modifier = Modifier.padding(bottom = 8.dp),
                                )
                            }
                        }
                        ReaderBottomGroup(
                            canPrev = prevChapterIdx >= 0,
                            canNext = nextChapterIdx >= 0,
                            settingsOpen = settingsOpen,
                            onPrev = { if (prevChapterIdx >= 0) jumpChapter(-1, ChapterEdge.PREV) },
                            onNext = { if (nextChapterIdx >= 0) jumpChapter(+1, ChapterEdge.NEXT) },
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
                            showTranslate = true,
                            translateOpen = translateOpen || activeUpscaleModel != null || (settings.mode == ReaderMode.SINGLE && settings.guidedView),
                            hudSettings = hudSettings,
                            onToggleTranslate = {
                                settingsOpen = false
                                chaptersOpen = false
                                if (translateOpen && translateMinimized) {
                                    translateMinimized = false
                                } else {
                                    translateOpen = !translateOpen
                                    if (!translateOpen) {
                                        translateActivePopover = null
                                        translateMinimized = false
                                        translateRegionSelecting = false
                                        cancelAiTranslate()
                                    }
                                }
                            },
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

        val autoScrollBarVisible = settings.mode == ReaderMode.VERTICAL &&
            scrollController.autoScrollEnabled &&
            !settingsOpen &&
            !chaptersOpen
        val seekBarVisible = !settingsOpen && !chaptersOpen && !scrollController.autoScrollEnabled && pages.size > 1
        val bottomPanelOpen = chromeVisible && (settingsOpen || chaptersOpen)

        if (hasBottomBubble) {
            val bubbleBottomPaddingState = rememberPacedFloatState(
                targetValue = when {
                    chromeVisible && autoScrollBarVisible -> ReaderBottomInset.value + 104f
                    chromeVisible && seekBarVisible -> ReaderBottomInset.value + 94f
                    chromeVisible -> ReaderBottomInset.value + 52f
                    autoScrollBarVisible -> ReaderBottomInset.value + 48f
                    else -> ReaderBottomInset.value
                },
                durationMs = chromeAnimMs,
            )
            ReaderBottomNoticeBubble(
                screenshotToastPath = screenshotToastPath,
                onOpenScreenshotLocation = { savedPath ->
                    val abs = savedPath.toAbsolutePath().normalize().toString()
                    scope.launch(Dispatchers.IO) {
                        // CONSTRAINT: Windows explorer.exe /select, 必须与路径拆成独立参数，
                        // 否则文件名含空格时 JDK 会把 "/select,..." 整体加引号导致 Explorer 退回 Documents。
                        runCatching { ProcessBuilder("explorer.exe", "/select,", abs).start() }
                    }
                    screenshotToastPath = null
                },
                autoWebtoonBannerPrevMode = autoWebtoonBannerPrevMode,
                onRevertAutoWebtoon = { prevMode ->
                    autoWebtoonDismissed = true
                    autoWebtoonBannerPrevMode = null
                    repository.setPrefAsync(
                        ReaderCropSettings.KEY_AUTO_WEBTOON_DISMISSED_PREFIX + mangaPrefKey,
                        "1",
                    )
                    settings = settings.copy(mode = prevMode)
                },
                chapterToast = chapterToast,
                edgeHintText = edgeHintText,
                upscaleVramNoticeText = upscaleVramNoticeBanner,
                upscaleDownscaleNotice = upscaleDownscaleNotice,
                modifier = if (bottomPanelOpen) {
                    Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 14.dp)
                } else {
                    Modifier
                        .align(Alignment.BottomCenter)
                        .graphicsLayer { translationY = -bubbleBottomPaddingState.value.dp.toPx() }
                },
            )
        }

        if (autoScrollBarVisible) {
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

        if (translateRegionSelecting) {
            val effectiveCrop = if (crop.mode == CropMode.MANUAL) {
                crop.manualCropRect() ?: CropRect.FULL
            } else {
                CropRect.FULL
            }
            val visibleBoundsLocal = buildMap {
                visibleTranslatePages.forEach { pIdx ->
                    pageBoundsInRoot[pIdx]?.let { bounds ->
                        put(pIdx, bounds.translate(-readerRootOrigin.x, -readerRootOrigin.y))
                    }
                }
            }
            ReaderRegionSelectOverlay(
                pageBoundsMap = visibleBoundsLocal,
                fallbackPageIndex = visibleTranslatePages.firstOrNull() ?: currentPage.coerceIn(0, maxOf(0, pages.lastIndex)),
                crop = effectiveCrop,
                rotationDegrees = rotation.degrees,
                onSelected = { targetIdx, rect ->
                    runAiTranslate(
                        mode = AiTranslateMode.REGION,
                        targetPageIdx = targetIdx,
                        cropRect = rect,
                        bypassCache = false,
                    )
                },
                onCancel = {
                    translateRegionSelecting = false
                    focus.requestFocus()
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        val aiOverlayVisible = translateOpen && !translateRegionSelecting && (chromeVisible || translateMinimized)
        val aiReduceMotion = LocalReduceMotion.current
        AnimatedVisibility(
            visible = aiOverlayVisible,
            enter = fadeIn(
                tween(
                    durationMillis = if (aiReduceMotion) Tokens.Motion.PopoverEnterReducedMs else Tokens.Motion.PopoverEnterMs,
                    easing = Tokens.Motion.EmphasizedDecelerate,
                ),
            ),
            exit = fadeOut(
                tween(
                    durationMillis = if (aiReduceMotion) 50 else Tokens.Motion.PopoverExitMs,
                    easing = Tokens.Motion.EmphasizedAccelerate,
                ),
            ),
            modifier = Modifier.fillMaxSize(),
        ) {
            ReaderTranslateOverlayHost(
                visibleTranslatePages = visibleTranslatePages,
                translatingPages = translatingPages,
                pageTranslateTimedOut = pageTranslateTimedOut,
                pageStreamingThinking = pageStreamingThinking,
                pageStreamingRaw = pageStreamingRaw,
                pageTranslateErrors = pageTranslateErrors,
                chapterTranslations = chapterTranslations,
                settings = aiSettings,
                pageCount = pages.size,
                readerMode = settings.mode,
                readingDirection = settings.direction,
                minimized = translateMinimized,
                continuousActive = continuousSessionActive && aiSettings.continuousTranslate,
                regionSelecting = translateRegionSelecting,
                overlayOnPage = translateOverlayOnPage,
                upscaleEnabled = activeUpscaleModel != null,
                upscaleModel = upscaleSettings.model,
                onSelectUpscale = { chosen ->
                    if (chosen == null) {
                        upscaleDownscaleNotice = null
                        upscaleDownscaleNotifiedKey = null
                        upscaleVramNoticeBanner = null
                        upscaleVramNotifiedKey = null
                        MangaUpscaleService.cancelOtherModels(null)
                        MangaUpscaleStore.save(upscaleSettings.copy(enabled = false), repository)
                        MangaUpscaleService.clearCache()
                        upscaleRevision++
                        scope.launch {
                            if (!translateOpen) {
                                LocalOcrClient.shutdown()
                            } else {
                                LocalOcrClient.unload("upscale")
                            }
                        }
                        chapterToast = "已关闭超分辨率"
                    } else if (chosen.requiresGpu && !MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
                            gpuAcceleration = upscaleSettings.gpuAcceleration,
                            cpuSafeMode = app.gamanga.desktop.core.translate.LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
                        )
                    ) {
                        chapterToast = "高精度超分仅支持 GPU 加速，当前为纯 CPU 模式，请使用「轻量」"
                    } else if (!MangaUpscalePluginManager.isModelInstalled(chosen)) {
                        chapterToast = "请先在「设置 → AI 与扩展」下载 ${chosen.label} 模型"
                    } else if (!MangaUpscalePluginManager.isModelReady(chosen)) {
                        chapterToast = "请先在「设置 → AI 与扩展」就绪推理底座"
                    } else {
                        MangaUpscaleService.cancelOtherModels(chosen)
                        if (upscaleSettings.model != chosen) {
                            MangaUpscaleService.clearCache()
                        }
                        MangaUpscaleStore.save(
                            upscaleSettings.copy(pluginEnabled = true, enabled = true, model = chosen),
                            repository,
                        )
                        upscaleRevision++
                        upscaleSwitchSeq++
                        chapterToast = "超分辨率已切换：${chosen.label}"
                    }
                },
                guidedViewEnabled = settings.mode == ReaderMode.SINGLE && settings.guidedView,
                guidedDirectionMode = guidedDirectionMode,
                guidedWheelMode = guidedWheelMode,
                guidedDimMask = guidedDimMask,
                guidedFullPageFirst = guidedFullPageFirst,
                guidedModelInstalled = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.PANEL_DETECTOR),
                guidedActiveEngine = guidedEngineLabel,
                guidedSuggestedRtl = guidedSuggestedRtl,
                onToggleGuidedView = {
                    val active = settings.mode == ReaderMode.SINGLE && settings.guidedView
                    if (active) {
                        updateSettings(settings.copy(guidedView = false))
                        chapterToast = "已关闭 AI 分镜导览"
                    } else {
                        val switchedMode = settings.mode != ReaderMode.SINGLE
                        updateSettings(settings.copy(mode = ReaderMode.SINGLE, guidedView = true))
                        chapterToast = if (switchedMode) "已切至单页并开启 AI 分镜导览" else "已开启 AI 分镜导览"
                    }
                },
                onChangeGuidedDirection = { nextDir ->
                    guidedDirectionMode = nextDir
                    repository.setPrefAsync(ReaderSettings.KEY_GUIDED_DIRECTION, nextDir.name)
                    chapterToast = "分镜阅读顺序：${nextDir.label}"
                },
                onChangeGuidedWheelMode = { nextWheel ->
                    guidedWheelMode = nextWheel
                    repository.setPrefAsync(ReaderSettings.KEY_GUIDED_WHEEL_MODE, nextWheel.name)
                    chapterToast = "分镜滚轮行为：${nextWheel.label}"
                },
                onToggleGuidedDimMask = {
                    val next = !guidedDimMask
                    guidedDimMask = next
                    repository.setPrefAsync(ReaderSettings.KEY_GUIDED_DIM_MASK, if (next) "1" else "0")
                },
                onToggleGuidedFullPageFirst = {
                    val next = !guidedFullPageFirst
                    guidedFullPageFirst = next
                    repository.setPrefAsync(ReaderSettings.KEY_GUIDED_FULL_PAGE_FIRST, if (next) "1" else "0")
                },
                onToggleMinimized = {
                    translateActivePopover = null
                    translateMinimized = !translateMinimized
                },
                onToggleOverlayOnPage = { translateOverlayOnPage = !translateOverlayOnPage },
                onSwitchTranslateMode = { useFree ->
                    handleTranslateOptionChanged(aiSettings.switchMode(useFree))
                },
                onChangeBilibiliModel = { model ->
                    handleTranslateOptionChanged(aiSettings.copy(model = model))
                },
                onChangeReasoningEffort = { effort ->
                    AiTranslateStore.save(
                        aiSettings.copy(
                            thinkingEnabled = effort != AiReasoningEffort.OFF,
                            reasoningEffort = effort,
                        ),
                        repository,
                    )
                },
                onChangeTargetLang = { lang ->
                    handleTranslateOptionChanged(aiSettings.copy(targetLang = lang))
                },
                onChangeTextDirection = { dir ->
                    handleTranslateOptionChanged(aiSettings.copy(textDirection = dir))
                },
                onToggleContinuous = {
                    val next = !aiSettings.continuousTranslate
                    AiTranslateStore.save(aiSettings.copy(continuousTranslate = next), repository)
                    if (!next) {
                        continuousSessionActive = false
                    } else if (visibleTranslatePages.any { chapterTranslations[it]?.isPartial == false || translatingPages[it] == true }) {
                        continuousSessionActive = true
                    }
                },
                onTogglePrefetchNext = {
                    if (aiSettings.continuousTranslate) {
                        val next = !aiSettings.translateTwoPages
                        AiTranslateStore.save(aiSettings.copy(translateTwoPages = next), repository)
                    }
                },
                onSaveGlossary = { rules, inVision ->
                    if (rules != aiSettings.customRules || inVision != aiSettings.glossaryInVision) {
                        handleTranslateOptionChanged(
                            aiSettings.copy(customRules = rules, glossaryInVision = inVision),
                            clearWholeChapter = true,
                        )
                    }
                },
                viewportSize = readerViewportSize,
                onTranslateFullPage = { bypass ->
                    runAiTranslate(mode = AiTranslateMode.FULL_PAGE, cropRect = null, bypassCache = bypass)
                },
                onPauseContinuous = ::cancelAiTranslate,
                onTranslateSingleSlot = { pIdx, bypass ->
                    runAiTranslate(mode = AiTranslateMode.FULL_PAGE, targetPageIdx = pIdx, cropRect = null, bypassCache = bypass)
                },
                onCancelSingleSlot = ::cancelSinglePageTranslate,
                onStartRegionSelect = {
                    settingsOpen = false
                    chaptersOpen = false
                    translateActivePopover = null
                    translateMinimized = false
                    translateRegionSelecting = true
                },
                onCancel = ::cancelAiTranslate,
                onClose = {
                    translateRegionSelecting = false
                    translateActivePopover = null
                    translateMinimized = false
                    translateOpen = false
                    cancelAiTranslate()
                    focus.requestFocus()
                },
                initialTopPadding = 58.dp,
                expandedDragOffset = translateExpandedOffset,
                onExpandedDragOffsetChange = { translateExpandedOffset = it },
                collapsedDragOffset = translateCollapsedOffset,
                onCollapsedDragOffsetChange = { translateCollapsedOffset = it },
                activePopover = translateActivePopover,
                onActivePopoverChange = { translateActivePopover = it },
                modifier = Modifier.fillMaxSize(),
            )
        }

        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = { newTarget ->
                detail.close()
                scrollController.stopAll(clearEdge = true)
                val updatedList = newTarget.chapters.ifEmpty { targetChapters }
                targetChapters = updatedList
                val chosenId = newTarget.chapters.getOrNull(newTarget.startIndex)?.id
                val mappedIdx = chosenId?.let { cid -> updatedList.indexOfFirst { it.id == cid } }
                    ?.takeIf { it >= 0 }
                    ?: newTarget.startIndex.coerceIn(0, updatedList.lastIndex.coerceAtLeast(0))
                index = mappedIdx
                pageIndex = 0
                currentPage = 0
                streamSessionKey++
            },
            onOpenBrowser = { _, _ -> onOpenBrowser() },
        )
    }
}

@Composable
private fun ReaderBottomNoticeBubble(
    screenshotToastPath: java.nio.file.Path?,
    onOpenScreenshotLocation: (java.nio.file.Path) -> Unit,
    autoWebtoonBannerPrevMode: ReaderMode?,
    onRevertAutoWebtoon: (ReaderMode) -> Unit,
    chapterToast: String?,
    edgeHintText: String?,
    upscaleVramNoticeText: String?,
    upscaleDownscaleNotice: String?,
    modifier: Modifier = Modifier,
) {
    val bubbleShape = RoundedCornerShape(Tokens.Radius.Capsule)
    val bubbleModifier = modifier
        .softDropShadow(
            elevation = 14.dp,
            cornerRadius = Tokens.Radius.Capsule,
            offsetY = 4.dp,
            color = androidx.compose.ui.graphics.Color(0x22000000),
        )
        .clip(bubbleShape)
        .background(Tokens.Color.ReaderSurface)
        .border(1.dp, Tokens.Color.ReaderSurfaceBorder, bubbleShape)
        .clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = {},
        )
        .padding(horizontal = 14.dp, vertical = 7.dp)

    when {
        screenshotToastPath != null -> {
            val folderName = screenshotToastPath.parent?.fileName?.toString().orEmpty()
            val locationHint = if (folderName.isNotEmpty()) {
                "$folderName\\${screenshotToastPath.fileName}"
            } else {
                screenshotToastPath.fileName.toString()
            }
            Row(
                bubbleModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "已保存截图：$locationHint",
                    color = Tokens.Color.ReaderInk,
                    fontSize = 13.sp,
                )
                Text(
                    text = "打开位置",
                    color = Tokens.Color.AccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { onOpenScreenshotLocation(screenshotToastPath) },
                )
            }
        }
        autoWebtoonBannerPrevMode != null -> {
            Row(
                bubbleModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "已自动识别为条漫",
                    color = Tokens.Color.ReaderInk,
                    fontSize = 13.sp,
                )
                Text(
                    text = "切回${autoWebtoonBannerPrevMode.label}",
                    color = Tokens.Color.AccentText,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.clickable { onRevertAutoWebtoon(autoWebtoonBannerPrevMode) },
                )
            }
        }
        chapterToast != null -> {
            Row(
                bubbleModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = chapterToast,
                    color = Tokens.Color.ReaderInk,
                    fontSize = 13.sp,
                )
            }
        }
        edgeHintText != null -> {
            Row(
                bubbleModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = edgeHintText,
                    color = Tokens.Color.ReaderInk,
                    fontSize = 13.sp,
                )
            }
        }
        upscaleVramNoticeText != null -> {
            Row(
                bubbleModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = upscaleVramNoticeText,
                    color = Tokens.Color.ReaderInk,
                    fontSize = 13.sp,
                )
            }
        }
        upscaleDownscaleNotice != null -> {
            Row(
                bubbleModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = upscaleDownscaleNotice,
                    color = Tokens.Color.ReaderInk,
                    fontSize = 13.sp,
                )
            }
        }
    }
}

private const val READ_DONE_TAIL = 3
private val SCROLL_LOG: Boolean = System.getProperty("gamanga.scrolllog") == "1"
private const val CHAPTER_TOAST_MS = 2_000L
private const val EDGE_HINT_MS = 2_500L
private const val CHAPTER_JUMP_COOLDOWN_MS = 800L
private const val ZOOM_PREF_DEBOUNCE_MS = 400L
private const val CENTER_DOUBLE_TAP_MS = 250L
private const val TRANSLATE_SLOW_TIMEOUT_MS = 45_000L

private data class StripAppendSignal(
    val firstVisibleIndex: Int,
    val rowCount: Int,
    val lastChapterIndex: Int?,
    val canScrollForward: Boolean,
)

internal enum class AutoScrollEndAction {
    WAIT_SEAMLESS_APPEND,
    JUMP_NEXT_CHAPTER,
    SHOW_END_PANEL_AND_STOP,
    STOP_ONLY,
}

/**
 * 决策自动滚动触底动作：
 * - 条漫无缝衔接开启且尾部章节仍有同分组下一话、未被阻断时，停驻等待无缝追加（不重开会话）；
 * - 尾部章节已无同分组下一话（含卷末不跨话卷边界）时展示末话面板并停止；
 * - 其余情形按自动翻话设置决定切话或停止。
 */
internal fun resolveAutoScrollEndAction(
    streamActive: Boolean,
    autoNextChapter: Boolean,
    hasNextForCurrent: Boolean,
    nextChapterIdForStreamTail: String?,
    appendBlockedChapterId: String?,
): AutoScrollEndAction {
    if (streamActive) {
        if (nextChapterIdForStreamTail == null) return AutoScrollEndAction.SHOW_END_PANEL_AND_STOP
        if (appendBlockedChapterId == nextChapterIdForStreamTail) return AutoScrollEndAction.STOP_ONLY
        return AutoScrollEndAction.WAIT_SEAMLESS_APPEND
    }
    return when {
        hasNextForCurrent && autoNextChapter -> AutoScrollEndAction.JUMP_NEXT_CHAPTER
        !hasNextForCurrent -> AutoScrollEndAction.SHOW_END_PANEL_AND_STOP
        else -> AutoScrollEndAction.STOP_ONLY
    }
}

/**
 * 离线优先解析章节页表：将 SQLite 查询与目录文件枚举完整移至 [ioDispatcher]，
 * 仅在离线无完整页表时回源；[CancellationException] 原样传播，绝不降级为回源或空列表。
 */
internal suspend fun resolveChapterPagesWithLocalFirst(
    localKey: String?,
    loadLocalPages: suspend (String) -> List<PageImage>,
    loadRemotePages: suspend () -> List<PageImage>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): List<PageImage> {
    val local = if (localKey != null) {
        try {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                loadLocalPages(localKey).also {
                    currentCoroutineContext().ensureActive()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    } else {
        emptyList()
    }
    currentCoroutineContext().ensureActive()
    if (local.isNotEmpty()) return local
    return withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()
        loadRemotePages()
    }
}

/**
 * 条漫无缝追加：下一话页表就绪后立即回调 [onAppendChunk] 发布可呈现条目，
 * 首图预热改为低优先级后台协程在 [warmScope] 中运行并受代际校验控制，不阻塞页表追加。
 */
private fun refineOcrItems(
    items: List<app.gamanga.desktop.core.translate.AiTranslateItem>,
    bmp: androidx.compose.ui.graphics.ImageBitmap,
    cropRect: CropRect?,
): List<app.gamanga.desktop.core.translate.AiTranslateItem> {
    val (inpaintItems, plainItems) = items.partition { it.inpaintPatchPath != null }
    val refinedPlain = if (plainItems.isNotEmpty()) {
        AiTranslateClient.resolveOverlappingBoxes(
            AiTranslateClient.refineItemsWithBitmap(plainItems, bmp, cropBounds = cropRect),
        )
    } else {
        emptyList()
    }
    val refinedInpaint = inpaintItems.map { item ->
        if (item.inkColorFromNative) {
            item
        } else {
            val ink = AiTranslateClient.estimatePatchInkColor(item.inpaintPatchPath!!)
            item.copy(inkColorArgb = ink)
        }
    }
    return (refinedPlain + refinedInpaint).sortedBy { it.index }
}

private fun applyStyleTemplate(
    rawItems: List<app.gamanga.desktop.core.translate.AiTranslateItem>,
    templates: Map<Int, app.gamanga.desktop.core.translate.AiTranslateItem>,
): List<app.gamanga.desktop.core.translate.AiTranslateItem> = rawItems.map { item ->
    val style = templates[item.index] ?: return@map item
    item.copy(
        box = style.box,
        bgColorArgb = style.bgColorArgb,
        inkColorArgb = style.inkColorArgb,
        isOval = style.isOval,
        inpaintPatchPath = style.inpaintPatchPath,
        inkColorFromNative = style.inkColorFromNative,
    )
}

/**
 * 独立作用域承载翻译工具悬浮条，将 120ms 流式快照（thinking/raw）与后台任务态订阅隔离出 ReaderScreen 主树。
 */
@Composable
private fun ReaderTranslateOverlayHost(
    visibleTranslatePages: List<Int>,
    translatingPages: Map<Int, Boolean>,
    pageTranslateTimedOut: Map<Int, Boolean>,
    pageStreamingThinking: Map<Int, String>,
    pageStreamingRaw: Map<Int, String>,
    pageTranslateErrors: Map<Int, String?>,
    chapterTranslations: Map<Int, AiTranslateResult>,
    settings: AiTranslateSettings,
    pageCount: Int,
    readerMode: ReaderMode,
    readingDirection: ReaderDirection,
    minimized: Boolean,
    continuousActive: Boolean,
    regionSelecting: Boolean,
    overlayOnPage: Boolean,
    upscaleEnabled: Boolean,
    upscaleModel: UpscaleModelId,
    onSelectUpscale: (UpscaleModelId?) -> Unit,
    guidedViewEnabled: Boolean,
    guidedDirectionMode: GuidedDirectionMode,
    guidedWheelMode: GuidedWheelMode,
    guidedDimMask: Boolean,
    guidedFullPageFirst: Boolean,
    guidedModelInstalled: Boolean,
    guidedActiveEngine: String,
    guidedSuggestedRtl: Boolean?,
    onToggleGuidedView: () -> Unit,
    onChangeGuidedDirection: (GuidedDirectionMode) -> Unit,
    onChangeGuidedWheelMode: (GuidedWheelMode) -> Unit,
    onToggleGuidedDimMask: () -> Unit,
    onToggleGuidedFullPageFirst: () -> Unit,
    onToggleMinimized: () -> Unit,
    onToggleOverlayOnPage: () -> Unit,
    onSwitchTranslateMode: (useFree: Boolean) -> Unit,
    onChangeBilibiliModel: (String) -> Unit,
    onChangeReasoningEffort: (AiReasoningEffort) -> Unit,
    onChangeTargetLang: (TranslateTargetLang) -> Unit,
    onChangeTextDirection: (TranslateTextDirection) -> Unit,
    onToggleContinuous: () -> Unit,
    onTogglePrefetchNext: () -> Unit,
    onSaveGlossary: (customRules: String, glossaryInVision: Boolean) -> Unit,
    viewportSize: IntSize,
    onTranslateFullPage: (bypassCache: Boolean) -> Unit,
    onPauseContinuous: () -> Unit,
    onTranslateSingleSlot: (pageIndex: Int, bypassCache: Boolean) -> Unit,
    onCancelSingleSlot: (pageIndex: Int) -> Unit,
    onStartRegionSelect: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    initialTopPadding: Dp,
    expandedDragOffset: Offset,
    onExpandedDragOffsetChange: (Offset) -> Unit,
    collapsedDragOffset: Offset?,
    onCollapsedDragOffsetChange: (Offset) -> Unit,
    activePopover: AiIslandPopover?,
    onActivePopoverChange: (AiIslandPopover?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDoubleMode = readerMode == ReaderMode.DOUBLE && visibleTranslatePages.size >= 2
    val readingRtl = readingDirection == ReaderDirection.RTL && readerMode != ReaderMode.VERTICAL
    val pageSlots = visibleTranslatePages.mapIndexed { slotIdx, pIdx ->
        val side = if (isDoubleMode) {
            if (readingRtl) {
                if (slotIdx == 0) "右" else "左"
            } else {
                if (slotIdx == 0) "左" else "右"
            }
        } else {
            null
        }
        PageTranslateSlot(
            pageIndex = pIdx,
            pageNumber = (pIdx + 1).coerceIn(1, pageCount.coerceAtLeast(1)),
            sideLabel = side,
            loading = translatingPages[pIdx] == true,
            timedOutPrompt = pageTranslateTimedOut[pIdx] == true,
            streamingThinking = pageStreamingThinking[pIdx].orEmpty(),
            streamingRaw = pageStreamingRaw[pIdx].orEmpty(),
            error = pageTranslateErrors[pIdx],
            result = chapterTranslations[pIdx],
        )
    }
    ReaderTranslateHost(
        settings = settings,
        pageSlots = pageSlots,
        backgroundTranslating = translatingPages.values.any { it },
        pageCount = pageCount,
        readerMode = readerMode,
        isDoublePage = isDoubleMode,
        readingOrderRtl = readingRtl,
        minimized = minimized,
        continuousActive = continuousActive,
        regionSelecting = regionSelecting,
        overlayOnPage = overlayOnPage,
        upscaleEnabled = upscaleEnabled,
        upscaleModel = upscaleModel,
        onSelectUpscale = onSelectUpscale,
        guidedViewEnabled = guidedViewEnabled,
        guidedDirectionMode = guidedDirectionMode,
        guidedWheelMode = guidedWheelMode,
        guidedDimMask = guidedDimMask,
        guidedFullPageFirst = guidedFullPageFirst,
        guidedModelInstalled = guidedModelInstalled,
        guidedActiveEngine = guidedActiveEngine,
        guidedSuggestedRtl = guidedSuggestedRtl,
        onToggleGuidedView = onToggleGuidedView,
        onChangeGuidedDirection = onChangeGuidedDirection,
        onChangeGuidedWheelMode = onChangeGuidedWheelMode,
        onToggleGuidedDimMask = onToggleGuidedDimMask,
        onToggleGuidedFullPageFirst = onToggleGuidedFullPageFirst,
        onToggleMinimized = onToggleMinimized,
        onToggleOverlayOnPage = onToggleOverlayOnPage,
        onSwitchTranslateMode = onSwitchTranslateMode,
        onChangeBilibiliModel = onChangeBilibiliModel,
        onChangeReasoningEffort = onChangeReasoningEffort,
        onChangeTargetLang = onChangeTargetLang,
        onChangeTextDirection = onChangeTextDirection,
        onToggleContinuous = onToggleContinuous,
        onTogglePrefetchNext = onTogglePrefetchNext,
        onSaveGlossary = onSaveGlossary,
        viewportSize = viewportSize,
        onTranslateFullPage = onTranslateFullPage,
        onPauseContinuous = onPauseContinuous,
        onTranslateSingleSlot = onTranslateSingleSlot,
        onCancelSingleSlot = onCancelSingleSlot,
        onStartRegionSelect = onStartRegionSelect,
        onCancel = onCancel,
        onClose = onClose,
        initialTopPadding = initialTopPadding,
        expandedDragOffset = expandedDragOffset,
        onExpandedDragOffsetChange = onExpandedDragOffsetChange,
        collapsedDragOffset = collapsedDragOffset,
        onCollapsedDragOffsetChange = onCollapsedDragOffsetChange,
        activePopover = activePopover,
        onActivePopoverChange = onActivePopoverChange,
        modifier = modifier,
    )
}

internal fun appendStripChunkAndLaunchWarmup(
    warmScope: CoroutineScope,
    nextPages: List<PageImage>,
    warmCount: Int,
    isGenerationActive: () -> Boolean,
    onAppendChunk: () -> Unit,
    warmPage: suspend (PageImage) -> Unit,
): Job? {
    if (nextPages.isEmpty() || !isGenerationActive()) return null
    onAppendChunk()
    val targets = nextPages.take(warmCount.coerceAtLeast(0))
    if (targets.isEmpty()) return null
    return warmScope.launch {
        targets.forEach { page ->
            if (!isGenerationActive()) return@launch
            launch {
                if (!isGenerationActive()) return@launch
                try {
                    warmPage(page)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // 后台预热失败不阻断已追加的下一话，正文可见时由可见加载通道自动接管
                }
            }
        }
    }
}
