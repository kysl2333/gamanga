package app.gamanga.desktop.ui.discover

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softAnimatedDropShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.plugin.PluginLifecycleState
import app.gamanga.desktop.plugin.PluginManager
import app.gamanga.desktop.source.DiscoverSectionLayout
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceDiscoverCategorySchema
import app.gamanga.desktop.source.SourceDiscoverFilter
import app.gamanga.desktop.source.SourceDiscoverPage
import app.gamanga.desktop.source.SourceDiscoverSchema
import app.gamanga.desktop.source.SourceDiscoverSection
import app.gamanga.desktop.source.SourceDiscoverTab
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.search.SearchBarTopInset
import app.gamanga.desktop.ui.search.SearchTopBar
import app.gamanga.desktop.ui.search.dismissSearchFocusOnOutsidePress
import app.gamanga.desktop.ui.search.rememberSearchBarBounds
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockReservedHeight
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.random.Random

internal data class FrequentChannelRecord(
    val sourceId: String,
    val tabId: String,
    val tabTitle: String,
    val visits: Int,
    val lastVisitedMs: Long,
)

/** 发现页跨切页会话缓存，避免在书架 / 浏览 / 发现之间切换时重复拉取或出现空白帧。 */
internal object DiscoverSession {
    private const val PREF_FREQUENT_CHANNELS = "discover.frequentChannels"
    private const val PREF_LAST_HERO_SOURCE_ID = "discover.lastHeroSourceId"
    private const val MAX_FREQUENT_RECORDS = 24

    val sessionHeroSeed: Long = System.nanoTime() xor Random.nextLong()
    var lastLaunchHeroSourceId: String? by mutableStateOf(null)
    var lastHeroLoaded: Boolean by mutableStateOf(false)
    var selectedSourceId: SourceId? by mutableStateOf(null)
    var lockedHeroSourceId: SourceId? by mutableStateOf(null)
    var randomSeed: Int by mutableIntStateOf(1)
    var lockedRandomWalkSeed: Int by mutableIntStateOf(0)
    var lockedRandomWalkEntries: List<RandomWalkEntry> by mutableStateOf(emptyList())
    val selectedTabBySource = mutableStateMapOf<SourceId, String>()
    val selectedFiltersByTab = mutableStateMapOf<String, Map<String, String>>()
    val selectedCategoryBySource = mutableStateMapOf<SourceId, Pair<String, String?>>()
    val selectedCategoryOptionsBySource = mutableStateMapOf<SourceId, Map<Int, String>>()
    val selectedRankingBySource = mutableStateMapOf<SourceId, String>()
    val overviewCache = mutableStateMapOf<SourceId, DiscoverLoadState>()
    val tabCache = mutableStateMapOf<String, DiscoverLoadState>()
    val overviewSeqBySource = mutableMapOf<SourceId, Int>()
    val tabSeqByKey = mutableMapOf<String, Int>()
    val overviewInFlight = mutableSetOf<SourceId>()
    val tabInFlight = mutableSetOf<String>()
    val frequentChannels = mutableStateListOf<FrequentChannelRecord>()
    var frequentLoaded: Boolean = false
    private val prefPersistMutex = Mutex()
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val overviewLoadSem = Semaphore(8)
    private val coverPrewarmScope = loadScope
    private val coverPrewarmSem = Semaphore(6)
    private val coverPrewarmInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val overviewStateLock = Any()
    @Volatile
    private var latestFrequentSerialized: String? = null

    fun ensureOverviewLoaded(adapter: SourceAdapter) {
        val shouldStart = synchronized(overviewStateLock) {
            val cached = overviewCache[adapter.id]
            val inFlight = adapter.id in overviewInFlight
            val needsLoad = cached == null || (cached is DiscoverLoadState.Loading && !inFlight)
            if (needsLoad && !inFlight) {
                overviewInFlight.add(adapter.id)
                true
            } else {
                false
            }
        }
        if (!shouldStart) return
        // CONSTRAINT: 使用跨重组存活的独立 loadScope 加载总览，防止冷启动动态注册插件引起 sources 列表变化时连环取消在飞请求。
        loadScope.launch {
            overviewLoadSem.withPermit {
                loadOverviewForSource(adapter)
            }
        }
    }

    fun nextOverviewSeq(sourceId: SourceId): Int = synchronized(overviewStateLock) {
        val seq = (overviewSeqBySource[sourceId] ?: 0) + 1
        overviewSeqBySource[sourceId] = seq
        overviewInFlight.add(sourceId)
        seq
    }

    fun isCurrentOverviewSeq(sourceId: SourceId, seq: Int): Boolean = synchronized(overviewStateLock) {
        overviewSeqBySource[sourceId] == seq
    }

    fun invalidateSource(sourceId: SourceId) {
        clearSource(sourceId)
    }

    fun finishOverviewSeq(sourceId: SourceId, seq: Int) {
        synchronized(overviewStateLock) {
            if (overviewSeqBySource[sourceId] == seq) {
                overviewInFlight.remove(sourceId)
            }
        }
    }

    /**
     * 在发现页总览拿到新数据时立即后台预热前 6 张封面落盘，
     * 避免采用短效预签名 URL 或会话 Cookie 的插件在用户稍后滚到底部时因链接过期而无法出图。
     */
    fun prewarmOverviewCovers(sourceId: SourceId, state: DiscoverLoadState.Ready) {
        if (sourceId.isLocal) return
        val urls = extractRenderablePreviewComics(state)
            .mapNotNull { it.coverUrl?.takeIf { u -> u.startsWith("http://", true) || u.startsWith("https://", true) } }
            .distinct()
            .take(6)
        if (urls.isEmpty()) return
        urls.forEach { url ->
            if (CoverCache.peekLocalUri(url) != null) return@forEach
            if (!coverPrewarmInFlight.add(url)) return@forEach
            coverPrewarmScope.launch {
                try {
                    coverPrewarmSem.withPermit {
                        CoverCache.resolve(url, sourceId)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                } finally {
                    coverPrewarmInFlight.remove(url)
                }
            }
        }
    }

    private fun sanitizePrefField(raw: String): String =
        raw.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim()

    fun tabCacheKey(sourceId: SourceId, tabId: String, filters: Map<String, String>): String {
        val filterSig = filters.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
        return "${sourceId.raw}|$tabId|$filterSig"
    }

    fun clearSource(sourceId: SourceId) {
        synchronized(overviewStateLock) {
            overviewSeqBySource[sourceId] = (overviewSeqBySource[sourceId] ?: 0) + 1
            overviewCache.remove(sourceId)
            overviewInFlight.remove(sourceId)
        }
        val prefix = "${sourceId.raw}|"
        tabSeqByKey.keys.filter { it.startsWith(prefix) }.forEach { key ->
            tabSeqByKey[key] = (tabSeqByKey[key] ?: 0) + 1
        }
        tabInFlight.removeAll { it.startsWith(prefix) }
        tabCache.keys.filter { it.startsWith(prefix) }.forEach { tabCache.remove(it) }
    }

    suspend fun ensureFrequentLoaded(repository: LibraryRepository) {
        if (!lastHeroLoaded) {
            val savedHero = withContext(Dispatchers.IO) {
                runCatching { repository.getPref(PREF_LAST_HERO_SOURCE_ID) }.getOrNull()
            }?.trim()?.takeIf { it.isNotEmpty() }
            if (!lastHeroLoaded) {
                lastLaunchHeroSourceId = savedHero
                lastHeroLoaded = true
            }
        }
        if (frequentLoaded) return
        val raw = withContext(Dispatchers.IO) {
            runCatching { repository.getPref(PREF_FREQUENT_CHANNELS) }.getOrNull()
        }.orEmpty()
        val parsed = raw.lineSequence()
            .mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 5) return@mapNotNull null
                val src = parts[0].trim()
                val tab = parts[1].trim()
                val title = parts[2].trim()
                val visits = parts[3].toIntOrNull() ?: return@mapNotNull null
                val ts = parts[4].toLongOrNull() ?: 0L
                if (src.isEmpty() || title.isEmpty() || visits <= 0) null
                else FrequentChannelRecord(src, tab, title, visits, ts)
            }
            .sortedWith(compareByDescending<FrequentChannelRecord> { it.visits }.thenByDescending { it.lastVisitedMs })
            .take(MAX_FREQUENT_RECORDS)
            .toList()
        if (!frequentLoaded) {
            frequentLoaded = true
            val merged = LinkedHashMap<String, FrequentChannelRecord>()
            for (rec in parsed) {
                merged["${rec.sourceId}\t${rec.tabId}"] = rec
            }
            for (rec in frequentChannels) {
                val key = "${rec.sourceId}\t${rec.tabId}"
                val prev = merged[key]
                merged[key] = if (prev == null) {
                    rec
                } else {
                    prev.copy(
                        tabTitle = rec.tabTitle,
                        visits = prev.visits + rec.visits,
                        lastVisitedMs = maxOf(prev.lastVisitedMs, rec.lastVisitedMs),
                    )
                }
            }
            val sorted = merged.values
                .sortedWith(compareByDescending<FrequentChannelRecord> { it.visits }.thenByDescending { it.lastVisitedMs })
                .take(MAX_FREQUENT_RECORDS)
            frequentChannels.clear()
            frequentChannels.addAll(sorted)
        }
    }

    fun recordHeroSource(
        repository: LibraryRepository,
        scope: CoroutineScope,
        sourceId: SourceId,
    ) {
        val raw = sourceId.raw.trim()
        if (raw.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            runCatching { repository.setPref(PREF_LAST_HERO_SOURCE_ID, raw) }
        }
    }

    fun recordChannelVisit(
        repository: LibraryRepository,
        scope: CoroutineScope,
        sourceId: SourceId,
        tabId: String,
        tabTitle: String,
    ) {
        val cleanSourceId = sanitizePrefField(sourceId.raw)
        val cleanTitle = sanitizePrefField(tabTitle)
        val cleanTabId = sanitizePrefField(tabId)
        if (cleanSourceId.isEmpty() || cleanTitle.isEmpty()) return
        val now = System.currentTimeMillis()
        val idx = frequentChannels.indexOfFirst { it.sourceId == cleanSourceId && it.tabId == cleanTabId }
        val updated = if (idx >= 0) {
            val prev = frequentChannels[idx]
            prev.copy(tabTitle = cleanTitle, visits = prev.visits + 1, lastVisitedMs = now)
        } else {
            FrequentChannelRecord(
                sourceId = cleanSourceId,
                tabId = cleanTabId,
                tabTitle = cleanTitle,
                visits = 1,
                lastVisitedMs = now,
            )
        }
        if (idx >= 0) frequentChannels[idx] = updated else frequentChannels.add(updated)
        val sorted = frequentChannels
            .sortedWith(compareByDescending<FrequentChannelRecord> { it.visits }.thenByDescending { it.lastVisitedMs })
            .take(MAX_FREQUENT_RECORDS)
        frequentChannels.clear()
        frequentChannels.addAll(sorted)
        latestFrequentSerialized = sorted.joinToString("\n") {
            "${it.sourceId}\t${it.tabId}\t${it.tabTitle}\t${it.visits}\t${it.lastVisitedMs}"
        }
        scope.launch(Dispatchers.IO) {
            prefPersistMutex.withLock {
                val payload = latestFrequentSerialized ?: return@withLock
                runCatching { repository.setPref(PREF_FREQUENT_CHANNELS, payload) }
            }
        }
    }
}

internal sealed class DiscoverLoadState {
    data object Loading : DiscoverLoadState()
    data class Ready(
        val page: SourceDiscoverPage,
        val currentPage: Int = 1,
        val loadingMore: Boolean = false,
        val loadMoreError: String? = null,
    ) : DiscoverLoadState()
    data class Failed(val message: String) : DiscoverLoadState()
}

private const val CATEGORY_TAB_ID = "__gamanga_category__"
private const val RANKING_TAB_ID = "__gamanga_ranking__"
private val BentoMaxWidth = Tokens.Layout.WideContentMaxWidth
private val BentoCardRadius = 20.dp

private fun defaultDiscoverTabId(adapter: SourceAdapter): String {
    val schema = adapter.discoverSchema
    return schema.tabs.firstOrNull()?.id
        ?: if (schema.category?.parts?.isNotEmpty() == true) CATEGORY_TAB_ID
        else if (schema.category?.rankingOptions?.isNotEmpty() == true) RANKING_TAB_ID
        else ""
}

private fun defaultDiscoverTabTitle(adapter: SourceAdapter, tabId: String): String = when (tabId) {
    CATEGORY_TAB_ID -> adapter.discoverSchema.category?.title ?: "分类"
    RANKING_TAB_ID -> "榜单"
    else -> adapter.discoverSchema.tabs.firstOrNull { it.id == tabId }?.title
        ?: adapter.discoverSchema.tabs.firstOrNull()?.title
        ?: adapter.discoverSchema.category?.title
        ?: "发现"
}

internal data class RandomWalkEntry(
    val sourceId: SourceId,
    val sourceName: String,
    val manga: SourceManga,
)

private data class FrequentChannelDisplayItem(
    val sourceId: SourceId,
    val sourceName: String,
    val tabId: String,
    val tabTitle: String,
    val visits: Int,
)

/**
 * 插件发现页（Apple Bento Grid 便当盒融合版）。
 *
 * - 总览页采用非对称双栏（主题色「今日精选」卡 + 素雅单色「常逛频道」卡）、全宽「随机漫步」跨源 6 部卡片条与下方各源全宽 6 列封面墙；
 * - 单源钻取视图采用紧凑浮动操作条与自适应无框封面墙，并支持多分区 Bento 卡片；
 * - 同时兼容 Venera `explore` / `category` / `categoryComics` 与 Gamanga 原生灵活 `discover` 扩展；
 * - 顶部搜索栏与浏览页保持一致，输入或提交后直接跳转到浏览搜索页。
 */
@Composable
fun DiscoverScreen(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
    onJumpToBrowseSearch: (keyword: String, autoSubmit: Boolean) -> Unit,
    onOpenSourceSettings: (() -> Unit)? = null,
    targetSourceId: SourceId? = null,
    onTargetSourceConsumed: () -> Unit = {},
    historyStore: BrowseHistoryStore = AppGraph.browseHistory,
) {
    val sourcesGeneration by Sources.generation.collectAsState()
    val pluginLifecycle by PluginManager.lifecycleState.collectAsState()
    val discoverSources = remember(sourcesGeneration) {
        Sources.all().filter { !it.id.isLocal && !it.id.isSelfHosted && it.discoverSchema.isAvailable }
    }

    LaunchedEffect(repository) {
        DiscoverSession.ensureFrequentLoaded(repository)
    }

    LaunchedEffect(targetSourceId, discoverSources, pluginLifecycle) {
        if (targetSourceId == null) return@LaunchedEffect
        val matched = discoverSources.any { it.id == targetSourceId }
        if (matched) {
            DiscoverSession.selectedSourceId = targetSourceId
            onTargetSourceConsumed()
        } else if (discoverSources.isNotEmpty() && pluginLifecycle != PluginLifecycleState.LOADING) {
            onTargetSourceConsumed()
        }
    }

    val activeSource = remember(DiscoverSession.selectedSourceId, discoverSources) {
        val currentId = DiscoverSession.selectedSourceId
        if (currentId == null) null else discoverSources.firstOrNull { it.id == currentId }
    }
    // CONSTRAINT: 校验已选源是否仍存在时直接比对 discoverSources，禁止捕获上一帧局部 activeSource，
    // 否则外部通过 targetSourceId 写入 selectedSourceId 的同一帧会因 activeSource 仍为 null 而被立刻清空回总览。
    LaunchedEffect(DiscoverSession.selectedSourceId, discoverSources) {
        val currentId = DiscoverSession.selectedSourceId
        if (currentId != null && discoverSources.none { it.id == currentId }) {
            DiscoverSession.selectedSourceId = null
        }
    }

    var searchInput by remember { mutableStateOf("") }
    val searchBounds = rememberSearchBarBounds()
    val detailHostState = rememberDetailHostState(repository, downloadManager)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val topBarHidePx = remember(density) { with(density) { (SearchBarTopInset + 68.dp).toPx() } }
    val topBarOffsetPx = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(activeSource?.id, discoverSources.isEmpty()) {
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
    val floatingContentTopPad = SearchBarTopInset + 64.dp

    Box(
        Modifier
            .fillMaxSize()
            .dismissSearchFocusOnOutsidePress(searchBounds),
    ) {
        if (discoverSources.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = floatingContentTopPad),
            ) {
                when (pluginLifecycle) {
                    PluginLifecycleState.SHUTTING_DOWN -> {
                        Spacer(Modifier.fillMaxSize())
                    }
                    PluginLifecycleState.LOADING -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 40.dp, vertical = 24.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            BentoSurfaceCard(
                                modifier = Modifier
                                    .widthIn(max = BentoMaxWidth)
                                    .fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 36.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    SmoothLoadingArc(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = Tokens.Color.Indicator,
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    MixText(
                                        text = "正在加载漫画源插件…",
                                        color = Tokens.Color.TextSecondary,
                                        fontSize = 13.sp,
                                        style = Tokens.Type.Caption.toTextStyle(),
                                    )
                                }
                            }
                        }
                    }
                    else -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 40.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            DiscoverEmptySourcesBento(
                                onOpenSourceSettings = onOpenSourceSettings,
                                onOpenBrowseSearch = { onJumpToBrowseSearch("", false) },
                                modifier = Modifier
                                    .widthIn(max = BentoMaxWidth)
                                    .fillMaxWidth()
                                    .padding(top = 18.dp),
                            )
                        }
                    }
                }
            }
        } else {
            val headerContent: @Composable () -> Unit = {
                DiscoverHeaderRow(
                    activeSource = activeSource,
                    sources = discoverSources,
                    onSelectSource = { sourceId ->
                        if (sourceId != null) {
                            val target = discoverSources.firstOrNull { it.id == sourceId }
                            val tabId = DiscoverSession.selectedTabBySource[sourceId]
                                ?: target?.let { defaultDiscoverTabId(it) }
                                ?: ""
                            val tabTitle = target?.let { defaultDiscoverTabTitle(it, tabId) } ?: "发现"
                            DiscoverSession.recordChannelVisit(repository, scope, sourceId, tabId, tabTitle)
                        }
                        DiscoverSession.selectedSourceId = sourceId
                    },
                    modifier = Modifier
                        .widthIn(max = BentoMaxWidth)
                        .fillMaxWidth(),
                )
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .nestedScroll(topBarNestedScroll),
            ) {
                fun openComicDetail(sourceId: SourceId, manga: SourceManga) {
                    historyStore.record(
                        BrowseHistoryEntry(
                            source = sourceId,
                            sourceMangaId = manga.sourceId,
                            title = manga.title,
                            coverUrl = manga.coverUrl,
                            author = manga.author,
                        ),
                    )
                    detailHostState.open(manga = manga, type = sourceId)
                }

                if (activeSource == null) {
                    DiscoverOverviewBentoContent(
                        sources = discoverSources,
                        topContentPadding = floatingContentTopPad,
                        headerContent = headerContent,
                        onSelectSource = { sourceId, tabId, tabTitle ->
                            val target = discoverSources.firstOrNull { it.id == sourceId }
                            val resolvedTabId = tabId?.takeIf { it.isNotBlank() }
                                ?: target?.let { defaultDiscoverTabId(it) }
                                ?: ""
                            val resolvedTitle = tabTitle?.takeIf { it.isNotBlank() }
                                ?: target?.let { defaultDiscoverTabTitle(it, resolvedTabId) }
                                ?: "发现"
                            if (resolvedTabId.isNotEmpty()) {
                                DiscoverSession.selectedTabBySource[sourceId] = resolvedTabId
                            }
                            DiscoverSession.recordChannelVisit(repository, scope, sourceId, resolvedTabId, resolvedTitle)
                            DiscoverSession.selectedSourceId = sourceId
                        },
                        onOpenDetail = { sourceId, manga ->
                            openComicDetail(sourceId, manga)
                        },
                        onRefreshSource = { adapter ->
                            DiscoverSession.clearSource(adapter.id)
                            scope.launch {
                                loadOverviewForSource(adapter)
                            }
                        },
                        onPersistHeroSource = { sourceId ->
                            DiscoverSession.recordHeroSource(repository, scope, sourceId)
                        },
                    )
                } else {
                    SingleSourceDiscoverContent(
                        adapter = activeSource,
                        topContentPadding = floatingContentTopPad,
                        headerContent = headerContent,
                        showBackToOverview = discoverSources.size > 1,
                        onBackToOverview = { DiscoverSession.selectedSourceId = null },
                        onRecordChannelVisit = { tabId, tabTitle ->
                            DiscoverSession.recordChannelVisit(repository, scope, activeSource.id, tabId, tabTitle)
                        },
                        onOpenDetail = { manga ->
                            openComicDetail(activeSource.id, manga)
                        },
                        onOpenBrowser = {
                            val url = activeSource.searchWebUrl("")
                                ?: activeSource.loginWebUrl()
                                ?: SourceRegistry.loginUrlFor(activeSource.id)
                            if (!url.isNullOrBlank()) {
                                val domain = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
                                onOpenBrowser(url, domain)
                            }
                        },
                        onJumpToSearch = { kw -> onJumpToBrowseSearch(kw, true) },
                    )
                }
            }
        }

        // 与书架页保持一致的浮层折叠搜索栏：下滑收起到顶外，回拉滚轮立刻滑出
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = SearchBarTopInset)
                .graphicsLayer {
                    val offset = topBarOffsetPx.floatValue
                    translationY = offset
                    alpha = if (topBarHidePx > 0f) (1f + offset / topBarHidePx).coerceIn(0f, 1f) else 1f
                },
        ) {
            SearchTopBar(
                query = searchInput,
                onQueryChange = { next ->
                    searchInput = next
                    if (next.isNotBlank()) {
                        searchInput = ""
                        onJumpToBrowseSearch(next, false)
                    }
                },
                onSearch = {
                    val kw = searchInput.trim()
                    searchInput = ""
                    onJumpToBrowseSearch(kw, kw.isNotEmpty())
                },
                autoFocus = false,
                showEnterAction = searchInput.isNotBlank(),
                showClearAction = false,
                onClear = { searchInput = "" },
                bounds = searchBounds,
            )
        }

        DetailHost(
            state = detailHostState,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DiscoverHeaderRow(
    activeSource: SourceAdapter?,
    sources: List<SourceAdapter>,
    onSelectSource: (SourceId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier) {
        val stacked = maxWidth < 820.dp
        val titleText = if (activeSource == null) "今日发现总览" else "${activeSource.displayName} · 发现与分类"
        val subText = if (activeSource == null) {
            "汇总已启用 ${sources.size} 个插件源 · 顶部源栏支持滚轮横滑与拖拽"
        } else {
            "单源完整钻取视图：支持插件自定义频道、分类筛选与分页加载"
        }
        val listState = rememberLazyListState()

        val scopePillBar: @Composable (Modifier) -> Unit = { barMod ->
            val pillBarShape = RoundedCornerShape(Tokens.Radius.Capsule)
            Box(
                modifier = barMod
                    .softDropShadow(
                        elevation = 6.dp,
                        cornerRadius = Tokens.Radius.Capsule,
                        offsetY = 2.dp,
                        color = Color(0x14000000),
                    )
                    .clip(pillBarShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, pillBarShape)
                    .onPointerEvent(PointerEventType.Scroll) { event ->
                        val change = event.changes.firstOrNull() ?: return@onPointerEvent
                        val deltaY = change.scrollDelta.y
                        val deltaX = change.scrollDelta.x
                        val deltaPx = if (kotlin.math.abs(deltaY) >= kotlin.math.abs(deltaX)) {
                            deltaY * 56f
                        } else {
                            deltaX * 56f
                        }
                        val canScroll = (deltaPx > 0f && listState.canScrollForward) ||
                            (deltaPx < 0f && listState.canScrollBackward)
                        if (canScroll) {
                            listState.dispatchRawDelta(deltaPx)
                            change.consume()
                        }
                    }
                    .draggable(
                        orientation = Orientation.Horizontal,
                        state = rememberDraggableState { delta ->
                            listState.dispatchRawDelta(-delta)
                        },
                    )
                    .padding(4.dp),
            ) {
                LazyRow(
                    state = listState,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    item(key = "discover-all") {
                        ScopeCapsulePill(
                            label = "全部源总览",
                            selected = activeSource == null,
                            onClick = { onSelectSource(null) },
                            testTag = "discover-source-all",
                        )
                    }
                    items(sources, key = { it.id.raw }) { adapter ->
                        ScopeCapsulePill(
                            label = adapter.displayName,
                            selected = activeSource?.id == adapter.id,
                            onClick = { onSelectSource(adapter.id) },
                            testTag = "discover-source-${adapter.id.raw}",
                        )
                    }
                }
            }
        }

        if (stacked) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MixText(
                        text = titleText,
                        color = Tokens.Color.TextPrimary,
                        fontSize = 21.sp,
                        style = Tokens.Type.Title.copy(size = 21.sp, weight = FontWeight.Bold).toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    MixText(
                        text = subText,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                        style = Tokens.Type.Caption.toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                scopePillBar(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    MixText(
                        text = titleText,
                        color = Tokens.Color.TextPrimary,
                        fontSize = 22.sp,
                        style = Tokens.Type.Title.copy(size = 22.sp, weight = FontWeight.Bold).toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    MixText(
                        text = subText,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                        style = Tokens.Type.Caption.toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                scopePillBar(Modifier.weight(1f))
            }
        }
    }
}

private suspend fun loadOverviewForSource(adapter: SourceAdapter) {
    val reqSeq = DiscoverSession.nextOverviewSeq(adapter.id)
    val firstTab = adapter.discoverSchema.tabs.firstOrNull()
    val category = adapter.discoverSchema.category
    DiscoverSession.overviewCache[adapter.id] = DiscoverLoadState.Loading
    try {
        val state = try {
            val page = withContext(Dispatchers.IO) {
                when {
                    firstTab != null -> adapter.loadDiscoverTab(tabId = firstTab.id, page = 1)
                    category != null && category.rankingOptions.isNotEmpty() -> {
                        val res = adapter.loadRankingComics(category.rankingOptions.first().value, page = 1)
                        SourceDiscoverPage(comics = res.items, hasMore = res.hasMore, nextCursor = res.nextCursor)
                    }
                    category != null && category.parts.isNotEmpty() -> {
                        val part = category.parts.first()
                        val cat = part.categories.first()
                        val param = part.categoryParams.getOrNull(0)?.takeIf { it.isNotBlank() }
                        val res = adapter.loadCategoryComics(cat, param = param, page = 1)
                        SourceDiscoverPage(comics = res.items, hasMore = res.hasMore, nextCursor = res.nextCursor)
                    }
                    else -> SourceDiscoverPage()
                }
            }
            DiscoverLoadState.Ready(page = page, currentPage = 1)
        } catch (e: CancellationException) {
            // CONSTRAINT: 切页或刷新取消协程时必须撤销残留 Loading，避免再次进入该页永久卡在加载中。
            if (DiscoverSession.isCurrentOverviewSeq(adapter.id, reqSeq)) {
                DiscoverSession.overviewCache.remove(adapter.id)
            }
            throw e
        } catch (t: Throwable) {
            DiscoverLoadState.Failed(
                t.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(100) ?: "加载失败",
            )
        }
        if (DiscoverSession.isCurrentOverviewSeq(adapter.id, reqSeq)) {
            DiscoverSession.overviewCache[adapter.id] = state
            if (state is DiscoverLoadState.Ready) {
                DiscoverSession.prewarmOverviewCovers(adapter.id, state)
            }
        }
    } finally {
        DiscoverSession.finishOverviewSeq(adapter.id, reqSeq)
    }
}

private fun extractPreviewComics(state: DiscoverLoadState?): List<SourceManga> {
    val ready = state as? DiscoverLoadState.Ready ?: return emptyList()
    return buildList {
        ready.page.sections.forEach { sec -> addAll(sec.comics) }
        addAll(ready.page.comics)
    }.distinctBy { it.sourceId }
}

private fun extractRenderablePreviewComics(state: DiscoverLoadState?): List<SourceManga> {
    val all = extractPreviewComics(state)
    val withCover = all.filter { !it.coverUrl.isNullOrBlank() }
    return if (withCover.isNotEmpty()) withCover else all
}

private fun hasRenderablePreviewCover(state: DiscoverLoadState?): Boolean =
    extractPreviewComics(state).any { !it.coverUrl.isNullOrBlank() }

private fun buildFrequentChannelItems(
    sources: List<SourceAdapter>,
    records: List<FrequentChannelRecord>,
): List<FrequentChannelDisplayItem> {
    val sourceById = sources.associateBy { it.id.raw }
    val out = mutableListOf<FrequentChannelDisplayItem>()
    val seen = HashSet<String>()

    for (rec in records) {
        val adapter = sourceById[rec.sourceId] ?: continue
        val resolvedTitle = when (rec.tabId) {
            CATEGORY_TAB_ID -> adapter.discoverSchema.category?.title ?: rec.tabTitle
            RANKING_TAB_ID -> "榜单"
            "" -> adapter.discoverSchema.tabs.firstOrNull()?.title ?: rec.tabTitle
            else -> adapter.discoverSchema.tabs.firstOrNull { it.id == rec.tabId }?.title ?: rec.tabTitle
        }
        val dedupeKey = "${adapter.id.raw}|${rec.tabId}"
        if (seen.add(dedupeKey)) {
            out.add(
                FrequentChannelDisplayItem(
                    sourceId = adapter.id,
                    sourceName = adapter.displayName,
                    tabId = rec.tabId,
                    tabTitle = resolvedTitle,
                    visits = rec.visits,
                ),
            )
            if (out.size >= 6) return out
        }
    }

    for (adapter in sources) {
        val firstTab = adapter.discoverSchema.tabs.firstOrNull()
        val tabId = firstTab?.id
            ?: if (adapter.discoverSchema.category?.parts?.isNotEmpty() == true) CATEGORY_TAB_ID
            else if (adapter.discoverSchema.category?.rankingOptions?.isNotEmpty() == true) RANKING_TAB_ID
            else ""
        val tabTitle = firstTab?.title
            ?: adapter.discoverSchema.category?.title
            ?: "发现"
        val dedupeKey = "${adapter.id.raw}|$tabId"
        if (seen.add(dedupeKey)) {
            out.add(
                FrequentChannelDisplayItem(
                    sourceId = adapter.id,
                    sourceName = adapter.displayName,
                    tabId = tabId,
                    tabTitle = tabTitle,
                    visits = 0,
                ),
            )
            if (out.size >= 6) return out
        }
    }
    return out
}

private fun buildRandomWalkEntries(
    sources: List<SourceAdapter>,
    seed: Int,
): List<RandomWalkEntry> {
    val rng = Random(seed.toLong() * 2654435761L + 17L)
    val buckets = sources.mapNotNull { adapter ->
        val comics = extractRenderablePreviewComics(DiscoverSession.overviewCache[adapter.id])
        if (comics.isEmpty()) null else adapter to comics.shuffled(rng)
    }.shuffled(rng)
    if (buckets.isEmpty()) return emptyList()

    val result = mutableListOf<RandomWalkEntry>()
    val seen = HashSet<String>()
    var round = 0
    while (result.size < 6 && round < 6) {
        var addedAny = false
        for ((adapter, comics) in buckets) {
            if (result.size >= 6) break
            val item = comics.getOrNull(round) ?: continue
            val key = "${adapter.id.raw}|${item.sourceId}"
            if (seen.add(key)) {
                result.add(RandomWalkEntry(adapter.id, adapter.displayName, item))
                addedAny = true
            }
        }
        if (!addedAny) break
        round++
    }
    return result
}

internal fun orderHeroCandidatesForSession(
    sources: List<SourceAdapter>,
    lastLaunchHeroRaw: String?,
    sessionSeed: Long,
): List<SourceAdapter> {
    if (sources.size <= 1) return sources
    val shuffled = sources.shuffled(Random(sessionSeed))
    if (lastLaunchHeroRaw.isNullOrBlank()) return shuffled
    val (previous, others) = shuffled.partition { it.id.raw == lastLaunchHeroRaw }
    return if (others.isNotEmpty()) others + previous else shuffled
}

@Composable
private fun DiscoverOverviewBentoContent(
    sources: List<SourceAdapter>,
    topContentPadding: Dp,
    headerContent: @Composable () -> Unit,
    onSelectSource: (SourceId, String?, String?) -> Unit,
    onOpenDetail: (SourceId, SourceManga) -> Unit,
    onRefreshSource: (SourceAdapter) -> Unit,
    onPersistHeroSource: (SourceId) -> Unit,
) {
    val frequentSnapshot = DiscoverSession.frequentChannels.toList()
    val frequentSourceRank = remember(frequentSnapshot) {
        val rank = HashMap<String, Int>()
        frequentSnapshot.forEachIndexed { idx, rec ->
            rank.putIfAbsent(rec.sourceId, idx)
        }
        rank
    }
    LaunchedEffect(sources, frequentSourceRank) {
        val prioritized = sources.sortedBy { frequentSourceRank[it.id.raw] ?: Int.MAX_VALUE }
        prioritized.forEach { adapter ->
            DiscoverSession.ensureOverviewLoaded(adapter)
        }
    }

    // 读取缓存快照以在任意源完成加载时驱动今日精选锁定与随机漫步刷新
    val cacheSnapshot = sources.map { DiscoverSession.overviewCache[it.id] }
    val heroCandidates = remember(sources, DiscoverSession.lastLaunchHeroSourceId, DiscoverSession.lastHeroLoaded) {
        orderHeroCandidatesForSession(
            sources = sources,
            lastLaunchHeroRaw = DiscoverSession.lastLaunchHeroSourceId,
            sessionSeed = DiscoverSession.sessionHeroSeed,
        )
    }
    val preferredHero = heroCandidates.firstOrNull()
    var heroGraceExpired by remember(preferredHero?.id) { mutableStateOf(false) }
    LaunchedEffect(preferredHero?.id) {
        heroGraceExpired = false
        if (preferredHero != null) {
            kotlinx.coroutines.delay(600L)
            heroGraceExpired = true
        }
    }
    val preferredHeroState = preferredHero?.let { DiscoverSession.overviewCache[it.id] }
    val preferredHeroStillLoading = preferredHero != null &&
        !heroGraceExpired &&
        (preferredHeroState == null || preferredHeroState is DiscoverLoadState.Loading)
    val lockedHeroId = DiscoverSession.lockedHeroSourceId
    val lockedHeroExists = lockedHeroId != null && sources.any { it.id == lockedHeroId }
    val firstRenderableHero = remember(heroCandidates, cacheSnapshot, preferredHeroStillLoading) {
        val preferred = heroCandidates.firstOrNull()
        if (preferred != null && hasRenderablePreviewCover(DiscoverSession.overviewCache[preferred.id])) {
            preferred
        } else if (preferredHeroStillLoading) {
            null
        } else {
            heroCandidates.firstOrNull { hasRenderablePreviewCover(DiscoverSession.overviewCache[it.id]) }
        }
    }

    // CONSTRAINT: 每次重启后按会话随机序挑选与上次不同的今日精选源；一旦锁定，刷新该源时不得因 Loading 状态跳走再回弹。
    LaunchedEffect(lockedHeroExists, firstRenderableHero?.id, sources, DiscoverSession.lastHeroLoaded) {
        if (!DiscoverSession.lastHeroLoaded) return@LaunchedEffect
        if (!lockedHeroExists) {
            if (firstRenderableHero != null) {
                DiscoverSession.lockedHeroSourceId = firstRenderableHero.id
                onPersistHeroSource(firstRenderableHero.id)
            } else if (lockedHeroId != null) {
                DiscoverSession.lockedHeroSourceId = null
            }
        }
    }

    val heroAdapter = remember(lockedHeroId, firstRenderableHero, heroCandidates) {
        sources.firstOrNull { it.id == lockedHeroId }
            ?: firstRenderableHero
            ?: heroCandidates.first()
    }

    val frequentItems = remember(sources, DiscoverSession.frequentChannels.toList()) {
        buildFrequentChannelItems(sources, DiscoverSession.frequentChannels.toList())
    }
    val hasRealFrequentVisits = remember(frequentItems) {
        frequentItems.any { it.visits > 0 }
    }
    // CONSTRAINT: 随机漫步必须锁定已选出的 6 部条目，仅在用户主动点击「随机换一批」、
    // 首次补齐不足 6 部或源被卸载时更新，绝不因其他卡片刷新进入 Loading 而跳动重排。
    LaunchedEffect(sources, cacheSnapshot, DiscoverSession.randomSeed) {
        val activeIds = sources.map { it.id }.toSet()
        val current = DiscoverSession.lockedRandomWalkEntries.filter { it.sourceId in activeIds }
        val seedChanged = DiscoverSession.lockedRandomWalkSeed != DiscoverSession.randomSeed
        if (seedChanged) {
            DiscoverSession.lockedRandomWalkSeed = DiscoverSession.randomSeed
            val fresh = buildRandomWalkEntries(sources, DiscoverSession.randomSeed)
            if (fresh.isNotEmpty() || current.isEmpty()) {
                DiscoverSession.lockedRandomWalkEntries = fresh
            }
        } else if (current.size < 6) {
            val fresh = buildRandomWalkEntries(sources, DiscoverSession.randomSeed)
            val seen = current.map { "${it.sourceId.raw}|${it.manga.sourceId}" }.toHashSet()
            val merged = ArrayList<RandomWalkEntry>(6).apply {
                addAll(current)
                for (entry in fresh) {
                    if (size >= 6) break
                    if (seen.add("${entry.sourceId.raw}|${entry.manga.sourceId}")) {
                        add(entry)
                    }
                }
            }
            if (merged != DiscoverSession.lockedRandomWalkEntries) {
                DiscoverSession.lockedRandomWalkEntries = merged
            }
        } else if (current.size != DiscoverSession.lockedRandomWalkEntries.size) {
            DiscoverSession.lockedRandomWalkEntries = current
        }
    }
    val randomEntries = DiscoverSession.lockedRandomWalkEntries
    val anySourceLoading = remember(sources, cacheSnapshot) {
        sources.any { DiscoverSession.overviewCache[it.id] is DiscoverLoadState.Loading }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 960.dp

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("discover-overview-list"),
            contentPadding = PaddingValues(
                start = 40.dp,
                end = 40.dp,
                top = topContentPadding,
                bottom = DockReservedHeight + 28.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(key = "discover-header") {
                headerContent()
            }

            // 第一层：1.45 : 1 非对称双栏便当盒（主题色「今日精选」卡 + 素雅单色「常逛频道」卡）
            item(key = "bento-top") {
                val containerMod = Modifier.widthIn(max = BentoMaxWidth).fillMaxWidth()
                if (compact) {
                    Column(
                        modifier = containerMod,
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        HeroAccentBentoCard(
                            adapter = heroAdapter,
                            state = DiscoverSession.overviewCache[heroAdapter.id] ?: DiscoverLoadState.Loading,
                            onEnterSource = { onSelectSource(heroAdapter.id, null, null) },
                            onOpenDetail = { manga -> onOpenDetail(heroAdapter.id, manga) },
                            onRefresh = { onRefreshSource(heroAdapter) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FrequentChannelsBentoCard(
                            items = frequentItems,
                            hasRealVisits = hasRealFrequentVisits,
                            onSelectChannel = { item ->
                                onSelectSource(item.sourceId, item.tabId, item.tabTitle)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    Row(
                        modifier = containerMod.height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        HeroAccentBentoCard(
                            adapter = heroAdapter,
                            state = DiscoverSession.overviewCache[heroAdapter.id] ?: DiscoverLoadState.Loading,
                            onEnterSource = { onSelectSource(heroAdapter.id, null, null) },
                            onOpenDetail = { manga -> onOpenDetail(heroAdapter.id, manga) },
                            onRefresh = { onRefreshSource(heroAdapter) },
                            modifier = Modifier.weight(1.45f).fillMaxHeight(),
                        )
                        FrequentChannelsBentoCard(
                            items = frequentItems,
                            hasRealVisits = hasRealFrequentVisits,
                            onSelectChannel = { item ->
                                onSelectSource(item.sourceId, item.tabId, item.tabTitle)
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }

            // 第二层：全宽「随机漫步」跨源 6 部推荐条
            item(key = "bento-random-walk") {
                RandomWalkBentoCard(
                    entries = randomEntries,
                    loading = randomEntries.isEmpty() && anySourceLoading,
                    compact = compact,
                    onShuffle = { DiscoverSession.randomSeed++ },
                    onOpenDetail = onOpenDetail,
                    modifier = Modifier.widthIn(max = BentoMaxWidth).fillMaxWidth(),
                )
            }

            // 第三层及以下：各已启用插件源全宽 6 列封面墙
            items(sources, key = { "bento-source-wall-${it.id.raw}" }) { adapter ->
                FullWidthSourceBentoCard(
                    adapter = adapter,
                    state = DiscoverSession.overviewCache[adapter.id] ?: DiscoverLoadState.Loading,
                    compact = compact,
                    onEnterSource = { onSelectSource(adapter.id, null, null) },
                    onOpenDetail = { manga -> onOpenDetail(adapter.id, manga) },
                    onRefresh = { onRefreshSource(adapter) },
                    modifier = Modifier.widthIn(max = BentoMaxWidth).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun HeroAccentBentoCard(
    adapter: SourceAdapter,
    state: DiscoverLoadState,
    onEnterSource: () -> Unit,
    onOpenDetail: (SourceManga) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(BentoCardRadius)
    val accentBg = Tokens.Color.Accent
    val onAccent = Tokens.Color.OnAccent
    val badgeLabel = adapter.discoverSchema.tabs.firstOrNull()?.title?.take(8) ?: "热门精选"

    Column(
        modifier = modifier
            .softDropShadow(
                elevation = 10.dp,
                cornerRadius = BentoCardRadius,
                offsetY = 3.dp,
                color = accentBg.copy(alpha = 0.24f),
            )
            .clip(shape)
            .background(accentBg)
            .padding(horizontal = 22.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MixText(
                    text = "✦ 今日精选 · ${adapter.displayName}",
                    color = onAccent,
                    fontSize = 15.sp,
                    style = Tokens.Type.Subtitle.copy(size = 15.sp, weight = FontWeight.SemiBold).toTextStyle(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(onAccent.copy(alpha = 0.18f))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = badgeLabel,
                        color = onAccent,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
                        maxLines = 1,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val btnIdle = onAccent.copy(alpha = 0.14f).compositeOver(accentBg)
                val btnHover = onAccent.copy(alpha = 0.24f).compositeOver(accentBg)
                val enterIdle = onAccent.copy(alpha = 0.18f).compositeOver(accentBg)
                val enterHover = onAccent.copy(alpha = 0.28f).compositeOver(accentBg)

                val refreshInteraction = remember { MutableInteractionSource() }
                val refreshHovered by refreshInteraction.collectIsHoveredAsState()
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(if (refreshHovered) btnHover else btnIdle)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .hoverable(refreshInteraction)
                        .clickable(interactionSource = refreshInteraction, indication = null, onClick = onRefresh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DockIcons.Refresh,
                        contentDescription = "刷新今日精选",
                        tint = onAccent,
                        modifier = Modifier.size(13.dp),
                    )
                }
                val enterInteraction = remember { MutableInteractionSource() }
                val enterHovered by enterInteraction.collectIsHoveredAsState()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (enterHovered) enterHover else enterIdle)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .hoverable(enterInteraction)
                        .clickable(interactionSource = enterInteraction, indication = null, onClick = onEnterSource)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    MixText(
                        text = "进入该源 ›",
                        color = onAccent,
                        fontSize = 12.sp,
                        style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                    )
                }
            }
        }

        // 在等高 Bento 行内垂直居中排布 4 张封面，避免视觉上偏靠卡片顶部
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            when (state) {
                DiscoverLoadState.Loading -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        repeat(4) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(3f / 4f)
                                        .clip(RoundedCornerShape(13.dp))
                                        .background(onAccent.copy(alpha = 0.16f)),
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.75f)
                                        .height(12.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(onAccent.copy(alpha = 0.18f)),
                                )
                            }
                        }
                    }
                }
                is DiscoverLoadState.Failed -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(onAccent.copy(alpha = 0.12f))
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        MixText(
                            text = state.message,
                            color = onAccent.copy(alpha = 0.9f),
                            fontSize = 12.sp,
                            style = Tokens.Type.Caption.toTextStyle(),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(12.dp))
                        val retryInteraction = remember { MutableInteractionSource() }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(onAccent.copy(alpha = 0.22f))
                                .pointerHoverIcon(PointerIcon.Hand)
                                .clickable(interactionSource = retryInteraction, indication = null, onClick = onRefresh)
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                        ) {
                            MixText(
                                text = "重试",
                                color = onAccent,
                                fontSize = 12.sp,
                                style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                            )
                        }
                    }
                }
                is DiscoverLoadState.Ready -> {
                    val comics = extractRenderablePreviewComics(state).take(4)
                    if (comics.isEmpty()) {
                        MixText(
                            text = "当前源暂未返回精选内容，可点击刷新或右上角进入该源查看。",
                            color = onAccent.copy(alpha = 0.85f),
                            fontSize = 12.sp,
                            style = Tokens.Type.Caption.toTextStyle(),
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            comics.forEach { manga ->
                                key(manga.sourceId) {
                                    BentoMiniCoverCard(
                                        manga = manga,
                                        sourceId = adapter.id,
                                        titleColor = onAccent,
                                        subColor = onAccent.copy(alpha = 0.78f),
                                        placeholderColor = onAccent.copy(alpha = 0.18f),
                                        onClick = { onOpenDetail(manga) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            repeat(4 - comics.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FrequentChannelsBentoCard(
    items: List<FrequentChannelDisplayItem>,
    hasRealVisits: Boolean,
    onSelectChannel: (FrequentChannelDisplayItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val surfaceBg = Tokens.Color.BgElevatedSolid
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(surfaceBg)

    BentoSurfaceCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MixText(
                text = "常逛频道",
                color = Tokens.Color.TextPrimary,
                fontSize = 15.sp,
                style = Tokens.Type.Subtitle.copy(size = 15.sp, weight = FontWeight.SemiBold).toTextStyle(),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgSunken)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                MixText(
                    text = if (hasRealVisits) "按访问记录" else "快捷直达",
                    color = Tokens.Color.TextSecondary,
                    fontSize = 11.sp,
                    style = Tokens.Type.Micro.toTextStyle(),
                )
            }
        }

        if (items.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = "浏览各漫画源频道后，常用入口会自动聚合在此",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 12.sp,
                    style = Tokens.Type.Caption.toTextStyle(),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items.forEachIndexed { idx, item ->
                    key("${item.sourceId.raw}_${item.tabId}_$idx") {
                        val interaction = remember { MutableInteractionSource() }
                        val hovered by interaction.collectIsHoveredAsState()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(11.dp))
                                .background(if (hovered) hoverBg else surfaceBg)
                                .pointerHoverIcon(PointerIcon.Hand)
                                .hoverable(interaction)
                                .clickable(interactionSource = interaction, indication = null) {
                                    onSelectChannel(item)
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Tokens.Color.BgSunken),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = DockIcons.Discover,
                                    contentDescription = null,
                                    tint = Tokens.Color.TextSecondary,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                MixText(
                                    text = item.tabTitle,
                                    color = Tokens.Color.TextPrimary,
                                    fontSize = 13.sp,
                                    style = Tokens.Type.Caption.copy(size = 13.sp, weight = FontWeight.SemiBold).toTextStyle(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                MixText(
                                    text = item.sourceName,
                                    color = Tokens.Color.TextSecondary,
                                    fontSize = 11.sp,
                                    style = Tokens.Type.Micro.toTextStyle(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (item.visits > 0) {
                                MixText(
                                    text = "${item.visits} 次",
                                    color = Tokens.Color.TextTertiary,
                                    fontSize = 11.sp,
                                    style = Tokens.Type.Micro.toTextStyle(),
                                    maxLines = 1,
                                )
                            }
                            MixText(
                                text = "›",
                                color = Tokens.Color.TextTertiary,
                                fontSize = 14.sp,
                                style = Tokens.Type.Caption.toTextStyle(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RandomWalkBentoCard(
    entries: List<RandomWalkEntry>,
    loading: Boolean,
    compact: Boolean,
    onShuffle: () -> Unit,
    onOpenDetail: (SourceId, SourceManga) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cols = if (compact) 3 else 6
    val pillIdle = Tokens.Color.BgSunken
    val pillHover = Tokens.Color.HoverNeutral.compositeOver(pillIdle)

    BentoSurfaceCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MixText(
                    text = "随机漫步",
                    color = Tokens.Color.TextPrimary,
                    fontSize = 15.sp,
                    style = Tokens.Type.Subtitle.copy(size = 15.sp, weight = FontWeight.SemiBold).toTextStyle(),
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.BgSunken)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = "跨源随机 6 部",
                        color = Tokens.Color.TextSecondary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.toTextStyle(),
                    )
                }
            }

            val shuffleInteraction = remember { MutableInteractionSource() }
            val shuffleHovered by shuffleInteraction.collectIsHoveredAsState()
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(if (shuffleHovered) pillHover else pillIdle)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .hoverable(shuffleInteraction)
                    .clickable(interactionSource = shuffleInteraction, indication = null, onClick = onShuffle)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = DockIcons.Refresh,
                    contentDescription = null,
                    tint = Tokens.Color.TextPrimary,
                    modifier = Modifier.size(12.dp),
                )
                MixText(
                    text = "随机换一批",
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                )
            }
        }

        if (loading && entries.isEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                val rows = (6 + cols - 1) / cols
                repeat(rows) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        repeat(cols) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(7.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(3f / 4f)
                                        .clip(RoundedCornerShape(13.dp))
                                        .background(Tokens.Color.BgSunken),
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.72f)
                                        .height(12.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(Tokens.Color.BgSunken),
                                )
                            }
                        }
                    }
                }
            }
        } else if (entries.isEmpty()) {
            MixText(
                text = "等待已启用源返回发现内容后，即可在此跨源随机漫步。",
                color = Tokens.Color.TextTertiary,
                fontSize = 12.sp,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        } else {
            val rows = entries.chunked(cols)
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                rows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        rowItems.forEach { entry ->
                            key("${entry.sourceId.raw}_${entry.manga.sourceId}") {
                                BentoMiniCoverCard(
                                    manga = entry.manga,
                                    sourceId = entry.sourceId,
                                    titleColor = Tokens.Color.TextPrimary,
                                    subColor = Tokens.Color.TextSecondary,
                                    placeholderColor = Tokens.Color.BgSunken,
                                    sourceBadge = entry.sourceName,
                                    onClick = { onOpenDetail(entry.sourceId, entry.manga) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        repeat(cols - rowItems.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FullWidthSourceBentoCard(
    adapter: SourceAdapter,
    state: DiscoverLoadState,
    compact: Boolean,
    onEnterSource: () -> Unit,
    onOpenDetail: (SourceManga) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cols = if (compact) 3 else 6
    val firstTabTitle = adapter.discoverSchema.tabs.firstOrNull()?.title?.take(10)
    val channelBadge = buildString {
        if (!firstTabTitle.isNullOrBlank()) append(firstTabTitle)
        val tabCount = adapter.discoverSchema.tabs.size
        if (tabCount > 1) {
            if (isNotEmpty()) append(" · ")
            append("${tabCount} 个频道")
        }
        if (isEmpty()) append("发现")
    }

    BentoSurfaceCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MixText(
                    text = adapter.displayName,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 15.sp,
                    style = Tokens.Type.Subtitle.copy(size = 15.sp, weight = FontWeight.SemiBold).toTextStyle(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.BgSunken)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = channelBadge,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.toTextStyle(),
                        maxLines = 1,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SmallIconAction(
                    icon = DockIcons.Refresh,
                    contentDescription = "刷新 ${adapter.displayName}",
                    onClick = onRefresh,
                )
                BentoLinkButton(label = "查看全部 ›", onClick = onEnterSource)
            }
        }

        when (state) {
            DiscoverLoadState.Loading -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    repeat(cols) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(3f / 4f)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(Tokens.Color.BgSunken),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.72f)
                                    .height(12.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Tokens.Color.BgSunken),
                            )
                        }
                    }
                }
            }
            is DiscoverLoadState.Failed -> {
                DiscoverInlineError(message = state.message, onRetry = onRefresh)
            }
            is DiscoverLoadState.Ready -> {
                val preview = extractRenderablePreviewComics(state).take(6)
                if (preview.isEmpty()) {
                    MixText(
                        text = "暂无推荐条目，点右上角进入该源查看完整分类或榜单。",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 12.sp,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                } else {
                    val rows = preview.chunked(cols)
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        rows.forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                rowItems.forEach { manga ->
                                    key(manga.sourceId) {
                                        BentoMiniCoverCard(
                                            manga = manga,
                                            sourceId = adapter.id,
                                            titleColor = Tokens.Color.TextPrimary,
                                            subColor = Tokens.Color.TextSecondary,
                                            placeholderColor = Tokens.Color.BgSunken,
                                            onClick = { onOpenDetail(manga) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                                repeat(cols - rowItems.size) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BentoSurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(BentoCardRadius)
    Column(
        modifier = modifier
            .softDropShadow(
                elevation = 6.dp,
                cornerRadius = BentoCardRadius,
                offsetY = 2.dp,
                color = Color(0x12000000),
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .padding(horizontal = 22.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

@Composable
private fun BentoLinkButton(
    label: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val idleBg = Tokens.Color.BgElevatedSolid
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(idleBg)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) hoverBg else idleBg)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        MixText(
            text = label,
            color = Tokens.Color.AccentText,
            fontSize = 12.sp,
            style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
        )
    }
}

@Composable
private fun BentoMiniCoverCard(
    manga: SourceManga,
    sourceId: SourceId,
    titleColor: Color,
    subColor: Color,
    placeholderColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    sourceBadge: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (hovered) 1f else 0f,
        durationMs = Tokens.Motion.HoverMs,
    )
    Column(
        modifier = modifier
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val coverShape = RoundedCornerShape(13.dp)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .softAnimatedDropShadow(
                    progressProvider = { hoverProgressState.value },
                    blurRadius = 10.dp,
                    cornerRadius = 13.dp,
                    restOffsetY = 2.dp,
                    hoverOffsetY = 5.dp,
                    restSpread = 0.dp,
                    hoverSpread = 1.dp,
                    restAlpha = 0.10f,
                    hoverAlpha = 0.22f,
                )
                .clip(coverShape)
                .background(placeholderColor),
        ) {
            DiscoverCoverImage(
                coverUrl = manga.coverUrl,
                title = manga.title,
                sourceId = sourceId,
                modifier = Modifier.fillMaxSize(),
            )
            if (!sourceBadge.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xA6000000))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = sourceBadge,
                        color = Color.White,
                        fontSize = 10.sp,
                        style = Tokens.Type.Micro.copy(size = 10.sp, weight = FontWeight.Medium).toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        MixText(
            text = manga.title,
            color = titleColor,
            fontSize = 12.5.sp,
            style = Tokens.Type.Caption.copy(size = 12.5.sp, weight = FontWeight.SemiBold).toTextStyle(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val sub = manga.author?.takeIf { it.isNotBlank() }
            ?: manga.status?.takeIf { it.isNotBlank() }
            ?: manga.tags.firstOrNull().orEmpty()
        if (sub.isNotBlank()) {
            MixText(
                text = sub,
                color = subColor,
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal enum class DiscoverDrillTabKind {
    CATEGORY,
    EXPLORE,
    RANKING,
}

internal data class DiscoverDrillTab(
    val id: String,
    val label: String,
    val kind: DiscoverDrillTabKind,
)

/**
 * 组装单源钻取页顶部标签：
 * - 带子分类筛选的 `category` 标签优先排在第一位；
 * - 若 `category.title` 与 `explore` 标签重名，自动标注「· 分类」消歧，避免出现两个一模一样的同名标签；
 * - 若多个 `explore` 标签重名，按序号消歧。
 */
internal fun buildDiscoverDrillTabs(schema: SourceDiscoverSchema): List<DiscoverDrillTab> {
    val result = ArrayList<DiscoverDrillTab>()
    val usedLabelsLower = HashSet<String>()
    fun reserveUniqueLabel(preferred: String): String {
        val base = preferred.trim().ifEmpty { "发现" }
        if (usedLabelsLower.add(base.lowercase())) return base
        var idx = 2
        while (true) {
            val candidate = "$base · $idx"
            if (usedLabelsLower.add(candidate.lowercase())) return candidate
            idx++
        }
    }

    val category = schema.category
    val hasRanking = category != null && category.rankingOptions.isNotEmpty()
    val otherTitlesLower = buildSet {
        schema.tabs.forEach { add(it.title.trim().lowercase()) }
        if (hasRanking) add("榜单")
    }

    if (category != null && category.parts.isNotEmpty()) {
        val rawCatTitle = category.title.trim().ifEmpty { "分类" }
        val collides = rawCatTitle.lowercase() in otherTitlesLower
        val preferredCatLabel = when {
            !collides -> rawCatTitle
            rawCatTitle.endsWith("分类") -> "$rawCatTitle · 筛选"
            else -> "$rawCatTitle · 分类"
        }
        result += DiscoverDrillTab(
            id = CATEGORY_TAB_ID,
            label = reserveUniqueLabel(preferredCatLabel),
            kind = DiscoverDrillTabKind.CATEGORY,
        )
    }

    for (tab in schema.tabs) {
        val baseTitle = tab.title.trim().ifEmpty { "发现" }
        result += DiscoverDrillTab(
            id = tab.id,
            label = reserveUniqueLabel(baseTitle),
            kind = DiscoverDrillTabKind.EXPLORE,
        )
    }

    if (hasRanking) {
        result += DiscoverDrillTab(
            id = RANKING_TAB_ID,
            label = reserveUniqueLabel("榜单"),
            kind = DiscoverDrillTabKind.RANKING,
        )
    }
    return result
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SingleSourceDiscoverContent(
    adapter: SourceAdapter,
    topContentPadding: Dp,
    headerContent: @Composable () -> Unit,
    showBackToOverview: Boolean,
    onBackToOverview: () -> Unit,
    onRecordChannelVisit: (tabId: String, tabTitle: String) -> Unit,
    onOpenDetail: (SourceManga) -> Unit,
    onOpenBrowser: () -> Unit,
    onJumpToSearch: (String) -> Unit,
) {
    val schema = adapter.discoverSchema
    val drillTabs = remember(adapter.id, schema) { buildDiscoverDrillTabs(schema) }
    val defaultTabId = remember(drillTabs) { drillTabs.firstOrNull()?.id.orEmpty() }
    val initialSavedTab = remember(adapter.id, drillTabs) {
        DiscoverSession.selectedTabBySource[adapter.id]?.takeIf { saved ->
            drillTabs.any { it.id == saved }
        }
    }
    var activeTabId by remember(adapter.id) {
        mutableStateOf(initialSavedTab ?: defaultTabId)
    }
    var userSelectedTab by remember(adapter.id) {
        mutableStateOf(initialSavedTab != null)
    }
    var autoFallbackAttempted by remember(adapter.id) {
        mutableStateOf(false)
    }
    val sessionTab = DiscoverSession.selectedTabBySource[adapter.id]
    LaunchedEffect(sessionTab, drillTabs) {
        if (sessionTab != null && sessionTab != activeTabId && drillTabs.any { it.id == sessionTab }) {
            activeTabId = sessionTab
            userSelectedTab = true
        } else if (activeTabId.isNotEmpty() && drillTabs.none { it.id == activeTabId }) {
            activeTabId = defaultTabId
        }
    }

    val activeTab: SourceDiscoverTab? = remember(activeTabId, schema) {
        schema.tabs.firstOrNull { it.id == activeTabId }
    }

    val filterSessionKey = "${adapter.id.raw}|$activeTabId"
    val filterValues = remember(adapter.id, activeTabId) {
        val saved = DiscoverSession.selectedFiltersByTab[filterSessionKey].orEmpty()
        mutableStateMapOf<String, String>().apply {
            activeTab?.filters?.forEach { f ->
                val savedVal = saved[f.key]?.takeIf { v -> f.options.any { it.value == v } }
                put(f.key, savedVal ?: f.defaultValue.ifEmpty { f.options.firstOrNull()?.value.orEmpty() })
            }
        }
    }

    val categorySchema: SourceDiscoverCategorySchema? = schema.category
    val initialCategorySelection = remember(adapter.id, categorySchema) {
        val saved = DiscoverSession.selectedCategoryBySource[adapter.id]
        val validSaved = saved?.takeIf { (name, param) ->
            categorySchema?.parts?.any { part ->
                part.categories.indices.any { idx ->
                    part.categories[idx] == name &&
                        part.categoryParams.getOrNull(idx)?.takeIf { it.isNotBlank() } == param
                }
            } == true
        }
        validSaved ?: (
            categorySchema?.parts?.firstOrNull()?.categories?.firstOrNull().orEmpty() to
                categorySchema?.parts?.firstOrNull()?.categoryParams?.firstOrNull()?.takeIf { it.isNotBlank() }
            )
    }
    var selectedCategoryName by remember(adapter.id) {
        mutableStateOf(initialCategorySelection.first)
    }
    var selectedCategoryParam by remember(adapter.id) {
        mutableStateOf(initialCategorySelection.second)
    }

    val categoryOptionValues = remember(adapter.id) {
        val saved = DiscoverSession.selectedCategoryOptionsBySource[adapter.id].orEmpty()
        mutableStateMapOf<Int, String>().apply {
            categorySchema?.optionGroups?.forEachIndexed { idx, g ->
                val savedVal = saved[idx]?.takeIf { v -> g.options.any { it.value == v } }
                put(idx, savedVal ?: g.options.firstOrNull()?.value.orEmpty())
            }
        }
    }

    var selectedRankingOption by remember(adapter.id) {
        val saved = DiscoverSession.selectedRankingBySource[adapter.id]
            ?.takeIf { v -> categorySchema?.rankingOptions?.any { it.value == v } == true }
        mutableStateOf(saved ?: categorySchema?.rankingOptions?.firstOrNull()?.value.orEmpty())
    }

    LaunchedEffect(adapter.id, categorySchema) {
        if (categorySchema == null) return@LaunchedEffect
        if (selectedCategoryName.isBlank()) {
            selectedCategoryName = initialCategorySelection.first
            selectedCategoryParam = initialCategorySelection.second
        }
        if (categoryOptionValues.isEmpty() && categorySchema.optionGroups.isNotEmpty()) {
            val saved = DiscoverSession.selectedCategoryOptionsBySource[adapter.id].orEmpty()
            categorySchema.optionGroups.forEachIndexed { idx, g ->
                val savedVal = saved[idx]?.takeIf { v -> g.options.any { it.value == v } }
                categoryOptionValues[idx] = savedVal ?: g.options.firstOrNull()?.value.orEmpty()
            }
        }
        if (selectedRankingOption.isBlank() && categorySchema.rankingOptions.isNotEmpty()) {
            val saved = DiscoverSession.selectedRankingBySource[adapter.id]
                ?.takeIf { v -> categorySchema.rankingOptions.any { it.value == v } }
            selectedRankingOption = saved ?: categorySchema.rankingOptions.firstOrNull()?.value.orEmpty()
        }
    }

    var reloadSeq by remember(adapter.id) { mutableIntStateOf(0) }
    var lastReloadSeq by remember(adapter.id) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()

    val effectiveFiltersSnapshot = filterValues.toMap()
    val effectiveCatOptionsSnapshot = remember(categorySchema, selectedCategoryName, categoryOptionValues.toMap()) {
        categorySchema?.optionGroups?.mapIndexedNotNull { idx, group ->
            val visible = (group.showWhen.isEmpty() || selectedCategoryName in group.showWhen) &&
                (selectedCategoryName !in group.notShowWhen)
            if (visible) categoryOptionValues[idx].orEmpty() else null
        }.orEmpty()
    }
    val cacheKey = remember(
        adapter.id,
        activeTabId,
        effectiveFiltersSnapshot,
        selectedCategoryName,
        selectedCategoryParam,
        effectiveCatOptionsSnapshot,
        selectedRankingOption,
    ) {
        when (activeTabId) {
            CATEGORY_TAB_ID -> "${adapter.id.raw}|cat|$selectedCategoryName|${selectedCategoryParam.orEmpty()}|${effectiveCatOptionsSnapshot.joinToString(",")}"
            RANKING_TAB_ID -> "${adapter.id.raw}|rank|$selectedRankingOption"
            else -> DiscoverSession.tabCacheKey(adapter.id, activeTabId, effectiveFiltersSnapshot)
        }
    }

    suspend fun fetchPage(pageNum: Int, cursor: String?, appendTo: SourceDiscoverPage? = null) {
        val reqSeq = (DiscoverSession.tabSeqByKey[cacheKey] ?: 0) + 1
        DiscoverSession.tabSeqByKey[cacheKey] = reqSeq
        DiscoverSession.tabInFlight.add(cacheKey)
        if (appendTo == null) {
            DiscoverSession.tabCache[cacheKey] = DiscoverLoadState.Loading
        } else {
            val prev = DiscoverSession.tabCache[cacheKey] as? DiscoverLoadState.Ready ?: run {
                DiscoverSession.tabInFlight.remove(cacheKey)
                return
            }
            DiscoverSession.tabCache[cacheKey] = prev.copy(loadingMore = true, loadMoreError = null)
        }
        try {
            val nextState = try {
                val fetched = withContext(Dispatchers.IO) {
                    when (activeTabId) {
                        CATEGORY_TAB_ID -> {
                            val res = adapter.loadCategoryComics(
                                category = selectedCategoryName,
                                param = selectedCategoryParam,
                                options = effectiveCatOptionsSnapshot,
                                page = pageNum,
                            )
                            SourceDiscoverPage(comics = res.items, hasMore = res.hasMore, nextCursor = res.nextCursor)
                        }
                        RANKING_TAB_ID -> {
                            val res = adapter.loadRankingComics(
                                option = selectedRankingOption,
                                page = pageNum,
                            )
                            SourceDiscoverPage(comics = res.items, hasMore = res.hasMore, nextCursor = res.nextCursor)
                        }
                        else -> adapter.loadDiscoverTab(
                            tabId = activeTabId,
                            page = pageNum,
                            nextCursor = cursor,
                            filters = effectiveFiltersSnapshot,
                        )
                    }
                }
                val merged = if (appendTo == null) {
                    SourceDiscoverPage(
                        sections = fetched.sections,
                        comics = fetched.comics.distinctBy { it.sourceId },
                        hasMore = fetched.hasMore,
                        nextCursor = fetched.nextCursor,
                        maxPage = fetched.maxPage,
                    )
                } else {
                    SourceDiscoverPage(
                        sections = appendTo.sections + fetched.sections,
                        comics = (appendTo.comics + fetched.comics).distinctBy { it.sourceId },
                        hasMore = fetched.hasMore,
                        nextCursor = fetched.nextCursor,
                        maxPage = fetched.maxPage,
                    )
                }
                DiscoverLoadState.Ready(page = merged, currentPage = pageNum, loadingMore = false, loadMoreError = null)
            } catch (e: CancellationException) {
                // CONSTRAINT: 取消协程时清除未落地的 Loading 标记，防止回切后永久卡死在「正在加载」。
                if (DiscoverSession.tabSeqByKey[cacheKey] == reqSeq) {
                    if (appendTo == null) {
                        DiscoverSession.tabCache.remove(cacheKey)
                    } else {
                        DiscoverSession.tabCache[cacheKey] = DiscoverLoadState.Ready(
                            page = appendTo,
                            currentPage = pageNum - 1,
                            loadingMore = false,
                        )
                    }
                }
                throw e
            } catch (t: Throwable) {
                val msg = t.message?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(120) ?: "加载失败"
                if (appendTo != null) {
                    DiscoverLoadState.Ready(
                        page = appendTo,
                        currentPage = pageNum - 1,
                        loadingMore = false,
                        loadMoreError = msg,
                    )
                } else {
                    DiscoverLoadState.Failed(msg)
                }
            }
            if (DiscoverSession.tabSeqByKey[cacheKey] == reqSeq) {
                DiscoverSession.tabCache[cacheKey] = nextState
            }
        } finally {
            if (DiscoverSession.tabSeqByKey[cacheKey] == reqSeq) {
                DiscoverSession.tabInFlight.remove(cacheKey)
            }
        }
    }

    LaunchedEffect(cacheKey, reloadSeq) {
        val forcedReload = reloadSeq != lastReloadSeq
        if (forcedReload) {
            lastReloadSeq = reloadSeq
        }
        val cached = DiscoverSession.tabCache[cacheKey]
        val needsLoad = cached == null ||
            (cached is DiscoverLoadState.Loading && cacheKey !in DiscoverSession.tabInFlight) ||
            forcedReload
        if (needsLoad) {
            fetchPage(pageNum = 1, cursor = null)
        }
    }

    val loadState = DiscoverSession.tabCache[cacheKey] ?: DiscoverLoadState.Loading

    // CONSTRAINT: 仅在首次自动进入默认频道失败时回退一次到下一个可用频道，绝不覆盖用户手动点选的标签。
    LaunchedEffect(adapter.id, activeTabId, loadState, userSelectedTab, autoFallbackAttempted, drillTabs) {
        if (!userSelectedTab &&
            !autoFallbackAttempted &&
            activeTabId == defaultTabId &&
            loadState is DiscoverLoadState.Failed &&
            drillTabs.size > 1
        ) {
            val fallback = drillTabs.firstOrNull { it.id != activeTabId } ?: return@LaunchedEffect
            autoFallbackAttempted = true
            activeTabId = fallback.id
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val contentWidth = minOf((maxWidth - 80.dp).coerceAtLeast(0.dp), BentoMaxWidth)
        val flatCols = ((contentWidth + 18.dp) / 174.dp).toInt().coerceIn(2, 6)
        val flatRows = remember(loadState, flatCols) {
            (loadState as? DiscoverLoadState.Ready)?.page?.comics?.chunked(flatCols).orEmpty()
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("discover-single-source-${adapter.id.raw}"),
            contentPadding = PaddingValues(
                start = 40.dp,
                end = 40.dp,
                top = topContentPadding,
                bottom = DockReservedHeight + 28.dp,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
        item(key = "discover-header") {
            headerContent()
        }

        // 顶部紧凑浮动操控条
        item(key = "drill-bar") {
            val barShape = RoundedCornerShape(16.dp)
            Column(
                modifier = Modifier
                    .widthIn(max = BentoMaxWidth)
                    .fillMaxWidth()
                    .softDropShadow(
                        elevation = 6.dp,
                        cornerRadius = 16.dp,
                        offsetY = 2.dp,
                        color = Color(0x12000000),
                    )
                    .clip(barShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showBackToOverview) {
                        DiscoverSubTabChip(
                            label = "← 返回总览",
                            selected = false,
                            onClick = onBackToOverview,
                        )
                    }
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        itemsIndexed(drillTabs, key = { index, tab -> "${tab.id}_$index" }) { _, tab ->
                            DiscoverSubTabChip(
                                label = tab.label,
                                selected = activeTabId == tab.id,
                                onClick = {
                                    userSelectedTab = true
                                    activeTabId = tab.id
                                    DiscoverSession.selectedTabBySource[adapter.id] = tab.id
                                    onRecordChannelVisit(tab.id, tab.label)
                                },
                            )
                        }
                    }

                    var pluginSettingsSnapshot by remember(adapter.id) {
                        mutableStateOf<app.gamanga.desktop.plugin.PluginSettingsSnapshot?>(null)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (adapter.id.isPlugin) {
                            val pluginKey = adapter.id.pluginKey
                            if (pluginKey != null) {
                                SmallIconAction(
                                    icon = DockIcons.Sliders,
                                    contentDescription = "插件配置",
                                    onClick = {
                                        scope.launch {
                                            pluginSettingsSnapshot = try {
                                                withContext(Dispatchers.IO) {
                                                    app.gamanga.desktop.plugin.PluginManager.getPluginSettings(pluginKey)
                                                }
                                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                                throw ce
                                            } catch (_: Throwable) {
                                                null
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        SmallIconAction(
                            icon = DockIcons.Refresh,
                            contentDescription = "刷新当前频道",
                            onClick = {
                                DiscoverSession.tabCache.remove(cacheKey)
                                reloadSeq++
                            },
                        )
                        SmallIconAction(
                            icon = DockIcons.Globe,
                            contentDescription = "打开原站",
                            onClick = onOpenBrowser,
                        )
                    }
                    pluginSettingsSnapshot?.let { snapshot ->
                        app.gamanga.desktop.ui.settings.PluginSettingsDialog(
                            snapshot = snapshot,
                            onSave = { customBaseUrl, values ->
                                app.gamanga.desktop.plugin.PluginManager.updatePluginSettings(
                                    key = snapshot.key,
                                    customBaseUrl = customBaseUrl,
                                    values = values,
                                )
                                DiscoverSession.invalidateSource(adapter.id)
                                pluginSettingsSnapshot = null
                                reloadSeq++
                            },
                            onInvokeCallback = { settingKey ->
                                app.gamanga.desktop.plugin.PluginManager.invokePluginSettingCallback(snapshot.key, settingKey)
                            },
                            onDismiss = { pluginSettingsSnapshot = null },
                        )
                    }
                }

                // 原生 discover 或 Venera 自定义 filters
                val reduced = LocalReduceMotion.current
                val filters = activeTab?.filters.orEmpty()
                AnimatedVisibility(
                    visible = filters.isNotEmpty(),
                    enter = Tokens.Motion.fadeOrExpandEnter(reduced),
                    exit = Tokens.Motion.fadeOrShrinkExit(reduced),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        filters.forEach { filter ->
                            DiscoverFilterRow(
                                filter = filter,
                                selectedValue = filterValues[filter.key].orEmpty(),
                                onSelect = { value ->
                                    filterValues[filter.key] = value
                                    DiscoverSession.selectedFiltersByTab[filterSessionKey] = filterValues.toMap()
                                },
                            )
                        }
                    }
                }

                // 分类标签与附加选项（保留末次非空 schema 供退出动画渲染，避免 300ms 收缩期变空容器）
                var lastCategorySchema by remember { mutableStateOf(categorySchema) }
                if (categorySchema != null) lastCategorySchema = categorySchema
                AnimatedVisibility(
                    visible = activeTabId == CATEGORY_TAB_ID && categorySchema != null,
                    enter = Tokens.Motion.fadeOrExpandEnter(reduced),
                    exit = Tokens.Motion.fadeOrShrinkExit(reduced),
                ) {
                    val schema = lastCategorySchema
                    if (schema != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        schema.parts.forEach { part ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (schema.parts.size > 1) {
                                    MixText(
                                        text = part.name,
                                        color = Tokens.Color.TextTertiary,
                                        fontSize = 11.sp,
                                        style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
                                    )
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    part.categories.forEachIndexed { idx, catName ->
                                        val param = part.categoryParams.getOrNull(idx)?.takeIf { it.isNotBlank() }
                                        val isSelected = selectedCategoryName == catName && selectedCategoryParam == param
                                        DiscoverSubTabChip(
                                            label = catName,
                                            selected = isSelected,
                                            onClick = {
                                                selectedCategoryName = catName
                                                selectedCategoryParam = param
                                                DiscoverSession.selectedCategoryBySource[adapter.id] = catName to param
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        schema.optionGroups.forEachIndexed { groupIdx, group ->
                            val visible = (group.showWhen.isEmpty() || selectedCategoryName in group.showWhen) &&
                                (selectedCategoryName !in group.notShowWhen)
                            AnimatedVisibility(
                                visible = visible,
                                enter = Tokens.Motion.fadeOrExpandEnter(reduced),
                                exit = Tokens.Motion.fadeOrShrinkExit(reduced),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MixText(
                                        text = group.label,
                                        color = Tokens.Color.TextTertiary,
                                        fontSize = 11.sp,
                                        style = Tokens.Type.Micro.toTextStyle(),
                                    )
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        itemsIndexed(group.options, key = { index, opt -> "${opt.value}_$index" }) { _, opt ->
                                            DiscoverSubTabChip(
                                                label = opt.label,
                                                selected = categoryOptionValues[groupIdx] == opt.value,
                                                onClick = {
                                                    categoryOptionValues[groupIdx] = opt.value
                                                    DiscoverSession.selectedCategoryOptionsBySource[adapter.id] = categoryOptionValues.toMap()
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                }

                // 榜单维度切换
                AnimatedVisibility(
                    visible = activeTabId == RANKING_TAB_ID && categorySchema != null && categorySchema.rankingOptions.isNotEmpty(),
                    enter = Tokens.Motion.fadeOrExpandEnter(reduced),
                    exit = Tokens.Motion.fadeOrShrinkExit(reduced),
                ) {
                    val schema = categorySchema
                    if (schema != null && schema.rankingOptions.isNotEmpty()) {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            itemsIndexed(schema.rankingOptions, key = { index, opt -> "${opt.value}_$index" }) { _, opt ->
                                DiscoverSubTabChip(
                                    label = opt.label,
                                    selected = selectedRankingOption == opt.value,
                                    onClick = {
                                        selectedRankingOption = opt.value
                                        DiscoverSession.selectedRankingBySource[adapter.id] = opt.value
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 内容区
        when (loadState) {
            DiscoverLoadState.Loading -> {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .widthIn(max = BentoMaxWidth)
                            .fillMaxWidth()
                            .padding(vertical = 56.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            SmoothLoadingArc(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = Tokens.Color.Accent,
                            )
                            MixText(
                                text = "正在加载发现内容…",
                                color = Tokens.Color.TextSecondary,
                                fontSize = 13.sp,
                                style = Tokens.Type.Caption.toTextStyle(),
                            )
                        }
                    }
                }
            }
            is DiscoverLoadState.Failed -> {
                item(key = "failed") {
                    BentoSurfaceCard(
                        modifier = Modifier
                            .widthIn(max = BentoMaxWidth)
                            .fillMaxWidth(),
                    ) {
                        DiscoverInlineError(
                            message = loadState.message,
                            onRetry = {
                                DiscoverSession.tabCache.remove(cacheKey)
                                reloadSeq++
                            },
                        )
                    }
                }
            }
            is DiscoverLoadState.Ready -> {
                val page = loadState.page
                itemsIndexed(page.sections, key = { index, section -> "${section.id}_$index" }) { _, section ->
                    DiscoverSectionBentoCard(
                        section = section,
                        sourceId = adapter.id,
                        onOpenDetail = onOpenDetail,
                        onMoreAction = {
                            when {
                                !section.moreSearchKeyword.isNullOrBlank() -> onJumpToSearch(section.moreSearchKeyword)
                                !section.moreCategory.isNullOrBlank() && categorySchema != null -> {
                                    selectedCategoryName = section.moreCategory
                                    selectedCategoryParam = section.moreCategoryParam
                                    userSelectedTab = true
                                    activeTabId = CATEGORY_TAB_ID
                                    DiscoverSession.selectedTabBySource[adapter.id] = CATEGORY_TAB_ID
                                }
                            }
                        },
                        modifier = Modifier
                            .widthIn(max = BentoMaxWidth)
                            .fillMaxWidth(),
                    )
                }

                // 单源平铺列表：按行虚拟化渲染，仅加载视口可见行封面，避免一次性发射全量请求
                if (flatRows.isNotEmpty()) {
                    itemsIndexed(
                        items = flatRows,
                        key = { rowIdx, row -> "flat-row-$rowIdx-${row.firstOrNull()?.sourceId.orEmpty()}" },
                    ) { _, rowItems ->
                        Row(
                            modifier = Modifier
                                .widthIn(max = BentoMaxWidth)
                                .fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            rowItems.forEachIndexed { colIdx, manga ->
                                key("${manga.sourceId}_$colIdx") {
                                    DiscoverComicCard(
                                        manga = manga,
                                        sourceId = adapter.id,
                                        onClick = { onOpenDetail(manga) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            repeat(flatCols - rowItems.size) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    if (page.hasMore) {
                        item(key = "flat-load-more") {
                            Column(
                                modifier = Modifier
                                    .widthIn(max = BentoMaxWidth)
                                    .fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (!loadState.loadMoreError.isNullOrBlank()) {
                                    MixText(
                                        text = "加载更多失败：${loadState.loadMoreError}",
                                        color = Tokens.Color.TextTertiary,
                                        fontSize = 12.sp,
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                DiscoverActionPill(
                                    label = if (loadState.loadingMore) "正在加载更多…" else if (loadState.loadMoreError != null) "重试加载更多" else "加载更多漫画",
                                    primary = false,
                                    enabled = !loadState.loadingMore,
                                    onClick = {
                                        scope.launch {
                                            fetchPage(
                                                pageNum = loadState.currentPage + 1,
                                                cursor = page.nextCursor,
                                                appendTo = page,
                                            )
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                if (page.sections.isEmpty() && page.comics.isEmpty()) {
                    item(key = "empty-page") {
                        BentoSurfaceCard(
                            modifier = Modifier
                                .widthIn(max = BentoMaxWidth)
                                .fillMaxWidth(),
                        ) {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                MixText(
                                    text = "该频道暂无内容",
                                    color = Tokens.Color.TextTertiary,
                                    fontSize = 13.sp,
                                    style = Tokens.Type.Caption.toTextStyle(),
                                )
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun DiscoverSectionBentoCard(
    section: SourceDiscoverSection,
    sourceId: SourceId,
    onOpenDetail: (SourceManga) -> Unit,
    onMoreAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasMoreAction = !section.moreCategory.isNullOrBlank() || !section.moreSearchKeyword.isNullOrBlank()
    BentoSurfaceCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                MixText(
                    text = section.title,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 15.sp,
                    style = Tokens.Type.Subtitle.copy(size = 15.sp, weight = FontWeight.SemiBold).toTextStyle(),
                )
                if (!section.subtitle.isNullOrBlank()) {
                    MixText(
                        text = section.subtitle,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        style = Tokens.Type.Micro.toTextStyle(),
                    )
                }
            }
            if (hasMoreAction) {
                BentoLinkButton(label = "查看更多 ›", onClick = onMoreAction)
            }
        }

        if (section.layout == DiscoverSectionLayout.FEATURED && section.comics.size >= 3) {
            FeaturedBentoLayout(
                comics = section.comics,
                sourceId = sourceId,
                onOpenDetail = onOpenDetail,
            )
        } else {
            DiscoverResponsiveCoverGrid(
                comics = section.comics,
                sourceId = sourceId,
                onOpenDetail = onOpenDetail,
            )
        }
    }
}

@Composable
private fun FeaturedBentoLayout(
    comics: List<SourceManga>,
    sourceId: SourceId,
    onOpenDetail: (SourceManga) -> Unit,
) {
    val hero = comics.first()
    val rest = comics.drop(1).take(4)
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().height(216.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val heroInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .weight(1.35f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Tokens.Color.BgSunken)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable(interactionSource = heroInteraction, indication = null) { onOpenDetail(hero) },
            ) {
                DiscoverCoverImage(
                    coverUrl = hero.coverUrl,
                    title = hero.title,
                    sourceId = sourceId,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)),
                            ),
                        ),
                )
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    MixText(
                        text = hero.title,
                        color = Color.White,
                        fontSize = 16.sp,
                        style = Tokens.Type.Subtitle.copy(size = 16.sp, weight = FontWeight.Bold).toTextStyle(),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val sub = hero.author?.takeIf { it.isNotBlank() } ?: hero.tags.take(3).joinToString(" · ")
                    if (sub.isNotBlank()) {
                        MixText(
                            text = sub,
                            color = Color.White.copy(alpha = 0.82f),
                            fontSize = 11.sp,
                            style = Tokens.Type.Micro.toTextStyle(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rest.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { item ->
                            val itemInteraction = remember { MutableInteractionSource() }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Tokens.Color.BgSunken)
                                    .pointerHoverIcon(PointerIcon.Hand)
                                    .clickable(interactionSource = itemInteraction, indication = null) {
                                        onOpenDetail(item)
                                    },
                            ) {
                                DiscoverCoverImage(
                                    coverUrl = item.coverUrl,
                                    title = item.title,
                                    sourceId = sourceId,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            Brush.verticalGradient(
                                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.68f)),
                                            ),
                                        ),
                                )
                                MixText(
                                    text = item.title,
                                    color = Color.White,
                                    fontSize = 11.sp,
                                    style = Tokens.Type.Micro.copy(weight = FontWeight.SemiBold).toTextStyle(),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(8.dp),
                                )
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        val tail = comics.drop(5)
        if (tail.isNotEmpty()) {
            DiscoverResponsiveCoverGrid(
                comics = tail,
                sourceId = sourceId,
                onOpenDetail = onOpenDetail,
            )
        }
    }
}

@Composable
private fun DiscoverResponsiveCoverGrid(
    comics: List<SourceManga>,
    sourceId: SourceId,
    onOpenDetail: (SourceManga) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cols = ((maxWidth + 18.dp) / 174.dp).toInt().coerceIn(2, 6)
        val rows = comics.chunked(cols)
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
            rows.forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    rowItems.forEachIndexed { colIdx, manga ->
                        key("${manga.sourceId}_$colIdx") {
                            DiscoverComicCard(
                                manga = manga,
                                sourceId = sourceId,
                                onClick = { onOpenDetail(manga) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    repeat(cols - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscoverComicCard(
    manga: SourceManga,
    sourceId: SourceId,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (hovered) 1f else 0f,
        durationMs = Tokens.Motion.HoverMs,
    )
    val coverShape = RoundedCornerShape(13.dp)
    Column(
        modifier = modifier
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .softAnimatedDropShadow(
                    progressProvider = { hoverProgressState.value },
                    blurRadius = 11.dp,
                    cornerRadius = 13.dp,
                    restOffsetY = 2.dp,
                    hoverOffsetY = 6.dp,
                    restSpread = 0.dp,
                    hoverSpread = 1.dp,
                    restAlpha = 0.11f,
                    hoverAlpha = 0.24f,
                )
                .clip(coverShape)
                .background(Tokens.Color.BgSunken)
                .border(
                    width = if (hovered) 1.5.dp else 0.dp,
                    color = if (hovered) Tokens.Color.Accent else Color.Transparent,
                    shape = coverShape,
                ),
        ) {
            DiscoverCoverImage(
                coverUrl = manga.coverUrl,
                title = manga.title,
                sourceId = sourceId,
                modifier = Modifier.fillMaxSize(),
            )
        }
        MixText(
            text = manga.title,
            color = if (hovered) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
            fontSize = 12.5.sp,
            style = Tokens.Type.Caption.copy(size = 12.5.sp, weight = FontWeight.SemiBold).toTextStyle(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val sub = manga.author?.takeIf { it.isNotBlank() } ?: manga.status?.takeIf { it.isNotBlank() }
        if (!sub.isNullOrBlank()) {
            MixText(
                text = sub,
                color = Tokens.Color.TextSecondary,
                fontSize = 11.sp,
                style = Tokens.Type.Micro.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DiscoverCoverImage(
    coverUrl: String?,
    title: String,
    sourceId: SourceId,
    modifier: Modifier = Modifier,
) {
    if (coverUrl.isNullOrBlank()) return
    // CONSTRAINT: 在线 HTTP(S) 封面必须先经 CoverCache.resolve（挂载插件 onThumbnailLoad 请求头、
    // Referer 与解密管线）再交给 RemoteImage；严禁首帧直接回落原始 URL 触发无头 403 并污染 ImageCache 失败缓存。
    val isOnlineHttp = !sourceId.isLocal &&
        (coverUrl.startsWith("http://", ignoreCase = true) || coverUrl.startsWith("https://", ignoreCase = true))
    var retryNonce by remember(coverUrl, sourceId) { androidx.compose.runtime.mutableIntStateOf(0) }
    var imageReloadKey by remember(coverUrl, sourceId) { androidx.compose.runtime.mutableIntStateOf(0) }
    var resolvedCoverUrl by remember(coverUrl, sourceId) {
        mutableStateOf(
            if (isOnlineHttp) {
                CoverCache.peekLocalUri(coverUrl)
            } else {
                coverUrl
            },
        )
    }
    var isResolving by remember(coverUrl, sourceId) { mutableStateOf(isOnlineHttp && resolvedCoverUrl == null) }
    var resolveFailed by remember(coverUrl, sourceId) { mutableStateOf(false) }
    var showResolveSpinner by remember(coverUrl, sourceId) { mutableStateOf(false) }
    LaunchedEffect(coverUrl, sourceId, isResolving) {
        if (isResolving) {
            kotlinx.coroutines.delay(120L)
            showResolveSpinner = true
        } else {
            showResolveSpinner = false
        }
    }
    LaunchedEffect(coverUrl, sourceId, retryNonce) {
        if (retryNonce > 0) {
            isResolving = true
            resolveFailed = false
            try {
                if (isOnlineHttp) {
                    val resolved = CoverCache.resolve(
                        coverUrl,
                        sourceId,
                        forceRefresh = true,
                        fallbackToRawHttpOnFailure = false,
                    )
                    resolvedCoverUrl = resolved
                    resolveFailed = resolved == null
                } else {
                    resolvedCoverUrl = coverUrl
                    resolveFailed = false
                }
            } finally {
                isResolving = false
                imageReloadKey++
            }
        } else if (isOnlineHttp && resolvedCoverUrl == null) {
            isResolving = true
            resolveFailed = false
            try {
                // CONSTRAINT: 在线封面禁止回落原始 HTTP URL 交由 RemoteImage 二次拉取，避免放大 429 限流并造成逐张转圈假象。
                val resolved = CoverCache.resolve(
                    coverUrl,
                    sourceId,
                    fallbackToRawHttpOnFailure = false,
                )
                resolvedCoverUrl = resolved
                resolveFailed = resolved == null
            } finally {
                isResolving = false
            }
        }
    }
    val effectiveUrl = resolvedCoverUrl
    Box(modifier) {
        if (!effectiveUrl.isNullOrBlank()) {
            val mediaAccess = remember(effectiveUrl, sourceId) {
                CoverCache.mediaAccessFor(effectiveUrl, sourceId)
            }
            // CONSTRAINT: 保持 RemoteImage 挂载不卸载，重试完成后递增 reloadKey 才能触发 manualRetry 绕过 ImageCache 失败缓存。
            RemoteImage(
                url = effectiveUrl,
                contentDescription = title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                reloadKey = imageReloadKey,
                mediaAccess = mediaAccess,
                onRetryRequest = { if (!isResolving) retryNonce++ },
            )
        } else if (resolveFailed && !isResolving) {
            app.gamanga.desktop.ui.shell.TextAction(
                text = "加载失败 · 点击重试",
                onClick = { if (!isResolving) retryNonce++ },
                modifier = Modifier.align(Alignment.Center),
            )
        }
        if (showResolveSpinner && isResolving && effectiveUrl.isNullOrBlank()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Tokens.Color.BgSunken),
                contentAlignment = Alignment.Center,
            ) {
                app.gamanga.desktop.ui.SmoothLoadingArc(
                    modifier = Modifier.align(Alignment.Center),
                    size = 22.dp,
                    color = Tokens.Color.CoverFallbackTint,
                    strokeWidth = 2.dp,
                )
            }
        }
    }
}

@Composable
private fun DiscoverFilterRow(
    filter: SourceDiscoverFilter,
    selectedValue: String,
    onSelect: (String) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MixText(
            text = filter.label,
            color = Tokens.Color.TextTertiary,
            fontSize = 11.sp,
            style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(filter.options, key = { index, opt -> "${opt.value}_$index" }) { _, opt ->
                DiscoverSubTabChip(
                    label = opt.label,
                    selected = selectedValue == opt.value,
                    onClick = { onSelect(opt.value) },
                )
            }
        }
    }
}

@Composable
private fun ScopeCapsulePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String? = null,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // CONSTRAINT: 悬停背景参与 rememberPacedColorState 时必须基于父容器实底预合成为不透明色，
    // 严禁在 Color.Transparent 与半透明 HoverNeutral 之间直接插值，否则 Oklab 中间帧会闪现暗黑。
    val idleBg = Tokens.Color.BgElevatedSolid
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(idleBg)
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> hoverBg
            else -> idleBg
        },
        durationMs = 150,
        reduced = reduced,
    )
    val fg by rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.OnAccent
            hovered -> Tokens.Color.TextPrimary
            else -> Tokens.Color.TextSecondary
        },
        durationMs = 150,
        reduced = reduced,
    )
    Box(
        modifier = Modifier
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        MixText(
            text = label,
            color = fg,
            fontSize = 12.5.sp,
            style = Tokens.Type.Caption.copy(
                size = 12.5.sp,
                weight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ).toTextStyle(),
            maxLines = 1,
        )
    }
}

@Composable
private fun DiscoverSubTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val idleBg = Tokens.Color.BgSunken
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(idleBg)
    val bg = when {
        selected -> Tokens.Color.Accent
        hovered -> hoverBg
        else -> idleBg
    }
    val fg = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        MixText(
            text = label,
            color = fg,
            fontSize = 12.sp,
            style = Tokens.Type.Caption.copy(weight = if (selected) FontWeight.SemiBold else FontWeight.Normal).toTextStyle(),
            maxLines = 1,
        )
    }
}

@Composable
private fun DiscoverActionPill(
    label: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val idleBg = Tokens.Color.BgElevatedSolid
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(idleBg)
    val bg = when {
        primary -> Tokens.Color.Accent
        hovered -> hoverBg
        else -> idleBg
    }
    val fg = if (primary) Tokens.Color.OnAccent else Tokens.Color.TextPrimary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(bg)
            .border(1.dp, if (primary) Color.Transparent else Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
            .pointerHoverIcon(if (enabled) PointerIcon.Hand else PointerIcon.Default)
            .hoverable(interaction)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 7.dp),
    ) {
        MixText(
            text = label,
            color = fg.copy(alpha = if (enabled) 1f else 0.5f),
            fontSize = 12.sp,
            style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val idleBg = Tokens.Color.BgSunken
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(idleBg)
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(if (hovered) hoverBg else idleBg)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Tokens.Color.TextSecondary,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun DiscoverInlineError(
    message: String,
    onRetry: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Tokens.Color.BgSunken)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        MixText(
            text = message,
            color = Tokens.Color.TextSecondary,
            fontSize = 12.sp,
            style = Tokens.Type.Caption.toTextStyle(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        DiscoverActionPill(label = "重试", primary = false, onClick = onRetry)
    }
}

@Composable
private fun DiscoverEmptySourcesBento(
    onOpenSourceSettings: (() -> Unit)?,
    onOpenBrowseSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BentoSurfaceCard(modifier = modifier) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Tokens.Color.BgSunken),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Discover,
                    contentDescription = null,
                    tint = Tokens.Color.TextSecondary,
                    modifier = Modifier.size(24.dp),
                )
            }
            MixText(
                text = "暂无支持发现页的在线插件",
                color = Tokens.Color.TextPrimary,
                fontSize = 16.sp,
                style = Tokens.Type.Subtitle.copy(size = 16.sp, weight = FontWeight.SemiBold).toTextStyle(),
            )
            MixText(
                text = "安装支持 Venera explore / category 或 Gamanga discover 协议的漫画源插件后，这里会自动呈现精选策展、榜单与分类墙。",
                color = Tokens.Color.TextSecondary,
                fontSize = 13.sp,
                style = Tokens.Type.Body.toTextStyle(),
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (onOpenSourceSettings != null) {
                    DiscoverActionPill(
                        label = "前往插件管理",
                        primary = true,
                        onClick = onOpenSourceSettings,
                    )
                }
                DiscoverActionPill(
                    label = "前往浏览搜索",
                    primary = onOpenSourceSettings == null,
                    onClick = onOpenBrowseSearch,
                )
            }
        }
    }
}
