package app.gamanga.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.core.UpdateCheckOutcome
import app.gamanga.desktop.core.UpdateChecker
import app.gamanga.desktop.core.sanitizeNavForMode
import app.gamanga.desktop.core.shouldRunOnlineBackgroundTasks
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.ui.common.AppFileDialogHost
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.common.rememberAppFileDialogState
import app.gamanga.desktop.ui.detail.CoverPreviewRequest
import app.gamanga.desktop.ui.detail.DetailCoverPreview
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.LocalCoverPreview
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.library.BookshelfScreen
import app.gamanga.desktop.ui.library.LocalShelfDragDrop
import app.gamanga.desktop.ui.library.ShelfDragDropController
import app.gamanga.desktop.ui.library.ShelfDragGhostOverlay
import app.gamanga.desktop.ui.local.LocalLibraryScreen
import app.gamanga.desktop.ui.local.LocalLibraryWindows
import app.gamanga.desktop.ui.reader.ReaderWindows
import app.gamanga.desktop.ui.recommend.RecommendScreen
import app.gamanga.desktop.ui.shell.AppShell
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockMetrics
import app.gamanga.desktop.ui.shell.NavItem
import app.gamanga.desktop.ui.shell.TopHistoryDropdown
import app.gamanga.desktop.ui.shell.TopUpdateFeedButton
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

/** 内嵌浏览器网页登录会话参数（通用，与具体插件解耦）。 */
private data class WebviewLoginSession(
    val url: String,
    val domain: String,
    val allowedCookieHosts: Set<String>,
    val checkStatus: (suspend (url: String, title: String) -> Boolean)?,
    val onComplete: suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit,
)

@Composable
fun GamangaApp(repository: LibraryRepository, onClose: () -> Unit) {
    val appMode by AppModeStore.settings.collectAsState()
    val chapterUpdates by ChapterRefresh.pending.collectAsState()
    var selected by remember { mutableStateOf(NavItem.LIBRARY) }
    val secondaryReturnStack = remember { mutableStateListOf<NavItem>() }
    var showUpdateFeed by remember { mutableStateOf(false) }

    fun navigateTo(target: NavItem) {
        if (target == NavItem.DISCOVER || target == NavItem.BROWSE) {
            if (selected != target) {
                // Prevent BROWSE <-> DISCOVER ping-pong loops from inflating the return stack.
                secondaryReturnStack.removeAll { it == target }
                if (secondaryReturnStack.lastOrNull() != selected) {
                    secondaryReturnStack.add(selected)
                    while (secondaryReturnStack.size > 8) {
                        secondaryReturnStack.removeAt(0)
                    }
                }
            }
        } else {
            secondaryReturnStack.clear()
        }
        selected = target
    }
    var localSearchQuery by remember { mutableStateOf<String?>(null) }
    var browserTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var webviewLoginSession by remember { mutableStateOf<WebviewLoginSession?>(null) }
    LaunchedEffect(appMode) {
        selected = sanitizeNavForMode(selected, appMode)
        if (appMode.pureLocalMode) {
            showUpdateFeed = false
            secondaryReturnStack.clear()
        }
    }
    /** 主窗口句柄：阅读器窗口要「用浏览器查看」时把主窗口提到前面。 */
    val mainWindow = app.gamanga.desktop.ui.shell.LocalComposeWindow.current
    /**
     * 打开阅读器（实测）：**独立窗口，可多开**。
     *
     * 原来这里是 `readerTarget` 状态 + 一个覆盖整个主窗口的 `ReaderScreen`——同一时刻
     * 只能看一本，换一本就把上一本挤掉。现在改成往 [ReaderWindows.open] 里加一条，
     * `main()` 的 `application` 作用域会给它开一个真正的窗口。
     *
     * 「用浏览器查看」要盖在**主窗口**上（阅读器窗口里没有浏览器层），所以这里把
     * 主窗口的 `browserTarget` 闭包传下去。
     */
    fun launchReaderFrom(target: ReaderTarget, originWindow: java.awt.Window?) {
        ReaderWindows.launch(
            target = target,
            originWindow = originWindow,
            onReturnToShelf = {
                selected = NavItem.LIBRARY
                ReaderWindows.activateWindow(mainWindow)
            },
        ) { url, domain ->
            browserTarget = url to domain
            ReaderWindows.activateWindow(mainWindow)
        }
    }
    val openReader: (ReaderTarget) -> Unit = { target -> launchReaderFrom(target, mainWindow) }
    /** 浏览页一次性导航命令（唯一递增 ID，消费后按 ID 清零，避免切页重建重放旧命令）。 */
    var nextBrowseCommandId by remember { mutableStateOf(0L) }
    var pendingBrowseCommand by remember { mutableStateOf<BrowseNavCommand?>(null) }
    var pendingDiscoverSource by remember { mutableStateOf<app.gamanga.desktop.model.SourceId?>(null) }
    fun issueBrowseCommand(build: (Long) -> BrowseNavCommand) {
        val nextId = nextBrowseCommandId + 1L
        nextBrowseCommandId = nextId
        pendingBrowseCommand = build(nextId)
    }
    val scope = rememberCoroutineScope()
    val recommendState = remember { app.gamanga.desktop.ui.recommend.RecommendState(scope) }
    var recommendPreview by remember { mutableStateOf<Pair<String, String>?>(null) }
    var detailCoverPreview by remember { mutableStateOf<CoverPreviewRequest?>(null) }
    /** 换源完成后切回主书架并自动弹出的新源漫画本地 id。 */
    var openingResumeId by remember { mutableStateOf<String?>(null) }
    var pendingBookshelfDetailId by remember { mutableStateOf<String?>(null) }
    val topHistoryDetail = rememberDetailHostState(repository, AppGraph.downloadManager)
    val shelfDragController = remember { ShelfDragDropController() }
    var updateFeedReturnNav by remember { mutableStateOf<NavItem?>(null) }
    fun openUpdateFeed() {
        if (!(selected == NavItem.LIBRARY && showUpdateFeed)) {
            updateFeedReturnNav = selected
            selected = NavItem.LIBRARY
            showUpdateFeed = true
        }
    }
    fun closeUpdateFeed(restorePrevious: Boolean) {
        showUpdateFeed = false
        val target = updateFeedReturnNav
        updateFeedReturnNav = null
        if (restorePrevious && target != null) {
            selected = target
        }
    }
    LaunchedEffect(selected, recommendState.stack.size) {
        if (selected != NavItem.RECOMMEND || recommendState.stack.isEmpty()) recommendPreview = null
    }
    LaunchedEffect(selected) {
        detailCoverPreview = null
        topHistoryDetail.closeIfOpen()
        if (selected != NavItem.LIBRARY) {
            shelfDragController.cancelDrag()
            shelfDragController.unregisterAllCategoryTargets()
        }
    }
    var everEnteredNormalMode by remember { mutableStateOf(!appMode.pureLocalMode) }
    var prevPureLocalMode by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(appMode.pureLocalMode) {
        val switchedFromPureLocal = prevPureLocalMode == true && !appMode.pureLocalMode
        prevPureLocalMode = appMode.pureLocalMode
        if (appMode.pureLocalMode) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                AppGraph.downloadManager.pauseOnlineInFlight()
            }
            LocalLibraryWindows.close()
        } else {
            // CONSTRAINT: 仅在从纯本地模式切回联网模式时恢复未暂停的遗留下载，且必须等待启动冻结完成，
            // 防止冷启动后台冻结尚未落盘时误触发自动下载。
            if (switchedFromPureLocal) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    AppGraph.downloadManager.awaitStartupFreeze()
                    if (!AppGraph.downloadManager.isPaused()) {
                        AppGraph.downloadManager.resumeInterrupted(onlyLocalOrSelfHosted = false)
                    }
                }
            }
            if (!everEnteredNormalMode && app.gamanga.desktop.source.SourceRegistry.hasBrowserRequiredSource()) {
                everEnteredNormalMode = true
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { app.gamanga.desktop.core.webview.CefRuntime.migrateBundledRuntimeOnStartup() }
                    runCatching { app.gamanga.desktop.core.webview.CefRuntime.warmUpIfDownloaded() }
                }
            }
        }
    }
    LaunchedEffect(recommendState) { recommendState.initialize() }
    val snackbar = remember { SnackbarHostState() }
    val fileDialogState = rememberAppFileDialogState()
    LaunchedEffect(mainWindow) {
        LocalLibraryWindows.bindCallbacks(
            onOpenReader = { target, srcWin -> launchReaderFrom(target, srcWin ?: mainWindow) },
            onOpenBrowser = { url, domain ->
                browserTarget = url to domain
                ReaderWindows.activateWindow(mainWindow)
            },
        )
    }

    var pendingUpdateBanner by remember { mutableStateOf<UpdateCheckOutcome.UpdateAvailable?>(null) }
    var pendingPluginUpdateBanner by remember {
        mutableStateOf<Map<String, app.gamanga.desktop.plugin.PluginRepositoryEntry>>(emptyMap())
    }
    val livePluginUpdates by app.gamanga.desktop.plugin.PluginManager.availableUpdates.collectAsState()
    LaunchedEffect(livePluginUpdates) {
        if (pendingPluginUpdateBanner.isNotEmpty() && livePluginUpdates.isEmpty()) {
            pendingPluginUpdateBanner = emptyMap()
        }
    }

    var settingsCategoryNavSeq by remember { mutableIntStateOf(0) }
    fun navigateToSettingsCategory(target: app.gamanga.desktop.ui.settings.SettingsCategory) {
        app.gamanga.desktop.ui.settings.SettingsNavMemory.lastCategory = target
        settingsCategoryNavSeq += 1
        selected = NavItem.SETTINGS
    }

    var onlineChecksEpoch by remember { mutableIntStateOf(0) }
    LaunchedEffect(appMode.pureLocalMode) {
        if (prevPureLocalMode == true && !appMode.pureLocalMode) {
            onlineChecksEpoch += 1
        }
    }

    // 启动后自动检查社区脚本更新：等待插件加载就绪，受设置开关与冷却控制，纯本地模式跳过。
    LaunchedEffect(onlineChecksEpoch) {
        val autoEnabled = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            repository.getPref(app.gamanga.desktop.plugin.PluginManager.PREF_AUTO_CHECK_UPDATES) != "0"
        }
        if (!autoEnabled || AppModeStore.current().pureLocalMode) return@LaunchedEffect
        val lastCheckAt = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            repository.getPref(app.gamanga.desktop.plugin.PluginManager.PREF_LAST_PLUGIN_UPDATE_CHECK_AT)?.toLongOrNull() ?: 0L
        }
        if (!app.gamanga.desktop.plugin.PluginManager.isAutoCheckCooldownElapsed(lastCheckAt)) {
            return@LaunchedEffect
        }
        kotlinx.coroutines.withTimeoutOrNull(15_000L) {
            app.gamanga.desktop.plugin.PluginManager.lifecycleState.first {
                it == app.gamanga.desktop.plugin.PluginLifecycleState.READY
            }
        } ?: return@LaunchedEffect
        if (AppModeStore.current().pureLocalMode) return@LaunchedEffect
        val installedCount = app.gamanga.desktop.plugin.PluginManager.plugins.value.size
        val savedRepoCount = app.gamanga.desktop.plugin.PluginManager.savedRepositories.value.size
        if (!app.gamanga.desktop.plugin.PluginManager.shouldAutoCheckUpdates(
                autoEnabled = autoEnabled,
                pureLocalMode = AppModeStore.current().pureLocalMode,
                installedCount = installedCount,
                savedRepoCount = savedRepoCount,
            )
        ) {
            return@LaunchedEffect
        }
        val checkResult = runCatching {
            app.gamanga.desktop.plugin.PluginManager.checkForUpdatesDetailed()
        }.getOrNull() ?: return@LaunchedEffect
        if (checkResult.failedRepos.isEmpty()) {
            repository.setPrefAsync(
                app.gamanga.desktop.plugin.PluginManager.PREF_LAST_PLUGIN_UPDATE_CHECK_AT,
                System.currentTimeMillis().toString(),
            )
        }
        if (!AppModeStore.current().pureLocalMode && checkResult.updates.isNotEmpty()) {
            pendingPluginUpdateBanner = checkResult.updates
        }
    }

    // 启动延迟静默检查更新：24 小时冷却 + ETag 条件请求，纯本地看书模式跳过。
    LaunchedEffect(onlineChecksEpoch) {
        kotlinx.coroutines.delay(3_500L)
        val (autoEnabled, lastCheckAt, cachedEtag, cachedLatest, ignored) =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val ignoredRaw = repository.getPref(UpdateChecker.PREF_IGNORED_VERSION)
                if (UpdateChecker.isIgnoredVersionStale(AppVersion.VERSION, ignoredRaw)) {
                    repository.setPrefAsync(UpdateChecker.PREF_IGNORED_VERSION, "")
                }
                listOf(
                    repository.getPref(UpdateChecker.PREF_AUTO_CHECK) ?: "1",
                    repository.getPref(UpdateChecker.PREF_LAST_CHECK_AT) ?: "0",
                    repository.getPref(UpdateChecker.PREF_LAST_ETAG).orEmpty(),
                    repository.getPref(UpdateChecker.PREF_LAST_LATEST_VERSION).orEmpty(),
                    if (UpdateChecker.isIgnoredVersionStale(AppVersion.VERSION, ignoredRaw)) "" else ignoredRaw.orEmpty(),
                )
            }
        val autoBool = autoEnabled != "0"
        val lastTs = lastCheckAt.toLongOrNull() ?: 0L
        if (!UpdateChecker.shouldAutoCheck(autoBool, AppModeStore.current().pureLocalMode, lastTs)) {
            return@LaunchedEffect
        }
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            UpdateChecker.checkLatestConditional(
                AppVersion.VERSION,
                cachedEtag = cachedEtag.ifBlank { null },
            )
        }
        if (AppModeStore.current().pureLocalMode) return@LaunchedEffect
        val resolved = UpdateChecker.resolveConditionalOutcome(
            outcome = result.outcome,
            currentVersion = AppVersion.VERSION,
            cachedLatestVersion = cachedLatest.ifBlank { null },
        )
        when (resolved) {
            is UpdateCheckOutcome.NotModified -> {
                repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, resolved.checkedAt.toString())
                result.etag?.let { repository.setPrefAsync(UpdateChecker.PREF_LAST_ETAG, it) }
            }
            is UpdateCheckOutcome.UpToDate -> {
                repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, resolved.checkedAt.toString())
                repository.setPrefAsync(UpdateChecker.PREF_LAST_LATEST_VERSION, resolved.latestVersion)
                result.etag?.let { repository.setPrefAsync(UpdateChecker.PREF_LAST_ETAG, it) }
            }
            is UpdateCheckOutcome.UpdateAvailable -> {
                repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, resolved.checkedAt.toString())
                repository.setPrefAsync(UpdateChecker.PREF_LAST_LATEST_VERSION, resolved.latestVersion)
                result.etag?.let { repository.setPrefAsync(UpdateChecker.PREF_LAST_ETAG, it) }
                pendingUpdateBanner = UpdateChecker.shouldNotifyUpdate(resolved, ignored.ifBlank { null })
            }
            is UpdateCheckOutcome.Failed -> Unit
        }
    }

    // 启动 5 秒后后台检查并清理超过 N 天的已读离线缓存（默认关闭，五重保护）。
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(5_000L)
        val cleanEnabled = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            repository.getPref(app.gamanga.desktop.data.AutoCleanReadDownloads.PREF_ENABLED) == "1"
        }
        if (cleanEnabled) {
            val activeIds = ReaderWindows.activeChapterLocalIds()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    app.gamanga.desktop.data.AutoCleanReadDownloads.runCleanup(
                        repository = repository,
                        downloadManager = AppGraph.downloadManager,
                        activeReaderChapterIds = activeIds,
                    )
                }
            }
        }
    }

    // 启动时保持静默，不主动探测线上源，仅在用户手动点击「健康自检」或单源「测试」时发起检测。

    /**
     * 书架章节刷新。
     *
     * 先把「看过的话数」读进内存（绿点要立刻显示，不能等网络），
     * 再按设置里的档位决定要不要在启动时自动刷一轮：
     * 手动 = 不刷（用户点书架标题旁的刷新图标）；每次开启 = 刷；
     * 每天 / 每七天 = 距上次成功刷新到期才刷；所有自动档均受10分钟尝试间隔保护。
     */
    LaunchedEffect(Unit) {
        repository.prewarmReadingStatsAsync()
        val due = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            app.gamanga.desktop.data.ChapterRefresh.initialize(repository)
            shouldRunOnlineBackgroundTasks(AppModeStore.current()) &&
                app.gamanga.desktop.data.ChapterRefresh.dueOnLaunch(repository)
        }
        if (due) {
            app.gamanga.desktop.core.suspendRunCatching {
                app.gamanga.desktop.data.ChapterRefresh.run(repository, "启动自动刷新")
            }
        }
    }

    CompositionLocalProvider(
        LocalFileDialogState provides fileDialogState,
        LocalCoverPreview provides { detailCoverPreview = it },
        LocalShelfDragDrop provides shelfDragController,
        app.gamanga.desktop.ui.detail.LocalOnMangaMigrated provides { newLocalId ->
            selected = NavItem.LIBRARY
            pendingBookshelfDetailId = newLocalId
        },
        app.gamanga.desktop.ui.detail.LocalBangumiSearch provides if (appMode.showRecommend) {
            { title ->
                recommendState.searchKeyword(title)
                selected = NavItem.RECOMMEND
            }
        } else {
            null
        },
    ) {
    Box(Modifier.fillMaxSize()) {
        AppShell(
            selected = selected,
            onSelect = { item ->
                // 重复点「浏览」= 点一级菜单 → 下发一次性收起详情命令；切离或回到「书架」时退出更新流
                if (item == NavItem.BROWSE && selected == NavItem.BROWSE) {
                    issueBrowseCommand { id -> BrowseNavCommand.CloseDetail(id) }
                }
                if (showUpdateFeed) {
                    closeUpdateFeed(restorePrevious = false)
                }
                navigateTo(item)
            },
            // 无边框窗口没有系统关闭按钮：右上角按钮在二级页（更新流，或开启二级页返回时的浏览/发现）改为返回来源页，否则关闭/缩托盘。
            closeReturnsHome = (selected == NavItem.LIBRARY && showUpdateFeed) ||
                (appMode.searchAsSecondaryPage && (selected == NavItem.BROWSE || selected == NavItem.DISCOVER)),
            onClose = {
                when {
                    selected == NavItem.LIBRARY && showUpdateFeed -> {
                        closeUpdateFeed(restorePrevious = true)
                    }
                    appMode.searchAsSecondaryPage &&
                        (selected == NavItem.BROWSE || selected == NavItem.DISCOVER) -> {
                        if (selected == NavItem.BROWSE) {
                            clearBrowseSearchSession()
                            pendingBrowseCommand = null
                        }
                        val backTarget = secondaryReturnStack.removeLastOrNull() ?: NavItem.LIBRARY
                        selected = sanitizeNavForMode(backTarget, appMode)
                    }
                    else -> onClose()
                }
            },
            localLibraryOpen = LocalLibraryWindows.isOpen,
            onOpenLocalLibrary = { LocalLibraryWindows.open() },
            appMode = appMode,
            topRightExtra = if (appMode.pureLocalMode) {
                {
                    TopHistoryDropdown(
                        repository = repository,
                        onOpenDetail = { entry ->
                            topHistoryDetail.open(
                                SourceManga(
                                    sourceId = entry.sourceMangaId,
                                    title = entry.title,
                                    coverUrl = entry.coverUrl,
                                ),
                                entry.source,
                            )
                        },
                    )
                }
            } else {
                {
                    TopUpdateFeedButton(
                        active = selected == NavItem.LIBRARY && showUpdateFeed,
                        hasUnreadUpdates = chapterUpdates.isNotEmpty(),
                        onClick = {
                            if (selected == NavItem.LIBRARY && showUpdateFeed) {
                                closeUpdateFeed(restorePrevious = true)
                            } else {
                                openUpdateFeed()
                            }
                        },
                    )
                }
            },
        ) {
            // 除书架外，其余页面统一在顶部让出拖拽带：
            // 它们都是 Column 结构（顶栏 + 列表），0~36dp 会被壳层拖拽带盖住，
            // 搜索框/标题按钮点不到。书架是沉浸式 Box（内容铺满），自己处理了。
            // 书架和浏览页都是**沉浸式**（页面铺到窗口顶，顶栏自己加 padding 让出拖拽带）；
            // 其余页面是普通列表，由这里统一让位。
            //
            // 实测搜索框差了约 11dp：根因就是**两套让位机制**——
            // 书架在 `TopBarOverlay` 内部 padding、浏览页在 GamangaApp 外层 padding，
            // 一旦某一层调整（比如取消白带那次），两者就错开。现在两边走同一套。
            // 推荐页也加入沉浸式——它的搜索栏改由自己让位（SearchBarTopInset），
            // 外层再让一次拖拽带就叠成两份，和浏览页 / 书架页永远差 20dp。
            val immersive = selected == NavItem.LIBRARY || selected == NavItem.FAVORITES ||
                selected == NavItem.BROWSE || selected == NavItem.DISCOVER ||
                selected == NavItem.RECOMMEND || selected == NavItem.LOCAL_LIBRARY
            val pageTop = if (immersive) 0.dp else app.gamanga.desktop.ui.shell.DragStripHeight
            Box(Modifier.fillMaxSize()) {
                // 主页（书架）常驻挂载：切到其他一级页再切回时保留滚动位置、筛选与已打开的漫画详情页
                Box(
                    Modifier
                        .fillMaxSize()
                        .layout { measurable, constraints ->
                            if (selected == NavItem.LIBRARY) {
                                val placeable = measurable.measure(constraints)
                                layout(placeable.width, placeable.height) {
                                    placeable.place(0, 0)
                                }
                            } else {
                                layout(0, 0) {}
                            }
                        },
                ) {
                    BookshelfScreen(
                        repository = repository,
                        active = selected == NavItem.LIBRARY,
                        onRead = openReader,
                        onOpenBrowser = { url, domain -> browserTarget = url to domain },
                        pendingOpenDetailId = pendingBookshelfDetailId,
                        onPendingOpenDetailConsumed = { pendingBookshelfDetailId = null },
                        onSeeAllHistory = if (appMode.pureLocalMode && app.gamanga.desktop.core.isDockItemHidden(NavItem.HISTORY, appMode)) null else {
                            { selected = NavItem.HISTORY }
                        },
                        onOpenRecommend = {
                            if (appMode.showRecommend) selected = NavItem.RECOMMEND
                        },
                        onSearch = { q ->
                            if (appMode.pureLocalMode) {
                                localSearchQuery = q.ifBlank { null }
                                selected = NavItem.LOCAL_LIBRARY
                            } else {
                                if (q.isNotBlank()) {
                                    issueBrowseCommand { id ->
                                        BrowseNavCommand.SearchKeyword(
                                            id = id,
                                            keyword = q,
                                            autoSubmit = false,
                                        )
                                    }
                                }
                                navigateTo(NavItem.BROWSE)
                            }
                        },
                        showShelfCategories = appMode.showShelfCategories,
                        showRecommend = appMode.showRecommend,
                        pureLocalMode = appMode.pureLocalMode,
                        showUpdateFeed = showUpdateFeed,
                        onShowUpdateFeedChange = { show ->
                            if (show) openUpdateFeed() else closeUpdateFeed(restorePrevious = true)
                        },
                        onOpenStats = { selected = NavItem.STATS },
                        onOpenLocalLibrary = {
                            if (appMode.pureLocalMode) selected = NavItem.LOCAL_LIBRARY
                            else LocalLibraryWindows.open()
                        },
                        onResume = { item ->
                            val localId = item.entry.id
                            if (openingResumeId == null) {
                                openingResumeId = localId
                                scope.launch {
                                    try {
                                        val (chapters, progress) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                            val ch = repository.sourceChaptersOf(localId)
                                            val pr = if (ch.isNotEmpty()) repository.progressOf(localId) else null
                                            ch to pr
                                        }
                                        if (chapters.isEmpty()) {
                                            val fallbackManga = SourceManga(
                                                sourceId = item.entry.sourceMangaId,
                                                title = item.entry.title,
                                                coverUrl = item.entry.coverUrl,
                                                author = item.entry.author,
                                            )
                                            if (appMode.pureLocalMode) {
                                                topHistoryDetail.open(fallbackManga, item.entry.source)
                                            } else {
                                                issueBrowseCommand { id ->
                                                    BrowseNavCommand.OpenDetail(
                                                        id = id,
                                                        source = item.entry.source,
                                                        manga = fallbackManga,
                                                    )
                                                }
                                                navigateTo(NavItem.BROWSE)
                                            }
                                        } else {
                                            val idx = progress?.let { pr ->
                                                chapters.indexOfFirst { "$localId#${it.id}" == pr.chapterId }
                                            } ?: -1
                                            openReader(
                                                ReaderTarget(
                                                    type = item.entry.source,
                                                    sourceMangaId = item.entry.sourceMangaId,
                                                    title = item.entry.title,
                                                    chapters = chapters,
                                                    startIndex = if (idx >= 0) idx else 0,
                                                    localMangaId = localId,
                                                    coverUrl = item.entry.coverUrl,
                                                )
                                            )
                                        }
                                    } finally {
                                        if (openingResumeId == localId) openingResumeId = null
                                    }
                                }
                            }
                        },
                    )
                }
                if (selected != NavItem.LIBRARY) {
                    androidx.compose.foundation.layout.Box(
                        Modifier.fillMaxSize().padding(top = pageTop)
                    ) {
                        when (selected) {
                            NavItem.RECOMMEND -> RecommendScreen(
                                state = recommendState,
                                onPick = { title ->
                                    if (appMode.pureLocalMode) {
                                        localSearchQuery = title
                                        selected = NavItem.LOCAL_LIBRARY
                                    } else {
                                        issueBrowseCommand { id ->
                                            BrowseNavCommand.SearchKeyword(
                                                id = id,
                                                keyword = title,
                                                autoSubmit = true,
                                            )
                                        }
                                        navigateTo(NavItem.BROWSE)
                                    }
                                },
                                onPreviewImage = { url, title -> recommendPreview = url to title },
                            )
                            NavItem.LIBRARY -> Unit
                            NavItem.FAVORITES -> app.gamanga.desktop.ui.library.FavoritesScreen(
                                repository = repository,
                                downloadManager = AppGraph.downloadManager,
                                onRead = openReader,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                                pureLocalMode = appMode.pureLocalMode,
                            )
                            NavItem.LOCAL_LIBRARY -> LocalLibraryScreen(
                                repository = repository,
                                downloadManager = AppGraph.downloadManager,
                                onRead = openReader,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                                onCloseWindow = { selected = NavItem.LIBRARY },
                                embedded = true,
                                initialQuery = localSearchQuery,
                                onInitialQueryConsumed = { localSearchQuery = null },
                            )
                            NavItem.BROWSE -> BrowseScreen(
                                repository = repository,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                                onRead = openReader,
                                navCommand = pendingBrowseCommand,
                                onNavCommandConsumed = { consumedId ->
                                    if (pendingBrowseCommand?.id == consumedId) {
                                        pendingBrowseCommand = null
                                    }
                                },
                                onOpenLocalLibrary = {
                                    if (appMode.pureLocalMode) selected = NavItem.LOCAL_LIBRARY
                                    else LocalLibraryWindows.open()
                                },
                                onOpenSourceSettings = {
                                    navigateToSettingsCategory(
                                        app.gamanga.desktop.ui.settings.SettingsCategory.PLUGIN_SOURCES,
                                    )
                                },
                                onOpenDiscoverSource = { sourceId ->
                                    pendingDiscoverSource = sourceId
                                    navigateTo(NavItem.DISCOVER)
                                },
                            )
                            NavItem.DISCOVER -> app.gamanga.desktop.ui.discover.DiscoverScreen(
                                repository = repository,
                                downloadManager = AppGraph.downloadManager,
                                onRead = openReader,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                                onJumpToBrowseSearch = { q, autoSubmit ->
                                    if (q.isNotBlank()) {
                                        issueBrowseCommand { id ->
                                            BrowseNavCommand.SearchKeyword(
                                                id = id,
                                                keyword = q,
                                                autoSubmit = autoSubmit,
                                            )
                                        }
                                    }
                                    navigateTo(NavItem.BROWSE)
                                },
                                onOpenSourceSettings = {
                                    navigateToSettingsCategory(
                                        app.gamanga.desktop.ui.settings.SettingsCategory.PLUGIN_SOURCES,
                                    )
                                },
                                targetSourceId = pendingDiscoverSource,
                                onTargetSourceConsumed = { pendingDiscoverSource = null },
                            )
                            NavItem.DOWNLOADS -> DownloadsScreen(
                                repository = repository,
                                onRead = openReader,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                                pureLocalMode = appMode.pureLocalMode,
                                onOpenLocalLibrary = {
                                    if (appMode.pureLocalMode) selected = NavItem.LOCAL_LIBRARY
                                    else LocalLibraryWindows.open()
                                },
                            )
                            NavItem.STATS -> app.gamanga.desktop.ui.stats.StatsScreen(
                                repository = repository,
                                downloadManager = AppGraph.downloadManager,
                                onRead = openReader,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                            )
                            NavItem.SETTINGS -> SettingsScreen(
                                repository = repository,
                                backupManager = AppGraph.backupManager,
                                onOpenPluginWebviewLogin = { url, domain, allowedCookieHosts, checkStatus, onComplete ->
                                    webviewLoginSession = WebviewLoginSession(
                                        url = url,
                                        domain = domain,
                                        allowedCookieHosts = allowedCookieHosts,
                                        checkStatus = checkStatus,
                                        onComplete = onComplete,
                                    )
                                },
                                externalCategoryNonce = settingsCategoryNavSeq,
                            )
                            NavItem.HISTORY -> HistoryScreen(
                                repository = repository,
                                onRead = openReader,
                                onOpenBrowser = { url, domain -> browserTarget = url to domain },
                                downloadManager = AppGraph.downloadManager,
                                pureLocalMode = appMode.pureLocalMode,
                            )
                        }
                    }
                }
            }
        }
        // 阅读器**不再是覆盖层**（实测）：它现在是独立窗口，
        // 由 `main()` 里的 `ReaderWindowLayer` 渲染，主界面可以同时开多个。
        // 内嵌浏览器覆盖层仍然留在主窗口里，阅读器里的「用浏览器查看」通过
        // `openReader` 传下去的回调把地址送回这里。
        DetailHost(
            state = topHistoryDetail,
            repository = repository,
            downloadManager = AppGraph.downloadManager,
            onRead = openReader,
            onOpenBrowser = { url, domain -> browserTarget = url to domain },
        )
        recommendPreview?.let { (imgUrl, imgTitle) ->
            app.gamanga.desktop.ui.recommend.RecommendImagePreview(
                url = imgUrl,
                title = imgTitle,
                onDismiss = { recommendPreview = null },
            )
        }
        detailCoverPreview?.let { req ->
            DetailCoverPreview(
                request = req,
                onDismiss = { detailCoverPreview = null },
            )
        }
        browserTarget?.let { (url, domain) ->
            // 把上次 ✕ 关闭时导出的登录态解析回 map，建浏览器前灌进 CEF——
            // 否则浏览器自己永远是空会话，用户每次都要重新登录（cache_path 之外的
            // 第二道保险，也覆盖"缓存被清但 prefs 还在"的情况）。
            val savedCookies = remember(domain) {
                repository.getPref(LibraryRepository.cookiePrefKey(domain))
                    ?.split(';')
                    ?.mapNotNull { part ->
                        val eq = part.indexOf('=')
                        // 值里可能还有 '='（base64 票据），只按第一个 '=' 切
                        if (eq <= 0) null else part.substring(0, eq).trim() to part.substring(eq + 1).trim()
                    }
                    ?.toMap()
                    ?: emptyMap()
            }
            EmbeddedBrowserOverlay(
                url = url,
                domain = domain,
                onClose = { browserTarget = null },
                initialCookies = savedCookies,
                onCookiesExported = { cookies ->
                    // 持久化供 M3/M4 原生适配器借会话（name=value; name=value）
                    repository.setPref(
                        LibraryRepository.cookiePrefKey(domain),
                        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    )
                }
            )
        }
        webviewLoginSession?.let { session ->
            EmbeddedBrowserOverlay(
                url = session.url,
                domain = session.domain,
                onClose = { webviewLoginSession = null },
                // CONSTRAINT: Plugin webview login cookies stay isolated inside the plugin jar, never written to global prefs.
                onCookiesExported = {},
                allowedLoginCookieHosts = session.allowedCookieHosts,
                onCheckLoginStatus = session.checkStatus,
                onLoginCompleted = session.onComplete,
            )
        }
        AppFileDialogHost(fileDialogState)
        if (pendingUpdateBanner != null || pendingPluginUpdateBanner.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = DockMetrics.floatingBottom),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (pendingPluginUpdateBanner.isNotEmpty()) {
                    val updateCount = pendingPluginUpdateBanner.size
                    FloatingUpdateBanner(
                        message = "发现 $updateCount 个社区脚本有更新",
                        primaryLabel = "前往更新",
                        closeContentDescription = "关闭脚本更新提醒",
                        onPrimaryClick = {
                            navigateToSettingsCategory(
                                app.gamanga.desktop.ui.settings.SettingsCategory.PLUGIN_SOURCES,
                            )
                            pendingPluginUpdateBanner = emptyMap()
                        },
                        onClose = { pendingPluginUpdateBanner = emptyMap() },
                    )
                }
                pendingUpdateBanner?.let { avail ->
                    FloatingUpdateBanner(
                        message = "发现新版本 v${avail.latestVersion}",
                        primaryLabel = "前往下载",
                        secondaryLabel = "忽略此版",
                        closeContentDescription = "关闭更新提醒",
                        onPrimaryClick = {
                            val opened = UpdateChecker.openReleasesPage(avail.releaseUrl)
                            if (opened.isFailure) {
                                scope.launch {
                                    snackbar.showSnackbar("无法打开浏览器，请手动访问 GitHub Release 页面")
                                }
                            }
                            pendingUpdateBanner = null
                        },
                        onSecondaryClick = {
                            repository.setPrefAsync(UpdateChecker.PREF_IGNORED_VERSION, avail.latestVersion)
                            pendingUpdateBanner = null
                        },
                        onClose = { pendingUpdateBanner = null },
                    )
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
        ShelfDragGhostOverlay(shelfDragController)
    }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
private fun FloatingUpdateBanner(
    message: String,
    primaryLabel: String,
    closeContentDescription: String,
    onPrimaryClick: () -> Unit,
    onClose: () -> Unit,
    secondaryLabel: String? = null,
    onSecondaryClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(Tokens.Radius.Capsule)
    Row(
        Modifier
            .shadow(
                Tokens.Elevation.Overlay,
                shape,
                clip = false,
                ambientColor = androidx.compose.ui.graphics.Color(0x18000000),
                spotColor = androidx.compose.ui.graphics.Color(0x28000000),
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            )
            .padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MixText(
            message,
            color = Tokens.Color.TextPrimary,
            fontSize = 13.sp,
            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
        )
        Box(
            Modifier
                .clip(shape)
                .background(Tokens.Color.Accent)
                .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press) { ev ->
                    if (ev.buttons.isPrimaryPressed && ev.changes.none { it.isConsumed }) {
                        ev.changes.forEach { it.consume() }
                        onPrimaryClick()
                    }
                }
                .padding(horizontal = 12.dp, vertical = 5.dp),
        ) {
            MixText(
                primaryLabel,
                color = Tokens.Color.OnAccent,
                fontSize = 12.sp,
                style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            )
        }
        if (secondaryLabel != null && onSecondaryClick != null) {
            MixText(
                secondaryLabel,
                color = Tokens.Color.TextSecondary,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press) { ev ->
                        if (ev.buttons.isPrimaryPressed && ev.changes.none { it.isConsumed }) {
                            ev.changes.forEach { it.consume() }
                            onSecondaryClick()
                        }
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }
        Box(
            Modifier
                .size(24.dp)
                .clip(shape)
                .onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press) { ev ->
                    if (ev.buttons.isPrimaryPressed && ev.changes.none { it.isConsumed }) {
                        ev.changes.forEach { it.consume() }
                        onClose()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                DockIcons.Close,
                contentDescription = closeContentDescription,
                tint = Tokens.Color.TextTertiary,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}
