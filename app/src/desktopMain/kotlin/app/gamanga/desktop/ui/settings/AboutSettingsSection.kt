package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.AppPaths
import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.core.DiagnosticCefStatus
import app.gamanga.desktop.core.DiagnosticNativeCoreStatus
import app.gamanga.desktop.core.DiagnosticPluginSummary
import app.gamanga.desktop.core.DiagnosticsContext
import app.gamanga.desktop.core.DiagnosticsExporter
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.RenderBackend
import app.gamanga.desktop.core.UpdateCheckOutcome
import app.gamanga.desktop.core.UpdateChecker
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.core.sanitizeText
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.plugin.NativePluginBridge
import app.gamanga.desktop.plugin.PluginManager
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.NativeArchiveBridge
import app.gamanga.desktop.source.SmbLibraryConnector
import app.gamanga.desktop.source.WebDavLibraryStore
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

private val OPEN_SOURCE_COMPONENTS: List<Pair<String, String>> = listOf(
    "Compose Multiplatform" to "Apache License 2.0 · 界面框架",
    "Kotlin / kotlinx.coroutines" to "Apache License 2.0 · 语言与协程",
    "SQLDelight" to "Apache License 2.0 · 本地数据库",
    "JCEF / jcefmaven" to "BSD 3-Clause · 内嵌 Chromium",
    "QuickJS-NG / rquickjs" to "MIT · JS 插件沙箱引擎",
    "wreq / wreq-util / hickory-resolver" to "Apache 2.0 / MIT · 原生网络核与 DNS",
    "scraper / tokio / quick-xml / rayon" to "ISC / MIT / Apache 2.0 · HTML/XML 解析与并发",
    "Apache Commons Compress" to "Apache License 2.0 · 归档压缩支持",
    "Apache PDFBox" to "Apache License 2.0 · PDF 解析回退",
    "XZ for Java (tukaani)" to "Public Domain / 0BSD · LZMA/XZ 解压",
    "junrar" to "UnRAR Freeware · RAR/CBR 解压",
    "ONNX Runtime / ort" to "MIT / Apache License 2.0 · 本地 AI 推理与超分",
    "PDFium / pdfium-render" to "BSD 3-Clause / Apache License 2.0 · 原生 PDF 渲染",
    "avif-parse / rav1d / yuv" to "MPL 2.0 / BSD-2 / BSD-3 · 原生 AVIF 解码",
    "jxl-oxide / zune-jpeg / fast_image_resize" to "MIT / Apache 2.0 / Zlib · 图像解码与缩放",
    "sevenz-rust2 / zip-rs / blake3 / encoding_rs" to "Apache 2.0 / MIT / CC0 · 原生流式归档与指纹",
    "MiSans" to "小米免费商用许可 · 正文字体",
    "Inter" to "SIL OFL 1.1 · 拉丁与数字字体",
    "得意黑 Smiley Sans" to "SIL OFL 1.1 · 标题签名体",
)

@Composable
internal fun AboutSettingsSection(
    repository: LibraryRepository,
    onNotice: (String, Boolean) -> Unit,
) {
    val version = AppVersion.VERSION
    val dataDir = remember { AppPaths.defaultDataDir().toFile() }
    val logFile = remember { runCatching { File(AppLog.logPath()) }.getOrNull() }
    val javaVersion = remember { System.getProperty("java.version") ?: "未知" }
    val osName = remember { System.getProperty("os.name") ?: "未知" }
    val osArch = remember { System.getProperty("os.arch") ?: "" }

    SettingsPageHeader(
        title = "关于与诊断",
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))

    SettingsCard {
        AboutIdentity(version)
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    AboutUpdateCard(repository = repository, version = version, onNotice = onNotice)

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    AboutEnvironmentCard(
        repository = repository,
        version = version,
        dataDir = dataDir,
        logFile = logFile,
        javaVersion = javaVersion,
        osName = osName,
        osArch = osArch,
        onNotice = onNotice,
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    AboutLicensesCard()
}

@Composable
private fun AboutUpdateCard(
    repository: LibraryRepository,
    version: String,
    onNotice: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateOutcome by remember { mutableStateOf<UpdateCheckOutcome?>(null) }
    var autoCheckUpdate by remember(repository) { mutableStateOf(true) }
    var lastCheckedLabel by remember(repository) { mutableStateOf<String?>(null) }
    var cachedEtag by remember(repository) { mutableStateOf<String?>(null) }
    var cachedLatest by remember(repository) { mutableStateOf<String?>(null) }
    var ignoredVersion by remember(repository) { mutableStateOf("") }

    LaunchedEffect(repository) {
        val loaded = withContext(Dispatchers.IO) {
            val auto = repository.getPref(UpdateChecker.PREF_AUTO_CHECK) != "0"
            val ts = repository.getPref(UpdateChecker.PREF_LAST_CHECK_AT)?.toLongOrNull() ?: 0L
            val ver = repository.getPref(UpdateChecker.PREF_LAST_LATEST_VERSION)
            val etag = repository.getPref(UpdateChecker.PREF_LAST_ETAG)
            val ignored = repository.getPref(UpdateChecker.PREF_IGNORED_VERSION).orEmpty()
            val label = if (ts > 0L && !ver.isNullOrBlank()) "上次检查：v$ver" else null
            arrayOf(auto.toString(), label.orEmpty(), etag.orEmpty(), ver.orEmpty(), ignored)
        }
        autoCheckUpdate = loaded[0] == "true"
        lastCheckedLabel = loaded[1].ifBlank { null }
        cachedEtag = loaded[2].ifBlank { null }
        cachedLatest = loaded[3].ifBlank { null }
        ignoredVersion = loaded[4]
    }

    val updateSubtitle = when (val o = updateOutcome) {
        is UpdateCheckOutcome.UpToDate -> "当前已是最新版本（v${o.latestVersion}）"
        is UpdateCheckOutcome.NotModified -> "当前已是最新版本"
        is UpdateCheckOutcome.UpdateAvailable -> "发现新版本 v${o.latestVersion}${o.publishedAt?.let { " · $it" }.orEmpty()}"
        is UpdateCheckOutcome.Failed -> o.message
        null -> lastCheckedLabel ?: "未检查"
    }

    fun runUpdateCheck() {
        checkingUpdate = true
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    UpdateChecker.checkLatestConditional(version, cachedEtag = cachedEtag)
                }
                val resolved = UpdateChecker.resolveConditionalOutcome(
                    outcome = res.outcome,
                    currentVersion = version,
                    cachedLatestVersion = cachedLatest,
                )
                updateOutcome = resolved
                res.etag?.let {
                    cachedEtag = it
                    repository.setPrefAsync(UpdateChecker.PREF_LAST_ETAG, it)
                }
                when (resolved) {
                    is UpdateCheckOutcome.UpToDate -> {
                        cachedLatest = resolved.latestVersion
                        repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, resolved.checkedAt.toString())
                        repository.setPrefAsync(UpdateChecker.PREF_LAST_LATEST_VERSION, resolved.latestVersion)
                        lastCheckedLabel = "上次检查：v${resolved.latestVersion}（已是最新）"
                        onNotice("当前已是最新版本 v${resolved.latestVersion}", false)
                    }
                    is UpdateCheckOutcome.NotModified -> {
                        repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, resolved.checkedAt.toString())
                        lastCheckedLabel = "上次检查：已是最新"
                        onNotice("当前已是最新版本", false)
                    }
                    is UpdateCheckOutcome.UpdateAvailable -> {
                        cachedLatest = resolved.latestVersion
                        repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, resolved.checkedAt.toString())
                        repository.setPrefAsync(UpdateChecker.PREF_LAST_LATEST_VERSION, resolved.latestVersion)
                        lastCheckedLabel = "上次检查：发现 v${resolved.latestVersion}"
                        onNotice("发现新版本 v${resolved.latestVersion}", false)
                    }
                    is UpdateCheckOutcome.Failed -> onNotice(resolved.message, true)
                }
            } finally {
                checkingUpdate = false
            }
        }
    }

    SettingsCollapsibleCard(
        title = "版本更新",
        cardKey = "about.update",
        summary = updateSubtitle,
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "启动时自动检查更新",
        ) {
            SettingsSwitch(
                checked = autoCheckUpdate,
                onCheckedChange = { checked ->
                    autoCheckUpdate = checked
                    repository.setPrefAsync(UpdateChecker.PREF_AUTO_CHECK, if (checked) "1" else "0")
                    onNotice(
                        if (checked) "已开启启动时自动检查更新"
                        else "已关闭启动时自动检查更新",
                        false,
                    )
                },
            )
        }
        if (ignoredVersion.isNotBlank()) {
            SettingsDivider()
            SettingsRow(
                title = "已忽略版本",
                desc = "v$ignoredVersion（自动检查时将不再弹窗提醒该版本）",
            ) {
                SettingsTextButton(
                    onClick = {
                        ignoredVersion = ""
                        repository.setPrefAsync(UpdateChecker.PREF_IGNORED_VERSION, "")
                        onNotice("已清除忽略版本标记", false)
                    },
                ) { MixText("重置忽略", color = Tokens.Color.AccentText, fontSize = 12.sp) }
            }
        }
        SettingsDivider()
        SettingsStackRow(title = "检查新版本", desc = updateSubtitle) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val avail = updateOutcome as? UpdateCheckOutcome.UpdateAvailable
                if (avail != null) {
                    SettingsButton(
                        primary = true,
                        onClick = {
                            UpdateChecker.openReleasesPage(avail.releaseUrl)
                                .onFailure { onNotice("打开浏览器失败：${it.message ?: "未知错误"}", true) }
                        },
                    ) { MixText("前往发布页", color = Tokens.Color.OnAccent, fontSize = 12.5.sp) }
                }
                SettingsButton(
                    enabled = !checkingUpdate,
                    onClick = ::runUpdateCheck,
                ) { MixText(if (avail != null) "重查" else "检查更新", fontSize = 12.5.sp) }
                SettingsTextButton(
                    onClick = {
                        UpdateChecker.openReleasesPage()
                            .onFailure { onNotice("打开浏览器失败：${it.message ?: "未知错误"}", true) }
                    },
                ) { MixText("发布页", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                if (checkingUpdate) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                }
            }
            val avail = updateOutcome as? UpdateCheckOutcome.UpdateAvailable
            if (avail != null && avail.summary.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Tokens.Color.BgSunken)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    MixText(avail.summary, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
                }
            }
        }
    }
}

private data class EnvHealthSnapshot(
    val renderMode: String = RenderBackend.MODE_AUTO,
    val aiBaseReady: Boolean = false,
    val aiLoaded: Boolean = false,
    val aiLastError: String? = null,
    val gpuSafeMode: Boolean = false,
    val archiveLoaded: Boolean = false,
    val archiveAbi: Int? = null,
    val pluginCoreLoaded: Boolean = false,
    val pluginCoreAbi: Int? = null,
    val pluginLiveAllocs: Long = 0L,
    val cefInstalled: Boolean = false,
    val cefStarted: Boolean = false,
    val cefProxyDrifted: Boolean = false,
    val pluginRootPath: String = "",
    val pluginRootAscii: Boolean = true,
    val installedPluginsCount: Int = 0,
    val failedPluginsCount: Int = 0,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AboutEnvironmentCard(
    repository: LibraryRepository,
    version: String,
    dataDir: File,
    logFile: File?,
    javaVersion: String,
    osName: String,
    osArch: String,
    onNotice: (String, Boolean) -> Unit,
) {
    val mainWindow = LocalComposeWindow.current
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    var envRefreshTick by remember { mutableStateOf(0) }
    var exportingDiag by remember { mutableStateOf(false) }

    val env by produceState(EnvHealthSnapshot(), repository, envRefreshTick) {
        value = withContext(Dispatchers.IO) {
            val aiStatus = LocalOcrNativeBridge.diagnosticStatus()
            val arcStatus = NativeArchiveBridge.diagnosticStatus()
            val plgStatus = NativePluginBridge.diagnosticStatus()
            val cefStatus = CefRuntime.diagnosticStatus()
            val pluginList = PluginManager.plugins.value
            val root = PluginPaths.rootDir()
            EnvHealthSnapshot(
                renderMode = RenderBackend.normalizePrefMode(repository.getPref(RenderBackend.PREF_HW_ACCEL)),
                aiBaseReady = LocalOcrPluginManager.isBaseReady(),
                aiLoaded = aiStatus.loaded,
                aiLastError = aiStatus.lastFailure,
                gpuSafeMode = aiStatus.gpuSafeMode,
                archiveLoaded = arcStatus.loaded,
                archiveAbi = arcStatus.abiVersion,
                pluginCoreLoaded = plgStatus.loaded,
                pluginCoreAbi = plgStatus.abiVersion,
                pluginLiveAllocs = plgStatus.liveAllocs,
                cefInstalled = cefStatus.installed,
                cefStarted = cefStatus.started,
                cefProxyDrifted = cefStatus.proxyDrifted,
                pluginRootPath = root.absolutePath,
                pluginRootAscii = PluginPaths.isPureAsciiPath(root.absolutePath),
                installedPluginsCount = pluginList.size,
                failedPluginsCount = pluginList.count { !it.loadError.isNullOrBlank() },
            )
        }
    }

    var renderMode by remember(env.renderMode) { mutableStateOf(env.renderMode) }
    var renderBackend by remember { mutableStateOf(RenderBackend.describe(mainWindow)) }
    var hardware by remember { mutableStateOf(RenderBackend.isHardware(mainWindow)) }

    LaunchedEffect(mainWindow) {
        repeat(6) {
            val desc = RenderBackend.describe(mainWindow)
            renderBackend = desc
            hardware = RenderBackend.isHardware(mainWindow)
            if (desc != "初始化中…") return@LaunchedEffect
            delay(300)
        }
    }

    val buildInfo = remember(version, javaVersion, osName, osArch, dataDir.absolutePath) {
        sanitizeText(
            "${AppVersion.NAME_ZH} $version (${AppVersion.NAME_EN})\n" +
                "Java $javaVersion\n$osName $osArch\n数据目录：${dataDir.absolutePath}",
        )
    }

    fun openPathAsync(target: File?) {
        if (target == null) {
            onNotice("路径不可用", true)
            return
        }
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    target.mkdirs()
                    if (java.awt.Desktop.isDesktopSupported()) {
                        java.awt.Desktop.getDesktop().open(target)
                    } else {
                        error("当前系统不支持打开目录")
                    }
                }.exceptionOrNull()
            }
            if (err != null) onNotice("打开失败：${err.message ?: "未知错误"}", true)
        }
    }

    fun ensureZipSuffix(file: File): File =
        if (file.name.endsWith(".zip", ignoreCase = true)) file
        else File(file.parentFile, "${file.name}.zip")

    fun runDiagExport(rawDest: File) {
        val destFile = ensureZipSuffix(rawDest)
        exportingDiag = true
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val proxy = Http.currentProxy()
                    val (pageCount, pageBytes) = PageDiskCache.usage()
                    val (coverCount, coverBytes) = CoverCache.usage()
                    val stats = repository.readingStats()
                    val aiDiag = LocalOcrNativeBridge.diagnosticStatus()
                    val arcDiag = NativeArchiveBridge.diagnosticStatus()
                    val plgDiag = NativePluginBridge.diagnosticStatus()
                    val cefDiag = CefRuntime.diagnosticStatus()
                    val root = PluginPaths.rootDir()
                    val pluginUpdates = PluginManager.availableUpdates.value
                    val aiSettings = AiTranslateStore.settings.value
                    val rawSources = SourceConfig.rawSnapshot()
                    val selfHostedCounts = buildMap {
                        rawSources.keys.forEach { srcId ->
                            val proto = srcId.raw.uppercase()
                            put(proto, (get(proto) ?: 0) + 1)
                        }
                    }
                    val dbFile = dataDir.resolve("gamanga.db").toPath()
                    val walFile = dataDir.resolve("gamanga.db-wal").toPath()
                    val ctx = DiagnosticsContext(
                        version = version,
                        renderBackend = renderBackend,
                        proxyEnabled = proxy.enabled,
                        proxyProtocol = proxy.protocol,
                        shelfCount = stats.libraryCount,
                        downloadedChapters = stats.downloadedChapterCount,
                        pageCacheCount = pageCount,
                        pageCacheBytes = pageBytes,
                        coverCount = coverCount,
                        coverBytes = coverBytes,
                        pureLocalMode = AppModeStore.current().pureLocalMode,
                        dbSchemaVersion = GamangaDatabaseFactory.latestMigrationVersion(),
                        dbJournalMode = "WAL",
                        dbSizeBytes = runCatching { Files.size(dbFile) }.getOrDefault(0L),
                        dbWalSizeBytes = runCatching { Files.size(walFile) }.getOrDefault(0L),
                        pluginRootCustom = PluginPaths.currentCustomRoot() != null,
                        pluginRootPureAscii = PluginPaths.isPureAsciiPath(root.absolutePath),
                        pluginRootWritable = PluginPaths.isWritableDirCandidate(root),
                        pluginLifecycleState = PluginManager.lifecycleState.value.name,
                        plugins = PluginManager.plugins.value.map { p ->
                            DiagnosticPluginSummary(
                                key = p.key,
                                version = p.version,
                                minAppVersion = p.minAppVersion,
                                enabled = p.enabled,
                                loaded = p.loaded,
                                requiresBrowser = p.requiresBrowser,
                                hasAccount = p.hasAccount,
                                isLogged = p.isLogged,
                                hasUpdate = p.key in pluginUpdates,
                                lastError = p.loadError,
                            )
                        },
                        subscribedRepos = PluginManager.savedRepositories.value,
                        perSourceProxyCount = app.gamanga.desktop.source.SourceRegistry.allRemoteAdapters()
                            .count { adapter -> repository.getPref("proxy.source.${adapter.id.raw}.mode") != null },
                        nativeCores = listOf(
                            DiagnosticNativeCoreStatus(
                                name = "ai-core",
                                loaded = aiDiag.loaded,
                                abiVersion = aiDiag.abiVersion,
                                detail = "gpuSafeMode=${aiDiag.gpuSafeMode}",
                                lastError = aiDiag.lastFailure,
                            ),
                            DiagnosticNativeCoreStatus(
                                name = "archive-core",
                                loaded = arcDiag.loaded,
                                abiVersion = arcDiag.abiVersion,
                                detail = "pdf=${arcDiag.pdfBackendStatus} archive=${arcDiag.archiveReady} pack=${arcDiag.packAndImageReady}",
                                lastError = arcDiag.lastError,
                            ),
                            DiagnosticNativeCoreStatus(
                                name = "plugin-core",
                                loaded = plgDiag.loaded,
                                abiVersion = plgDiag.abiVersion,
                                lastError = plgDiag.lastError,
                                liveAllocs = plgDiag.liveAllocs,
                            ),
                        ),
                        cefStatus = DiagnosticCefStatus(
                            installed = cefDiag.installed,
                            started = cefDiag.started,
                            startupStage = cefDiag.startupStage,
                            pureAsciiPath = cefDiag.pureAsciiPath,
                            proxyDrifted = cefDiag.proxyDrifted,
                            runtimeBytes = cefDiag.runtimeBytes,
                            cacheBytes = cefDiag.cacheBytes,
                        ),
                        aiTranslateMode = if (aiSettings.isFreeMode) "free" else "custom_api",
                        aiTranslateProvider = aiSettings.provider.name,
                        installedOcrPacks = LocalOcrPackId.entries
                            .filter { LocalOcrPluginManager.isPackInstalled(it) }
                            .map { it.name },
                        installedUpscaleModels = UpscaleModelId.entries
                            .filter { MangaUpscalePluginManager.isModelInstalled(it) }
                            .map { it.name },
                        gpuSafeMode = aiDiag.gpuSafeMode,
                        selfHostedSummary = selfHostedCounts,
                        webdavMountCount = WebDavLibraryStore.mountsFlow.value.size,
                        smbActiveLeaseCount = SmbLibraryConnector.activeWatchRootLeaseCount(),
                    )
                    DiagnosticsExporter.exportZip(destFile.toPath(), ctx)
                }
                onNotice(
                    "已导出诊断包（${DownloadManager.formatBytes(res.sizeBytes)}）：${res.path.fileName}",
                    false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onNotice("导出诊断包失败：${t.message ?: "未知错误"}", true)
            } finally {
                exportingDiag = false
            }
        }
    }

    val aiStatusText = when {
        !env.aiBaseReady -> "未安装底座"
        !env.aiLastError.isNullOrBlank() && !env.aiLoaded -> "加载失败"
        env.gpuSafeMode -> "GPU 熔断（CPU 模式）"
        env.aiLoaded -> "进程内 DirectML 就绪"
        else -> "底座已安装（待按需加载）"
    }
    val aiStatusColor = when {
        !env.aiBaseReady -> Tokens.Color.TextTertiary
        !env.aiLastError.isNullOrBlank() && !env.aiLoaded -> Tokens.Color.Danger
        env.gpuSafeMode -> Tokens.Color.Warning
        else -> Tokens.Color.Success
    }

    SettingsCollapsibleCard(
        title = "运行环境与诊断",
        cardKey = "about.diagnostics",
        summary = "$renderBackend · $aiStatusText",
        statusColor = if (env.gpuSafeMode || hardware == false || env.failedPluginsCount > 0) {
            Tokens.Color.Warning
        } else {
            Tokens.Color.Success
        },
        defaultExpanded = true,
    ) {
        SettingsRow("当前渲染后端", renderBackend) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(7.dp).background(
                        when (hardware) {
                            true -> Tokens.Color.Success
                            false -> Tokens.Color.Warning
                            null -> Tokens.Color.TextTertiary
                        },
                        CircleShape,
                    )
                )
                Spacer(Modifier.width(7.dp))
                MixText(
                    when (hardware) {
                        true -> "GPU"
                        false -> "CPU"
                        null -> "识别中"
                    },
                    color = Tokens.Color.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "窗口渲染后端",
            help = "默认 Direct3D 性能最好；若核显偶发卡死或驱动超时，可切到 OpenGL 或软件渲染（重启生效）。",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    RenderBackend.MODE_AUTO to "自动（Direct3D）",
                    RenderBackend.MODE_OPENGL to "OpenGL（兼容）",
                    RenderBackend.MODE_SOFTWARE to "软件渲染",
                ).forEach { (mode, label) ->
                    SettingsSegmented(
                        label = label,
                        selected = renderMode == mode,
                        onClick = {
                            if (renderMode == mode) return@SettingsSegmented
                            renderMode = mode
                            repository.setPrefAsync(RenderBackend.PREF_HW_ACCEL, mode)
                            onNotice("已切换为「$label」· 重启程序后生效", false)
                        },
                    )
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "AI 推理引擎（GPU 熔断保护）",
            desc = aiStatusText,
            help = "OCR、擦除与超分共用本地推理引擎。若显卡驱动异常崩溃会自动回退 CPU，更新驱动后可在此恢复。",
        ) {
            if (env.gpuSafeMode) {
                SettingsButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { LocalOcrNativeBridge.gpuSentinel.resetSafeMode() }
                            envRefreshTick += 1
                            onNotice("已重置 GPU 保护状态，下次推理将重新尝试 DirectML", false)
                        }
                    },
                ) { MixText("恢复 GPU", fontSize = 12.sp) }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).background(aiStatusColor, CircleShape))
                    Spacer(Modifier.width(7.dp))
                    MixText(
                        if (env.aiBaseReady) "可用" else "未安装",
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                    )
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "核心运行组件体检",
            desc = buildString {
                append("归档核：${if (env.archiveLoaded) "v${env.archiveAbi}" else "JVM 回退"}")
                append(" · 插件核：${if (env.pluginCoreLoaded) "v${env.pluginCoreAbi}（alloc=${env.pluginLiveAllocs}）" else "待加载"}")
                append(" · JCEF：${if (env.cefStarted) "已启动" else if (env.cefInstalled) "已安装" else "未安装"}")
                if (env.cefProxyDrifted) append("（代理已变更需重启）")
                append(" · 插件：${env.installedPluginsCount}")
                if (env.failedPluginsCount > 0) append("（${env.failedPluginsCount} 异常）")
            },
        ) {
            SettingsTextButton(onClick = { envRefreshTick += 1 }) {
                MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
            }
        }
        SettingsDivider()
        SettingsRow("运行环境", "Java $javaVersion · $osName $osArch") { Spacer(Modifier.width(1.dp)) }
        SettingsDivider()
        SettingsRow(
            title = "数据、日志与插件目录",
            desc = "${dataDir.absolutePath} · 插件根目录：${env.pluginRootPath.ifBlank { "探测中…" }}${if (env.pluginRootAscii) "" else "（非纯英文）"}",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsButton(onClick = { openPathAsync(dataDir) }) { MixText("数据目录", fontSize = 12.sp) }
                SettingsButton(onClick = { openPathAsync(logFile?.parentFile) }) { MixText("日志目录", fontSize = 12.sp) }
                SettingsButton(
                    onClick = {
                        scope.launch {
                            val dir = withContext(Dispatchers.IO) { PluginPaths.ensureSubdirs() }
                            openPathAsync(dir)
                        }
                    },
                ) { MixText("插件目录", fontSize = 12.sp) }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "问题反馈与诊断包",
            help = "打包日志、环境状态与崩溃记录为 ZIP，会自动隐去登录态、密钥和本机路径。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsTextButton(
                    onClick = {
                        runCatching {
                            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                java.awt.datatransfer.StringSelection(buildInfo),
                                null,
                            )
                        }
                        onNotice("已复制脱敏版本信息", false)
                    },
                ) { MixText("复制版本信息", color = Tokens.Color.TextSecondary, fontSize = 12.sp) }
                SettingsButton(
                    enabled = !exportingDiag,
                    onClick = {
                        val stamp = LocalDateTime.now()
                            .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                        val defaultName = "gamanga-diagnostics-$stamp.zip"
                        pickFileAsync(
                            fileDialog = fileDialog,
                            mode = AppFileDialogMode.SAVE_FILE,
                            title = "导出脱敏诊断包",
                            confirmText = "保存诊断包",
                            defaultFileName = defaultName,
                            extensions = setOf("zip"),
                            scopeKey = "diagnostics",
                            scope = scope,
                            onPicked = ::runDiagExport,
                        )
                    },
                ) { MixText("导出诊断包", fontSize = 12.5.sp) }
                if (exportingDiag) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                }
            }
        }
    }
}

@Composable
private fun AboutLicensesCard() {
    var showLicense by remember { mutableStateOf(false) }
    var licenseText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(showLicense) {
        if (showLicense && licenseText == null) {
            licenseText = withContext(Dispatchers.IO) {
                runCatching {
                    AboutSettingsSectionMarker::class.java
                        .getResourceAsStream("/LICENSE")
                        ?.bufferedReader()
                        ?.use { it.readText() }
                }.getOrNull() ?: "没有找到许可文件。"
            }
        }
    }

    SettingsCollapsibleCard(
        title = "许可与第三方组件",
        cardKey = "about.licenses",
        summary = "Apache License 2.0 · ${OPEN_SOURCE_COMPONENTS.size} 个开源组件与字体",
        defaultExpanded = false,
    ) {
        SettingsRow("开源许可", "Apache License 2.0 · 允许修改与再分发") {
            SettingsButton(onClick = { showLicense = true }) { MixText("查看", fontSize = 12.5.sp) }
        }
        OPEN_SOURCE_COMPONENTS.forEach { (name, lic) ->
            SettingsDivider()
            AboutComponent(name, lic)
        }
    }

    if (showLicense) {
        Dialog(onDismissRequest = { showLicense = false }) {
            val shape = RoundedCornerShape(Tokens.Radius.Dialog)
            Column(
                Modifier
                    .widthIn(min = 420.dp, max = 580.dp)
                    .shadow(24.dp, shape, clip = false, ambientColor = Color(0x18000000), spotColor = Color(0x28000000))
                    .clip(shape)
                    .background(Tokens.Color.PanelCanvas)
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                MixText(
                    "Apache License 2.0",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                        .background(Tokens.Color.PanelCard)
                        .padding(14.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    MixText(licenseText ?: "读取中…", color = Tokens.Color.TextSecondary, fontSize = 11.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    SettingsButton(onClick = { showLicense = false }) { MixText("关闭", fontSize = 12.5.sp) }
                }
            }
        }
    }
}

private object AboutSettingsSectionMarker

@Composable
private fun AboutIdentity(version: String) {
    val icon = remember { brandImage("brand/logo-badge-512.png") }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Tokens.Layout.SettingsCardPaddingH, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Image(
                bitmap = icon,
                contentDescription = null,
                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)),
            )
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f)) {
            MixText(
                AppVersion.NAME_ZH,
                fontSize = 17.sp,
                color = Tokens.Color.TextPrimary,
                style = LocalTextStyle.current.copy(fontWeight = FontWeight.SemiBold),
            )
            Spacer(Modifier.height(3.dp))
            MixText("Gamanga · 桌面漫画阅读器", fontSize = 12.sp, color = Tokens.Color.TextSecondary)
        }
        MixText(version, color = Tokens.Color.TextTertiary, fontSize = 12.sp)
    }
}

@Composable
private fun AboutComponent(name: String, license: String) {
    Row(
        Modifier.fillMaxWidth().padding(
            horizontal = Tokens.Layout.SettingsCardPaddingH,
            vertical = Tokens.Layout.SettingsRowPaddingV,
        ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MixText(name, fontSize = 13.sp, color = Tokens.Color.TextPrimary, modifier = Modifier.weight(1f))
        MixText(license, fontSize = 11.5.sp, color = Tokens.Color.TextTertiary)
    }
}

private fun brandImage(path: String): ImageBitmap? = runCatching {
    val stream = object {}.javaClass.classLoader?.getResourceAsStream(path) ?: return null
    val bytes = stream.use { it.readBytes() }
    org.jetbrains.skia.Image.makeFromEncoded(bytes).use { it.toComposeImageBitmap() }
}.getOrNull()
