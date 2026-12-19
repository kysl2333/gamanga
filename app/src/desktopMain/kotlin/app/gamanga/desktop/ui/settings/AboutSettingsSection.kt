package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.core.DiagnosticsContext
import app.gamanga.desktop.core.DiagnosticsExporter
import app.gamanga.desktop.core.RenderBackend
import app.gamanga.desktop.core.UpdateCheckOutcome
import app.gamanga.desktop.core.UpdateChecker
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.shell.LocalComposeWindow
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun AboutSettingsSection(
    repository: LibraryRepository,
    onNotice: (String, Boolean) -> Unit,
) {
    val version = AppVersion.VERSION
    val dataDir = remember {
        File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "Gamanga")
    }
    val logFile = remember { runCatching { File(AppLog.logPath()) }.getOrNull() }
    var showLicense by remember { mutableStateOf(false) }
    var licenseText by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(showLicense) {
        if (showLicense && licenseText == null) {
            licenseText = withContext(Dispatchers.IO) {
                runCatching {
                    javaClass.getResourceAsStream("/LICENSE")?.bufferedReader()?.use { it.readText() }
                }.getOrNull() ?: "没有找到许可文件。"
            }
        }
    }
    val javaVersion = System.getProperty("java.version") ?: "未知"
    val osName = System.getProperty("os.name") ?: "未知"
    val osArch = System.getProperty("os.arch") ?: ""
    val buildInfo = "${AppVersion.NAME_ZH} $version (${AppVersion.NAME_EN})\nJava $javaVersion\n$osName $osArch\n数据目录：${dataDir.absolutePath}"

    val mainWindow = LocalComposeWindow.current
    val updateScope = rememberCoroutineScope()
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateOutcome by remember { mutableStateOf<UpdateCheckOutcome?>(null) }
    var autoCheckUpdate by remember(repository) {
        mutableStateOf(repository.getPref(UpdateChecker.PREF_AUTO_CHECK) != "0")
    }
    var lastCheckedLabel by remember {
        val ts = repository.getPref(UpdateChecker.PREF_LAST_CHECK_AT)?.toLongOrNull() ?: 0L
        val ver = repository.getPref(UpdateChecker.PREF_LAST_LATEST_VERSION)
        mutableStateOf(
            if (ts > 0L && !ver.isNullOrBlank()) "上次检查：v$ver" else null
        )
    }
    var hwAccel by remember { mutableStateOf(repository.getPref(RenderBackend.PREF_HW_ACCEL) != "0") }
    var renderBackend by remember { mutableStateOf(RenderBackend.describe(mainWindow)) }
    var hardware by remember { mutableStateOf(RenderBackend.isHardware(mainWindow)) }
    var gpuSafeMode by remember { mutableStateOf(LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode()) }

    LaunchedEffect(mainWindow) {
        delay(300)
        renderBackend = RenderBackend.describe(mainWindow)
        hardware = RenderBackend.isHardware(mainWindow)
    }

    fun openPath(target: File?) {
        if (target == null) {
            onNotice("路径不可用", true)
            return
        }
        runCatching {
            target.mkdirs()
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(target)
            } else {
                error("当前系统不支持打开目录")
            }
        }.onFailure { onNotice("打开失败：${it.message ?: "未知错误"}", true) }
    }

    SettingsPageHeader(
        title = "关于与诊断",
        help = "查看应用版本、渲染与 AI 推理引擎状态、导出脱敏诊断包以及开源许可。",
    )

    Spacer(Modifier.height(16.dp))

    SettingsCard {
        AboutIdentity(version)
    }

    Spacer(Modifier.height(12.dp))

    val updateSubtitle = when (val o = updateOutcome) {
        is UpdateCheckOutcome.UpToDate -> "当前已是最新版本（v${o.latestVersion}）"
        is UpdateCheckOutcome.NotModified -> "当前已是最新版本"
        is UpdateCheckOutcome.UpdateAvailable -> "发现新版本 v${o.latestVersion}${o.publishedAt?.let { " · $it" }.orEmpty()}"
        is UpdateCheckOutcome.Failed -> o.message
        null -> lastCheckedLabel ?: "未检查"
    }

    SettingsCollapsibleCard(
        title = "版本更新",
        cardKey = "about.update",
        summary = updateSubtitle,
        help = "检查 GitHub 公开 Release 是否有新版本，仅跳转浏览器下载，不保存任何账号凭据。",
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "启动时自动检查更新",
            help = "默认开启。在正常联网模式下启动 3.5 秒后静默检查一次（24 小时冷却 + ETag 条件请求），发现新版本会在底部温和提醒；纯本地看书模式下自动跳过。",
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
        SettingsDivider()
        SettingsStackRow(title = "检查新版本", desc = updateSubtitle) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                fun runUpdateCheck() {
                    checkingUpdate = true
                    updateScope.launch {
                        try {
                            val res = withContext(Dispatchers.IO) { UpdateChecker.checkLatest(version) }
                            updateOutcome = res
                            when (res) {
                                is UpdateCheckOutcome.UpToDate -> {
                                    repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, res.checkedAt.toString())
                                    repository.setPrefAsync(UpdateChecker.PREF_LAST_LATEST_VERSION, res.latestVersion)
                                    lastCheckedLabel = "上次检查：v${res.latestVersion}（已是最新）"
                                    onNotice("当前已是最新版本 v${res.latestVersion}", false)
                                }
                                is UpdateCheckOutcome.NotModified -> {
                                    repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, res.checkedAt.toString())
                                    lastCheckedLabel = "上次检查：已是最新"
                                    onNotice("当前已是最新版本", false)
                                }
                                is UpdateCheckOutcome.UpdateAvailable -> {
                                    repository.setPrefAsync(UpdateChecker.PREF_LAST_CHECK_AT, res.checkedAt.toString())
                                    repository.setPrefAsync(UpdateChecker.PREF_LAST_LATEST_VERSION, res.latestVersion)
                                    lastCheckedLabel = "上次检查：发现 v${res.latestVersion}"
                                    onNotice("发现新版本 v${res.latestVersion}", false)
                                }
                                is UpdateCheckOutcome.Failed -> onNotice(res.message, true)
                            }
                        } finally {
                            checkingUpdate = false
                        }
                    }
                }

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
                    onClick = { runUpdateCheck() },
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

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "运行环境与诊断",
        cardKey = "about.diagnostics",
        summary = "$renderBackend · ${if (gpuSafeMode) "AI GPU 安全模式" else "AI 引擎正常"}",
        help = "查看图形渲染后端、进程内 AI 引擎健康状态、打开日志/数据目录，或导出脱敏诊断包。",
        statusColor = if (gpuSafeMode || hardware == false) Tokens.Color.Warning else Tokens.Color.Success,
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
            title = "窗口硬件加速",
            help = "默认开启（Direct3D）。关掉后改用 CPU 光栅：画面一样，但滚动和翻页更吃 CPU。改动需重启程序生效。",
        ) {
            SettingsSwitch(
                checked = hwAccel,
                onCheckedChange = { on ->
                    hwAccel = on
                    repository.setPref(RenderBackend.PREF_HW_ACCEL, if (on) "1" else "0")
                    onNotice(
                        if (on) "已开启硬件加速 · 重启程序后生效" else "已关闭硬件加速（软件渲染）· 重启程序后生效",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "AI 推理引擎（GPU 熔断保护）",
            desc = if (gpuSafeMode) "已切入 CPU 兼容模式" else "DirectML 正常就绪",
            help = "OCR 与超分共用进程内 DLL 引擎。若显卡驱动曾导致硬崩溃，熔断哨兵会自动回退 CPU；更新驱动后可在此一键重置。",
        ) {
            if (gpuSafeMode) {
                SettingsButton(
                    onClick = {
                        LocalOcrNativeBridge.gpuSentinel.resetSafeMode()
                        gpuSafeMode = LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode()
                        onNotice("已重置 GPU 保护状态，下次推理将重新尝试 DirectML", false)
                    },
                ) { MixText("恢复 GPU", fontSize = 12.sp) }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).background(Tokens.Color.Success, CircleShape))
                    Spacer(Modifier.width(7.dp))
                    MixText("正常", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
                }
            }
        }
        SettingsDivider()
        SettingsRow("运行环境", "Java $javaVersion · $osName $osArch") { Spacer(Modifier.width(1.dp)) }
        SettingsDivider()
        SettingsRow("数据与日志目录", dataDir.absolutePath) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsButton(onClick = { openPath(dataDir) }) { MixText("数据目录", fontSize = 12.sp) }
                SettingsButton(onClick = { openPath(logFile?.parentFile) }) { MixText("日志目录", fontSize = 12.sp) }
            }
        }
        SettingsDivider()
        val diagScope = rememberCoroutineScope()
        val diagFileDialog = LocalFileDialogState.current
        var exportingDiag by remember { mutableStateOf(false) }
        SettingsRow(
            title = "问题反馈与诊断包",
            help = "打包脱敏日志、运行环境与源站结构为 ZIP，自动隐去登录态与本机路径。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsTextButton(
                    onClick = {
                        runCatching {
                            java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                java.awt.datatransfer.StringSelection(buildInfo), null
                            )
                        }
                        onNotice("已复制版本信息", false)
                    }
                ) { MixText("复制版本信息", color = Tokens.Color.TextSecondary, fontSize = 12.sp) }
                fun runDiagExport(destFile: File) {
                    exportingDiag = true
                    diagScope.launch {
                        try {
                            val res = withContext(Dispatchers.IO) {
                                val proxy = Http.currentProxy()
                                val (pageCount, pageBytes) = PageDiskCache.usage()
                                val (coverCount, coverBytes) = CoverCache.usage()
                                val stats = repository.readingStats()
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
                                )
                                DiagnosticsExporter.exportZip(destFile.toPath(), ctx)
                            }
                            onNotice(
                                "已导出诊断包（${DownloadManager.formatBytes(res.sizeBytes)}）：${res.path.fileName}",
                                false,
                            )
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            onNotice("导出诊断包失败：${t.message ?: "未知错误"}", true)
                        } finally {
                            exportingDiag = false
                        }
                    }
                }
                SettingsButton(
                    enabled = !exportingDiag,
                    onClick = {
                        val stamp = java.time.LocalDateTime.now()
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                        val defaultName = "gamanga-diagnostics-$stamp.zip"
                        val dlg = diagFileDialog
                        if (dlg != null) {
                            dlg.open(
                                AppFileDialogRequest(
                                    mode = AppFileDialogMode.SAVE_FILE,
                                    title = "导出脱敏诊断包",
                                    confirmText = "保存诊断包",
                                    extensions = setOf("zip"),
                                    defaultFileName = defaultName,
                                    scopeKey = "diagnostics",
                                    onPickFiles = { files -> files.firstOrNull()?.let(::runDiagExport) },
                                )
                            )
                        } else {
                            val picked = showFileDialog(
                                java.awt.FileDialog.SAVE,
                                defaultName,
                            ) { it.endsWith(".zip", ignoreCase = true) } ?: return@SettingsButton
                            val destFile = if (picked.name.endsWith(".zip", ignoreCase = true)) {
                                picked
                            } else {
                                File(picked.parentFile, "${picked.name}.zip")
                            }
                            runDiagExport(destFile)
                        }
                    },
                ) { MixText("导出诊断包", fontSize = 12.5.sp) }
                if (exportingDiag) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "许可与第三方组件",
        cardKey = "about.licenses",
        summary = "Apache License 2.0 · 15 个开源组件与字体",
        help = "本程序不提供、不托管、不分发任何漫画内容，仅作为本地阅读与管理工具。",
        defaultExpanded = false,
    ) {
        SettingsRow("开源许可", "Apache License 2.0 · 允许修改与再分发") {
            SettingsButton(onClick = { showLicense = true }) { MixText("查看", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        AboutComponent("Compose Multiplatform", "Apache License 2.0 · 界面框架")
        SettingsDivider()
        AboutComponent("Kotlin / kotlinx.coroutines", "Apache License 2.0 · 语言与协程")
        SettingsDivider()
        AboutComponent("SQLDelight", "Apache License 2.0 · 本地数据库")
        SettingsDivider()
        AboutComponent("JCEF / jcefmaven", "BSD 3-Clause · 内嵌 Chromium")
        SettingsDivider()
        AboutComponent("Apache Commons Compress", "Apache License 2.0 · 归档压缩支持")
        SettingsDivider()
        AboutComponent("Apache PDFBox", "Apache License 2.0 · PDF 解析回退")
        SettingsDivider()
        AboutComponent("XZ for Java (tukaani)", "Public Domain / 0BSD · LZMA/XZ 解压")
        SettingsDivider()
        AboutComponent("junrar", "UnRAR Freeware · RAR/CBR 解压")
        SettingsDivider()
        AboutComponent("ONNX Runtime / ort", "MIT / Apache License 2.0 · 本地 AI 推理与超分")
        SettingsDivider()
        AboutComponent("PDFium / pdfium-render", "BSD 3-Clause / Apache License 2.0 · 原生 PDF 渲染")
        SettingsDivider()
        AboutComponent("jxl-oxide / image / fast_image_resize", "MIT / Apache License 2.0 · 图像解码与缩放")
        SettingsDivider()
        AboutComponent("sevenz-rust2 / zip-rs / encoding_rs", "Apache License 2.0 / MIT · 原生流式归档引擎")
        SettingsDivider()
        AboutComponent("MiSans", "小米免费商用许可 · 正文字体")
        SettingsDivider()
        AboutComponent("Inter", "SIL OFL 1.1 · 拉丁与数字字体")
        SettingsDivider()
        AboutComponent("得意黑 Smiley Sans", "SIL OFL 1.1 · 标题签名体")
    }

    if (showLicense) {
        AlertDialog(
            onDismissRequest = { showLicense = false },
            shape = RoundedCornerShape(20.dp),
            containerColor = Tokens.Color.BgElevatedSolid,
            tonalElevation = 0.dp,
            title = { MixText("Apache License 2.0", style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold)) },
            text = {
                Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                    MixText(licenseText ?: "读取中…", color = Tokens.Color.TextSecondary, fontSize = 11.sp)
                }
            },
            confirmButton = {
                SettingsButton(onClick = { showLicense = false }) { MixText("关闭", fontSize = 12.5.sp) }
            },
        )
    }
}

@Composable
private fun AboutIdentity(version: String) {
    val icon = remember { brandImage("brand/logo-badge-512.png") }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp),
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
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 11.dp),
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
