package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.data.backup.MihonImportPreview
import app.gamanga.desktop.data.backup.MihonImportProgress
import app.gamanga.desktop.data.backup.MihonImportReport
import app.gamanga.desktop.data.joinUrl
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
    var pass by remember { mutableStateOf(repository.getPref(WebDavClient.PREF_PASS) ?: "") }
    var dir by remember { mutableStateOf(repository.getPref(WebDavClient.PREF_DIR) ?: WebDavClient.BACKUP_DIR) }
    var localBusy by remember { mutableStateOf(false) }
    var webdavBusy by remember { mutableStateOf(false) }
    var backups by remember { mutableStateOf<List<WebDavEntry>>(emptyList()) }

    var mihonBytes by remember { mutableStateOf<ByteArray?>(null) }
    var mihonPreview by remember { mutableStateOf<MihonImportPreview?>(null) }
    var mihonBusy by remember { mutableStateOf(false) }
    var mihonResult by remember { mutableStateOf<MihonImportReport?>(null) }
    var mihonProgress by remember { mutableStateOf<MihonImportProgress?>(null) }
    var mihonJob by remember { mutableStateOf<Job?>(null) }

    val client = remember(url, user, pass, dir) { WebDavClient(url.trim(), user.trim(), pass, dir.trim()) }

    fun refreshList() {
        if (url.isBlank()) return
        scope.launch {
            suspendRunCatching { withContext(Dispatchers.IO) { client.list() } }
                .onSuccess { backups = it }
                .onFailure {
                    backups = emptyList()
                    say("读取云端列表失败：${it.message ?: "未知错误"}", true)
                    AppLog.w("WebDav", "list failed url=${url.trim()}", it)
                }
        }
    }

    LaunchedEffect(Unit) { refreshList() }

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

    SettingsPageHeader("备份与恢复", "把书架、阅读进度和设置备份到本地文件或云端网盘。")

    SettingsGroup("云端备份") {
        SettingsCard {
            SettingsStackRow("WebDAV 地址", "坚果云、Nextcloud 等支持 Basic 认证的网盘。") {
                SettingsField(url, { url = it }, "https://dav.jianguoyun.com/dav/")
            }
            SettingsDivider()
            SettingsRow("账号与密码", "多数网盘要求填写应用专用密码，而不是登录密码。") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsField(user, { user = it }, "用户名", Modifier.width(148.dp))
                    SettingsField(pass, { pass = it }, "密码 / 授权码", Modifier.width(148.dp), password = true)
                }
            }
            SettingsDivider()
            SettingsStackRow(
                "备份子目录",
                "留空表示直接放在上面的地址里。云端只保留最近 ${BackupManager.DEFAULT_KEEP} 份。",
            ) {
                SettingsField(dir, { dir = it }, "Gamanga")
            }
            SettingsDivider()
            SettingsRow("连接", "先测试连通性，再上传或恢复备份。") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsButton(
                        onClick = {
                            repository.setPref(WebDavClient.PREF_URL, url.trim())
                            repository.setPref(WebDavClient.PREF_USER, user.trim())
                            repository.setPref(WebDavClient.PREF_PASS, pass)
                            repository.setPref(WebDavClient.PREF_DIR, dir.trim())
                            say("配置已保存", false)
                        },
                        primary = true,
                        enabled = !webdavBusy && url.isNotBlank(),
                    ) { MixText("保存配置", color = Color.White, fontSize = 12.5.sp) }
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
                    SettingsButton(
                        onClick = { refreshList() },
                        enabled = !webdavBusy && url.isNotBlank(),
                    ) { MixText("刷新", fontSize = 12.5.sp) }
                    if (webdavBusy) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                }
            }
            SettingsDivider()
            SettingsRow(
                "双向合并同步",
                "拉取云端与本机合并：书架与已读取并集、进度按最新时间、屏蔽本机路径与代理。",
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
                                say(msg, false)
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
                ) { MixText("合并同步", color = Color.White, fontSize = 12.5.sp) }
            }
            SettingsDivider()
            SettingsRow(
                "单向备份上传",
                "覆盖式：云端保留最新与上一版；云端比本地新时会跳过，防止旧数据覆盖新数据。",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsButton(
                        onClick = { doBackup(force = false) },
                        enabled = !webdavBusy && url.isNotBlank(),
                    ) { MixText("立即备份", fontSize = 12.5.sp) }
                    SettingsTextButton(
                        onClick = { doBackup(force = true) },
                        enabled = !webdavBusy && url.isNotBlank(),
                    ) { MixText("强制覆盖", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                }
            }
        }
    }

    SettingsGroup("本地文件") {
        SettingsCard {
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
                        val bytes = withContext(Dispatchers.IO) { f.readBytes() }
                        val report = backupManager.restoreBackup(bytes)
                        say(
                            "已恢复：${report.mangaCount} 部漫画、${report.chapterCount} 章、" +
                                "${report.progressCount} 条进度、${report.prefsCount} 项设置",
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
            fun runPreviewMihon(f: java.io.File) {
                mihonBusy = true
                scope.launch {
                    try {
                        val bytes = withContext(Dispatchers.IO) { f.readBytes() }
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
            SettingsRow("导出备份", "生成一个 zip，包含书架、章节、进度、历史与设置。") {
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
            SettingsRow("从文件恢复", "合并式恢复：备份内容覆盖本地，阅读进度以较新的为准。") {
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
                                    onPickFiles = { files -> files.firstOrNull()?.let(::runRestoreBackup) },
                                )
                            )
                        } else {
                            val f = showFileDialog(java.awt.FileDialog.LOAD, null) {
                                it.lowercase().endsWith(".zip")
                            } ?: return@SettingsButton
                            runRestoreBackup(f)
                        }
                    },
                ) { MixText("选择备份文件…", fontSize = 12.5.sp) }
            }
            SettingsDivider()
            SettingsRow("导入 mihon 备份", "支持 .tachibk：先列出每部（可直接导入 / 需要换源），可改搜索别称、换源后再导入；章节按名字对齐回填进度。") {
                SettingsButton(
                    enabled = !localBusy,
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
                ) { MixText("选择文件…", fontSize = 12.5.sp) }
            }
        }
    }

    SettingsGroup("云端文件") {
        SettingsCard {
            if (backups.isEmpty()) {
                SettingsRow("还没有云端备份", if (url.isBlank()) "先填写并保存 WebDAV 地址。" else "点上面的「立即备份」上传第一份。") {
                    Spacer(Modifier.width(1.dp))
                }
            } else {
                backups.forEachIndexed { index, entry ->
                    if (index > 0) SettingsDivider()
                    SettingsRow(entry.name, "${entry.sizeBytes / 1024} KB · ${entry.lastModified}") {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            SettingsButton(
                                enabled = !webdavBusy,
                                onClick = {
                                    webdavBusy = true
                                    scope.launch {
                                        try {
                                            val bytes = withContext(Dispatchers.IO) {
                                                client.download(joinUrl(client.dir, entry.name))
                                            }
                                            val report = backupManager.restoreBackup(bytes, skipDeviceLocalPrefs = true)
                                            say(
                                                "已从 ${entry.name} 恢复：${report.mangaCount} 部漫画、" +
                                                    "${report.chapterCount} 章、${report.progressCount} 条进度",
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
                            ) { MixText("恢复", fontSize = 12.5.sp) }
                            SettingsTextButton(
                                enabled = !webdavBusy,
                                onClick = {
                                    webdavBusy = true
                                    scope.launch {
                                        try {
                                            val ok = suspendRunCatching {
                                                withContext(Dispatchers.IO) {
                                                    client.delete(joinUrl(client.dir, entry.name))
                                                }
                                            }.getOrDefault(false)
                                            say(if (ok) "已删除 ${entry.name}" else "删除失败", !ok)
                                            refreshList()
                                        } finally {
                                            webdavBusy = false
                                        }
                                    }
                                },
                            ) { MixText("删除", color = Tokens.Color.Danger, fontSize = 12.5.sp) }
                        }
                    }
                }
            }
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
            onImport = { choices, mode ->
                mihonBusy = true
                mihonProgress = MihonImportProgress(done = 0, total = choices.size, title = "")
                mihonJob = scope.launch {
                    try {
                        val report = backupManager.importMihonSelection(bytes, choices, mode) { p ->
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
                        mihonBusy = false
                        mihonProgress = null
                        mihonJob = null
                    }
                }
            },
            onCancelImport = {
                mihonJob?.cancel()
                mihonJob = null
                mihonBusy = false
                mihonProgress = null
            },
        )
    }
}
