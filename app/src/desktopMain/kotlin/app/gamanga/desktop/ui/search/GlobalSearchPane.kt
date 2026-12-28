package app.gamanga.desktop.ui.search

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Icon
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.theme.badgeCircleShadow
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softAnimatedDropShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceSearchState
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceSearchOption
import app.gamanga.desktop.source.SourceSearchOptionType
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.domainOf
import app.gamanga.desktop.source.searchUrlOf
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.AppCompactDropdown
import app.gamanga.desktop.ui.AppDropdownOption
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.common.CopyTitleIconButton
import app.gamanga.desktop.ui.library.rememberMangaCoverUri
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DragStripHeight
import app.gamanga.desktop.ui.shell.WaveIconButton
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.roundToInt

/**
 * 全局搜索的结果区（改版）。
 *
 * ## 这一版和上一版的区别（用户 8 条反馈里的 4 条）
 *
 * |---|---|
 * | 「我没有 komga 这个网站源可以去掉」 | 源列表改为调用方传进来的**实际有适配器的源**（`Sources.all()`）。未挂载的源自然消失 |
 * | 「把所有网站源旁边提示的按回车搜索去掉」 | 删掉 `SourceSectionTitle` 里的「按回车搜索」分支 |
 * | 「正在搜索时，漫画源增加一个伪搜索的动效图案…搜索到内容后再渐变成封面，未搜索时动效也要消失」 | 每源内容用 [Crossfade]：`Loading` 显示 2 排**呼吸骨架卡**，`Success` 交叉淡化成真封面，未搜（null）时整块不渲染 |
 * | 「每个漫画源只展示两排，剩余的叠在第二排最后一个封面位置，只有点击后才展开」 | [SourceGrid] 按列数取 `2 × columns` 个槽位；超出时第 2 排最后一格换成 **[+N] 叠加卡**，点击就地展开 |
 *
 * ## 为什么从「一个大网格」改成「每源一块」
 *
 * 上一版所有源混在一个 `LazyVerticalGrid` 里，没法做「每源只两排」——
 * 网格只认全局行，不认「某个源的第 2 排」。现在外层是 `LazyColumn`，
 * 每个源是独立 item，内部自己排两排。
 *
 * ## ：「只显示书架那一行」是怎么做的
 *
 * 「搜索栏有文字但未点击搜索或回车时，只显示书架那一行；点击搜索或回车后，
 * 才显示漫画源信息」。这里**不加开关参数**，而是让调用方在「还没提交」时传
 * `sourceTypes = emptyList()` —— 没有源，自然就只剩书架那一段。
 * 少一个布尔参数，就少一处「参数和列表互相矛盾」的可能。
 */
@Composable
fun GlobalSearchPane(
    query: String,
    /** 书架命中（已按简繁归一化过滤好）。 */
    shelfHits: List<LibraryRepository.ShelfItem>,
    /** 实际可用的源（调用方传 `Sources.all().map { it.id }`）。 */
    sourceTypes: List<SourceId>,
    /** 各源搜索结果状态（key 缺省 = 还没搜）。 */
    sourceStates: Map<SourceId, SourceSearchState>,
    onOpenShelf: (LibraryRepository.ShelfItem) -> Unit,
    onOpenSource: (SourceId, SourceManga) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenLocalLibrary: (() -> Unit)? = null,
    onOpenSourceSettings: (() -> Unit)? = null,
    showEmptySourcesHint: Boolean = true,
    sourceFilterOptions: Map<SourceId, List<List<String>>> = emptyMap(),
    onApplySourceFilters: (SourceId, List<List<String>>) -> Unit = { _, _ -> },
    onLoadMoreSource: (SourceId) -> Unit = {},
    onRefreshSource: ((SourceId) -> Unit)? = null,
    onOpenDiscover: ((SourceId) -> Unit)? = null,
    pinnedSources: Set<SourceId> = emptySet(),
    onTogglePinSource: ((SourceId) -> Unit)? = null,
    topContentPadding: androidx.compose.ui.unit.Dp = 4.dp,
) {
    val listState = rememberLazyListState()
    val sourcesGeneration by Sources.generation.collectAsState()
    val configRevision by app.gamanga.desktop.data.SourceConfig.revision.collectAsState()
    var filterDialogSource by remember { mutableStateOf<SourceId?>(null) }
    var shelfExpanded by remember(query) { mutableStateOf(false) }
    var expandedSources by remember(query) { mutableStateOf<Set<SourceId>>(emptySet()) }
    // 「再次搜索时界面没回到顶点」——关键词变化就回顶
    LaunchedEffect(query) { listState.requestScrollToItem(0) }
    // CONSTRAINT: Eagerly pre-warm collapsed covers per source in parallel (bounded globally and
    // per-source) instead of a single shared FIFO queue, preventing slow/403 top sources from
    // starving bottom sources whose short-TTL presigned cover URLs (e.g. 60s S3 links) would expire.
    val prewarmedCovers = remember(query) { java.util.Collections.synchronizedSet(mutableSetOf<String>()) }
    val prewarmedSources = remember(query) { mutableSetOf<SourceId>() }
    val prewarmGlobalSem = remember(query) { Semaphore(6) }
    val prewarmSourceSems = remember(query) { mutableMapOf<SourceId, Semaphore>() }
    val prewarmScope = rememberCoroutineScope()
    val prewarmJob = remember(query) { SupervisorJob() }
    DisposableEffect(query) {
        onDispose { prewarmJob.cancel() }
    }
    val completedSourceKeys = remember(sourceStates) {
        sourceStates.entries.mapNotNull { (k, v) -> if (v is SourceSearchState.Success) k else null }
    }
    LaunchedEffect(query, completedSourceKeys) {
        if (query.isBlank()) return@LaunchedEffect
        for (type in completedSourceKeys) {
            if (type.isLocal || !prewarmedSources.add(type)) continue
            val items = (sourceStates[type] as? SourceSearchState.Success)?.items ?: continue
            val sourceSem = prewarmSourceSems.getOrPut(type) { Semaphore(4) }
            for (manga in items.take(MaxCollapsedSearchItems)) {
                val url = manga.coverUrl?.trim() ?: continue
                if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                    continue
                }
                val dedupKey = "${type.raw}|$url"
                if (app.gamanga.desktop.data.CoverCache.peekLocalUri(url) == null && prewarmedCovers.add(dedupKey)) {
                    prewarmScope.launch(prewarmJob + Dispatchers.IO) {
                        var cached = false
                        try {
                            sourceSem.withPermit {
                                prewarmGlobalSem.withPermit {
                                    app.gamanga.desktop.data.CoverCache.resolve(url, type)
                                    cached = app.gamanga.desktop.data.CoverCache.peekLocalUri(url) != null
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // 后台预热失败不阻断其它封面
                        } finally {
                            if (!cached) {
                                prewarmedCovers.remove(dedupKey)
                            }
                        }
                    }
                }
            }
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val contentWidth = maxWidth - Tokens.Grid.ContentPaddingH * 2
        val columns = Tokens.Grid.columnsFor(contentWidth)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Tokens.Grid.ContentPaddingH,
                end = Tokens.Grid.ContentPaddingH,
                top = topContentPadding,
                // 底部让出 dock（浮层），否则最后一行被永久遮住
                bottom = 96.dp,
            ),
        ) {
            // ---- 书架命中 ----
            if (query.isNotBlank()) {
                item(key = "sec-shelf-hdr", contentType = "search-header") {
                    SectionTitle(
                        title = "书架",
                        count = if (shelfHits.isEmpty()) null else shelfHits.size,
                        hint = if (shelfHits.isEmpty()) "书架里没有这本" else null,
                    )
                }
                if (shelfHits.isNotEmpty()) {
                    sourceGridRows(
                        sectionKey = "shelf",
                        columns = columns,
                        items = shelfHits,
                        keyOf = { it.entry.id },
                        expanded = shelfExpanded,
                        onExpand = { shelfExpanded = true },
                    ) { item ->
                        val resolvedCover = rememberMangaCoverUri(
                            mangaId = item.entry.id,
                            remoteCoverUrl = item.entry.coverUrl,
                            source = item.entry.source,
                        )
                        SearchCard(
                            title = item.entry.title,
                            coverUrl = resolvedCover,
                            placeholderColor = Color(item.coverColorArgb),
                            subtitle = item.chapterLabel,
                            sourceType = item.entry.source,
                            onClick = { onOpenShelf(item) },
                        )
                    }
                }
            }

            // ---- 无可用在线源/自建书库时的中立空态引导（启动装配中显示轻加载态，应用退出关停期不闪现空态） ----
            if (showEmptySourcesHint && sourceTypes.isEmpty()) {
                item(key = "sec-empty-sources") {
                    val pluginLifecycle by app.gamanga.desktop.plugin.PluginManager.lifecycleState.collectAsState()
                    when (pluginLifecycle) {
                        app.gamanga.desktop.plugin.PluginLifecycleState.SHUTTING_DOWN -> {
                            Spacer(Modifier.height(0.dp))
                        }
                        app.gamanga.desktop.plugin.PluginLifecycleState.LOADING -> {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 24.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                MixText(
                                    text = "正在加载漫画源插件…",
                                    color = Tokens.Color.TextSecondary,
                                    fontSize = Tokens.Type.Caption.size,
                                    style = Tokens.Type.Caption.toTextStyle(),
                                )
                            }
                        }
                        else -> {
                            EmptySourcesCard(
                                onOpenLocalLibrary = onOpenLocalLibrary,
                                onOpenSourceSettings = onOpenSourceSettings,
                            )
                        }
                    }
                }
            }

            // ---- 各源 ----
            sourceTypes.forEach { type ->
                val state = sourceStates[type]
                val success = state as? SourceSearchState.Success
                val successItems = success?.items.orEmpty()
                item(key = "src-hdr-$type", contentType = "search-header") {
                    val domain = remember(type, sourcesGeneration, configRevision) { domainOf(type) }
                    val loginUrl = remember(type, domain, sourcesGeneration, configRevision) {
                        SourceRegistry.loginUrlFor(type) ?: SourceRegistry.loginUrlForDomain(domain)
                    }
                    val siteUrl = remember(type, query, loginUrl, sourcesGeneration, configRevision) {
                        searchUrlOf(type, query)
                            ?: loginUrl
                            ?: app.gamanga.desktop.data.SourceConfig.baseUrl(type).takeIf { it.isNotBlank() }
                    }
                    val filterSchema = remember(type, sourcesGeneration) {
                        Sources.of(type)?.searchOptions.orEmpty()
                    }
                    val hasCustomFilters = remember(type, sourceFilterOptions, filterSchema) {
                        val active = sourceFilterOptions[type] ?: return@remember false
                        filterSchema.indices.any { i ->
                            val picked = active.getOrNull(i).orEmpty()
                            picked != filterSchema[i].defaultValues
                        }
                    }
                    val supportsDiscover = remember(type, sourcesGeneration) {
                        !type.isLocal && !type.isSelfHosted && Sources.of(type)?.discoverSchema?.isAvailable == true
                    }
                    SourceSectionTitle(
                        type = type,
                        state = state,
                        pinned = type in pinnedSources,
                        onTogglePin = if (onTogglePinSource != null) {
                            { onTogglePinSource(type) }
                        } else {
                            null
                        },
                        onRefresh = if (onRefreshSource != null) {
                            { onRefreshSource(type) }
                        } else {
                            null
                        },
                        onOpenDiscover = if (supportsDiscover && onOpenDiscover != null) {
                            { onOpenDiscover(type) }
                        } else {
                            null
                        },
                        onOpenSite = if (siteUrl != null) {
                            { onOpenBrowser(siteUrl, domain) }
                        } else {
                            null
                        },
                        hasFilters = filterSchema.isNotEmpty(),
                        filtersActive = hasCustomFilters,
                        onOpenFilters = if (filterSchema.isNotEmpty()) {
                            { filterDialogSource = type }
                        } else {
                            null
                        },
                    )
                    // 非结果列表状态保持轻量交叉淡化；有结果的网格行拆分为独立 LazyColumn item 以便视口虚拟化
                    val headerPhase = when {
                        state == null -> 0
                        state is SourceSearchState.Loading -> 1
                        state is SourceSearchState.Success && successItems.isEmpty() -> 2
                        state is SourceSearchState.Failed -> 3
                        else -> 0
                    }
                    Crossfade(targetState = headerPhase, animationSpec = tween(280), label = "srcPhase") { p ->
                        when (p) {
                            1 -> SkeletonGrid(columns = columns)
                            2 -> StateLine("这个源没有这本 · 可尝试简短关键词或点右上角在浏览器查看")
                            3 -> {
                                // 失败不只是一句红字：网络类失败（连不上 / 超时 / DNS）要把
                                // 「可能需要开代理」说清楚，否则用户只会以为程序坏了。
                                val message = (state as? SourceSearchState.Failed)?.message
                                    ?.lineSequence()
                                    ?.firstOrNull { it.isNotBlank() }
                                    ?.trim()
                                    ?.take(80)
                                    ?: "搜索失败"
                                Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    StateLine(message, danger = true, padded = false)
                                    StateLine(
                                        if (looksLikeNetworkFailure(message)) "网络原因导致，可能需要开启代理后重试"
                                        else "可稍后重试，或在浏览器里打开该站点看看",
                                        padded = false,
                                    )
                                }
                            }
                            else -> Spacer(Modifier.height(0.dp))
                        }
                    }
                }
                if (success != null && successItems.isNotEmpty()) {
                    val isExpanded = (type in expandedSources) || success.page > 0
                    sourceGridRows(
                        sectionKey = "src-$type",
                        columns = columns,
                        items = successItems,
                        keyOf = { it.sourceId },
                        expanded = isExpanded,
                        onExpand = { expandedSources = expandedSources + type },
                    ) { manga ->
                        SearchCard(
                            title = manga.title,
                            coverUrl = manga.coverUrl,
                            placeholderColor = Tokens.Color.BgSunken,
                            subtitle = manga.author,
                            sourceType = type,
                            onClick = { onOpenSource(type, manga) },
                        )
                    }
                    if (success.hasMore) {
                        item(key = "src-more-$type", contentType = "search-more") {
                            Box(Modifier.padding(top = 10.dp)) {
                                LoadMoreSearchButton(
                                    loading = success.loadingMore,
                                    onClick = { onLoadMoreSource(type) },
                                )
                            }
                        }
                    }
                }
            }
        }
        val activeFilterSource = filterDialogSource
        if (activeFilterSource != null) {
            val schema = remember(activeFilterSource, sourcesGeneration) {
                Sources.of(activeFilterSource)?.searchOptions.orEmpty()
            }
            if (schema.isNotEmpty()) {
                SourceSearchFilterDialog(
                    sourceName = sourceNameOf(activeFilterSource),
                    schema = schema,
                    initialValues = sourceFilterOptions[activeFilterSource],
                    onDismiss = { filterDialogSource = null },
                    onApply = { chosen ->
                        filterDialogSource = null
                        onApplySourceFilters(activeFilterSource, chosen)
                    },
                )
            } else {
                filterDialogSource = null
            }
        }
    }
}

/** 折叠态下每个源默认优先展示的条目上限，超出部分收进「+N」折叠卡片，减少首屏并发封面请求。 */
private const val MaxCollapsedSearchItems = 7

/**
 * 一个源的卡片网格：默认优先展示前 7 部，超出部分折叠成末位的「+N」卡。
 *
 * ## 为什么不用 LazyVerticalGrid
 *
 * 外层已经是 `LazyColumn`（每个源一个 item），LazyGrid 套在 Lazy 里高度不可知
 * （无限高度约束会崩）。这里用 `Row + weight` 手工排更稳、也更好控制折叠。
 *
 * 展开状态存在本组件内（`remember(items.size, columns)`）：换关键词时结果变了就自动收回。
 */
/**
 * 将搜索结果网格按行拆分为独立 LazyColumn item，确保展开大量结果时保持视口虚拟化，
 * 同时保留折叠态末位 [+N] 展开卡与等宽对齐。
 */
private fun <T> androidx.compose.foundation.lazy.LazyListScope.sourceGridRows(
    sectionKey: String,
    columns: Int,
    items: List<T>,
    keyOf: (T) -> String,
    expanded: Boolean,
    onExpand: () -> Unit,
    card: @Composable (T) -> Unit,
) {
    val safeColumns = columns.coerceAtLeast(1)
    val collapsed = !expanded && items.size > MaxCollapsedSearchItems
    val visible = if (!collapsed) items else items.take(MaxCollapsedSearchItems)
    val hidden = items.size - visible.size
    val rows = visible.chunked(safeColumns)
    rows.forEachIndexed { rowIndex, rowItems ->
        val isLastRow = rowIndex == rows.lastIndex
        val showExpand = collapsed && isLastRow && rowItems.size < safeColumns
        item(key = "$sectionKey-row-$rowIndex", contentType = "search-row") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = if (rowIndex == 0) 0.dp else Tokens.Grid.CoverGapV),
                horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
            ) {
                rowItems.forEach { item ->
                    key(keyOf(item)) {
                        Box(Modifier.weight(1f)) { card(item) }
                    }
                }
                if (showExpand) {
                    Box(Modifier.weight(1f)) {
                        ExpandBadge(hidden = hidden, onClick = onExpand)
                    }
                }
                repeat(safeColumns - rowItems.size - (if (showExpand) 1 else 0)) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
    if (collapsed && visible.size % safeColumns == 0) {
        item(key = "$sectionKey-row-expand", contentType = "search-row") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = Tokens.Grid.CoverGapV),
                horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
            ) {
                Box(Modifier.weight(1f)) { ExpandBadge(hidden = hidden, onClick = onExpand) }
                repeat(safeColumns - 1) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** 「+N」叠加卡：与封面同尺寸、同圆角，压在第 2 排末位。点开就地展开。 */
@Composable
private fun ExpandBadge(hidden: Int, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(3f / 4f)
            .clip(RoundedCornerShape(Tokens.Radius.Card))
            .background(if (hovered) Tokens.Color.BgSunken else Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card))
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            MixText(
                text = "+$hidden",
                color = Tokens.Color.AccentText,
                fontSize = Tokens.Type.Subtitle.size,
                style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle()
                    .copy(fontFeatureSettings = "tnum"),
            )
            Spacer(Modifier.height(2.dp))
            MixText(
                text = "展开",
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
        }
    }
}

/**
 * 伪搜索骨架：两排等待封面的空卡，用明度呼吸（alpha 0.45↔0.85，1400ms 周期）表示加载中。
 */
@Composable
private fun SkeletonGrid(columns: Int) {
    val reduced = LocalReduceMotion.current
    val breathState = remember { androidx.compose.runtime.mutableFloatStateOf(0.65f) }
    LaunchedEffect(reduced) {
        if (reduced) {
            breathState.floatValue = 0.65f
            return@LaunchedEffect
        }
        val stepMs = 64L
        var t = 0f
        while (true) {
            kotlinx.coroutines.delay(stepMs)
            t = (t + stepMs / 1400f) % 2f
            val wave = if (t <= 1f) t else 2f - t
            breathState.floatValue = 0.45f + 0.40f * wave
        }
    }
    val totalSlots = MaxCollapsedSearchItems + 1
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV)) {
        var remaining = totalSlots
        while (remaining > 0) {
            val rowCount = minOf(columns, remaining)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
            ) {
                repeat(rowCount) {
                    Box(
                        Modifier
                            .weight(1f)
                            .aspectRatio(3f / 4f)
                            .graphicsLayer { alpha = breathState.floatValue }
                            .clip(RoundedCornerShape(Tokens.Radius.Card))
                            .background(
                                Brush.verticalGradient(
                                    listOf(Tokens.Color.BgElevatedSolid, Tokens.Color.BgSunken),
                                )
                            )
                    )
                }
                repeat(columns - rowCount) {
                    Spacer(Modifier.weight(1f))
                }
            }
            remaining -= rowCount
        }
    }
}

/** 一行状态文字（空结果 / 失败）。 */
@Composable
private fun StateLine(text: String, danger: Boolean = false, padded: Boolean = true) {
    MixText(
        text = text,
        color = if (danger) Tokens.Color.Danger else Tokens.Color.TextTertiary,
        fontSize = Tokens.Type.Caption.size,
        style = Tokens.Type.Caption.toTextStyle(),
        modifier = if (padded) Modifier.padding(vertical = 6.dp) else Modifier,
    )
}

/** 连接类失败（超时 / 连不上 / DNS / SSL / 重置）才提示开代理，解析错、404 之类不误导。 */
internal fun looksLikeNetworkFailure(message: String): Boolean {
    val text = message.lowercase()
    return listOf(
        "connect", "timed out", "timeout", "unknown host", "unresolved",
        "ssl", "handshake", "reset", "refused", "unreachable",
        "socks", "proxy", "eof", "broken pipe", "no route", "dns", "407",
        "连接", "超时", "网络", "代理",
    ).any { text.contains(it) }
}

/** 分区标题（书架）：标题 + 计数 + 右侧提示。 */
@Composable
private fun SectionTitle(title: String, count: Int?, hint: String?) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        MixText(
            text = title,
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Subtitle.size,
            style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle(),
        )
        if (count != null) {
            Spacer(Modifier.width(10.dp))
            MixText(
                text = "$count 部",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
            )
        }
        if (hint != null) {
            Spacer(Modifier.width(10.dp))
            MixText(
                text = hint,
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }
    }
}

/** 既无在线插件也无自建书库时的中立空态引导卡片。 */
@Composable
private fun EmptySourcesCard(
    onOpenLocalLibrary: (() -> Unit)?,
    onOpenSourceSettings: (() -> Unit)?,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 18.dp)
            .testTag("global-search-empty-sources")
            .clip(RoundedCornerShape(Tokens.Radius.Card))
            .background(Tokens.Color.BgSunken)
            .padding(horizontal = 24.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MixText(
            text = "暂无可用的在线源或自建书库",
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Subtitle.size,
            style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle(),
        )
        MixText(
            text = "可前往本地书库阅读本地漫画，或在「设置 → 扩展 → 插件源」导入 JS 漫画源插件，或在「书库浏览器」配置 Komga / Kavita / OPDS 自建书库。",
            color = Tokens.Color.TextSecondary,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.toTextStyle(),
        )
        if (onOpenLocalLibrary != null || onOpenSourceSettings != null) {
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onOpenLocalLibrary != null) {
                    EmptySourceActionButton(
                        label = "打开本地书库",
                        primary = true,
                        onClick = onOpenLocalLibrary,
                    )
                }
                if (onOpenSourceSettings != null) {
                    EmptySourceActionButton(
                        label = "前往插件源设置",
                        primary = false,
                        onClick = onOpenSourceSettings,
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptySourceActionButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(Tokens.Radius.Control)
    Box(
        Modifier
            .clip(shape)
            .background(if (primary) Tokens.Color.Accent else Tokens.Color.BgElevatedSolid)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = if (primary) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
        )
    }
}

/**
 * 源分区标题：源名 + **单源刷新小图标** + **登录/浏览器小图标** + 状态。
 */
@Composable
private fun SourceSectionTitle(
    type: SourceId,
    state: SourceSearchState?,
    pinned: Boolean = false,
    onTogglePin: (() -> Unit)? = null,
    onRefresh: (() -> Unit)? = null,
    onOpenDiscover: (() -> Unit)? = null,
    onOpenSite: (() -> Unit)?,
    hasFilters: Boolean = false,
    filtersActive: Boolean = false,
    onOpenFilters: (() -> Unit)? = null,
) {
    val pinInteraction = remember { MutableInteractionSource() }
    val pinHovered by pinInteraction.collectIsHoveredAsState()
    val refreshInteraction = remember { MutableInteractionSource() }
    val refreshHovered by refreshInteraction.collectIsHoveredAsState()
    val discoverInteraction = remember { MutableInteractionSource() }
    val discoverHovered by discoverInteraction.collectIsHoveredAsState()
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val isLoading = state is SourceSearchState.Loading
    Row(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MixText(
            text = sourceNameOf(type),
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Subtitle.size,
            style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle(),
        )
        if (onTogglePin != null) {
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            pinned -> Tokens.Color.Accent.copy(alpha = 0.14f)
                            pinHovered -> Tokens.Color.HoverNeutral
                            else -> Color.Transparent
                        },
                    )
                    .hoverable(pinInteraction)
                    .testTag("source-pin-${type.raw}")
                    .clickable(interactionSource = pinInteraction, indication = null, onClick = onTogglePin),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Pin,
                    contentDescription = if (pinned) "取消置顶" else "置顶该源",
                    tint = when {
                        pinned -> Tokens.Color.AccentText
                        pinHovered -> Tokens.Color.TextPrimary
                        else -> Tokens.Color.TextTertiary
                    },
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        if (onRefresh != null) {
            Spacer(Modifier.width(if (onTogglePin != null) 2.dp else 6.dp))
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(if (refreshHovered && !isLoading) Tokens.Color.HoverNeutral else Color.Transparent)
                    .hoverable(refreshInteraction)
                    .testTag("source-refresh-${type.raw}")
                    .clickable(
                        enabled = !isLoading,
                        interactionSource = refreshInteraction,
                        indication = null,
                        onClick = onRefresh,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Refresh,
                    contentDescription = "重新搜索该源",
                    tint = when {
                        isLoading -> Tokens.Color.TextTertiary.copy(alpha = 0.45f)
                        refreshHovered -> Tokens.Color.TextPrimary
                        else -> Tokens.Color.TextTertiary
                    },
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        if (onOpenDiscover != null) {
            Spacer(Modifier.width(if (onRefresh != null) 2.dp else 6.dp))
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(if (discoverHovered) Tokens.Color.HoverNeutral else Color.Transparent)
                    .hoverable(discoverInteraction)
                    .testTag("source-discover-${type.raw}")
                    .clickable(interactionSource = discoverInteraction, indication = null, onClick = onOpenDiscover),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Discover,
                    contentDescription = "打开发现页",
                    tint = if (discoverHovered) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        if (onOpenSite != null) {
            Spacer(Modifier.width(if (onRefresh != null || onOpenDiscover != null) 2.dp else 6.dp))
            // 浏览器/登录入口：圆形小图标，hover 标准中性灰
            Box(
                Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
                    .hoverable(interaction)
                    .testTag("source-browser-${type.raw}")
                    .clickable(interactionSource = interaction, indication = null, onClick = onOpenSite),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = DockIcons.Globe,
                    contentDescription = "打开内嵌浏览器",
                    tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        when {
            pinHovered && onTogglePin != null -> MixText(
                text = if (pinned) "取消置顶" else "置顶该源",
                color = if (pinned) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
            refreshHovered && onRefresh != null && !isLoading -> MixText(
                text = "重新搜索该源",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
            discoverHovered && onOpenDiscover != null -> MixText(
                text = "打开发现页",
                color = Tokens.Color.AccentText,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
            hovered && onOpenSite != null -> MixText(
                text = "打开内嵌浏览器",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
            state is SourceSearchState.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                app.gamanga.desktop.ui.SmoothLoadingArc(size = 13.dp, strokeWidth = 1.6.dp, color = Tokens.Color.Indicator)
                Spacer(Modifier.width(6.dp))
                MixText(
                    text = "搜索中",
                    color = Tokens.Color.TextTertiary,
                    fontSize = Tokens.Type.Micro.size,
                    style = Tokens.Type.Micro.toTextStyle(),
                )
            }
            state is SourceSearchState.Failed -> MixText(
                text = "连接失败",
                color = Tokens.Color.Danger,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle(),
            )
            state is SourceSearchState.Success -> MixText(
                text = "${state.items.size} 部",
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Micro.size,
                style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
            )
            // 未搜 / 已搜完但该源还没回来 → 什么都不显示（不再有「按回车搜索」）
            else -> Unit
        }
        if (hasFilters && onOpenFilters != null) {
            Spacer(Modifier.weight(1f))
            val filterInteraction = remember { MutableInteractionSource() }
            val filterHovered by filterInteraction.collectIsHoveredAsState()
            val pillShape = RoundedCornerShape(percent = 50)
            Row(
                modifier = Modifier
                    .clip(pillShape)
                    .background(if (filterHovered) Tokens.Color.HoverNeutral else Tokens.Color.PanelCard)
                    .border(1.dp, Tokens.Color.BorderHairline, pillShape)
                    .hoverable(filterInteraction)
                    .clickable(interactionSource = filterInteraction, indication = null, onClick = onOpenFilters)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MixText(
                    text = if (filtersActive) "筛选 · 已启用" else "筛选",
                    color = if (filtersActive) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                    fontSize = Tokens.Type.Micro.size,
                    style = Tokens.Type.Micro.toTextStyle().copy(
                        fontWeight = if (filtersActive) FontWeight.Medium else FontWeight.Normal,
                    ),
                )
            }
        }
    }
}

@Composable
private fun LoadMoreSearchButton(
    loading: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(percent = 50)
    Box(Modifier.fillMaxWidth().padding(top = 4.dp), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier
                .clip(shape)
                .background(if (hovered && !loading) Tokens.Color.HoverNeutral else Tokens.Color.BgSunken)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .hoverable(interaction)
                .clickable(
                    enabled = !loading,
                    interactionSource = interaction,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (loading) {
                SmoothLoadingArc(
                    Modifier.size(12.dp),
                    strokeWidth = 1.6.dp,
                    color = Tokens.Color.Indicator,
                )
            }
            MixText(
                text = if (loading) "正在加载更多…" else "加载更多",
                color = if (loading) Tokens.Color.TextTertiary else Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSearchFilterDialog(
    sourceName: String,
    schema: List<SourceSearchOption>,
    initialValues: List<List<String>>?,
    onDismiss: () -> Unit,
    onApply: (List<List<String>>) -> Unit,
) {
    var draft by remember(schema, initialValues) {
        mutableStateOf(
            schema.mapIndexed { idx, opt ->
                initialValues?.getOrNull(idx) ?: opt.defaultValues
            },
        )
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .widthIn(min = 380.dp, max = 460.dp)
                .heightIn(max = 560.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Dialog))
                .background(Tokens.Color.PanelCanvas)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MixText(
                text = "$sourceName · 搜索筛选",
                color = Tokens.Color.TextPrimary,
                style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle(),
            )
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                schema.forEachIndexed { idx, opt ->
                    val currentValues = draft.getOrNull(idx).orEmpty()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MixText(
                            text = opt.label,
                            color = Tokens.Color.TextPrimary,
                            style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                        )
                        when (opt.type) {
                            SourceSearchOptionType.DROPDOWN -> {
                                val selectedVal = currentValues.firstOrNull() ?: opt.choices.firstOrNull()?.value.orEmpty()
                                val selectedLabel = opt.choices.firstOrNull { it.value == selectedVal }?.label ?: selectedVal
                                AppCompactDropdown(
                                    selectedLabel = selectedLabel,
                                    options = opt.choices.map { choice ->
                                        AppDropdownOption(
                                            label = choice.label,
                                            selected = choice.value == selectedVal,
                                            onSelect = {
                                                draft = draft.toMutableList().also { it[idx] = listOf(choice.value) }
                                            },
                                        )
                                    },
                                    maxTriggerWidth = 360.dp,
                                )
                            }
                            SourceSearchOptionType.SELECT, SourceSearchOptionType.MULTI_SELECT -> {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    opt.choices.forEach { choice ->
                                        val selected = choice.value in currentValues
                                        val chipInteraction = remember { MutableInteractionSource() }
                                        val chipHovered by chipInteraction.collectIsHoveredAsState()
                                        val chipShape = RoundedCornerShape(percent = 50)
                                        Box(
                                            modifier = Modifier
                                                .clip(chipShape)
                                                .background(
                                                    when {
                                                        selected -> Tokens.Color.Accent
                                                        chipHovered -> Tokens.Color.HoverNeutral
                                                        else -> Tokens.Color.BgSunken
                                                    },
                                                )
                                                .then(
                                                    if (selected) Modifier
                                                    else Modifier.border(1.dp, Tokens.Color.BorderHairline, chipShape),
                                                )
                                                .hoverable(chipInteraction)
                                                .clickable(interactionSource = chipInteraction, indication = null) {
                                                    val nextVals = if (opt.type == SourceSearchOptionType.MULTI_SELECT) {
                                                        if (selected) currentValues - choice.value else currentValues + choice.value
                                                    } else {
                                                        listOf(choice.value)
                                                    }
                                                    draft = draft.toMutableList().also { it[idx] = nextVals }
                                                }
                                                .padding(horizontal = 10.dp, vertical = 5.dp),
                                        ) {
                                            MixText(
                                                text = choice.label,
                                                color = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                                                fontSize = Tokens.Type.Caption.size,
                                                style = Tokens.Type.Caption.toTextStyle().copy(
                                                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                                ),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val resetInteraction = remember { MutableInteractionSource() }
                val resetHovered by resetInteraction.collectIsHoveredAsState()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (resetHovered) Tokens.Color.HoverNeutral else Color.Transparent)
                        .hoverable(resetInteraction)
                        .clickable(interactionSource = resetInteraction, indication = null) {
                            draft = schema.map { it.defaultValues }
                        }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    MixText(
                        text = "重置",
                        color = Tokens.Color.TextSecondary,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                }
                Spacer(Modifier.weight(1f))
                val cancelInteraction = remember { MutableInteractionSource() }
                val cancelHovered by cancelInteraction.collectIsHoveredAsState()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (cancelHovered) Tokens.Color.HoverNeutral else Tokens.Color.PanelCard)
                        .hoverable(cancelInteraction)
                        .clickable(interactionSource = cancelInteraction, indication = null, onClick = onDismiss)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    MixText(
                        text = "取消",
                        color = Tokens.Color.TextPrimary,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                }
                val applyInteraction = remember { MutableInteractionSource() }
                val applyHovered by applyInteraction.collectIsHoveredAsState()
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (applyHovered) Tokens.Color.AccentHover else Tokens.Color.Accent)
                        .hoverable(applyInteraction)
                        .clickable(interactionSource = applyInteraction, indication = null) {
                            onApply(draft)
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    MixText(
                        text = "应用并搜索",
                        color = Tokens.Color.OnAccent,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.copy(weight = FontWeight.Medium).toTextStyle(),
                    )
                }
            }
        }
    }
}

/**
 * 搜索结果卡：封面 3:4 + 一行标题 + 一行副标题。
 *
 * `internal` 而不是 `private`：浏览历史（[BrowseHistoryPane]）用的是**同一张卡**——
 * 「展示样式依据现有 UI 风格及规范设计」，两处各写一份必然走样。
 *
 * ## hover 动效（用户「浏览页动效太死硬，要对齐书架」）
 *
 * 旧实现是 `.padding(top = if (hovered) 0.dp else 3.dp)` —— 一帧内**布局**跳 3dp，
 * 阴影也没有动画，所以鼠标移上去像被「啪」地弹了一下。
 *
 * 现在与 `ShelfCard` 完全同一套：`rememberPacedFloatState` 驱动
 * **抬升 3dp**（`graphicsLayer.translationY`，只动封面不动文字、不触发布局）
 * + `softAnimatedDropShadow` 平滑高斯投影（无分层、零组合重组）。
 *
 * @param multi 多选态（浏览历史用）：此时不抬升，改在右上角画勾选圈
 * @param picked 已被勾选
 * @param onContextMenu 右键回调，上报**窗口绝对坐标**（菜单是页面级的一个，卡片不自己弹）
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun SearchCard(
    title: String,
    coverUrl: String?,
    placeholderColor: Color,
    subtitle: String?,
    onClick: () -> Unit,
    multi: Boolean = false,
    picked: Boolean = false,
    onContextMenu: ((Offset) -> Unit)? = null,
    sourceType: app.gamanga.desktop.model.SourceId? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // 多选态下不做 hover 抬升：那时用户要的是「点选」，抬升会让人以为已经选中（同书架口径）
    val lifted = hovered && (!multi || picked)
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (lifted) 1f else 0f,
        durationMs = 170,
    )
    var originInWindow by remember { mutableStateOf(IntOffset.Zero) }

    Column(
        Modifier
            .onGloballyPositioned { coords ->
                val o = coords.localToWindow(Offset.Zero)
                val next = IntOffset(o.x.roundToInt(), o.y.roundToInt())
                if (next != originInWindow) originInWindow = next
            }
            // 右键必须在点击之前截胡并 consume：`clickable` 不区分左右键，
            // 右键会既弹菜单又打开详情页（书架页踩过，这里同一套写法）
            .onPointerEvent(PointerEventType.Press) { event ->
                if (event.changes.any { it.isConsumed }) return@onPointerEvent
                when {
                    event.buttons.isSecondaryPressed && onContextMenu != null -> {
                        val press = event.changes.first().position
                        event.changes.forEach { it.consume() }
                        onContextMenu(Offset(originInWindow.x + press.x, originInWindow.y + press.y))
                    }
                    event.buttons.isPrimaryPressed -> {
                        event.changes.forEach { it.consume() }
                        onClick()
                    }
                }
            }
            .hoverable(interaction)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                // 抬升只作用在封面上（文字保持原位）——书架卡片就是这样，整块动会让人眼晕
                .graphicsLayer { translationY = -3.dp.toPx() * hoverProgressState.value }
                .softAnimatedDropShadow(
                    progressProvider = { hoverProgressState.value },
                    blurRadius = 11.dp,
                    cornerRadius = Tokens.Radius.Card,
                    restOffsetY = 2.dp,
                    hoverOffsetY = 6.dp,
                    restSpread = 0.dp,
                    hoverSpread = 1.dp,
                    restAlpha = 0.11f,
                    hoverAlpha = 0.24f,
                )
                .clip(RoundedCornerShape(Tokens.Radius.Card))
                .then(
                    if (picked) Modifier.border(3.dp, Tokens.Color.Indicator, RoundedCornerShape(Tokens.Radius.Card))
                    else Modifier
                )
                .aspectRatio(3f / 4f)
                .background(placeholderColor),
        ) {
            if (coverUrl != null) {
                val isOnlineHttpCover = sourceType != null && !sourceType.isLocal &&
                    (coverUrl.startsWith("http://", ignoreCase = true) ||
                        coverUrl.startsWith("https://", ignoreCase = true))
                var resolvedCoverUrl by remember(coverUrl, sourceType) {
                    mutableStateOf(
                        if (isOnlineHttpCover) {
                            app.gamanga.desktop.data.CoverCache.peekLocalUri(coverUrl)
                        } else {
                            coverUrl
                        },
                    )
                }
                if (isOnlineHttpCover && resolvedCoverUrl == null) {
                    androidx.compose.runtime.LaunchedEffect(coverUrl, sourceType) {
                        resolvedCoverUrl = app.gamanga.desktop.data.CoverCache.resolve(coverUrl, sourceType)
                            ?: coverUrl
                    }
                }
                val effectiveUrl = resolvedCoverUrl
                if (effectiveUrl != null) {
                    val mediaAccess = remember(effectiveUrl, sourceType) {
                        app.gamanga.desktop.data.CoverCache.mediaAccessFor(effectiveUrl, sourceType)
                    }
                    RemoteImage(
                        url = effectiveUrl,
                        contentDescription = title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                        mediaAccess = mediaAccess,
                    )
                }
            }
            if (multi) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .size(24.dp)
                        .badgeCircleShadow()
                        .clip(CircleShape)
                        .background(if (picked) Tokens.Color.Accent else Tokens.Color.BgElevatedSolid.copy(alpha = 0.92f))
                        .border(
                            width = 1.5.dp,
                            color = if (picked) Tokens.Color.Indicator else Tokens.Color.BorderHairline,
                            shape = CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (picked) {
                        Icon(
                            imageVector = DockIcons.Check,
                            contentDescription = null,
                            tint = Tokens.Color.OnAccent,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        // **文字区固定高度**（「封面没有对齐，封面比例各不相同」）。
        // 根因：同一排里有的卡有副标题、有的没有（源结果 author 常为 null），
        // 卡片总高就参差不齐，视觉上像「封面比例不同」。固定 36dp = 标题 22 + 间隙 2 + 副标题 16。
        Box(Modifier.height(36.dp).fillMaxWidth()) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MixText(
                        text = title,
                        color = Tokens.Color.TextPrimary,
                        fontSize = Tokens.Type.Body.size,
                        style = Tokens.Type.Body.copy(weight = FontWeight.Medium).toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (!multi && title.isNotBlank()) {
                        Spacer(Modifier.width(4.dp))
                        CopyTitleIconButton(title = title)
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    MixText(
                        text = subtitle,
                        color = Tokens.Color.TextSecondary,
                        fontSize = Tokens.Type.Caption.size,
                        style = Tokens.Type.Caption.toTextStyle(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * 全应用统一的成功绿打勾徽章：实心 [Tokens.Color.Success] 圆底 + 白色 [DockIcons.Check]，
 * 复用 Dock 搜索完成态的弹簧旋转缩放动效。
 */
@Composable
fun SuccessCheckBadge(
    size: Dp = 18.dp,
    iconSize: Dp = 11.dp,
    animationKey: Any? = Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(animationKey, reduced) {
        if (reduced) {
            progress.snapTo(1f)
        } else {
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = 0.62f,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            )
        }
    }
    val p = progress.value
    Box(
        modifier
            .size(size)
            .graphicsLayer {
                val badgeScale = 0.84f + 0.16f * p
                scaleX = badgeScale
                scaleY = badgeScale
            }
            .clip(CircleShape)
            .background(Tokens.Color.Success),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Check,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier
                .size(iconSize)
                .graphicsLayer {
                    alpha = p.coerceIn(0f, 1f)
                    val s = 0.55f + 0.45f * p
                    scaleX = s
                    scaleY = s
                    rotationZ = 80f * (1f - p)
                },
        )
    }
}

/**
 * 搜索顶栏：居中「胶囊输入框 + 圆形搜索键」。
 *
 * 与书架页的顶栏同构（宽度也固定 420dp）。区别：这里的搜索键/回车才真正开始搜源。
 *
 * @param showEnterAction 输入了内容、但还没提交时，在**搜索栏最右端**浮出一个小回车图标。
 * 第四版口径：「取消气泡回车按钮的提示，改为在搜索栏最右侧放置一个
 *   回车小图标，并与现有 UI 风格保持统一」——前三版都是往搜索框**外面**挂东西
 *   （气泡/水滴），这一版回到框内、与搜索框同高同色，就是搜索栏的一部分。
 * @param bounds 传同一个 [SearchBarBounds] 给页面根的
 *   [dismissSearchFocusOnOutsidePress]，就能实现「点搜索框外面失焦」。
 * @param leading 搜索条**左端外侧**的一个槽位（书架页放阅读统计入口）。
 *   为什么不用「Row 里排一排」：那样加了按钮整条搜索栏会右移，两边页面就不齐了。
 *   这里用 `offset` 把槽位锚在居中搜索条的左端之外，搜索条自己的位置**一个像素都不动**。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SearchTopBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    autoFocus: Boolean = false,
    showEnterAction: Boolean = false,
    showClearAction: Boolean = false,
    clearContentDescription: String = "清除搜索内容",
    onClear: (() -> Unit)? = null,
    bounds: SearchBarBounds? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    accent: Color = Tokens.Color.Accent,
    deferWhileComposing: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focusIndicator = if (accent == Tokens.Color.Accent) Tokens.Color.Indicator else accent
    val focusRequester = remember { FocusRequester() }
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(text = query, selection = TextRange(query.length)))
    }
    // CONSTRAINT: 仅在非中文输入法组合态时同步外部 query，并将光标置于末尾；
    // 防止书架→浏览页跳转或输入法首字母拼音时重置光标到第 0 位或打断候选框。
    if (fieldValue.text != query && (!deferWhileComposing || fieldValue.composition == null)) {
        fieldValue = TextFieldValue(text = query, selection = TextRange(query.length))
    }
    LaunchedEffect(autoFocus) {
        if (autoFocus) runCatching { focusRequester.requestFocus() }
    }
    Box(
        modifier.fillMaxWidth().height(60.dp).padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .width(SearchBarWidth)
                // 记下这一组在窗口里的矩形：页面根据此判断「这一下是不是点在搜索框外」
                .onGloballyPositioned { bounds?.recordBar(it.boundsInWindow()) },
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .height(42.dp)
                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Capsule, offsetY = 1.dp, color = Color(0x14000000))
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(
                        width = 1.dp,
                        color = if (focused) focusIndicator.copy(alpha = 0.55f) else Tokens.Color.BorderHairline,
                        shape = RoundedCornerShape(Tokens.Radius.Capsule),
                    )
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(
                    imageVector = DockIcons.Search,
                    contentDescription = null,
                    tint = Tokens.Color.TextTertiary,
                    modifier = Modifier.size(16.dp),
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (fieldValue.text.isEmpty()) {
                        MixText(
                            text = "搜索漫画",
                            color = Tokens.Color.TextTertiary,
                            fontSize = Tokens.Type.Body.size,
                            style = Tokens.Type.Body.toTextStyle(),
                        )
                    }
                    BasicTextField(
                        value = fieldValue,
                        onValueChange = { next ->
                            fieldValue = next
                            if (!deferWhileComposing || next.composition == null) {
                                if (next.text != query) onQueryChange(next.text)
                            }
                        },
                        singleLine = true,
                        textStyle = Tokens.Type.Body.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                        cursorBrush = SolidColor(focusIndicator),
                        interactionSource = interaction,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            if (fieldValue.text != query) onQueryChange(fieldValue.text)
                            onSearch()
                        }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    )
                }
                // 右端内嵌操作图标：未提交时显示回车图标，提交后切换为 × 一键清除搜索词（或返回主页）
                TrailingSearchActionIcon(
                    showEnter = showEnterAction,
                    showClear = showClearAction,
                    clearContentDescription = clearContentDescription,
                    onSearch = onSearch,
                    onClear = {
                        fieldValue = TextFieldValue("")
                        if (onClear != null) onClear() else onQueryChange("")
                    },
                )
            }
            WaveIconButton(
                icon = DockIcons.Search,
                contentDescription = "搜索",
                onClick = onSearch,
                size = 42.dp,
                accent = accent,
            )
        }

        // 左端外侧的槽位：中心左移「半个搜索条 + 间距 + 半个按钮」，
        // 于是它的右边缘正好落在搜索条左边缘外 [LeadingGap]。
        // 搜索条自己的位置**一个像素都不动**——两边页面的搜索栏仍然严格对齐。
        leading?.let { slot ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .offset(x = -(SearchBarWidth / 2 + LeadingGap + LeadingSize / 2)),
            ) { slot() }
        }
        trailing?.let { slot ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .offset(x = SearchBarWidth / 2 + LeadingGap + LeadingSize / 2),
            ) { slot() }
        }
    }
}

/** 搜索条固定宽度（原硬编码 420dp，抽成常量给 offset 计算用）。 */
private val SearchBarWidth = 420.dp

/**
 * **搜索栏到窗口顶边的距离**（实测没对齐」后定的唯一来源）。
 *
 *
 * 之前三个页面各走一套让位：浏览页 = 根 padding 20dp + 拖拽带 36dp = **56dp**；
 * 书架页 = 只让拖拽带 = **36dp**；推荐页 = GamangaApp 外层让拖拽带 = **36dp**。
 * 于是书架/推荐比浏览页高 20dp（用户截图里就是那一条）。
 *
 * 现在**只有这一个常量**：谁用 [SearchTopBar] 谁就在自己身上 `padding(top = SearchBarTopInset)`，
 * 且该页面必须是「沉浸式」（GamangaApp 不再额外让拖拽带），否则会叠成两份。
 * 横向不受影响：搜索条固定 [SearchBarWidth] 居中，窗口放大缩小都保持同一条中线。
 */
val SearchBarTopInset: Dp = DragStripHeight + 20.dp

/** 左端槽位与搜索条的间距。 */
private val LeadingGap = 8.dp

/** 左端槽位的宽度（与 `StatsButton` 的 44dp 微长方形对齐；offset 只关心横向中心）。 */
private val LeadingSize = 44.dp

/**
 * 搜索栏右端内嵌图标槽位（恒定 26dp 占位，避免打字时光标与文字横跳）：
 * - `showEnter = true`：显示回车图标（点击触发搜索）
 * - `showClear = true`：显示 `×` 图标（点击清空搜索框）
 */
@Composable
private fun TrailingSearchActionIcon(
    showEnter: Boolean,
    showClear: Boolean,
    clearContentDescription: String,
    onSearch: () -> Unit,
    onClear: () -> Unit,
) {
    val visible = showEnter || showClear
    val appearState = rememberPacedFloatState(
        targetValue = if (visible) 1f else 0f,
        durationMs = 160,
        easing = Tokens.Motion.DrawerEasing,
        reduced = LocalReduceMotion.current,
    )
    Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
        if (!visible && appearState.value <= 0.01f) return@Box
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        val isClear = showClear && !showEnter
        Box(
            Modifier
                .size(24.dp)
                .graphicsLayer {
                    val appear = appearState.value
                    alpha = appear
                    val s = 0.82f + 0.18f * appear
                    scaleX = s
                    scaleY = s
                }
                .clip(CircleShape)
                .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
                .hoverable(interaction)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    onClick = if (isClear) onClear else onSearch,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (isClear) DockIcons.Close else DockIcons.Enter,
                contentDescription = if (isClear) clearContentDescription else "按回车搜索",
                tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
                modifier = Modifier.size(if (isClear) 12.dp else 14.dp),
            )
        }
    }
}
