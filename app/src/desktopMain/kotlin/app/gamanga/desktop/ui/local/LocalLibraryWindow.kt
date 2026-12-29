package app.gamanga.desktop.ui.local

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.theme.BindMotionPacingWindow
import app.gamanga.desktop.ui.theme.badgeCircleShadow
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softAnimatedDropShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import app.gamanga.desktop.ui.theme.windowBorderShadow
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import app.gamanga.desktop.brandPainter
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalAggregateStore
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.data.LocalLibraryWatcher
import app.gamanga.desktop.data.RemoteBrowseGenerationGuard
import app.gamanga.desktop.data.RemoteZhCatalogCache
import app.gamanga.desktop.data.ScanIgnoreRules
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.ZhSearch
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.model.shouldTriggerAutoLibraryScan
import app.gamanga.desktop.source.FolderImportMode
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.RemoteBrowsePage
import app.gamanga.desktop.source.LocalMangaSource
import app.gamanga.desktop.source.RemoteLibrary
import app.gamanga.desktop.source.SUPPORTED_ARCHIVE_EXTS
import app.gamanga.desktop.source.SmbConnectOutcome
import app.gamanga.desktop.source.SmbLibraryConnector
import app.gamanga.desktop.source.SmbSessionLease
import app.gamanga.desktop.source.SmbShareEntry
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.WebDavLibrarySource
import app.gamanga.desktop.source.WebDavLibraryStore
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.domainOf
import app.gamanga.desktop.source.formatLocalTitleDisplayName
import app.gamanga.desktop.source.naturalCompare
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.common.AppFileDialogHost
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.common.rememberAppFileDialogState
import app.gamanga.desktop.ui.detail.CoverPreviewRequest
import app.gamanga.desktop.ui.detail.DetailCoverPreview
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.DetailMetaCache
import app.gamanga.desktop.ui.detail.LocalCoverPreview
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.library.CoverPickerDialog
import app.gamanga.desktop.ui.reader.ReaderWindows
import app.gamanga.desktop.ui.recommend.primaryPress
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.MenuSeparator
import app.gamanga.desktop.ui.shell.RoundAction
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.WindowDragHandle
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.AppTheme
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Dimension
import java.awt.Frame
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.roundToInt

/**
 * 独立的「本地书库」二级窗口管理器。
 */
object LocalLibraryWindows {

    var isOpen by mutableStateOf(false)
        private set

    internal var lastAutoScanAtMs: Long = 0L

    private var windowRef: java.awt.Window? = null
    private var mainWindowRef: java.awt.Window? = null
    private var openReaderCallback: ((ReaderTarget, java.awt.Window?) -> Unit)? = null
    private var openBrowserCallback: ((String, String) -> Unit)? = null

    fun bindMainWindow(window: java.awt.Window?) {
        mainWindowRef = window
    }

    internal fun anchorWindow(): java.awt.Window? = mainWindowRef

    fun bindCallbacks(
        onOpenReader: (ReaderTarget, java.awt.Window?) -> Unit,
        onOpenBrowser: (String, String) -> Unit,
    ) {
        openReaderCallback = onOpenReader
        openBrowserCallback = onOpenBrowser
    }

    internal fun currentWindow(): java.awt.Window? = windowRef

    fun open() {
        if (isOpen && windowRef != null) {
            ReaderWindows.activateWindow(windowRef)
        } else {
            isOpen = true
        }
    }

    fun close() {
        isOpen = false
        windowRef = null
    }

    internal fun attachWindow(window: java.awt.Window) {
        windowRef = window
    }

    internal fun launchReader(target: ReaderTarget) {
        openReaderCallback?.invoke(target, windowRef)
    }

    internal fun launchBrowser(url: String, domain: String) {
        openBrowserCallback?.invoke(url, domain)
    }
}

internal fun shouldRetainSmbShareRoot(
    pickedFiles: List<File>,
    shareRootToRemember: String?,
): Boolean {
    if (shareRootToRemember.isNullOrBlank() || pickedFiles.isEmpty()) return false
    val expectedRoot = SmbLibraryConnector.extractSmbShareRoot(shareRootToRemember) ?: return false
    return pickedFiles.any { file ->
        val pickedRoot = runCatching {
            SmbLibraryConnector.extractSmbShareRoot(file.toPath().toAbsolutePath().normalize().toString())
        }.getOrNull()
        pickedRoot != null && pickedRoot.equals(expectedRoot, ignoreCase = true)
    }
}

internal fun computeAnchoredWindowPosition(
    anchorBounds: java.awt.Rectangle?,
    workArea: java.awt.Rectangle,
    windowWidth: Int,
    windowHeight: Int,
): Pair<Int, Int> {
    val rawX = if (anchorBounds != null && anchorBounds.width > 0 && anchorBounds.height > 0) {
        anchorBounds.x + (anchorBounds.width - windowWidth) / 2
    } else {
        workArea.x + (workArea.width - windowWidth) / 2
    }
    val rawY = if (anchorBounds != null && anchorBounds.width > 0 && anchorBounds.height > 0) {
        anchorBounds.y + (anchorBounds.height - windowHeight) / 2
    } else {
        workArea.y + (workArea.height - windowHeight) / 2
    }
    val maxX = (workArea.x + workArea.width - windowWidth).coerceAtLeast(workArea.x)
    val maxY = (workArea.y + workArea.height - windowHeight).coerceAtLeast(workArea.y)
    return rawX.coerceIn(workArea.x, maxX) to rawY.coerceIn(workArea.y, maxY)
}

private fun resolveAnchoredWindowPosition(
    anchor: java.awt.Window?,
    windowWidth: Int,
    windowHeight: Int,
): WindowPosition = runCatching {
    val validAnchor = anchor?.takeIf {
        it.isDisplayable && it.isVisible && it.width > 0 && it.height > 0 &&
            ((it as? Frame)?.extendedState?.and(Frame.ICONIFIED) ?: 0) == 0
    }
    val gc = validAnchor?.graphicsConfiguration
    val workArea = if (gc != null) {
        val screenBounds = gc.bounds
        val insets = java.awt.Toolkit.getDefaultToolkit().getScreenInsets(gc)
        java.awt.Rectangle(
            screenBounds.x + insets.left,
            screenBounds.y + insets.top,
            (screenBounds.width - insets.left - insets.right).coerceAtLeast(windowWidth),
            (screenBounds.height - insets.top - insets.bottom).coerceAtLeast(windowHeight),
        )
    } else {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
    }
    val (x, y) = computeAnchoredWindowPosition(
        anchorBounds = validAnchor?.bounds,
        workArea = workArea,
        windowWidth = windowWidth,
        windowHeight = windowHeight,
    )
    WindowPosition.Absolute(x.dp, y.dp)
}.getOrElse { WindowPosition(Alignment.Center) }

@Composable
fun LocalLibraryWindowLayer(repository: LibraryRepository) {
    if (!LocalLibraryWindows.isOpen) return
    val initialPosition = remember {
        resolveAnchoredWindowPosition(
            anchor = LocalLibraryWindows.anchorWindow(),
            windowWidth = 1080,
            windowHeight = 740,
        )
    }
    val state = rememberWindowState(
        width = 1080.dp,
        height = 740.dp,
        position = initialPosition,
    )
    Window(
        onCloseRequest = { LocalLibraryWindows.close() },
        state = state,
        visible = !BossKeyTray.hidden,
        title = "书库浏览器 · Gaaa漫画",
        undecorated = true,
        transparent = true,
        icon = brandPainter("brand/logo-mark-512.png"),
    ) {
        BindMotionPacingWindow(window)
        LaunchedEffect(window) {
            window.background = java.awt.Color(0, 0, 0, 0)
            window.minimumSize = Dimension(820, 560)
            LocalLibraryWindows.attachWindow(window)
            window.toFront()
            window.requestFocus()
        }
        // CONSTRAINT: 首帧仅挂载轻壳让 Win32 窗口与 D3D12 SwapChain 先落盘，次帧再挂载 LocalLibraryScreen，
        // 避免新窗建链与重页面首次组合叠加阻塞共享 AWT EDT、卡死主窗口按钮动画。
        var contentReady by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            withFrameNanos { }
            contentReady = true
        }
        val fileDialogState = rememberAppFileDialogState()
        var coverPreview by remember { mutableStateOf<CoverPreviewRequest?>(null) }
        CompositionLocalProvider(
            LocalComposeWindow provides window,
            LocalFileDialogState provides fileDialogState,
            LocalCoverPreview provides { coverPreview = it },
        ) {
            AppTheme {
                val shape = RoundedCornerShape(12.dp)
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(4.dp)
                        .windowBorderShadow(12.dp)
                        .clip(shape)
                        .background(Tokens.Color.BgBase)
                        .border(1.dp, Tokens.Color.BorderHairline, shape),
                ) {
                    if (contentReady) {
                        LocalLibraryScreen(
                            repository = repository,
                            downloadManager = AppGraph.downloadManager,
                            onRead = { LocalLibraryWindows.launchReader(it) },
                            onOpenBrowser = { u, d -> LocalLibraryWindows.launchBrowser(u, d) },
                            onCloseWindow = { LocalLibraryWindows.close() },
                        )
                    }
                    coverPreview?.let { req ->
                        DetailCoverPreview(
                            request = req,
                            onDismiss = { coverPreview = null },
                        )
                    }
                    AppFileDialogHost(fileDialogState)
                }
            }
        }
    }
}

private enum class LocalFilterTab(val label: String) {
    ALL("全部"),
    IN_SHELF("已在书架"),
    LOCAL_ONLY("仅本地"),
}

private enum class LocalSortOrder(val label: String) {
    ADDED_DESC("最近添加"),
    TITLE_ASC("按书名"),
    LAST_READ_DESC("最近阅读"),
}

private data class LocalCtxTarget(
    val item: LibraryRepository.LocalLibraryItem,
    val position: Offset,
    val sourceMissing: Boolean,
)

private sealed interface LibraryBrowserTab {
    data object All : LibraryBrowserTab
    data object Local : LibraryBrowserTab
    data object WebDav : LibraryBrowserTab
    data class SelfHosted(val source: SourceId) : LibraryBrowserTab
}

private data class AllViewRemoteGroup(
    val items: List<SourceManga> = emptyList(),
    val totalCount: Int? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

@Composable
internal fun LocalLibraryScreen(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (String, String) -> Unit,
    onCloseWindow: () -> Unit,
    embedded: Boolean = false,
    initialQuery: String? = null,
    onInitialQueryConsumed: () -> Unit = {},
) {
    val allItems by repository.localLibraryItems.collectAsState()
    val shelfItems by repository.libraryItems.collectAsState()
    val metaOverrides by repository.metaOverrides.collectAsState()
    val shelfKeySet = remember(shelfItems) {
        shelfItems.map { it.entry.source to it.entry.sourceMangaId }.toSet()
    }
    fun applyOverride(src: SourceId, manga: SourceManga): SourceManga {
        val ov = metaOverrides["${src.name.lowercase()}:${manga.sourceId}"] ?: return manga
        return manga.copy(
            title = ov.customTitle?.takeIf { it.isNotBlank() } ?: manga.title,
            author = ov.customAuthor?.takeIf { it.isNotBlank() } ?: manga.author,
            description = ov.customDescription?.takeIf { it.isNotBlank() } ?: manga.description,
            year = ov.customYear ?: manga.year,
        )
    }
    val sourceRev by SourceConfig.revision.collectAsState()
    val configuredSelfHosted = remember(sourceRev) {
        SourceConfig.SELF_HOSTED_TYPES.filter { SourceConfig.isConfigured(it) }
    }
    val webDavMounts by WebDavLibraryStore.mountsFlow.collectAsState()
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { WebDavLibraryStore.load(repository) }
    }
    val visibleWebDavMountIds = remember(webDavMounts) {
        webDavMounts.filter { it.isVisibleInLibrary }.mapTo(HashSet()) { it.id }
    }
    val fullSyncWebDavMountIds = remember(webDavMounts) {
        webDavMounts.filter { it.isFullSyncEnabled }.mapTo(HashSet()) { it.id }
    }
    val localOnlyItems = remember(allItems) {
        allItems.filterNot { WebDavLibrarySource.isWebDavMangaId(it.shelfItem.entry.sourceMangaId) }
    }
    val webDavItems = remember(allItems, visibleWebDavMountIds) {
        allItems.filter { item ->
            val mid = WebDavLibrarySource.mountIdOf(item.shelfItem.entry.sourceMangaId)
            mid != null && mid in visibleWebDavMountIds
        }
    }
    val hasExtraSources = configuredSelfHosted.isNotEmpty() || webDavMounts.isNotEmpty()
    var activeTab by remember {
        mutableStateOf<LibraryBrowserTab>(
            if (configuredSelfHosted.isNotEmpty() || WebDavLibraryStore.snapshot().isNotEmpty()) {
                LibraryBrowserTab.All
            } else {
                LibraryBrowserTab.Local
            },
        )
    }
    LaunchedEffect(configuredSelfHosted, webDavMounts) {
        val current = activeTab
        when {
            current is LibraryBrowserTab.SelfHosted && current.source !in configuredSelfHosted ->
                activeTab = LibraryBrowserTab.Local
            current == LibraryBrowserTab.WebDav && webDavMounts.isEmpty() ->
                activeTab = LibraryBrowserTab.Local
            current == LibraryBrowserTab.All && configuredSelfHosted.isEmpty() && webDavMounts.isEmpty() ->
                activeTab = LibraryBrowserTab.Local
        }
    }

    val window = LocalComposeWindow.current
    val fileDialog = LocalFileDialogState.current
    val scope = rememberCoroutineScope()
    val detail = rememberDetailHostState(repository, downloadManager)

    var filterTab by remember { mutableStateOf(LocalFilterTab.ALL) }
    var sortOrder by remember { mutableStateOf(LocalSortOrder.ADDED_DESC) }
    var query by remember { mutableStateOf("") }
    var lanSearchResults by remember { mutableStateOf<Map<SourceId, List<SourceManga>>>(emptyMap()) }
    var lanSearching by remember { mutableStateOf(false) }
    var draggingFiles by remember { mutableStateOf(false) }
    var multi by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    var ctxTarget by remember { mutableStateOf<LocalCtxTarget?>(null) }
    var remoteCtxTarget by remember { mutableStateOf<Triple<SourceId, SourceManga, Offset>?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    // 「全部」视图下的聚合状态
    var allViewQuery by remember { mutableStateOf("") }
    var allViewSubmittedQuery by remember { mutableStateOf("") }
    var allViewReloadTick by remember { mutableIntStateOf(0) }
    var allViewRemoteGroups by remember { mutableStateOf<Map<SourceId, AllViewRemoteGroup>>(emptyMap()) }

    // 远端自建书库（Komga / Kavita / OPDS）浏览状态
    var remoteLibraries by remember { mutableStateOf<List<RemoteLibrary>>(emptyList()) }
    var selectedRemoteLibId by remember { mutableStateOf<String?>(null) }
    var remoteQuery by remember { mutableStateOf("") }
    var remoteSubmittedQuery by remember { mutableStateOf("") }
    var remoteItems by remember { mutableStateOf<List<SourceManga>>(emptyList()) }
    var remotePage by remember { mutableIntStateOf(0) }
    var remoteHasMore by remember { mutableStateOf(false) }
    var remoteTotalCount by remember { mutableStateOf<Int?>(null) }
    var remoteLoading by remember { mutableStateOf(false) }
    var remoteLoadingMore by remember { mutableStateOf(false) }
    var remoteError by remember { mutableStateOf<String?>(null) }
    var remoteReloadTick by remember { mutableIntStateOf(0) }
    val remoteZhCache = remember { RemoteZhCatalogCache() }
    val remoteBrowseGuard = remember { RemoteBrowseGenerationGuard() }
    var remoteLoadMoreJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(sourceRev) {
        remoteZhCache.invalidate()
    }

    LaunchedEffect(initialQuery) {
        val incoming = initialQuery?.trim().orEmpty()
        if (incoming.isNotEmpty()) {
            query = incoming
            allViewQuery = incoming
            allViewSubmittedQuery = incoming
            remoteQuery = incoming
            remoteSubmittedQuery = incoming
            onInitialQueryConsumed()
        }
    }

    // 在「本地」标签下输入关键词时，若已配置局域网自建书库（Komga / Kavita / OPDS），同步分组检索局域网源
    LaunchedEffect(activeTab, query, configuredSelfHosted, sourceRev) {
        val kw = query.trim()
        if (activeTab != LibraryBrowserTab.Local || kw.isEmpty() || configuredSelfHosted.isEmpty()) {
            lanSearchResults = emptyMap()
            lanSearching = false
            return@LaunchedEffect
        }
        delay(250L)
        lanSearching = true
        try {
            val grouped = coroutineScope {
                configuredSelfHosted.map { src ->
                    async(Dispatchers.IO) {
                        val adapter = Sources.of(src)
                        val items = if (adapter != null) {
                            suspendRunCatching {
                                remoteZhCache.browseWithZhFallback(
                                    source = src,
                                    adapter = adapter,
                                    libraryId = null,
                                    keyword = kw,
                                    page = 0,
                                    pageSize = 12,
                                    applyOverride = { s, m -> applyOverride(s, m) },
                                ).items
                            }.getOrDefault(emptyList())
                        } else {
                            emptyList()
                        }
                        src to items
                    }
                }.awaitAll().filter { it.second.isNotEmpty() }.toMap(linkedMapOf())
            }
            lanSearchResults = grouped
        } finally {
            lanSearching = false
        }
    }

    // 「全部」视图：并发加载所有已配置局域网自建书库（按源分组，单源完成即增量刷新）
    LaunchedEffect(activeTab, allViewSubmittedQuery, allViewReloadTick, configuredSelfHosted, sourceRev) {
        if (activeTab != LibraryBrowserTab.All || configuredSelfHosted.isEmpty()) return@LaunchedEffect
        val kw = allViewSubmittedQuery.trim()
        allViewRemoteGroups = configuredSelfHosted.associateWith { src ->
            allViewRemoteGroups[src]?.copy(loading = true, error = null) ?: AllViewRemoteGroup(loading = true)
        }
        coroutineScope {
            for (src in configuredSelfHosted) {
                launch {
                    val result = suspendRunCatching {
                        withContext(Dispatchers.IO) {
                            if (allViewReloadTick > 0) {
                                remoteZhCache.invalidate(src)
                            }
                            val adapter = Sources.of(src)
                            val pageData = if (adapter != null) {
                                remoteZhCache.browseWithZhFallback(
                                    source = src,
                                    adapter = adapter,
                                    libraryId = null,
                                    keyword = kw,
                                    page = 0,
                                    pageSize = 24,
                                    applyOverride = { s, m -> applyOverride(s, m) },
                                )
                            } else {
                                RemoteBrowsePage(emptyList(), false, 0)
                            }
                            AllViewRemoteGroup(
                                items = pageData.items.distinctBy { it.sourceId },
                                totalCount = pageData.totalCount,
                                loading = false,
                                error = null,
                            )
                        }
                    }.getOrElse { err ->
                        AllViewRemoteGroup(
                            items = emptyList(),
                            totalCount = null,
                            loading = false,
                            error = err.message ?: err::class.simpleName ?: "读取失败",
                        )
                    }
                    allViewRemoteGroups = allViewRemoteGroups + (src to result)
                }
            }
        }
    }

    LaunchedEffect(activeTab, sourceRev) {
        val src = (activeTab as? LibraryBrowserTab.SelfHosted)?.source
        if (src == null) {
            remoteLibraries = emptyList()
            return@LaunchedEffect
        }
        remoteLibraries = withContext(Dispatchers.IO) {
            runCatching { Sources.of(src)?.remoteLibraries().orEmpty() }.getOrDefault(emptyList())
        }
    }

    LaunchedEffect(activeTab, selectedRemoteLibId, remoteSubmittedQuery, remoteReloadTick, sourceRev) {
        val src = (activeTab as? LibraryBrowserTab.SelfHosted)?.source
        remoteLoadMoreJob?.cancel()
        remoteLoadMoreJob = null
        if (src == null) {
            remoteBrowseGuard.invalidate(sourceRev)
            remoteLoading = false
            remoteLoadingMore = false
            return@LaunchedEffect
        }
        val libId = selectedRemoteLibId
        val kw = remoteSubmittedQuery
        val token = remoteBrowseGuard.beginFirstPage(
            source = src,
            libraryId = libId,
            keyword = kw,
            adapterGeneration = sourceRev,
        )
        remoteLoading = true
        remoteLoadingMore = false
        remoteError = null
        try {
            val pageData = withContext(Dispatchers.IO) {
                val adapter = Sources.of(src)
                if (adapter != null) {
                    remoteZhCache.browseWithZhFallback(
                        source = src,
                        adapter = adapter,
                        libraryId = libId,
                        keyword = kw,
                        page = 0,
                        pageSize = 36,
                        applyOverride = { s, m -> applyOverride(s, m) },
                    )
                } else {
                    RemoteBrowsePage(emptyList(), false, 0)
                }
            }
            // CONSTRAINT: 首屏提交结果、错误与 loading 清理均核对查询与源配置代际，防止旧请求覆盖新视图。
            if (remoteBrowseGuard.matches(token)) {
                remoteItems = pageData.items
                remotePage = 0
                remoteHasMore = pageData.hasMore
                remoteTotalCount = pageData.totalCount
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (remoteBrowseGuard.matches(token)) {
                remoteItems = emptyList()
                remoteHasMore = false
                remoteTotalCount = null
                remoteError = e.message ?: e::class.simpleName ?: "读取远端书库失败"
            }
        } finally {
            if (remoteBrowseGuard.matches(token)) {
                remoteLoading = false
            }
        }
    }

    fun loadMoreRemote() {
        val src = (activeTab as? LibraryBrowserTab.SelfHosted)?.source
        if (src == null || remoteLoading || remoteLoadingMore || !remoteHasMore) return
        val nextPage = remotePage + 1
        val libId = selectedRemoteLibId
        val kw = remoteSubmittedQuery
        val token = remoteBrowseGuard.captureForNextPage(
            source = src,
            libraryId = libId,
            keyword = kw,
            adapterGeneration = sourceRev,
        ) ?: return
        remoteLoadingMore = true
        remoteLoadMoreJob?.cancel()
        remoteLoadMoreJob = scope.launch {
            try {
                val pageData = withContext(Dispatchers.IO) {
                    val adapter = Sources.of(src)
                    if (adapter != null) {
                        remoteZhCache.browseWithZhFallback(
                            source = src,
                            adapter = adapter,
                            libraryId = libId,
                            keyword = kw,
                            page = nextPage,
                            pageSize = 36,
                            applyOverride = { s, m -> applyOverride(s, m) },
                        )
                    } else {
                        RemoteBrowsePage(emptyList(), false, null)
                    }
                }
                if (remoteBrowseGuard.matches(token)) {
                    val existingIds = remoteItems.mapTo(HashSet()) { it.sourceId }
                    remoteItems = remoteItems + pageData.items.filter { it.sourceId !in existingIds }
                    remotePage = nextPage
                    remoteHasMore = pageData.hasMore
                    remoteTotalCount = pageData.totalCount ?: remoteTotalCount
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (remoteBrowseGuard.matches(token)) {
                    notice = "加载更多失败：${e.message ?: "未知错误"}"
                }
            } finally {
                if (remoteBrowseGuard.matches(token)) {
                    remoteLoadingMore = false
                }
            }
        }
    }

    fun switchTab(target: LibraryBrowserTab) {
        if (target == activeTab) return
        remoteLoadMoreJob?.cancel()
        remoteLoadMoreJob = null
        remoteBrowseGuard.invalidate(sourceRev)
        activeTab = target
        multi = false
        picked = emptySet()
        ctxTarget = null
        remoteCtxTarget = null
        selectedRemoteLibId = null
        remoteQuery = ""
        remoteSubmittedQuery = ""
        remoteItems = emptyList()
        remotePage = 0
        remoteHasMore = false
        remoteTotalCount = null
        remoteLoading = false
        remoteLoadingMore = false
        remoteError = null
    }

    var coverPickerFor by remember { mutableStateOf<String?>(null) }
    var coverBusy by remember { mutableStateOf(false) }
    var coverError by remember { mutableStateOf<String?>(null) }
    var metaEditTarget by remember { mutableStateOf<Pair<SourceId, SourceManga>?>(null) }
    var pendingDeleteIds by remember { mutableStateOf<List<String>?>(null) }
    var deleteMoveToTrash by remember { mutableStateOf(false) }
    var trashEligibleCount by remember { mutableIntStateOf(0) }
    var missingSourceItem by remember { mutableStateOf<LibraryRepository.LocalLibraryItem?>(null) }
    var importMenuPos by remember { mutableStateOf<Offset?>(null) }
    var importButtonAnchor by remember { mutableStateOf(Offset(760f, 96f)) }
    var smbDialogOpen by remember { mutableStateOf(false) }
    var webDavDialogOpen by remember { mutableStateOf(false) }
    var aggregateTargets by remember { mutableStateOf<List<LibraryRepository.LocalLibraryItem>?>(null) }
    var ignoredDialogOpen by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var webDavSyncing by remember { mutableStateOf(false) }
    var refreshSeed by remember { mutableIntStateOf(0) }

    LaunchedEffect(pendingDeleteIds, allItems) {
        deleteMoveToTrash = false
        val currentById = allItems.associateBy { it.shelfItem.entry.id }
        val confirmedIds = pendingDeleteIds.orEmpty().filter { it in currentById }
        trashEligibleCount = if (confirmedIds.isEmpty()) {
            0
        } else {
            withContext(Dispatchers.IO) {
                confirmedIds.count { id ->
                    val entry = currentById[id]?.shelfItem?.entry
                    val srcPath = entry?.let { LocalMangaSource.decodePathId(it.sourceMangaId) }
                    LocalLibraryTransfer.canMoveOriginalToTrash(srcPath)
                }
            }
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(3400)
            notice = null
        }
    }

    val compiledQuery = remember(query) { ZhSearch.compile(query) }
    val activeShelfPool = if (activeTab == LibraryBrowserTab.WebDav) webDavItems else localOnlyItems
    val shownItems = remember(activeShelfPool, filterTab, sortOrder, compiledQuery) {
        val byTab = when (filterTab) {
            LocalFilterTab.ALL -> activeShelfPool
            LocalFilterTab.IN_SHELF -> activeShelfPool.filter { it.inShelf }
            LocalFilterTab.LOCAL_ONLY -> activeShelfPool.filterNot { it.inShelf }
        }
        val searched = if (compiledQuery.isEmpty) byTab else byTab.filter {
            compiledQuery.matches(it.shelfItem.entry.title, it.shelfItem.entry.author)
        }
        when (sortOrder) {
            LocalSortOrder.ADDED_DESC -> searched.sortedByDescending { it.addedAt }
            LocalSortOrder.TITLE_ASC -> searched.sortedWith { a, b ->
                naturalCompare(a.shelfItem.entry.title, b.shelfItem.entry.title)
            }
            LocalSortOrder.LAST_READ_DESC -> searched.sortedByDescending { it.shelfItem.lastReadAt }
        }
    }

    val inShelfCount = remember(localOnlyItems) { localOnlyItems.count { it.inShelf } }

    // 筛选或搜索变化后同步收缩多选选中集，避免对不可见项执行批量操作
    LaunchedEffect(shownItems) {
        val visibleIds = shownItems.mapTo(HashSet(shownItems.size)) { it.shelfItem.entry.id }
        val retained = retainVisibleLocalSelection(picked, visibleIds)
        if (retained.size != picked.size) picked = retained
    }

    fun importTargets(paths: List<Path>) {
        if (paths.isEmpty()) {
            notice = "未识别到可导入的漫画文件夹或 CBZ / ZIP 归档"
            return
        }
        scope.launch {
            var count = 0
            var lastTitle = ""
            withContext(Dispatchers.IO) {
                count = batchInspectAndImport(
                    targets = paths,
                    onImport = { manga, chapters ->
                        lastTitle = manga.title
                        repository.importToLocalLibrary(manga, chapters, addToShelf = false)
                    },
                )
            }
            notice = when (count) {
                0 -> "所选目录或压缩包内没有可用的漫画图片"
                1 -> "已加入书库浏览器：《$lastTitle》"
                else -> "已批量导入 $count 本漫画到书库浏览器"
            }
        }
    }

    // CONSTRAINT: 目录/压缩包目标发现（collectImportableTargetsAsync）必须在 IO 协程执行，
    // 禁止在文件选择或拖放回调里同步遍历文件系统阻塞 EDT。
    fun importFiles(
        files: List<File>,
        mode: FolderImportMode = FolderImportMode.AUTO_SMART,
    ) {
        if (files.isEmpty()) {
            notice = "未识别到可导入的漫画文件夹或 CBZ / ZIP 归档"
            return
        }
        scope.launch {
            val targets = collectImportableTargetsAsync(files, mode)
            importTargets(targets)
        }
    }

    fun pickFolder(
        mode: FolderImportMode = FolderImportMode.AUTO_SMART,
        initialDir: File? = null,
        titleOverride: String? = null,
        onFolderPicked: ((List<File>) -> Unit)? = null,
        onFolderDismissed: (() -> Unit)? = null,
    ) {
        val dialogTitle = titleOverride ?: when (mode) {
            FolderImportMode.SINGLE_MANGA -> "导入单部漫画文件夹"
            FolderImportMode.BATCH_COLLECTION -> "批量导入合集文件夹"
            FolderImportMode.AUTO_SMART -> "导入本地漫画文件夹"
        }
        val dialog = fileDialog
        if (dialog == null) {
            onFolderDismissed?.invoke()
            return
        }
        dialog.open(
            AppFileDialogRequest(
                mode = AppFileDialogMode.OPEN_DIRECTORY,
                title = dialogTitle,
                confirmText = "导入此文件夹",
                initialDir = initialDir,
                scopeKey = if (initialDir != null) "smb-import-dir" else "local-import-dir",
                onDismiss = {
                    onFolderDismissed?.invoke()
                },
                onPickFiles = { files ->
                    onFolderPicked?.invoke(files)
                    importFiles(files, mode)
                },
            )
        )
    }

    fun pickArchive() {
        fileDialog?.open(
            AppFileDialogRequest(
                mode = AppFileDialogMode.OPEN_FILE,
                title = "导入漫画压缩包 / 电子书",
                confirmText = "导入到书库浏览器",
                extensions = SUPPORTED_ARCHIVE_EXTS,
                scopeKey = "local-import-archive",
                onPickFiles = { files ->
                    importFiles(files, FolderImportMode.AUTO_SMART)
                },
            )
        )
    }

    fun refreshAllEntries() {
        if (refreshing) return
        refreshing = true
        scope.launch {
            try {
                ImageCache.clearFailedLocal()
                val report = withContext(Dispatchers.IO) {
                    LocalLibraryTransfer.scanRootIncrementally(repository)
                }
                LocalLibraryWindows.lastAutoScanAtMs = System.currentTimeMillis()
                refreshSeed++
                notice = when {
                    report.addedCount == 0 && report.updatedCount == 0 && report.missingCount == 0 && report.skippedUnreadyCount == 0 ->
                        "已是最新"
                    report.addedCount == 0 && report.updatedCount == 0 && report.missingCount == 0 && report.skippedUnreadyCount > 0 ->
                        "已跳过 ${report.skippedUnreadyCount} 个正在传输的文件，传输完成后自动刷新"
                    else -> buildString {
                        append("增量刷新完成：新增 ${report.addedCount} 本 · 变动更新 ${report.updatedCount} 本")
                        if (report.skippedUnreadyCount > 0) append(" · 跳过传输中 ${report.skippedUnreadyCount} 项")
                        if (report.missingCount > 0) append("（未找到源文件 ${report.missingCount} 本）")
                    }
                }
            } finally {
                refreshing = false
            }
        }
    }

    fun syncWebDavMounts() {
        if (webDavSyncing) return
        webDavSyncing = true
        scope.launch {
            try {
                val report = WebDavLibrarySource.syncEnabledMounts(repository, webDavMounts)
                refreshSeed++
                notice = when {
                    report.syncedMounts == 0 && report.failedMounts.isEmpty() ->
                        "未勾选任何 WebDAV 文件夹，请在「管理挂载」中勾选"
                    report.failedMounts.isNotEmpty() ->
                        "WebDAV 同步完成：已同步 ${report.importedCount} 部，${report.failedMounts.size} 个目录失败"
                    else ->
                        "WebDAV 同步完成：已同步 ${report.syncedMounts} 个目录，共 ${report.importedCount} 部漫画"
                }
            } finally {
                webDavSyncing = false
            }
        }
    }

    val watcherSync by LocalLibraryWatcher.lastSyncEvent.collectAsState()
    val initialWatcherSeq = remember { LocalLibraryWatcher.lastSyncEvent.value?.seq ?: 0L }
    LaunchedEffect(watcherSync?.seq) {
        val ev = watcherSync ?: return@LaunchedEffect
        if (ev.seq <= initialWatcherSeq) return@LaunchedEffect
        if (activeTab == LibraryBrowserTab.Local || activeTab == LibraryBrowserTab.All) {
            refreshSeed++
            if (ev.addedCount > 0 || ev.updatedCount > 0) {
                notice = buildString {
                    append("实时监听已同步：")
                    if (ev.addedCount > 0) append("新增 ${ev.addedCount} 本")
                    if (ev.addedCount > 0 && ev.updatedCount > 0) append(" · ")
                    if (ev.updatedCount > 0) append("更新 ${ev.updatedCount} 本")
                }
            }
        }
    }

    // 打开书库浏览器或切回本地视图时，延迟一帧后台执行轻量增量扫描（45s 冷却，无变化静默不打扰）
    LaunchedEffect(activeTab) {
        if (activeTab != LibraryBrowserTab.Local) return@LaunchedEffect
        delay(260L)
        val localRoot = LocalLibraryTransfer.localLibraryRoot(repository)
        val watcherCoversLocal = LocalLibraryWatcher.isLocalRootSettled(localRoot)
        if (watcherCoversLocal) {
            return@LaunchedEffect
        }
        val now = System.currentTimeMillis()
        if (!shouldTriggerAutoLibraryScan(LocalLibraryWindows.lastAutoScanAtMs, now, isScanning = refreshing)) {
            return@LaunchedEffect
        }
        refreshing = true
        try {
            val report = withContext(Dispatchers.IO) {
                LocalLibraryTransfer.scanRootIncrementally(
                    repository = repository,
                    lightweightAuto = true,
                    includeLocalRoot = !watcherCoversLocal,
                )
            }
            LocalLibraryWindows.lastAutoScanAtMs = System.currentTimeMillis()
            if (report.addedCount > 0 || report.updatedCount > 0) {
                refreshSeed++
                notice = buildString {
                    append("已自动同步书库：")
                    if (report.addedCount > 0) append("新增 ${report.addedCount} 本")
                    if (report.addedCount > 0 && report.updatedCount > 0) append(" · ")
                    if (report.updatedCount > 0) append("更新 ${report.updatedCount} 本")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // 自动扫描静默容错，不干扰用户浏览
        } finally {
            refreshing = false
        }
    }

    fun relocateItemPath(item: LibraryRepository.LocalLibraryItem, newPath: Path) {
        scope.launch {
            ImageCache.clearFailedLocal()
            val res = withContext(Dispatchers.IO) {
                repository.relocateLocalManga(item.shelfItem.entry.id, newPath)
            }
            if (res.isSuccess) refreshSeed++
            notice = res.fold(
                onSuccess = { "已重新定位《${item.shelfItem.entry.title}》，进度与设置已保留" },
                onFailure = { err -> "重新定位失败：${err.message ?: "路径无效"}" },
            )
        }
    }

    fun pickRelocateFolder(item: LibraryRepository.LocalLibraryItem) {
        fileDialog?.open(
            AppFileDialogRequest(
                mode = AppFileDialogMode.OPEN_DIRECTORY,
                title = "重新定位《${item.shelfItem.entry.title}》文件夹",
                confirmText = "选择此文件夹",
                scopeKey = "local-relocate-dir",
                onPickFiles = { files ->
                    files.firstOrNull()?.let { relocateItemPath(item, it.toPath()) }
                },
            )
        )
    }

    fun pickRelocateArchive(item: LibraryRepository.LocalLibraryItem) {
        fileDialog?.open(
            AppFileDialogRequest(
                mode = AppFileDialogMode.OPEN_FILE,
                title = "重新定位《${item.shelfItem.entry.title}》压缩包 / 电子书",
                confirmText = "选择此文件",
                extensions = SUPPORTED_ARCHIVE_EXTS,
                scopeKey = "local-relocate-archive",
                onPickFiles = { files ->
                    files.firstOrNull()?.let { relocateItemPath(item, it.toPath()) }
                },
            )
        )
    }

    fun rescanOne(item: LibraryRepository.LocalLibraryItem) {
        scope.launch {
            ImageCache.clearFailedLocal()
            val srcId = item.shelfItem.entry.sourceMangaId
            if (LocalAggregateStore.isAggregateSourceId(srcId)) {
                notice = "聚合漫画请拆分为单行本后再重新扫描"
                return@launch
            }
            val inspected = if (WebDavLibrarySource.isWebDavMangaId(srcId)) {
                withContext(Dispatchers.IO) {
                    suspendRunCatching {
                        val details = WebDavLibrarySource.loadDetails(srcId)
                        val m = details.manga ?: return@suspendRunCatching null
                        m to details.chapters
                    }.getOrNull()
                }
            } else {
                val path = LocalMangaSource.decodePathId(srcId)
                if (path != null) {
                    withContext(Dispatchers.IO) {
                        suspendRunCatching { LocalMangaSource.inspectPath(path) }.getOrNull()
                    }
                } else null
            }
            if (inspected == null || inspected.second.isEmpty()) {
                notice = "找不到源文件或目录内无可用图片"
            } else {
                withContext(Dispatchers.IO) {
                    repository.importToLocalLibrary(inspected.first, inspected.second, addToShelf = item.inShelf)
                }
                refreshSeed++
                notice = "已重新扫描《${inspected.first.title}》（${inspected.second.size} 话）"
            }
        }
    }

    var openingReaderItemId by remember { mutableStateOf<String?>(null) }

    fun openItemReader(item: LibraryRepository.LocalLibraryItem) {
        val localId = item.shelfItem.entry.id
        if (openingReaderItemId != null) return
        openingReaderItemId = localId
        scope.launch {
            try {
                val (chapters, progress) = withContext(Dispatchers.IO) {
                    val ch = repository.sourceChaptersOf(localId)
                    val pr = if (ch.isNotEmpty()) repository.progressOf(localId) else null
                    ch to pr
                }
                if (chapters.isEmpty()) {
                    detail.open(
                        SourceManga(
                            sourceId = item.shelfItem.entry.sourceMangaId,
                            title = item.shelfItem.entry.title,
                            coverUrl = item.shelfItem.entry.coverUrl,
                            author = item.shelfItem.entry.author,
                        ),
                        SourceId.LOCAL,
                    )
                    return@launch
                }
                val idx = progress?.let { pr ->
                    chapters.indexOfFirst { "$localId#${it.id}" == pr.chapterId }
                } ?: -1
                onRead(
                    ReaderTarget(
                        type = SourceId.LOCAL,
                        sourceMangaId = item.shelfItem.entry.sourceMangaId,
                        title = item.shelfItem.entry.title,
                        chapters = chapters,
                        startIndex = if (idx >= 0) idx else 0,
                        localMangaId = localId,
                        coverUrl = item.shelfItem.entry.coverUrl,
                    )
                )
            } finally {
                if (openingReaderItemId == localId) openingReaderItemId = null
            }
        }
    }

    fun openFileLocation(item: LibraryRepository.LocalLibraryItem) {
        val path = LocalMangaSource.decodePathId(item.shelfItem.entry.sourceMangaId)
        if (path == null) {
            notice = "本地文件或目录已不在原位置"
            return
        }
        scope.launch(Dispatchers.IO) {
            val exists = runCatching { Files.exists(path) }.getOrDefault(false)
            if (!exists) {
                withContext(Dispatchers.Main) { notice = "本地文件或目录已不在原位置" }
                return@launch
            }
            runCatching {
                val abs = path.toAbsolutePath().normalize().toString()
                if (Files.isRegularFile(path)) {
                    ProcessBuilder("explorer.exe", "/select,", abs).start()
                } else {
                    ProcessBuilder("explorer.exe", abs).start()
                }
            }
        }
    }

    suspend fun applyCoverBytes(id: String, bytes: ByteArray) {
        val saved = withContext(Dispatchers.IO) { CustomCoverStore.setFromBytes(id, bytes) }
        if (!saved) {
            coverError = "封面设置失败：文件不是可用的图片"
            return
        }
        coverPickerFor = null
        coverError = null
        notice = "已更新本地漫画封面"
    }

    fun applyCoverFromUrl(id: String, url: String) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            coverError = "链接需以 http:// 或 https:// 开头"
            return
        }
        coverBusy = true
        coverError = null
        scope.launch {
            try {
                val res = suspendRunCatching { withContext(Dispatchers.IO) { Http.getBytes(url) } }
                res.fold(
                    onSuccess = { bytes ->
                        if (bytes.isEmpty()) coverError = "该链接未返回图片数据"
                        else applyCoverBytes(id, bytes)
                    },
                    onFailure = { err ->
                        coverError = "下载失败：${err.message ?: "网络不可用"}"
                    },
                )
            } finally {
                coverBusy = false
            }
        }
    }

    // 注册窗口文件拖放监听（仅本地视图启用）
    RegisterFileDropTarget(
        enabled = activeTab == LibraryBrowserTab.Local && coverPickerFor == null && fileDialog?.current == null,
        onDragStateChange = { draggingFiles = it },
        onFilesDropped = { dropped ->
            importFiles(dropped)
        },
    )

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // 顶部窗体栏（嵌入式模式下顶部背景铺至窗口顶端，内容行让出壳层拖拽带避免源切换标签被遮挡）
            val topBarTopInset = if (embedded) app.gamanga.desktop.ui.shell.DragStripHeight else 0.dp
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Tokens.Color.BgElevatedSolid)
                    .padding(top = topBarTopInset)
                    .height(54.dp)
                    .padding(start = 24.dp, end = if (embedded) 96.dp else 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MixText(
                    text = "书库浏览器",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                )
                if (hasExtraSources) {
                    Spacer(Modifier.width(12.dp))
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Tokens.Color.BgBase)
                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        val tabs: List<LibraryBrowserTab> = buildList {
                            add(LibraryBrowserTab.All)
                            add(LibraryBrowserTab.Local)
                            if (webDavMounts.isNotEmpty()) add(LibraryBrowserTab.WebDav)
                            configuredSelfHosted.forEach { add(LibraryBrowserTab.SelfHosted(it)) }
                        }
                        tabs.forEach { tab ->
                            val active = tab == activeTab
                            val label = when (tab) {
                                LibraryBrowserTab.All -> "全部"
                                LibraryBrowserTab.Local -> "本地"
                                LibraryBrowserTab.WebDav -> "WebDAV"
                                is LibraryBrowserTab.SelfHosted -> sourceNameOf(tab.source)
                            }
                            val srcInteraction = remember(tab) { MutableInteractionSource() }
                            val srcHovered by srcInteraction.collectIsHoveredAsState()
                            val bgState = rememberPacedColorState(
                                targetValue = when {
                                    active -> Tokens.Color.Accent
                                    srcHovered -> Tokens.Color.HoverNeutral
                                    else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
                                },
                                durationMs = Tokens.Motion.HoverMs,
                                reduced = LocalReduceMotion.current,
                            )
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .drawBehind { drawRect(bgState.value) }
                                    .hoverable(srcInteraction)
                                    .clickable(interactionSource = srcInteraction, indication = null) {
                                        switchTab(tab)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                MixText(
                                    text = label,
                                    style = Tokens.Type.Caption.toTextStyle().copy(
                                        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                                    ),
                                    color = when {
                                        active -> Tokens.Color.OnAccent
                                        srcHovered -> Tokens.Color.TextPrimary
                                        else -> Tokens.Color.TextSecondary
                                    },
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.width(10.dp))
                val compiledAllViewQuery = remember(allViewQuery) { ZhSearch.compile(allViewQuery) }
                val headerSummary = when (activeTab) {
                    LibraryBrowserTab.All -> {
                        val localCount = if (compiledAllViewQuery.isEmpty) localOnlyItems.size else localOnlyItems.count {
                            compiledAllViewQuery.matches(it.shelfItem.entry.title, it.shelfItem.entry.author)
                        }
                        val webDavCount = if (compiledAllViewQuery.isEmpty) webDavItems.size else webDavItems.count {
                            compiledAllViewQuery.matches(it.shelfItem.entry.title, it.shelfItem.entry.author)
                        }
                        val anyLoading = allViewRemoteGroups.values.any { it.loading }
                        val remoteTotal = configuredSelfHosted.sumOf { src ->
                            val g = allViewRemoteGroups[src]
                            g?.totalCount ?: g?.items?.size ?: 0
                        }
                        buildString {
                            append("本地 $localCount 本")
                            if (webDavMounts.isNotEmpty()) append(" · WebDAV $webDavCount 本")
                            if (configuredSelfHosted.isNotEmpty()) {
                                if (anyLoading && remoteTotal == 0) append(" · 局域网加载中…")
                                else append(" · 局域网 $remoteTotal 部")
                            }
                        }
                    }
                    LibraryBrowserTab.Local -> "${localOnlyItems.size} 本 · 已入书架 $inShelfCount 本"
                    LibraryBrowserTab.WebDav -> "${webDavItems.size} 本 · 已挂入 ${visibleWebDavMountIds.size}/${webDavMounts.size} 个目录"
                    is LibraryBrowserTab.SelfHosted -> when {
                        remoteLoading && remoteItems.isEmpty() -> "加载中…"
                        remoteTotalCount != null -> "已载入 ${remoteItems.size} / $remoteTotalCount 部"
                        else -> "${remoteItems.size} 部"
                    }
                }
                MixText(
                    text = headerSummary,
                    style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                    color = Tokens.Color.TextTertiary,
                )
                if (embedded) {
                    Spacer(Modifier.weight(1f))
                } else {
                    WindowDragHandle(
                        modifier = Modifier.weight(1f).height(54.dp),
                        height = 54.dp,
                        onDoubleClick = {
                            val frame = window as? Frame ?: return@WindowDragHandle
                            val maximized = (frame.extendedState and Frame.MAXIMIZED_BOTH) == Frame.MAXIMIZED_BOTH
                            frame.extendedState = if (maximized) {
                                frame.extendedState and Frame.MAXIMIZED_BOTH.inv()
                            } else {
                                frame.extendedState or Frame.MAXIMIZED_BOTH
                            }
                        },
                    )
                    WindowCloseButton(onClick = onCloseWindow)
                }
            }
            HorizontalDivider(color = Tokens.Color.BorderHairline)

            if (activeTab == LibraryBrowserTab.All) {
                // 「全部」聚合视图：本地源 + WebDAV + 局域网源按源分区展示
                val compiledAllViewQuery = remember(allViewQuery) { ZhSearch.compile(allViewQuery) }
                val allViewLocalItems = remember(localOnlyItems, compiledAllViewQuery, sortOrder) {
                    val searched = if (compiledAllViewQuery.isEmpty) localOnlyItems else localOnlyItems.filter {
                        compiledAllViewQuery.matches(it.shelfItem.entry.title, it.shelfItem.entry.author)
                    }
                    when (sortOrder) {
                        LocalSortOrder.ADDED_DESC -> searched.sortedByDescending { it.addedAt }
                        LocalSortOrder.TITLE_ASC -> searched.sortedWith { a, b ->
                            naturalCompare(a.shelfItem.entry.title, b.shelfItem.entry.title)
                        }
                        LocalSortOrder.LAST_READ_DESC -> searched.sortedByDescending { it.shelfItem.lastReadAt }
                    }
                }
                val allViewWebDavItems = remember(webDavItems, compiledAllViewQuery, sortOrder) {
                    val searched = if (compiledAllViewQuery.isEmpty) webDavItems else webDavItems.filter {
                        compiledAllViewQuery.matches(it.shelfItem.entry.title, it.shelfItem.entry.author)
                    }
                    when (sortOrder) {
                        LocalSortOrder.ADDED_DESC -> searched.sortedByDescending { it.addedAt }
                        LocalSortOrder.TITLE_ASC -> searched.sortedWith { a, b ->
                            naturalCompare(a.shelfItem.entry.title, b.shelfItem.entry.title)
                        }
                        LocalSortOrder.LAST_READ_DESC -> searched.sortedByDescending { it.shelfItem.lastReadAt }
                    }
                }
                val anyAllLoading = allViewRemoteGroups.values.any { it.loading }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier
                            .weight(1f)
                            .height(34.dp)
                            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                            .background(Tokens.Color.BgElevatedSolid)
                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(DockIcons.Browse, null, tint = Tokens.Color.TextTertiary, modifier = Modifier.size(14.dp))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (allViewQuery.isEmpty()) {
                                MixText(
                                    "搜索全部本地与局域网书库（按回车检索局域网）…",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                )
                            }
                            BasicTextField(
                                value = allViewQuery,
                                onValueChange = { allViewQuery = it },
                                singleLine = true,
                                textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                                cursorBrush = SolidColor(Tokens.Color.Indicator),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = {
                                    allViewSubmittedQuery = allViewQuery.trim()
                                }),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (allViewQuery.isNotEmpty() || allViewSubmittedQuery.isNotEmpty()) {
                            MixText(
                                text = "清空",
                                style = Tokens.Type.Micro.toTextStyle(),
                                color = Tokens.Color.AccentText,
                                modifier = Modifier.clickable {
                                    allViewQuery = ""
                                    allViewSubmittedQuery = ""
                                },
                            )
                        }
                    }
                    ToolbarPillButton(
                        icon = DockIcons.Search,
                        text = "搜索",
                        primary = true,
                        onClick = { allViewSubmittedQuery = allViewQuery.trim() },
                    )
                    ToolbarPillButton(
                        icon = DockIcons.Refresh,
                        text = if (refreshing || anyAllLoading) "刷新中…" else "刷新",
                        enabled = !refreshing && !anyAllLoading,
                        onClick = {
                            refreshAllEntries()
                            allViewReloadTick++
                        },
                    )
                }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val available = maxWidth - 64.dp
                    val columns = Tokens.Grid.columnsFor(available).coerceAtLeast(4)
                    val gridState = rememberLazyGridState()
                    val bottomInset = if (embedded) app.gamanga.desktop.ui.shell.DockReservedHeight + 16.dp else 32.dp
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        state = gridState,
                        contentPadding = PaddingValues(
                            start = 32.dp,
                            end = 40.dp,
                            top = 4.dp,
                            bottom = bottomInset,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
                        verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        // 分区 1：本地源
                        item(span = { GridItemSpan(maxLineSpan) }, key = "all_hdr_local") {
                            Row(
                                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                MixText(
                                    text = "本地源",
                                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                                    color = Tokens.Color.TextPrimary,
                                )
                                MixText(
                                    text = "${allViewLocalItems.size} 部",
                                    style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                                    color = Tokens.Color.TextTertiary,
                                )
                                Spacer(Modifier.weight(1f))
                                TextAction(
                                    text = "进入本地源 →",
                                    idleColor = Tokens.Color.AccentText,
                                    onClick = { switchTab(LibraryBrowserTab.Local) },
                                )
                            }
                        }
                        if (allViewLocalItems.isEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "all_empty_local") {
                                MixText(
                                    text = if (allViewQuery.isBlank()) "暂无本地漫画" else "本地源没有匹配作品",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                    modifier = Modifier.padding(vertical = 8.dp),
                                )
                            }
                        } else {
                            items(allViewLocalItems, key = { "all_local:${it.shelfItem.entry.id}" }) { item ->
                                LocalLibraryCard(
                                    item = item,
                                    multi = false,
                                    picked = false,
                                    refreshSeed = refreshSeed,
                                    onClick = {
                                        scope.launch {
                                            val srcId = item.shelfItem.entry.sourceMangaId
                                            if (WebDavLibrarySource.isWebDavMangaId(srcId) ||
                                                LocalAggregateStore.isAggregateSourceId(srcId)
                                            ) {
                                                detail.open(
                                                    SourceManga(
                                                        sourceId = srcId,
                                                        title = item.shelfItem.entry.title,
                                                        coverUrl = item.shelfItem.entry.coverUrl,
                                                        author = item.shelfItem.entry.author,
                                                    ),
                                                    SourceId.LOCAL,
                                                )
                                                return@launch
                                            }
                                            val srcPath = LocalMangaSource.decodePathId(srcId)
                                            val exists = if (srcPath != null) {
                                                withContext(Dispatchers.IO) { Files.exists(srcPath) }
                                            } else false
                                            if (!exists) {
                                                missingSourceItem = item
                                            } else {
                                                detail.open(
                                                    SourceManga(
                                                        sourceId = srcId,
                                                        title = item.shelfItem.entry.title,
                                                        coverUrl = item.shelfItem.entry.coverUrl,
                                                        author = item.shelfItem.entry.author,
                                                    ),
                                                    SourceId.LOCAL,
                                                )
                                            }
                                        }
                                    },
                                    onContextMenu = { pos, missing ->
                                        ctxTarget = LocalCtxTarget(item, pos, missing)
                                    },
                                )
                            }
                        }

                        if (webDavMounts.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }, key = "all_hdr_webdav") {
                                Row(
                                    Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MixText(
                                        text = "WebDAV",
                                        style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                                        color = Tokens.Color.TextPrimary,
                                    )
                                    MixText(
                                        text = "${allViewWebDavItems.size} 部 · ${visibleWebDavMountIds.size}/${webDavMounts.size} 个目录",
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                                        color = Tokens.Color.TextTertiary,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    TextAction(
                                        text = "进入 WebDAV →",
                                        idleColor = Tokens.Color.AccentText,
                                        onClick = { switchTab(LibraryBrowserTab.WebDav) },
                                    )
                                }
                            }
                            if (allViewWebDavItems.isEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }, key = "all_empty_webdav") {
                                    MixText(
                                        text = if (allViewQuery.isBlank()) "暂无已同步的 WebDAV 漫画" else "WebDAV 书库没有匹配作品",
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        color = Tokens.Color.TextTertiary,
                                        modifier = Modifier.padding(vertical = 8.dp),
                                    )
                                }
                            } else {
                                items(allViewWebDavItems, key = { "all_webdav:${it.shelfItem.entry.id}" }) { item ->
                                    LocalLibraryCard(
                                        item = item,
                                        multi = false,
                                        picked = false,
                                        refreshSeed = refreshSeed,
                                        onClick = {
                                            detail.open(
                                                SourceManga(
                                                    sourceId = item.shelfItem.entry.sourceMangaId,
                                                    title = item.shelfItem.entry.title,
                                                    coverUrl = item.shelfItem.entry.coverUrl,
                                                    author = item.shelfItem.entry.author,
                                                ),
                                                SourceId.LOCAL,
                                            )
                                        },
                                        onContextMenu = { pos, missing ->
                                            ctxTarget = LocalCtxTarget(item, pos, missing)
                                        },
                                    )
                                }
                            }
                        }

                        // 分区 2..N：每个已配置的局域网自建书库源
                        configuredSelfHosted.forEach { src ->
                            val group = allViewRemoteGroups[src] ?: AllViewRemoteGroup(loading = true)
                            item(span = { GridItemSpan(maxLineSpan) }, key = "all_hdr_${src.name}") {
                                Row(
                                    Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MixText(
                                        text = sourceNameOf(src),
                                        style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                                        color = Tokens.Color.TextPrimary,
                                    )
                                    val countText = when {
                                        group.loading && group.items.isEmpty() -> "加载中…"
                                        group.error != null -> "连接异常"
                                        group.totalCount != null && group.totalCount > group.items.size ->
                                            "显示 ${group.items.size} / ${group.totalCount} 部"
                                        else -> "${group.items.size} 部"
                                    }
                                    MixText(
                                        text = countText,
                                        style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                                        color = if (group.error != null) Tokens.Color.Danger else Tokens.Color.TextTertiary,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    TextAction(
                                        text = "查看全部 →",
                                        idleColor = Tokens.Color.AccentText,
                                        onClick = { switchTab(LibraryBrowserTab.SelfHosted(src)) },
                                    )
                                }
                            }
                            when {
                                group.loading && group.items.isEmpty() -> {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "all_loading_${src.name}") {
                                        Row(
                                            Modifier.padding(vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SmoothLoadingArc(
                                                size = 16.dp,
                                                strokeWidth = 2.dp,
                                                color = Tokens.Color.Indicator,
                                            )
                                            MixText(
                                                text = "正在读取 ${sourceNameOf(src)}…",
                                                style = Tokens.Type.Caption.toTextStyle(),
                                                color = Tokens.Color.TextTertiary,
                                            )
                                        }
                                    }
                                }
                                group.error != null && group.items.isEmpty() -> {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "all_err_${src.name}") {
                                        MixText(
                                            text = "读取失败：${group.error}",
                                            style = Tokens.Type.Caption.toTextStyle(),
                                            color = Tokens.Color.Danger,
                                            modifier = Modifier.padding(vertical = 8.dp),
                                        )
                                    }
                                }
                                group.items.isEmpty() -> {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "all_empty_${src.name}") {
                                        MixText(
                                            text = if (allViewSubmittedQuery.isBlank()) "暂无作品" else "没有匹配作品",
                                            style = Tokens.Type.Caption.toTextStyle(),
                                            color = Tokens.Color.TextTertiary,
                                            modifier = Modifier.padding(vertical = 8.dp),
                                        )
                                    }
                                }
                                else -> {
                                    items(group.items, key = { "all_${src.name}:${it.sourceId}" }) { manga ->
                                        val displayManga = applyOverride(src, manga)
                                        val inShelf = (src to displayManga.sourceId) in shelfKeySet
                                        RemoteLibraryCard(
                                            source = src,
                                            manga = displayManga,
                                            inShelf = inShelf,
                                            onClick = { detail.open(displayManga, src) },
                                            onContextMenu = { pos -> remoteCtxTarget = Triple(src, displayManga, pos) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(gridState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(8.dp).padding(end = 4.dp),
                    )
                }
            } else if (activeTab == LibraryBrowserTab.Local || activeTab == LibraryBrowserTab.WebDav) {
            val isWebDavTab = activeTab == LibraryBrowserTab.WebDav
            // 二级控制条：筛选 + 搜索 + 排序 + 导入/WebDAV 管理操作
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 32.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Tokens.Color.BgElevatedSolid)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    LocalFilterTab.entries.forEach { tab ->
                        val active = tab == filterTab
                        val tabInteraction = remember { MutableInteractionSource() }
                        val tabHovered by tabInteraction.collectIsHoveredAsState()
                        val bgState = rememberPacedColorState(
                            targetValue = when {
                                active -> Tokens.Color.Accent
                                tabHovered -> Tokens.Color.HoverNeutral
                                else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
                            },
                            durationMs = Tokens.Motion.HoverMs,
                            reduced = LocalReduceMotion.current,
                        )
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .drawBehind { drawRect(bgState.value) }
                                .hoverable(tabInteraction)
                                .clickable(interactionSource = tabInteraction, indication = null) { filterTab = tab }
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                        ) {
                            val tabLabel = if (isWebDavTab && tab == LocalFilterTab.LOCAL_ONLY) "未入书架" else tab.label
                            MixText(
                                text = tabLabel,
                                style = Tokens.Type.Caption.toTextStyle().copy(
                                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                                ),
                                color = when {
                                    active -> Tokens.Color.OnAccent
                                    tabHovered -> Tokens.Color.TextPrimary
                                    else -> Tokens.Color.TextSecondary
                                },
                            )
                        }
                    }
                }

                // 紧凑搜索框
                Row(
                    Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.BgElevatedSolid)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(DockIcons.Browse, null, tint = Tokens.Color.TextTertiary, modifier = Modifier.size(14.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            MixText(
                                if (isWebDavTab) "搜索 WebDAV 书库（书名 / 作者）…" else "搜索书库浏览器（书名 / 作者）…",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                            cursorBrush = SolidColor(Tokens.Color.Indicator),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (query.isNotEmpty()) {
                        MixText(
                            text = "清空",
                            style = Tokens.Type.Micro.toTextStyle(),
                            color = Tokens.Color.AccentText,
                            modifier = Modifier.clickable { query = "" },
                        )
                    }
                }

                ToolbarPillButton(
                    icon = null,
                    text = "排序：${sortOrder.label}",
                    onClick = {
                        val all = LocalSortOrder.entries
                        sortOrder = all[(all.indexOf(sortOrder) + 1) % all.size]
                    },
                )
                if (isWebDavTab) {
                    ToolbarPillButton(
                        icon = DockIcons.Globe,
                        text = "管理挂载（${visibleWebDavMountIds.size}/${webDavMounts.size}）",
                        onClick = { webDavDialogOpen = true },
                    )
                    ToolbarPillButton(
                        icon = DockIcons.Refresh,
                        text = if (webDavSyncing) "同步中…" else "同步目录",
                        enabled = !webDavSyncing && fullSyncWebDavMountIds.isNotEmpty(),
                        onClick = ::syncWebDavMounts,
                    )
                } else {
                    ToolbarPillButton(
                        icon = DockIcons.FolderPlus,
                        text = "导入 ▾",
                        primary = true,
                        modifier = Modifier.onGloballyPositioned { coords ->
                            val p = coords.localToWindow(Offset(0f, coords.size.height.toFloat() + 6f))
                            importButtonAnchor = p
                        },
                        onClick = { importMenuPos = importButtonAnchor },
                    )
                    ToolbarPillButton(
                        icon = DockIcons.Refresh,
                        text = if (refreshing) "刷新中…" else "刷新",
                        enabled = !refreshing,
                        onClick = ::refreshAllEntries,
                    )
                }
            }

            // 内容列表
            Box(Modifier.fillMaxSize()) {
                when {
                    isWebDavTab && webDavItems.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                MixText(
                                    text = when {
                                        fullSyncWebDavMountIds.isNotEmpty() ->
                                            "已全量勾选 ${fullSyncWebDavMountIds.size} 个 WebDAV 文件夹，点击同步即可汇总展示"
                                        visibleWebDavMountIds.isNotEmpty() ->
                                            "可在「管理挂载」中继续浏览导入单部漫画，或勾选目录全量同步"
                                        else ->
                                            "尚未将 WebDAV 文件夹并入书库，可全量勾选或浏览导入单部漫画"
                                    },
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.TextSecondary,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    ToolbarPillButton(
                                        icon = DockIcons.Globe,
                                        text = "管理 WebDAV 挂载",
                                        onClick = { webDavDialogOpen = true },
                                    )
                                    if (fullSyncWebDavMountIds.isNotEmpty()) {
                                        ToolbarPillButton(
                                            icon = DockIcons.Refresh,
                                            text = if (webDavSyncing) "同步中…" else "同步已勾选目录",
                                            primary = true,
                                            enabled = !webDavSyncing,
                                            onClick = ::syncWebDavMounts,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    !isWebDavTab && localOnlyItems.isEmpty() -> {
                        LocalLibraryEmptyDropZone(
                            onOpenImportMenu = { importMenuPos = importButtonAnchor },
                            onOpenSmb = { smbDialogOpen = true },
                            onOpenWebDav = { webDavDialogOpen = true },
                        )
                    }
                    shownItems.isEmpty() && lanSearchResults.isEmpty() && !lanSearching -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            MixText(
                                text = if (isWebDavTab) {
                                    "当前筛选下没有匹配的 WebDAV 漫画"
                                } else {
                                    "当前筛选下没有匹配的本地或局域网漫画"
                                },
                                style = Tokens.Type.Body.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                    }
                    else -> {
                        val bottomInset = when {
                            multi -> 104.dp
                            embedded -> app.gamanga.desktop.ui.shell.DockReservedHeight + 16.dp
                            else -> 32.dp
                        }
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val available = maxWidth - 64.dp
                            val columns = Tokens.Grid.columnsFor(available).coerceAtLeast(4)
                            val gridState = rememberLazyGridState()
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(columns),
                                state = gridState,
                                contentPadding = PaddingValues(
                                    start = 32.dp,
                                    end = 40.dp,
                                    top = 4.dp,
                                    bottom = bottomInset,
                                ),
                                horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
                                verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV),
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                if (query.isNotBlank() && (lanSearchResults.isNotEmpty() || lanSearching)) {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_local_group") {
                                        MixText(
                                            text = "本地源（${shownItems.size}）",
                                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                                            color = Tokens.Color.TextSecondary,
                                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                                        )
                                    }
                                }
                                items(shownItems, key = { it.shelfItem.entry.id }) { item ->
                                    val entryId = item.shelfItem.entry.id
                                    LocalLibraryCard(
                                        item = item,
                                        multi = multi,
                                        picked = entryId in picked,
                                        refreshSeed = refreshSeed,
                                        onClick = {
                                            if (multi) {
                                                picked = if (entryId in picked) picked - entryId else picked + entryId
                                            } else {
                                                scope.launch {
                                                    val srcId = item.shelfItem.entry.sourceMangaId
                                                    if (WebDavLibrarySource.isWebDavMangaId(srcId) ||
                                                        LocalAggregateStore.isAggregateSourceId(srcId)
                                                    ) {
                                                        detail.open(
                                                            SourceManga(
                                                                sourceId = srcId,
                                                                title = item.shelfItem.entry.title,
                                                                coverUrl = item.shelfItem.entry.coverUrl,
                                                                author = item.shelfItem.entry.author,
                                                            ),
                                                            SourceId.LOCAL,
                                                        )
                                                        return@launch
                                                    }
                                                    val srcPath = LocalMangaSource.decodePathId(srcId)
                                                    val exists = if (srcPath != null) {
                                                        withContext(Dispatchers.IO) { Files.exists(srcPath) }
                                                    } else false
                                                    if (!exists) {
                                                        missingSourceItem = item
                                                    } else {
                                                        detail.open(
                                                            SourceManga(
                                                                sourceId = srcId,
                                                                title = item.shelfItem.entry.title,
                                                                coverUrl = item.shelfItem.entry.coverUrl,
                                                                author = item.shelfItem.entry.author,
                                                            ),
                                                            SourceId.LOCAL,
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                        onContextMenu = { pos, missing ->
                                            if (!multi) ctxTarget = LocalCtxTarget(item, pos, missing)
                                        },
                                    )
                                }
                                if (query.isNotBlank() && lanSearching && lanSearchResults.isEmpty()) {
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_lan_searching") {
                                        MixText(
                                            text = "局域网源检索中…",
                                            style = Tokens.Type.Caption.toTextStyle(),
                                            color = Tokens.Color.TextTertiary,
                                            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
                                        )
                                    }
                                }
                                lanSearchResults.forEach { (src, remoteMatches) ->
                                    item(span = { GridItemSpan(maxLineSpan) }, key = "hdr_lan_${src.name}") {
                                        MixText(
                                            text = "局域网源 · ${sourceNameOf(src)}（${remoteMatches.size}）",
                                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                                            color = Tokens.Color.TextSecondary,
                                            modifier = Modifier.padding(top = 14.dp, bottom = 2.dp),
                                        )
                                    }
                                    items(remoteMatches, key = { "lan:${src.name}:${it.sourceId}" }) { manga ->
                                        val displayManga = applyOverride(src, manga)
                                        val inShelf = (src to displayManga.sourceId) in shelfKeySet
                                        RemoteLibraryCard(
                                            source = src,
                                            manga = displayManga,
                                            inShelf = inShelf,
                                            onClick = { detail.open(displayManga, src) },
                                            onContextMenu = { pos -> remoteCtxTarget = Triple(src, displayManga, pos) },
                                        )
                                    }
                                }
                            }
                            VerticalScrollbar(
                                adapter = rememberScrollbarAdapter(gridState),
                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(8.dp).padding(end = 4.dp),
                            )
                        }
                    }
                }
            }
            } else {
                val remoteSrc = (activeTab as LibraryBrowserTab.SelfHosted).source
                // 自建书库协议（Komga / Kavita / OPDS）控制条与内容网格
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier
                                .weight(1f)
                                .height(34.dp)
                                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                .background(Tokens.Color.BgElevatedSolid)
                                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(DockIcons.Browse, null, tint = Tokens.Color.TextTertiary, modifier = Modifier.size(14.dp))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (remoteQuery.isEmpty()) {
                                    MixText(
                                        "搜索 ${sourceNameOf(remoteSrc)}（按回车提交）…",
                                        style = Tokens.Type.Caption.toTextStyle(),
                                        color = Tokens.Color.TextTertiary,
                                    )
                                }
                                BasicTextField(
                                    value = remoteQuery,
                                    onValueChange = { remoteQuery = it },
                                    singleLine = true,
                                    textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                                    cursorBrush = SolidColor(Tokens.Color.Indicator),
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = {
                                        remoteSubmittedQuery = remoteQuery.trim()
                                    }),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (remoteQuery.isNotEmpty() || remoteSubmittedQuery.isNotEmpty()) {
                                MixText(
                                    text = "清空",
                                    style = Tokens.Type.Micro.toTextStyle(),
                                    color = Tokens.Color.AccentText,
                                    modifier = Modifier.clickable {
                                        remoteQuery = ""
                                        remoteSubmittedQuery = ""
                                    },
                                )
                            }
                        }
                        ToolbarPillButton(
                            icon = DockIcons.Search,
                            text = "搜索",
                            primary = true,
                            onClick = { remoteSubmittedQuery = remoteQuery.trim() },
                        )
                        ToolbarPillButton(
                            icon = DockIcons.Refresh,
                            text = if (remoteLoading) "刷新中…" else "刷新",
                            enabled = !remoteLoading,
                            onClick = {
                                remoteZhCache.invalidate(remoteSrc, selectedRemoteLibId)
                                remoteReloadTick++
                            },
                        )
                    }
                    if (remoteLibraries.size > 1) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val entries = listOf(null to "全部书库") + remoteLibraries.map { it.id to it.name }
                            entries.forEach { (libId, libName) ->
                                val active = selectedRemoteLibId == libId
                                val libInteraction = remember(libId) { MutableInteractionSource() }
                                val libHovered by libInteraction.collectIsHoveredAsState()
                                val bgState = rememberPacedColorState(
                                    targetValue = when {
                                        active -> Tokens.Color.Accent
                                        libHovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
                                        else -> Tokens.Color.BgElevatedSolid
                                    },
                                    durationMs = Tokens.Motion.HoverMs,
                                    reduced = LocalReduceMotion.current,
                                )
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                        .drawBehind { drawRect(bgState.value) }
                                        .border(
                                            1.dp,
                                            if (active) Tokens.Color.Indicator else Tokens.Color.BorderHairline,
                                            RoundedCornerShape(Tokens.Radius.Capsule),
                                        )
                                        .hoverable(libInteraction)
                                        .clickable(interactionSource = libInteraction, indication = null) {
                                            selectedRemoteLibId = libId
                                        }
                                        .padding(horizontal = 12.dp, vertical = 5.dp),
                                ) {
                                    MixText(
                                        text = libName,
                                        style = Tokens.Type.Caption.toTextStyle().copy(
                                            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                                        ),
                                        color = if (active) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                                    )
                                }
                            }
                        }
                    }
                }

                val compiledRemoteQuery = remember(remoteQuery) { ZhSearch.compile(remoteQuery) }
                val shownRemoteItems = remember(
                    remoteItems,
                    compiledRemoteQuery,
                    remoteSubmittedQuery,
                    remoteSrc,
                    selectedRemoteLibId,
                    metaOverrides,
                ) {
                    val liveKw = compiledRemoteQuery.rawQuery
                    if (compiledRemoteQuery.isEmpty || liveKw == remoteSubmittedQuery.trim()) {
                        remoteItems
                    } else {
                        val pool = remoteZhCache.peek(remoteSrc, selectedRemoteLibId) ?: remoteItems
                        pool.filter { raw ->
                            val display = applyOverride(remoteSrc, raw)
                            compiledRemoteQuery.matches(display.title, display.author)
                        }
                    }
                }

                Box(Modifier.fillMaxSize()) {
                    when {
                        remoteLoading && remoteItems.isEmpty() -> {
                            Column(
                                Modifier.align(Alignment.Center),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                SmoothLoadingArc(
                                    size = 24.dp,
                                    strokeWidth = 2.2.dp,
                                    color = Tokens.Color.Indicator,
                                )
                                MixText(
                                    text = "正在读取 ${sourceNameOf(remoteSrc)} 书库…",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextSecondary,
                                )
                            }
                        }
                        remoteError != null && remoteItems.isEmpty() -> {
                            Column(
                                Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                MixText(
                                    text = "无法加载 ${sourceNameOf(remoteSrc)}：${remoteError}",
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.Danger,
                                    textAlign = TextAlign.Center,
                                )
                                ToolbarPillButton(
                                    icon = DockIcons.Refresh,
                                    text = "重试",
                                    onClick = {
                                        remoteZhCache.invalidate(remoteSrc, selectedRemoteLibId)
                                        remoteReloadTick++
                                    },
                                )
                            }
                        }
                        shownRemoteItems.isEmpty() -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                MixText(
                                    text = "${sourceNameOf(remoteSrc)} 当前条件下暂无作品",
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                )
                            }
                        }
                        else -> {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                val available = maxWidth - 64.dp
                                val columns = Tokens.Grid.columnsFor(available).coerceAtLeast(4)
                                val gridState = rememberLazyGridState()
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(columns),
                                    state = gridState,
                                    contentPadding = PaddingValues(
                                        start = 32.dp,
                                        end = 40.dp,
                                        top = 4.dp,
                                        bottom = if (embedded) app.gamanga.desktop.ui.shell.DockReservedHeight + 16.dp else 32.dp,
                                    ),
                                    horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
                                    verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV),
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    items(shownRemoteItems, key = { "${remoteSrc.name}:${it.sourceId}" }) { manga ->
                                        val displayManga = applyOverride(remoteSrc, manga)
                                        val inShelf = (remoteSrc to displayManga.sourceId) in shelfKeySet
                                        RemoteLibraryCard(
                                            source = remoteSrc,
                                            manga = displayManga,
                                            inShelf = inShelf,
                                            onClick = { detail.open(displayManga, remoteSrc) },
                                            onContextMenu = { pos -> remoteCtxTarget = Triple(remoteSrc, displayManga, pos) },
                                        )
                                    }
                                    if (remoteHasMore) {
                                        item(span = { GridItemSpan(maxLineSpan) }, key = "remote-load-more") {
                                            Box(
                                                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                ToolbarPillButton(
                                                    icon = null,
                                                    text = if (remoteLoadingMore) "加载中…" else "加载更多",
                                                    enabled = !remoteLoadingMore,
                                                    onClick = ::loadMoreRemote,
                                                )
                                            }
                                        }
                                    }
                                }
                                VerticalScrollbar(
                                    adapter = rememberScrollbarAdapter(gridState),
                                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(8.dp).padding(end = 4.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 美化后的底部多选悬浮操作胶囊（仅中性灰 + 危险红双色）
        if (multi) {
            val shownIds = shownItems.map { it.shelfItem.entry.id }
            val visiblePickedIds = visibleSelectedLocalIds(picked, shownIds)
            val allShownPicked = shownIds.isNotEmpty() && visiblePickedIds.size == shownIds.size
            val selectedCount = visiblePickedIds.size
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 26.dp)
                    .height(48.dp)
                    .softDropShadow(
                        elevation = 18.dp,
                        cornerRadius = Tokens.Radius.Capsule,
                        color = Color(0x2E000000),
                    )
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                    .padding(start = 16.dp, end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MixText(
                    text = "已选 $selectedCount 本",
                    style = Tokens.Type.Caption.toTextStyle().copy(
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Tokens.Color.TextSecondary,
                )

                MixText(
                    text = if (allShownPicked) "取消全选" else "全选",
                    style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                    color = Tokens.Color.TextSecondary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = shownIds.isNotEmpty()) {
                            picked = if (allShownPicked) emptySet() else shownIds.toSet()
                        }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )

                Box(Modifier.width(1.dp).height(18.dp).background(Tokens.Color.BorderHairline))

                LocalMultiActionPill(
                    icon = DockIcons.Shelf,
                    label = "放入书架",
                    enabled = selectedCount > 0,
                    tone = LocalMultiPillTone.NEUTRAL,
                    onClick = {
                        val ids = visibleSelectedLocalIds(picked, shownIds)
                        if (ids.isEmpty()) return@LocalMultiActionPill
                        repository.restoreToLibrary(ids)
                        notice = if (activeTab == LibraryBrowserTab.WebDav) {
                            "已将 ${ids.size} 本 WebDAV 漫画放入主书架"
                        } else {
                            "已将 ${ids.size} 本本地漫画放入主书架"
                        }
                        multi = false
                        picked = emptySet()
                    },
                )
                LocalMultiActionPill(
                    icon = DockIcons.Back,
                    label = "移出书架",
                    enabled = selectedCount > 0,
                    tone = LocalMultiPillTone.NEUTRAL,
                    onClick = {
                        val ids = visibleSelectedLocalIds(picked, shownIds)
                        if (ids.isEmpty()) return@LocalMultiActionPill
                        repository.hideFromLibrary(ids)
                        notice = "已将 ${ids.size} 本漫画从主书架移出"
                        multi = false
                        picked = emptySet()
                    },
                )
                val aggregatableItems = remember(shownItems, visiblePickedIds) {
                    shownItems.filter {
                        it.shelfItem.entry.id in visiblePickedIds &&
                            !LocalAggregateStore.isAggregateSourceId(it.shelfItem.entry.sourceMangaId) &&
                            !WebDavLibrarySource.isWebDavMangaId(it.shelfItem.entry.sourceMangaId)
                    }
                }
                LocalMultiActionPill(
                    icon = DockIcons.FolderPlus,
                    label = "聚合为单部",
                    enabled = aggregatableItems.size >= 2,
                    tone = LocalMultiPillTone.NEUTRAL,
                    onClick = {
                        if (aggregatableItems.size >= 2) {
                            aggregateTargets = aggregatableItems
                        }
                    },
                )
                LocalMultiActionPill(
                    icon = DockIcons.Trash,
                    label = "移出书库",
                    enabled = selectedCount > 0,
                    tone = LocalMultiPillTone.DANGER,
                    onClick = {
                        val ids = visibleSelectedLocalIds(picked, shownIds)
                        if (ids.isNotEmpty()) pendingDeleteIds = ids
                    },
                )

                Box(Modifier.width(1.dp).height(18.dp).background(Tokens.Color.BorderHairline))

                LocalMultiCloseButton(
                    onClick = {
                        multi = false
                        picked = emptySet()
                    },
                )
            }
        }

        // 底部轻提示
        notice?.let { msg ->
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = if (multi) 88.dp else 24.dp)
                    .softDropShadow(elevation = 10.dp, cornerRadius = Tokens.Radius.Card)
                    .clip(RoundedCornerShape(Tokens.Radius.Card))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
            ) {
                MixText(msg, style = Tokens.Type.Body.toTextStyle(), color = Tokens.Color.TextPrimary)
            }
        }

        // 拖拽导入引导蒙层
        if (draggingFiles) {
            val dragBorderColor = Tokens.Color.Indicator
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Tokens.Color.BgElevatedSolid.copy(alpha = 0.88f))
                    .padding(28.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.fillMaxSize()) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawRoundRect(
                            color = dragBorderColor,
                            style = Stroke(
                                width = 2.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f),
                            ),
                            cornerRadius = CornerRadius(20.dp.toPx()),
                        )
                    }
                    Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Tokens.Color.BgElevatedSolid)
                                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(DockIcons.FolderPlus, null, tint = Tokens.Color.TextSecondary, modifier = Modifier.size(28.dp))
                        }
                        Spacer(Modifier.height(14.dp))
                        MixText(
                            text = "松手立即添加到书库浏览器",
                            style = Tokens.Type.Title.toTextStyle(),
                            color = Tokens.Color.AccentText,
                        )
                        Spacer(Modifier.height(6.dp))
                        MixText(
                            text = "支持漫画文件夹或 .cbz / .zip 归档，可一次拖入多本",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                    }
                }
            }
        }

        // 合并导入下拉菜单
        importMenuPos?.let { pos ->
            val ignoredCount = repository.ignoredLocalPaths().size
            WindowMenu(position = pos, onDismiss = { importMenuPos = null }, width = 224.dp) {
                MenuItemRow("导入单部漫画文件夹…", DockIcons.Folder, false) {
                    importMenuPos = null
                    pickFolder(FolderImportMode.SINGLE_MANGA)
                }
                MenuItemRow("批量导入合集文件夹…", DockIcons.FolderPlus, false) {
                    importMenuPos = null
                    pickFolder(FolderImportMode.BATCH_COLLECTION)
                }
                MenuItemRow("导入 CBZ / ZIP 漫画…", DockIcons.Archive, false) {
                    importMenuPos = null
                    pickArchive()
                }
                MenuSeparator()
                MenuItemRow("添加 SMB 网络共享…", DockIcons.Globe, false) {
                    importMenuPos = null
                    smbDialogOpen = true
                }
                MenuItemRow("挂载 WebDAV 文件夹…", DockIcons.Globe, false) {
                    importMenuPos = null
                    webDavDialogOpen = true
                }
                MenuItemRow(
                    if (ignoredCount > 0) "忽略清单（$ignoredCount）" else "忽略清单",
                    DockIcons.History,
                    false,
                ) {
                    importMenuPos = null
                    ignoredDialogOpen = true
                }
            }
        }

        // 添加 SMB 网络共享弹窗（连接主机/共享后直接打开文件器选择文件夹）
        if (smbDialogOpen) {
            SmbImportDialog(
                onDismiss = { smbDialogOpen = false },
                onBrowseShareDir = { dirPath, mode, shareRootToRemember, lease ->
                    smbDialogOpen = false
                    pickFolder(
                        mode = mode,
                        initialDir = dirPath.toFile(),
                        titleOverride = "选择 SMB 文件夹（${dirPath.fileName ?: dirPath}）",
                        onFolderPicked = { files ->
                            scope.launch(Dispatchers.IO) {
                                if (shareRootToRemember != null && shouldRetainSmbShareRoot(files, shareRootToRemember)) {
                                    if (lease != null) {
                                        SmbLibraryConnector.retainLeaseForWatchRoot(shareRootToRemember, lease)
                                    }
                                    repository.addSmbWatchRoot(shareRootToRemember)
                                } else {
                                    lease?.close()
                                }
                            }
                        },
                        onFolderDismissed = {
                            if (lease != null) {
                                scope.launch(Dispatchers.IO) { lease.close() }
                            }
                        },
                    )
                },
            )
        }

        if (webDavDialogOpen) {
            WebDavMountDialog(
                repository = repository,
                onDismiss = { webDavDialogOpen = false },
                onImported = { importedCount, mountName ->
                    webDavDialogOpen = false
                    switchTab(LibraryBrowserTab.WebDav)
                    notice = if (importedCount > 0) {
                        "已从 WebDAV「$mountName」导入 $importedCount 部漫画"
                    } else {
                        "已更新 WebDAV「$mountName」勾选导入状态"
                    }
                },
                onSynced = { report ->
                    webDavDialogOpen = false
                    switchTab(LibraryBrowserTab.WebDav)
                    notice = if (report.failedMounts.isNotEmpty()) {
                        "已同步 ${report.importedCount} 部 WebDAV 漫画（${report.failedMounts.size} 个目录失败）"
                    } else {
                        "已同步 ${report.syncedMounts} 个 WebDAV 文件夹，共 ${report.importedCount} 部漫画"
                    }
                },
            )
        }

        aggregateTargets?.let { targets ->
            LocalAggregateDialog(
                initialItems = targets,
                onDismiss = { aggregateTargets = null },
                onConfirm = { aggTitle, orderedIds ->
                    aggregateTargets = null
                    scope.launch(Dispatchers.IO) {
                        val createdId = repository.aggregateLocalBooks(aggTitle, orderedIds)
                        withContext(Dispatchers.Main) {
                            if (createdId != null) {
                                multi = false
                                picked = emptySet()
                                notice = "已将 ${orderedIds.size} 卷聚合为《${aggTitle.ifBlank { "合订本" }}》"
                            } else {
                                notice = "聚合失败：请至少选择 2 部本地单行本"
                            }
                        }
                    }
                },
            )
        }

        // 忽略清单与扫描规则三级弹窗（支持多选还原与扫描排除规则）
        if (ignoredDialogOpen) {
            IgnoredLocalPathsDialog(
                repository = repository,
                onDismiss = { ignoredDialogOpen = false },
                onRestored = { restoredCount ->
                    LocalLibraryWatcher.notifyIgnoreRulesChanged(repository)
                    ignoredDialogOpen = false
                    notice = if (restoredCount > 0) "已从忽略清单还原并收录 $restoredCount 部漫画" else "已移除所选忽略项"
                },
                onRulesSaved = {
                    LocalLibraryWatcher.notifyIgnoreRulesChanged(repository)
                    ignoredDialogOpen = false
                    notice = "已保存扫描排除规则，下次扫描与实时监听时生效"
                },
            )
        }

        // 统一右键菜单（WindowMenu + MenuItemRow）
        ctxTarget?.let { target ->
            val entry = target.item.shelfItem.entry
            val hasCustomCover = CustomCoverStore.has(entry.id)
            val isWebDavEntry = WebDavLibrarySource.isWebDavMangaId(entry.sourceMangaId)
            val isAggregateEntry = LocalAggregateStore.isAggregateSourceId(entry.sourceMangaId)
            val srcPath = if (isWebDavEntry || isAggregateEntry) null else LocalMangaSource.decodePathId(entry.sourceMangaId)
            val sourceMissing = !isWebDavEntry && !isAggregateEntry && (target.sourceMissing || srcPath == null)
            WindowMenu(position = target.position, onDismiss = { ctxTarget = null }, width = 204.dp) {
                if (sourceMissing) {
                    MenuItemRow("重新定位文件夹…", DockIcons.Folder, false) {
                        ctxTarget = null
                        pickRelocateFolder(target.item)
                    }
                    MenuItemRow("重新定位 CBZ/ZIP…", DockIcons.Archive, false) {
                        ctxTarget = null
                        pickRelocateArchive(target.item)
                    }
                    MenuSeparator()
                } else {
                    MenuItemRow("开始阅读", DockIcons.Play, false) {
                        ctxTarget = null
                        openItemReader(target.item)
                    }
                }
                MenuItemRow(
                    label = if (target.item.shelfItem.unreadCount == 0L) "标记未读" else "标记已读",
                    icon = DockIcons.Check,
                    danger = false,
                ) {
                    ctxTarget = null
                    if (target.item.shelfItem.unreadCount == 0L) repository.markAllUnread(entry.id)
                    else repository.markAllRead(entry.id)
                }
                MenuSeparator()
                MenuItemRow(
                    label = if (target.item.inShelf) "移出书架" else "放入书架",
                    icon = DockIcons.Shelf,
                    danger = false,
                ) {
                    ctxTarget = null
                    if (target.item.inShelf) {
                        repository.hideFromLibrary(listOf(entry.id))
                        notice = "已将《${entry.title}》移出书架（仍保留在书库浏览器）"
                    } else {
                        repository.restoreToLibrary(listOf(entry.id))
                        notice = "已将《${entry.title}》放入主书架"
                    }
                }
                if (isAggregateEntry) {
                    MenuItemRow("拆分为独立单行本", DockIcons.Back, false) {
                        ctxTarget = null
                        scope.launch(Dispatchers.IO) {
                            val restored = repository.unaggregateLocalBook(entry.id)
                            withContext(Dispatchers.Main) {
                                notice = "已将《${entry.title}》拆分为 ${restored.size} 部独立单行本"
                            }
                        }
                    }
                }
                if (activeTab == LibraryBrowserTab.Local || activeTab == LibraryBrowserTab.WebDav) {
                    MenuItemRow("多选", DockIcons.Pick, false) {
                        ctxTarget = null
                        multi = true
                        picked = setOf(entry.id)
                    }
                }
                MenuSeparator()
                MenuItemRow("编辑信息…", DockIcons.Sliders, false) {
                    ctxTarget = null
                    metaEditTarget = SourceId.LOCAL to SourceManga(
                        sourceId = entry.sourceMangaId,
                        title = entry.title,
                        coverUrl = entry.coverUrl,
                        author = entry.author,
                    )
                }
                MenuItemRow(
                    label = if (hasCustomCover) "取消自定义封面" else "自定义封面",
                    icon = DockIcons.Picture,
                    danger = false,
                ) {
                    ctxTarget = null
                    if (hasCustomCover) {
                        CustomCoverStore.clear(entry.id)
                        notice = "已恢复默认封面"
                    } else {
                        coverError = null
                        coverPickerFor = entry.id
                    }
                }
                if (!sourceMissing && !isAggregateEntry) {
                    MenuItemRow("重新扫描章节", DockIcons.Refresh, false) {
                        ctxTarget = null
                        rescanOne(target.item)
                    }
                }
                if (!sourceMissing && !isWebDavEntry && !isAggregateEntry) {
                    MenuItemRow("重新定位源文件…", DockIcons.Folder, false) {
                        ctxTarget = null
                        scope.launch {
                            val isDir = withContext(Dispatchers.IO) {
                                runCatching { Files.isDirectory(srcPath) }.getOrDefault(false)
                            }
                            if (isDir) pickRelocateFolder(target.item)
                            else pickRelocateArchive(target.item)
                        }
                    }
                    MenuItemRow("打开文件所在位置", DockIcons.Folder, false) {
                        ctxTarget = null
                        openFileLocation(target.item)
                    }
                }
                MenuSeparator()
                MenuItemRow("从书库浏览器移出", DockIcons.Trash, true) {
                    ctxTarget = null
                    pendingDeleteIds = listOf(entry.id)
                }
            }
        }

        // 远端自建书库卡片右键菜单
        remoteCtxTarget?.let { (src, manga, pos) ->
            val remoteMangaId = "${src.name.lowercase()}:${manga.sourceId}"
            val hasCustomCover = CustomCoverStore.has(remoteMangaId)
            val matchedShelf = shelfItems.firstOrNull {
                it.entry.source == src && it.entry.sourceMangaId == manga.sourceId
            }
            val inShelf = matchedShelf != null
            WindowMenu(position = pos, onDismiss = { remoteCtxTarget = null }, width = 188.dp) {
                MenuItemRow("查看详情", DockIcons.Browse, false) {
                    remoteCtxTarget = null
                    detail.open(manga, src)
                }
                MenuItemRow(
                    label = if (inShelf) "移出书架" else "放入书架",
                    icon = DockIcons.Shelf,
                    danger = false,
                ) {
                    remoteCtxTarget = null
                    if (matchedShelf != null) {
                        repository.hideFromLibrary(listOf(matchedShelf.entry.id))
                        notice = "已将《${manga.title}》移出书架"
                    } else {
                        scope.launch {
                            runCatching {
                                val chapters = withContext(Dispatchers.IO) {
                                    runCatching { Sources.of(src)?.chapters(manga.sourceId).orEmpty() }.getOrDefault(emptyList())
                                }
                                withContext(Dispatchers.IO) {
                                    repository.importFromSource(src, manga, chapters)
                                }
                            }.onSuccess {
                                notice = "已将《${manga.title}》放入主书架"
                            }.onFailure { err ->
                                notice = "加入书架失败：${err.message ?: "未知错误"}"
                            }
                        }
                    }
                }
                MenuSeparator()
                MenuItemRow("编辑信息…", DockIcons.Sliders, false) {
                    remoteCtxTarget = null
                    metaEditTarget = src to manga
                }
                MenuItemRow(
                    label = if (hasCustomCover) "取消自定义封面" else "自定义封面",
                    icon = DockIcons.Picture,
                    danger = false,
                ) {
                    remoteCtxTarget = null
                    if (hasCustomCover) {
                        CustomCoverStore.clear(remoteMangaId)
                        notice = "已恢复默认封面"
                    } else {
                        coverError = null
                        coverPickerFor = remoteMangaId
                    }
                }
                val webUrl = browserUrl(src, manga.sourceId)
                if (!webUrl.isNullOrBlank()) {
                    MenuSeparator()
                    MenuItemRow("在浏览器中打开", DockIcons.Globe, false) {
                        remoteCtxTarget = null
                        onOpenBrowser(webUrl, domainOf(src))
                    }
                }
            }
        }

        // 自定义封面弹窗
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
                    scope.launch {
                        coverBusy = true
                        try {
                            val bytes = withContext(Dispatchers.IO) {
                                suspendRunCatching { file.readBytes() }.getOrNull()
                            }
                            if (bytes == null || bytes.isEmpty()) {
                                coverError = "读不到所选图片文件"
                            } else {
                                applyCoverBytes(id, bytes)
                            }
                        } finally {
                            coverBusy = false
                        }
                    }
                },
                onPickUrl = { url -> applyCoverFromUrl(id, url) },
            )
        }

        // 元数据覆写编辑弹窗（本地与局域网作品统一入口，不修改源文件/ComicInfo.xml）
        metaEditTarget?.let { (editSrc, editManga) ->
            MangaMetaEditDialog(
                source = editSrc,
                manga = editManga,
                repository = repository,
                onPickCover = { targetId ->
                    coverError = null
                    coverPickerFor = targetId
                },
                onClearCover = { targetId ->
                    CustomCoverStore.clear(targetId)
                    notice = "已恢复默认封面"
                },
                onSaved = { targetId ->
                    metaEditTarget = null
                    detail.reapplyMetaOverride(targetId)
                    notice = "已保存漫画信息覆写"
                },
                onReset = { targetId ->
                    metaEditTarget = null
                    detail.reapplyMetaOverride(targetId)
                    notice = "已恢复默认元数据"
                },
                onDismiss = { metaEditTarget = null },
            )
        }

        // 源文件缺失引导重定位对话框
        missingSourceItem?.let { missingItem ->
            val rawPath = LocalMangaSource.decodePathId(missingItem.shelfItem.entry.sourceMangaId)
            AlertDialog(
                onDismissRequest = { missingSourceItem = null },
                containerColor = Tokens.Color.BgElevatedSolid,
                titleContentColor = Tokens.Color.TextPrimary,
                textContentColor = Tokens.Color.TextSecondary,
                title = { Text("未找到《${missingItem.shelfItem.entry.title}》的源文件") },
                text = {
                    Text(
                        "原路径（${rawPath ?: "未知位置"}）不存在或已被移动。您可以手动重新定位新的位置（阅读进度、书架与设置均会保留），或清理该漫画记录。"
                    )
                },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextAction("定位 CBZ/ZIP", idleColor = Tokens.Color.AccentText, onClick = {
                            missingSourceItem = null
                            pickRelocateArchive(missingItem)
                        })
                        TextAction("定位文件夹", idleColor = Tokens.Color.AccentText, onClick = {
                            missingSourceItem = null
                            pickRelocateFolder(missingItem)
                        })
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextAction("移出记录", danger = true, onClick = {
                            missingSourceItem = null
                            pendingDeleteIds = listOf(missingItem.shelfItem.entry.id)
                        })
                        TextAction("取消", onClick = { missingSourceItem = null })
                    }
                },
            )
        }

        // 从书库浏览器移出二次确认
        pendingDeleteIds?.let { rawIds ->
            val currentById = allItems.associateBy { it.shelfItem.entry.id }
            val confirmedIds = rawIds.filter { it in currentById }
            LaunchedEffect(confirmedIds.isEmpty()) {
                if (confirmedIds.isEmpty()) pendingDeleteIds = null
            }
            if (confirmedIds.isEmpty()) return@let
            val confirmedTitles = confirmedIds.mapNotNull { currentById[it]?.shelfItem?.entry?.title }
            val canTrashAll = trashEligibleCount > 0 && trashEligibleCount == confirmedIds.size
            val moveTrash = deleteMoveToTrash && canTrashAll
            AlertDialog(
                onDismissRequest = { pendingDeleteIds = null },
                containerColor = Tokens.Color.BgElevatedSolid,
                titleContentColor = Tokens.Color.TextPrimary,
                textContentColor = Tokens.Color.TextSecondary,
                title = { Text("从书库浏览器移出 ${confirmedIds.size} 部漫画？") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = if (moveTrash) {
                                "将清理以下漫画的所有记录，并将原文件移入系统回收站（可从回收站恢复）。"
                            } else {
                                "将清理以下漫画的所有记录，原文件保留。"
                            },
                            color = if (moveTrash) Tokens.Color.Danger else Tokens.Color.TextSecondary,
                        )
                        if (confirmedTitles.isNotEmpty()) {
                            val previewTitles = confirmedTitles.take(5).joinToString("\n") { "• $it" }
                            val suffix = if (confirmedTitles.size > 5) "\n… 等共 ${confirmedTitles.size} 部" else ""
                            MixText(
                                text = previewTitles + suffix,
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextPrimary,
                            )
                        }
                        if (canTrashAll) {
                            Row(
                                Modifier
                                    .primaryPress { deleteMoveToTrash = !deleteMoveToTrash }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = deleteMoveToTrash,
                                    onCheckedChange = { deleteMoveToTrash = it },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = Tokens.Color.Danger,
                                        checkmarkColor = Color.White,
                                        uncheckedColor = Tokens.Color.TextTertiary,
                                    ),
                                )
                                MixText(
                                    text = "移除到回收站",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = if (moveTrash) Tokens.Color.Danger else Tokens.Color.TextPrimary,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextAction(
                        "确定",
                        danger = true,
                        onClick = {
                            scope.launch {
                                val effectiveIds = withContext(Dispatchers.IO) {
                                    val liveIds = repository.localLibraryItems.value
                                        .mapTo(HashSet()) { it.shelfItem.entry.id }
                                    confirmedIds.filter { it in liveIds }
                                }
                                if (effectiveIds.isEmpty()) {
                                    pendingDeleteIds = null
                                    multi = false
                                    picked = emptySet()
                                    return@launch
                                }
                                var trashed = 0
                                var trashFailed = 0
                                if (moveTrash) {
                                    withContext(Dispatchers.IO) {
                                        val entries = repository.localLibraryItems.value
                                        effectiveIds.forEach { id ->
                                            val src = entries.firstOrNull { it.shelfItem.entry.id == id }
                                                ?.shelfItem?.entry?.sourceMangaId
                                                ?.let { LocalMangaSource.decodePathId(it) }
                                            if (src != null && LocalLibraryTransfer.moveLocalOriginalToTrash(src).isSuccess) {
                                                trashed++
                                            } else {
                                                trashFailed++
                                            }
                                        }
                                    }
                                }
                                withContext(Dispatchers.IO) {
                                    // 交由 removeLocalMangaData 依据磁盘是否仍存在决定是否写入忽略名单（含移入回收站失败时兜底防复活）
                                    repository.removeLocalMangaData(effectiveIds, recordIgnored = true)
                                }
                                pendingDeleteIds = null
                                multi = false
                                picked = emptySet()
                                notice = when {
                                    moveTrash && trashFailed == 0 -> "已移出 ${effectiveIds.size} 部漫画并移除到回收站"
                                    moveTrash -> "已移出 ${effectiveIds.size} 部记录（$trashed 项进回收站，$trashFailed 项移入失败仍保留原文件）"
                                    else -> "已清理 ${effectiveIds.size} 部漫画记录"
                                }
                            }
                        },
                    )
                },
                dismissButton = {
                    TextAction("取消", onClick = { pendingDeleteIds = null })
                },
            )
        }

        // 本地书库内二级详情页
        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

@Composable
private fun LocalLibraryEmptyDropZone(
    onOpenImportMenu: () -> Unit,
    onOpenSmb: () -> Unit,
    onOpenWebDav: () -> Unit,
) {
    val dropBorderColor = Tokens.Color.Indicator.copy(alpha = 0.28f)
    Box(Modifier.fillMaxSize().padding(36.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .width(520.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Drawer))
                .background(Tokens.Color.BgElevatedSolid)
                .padding(32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.matchParentSize()) {
                drawRoundRect(
                    color = dropBorderColor,
                    style = Stroke(
                        width = 1.5.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                    ),
                    cornerRadius = CornerRadius(Tokens.Radius.Drawer.toPx()),
                )
            }
            Column(
                Modifier.padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(15.dp))
                        .background(Tokens.Color.BgElevatedSolid)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(15.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(DockIcons.FolderPlus, null, tint = Tokens.Color.TextSecondary, modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.height(16.dp))
                MixText(
                    text = "把漫画文件夹、合集目录或 CBZ / ZIP 拖到这里",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                )
                Spacer(Modifier.height(6.dp))
                MixText(
                    text = "支持单部文件夹、多部漫画合集目录、CBZ/ZIP、SMB 网络共享及 WebDAV 远端文件夹；\n导入后留在书库浏览器，由您选择「放入书架」后在主页面显示。",
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ToolbarPillButton(DockIcons.Globe, "添加 SMB 共享", onClick = onOpenSmb)
                    ToolbarPillButton(DockIcons.Globe, "挂载 WebDAV", onClick = onOpenWebDav)
                    ToolbarPillButton(DockIcons.FolderPlus, "导入漫画…", primary = true, onClick = onOpenImportMenu)
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun LocalLibraryCard(
    item: LibraryRepository.LocalLibraryItem,
    multi: Boolean,
    picked: Boolean,
    refreshSeed: Int,
    onClick: () -> Unit,
    onContextMenu: (Offset, Boolean) -> Unit,
) {
    val entry = item.shelfItem.entry
    val isWebDav = remember(entry.sourceMangaId) { WebDavLibrarySource.isWebDavMangaId(entry.sourceMangaId) }
    val isAggregate = remember(entry.sourceMangaId) { LocalAggregateStore.isAggregateSourceId(entry.sourceMangaId) }
    val sourcePath = remember(entry.sourceMangaId, isWebDav, isAggregate) {
        if (isWebDav || isAggregate) null else LocalMangaSource.decodePathId(entry.sourceMangaId)
    }
    var existsOnDisk by remember(sourcePath, isWebDav, isAggregate) { mutableStateOf(isWebDav || isAggregate || sourcePath != null) }
    var isDirOnDisk by remember(sourcePath) { mutableStateOf(false) }
    var coverLoaded by remember(sourcePath) { mutableStateOf(false) }
    var coverLoadedTick by remember(sourcePath) { mutableIntStateOf(0) }
    LaunchedEffect(sourcePath, isWebDav, isAggregate, refreshSeed, coverLoadedTick) {
        if (isWebDav || isAggregate) {
            existsOnDisk = true
            isDirOnDisk = false
            return@LaunchedEffect
        }
        if (sourcePath == null) {
            existsOnDisk = false
            isDirOnDisk = false
            return@LaunchedEffect
        }
        // 增量刷新：已存在且封面正常的条目不重复触发磁盘/SMB IO，仅首次、缺失或加载失败的条目重检
        if (refreshSeed > 0 && coverLoadedTick == 0 && existsOnDisk && coverLoaded) {
            return@LaunchedEffect
        }
        val (ex, isDir) = withContext(Dispatchers.IO) {
            Files.exists(sourcePath) to Files.isDirectory(sourcePath)
        }
        existsOnDisk = ex
        isDirOnDisk = isDir
    }
    val isSmb = remember(sourcePath) { SmbLibraryConnector.isUncPath(sourcePath) }
    val kindLabel = remember(isWebDav, isAggregate, isSmb, isDirOnDisk, existsOnDisk) {
        when {
            isAggregate -> "合订本"
            isWebDav -> "WebDAV"
            !existsOnDisk -> "未找到源文件"
            isSmb && isDirOnDisk -> "SMB 共享"
            isSmb -> "SMB · 归档"
            isDirOnDisk -> "本地目录"
            else -> "CBZ / 归档"
        }
    }

    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val lifted = hovered && (!multi || picked)
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (lifted) 1f else 0f,
        durationMs = 170,
    )
    val originInWindow = remember { IntArray(2) }

    Column(
        Modifier
            .onGloballyPositioned { coords ->
                val o = coords.localToWindow(Offset.Zero)
                originInWindow[0] = o.x.roundToInt()
                originInWindow[1] = o.y.roundToInt()
            }
            .onPointerEvent(PointerEventType.Press) { event ->
                when {
                    event.buttons.isSecondaryPressed -> {
                        val press = event.changes.first().position
                        event.changes.forEach { it.consume() }
                        onContextMenu(Offset(originInWindow[0] + press.x, originInWindow[1] + press.y), !existsOnDisk)
                    }
                    event.buttons.isPrimaryPressed -> {
                        event.changes.forEach { it.consume() }
                        onClick()
                    }
                }
            }
            .hoverable(interaction),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { translationY = -hoverProgressState.value * 3.dp.toPx() }
                .softAnimatedDropShadow(
                    cornerRadius = Tokens.Radius.Card,
                    blurRadius = 11.dp,
                    restAlpha = 0.14f,
                    hoverAlpha = 0.28f,
                    restOffsetY = 3.dp,
                    hoverOffsetY = 9.dp,
                    restSpread = 0.dp,
                    hoverSpread = 1.dp,
                    clipInterior = true,
                ) { hoverProgressState.value }
                .clip(RoundedCornerShape(Tokens.Radius.Card))
                .aspectRatio(3f / 4f)
                .then(
                    if (picked) Modifier.border(3.dp, Tokens.Color.Indicator, RoundedCornerShape(Tokens.Radius.Card))
                    else Modifier
                )
                .background(Color(item.shelfItem.coverColorArgb)),
        ) {
            val coverVersion by CustomCoverStore.version.collectAsState()
            val customCover = remember(coverVersion, entry.id) { CustomCoverStore.localUri(entry.id) }
            val remoteCover = entry.coverUrl
            var coverUri by remember(remoteCover) { mutableStateOf(CoverCache.peekLocalUri(remoteCover)) }
            LaunchedEffect(remoteCover, entry.source) {
                if (remoteCover != null) coverUri = CoverCache.resolve(remoteCover, entry.source)
            }
            val cover = customCover ?: coverUri ?: remoteCover?.takeIf {
                CoverCache.canFallbackToRawUri(it, entry.source)
            }
            if (cover != null) {
                RemoteImage(
                    url = cover,
                    contentDescription = entry.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                    reloadKey = refreshSeed,
                    mediaAccess = CoverCache.mediaAccessFor(cover, entry.source),
                    onLoadSuccess = {
                        coverLoaded = true
                        if (!existsOnDisk) coverLoadedTick++
                    },
                )
            }

            if (item.shelfItem.percent > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color(0x33000000)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(item.shelfItem.percent / 100f)
                            .fillMaxHeight()
                            .background(Color.White),
                    )
                }
            }

            if (item.inShelf && !multi) {
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.BgElevatedSolid.copy(alpha = 0.92f))
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(Tokens.Color.Success))
                    MixText("书架中", style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.TextPrimary)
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
                        .background(if (picked) Tokens.Color.Indicator else Tokens.Color.BgElevatedSolid.copy(alpha = 0.92f))
                        .border(
                            1.5.dp,
                            if (picked) Tokens.Color.Indicator else Tokens.Color.BorderHighlight,
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (picked) {
                        Icon(
                            DockIcons.Check,
                            null,
                            tint = if (Tokens.Color.IsDark) Tokens.Color.BgElevatedSolid else Tokens.Color.OnAccent,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        val displayTitle = remember(entry.title) { formatLocalTitleDisplayName(entry.title) }
        MixText(
            text = displayTitle,
            style = Tokens.Type.Body.copy(weight = FontWeight.Medium).toTextStyle(),
            color = Tokens.Color.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(3.dp))
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MixText(
                text = "${item.chapterCount} 话",
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                color = Tokens.Color.TextSecondary,
                maxLines = 1,
            )
            MixText(
                text = if (item.shelfItem.percent > 0) "${item.shelfItem.chapterLabel} ${item.shelfItem.percent}%" else "未读",
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                color = Tokens.Color.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(2.dp))
        MixText(
            text = kindLabel,
            style = Tokens.Type.Micro.toTextStyle(),
            color = if (existsOnDisk) Tokens.Color.TextTertiary else Tokens.Color.Danger,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ToolbarPillButton(
    icon: ImageVector?,
    text: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduceMotion = LocalReduceMotion.current
    val scaleState = rememberPacedFloatState(
        targetValue = if (hovered && enabled) 1.02f else 1f,
        durationMs = 120,
        reduced = reduceMotion,
    )
    val bgState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.BgSunken
            primary && hovered -> Tokens.Color.AccentHover
            primary -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduceMotion,
    )
    Row(
        modifier
            .graphicsLayer { val s = scaleState.value; scaleX = s; scaleY = s }
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .drawBehind { drawRect(bgState.value) }
            .border(
                1.dp,
                if (primary && enabled) Color.Transparent else Tokens.Color.BorderHairline,
                RoundedCornerShape(10.dp),
            )
            .hoverable(interaction, enabled = enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = when {
                    !enabled -> Tokens.Color.TextTertiary
                    primary -> Tokens.Color.OnAccent
                    else -> Tokens.Color.TextSecondary
                },
                modifier = Modifier.size(14.dp),
            )
        }
        MixText(
            text = text,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal),
            color = when {
                !enabled -> Tokens.Color.TextTertiary
                primary -> Tokens.Color.OnAccent
                else -> Tokens.Color.TextPrimary
            },
        )
    }
}

private enum class LocalMultiPillTone { PRIMARY, NEUTRAL, DANGER }

@Composable
private fun LocalMultiActionPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    tone: LocalMultiPillTone,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg = when {
        !enabled -> Tokens.Color.BgSunken
        tone == LocalMultiPillTone.PRIMARY -> if (hovered) Tokens.Color.AccentHover else Tokens.Color.Accent
        tone == LocalMultiPillTone.DANGER -> if (hovered) Tokens.Color.DangerHover else Tokens.Color.Danger
        else -> if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.BgElevatedSolid
    }
    val contentColor = when {
        !enabled -> Tokens.Color.TextTertiary
        tone == LocalMultiPillTone.PRIMARY -> Tokens.Color.OnAccent
        tone == LocalMultiPillTone.DANGER -> Color.White
        else -> Tokens.Color.TextPrimary
    }
    Row(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(bg)
            .border(
                1.dp,
                if (enabled && tone != LocalMultiPillTone.NEUTRAL) Color.Transparent else Tokens.Color.BorderHairline,
                RoundedCornerShape(Tokens.Radius.Capsule),
            )
            .hoverable(interaction, enabled = enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, null, tint = contentColor, modifier = Modifier.size(14.dp))
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = contentColor,
        )
    }
}

@Composable
private fun LocalMultiCloseButton(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Close,
            contentDescription = "退出多选",
            tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun SmbImportDialog(
    onDismiss: () -> Unit,
    onBrowseShareDir: (dirPath: Path, mode: FolderImportMode, shareRootToRemember: String?, lease: SmbSessionLease?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var importMode by remember { mutableStateOf(FolderImportMode.AUTO_SMART) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var discoveredShares by remember { mutableStateOf<List<SmbShareEntry>>(emptyList()) }
    var discoveredHost by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = Tokens.Color.BgElevatedSolid,
        titleContentColor = Tokens.Color.TextPrimary,
        textContentColor = Tokens.Color.TextSecondary,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(DockIcons.Globe, null, tint = Tokens.Color.AccentText, modifier = Modifier.size(18.dp))
                MixText("连接 SMB 网络共享", style = Tokens.Type.Subtitle.toTextStyle(), color = Tokens.Color.TextPrimary)
            }
        },
        text = {
            Column(Modifier.width(420.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MixText(
                    "输入设备 IP 或共享路径，连接后可打开文件浏览器挑选具体漫画文件夹。",
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                )
                SmbFieldBox(
                    label = "主机 IP 或共享路径",
                    value = address,
                    onValueChange = {
                        address = it
                        errorMsg = null
                        discoveredShares = emptyList()
                    },
                    placeholder = """例如 192.168.1.10 或 \\192.168.1.10\comics""",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1f)) {
                        SmbFieldBox(
                            label = "用户名（可选，匿名留空）",
                            value = username,
                            onValueChange = { username = it; errorMsg = null },
                            placeholder = "guest / admin",
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        SmbFieldBox(
                            label = "密码（可选）",
                            value = password,
                            onValueChange = { password = it; errorMsg = null },
                            placeholder = "留空则免密连接",
                            isPassword = !showPassword,
                            trailingText = if (showPassword) "隐藏" else "显示",
                            onTrailingClick = { showPassword = !showPassword },
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Tokens.Color.BgSunken)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val modes = listOf(
                        FolderImportMode.AUTO_SMART to "智能识别",
                        FolderImportMode.SINGLE_MANGA to "作为单部漫画",
                        FolderImportMode.BATCH_COLLECTION to "批量合集目录",
                    )
                    modes.forEach { (m, label) ->
                        val active = importMode == m
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) Tokens.Color.BgElevatedSolid else Color.Transparent)
                                .clickable { importMode = m }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            MixText(
                                text = label,
                                style = Tokens.Type.Caption.toTextStyle().copy(
                                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                                ),
                                color = if (active) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
                            )
                        }
                    }
                }

                if (discoveredShares.isNotEmpty()) {
                    HorizontalDivider(color = Tokens.Color.BorderHairline)
                    MixText(
                        "已找到 ${discoveredHost ?: "主机"} 下的共享文件夹，点击即可打开挑选：",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Tokens.Color.BgSunken)
                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                            .padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        discoveredShares.take(12).forEach { share ->
                            val rowInteraction = remember { MutableInteractionSource() }
                            val rowHover by rowInteraction.collectIsHoveredAsState()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (rowHover) Tokens.Color.HoverNeutral else Color.Transparent)
                                    .hoverable(rowInteraction)
                                    .clickable(interactionSource = rowInteraction, indication = null) {
                                        busy = true
                                        errorMsg = null
                                        scope.launch {
                                            val verified = withContext(Dispatchers.IO) {
                                                SmbLibraryConnector.connectAndVerifySmbWithLease(share.uncPath, username, password)
                                            }
                                            busy = false
                                            verified.fold(
                                                onSuccess = { result ->
                                                    onBrowseShareDir(result.path, importMode, share.uncPath, result.lease)
                                                },
                                                onFailure = { err ->
                                                    errorMsg = err.message ?: "无法打开 ${share.name}"
                                                },
                                            )
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(DockIcons.Folder, null, tint = Tokens.Color.TextSecondary, modifier = Modifier.size(15.dp))
                                MixText(
                                    share.name,
                                    style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                    color = Tokens.Color.TextPrimary,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                MixText("浏览文件夹 →", style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.AccentText)
                            }
                        }
                    }
                }

                errorMsg?.let { err ->
                    MixText(err, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
                }
            }
        },
        confirmButton = {
            TextAction(
                if (busy) "连接中…" else "连接",
                idleColor = Tokens.Color.AccentText,
                enabled = !busy && address.isNotBlank(),
                onClick = {
                    busy = true
                    errorMsg = null
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            SmbLibraryConnector.connectHostOrShare(address, username, password)
                        }
                        busy = false
                        res.fold(
                            onSuccess = { outcome ->
                                when (outcome) {
                                    is SmbConnectOutcome.DirectDirectory -> {
                                        val shareRoot = SmbLibraryConnector.extractSmbShareRoot(outcome.path.toString())
                                        onBrowseShareDir(outcome.path, importMode, shareRoot, outcome.lease)
                                    }
                                    is SmbConnectOutcome.HostShares -> {
                                        discoveredHost = outcome.host
                                        discoveredShares = outcome.shares
                                    }
                                }
                            },
                            onFailure = { err ->
                                errorMsg = err.message ?: "无法连接 SMB 主机"
                            },
                        )
                    }
                },
            )
        },
        dismissButton = {
            TextAction("取消", enabled = !busy, onClick = onDismiss)
        },
    )
}

@Composable
private fun IgnoredLocalPathsDialog(
    repository: LibraryRepository,
    onDismiss: () -> Unit,
    onRestored: (Int) -> Unit,
    onRulesSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableIntStateOf(0) }
    var ignoredList by remember { mutableStateOf<List<Pair<String, Boolean>>>(emptyList()) }
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }

    var defaultEnabled by remember {
        mutableStateOf(repository.getPref(ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED) != "0")
    }
    var rulesText by remember {
        mutableStateOf(repository.getPref(ScanIgnoreRules.PREF_SCAN_IGNORE_RULES).orEmpty())
    }
    val compiledPreview = remember(rulesText, defaultEnabled) {
        ScanIgnoreRules.compile(rulesText, defaultEnabled)
    }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            repository.ignoredLocalPaths().map { raw ->
                val exists = runCatching { Files.exists(java.nio.file.Paths.get(raw)) }.getOrDefault(false)
                raw to exists
            }
        }
        ignoredList = loaded
    }

    val allSelected = ignoredList.isNotEmpty() && ignoredList.all { it.first in selectedPaths }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Surface(
            modifier = Modifier
                .width(500.dp)
                .heightIn(max = 580.dp)
                .softDropShadow(elevation = 24.dp, cornerRadius = Tokens.Radius.Dialog),
            shape = RoundedCornerShape(Tokens.Radius.Dialog),
            color = Tokens.Color.PanelCanvas,
            shadowElevation = 0.dp,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = DockIcons.Sliders,
                            contentDescription = null,
                            tint = Tokens.Color.AccentText,
                            modifier = Modifier.size(16.dp),
                        )
                        MixText(
                            "忽略清单与扫描规则",
                            style = Tokens.Type.Subtitle.toTextStyle(),
                            color = Tokens.Color.TextPrimary,
                        )
                    }
                    if (activeTab == 0 && ignoredList.isNotEmpty()) {
                        MixText(
                            text = if (allSelected) "取消全选" else "全选",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            color = Tokens.Color.AccentText,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    selectedPaths = if (allSelected) emptySet() else ignoredList.map { it.first }.toSet()
                                }
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.PanelCard)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf("已忽略路径", "扫描排除规则").forEachIndexed { idx, label ->
                        val active = activeTab == idx
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                                .background(if (active) Tokens.Color.Accent else Color.Transparent)
                                .clickable(enabled = !busy) { activeTab = idx }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            MixText(
                                text = label,
                                style = Tokens.Type.Caption.toTextStyle().copy(
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (active) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                            )
                        }
                    }
                }

                if (activeTab == 0) {
                    MixText(
                        "仅记录从托管书库或刷新目录中移出的路径；勾选项可还原并重新加入书库浏览器。",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    if (ignoredList.isEmpty()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(140.dp)
                                .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                                .background(Tokens.Color.PanelCard),
                            contentAlignment = Alignment.Center,
                        ) {
                            MixText(
                                "当前没有被忽略的本地漫画",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                    } else {
                        LazyColumn(
                            Modifier
                                .fillMaxWidth()
                                .height(220.dp)
                                .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                                .background(Tokens.Color.PanelCard)
                                .padding(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            items(ignoredList, key = { it.first }) { (raw, exists) ->
                                val checked = raw in selectedPaths
                                val leaf = raw.substringAfterLast('\\').substringAfterLast('/').ifBlank { raw }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                                        .background(if (checked) Tokens.Color.HoverNeutral else Color.Transparent)
                                        .clickable {
                                            selectedPaths = if (checked) selectedPaths - raw else selectedPaths + raw
                                        }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { on ->
                                            selectedPaths = if (on) selectedPaths + raw else selectedPaths - raw
                                        },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = Tokens.Color.Indicator,
                                            checkmarkColor = if (Tokens.Color.IsDark) Tokens.Color.BgElevatedSolid else Tokens.Color.OnAccent,
                                            uncheckedColor = Tokens.Color.TextTertiary,
                                        ),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        MixText(
                                            leaf,
                                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                            color = Tokens.Color.TextPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        MixText(
                                            raw,
                                            style = Tokens.Type.Micro.toTextStyle(),
                                            color = Tokens.Color.TextTertiary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    MixText(
                                        if (exists) "可还原" else "已缺失",
                                        style = Tokens.Type.Micro.toTextStyle(),
                                        color = if (exists) Tokens.Color.TextSecondary else Tokens.Color.Danger,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .clickable { defaultEnabled = !defaultEnabled }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = defaultEnabled,
                            onCheckedChange = { defaultEnabled = it },
                            colors = CheckboxDefaults.colors(
                                checkedColor = Tokens.Color.Indicator,
                                checkmarkColor = if (Tokens.Color.IsDark) Tokens.Color.BgElevatedSolid else Tokens.Color.OnAccent,
                                uncheckedColor = Tokens.Color.TextTertiary,
                            ),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            MixText(
                                "启用默认 NAS / 系统垃圾文件排除",
                                style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                color = Tokens.Color.TextPrimary,
                            )
                            MixText(
                                ScanIgnoreRules.DEFAULT_PATTERNS.joinToString(", "),
                                style = Tokens.Type.Micro.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    MixText(
                        "自定义规则（每行一条，# 开头为注释；支持 Glob * / ** / ? 与 regex:<正则>）：",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(140.dp)
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .then(
                                if (compiledPreview.errors.isNotEmpty()) {
                                    Modifier.border(1.dp, Tokens.Color.Danger, RoundedCornerShape(Tokens.Radius.PanelCard))
                                } else {
                                    Modifier
                                },
                            )
                            .padding(12.dp),
                    ) {
                        if (rulesText.isEmpty()) {
                            MixText(
                                "例如：\n*.tmp\n**/raw/**\nregex:^\\[草稿\\].*",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                            )
                        }
                        BasicTextField(
                            value = rulesText,
                            onValueChange = { rulesText = it },
                            textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                            cursorBrush = SolidColor(Tokens.Color.Indicator),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (compiledPreview.errors.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            compiledPreview.errors.take(3).forEach { err ->
                                MixText(
                                    "第 ${err.lineNumber} 行：${err.message}",
                                    style = Tokens.Type.Micro.toTextStyle(),
                                    color = Tokens.Color.Danger,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextAction("取消", enabled = !busy, onClick = onDismiss)
                    if (activeTab == 0) {
                        TextAction(
                            if (busy) "还原中…" else if (selectedPaths.isEmpty()) "还原所选" else "还原 (${selectedPaths.size})",
                            idleColor = Tokens.Color.AccentText,
                            enabled = !busy && selectedPaths.isNotEmpty(),
                            onClick = {
                                busy = true
                                val picks = selectedPaths.toList()
                                scope.launch {
                                    val count = withContext(Dispatchers.IO) {
                                        LocalLibraryTransfer.restoreIgnoredAndImport(repository, picks)
                                    }
                                    busy = false
                                    onRestored(count)
                                }
                            },
                        )
                    } else {
                        TextAction(
                            if (busy) "保存中…" else "保存规则",
                            idleColor = Tokens.Color.AccentText,
                            enabled = !busy && compiledPreview.errors.isEmpty(),
                            onClick = {
                                busy = true
                                val trimmedRules = rulesText.trimEnd()
                                val defFlag = if (defaultEnabled) "1" else "0"
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        repository.setPref(ScanIgnoreRules.PREF_SCAN_IGNORE_RULES, trimmedRules)
                                        repository.setPref(ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED, defFlag)
                                    }
                                    busy = false
                                    onRulesSaved()
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MangaMetaEditDialog(
    source: SourceId,
    manga: SourceManga,
    repository: LibraryRepository,
    onPickCover: (String) -> Unit,
    onClearCover: (String) -> Unit,
    onSaved: (String) -> Unit,
    onReset: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val mangaId = remember(source, manga.sourceId) { "${source.name.lowercase()}:${manga.sourceId}" }
    val existingOverride = remember(mangaId) { repository.metaOverrideOf(mangaId) }
    val coverVersion by CustomCoverStore.version.collectAsState()
    val hasCustomCover = remember(mangaId, coverVersion) { CustomCoverStore.has(mangaId) }

    var baseManga by remember(mangaId) { mutableStateOf(DetailMetaCache.get(mangaId) ?: manga) }
    val initialTitle = remember(mangaId) { existingOverride?.customTitle ?: baseManga.title }
    val initialAuthor = remember(mangaId) { existingOverride?.customAuthor ?: baseManga.author.orEmpty() }
    val initialYear = remember(mangaId) { (existingOverride?.customYear ?: baseManga.year)?.toString().orEmpty() }
    val initialDesc = remember(mangaId) { existingOverride?.customDescription ?: baseManga.description.orEmpty() }

    var titleText by remember(mangaId) { mutableStateOf(initialTitle) }
    var authorText by remember(mangaId) { mutableStateOf(initialAuthor) }
    var yearText by remember(mangaId) { mutableStateOf(initialYear) }
    var descText by remember(mangaId) { mutableStateOf(initialDesc) }
    var errorMsg by remember(mangaId) { mutableStateOf<String?>(null) }

    LaunchedEffect(mangaId) {
        if (!source.isLocal) return@LaunchedEffect
        val cached = DetailMetaCache.get(mangaId)
        val resolved = cached ?: withContext(Dispatchers.IO) {
            val fast = LocalMangaSource.readFastRootComicInfo(manga.sourceId)
            val inspected = if (fast == null || (existingOverride != null && fast.series == null && fast.title == null)) {
                LocalMangaSource.decodePathId(manga.sourceId)?.let { LocalMangaSource.inspectPath(it)?.first }
            } else {
                null
            }
            val base = inspected ?: manga
            if (fast != null) {
                base.copy(
                    title = fast.series ?: fast.title ?: base.title,
                    author = fast.writer ?: base.author,
                    year = fast.year ?: base.year,
                    description = fast.summary ?: base.description,
                    tags = fast.tags.ifEmpty { base.tags },
                )
            } else {
                base
            }
        }
        baseManga = resolved
        if (existingOverride?.customTitle == null && titleText == initialTitle) {
            titleText = resolved.title
        }
        if (existingOverride?.customAuthor == null && authorText == initialAuthor) {
            authorText = resolved.author.orEmpty()
        }
        if (existingOverride?.customYear == null && yearText == initialYear) {
            yearText = resolved.year?.toString().orEmpty()
        }
        if (existingOverride?.customDescription == null && descText == initialDesc) {
            descText = resolved.description.orEmpty()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Tokens.Color.BgElevatedSolid,
        titleContentColor = Tokens.Color.TextPrimary,
        textContentColor = Tokens.Color.TextSecondary,
        title = {
            MixText("编辑作品信息", style = Tokens.Type.Subtitle.toTextStyle(), color = Tokens.Color.TextPrimary)
        },
        text = {
            Column(Modifier.width(440.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                MixText(
                    "仅覆写应用内展示信息，不会修改磁盘文件或内嵌 ComicInfo.xml。",
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                )
                SmbFieldBox(
                    label = "书名",
                    value = titleText,
                    onValueChange = { titleText = it; errorMsg = null },
                    placeholder = baseManga.title,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.weight(1.4f)) {
                        SmbFieldBox(
                            label = "作者",
                            value = authorText,
                            onValueChange = { authorText = it; errorMsg = null },
                            placeholder = baseManga.author ?: "可选",
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        SmbFieldBox(
                            label = "年份（1900–2100）",
                            value = yearText,
                            onValueChange = { yearText = it.filter { ch -> ch.isDigit() }.take(4); errorMsg = null },
                            placeholder = baseManga.year?.toString() ?: "可选",
                        )
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MixText("简介", style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.TextSecondary)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(84.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Tokens.Color.BgSunken)
                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                            .padding(10.dp),
                    ) {
                        if (descText.isEmpty()) {
                            MixText(
                                baseManga.description?.takeIf { it.isNotBlank() } ?: "可选作品简介…",
                                style = Tokens.Type.Caption.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = descText,
                            onValueChange = { descText = it; errorMsg = null },
                            textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                            cursorBrush = SolidColor(Tokens.Color.Indicator),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Tokens.Color.BgSunken)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MixText(
                        if (hasCustomCover) "封面：已设置自定义封面" else "封面：使用默认封面",
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextAction(
                            if (hasCustomCover) "更换封面" else "自定义封面",
                            idleColor = Tokens.Color.AccentText,
                            onClick = { onPickCover(mangaId) },
                        )
                        if (hasCustomCover) {
                            TextAction(
                                "恢复默认",
                                danger = true,
                                onClick = { onClearCover(mangaId) },
                            )
                        }
                    }
                }
                errorMsg?.let { msg ->
                    MixText(msg, style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.Danger)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existingOverride != null) {
                    TextAction(
                        "恢复默认",
                        danger = true,
                        onClick = {
                            repository.clearMangaMetaOverride(mangaId)
                            onReset(mangaId)
                        },
                    )
                }
                TextAction(
                    "保存",
                    idleColor = Tokens.Color.AccentText,
                    onClick = {
                        val parsedYear = if (yearText.isBlank()) {
                            null
                        } else {
                            yearText.toIntOrNull()?.takeIf { it in 1900..2100 } ?: run {
                                errorMsg = "年份需为 1900–2100 之间的整数"
                                return@TextAction
                            }
                        }
                        val trimmedTitle = titleText.trim()
                        val trimmedAuthor = authorText.trim()
                        val trimmedDesc = descText.trim()
                        repository.saveMangaMetaOverride(
                            mangaId = mangaId,
                            customTitle = trimmedTitle.takeIf { it.isNotEmpty() && it != baseManga.title },
                            customAuthor = trimmedAuthor.takeIf { it.isNotEmpty() && it != baseManga.author.orEmpty() },
                            customDescription = trimmedDesc.takeIf { it.isNotEmpty() && it != baseManga.description.orEmpty() },
                            customYear = parsedYear?.takeIf { it != baseManga.year },
                            fallbackManga = baseManga,
                            sourceType = source,
                        )
                        onSaved(mangaId)
                    },
                )
            }
        },
        dismissButton = {
            TextAction("取消", onClick = onDismiss)
        },
    )
}

@Composable
private fun SmbFieldBox(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    isPassword: Boolean = false,
    trailingText: String? = null,
    onTrailingClick: (() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        MixText(label, style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.TextSecondary)
        Row(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Tokens.Color.BgSunken)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    MixText(
                        placeholder,
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
                    textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                    cursorBrush = SolidColor(Tokens.Color.Indicator),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (trailingText != null && onTrailingClick != null) {
                MixText(
                    text = trailingText,
                    style = Tokens.Type.Micro.toTextStyle(),
                    color = Tokens.Color.AccentText,
                    modifier = Modifier.clickable(onClick = onTrailingClick),
                )
            }
        }
    }
}

@Composable
private fun WindowCloseButton(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Close,
            contentDescription = "关闭书库浏览器",
            tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
            modifier = Modifier.size(14.dp),
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RemoteLibraryCard(
    source: SourceId,
    manga: SourceManga,
    inShelf: Boolean,
    onClick: () -> Unit,
    onContextMenu: (Offset) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val hoverProgressState = rememberPacedFloatState(
        targetValue = if (hovered) 1f else 0f,
        durationMs = 170,
    )
    val originInWindow = remember { IntArray(2) }

    Column(
        Modifier
            .onGloballyPositioned { coords ->
                val o = coords.localToWindow(Offset.Zero)
                originInWindow[0] = o.x.roundToInt()
                originInWindow[1] = o.y.roundToInt()
            }
            .onPointerEvent(PointerEventType.Press) { event ->
                when {
                    event.buttons.isSecondaryPressed -> {
                        val press = event.changes.first().position
                        event.changes.forEach { it.consume() }
                        onContextMenu(Offset(originInWindow[0] + press.x, originInWindow[1] + press.y))
                    }
                    event.buttons.isPrimaryPressed -> {
                        event.changes.forEach { it.consume() }
                        onClick()
                    }
                }
            }
            .hoverable(interaction),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .graphicsLayer { translationY = -hoverProgressState.value * 3.dp.toPx() }
                .softAnimatedDropShadow(
                    cornerRadius = Tokens.Radius.Card,
                    blurRadius = 11.dp,
                    restAlpha = 0.14f,
                    hoverAlpha = 0.28f,
                    restOffsetY = 3.dp,
                    hoverOffsetY = 9.dp,
                    restSpread = 0.dp,
                    hoverSpread = 1.dp,
                    clipInterior = true,
                ) { hoverProgressState.value }
                .clip(RoundedCornerShape(Tokens.Radius.Card))
                .aspectRatio(3f / 4f)
                .background(Tokens.Color.BgSunken),
        ) {
            val coverVersion by CustomCoverStore.version.collectAsState()
            val remoteMangaId = "${source.name.lowercase()}:${manga.sourceId}"
            val customCover = remember(remoteMangaId, coverVersion) {
                CustomCoverStore.localUri(remoteMangaId)
            }
            val remoteCover = manga.coverUrl
            var coverUri by remember(remoteCover) { mutableStateOf(CoverCache.peekLocalUri(remoteCover)) }
            LaunchedEffect(remoteCover, source, customCover) {
                if (customCover == null && remoteCover != null) {
                    coverUri = CoverCache.resolve(remoteCover, source)
                }
            }
            val cover = customCover ?: coverUri ?: remoteCover?.takeIf {
                CoverCache.canFallbackToRawUri(it, source)
            }
            if (cover != null) {
                RemoteImage(
                    url = cover,
                    contentDescription = manga.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                    mediaAccess = CoverCache.mediaAccessFor(cover, source),
                )
            }
            if (inShelf) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(7.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Tokens.Color.Accent)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = "已在书架",
                        style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        color = Tokens.Color.OnAccent,
                    )
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        MixText(
            text = manga.title,
            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = Tokens.Color.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val sub = manga.author?.takeIf { it.isNotBlank() } ?: sourceNameOf(source)
        MixText(
            text = sub,
            style = Tokens.Type.Micro.toTextStyle(),
            color = Tokens.Color.TextTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 筛选或搜索视图变化后，将本地多选集合收缩到当前可见项之内，避免对不可见项执行批量操作。
 */
internal fun retainVisibleLocalSelection(
    picked: Set<String>,
    visibleIds: Set<String>,
): Set<String> {
    if (picked.isEmpty() || visibleIds.isEmpty()) return emptySet()
    return picked.filterTo(LinkedHashSet()) { it in visibleIds }
}

/**
 * 按当前可见列表顺序返回实际应执行批量操作的选中 ID 列表（只包含当前可见项）。
 */
internal fun visibleSelectedLocalIds(
    picked: Set<String>,
    visibleIds: List<String>,
): List<String> {
    if (picked.isEmpty() || visibleIds.isEmpty()) return emptyList()
    return visibleIds.filter { it in picked }.distinct()
}
