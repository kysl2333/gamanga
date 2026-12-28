package app.gamanga.desktop.ui.local

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import app.gamanga.desktop.ui.SmoothLoadingArc
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.joinRelativePath
import app.gamanga.desktop.source.WebDavBrowseEntry
import app.gamanga.desktop.source.WebDavLibraryMode
import app.gamanga.desktop.source.WebDavLibrarySource
import app.gamanga.desktop.source.WebDavLibraryStore
import app.gamanga.desktop.source.WebDavMount
import app.gamanga.desktop.source.nextWebDavLibraryMode
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * WebDAV 目录浏览跨文件夹勾选暂存器。
 * 仅在切换挂载、返回列表或提交完成后清空；进入/返回子目录与刷新时完整保留已勾选项。
 */
internal class WebDavSelectionState {
    val stagedAdds = mutableStateMapOf<String, WebDavBrowseEntry>()
    val stagedRemovals = mutableStateMapOf<String, WebDavBrowseEntry>()

    fun clear() {
        stagedAdds.clear()
        stagedRemovals.clear()
    }

    fun isChecked(entry: WebDavBrowseEntry, importedIds: Set<String>): Boolean {
        val alreadyImported = entry.toSourceMangaId() in importedIds
        return if (alreadyImported) entry.relativePath !in stagedRemovals else entry.relativePath in stagedAdds
    }

    fun setChecked(entry: WebDavBrowseEntry, checked: Boolean, importedIds: Set<String>) {
        if (!entry.isImportable) return
        val alreadyImported = entry.toSourceMangaId() in importedIds
        if (alreadyImported) {
            stagedAdds.remove(entry.relativePath)
            if (checked) stagedRemovals.remove(entry.relativePath) else stagedRemovals[entry.relativePath] = entry
        } else {
            stagedRemovals.remove(entry.relativePath)
            if (checked) stagedAdds[entry.relativePath] = entry else stagedAdds.remove(entry.relativePath)
        }
    }

    fun toggle(entry: WebDavBrowseEntry, importedIds: Set<String>) {
        setChecked(entry, !isChecked(entry, importedIds), importedIds)
    }

    fun toggleAllInDirectory(importableEntries: List<WebDavBrowseEntry>, importedIds: Set<String>) {
        val allChecked = importableEntries.isNotEmpty() && importableEntries.all { isChecked(it, importedIds) }
        val targetChecked = !allChecked
        importableEntries.forEach { setChecked(it, targetChecked, importedIds) }
    }

    fun pendingAdds(importedIds: Set<String>): List<WebDavBrowseEntry> =
        stagedAdds.values.filter { it.toSourceMangaId() !in importedIds }

    fun pendingRemovals(importedIds: Set<String>): List<WebDavBrowseEntry> =
        stagedRemovals.values.filter { it.toSourceMangaId() in importedIds }

    fun totalPendingCheckedAddsCount(importedIds: Set<String>): Int =
        pendingAdds(importedIds).size
}

/**
 * WebDAV 文件夹挂载池管理与远端目录浏览导入弹窗。
 */
@Composable
internal fun WebDavMountDialog(
    repository: LibraryRepository,
    onDismiss: () -> Unit,
    onImported: (importedCount: Int, mountName: String) -> Unit,
    onSynced: (WebDavLibrarySource.WebDavSyncReport) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val mounts by WebDavLibraryStore.mountsFlow.collectAsState()
    val localLibraryItems by repository.localLibraryItems.collectAsState()
    val importedSourceIdsByMount = remember(localLibraryItems) {
        val grouped = HashMap<String, HashSet<String>>()
        for (item in localLibraryItems) {
            val sid = item.shelfItem.entry.sourceMangaId
            val mid = WebDavLibrarySource.mountIdOf(sid) ?: continue
            grouped.computeIfAbsent(mid) { HashSet() }.add(sid)
        }
        grouped
    }
    var activeMount by remember { mutableStateOf<WebDavMount?>(null) }
    var addingNew by remember { mutableStateOf(WebDavLibraryStore.snapshot().isEmpty()) }
    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { WebDavLibraryStore.load(repository) }
        if (loaded.isNotEmpty()) addingNew = false
    }

    var nameInput by remember { mutableStateOf("") }
    var urlInput by remember { mutableStateOf("") }
    var pathInput by remember { mutableStateOf("") }
    var userInput by remember { mutableStateOf("") }
    var passInput by remember { mutableStateOf("") }
    var formBusy by remember { mutableStateOf(false) }
    var formStatus by remember { mutableStateOf<String?>(null) }
    var formError by remember { mutableStateOf<String?>(null) }

    var currentSubPath by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<WebDavBrowseEntry>>(emptyList()) }
    var browseLoading by remember { mutableStateOf(false) }
    var browseError by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    var syncingPool by remember { mutableStateOf(false) }
    var removingMountId by remember { mutableStateOf<String?>(null) }
    var pendingRemoveMount by remember { mutableStateOf<WebDavMount?>(null) }
    var poolError by remember { mutableStateOf<String?>(null) }
    val selection = remember { WebDavSelectionState() }
    var browseJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var browseGen by remember { mutableStateOf(0) }

    fun loadRemoteDir(mount: WebDavMount, subPath: String) {
        browseJob?.cancel()
        val gen = ++browseGen
        browseJob = scope.launch {
            browseLoading = true
            browseError = null
            try {
                val list = withContext(Dispatchers.IO) {
                    WebDavLibrarySource.browseFolder(mount, subPath)
                }
                if (gen == browseGen) {
                    entries = list
                    currentSubPath = subPath
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (gen == browseGen) {
                    browseError = err.message ?: "无法读取 WebDAV 目录"
                }
            } finally {
                if (gen == browseGen) {
                    browseLoading = false
                }
            }
        }
    }

    LaunchedEffect(activeMount?.id) {
        selection.clear()
        val m = activeMount
        if (m != null) {
            loadRemoteDir(m, "")
        } else {
            browseJob?.cancel()
            browseGen++
            browseLoading = false
        }
    }

    val busy = importing || formBusy || syncingPool || removingMountId != null

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val shape = RoundedCornerShape(Tokens.Radius.Dialog)
        Column(
            Modifier
                .widthIn(min = 580.dp, max = 700.dp)
                .heightIn(max = 660.dp)
                .softDropShadow(elevation = 24.dp, cornerRadius = Tokens.Radius.Dialog)
                .clip(shape)
                .background(Tokens.Color.PanelCanvas)
                .border(1.dp, Tokens.Color.BorderHairline, shape)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(DockIcons.Globe, null, Modifier.size(18.dp), tint = Tokens.Color.TextSecondary)
                Text(
                    text = activeMount?.let { "浏览 WebDAV · ${it.name}" } ?: "WebDAV 文件夹挂载",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (activeMount != null) {
                    WebDavDialogButton(
                        text = "返回挂载列表",
                        enabled = !busy,
                        onClick = {
                            activeMount = null
                            entries = emptyList()
                            selection.clear()
                            browseError = null
                        },
                    )
                } else if (!addingNew) {
                    WebDavDialogButton(
                        text = "+ 新增挂载",
                        enabled = !busy,
                        onClick = {
                            addingNew = true
                            formError = null
                            formStatus = null
                        },
                    )
                }
                WebDavDialogButton(
                    text = "关闭",
                    enabled = !busy,
                    onClick = onDismiss,
                )
            }

            if (activeMount != null) {
                val mount = activeMount!!
                val importedIdsForMount = importedSourceIdsByMount[mount.id].orEmpty()
                val importableEntries = entries.filter { it.isImportable }
                val allSelected = importableEntries.isNotEmpty() &&
                    importableEntries.all { selection.isChecked(it, importedIdsForMount) }
                val toAddEntries = selection.pendingAdds(importedIdsForMount)
                val toRemoveEntries = selection.pendingRemovals(importedIdsForMount)
                val hasSelectionChanges = toAddEntries.isNotEmpty() || toRemoveEntries.isNotEmpty()
                val checkedInCurrentDir = importableEntries.count { selection.isChecked(it, importedIdsForMount) }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.Card))
                        .background(Tokens.Color.PanelCard)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val displayPath = if (currentSubPath.isBlank()) "/" else "/$currentSubPath"
                    Text(
                        text = displayPath,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (importableEntries.isNotEmpty()) {
                        WebDavDialogButton(
                            text = if (allSelected) "取消全选" else "全选",
                            enabled = !browseLoading && !importing,
                            compact = true,
                            onClick = { selection.toggleAllInDirectory(importableEntries, importedIdsForMount) },
                        )
                    }
                    if (currentSubPath.isNotBlank()) {
                        WebDavDialogButton(
                            text = "上一级",
                            enabled = !browseLoading && !importing,
                            compact = true,
                            onClick = {
                                val parent = currentSubPath.substringBeforeLast('/', "")
                                loadRemoteDir(mount, parent)
                            },
                        )
                    }
                    WebDavDialogButton(
                        text = "刷新",
                        enabled = !browseLoading && !importing,
                        compact = true,
                        onClick = { loadRemoteDir(mount, currentSubPath) },
                    )
                }

                if (browseError != null) {
                    Text(
                        text = browseError!!,
                        color = Tokens.Color.Danger,
                        fontSize = 12.sp,
                    )
                }

                Box(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 240.dp, max = 360.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Card))
                        .background(Tokens.Color.PanelCard)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card)),
                ) {
                    when {
                        browseLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            SmoothLoadingArc(Modifier.size(24.dp), strokeWidth = 2.dp, color = Tokens.Color.TextSecondary)
                        }
                        entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("此目录下暂无漫画文件夹或归档", color = Tokens.Color.TextSecondary, fontSize = 13.sp)
                        }
                        else -> LazyColumn(
                            Modifier.fillMaxSize().padding(vertical = 4.dp),
                        ) {
                            items(entries, key = { it.relativePath }) { entry ->
                                val checked = entry.isImportable && selection.isChecked(entry, importedIdsForMount)
                                val alreadyImported = entry.isImportable && entry.toSourceMangaId() in importedIdsForMount
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                        ) {
                                            if (entry.isImportable) {
                                                selection.toggle(entry, importedIdsForMount)
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (entry.isImportable) {
                                        WebDavCheckBox(
                                            checked = checked,
                                            onCheckedChange = { on ->
                                                selection.setChecked(entry, on, importedIdsForMount)
                                            },
                                        )
                                    } else {
                                        Spacer(Modifier.width(18.dp))
                                    }
                                    Icon(
                                        imageVector = if (entry.isDirectory) DockIcons.Folder else DockIcons.Archive,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = Tokens.Color.TextSecondary,
                                    )
                                    Text(
                                        text = entry.name,
                                        color = Tokens.Color.TextPrimary,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (alreadyImported) {
                                        Box(
                                            Modifier
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(Tokens.Color.BgSunken)
                                                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(4.dp))
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                        ) {
                                            Text(
                                                text = "已导入",
                                                color = Tokens.Color.TextSecondary,
                                                fontSize = 10.5.sp,
                                            )
                                        }
                                    }
                                    if (entry.isDirectory) {
                                        WebDavDialogButton(
                                            text = "进入",
                                            enabled = !browseLoading && !importing,
                                            compact = true,
                                            onClick = {
                                                val nextSub = joinRelativePath(currentSubPath, entry.name)
                                                loadRemoteDir(mount, nextSub)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val statusHint = when {
                        toAddEntries.isNotEmpty() && toRemoveEntries.isNotEmpty() ->
                            "新增 ${toAddEntries.size} 项 · 移出 ${toRemoveEntries.size} 项（跨目录保留勾选）"
                        toAddEntries.isNotEmpty() ->
                            "待导入 ${toAddEntries.size} 项（当前目录已勾 $checkedInCurrentDir 项）"
                        toRemoveEntries.isNotEmpty() ->
                            "将从书库移出 ${toRemoveEntries.size} 项"
                        checkedInCurrentDir > 0 ->
                            "当前目录勾选的 $checkedInCurrentDir 项均已导入"
                        else ->
                            "勾选漫画文件夹或 CBZ/ZIP 归档导入（切换目录保留勾选）"
                    }
                    Text(
                        text = statusHint,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                    )
                    val actionText = when {
                        importing -> "处理中…"
                        toAddEntries.isNotEmpty() && toRemoveEntries.isEmpty() -> "导入新增 ${toAddEntries.size} 项"
                        toAddEntries.isEmpty() && toRemoveEntries.isNotEmpty() -> "移出取消的 ${toRemoveEntries.size} 项"
                        toAddEntries.isNotEmpty() && toRemoveEntries.isNotEmpty() -> "保存勾选变更"
                        else -> "导入选中到 WebDAV 书库"
                    }
                    WebDavDialogButton(
                        text = actionText,
                        primary = true,
                        enabled = hasSelectionChanges && !importing,
                        onClick = {
                            val addList = toAddEntries.toList()
                            val removeList = toRemoveEntries.toList()
                            scope.launch {
                                importing = true
                                browseError = null
                                var imported = 0
                                var removed = 0
                                try {
                                    withContext(Dispatchers.IO) {
                                        val existingBySourceId = repository.localLibraryItems.value
                                            .associateBy { it.shelfItem.entry.sourceMangaId }
                                        for (entry in addList) {
                                            val (manga, chapters) = WebDavLibrarySource.inspectEntryAsManga(mount, entry)
                                            if (chapters.isEmpty()) continue
                                            val existing = existingBySourceId[manga.sourceId]
                                            repository.importToLocalLibrary(
                                                manga = manga,
                                                chapters = chapters,
                                                addToShelf = existing?.inShelf ?: false,
                                                addedAt = existing?.addedAt ?: System.currentTimeMillis(),
                                            )
                                            imported++
                                        }
                                        if (removeList.isNotEmpty()) {
                                            val removeIds = removeList.mapNotNull { entry ->
                                                existingBySourceId[entry.toSourceMangaId()]?.shelfItem?.entry?.id
                                            }
                                            if (removeIds.isNotEmpty()) {
                                                repository.removeLocalMangaData(removeIds, recordIgnored = false)
                                                removed = removeIds.size
                                            }
                                        }
                                        if (imported > 0) {
                                            WebDavLibraryStore.markPartialIfNone(repository, mount.id)
                                        } else if (removed > 0) {
                                            val stillHasItems = repository.localLibraryItems.value.any {
                                                WebDavLibrarySource.mountIdOf(it.shelfItem.entry.sourceMangaId) == mount.id
                                            }
                                            if (!stillHasItems && mount.libraryMode == WebDavLibraryMode.PARTIAL) {
                                                WebDavLibraryStore.setLibraryMode(repository, mount.id, WebDavLibraryMode.NONE)
                                            }
                                        }
                                    }
                                    if (imported > 0 || removed > 0) {
                                        selection.clear()
                                        onImported(imported, mount.name)
                                    } else {
                                        browseError = "所选目录内未找到可导入的漫画章节"
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (err: Throwable) {
                                    browseError = "处理失败：${err.message ?: "未知错误"}"
                                } finally {
                                    importing = false
                                }
                            }
                        },
                    )
                }
            } else if (addingNew) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.Card))
                        .background(Tokens.Color.PanelCard)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    WebDavField("名称（可选）", nameInput, "例如：NAS 漫画库") { nameInput = it }
                    WebDavField("WebDAV 地址", urlInput, "https://dav.example.com/dav") { urlInput = it }
                    WebDavField("子目录（可选）", pathInput, "例如：Manga/Japanese") { pathInput = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(Modifier.weight(1f)) {
                            WebDavField("账号（可选）", userInput, "用户名") { userInput = it }
                        }
                        Box(Modifier.weight(1f)) {
                            WebDavField("密码（DPAPI 加密保存）", passInput, "密码或应用专用密码", password = true) {
                                passInput = it
                            }
                        }
                    }
                    formStatus?.let {
                        Text(it, color = Tokens.Color.TextPrimary, fontSize = 12.sp)
                    }
                    formError?.let {
                        Text(it, color = Tokens.Color.Danger, fontSize = 12.sp)
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        if (mounts.isNotEmpty()) {
                            WebDavDialogButton(
                                text = "取消",
                                enabled = !formBusy,
                                onClick = { addingNew = false },
                            )
                        }
                        WebDavDialogButton(
                            text = if (formBusy) "测试中…" else "测试连接",
                            enabled = !formBusy && urlInput.isNotBlank(),
                            onClick = {
                                val normalizedUrl = urlInput.trim()
                                if (!normalizedUrl.startsWith("http://", ignoreCase = true) &&
                                    !normalizedUrl.startsWith("https://", ignoreCase = true)
                                ) {
                                    formError = "请输入以 http:// 或 https:// 开头的 WebDAV 地址"
                                    return@WebDavDialogButton
                                }
                                val candidate = WebDavMount(
                                    name = nameInput.trim().ifBlank { normalizedUrl },
                                    baseUrl = normalizedUrl,
                                    remotePath = pathInput.trim(),
                                    username = userInput.trim(),
                                    password = passInput,
                                )
                                scope.launch {
                                    formBusy = true
                                    formError = null
                                    formStatus = null
                                    try {
                                        val res = WebDavLibraryStore.testMount(candidate)
                                        res.fold(
                                            onSuccess = { count -> formStatus = "连接成功 · 发现 $count 个条目" },
                                            onFailure = { err -> formError = err.message ?: "连接失败" },
                                        )
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (err: Throwable) {
                                        formError = err.message ?: "连接失败"
                                    } finally {
                                        formBusy = false
                                    }
                                }
                            },
                        )
                        WebDavDialogButton(
                            text = "保存到目录池",
                            primary = true,
                            enabled = !formBusy && urlInput.isNotBlank(),
                            onClick = {
                                val normalizedUrl = urlInput.trim()
                                if (!normalizedUrl.startsWith("http://", ignoreCase = true) &&
                                    !normalizedUrl.startsWith("https://", ignoreCase = true)
                                ) {
                                    formError = "请输入以 http:// 或 https:// 开头的 WebDAV 地址"
                                    return@WebDavDialogButton
                                }
                                val candidate = WebDavMount(
                                    name = nameInput.trim().ifBlank { normalizedUrl },
                                    baseUrl = normalizedUrl,
                                    remotePath = pathInput.trim(),
                                    username = userInput.trim(),
                                    password = passInput,
                                    libraryMode = WebDavLibraryMode.NONE,
                                )
                                scope.launch {
                                    formBusy = true
                                    formError = null
                                    try {
                                        val res = WebDavLibraryStore.testMount(candidate)
                                        res.fold(
                                            onSuccess = {
                                                withContext(Dispatchers.IO) {
                                                    WebDavLibraryStore.upsert(repository, candidate)
                                                }
                                                nameInput = ""
                                                urlInput = ""
                                                pathInput = ""
                                                userInput = ""
                                                passInput = ""
                                                addingNew = false
                                            },
                                            onFailure = { err ->
                                                formError = err.message ?: "保存前校验连接失败"
                                            },
                                        )
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (err: Throwable) {
                                        formError = err.message ?: "保存失败"
                                    } finally {
                                        formBusy = false
                                    }
                                }
                            },
                        )
                    }
                }
            } else {
                val fullCount = mounts.count { it.libraryMode == WebDavLibraryMode.FULL }
                val partialCount = mounts.count { it.libraryMode == WebDavLibraryMode.PARTIAL }
                Text(
                    text = "✓ 全量并入并在同步时扫描整个目录；— 保留部分手动导入（点击可在 未勾选 / 部分导入 / 全量并入 间循环切换）",
                    color = Tokens.Color.TextSecondary,
                    fontSize = 12.sp,
                )
                poolError?.let {
                    Text(it, color = Tokens.Color.Danger, fontSize = 12.sp)
                }
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(mounts, key = { it.id }) { mount ->
                        val hasImported = !importedSourceIdsByMount[mount.id].isNullOrEmpty()
                        val nextMode = nextWebDavLibraryMode(mount.libraryMode, hasImported)
                        val toggleMountMode = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    WebDavLibraryStore.setLibraryMode(repository, mount.id, nextMode)
                                }
                            }
                            Unit
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Tokens.Radius.Card))
                                .background(Tokens.Color.PanelCard)
                                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    enabled = !syncingPool,
                                    onClick = toggleMountMode,
                                )
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            WebDavTriStateCheckBox(
                                mode = mount.libraryMode,
                                enabled = !syncingPool,
                                onClick = toggleMountMode,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = mount.name,
                                        color = Tokens.Color.TextPrimary,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    val (badgeText, badgeColor) = when (mount.libraryMode) {
                                        WebDavLibraryMode.FULL -> "全量并入" to Tokens.Color.TextPrimary
                                        WebDavLibraryMode.PARTIAL -> "部分导入" to Tokens.Color.TextSecondary
                                        WebDavLibraryMode.NONE -> "仅保留目录" to Tokens.Color.TextTertiary
                                    }
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(Tokens.Color.BgSunken)
                                            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 6.dp, vertical = 1.dp),
                                    ) {
                                        Text(
                                            text = badgeText,
                                            color = badgeColor,
                                            fontSize = 10.5.sp,
                                        )
                                    }
                                }
                                Text(
                                    text = mount.displayAddress(),
                                    color = Tokens.Color.TextSecondary,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            WebDavDialogButton(
                                text = "浏览并导入",
                                enabled = !busy,
                                compact = true,
                                onClick = { activeMount = mount },
                            )
                            WebDavDialogButton(
                                text = if (removingMountId == mount.id) "移除中…" else "移除",
                                danger = true,
                                enabled = !busy,
                                compact = true,
                                onClick = {
                                    if (!busy) {
                                        poolError = null
                                        pendingRemoveMount = mount
                                    }
                                },
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val summary = if (partialCount > 0) {
                        "全量勾选 $fullCount 个 · 部分导入 $partialCount 个 / 共 ${mounts.size} 个目录"
                    } else {
                        "全量勾选 $fullCount / ${mounts.size} 个文件夹并入 WebDAV 书库"
                    }
                    Text(
                        text = summary,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                    )
                    WebDavDialogButton(
                        text = if (syncingPool) "同步中…" else "同步全量勾选到 WebDAV 书库",
                        primary = true,
                        enabled = fullCount > 0 && !busy,
                        onClick = {
                            scope.launch {
                                syncingPool = true
                                poolError = null
                                try {
                                    val report = WebDavLibrarySource.syncEnabledMounts(repository, mounts)
                                    if (report.failedMounts.isNotEmpty() && report.importedCount == 0) {
                                        poolError = report.failedMounts.joinToString("；") { "${it.first}：${it.second}" }
                                    } else {
                                        onSynced(report)
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (err: Throwable) {
                                    poolError = err.message ?: "同步失败"
                                } finally {
                                    syncingPool = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    pendingRemoveMount?.let { targetMount ->
        val importedCount = importedSourceIdsByMount[targetMount.id]?.size ?: 0
        val removingThis = removingMountId == targetMount.id
        Dialog(
            onDismissRequest = { if (!removingThis) pendingRemoveMount = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            val confirmShape = RoundedCornerShape(Tokens.Radius.Dialog)
            Column(
                Modifier
                    .widthIn(min = 380.dp, max = 440.dp)
                    .softDropShadow(elevation = 24.dp, cornerRadius = Tokens.Radius.Dialog)
                    .clip(confirmShape)
                    .background(Tokens.Color.PanelCanvas)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = "确认移除 WebDAV 挂载？",
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                        .background(Tokens.Color.PanelCard)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = targetMount.name,
                        color = Tokens.Color.TextPrimary,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = targetMount.displayAddress(),
                        color = Tokens.Color.TextSecondary,
                        fontSize = 11.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val impactLine = if (importedCount > 0) {
                        "将同时移除本地书库中来自该挂载的 $importedCount 部漫画记录，不会删除 WebDAV 远端文件。"
                    } else {
                        "仅移除本地挂载配置，不会删除 WebDAV 远端文件。"
                    }
                    Text(
                        text = impactLine,
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                    )
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    WebDavDialogButton(
                        text = "取消",
                        enabled = !removingThis,
                        onClick = { pendingRemoveMount = null },
                    )
                    WebDavDialogButton(
                        text = if (removingThis) "移除中…" else "确认移除",
                        dangerSolid = true,
                        enabled = !removingThis,
                        onClick = {
                            if (busy) return@WebDavDialogButton
                            scope.launch {
                                removingMountId = targetMount.id
                                poolError = null
                                try {
                                    val remaining = withContext(Dispatchers.IO) {
                                        val orphanIds = repository.localLibraryItems.value
                                            .filter { WebDavLibrarySource.mountIdOf(it.shelfItem.entry.sourceMangaId) == targetMount.id }
                                            .map { it.shelfItem.entry.id }
                                        if (orphanIds.isNotEmpty()) {
                                            repository.removeLocalMangaData(orphanIds, recordIgnored = false)
                                        }
                                        WebDavLibraryStore.remove(repository, targetMount.id)
                                    }
                                    pendingRemoveMount = null
                                    if (remaining.isEmpty()) addingNew = true
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (err: Throwable) {
                                    pendingRemoveMount = null
                                    poolError = err.message ?: "移除挂载失败"
                                } finally {
                                    removingMountId = null
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun WebDavDialogButton(
    text: String,
    primary: Boolean = false,
    danger: Boolean = false,
    dangerSolid: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg = when {
        !enabled -> Tokens.Color.BgSunken
        dangerSolid && hovered -> Tokens.Color.DangerHover
        dangerSolid -> Tokens.Color.Danger
        primary && hovered -> Tokens.Color.AccentHover
        primary -> Tokens.Color.Accent
        hovered -> Tokens.Color.HoverNeutral
        else -> Tokens.Color.BgElevatedSolid
    }
    val fg = when {
        !enabled -> Tokens.Color.TextTertiary
        dangerSolid -> Color.White
        primary -> Tokens.Color.OnAccent
        danger -> Tokens.Color.Danger
        else -> Tokens.Color.TextPrimary
    }
    val borderColor = if ((primary || dangerSolid) && enabled) Color.Transparent else Tokens.Color.BorderHairline
    val radius = if (compact) 7.dp else 9.dp
    Box(
        Modifier
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(radius))
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(
                horizontal = if (compact) 10.dp else 13.dp,
                vertical = if (compact) 5.dp else 7.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = fg,
            fontSize = if (compact) 12.sp else 12.5.sp,
            fontWeight = if (primary) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun WebDavTriStateCheckBox(
    mode: WebDavLibraryMode,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val isFull = mode == WebDavLibraryMode.FULL
    val isPartial = mode == WebDavLibraryMode.PARTIAL
    val bg = when {
        isFull && enabled -> Tokens.Color.Accent
        isFull -> Tokens.Color.TextTertiary
        hovered && enabled -> Tokens.Color.HoverNeutral
        else -> Tokens.Color.BgElevatedSolid
    }
    val borderColor = if (isFull) Color.Transparent else Tokens.Color.BorderHairline
    Box(
        Modifier
            .size(18.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(5.dp))
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Checkbox,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isFull -> Icon(
                imageVector = DockIcons.Check,
                contentDescription = null,
                tint = Tokens.Color.OnAccent,
                modifier = Modifier.size(12.dp),
            )
            isPartial -> Box(
                Modifier
                    .size(width = 9.dp, height = 2.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(if (enabled) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary),
            )
        }
    }
}

@Composable
private fun WebDavCheckBox(
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg = when {
        checked && enabled -> Tokens.Color.Accent
        checked -> Tokens.Color.TextTertiary
        hovered && enabled -> Tokens.Color.HoverNeutral
        else -> Tokens.Color.BgElevatedSolid
    }
    val borderColor = if (checked) Color.Transparent else Tokens.Color.BorderHairline
    Box(
        Modifier
            .size(18.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(5.dp))
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Checkbox,
            ) {
                onCheckedChange(!checked)
            },
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Icon(
                imageVector = DockIcons.Check,
                contentDescription = null,
                tint = Tokens.Color.OnAccent,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun WebDavField(
    label: String,
    value: String,
    placeholder: String,
    password: Boolean = false,
    onValueChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(Tokens.Color.PanelCanvas)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            if (value.isEmpty()) {
                Text(placeholder, color = Tokens.Color.TextSecondary.copy(alpha = 0.6f), fontSize = 13.sp)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = Tokens.Type.Body.toTextStyle().copy(color = Tokens.Color.TextPrimary, fontSize = 13.sp),
                cursorBrush = SolidColor(Tokens.Color.Accent),
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
