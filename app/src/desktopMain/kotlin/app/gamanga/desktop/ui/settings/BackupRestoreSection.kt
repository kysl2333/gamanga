package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.data.backup.MAX_MIHON_COMPRESSED_BYTES
import app.gamanga.desktop.data.backup.MihonImportPreview
import app.gamanga.desktop.data.backup.MihonImportProgress
import app.gamanga.desktop.data.backup.MihonImportReport
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.joinRelativePath
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BackupRestoreSection(
    repository: LibraryRepository,
    backupManager: BackupManager,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    var url by remember { mutableStateOf(repository.getPref(WebDavClient.PREF_URL) ?: "") }
    var user by remember { mutableStateOf(repository.getPref(WebDavClient.PREF_USER) ?: "") }
    var pass by remember {
        mutableStateOf(SourceConfig.unprotectSecret(repository.getPref(WebDavClient.PREF_PASS) ?: ""))
    }
    var dir by remember {
        mutableStateOf(WebDavClient.resolveConfiguredDir(repository.getPref(WebDavClient.PREF_DIR)))
    }
    var localBusy by remember { mutableStateOf(false) }
    var webdavBusy by remember { mutableStateOf(false) }
    var backups by remember { mutableStateOf<List<WebDavEntry>>(emptyList()) }
    var autoSyncOnExit by remember(repository) {
        mutableStateOf(repository.getPref(BackupManager.PREF_AUTO_SYNC_ON_EXIT) == "1")
    }
    var pendingDeleteBackup by remember { mutableStateOf<WebDavEntry?>(null) }
    var pendingForceBackup by remember { mutableStateOf(false) }
    var pendingCloudRestore by remember { mutableStateOf<WebDavEntry?>(null) }
    var pendingLocalRestoreFile by remember { mutableStateOf<java.io.File?>(null) }
    var listJob by remember { mutableStateOf<Job?>(null) }
    var listGen by remember { mutableStateOf(0L) }

    var mihonBytes by remember { mutableStateOf<ByteArray?>(null) }
    var mihonPreview by remember { mutableStateOf<MihonImportPreview?>(null) }
    var mihonBusy by remember { mutableStateOf(false) }
    var mihonResult by remember { mutableStateOf<MihonImportReport?>(null) }
    var mihonProgress by remember { mutableStateOf<MihonImportProgress?>(null) }
    var mihonJob by remember { mutableStateOf<Job?>(null) }

    val client = remember(url, user, pass, dir) { WebDavClient(url.trim(), user.trim(), pass, dir.trim()) }

    fun refreshList(silentError: Boolean = false) {
        if (url.isBlank()) return
        listJob?.cancel()
        val gen = ++listGen
        val reqClient = client
        val reqUrl = url.trim()
        listJob = scope.launch {
            suspendRunCatching { withContext(Dispatchers.IO) { reqClient.list() } }
                .onSuccess { if (gen == listGen) backups = it }
                .onFailure {
                    if (gen != listGen) return@onFailure
                    backups = emptyList()
                    if (!silentError) {
                        say("读取云端列表失败：${it.message ?: "未知错误"}", true)
                    }
                    AppLog.w("WebDav", "list failed url=$reqUrl", it)
                }
        }
    }

    LaunchedEffect(Unit) { refreshList(silentError = true) }

    fun doBackup(force: Boolean) {
        webdavBusy = true
        say(if (force) "正在强制覆盖云端…" else "正在导出并上传…", false)
        scope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    backupManager.backupToWebDav(client, force = force)
                }
                val sizeKb = report.sizeBytes / 1024
                val del = if (report.deleted.isEmpty()) "" else "；清理旧时间戳备份 ${report.deleted.size} 份"
                say("已覆盖 ${report.fileName}（$sizeKb KB）$del", false)
                AppLog.i("WebDav", "backup ok name=${report.fileName} bytes=${report.sizeBytes}")
                refreshList()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("备份失败：${e.message ?: "未知错误"}", true)
                AppLog.e("WebDav", "backup failed url=${url.trim()}", e)
            } finally {
                webdavBusy = false
            }
        }
    }

    fun runExportBackup(target: java.io.File) {
        localBusy = true
        scope.launch {
            try {
                val bytes = backupManager.exportBackup()
                withContext(Dispatchers.IO) { target.writeBytes(bytes) }
                say("已导出到 ${target.absolutePath}", false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("导出失败：${e.message ?: "未知错误"}", true)
            } finally {
                localBusy = false
            }
        }
    }

    fun runRestoreBackup(f: java.io.File) {
        localBusy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    BackupManager.readFileBounded(f, BackupManager.MAX_COMPRESSED_BACKUP_BYTES, "备份文件")
                }
                val report = backupManager.restoreBackup(bytes, skipDeviceLocalPrefs = true)
                val compatSuffix = report.compatibility.summaryText()?.let { " · $it" } ?: ""
                say(
                    "已恢复：${report.mangaCount} 部漫画、${report.chapterCount} 章、" +
                        "${report.progressCount} 条进度、${report.prefsCount} 项设置$compatSuffix",
                    false,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("恢复失败：${e.message ?: "文件不是合法备份"}", true)
            } finally {
                localBusy = false
            }
        }
    }

    fun runExportSettingsJson(target: java.io.File) {
        localBusy = true
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    SettingsConfigCodec.exportFromRepository(repository)
                }
                withContext(Dispatchers.IO) { target.writeText(json, Charsets.UTF_8) }
                say("已导出脱敏纯配置到 ${target.absolutePath}", false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("导出纯配置失败：${e.message ?: "未知错误"}", true)
            } finally {
                localBusy = false
            }
        }
    }

    fun runImportSettingsJson(f: java.io.File) {
        localBusy = true
        scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    BackupManager.readFileBounded(f, BackupManager.MAX_SETTINGS_JSON_BYTES, "配置文件")
                        .toString(Charsets.UTF_8)
                }
                val report = withContext(Dispatchers.IO) {
                    SettingsConfigCodec.importToRepository(repository, raw)
                }
                val skippedText = if (report.skippedCount > 0) "（已安全忽略 ${report.skippedCount} 项受限键）" else ""
                val compatSuffix = report.compatibility.summaryText()?.let { " · $it" } ?: ""
                say("已导入 ${report.appliedCount} 项应用配置$skippedText$compatSuffix", false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("导入纯配置失败：${e.message ?: "文件格式无效"}", true)
            } finally {
                localBusy = false
            }
        }
    }

    fun runPreviewMihon(f: java.io.File) {
        mihonBusy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    BackupManager.readFileBounded(f, MAX_MIHON_COMPRESSED_BYTES, "Mihon 备份文件")
                }
                val preview = backupManager.previewMihonImport(bytes)
                mihonBytes = bytes
                mihonPreview = preview
                mihonResult = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("读取失败：${e.message ?: "文件不是合法 mihon 备份"}", true)
            } finally {
                mihonBusy = false
            }
        }
    }

    SettingsPageHeader(
        title = "备份与同步",
        help = "把书架、阅读进度和设置备份到本地文件或 WebDAV 云端网盘，也支持从 Mihon / Tachiyomi 迁移。",
    )

    Spacer(Modifier.height(16.dp))

    SettingsCollapsibleCard(
        title = "本地备份与恢复",
        cardKey = "backup.local",
        summary = "导出或恢复 .zip 备份包",
        help = "包含书架、章节、进度、历史与设置；恢复采用合并式策略，阅读进度以较新的为准。",
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "导出备份",
            help = "生成一个 zip，包含书架、章节、进度、历史与设置。",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    val dlg = fileDialog
                    if (dlg != null) {
                        dlg.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.SAVE_FILE,
                                title = "导出应用备份",
                                confirmText = "保存备份",
                                extensions = setOf("zip"),
                                defaultFileName = "gamanga-backup.zip",
                                scopeKey = "backup",
                                onPickFiles = { files -> files.firstOrNull()?.let(::runExportBackup) },
                            )
                        )
                    } else {
                        val target = showFileDialog(java.awt.FileDialog.SAVE, "gamanga-backup.zip") {
                            it.lowercase().endsWith(".zip")
                        } ?: return@SettingsButton
                        runExportBackup(target)
                    }
                },
            ) { MixText("导出到文件…", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "从文件恢复",
            help = "合并式恢复：备份内容覆盖本地，阅读进度以较新的为准。",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    val dlg = fileDialog
                    if (dlg != null) {
                        dlg.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.OPEN_FILE,
                                title = "选择本地备份文件",
                                confirmText = "导入并恢复",
                                extensions = setOf("zip"),
                                scopeKey = "backup",
                                onPickFiles = { files -> files.firstOrNull()?.let { pendingLocalRestoreFile = it } },
                            )
                        )
                    } else {
                        val f = showFileDialog(java.awt.FileDialog.LOAD, null) {
                            it.lowercase().endsWith(".zip")
                        } ?: return@SettingsButton
                        pendingLocalRestoreFile = f
                    }
                },
            ) { MixText("选择备份文件…", fontSize = 12.5.sp) }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "纯配置导出与导入（JSON）",
        cardKey = "backup.settings_json",
        summary = "仅迁移界面、阅读、快捷键与插件参数（自动剔除密钥与本机路径）",
        help = "导出轻量 JSON 文件用于多机同步或分享配置；严格屏蔽 API Key、DPAPI 密文、WebDAV/自建书库密码、Cookie、代理与本机绝对路径。",
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "导出纯配置 JSON",
            help = "仅导出白名单内的通用、阅读、快捷键与插件非敏感参数。",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    val dlg = fileDialog
                    if (dlg != null) {
                        dlg.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.SAVE_FILE,
                                title = "导出纯配置 JSON",
                                confirmText = "保存配置",
                                extensions = setOf("json"),
                                defaultFileName = "gamanga-settings.json",
                                scopeKey = "settings-json",
                                onPickFiles = { files -> files.firstOrNull()?.let(::runExportSettingsJson) },
                            )
                        )
                    } else {
                        val target = showFileDialog(java.awt.FileDialog.SAVE, "gamanga-settings.json") {
                            it.lowercase().endsWith(".json")
                        } ?: return@SettingsButton
                        runExportSettingsJson(target)
                    }
                },
            ) { MixText("导出 JSON…", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "导入纯配置 JSON",
            help = "仅应用白名单内的安全配置项并立即生效，不会覆盖凭据与本机目录。",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    val dlg = fileDialog
                    if (dlg != null) {
                        dlg.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.OPEN_FILE,
                                title = "选择纯配置 JSON 文件",
                                confirmText = "导入配置",
                                extensions = setOf("json"),
                                scopeKey = "settings-json",
                                onPickFiles = { files -> files.firstOrNull()?.let(::runImportSettingsJson) },
                            )
                        )
                    } else {
                        val f = showFileDialog(java.awt.FileDialog.LOAD, null) {
                            it.lowercase().endsWith(".json")
                        } ?: return@SettingsButton
                        runImportSettingsJson(f)
                    }
                },
            ) { MixText("选择 JSON…", fontSize = 12.5.sp) }
        }
    }

    Spacer(Modifier.height(12.dp))

    val webdavConfigured = url.isNotBlank()
    SettingsCollapsibleCard(
        title = "WebDAV 云端同步",
        cardKey = "backup.webdav",
        summary = if (webdavConfigured) "${url.trim()} · ${backups.size} 份云端备份" else "未配置",
        help = "支持坚果云、Nextcloud 等 Basic 认证网盘。双向合并同步会自动屏蔽本机路径与代理配置。",
        statusColor = if (webdavConfigured) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = webdavConfigured,
    ) {
        SettingsStackRow(
            title = "WebDAV 地址",
            help = "坚果云、Nextcloud 等支持 Basic 认证的网盘根地址。",
        ) {
            SettingsField(url, { url = it }, "https://dav.jianguoyun.com/dav/")
        }
        SettingsDivider()
        SettingsRow(
            title = "账号与密码",
            help = "多数网盘要求填写应用专用密码 / 授权码，而不是登录密码。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsField(user, { user = it }, "用户名", Modifier.width(148.dp))
                SettingsField(pass, { pass = it }, "密码 / 授权码", Modifier.width(148.dp), password = true)
            }
        }
        SettingsDivider()
        SettingsStackRow(
            title = "备份子目录",
            help = "留空表示直接放在上面的地址里。云端只保留最近 ${BackupManager.DEFAULT_KEEP} 份。",
        ) {
            SettingsField(dir, { dir = it }, "Gamanga")
        }
        SettingsDivider()
        SettingsRow(
            title = "连接与配置",
            help = "先保存并测试连通性，再上传或恢复备份。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsButton(
                    onClick = {
                        repository.setPref(WebDavClient.PREF_URL, url.trim())
                        repository.setPref(WebDavClient.PREF_USER, user.trim())
                        repository.setPref(WebDavClient.PREF_PASS, SourceConfig.protectSecret(pass))
                        repository.setPref(WebDavClient.PREF_DIR, dir.trim())
                        say("配置已保存", false)
                        refreshList(silentError = true)
                    },
                    primary = true,
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("保存配置", fontSize = 12.5.sp) }
                SettingsButton(
                    onClick = {
                        webdavBusy = true
                        say("正在连接…", false)
                        scope.launch {
                            try {
                                val n = withContext(Dispatchers.IO) { client.testConnection() }
                                say(
                                    "连接正常：" + (if (dir.isBlank()) "根目录" else "$dir/") +
                                        "下现有 $n 个备份",
                                    false,
                                )
                                AppLog.i("WebDav", "test ok url=${url.trim()} backups=$n")
                                refreshList()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                say("连接失败：${e.message ?: "未知错误"}", true)
                                AppLog.e("WebDav", "test failed url=${url.trim()}", e)
                            } finally {
                                webdavBusy = false
                            }
                        }
                    },
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("测试连接", fontSize = 12.5.sp) }
                SettingsTextButton(
                    onClick = { refreshList() },
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                if (webdavBusy) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "双向合并同步",
            help = "拉取云端与本机合并：书架与已读取并集、进度按最新时间、屏蔽本机路径与代理。",
        ) {
            SettingsButton(
                onClick = {
                    webdavBusy = true
                    say("正在双向合并同步…", false)
                    scope.launch {
                        try {
                            val report = withContext(Dispatchers.IO) {
                                backupManager.syncWithWebDav(client)
                            }
                            val msg = when {
                                !report.remoteExisted ->
                                    "首次同步已上传（${report.totalMangaCount} 部漫画）"
                                report.stats.addedLocalMangaCount == 0 &&
                                    report.stats.updatedLocalProgressCount == 0 &&
                                    report.stats.newlyReadChaptersCount == 0 &&
                                    !report.uploadedMerged ->
                                    "已与云端保持一致（共 ${report.totalMangaCount} 部漫画）"
                                else -> buildString {
                                    append("同步完成（共 ${report.totalMangaCount} 部）")
                                    if (report.stats.addedLocalMangaCount > 0) {
                                        append(" · 本机+${report.stats.addedLocalMangaCount}部")
                                    }
                                    if (report.stats.updatedLocalProgressCount > 0) {
                                        append(" · 更新进度${report.stats.updatedLocalProgressCount}部")
                                    }
                                    if (report.uploadedMerged) append(" · 已更新云端")
                                }
                            }
                            val compatSuffix = report.compatibility.summaryText()?.let { " · $it" } ?: ""
                            say("$msg$compatSuffix", false)
                            refreshList()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            say("同步失败：${e.message ?: "未知错误"}", true)
                            AppLog.e("WebDav", "sync failed url=${url.trim()}", e)
                        } finally {
                            webdavBusy = false
                        }
                    }
                },
                primary = true,
                enabled = !webdavBusy && url.isNotBlank(),
            ) { MixText("合并同步", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "退出时自动同步",
            help = "默认关闭。开启且已配置有效账号后，仅在本地数据有变动且真正退出应用时自动执行双向合并同步（最长等待 5 秒超时即退出，缩入系统托盘不触发）。",
        ) {
            SettingsSwitch(
                checked = autoSyncOnExit,
                onCheckedChange = { checked ->
                    autoSyncOnExit = checked
                    repository.setPrefAsync(BackupManager.PREF_AUTO_SYNC_ON_EXIT, if (checked) "1" else "0")
                    say(
                        if (checked) "已开启退出时自动 WebDAV 同步"
                        else "已关闭退出时自动 WebDAV 同步",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "单向备份上传",
            help = "覆盖式：云端保留最新与上一版；云端比本地新时会跳过，防止旧数据覆盖新数据。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsButton(
                    onClick = { doBackup(force = false) },
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("立即备份", fontSize = 12.5.sp) }
                SettingsTextButton(
                    onClick = { pendingForceBackup = true },
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("强制覆盖", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
            }
        }
        if (backups.isNotEmpty()) {
            backups.forEach { entry ->
                SettingsDivider()
                SettingsRow(entry.name, "${entry.sizeBytes / 1024} KB · ${entry.lastModified}") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SettingsButton(
                            enabled = !webdavBusy,
                            onClick = { pendingCloudRestore = entry },
                        ) { MixText("恢复", fontSize = 12.5.sp) }
                        SettingsTextButton(
                            enabled = !webdavBusy,
                            onClick = { pendingDeleteBackup = entry },
                        ) { MixText("删除", color = Tokens.Color.Danger, fontSize = 12.5.sp) }
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "导入 Mihon / Tachiyomi 备份",
        cardKey = "backup.mihon",
        summary = "支持 .tachibk / .gz 迁移与换源",
        help = "先预览每部漫画（可直接导入 / 需要换源），支持修改搜索别称、手动换源后再导入，章节按名称自动对齐回填进度。",
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "选择 Mihon 备份文件",
            help = "支持 .tachibk 或 .gz 格式备份文件。",
        ) {
            SettingsButton(
                enabled = !localBusy && !mihonBusy,
                onClick = {
                    val dlg = fileDialog
                    if (dlg != null) {
                        dlg.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.OPEN_FILE,
                                title = "选择 Mihon 备份文件",
                                confirmText = "解析备份",
                                extensions = setOf("tachibk", "gz"),
                                scopeKey = "mihon-backup",
                                onPickFiles = { files -> files.firstOrNull()?.let(::runPreviewMihon) },
                            )
                        )
                    } else {
                        val f = showFileDialog(java.awt.FileDialog.LOAD, null) {
                            val n = it.lowercase()
                            n.endsWith(".tachibk") || n.endsWith(".gz")
                        } ?: return@SettingsButton
                        runPreviewMihon(f)
                    }
                },
            ) { MixText(if (mihonBusy) "解析中…" else "选择文件…", fontSize = 12.5.sp) }
        }
    }

    val preview = mihonPreview
    val bytes = mihonBytes
    if (preview != null && bytes != null) {
        MihonImportDialog(
            preview = preview,
            busy = mihonBusy,
            result = mihonResult,
            onDismiss = {
                if (!mihonBusy) {
                    mihonPreview = null
                    mihonBytes = null
                    mihonResult = null
                    mihonProgress = null
                }
            },
            progress = mihonProgress,
            onSearch = { alias, title -> backupManager.searchMihonCandidatesStreaming(alias, title) },
            onImport = { choices, mode, progressPolicy ->
                mihonJob?.cancel()
                mihonBusy = true
                mihonProgress = MihonImportProgress(done = 0, total = choices.size, title = "")
                var launchedJob: Job? = null
                launchedJob = scope.launch {
                    try {
                        val report = backupManager.importMihonSelection(
                            bytes = bytes,
                            choices = choices,
                            mode = mode,
                            progressPolicy = progressPolicy,
                        ) { p ->
                            // CONSTRAINT: 桌面端回调在 IO 线程，直接写 Compose snapshot state 即可，切勿 launch 到 Dispatchers.Main。
                            mihonProgress = p
                        }
                        mihonResult = report
                        say(
                            "导入完成：新入架 ${report.mangaImported} 部（${report.chaptersImported} 章），" +
                                "回填观看历史 ${report.historyRestored} 章" +
                                if (report.skipped.isEmpty()) "" else "，跳过 ${report.skipped.size} 部",
                            false,
                        )
                    } catch (e: CancellationException) {
                        say("已取消导入（已导入的书保留在书架里）", false)
                        throw e
                    } catch (e: Exception) {
                        say("导入失败：${e.message ?: "未知错误"}", true)
                    } finally {
                        if (mihonJob === launchedJob) {
                            mihonBusy = false
                            mihonProgress = null
                            mihonJob = null
                        }
                    }
                }
                mihonJob = launchedJob
            },
            onCancelImport = {
                mihonJob?.cancel()
                mihonJob = null
                mihonBusy = false
                mihonProgress = null
            },
        )
    }

    if (pendingForceBackup) {
        SettingsConfirm(
            title = "确认强制覆盖云端备份？",
            message = "将跳过「防反向备份」检查，直接用当前本机书库覆盖云端最新备份（${BackupManager.LATEST_BACKUP_NAME}）。",
            confirmLabel = "确认覆盖",
            onConfirm = {
                pendingForceBackup = false
                doBackup(force = true)
            },
            onDismiss = { pendingForceBackup = false },
        )
    }

    pendingCloudRestore?.let { entry ->
        SettingsConfirm(
            title = "确认从云端备份恢复？",
            message = "将拉取「${entry.name}」并合并恢复到本机书库（本地已读与较新进度保留）。",
            confirmLabel = "确认恢复",
            onConfirm = {
                pendingCloudRestore = null
                webdavBusy = true
                scope.launch {
                    try {
                        val bytes = withContext(Dispatchers.IO) {
                            client.download(joinRelativePath(client.dir, entry.name))
                        }
                        val report = backupManager.restoreBackup(bytes, skipDeviceLocalPrefs = true)
                        val compatSuffix = report.compatibility.summaryText()?.let { " · $it" } ?: ""
                        say(
                            "已从 ${entry.name} 恢复：${report.mangaCount} 部漫画、" +
                                "${report.chapterCount} 章、${report.progressCount} 条进度$compatSuffix",
                            false,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        say("恢复失败：${e.message ?: "未知错误"}", true)
                        AppLog.e("WebDav", "restore failed name=${entry.name}", e)
                    } finally {
                        webdavBusy = false
                    }
                }
            },
            onDismiss = { pendingCloudRestore = null },
        )
    }

    pendingLocalRestoreFile?.let { file ->
        SettingsConfirm(
            title = "确认从本地备份恢复？",
            message = "将把「${file.name}」合并恢复到本机书库（本地已读与较新进度保留）。",
            confirmLabel = "确认恢复",
            onConfirm = {
                pendingLocalRestoreFile = null
                runRestoreBackup(file)
            },
            onDismiss = { pendingLocalRestoreFile = null },
        )
    }

    pendingDeleteBackup?.let { entry ->
        SettingsConfirm(
            title = "确认删除云端备份？",
            message = "将从 WebDAV 永久删除「${entry.name}」，删除后无法恢复。",
            confirmLabel = "确认删除",
            onConfirm = {
                pendingDeleteBackup = null
                webdavBusy = true
                scope.launch {
                    try {
                        val ok = suspendRunCatching {
                            withContext(Dispatchers.IO) {
                                client.delete(joinRelativePath(client.dir, entry.name))
                            }
                        }.getOrDefault(false)
                        say(if (ok) "已删除 ${entry.name}" else "删除失败", !ok)
                        refreshList()
                    } finally {
                        webdavBusy = false
                    }
                }
            },
            onDismiss = { pendingDeleteBackup = null },
        )
    }
}
