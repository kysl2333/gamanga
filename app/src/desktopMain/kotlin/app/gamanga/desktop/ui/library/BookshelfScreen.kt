package app.gamanga.desktop.ui.library

import app.gamanga.desktop.ui.theme.LocalReduceMotion

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.ShelfCategoryFilter
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.data.SmartCollectionRuleDecodeResult
import app.gamanga.desktop.data.TagFilterMode
import app.gamanga.desktop.data.ZhSearch
import app.gamanga.desktop.data.filterShelfByCategory
import app.gamanga.desktop.data.filterShelfByTags
import app.gamanga.desktop.data.matchesSmartCollectionRule
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.domainOf
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.local.LocalLibraryWindows
import app.gamanga.desktop.ui.local.RegisterFileDropTarget
import app.gamanga.desktop.ui.local.batchInspectAndImport
import app.gamanga.desktop.ui.local.collectImportableTargetsAsync
import app.gamanga.desktop.ui.search.SearchBarTopInset
import app.gamanga.desktop.ui.search.SearchTopBar
import app.gamanga.desktop.ui.stats.StatsButton
import app.gamanga.desktop.ui.search.dismissSearchFocusOnOutsidePress
import app.gamanga.desktop.ui.search.rememberSearchBarBounds
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockMetrics
import app.gamanga.desktop.ui.shell.FavoriteActiveTint
import app.gamanga.desktop.ui.shell.MultiActionItem
import app.gamanga.desktop.ui.shell.MultiSelectActionBar
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.UndoBar
import app.gamanga.desktop.ui.shell.UndoRequest
import app.gamanga.desktop.ui.shell.rememberMultiSelectState
import app.gamanga.desktop.ui.shell.rememberUndoState
import app.gamanga.desktop.ui.migrate.SourceMigrateDialog
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softAnimatedDropShadow
import app.gamanga.desktop.core.suspendRunCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 书架页（正常模式）。
 *
 * 视觉与交互遵循统一书架卡片规格，
 * 壳层（无边框窗口 / 底部 dock / 右上关窗键）由 `NormalShell` 提供，本文件只管页面内容。
 *
 * ## 页面结构
 *
 * ```
 * ┌ 顶栏 76dp：居中 [胶囊搜索框] [圆形搜索键] ┐   ← 顶栏搜索组
 * │ 继续阅读  4 部              查看全部     │
 * │ [封面] [封面] [封面] [封面]              │
 * │ 全部漫画  12 部                          │
 * │ [封面] [封面] [封面] ...                 │   ← 列数按宽度自适应（Tokens.Grid）
 * └──────────────────────────────────────────┘
 * ```
 *
 * ## 三个必须保留的行为（都是用户实测后提的）
 *
 * 1. **多选态下不弹右键菜单**：菜单项全是单本语义，多选下弹出会被理解成批量执行。
 * 2. **搜索键可点**：输入框里的放大镜只是装饰，用户不知道要按回车。
 * 3. **删除可撤销**：走 [LibraryRepository.hideFromLibrary]（只置 inLibrary=0，不硬删），
 *    6 秒内点撤销能把书连同进度一起放回来。
 */
@Composable
fun BookshelfScreen(
    repository: LibraryRepository,
    onOpenBrowser: (url: String, domain: String) -> Unit,
    /** 「查看全部」→ 历史页；纯本地模式下传 null 隐藏该按钮。 */
    onSeeAllHistory: (() -> Unit)?,
    /** 空书架的「去推荐页看看」→ 切到推荐页。 */
    onOpenRecommend: () -> Unit,
    /** 顶栏搜索键：把词带去浏览页做全网搜索（书架内过滤是输入框实时做的）。 */
    onSearch: (String) -> Unit,
    /**
     * 右键「开始阅读」→ 直接进阅读器（实测、右键进阅读器）。
     * 章节列表由调用方从库里取（本地优先，不要等网络）。
     */
    onResume: (LibraryRepository.ShelfItem) -> Unit,
    /** 详情面板里点「阅读」→ 进阅读器（：书架页内弹出二级详情页）。 */
    onRead: (ReaderTarget) -> Unit,
    /** 下载管理器：详情面板的「已缓存」标记与选章下载都读它。 */
    downloadManager: DownloadManager = AppGraph.downloadManager,
    /** 是否显示书架顶部快捷分类胶囊栏。 */
    showShelfCategories: Boolean = true,
    /** 是否显示空书架的 Bangumi 推荐页入口。 */
    showRecommend: Boolean = true,
    /** 是否处于纯本地看书模式（隐藏在线源漫画与主页更新流按钮）。 */
    pureLocalMode: Boolean = false,
    /** 打开书库浏览器（纯本地模式下切入内嵌本地书库页，正常模式开独立窗口）。 */
    onOpenLocalLibrary: () -> Unit = { LocalLibraryWindows.open() },
    /** 跨页换源后切回主书架时自动打开的漫画本地 id。 */
    pendingOpenDetailId: String? = null,
    onPendingOpenDetailConsumed: () -> Unit = {},
    /** 外部托管的更新流开关（正常模式下由顶栏右上角图标按钮触发）。 */
    showUpdateFeed: Boolean? = null,
    onShowUpdateFeedChange: ((Boolean) -> Unit)? = null,
    /** 当前页是否处于前台显示态（常驻挂载切离时禁用全局文件拖拽监听）。 */
    active: Boolean = true,
    /** 统计浮层底部的「查看详细统计」跳转回调。 */
    onOpenStats: () -> Unit = {},
) {
    val rawAll by repository.shelfItems.collectAsState()
    val all = remember(rawAll, pureLocalMode) {
        app.gamanga.desktop.core.filterShelfForMode(rawAll, pureLocalMode)
    }
    val categories by repository.categories.collectAsState()
    val mangaCategoryMap by repository.mangaCategoryMap.collectAsState()
    val tags by repository.tags.collectAsState()
    val mangaTagMap by repository.mangaTagMap.collectAsState()
    val smartCollections by repository.smartCollections.collectAsState()
    val updateFeed by repository.updateFeed.collectAsState()
    // 章节刷新：每本书「有几话是没看过的」（key = 本地漫画 id），以及是否正在刷新
    val rawChapterUpdates by ChapterRefresh.pending.collectAsState()
    val chapterUpdates = remember(rawChapterUpdates, all, pureLocalMode) {
        if (!pureLocalMode) rawChapterUpdates
        else {
            val visibleIds = all.mapTo(HashSet(all.size)) { it.entry.id }
            rawChapterUpdates.filterKeys { it in visibleIds }
        }
    }
    val refreshing by ChapterRefresh.running.collectAsState()
    val focus = androidx.compose.ui.platform.LocalFocusManager.current

    var query by remember { mutableStateOf("") }
    var selectedCategoryFilter by remember { mutableStateOf<ShelfCategoryFilter>(ShelfCategoryFilter.All) }
    var selectedTagIds by remember { mutableStateOf(emptySet<String>()) }
    var tagFilterMode by remember { mutableStateOf(TagFilterMode.AND) }
    var activeSmartCollectionId by remember { mutableStateOf<String?>(null) }
    var filterDrawerOpen by remember { mutableStateOf(false) }
    var saveSmartDialogOpen by remember { mutableStateOf(false) }
    var localShowUpdateFeed by remember { mutableStateOf(false) }
    val effectiveShowUpdateFeed = showUpdateFeed ?: localShowUpdateFeed
    fun setUpdateFeedVisible(visible: Boolean) {
        if (onShowUpdateFeedChange != null) onShowUpdateFeedChange(visible)
        else localShowUpdateFeed = visible
    }
    var categoryManagerOpen by remember { mutableStateOf(false) }
    var assignCategoryTargetIds by remember { mutableStateOf<List<String>?>(null) }
    val multiSelect = rememberMultiSelectState()
    var tagEditItem by remember { mutableStateOf<LibraryRepository.ShelfItem?>(null) }
    /** 右键菜单：目标条目 + 按下点的窗口坐标（null = 关）。 */
    var ctx by remember { mutableStateOf<LibraryContextTarget?>(null) }
    val undo = rememberUndoState()
    val scope = rememberCoroutineScope()
    var coverHint by remember { mutableStateOf<String?>(null) }
    val coverController = rememberCustomCoverController(undo, scope)
    var migrateTarget by remember { mutableStateOf<MangaEntry?>(null) }
    val detail = rememberDetailHostState(repository, downloadManager)

    LaunchedEffect(categories) {
        val current = selectedCategoryFilter
        if (current is ShelfCategoryFilter.Category && categories.none { it.id == current.id }) {
            selectedCategoryFilter = ShelfCategoryFilter.All
        }
    }
    LaunchedEffect(showShelfCategories) {
        if (!showShelfCategories) {
            selectedCategoryFilter = ShelfCategoryFilter.All
        }
    }
    LaunchedEffect(pureLocalMode) {
        if (pureLocalMode) setUpdateFeedVisible(false)
    }

    fun openDetailByLocalId(localId: String, showMigratedHint: Boolean = false) {
        scope.launch {
            val entry = withContext(Dispatchers.IO) { repository.entryById(localId) }
            if (entry != null) {
                if (showMigratedHint) {
                    coverHint = "已迁移到 ${app.gamanga.desktop.source.sourceNameOf(entry.source)}"
                }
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
        }
    }

    LaunchedEffect(pendingOpenDetailId) {
        val targetId = pendingOpenDetailId ?: return@LaunchedEffect
        onPendingOpenDetailConsumed()
        setUpdateFeedVisible(false)
        openDetailByLocalId(targetId, showMigratedHint = true)
    }

    val activeSmartRuleState = remember(activeSmartCollectionId, smartCollections) {
        val sc = smartCollections.firstOrNull { it.id == activeSmartCollectionId } ?: return@remember null
        sc to SmartCollectionRule.decodeResult(sc.ruleJson)
    }
    LaunchedEffect(activeSmartRuleState) {
        val (sc, decoded) = activeSmartRuleState ?: return@LaunchedEffect
        when (decoded) {
            is SmartCollectionRuleDecodeResult.Valid -> Unit
            is SmartCollectionRuleDecodeResult.UnsupportedVersion -> {
                coverHint = "合集「${sc.name}」规则版本（v${decoded.version}）需升级后使用"
            }
            is SmartCollectionRuleDecodeResult.Invalid -> {
                coverHint = "合集「${sc.name}」规则数据异常，未能应用筛选"
            }
        }
    }
    // 统一过滤管线：书架主库 → 分类/智能合集 → 标签 AND/OR → ZhSearch 拼音搜索
    val filtered = remember(all, mangaCategoryMap, selectedCategoryFilter, activeSmartRuleState, mangaTagMap, selectedTagIds, tagFilterMode, query) {
        val scoped = filterShelfByCategory(all, mangaCategoryMap, selectedCategoryFilter)
        val smartScoped = when (val decoded = activeSmartRuleState?.second) {
            null -> scoped
            is SmartCollectionRuleDecodeResult.Valid -> scoped.filter { item ->
                matchesSmartCollectionRule(
                    item = item,
                    mangaCategoryIds = mangaCategoryMap[item.entry.id].orEmpty(),
                    mangaTagIds = mangaTagMap[item.entry.id].orEmpty(),
                    rule = decoded.rule,
                )
            }
            // CONSTRAINT: 高版本或损坏规则绝不静默降级为「全部」，避免异常合集误显示全库。
            is SmartCollectionRuleDecodeResult.UnsupportedVersion,
            is SmartCollectionRuleDecodeResult.Invalid -> emptyList()
        }
        val tagScoped = filterShelfByTags(smartScoped, mangaTagMap, selectedTagIds, tagFilterMode)
        if (query.isBlank()) tagScoped
        else tagScoped.filter { ZhSearch.matches(it.entry.title, it.entry.author, query) }
    }
    LaunchedEffect(filtered) {
        multiSelect.retainValid(filtered.mapTo(HashSet(filtered.size)) { it.entry.id })
    }
    // 继续阅读：有阅读记录的前 4 部，按最近阅读时间倒序。搜索时不出这一区（结果就是一区）
    val continueItems = remember(filtered, query) {
        if (query.isNotBlank()) {
            emptyList()
        } else {
            val recent = filtered
                .filter { it.lastReadAt > 0L }
                .sortedByDescending { it.lastReadAt }
                .take(4)
            // 置顶的书**如果本来就在这 4 本里**，提到第一位；
            // **不在就不硬塞**（继续阅读的语义是「你最近在读的」，不是「你收藏的」）。
            recent.filter { it.pinned } + recent.filterNot { it.pinned }
        }
    }

    // 轻提示 3 秒后自动消失（比回撤条短：它只是「刚才那下没成功」，没有可做的事）
    LaunchedEffect(coverHint) {
        if (coverHint != null) {
            delay(3_000)
            coverHint = null
        }
    }

    fun removeItems(ids: List<String>) {
        if (ids.isEmpty()) return
        repository.hideFromLibrary(ids)
        undo.show(UndoRequest("已移出 ${ids.size} 项") { repository.restoreToLibrary(ids) })
        coverHint = null
        multiSelect.exit()
    }

    var importingDropped by remember { mutableStateOf(false) }

    fun importDroppedToLocalLibrary(files: List<java.io.File>) {
        if (importingDropped) return
        importingDropped = true
        // CONSTRAINT: 拖放目录/压缩包扫描与批量入库均必须在 IO 协程执行，避免阻塞 UI 线程。
        scope.launch {
            try {
                val targets = collectImportableTargetsAsync(files)
                if (targets.isEmpty()) {
                    undo.dismiss()
                    coverHint = "请拖入漫画文件夹或 CBZ / ZIP 压缩包"
                    return@launch
                }
                var lastTitle = ""
                val count = withContext(Dispatchers.IO) {
                    batchInspectAndImport(
                        targets = targets,
                        onImport = { manga, chapters ->
                            lastTitle = manga.title
                            repository.importToLocalLibrary(manga, chapters, addToShelf = false)
                        },
                    )
                }
                undo.dismiss()
                coverHint = when (count) {
                    0 -> "所选内容中未找到可用的漫画图片"
                    1 -> "《$lastTitle》已加入书库浏览器，可在书库浏览器选择放入书架"
                    else -> "已将 $count 本漫画加入书库浏览器"
                }
            } finally {
                importingDropped = false
            }
        }
    }

    var draggingFiles by remember { mutableStateOf(false) }
    RegisterFileDropTarget(
        enabled = active && !coverController.isOpen && detail.selected == null,
        onDragStateChange = { draggingFiles = it },
        onFilesDropped = ::importDroppedToLocalLibrary,
    )

    // 「点搜索框外面就失焦」：按下点落在搜索栏矩形外 → clearFocus。
    // 卡片用的是自定义 onPointerEvent 且会 consume，焦点系统收不到「点到别处了」，
    // 所以必须自己判一次几何。
    val searchBounds = rememberSearchBarBounds()
    val density = LocalDensity.current
    val dragController = LocalShelfDragDrop.current
    val dragBlocked = !active ||
        multiSelect.active ||
        detail.selected != null ||
        effectiveShowUpdateFeed ||
        categoryManagerOpen ||
        assignCategoryTargetIds != null ||
        tagEditItem != null
    LaunchedEffect(dragBlocked, dragController) {
        if (dragBlocked) {
            dragController?.cancelDrag()
        }
    }
    DisposableEffect(dragController) {
        onDispose {
            dragController?.cancelDrag()
        }
    }
    val topBarHidePx = remember(density) { with(density) { (SearchBarTopInset + 68.dp).toPx() } }
    val topBarOffsetPx = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    LaunchedEffect(effectiveShowUpdateFeed, all.isEmpty(), filtered.isEmpty()) {
        if (effectiveShowUpdateFeed || all.isEmpty() || filtered.isEmpty()) topBarOffsetPx.floatValue = 0f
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
    LaunchedEffect(effectiveShowUpdateFeed) {
        if (effectiveShowUpdateFeed) {
            detail.close()
            ctx = null
            multiSelect.exit()
        }
    }
    Box(Modifier.fillMaxSize().dismissSearchFocusOnOutsidePress(searchBounds)) {
        // ---- 沉浸式布局----
        // 「菜单按钮是悬浮在主菜单的，现在漫画封面无法穿过底部和顶部；
        //   搜索栏和按钮是虚浮在书架上的，正常情况封面可以从他们下面经过」
        // 所以内容层**铺满整页**，顶栏是浮在上面的遮罩层，滚动时封面从它下面滑过。
        if (effectiveShowUpdateFeed) {
            UpdateFeedScreen(
                entries = updateFeed,
                refreshing = refreshing,
                onRefresh = {
                    scope.launch {
                        val found = ChapterRefresh.run(repository, "更新流刷新")
                        coverHint = found.message
                    }
                },
                onClear = { repository.clearUpdateFeed() },
                onOpenDetail = { feedItem ->
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        ChapterRefresh.clear(repository, feedItem.mangaId)
                    }
                    detail.open(
                        SourceManga(
                            sourceId = feedItem.sourceMangaId,
                            title = feedItem.title,
                            coverUrl = feedItem.coverUrl,
                            author = feedItem.author,
                        ),
                        feedItem.source,
                    )
                },
                onRead = { feedItem ->
                    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        ChapterRefresh.clear(repository, feedItem.mangaId)
                    }
                    val matchedShelf = all.firstOrNull { it.entry.id == feedItem.mangaId }
                    if (matchedShelf != null) {
                        onResume(matchedShelf)
                    } else {
                        detail.open(
                            SourceManga(
                                sourceId = feedItem.sourceMangaId,
                                title = feedItem.title,
                                coverUrl = feedItem.coverUrl,
                                author = feedItem.author,
                            ),
                            feedItem.source,
                        )
                    }
                },
            )
        } else if (all.isEmpty()) {
            EmptyShelf(
                onOpenRecommend = if (showRecommend) onOpenRecommend else null,
                onOpenLocalLibrary = onOpenLocalLibrary,
            )
        } else {
            val hasActiveOrgFilter = activeSmartCollectionId != null || selectedTagIds.isNotEmpty()
            val reduced = LocalReduceMotion.current
            BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
                val targetDrawerWidth = (maxWidth * 0.25f).coerceIn(228.dp, 284.dp)
                val drawerShadowBleed = 26.dp
                val drawerWidthPx = with(density) { targetDrawerWidth.toPx() }
                // CONSTRAINT: 展开抽屉时先按满宽锁定封面卡片基准宽度，再仅减少列数、保持单张封面尺寸不变；
                // 动画期仅在 layout placement 阶段读取 drawerAnim.value 平推内容，零逐帧重组/重测。
                val fullAvailable = (maxWidth - Tokens.Grid.ContentPaddingH * 2).coerceAtLeast(0.dp)
                val baseCols = Tokens.Grid.columnsFor(fullAvailable)
                val baseCardWidth = ((fullAvailable - Tokens.Grid.CoverGapH * (baseCols - 1)) / baseCols)
                    .coerceAtLeast(Tokens.Grid.CoverMinWidth)
                val openViewportWidth = (maxWidth - targetDrawerWidth).coerceAtLeast(0.dp)
                val openAvailable = (openViewportWidth - Tokens.Grid.ContentPaddingH * 2).coerceAtLeast(0.dp)
                val openCols = ((openAvailable + Tokens.Grid.CoverGapH) / (baseCardWidth + Tokens.Grid.CoverGapH))
                    .toInt()
                    .coerceIn(1, baseCols)
                val openOccupiedWidth = baseCardWidth * openCols + Tokens.Grid.CoverGapH * (openCols - 1)
                val openEndPadding = (openViewportWidth - Tokens.Grid.ContentPaddingH - openOccupiedWidth)
                    .coerceAtLeast(Tokens.Grid.ContentPaddingH)
                val drawerAnim = remember { Animatable(if (filterDrawerOpen) 1f else 0f) }
                LaunchedEffect(filterDrawerOpen, reduced) {
                    val target = if (filterDrawerOpen) 1f else 0f
                    if (reduced) {
                        drawerAnim.snapTo(target)
                    } else {
                        drawerAnim.animateTo(
                            targetValue = target,
                            animationSpec = tween(
                                durationMillis = if (filterDrawerOpen) Tokens.Motion.ExpandEnterMs else Tokens.Motion.ExpandExitMs,
                                easing = Tokens.Motion.SectionEasing,
                            ),
                        )
                    }
                }
                val showFilterDrawer by remember(filterDrawerOpen) {
                    derivedStateOf { filterDrawerOpen || drawerAnim.value > 0.001f }
                }
                val gridState = rememberLazyGridState()
                val inlineCategoryBarVisible by remember(gridState) {
                    derivedStateOf {
                        val info = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "sec-category-bar" }
                        // CONSTRAINT: LazyVerticalGrid 的 contentPadding.top 已让出顶栏，offset.y + height <= 16 表示行内分类条已滚出可视区。
                        info != null && (info.offset.y + info.size.height) > 16
                    }
                }
                val showFloatingCategoryDropBar = shouldShowFloatingCategoryDropBar(
                    isDragging = dragController?.isDragging == true,
                    showShelfCategories = showShelfCategories,
                    hasCategories = categories.isNotEmpty(),
                    inlineBarVisible = inlineCategoryBarVisible,
                )
                val canRefreshChapters = remember(all, pureLocalMode) {
                    if (pureLocalMode) {
                        all.any { it.entry.source in SourceId.SELF_HOSTED_IDS }
                    } else {
                        all.any { !it.entry.source.isLocal }
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    ShelfGrid(
                    gridState = gridState,
                    continueItems = continueItems,
                    allItems = filtered,
                    multi = multiSelect.active,
                    picked = multiSelect.selectedIds,
                    onSeeAllHistory = onSeeAllHistory,
                    // 每本书的新章节数（卡片右上角绿点）+ 标题旁刷新按钮的状态
                    chapterUpdates = chapterUpdates,
                    refreshing = refreshing,
                    onRefreshChapters = if (canRefreshChapters) {
                        {
                            scope.launch {
                                val found = if (pureLocalMode) {
                                    ChapterRefresh.run(
                                        repository = repository,
                                        reason = "纯本地模式局域网书架刷新",
                                        onlySources = SourceId.SELF_HOSTED_IDS.toSet(),
                                    )
                                } else {
                                    ChapterRefresh.run(repository, "书架手动刷新")
                                }
                                coverHint = found.message
                            }
                        }
                    } else {
                        null
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .layout { measurable, constraints ->
                            val targetW = if (showFilterDrawer) {
                                (constraints.maxWidth - drawerWidthPx.roundToInt()).coerceAtLeast(0)
                            } else {
                                constraints.maxWidth
                            }
                            val placeable = measurable.measure(
                                constraints.copy(minWidth = targetW, maxWidth = targetW),
                            )
                            layout(constraints.maxWidth, placeable.height) {
                                val slidePx = (drawerWidthPx * drawerAnim.value.coerceIn(0f, 1f)).roundToInt()
                                placeable.place(slidePx, 0)
                            }
                        }
                        .nestedScroll(topBarNestedScroll),
                    fixedColumns = if (showFilterDrawer) openCols else baseCols,
                    fixedEndPadding = if (showFilterDrawer) openEndPadding else Tokens.Grid.ContentPaddingH,
                    topBarContent = {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            LibraryFilterToggleButton(
                                expanded = filterDrawerOpen,
                                hasActiveFilter = hasActiveOrgFilter,
                                onClick = { filterDrawerOpen = !filterDrawerOpen },
                            )
                            if (showShelfCategories) {
                                Box(Modifier.weight(1f)) {
                                    ShelfCategoryBar(
                                        allItems = all,
                                        categories = categories,
                                        categoryMap = mangaCategoryMap,
                                        selected = selectedCategoryFilter,
                                        hasUnreadUpdates = chapterUpdates.isNotEmpty(),
                                        onSelect = { selectedCategoryFilter = it },
                                        onManageCategories = { categoryManagerOpen = true },
                                        onReorderCategories = { ids -> repository.reorderCategories(ids) },
                                        onOpenUpdateFeed = { setUpdateFeedVisible(true) },
                                        showUpdateFeedButton = false,
                                        registerDropTargets = !showFloatingCategoryDropBar,
                                    )
                                }
                            }
                        }
                    },
                    emptyContent = if (filtered.isEmpty()) {
                        {
                            val emptyMessage = when {
                                query.isNotBlank() -> "当前筛选下没有「${query.trim()}」"
                                hasActiveOrgFilter -> "当前筛选条件下暂无漫画"
                                else -> "该分类下暂无漫画"
                            }
                            Box(
                                Modifier.fillMaxWidth().padding(vertical = 120.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    MixText(
                                        emptyMessage,
                                        color = Tokens.Color.TextSecondary,
                                        fontSize = Tokens.Type.Subtitle.size,
                                    )
                                    EmptyShelfAction(
                                        text = if (hasActiveOrgFilter || query.isNotBlank()) "重置筛选" else "查看全部",
                                        onClick = {
                                            query = ""
                                            selectedCategoryFilter = ShelfCategoryFilter.All
                                            activeSmartCollectionId = null
                                            selectedTagIds = emptySet()
                                        },
                                    )
                                }
                            }
                        }
                    } else null,
                    onCardClick = { item ->
                        // 搜索框有焦点时，第一下点击会先被输入框拿去「失焦」，
                        // 卡片收不到事件。
                        // 这里先主动清焦点，再走原来的逻辑。
                        focus.clearFocus()
                        if (multiSelect.active) {
                            multiSelect.toggle(item.entry.id)
                        } else {
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                ChapterRefresh.clear(repository, item.entry.id)
                            }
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
                    },
                    onCardContextMenu = { item, pos -> if (!multiSelect.active) ctx = LibraryContextTarget(item, pos) },
                    dragEnabled = dragController != null && !dragBlocked,
                    activeDragMangaId = dragController?.activeDrag?.mangaId,
                    onCardDragStart = { payload, startInRoot ->
                        focus.clearFocus()
                        ctx = null
                        dragController?.beginDrag(payload, startInRoot)
                    },
                    onCardDragMove = { posInRoot ->
                        dragController?.updateDrag(posInRoot, with(density) { 10.dp.toPx() })
                    },
                    onCardDragCancel = {
                        dragController?.cancelDrag()
                    },
                    onCardDragEnd = {
                        val result = dragController?.finishDrag()
                        if (result != null) {
                            val (payload, target) = result
                            when (target) {
                                is ShelfDropTarget.Category -> {
                                    val prev = mangaCategoryMap[payload.mangaId].orEmpty()
                                    if (target.categoryId in prev) {
                                        undo.dismiss()
                                        coverHint = "《${payload.title}》已在「${target.label}」中"
                                    } else {
                                        repository.setMangaCategories(payload.mangaId, prev + target.categoryId)
                                        coverHint = null
                                        undo.show(
                                            UndoRequest("已将《${payload.title}》加入「${target.label}」") {
                                                repository.setMangaCategories(payload.mangaId, prev)
                                            },
                                        )
                                    }
                                }
                                is ShelfDropTarget.RemoveFromCategory -> {
                                    val prev = mangaCategoryMap[payload.mangaId].orEmpty()
                                    if (target.categoryId !in prev) {
                                        undo.dismiss()
                                        coverHint = "《${payload.title}》不在「${target.label}」中"
                                    } else {
                                        repository.setMangaCategories(payload.mangaId, prev - target.categoryId)
                                        coverHint = null
                                        undo.show(
                                            UndoRequest("已将《${payload.title}》移出「${target.label}」") {
                                                repository.setMangaCategories(payload.mangaId, prev)
                                            },
                                        )
                                    }
                                }
                                ShelfDropTarget.FavoriteDock -> {
                                    val alreadyFavorite = all.firstOrNull { it.entry.id == payload.mangaId }?.isFavorite
                                        ?: payload.isFavorite
                                    if (alreadyFavorite) {
                                        undo.dismiss()
                                        coverHint = "《${payload.title}》已在收藏中"
                                    } else {
                                        repository.setFavorite(payload.mangaId, true)
                                        coverHint = null
                                        undo.show(
                                            UndoRequest("已收藏《${payload.title}》") {
                                                repository.setFavorite(payload.mangaId, false)
                                            },
                                        )
                                    }
                                }
                                null -> Unit
                            }
                        }
                    },
                )
                    val floatingDropTopPad = SearchBarTopInset + with(density) {
                        (topBarHidePx + topBarOffsetPx.floatValue).coerceAtLeast(0f).toDp()
                    } + 6.dp
                    FloatingCategoryDropBar(
                        visible = showFloatingCategoryDropBar,
                        allItems = all,
                        categories = categories,
                        categoryMap = mangaCategoryMap,
                        selected = selectedCategoryFilter,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .graphicsLayer {
                                translationX = drawerWidthPx * drawerAnim.value.coerceIn(0f, 1f) * 0.5f
                            }
                            .padding(
                                top = floatingDropTopPad,
                                start = Tokens.Grid.ContentPaddingH,
                                end = Tokens.Grid.ContentPaddingH,
                            ),
                    )
                    if (showFilterDrawer) {
                        LibraryFilterDrawer(
                            smartCollections = smartCollections,
                            activeSmartCollectionId = activeSmartCollectionId,
                            tags = tags,
                            selectedTagIds = selectedTagIds,
                            tagMode = tagFilterMode,
                            canSaveSmartCollection = selectedTagIds.isNotEmpty() || selectedCategoryFilter is ShelfCategoryFilter.Category,
                            onSelectSmartCollection = { sc -> activeSmartCollectionId = sc?.id },
                            onDeleteSmartCollection = { id ->
                                if (activeSmartCollectionId == id) activeSmartCollectionId = null
                                repository.deleteSmartCollection(id)
                            },
                            onToggleTag = { id ->
                                selectedTagIds = if (id in selectedTagIds) selectedTagIds - id else selectedTagIds + id
                            },
                            onDeleteTag = { id ->
                                selectedTagIds = selectedTagIds - id
                                val result = repository.deleteTag(id)
                                coverHint = if (result.skippedSmartCollectionNames.isEmpty()) {
                                    "已删除标签"
                                } else {
                                    "已删除标签（${result.skippedSmartCollectionNames.size} 个不兼容合集规则已原样保留）"
                                }
                            },
                            onReorderTags = { ids ->
                                repository.reorderTags(ids)
                            },
                            onToggleTagMode = {
                                tagFilterMode = if (tagFilterMode == TagFilterMode.AND) TagFilterMode.OR else TagFilterMode.AND
                            },
                            onClearTags = { selectedTagIds = emptySet() },
                            onOpenSaveSmartCollection = { saveSmartDialogOpen = true },
                            onClose = { filterDrawerOpen = false },
                            modifier = Modifier
                                .width(targetDrawerWidth + drawerShadowBleed)
                                .graphicsLayer {
                                    val p = drawerAnim.value.coerceIn(0f, 1f)
                                    translationX = (p - 1f) * drawerWidthPx
                                    alpha = ((p - 0.04f) / 0.96f).coerceIn(0f, 1f)
                                },
                        )
                    }
                }
            }
        }

        // 顶栏浮在内容之上（不占布局），底部接一段渐变让封面自然淡出
        TopBarOverlay(
            query = query,
            onQueryChange = { typed ->
                // 新口径：「输入文字后立刻跳转到浏览页」——
                // 书架页的搜索框只是全局搜索的入口，跳走时立即清空本地 query 并失焦，
                // 避免返回主页（尤其开启搜索二级页返回模式后）书架顶栏残留旧词或空筛状态。
                if (typed.isNotBlank()) {
                    query = ""
                    focus.clearFocus(force = true)
                    onSearch(typed)
                } else {
                    query = typed
                }
            },
            onSearch = {
                val submitted = query.trim()
                query = ""
                focus.clearFocus(force = true)
                onSearch(submitted)
            },
            bounds = searchBounds,
            leading = {
                StatsButton(
                    statsProvider = { repository.readingStats() },
                    onOpenStats = onOpenStats,
                )
            },
            deferWhileComposing = true,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .graphicsLayer {
                    val offset = topBarOffsetPx.floatValue
                    translationY = offset
                    alpha = if (topBarHidePx > 0f) (1f + offset / topBarHidePx).coerceIn(0f, 1f) else 1f
                },
        )

        // 多选操作组：浮在内容之上、**dock 之上**。
        //
        // 用户（严重问题）：「多选开启后 删除和返回按键被菜单栏挡住了，
        // 把多选的这两按键抬高」；「多选没对齐菜单栏中心」。
        // 第三次报同一个问题 → **不再手算常量**位置改由 [DockMetrics]
        // 里 dock 的实测矩形决定（纵向 = dock 顶边 + 20dp，横向 = dock 中心线）。
        // dock 尺寸以后怎么改，这两个圆钮都不会再被盖住或偏一边。
        val visibleIds = remember(filtered) { filtered.map { it.entry.id } }
        val pickedItems = remember(all, multiSelect.selectedIds) { all.filter { it.entry.id in multiSelect.selectedIds } }
        val allPickedFavorite = pickedItems.isNotEmpty() && pickedItems.all { it.isFavorite }
        val allFilteredPicked = multiSelect.isAllSelected(visibleIds)
        val hasSelection = multiSelect.count > 0
        MultiSelectActionBar(
            visible = multiSelect.active && !effectiveShowUpdateFeed,
            actions = listOf(
                MultiActionItem(
                    icon = DockIcons.Pick,
                    description = if (allFilteredPicked) "取消全选" else "全选",
                    enabled = visibleIds.isNotEmpty(),
                    active = allFilteredPicked,
                    onClick = { multiSelect.toggleSelectAll(visibleIds) },
                ),
                MultiActionItem(
                    icon = if (allPickedFavorite) DockIcons.HeartFilled else DockIcons.Heart,
                    description = if (allPickedFavorite) "取消收藏所选" else "添加到收藏",
                    enabled = hasSelection,
                    active = allPickedFavorite,
                    activeTint = FavoriteActiveTint,
                    onClick = {
                        val targetFav = !allPickedFavorite
                        val ids = pickedItems.map { it.entry.id }
                        if (ids.isNotEmpty()) {
                            repository.setFavoriteMany(ids, targetFav)
                            if (targetFav) {
                                undo.dismiss()
                                coverHint = "已将 ${ids.size} 项加入收藏"
                            } else {
                                coverHint = null
                                undo.show(
                                    UndoRequest("已取消收藏 ${ids.size} 项") {
                                        repository.setFavoriteMany(ids, true)
                                    },
                                )
                            }
                            multiSelect.exit()
                        }
                    },
                ),
                MultiActionItem(
                    icon = DockIcons.Folder,
                    description = "归类所选",
                    enabled = hasSelection,
                    onClick = { assignCategoryTargetIds = multiSelect.selectedIds.toList() },
                ),
                MultiActionItem(
                    icon = DockIcons.Trash,
                    description = "移出书架",
                    enabled = hasSelection,
                    danger = hasSelection,
                    badge = if (hasSelection) multiSelect.count.toString() else null,
                    onClick = { removeItems(multiSelect.selectedIds.toList()) },
                ),
                MultiActionItem(
                    icon = DockIcons.Close,
                    description = "退出多选",
                    onClick = { multiSelect.exit() },
                ),
            ),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = DockMetrics.floatingBottom)
                .offset(x = DockMetrics.centerOffsetX),
        )

        UndoBar(state = undo, modifier = Modifier.align(Alignment.BottomCenter))

        FloatingHintBar(
            text = coverHint,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = DockMetrics.floatingBottom)
                .offset(x = DockMetrics.centerOffsetX),
        )

        CustomCoverHost(coverController)

        // 换源弹窗（整页最前）：迁移成功后弹出新换源作品详情页
        migrateTarget?.let { target ->
            SourceMigrateDialog(
                entry = target,
                repository = repository,
                onDismiss = { migrateTarget = null },
                onMigrated = { newLocalId ->
                    migrateTarget = null
                    openDetailByLocalId(newLocalId, showMigratedHint = true)
                },
            )
        }

        ctx?.let { target ->
            LibraryItemContextMenu(
                target = target,
                primaryLabel = "开始阅读",
                pureLocalMode = pureLocalMode,
                onDismiss = { ctx = null },
                onPrimary = {
                    ctx = null
                    onResume(target.item)
                },
                onToggleRead = {
                    ctx = null
                    val id = target.item.entry.id
                    if (target.item.unreadCount == 0L) repository.markAllUnread(id)
                    else repository.markAllRead(id)
                },
                onTogglePin = {
                    ctx = null
                    repository.togglePin(target.item.entry.id)
                },
                onToggleFavorite = {
                    ctx = null
                    val next = repository.toggleFavorite(target.item.entry.id)
                    coverHint = if (next) "已加入收藏" else "已取消收藏"
                },
                onSetCategories = {
                    ctx = null
                    assignCategoryTargetIds = listOf(target.item.entry.id)
                },
                onEditTags = {
                    ctx = null
                    tagEditItem = target.item
                },
                onCopyTitle = {
                    ctx = null
                    if (copyMangaTitleToClipboard(target.item.entry.title)) {
                        coverHint = "已复制标题"
                    }
                },
                onEnterMulti = {
                    ctx = null
                    multiSelect.enter(target.item.entry.id)
                },
                onToggleCustomCover = {
                    ctx = null
                    coverController.toggleCustomCover(target.item.entry.id)
                },
                onMigrate = {
                    ctx = null
                    migrateTarget = target.item.entry
                },
                onOpenBrowser = {
                    ctx = null
                    browserUrl(target.item.entry.source, target.item.entry.sourceMangaId)?.let { url ->
                        onOpenBrowser(url, domainOf(target.item.entry.source))
                    }
                },
                destructiveLabel = "移出书架",
                onDestructive = {
                    ctx = null
                    removeItems(listOf(target.item.entry.id))
                },
            )
        }

        LibraryTagEditorHost(
            item = tagEditItem,
            allTags = tags,
            mangaTagMap = mangaTagMap,
            repository = repository,
            onDismiss = { tagEditItem = null },
            onSaved = {
                tagEditItem = null
                coverHint = "标签已更新"
            },
        )

        // 详情二级页：宿主自带遮罩 + 底部上滑面板 + 换源弹窗。
        // 声明在右键菜单之后 = 画在菜单之上（点封面进来的面板要盖住一切）。
        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )

        if (saveSmartDialogOpen) {
            val catIds = when (val cf = selectedCategoryFilter) {
                is ShelfCategoryFilter.Category -> setOf(cf.id)
                else -> emptySet()
            }
            val currentRule = SmartCollectionRule(
                includeAllCategoryIds = catIds,
                includeAllTagIds = if (tagFilterMode == TagFilterMode.AND) selectedTagIds else emptySet(),
                includeAnyTagIds = if (tagFilterMode == TagFilterMode.OR) selectedTagIds else emptySet(),
            )
            SaveSmartCollectionDialog(
                initialRule = currentRule,
                categories = categories,
                tags = tags,
                onDismiss = { saveSmartDialogOpen = false },
                onSave = { name, rule, pinned ->
                    val res = repository.saveSmartCollection(rawName = name, rule = rule, pinToBar = pinned)
                    if (res.isSuccess) {
                        saveSmartDialogOpen = false
                        coverHint = "已保存智能合集「$name」"
                        null
                    } else {
                        res.exceptionOrNull()?.message ?: "保存失败"
                    }
                },
            )
        }
        if (categoryManagerOpen) {
            val counts = remember(all, categories, mangaCategoryMap) {
                categories.associate { cat ->
                    cat.id to all.count { cat.id in mangaCategoryMap[it.entry.id].orEmpty() }
                }
            }
            CategoryManagerDialog(
                categories = categories,
                categoryCounts = counts,
                onCreate = { repository.createCategory(it) },
                onRename = { id, name -> repository.renameCategory(id, name) },
                onDelete = { repository.deleteCategory(it) },
                onDismiss = { categoryManagerOpen = false },
            )
        }

        assignCategoryTargetIds?.let { targetIds ->
            val singleId = targetIds.singleOrNull()
            val initialCats = if (singleId != null) {
                mangaCategoryMap[singleId].orEmpty()
            } else {
                emptySet()
            }
            val dialogTitle = if (singleId != null) "设置分类" else "批量归类"
            val dialogSubtitle = if (singleId != null) {
                all.firstOrNull { it.entry.id == singleId }?.entry?.title ?: "当前漫画"
            } else {
                "已选 ${targetIds.size} 部漫画 · 勾选要加入的分类"
            }
            AssignCategoryDialog(
                title = dialogTitle,
                subtitle = dialogSubtitle,
                categories = categories,
                initialSelectedIds = initialCats,
                onCreateCategory = { repository.createCategory(it) },
                onSave = { chosen ->
                    if (singleId != null) {
                        repository.setMangaCategories(singleId, chosen)
                    } else {
                        chosen.forEach { catId -> repository.assignCategoryToManga(targetIds, catId) }
                    }
                    assignCategoryTargetIds = null
                    if (multiSelect.active) {
                        multiSelect.exit()
                    }
                    coverHint = "已更新分类"
                },
                onDismiss = { assignCategoryTargetIds = null },
            )
        }

        if (draggingFiles) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Tokens.Color.BgElevatedSolid.copy(alpha = 0.88f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = DockIcons.FolderPlus,
                        contentDescription = null,
                        tint = Tokens.Color.AccentText,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    MixText(
                        text = "松手将漫画添加到书库浏览器",
                        color = Tokens.Color.AccentText,
                        fontSize = Tokens.Type.Subtitle.size,
                        style = Tokens.Type.Subtitle.toTextStyle(),
                    )
                    Spacer(Modifier.height(4.dp))
                    MixText(
                        text = "支持漫画文件夹或 CBZ / ZIP，添加后可在书库浏览器放入书架",
                        color = Tokens.Color.TextSecondary,
                        fontSize = Tokens.Type.Caption.size,
                    )
                }
            }
        }
    }
}

/**
 * 顶栏浮层：**完全透明**，只有搜索框和搜索键浮在封面上。
 */
@Composable
private fun TopBarOverlay(
    query: String,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    bounds: app.gamanga.desktop.ui.search.SearchBarBounds? = null,
    /** 搜索栏左端外侧的槽位（统计入口）。 */
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    deferWhileComposing: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            // CONSTRAINT: 内容落在拖拽带下方 [SearchBarTopInset]，与浏览页/推荐页对齐且保持透明。
            .padding(top = SearchBarTopInset)
    ) {
        SearchTopBar(
            query = query,
            onQueryChange = onQueryChange,
            onSearch = onSearch,
            bounds = bounds,
            leading = leading,
            trailing = trailing,
            deferWhileComposing = deferWhileComposing,
        )
    }
}

/**
 * 空书架 / 搜索无结果。
 *
 * 「书架没书时界面给一个提示可以去推荐页查漫画」。
 * 所以**真的空**的时候不只丢一行灰字，而是给一句引导 + 一颗「去推荐页看看」按钮。
 * 搜索筛空的时候不给按钮——那不是书架空，是关键词没命中，给按钮反而误导。
 */
@Composable
internal fun EmptyShelf(
    text: String = "书架还是空的",
    onOpenRecommend: (() -> Unit)? = null,
    onOpenLocalLibrary: (() -> Unit)? = null,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            MixText(
                text = text,
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Subtitle.size,
                style = Tokens.Type.Subtitle.toTextStyle(),
            )
            if (onOpenRecommend != null || onOpenLocalLibrary != null) {
                Spacer(Modifier.height(Tokens.Space.Sm))
                MixText(
                    text = if (onOpenRecommend != null) {
                        "推荐页里挑一本，或从书库浏览器挑选放入书架"
                    } else {
                        "从书库浏览器或局域网自建书库挑选漫画放入书架"
                    },
                    color = Tokens.Color.TextTertiary,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(Tokens.Space.Lg))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (onOpenRecommend != null) {
                        EmptyShelfAction(text = "去推荐页看看", onClick = onOpenRecommend)
                    }
                    if (onOpenLocalLibrary != null) {
                        EmptyShelfAction(text = "打开书库浏览器", onClick = onOpenLocalLibrary)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun EmptyShelfAction(text: String = "去推荐页看看", onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(999.dp)
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (hovered) 1f else 0f,
        durationMs = Tokens.Motion.HoverMs,
    )
    Row(
        Modifier
            .height(36.dp)
            .softAnimatedDropShadow(
                progressProvider = { hoverProgressState.value },
                blurRadius = 6.dp,
                cornerRadius = 999.dp,
                restOffsetY = 0.dp,
                hoverOffsetY = 2.dp,
                restSpread = 0.dp,
                hoverSpread = 0.dp,
                restAlpha = 0f,
                hoverAlpha = 0.16f,
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, shape)
            .hoverable(interaction)
            .onPointerEvent(PointerEventType.Press) { event ->
                if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
                    event.changes.forEach { it.consume() }
                    onClick()
                }
            }
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MixText(text, fontSize = 13.sp, color = Tokens.Color.TextPrimary)
    }
}



/**
 * 封面墙：继续阅读（最多 4 部）+ 全部漫画。
 *
 * 同一本书会在两个区各出现一次（原型已知取舍：语义上选的是书，不是卡片），
 * 所以 grid key 必须带区块前缀，否则 Compose 会因重复 key 崩溃。
 */
@Composable
private fun ShelfGrid(
    gridState: LazyGridState,
    continueItems: List<LibraryRepository.ShelfItem>,
    allItems: List<LibraryRepository.ShelfItem>,
    multi: Boolean,
    picked: Set<String>,
    onSeeAllHistory: (() -> Unit)?,
    /** 本地漫画 id → 新章节数（0/缺省 = 没有更新）。 */
    chapterUpdates: Map<String, Int>,
    refreshing: Boolean,
    onRefreshChapters: (() -> Unit)?,
    modifier: Modifier = Modifier,
    fixedColumns: Int? = null,
    fixedEndPadding: Dp? = null,
    topBarContent: (@Composable () -> Unit)? = null,
    emptyContent: (@Composable () -> Unit)? = null,
    onCardClick: (LibraryRepository.ShelfItem) -> Unit,
    onCardContextMenu: (LibraryRepository.ShelfItem, Offset) -> Unit,
    dragEnabled: Boolean = false,
    activeDragMangaId: String? = null,
    onCardDragStart: ((ShelfDragPayload, Offset) -> Unit)? = null,
    onCardDragMove: ((Offset) -> Unit)? = null,
    onCardDragEnd: (() -> Unit)? = null,
    onCardDragCancel: (() -> Unit)? = null,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val available = maxWidth - Tokens.Grid.ContentPaddingH * 2
        val columns = fixedColumns ?: Tokens.Grid.columnsFor(available)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Tokens.Grid.ContentPaddingH,
                end = fixedEndPadding ?: Tokens.Grid.ContentPaddingH,
                // 顶部留出「拖拽带 + 浮动搜索栏」完整高度（与浏览/发现页对齐），防止搜索框底部遮挡行内分类胶囊。
                top = SearchBarTopInset + 64.dp,
                // 底部留 dock 的高度：**这是滚动内容的一部分，不是固定白带**——
                // 滚动过程中封面照样会滑到 dock 下面（浮空效果），
                // 但滚到底时最后一行能完整停在 dock 上方，书名不会被永久遮住。
                bottom = 88.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
            verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV),
        ) {
            if (topBarContent != null) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "sec-category-bar") {
                    topBarContent()
                }
            }
            if (continueItems.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "sec-continue") {
                    SectionHeader(
                        title = "继续阅读",
                        // 「继续阅读 把【4 部】给去掉」——这一区本来就只有 4 本，
                        // 计数是废话；「全部漫画」那区保留（用户要看到总数）
                        count = null,
                        action = if (onSeeAllHistory != null) "查看全部" else null,
                        onAction = onSeeAllHistory,
                    )
                }
                items(continueItems, key = { "cont-${it.entry.id}" }, contentType = { "shelf-card" }) { item ->
                    val onItemClick = remember(item, onCardClick) { { onCardClick(item) } }
                    val onItemContext = remember(item, onCardContextMenu) {
                        { pos: Offset -> onCardContextMenu(item, pos) }
                    }
                    ShelfCard(
                        item = item,
                        multi = multi,
                        picked = item.entry.id in picked,
                        newChapters = chapterUpdates[item.entry.id] ?: 0,
                        onClick = onItemClick,
                        onContextMenu = onItemContext,
                        dragEnabled = dragEnabled && !multi,
                        onDragStart = onCardDragStart,
                        onDragMove = onCardDragMove,
                        onDragEnd = onCardDragEnd,
                        onDragCancel = onCardDragCancel,
                        isBeingDragged = activeDragMangaId == item.entry.id,
                    )
                }
            }
            if (emptyContent != null && allItems.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "sec-empty-category") {
                    emptyContent()
                }
            } else {
                item(span = { GridItemSpan(maxLineSpan) }, key = "sec-all") {
                    SectionHeader(
                        title = "全部漫画",
                        count = allItems.size,
                        action = null,
                        onAction = null,
                        // 「如果有更新章节，就在书架页全部漫画 N 部灰字旁边加个
                        // 章节刷新小图标按钮」——按钮常驻（手动档也要能点），有更新时带绿点数字。
                        refreshing = refreshing,
                        updates = chapterUpdates.size,
                        onRefresh = onRefreshChapters,
                    )
                }
                items(allItems, key = { "all-${it.entry.id}" }, contentType = { "shelf-card" }) { item ->
                    val onItemClick = remember(item, onCardClick) { { onCardClick(item) } }
                    val onItemContext = remember(item, onCardContextMenu) {
                        { pos: Offset -> onCardContextMenu(item, pos) }
                    }
                    ShelfCard(
                        item = item,
                        multi = multi,
                        picked = item.entry.id in picked,
                        newChapters = chapterUpdates[item.entry.id] ?: 0,
                        onClick = onItemClick,
                        onContextMenu = onItemContext,
                        dragEnabled = dragEnabled && !multi,
                        onDragStart = onCardDragStart,
                        onDragMove = onCardDragMove,
                        onDragEnd = onCardDragEnd,
                        onDragCancel = onCardDragCancel,
                        isBeingDragged = activeDragMangaId == item.entry.id,
                    )
                }
            }
        }
    }
}

/** 分区标题：标题 + 计数 +（可选）章节刷新按钮 + 右侧文字动作（「查看全部」）。 */
@Composable
private fun SectionHeader(
    title: String,
    count: Int?,
    action: String?,
    onAction: (() -> Unit)?,
    /** 为 true 时刷新图标旋转以指示刷新中。 */
    refreshing: Boolean = false,
    /** 有更新的漫画本数（0 = 没有，按钮上不挂绿点）。 */
    updates: Int = 0,
    onRefresh: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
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
        if (onRefresh != null) {
            Spacer(Modifier.width(4.dp))
            ChapterRefreshButton(refreshing = refreshing, updates = updates, onClick = onRefresh)
        }
        if (action != null && onAction != null) {
            Spacer(Modifier.weight(1f))
            // 实测按键添加触碰和点击的自然动效」——
            // 与浏览历史「清除全部」共用同一个 TextAction（触碰变强调色 + 浮浅底，按下缩 0.94）
            TextAction(text = action, onClick = onAction, idleColor = Tokens.Color.AccentText)
        }
    }
}

/**
 * 章节刷新小图标按钮。
 *
 * 尺寸跟分区标题的字高对齐（24dp 圆 + 15dp 图标），hover 出浅底——
 * 与「源分区标题里的登录小地球」同一套小图标语言，整页只有一种。
 * 刷新中：图标按 900ms 一圈匀速转；有更新：右上角一颗绿色小点。
 */
@Composable
private fun ChapterRefreshButton(refreshing: Boolean, updates: Int, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val angleState = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(refreshing, reduced) {
        if (!refreshing || reduced) {
            angleState.floatValue = 0f
            return@LaunchedEffect
        }
        val startNs = System.nanoTime()
        while (true) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000f
            angleState.floatValue = (elapsedMs / 900f * 360f) % 360f
            delay(42L)
        }
    }
    // （用户）：「刷新图标多了半点绿色的点」——绿点画在 24dp 方框的右上角，
    // 而那个方框自己 `clip(CircleShape)` → 角上的点被圆裁掉一半，看着像半个绿点。
    // 拆成两层：外层不裁（只做定位），内层才是圆形按钮本体，绿点挂在外层上。
    Box(Modifier.size(24.dp)) {
        Box(
            Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
                .hoverable(interaction)
                .clickable(enabled = !refreshing, interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DockIcons.Refresh,
                contentDescription = if (refreshing) "正在刷新章节" else "刷新章节",
                tint = when {
                    refreshing -> Tokens.Color.Indicator
                    hovered -> Tokens.Color.TextPrimary
                    else -> Tokens.Color.TextTertiary
                },
                modifier = Modifier
                    .size(15.dp)
                    .graphicsLayer { rotationZ = angleState.floatValue },
            )
        }
        if (updates > 0 && !refreshing) {
            // 落在圆的 45° 边上（不是方框角），并且不再被裁
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-2).dp, y = 2.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(Tokens.Color.Success),
            )
        }
    }
}
