package app.gamanga.desktop.ui

import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SearchHistoryStore
import app.gamanga.desktop.data.SourceSearchState
import app.gamanga.desktop.data.ZhSearch
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.search.BrowseHistoryPane
import app.gamanga.desktop.ui.search.GlobalSearchPane
import app.gamanga.desktop.ui.search.SearchTopBar
import app.gamanga.desktop.ui.search.dismissSearchFocusOnOutsidePress
import app.gamanga.desktop.ui.search.rememberSearchBarBounds

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 浏览页一次性导航命令（携带唯一递增 [id]）。
 *
 * CONSTRAINT: 所有外部入页意图（带词自动搜、带词仅填框、直达详情、重按当前导航收起详情）
 * 统一通过带唯一 ID 的一次性命令下发，消费后按 ID 去重并回调上游清零，
 * 避免组合重建重放历史计数或首帧旧空词 effect 误清场。
 */
sealed class BrowseNavCommand {
    abstract val id: Long

    data class SearchKeyword(
        override val id: Long,
        val keyword: String,
        val autoSubmit: Boolean,
    ) : BrowseNavCommand()

    data class OpenDetail(
        override val id: Long,
        val source: SourceId,
        val manga: SourceManga,
    ) : BrowseNavCommand()

    data class CloseDetail(
        override val id: Long,
    ) : BrowseNavCommand()
}

/** 浏览页一次性导航命令的纯函数消费动作（供 UI 与单元测试共用）。 */
internal sealed class BrowseNavAction {
    data class FillAndSearch(val keyword: String) : BrowseNavAction()
    data class FillOnlyAndClearSearch(val keyword: String) : BrowseNavAction()
    data class OpenDetail(val source: SourceId, val manga: SourceManga) : BrowseNavAction()
    data object CloseDetail : BrowseNavAction()
}

/** 浏览页导航命令去重闸门与用户空词清理判定（纯状态机，脱离组合可独立单测）。 */
internal class BrowseNavCommandGate {
    var lastConsumedCommandId: Long = 0L
        private set

    fun consume(command: BrowseNavCommand?): BrowseNavAction? {
        if (command == null || command.id <= 0L || command.id <= lastConsumedCommandId) {
            return null
        }
        lastConsumedCommandId = command.id
        return when (command) {
            is BrowseNavCommand.SearchKeyword -> {
                if (command.keyword.isBlank()) {
                    null
                } else if (command.autoSubmit) {
                    BrowseNavAction.FillAndSearch(command.keyword)
                } else {
                    BrowseNavAction.FillOnlyAndClearSearch(command.keyword)
                }
            }
            is BrowseNavCommand.OpenDetail -> BrowseNavAction.OpenDetail(command.source, command.manga)
            is BrowseNavCommand.CloseDetail -> BrowseNavAction.CloseDetail
        }
    }

    /** 仅响应真实用户输入把搜索框清空，返回 true 时调用方应取消在飞搜索并退回浏览历史。 */
    fun shouldClearSearchOnUserInput(nextKeyword: String): Boolean = nextKeyword.isBlank()

    fun resetForTest() {
        lastConsumedCommandId = 0L
    }
}

/**
 * 浏览页搜索会话态（进程级保活）。
 *
 * 切去书架/历史/下载等其它导航页再切回浏览页时，`BrowseScreen` 会重新进入组合；
 * 若把 `keyword` / `sourceStates` / `searchJob` 放在局部 `remember`，切页就会被重置回浏览历史。
 * 提升到进程级会话对象后，用户搜索完切走再回来仍保留当前搜索词与多源结果，
 * 直到用户手动清空搜索框或点击清除按钮才退回浏览历史。
 */
private object BrowseSearchSession {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val navGate = BrowseNavCommandGate()
    var keyword by mutableStateOf("")
    var sourceStates by mutableStateOf<Map<SourceId, SourceSearchState>>(emptyMap())
    var sourceFilterOptions by mutableStateOf<Map<SourceId, List<List<String>>>>(emptyMap())
    var sourceSearchStarted by mutableStateOf(false)
    var searchJob: Job? = null
    val singleSourceJobs = mutableMapOf<SourceId, Job>()
    // CONSTRAINT: Epoch and per-source op generation prevent stale global search emissions
    // or out-of-order filter/pagination completions from overwriting newer single-source results.
    var searchEpoch: Long = 0L
    val sourceOpGen = mutableMapOf<SourceId, Long>()
    val sourceOverriddenInEpoch = mutableSetOf<SourceId>()

    fun nextSourceOpGen(type: SourceId): Long {
        val next = (sourceOpGen[type] ?: 0L) + 1L
        sourceOpGen[type] = next
        sourceOverriddenInEpoch.add(type)
        return next
    }

    fun clearSearch() {
        searchEpoch++
        searchJob?.cancel()
        searchJob = null
        singleSourceJobs.values.forEach { it.cancel() }
        singleSourceJobs.clear()
        sourceOverriddenInEpoch.clear()
        sourceSearchStarted = false
        sourceStates = emptyMap()
        app.gamanga.desktop.ui.search.SearchStatus.idle()
    }
}

/** 退出搜索二级页时清理搜索词、取消在飞搜索并复位 Dock 搜索动效。 */
internal fun clearBrowseSearchSession() {
    BrowseSearchSession.keyword = ""
    BrowseSearchSession.clearSearch()
}

/**
 * 浏览页（M3）：**浏览历史 → 搜索 → 详情/章节 → 加入书架 / 开读**。
 *
 * ## 三段式信息架构（用户重新定义）
 *
 * | 状态 | 主区显示什么 |
 * |---|---|
 * | 搜索框**空** | 只显示「浏览历史」（[BrowseHistoryPane]）——在浏览页点开过的封面 |
 * | 有字但**没提交** | 只显示「书架」那一行（纯内存过滤，边打边筛） |
 * | **点过**搜索键/回车 | 书架 + 各源分区，**常驻**，直到用户把文字删空 |
 *
 * 之前是「一进来就是一片空白等输入」，用户嫌脏。现在首屏是历史，干净且有用。
 *
 * 浏览历史与阅读进度历史**完全独立**（[app.gamanga.desktop.data.BrowseHistoryStore]）：
 * 只看过简介没读过的书也在这里，历史页（`NavItem.HISTORY`）不受影响。
 *
 * 每条源都有「浏览器兜底」：源站改版或需要登录态时，直接在内嵌浏览器里看。
 */
@Composable
fun BrowseScreen(
    repository: LibraryRepository,
    onOpenBrowser: (url: String, domain: String) -> Unit,
    onRead: (ReaderTarget) -> Unit,
    /** 一次性入页/导航命令（带词搜、直达详情、重按浏览导航收起详情），按唯一 ID 消费。 */
    navCommand: BrowseNavCommand? = null,
    /** 下载管理器（详情页选章下载 / 「已缓存」标记的数据源）。 */
    downloadManager: DownloadManager = AppGraph.downloadManager,
    /** 浏览历史（首屏内容 + 点击记录）。 */
    historyStore: BrowseHistoryStore = AppGraph.browseHistory,
    searchHistoryStore: SearchHistoryStore = AppGraph.searchHistory,
    /** 导航命令已消费回调：上游仅在当前挂起命令 ID 一致时清零，防止误清后续新命令。 */
    onNavCommandConsumed: (commandId: Long) -> Unit = {},
    /** 打开本地书库回调（空态引导按钮使用）。 */
    onOpenLocalLibrary: (() -> Unit)? = null,
    /** 打开「设置 → 扩展 → 插件源」回调（空态引导按钮使用）。 */
    onOpenSourceSettings: (() -> Unit)? = null,
    /** 从多源搜索结果的指定在线源直达该源发现页。 */
    onOpenDiscoverSource: ((SourceId) -> Unit)? = null,
) {
    // 若本次切页带入了外部初始词（如从书架搜索框跳入），同步写入会话态；
    // 否则保留上次切走前的搜索词与多源结果。
    val keyword = BrowseSearchSession.keyword

    // ---- 全局搜索状态（实测）----
    /** 书架条目（简繁归一化后过滤，命中显示在第一排）。 */
    val shelfItems by repository.shelfItems.collectAsState()
    /** 浏览历史：只在浏览页点过的封面，与阅读进度历史无关。 */
    val browseHistory by historyStore.items.collectAsState()
    val searchHistory by searchHistoryStore.items.collectAsState()
    val compiledKeyword = remember(keyword) { ZhSearch.compile(keyword) }
    val shelfHits = remember(shelfItems, compiledKeyword) {
        if (compiledKeyword.isEmpty) emptyList()
        else shelfItems.filter { compiledKeyword.matches(it.entry.title, it.entry.author) }
    }
    /** 各源搜索状态（key 缺省 = 还没搜）。 */
    val sourceStates = BrowseSearchSession.sourceStates
    val sourceFilterOptions = BrowseSearchSession.sourceFilterOptions
    /** 是否已经点过搜索键/回车——没点过时源分区只显示「按回车搜索」。 */
    val sourceSearchStarted = BrowseSearchSession.sourceSearchStarted
    /**
     * 详情二级页宿主。状态机与渲染都在 `ui/detail/DetailHost.kt`。
     *
     * 用户这次要求「在书架页点封面就在书架页内弹出、在阅览页点封面就在阅览页内弹出」——
     * 详情页不能再长在某一个页面里。抽成宿主之后，三个页面各自持有一份 `DetailHostState`，
     * 谁都不再自己维护「选中的书 / 章节 / 多选下载 / 换源目标」这套状态。
     */
    val detail = rememberDetailHostState(repository, downloadManager)

    /**
     * 搜索（改为**全局多源并发**）。
     *
     * 「只有在用户点击了搜索键或者回车键后开始进行漫画源的搜索」——
     * 所以这个方法只由「点搜索键 / 回车」触发，输入文字本身不搜源
     * （书架命中是纯内存过滤，随输入实时更新，见 [shelfHits]）。
     *
     * 用 [app.gamanga.desktop.data.SearchAll]：各源独立协程，谁先回来先显示谁
     * （避免慢源拖住全部结果渲染）。
     */
    fun search(overrideKeyword: String? = null) {
        // CONSTRAINT: 读取实时会话词 BrowseSearchSession.keyword 而非当前帧局部快照 keyword，
        // 避免刚更新 keyword 后同帧调用 search()（点击历史胶囊或推荐页自动搜索）命中旧词或空词。
        val submitted = (overrideKeyword ?: BrowseSearchSession.keyword).trim()
        if (submitted.isEmpty()) return
        searchHistoryStore.record(submitted)
        BrowseSearchSession.searchEpoch++
        val myEpoch = BrowseSearchSession.searchEpoch
        BrowseSearchSession.sourceSearchStarted = true
        BrowseSearchSession.sourceStates = emptyMap()
        // 重复搜索先取消上一批，否则两批结果会混进同一个 map
        BrowseSearchSession.searchJob?.cancel()
        BrowseSearchSession.singleSourceJobs.values.forEach { it.cancel() }
        BrowseSearchSession.singleSourceJobs.clear()
        BrowseSearchSession.sourceOverriddenInEpoch.clear()
        val searchToken = app.gamanga.desktop.ui.search.SearchStatus.beginSearch()
        val activeFilters = BrowseSearchSession.sourceFilterOptions
        BrowseSearchSession.searchJob = BrowseSearchSession.scope.launch {
            try {
                val pendingBatch = LinkedHashMap<SourceId, SourceSearchState>()
                var lastFlushMs = 0L
                fun flushPending(force: Boolean = false) {
                    if (pendingBatch.isEmpty()) return
                    val now = System.currentTimeMillis()
                    if (!force && now - lastFlushMs < 60L) return
                    if (BrowseSearchSession.searchEpoch == myEpoch) {
                        val filtered = pendingBatch.filterKeys { it !in BrowseSearchSession.sourceOverriddenInEpoch }
                        if (filtered.isNotEmpty()) {
                            BrowseSearchSession.sourceStates = BrowseSearchSession.sourceStates + filtered
                        }
                    }
                    pendingBatch.clear()
                    lastFlushMs = now
                }
                app.gamanga.desktop.data.SearchAll.search(
                    keyword = submitted,
                    optionsBySource = activeFilters,
                ).collect { (type, state) ->
                    if (BrowseSearchSession.searchEpoch == myEpoch &&
                        type !in BrowseSearchSession.sourceOverriddenInEpoch
                    ) {
                        pendingBatch[type] = state
                        flushPending(force = state !is SourceSearchState.Loading && pendingBatch.size >= 3)
                    }
                }
                flushPending(force = true)
                // flow 正常收完 = 各源都回来了（或失败）→ 播一次「完成」动效
                app.gamanga.desktop.ui.search.SearchStatus.done(searchToken)
            } finally {
                // 仅当仍是当前世代且被取消时才复位，避免旧任务取消覆写新一轮搜索的 Searching 状态
                if (!currentCoroutineContext().isActive) {
                    app.gamanga.desktop.ui.search.SearchStatus.idle(searchToken)
                }
            }
        }
        // 关键词变了，原来的选中书已经不属于这批结果 → 收回详情面板
        detail.close()
    }

    fun launchSingleSourceSearch(type: SourceId, options: List<List<String>>) {
        val submitted = BrowseSearchSession.keyword.trim()
        if (!BrowseSearchSession.sourceSearchStarted || submitted.isEmpty()) return
        val adapter = Sources.of(type) ?: return
        val myEpoch = BrowseSearchSession.searchEpoch
        val myGen = BrowseSearchSession.nextSourceOpGen(type)
        BrowseSearchSession.singleSourceJobs[type]?.cancel()
        BrowseSearchSession.sourceStates = BrowseSearchSession.sourceStates + (type to SourceSearchState.Loading)
        BrowseSearchSession.singleSourceJobs[type] = BrowseSearchSession.scope.launch {
            val startMs = System.currentTimeMillis()
            val res = try {
                withContext(Dispatchers.IO) {
                    app.gamanga.desktop.data.SearchAll.searchOne(adapter, submitted, options)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                SourceSearchState.Failed(
                    message = t.message?.takeIf { it.isNotBlank() } ?: (t::class.simpleName ?: "搜索失败"),
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                )
            }
            if (BrowseSearchSession.searchEpoch == myEpoch && BrowseSearchSession.sourceOpGen[type] == myGen) {
                BrowseSearchSession.sourceStates = BrowseSearchSession.sourceStates + (type to res)
            }
        }
    }

    fun refreshSource(type: SourceId) {
        if (BrowseSearchSession.sourceStates[type] is SourceSearchState.Loading) return
        launchSingleSourceSearch(type, BrowseSearchSession.sourceFilterOptions[type].orEmpty())
    }

    fun applySourceFilters(type: SourceId, options: List<List<String>>) {
        val nextMap = if (options.isEmpty()) {
            BrowseSearchSession.sourceFilterOptions - type
        } else {
            BrowseSearchSession.sourceFilterOptions + (type to options)
        }
        BrowseSearchSession.sourceFilterOptions = nextMap
        launchSingleSourceSearch(type, options)
    }

    fun loadMoreForSource(type: SourceId) {
        val submitted = BrowseSearchSession.keyword.trim()
        val current = BrowseSearchSession.sourceStates[type] as? SourceSearchState.Success ?: return
        if (!current.hasMore || current.loadingMore || submitted.isEmpty()) return
        val adapter = Sources.of(type) ?: return
        val options = BrowseSearchSession.sourceFilterOptions[type].orEmpty()
        val myEpoch = BrowseSearchSession.searchEpoch
        val myGen = BrowseSearchSession.nextSourceOpGen(type)
        BrowseSearchSession.singleSourceJobs[type]?.cancel()
        BrowseSearchSession.sourceStates = BrowseSearchSession.sourceStates + (type to current.copy(loadingMore = true))
        BrowseSearchSession.singleSourceJobs[type] = BrowseSearchSession.scope.launch {
            val updated = try {
                withContext(Dispatchers.IO) {
                    app.gamanga.desktop.data.SearchAll.loadNextPage(adapter, submitted, current, options)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                current.copy(loadingMore = false)
            }
            if (BrowseSearchSession.searchEpoch == myEpoch && BrowseSearchSession.sourceOpGen[type] == myGen) {
                BrowseSearchSession.sourceStates = BrowseSearchSession.sourceStates + (type to updated)
            }
        }
    }

    LaunchedEffect(navCommand?.id) {
        val cmd = navCommand ?: return@LaunchedEffect
        val action = BrowseSearchSession.navGate.consume(cmd)
        when (action) {
            is BrowseNavAction.FillAndSearch -> {
                BrowseSearchSession.keyword = action.keyword
                search(overrideKeyword = action.keyword)
            }
            is BrowseNavAction.FillOnlyAndClearSearch -> {
                BrowseSearchSession.keyword = action.keyword
                BrowseSearchSession.clearSearch()
            }
            is BrowseNavAction.OpenDetail -> {
                detail.open(action.manga, action.source)
            }
            BrowseNavAction.CloseDetail -> {
                detail.closeIfOpen()
            }
            null -> Unit
        }
        onNavCommandConsumed(cmd.id)
    }

    /** 删除/清空浏览历史后，等 6 秒回撤窗口过期再清理不再被引用的本地封面缓存。 */
    fun scheduleCoverCleanup(deletedUrls: List<String?>) {
        val urls = deletedUrls.filterNotNull().filter { it.isNotBlank() }
        if (urls.isEmpty()) return
        BrowseSearchSession.scope.launch {
            delay(6500L)
            withContext(Dispatchers.IO) {
                val active = CoverCache.collectActiveCoverUrls(repository, historyStore, downloadManager)
                CoverCache.evictIfUnreferenced(urls, active)
            }
        }
    }

    /**
     * 书架命中被点开（：顺手记进浏览历史）。
     *
     * 「浏览历史只记录在浏览页点过的漫画封面，包括在浏览页点过的书架漫画封面」——
     * 所以记录点就在**这里**，而不是在书架页的点击回调里。
     */
    fun openShelfHit(item: LibraryRepository.ShelfItem) {
        historyStore.record(
            BrowseHistoryEntry(
                source = item.entry.source,
                sourceMangaId = item.entry.sourceMangaId,
                title = item.entry.title,
                coverUrl = item.entry.coverUrl,
                author = item.entry.author,
            )
        )
        detail.open(
            SourceManga(
                sourceId = item.entry.sourceMangaId,
                title = item.entry.title,
                coverUrl = item.entry.coverUrl,
                author = item.entry.author,
            ),
            item.entry.source,
        )
    }

    /** 源站搜索结果被点开（同样记进浏览历史）。 */
    fun openSourceHit(type: SourceId, manga: SourceManga) {
        historyStore.record(
            BrowseHistoryEntry(
                source = type,
                sourceMangaId = manga.sourceId,
                title = manga.title,
                coverUrl = manga.coverUrl,
                author = manga.author,
            )
        )
        detail.open(manga, type)
    }

    /**
     * 浏览历史里的封面被点开。
     *
     * 再点一次会把它**提到最前**（[BrowseHistoryStore.record] 的去重语义），
     * 这正是「最近浏览」该有的行为。
     */
    fun openHistoryEntry(entry: BrowseHistoryEntry) {
        historyStore.record(entry)
        detail.open(
            SourceManga(
                sourceId = entry.sourceMangaId,
                title = entry.title,
                coverUrl = entry.coverUrl,
                author = entry.author,
            ),
            entry.source,
        )
    }

    // 「点搜索框外面就失焦」：页面根记下自己在窗口里的位置，搜索栏记下自己的矩形，
    // 按下点落在栏外就 clearFocus（「点击其他任意地方无法关闭输入文本的状态」）
    val searchBounds = rememberSearchBarBounds()
    val density = LocalDensity.current
    val topBarHidePx = remember(density) {
        with(density) { (app.gamanga.desktop.ui.search.SearchBarTopInset + 68.dp).toPx() }
    }
    val topBarOffsetPx = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(keyword.isBlank(), sourceSearchStarted, browseHistory.isEmpty() && searchHistory.isEmpty()) {
        topBarOffsetPx.floatValue = 0f
    }
    val topBarNestedScroll = remember(topBarHidePx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val dy = available.y
                if (dy != 0f) {
                    topBarOffsetPx.floatValue = (topBarOffsetPx.floatValue + dy).coerceIn(-topBarHidePx, 0f)
                }
                return Offset.Zero
            }
        }
    }
    val floatingContentTopPad = app.gamanga.desktop.ui.search.SearchBarTopInset + 64.dp
    // 详情二级页必须挂在与整个页面同级的根 Box 上（覆盖顶栏与底边），
    // 这样点顶部搜索栏区域可以正常收回详情页，且底边不会漏出 20dp 的下层网格画面。
    Box(
        Modifier
            .fillMaxSize()
            .dismissSearchFocusOnOutsidePress(searchBounds),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .nestedScroll(topBarNestedScroll),
        ) {
            when {
                // ① 搜索框空 → 浏览历史（首屏）
                keyword.isBlank() -> BrowseHistoryPane(
                    items = browseHistory,
                    searchHistory = searchHistory,
                    onPickSearchKeyword = { picked ->
                        BrowseSearchSession.keyword = picked
                        search()
                    },
                    onDeleteSearchKeyword = { kw -> searchHistoryStore.remove(kw) },
                    onClearSearchHistory = { searchHistoryStore.clear() },
                    onRestoreSearchHistory = { kws -> searchHistoryStore.restore(kws) },
                    onOpen = { entry -> openHistoryEntry(entry) },
                    onDelete = { keys ->
                        val urls = browseHistory.filter { it.key in keys }.map { it.coverUrl }
                        historyStore.removeAll(keys)
                        scheduleCoverCleanup(urls)
                    },
                    onClearAll = {
                        val urls = browseHistory.map { it.coverUrl }
                        historyStore.clear()
                        scheduleCoverCleanup(urls)
                    },
                    // 删 / 清空都能回撤。回撤条由历史面板自己显示，
                    // 这里只负责把条目塞回 store（`restore` 按 visitedAt 重排）。
                    onRestore = { entries -> historyStore.restore(entries) },
                    topContentPadding = floatingContentTopPad,
                )
                // ② 有字但没提交 → 只有书架那一行（传空源列表并关闭空态卡片，不另加弹窗干扰输入）
                !sourceSearchStarted -> GlobalSearchPane(
                    query = keyword,
                    shelfHits = shelfHits,
                    sourceTypes = emptyList(),
                    sourceStates = emptyMap(),
                    onOpenShelf = { item -> openShelfHit(item) },
                    onOpenSource = { _, _ -> },
                    onOpenBrowser = onOpenBrowser,
                    showEmptySourcesHint = false,
                    topContentPadding = floatingContentTopPad,
                )
                // ③ 提交过 → 书架 + 各源，常驻到文字被删空
                else -> {
                    val sourcesGeneration by Sources.generation.collectAsState()
                    var pinnedSourceOrder by remember(repository) {
                        mutableStateOf(parsePinnedSearchSources(repository.getPref(PREF_PINNED_SEARCH_SOURCES)))
                    }
                    val orderedSources = remember(sourcesGeneration, pinnedSourceOrder) {
                        orderSearchSources(Sources.all().map { it.id }, pinnedSourceOrder)
                    }
                    val pinnedSet = remember(pinnedSourceOrder) { pinnedSourceOrder.toSet() }
                    GlobalSearchPane(
                        query = keyword,
                        shelfHits = shelfHits,
                        sourceTypes = orderedSources,
                        sourceStates = sourceStates,
                        onOpenShelf = { item -> openShelfHit(item) },
                        onOpenSource = { type, manga -> openSourceHit(type, manga) },
                        onOpenBrowser = onOpenBrowser,
                        onOpenLocalLibrary = onOpenLocalLibrary,
                        onOpenSourceSettings = onOpenSourceSettings,
                        topContentPadding = floatingContentTopPad,
                        showEmptySourcesHint = true,
                        sourceFilterOptions = sourceFilterOptions,
                        onApplySourceFilters = ::applySourceFilters,
                        onLoadMoreSource = ::loadMoreForSource,
                        onRefreshSource = ::refreshSource,
                        onOpenDiscover = onOpenDiscoverSource,
                        pinnedSources = pinnedSet,
                        onTogglePinSource = { target ->
                            val next = togglePinnedSearchSource(pinnedSourceOrder, target)
                            pinnedSourceOrder = next
                            runCatching {
                                repository.setPref(
                                    PREF_PINNED_SEARCH_SOURCES,
                                    next.joinToString("\n") { it.raw },
                                )
                            }
                        },
                    )
                }
            }
        }

        // 与书架页保持一致的浮层折叠搜索栏：下滑收起到顶外，回拉滚轮立刻滑出
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = app.gamanga.desktop.ui.search.SearchBarTopInset)
                .graphicsLayer {
                    val offset = topBarOffsetPx.floatValue
                    translationY = offset
                    alpha = if (topBarHidePx > 0f) (1f + offset / topBarHidePx).coerceIn(0f, 1f) else 1f
                },
        ) {
            SearchTopBar(
                query = keyword,
                onQueryChange = { next ->
                    BrowseSearchSession.keyword = next
                    // CONSTRAINT: 空词清理仅响应真实用户输入清空，不通过 LaunchedEffect(keyword.isBlank()) 触发，
                    // 避免首帧捕获旧空词取消刚由一次性导航命令启动的自动搜索。
                    if (BrowseSearchSession.navGate.shouldClearSearchOnUserInput(next)) {
                        BrowseSearchSession.clearSearch()
                    }
                },
                onSearch = { search() },
                // 从书架跳过来要能直接接着打字（「跳转后搜索框就没激活」）
                autoFocus = true,
                // 有内容、还没提交 → 搜索栏最右端浮出回车小图标；提交后切换为 × 一键清除搜索词
                showEnterAction = keyword.isNotBlank() && !sourceSearchStarted,
                showClearAction = keyword.isNotBlank() && sourceSearchStarted,
                onClear = {
                    clearBrowseSearchSession()
                },
                bounds = searchBounds,
            )
        }

        // 详情二级页：全窗口覆盖（含顶栏与底边），点任意遮罩区均可收回且底部贴齐无漏缝
        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

private const val PREF_PINNED_SEARCH_SOURCES = "browse.pinnedSources"

internal fun parsePinnedSearchSources(raw: String?): List<SourceId> = raw
    .orEmpty()
    .lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()
    .map { SourceId(it) }
    .toList()

internal fun togglePinnedSearchSource(current: List<SourceId>, target: SourceId): List<SourceId> =
    if (target in current) current.filterNot { it == target } else current + target

internal fun orderSearchSources(
    allSources: List<SourceId>,
    pinnedOrder: List<SourceId>,
): List<SourceId> {
    if (pinnedOrder.isEmpty()) return allSources
    val available = allSources.toSet()
    val validPinned = pinnedOrder.distinct().filter { it in available }
    if (validPinned.isEmpty()) return allSources
    val pinnedSet = validPinned.toSet()
    return validPinned + allSources.filterNot { it in pinnedSet }
}

/**
 * 章节在章节列表里的显示下标（定位 / 高亮共用）。
 *
 * 倒序显示时列表是升序列表的镜像：第 1 话在最后一行。直接用阅读进度的下标
 * 会定位到对称的另一头。进度不存在（[index] < 0）返回 -1，调用方跳过定位。
 */
internal fun chapterDisplayIndex(index: Int, chapterCount: Int, desc: Boolean): Int {
    if (index < 0 || chapterCount <= 0) return -1
    val clamped = index.coerceAtMost(chapterCount - 1)
    return if (desc) chapterCount - 1 - clamped else clamped
}
