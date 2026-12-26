package app.gamanga.desktop.ui.search

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.ui.library.rememberMangaCoverUri
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockMetrics
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.MenuSeparator
import app.gamanga.desktop.ui.shell.MultiActionItem
import app.gamanga.desktop.ui.shell.MultiSelectActionBar
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.UndoBar
import app.gamanga.desktop.ui.shell.UndoRequest
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.shell.rememberMultiSelectState
import app.gamanga.desktop.ui.shell.rememberUndoState
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

/**
 * 浏览页的**首屏**：浏览历史（补右键菜单与清除）。
 *
 *
 * 「进入浏览页后，界面中央只展示浏览历史，包括在浏览页点过的漫画源封面，
 * 以及在浏览页点过的书架漫画封面」「初始画面必须干净，搜索相关结果元素默认不显示」
 * 「点击菜单栏浏览页即进入该浏览历史画面；清空搜索栏文字后同样返回该画面」。
 *
 * 补充：「浏览历史右键点击封面出现，进入详情页、多选、删除记录的菜单选项
 * 浏览历史多少部后面增加一个清除全部的文字按键」。
 *
 * ## 设计依据（现有规范，不另起一套）
 *
 * - 布局与书架页的封面墙一致：`LazyVerticalGrid` + `Tokens.Grid.columnsFor` 反算列数，
 *   左右 `ContentPaddingH`，顶 96dp（拖拽带 36 + 顶栏 60），底 88dp（让出 dock）；
 * - 卡片直接复用搜索结果那张 [SearchCard]（3:4 封面 + 标题 + 副标题，hover 抬 3dp 同书架），
 *   副标题放**源站名**——历史里同一本书可能来自不同源，标出来才知道点的是哪个；
 * - 右键菜单、多选勾选圈、危险项配色全部沿用书架页那一套（[MenuItemRow] / `SearchCard` 的
 *   `multi`+`picked`），两页的手感必须一致。
 *
 * ## 回撤
 *
 * 「浏览页『浏览历史』旁的『清空全部』需提供回撤操作；书架与浏览页的删除动作
 * 同样支持回撤」。三条删除路径（右键「删除记录」/ 多选「删除」/ 「清除全部」）都走
 * 下面那个 `deleteWithUndo`：**先抓快照 → 再删 → 最后弹 [UndoBar]**。
 *
 * 顺序是硬性的：`onDelete` / `onClearAll` 会同步写 store，`items` 由 StateFlow 推上来，
 * 删完当帧列表里就没有这几条了——事后再想从 `items` 里捞快照只会捞到空。
 *
 * 回撤条**不能挂在「列表非空」分支里**：清空全部之后列表就是空的，挂进去等于永远不显示。
 * 所以整页最外层是一个不依赖 `items` 的 `Box`，空态 / 网格都是它的子节点，回撤条与多选条
 * 同级叠在底部。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BrowseHistoryPane(
    items: List<BrowseHistoryEntry>,
    searchHistory: List<String> = emptyList(),
    onPickSearchKeyword: (String) -> Unit = {},
    onDeleteSearchKeyword: (String) -> Unit = {},
    onClearSearchHistory: () -> Unit = {},
    onRestoreSearchHistory: (List<String>) -> Unit = {},
    onOpen: (BrowseHistoryEntry) -> Unit,
    /** 删除若干条（按 [BrowseHistoryEntry.key]）。 */
    onDelete: (List<String>) -> Unit = {},
    /** 清除全部。 */
    onClearAll: () -> Unit = {},
    /** 回撤：把删掉的条目放回去（由页面层转给 store.restore）。 */
    onRestore: (List<BrowseHistoryEntry>) -> Unit = {},
    modifier: Modifier = Modifier,
    topContentPadding: androidx.compose.ui.unit.Dp = 4.dp,
) {
    // 多选 / 右键菜单都是**页面级**的一个（每张卡各持一个 Popup 会在滚动时残留）
    val multiSelect = rememberMultiSelectState()
    var ctx by remember { mutableStateOf<CtxTarget?>(null) }
    // 三条删除路径共用一份回撤状态：连续删两次时新提示覆盖旧的并重置 6 秒倒计时
    val undo = rememberUndoState()

    LaunchedEffect(items) {
        multiSelect.retainValid(items.mapTo(HashSet(items.size)) { it.key })
    }

    /**
     * 三条删除路径的唯一入口：**先抓快照，再删，最后弹回撤条**。
     *
     * 快照是 `targets` 这批 `BrowseHistoryEntry` 本身（不是 key）——回撤要的正是
     * 标题 / 封面 / 源站 / `visitedAt`，只留 key 就补不回来了。
     */
    fun deleteWithUndo(targets: List<BrowseHistoryEntry>) {
        if (targets.isEmpty()) return
        onDelete(targets.map { it.key })
        undo.show(UndoRequest("已删除 ${targets.size} 部") { onRestore(targets) })
    }

    // 外层 Box 与 items 是否为空无关：清空全部之后要靠它继续承载回撤条
    Box(modifier.fillMaxSize()) {
        if (items.isEmpty() && searchHistory.isEmpty()) {
            EmptyHistory()
        } else {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val available = maxWidth - Tokens.Grid.ContentPaddingH * 2
                val columns = Tokens.Grid.columnsFor(available)
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = Tokens.Grid.ContentPaddingH,
                        end = Tokens.Grid.ContentPaddingH,
                        top = topContentPadding,
                        bottom = 88.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapH),
                    verticalArrangement = Arrangement.spacedBy(Tokens.Grid.CoverGapV),
                ) {
                    if (searchHistory.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "sec-search-history") {
                            SearchHistorySection(
                                keywords = searchHistory,
                                multi = multiSelect.active,
                                onPick = onPickSearchKeyword,
                                onDelete = { kw ->
                                    onDeleteSearchKeyword(kw)
                                    undo.show(UndoRequest("已删除搜索记录") { onRestoreSearchHistory(listOf(kw)) })
                                },
                                onClearAll = {
                                    val snapshot = searchHistory
                                    onClearSearchHistory()
                                    undo.show(UndoRequest("已清空搜索历史") { onRestoreSearchHistory(snapshot) })
                                },
                            )
                        }
                    }
                    if (items.isNotEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "sec-browse-history") {
                            HistoryHeader(
                                count = items.size,
                                multi = multiSelect.active,
                                onClearAll = {
                                    // 快照必须在清空之前取（清完 items 就是空列表了）
                                    val snapshot = items
                                    multiSelect.exit()
                                    onClearAll()
                                    undo.show(UndoRequest("已清空浏览历史") { onRestore(snapshot) })
                                },
                            )
                        }
                        items(items, key = { it.key }) { entry ->
                            val coverUrl = rememberMangaCoverUri(
                                mangaId = entry.key,
                                remoteCoverUrl = entry.coverUrl,
                                source = entry.source,
                            )
                            SearchCard(
                                title = entry.title,
                                coverUrl = coverUrl,
                                placeholderColor = Tokens.Color.BgSunken,
                                subtitle = sourceNameOf(entry.source),
                                sourceType = entry.source,
                                multi = multiSelect.active,
                                picked = entry.key in multiSelect.selectedIds,
                                onClick = {
                                    if (multiSelect.active) {
                                        multiSelect.toggle(entry.key)
                                    } else {
                                        onOpen(entry)
                                    }
                                },
                                onContextMenu = { pos -> if (!multiSelect.active) ctx = CtxTarget(entry, pos) },
                            )
                        }
                    } else {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "sec-browse-empty") {
                            Box(
                                Modifier.fillMaxWidth().padding(top = 48.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                MixText(
                                    text = "在浏览页点开过的漫画会出现在这里",
                                    color = Tokens.Color.TextTertiary,
                                    fontSize = Tokens.Type.Subtitle.size,
                                    style = Tokens.Type.Subtitle.toTextStyle(),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 多选操作条：浮在 dock 之上（与书架页 `MultiActions` 同位置同形态）
        //
        // 实测（前两次修的是书架页）：「历史页右键多选后的界面
        // 按钮藏在菜单栏下面」。根因就是这里写死 `padding(bottom = 18.dp)`——18dp 连 dock
        // 的顶边都够不着。现在和书架页读**同一份实测几何**：纵向 = dock 顶边 + 一段间距，
        // 横向 = dock 中心线偏移。以后 dock 怎么改，两页一起动。
        val allKeys = remember(items) { items.map { it.key } }
        val allPicked = multiSelect.isAllSelected(allKeys)
        val hasSelection = multiSelect.count > 0
        MultiSelectActionBar(
            visible = multiSelect.active,
            actions = listOf(
                MultiActionItem(
                    icon = DockIcons.Pick,
                    description = if (allPicked) "取消全选" else "全选",
                    enabled = allKeys.isNotEmpty(),
                    active = allPicked,
                    onClick = { multiSelect.toggleSelectAll(allKeys) },
                ),
                MultiActionItem(
                    icon = DockIcons.Trash,
                    description = "删除所选",
                    enabled = hasSelection,
                    danger = hasSelection,
                    badge = if (hasSelection) multiSelect.count.toString() else null,
                    onClick = {
                        val targets = items.filter { it.key in multiSelect.selectedIds }
                        multiSelect.exit()
                        deleteWithUndo(targets)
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

        if (!multiSelect.active) {
            UndoBar(
                state = undo,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        ctx?.let { target ->
            WindowMenu(position = target.position, onDismiss = { ctx = null }) {
                MenuItemRow("进入详情页", DockIcons.Play, danger = false) {
                    ctx = null
                    onOpen(target.entry)
                }
                MenuItemRow("多选", DockIcons.Pick, danger = false) {
                    ctx = null
                    multiSelect.enter(target.entry.key)
                }
                MenuSeparator()
                MenuItemRow("删除记录", DockIcons.Trash, danger = true) {
                    ctx = null
                    deleteWithUndo(listOf(target.entry))
                }
            }
        }
    }
}

/** 右键菜单的目标（条目 + 按下的窗口坐标）。 */
private data class CtxTarget(val entry: BrowseHistoryEntry, val position: Offset)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchHistorySection(
    keywords: List<String>,
    multi: Boolean,
    onPick: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClearAll: () -> Unit,
) {
    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MixText(
                text = "搜索历史",
                color = Tokens.Color.TextPrimary,
                fontSize = Tokens.Type.Subtitle.size,
                style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle(),
            )
            Spacer(Modifier.width(10.dp))
            MixText(
                text = "${keywords.size} 条",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
            )
            Spacer(Modifier.weight(1f))
            if (!multi) {
                TextAction(text = "清除全部", danger = false, onClick = onClearAll)
            }
        }
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            keywords.forEach { kw ->
                SearchHistoryChip(
                    keyword = kw,
                    onClick = { onPick(kw) },
                    onDelete = { onDelete(kw) },
                )
            }
        }
    }
}

@Composable
private fun SearchHistoryChip(
    keyword: String,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val chipInteraction = remember { MutableInteractionSource() }
    val chipHovered by chipInteraction.collectIsHoveredAsState()
    val delInteraction = remember { MutableInteractionSource() }
    val delHovered by delInteraction.collectIsHoveredAsState()
    val chipBg by animateColorAsState(
        targetValue = if (chipHovered && !delHovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid) else Tokens.Color.BgElevatedSolid,
        animationSpec = tween(140),
        label = "searchChipBg",
    )
    val delBg by animateColorAsState(
        targetValue = if (delHovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        animationSpec = tween(140),
        label = "searchChipDelBg",
    )
    val delBorder by animateColorAsState(
        targetValue = if (delHovered) Tokens.Color.TextTertiary.copy(alpha = 0.55f) else Tokens.Color.TextTertiary.copy(alpha = 0f),
        animationSpec = tween(140),
        label = "searchChipDelBorder",
    )
    val delTint by animateColorAsState(
        targetValue = if (delHovered) Tokens.Color.TextPrimary else Tokens.Color.TextTertiary,
        animationSpec = tween(140),
        label = "searchChipDelTint",
    )
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(chipBg)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
            .hoverable(chipInteraction)
            .clickable(interactionSource = chipInteraction, indication = null, onClick = onClick)
            .padding(start = 12.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MixText(
            text = keyword,
            color = Tokens.Color.TextPrimary,
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(delBg)
                .border(1.dp, delBorder, CircleShape)
                .hoverable(delInteraction)
                .clickable(interactionSource = delInteraction, indication = null, onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DockIcons.Close,
                contentDescription = "删除搜索记录",
                tint = delTint,
                modifier = Modifier.size(10.dp),
            )
        }
    }
}

/** 分区标题：浏览历史 + 计数 + 右侧「清除全部」。与书架页 `SectionHeader` 同一套字号/间距。 */
@Composable
private fun HistoryHeader(count: Int, multi: Boolean, onClearAll: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MixText(
            text = "浏览历史",
            color = Tokens.Color.TextPrimary,
            fontSize = Tokens.Type.Subtitle.size,
            style = Tokens.Type.Subtitle.copy(weight = FontWeight.SemiBold).toTextStyle(),
        )
        Spacer(Modifier.width(10.dp))
        MixText(
            text = "$count 部",
            color = Tokens.Color.TextSecondary,
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
        )
        Spacer(Modifier.weight(1f))
        // 多选态下藏掉「清除全部」：那时用户是在挑几条删，不该有个一键清空的按钮在旁边
        if (!multi) {
            TextAction(text = "清除全部", danger = false, onClick = onClearAll)
        }
    }
}

/**
 * 空历史：整页居中一句话。
 *
 * 「初始画面必须干净」——所以这里**只有一句话**，不放插图、不放按钮、
 * 不放「去搜索」引导（搜索框就在上面，本来就在眼前）。
 *
 * `modifier` 默认 `Modifier`：现在它挂在 [BrowseHistoryPane] 最外层那个 `Box` 里，
 * 外部 modifier 已经由外层应用过一次，再传进来会重复施加 padding 之类的修饰。
 */
@Composable
private fun EmptyHistory(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        MixText(
            text = "在浏览页点开过的漫画会出现在这里",
            color = Tokens.Color.TextTertiary,
            fontSize = Tokens.Type.Subtitle.size,
            style = Tokens.Type.Subtitle.toTextStyle(),
        )
    }
}
