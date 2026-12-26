package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

private data class LoadedWebDavPrefs(
    val url: String,
    val user: String,
    val pass: String,
    val dir: String,
    val autoSyncOnExit: Boolean,
)

@Composable
internal fun BackupRestoreSection(
    repository: LibraryRepository,
    backupManager: BackupManager,
    say: (String, Boolean) -> Unit,
    onNavigateToPluginSources: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var dir by remember { mutableStateOf(WebDavClient.resolveConfiguredDir(null)) }
    var autoSyncOnExit by remember(repository) { mutableStateOf(false) }

    LaunchedEffect(repository) {
        val loaded = withContext(Dispatchers.IO) {
            LoadedWebDavPrefs(
                url = repository.getPref(WebDavClient.PREF_URL) ?: "",
                user = repository.getPref(WebDavClient.PREF_USER) ?: "",
                pass = SourceConfig.unprotectSecret(repository.getPref(WebDavClient.PREF_PASS) ?: ""),
                dir = WebDavClient.resolveConfiguredDir(repository.getPref(WebDavClient.PREF_DIR)),
                autoSyncOnExit = repository.getPref(BackupManager.PREF_AUTO_SYNC_ON_EXIT) == "1",
            )
        }
        url = loaded.url
        user = loaded.user
        pass = loaded.pass
        dir = loaded.dir
        autoSyncOnExit = loaded.autoSyncOnExit
    }

    var localBusy by remember { mutableStateOf(false) }
    var webdavBusy by remember { mutableStateOf(false) }
    var backups by remember { mutableStateOf<List<WebDavEntry>>(emptyList()) }
    var pendingDeleteBackup by remember { mutableStateOf<WebDavEntry?>(null) }
    var pendingForceBackup by remember { mutableStateOf(false) }
    var pendingCloudRestore by remember { mutableStateOf<WebDavEntry?>(null) }
    var pendingLocalRestoreFile by remember { mutableStateOf<File?>(null) }
    var listJob by remember { mutableStateOf<Job?>(null) }
    var listGen by remember { mutableStateOf(0L) }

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

    fun runExportBackup(target: File) {
        localBusy = true
        scope.launch {
            try {
                val bytes = backupManager.exportBackup()
                withContext(Dispatchers.IO) { writeBytesAtomically(target, bytes) }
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

    fun runRestoreBackup(f: File) {
        localBusy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    BackupManager.readFileBounded(f, BackupManager.MAX_COMPRESSED_BACKUP_BYTES, "备份文件")
                }
                val report = backupManager.restoreBackup(bytes, skipDeviceLocalPrefs = true)
                val missingHint = if (report.missingPlugins.isNotEmpty()) {
                    " · 待安装插件 ${report.missingPlugins.size} 个（${report.missingPlugins.take(3).joinToString("、") { it.name }}）"
                } else {
                    ""
                }
                val compatSuffix = report.compatibility.summaryText()?.let { " · $it" } ?: ""
                say(
                    "已恢复：${report.mangaCount} 部漫画、${report.chapterCount} 章、" +
                        "${report.progressCount} 条进度、${report.prefsCount} 项设置$missingHint$compatSuffix",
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

    fun runExportSettingsJson(target: File) {
        localBusy = true
        scope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    SettingsConfigCodec.exportFromRepository(repository)
                }
                withContext(Dispatchers.IO) { writeBytesAtomically(target, json.toByteArray(Charsets.UTF_8)) }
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

    fun runImportSettingsJson(f: File) {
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

    fun runPreviewMihon(f: File) {
        mihonBusy = true
        scope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    BackupManager.readFileBounded(f, MAX_MIHON_COMPRESSED_BYTES, "Mihon 备份文件")
                }
                val preview = backupManager.previewMihonImport(bytes)
                mihonPreview = preview
                mihonResult = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("读取失败：${e.message ?: "文件不是合法 Mihon 备份"}", true)
            } finally {
                mihonBusy = false
            }
        }
    }

    SettingsPageHeader(
        title = "备份与同步",
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))

    BackupLocalCard(
        localBusy = localBusy,
        fileDialog = fileDialog,
        scope = scope,
        onExport = ::runExportBackup,
        onPickRestore = { pendingLocalRestoreFile = it },
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    BackupSettingsJsonCard(
        localBusy = localBusy,
        fileDialog = fileDialog,
        scope = scope,
        onExport = ::runExportSettingsJson,
        onImport = ::runImportSettingsJson,
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    BackupWebDavCard(
        url = url,
        user = user,
        pass = pass,
        dir = dir,
        autoSyncOnExit = autoSyncOnExit,
        webdavBusy = webdavBusy,
        backups = backups,
        onUrlChange = { url = it },
        onUserChange = { user = it },
        onPassChange = { pass = it },
        onDirChange = { dir = it },
        onSaveConfig = {
            repository.setPref(WebDavClient.PREF_URL, url.trim())
            repository.setPref(WebDavClient.PREF_USER, user.trim())
            repository.setPref(WebDavClient.PREF_PASS, SourceConfig.protectSecret(pass))
            repository.setPref(WebDavClient.PREF_DIR, dir.trim())
            say("配置已保存", false)
            refreshList(silentError = true)
        },
        onTestConnection = {
            webdavBusy = true
            say("正在连接…", false)
            scope.launch {
                try {
                    val n = withContext(Dispatchers.IO) { client.testConnection() }
                    say(
                        "连接正常：" + (if (dir.isBlank()) "根目录" else "$dir/") + "下现有 $n 个备份",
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
        onRefresh = { refreshList() },
        onSync = {
            webdavBusy = true
            say("正在双向合并同步…", false)
            scope.launch {
                try {
                    val report = withContext(Dispatchers.IO) {
                        backupManager.syncWithWebDav(client)
                    }
                    val msg = when {
                        !report.remoteExisted -> "首次同步已上传（${report.totalMangaCount} 部漫画）"
                        report.stats.addedLocalMangaCount == 0 &&
                            report.stats.updatedLocalProgressCount == 0 &&
                            report.stats.newlyReadChaptersCount == 0 &&
                            !report.uploadedMerged -> "已与云端保持一致（共 ${report.totalMangaCount} 部漫画）"
                        else -> buildString {
                            append("同步完成（共 ${report.totalMangaCount} 部）")
                            if (report.stats.addedLocalMangaCount > 0) append(" · 本机+${report.stats.addedLocalMangaCount}部")
                            if (report.stats.updatedLocalProgressCount > 0) append(" · 更新进度${report.stats.updatedLocalProgressCount}部")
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
        onAutoSyncChange = { checked ->
            autoSyncOnExit = checked
            repository.setPrefAsync(BackupManager.PREF_AUTO_SYNC_ON_EXIT, if (checked) "1" else "0")
            say(if (checked) "已开启退出时自动 WebDAV 同步" else "已关闭退出时自动 WebDAV 同步", false)
        },
        onBackupNow = { doBackup(force = false) },
        onRequestForceBackup = { pendingForceBackup = true },
        onRequestRestore = { pendingCloudRestore = it },
        onRequestDelete = { pendingDeleteBackup = it },
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    BackupMihonCard(
        localBusy = localBusy,
        mihonBusy = mihonBusy,
        fileDialog = fileDialog,
        scope = scope,
        onPickFile = ::runPreviewMihon,
    )

    val preview = mihonPreview
    if (preview != null) {
        MihonImportDialog(
            preview = preview,
            busy = mihonBusy,
            result = mihonResult,
            progress = mihonProgress,
            onDismiss = {
                if (!mihonBusy) {
                    mihonPreview = null
                    mihonResult = null
                    mihonProgress = null
                }
            },
            onSearch = { alias, title -> backupManager.searchMihonCandidatesStreaming(alias, title) },
            onImport = { choices, mode, progressPolicy ->
                mihonJob?.cancel()
                mihonBusy = true
                mihonProgress = MihonImportProgress(done = 0, total = choices.size, title = "")
                var launchedJob: Job? = null
                launchedJob = scope.launch {
                    try {
                        val report = backupManager.importMihonSelection(
                            preview = preview,
                            choices = choices,
                            mode = mode,
                            progressPolicy = progressPolicy,
                        ) { p ->
                            // CONSTRAINT: 桌面端回调在 IO 线程，直接写 Compose snapshot state 即可，切勿 launch 到 Dispatchers.Main。
                            mihonProgress = p
                        }
                        mihonResult = report
                        say(
                            "导入完成：新入架/更新 ${report.mangaImported} 部（${report.chaptersImported} 章），" +
                                "回填观看历史 ${report.historyRestored} 章" +
                                if (report.skipped.isEmpty()) "" else "，跳过 ${report.skipped.size} 部",
                            false,
                        )
                    } catch (e: CancellationException) {
                        say("已取消导入（已导入的书保留在库里）", false)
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
                // 仅触发取消，等待协程 finally 清理 busy 状态，避免取消未完成前误允许重入操作。
                mihonJob?.cancel()
            },
            onNavigateToPluginSources = onNavigateToPluginSources,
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
                        val report = backupManager.restoreCloudBackup(bytes, skipDeviceLocalPrefs = true)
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

private fun writeBytesAtomically(target: File, bytes: ByteArray) {
    val targetPath = target.toPath().toAbsolutePath().normalize()
    val parent = targetPath.parent
    if (parent != null) {
        Files.createDirectories(parent)
    }
    val tmp = (parent ?: targetPath.root).resolve(".${targetPath.fileName}.tmp-${UUID.randomUUID()}")
    try {
        FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
            val buf = ByteBuffer.wrap(bytes)
            while (buf.hasRemaining()) {
                ch.write(buf)
            }
            ch.force(true)
        }
        try {
            Files.move(tmp, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, targetPath, StandardCopyOption.REPLACE_EXISTING)
        }
    } catch (e: Exception) {
        runCatching { Files.deleteIfExists(tmp) }
        throw e
    }
}
