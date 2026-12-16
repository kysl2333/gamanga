package app.gamanga.desktop.ui.library

import app.gamanga.desktop.ui.theme.LocalReduceMotion

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.ShelfCategoryFilter
import app.gamanga.desktop.data.filterShelfByCategory
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceType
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
import app.gamanga.desktop.ui.local.collectImportableTargets
import app.gamanga.desktop.ui.search.SearchBarTopInset
import app.gamanga.desktop.ui.search.SearchTopBar
import app.gamanga.desktop.ui.stats.StatsButton
import app.gamanga.desktop.ui.search.dismissSearchFocusOnOutsidePress
import app.gamanga.desktop.ui.search.rememberSearchBarBounds
import app.gamanga.desktop.ui.shell.RoundAction
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.MenuSeparator
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.shell.DockMetrics
import app.gamanga.desktop.ui.shell.UndoBar
import app.gamanga.desktop.ui.shell.UndoRequest
import app.gamanga.desktop.ui.shell.rememberUndoState
import app.gamanga.desktop.ui.migrate.SourceMigrateDialog
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.core.suspendRunCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 书架页（正常模式）。
 *
 * 视觉与交互遵循统一书架卡片规格，
 * 壳层（无边框窗口 / 底部 dock / 右上关窗键）由 `NormalShell` 提供，本文件只管页面内容。
 *
 * ## 页面结构
 *
 * ```
 * ┌ 顶栏 76dp：居中 [胶囊搜索框] [圆形搜索键] ┐   ← UI-SPEC 1.1「顶栏搜索组」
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
) {
    val rawAll by repository.shelfItems.collectAsState()
    val all = remember(rawAll, pureLocalMode) {
        app.gamanga.desktop.core.filterShelfForMode(rawAll, pureLocalMode)
    }
    val categories by repository.categories.collectAsState()
    val mangaCategoryMap by repository.mangaCategoryMap.collectAsState()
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
    var localShowUpdateFeed by remember { mutableStateOf(false) }
    val effectiveShowUpdateFeed = showUpdateFeed ?: localShowUpdateFeed
    fun setUpdateFeedVisible(visible: Boolean) {
        if (onShowUpdateFeedChange != null) onShowUpdateFeedChange(visible)
        else localShowUpdateFeed = visible
    }
    var categoryManagerOpen by remember { mutableStateOf(false) }
    var assignCategoryTargetIds by remember { mutableStateOf<List<String>?>(null) }
    var multi by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }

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
    /** 右键菜单：目标条目 + 按下点的窗口坐标（null = 关）。 */
    var ctx by remember { mutableStateOf<CtxTarget?>(null) }
    /**
     * 回撤条（共用件 `ui/shell/UndoBar.kt`）。「移出书架」「设置 / 取消自定义封面」都往这儿发，
     * 停留计时、新旧提示互相覆盖由 `UndoState` 统一管——页面自己再写一个 `delay(6000)`
     * 会和它抢（连续操作时前一条的计时器会把后一条提前清掉）。
     */
    val undo = rememberUndoState()
    /** 自定义封面的网络下载 / 本地读文件用（两者都是 IO，不能挂在 UI 线程上）。 */
    val scope = rememberCoroutineScope()
    /** 自定义封面失败时的轻提示（不弹回撤条：没有可撤销的动作）。 */
    var coverHint by remember { mutableStateOf<String?>(null) }
    /**
     * 自定义封面弹窗的目标 manga id（null = 关着）。
     *
     * 不再直接弹系统 `JFileChooser`，改成项目自己的选图弹窗
     * （本地文件 / 网络链接两种来源，见 `CoverPickerDialog`）。
     */
    var coverPickerFor by remember { mutableStateOf<String?>(null) }
    /** 网络链接下载中（弹窗里显示「处理中…」并锁住按钮）。 */
    var coverBusy by remember { mutableStateOf(false) }
    /** 弹窗内的错误提示（链接写错 / 下载失败 / 文件不是图片）。 */
    var coverError by remember { mutableStateOf<String?>(null) }
    /** 换源弹窗的目标（null = 关着）。 */
    var migrateTarget by remember { mutableStateOf<MangaEntry?>(null) }
    /**
     * 详情二级页宿主。
     *
     * 口径：「在书架页点击漫画封面时，在**该书架页内**展示二级详情页」。
     * 上一版是跳到浏览页再弹，等于把用户从书架拽走，回来还要重新找位置。
     */
    val detail = rememberDetailHostState(repository, downloadManager)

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

    val categoryScoped = remember(all, mangaCategoryMap, selectedCategoryFilter) {
        filterShelfByCategory(all, mangaCategoryMap, selectedCategoryFilter)
    }
    val filtered = remember(categoryScoped, query) {
        if (query.isBlank()) categoryScoped
        else categoryScoped.filter { it.entry.title.contains(query.trim(), ignoreCase = true) }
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
        // 文案保持「已移出 N 项」，回撤仍是 restoreToLibrary（只翻 inLibrary 标志，进度不丢）
        undo.show(UndoRequest("已移出 ${ids.size} 项") { repository.restoreToLibrary(ids) })
        coverHint = null
        picked = emptySet()
        multi = false
    }

    /**
     * 应用一张新封面（本地文件 / 网络图片共用）。
     *
     * **prevPath 必须在写盘之前读**——写完再读拿到的就是新路径，
     * 撤销会「恢复成刚设置的那张」，等于没撤销。
     */
    fun applyCover(id: String, bytes: ByteArray) {
        val prevPath = CustomCoverStore.localPath(id)
        if (!CustomCoverStore.setFromBytes(id, bytes)) {
            // 复制失败（磁盘满 / 文件被独占 / 不是图片）：轻提示，不给回撤（没有生效的动作可撤）
            undo.dismiss()
            coverError = "封面设置失败：这个文件不是可用的图片"
            return
        }
        if (coverPickerFor == id) {
            coverPickerFor = null
            coverError = null
        }
        undo.show(
            UndoRequest("已设置自定义封面") {
                // 之前没有自定义封面 → 撤回到「用源站封面」；有 → 指回原来那张图
                if (prevPath == null) CustomCoverStore.clear(id)
                else CustomCoverStore.setToPath(id, prevPath)
            }
        )
    }

    /**
     * 从网络链接设置封面（用户：「一种是网络链接下载图片」）。
     *
     * 下载在 IO 线程、**存的是字节不是链接**：原站删图 / 防盗链 / 改域名都不影响已设好的封面。
     * 失败原因原样带到弹窗里（用户要能判断是链接写错还是站点挡了）。
     */
    fun applyCoverFromUrl(id: String, url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            coverError = "链接要以 http:// 或 https:// 开头"
            return
        }
        coverBusy = true
        coverError = null
        scope.launch {
            try {
                val result = suspendRunCatching { withContext(Dispatchers.IO) { Http.getBytes(url) } }
                result.fold(
                    onSuccess = { bytes ->
                        if (bytes.isEmpty()) {
                            coverError = "这个链接没有返回图片内容"
                        } else {
                            applyCover(id, bytes)
                        }
                    },
                    onFailure = { e ->
                        coverError = "下载失败：${e.message ?: "网络不可用"}"
                    },
                )
            } finally {
                coverBusy = false
            }
        }
    }

    /** 取消自定义封面：同样先记 prevPath，回撤时指回原文件（[CustomCoverStore.clear] 不删文件）。 */
    fun clearCustomCover(id: String) {
        val prevPath = CustomCoverStore.localPath(id) ?: return
        CustomCoverStore.clear(id)
        undo.show(UndoRequest("已取消自定义封面") { CustomCoverStore.setToPath(id, prevPath) })
    }

    fun importDroppedToLocalLibrary(files: List<java.io.File>) {
        val targets = collectImportableTargets(files)
        if (targets.isEmpty()) {
            undo.dismiss()
            coverHint = "请拖入漫画文件夹或 CBZ / ZIP 压缩包"
            return
        }
        scope.launch {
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
        }
    }

    var draggingFiles by remember { mutableStateOf(false) }
    RegisterFileDropTarget(
        enabled = active && coverPickerFor == null && detail.selected == null,
        onDragStateChange = { draggingFiles = it },
        onFilesDropped = ::importDroppedToLocalLibrary,
    )

    // 「点搜索框外面就失焦」：按下点落在搜索栏矩形外 → clearFocus。
    // 卡片用的是自定义 onPointerEvent 且会 consume，焦点系统收不到「点到别处了」，
    // 所以必须自己判一次几何。
    val searchBounds = rememberSearchBarBounds()
    val density = LocalDensity.current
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
                onBack = { setUpdateFeedVisible(false) },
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
        } else if (filtered.isEmpty() && query.isNotBlank()) {
            EmptyShelf(text = "当前分类下没有「${query.trim()}」")
        } else {
                ShelfGrid(
                    continueItems = continueItems,
                    allItems = filtered,
                    multi = multi,
                    picked = picked,
                    onSeeAllHistory = onSeeAllHistory,
                    // 每本书的新章节数（卡片右上角绿点）+ 标题旁刷新按钮的状态
                    chapterUpdates = chapterUpdates,
                    refreshing = refreshing,
                    onRefreshChapters = {
                        scope.launch {
                            val found = if (pureLocalMode) {
                                ChapterRefresh.run(
                                    repository = repository,
                                    reason = "纯本地模式局域网书架刷新",
                                    onlySources = setOf(SourceType.KOMGA, SourceType.KAVITA, SourceType.OPDS),
                                )
                            } else {
                                ChapterRefresh.run(repository, "书架手动刷新")
                            }
                            coverHint = found.message
                        }
                    },
                    modifier = Modifier.nestedScroll(topBarNestedScroll),
                    topBarContent = if (showShelfCategories) {
                        {
                            ShelfCategoryBar(
                                allItems = all,
                                categories = categories,
                                categoryMap = mangaCategoryMap,
                                selected = selectedCategoryFilter,
                                hasUnreadUpdates = chapterUpdates.isNotEmpty(),
                                onSelect = { selectedCategoryFilter = it },
                                onManageCategories = { categoryManagerOpen = true },
                                onOpenUpdateFeed = { setUpdateFeedVisible(true) },
                                showUpdateFeedButton = false,
                            )
                        }
                    } else {
                        null
                    },
                    emptyContent = if (filtered.isEmpty()) {
                        {
                            Box(
                                Modifier.fillMaxWidth().padding(vertical = 120.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    MixText(
                                        "该分类下暂无漫画",
                                        color = Tokens.Color.TextSecondary,
                                        fontSize = Tokens.Type.Subtitle.size,
                                    )
                                    EmptyShelfAction(
                                        text = "查看全部",
                                        onClick = { selectedCategoryFilter = ShelfCategoryFilter.All },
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
                        if (multi) {
                            picked = if (item.entry.id in picked) picked - item.entry.id
                            else picked + item.entry.id
                        } else {
                            // 「进入该漫画详情页后（绿点）消失」——点开即视为看过
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                ChapterRefresh.clear(repository, item.entry.id)
                            }
                            // **留在书架页**弹出二级详情页，不跳浏览页。
                            // 封面/作者从书架条目带上，面板第一帧就有内容（不必等网络）。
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
                    // 多选态下**一律不弹**右键菜单。
                    // 上一版把这个判断漏在了页面层，卡片照样上报，于是菜单还是出来了。
                    onCardContextMenu = { item, pos -> if (!multi) ctx = CtxTarget(item, pos) },
                )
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
                StatsButton(statsProvider = { repository.readingStats() })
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
        MultiActions(
            visible = multi && !effectiveShowUpdateFeed,
            count = picked.size,
            onAssignCategory = { assignCategoryTargetIds = picked.toList() },
            onDelete = { removeItems(picked.toList()) },
            onExit = {
                multi = false
                picked = emptySet()
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = DockMetrics.floatingBottom)
                .offset(x = DockMetrics.centerOffsetX),
        )

        // 回撤条：与多选组同位置（互斥：删除后 multi 已退出）
        // 位置（dock 上方 + 一段间距）由 UndoBar 内部统一定义一次，
        // 这里只负责「底部居中」——四处调用点各算一遍必然飘。
        UndoBar(state = undo, modifier = Modifier.align(Alignment.BottomCenter))

        // 封面操作失败的轻提示：同一位置、同一观感，但没有「撤销」（没有生效的动作可撤）
        CoverHint(
            text = coverHint,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                // 与多选组 / 回撤条同一套底部口径（读 dock 实测几何），否则同样会被 dock 盖住
                .padding(bottom = DockMetrics.floatingBottom)
                .offset(x = DockMetrics.centerOffsetX),
        )

        // 自定义封面弹窗：本地文件 / 网络链接两种来源
        coverPickerFor?.let { id ->
            CoverPickerDialog(
                busy = coverBusy,
                error = coverError,
                onDismiss = {
                    if (!coverBusy) {
                        coverPickerFor = null
                        coverError = null
                    }
                },
                onPickFile = { file ->
                    // 读文件放到 IO 上：几 MB 的图在主线程读会卡一帧
                    scope.launch {
                        coverBusy = true
                        try {
                            val bytes = withContext(Dispatchers.IO) {
                                suspendRunCatching { file.readBytes() }.getOrNull()
                            }
                            if (bytes == null || bytes.isEmpty()) {
                                coverError = "读不到这个文件（可能被占用或没有权限）"
                            } else {
                                applyCover(id, bytes)
                            }
                        } finally {
                            coverBusy = false
                        }
                    }
                },
                onPickUrl = { url -> applyCoverFromUrl(id, url) },
            )
        }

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
            ShelfContextMenu(
                target = target,
                pureLocalMode = pureLocalMode,
                onDismiss = { ctx = null },
                onRead = {
                    ctx = null
                    onResume(target.item)
                },
                onToggleRead = {
                    ctx = null
                    // 整本已读（unreadCount == 0）时这一项是「标记未读」，否则「标记已读」。
                    // 「右键标记已读后这个已读漫画的右键标记已读变为标记未读」。
                    val id = target.item.entry.id
                    if (target.item.unreadCount == 0L) repository.markAllUnread(id)
                    else repository.markAllRead(id)
                },
                onEnterMulti = {
                    ctx = null
                    multi = true
                    picked = setOf(target.item.entry.id)
                },
                onTogglePin = {
                    ctx = null
                    // 「右键置顶选项没有了」——上一版重写菜单时漏了这一项，
                    // 而 `repository.togglePin` 一直在，只是没入口
                    repository.togglePin(target.item.entry.id)
                },
                onSetCategories = {
                    ctx = null
                    assignCategoryTargetIds = listOf(target.item.entry.id)
                },
                onToggleCustomCover = {
                    ctx = null
                    // 有自定义封面 → 「取消自定义封面」；没有 → 「自定义封面」。
                    // 判断和菜单文案同源（都读 CustomCoverStore.has），不会出现
                    // 「菜单写自定义、点了却执行取消」的错位。
                    val id = target.item.entry.id
                    if (CustomCoverStore.has(id)) {
                        clearCustomCover(id)
                    } else {
                        coverError = null
                        coverPickerFor = id
                    }
                },
                onMigrate = {
                    ctx = null
                    // 书架条目就是 MangaEntry（含本地 id 与源信息），换源弹窗直接吃它
                    migrateTarget = target.item.entry
                },
                onOpenBrowser = {
                    ctx = null
                    onOpenBrowser(
                        browserUrl(target.item.entry.source, target.item.entry.sourceMangaId),
                        domainOf(target.item.entry.source),
                    )
                },
                onRemove = {
                    ctx = null
                    removeItems(listOf(target.item.entry.id))
                },
            )
        }

        // 详情二级页：宿主自带遮罩 + 底部上滑面板 + 换源弹窗。
        // 声明在右键菜单之后 = 画在菜单之上（点封面进来的面板要盖住一切）。
        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )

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
            val dialogTitle = if (singleId != null) {
                val title = all.firstOrNull { it.entry.id == singleId }?.entry?.title ?: "漫画"
                "设置分类 · $title"
            } else {
                "批量归类 ${targetIds.size} 部漫画"
            }
            AssignCategoryDialog(
                title = dialogTitle,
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
                    if (multi) {
                        multi = false
                        picked = emptySet()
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

/** 右键菜单的目标（条目 + 窗口坐标）。 */
private data class CtxTarget(val item: LibraryRepository.ShelfItem, val position: Offset)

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
    val lift by animateDpAsState(
        targetValue = if (hovered) 4.dp else 0.dp,
        animationSpec = tween(Tokens.Motion.HoverMs),
        label = "emptyShelfLift",
    )
    Row(
        Modifier
            .height(36.dp)
            .shadow(
                elevation = lift,
                shape = shape,
                clip = false,
                ambientColor = Color(0x0F000000),
                spotColor = Color(0x1A000000),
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
    continueItems: List<LibraryRepository.ShelfItem>,
    allItems: List<LibraryRepository.ShelfItem>,
    multi: Boolean,
    picked: Set<String>,
    onSeeAllHistory: (() -> Unit)?,
    /** 本地漫画 id → 新章节数（0/缺省 = 没有更新）。 */
    chapterUpdates: Map<String, Int>,
    refreshing: Boolean,
    onRefreshChapters: () -> Unit,
    modifier: Modifier = Modifier,
    topBarContent: (@Composable () -> Unit)? = null,
    emptyContent: (@Composable () -> Unit)? = null,
    onCardClick: (LibraryRepository.ShelfItem) -> Unit,
    onCardContextMenu: (LibraryRepository.ShelfItem, Offset) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val available = maxWidth - Tokens.Grid.ContentPaddingH * 2
        val columns = Tokens.Grid.columnsFor(available)
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Tokens.Grid.ContentPaddingH,
                end = Tokens.Grid.ContentPaddingH,
                // 顶部留出「拖拽带 + 顶栏」的高度（「书架页的设计太高了，
                // 应该在搜索栏下方才对」——上一版写 0，滚到顶时「继续阅读」标题跑到搜索框上面去了）。
                // 留 96 = 36 拖拽带 + 60 顶栏：滚到顶时第一行正好在搜索框下方；
                // 继续滚动时封面会向上滑过搜索框（顶栏是透明的，能看见）——沉浸感不丢。
                top = 96.dp,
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
                items(continueItems, key = { "cont-${it.entry.id}" }) { item ->
                    ShelfCard(
                        item = item,
                        multi = multi,
                        picked = item.entry.id in picked,
                        newChapters = chapterUpdates[item.entry.id] ?: 0,
                        onClick = { onCardClick(item) },
                        onContextMenu = { pos -> onCardContextMenu(item, pos) },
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
                items(allItems, key = { "all-${it.entry.id}" }) { item ->
                    ShelfCard(
                        item = item,
                        multi = multi,
                        picked = item.entry.id in picked,
                        newChapters = chapterUpdates[item.entry.id] ?: 0,
                        onClick = { onCardClick(item) },
                        onContextMenu = { pos -> onCardContextMenu(item, pos) },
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
    /** 为 true 时刷新图标转圈（不用转圈 loading，UI-SPEC 第 5 节）。 */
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
    val angle = if (refreshing && !reduced) {
        val transition = rememberInfiniteTransition(label = "refreshSpin")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
            label = "refreshAngle",
        ).value
    } else {
        0f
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
                    .graphicsLayer { rotationZ = if (refreshing) angle else 0f },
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

/**
 * 多选操作组：圆形删除（带数量角标）+ 圆形退出。
 *
 * 原型里它在 dock 正上方，两个 52dp 圆钮浮入（透明度 + 8dp 上移）。
 * `visible=false` 时**保留布局但不可点**，避免进出多选时整页跳动。
 */
@Composable
private fun MultiActions(
    visible: Boolean,
    count: Int,
    onAssignCategory: () -> Unit,
    onDelete: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val appear by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(180),
        label = "multiAppear",
    )
    Row(
        modifier
            .graphicsLayer {
                alpha = appear
                translationY = (1f - appear) * 8.dp.toPx()
            },
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val enabled = visible && count > 0
        RoundAction(
            icon = DockIcons.Folder,
            description = "归类所选",
            danger = false,
            enabled = enabled,
            badge = null,
            onClick = onAssignCategory,
        )
        RoundAction(
            icon = DockIcons.Trash,
            description = "删除所选",
            danger = enabled,
            enabled = enabled,
            badge = if (count > 0) count.toString() else null,
            onClick = onDelete,
        )
        RoundAction(
            icon = DockIcons.Close,
            description = "退出多选",
            danger = false,
            enabled = visible,
            badge = null,
            onClick = onExit,
        )
    }
}

/**
 * 轻提示：只有文字，没有「撤销」。
 *
 * 为什么需要它：设封面失败（复制不了文件）时**不能弹回撤条**——没有生效的动作可撤，
 * 给一个点不动的「撤销」比不给更糟。但也不能静默（用户点了菜单什么都没发生）。
 * 所以沿用回撤条的观感（白卡 + 细边 + 大阴影 + 圆角），只去掉那个键，
 * 并且出现时先 `undo.dismiss()`——UI-SPEC 第 7 节「同一屏最多一条状态提示」。
 */
@Composable
private fun CoverHint(text: String?, modifier: Modifier = Modifier) {
    val appear by animateFloatAsState(
        targetValue = if (text != null) 1f else 0f,
        animationSpec = tween(180),
        label = "coverHintAppear",
    )
    if (appear <= 0.01f) return
    val shape = RoundedCornerShape(Tokens.Radius.Card)
    Box(
        modifier
            .graphicsLayer { alpha = appear; translationY = (1f - appear) * 10.dp.toPx() }
            .shadow(
                elevation = Tokens.Elevation.Overlay,
                shape = shape,
                clip = false,
                ambientColor = Color(0x14000000),
                spotColor = Color(0x26000000),
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, shape)
            .padding(horizontal = 18.dp, vertical = 11.dp),
    ) {
        MixText(
            text = text.orEmpty(),
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.toTextStyle(),
        )
    }
}


/**
 * 右键菜单（页面级唯一实例）。
 *
 * 定位沿用旧书架页的教训：`DropdownMenu` 的 `offset` 是相对锚点的另一套坐标空间，
 * 喂格子内坐标会弹到窗口别处。这里用 [Popup] + [PopupPositionProvider]，
 * 直接把**窗口绝对坐标**当菜单左上角，再按窗口尺寸夹取。
 */
@Composable
private fun ShelfContextMenu(
    target: CtxTarget,
    pureLocalMode: Boolean = false,
    onDismiss: () -> Unit,
    onRead: () -> Unit,
    onToggleRead: () -> Unit,
    onEnterMulti: () -> Unit,
    onTogglePin: () -> Unit,
    onSetCategories: () -> Unit,
    onToggleCustomCover: () -> Unit,
    onMigrate: () -> Unit,
    onOpenBrowser: () -> Unit,
    onRemove: () -> Unit,
) {
    WindowMenu(position = target.position, onDismiss = onDismiss) {
        CtxItem("开始阅读", DockIcons.Play, danger = false, onClick = onRead)
        CtxItem(
            label = if (target.item.unreadCount == 0L) "标记未读" else "标记已读",
            icon = DockIcons.Check,
            danger = false,
            onClick = onToggleRead,
        )
        MenuSeparator()
        CtxItem(
            label = if (target.item.pinned) "取消置顶" else "置顶",
            icon = DockIcons.Pin,
            danger = false,
            onClick = onTogglePin,
        )
        CtxItem("设置分类…", DockIcons.Folder, danger = false, onClick = onSetCategories)
        CtxItem("多选", DockIcons.Pick, danger = false, onClick = onEnterMulti)
        MenuSeparator()
        // 「自定义封面 / 取消自定义封面」共用一颗图标：语义是「这本的封面图」，
        // 换文案已经说清是设置还是取消，换图标反而要用户重新认一遍。
        CtxItem(
            label = if (CustomCoverStore.has(target.item.entry.id)) "取消自定义封面" else "自定义封面",
            icon = DockIcons.Picture,
            danger = false,
            onClick = onToggleCustomCover,
        )
        if (target.item.entry.source != SourceType.LOCAL && !pureLocalMode) {
            // 换源：源站 404 / 改版 / 被风控时，把这本书整本搬到别的源（章节与进度按对齐关系迁移）
            CtxItem("换源…", DockIcons.Globe, danger = false, onClick = onMigrate)
            CtxItem("在浏览器打开", DockIcons.External, danger = false, onClick = onOpenBrowser)
        }
        MenuSeparator()
        CtxItem("移出书架", DockIcons.Trash, danger = true, onClick = onRemove)
    }
}

/** 菜单项：与浏览历史右键菜单共用（唯一实现在 `ui/shell/ContextMenu.kt`）。 */
@Composable
private fun CtxItem(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    danger: Boolean,
    onClick: () -> Unit,
) = MenuItemRow(label = label, icon = icon, danger = danger, onClick = onClick)
