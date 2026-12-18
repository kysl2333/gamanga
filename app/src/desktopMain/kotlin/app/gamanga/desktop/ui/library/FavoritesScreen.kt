package app.gamanga.desktop.ui.library

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.filterFavoritesForMode
import app.gamanga.desktop.data.CompiledZhQuery
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.ZhSearch
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.domainOf
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockMetrics
import app.gamanga.desktop.ui.shell.DragStripHeight
import app.gamanga.desktop.ui.shell.FavoriteActiveTint
import app.gamanga.desktop.ui.shell.MultiActionItem
import app.gamanga.desktop.ui.shell.MultiSelectActionBar
import app.gamanga.desktop.ui.shell.ToolbarIconToggleButton
import app.gamanga.desktop.ui.shell.UndoBar
import app.gamanga.desktop.ui.shell.UndoRequest
import app.gamanga.desktop.ui.shell.rememberMultiSelectState
import app.gamanga.desktop.ui.shell.rememberUndoState
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.delay

/** 组合纯本地模式过滤与预编译搜索词匹配过滤收藏条目（仅 UI 层过滤，恢复正常模式后完整展示）。 */
internal fun filterFavoriteItems(
    items: List<LibraryRepository.ShelfItem>,
    pureLocalMode: Boolean,
    compiledQuery: CompiledZhQuery,
): List<LibraryRepository.ShelfItem> {
    val visibleInMode = filterFavoritesForMode(items, pureLocalMode)
    return if (compiledQuery.isEmpty) {
        visibleInMode
    } else {
        visibleInMode.filter { compiledQuery.matches(it.entry.title, it.entry.author) }
    }
}

/** 组合纯本地模式过滤与搜索词匹配过滤收藏条目（仅 UI 层过滤，恢复正常模式后完整展示）。 */
internal fun filterFavoriteItems(
    items: List<LibraryRepository.ShelfItem>,
    pureLocalMode: Boolean,
    query: String,
): List<LibraryRepository.ShelfItem> = filterFavoriteItems(items, pureLocalMode, ZhSearch.compile(query))

/** 收藏视图：独立展示 `isFavorite = 1` 的作品（即使未加入书架也可留存），支持右键菜单、自定义封面与多选。 */
@Composable
internal fun FavoritesScreen(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
    pureLocalMode: Boolean = false,
) {
    val rawFavoriteItems by repository.favoriteItems.collectAsState()
    val favoriteItems = remember(rawFavoriteItems, pureLocalMode) {
        filterFavoritesForMode(rawFavoriteItems, pureLocalMode)
    }
    val libraryItems by repository.libraryItems.collectAsState()
    val allTags by repository.tags.collectAsState()
    val mangaTagMap by repository.mangaTagMap.collectAsState()
    val inShelfIds = remember(libraryItems) { libraryItems.mapTo(HashSet()) { it.entry.id } }
    var query by remember { mutableStateOf("") }
    val multiSelect = rememberMultiSelectState()
    var ctx by remember { mutableStateOf<LibraryContextTarget?>(null) }
    var tagEditItem by remember { mutableStateOf<LibraryRepository.ShelfItem?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    val undo = rememberUndoState()
    val scope = rememberCoroutineScope()
    val coverController = rememberCustomCoverController(undo, scope)
    val detail = rememberDetailHostState(repository, downloadManager)

    val compiledQuery = remember(query) { ZhSearch.compile(query) }
    val filtered = remember(rawFavoriteItems, pureLocalMode, compiledQuery) {
        filterFavoriteItems(rawFavoriteItems, pureLocalMode, compiledQuery)
    }

    LaunchedEffect(hint) {
        if (hint != null) {
            delay(3_000)
            hint = null
        }
    }

    // 切换纯本地模式时关闭可能指向已隔离条目的浮层
    LaunchedEffect(pureLocalMode) {
        ctx = null
        tagEditItem = null
    }

    // 筛选或移除收藏后同步收缩多选选中集，避免误操作不可见项
    LaunchedEffect(filtered) {
        multiSelect.retainValid(filtered.mapTo(HashSet(filtered.size)) { it.entry.id })
    }

    fun openDetail(item: LibraryRepository.ShelfItem) {
        detail.open(
            SourceManga(
                sourceId = item.entry.sourceMangaId,
                title = item.entry.title,
                coverUrl = item.entry.coverUrl,
                author = item.entry.author,
            ),
            item.entry.source,
        )
    }

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = Tokens.Grid.ContentPaddingH),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = DragStripHeight + Tokens.Space.Lg, bottom = Tokens.Space.Md),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MixText(
                    text = "收藏",
                    style = Tokens.Type.Title.toTextStyle(),
                    color = Tokens.Color.TextPrimary,
                )
                MixText(
                    text = "${filtered.size} 部",
                    style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                    color = Tokens.Color.TextTertiary,
                )
                Spacer(Modifier.weight(1f))
                if (filtered.isNotEmpty()) {
                    ToolbarIconToggleButton(
                        icon = DockIcons.Pick,
                        tooltip = if (multiSelect.active) "退出多选" else "多选管理",
                        active = multiSelect.active,
                        onClick = { multiSelect.toggleMode() },
                        size = 34.dp,
                        iconSize = 15.dp,
                    )
                }
                FavoriteSearchField(
                    query = query,
                    onQueryChange = { query = it },
                )
            }

            if (favoriteItems.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(bottom = 88.dp), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = DockIcons.Heart,
                            contentDescription = null,
                            tint = Tokens.Color.TextTertiary,
                            modifier = Modifier.size(32.dp),
                        )
                        MixText(
                            text = "还没有收藏的漫画",
                            style = Tokens.Type.Subtitle.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                        MixText(
                            text = "在详情页点击爱心或书架右键即可加入收藏，移出书架也不会丢失",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextTertiary,
                        )
                    }
                }
            } else if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(bottom = 88.dp), contentAlignment = Alignment.Center) {
                    MixText(
                        text = "收藏里没有匹配「${query.trim()}」的作品",
                        style = Tokens.Type.Body.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                }
            } else {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val columns = Tokens.Grid.columnsFor(maxWidth)
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 104.dp, top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
                        verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV),
                    ) {
                        items(
                            items = filtered,
                            key = { "fav-${it.entry.id}" },
                            contentType = { "fav-card" },
                        ) { item ->
                            FavoriteCard(
                                item = item,
                                inShelf = item.entry.id in inShelfIds,
                                multi = multiSelect.active,
                                selected = item.entry.id in multiSelect.selectedIds,
                                onClick = {
                                    if (multiSelect.active) {
                                        multiSelect.toggle(item.entry.id)
                                    } else {
                                        openDetail(item)
                                    }
                                },
                                onContextMenu = { pos ->
                                    if (!multiSelect.active) ctx = LibraryContextTarget(item, pos)
                                },
                                onToggleFavorite = {
                                    repository.setFavorite(item.entry.id, false)
                                    undo.show(
                                        UndoRequest("已取消收藏《${item.entry.title}》") {
                                            repository.setFavorite(item.entry.id, true)
                                        },
                                    )
                                },
                            )
                        }
                    }
                }
            }
        }

        val filteredIds = remember(filtered) { filtered.map { it.entry.id } }
        val allFilteredPicked = multiSelect.isAllSelected(filteredIds)
        val pickedNotInShelf = remember(multiSelect.selectedIds, inShelfIds) {
            multiSelect.selectedIds.filter { it !in inShelfIds }
        }
        val hasSelection = multiSelect.count > 0
        MultiSelectActionBar(
            visible = multiSelect.active,
            actions = listOf(
                MultiActionItem(
                    icon = DockIcons.Pick,
                    description = if (allFilteredPicked) "取消全选" else "全选",
                    enabled = filteredIds.isNotEmpty(),
                    active = allFilteredPicked,
                    onClick = { multiSelect.toggleSelectAll(filteredIds) },
                ),
                MultiActionItem(
                    icon = DockIcons.Shelf,
                    description = "放入书架",
                    enabled = hasSelection && pickedNotInShelf.isNotEmpty(),
                    onClick = {
                        if (pickedNotInShelf.isNotEmpty()) {
                            repository.restoreToLibrary(pickedNotInShelf)
                            undo.dismiss()
                            hint = "已将 ${pickedNotInShelf.size} 项放入书架"
                            multiSelect.exit()
                        }
                    },
                ),
                MultiActionItem(
                    icon = DockIcons.Trash,
                    description = "移除收藏",
                    enabled = hasSelection,
                    danger = hasSelection,
                    badge = if (hasSelection) multiSelect.count.toString() else null,
                    onClick = {
                        val ids = multiSelect.selectedIds.toList()
                        if (ids.isNotEmpty()) {
                            repository.setFavoriteMany(ids, false)
                            undo.show(
                                UndoRequest("已取消收藏 ${ids.size} 项") {
                                    repository.setFavoriteMany(ids, true)
                                },
                            )
                            hint = null
                            multiSelect.exit()
                        }
                    },
                ),
                MultiActionItem(
                    icon = DockIcons.Close,
                    description = "退出多选",
                    onClick = { multiSelect.exit() },
                ),
            ),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = DockMetrics.floatingBottom)
                .offset(x = DockMetrics.centerOffsetX),
        )

        UndoBar(state = undo, modifier = Modifier.align(Alignment.BottomCenter))
        FloatingHintBar(
            text = hint,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = DockMetrics.floatingBottom)
                .offset(x = DockMetrics.centerOffsetX),
        )

        CustomCoverHost(coverController)

        ctx?.let { target ->
            val item = target.item
            val inShelf = item.entry.id in inShelfIds
            LibraryItemContextMenu(
                target = target,
                primaryLabel = "打开详情",
                onDismiss = { ctx = null },
                onPrimary = {
                    ctx = null
                    openDetail(item)
                },
                onToggleRead = {
                    ctx = null
                    if (item.unreadCount == 0L) repository.markAllUnread(item.entry.id)
                    else repository.markAllRead(item.entry.id)
                    hint = if (item.unreadCount == 0L) "已标记为未读" else "已标记为已读"
                },
                inShelf = inShelf,
                onToggleShelf = {
                    ctx = null
                    if (inShelf) {
                        repository.hideFromLibrary(listOf(item.entry.id))
                        undo.show(
                            UndoRequest("已移出书架") {
                                repository.restoreToLibrary(listOf(item.entry.id))
                            },
                        )
                    } else {
                        repository.restoreToLibrary(listOf(item.entry.id))
                        hint = "已放入书架"
                    }
                },
                onEditTags = {
                    ctx = null
                    tagEditItem = item
                },
                onCopyTitle = {
                    ctx = null
                    if (copyMangaTitleToClipboard(item.entry.title)) {
                        hint = "已复制标题"
                    }
                },
                onEnterMulti = {
                    ctx = null
                    multiSelect.enter(item.entry.id)
                },
                onToggleCustomCover = {
                    ctx = null
                    coverController.toggleCustomCover(item.entry.id)
                },
                onOpenBrowser = {
                    ctx = null
                    onOpenBrowser(
                        browserUrl(item.entry.source, item.entry.sourceMangaId),
                        domainOf(item.entry.source),
                    )
                },
                destructiveLabel = "移除收藏",
                onDestructive = {
                    ctx = null
                    repository.setFavorite(item.entry.id, false)
                    undo.show(
                        UndoRequest("已取消收藏") {
                            repository.setFavorite(item.entry.id, true)
                        },
                    )
                },
            )
        }

        LibraryTagEditorHost(
            item = tagEditItem,
            allTags = allTags,
            mangaTagMap = mangaTagMap,
            repository = repository,
            onDismiss = { tagEditItem = null },
            onSaved = {
                tagEditItem = null
                hint = "标签已更新"
            },
        )

        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

@Composable
private fun FavoriteSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    val shape = RoundedCornerShape(Tokens.Radius.Capsule)
    Row(
        Modifier
            .width(220.dp)
            .height(34.dp)
            .clip(shape)
            .background(Tokens.Color.PanelCard)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = DockIcons.Browse,
            contentDescription = null,
            tint = Tokens.Color.TextTertiary,
            modifier = Modifier.size(14.dp),
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                MixText(
                    text = "搜索收藏（支持拼音）",
                    style = Tokens.Type.Caption.toTextStyle(),
                    color = Tokens.Color.TextTertiary,
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = Tokens.Type.Caption.toTextStyle().copy(color = Tokens.Color.TextPrimary),
                cursorBrush = SolidColor(Tokens.Color.AccentText),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Icon(
                imageVector = DockIcons.Close,
                contentDescription = "清空",
                tint = Tokens.Color.TextTertiary,
                modifier = Modifier.size(13.dp).clickable { onQueryChange("") },
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun FavoriteCard(
    item: LibraryRepository.ShelfItem,
    inShelf: Boolean,
    multi: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onContextMenu: (Offset) -> Unit,
    onToggleFavorite: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val heartInteraction = remember { MutableInteractionSource() }
    val heartHovered by heartInteraction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val heartBg by animateColorAsState(
        targetValue = if (heartHovered || hovered) Color(0xE0FFFFFF) else Color(0x99FFFFFF),
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "favCardHeartBg",
    )
    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords = it }
            .hoverable(interaction)
            .onPointerEvent(PointerEventType.Press) { event ->
                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                if (event.buttons.isSecondaryPressed && !change.isConsumed) {
                    change.consume()
                    val pos = coords?.localToWindow(change.position) ?: change.position
                    onContextMenu(pos)
                } else if (event.buttons.isPrimaryPressed && !change.isConsumed) {
                    change.consume()
                    onClick()
                }
            },
    ) {
        val coverShape = RoundedCornerShape(Tokens.Radius.Card)
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.75f)
                .shadow(
                    elevation = if (hovered) Tokens.Elevation.Overlay else Tokens.Elevation.Card,
                    shape = coverShape,
                    clip = false,
                )
                .clip(coverShape)
                .background(Tokens.Color.PanelCard)
                .then(
                    if (selected) Modifier.border(2.dp, Tokens.Color.Indicator, coverShape)
                    else Modifier,
                ),
        ) {
            val cover = rememberMangaCoverUri(
                mangaId = item.entry.id,
                remoteCoverUrl = item.entry.coverUrl,
                source = item.entry.source,
            )
            if (cover != null) {
                RemoteImage(
                    url = cover,
                    contentDescription = item.entry.title,
                    contentScale = ContentScale.Crop,
                    maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                    modifier = Modifier.fillMaxSize(),
                    mediaAccess = CoverCache.mediaAccessFor(cover, item.entry.source),
                )
            }
            if (multi) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(if (selected) Tokens.Color.Accent else Color(0x99000000))
                        .border(1.5.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) {
                        Icon(
                            imageVector = DockIcons.Check,
                            contentDescription = "已选中",
                            tint = Tokens.Color.OnAccent,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            } else if (!inShelf) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                        .background(Color(0xB8000000))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    MixText(
                        text = "未入书架",
                        style = Tokens.Type.Caption.toTextStyle().copy(fontSize = 10.sp),
                        color = Color.White,
                    )
                }
            }
            if (!multi) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(26.dp)
                        .pressScale(heartInteraction, reduced)
                        .clip(CircleShape)
                        .background(heartBg)
                        .hoverable(heartInteraction)
                        .onPointerEvent(PointerEventType.Press) { event ->
                            val change = event.changes.firstOrNull() ?: return@onPointerEvent
                            if (event.buttons.isPrimaryPressed && !change.isConsumed) {
                                change.consume()
                                onToggleFavorite()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DockIcons.HeartFilled,
                        contentDescription = "取消收藏",
                        tint = FavoriteActiveTint,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        MixText(
            text = item.entry.title,
            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
            color = Tokens.Color.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        MixText(
            text = sourceNameOf(item.entry.source),
            style = Tokens.Type.Caption.toTextStyle(),
            color = Tokens.Color.TextTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
