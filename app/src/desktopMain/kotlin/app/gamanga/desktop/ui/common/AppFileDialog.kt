package app.gamanga.desktop.ui.common

import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import app.gamanga.desktop.ui.SmoothLoadingArc
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.source.LocalMangaSource
import app.gamanga.desktop.source.SmbLibraryConnector
import app.gamanga.desktop.source.naturalCompare
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class AppFileDialogMode {
    OPEN_FILE,
    OPEN_DIRECTORY,
    SAVE_FILE,
    PICK_COVER,
}

enum class FileViewStyle {
    GRID,
    LIST,
}

enum class FileSortOrder(val label: String) {
    NAME_ASC("名称"),
    MODIFIED_DESC("最近修改"),
    SIZE_DESC("文件大小"),
}

data class AppFileDialogRequest(
    val mode: AppFileDialogMode,
    val title: String,
    val confirmText: String = defaultConfirmLabel(mode),
    val extensions: Set<String> = emptySet(),
    val defaultFileName: String? = null,
    val initialDir: File? = null,
    val scopeKey: String = mode.name.lowercase(Locale.ROOT),
    val allowMultiSelect: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val onDismiss: () -> Unit = {},
    val onPickFiles: (List<File>) -> Unit = {},
    val onPickUrl: ((String) -> Unit)? = null,
) {
    companion object {
        fun defaultConfirmLabel(mode: AppFileDialogMode): String = when (mode) {
            AppFileDialogMode.OPEN_FILE -> "打开"
            AppFileDialogMode.OPEN_DIRECTORY -> "选择此文件夹"
            AppFileDialogMode.SAVE_FILE -> "保存"
            AppFileDialogMode.PICK_COVER -> "使用这张图"
        }
    }
}

class AppFileDialogState {
    var current by mutableStateOf<AppFileDialogRequest?>(null)
        private set

    fun open(request: AppFileDialogRequest) {
        current = request
    }

    fun updateBusyError(busy: Boolean, error: String?) {
        current = current?.copy(busy = busy, error = error)
    }

    fun dismiss() {
        current = null
    }
}

val LocalFileDialogState = staticCompositionLocalOf<AppFileDialogState?> { null }

@Composable
fun rememberAppFileDialogState(): AppFileDialogState = remember { AppFileDialogState() }

@Composable
fun AppFileDialogHost(state: AppFileDialogState) {
    val req = state.current ?: return
    AppFileDialog(
        request = req,
        onDismiss = {
            if (!req.busy) {
                state.dismiss()
                req.onDismiss()
            }
        },
        onPickFiles = { files ->
            req.onPickFiles(files)
            if (req.mode != AppFileDialogMode.PICK_COVER) {
                state.dismiss()
            }
        },
        onPickUrl = req.onPickUrl,
    )
}

@Composable
fun AppFileDialog(
    request: AppFileDialogRequest,
    onDismiss: () -> Unit,
    onPickFiles: (List<File>) -> Unit,
    onPickUrl: ((String) -> Unit)? = null,
) {
    // CONSTRAINT: 必须使用 Dialog 顶层弹窗，避免从 AlertDialog 内（如「更改位置」）触发时被遮盖在后方。
    Dialog(
        onDismissRequest = { if (!request.busy) onDismiss() },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            dismissOnBackPress = !request.busy,
        ),
    ) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = !request.busy,
                    onClick = onDismiss,
                )
                .onPreviewKeyEvent { keyEvent ->
                    if (keyEvent.type == KeyEventType.KeyDown && keyEvent.key == Key.Escape && !request.busy) {
                        onDismiss()
                        true
                    } else {
                        false
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val width = minOf(980.dp, maxWidth - 48.dp)
            val height = minOf(620.dp, maxHeight - 48.dp)
            val shape = RoundedCornerShape(Tokens.Radius.Drawer)
            Box(
                Modifier
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .width(width)
                    .height(height)
                    .softDropShadow(
                        elevation = 28.dp,
                        cornerRadius = Tokens.Radius.Drawer,
                        color = Color(0x1C000000),
                    )
                    .clip(shape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, shape)
                    .padding(Tokens.Space.Xl),
            ) {
                AppFileDialogBody(
                    request = request,
                    onDismiss = onDismiss,
                    onPickFiles = onPickFiles,
                    onPickUrl = onPickUrl,
                )
            }
        }
    }
}

private enum class QuickPlaceGroup {
    COMMON,
    LOCAL_DRIVE,
    NETWORK,
}

private data class QuickPlace(
    val label: String,
    val file: File,
    val icon: ImageVector,
    val group: QuickPlaceGroup = QuickPlaceGroup.COMMON,
)

private data class PreviewMeta(
    val bitmap: ImageBitmap? = null,
    val subtitle: String? = null,
    val detail: String? = null,
)

@Composable
private fun AppFileDialogBody(
    request: AppFileDialogRequest,
    onDismiss: () -> Unit,
    onPickFiles: (List<File>) -> Unit,
    onPickUrl: ((String) -> Unit)?,
) {
    val startDir = remember(request.scopeKey, request.initialDir) {
        resolveInitialDialogDir(request.scopeKey, request.initialDir, request.mode)
    }
    var dir by remember(startDir) { mutableStateOf(startDir) }
    val history = remember(startDir) { mutableStateListOf(startDir) }
    var historyIdx by remember(startDir) { mutableStateOf(0) }

    var selected by remember { mutableStateOf<List<FileEntrySnapshot>>(emptyList()) }
    var filterQuery by remember { mutableStateOf("") }
    var sortOrder by remember { mutableStateOf(FileSortOrder.NAME_ASC) }
    var viewStyle by remember {
        mutableStateOf(
            if (request.mode == AppFileDialogMode.PICK_COVER || request.mode == AppFileDialogMode.OPEN_FILE) {
                FileViewStyle.GRID
            } else {
                FileViewStyle.LIST
            }
        )
    }
    var urlMode by remember(request.mode) { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf("") }
    var fileNameInput by remember(request.defaultFileName) {
        mutableStateOf(request.defaultFileName.orEmpty())
    }
    var editingPath by remember { mutableStateOf(false) }
    var pathDraft by remember(dir.absolutePath) { mutableStateOf(dir.absolutePath) }
    var creatingFolder by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var localError by remember(request.error) { mutableStateOf<String?>(request.error) }
    var dirRefreshSeed by remember { mutableStateOf(0) }
    var placesRefreshSeed by remember { mutableStateOf(0) }

    var places by remember { mutableStateOf(quickPlaces(includeSlowNetworkDiscovery = false)) }
    LaunchedEffect(placesRefreshSeed) {
        places = withContext(Dispatchers.IO) { quickPlaces(includeSlowNetworkDiscovery = true) }
    }
    val normalizedExts = remember(request.extensions) {
        request.extensions.map { it.lowercase(Locale.ROOT).trimStart('.') }.toSet()
    }
    var rawEntries by remember { mutableStateOf<List<FileEntrySnapshot>>(emptyList()) }
    var dirLoading by remember { mutableStateOf(true) }
    var dirInaccessibleMessage by remember { mutableStateOf<String?>(null) }
    val dirScope = rememberCoroutineScope()
    val dirLoader = remember { DirectorySnapshotLoader() }
    DisposableEffect(dirLoader) {
        onDispose { dirLoader.cancelActive() }
    }
    // CONSTRAINT: 目录枚举与属性采集全部在 IO 一次性快照完成，并以导航代际号隔离迟到结果，
    // 禁止在组合期或排序比较器中触碰磁盘 stat。
    LaunchedEffect(dir.absolutePath, dirRefreshSeed) {
        val targetDir = dir
        dirLoader.launchLoad(
            scope = dirScope,
            dir = targetDir,
            onLoading = {
                dirLoading = true
                dirInaccessibleMessage = null
            },
            onResult = { _, result ->
                when (result) {
                    is DirectorySnapshotResult.Loaded -> {
                        rawEntries = result.entries
                        dirInaccessibleMessage = null
                        localError = null
                        AppGraph.libraryRepository.setPrefAsync(lastDirPrefKey(request.scopeKey), targetDir.absolutePath)
                    }
                    is DirectorySnapshotResult.Inaccessible -> {
                        rawEntries = emptyList()
                        dirInaccessibleMessage = result.message
                        localError = result.message
                    }
                }
                dirLoading = false
            },
        )
    }
    val visibleEntries = remember(rawEntries, request.mode, normalizedExts, filterQuery, sortOrder) {
        filterAndSortEntrySnapshots(
            entries = rawEntries,
            directoriesOnly = request.mode == AppFileDialogMode.OPEN_DIRECTORY,
            extensions = normalizedExts,
            query = filterQuery,
            sortOrder = sortOrder,
        )
    }

    fun navigateTo(target: File) {
        val norm = runCatching { target.toPath().toAbsolutePath().normalize().toFile() }.getOrDefault(target)
        if (norm.absolutePath == dir.absolutePath) return
        while (history.size - 1 > historyIdx) {
            history.removeAt(history.lastIndex)
        }
        history.add(norm)
        historyIdx = history.lastIndex
        dir = norm
        selected = emptyList()
        filterQuery = ""
        editingPath = false
        creatingFolder = false
        localError = null
    }

    fun goBack() {
        if (historyIdx > 0) {
            historyIdx--
            dir = history[historyIdx]
            selected = emptyList()
            editingPath = false
        }
    }

    fun goForward() {
        if (historyIdx < history.lastIndex) {
            historyIdx++
            dir = history[historyIdx]
            selected = emptyList()
            editingPath = false
        }
    }

    fun goUp() {
        dir.parentFile?.let(::navigateTo)
    }

    fun openEntry(entry: FileEntrySnapshot) {
        if (entry.isDirectory) {
            if (request.mode == AppFileDialogMode.OPEN_DIRECTORY) {
                selected = listOf(entry)
            } else {
                navigateTo(entry.file)
            }
        } else {
            selected = listOf(entry)
            if (request.mode == AppFileDialogMode.SAVE_FILE) {
                fileNameInput = entry.name
            }
        }
        localError = null
    }

    fun confirmEntry(entry: FileEntrySnapshot) {
        if (entry.isDirectory) {
            navigateTo(entry.file)
            return
        }
        if (request.mode == AppFileDialogMode.OPEN_FILE || request.mode == AppFileDialogMode.PICK_COVER) {
            onPickFiles(listOf(entry.file))
        } else if (request.mode == AppFileDialogMode.SAVE_FILE) {
            fileNameInput = entry.name
        }
    }

    val saveTargetFile = remember(dir.absolutePath, fileNameInput, normalizedExts, request.mode) {
        if (request.mode == AppFileDialogMode.SAVE_FILE) {
            resolveSaveTarget(dir, fileNameInput, normalizedExts.firstOrNull())
        } else {
            null
        }
    }

    val dirTarget = remember(dir.absolutePath, selected, request.mode, dirLoading, dirInaccessibleMessage) {
        if (request.mode == AppFileDialogMode.OPEN_DIRECTORY) {
            selected.firstOrNull { it.isDirectory }?.file
                ?: dir.takeIf { !dirLoading && dirInaccessibleMessage == null }
        } else {
            null
        }
    }

    val canConfirm = !request.busy && when {
        request.mode == AppFileDialogMode.PICK_COVER && urlMode -> urlInput.isNotBlank()
        request.mode == AppFileDialogMode.SAVE_FILE -> saveTargetFile != null
        request.mode == AppFileDialogMode.OPEN_DIRECTORY -> dirTarget != null
        else -> selected.any { it.isFile }
    }

    fun submitConfirm() {
        if (!canConfirm) return
        when {
            request.mode == AppFileDialogMode.PICK_COVER && urlMode -> {
                onPickUrl?.invoke(urlInput.trim())
            }
            request.mode == AppFileDialogMode.SAVE_FILE -> {
                saveTargetFile?.let { onPickFiles(listOf(it)) }
            }
            request.mode == AppFileDialogMode.OPEN_DIRECTORY -> {
                dirTarget?.let { onPickFiles(listOf(it)) }
            }
            else -> {
                val files = selected.filter { it.isFile }.map { it.file }
                if (files.isNotEmpty()) onPickFiles(files)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        // 顶部标题行
        Row(verticalAlignment = Alignment.CenterVertically) {
            val headerIcon = when (request.mode) {
                AppFileDialogMode.OPEN_DIRECTORY -> DockIcons.Folder
                AppFileDialogMode.SAVE_FILE -> DockIcons.Download
                AppFileDialogMode.PICK_COVER -> DockIcons.Picture
                AppFileDialogMode.OPEN_FILE -> DockIcons.Archive
            }
            Box(
                Modifier
                    .size(32.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(Tokens.Color.AccentSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(headerIcon, contentDescription = null, tint = Tokens.Color.AccentText, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(Tokens.Space.Md))
            Column {
                MixText(
                    text = request.title,
                    style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    color = Tokens.Color.TextPrimary,
                )
                if (normalizedExts.isNotEmpty() && !urlMode) {
                    MixText(
                        text = "支持格式：${normalizedExts.joinToString(" / ") { ".$it" }}",
                        style = Tokens.Type.Micro.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (request.mode == AppFileDialogMode.PICK_COVER && onPickUrl != null) {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                        .background(Tokens.Color.BgSunken)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SegmentTab("本地文件", selected = !urlMode, enabled = !request.busy) { urlMode = false }
                    SegmentTab("网络链接", selected = urlMode, enabled = !request.busy) { urlMode = true }
                }
                Spacer(Modifier.width(Tokens.Space.Md))
            }
            if (request.busy) {
                MixText("处理中…", style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.TextTertiary)
                Spacer(Modifier.width(Tokens.Space.Sm))
            }
            CircleIconButton(
                icon = DockIcons.Close,
                contentDescription = "关闭",
                enabled = !request.busy,
                onClick = onDismiss,
            )
        }

        Spacer(Modifier.height(Tokens.Space.Md))

        if (request.mode == AppFileDialogMode.PICK_COVER && urlMode) {
            UrlCoverPane(
                url = urlInput,
                onUrlChange = { urlInput = it },
                modifier = Modifier.weight(1f),
            )
        } else {
            Row(Modifier.weight(1f)) {
                // 左侧常用位置、网络位置与本地磁盘（网络位置置前，带滚动条）
                val sidebarScroll = rememberScrollState()
                Box(
                    Modifier
                        .width(196.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                        .background(Tokens.Color.BgSunken),
                ) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(sidebarScroll)
                            .padding(vertical = Tokens.Space.Sm)
                            .padding(end = 6.dp),
                    ) {
                        val quickList = places.filter { it.group == QuickPlaceGroup.COMMON }
                        val networkList = places.filter { it.group == QuickPlaceGroup.NETWORK }
                        val driveList = places.filter { it.group == QuickPlaceGroup.LOCAL_DRIVE }
                        MixText(
                            text = "常用位置",
                            style = Tokens.Type.Micro.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                            modifier = Modifier.padding(horizontal = Tokens.Space.Md, vertical = 4.dp),
                        )
                        quickList.forEach { place ->
                            SidebarPlaceRow(
                                place = place,
                                active = place.file.absolutePath.equals(dir.absolutePath, ignoreCase = true),
                                onClick = { navigateTo(place.file) },
                            )
                        }
                        if (networkList.isNotEmpty()) {
                            Spacer(Modifier.height(Tokens.Space.Sm))
                            HorizontalDivider(Modifier.padding(horizontal = Tokens.Space.Md), color = Tokens.Color.BorderHairline)
                            Spacer(Modifier.height(Tokens.Space.Sm))
                            MixText(
                                text = "网络位置",
                                style = Tokens.Type.Micro.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                                modifier = Modifier.padding(horizontal = Tokens.Space.Md, vertical = 4.dp),
                            )
                            networkList.forEach { place ->
                                SidebarPlaceRow(
                                    place = place,
                                    active = place.file.absolutePath.equals(dir.absolutePath, ignoreCase = true),
                                    onClick = { navigateTo(place.file) },
                                )
                            }
                        }
                        if (driveList.isNotEmpty()) {
                            Spacer(Modifier.height(Tokens.Space.Sm))
                            HorizontalDivider(Modifier.padding(horizontal = Tokens.Space.Md), color = Tokens.Color.BorderHairline)
                            Spacer(Modifier.height(Tokens.Space.Sm))
                            MixText(
                                text = "本地磁盘",
                                style = Tokens.Type.Micro.toTextStyle(),
                                color = Tokens.Color.TextTertiary,
                                modifier = Modifier.padding(horizontal = Tokens.Space.Md, vertical = 4.dp),
                            )
                            driveList.forEach { place ->
                                SidebarPlaceRow(
                                    place = place,
                                    active = place.file.absolutePath.equals(dir.absolutePath, ignoreCase = true),
                                    onClick = { navigateTo(place.file) },
                                )
                            }
                        }
                    }
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(sidebarScroll),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(6.dp).padding(vertical = 4.dp),
                    )
                }

                Spacer(Modifier.width(Tokens.Space.Md))

                // 中间主导航 + 文件浏览区
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    // 工具栏：后退 / 前进 / 上一级 + 面包屑地址栏 + 搜索 + 视图 + 排序 + 新建文件夹
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SmallToolButton(DockIcons.ArrowLeft, "后退", enabled = historyIdx > 0, onClick = ::goBack)
                        SmallToolButton(DockIcons.ArrowRight, "前进", enabled = historyIdx < history.lastIndex, onClick = ::goForward)
                        SmallToolButton(DockIcons.ArrowUp, "上一级", enabled = dir.parentFile != null, onClick = ::goUp)

                        // 地址栏（支持面包屑点击 & 文本编辑跳转）
                        Box(
                            Modifier
                                .weight(1f)
                                .height(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Tokens.Color.BgSunken)
                                .border(
                                    1.dp,
                                    if (editingPath) Tokens.Color.Indicator.copy(alpha = 0.5f) else Tokens.Color.BorderHairline,
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    pathDraft = dir.absolutePath
                                    editingPath = true
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (editingPath) {
                                BasicTextField(
                                    value = pathDraft,
                                    onValueChange = { pathDraft = it },
                                    singleLine = true,
                                    textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                                    cursorBrush = SolidColor(Tokens.Color.Indicator),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .onPreviewKeyEvent { e ->
                                            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                            when (e.key) {
                                                Key.Enter -> {
                                                    val raw = pathDraft.trim()
                                                    val resolvedPath = SmbLibraryConnector.normalizeSmbUncPath(raw) ?: raw
                                                    val target = File(resolvedPath)
                                                    if (target.isDirectory) {
                                                        navigateTo(target)
                                                    } else if (target.isFile) {
                                                        target.parentFile?.let(::navigateTo)
                                                        openEntry(snapshotFileEntry(target))
                                                    } else {
                                                        localError = "找不到路径：$raw"
                                                    }
                                                    editingPath = false
                                                    true
                                                }
                                                Key.Escape -> {
                                                    editingPath = false
                                                    true
                                                }
                                                else -> false
                                            }
                                        },
                                )
                            } else {
                                val crumbs = remember(dir.absolutePath) { splitPathBreadcrumbs(dir) }
                                LazyRow(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    items(crumbs, key = { it.file.absolutePath }) { crumb ->
                                        BreadcrumbChip(
                                            label = crumb.label,
                                            isLast = crumb == crumbs.last(),
                                            onClick = { navigateTo(crumb.file) },
                                        )
                                        if (crumb != crumbs.last()) {
                                            MixText("/", style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.TextTertiary)
                                        }
                                    }
                                }
                            }
                        }

                        if (request.mode == AppFileDialogMode.SAVE_FILE || request.mode == AppFileDialogMode.OPEN_DIRECTORY) {
                            SmallToolButton(DockIcons.FolderPlus, "新建文件夹", enabled = !request.busy) {
                                creatingFolder = !creatingFolder
                                newFolderName = ""
                            }
                        }

                        SmallToolButton(
                            icon = DockIcons.Refresh,
                            contentDescription = "刷新目录与网络驱动器",
                            enabled = !request.busy,
                        ) {
                            localError = null
                            dirRefreshSeed++
                            placesRefreshSeed++
                        }

                        SmallToolButton(
                            icon = if (viewStyle == FileViewStyle.GRID) DockIcons.ListView else DockIcons.GridView,
                            contentDescription = if (viewStyle == FileViewStyle.GRID) "切到列表" else "切到缩略图网格",
                            enabled = true,
                        ) {
                            viewStyle = if (viewStyle == FileViewStyle.GRID) FileViewStyle.LIST else FileViewStyle.GRID
                        }
                    }

                    Spacer(Modifier.height(Tokens.Space.Sm))

                    // 第二工具行：当前目录搜索 + 排序 + 系统框兜底
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            Modifier
                                .weight(1f)
                                .height(30.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Tokens.Color.BgSunken)
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(DockIcons.Browse, null, tint = Tokens.Color.TextTertiary, modifier = Modifier.size(13.dp))
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (filterQuery.isEmpty()) {
                                    MixText("筛选当前目录…", style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.TextTertiary)
                                }
                                BasicTextField(
                                    value = filterQuery,
                                    onValueChange = { filterQuery = it },
                                    singleLine = true,
                                    textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                                    cursorBrush = SolidColor(Tokens.Color.Indicator),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            if (filterQuery.isNotEmpty()) {
                                MixText(
                                    text = "清空",
                                    style = Tokens.Type.Micro.toTextStyle(),
                                    color = Tokens.Color.AccentText,
                                    modifier = Modifier.clickable { filterQuery = "" },
                                )
                            }
                        }

                        SmallTextChip(
                            text = "排序：${sortOrder.label}",
                            onClick = {
                                val all = FileSortOrder.entries
                                sortOrder = all[(all.indexOf(sortOrder) + 1) % all.size]
                            },
                        )

                        SmallTextChip(
                            text = "系统框…",
                            onClick = {
                                val fallback = showNativeSystemFallback(
                                    mode = request.mode,
                                    title = request.title,
                                    confirmText = request.confirmText,
                                    startDir = dir,
                                    defaultFileName = fileNameInput.ifBlank { request.defaultFileName },
                                    extensions = normalizedExts,
                                )
                                if (fallback != null) {
                                    if (request.mode == AppFileDialogMode.SAVE_FILE) {
                                        val parent = fallback.parentFile ?: dir
                                        val resolved = resolveSaveTarget(parent, fallback.name, normalizedExts.firstOrNull())
                                        if (resolved != null) onPickFiles(listOf(resolved))
                                    } else {
                                        onPickFiles(listOf(fallback))
                                    }
                                }
                            },
                        )
                    }

                    if (creatingFolder) {
                        Spacer(Modifier.height(Tokens.Space.Sm))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Tokens.Color.AccentSoft)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MixText("新建文件夹：", style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.AccentText)
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(28.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Tokens.Color.BgElevatedSolid)
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (newFolderName.isEmpty()) {
                                    MixText("输入文件夹名称", style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.TextTertiary)
                                }
                                BasicTextField(
                                    value = newFolderName,
                                    onValueChange = { newFolderName = it },
                                    singleLine = true,
                                    textStyle = Tokens.Type.Caption.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                                    cursorBrush = SolidColor(Tokens.Color.Indicator),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            SmallTextChip("创建") {
                                val trimmed = newFolderName.trim()
                                if (trimmed.isNotEmpty()) {
                                    val created = File(dir, trimmed)
                                    if (runCatching { created.mkdirs() || created.isDirectory }.getOrDefault(false)) {
                                        creatingFolder = false
                                        dirRefreshSeed++
                                        navigateTo(created)
                                    } else {
                                        localError = "无法创建文件夹：$trimmed"
                                    }
                                }
                            }
                            SmallTextChip("取消") { creatingFolder = false }
                        }
                    }

                    Spacer(Modifier.height(Tokens.Space.Sm))

                    // 目录内容区域（列表 / 网格自由预览）
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .background(Tokens.Color.BgSunken),
                    ) {
                        if (dirLoading && visibleEntries.isEmpty()) {
                            Column(
                                Modifier.align(Alignment.Center).padding(Tokens.Space.Lg),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                SmoothLoadingArc(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = Tokens.Color.Indicator,
                                )
                                MixText(
                                    text = "正在读取目录…",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextSecondary,
                                )
                            }
                        } else if (dirInaccessibleMessage != null) {
                            Column(
                                Modifier.align(Alignment.Center).padding(Tokens.Space.Lg),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                MixText(
                                    text = dirInaccessibleMessage ?: "无法访问当前目录",
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.Danger,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(4.dp))
                                MixText(
                                    text = "可在左侧切换位置、返回上级目录，或点右上角「系统框…」",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        } else if (visibleEntries.isEmpty()) {
                            Column(
                                Modifier.align(Alignment.Center).padding(Tokens.Space.Lg),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                MixText(
                                    text = if (filterQuery.isNotBlank()) "没有匹配「${filterQuery.trim()}」的内容" else "当前文件夹为空",
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.TextSecondary,
                                )
                                Spacer(Modifier.height(4.dp))
                                MixText(
                                    text = "可在左侧切换位置、粘贴路径直达，或点右上角「系统框…」",
                                    style = Tokens.Type.Caption.toTextStyle(),
                                    color = Tokens.Color.TextTertiary,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        } else if (viewStyle == FileViewStyle.GRID) {
                            val gridState = rememberLazyGridState()
                            LazyVerticalGrid(
                                columns = GridCells.Adaptive(minSize = 112.dp),
                                state = gridState,
                                contentPadding = PaddingValues(10.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxSize().padding(end = 10.dp),
                            ) {
                                items(visibleEntries, key = { it.absolutePath }) { entry ->
                                    EntryGridCard(
                                        entry = entry,
                                        selected = selected.any { it.absolutePath == entry.absolutePath },
                                        onOpen = { openEntry(entry) },
                                        onConfirm = { confirmEntry(entry) },
                                    )
                                }
                            }
                            VerticalScrollbar(
                                adapter = rememberScrollbarAdapter(gridState),
                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(8.dp),
                            )
                        } else {
                            val listState = rememberLazyListState()
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(6.dp),
                                modifier = Modifier.fillMaxSize().padding(end = 10.dp),
                            ) {
                                items(visibleEntries, key = { it.absolutePath }) { entry ->
                                    EntryListRow(
                                        entry = entry,
                                        selected = selected.any { it.absolutePath == entry.absolutePath },
                                        onOpen = { openEntry(entry) },
                                        onConfirm = { confirmEntry(entry) },
                                    )
                                }
                            }
                            VerticalScrollbar(
                                adapter = rememberScrollbarAdapter(listState),
                                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(8.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.width(Tokens.Space.Md))

                // 右侧智能预览区
                PreviewInspectorPane(
                    mode = request.mode,
                    selected = selected.firstOrNull(),
                    currentDir = dir,
                    saveTarget = saveTargetFile,
                    dirTarget = dirTarget,
                    modifier = Modifier.width(228.dp).fillMaxHeight(),
                )
            }
        }

        localError?.let { msg ->
            Spacer(Modifier.height(Tokens.Space.Sm))
            MixText(msg, style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.Danger)
        }

        Spacer(Modifier.height(Tokens.Space.Md))

        // 底部动作区：SAVE_FILE 提供可编辑文件名输入框
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Md),
        ) {
            if (request.mode == AppFileDialogMode.SAVE_FILE) {
                MixText("文件名", style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.TextSecondary)
                Box(
                    Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                        .background(Tokens.Color.BgSunken)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Control))
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (fileNameInput.isEmpty()) {
                        MixText("输入保存文件名", style = Tokens.Type.Body.toTextStyle(), color = Tokens.Color.TextTertiary)
                    }
                    BasicTextField(
                        value = fileNameInput,
                        onValueChange = { fileNameInput = it; localError = null },
                        singleLine = true,
                        textStyle = Tokens.Type.Body.toTextStyle(AppFont.Ui).copy(color = Tokens.Color.TextPrimary),
                        cursorBrush = SolidColor(Tokens.Color.Indicator),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onPreviewKeyEvent { e ->
                                if (e.type == KeyEventType.KeyDown && e.key == Key.Enter && canConfirm) {
                                    submitConfirm()
                                    true
                                } else {
                                    false
                                }
                            },
                    )
                }
            } else {
                val hint = when {
                    request.mode == AppFileDialogMode.PICK_COVER && urlMode ->
                        "粘贴图片直链（http/https），下载后按内容保存"
                    request.mode == AppFileDialogMode.OPEN_DIRECTORY ->
                        "目标目录：${dirTarget?.absolutePath ?: dir.absolutePath}"
                    selected.isNotEmpty() ->
                        "已选：${selected.first().name}"
                    else -> "双击文件夹进入，双击或选中后点「${request.confirmText}」"
                }
                MixText(
                    text = hint,
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            DialogButton(text = "取消", primary = false, enabled = !request.busy, onClick = onDismiss)
            DialogButton(
                text = if (request.mode == AppFileDialogMode.PICK_COVER && urlMode) "下载并使用" else request.confirmText,
                primary = true,
                enabled = canConfirm,
                onClick = ::submitConfirm,
            )
        }
    }
}

@Composable
private fun PreviewInspectorPane(
    mode: AppFileDialogMode,
    selected: FileEntrySnapshot?,
    currentDir: File,
    saveTarget: File?,
    dirTarget: File?,
    modifier: Modifier = Modifier,
) {
    val preview by produceState<PreviewMeta>(
        initialValue = PreviewMeta(),
        selected?.absolutePath,
    ) {
        value = PreviewMeta()
        val f = selected?.file ?: return@produceState
        value = withContext(Dispatchers.IO) { loadPreviewMeta(f) }
    }

    Column(
        modifier
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(Tokens.Color.BgSunken)
            .padding(Tokens.Space.Md),
    ) {
        MixText(
            text = when (mode) {
                AppFileDialogMode.SAVE_FILE -> "导出目标预览"
                AppFileDialogMode.OPEN_DIRECTORY -> "目录预览"
                else -> "文件预览"
            },
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = Tokens.Color.TextSecondary,
        )
        Spacer(Modifier.height(Tokens.Space.Sm))

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(Tokens.Color.BgElevatedSolid)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            when {
                preview.bitmap != null -> Image(
                    bitmap = preview.bitmap!!,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().padding(8.dp),
                )
                selected != null -> Column(
                    Modifier.padding(Tokens.Space.Md),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = iconForEntry(selected),
                        contentDescription = null,
                        tint = Tokens.Color.AccentText,
                        modifier = Modifier.size(34.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    MixText(
                        text = selected.name,
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextPrimary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
                else -> Column(
                    Modifier.padding(Tokens.Space.Md),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        imageVector = if (mode == AppFileDialogMode.OPEN_DIRECTORY) DockIcons.Folder else DockIcons.Picture,
                        contentDescription = null,
                        tint = Tokens.Color.TextTertiary,
                        modifier = Modifier.size(30.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    MixText(
                        text = when (mode) {
                            AppFileDialogMode.OPEN_DIRECTORY -> currentDir.name.ifBlank { currentDir.absolutePath }
                            AppFileDialogMode.SAVE_FILE -> saveTarget?.name ?: "等待输入文件名"
                            else -> "点击左侧文件\n实时预览"
                        },
                        style = Tokens.Type.Caption.toTextStyle(),
                        color = Tokens.Color.TextTertiary,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        Spacer(Modifier.height(Tokens.Space.Sm))

        if (selected != null) {
            MixText(
                text = selected.name,
                style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                color = Tokens.Color.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            preview.subtitle?.let {
                Spacer(Modifier.height(2.dp))
                MixText(it, style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.AccentText)
            }
            preview.detail?.let {
                Spacer(Modifier.height(2.dp))
                MixText(it, style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"), color = Tokens.Color.TextTertiary)
            }
        } else if (mode == AppFileDialogMode.SAVE_FILE && saveTarget != null) {
            MixText(
                text = saveTarget.absolutePath,
                style = Tokens.Type.Micro.toTextStyle(),
                color = Tokens.Color.TextSecondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (saveTarget.exists()) {
                Spacer(Modifier.height(4.dp))
                MixText("目标文件已存在，确认后将覆盖", style = Tokens.Type.Micro.toTextStyle(), color = Tokens.Color.Warning)
            }
        } else if (mode == AppFileDialogMode.OPEN_DIRECTORY && dirTarget != null) {
            MixText(
                text = dirTarget.absolutePath,
                style = Tokens.Type.Micro.toTextStyle(),
                color = Tokens.Color.TextSecondary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EntryGridCard(
    entry: FileEntrySnapshot,
    selected: Boolean,
    onOpen: () -> Unit,
    onConfirm: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val thumb by produceState<ImageBitmap?>(initialValue = null, entry.absolutePath) {
        value = if (entry.isFile && entry.extensionLower in ImagePreviewExts) {
            withContext(Dispatchers.IO) { loadGridThumbnail(entry.file) }
        } else {
            null
        }
    }
    var lastClickAt by remember(entry.absolutePath) { mutableStateOf(0L) }
    val shape = RoundedCornerShape(10.dp)
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.AccentSoft
            hovered -> Tokens.Color.BgElevatedSolid
            else -> Tokens.Color.BgElevatedSolid.copy(alpha = 0.72f)
        },
        durationMs = 140,
        reduced = LocalReduceMotion.current,
    )

    Column(
        Modifier
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) Tokens.Color.Indicator else Tokens.Color.BorderHairline,
                shape = shape,
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = {
                    val now = System.currentTimeMillis()
                    val doubleClick = now - lastClickAt < DoubleClickWindowMs
                    lastClickAt = now
                    if (doubleClick) onConfirm() else onOpen()
                },
            )
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1.1f)
                .clip(RoundedCornerShape(7.dp))
                .background(Tokens.Color.BgSunken),
            contentAlignment = Alignment.Center,
        ) {
            if (thumb != null) {
                Image(
                    bitmap = thumb!!,
                    contentDescription = entry.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = iconForEntry(entry),
                    contentDescription = null,
                    tint = if (entry.isDirectory) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        MixText(
            text = entry.name,
            style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
            color = if (selected) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun EntryListRow(
    entry: FileEntrySnapshot,
    selected: Boolean,
    onOpen: () -> Unit,
    onConfirm: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.AccentSoft
            hovered -> Tokens.Color.BgElevatedSolid
            else -> Tokens.Color.BgElevatedSolid.copy(alpha = 0f)
        },
        durationMs = 140,
        reduced = LocalReduceMotion.current,
    )
    var lastClickAt by remember(entry.absolutePath) { mutableStateOf(0L) }
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT) }

    Row(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .padding(vertical = 1.dp)
            .clip(RoundedCornerShape(8.dp))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = {
                    val now = System.currentTimeMillis()
                    val doubleClick = now - lastClickAt < DoubleClickWindowMs
                    lastClickAt = now
                    if (doubleClick) onConfirm() else onOpen()
                },
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = iconForEntry(entry),
            contentDescription = null,
            tint = if (entry.isDirectory) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.width(Tokens.Space.Sm))
        MixText(
            text = entry.name,
            style = Tokens.Type.Caption.toTextStyle(),
            color = if (selected) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(Tokens.Space.Sm))
        MixText(
            text = dateFmt.format(Date(entry.lastModified)),
            style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
            color = Tokens.Color.TextTertiary,
        )
        if (entry.isFile) {
            Spacer(Modifier.width(Tokens.Space.Md))
            MixText(
                text = humanSize(entry.length),
                style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                color = Tokens.Color.TextSecondary,
                modifier = Modifier.width(64.dp),
                textAlign = TextAlign.End,
            )
        } else {
            Spacer(Modifier.width(76.dp))
        }
    }
}

@Composable
private fun SidebarPlaceRow(place: QuickPlace, active: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.BgElevatedSolid
            hovered -> Tokens.Color.BgElevatedSolid.copy(alpha = 0.65f)
            else -> Tokens.Color.BgElevatedSolid.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = LocalReduceMotion.current,
    )
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Tokens.Space.Sm, vertical = 1.5.dp)
            .clip(RoundedCornerShape(8.dp))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = place.icon,
            contentDescription = null,
            tint = if (active) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
            modifier = Modifier.size(14.dp),
        )
        MixText(
            text = place.label,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = if (active) FontWeight.Medium else FontWeight.Normal),
            color = if (active) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BreadcrumbChip(label: String, isLast: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (hovered) Tokens.Color.BgElevatedSolid else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Micro.toTextStyle().copy(fontWeight = if (isLast) FontWeight.Medium else FontWeight.Normal),
            color = if (isLast || hovered) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallToolButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered && enabled) Tokens.Color.HoverNeutral else Color.Transparent)
            .border(1.dp, if (hovered && enabled) Tokens.Color.BorderHairline else Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = when {
                !enabled -> Tokens.Color.TextTertiary
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun SmallTextChip(text: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Micro.toTextStyle(),
            color = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary,
        )
    }
}

@Composable
private fun SegmentTab(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered && enabled -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = LocalReduceMotion.current,
    )
    Box(
        Modifier
            .clip(RoundedCornerShape(7.dp))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction, enabled = enabled)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        MixText(
            text = label,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered && enabled -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
        )
    }
}

@Composable
private fun CircleIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(if (hovered) Tokens.Color.HoverNeutral else Color.Transparent)
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = if (hovered) Tokens.Color.TextPrimary else Tokens.Color.TextSecondary, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun DialogButton(
    text: String,
    primary: Boolean,
    enabled: Boolean,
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
    Box(
        Modifier
            .graphicsLayer { val s = scaleState.value; scaleX = s; scaleY = s }
            .height(36.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .drawBehind { drawRect(bgState.value) }
            .border(
                1.dp,
                if (primary && enabled) Color.Transparent else Tokens.Color.BorderHairline,
                RoundedCornerShape(Tokens.Radius.Control),
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = Tokens.Space.Lg),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = text,
            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = when {
                !enabled -> Tokens.Color.TextTertiary
                primary -> Tokens.Color.OnAccent
                else -> Tokens.Color.TextSecondary
            },
        )
    }
}

@Composable
private fun UrlCoverPane(url: String, onUrlChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val preview by produceState<ImageBitmap?>(initialValue = null, url) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            value = null
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            suspendRunCatching {
                val bytes = Http.getBytes(trimmed)
                if (bytes.isEmpty() || bytes.size > 24 * 1024 * 1024) null
                else ImageCache.decodeDownscaled(bytes, maxSide = 720)
            }.getOrNull()
        }
    }
    Row(modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Lg)) {
        Column(Modifier.weight(1f)) {
            MixText(
                text = "粘贴图片直链（http/https）。下载后按内容保存本地副本，不受原站后续删图或防盗链影响。",
                style = Tokens.Type.Body.toTextStyle(),
                color = Tokens.Color.TextSecondary,
            )
            Spacer(Modifier.height(Tokens.Space.Md))
            OutlinedTextField(
                value = url,
                onValueChange = onUrlChange,
                singleLine = true,
                placeholder = { Text("https://example.com/cover.jpg", fontSize = 13.sp) },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Tokens.Color.Indicator,
                    unfocusedBorderColor = Tokens.Color.BorderHairline,
                    cursorColor = Tokens.Color.Indicator,
                    focusedTextColor = Tokens.Color.TextPrimary,
                    unfocusedTextColor = Tokens.Color.TextPrimary,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Box(
            Modifier
                .width(240.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .background(Tokens.Color.BgSunken),
            contentAlignment = Alignment.Center,
        ) {
            if (preview != null) {
                Image(preview!!, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(10.dp))
            } else {
                MixText("输入有效图片链接后\n将自动显示预览", style = Tokens.Type.Caption.toTextStyle(), color = Tokens.Color.TextTertiary, textAlign = TextAlign.Center)
            }
        }
    }
}

// ---------------------------------------------------------------- 纯逻辑与辅助函数

internal data class PathBreadcrumb(
    val label: String,
    val file: File,
)

internal fun splitPathBreadcrumbs(dir: File): List<PathBreadcrumb> {
    val chain = mutableListOf<PathBreadcrumb>()
    var cur: File? = dir.absoluteFile
    while (cur != null) {
        val pathStr = cur.path.trimEnd('\\', '/')
        val rawName = cur.name
        val label = when {
            pathStr.startsWith("\\\\") && rawName.isBlank() -> pathStr
            rawName.isBlank() -> pathStr.ifBlank { cur.path }
            else -> rawName
        }
        chain.add(PathBreadcrumb(label, cur))
        cur = cur.parentFile
        if (cur != null && cur.path.trimEnd('\\', '/') == "\\\\") break
    }
    return chain.asReversed()
}

internal data class FileEntrySnapshot(
    val file: File,
    val absolutePath: String,
    val name: String,
    val extensionLower: String,
    val isDirectory: Boolean,
    val isFile: Boolean,
    val isHidden: Boolean,
    val lastModified: Long,
    val length: Long,
)

internal sealed class DirectorySnapshotResult {
    data class Loaded(val dir: File, val entries: List<FileEntrySnapshot>) : DirectorySnapshotResult()
    data class Inaccessible(val dir: File, val message: String) : DirectorySnapshotResult()
}

internal fun snapshotFileEntry(file: File): FileEntrySnapshot {
    val isDir = runCatching { file.isDirectory }.getOrDefault(false)
    val isRegularFile = !isDir && runCatching { file.isFile }.getOrDefault(false)
    val hidden = runCatching { file.isHidden }.getOrDefault(false)
    val modified = runCatching { file.lastModified() }.getOrDefault(0L)
    val size = if (isRegularFile) runCatching { file.length() }.getOrDefault(0L) else 0L
    return FileEntrySnapshot(
        file = file,
        absolutePath = file.absolutePath,
        name = file.name,
        extensionLower = file.extension.lowercase(Locale.ROOT),
        isDirectory = isDir,
        isFile = isRegularFile,
        isHidden = hidden,
        lastModified = modified,
        length = size,
    )
}

internal fun loadDirectorySnapshot(dir: File): DirectorySnapshotResult {
    val accessibleDir = runCatching { dir.isDirectory }.getOrDefault(false)
    if (!accessibleDir) {
        return DirectorySnapshotResult.Inaccessible(
            dir = dir,
            message = "无法访问路径：${dir.path}（请确认磁盘或 SMB 网络共享已连接）",
        )
    }
    val raw = runCatching { dir.listFiles() }.getOrNull()
        ?: return DirectorySnapshotResult.Inaccessible(
            dir = dir,
            message = "无法读取目录内容：${dir.path}（请检查访问权限或网络共享连接）",
        )
    val snapshots = ArrayList<FileEntrySnapshot>(raw.size)
    for (child in raw) {
        snapshots.add(snapshotFileEntry(child))
    }
    return DirectorySnapshotResult.Loaded(dir = dir, entries = snapshots)
}

/**
 * 异步目录快照加载协调器：每次导航递增代际号并取消前一次在飞加载，隔离迟到结果。
 */
internal class DirectorySnapshotLoader(
    private val loadOnIo: suspend (File) -> DirectorySnapshotResult = { dir ->
        withContext(Dispatchers.IO) { loadDirectorySnapshot(dir) }
    },
) {
    private val generation = AtomicLong(0L)
    private val activeJobLock = Any()
    private var activeJob: Job? = null

    fun currentGeneration(): Long = generation.get()

    fun launchLoad(
        scope: CoroutineScope,
        dir: File,
        onLoading: (gen: Long) -> Unit,
        onResult: (gen: Long, result: DirectorySnapshotResult) -> Unit,
    ): Long {
        val gen = generation.incrementAndGet()
        synchronized(activeJobLock) {
            activeJob?.cancel()
            activeJob = null
        }
        onLoading(gen)
        val job = scope.launch {
            val result = loadOnIo(dir)
            if (generation.get() == gen && isActive) {
                onResult(gen, result)
            }
        }
        synchronized(activeJobLock) {
            if (generation.get() == gen) {
                activeJob = job
            } else {
                job.cancel()
            }
        }
        return gen
    }

    fun cancelActive() {
        generation.incrementAndGet()
        synchronized(activeJobLock) {
            activeJob?.cancel()
            activeJob = null
        }
    }
}

internal fun filterAndSortEntrySnapshots(
    entries: List<FileEntrySnapshot>,
    directoriesOnly: Boolean,
    extensions: Set<String>,
    query: String,
    sortOrder: FileSortOrder,
): List<FileEntrySnapshot> {
    val q = query.trim()
    val normalized = extensions.map { it.lowercase(Locale.ROOT).trimStart('.') }.toSet()
    val filtered = entries.filter { entry ->
        if (entry.isHidden || entry.name.startsWith('.')) return@filter false
        if (directoriesOnly && !entry.isDirectory) return@filter false
        if (entry.isFile && normalized.isNotEmpty() && entry.extensionLower !in normalized) return@filter false
        if (q.isNotEmpty() && !entry.name.contains(q, ignoreCase = true)) return@filter false
        true
    }
    val comparator = when (sortOrder) {
        FileSortOrder.NAME_ASC -> Comparator<FileEntrySnapshot> { a, b -> naturalCompare(a.name, b.name) }
        FileSortOrder.MODIFIED_DESC -> Comparator<FileEntrySnapshot> { a, b -> b.lastModified.compareTo(a.lastModified) }
            .thenComparator { a, b -> naturalCompare(a.name, b.name) }
        FileSortOrder.SIZE_DESC -> Comparator<FileEntrySnapshot> { a, b -> b.length.compareTo(a.length) }
            .thenComparator { a, b -> naturalCompare(a.name, b.name) }
    }
    val dirs = filtered.filter { it.isDirectory }.sortedWith(comparator)
    val files = filtered.filter { it.isFile }.sortedWith(comparator)
    return dirs + files
}

internal fun filterAndSortEntries(
    entries: List<File>,
    directoriesOnly: Boolean,
    extensions: Set<String>,
    query: String,
    sortOrder: FileSortOrder,
): List<File> = filterAndSortEntrySnapshots(
    entries = entries.map(::snapshotFileEntry),
    directoriesOnly = directoriesOnly,
    extensions = extensions,
    query = query,
    sortOrder = sortOrder,
).map { it.file }

internal fun resolveSaveTarget(dir: File, rawName: String, requiredExt: String?): File? {
    val trimmed = rawName.trim()
    if (trimmed.isBlank()) return null
    if (trimmed == "." || trimmed == "..") return null
    if (trimmed.any { it in charArrayOf('\\', '/', ':', '*', '?', '"', '<', '>', '|') }) return null
    val ext = requiredExt?.trimStart('.')?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    val finalName = if (ext != null && !trimmed.lowercase(Locale.ROOT).endsWith(".$ext")) {
        "$trimmed.$ext"
    } else {
        trimmed
    }
    return File(dir, finalName)
}

private val ImagePreviewExts = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")
private val ArchivePreviewExts = app.gamanga.desktop.source.SUPPORTED_ARCHIVE_EXTS

private fun iconForEntry(entry: FileEntrySnapshot): ImageVector = when {
    entry.isDirectory -> DockIcons.Folder
    entry.extensionLower in ImagePreviewExts -> DockIcons.Picture
    entry.extensionLower in ArchivePreviewExts -> DockIcons.Archive
    else -> DockIcons.Toc
}

private suspend fun loadGridThumbnail(file: File): ImageBitmap? {
    if (!file.isFile) return null
    val ext = file.extension.lowercase(Locale.ROOT)
    if (ext !in ImagePreviewExts) return null
    if (file.length() <= 0L || file.length() > 16L * 1024 * 1024) return null
    return suspendRunCatching {
        ImageCache.decodeDownscaled(file.readBytes(), maxSide = 220)
    }.getOrNull()
}

private suspend fun loadPreviewMeta(file: File): PreviewMeta {
    val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(file.lastModified()))
    if (file.isDirectory) {
        val inspected = suspendRunCatching { LocalMangaSource.inspectPath(file.toPath()) }.getOrNull()
        val thumb = inspected?.first?.coverUrl?.let { uri ->
            suspendRunCatching { loadLocalUriBitmap(uri, maxSide = 480) }.getOrNull()
        }
        val subtitle = inspected?.let { (_, chs) ->
            "本地漫画 · ${chs.size} 话 / ${chs.sumOf { it.pageCount }} 页"
        }
        val childCount = runCatching { file.listFiles()?.size ?: 0 }.getOrDefault(0)
        return PreviewMeta(
            bitmap = thumb,
            subtitle = subtitle,
            detail = "文件夹 · $childCount 项 · $dateStr",
        )
    }

    val ext = file.extension.lowercase(Locale.ROOT)
    if (ext in ImagePreviewExts && file.length() in 1L..(24L * 1024 * 1024)) {
        val bmp = suspendRunCatching {
            ImageCache.decodeDownscaled(file.readBytes(), maxSide = 720)
        }.getOrNull()
        return PreviewMeta(
            bitmap = bmp,
            subtitle = bmp?.let { "${it.width} × ${it.height}" },
            detail = "${humanSize(file.length())} · $dateStr",
        )
    }

    if (ext in ArchivePreviewExts) {
        val inspected = suspendRunCatching { LocalMangaSource.inspectPath(file.toPath()) }.getOrNull()
        val thumb = inspected?.first?.coverUrl?.let { uri ->
            suspendRunCatching { loadLocalUriBitmap(uri, maxSide = 480) }.getOrNull()
        }
        val subtitle = inspected?.let { (_, chs) ->
            "漫画压缩包 · ${chs.size} 话 / ${chs.sumOf { it.pageCount }} 页"
        }
        return PreviewMeta(
            bitmap = thumb,
            subtitle = subtitle,
            detail = "${humanSize(file.length())} · $dateStr",
        )
    }

    return PreviewMeta(detail = "${humanSize(file.length())} · $dateStr")
}

private fun loadLocalUriBitmap(uri: String, maxSide: Int): ImageBitmap? {
    val bytes = when {
        LocalArchiveImageReader.isLocalArchiveUri(uri) -> LocalArchiveImageReader.readBytes(uri)
        uri.startsWith("file:", ignoreCase = true) -> File(java.net.URI(uri)).readBytes()
        else -> return null
    }
    val isGrgb = bytes.size >= 4 &&
        bytes[0] == 'G'.code.toByte() &&
        bytes[1] == 'R'.code.toByte() &&
        bytes[2] == 'G'.code.toByte() &&
        bytes[3] == 'B'.code.toByte()
    val maxBytes = if (isGrgb) 64 * 1024 * 1024 else 24 * 1024 * 1024
    if (bytes.isEmpty() || bytes.size > maxBytes) return null
    return ImageCache.decodeDownscaled(bytes, maxSide = maxSide)
}

private fun lastDirPrefKey(scopeKey: String): String = "fileDialog.lastDir.$scopeKey"

private fun resolveInitialDialogDir(scopeKey: String, explicit: File?, mode: AppFileDialogMode): File {
    val desktop = resolveDesktopDir()
    val home = desktop ?: File(System.getProperty("user.home") ?: ".")
    val userHome = File(System.getProperty("user.home") ?: ".")
    val remembered = runCatching {
        AppGraph.libraryRepository.getPref(lastDirPrefKey(scopeKey))?.let(::File)
    }.getOrNull()
    val legacyCover = if (mode == AppFileDialogMode.PICK_COVER) {
        runCatching { AppGraph.libraryRepository.getPref("cover.lastDir")?.let(::File) }.getOrNull()
    } else null

    val candidates = buildList {
        if (explicit != null) add(explicit)
        if (remembered != null) add(remembered)
        if (legacyCover != null) add(legacyCover)
        when (mode) {
            AppFileDialogMode.PICK_COVER -> {
                add(File(userHome, "Pictures"))
                add(File(userHome, "Downloads"))
            }
            AppFileDialogMode.SAVE_FILE, AppFileDialogMode.OPEN_DIRECTORY -> {
                if (desktop != null) add(desktop)
                add(File(userHome, "Downloads"))
                add(File(userHome, "Documents"))
            }
            AppFileDialogMode.OPEN_FILE -> {
                add(LocalLibraryTransfer.localLibraryRoot(AppGraph.libraryRepository).toFile())
                add(File(userHome, "Downloads"))
                add(File(userHome, "Documents"))
            }
        }
        if (desktop != null) add(desktop)
        add(userHome)
    }
    return candidates.firstOrNull { f -> runCatching { f.isDirectory }.getOrDefault(false) } ?: home
}

internal fun resolveDesktopDir(): File? {
    val home = File(System.getProperty("user.home") ?: ".")
    val shellDesktop = runCatching {
        javax.swing.filechooser.FileSystemView.getFileSystemView().homeDirectory
    }.getOrNull()
    val candidates = listOfNotNull(
        shellDesktop,
        File(home, "Desktop"),
        File(home, "OneDrive/Desktop"),
        File(home, "OneDrive\\Desktop"),
        home,
    )
    return candidates.firstOrNull { f -> runCatching { f.isDirectory }.getOrDefault(false) }
}

private fun quickPlaces(includeSlowNetworkDiscovery: Boolean = false): List<QuickPlace> {
    val home = File(System.getProperty("user.home") ?: ".")
    val desktopDir = resolveDesktopDir()
    val localLibDir = LocalLibraryTransfer.localLibraryRoot(AppGraph.libraryRepository).toFile()
    val named = listOfNotNull(
        desktopDir?.let { QuickPlace("桌面", it, DockIcons.Home, QuickPlaceGroup.COMMON) },
        QuickPlace("下载", File(home, "Downloads"), DockIcons.Download, QuickPlaceGroup.COMMON),
        QuickPlace("图片", File(home, "Pictures"), DockIcons.Picture, QuickPlaceGroup.COMMON),
        QuickPlace("文档", File(home, "Documents"), DockIcons.Toc, QuickPlaceGroup.COMMON),
        if (localLibDir.isDirectory) QuickPlace("书库浏览器", localLibDir, DockIcons.Shelf, QuickPlaceGroup.COMMON) else null,
    ).filter { it.file.isDirectory }.distinctBy { it.file.absolutePath }

    val fsv = runCatching { javax.swing.filechooser.FileSystemView.getFileSystemView() }.getOrNull()
    val mappedEntries = if (includeSlowNetworkDiscovery) {
        SmbLibraryConnector.discoverMappedNetworkEntries()
    } else {
        emptyList()
    }
    val mappedByDrive = mappedEntries
        .filter { !it.localDrive.isNullOrBlank() }
        .associate { it.localDrive!!.uppercase(Locale.ROOT) to it.remoteUnc }

    val localDrives = mutableListOf<QuickPlace>()
    val networkPlaces = mutableListOf<QuickPlace>()
    val seenNetworkPaths = HashSet<String>()

    runCatching { File.listRoots()?.toList().orEmpty() }
        .getOrDefault(emptyList())
        .filter { runCatching { it.exists() }.getOrDefault(false) }
        .forEach { root ->
            val driveKey = root.path.trimEnd('\\', '/').uppercase(Locale.ROOT)
            val remoteUnc = mappedByDrive[driveKey]
            val typeDesc = if (includeSlowNetworkDiscovery) {
                runCatching { fsv?.getSystemTypeDescription(root).orEmpty() }.getOrDefault("")
            } else {
                ""
            }
            val isNetwork = remoteUnc != null ||
                typeDesc.contains("network", ignoreCase = true) ||
                typeDesc.contains("网络")
            if (isNetwork) {
                val shareTail = remoteUnc?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
                val sysLabel = if (includeSlowNetworkDiscovery) {
                    runCatching { fsv?.getSystemDisplayName(root).orEmpty() }.getOrDefault("")
                } else {
                    ""
                }
                val label = when {
                    !shareTail.isNullOrBlank() -> "$driveKey ($shareTail)"
                    sysLabel.isNotBlank() -> sysLabel
                    else -> root.path
                }
                if (seenNetworkPaths.add(root.absolutePath.lowercase(Locale.ROOT))) {
                    networkPlaces += QuickPlace(label, root, DockIcons.Globe, QuickPlaceGroup.NETWORK)
                }
            } else {
                localDrives += QuickPlace(root.path, root, DockIcons.HardDrive, QuickPlaceGroup.LOCAL_DRIVE)
            }
        }

    if (includeSlowNetworkDiscovery) {
        // 补回当前暂时断连但仍由 Windows 记录的映射网络驱动器，避免掉盘后侧边栏直接消失
        mappedByDrive.forEach { (driveKey, remoteUnc) ->
            val root = File("$driveKey\\")
            if (seenNetworkPaths.add(root.absolutePath.lowercase(Locale.ROOT))) {
                val shareTail = remoteUnc.substringAfterLast('\\').takeIf { it.isNotBlank() }
                val label = if (!shareTail.isNullOrBlank()) "$driveKey ($shareTail)" else root.path
                networkPlaces += QuickPlace(label, root, DockIcons.Globe, QuickPlaceGroup.NETWORK)
            }
        }
        val unmappedUnc = mappedEntries
            .filter { it.localDrive.isNullOrBlank() }
            .map { it.remoteUnc }
        val savedSmbRoots = AppGraph.libraryRepository.smbWatchRoots()
        (unmappedUnc + savedSmbRoots).forEach { unc ->
            val norm = SmbLibraryConnector.normalizeSmbUncPath(unc) ?: unc
            val key = norm.lowercase(Locale.ROOT)
            if (seenNetworkPaths.add(key)) {
                val file = File(norm)
                val tail = norm.removePrefix("\\\\").replace('\\', '/')
                networkPlaces += QuickPlace(tail, file, DockIcons.Globe, QuickPlaceGroup.NETWORK)
            }
        }
    }

    return named + localDrives + networkPlaces
}

private fun showNativeSystemFallback(
    mode: AppFileDialogMode,
    title: String,
    confirmText: String,
    startDir: File,
    defaultFileName: String?,
    extensions: Set<String>,
): File? {
    val previousLaf = runCatching { javax.swing.UIManager.getLookAndFeel() }.getOrNull()
    val owner = java.awt.Frame()
    return try {
        runCatching {
            javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName())
        }
        val chooser = javax.swing.JFileChooser(startDir).apply {
            dialogTitle = title
            when (mode) {
                AppFileDialogMode.OPEN_DIRECTORY -> {
                    fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
                    isAcceptAllFileFilterUsed = false
                    approveButtonText = confirmText
                }
                AppFileDialogMode.SAVE_FILE -> {
                    fileSelectionMode = javax.swing.JFileChooser.FILES_ONLY
                    if (!defaultFileName.isNullOrBlank()) {
                        selectedFile = File(startDir, defaultFileName)
                    }
                    if (extensions.isNotEmpty()) {
                        fileFilter = javax.swing.filechooser.FileNameExtensionFilter(
                            extensions.joinToString(", ") { "*.$it" },
                            *extensions.toTypedArray(),
                        )
                    }
                }
                AppFileDialogMode.OPEN_FILE, AppFileDialogMode.PICK_COVER -> {
                    fileSelectionMode = javax.swing.JFileChooser.FILES_ONLY
                    if (extensions.isNotEmpty()) {
                        fileFilter = javax.swing.filechooser.FileNameExtensionFilter(
                            extensions.joinToString(", ") { "*.$it" },
                            *extensions.toTypedArray(),
                        )
                    }
                }
            }
        }
        val res = when (mode) {
            AppFileDialogMode.SAVE_FILE -> chooser.showSaveDialog(owner)
            AppFileDialogMode.OPEN_DIRECTORY -> chooser.showDialog(owner, confirmText)
            AppFileDialogMode.OPEN_FILE, AppFileDialogMode.PICK_COVER -> chooser.showOpenDialog(owner)
        }
        if (res == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    } catch (_: Throwable) {
        null
    } finally {
        owner.dispose()
        runCatching {
            if (previousLaf != null) {
                javax.swing.UIManager.setLookAndFeel(previousLaf)
            } else {
                javax.swing.UIManager.setLookAndFeel(
                    javax.swing.UIManager.getCrossPlatformLookAndFeelClassName()
                )
            }
        }
    }
}

private const val DoubleClickWindowMs = 400L

private fun humanSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
