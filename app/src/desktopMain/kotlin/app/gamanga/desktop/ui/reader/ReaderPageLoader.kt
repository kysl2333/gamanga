package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import app.gamanga.desktop.model.DECODE_MAX_PIXELS
import app.gamanga.desktop.model.DECODE_MAX_SIDE
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * 阅读器「取图」层。
 *
 * 只管**怎么把图拿到、拿哪些、什么时候让路**：章节页列表的 effect 主体 +
 * 预加载窗口。一个 UI 修饰都不放在这里。
 */

/** 预加载窗口：当前页往后提前缓存进 ImageCache 的页数（兼顾翻页流畅度与源站日配额）。 */
private const val PREFETCH_AHEAD = 8

/** 预加载并发度。 */
private const val PREFETCH_PARALLEL = 3

/** 往回预加载的页数（往上滑时要用的页）。 */
private const val PREFETCH_BACK = 3

/**
 * 取图失败时展示给用户的文案。异常没有 message 时回落类名——
 * 用户看到的不能是空白一行。
 */
internal fun loadErrorMessage(e: Throwable): String = e.message ?: e::class.simpleName ?: "未知错误"

/**
 * 章节页表加载代际与进度写库守卫。
 *
 * CONSTRAINT: 页表未就绪、加载失败或代际不匹配时严禁将 0/0 进度写库覆盖已有续读位置；
 * 加载失败后重试必须保留原 [pendingRestorePage]，仅在加载成功且完成定位后消费。
 */
internal data class ReaderChapterLoadState(
    val generation: Long = 0L,
    val targetChapterId: String? = null,
    val readyGeneration: Long = -1L,
    val readyChapterId: String? = null,
    val readyPageCount: Int = 0,
    val pendingRestorePage: Int? = null,
) {
    val isReady: Boolean
        get() = readyGeneration == generation &&
            readyChapterId != null &&
            readyChapterId == targetChapterId &&
            readyPageCount > 0

    fun beginLoad(chapterId: String?, explicitRestorePage: Int? = null): ReaderChapterLoadState {
        val chapterChanged = chapterId != targetChapterId
        val nextRestore = when {
            explicitRestorePage != null -> explicitRestorePage.coerceAtLeast(0)
            chapterChanged -> 0
            else -> pendingRestorePage
        }
        return copy(
            generation = generation + 1L,
            targetChapterId = chapterId,
            readyGeneration = -1L,
            readyChapterId = null,
            readyPageCount = 0,
            pendingRestorePage = nextRestore,
        )
    }

    fun markReady(chapterId: String?, loadGeneration: Long, pageCount: Int): ReaderChapterLoadState {
        if (loadGeneration != generation || chapterId == null || chapterId != targetChapterId || pageCount <= 0) {
            return this
        }
        return copy(
            readyGeneration = loadGeneration,
            readyChapterId = chapterId,
            readyPageCount = pageCount,
            pendingRestorePage = null,
        )
    }

    fun switchActiveStripChapter(chapterId: String?, pageCount: Int): ReaderChapterLoadState {
        if (chapterId == null || pageCount <= 0) return this
        return copy(
            targetChapterId = chapterId,
            readyGeneration = generation,
            readyChapterId = chapterId,
            readyPageCount = pageCount,
            pendingRestorePage = null,
        )
    }

    fun canPersistProgress(activeChapterId: String?, chPagesCount: Int): Boolean =
        isReady && activeChapterId != null && activeChapterId == readyChapterId && chPagesCount > 0

    fun resolveRestorePage(pageCount: Int): Int {
        val maxPage = (pageCount - 1).coerceAtLeast(0)
        return (pendingRestorePage ?: 0).coerceIn(0, maxPage)
    }
}

/**
 * 阅读器「取一话的图片列表」的 effect 主体（从 ReaderScreen 抽出，便于单测）。
 *
 * **为什么必须把取消单独择出来**：换话 / 点重试都会让 `LaunchedEffect(index, reloadKey)`
 * 取消上一次取图协程。而 `runCatching` 连 [CancellationException] 一起吞——被取消的
 * 协程就会以"僵尸"身份继续跑完 effect 的剩余部分，把 `error` / `loading` 写到
 * **已经属于新章节**的状态上：错误页盖住刚出图的页面，表现就是
 * 「切换到（有缓存的）章节也取图失败，点重试就好」。
 *
 * 约定：取消 → 原样重新抛出（协程正常死亡，不修改任何状态）；
 * 真失败 → [onError]（文案见 [loadErrorMessage]）；成功 → [onSuccess]。
 */
internal suspend fun loadChapterPages(
    load: suspend () -> List<PageImage>,
    onSuccess: (List<PageImage>) -> Unit,
    onError: (String) -> Unit,
) {
    val result = runCatching { load() }
    result.onFailure { e ->
        if (e is CancellationException) throw e
        onError(loadErrorMessage(e))
    }
    result.onSuccess { onSuccess(it) }
}

/** 快速滑过的页不发新请求；缓存命中不等待。仅紧凑窗口模式启用。 */
internal const val VISIBLE_IMAGE_SETTLE_MILLIS = 150L

/** LazyColumn 可以提前组合离屏项；必须同时匹配当前项键和真实视口交集。 */
@Composable
internal fun readerPageVisible(listState: LazyListState, itemKey: Any): Boolean {
    val visible by remember(listState, itemKey) {
        derivedStateOf {
            val layout = listState.layoutInfo
            layout.visibleItemsInfo.any { item ->
                item.key == itemKey &&
                    item.size > 0 && item.offset < layout.viewportEndOffset &&
                    item.offset.toLong() + item.size > layout.viewportStartOffset
            }
        }
    }
    return visible
}

@Composable
internal fun readerPageVisible(listState: LazyListState, index: Int, url: String): Boolean =
    readerPageVisible(listState, "$index:$url")

/** 紧凑小窗口：当前屏优先，补足四页（单页当前+后三、双页当前两页+下两页）；短页同屏超过四页时不牺牲可见内容。 */
internal fun compactReaderWindow(visible: List<Int>, pageCount: Int): List<Int> {
    val current = visible.filter { it in 0 until pageCount }.distinct().sorted()
    if (current.isEmpty()) return emptyList()
    val window = current.toMutableList()
    var next = current.last() + 1
    while (window.size < 4 && next < pageCount) window.add(next++)
    return window
}

/**
 * 每页一个受控等待者，仅在该页退出小窗口时取消。窗口重叠页保留任务，
 * 避免顺序翻页把尚未完成的下一页下载取消重来；已完成/失败页不循环重探。
 */
@Composable
private fun CompactReaderPrefetch(
    pages: List<PageImage>,
    mode: ReaderMode,
    listState: LazyListState,
    pageKeys: List<Any>? = null,
    maxDecodeSide: Int = DECODE_MAX_SIDE,
    maxDecodePixels: Long = DECODE_MAX_PIXELS,
    currentPage: () -> Int,
) {
    LaunchedEffect(pages, mode, listState, pageKeys, maxDecodeSide, maxDecodePixels) {
        val list = pages
        if (list.isEmpty()) return@LaunchedEffect
        val keyToPage = pageKeys?.takeIf { it.size == list.size }
            ?.mapIndexed { idx, key -> key to idx }
            ?.toMap()
        coroutineScope {
            val jobs = mutableMapOf<Int, kotlinx.coroutines.Job>()
            snapshotFlow {
                val visible = if (mode == ReaderMode.VERTICAL) {
                    val layout = listState.layoutInfo
                    layout.visibleItemsInfo.mapNotNull { item ->
                        if (item.size <= 0 ||
                            item.offset >= layout.viewportEndOffset ||
                            item.offset.toLong() + item.size <= layout.viewportStartOffset
                        ) {
                            return@mapNotNull null
                        }
                        if (keyToPage != null) {
                            keyToPage[item.key]
                        } else if (item.index in list.indices && item.key == "${item.index}:${list[item.index].url}") {
                            item.index
                        } else {
                            null
                        }
                    }
                } else {
                    val start = currentPage().coerceIn(0, list.lastIndex)
                    (start until minOf(list.size, start + if (mode == ReaderMode.DOUBLE) 2 else 1)).toList()
                }
                compactReaderWindow(visible, list.size) to visible.toSet()
            }.distinctUntilChanged().collect { (window, visibleSet) ->
                (jobs.keys - window.toSet()).forEach { jobs.remove(it)?.cancel() }
                window.forEach { i ->
                    if (i !in jobs) jobs[i] = launch {
                        val page = list[i]
                        val headers = page.requestHeaders()
                        val isVisibleNow = i in visibleSet
                        if (!ImageCache.hasTiles(page.url, headers, maxSide = maxDecodeSide, maxPixels = maxDecodePixels, allowVerticalTiling = mode == ReaderMode.VERTICAL, mediaAccess = page.mediaAccess)) {
                            delay(VISIBLE_IMAGE_SETTLE_MILLIS)
                        }
                        // CONSTRAINT: 防抖结束后二次校验当前窗口，避免翻页瞬间旧页协程抢在 snapshotFlow 取消前重复发请求。
                        if (mode != ReaderMode.VERTICAL) {
                            val nowStart = currentPage().coerceIn(0, list.lastIndex)
                            val nowVisible = (nowStart until minOf(list.size, nowStart + if (mode == ReaderMode.DOUBLE) 2 else 1)).toList()
                            if (i !in compactReaderWindow(nowVisible, list.size)) return@launch
                        }
                        ImageCache.loadTiles(
                            page.url,
                            headers,
                            foreground = isVisibleNow,
                            maxSide = maxDecodeSide,
                            maxPixels = maxDecodePixels,
                            allowVerticalTiling = mode == ReaderMode.VERTICAL,
                            mediaAccess = page.mediaAccess,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 预加载窗口：非紧凑源维持常驻 worker，按当前视口挑未缓存页，快速翻页自动防抖并取消离场协程；
 * 紧凑窗口源用当前屏补足三页的小窗口，退出窗口且无可见等待者的页立即取消。
 *
 * @param currentPage 当前起始页。**必须传 lambda 而不是值**：它被 `snapshotFlow` 观察，
 *   传值会让 effect 每次翻页重启。
 */
/** 快速滑过或跨多页跳跃时延迟启动后台预加载，避免把 Komga / SMB 塞满僵尸请求；
 * 本地源顺序滚动（跨度 <= 4 页）不防抖，确保多页 PDF 条漫连续滚动时预加载持续跟进。 */
internal fun shouldDebouncePrefetch(
    previousStart: Int,
    nextStart: Int,
    elapsedMs: Long,
    isLocal: Boolean = false,
): Boolean {
    if (previousStart < 0) return false
    val delta = kotlin.math.abs(nextStart - previousStart)
    if (isLocal) return delta > 4 || (delta >= 2 && elapsedMs < 40L)
    return delta > 2 || elapsedMs < 160L
}

private const val PREFETCH_FAST_SCROLL_SETTLE_MS = 140L
private const val PREFETCH_PAGE_FAST_SETTLE_MS = 80L
private const val PREFETCH_LOCAL_JUMP_SETTLE_MS = 30L

/** 按源类型与阅读模式计算预加载窗口（前瞻页数、回看页数、后台并发度），兼顾缩小条漫多页同屏预取与配额控制。 */
internal fun resolvePrefetchCounts(
    mode: ReaderMode,
    pageCount: Int,
    isLocal: Boolean,
    isSelfHosted: Boolean,
    isQuotaLimited: Boolean,
): Triple<Int, Int, Int> {
    val isDenseStrip = mode == ReaderMode.VERTICAL && pageCount >= 40
    val aheadCount = when {
        isSelfHosted && isDenseStrip -> 8
        isSelfHosted && mode == ReaderMode.VERTICAL -> 7
        isSelfHosted && mode == ReaderMode.DOUBLE -> 12
        isSelfHosted -> 10
        isLocal && isDenseStrip -> 8
        isLocal && mode == ReaderMode.VERTICAL -> 6
        isLocal && mode == ReaderMode.DOUBLE -> 6
        isLocal -> 6
        isQuotaLimited && mode == ReaderMode.VERTICAL -> 4
        isQuotaLimited && mode == ReaderMode.DOUBLE -> 6
        isQuotaLimited -> 5
        mode == ReaderMode.VERTICAL -> 6
        mode == ReaderMode.DOUBLE -> PREFETCH_AHEAD + 4
        else -> PREFETCH_AHEAD
    }
    val backCount = when {
        isQuotaLimited && mode == ReaderMode.VERTICAL -> 1
        mode == ReaderMode.VERTICAL -> 2
        isLocal || isQuotaLimited -> 2
        else -> PREFETCH_BACK
    }
    val parallel = when {
        isSelfHosted && isDenseStrip -> 4
        isSelfHosted -> 4
        isLocal && isDenseStrip -> 4
        mode == ReaderMode.VERTICAL && isQuotaLimited -> 2
        mode == ReaderMode.VERTICAL -> 3
        isLocal -> 3
        else -> PREFETCH_PARALLEL
    }
    return Triple(aheadCount, backCount, parallel)
}

/**
 * 计算双向交错近邻优先的预加载顺序：先紧邻下页与紧邻上页交替向外扩展，
 * 确保条漫缩小时屏幕上下两圈邻页都第一时间就绪。
 */
internal fun buildBidirectionalPrefetchOrder(
    firstVisible: Int,
    lastVisible: Int,
    totalPages: Int,
    aheadCount: Int,
    backCount: Int,
): List<Int> {
    if (totalPages <= 0 || firstVisible > lastVisible || lastVisible < 0 || firstVisible >= totalPages) {
        return emptyList()
    }
    val clampedFirst = firstVisible.coerceIn(0, totalPages - 1)
    val clampedLast = lastVisible.coerceIn(clampedFirst, totalPages - 1)
    val aheadEnd = minOf(totalPages - 1, clampedLast + aheadCount.coerceAtLeast(0))
    val backEnd = maxOf(0, clampedFirst - backCount.coerceAtLeast(0))
    val ahead = if (clampedLast < aheadEnd) ((clampedLast + 1)..aheadEnd).toList() else emptyList()
    val back = if (clampedFirst > backEnd) ((clampedFirst - 1) downTo backEnd).toList() else emptyList()
    val out = ArrayList<Int>(ahead.size + back.size)
    val maxLen = maxOf(ahead.size, back.size)
    for (k in 0 until maxLen) {
        if (k < ahead.size) out += ahead[k]
        if (k < back.size) out += back[k]
    }
    return out
}

internal data class PrefetchViewport(
    val firstVisible: Int,
    val lastVisible: Int,
) {
    val visibleCount: Int get() = (lastVisible - firstVisible + 1).coerceAtLeast(1)
}

@Composable
internal fun ReaderPrefetch(
    pages: List<PageImage>,
    mode: ReaderMode,
    listState: LazyListState,
    visibleOnly: Boolean = false,
    isLocal: Boolean = false,
    isSelfHosted: Boolean = false,
    isQuotaLimited: Boolean = false,
    maxDecodeSide: Int = DECODE_MAX_SIDE,
    maxDecodePixels: Long = DECODE_MAX_PIXELS,
    pageKeys: List<Any>? = null,
    onPageRatioKnown: ((pageIndex: Int, ratio: Float) -> Unit)? = null,
    currentPage: () -> Int,
) {
    DisposableEffect(Unit) {
        onDispose { ImageCache.updatePinnedPageUrls(emptySet()) }
    }
    // 只补足三页，不恢复前3后8/12的大窗口；退出窗口取消本等待者。
    if (visibleOnly) {
        CompactReaderPrefetch(pages, mode, listState, pageKeys, maxDecodeSide, maxDecodePixels, currentPage)
        return
    }
    val prefetchViewport = remember(pages, mode) { MutableStateFlow<PrefetchViewport?>(null) }

    LaunchedEffect(pages, mode, isLocal, isSelfHosted, isQuotaLimited, maxDecodeSide, maxDecodePixels) {
        // CONSTRAINT: 必须先将 Compose state pages 快照为本地 val，防止换话清空时 coerceIn 遇到空区间抛异常。
        val list = pages
        if (list.isEmpty()) {
            ImageCache.updatePinnedPageUrls(emptySet())
            return@LaunchedEffect
        }
        // 大页数条漫（如 PDF 横切条漫 100~250 切片/话）一屏同时展示 2~4 页，
        // 自建局域网（Komga）与本地源扩大预加载窗口并提高并发；配额受限源适度收紧避免白烧日限额。
        val (baseAheadCount, baseBackCount, parallel) = resolvePrefetchCounts(
            mode = mode,
            pageCount = list.size,
            isLocal = isLocal,
            isSelfHosted = isSelfHosted,
            isQuotaLimited = isQuotaLimited,
        )
        val allowTiling = mode == ReaderMode.VERTICAL
        val permits = Semaphore(parallel)
        coroutineScope {
            val jobs = mutableMapOf<Int, kotlinx.coroutines.Job>()
            var settleJob: kotlinx.coroutines.Job? = null
            var prevAnchor = -1
            var lastEmitMs = 0L

            fun buildWindowCandidates(vp: PrefetchViewport): List<Int> {
                val (aheadCount, backCount) = if (mode != ReaderMode.VERTICAL || isQuotaLimited) {
                    baseAheadCount to baseBackCount
                } else {
                    maxOf(baseAheadCount, vp.visibleCount + 2).coerceAtMost(10) to
                        maxOf(baseBackCount, (vp.visibleCount + 1) / 2 + 1).coerceAtMost(5)
                }
                return buildBidirectionalPrefetchOrder(
                    firstVisible = vp.firstVisible,
                    lastVisible = vp.lastVisible,
                    totalPages = list.size,
                    aheadCount = aheadCount,
                    backCount = backCount,
                )
            }

            fun updatePinned(vp: PrefetchViewport) {
                val lo = (vp.firstVisible - 1).coerceIn(0, list.lastIndex)
                val hi = (vp.lastVisible + 1).coerceIn(lo, list.lastIndex)
                val urls = HashSet<String>((hi - lo + 1) * 2)
                for (idx in lo..hi) urls += list[idx].url
                ImageCache.updatePinnedPageUrls(urls)
            }

            fun pruneJobs(vp: PrefetchViewport, ordered: List<Int>) {
                // CONSTRAINT: 翻入刚预加载的页（尤其双页模式的右页）时，不得在前景 RemoteImage 挂载前取消
                // 该页的在途预加载协程，否则 ImageCache 无等待者会中断已下载一半的 HTTP 流并迫使前景从头重下。
                val keepSet = buildSet(ordered.size + vp.visibleCount) {
                    addAll(ordered)
                    for (idx in vp.firstVisible.coerceIn(0, list.lastIndex)..vp.lastVisible.coerceIn(0, list.lastIndex)) {
                        add(idx)
                    }
                }
                (jobs.keys - keepSet).forEach { idx ->
                    jobs.remove(idx)?.cancel()
                }
            }

            fun scheduleWindow(vp: PrefetchViewport) {
                val ordered = buildWindowCandidates(vp)
                pruneJobs(vp, ordered)
                val immediateNeighborSet = buildSet(2) {
                    if (vp.lastVisible + 1 in list.indices) add(vp.lastVisible + 1)
                    if (vp.firstVisible - 1 in list.indices) add(vp.firstVisible - 1)
                }
                ordered.forEach { i ->
                    if (i in jobs) return@forEach
                    val page = list[i]
                    val headers = page.requestHeaders()
                    val cached = ImageCache.peekTiles(
                        page.url,
                        headers,
                        maxSide = maxDecodeSide,
                        maxPixels = maxDecodePixels,
                        allowVerticalTiling = allowTiling,
                        mediaAccess = page.mediaAccess,
                    )
                    if (cached != null) {
                        if (cached.totalWidth > 0 && cached.totalHeight > 0) {
                            onPageRatioKnown?.invoke(i, cached.totalWidth.toFloat() / cached.totalHeight)
                        }
                        return@forEach
                    }
                    // 可见页占满原图池 85%+ 时自动刹车远端预取，防止把当前可见页踢出缓存引发颠簸。
                    if (i !in immediateNeighborSet && !ImageCache.hasPrefetchHeadroom()) {
                        return@forEach
                    }
                    if (!ImageCache.canPrefetch(
                            page.url,
                            headers,
                            maxSide = maxDecodeSide,
                            maxPixels = maxDecodePixels,
                            mediaAccess = page.mediaAccess,
                        )
                    ) {
                        return@forEach
                    }
                    val job = launch {
                        // CONSTRAINT: ImageCache 已物理隔离前景/预取解码信号量；本地/自建源直接利用多核并发预读，仅在线源让行前台防抢带宽。
                        if (!isSelfHosted && !isLocal) {
                            while (isActive && ImageCache.isForegroundBusy()) {
                                delay(40L)
                            }
                        }
                        permits.withPermit {
                            if (!isSelfHosted && !isLocal) {
                                while (isActive && ImageCache.isForegroundBusy()) {
                                    delay(40L)
                                }
                            }
                            if (i !in immediateNeighborSet && !ImageCache.hasPrefetchHeadroom()) {
                                return@withPermit
                            }
                            val existing = ImageCache.peekTiles(
                                page.url,
                                headers,
                                maxSide = maxDecodeSide,
                                maxPixels = maxDecodePixels,
                                allowVerticalTiling = allowTiling,
                                mediaAccess = page.mediaAccess,
                            )
                            val payload = existing ?: ImageCache.loadTiles(
                                page.url,
                                headers,
                                maxSide = maxDecodeSide,
                                maxPixels = maxDecodePixels,
                                allowVerticalTiling = allowTiling,
                                mediaAccess = page.mediaAccess,
                            )
                            if (payload != null && payload.totalWidth > 0 && payload.totalHeight > 0) {
                                onPageRatioKnown?.invoke(i, payload.totalWidth.toFloat() / payload.totalHeight)
                            }
                        }
                    }
                    jobs[i] = job
                    job.invokeOnCompletion {
                        if (jobs[i] === job) jobs.remove(i)
                    }
                }
            }

            prefetchViewport.collect { vp ->
                if (vp == null) return@collect
                updatePinned(vp)
                val now = System.currentTimeMillis()
                val fastMoving = shouldDebouncePrefetch(prevAnchor, vp.lastVisible, now - lastEmitMs, isLocal = isLocal)
                prevAnchor = vp.lastVisible
                lastEmitMs = now
                settleJob?.cancel()
                if (fastMoving) {
                    // 快速滑动过程中立即取消已滑离视野的旧预加载，但保留当前已翻入页的在途任务供前景无缝接管。
                    pruneJobs(vp, buildWindowCandidates(vp))
                    settleJob = launch {
                        val settleMs = when {
                            isLocal -> PREFETCH_LOCAL_JUMP_SETTLE_MS
                            mode != ReaderMode.VERTICAL -> PREFETCH_PAGE_FAST_SETTLE_MS
                            else -> PREFETCH_FAST_SCROLL_SETTLE_MS
                        }
                        delay(settleMs)
                        scheduleWindow(vp)
                    }
                } else {
                    scheduleWindow(vp)
                }
            }
        }
    }

    LaunchedEffect(pages, mode, pageKeys) {
        val list = pages
        if (list.isEmpty()) return@LaunchedEffect
        val keyToPage = pageKeys?.takeIf { it.size == list.size }
            ?.mapIndexed { idx, key -> key to idx }
            ?.toMap()
        if (mode == ReaderMode.VERTICAL) {
            snapshotFlow {
                val visible = listState.layoutInfo.visibleItemsInfo
                val indices = if (keyToPage != null) {
                    visible.mapNotNull { keyToPage[it.key] }
                } else {
                    visible.map { it.index }.filter { it in list.indices }
                }
                if (indices.isEmpty()) {
                    val fallback = listState.firstVisibleItemIndex.coerceIn(0, list.lastIndex)
                    PrefetchViewport(fallback, fallback)
                } else {
                    PrefetchViewport(
                        firstVisible = indices.min().coerceIn(0, list.lastIndex),
                        lastVisible = indices.max().coerceIn(0, list.lastIndex),
                    )
                }
            }.distinctUntilChanged().collect { prefetchViewport.value = it }
        } else {
            val step = if (mode == ReaderMode.DOUBLE) 2 else 1
            snapshotFlow {
                val first = currentPage().coerceIn(0, list.lastIndex)
                val last = (first + step - 1).coerceIn(first, list.lastIndex)
                PrefetchViewport(firstVisible = first, lastVisible = last)
            }.distinctUntilChanged().collect { prefetchViewport.value = it }
        }
    }
}
