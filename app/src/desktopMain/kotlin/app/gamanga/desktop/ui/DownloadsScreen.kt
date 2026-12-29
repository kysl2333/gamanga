package app.gamanga.desktop.ui

import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.pressScale
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softDropShadow
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.DockReservedHeight
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.composed
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.CbzExporter
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.DownloadStatus
import app.gamanga.desktop.data.DownloadTask
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.data.sanitizeExportName
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.source.ComicInfoMeta
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.local.LocalLibraryWindows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope

/**
 * 下载管理页。
 *
 * 按漫画分组的任务列表：进行中（进度条）/ 等待中 / 失败（重试）/ 已完成（阅读 + 删除）。
 * 顶部一行总览：缓存占用、已缓存话数、进行中任务数；并发数设置行。
 *
 * 「阅读」从书架章节表重建 ReaderTarget（下载的书必然在书架——downloadChapter
 * 有 manga 外键），落到本章第一页；阅读器对已下载章节直接读本地文件。
 */
@Composable
fun DownloadsScreen(
    repository: LibraryRepository,
    downloadManager: DownloadManager = AppGraph.downloadManager,
    onRead: (ReaderTarget) -> Unit,
    /** 详情面板里「用浏览器打开」——本页**不跳页**，由壳层盖浏览器。 */
    onOpenBrowser: (url: String, domain: String) -> Unit,
    /** 纯本地模式下仅展示局域网自建书库的下载任务（不删除线上源下载记录）。 */
    pureLocalMode: Boolean = false,
    /** 打开书库浏览器（纯本地模式下切入内嵌本地书库页，正常模式开独立窗口）。 */
    onOpenLocalLibrary: () -> Unit = { LocalLibraryWindows.open() },
) {
    /**
     * 详情二级页宿主。
     */
    val detail = rememberDetailHostState(repository, downloadManager)

    /** 点书名 → 页内二级详情（封面/作者从书架条目补，离线第一帧也有内容）。 */
    fun openDetail(mangaId: String, fallbackTitle: String) {
        val type = DownloadManager.sourceTypeOf(mangaId) ?: return
        val entry = repository.mangaMetadata.value[mangaId]
        detail.open(
            SourceManga(
                sourceId = entry?.sourceMangaId ?: LibraryRepository.sourceMangaIdOf(mangaId),
                title = entry?.title ?: fallbackTitle,
                coverUrl = entry?.coverUrl,
                author = entry?.author,
            ),
            type,
        )
    }

    Box(Modifier.fillMaxSize().background(Tokens.Color.BgBase), contentAlignment = Alignment.TopCenter) {
        DownloadsContent(
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenDetail = { id, title -> openDetail(id, title) },
            pureLocalMode = pureLocalMode,
            onOpenLocalLibrary = onOpenLocalLibrary,
        )

        // 详情面板：与书架页 / 历史页 / 浏览页共用同一个宿主（动画、换源、
        // 选章下载、加移书架的行为完全一致，不会各飘一套）
        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

/**
 * 下载页的一级内容（列表本体）。
 *
 * 从 [DownloadsScreen] 拆出以便外层通过 `Box { 内容 + DetailHost }` 让详情面板覆盖在列表上方。
 */
@Composable
private fun DownloadsContent(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    onRead: (ReaderTarget) -> Unit,
    /** 点书名 → 页内二级详情（mangaId, 兜底标题）。 */
    onOpenDetail: (String, String) -> Unit,
    pureLocalMode: Boolean = false,
    onOpenLocalLibrary: () -> Unit = { LocalLibraryWindows.open() },
) {
    val rawTasks by downloadManager.tasks.collectAsState()
    val pausedTasks by downloadManager.pausedTasks.collectAsState()
    val tasks = remember(rawTasks, pureLocalMode) {
        app.gamanga.desktop.core.filterDownloadTasksForMode(rawTasks, pureLocalMode)
    }
    val metadata by repository.mangaMetadata.collectAsState()
    // 分组按下载顺序（最近入队在前，同毫秒按 mangaId 稳定次级排序）；组内按 createdAt 稳定排序。
    val groups = remember(tasks, metadata) {
        tasks.values
            .groupBy { it.mangaId }
            .map { (mangaId, list) -> mangaId to list.sortedBy { it.createdAt } }
            .sortedWith(
                compareByDescending<Pair<String, List<DownloadTask>>> { (_, list) ->
                    list.maxOfOrNull { it.createdAt } ?: 0L
                }.thenBy { (mangaId, _) -> mangaId }
            )
    }
    val (totalBytes, completedCount, activeTasks) = remember(tasks) {
        var bytes = 0L
        var done = 0
        val active = ArrayList<DownloadTask>()
        tasks.values.forEach { task ->
            bytes += task.totalBytes
            if (task.status == DownloadStatus.COMPLETED) done++
            else if (task.status == DownloadStatus.QUEUED || task.status == DownloadStatus.DOWNLOADING) active += task
        }
        Triple(bytes, done, active)
    }
    val activeCount = activeTasks.size
    // 响应式订阅全局暂停状态，与菜单栏下载键即时同步
    val paused by downloadManager.pausedState.collectAsState()
    val pausedActiveCount = remember(activeTasks, paused, pausedTasks) {
        activeTasks.count { paused || it.id in pausedTasks }
    }
    val runningOrQueuedCount = activeCount - pausedActiveCount
    val allActivePaused = activeCount > 0 && runningOrQueuedCount == 0
    val hasRunningDownloads = runningOrQueuedCount > 0
    // 实时下载速度：仅在存在活跃未暂停下载时按 500ms 采样速率窗，空闲态零轮询开销。
    val speedBps by produceState(0L, hasRunningDownloads) {
        if (!hasRunningDownloads) {
            value = 0L
            return@produceState
        }
        while (true) {
            value = downloadManager.speedBps()
            delay(500)
        }
    }

    val reduced = LocalReduceMotion.current
    var initialEntranceDone by remember(reduced) { mutableStateOf(reduced) }
    LaunchedEffect(reduced) {
        if (!reduced) {
            delay(Tokens.Motion.ExpandEnterMs.toLong() + 60L)
            initialEntranceDone = true
        }
    }
    val collapsed = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val retainedGroups = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val animatingExpandGroups = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val collapseSnapshot = collapsed.toMap()
    LaunchedEffect(collapseSnapshot, reduced) {
        groups.forEach { (id, _) -> if (collapsed[id] != true) retainedGroups[id] = true }
        if (!reduced) delay(maxOf(Tokens.Motion.ExpandEnterMs, Tokens.Motion.ExpandExitMs).toLong() + 20L)
        groups.forEach { (id, _) -> if (collapsed[id] == true) retainedGroups[id] = false }
        animatingExpandGroups.clear()
    }
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    var exportNotice by remember { mutableStateOf<String?>(null) }
    var transferredNotice by remember { mutableStateOf(false) }
    LaunchedEffect(exportNotice) {
        if (exportNotice != null) {
            delay(4000)
            exportNotice = null
            transferredNotice = false
        }
    }
    var pendingDelete by remember { mutableStateOf<Pair<String, String>?>(null) }
    pendingDelete?.let { (id, title) ->
        ConfirmDownloadDeletion(title, tasks.values.count { it.mangaId == id },
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                AppGraph.ioScope.launch { downloadManager.deleteMangaDownloads(id) }
            })
    }
    var pendingTaskDelete by remember { mutableStateOf<DownloadTask?>(null) }
    pendingTaskDelete?.let { target ->
        ConfirmSingleDownloadDeletion(
            task = target,
            onDismiss = { pendingTaskDelete = null },
            onConfirm = {
                pendingTaskDelete = null
                AppGraph.ioScope.launch { downloadManager.delete(target.id) }
            },
        )
    }
    var pendingTransfer by remember { mutableStateOf<Triple<String, String, Int>?>(null) }
    val localTransferRoot by produceState(LocalLibraryTransfer.defaultLocalLibraryDir().toFile(), pendingTransfer) {
        value = withContext(Dispatchers.IO) { LocalLibraryTransfer.localLibraryRoot(repository).toFile() }
    }
    pendingTransfer?.let { (mangaId, title, doneCount) ->
        ConfirmMoveToLocalLibrary(
            title = title,
            completedCount = doneCount,
            initialDir = localTransferRoot,
            onPickDirectory = { cur, onPicked ->
                fileDialog?.open(
                    AppFileDialogRequest(
                        mode = AppFileDialogMode.OPEN_DIRECTORY,
                        title = "选择书库浏览器保存文件夹",
                        confirmText = "保存到此文件夹",
                        initialDir = cur,
                        scopeKey = "local-transfer-target",
                        onPickFiles = { files -> files.firstOrNull()?.let(onPicked) },
                    )
                )
            },
            onDismiss = { pendingTransfer = null },
            onTransfer = { targetRoot, removeOriginal ->
                pendingTransfer = null
                val entry = metadata[mangaId]
                exportNotice = "正在将《$title》放入书库浏览器…"
                transferredNotice = false
                AppGraph.ioScope.launch {
                    val res = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                        repository = repository,
                        downloadManager = downloadManager,
                        mangaId = mangaId,
                        mangaTitle = title,
                        author = entry?.author,
                        coverUrl = entry?.coverUrl,
                        removeOriginalDownloads = removeOriginal,
                        targetRoot = targetRoot.toPath(),
                    )
                    withContext(Dispatchers.Main) {
                        res.fold(
                            onSuccess = { r ->
                                transferredNotice = true
                                val keptAfterExport = (r.exportedChapters - r.deletedDownloadCount).coerceAtLeast(0)
                                exportNotice = when {
                                    r.skippedChapters > 0 && r.deletedDownloadCount > 0 ->
                                        "已将《${r.title}》的 ${r.exportedChapters} 话放入书库浏览器（${r.skippedChapters} 话未成功已保留原缓存），并清理已验证的 ${r.deletedDownloadCount} 话原缓存"
                                    r.skippedChapters > 0 ->
                                        "已将《${r.title}》的 ${r.exportedChapters} 话放入书库浏览器（${r.skippedChapters} 话未成功已保留原缓存）"
                                    removeOriginal && keptAfterExport > 0 ->
                                        "已将《${r.title}》（${r.exportedChapters} 话）放入书库浏览器：已清理 ${r.deletedDownloadCount} 话原缓存，保留 ${keptAfterExport} 话未核验原缓存"
                                    r.deletedDownloads ->
                                        "已移动《${r.title}》（${r.exportedChapters} 话）到书库浏览器，并清理原下载缓存"
                                    else ->
                                        "已将《${r.title}》（${r.exportedChapters} 话）放入书库浏览器"
                                }
                            },
                            onFailure = { err ->
                                transferredNotice = false
                                exportNotice = "放入书库浏览器失败：${err.message ?: "未知错误"}"
                            },
                        )
                    }
                }
            },
        )
    }
    var filter by remember { mutableStateOf("全部") }

    fun exportSingleChapter(task: DownloadTask) {
        scope.launch {
            val dir = withContext(Dispatchers.IO) { downloadManager.completedChapterDir(task.id) }
            if (dir == null) {
                exportNotice = "该话尚未下载完成或本地文件缺失"
                return@launch
            }
            val safeMangaTitle = resolveDownloadGroupTitle(task.mangaId, listOf(task), metadata)
            val defaultName = "${sanitizeExportName(safeMangaTitle)}_${sanitizeExportName(task.chapterName)}.cbz"
            val entry = metadata[task.mangaId]
            val meta = ComicInfoMeta(
                title = task.chapterName,
                series = safeMangaTitle,
                writer = entry?.author,
            )
            fileDialog?.open(
                AppFileDialogRequest(
                    mode = AppFileDialogMode.SAVE_FILE,
                    title = "导出章节为 CBZ",
                    confirmText = "保存 CBZ",
                    extensions = setOf("cbz"),
                    defaultFileName = defaultName,
                    scopeKey = "export-cbz",
                    onPickFiles = { files ->
                        val dest = files.firstOrNull() ?: return@AppFileDialogRequest
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                CbzExporter.exportChapterToCbz(dir, dest.toPath(), meta)
                            }
                            exportNotice = res.fold(
                                onSuccess = { path -> "已导出 CBZ：${path.fileName}" },
                                onFailure = { err -> "导出失败：${err.message ?: "未知错误"}" },
                            )
                        }
                    },
                )
            )
        }
    }

    fun exportAllChapters(mangaId: String, title: String, list: List<DownloadTask>) {
        scope.launch {
            val pairs = withContext(Dispatchers.IO) {
                list.mapNotNull { task ->
                    downloadManager.completedChapterDir(task.id)?.let { dir -> task.chapterName to dir }
                }
            }
            if (pairs.isEmpty()) {
                exportNotice = "《$title》暂无可导出的已完成章节"
                return@launch
            }
            val author = metadata[mangaId]?.author
            fileDialog?.open(
                AppFileDialogRequest(
                    mode = AppFileDialogMode.OPEN_DIRECTORY,
                    title = "选择 CBZ 导出目标文件夹",
                    confirmText = "导出到此文件夹",
                    scopeKey = "export-cbz-dir",
                    onPickFiles = { files ->
                        val targetParent = files.firstOrNull() ?: return@AppFileDialogRequest
                        val sourceLabel = DownloadManager.sourceTypeOf(mangaId)?.let(::sourceNameOf)
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                CbzExporter.exportMangaToCbzDirectory(
                                    mangaTitle = title,
                                    author = author,
                                    chapters = pairs,
                                    targetParentDir = targetParent.toPath(),
                                    sourceLabel = sourceLabel,
                                    originId = mangaId,
                                )
                            }
                            exportNotice = res.fold(
                                onSuccess = { r -> "已导出《$title》共 ${r.exportedCount} 话 CBZ" },
                                onFailure = { err -> "批量导出失败：${err.message ?: "未知错误"}" },
                            )
                        }
                    },
                )
            )
        }
    }
    val shown = remember(groups, filter) {
        groups.map { (id, list) ->
            id to list.filter { task ->
                when (filter) {
                    "进行中" -> task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.QUEUED
                    "已完成" -> task.status == DownloadStatus.COMPLETED
                    "失败" -> task.status == DownloadStatus.FAILED
                    else -> true
                }
            }
        }.filter { it.second.isNotEmpty() }
    }
    Column(
        Modifier.widthIn(max = Tokens.Layout.WideFrameMaxWidth)
            .fillMaxSize()
            .padding(horizontal = Tokens.Layout.PagePaddingH)
            .padding(top = Tokens.Layout.PageTopInset)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            MixText("下载", color = Tokens.Color.TextPrimary, fontSize = Tokens.Type.Title.size, style = Tokens.Type.Title.toTextStyle())
        }
        Spacer(Modifier.height(Tokens.Space.Md))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Md)) {
            DownloadMetric("本地缓存", DownloadManager.formatBytes(totalBytes), Modifier.weight(1f))
            DownloadMetric("离线章节", "$completedCount 话", Modifier.weight(1f))
            DownloadMetric(if (allActivePaused) "队列已暂停" else "等待与下载", "$activeCount 话", Modifier.weight(1f))
            DownloadMetric("当前速度", "${DownloadManager.formatBytes(speedBps)}/s", Modifier.weight(1f))
        }
        Spacer(Modifier.height(Tokens.Space.Md))
        Row(horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm)) {
            listOf("全部", "进行中", "已完成", "失败").forEach { label ->
                app.gamanga.desktop.ui.shell.PageFilter(label, filter == label) { filter = label }
            }
        }
        Spacer(Modifier.height(Tokens.Space.Sm))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
        ) {
            ConcurrencyRow(repository = repository, downloadManager = downloadManager)
            Spacer(Modifier.weight(1f))
            if (activeCount > 0) {
                DownloadQueueControlButton(
                    icon = DockIcons.Pause,
                    label = "全部暂停",
                    enabled = runningOrQueuedCount > 0,
                    onClick = { AppGraph.ioScope.launch { downloadManager.pauseAll() } },
                )
                DownloadQueueControlButton(
                    icon = DockIcons.Play,
                    label = "全部开始",
                    enabled = paused || pausedActiveCount > 0,
                    accent = true,
                    onClick = {
                        AppGraph.ioScope.launch {
                            downloadManager.resumeAll(onlyLocalOrSelfHosted = pureLocalMode)
                        }
                    },
                )
            }
        }
        exportNotice?.let { msg ->
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = msg,
                    color = if (msg.contains("失败") || msg.contains("暂无") || msg.contains("缺失")) Tokens.Color.Danger else Tokens.Color.AccentText,
                    fontSize = 12.5.sp,
                )
                if (transferredNotice) {
                    TextAction("打开书库浏览器", onClick = onOpenLocalLibrary, idleColor = Tokens.Color.AccentText)
                }
            }
        }
        Spacer(Modifier.height(Tokens.Space.Md))

        // 空列表不再写说明文案（「去掉图片上的文字」）：
        // 页头指标 + 筛选 + 并发行已经说明了这是下载页，再堆一段长句只是噪音。
        if (groups.isEmpty()) return@Column

        val listState = rememberLazyListState()
        Box(Modifier.fillMaxSize().clipToBounds()) {
            LazyColumn(
                Modifier.fillMaxSize().padding(end = 24.dp),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(0.dp),
                contentPadding = PaddingValues(top = Tokens.Space.Sm, bottom = DockReservedHeight + Tokens.Space.Lg),
            ) {
                shown.forEach { (mangaId, list) ->
                    item(key = "gap:$mangaId") { Spacer(Modifier.height(Tokens.Space.Md)) }
                    item(key = "header:$mangaId") {
                        val title = resolveDownloadGroupTitle(mangaId, list, metadata)
                        val sourceType = DownloadManager.sourceTypeOf(mangaId)
                        val sourceName = sourceType?.let(::sourceNameOf)
                        val completedChapters = list.count { it.status == DownloadStatus.COMPLETED }
                        val hasDownloading = list.any {
                            it.status == DownloadStatus.DOWNLOADING && !paused && it.id !in pausedTasks
                        }
                        val hasPaused = list.any {
                            (it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED) &&
                                (paused || it.id in pausedTasks)
                        }
                        DownloadGroupHeader(title, metadata[mangaId]?.coverUrl, list.size,
                            sourceName = sourceName,
                            sourceType = sourceType,
                            hasDownloading = hasDownloading,
                            hasPaused = hasPaused,
                            expanded = collapsed[mangaId] != true,
                            onToggle = {
                                val nextCollapsed = collapsed[mangaId] != true
                                if (!nextCollapsed && !reduced) {
                                    animatingExpandGroups[mangaId] = true
                                } else {
                                    animatingExpandGroups.remove(mangaId)
                                }
                                collapsed[mangaId] = nextCollapsed
                            },
                            onOpenDetail = { onOpenDetail(mangaId, title) },
                            onExportAll = if (completedChapters > 0) { { exportAllChapters(mangaId, title, list) } } else null,
                            onMoveToLocal = if (completedChapters > 0) { { pendingTransfer = Triple(mangaId, title, completedChapters) } } else null,
                            onDelete = { pendingDelete = mangaId to title })
                    }
                    if (collapsed[mangaId] != true || (!reduced && retainedGroups[mangaId] == true)) items(list, key = { "task:${it.id}" }) { task ->
                        val expanded = collapsed[mangaId] != true
                        // CONSTRAINT: 首次进入下载页时展开项自 0.35f 舒展入场；入场完成后滚动复用直接从 1f 起步防重弹，
                        // 用户主动点开展开分组时自 0f 完整手风琴展开。
                        val shouldAnimateClickExpand = expanded && !reduced && animatingExpandGroups[mangaId] == true
                        val shouldAnimatePageEnter = expanded && !reduced && !initialEntranceDone
                        val visibility = remember(task.id) {
                            Animatable(
                                when {
                                    reduced -> if (expanded) 1f else 0f
                                    shouldAnimateClickExpand -> 0f
                                    shouldAnimatePageEnter -> 0.35f
                                    expanded -> 1f
                                    else -> 0f
                                },
                            )
                        }
                        LaunchedEffect(expanded, reduced) {
                            val target = if (expanded) 1f else 0f
                            if (reduced || visibility.value == target) {
                                visibility.snapTo(target)
                            } else {
                                visibility.animateTo(
                                    target,
                                    tween(
                                        durationMillis = if (expanded) Tokens.Motion.ExpandEnterMs else Tokens.Motion.ExpandExitMs,
                                        easing = Tokens.Motion.SectionEasing,
                                    ),
                                )
                            }
                        }
                        Box(Modifier.fillMaxWidth().clipToBounds().layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints)
                            layout(placeable.width, (placeable.height * visibility.value).toInt()) { placeable.placeRelative(0, 0) }
                        }.graphicsLayer { alpha = visibility.value; translationY = if (reduced) 0f else -6.dp.toPx() * (1f - visibility.value) }
                            .clip(if (task.id == list.last().id) RoundedCornerShape(bottomStart = Tokens.Radius.Card, bottomEnd = Tokens.Radius.Card) else RoundedCornerShape(0.dp))
                            .background(Tokens.Color.BgElevatedSolid)) {
                            val taskPaused = paused || task.id in pausedTasks
                            DownloadTaskCard(
                                task = task,
                                paused = taskPaused,
                                onRead = { readDownloaded(repository, task, onRead) },
                                onRetry = { AppGraph.ioScope.launch { downloadManager.retry(task.id) } },
                                onDelete = { pendingTaskDelete = task },
                                grouped = true,
                                onExportCbz = if (task.status == DownloadStatus.COMPLETED) { { exportSingleChapter(task) } } else null,
                                onPause = { AppGraph.ioScope.launch { downloadManager.pauseTask(task.id) } },
                                onResume = { AppGraph.ioScope.launch { downloadManager.resumeTask(task.id) } },
                            )
                        }
                    }
                }
                if (shown.isEmpty()) item(key = "empty") { Text("这个分类下暂无任务", Modifier.padding(Tokens.Space.Lg), color = Tokens.Color.TextSecondary) }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(10.dp)
            )
        }
    }
}

/**
 * 并发数设置行：同时下载几章。
 *
 * 章节级并发不宜过高：部分源按章消耗配额或需串行取图，章节级并发过高只会让取图阶段互相排队；
 * 真正并行加速的是章内图片字节下载（固定 4 路），其余章节排队等待以保持列表顺序稳定。
 */
@Composable
private fun ConcurrencyRow(repository: LibraryRepository, downloadManager: DownloadManager) {
    var concurrency by remember {
        mutableStateOf(
            repository.getPref(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY)?.toIntOrNull()
                ?: downloadManager.maxParallelChapters()
        )
    }
    fun apply(value: Int) {
        concurrency = value.coerceIn(1, 8)
        downloadManager.setMaxParallelChapters(concurrency)
        repository.setPrefAsync(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY, concurrency.toString())
    }
    Row(
        modifier = Modifier.height(30.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "同时下载",
            fontSize = 13.sp,
            color = Tokens.Color.TextSecondary,
        )
        Row(
            modifier = Modifier
                .height(30.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Control))
                .padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ConcurrencyStepButton(
                symbol = "−",
                enabled = concurrency > 1,
                onClick = { apply(concurrency - 1) },
            )
            Text(
                "$concurrency",
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Tokens.Color.TextPrimary,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"),
                modifier = Modifier.width(24.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            ConcurrencyStepButton(
                symbol = "+",
                enabled = concurrency < 8,
                onClick = { apply(concurrency + 1) },
            )
        }
        Text(
            "章",
            fontSize = 13.sp,
            color = Tokens.Color.TextSecondary,
        )
    }
}

@Composable
private fun ConcurrencyStepButton(symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = if (hovered && enabled) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Box(
        Modifier
            .size(24.dp)
            .clip(CircleShape)
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction, enabled = enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = when {
                !enabled -> Tokens.Color.TextTertiary
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
        )
    }
}

@Composable
private fun DownloadMetric(label: String, value: String, modifier: Modifier = Modifier) {
    val watermarkInk = Tokens.Color.TextTertiary.copy(alpha = .10f)
    Box(modifier.clip(RoundedCornerShape(Tokens.Radius.Card)).background(Tokens.Color.BgElevatedSolid)) {
        Canvas(Modifier.align(Alignment.BottomEnd).offset(x = 14.dp, y = 30.dp).size(86.dp)) {
            val ink = watermarkInk
            val stroke = 5.dp.toPx()
            val w = size.width; val h = size.height
            when (label) {
                "本地缓存" -> {
                    val layer = androidx.compose.ui.graphics.Path().apply { moveTo(w*.12f,h*.28f); lineTo(w*.5f,h*.08f); lineTo(w*.88f,h*.28f); lineTo(w*.5f,h*.48f); close() }
                    drawPath(layer, ink, style = Stroke(stroke))
                    listOf(.46f,.65f).forEach { y -> drawLine(ink, Offset(w*.12f,h*y), Offset(w*.5f,h*(y+.2f)), stroke); drawLine(ink, Offset(w*.5f,h*(y+.2f)), Offset(w*.88f,h*y), stroke) }
                }
                "离线章节" -> { drawRoundRect(ink, Offset(w*.2f,h*.1f), androidx.compose.ui.geometry.Size(w*.58f,h*.78f), androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()), style = Stroke(stroke)); drawLine(ink, Offset(w*.34f,h*.35f), Offset(w*.64f,h*.35f), stroke); drawLine(ink, Offset(w*.34f,h*.52f), Offset(w*.64f,h*.52f), stroke) }
                "当前速度" -> { drawArc(ink, 180f, 180f, false, Offset(w*.12f,h*.25f), androidx.compose.ui.geometry.Size(w*.76f,h*.76f), style = Stroke(stroke)); drawLine(ink, Offset(w*.5f,h*.64f), Offset(w*.76f,h*.31f), stroke) }
                else -> { drawLine(ink, Offset(w*.5f,h*.12f), Offset(w*.5f,h*.7f), stroke); drawLine(ink, Offset(w*.25f,h*.47f), Offset(w*.5f,h*.72f), stroke); drawLine(ink, Offset(w*.5f,h*.72f), Offset(w*.75f,h*.47f), stroke) }
            }
        }
        Column(Modifier.padding(Tokens.Space.Md)) {
            Text(label, color = Tokens.Color.TextSecondary, fontSize = Tokens.Type.Caption.size)
            Spacer(Modifier.height(Tokens.Space.Sm))
            Text(value, color = Tokens.Color.TextPrimary, fontSize = Tokens.Type.Subtitle.size, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun DialogDangerButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(Tokens.Color.Danger)
            .primaryClick(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
internal fun ConfirmDownloadDeletion(title: String, count: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss,
        containerColor = Tokens.Color.BgElevatedSolid, titleContentColor = Tokens.Color.TextPrimary, textContentColor = Tokens.Color.TextSecondary,
        title = { Text("删除《$title》的下载？") },
        text = { Text("将删除这部漫画的 $count 个下载任务及本地章节缓存，书架与阅读记录保留。") },
        confirmButton = { DialogDangerButton("删除下载", onClick = onConfirm) },
        dismissButton = { TextAction("取消", onClick = onDismiss) })
}

@Composable
internal fun ConfirmSingleDownloadDeletion(task: DownloadTask, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val completed = task.status == DownloadStatus.COMPLETED
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Tokens.Color.BgElevatedSolid,
        titleContentColor = Tokens.Color.TextPrimary,
        textContentColor = Tokens.Color.TextSecondary,
        title = { Text(if (completed) "删除「${task.chapterName}」的下载？" else "取消「${task.chapterName}」的下载？") },
        text = {
            Text(
                if (completed) "将删除本话已下载的本地图片缓存，书架与阅读记录保留。"
                else "将取消本话下载任务并清理已缓存的临时文件。"
            )
        },
        confirmButton = { DialogDangerButton(if (completed) "删除" else "取消下载", onClick = onConfirm) },
        dismissButton = { TextAction("返回", onClick = onDismiss) },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadIconAction(
    icon: ImageVector,
    tooltip: String,
    onClick: () -> Unit,
    semanticLabel: String = tooltip,
    idleTint: Color = Tokens.Color.TextSecondary,
    hoverTint: Color = Tokens.Color.AccentText,
    danger: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val effectiveIdle = if (danger) Tokens.Color.Danger.copy(alpha = 0.85f) else idleTint
    val effectiveHover = if (danger) Tokens.Color.Danger else hoverTint
    // CONSTRAINT: 零透明端必须使用同色系 alpha = 0f，禁止 Color.Transparent，避免悬停过渡闪灰。
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val tint by rememberPacedColorState(
        targetValue = if (hovered) effectiveHover else effectiveIdle,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    TooltipArea(
        tooltip = {
            val tipShape = RoundedCornerShape(Tokens.Radius.Control)
            Box(
                modifier = Modifier
                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Control)
                    .clip(tipShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, tipShape),
            ) {
                Text(
                    text = tooltip,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        },
        delayMillis = 220,
    ) {
        Box(
            Modifier
                .size(32.dp)
                .pressScale(interaction, reduced)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .drawBehind { drawRect(bgState.value) }
                .hoverable(interaction)
                .semantics { contentDescription = semanticLabel; onClick { onClick(); true } }
                .primaryClick(interactionSource = interaction, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DownloadQueueControlButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val bgState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.BgSunken.copy(alpha = 0.6f)
            accent && hovered -> Tokens.Color.AccentHover
            accent -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val fg = when {
        !enabled -> Tokens.Color.TextTertiary
        accent -> Tokens.Color.OnAccent
        hovered -> Tokens.Color.TextPrimary
        else -> Tokens.Color.TextSecondary
    }
    val borderColor = if (accent && enabled) Tokens.Color.Indicator else Tokens.Color.BorderHairline
    TooltipArea(
        tooltip = {
            val tipShape = RoundedCornerShape(Tokens.Radius.Control)
            Box(
                modifier = Modifier
                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Control)
                    .clip(tipShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, tipShape),
            ) {
                Text(
                    text = label,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        },
        delayMillis = 260,
    ) {
        Row(
            Modifier
                .height(30.dp)
                .then(if (enabled) Modifier.pressScale(interaction, reduced) else Modifier)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .drawBehind { drawRect(bgState.value) }
                .border(1.dp, borderColor, RoundedCornerShape(Tokens.Radius.Control))
                .hoverable(interaction, enabled = enabled)
                .then(if (enabled) Modifier.primaryClick(interactionSource = interaction, onClick = onClick) else Modifier)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
            )
        }
    }
}

@Composable
private fun ConfirmMoveToLocalLibrary(
    title: String,
    completedCount: Int,
    initialDir: java.io.File,
    onPickDirectory: (java.io.File, (java.io.File) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onTransfer: (targetDir: java.io.File, removeOriginalDownloads: Boolean) -> Unit,
) {
    var targetDir by remember(initialDir) { mutableStateOf(initialDir) }
    var removeOriginal by remember { mutableStateOf(false) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Tokens.Color.BgElevatedSolid,
        titleContentColor = Tokens.Color.TextPrimary,
        textContentColor = Tokens.Color.TextSecondary,
        title = { Text("放入书库浏览器") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("将《$title》已下载的 $completedCount 话打包为 CBZ 并加入书库浏览器。")
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Tokens.Color.BgSunken)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "保存到：${targetDir.absolutePath}",
                        modifier = Modifier.weight(1f),
                        fontSize = 12.sp,
                        color = Tokens.Color.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextAction("更改位置", idleColor = Tokens.Color.AccentText, onClick = {
                        onPickDirectory(targetDir) { chosen -> targetDir = chosen }
                    })
                }
                Row(
                    Modifier
                        .primaryClick { removeOriginal = !removeOriginal }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(
                        checked = removeOriginal,
                        onCheckedChange = { removeOriginal = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = Tokens.Color.Danger,
                            checkmarkColor = Color.White,
                            uncheckedColor = Tokens.Color.TextTertiary,
                        ),
                    )
                    Text(
                        "同时清理原下载缓存",
                        fontSize = 12.5.sp,
                        color = if (removeOriginal) Tokens.Color.Danger else Tokens.Color.TextPrimary,
                    )
                }
            }
        },
        confirmButton = {
            TextAction(
                "确定",
                idleColor = Tokens.Color.AccentText,
                danger = removeOriginal,
                onClick = { onTransfer(targetDir, removeOriginal) },
            )
        },
        dismissButton = { TextAction("取消", onClick = onDismiss) },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DownloadGroupHeader(
    title: String,
    coverUrl: String?,
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenDetail: () -> Unit,
    onDelete: () -> Unit,
    onExportAll: (() -> Unit)? = null,
    onMoveToLocal: (() -> Unit)? = null,
    sourceName: String? = null,
    sourceType: app.gamanga.desktop.model.SourceId? = null,
    hasDownloading: Boolean = false,
    hasPaused: Boolean = false,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var localCover by remember(coverUrl) {
        mutableStateOf(app.gamanga.desktop.data.CoverCache.peekLocalUri(coverUrl))
    }
    LaunchedEffect(coverUrl, sourceType) {
        if (localCover == null && !coverUrl.isNullOrBlank()) {
            localCover = if (sourceType != null) {
                app.gamanga.desktop.data.CoverCache.resolve(coverUrl, sourceType)
            } else {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.gamanga.desktop.data.CoverCache.localUri(coverUrl)
                }
            }
        }
    }
    val reduced = LocalReduceMotion.current
    val chevronRotation by rememberPacedFloatState(
        targetValue = if (expanded) 180f else 0f,
        durationMs = Tokens.Motion.ChevronMs,
        easing = Tokens.Motion.SectionEasing,
        reduced = reduced,
    )
    Row(
        Modifier
            .fillMaxWidth()
            .hoverable(interaction)
            .clip(if (expanded) RoundedCornerShape(topStart = Tokens.Radius.Card, topEnd = Tokens.Radius.Card) else RoundedCornerShape(Tokens.Radius.Card))
            .background(Tokens.Color.BgElevatedSolid)
            .primaryClick(onClick = onToggle)
            .padding(Tokens.Space.Md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 固定 36.dp 左侧槽位，与下方章节行 36.dp 状态图标严格同轴对齐
        Box(Modifier.width(36.dp), contentAlignment = Alignment.Center) {
            Box(
                Modifier
                    .size(32.dp, 44.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .semantics { contentDescription = "查看详情：$title"; onClick { onOpenDetail(); true } }
                    .primaryClick(onClick = onOpenDetail),
            ) {
                val displayCover = localCover ?: coverUrl?.takeIf {
                    sourceType == app.gamanga.desktop.model.SourceId.LOCAL ||
                        app.gamanga.desktop.source.isHttpOrHttpsUrl(it)
                }
                RemoteImage(
                    url = displayCover,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                    mediaAccess = app.gamanga.desktop.data.CoverCache.mediaAccessFor(displayCover, sourceType),
                )
            }
        }
        Row(
            Modifier
                .weight(1f)
                .semantics { contentDescription = "${if (expanded) "收起" else "展开"}下载：$title"; onClick { onToggle(); true } }
                .primaryClick(onClick = onToggle)
                .padding(vertical = Tokens.Space.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    title,
                    Modifier.weight(1f, fill = false),
                    fontSize = Tokens.Type.Subtitle.size,
                    fontWeight = FontWeight.SemiBold,
                    color = Tokens.Color.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!sourceName.isNullOrBlank()) {
                    Text(
                        text = sourceName,
                        fontSize = 11.sp,
                        color = Tokens.Color.TextSecondary,
                        maxLines = 1,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Tokens.Color.BgSunken)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                if (hasDownloading) {
                    TooltipArea(
                        tooltip = {
                            val tipShape = RoundedCornerShape(Tokens.Radius.Control)
                            Box(
                                modifier = Modifier
                                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Control)
                                    .clip(tipShape)
                                    .background(Tokens.Color.BgElevatedSolid)
                                    .border(1.dp, Tokens.Color.BorderHairline, tipShape),
                            ) {
                                Text(
                                    text = "正在下载",
                                    color = Tokens.Color.TextPrimary,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        },
                        delayMillis = 300,
                    ) {
                        if (reduced) {
                            Icon(
                                imageVector = DockIcons.Download,
                                contentDescription = "正在下载：$title",
                                tint = Tokens.Color.Indicator,
                                modifier = Modifier.size(14.dp),
                            )
                        } else {
                            LoadingArc(
                                modifier = Modifier.semantics { contentDescription = "正在下载：$title" },
                                size = 14.dp,
                                color = Tokens.Color.Indicator,
                                strokeWidth = 1.8.dp,
                            )
                        }
                    }
                }
                if (hasPaused) {
                    TooltipArea(
                        tooltip = {
                            val tipShape = RoundedCornerShape(Tokens.Radius.Control)
                            Box(
                                modifier = Modifier
                                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Control)
                                    .clip(tipShape)
                                    .background(Tokens.Color.BgElevatedSolid)
                                    .border(1.dp, Tokens.Color.BorderHairline, tipShape),
                            ) {
                                Text(
                                    text = "有已暂停的章节",
                                    color = Tokens.Color.TextPrimary,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        },
                        delayMillis = 300,
                    ) {
                        Icon(
                            imageVector = DockIcons.Pause,
                            contentDescription = "有已暂停的章节：$title",
                            tint = Tokens.Color.TextSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("$count 话", color = Tokens.Color.TextSecondary, fontSize = Tokens.Type.Caption.size)
                Icon(
                    imageVector = DockIcons.ChevronDown,
                    contentDescription = null,
                    tint = Tokens.Color.TextSecondary,
                    modifier = Modifier
                        .size(14.dp)
                        .graphicsLayer { rotationZ = chevronRotation },
                )
            }
        }
        // 右侧操作图标区统一 4.dp 间距，与下方章节行右侧图标逐列垂直对齐
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (onMoveToLocal != null) {
                DownloadIconAction(
                    icon = DockIcons.FolderPlus,
                    tooltip = "移至书库浏览器",
                    onClick = onMoveToLocal,
                    idleTint = Tokens.Color.AccentText,
                    hoverTint = Tokens.Color.AccentText,
                )
            }
            if (onExportAll != null) {
                DownloadIconAction(
                    icon = DockIcons.Archive,
                    tooltip = "导出整本 CBZ",
                    onClick = onExportAll,
                    idleTint = Tokens.Color.AccentText,
                    hoverTint = Tokens.Color.AccentText,
                )
            }
            Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                if (hovered) {
                    DownloadIconAction(
                        icon = DockIcons.Trash,
                        tooltip = "删除整部下载",
                        semanticLabel = "删除整部下载：$title",
                        onClick = onDelete,
                        danger = true,
                    )
                }
            }
        }
    }
}

@Composable
internal fun DownloadTaskCard(
    task: DownloadTask,
    paused: Boolean,
    onRead: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    grouped: Boolean = false,
    onExportCbz: (() -> Unit)? = null,
    onPause: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val lift = rememberPacedFloatState(
        targetValue = if (hovered && !reduced) -2f else 0f,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val active = task.status == DownloadStatus.DOWNLOADING
    val failed = task.status == DownloadStatus.FAILED
    val completed = task.status == DownloadStatus.COMPLETED
    val canPauseOrResume = task.status == DownloadStatus.DOWNLOADING || task.status == DownloadStatus.QUEUED
    Column(Modifier.fillMaxWidth()) {
    if (grouped) androidx.compose.material3.HorizontalDivider(Modifier.padding(horizontal = Tokens.Space.Md), color = Tokens.Color.BorderHairline, thickness = 1.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .hoverable(interaction)
            .graphicsLayer { translationY = if (grouped) 0f else lift.value.dp.toPx() }
            .then(
                if (grouped) Modifier else Modifier
                    .clip(RoundedCornerShape(Tokens.Radius.Card))
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Card))
            )
            .padding(Tokens.Space.Md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val statusBg = when {
            failed -> Tokens.Color.Danger
            active -> Tokens.Color.Accent
            completed -> Tokens.Color.Success
            else -> Tokens.Color.BgSunken
        }
        val statusIcon = when (task.status) {
            DownloadStatus.COMPLETED -> DockIcons.Check
            DownloadStatus.FAILED -> DockIcons.Alert
            DownloadStatus.DOWNLOADING -> DockIcons.Download
            DownloadStatus.QUEUED -> if (paused) DockIcons.Pause else DockIcons.History
        }
        val statusTint = when {
            failed -> Color.White
            active -> Tokens.Color.OnAccent
            completed -> Color.White
            else -> Tokens.Color.TextSecondary
        }
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .background(statusBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = statusIcon,
                contentDescription = null,
                tint = statusTint,
                modifier = Modifier.size(16.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.Space.Xs)) {
            Text(task.chapterName, color = Tokens.Color.TextPrimary, fontSize = Tokens.Type.Body.size, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val source = DownloadManager.sourceTypeOf(task.mangaId)?.let { sourceNameOf(it) } ?: "未知源"
            val status = when (task.status) {
                DownloadStatus.DOWNLOADING -> "下载中 · ${task.downloadedPages}/${task.pageCount} 页"
                DownloadStatus.QUEUED -> if (paused) {
                    if (task.pageCount > 0) "已暂停 · ${task.downloadedPages}/${task.pageCount} 页" else "已暂停"
                } else "等待下载"
                DownloadStatus.COMPLETED -> "${task.pageCount} 页 · ${DownloadManager.formatBytes(task.totalBytes)}"
                DownloadStatus.FAILED -> "失败 · ${task.error ?: "请重试"}"
            }
            Text("$source · $status", color = if (failed) Tokens.Color.Danger else Tokens.Color.TextSecondary, fontSize = Tokens.Type.Caption.size, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (active || task.status == DownloadStatus.QUEUED && task.downloadedPages > 0) LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth().height(3.dp), color = Tokens.Color.Indicator, trackColor = Tokens.Color.BgSunken)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (canPauseOrResume && onPause != null && onResume != null) {
                if (paused) {
                    DownloadIconAction(
                        icon = DockIcons.Play,
                        tooltip = "开始下载",
                        onClick = onResume,
                        idleTint = Tokens.Color.AccentText,
                        hoverTint = Tokens.Color.AccentText,
                    )
                } else {
                    DownloadIconAction(
                        icon = DockIcons.Pause,
                        tooltip = "暂停下载",
                        onClick = onPause,
                        idleTint = Tokens.Color.TextSecondary,
                        hoverTint = Tokens.Color.TextPrimary,
                    )
                }
            }
            if (completed) {
                DownloadIconAction(
                    icon = DockIcons.Shelf,
                    tooltip = "阅读",
                    onClick = onRead,
                    hoverTint = Tokens.Color.AccentText,
                )
            }
            if (completed && onExportCbz != null) {
                DownloadIconAction(
                    icon = DockIcons.Archive,
                    tooltip = "导出 CBZ",
                    onClick = onExportCbz,
                )
            }
            if (failed) {
                DownloadIconAction(
                    icon = DockIcons.Refresh,
                    tooltip = "重试",
                    onClick = onRetry,
                    hoverTint = Tokens.Color.AccentText,
                )
            }
            DownloadIconAction(
                icon = if (completed) DockIcons.Trash else DockIcons.Close,
                tooltip = if (completed) "删除" else "取消",
                onClick = onDelete,
                idleTint = Tokens.Color.TextSecondary,
                hoverTint = Tokens.Color.TextPrimary,
                danger = false,
            )
        }
    }
    }
}

/**
 * 从书架章节表重建 ReaderTarget 打开某一话。
 *
 * 章节 id 反解回源站 id（`<source>:<manga>#<chapter>` → `<chapter>`）——ReaderTarget 的
 * chapters 是 [SourceChapter]（源站形态），阅读器按 sourceChapterId 回源/读本地。
 */
private fun readDownloaded(
    repository: LibraryRepository,
    task: DownloadTask,
    onRead: (ReaderTarget) -> Unit,
) {
    val type = DownloadManager.sourceTypeOf(task.mangaId) ?: return
    val chapters = repository.sourceChaptersOf(task.mangaId)
    if (chapters.isEmpty()) return // 漫画已不在书架（孤儿任务，等清理）
    // 两边都是源站 id，直接比：enqueue() 存进 DownloadTask 的 chapterId 就是源站 id，
    // 而上面 chapters 也已用 sourceChapterIdOf 反解成源站 id，避免二次切分前缀导致匹配失败。
    val startIndex = chapters.indexOfFirst { it.id == task.chapterId }.coerceAtLeast(0)
    val resolvedTitle = resolveDownloadGroupTitle(task.mangaId, listOf(task), repository.mangaMetadata.value)
    onRead(
        ReaderTarget(
            type = type,
            sourceMangaId = LibraryRepository.sourceMangaIdOf(task.mangaId),
            title = resolvedTitle,
            chapters = chapters,
            startIndex = startIndex,
            localMangaId = task.mangaId,
        )
    )
}

internal fun resolveDownloadGroupTitle(
    mangaId: String,
    tasks: List<DownloadTask>,
    metadata: Map<String, MangaEntry>,
): String =
    tasks.firstNotNullOfOrNull { it.mangaTitle.takeIf(String::isNotBlank) }
        ?: metadata[mangaId]?.title?.takeIf(String::isNotBlank)
        ?: LibraryRepository.sourceMangaIdOf(mangaId)

/**
 * 只认主键的点击（桌面端专用，与 `HistoryScreen.primaryPress` 同一套口径）。
 *
 * 为什么不用 `Modifier.clickable`：桌面端它把右键也算点击——右键点书名会直接开详情，
 * 用户想弹上下文菜单时会被抢走。这里显式只认 `isPrimaryPressed`，
 * 并且**只在事件还没被更深的子件消费时**才触发。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.primaryClick(
    interactionSource: MutableInteractionSource? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = if (interactionSource == null) {
    this.onPointerEvent(PointerEventType.Press) { event ->
        if (!enabled) return@onPointerEvent
        if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
            event.changes.forEach { it.consume() }
            onClick()
        }
    }
} else {
    composed {
        var activePress by remember { mutableStateOf<PressInteraction.Press?>(null) }
        DisposableEffect(interactionSource) {
            onDispose {
                activePress?.let {
                    interactionSource.tryEmit(PressInteraction.Cancel(it))
                    activePress = null
                }
            }
        }
        this
            .onPointerEvent(PointerEventType.Press) { event ->
                if (!enabled) return@onPointerEvent
                if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
                    val pos = event.changes.firstOrNull()?.position ?: androidx.compose.ui.geometry.Offset.Zero
                    activePress?.let { interactionSource.tryEmit(PressInteraction.Cancel(it)) }
                    val press = PressInteraction.Press(pos)
                    activePress = press
                    interactionSource.tryEmit(press)
                    event.changes.forEach { it.consume() }
                    onClick()
                }
            }
            .onPointerEvent(PointerEventType.Release) {
                activePress?.let {
                    interactionSource.tryEmit(PressInteraction.Release(it))
                    activePress = null
                }
            }
            .onPointerEvent(PointerEventType.Exit) {
                activePress?.let {
                    interactionSource.tryEmit(PressInteraction.Cancel(it))
                    activePress = null
                }
            }
    }
}
