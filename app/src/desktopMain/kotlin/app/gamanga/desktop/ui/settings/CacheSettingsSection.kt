package app.gamanga.desktop.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.AutoCleanReadDownloads
import app.gamanga.desktop.data.CacheUsage
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.data.LocalLibraryWatcher
import app.gamanga.desktop.data.LocalWatcherState
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.reader.ReaderWindows
import app.gamanga.desktop.ui.reader.resolveScreenshotDir
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

private data class CefStatsResult(
    val path: String,
    val installed: Boolean,
    val runtimeBytes: Long,
    val cacheBytes: Long,
)

private object CacheStatsSnapshot {
    @Volatile var downloadRoot: String = ""
    @Volatile var downloadLoaded: Boolean = false
    @Volatile var cacheUsage: List<CacheUsage> = emptyList()

    @Volatile var coverLoaded: Boolean = false
    @Volatile var coverCount: Int = 0
    @Volatile var coverBytes: Long = 0L

    @Volatile var pageCacheLoaded: Boolean = false
    @Volatile var pageCacheCount: Int = 0
    @Volatile var pageCacheBytes: Long = 0L

    @Volatile var cefLoaded: Boolean = false
    @Volatile var cefPath: String = ""
    @Volatile var cefInstalled: Boolean = false
    @Volatile var cefBytes: Long = 0L
    @Volatile var cefCacheBytes: Long = 0L

    fun fetchCefStats(): CefStatsResult {
        val dir = CefRuntime.cefRootDir()
        val rtBytes = CefRuntime.runtimeBytes()
        val cacheBytes = CefRuntime.cacheBytes()
        val hasRuntime = rtBytes > 0L || CefRuntime.hasNativeLib(dir)
        return CefStatsResult(dir.absolutePath, hasRuntime, rtBytes, cacheBytes)
    }

    fun applyCefStats(stats: CefStatsResult) {
        cefPath = stats.path
        cefInstalled = stats.installed
        cefBytes = stats.runtimeBytes
        cefCacheBytes = stats.cacheBytes
        cefLoaded = true
    }
}

internal suspend fun warmUpCacheStats(downloadManager: DownloadManager) {
    withContext(Dispatchers.IO) {
        val root = downloadManager.rootDir().toAbsolutePath().toString()
        val usage = downloadManager.cacheUsage()
        CacheStatsSnapshot.downloadRoot = root
        CacheStatsSnapshot.cacheUsage = usage
        CacheStatsSnapshot.downloadLoaded = true

        val (count, bytes) = CoverCache.usage()
        CacheStatsSnapshot.coverCount = count
        CacheStatsSnapshot.coverBytes = bytes
        CacheStatsSnapshot.coverLoaded = true

        val (pageCount, pageBytes) = PageDiskCache.usage()
        CacheStatsSnapshot.pageCacheCount = pageCount
        CacheStatsSnapshot.pageCacheBytes = pageBytes
        CacheStatsSnapshot.pageCacheLoaded = true

        CacheStatsSnapshot.applyCefStats(CacheStatsSnapshot.fetchCefStats())
    }
}

@Composable
internal fun CacheSettingsSection(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    val dm = downloadManager
    val currentRoot = dm.rootDir().toAbsolutePath().toString()
    val hasDownloadSnapshot = CacheStatsSnapshot.downloadLoaded && CacheStatsSnapshot.downloadRoot == currentRoot
    var downloadLoaded by remember { mutableStateOf(hasDownloadSnapshot) }
    var cacheUsage by remember {
        mutableStateOf(if (hasDownloadSnapshot) CacheStatsSnapshot.cacheUsage else emptyList())
    }
    var cacheBusy by remember { mutableStateOf(false) }
    var downloadsExpanded by remember { mutableStateOf(false) }
    var autoCleanEnabled by remember(repository) {
        mutableStateOf(repository.getPref(AutoCleanReadDownloads.PREF_ENABLED) == "1")
    }
    var autoCleanDays by remember(repository) {
        mutableStateOf(
            AutoCleanReadDownloads.normalizeRetentionDays(
                repository.getPref(AutoCleanReadDownloads.PREF_DAYS)?.toIntOrNull(),
            )
        )
    }
    var autoCleanIncludeBookmarked by remember(repository) {
        mutableStateOf(repository.getPref(AutoCleanReadDownloads.PREF_INCLUDE_BOOKMARKED) == "1")
    }

    var localRootText by remember(repository) {
        mutableStateOf(LocalLibraryTransfer.localLibraryRoot(repository).toString())
    }
    var watchLocalEnabled by remember(repository) {
        mutableStateOf(LocalLibraryWatcher.isEnabled(repository))
    }
    val watcherEnabledState by LocalLibraryWatcher.enabled.collectAsState()
    val watcherStatus by LocalLibraryWatcher.status.collectAsState()
    LaunchedEffect(watcherEnabledState, watcherStatus) {
        watchLocalEnabled = LocalLibraryWatcher.isEnabled(repository)
    }
    var ignoredCount by remember(repository) {
        mutableStateOf(repository.ignoredLocalPaths().size)
    }
    var relocatingLocal by remember { mutableStateOf(false) }
    var screenshotDirText by remember(repository) {
        mutableStateOf(resolveScreenshotDir(repository).toString())
    }

    var coverLoaded by remember { mutableStateOf(CacheStatsSnapshot.coverLoaded) }
    var coverCount by remember { mutableStateOf(CacheStatsSnapshot.coverCount) }
    var coverBytes by remember { mutableStateOf(CacheStatsSnapshot.coverBytes) }
    var coverBusy by remember { mutableStateOf(false) }

    var pageLoaded by remember { mutableStateOf(CacheStatsSnapshot.pageCacheLoaded) }
    var pageCount by remember { mutableStateOf(CacheStatsSnapshot.pageCacheCount) }
    var pageBytes by remember { mutableStateOf(CacheStatsSnapshot.pageCacheBytes) }
    var pageBusy by remember { mutableStateOf(false) }
    var pageLimitMb by remember {
        mutableStateOf(
            repository.getPref(PageDiskCache.PREF_MAX_MB)?.toIntOrNull()
                ?.takeIf { it in PageDiskCache.MAX_MB_OPTIONS }
                ?: PageDiskCache.DEFAULT_MAX_MB
        )
    }

    var cefLoaded by remember { mutableStateOf(CacheStatsSnapshot.cefLoaded) }
    var cefPath by remember { mutableStateOf(CacheStatsSnapshot.cefPath) }
    var cefInstalled by remember { mutableStateOf(CacheStatsSnapshot.cefInstalled) }
    var cefBytes by remember { mutableStateOf(CacheStatsSnapshot.cefBytes) }
    var cefCacheBytes by remember { mutableStateOf(CacheStatsSnapshot.cefCacheBytes) }
    var cefBusy by remember { mutableStateOf(false) }

    suspend fun loadDownloadUsage() {
        val root = dm.rootDir().toAbsolutePath().toString()
        val usage = withContext(Dispatchers.IO) { dm.cacheUsage() }
        CacheStatsSnapshot.downloadRoot = root
        CacheStatsSnapshot.cacheUsage = usage
        CacheStatsSnapshot.downloadLoaded = true
        cacheUsage = usage
        downloadLoaded = true
    }

    suspend fun loadCoverUsage() {
        val (c, b) = withContext(Dispatchers.IO) { CoverCache.usage() }
        CacheStatsSnapshot.coverCount = c
        CacheStatsSnapshot.coverBytes = b
        CacheStatsSnapshot.coverLoaded = true
        coverCount = c
        coverBytes = b
        coverLoaded = true
    }

    suspend fun loadPageUsage() {
        val (c, b) = withContext(Dispatchers.IO) { PageDiskCache.usage() }
        CacheStatsSnapshot.pageCacheCount = c
        CacheStatsSnapshot.pageCacheBytes = b
        CacheStatsSnapshot.pageCacheLoaded = true
        pageCount = c
        pageBytes = b
        pageLoaded = true
    }

    suspend fun loadCefStats() {
        val stats = withContext(Dispatchers.IO) { CacheStatsSnapshot.fetchCefStats() }
        CacheStatsSnapshot.applyCefStats(stats)
        cefPath = stats.path
        cefInstalled = stats.installed
        cefBytes = stats.runtimeBytes
        cefCacheBytes = stats.cacheBytes
        cefLoaded = true
    }

    LaunchedEffect(Unit) {
        loadDownloadUsage()
        loadCoverUsage()
        loadPageUsage()
        loadCefStats()
    }

    val totalBytes = cacheUsage.sumOf { it.bytes }
    val dataDir = remember {
        File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "Gamanga").absolutePath
    }

    SettingsPageHeader(
        title = "书库与存储",
        help = "集中管理本地书库目录、阅读器截图目录、离线下载缓存、临时缓存与数据重置。删除操作均会二次确认。",
        action = {
            SettingsTextButton(
                onClick = {
                    app.gamanga.desktop.data.backup.SettingsSectionDefaults.resetStorage(repository)
                    pageLimitMb = PageDiskCache.DEFAULT_MAX_MB
                    autoCleanEnabled = false
                    autoCleanDays = AutoCleanReadDownloads.DEFAULT_DAYS
                    autoCleanIncludeBookmarked = false
                    watchLocalEnabled = true
                    say("已恢复「书库与存储」缓存与并发默认设置", false)
                },
            ) {
                MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
            }
        },
    )

    Spacer(Modifier.height(16.dp))

    SettingsCard(cardKey = "storage.library") {
        fun applyRelocateLocal(target: File) {
            relocatingLocal = true
            scope.launch {
                try {
                    val res = withContext(Dispatchers.IO) {
                        LocalLibraryTransfer.relocateLocalLibraryRoot(repository, target.toPath())
                    }
                    res.fold(
                        onSuccess = { count ->
                            localRootText = LocalLibraryTransfer.localLibraryRoot(repository).toString()
                            say(
                                if (count > 0) "已更改书库浏览器文件夹，并迁移 $count 部本地漫画"
                                else "书库浏览器文件夹已设为 $localRootText",
                                false,
                            )
                        },
                        onFailure = { err ->
                            say(err.message ?: "更改书库浏览器位置失败", true)
                        },
                    )
                } finally {
                    relocatingLocal = false
                }
            }
        }

        SettingsRow(
            title = "书库浏览器文件夹",
            desc = localRootText,
            help = "放入此文件夹的漫画目录或 CBZ / ZIP / CBR / RAR / CB7 / 7Z / PDF / EPUB，打开书库浏览器会自动轻量扫描，也可手动点击刷新；下载转存也默认存放在这里。",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsButton(
                    enabled = !relocatingLocal,
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                val dir = LocalLibraryTransfer.localLibraryRoot(repository)
                                Files.createDirectories(dir)
                                ProcessBuilder("explorer.exe", dir.toAbsolutePath().toString()).start()
                            }
                        }
                    },
                ) { MixText("打开文件夹", fontSize = 12.5.sp) }

                SettingsButton(
                    enabled = !relocatingLocal,
                    onClick = {
                        val dlg = fileDialog
                        if (dlg != null) {
                            dlg.open(
                                AppFileDialogRequest(
                                    mode = AppFileDialogMode.OPEN_DIRECTORY,
                                    title = "选择书库浏览器文件夹",
                                    confirmText = "更改并迁移",
                                    initialDir = File(localRootText),
                                    scopeKey = "local-library-root",
                                    onPickFiles = { files -> files.firstOrNull()?.let(::applyRelocateLocal) },
                                )
                            )
                        } else {
                            showDirectoryDialog("选择书库浏览器文件夹")?.let(::applyRelocateLocal)
                        }
                    },
                ) { MixText(if (relocatingLocal) "迁移中…" else "更改位置…", fontSize = 12.5.sp) }
            }
        }

        SettingsDivider()
        val watchDesc = when (watcherStatus.state) {
            LocalWatcherState.RUNNING -> "运行中：仅监听本机托管目录，自动增量收录新漫画与新章节"
            LocalWatcherState.SKIPPED_NETWORK -> "网络路径（UNC/SMB）已跳过实时监听，打开书库浏览器时自动探测"
            LocalWatcherState.ERROR -> "监听异常（${watcherStatus.message ?: "不可用"}），已回退为打开时扫描"
            LocalWatcherState.STOPPED -> if (watchLocalEnabled) "未启动（目录尚不存在或已暂停）" else "已关闭，需打开书库浏览器或手动刷新才会扫描"
        }
        SettingsRow(
            title = "实时监听本地书库目录",
            desc = watchDesc,
            help = "默认开启。使用单根子树监听（不锁定子文件夹句柄，支持自由重命名与删除），新增或修改归档时自动防抖增量入库；遵守扫描忽略规则且自动跳过 SMB 网络共享。",
        ) {
            SettingsSwitch(
                checked = watchLocalEnabled,
                onCheckedChange = { checked ->
                    watchLocalEnabled = checked
                    LocalLibraryWatcher.setEnabled(repository, checked)
                    say(
                        if (checked) "已开启本机书库目录实时监听"
                        else "已关闭本机书库目录实时监听",
                        false,
                    )
                },
            )
        }

        if (ignoredCount > 0) {
            SettingsDivider()
            SettingsRow(
                title = "已忽略的本地项目",
                desc = "已跳过 $ignoredCount 项路径",
                help = "从托管书库浏览器或刷新目录中移出的路径会在刷新时跳过；也可在书库浏览器的「导入 ▾ → 忽略清单」多选还原。",
            ) {
                SettingsButton(
                    onClick = {
                        repository.clearIgnoredLocalPaths()
                        ignoredCount = 0
                        say("已恢复忽略清单，后续刷新将重新扫描这些路径", false)
                    },
                ) { MixText("恢复全部忽略", fontSize = 12.5.sp) }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCard(cardKey = "storage.screenshot") {
        fun applyScreenshotDir(target: File) {
            val norm = target.toPath().toAbsolutePath().normalize()
            scope.launch(Dispatchers.IO) { runCatching { Files.createDirectories(norm) } }
            repository.setPrefAsync(LibraryRepository.PREF_SCREENSHOT_DIR, norm.toString())
            screenshotDirText = norm.toString()
            say("截图保存位置已设为 $screenshotDirText", false)
        }

        SettingsRow(
            title = "截图保存位置",
            desc = screenshotDirText,
            help = "阅读器按一键截图（默认快捷键 S）保存原图的文件夹。",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                val dir = resolveScreenshotDir(repository)
                                Files.createDirectories(dir)
                                ProcessBuilder("explorer.exe", dir.toAbsolutePath().toString()).start()
                            }
                        }
                    },
                ) { MixText("打开文件夹", fontSize = 12.5.sp) }

                SettingsButton(
                    onClick = {
                        val dlg = fileDialog
                        if (dlg != null) {
                            dlg.open(
                                AppFileDialogRequest(
                                    mode = AppFileDialogMode.OPEN_DIRECTORY,
                                    title = "选择截图保存位置",
                                    confirmText = "设为保存目录",
                                    initialDir = File(screenshotDirText),
                                    scopeKey = "reader-screenshot-dir",
                                    onPickFiles = { files -> files.firstOrNull()?.let(::applyScreenshotDir) },
                                )
                            )
                        } else {
                            showDirectoryDialog("选择截图保存位置")?.let(::applyScreenshotDir)
                        }
                    },
                ) { MixText("更改位置…", fontSize = 12.5.sp) }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    val cacheSummary = if (!downloadLoaded) {
        "正在统计存储占用…"
    } else {
        "离线下载 ${DownloadManager.formatBytes(totalBytes)} · 封面 ${coverBytes / 1024 / 1024} MB · 临时 ${DownloadManager.formatBytes(pageBytes)}"
    }

    SettingsCollapsibleCard(
        title = "离线下载与缓存",
        cardKey = "storage.cache",
        summary = cacheSummary,
        help = "管理离线下载目录、封面缓存、在线阅读临时缓存上限，以及内嵌浏览器内核占用。",
        defaultExpanded = true,
    ) {
        fun applyRelocateDownload(target: File) {
            cacheBusy = true
            // CONSTRAINT: 迁移与 PREF_DOWNLOAD_ROOT 持久化在应用级 IO 作用域内由 DownloadManager 原子完成，
            // 避免切换设置分区取消页面协程导致路径未落盘；异常路径同样必须切回主线程复位 cacheBusy。
            AppGraph.ioScope.launch {
                val result = runCatching {
                    val effectiveTarget = DownloadManager.resolveUserSelectedRoot(target.toPath())
                    val err = dm.relocate(effectiveTarget)
                    err to dm.rootDir().toAbsolutePath().toString()
                }
                withContext(Dispatchers.Main) {
                    try {
                        result.fold(
                            onSuccess = { (err, actualPath) ->
                                if (err == null) {
                                    loadDownloadUsage()
                                    say("缓存位置已更改，文件已搬到 $actualPath", false)
                                } else {
                                    say(err, true)
                                }
                            },
                            onFailure = { err ->
                                say("更改缓存位置失败：${err.message ?: "未知错误"}", true)
                            },
                        )
                    } finally {
                        cacheBusy = false
                    }
                }
            }
        }

        SettingsRow("下载缓存位置", dm.rootDir().toAbsolutePath().toString()) {
            SettingsButton(
                onClick = {
                    val dlg = fileDialog
                    if (dlg != null) {
                        dlg.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.OPEN_DIRECTORY,
                                title = "选择下载缓存位置",
                                confirmText = "选择此文件夹",
                                initialDir = dm.rootDir().toFile(),
                                scopeKey = "download-root",
                                onPickFiles = { files -> files.firstOrNull()?.let(::applyRelocateDownload) },
                            )
                        )
                    } else {
                        val target = showDirectoryDialog("选择下载缓存位置") ?: return@SettingsButton
                        applyRelocateDownload(target)
                    }
                },
                enabled = !cacheBusy,
            ) { MixText("更改…", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "离线下载",
            desc = if (!downloadLoaded) "统计中…" else "${DownloadManager.formatBytes(totalBytes)} · ${cacheUsage.size} 部漫画",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (cacheBusy) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                if (downloadLoaded && cacheUsage.isNotEmpty()) {
                    SettingsTextButton(
                        enabled = !cacheBusy,
                        onClick = { downloadsExpanded = !downloadsExpanded },
                    ) {
                        MixText(
                            if (downloadsExpanded) "收起明细 ▴" else "展开明细 ▾",
                            color = Tokens.Color.TextSecondary,
                            fontSize = 12.5.sp,
                        )
                    }
                }
                SettingsButton(
                    onClick = {
                        confirm("删除全部已下载章节图片。书架和阅读进度保留，离线阅读需重新下载。") {
                            cacheBusy = true
                            scope.launch {
                                try {
                                    val freed = withContext(Dispatchers.IO) {
                                        val bytes = dm.totalCacheBytes()
                                        if (!dm.clearAllCache()) -1L else bytes
                                    }
                                    if (freed < 0) {
                                        loadDownloadUsage()
                                        say(
                                            "已拒绝清理：当前位置不是 Gamanga 下载缓存目录（缺少归属标记）。请先「更改…」到本应用管理的目录。",
                                            true,
                                        )
                                    } else {
                                        CacheStatsSnapshot.cacheUsage = emptyList()
                                        CacheStatsSnapshot.downloadLoaded = true
                                        cacheUsage = emptyList()
                                        downloadLoaded = true
                                        downloadsExpanded = false
                                        say("已清空全部下载缓存（释放 ${DownloadManager.formatBytes(freed)}）", false)
                                    }
                                } finally {
                                    cacheBusy = false
                                }
                            }
                        }
                    },
                    danger = true,
                    enabled = !cacheBusy && cacheUsage.isNotEmpty(),
                ) {
                    val active = !cacheBusy && cacheUsage.isNotEmpty()
                    MixText("全部清理", color = if (active) Tokens.Color.Danger else Tokens.Color.TextTertiary, fontSize = 12.5.sp)
                }
            }
        }
        AnimatedVisibility(visible = downloadsExpanded && downloadLoaded && cacheUsage.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().padding(start = 12.dp)) {
                cacheUsage.forEach { entry ->
                    SettingsDivider()
                    SettingsRow(entry.mangaTitle.ifBlank { entry.mangaId }, DownloadManager.formatBytes(entry.bytes)) {
                        SettingsTextButton(
                            enabled = !cacheBusy,
                            onClick = {
                                val title = entry.mangaTitle.ifBlank { entry.mangaId }
                                confirm("删除《$title》的下载图片，书架与进度保留。") {
                                    cacheBusy = true
                                    scope.launch {
                                        try {
                                            val freed = withContext(Dispatchers.IO) {
                                                val bytes = entry.bytes
                                                dm.deleteMangaDownloads(entry.mangaId)
                                                bytes
                                            }
                                            loadDownloadUsage()
                                            say("已清理《$title》（释放 ${DownloadManager.formatBytes(freed)}）", false)
                                        } finally {
                                            cacheBusy = false
                                        }
                                    }
                                }
                            },
                        ) { MixText("清理", color = Tokens.Color.Danger, fontSize = 12.5.sp) }
                    }
                }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "自动清理已读离线缓存",
            help = "默认关闭。开启后，仅对已标为「已读」且超过保留天数的网络漫画已完成下载缓存自动清理（不删本地书库文件，默认保护带书签章节与当前正在阅读的章节）。",
        ) {
            SettingsSwitch(
                checked = autoCleanEnabled,
                onCheckedChange = { checked ->
                    autoCleanEnabled = checked
                    repository.setPrefAsync(AutoCleanReadDownloads.PREF_ENABLED, if (checked) "1" else "0")
                    say(
                        if (checked) "已开启自动清理已读离线缓存（保留 $autoCleanDays 天）"
                        else "已关闭自动清理已读离线缓存",
                        false,
                    )
                },
            )
        }
        AnimatedVisibility(visible = autoCleanEnabled) {
            Column(Modifier.fillMaxWidth().padding(start = 12.dp)) {
                SettingsDivider()
                SettingsRow(
                    title = "已读保留天数",
                    help = "章节标记为已读满指定天数后，在下次启动时自动清理对应离线缓存。",
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        AutoCleanReadDownloads.DAY_OPTIONS.forEach { days ->
                            SettingsSegmented(
                                label = "${days}天",
                                selected = autoCleanDays == days,
                                onClick = {
                                    autoCleanDays = days
                                    repository.setPrefAsync(AutoCleanReadDownloads.PREF_DAYS, days.toString())
                                    say("已读离线缓存保留天数已设为 $days 天", false)
                                },
                            )
                        }
                    }
                }
                SettingsDivider()
                SettingsRow(
                    title = "同时清理带书签章节",
                    help = "默认关闭，保护添加过书签的章节不被自动清理。",
                ) {
                    SettingsSwitch(
                        checked = autoCleanIncludeBookmarked,
                        onCheckedChange = { checked ->
                            autoCleanIncludeBookmarked = checked
                            repository.setPrefAsync(
                                AutoCleanReadDownloads.PREF_INCLUDE_BOOKMARKED,
                                if (checked) "1" else "0",
                            )
                        },
                    )
                }
                SettingsDivider()
                SettingsRow(
                    title = "执行一次清理检查",
                    desc = "按当前保留规则立即扫描并清理到期已读缓存",
                ) {
                    SettingsButton(
                        enabled = !cacheBusy,
                        onClick = {
                            cacheBusy = true
                            scope.launch {
                                try {
                                    val activeIds = ReaderWindows.activeChapterLocalIds()
                                    val report = withContext(Dispatchers.IO) {
                                        AutoCleanReadDownloads.runCleanup(repository, dm, activeIds)
                                    }
                                    loadDownloadUsage()
                                    say(
                                        if (report.deletedChapters > 0) {
                                            "已清理 ${report.deletedChapters} 话已读缓存（释放 ${DownloadManager.formatBytes(report.freedBytes)}）"
                                        } else {
                                            "暂无满足过期条件的已读离线缓存"
                                        },
                                        false,
                                    )
                                } finally {
                                    cacheBusy = false
                                }
                            }
                        },
                    ) { MixText("立即清理", fontSize = 12.5.sp) }
                }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "封面缓存",
            desc = if (!coverLoaded) "统计中…" else "$coverCount 张 · ${coverBytes / 1024 / 1024} MB",
            help = "断网时书架靠本地封面缓存显示封面；清理后下次联网会自动重新下载。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsTextButton(
                    enabled = !coverBusy,
                    onClick = {
                        coverBusy = true
                        scope.launch {
                            try { loadCoverUsage() } finally { coverBusy = false }
                        }
                    },
                ) { MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                SettingsButton(
                    enabled = !coverBusy,
                    onClick = {
                        confirm("清理本地封面缓存。下次联网会重新下载封面，书架与阅读进度保留。") {
                            coverBusy = true
                            scope.launch {
                                try {
                                    val n = withContext(Dispatchers.IO) { CoverCache.clearAll() }
                                    loadCoverUsage()
                                    say("已清理封面缓存（$n 张）", false)
                                } finally {
                                    coverBusy = false
                                }
                            }
                        }
                    },
                    danger = true,
                ) { MixText("清理", color = if (!coverBusy) Tokens.Color.Danger else Tokens.Color.TextTertiary, fontSize = 12.5.sp) }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "阅读临时缓存",
            desc = when {
                !pageLoaded -> "统计中…"
                pageLimitMb <= 0 -> "$pageCount 张 · ${DownloadManager.formatBytes(pageBytes)}（已关闭）"
                else -> "$pageCount 张 · ${DownloadManager.formatBytes(pageBytes)}"
            },
            help = "在线阅读过的页面会按 LRU 缓存到本地，重开章节可省流秒出图。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsTextButton(
                    enabled = !pageBusy,
                    onClick = {
                        pageBusy = true
                        scope.launch {
                            try { loadPageUsage() } finally { pageBusy = false }
                        }
                    },
                ) { MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                SettingsButton(
                    enabled = !pageBusy && pageBytes > 0L,
                    onClick = {
                        confirm("清理阅读临时缓存。书架、已下载章节与阅读进度不受影响。") {
                            pageBusy = true
                            scope.launch {
                                try {
                                    val (n, freed) = withContext(Dispatchers.IO) { PageDiskCache.clearAll() }
                                    loadPageUsage()
                                    say("已清理阅读临时缓存（$n 张，释放 ${DownloadManager.formatBytes(freed)}）", false)
                                } finally {
                                    pageBusy = false
                                }
                            }
                        }
                    },
                    danger = true,
                ) {
                    val active = !pageBusy && pageBytes > 0L
                    MixText("清理", color = if (active) Tokens.Color.Danger else Tokens.Color.TextTertiary, fontSize = 12.5.sp)
                }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "临时缓存上限",
            help = "超出上限按最久未读自动清理，减少磁盘膨胀。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                PageDiskCache.MAX_MB_OPTIONS.forEach { mb ->
                    val label = when (mb) {
                        0 -> "关闭"
                        1024 -> "1G"
                        2048 -> "2G"
                        else -> "${mb}M"
                    }
                    SettingsSegmented(
                        label = label,
                        selected = pageLimitMb == mb,
                        onClick = {
                            if (pageBusy || pageLimitMb == mb) return@SettingsSegmented
                            pageLimitMb = mb
                            pageBusy = true
                            scope.launch {
                                try {
                                    repository.setPref(PageDiskCache.PREF_MAX_MB, mb.toString())
                                    val freed = withContext(Dispatchers.IO) {
                                        PageDiskCache.setMaxMb(mb)
                                        if (mb > 0) PageDiskCache.trimToLimit() else 0L
                                    }
                                    loadPageUsage()
                                    val tip = if (mb == 0) {
                                        "已关闭阅读临时缓存"
                                    } else if (freed > 0L) {
                                        "上限已设为 $label（已清理 ${DownloadManager.formatBytes(freed)}）"
                                    } else {
                                        "阅读临时缓存上限已设为 $label"
                                    }
                                    say(tip, false)
                                } finally {
                                    pageBusy = false
                                }
                            }
                        },
                    )
                }
            }
        }

        SettingsDivider()
        val cefUsageText = if (!cefLoaded) {
            "统计中…"
        } else if (!cefInstalled && cefBytes == 0L && cefCacheBytes == 0L) {
            "未安装"
        } else {
            "${DownloadManager.formatBytes(cefBytes)} 内核 · ${DownloadManager.formatBytes(cefCacheBytes)} 缓存"
        }
        SettingsRow(
            title = "浏览器内核占用",
            desc = cefUsageText,
            help = "内核路径：${cefPath.ifBlank { "首次使用浏览器功能时自动下载" }}。删除后需登录或执行脚本的源将暂停，直到重新下载内核。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (cefBusy) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                SettingsTextButton(
                    enabled = !cefBusy,
                    onClick = {
                        cefBusy = true
                        scope.launch {
                            try { loadCefStats() } finally { cefBusy = false }
                        }
                    },
                ) { MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                SettingsButton(
                    danger = true,
                    enabled = !cefBusy && cefLoaded && (cefBytes > 0 || cefCacheBytes > 0),
                    onClick = {
                        confirm(
                            "删除浏览器内核（约 ${DownloadManager.formatBytes(cefBytes + cefCacheBytes)}）。" +
                                "删掉后需要登录或需要执行脚本的源将无法使用，直到重新下载内核。" +
                                "书架、下载、阅读进度不受影响。",
                        ) {
                            cefBusy = true
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) { CefRuntime.removeRuntime() }
                                    loadCefStats()
                                    val (msg, isErr) = CefRuntime.formatRemoveFeedback(result, DownloadManager::formatBytes)
                                    say(msg, isErr)
                                } finally {
                                    cefBusy = false
                                }
                            }
                        }
                    },
                ) {
                    val active = !cefBusy && cefLoaded && (cefBytes > 0 || cefCacheBytes > 0)
                    MixText("移除内核", color = if (active) Tokens.Color.Danger else Tokens.Color.TextTertiary, fontSize = 12.5.sp)
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "数据统计与重置",
        cardKey = "storage.reset",
        summary = "清空观看时长、重置应用数据、配置目录路径",
        help = "本软件卸载时不会自动删除配置目录 $dataDir，不再使用时可手动清理。",
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "观看时长统计",
            help = "书架页统计小框记录今日与累计时长；清空后归零，书架与进度不受影响。",
        ) {
            SettingsButton(
                danger = true,
                onClick = {
                    confirm("只清除观看时长记录，书架与阅读进度不受影响。清空后无法恢复。") {
                        repository.clearReadingTime()
                        say("已清空观看时长统计", false)
                    }
                },
            ) { MixText("清空统计", color = Tokens.Color.Danger, fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "清除所有数据",
            help = "清空书架、进度、历史、统计与全部设置；已下载的漫画会保留，仍可离线阅读。",
        ) {
            var confirmWipe by remember { mutableStateOf(false) }
            var wiping by remember { mutableStateOf(false) }
            SettingsButton(danger = true, enabled = !wiping, onClick = { confirmWipe = true }) {
                MixText("清除所有数据", color = Tokens.Color.Danger, fontSize = 12.5.sp)
            }
            if (confirmWipe) {
                SettingsConfirm(
                    title = "清除所有数据？",
                    message = "书架、阅读进度、已读标记、浏览历史、阅读统计和所有设置项都会被清空，无法恢复。\n" +
                        "已下载的漫画与章节不会删除，之后仍能在下载页阅读。\n" +
                        "只清理本软件自己的数据，不会碰电脑上的其它文件。建议先做一次本地备份。",
                    confirmLabel = "全部清除",
                    onConfirm = {
                        confirmWipe = false
                        wiping = true
                        scope.launch {
                            try {
                                val (result, purged) = withContext(Dispatchers.IO) {
                                    val r = repository.clearAllUserData()
                                    AppGraph.browseHistory.clear()
                                    val p = CustomCoverStore.purgeFiles()
                                    PageDiskCache.clearAll()
                                    // CONSTRAINT: 同步清理全部独立存储凭据（Bangumi 令牌、自建书库 API Key/密码）并重载内存 Store，
                                    // 防止清空数据后旧凭据滞留磁盘或旧 AI 密钥在同会话内复活。
                                    runCatching {
                                        app.gamanga.desktop.ui.recommend.BangumiCredential.clear(
                                            app.gamanga.desktop.core.MotionPrefs.defaultNode(),
                                        )
                                    }
                                    runCatching { app.gamanga.desktop.data.SourceConfig.save(emptyMap()) }
                                    runCatching { app.gamanga.desktop.core.translate.AiTranslateStore.loadFrom(repository) }
                                    CacheStatsSnapshot.pageCacheCount = 0
                                    CacheStatsSnapshot.pageCacheBytes = 0L
                                    r to p
                                }
                                say(
                                    buildString {
                                        append("已恢复到初始状态")
                                        if (result.keptForDownloads > 0) append("（保留 ${result.keptForDownloads} 部已下载漫画）")
                                        if (purged > 0) append("，清理 $purged 个封面文件")
                                    },
                                    false,
                                )
                            } finally {
                                wiping = false
                            }
                        }
                    },
                    onDismiss = { confirmWipe = false },
                )
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "应用配置目录",
            desc = dataDir,
            help = "包含数据库、封面、下载与浏览器内核。卸载软件时不会自动删除此目录。",
        ) {
            Spacer(Modifier.width(1.dp))
        }
    }
}
