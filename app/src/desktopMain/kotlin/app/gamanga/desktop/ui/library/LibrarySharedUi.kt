package app.gamanga.desktop.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.isHttpOrHttpsUrl
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.MenuSeparator
import app.gamanga.desktop.ui.shell.UndoRequest
import app.gamanga.desktop.ui.shell.UndoState
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File

/** 统一封面解析优先级：自定义封面 > 本地缓存源站封面 > 远端地址。 */
@Composable
internal fun rememberMangaCoverUri(
    mangaId: String,
    remoteCoverUrl: String?,
    source: SourceId,
): String? {
    val coverVersion by CustomCoverStore.version.collectAsState()
    val customCover = remember(coverVersion, mangaId) {
        CustomCoverStore.localUri(mangaId)
    }
    var cachedCover by remember(remoteCoverUrl) {
        mutableStateOf(CoverCache.peekLocalUri(remoteCoverUrl))
    }
    LaunchedEffect(remoteCoverUrl, source, customCover) {
        if (customCover == null && cachedCover == null && !remoteCoverUrl.isNullOrBlank()) {
            cachedCover = CoverCache.resolve(remoteCoverUrl, source)
        }
    }
    val safeFallback = remoteCoverUrl?.takeIf {
        CoverCache.canFallbackToRawUri(it, source)
    }
    return customCover ?: cachedCover ?: safeFallback
}

/** 复制漫画标题到系统剪贴板。 */
internal fun copyMangaTitleToClipboard(title: String): Boolean = runCatching {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(title), null)
    true
}.getOrDefault(false)

/** 自定义封面状态与逻辑控制器（书架 / 收藏共用）。 */
@Stable
internal class CustomCoverController(
    private val undo: UndoState,
    private val scope: CoroutineScope,
) {
    var pickerForId by mutableStateOf<String?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    val isOpen: Boolean
        get() = pickerForId != null

    fun toggleCustomCover(mangaId: String) {
        if (CustomCoverStore.has(mangaId)) {
            clearCustomCover(mangaId)
        } else {
            error = null
            pickerForId = mangaId
        }
    }

    fun dismiss() {
        if (!busy) {
            pickerForId = null
            error = null
        }
    }

    fun pickFile(file: File) {
        val id = pickerForId ?: return
        scope.launch {
            busy = true
            try {
                val bytes = withContext(Dispatchers.IO) {
                    suspendRunCatching { file.readBytes() }.getOrNull()
                }
                if (bytes == null || bytes.isEmpty()) {
                    error = "读不到这个文件（可能被占用或没有权限）"
                } else {
                    applyCover(id, bytes)
                }
            } finally {
                busy = false
            }
        }
    }

    fun pickUrl(url: String) {
        val id = pickerForId ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            error = "链接要以 http:// 或 https:// 开头"
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                val result = suspendRunCatching { withContext(Dispatchers.IO) { Http.getBytes(url) } }
                result.fold(
                    onSuccess = { bytes ->
                        if (bytes.isEmpty()) {
                            error = "这个链接没有返回图片内容"
                        } else {
                            applyCover(id, bytes)
                        }
                    },
                    onFailure = { e ->
                        error = "下载失败：${e.message ?: "网络不可用"}"
                    },
                )
            } finally {
                busy = false
            }
        }
    }

    private fun applyCover(id: String, bytes: ByteArray) {
        // CONSTRAINT: prevPath 必须在写盘前读取，否则撤销会指向刚写入的新文件。
        val prevPath = CustomCoverStore.localPath(id)
        if (!CustomCoverStore.setFromBytes(id, bytes)) {
            undo.dismiss()
            error = "封面设置失败：这个文件不是可用的图片"
            return
        }
        if (pickerForId == id) {
            pickerForId = null
            error = null
        }
        undo.show(
            UndoRequest("已设置自定义封面") {
                if (prevPath == null) CustomCoverStore.clear(id)
                else CustomCoverStore.setToPath(id, prevPath)
            },
        )
    }

    private fun clearCustomCover(id: String) {
        val prevPath = CustomCoverStore.localPath(id) ?: return
        CustomCoverStore.clear(id)
        undo.show(UndoRequest("已取消自定义封面") { CustomCoverStore.setToPath(id, prevPath) })
    }
}

@Composable
internal fun rememberCustomCoverController(
    undo: UndoState,
    scope: CoroutineScope,
): CustomCoverController = remember(undo, scope) { CustomCoverController(undo, scope) }

@Composable
internal fun CustomCoverHost(controller: CustomCoverController) {
    if (controller.pickerForId == null) return
    CoverPickerDialog(
        busy = controller.busy,
        error = controller.error,
        onDismiss = controller::dismiss,
        onPickFile = controller::pickFile,
        onPickUrl = controller::pickUrl,
    )
}

/** 书架与收藏页共享右键菜单目标。 */
internal data class LibraryContextTarget(
    val item: LibraryRepository.ShelfItem,
    val position: Offset,
)

/**
 * 书架与收藏页统一右键菜单：
 * - 共用阅读状态、编辑标签、复制标题、多选、自定义封面与源站跳转；
 * - 按页面能力按需显隐置顶、收藏/书架切换、分类与换源。
 */
@Composable
internal fun LibraryItemContextMenu(
    target: LibraryContextTarget,
    primaryLabel: String,
    onPrimary: () -> Unit,
    onToggleRead: () -> Unit,
    onEditTags: () -> Unit,
    onCopyTitle: () -> Unit,
    onEnterMulti: () -> Unit,
    onToggleCustomCover: () -> Unit,
    destructiveLabel: String,
    onDestructive: () -> Unit,
    onDismiss: () -> Unit,
    pureLocalMode: Boolean = false,
    onTogglePin: (() -> Unit)? = null,
    onToggleFavorite: (() -> Unit)? = null,
    inShelf: Boolean = true,
    onToggleShelf: (() -> Unit)? = null,
    onSetCategories: (() -> Unit)? = null,
    onMigrate: (() -> Unit)? = null,
    onOpenBrowser: (() -> Unit)? = null,
) {
    val item = target.item
    val isOnlineSource = !item.entry.source.isLocal && !pureLocalMode
    val sourcesGeneration by Sources.generation.collectAsState()
    val hasOtherRemoteSource = remember(sourcesGeneration, item.entry.source) {
        Sources.all().any { it.id != item.entry.source }
    }
    val canOpenInBrowser = remember(item.entry.source, item.entry.sourceMangaId) {
        browserUrl(item.entry.source, item.entry.sourceMangaId) != null
    }
    WindowMenu(position = target.position, onDismiss = onDismiss) {
        MenuItemRow(primaryLabel, DockIcons.Play, danger = false, onClick = onPrimary)
        MenuItemRow(
            label = if (item.unreadCount == 0L) "标记未读" else "标记已读",
            icon = DockIcons.Check,
            danger = false,
            onClick = onToggleRead,
        )
        MenuSeparator()
        if (onTogglePin != null) {
            MenuItemRow(
                label = if (item.pinned) "取消置顶" else "置顶",
                icon = DockIcons.Pin,
                danger = false,
                onClick = onTogglePin,
            )
        }
        if (onToggleFavorite != null) {
            MenuItemRow(
                label = if (item.isFavorite) "取消收藏" else "加入收藏",
                icon = if (item.isFavorite) DockIcons.HeartFilled else DockIcons.Heart,
                danger = false,
                onClick = onToggleFavorite,
            )
        }
        if (onToggleShelf != null) {
            MenuItemRow(
                label = if (inShelf) "移出书架" else "放入书架",
                icon = DockIcons.Shelf,
                danger = false,
                onClick = onToggleShelf,
            )
        }
        if (onSetCategories != null) {
            MenuItemRow("设置分类…", DockIcons.Folder, danger = false, onClick = onSetCategories)
        }
        MenuItemRow("编辑标签…", DockIcons.Tag, danger = false, onClick = onEditTags)
        MenuItemRow("复制标题", DockIcons.Copy, danger = false, onClick = onCopyTitle)
        MenuItemRow("多选", DockIcons.Pick, danger = false, onClick = onEnterMulti)
        MenuSeparator()
        MenuItemRow(
            label = if (CustomCoverStore.has(item.entry.id)) "取消自定义封面" else "自定义封面",
            icon = DockIcons.Picture,
            danger = false,
            onClick = onToggleCustomCover,
        )
        if (isOnlineSource && hasOtherRemoteSource && onMigrate != null) {
            MenuItemRow("换源…", DockIcons.Globe, danger = false, onClick = onMigrate)
        }
        if (isOnlineSource && canOpenInBrowser && onOpenBrowser != null) {
            MenuItemRow("在浏览器打开", DockIcons.External, danger = false, onClick = onOpenBrowser)
        }
        MenuSeparator()
        MenuItemRow(destructiveLabel, DockIcons.Trash, danger = true, onClick = onDestructive)
    }
}

/** 书架与收藏页共享标签编辑弹窗宿主。 */
@Composable
internal fun LibraryTagEditorHost(
    item: LibraryRepository.ShelfItem?,
    allTags: List<MangaTag>,
    mangaTagMap: Map<String, Set<String>>,
    repository: LibraryRepository,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    if (item == null) return
    TagEditorDialog(
        mangaTitle = item.entry.title,
        allTags = allTags,
        initialTagIds = mangaTagMap[item.entry.id].orEmpty(),
        initialBangumiId = remember(item.entry.id) { repository.bangumiSubjectIdOf(item.entry.id) },
        onDismiss = onDismiss,
        onSaveTags = { selectedIds, newNames, bangumiId ->
            repository.ensureGhostMangaRow(
                item.entry.source,
                SourceManga(
                    sourceId = item.entry.sourceMangaId,
                    title = item.entry.title,
                    coverUrl = item.entry.coverUrl,
                    author = item.entry.author,
                ),
            )
            repository.setMangaTags(item.entry.id, selectedIds)
            if (newNames.isNotEmpty()) repository.addMangaTagsByNames(item.entry.id, newNames)
            if (bangumiId != null) repository.setBangumiSubjectId(item.entry.id, bangumiId)
            onSaved()
        },
    )
}

/** 底部轻提示条（书架与收藏页共用，无撤销键）。 */
@Composable
internal fun FloatingHintBar(text: String?, modifier: Modifier = Modifier) {
    val reduced = LocalReduceMotion.current
    val appearState = rememberPacedFloatState(
        targetValue = if (text != null) 1f else 0f,
        durationMs = 180,
        reduced = reduced,
    )
    val showHint by remember { derivedStateOf { appearState.value > 0.01f } }
    if (!showHint) return
    val shape = RoundedCornerShape(Tokens.Radius.Card)
    Box(
        modifier
            .graphicsLayer {
                val appear = appearState.value
                alpha = appear
                translationY = (1f - appear) * 10.dp.toPx()
            }
            .softDropShadow(
                elevation = Tokens.Elevation.Overlay,
                cornerRadius = Tokens.Radius.Card,
                color = Color(0x26000000),
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, shape)
            .padding(horizontal = 18.dp, vertical = 11.dp),
    ) {
        MixText(
            text = text.orEmpty(),
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Body.size,
            style = Tokens.Type.Body.toTextStyle(),
        )
    }
}
