@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)
package app.gamanga.desktop.ui.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.TooltipArea

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softCircleShadow
import app.gamanga.desktop.ui.theme.shadowBleedHost
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.model.AntiMoireMode
import app.gamanga.desktop.model.CropMode
import app.gamanga.desktop.model.ReaderBgPreset
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderFilterPreset
import app.gamanga.desktop.model.ReaderHudSettings
import app.gamanga.desktop.model.READER_DISPLAY_MAX_PIXELS
import app.gamanga.desktop.model.READER_DISPLAY_MAX_SIDE
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderRightClickAction
import app.gamanga.desktop.model.ReaderRotation
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReaderToolbarButton
import app.gamanga.desktop.model.ReaderVisualSettings
import kotlin.math.abs
import kotlin.math.roundToInt
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.WindowDragHandle
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.ChapterKindSource
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.resolveChapterKinds
import app.gamanga.desktop.ui.recommend.primaryPress
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.requestHeaders
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.platform.testTag

/**
 * 阅读器外壳层：仅负责顶栏与底部悬浮控件渲染与交互回传，不持有状态存储或手势判定。
 *
 * | 元素 | 位置 | 风格 |
 * |---|---|---|
 * | 顶栏 | 贴顶 | **白底** + 底部 1px 细线；封面 / 书名·章节·页码 / 拖拽把手 / 浏览器查看 / ✕ |
 * | 上一话·下一话·设置 | 底部正中 | **白色胶囊**（白底 + 细边 + 淡投影），hover 浅灰底 |
 * | 阅读设置二级面板 | 胶囊正上方 | **白卡**；每行右侧选项**等宽均分、居中** |
 * | 全屏切换 | 右下角 | **白色圆钮 + 裸图标**（深色画布上白底才看得见） |
 *
 * 底色仍是深色画布（看图不刺眼），但 chrome 全部换成白卡：与壳子（书架 / 详情）
 * 同一套「纯白卡片 + 6% 黑细边 + 极淡投影」语言，从主界面进阅读器不断层。
 * 所有 hover / 选中都是**颜色渐变**（140ms）而不是瞬间切换；面板弹出用 spring，
 * 按压不做位移（阅读器里任何位移都会被误读成"画面在动"）。
 */

/** 顶栏：关闭 / 封面（点开详情）/ 书名 · 章节 · 页码（可点输入跳转）/ 浏览器查看。 */
@Composable
internal fun ReaderBar(
    title: String,
    chapterName: String,
    index: Int,
    total: Int,
    page: Int,
    pageCount: Int,
    /** 点页码输入数字跳转。 */
    onJumpPage: (Int) -> Unit,
    onBrowser: () -> Unit,
    onClose: () -> Unit,
    onDoubleClickDrag: (() -> Unit)? = null,
    /**
     * 「在阅览页点击漫画封面时，在该阅览页内展示二级详情页」。
     * 阅读器原来**没有封面元素**，这里补一个 30×40 的小封面当入口——
     * 比再加一颗图标按钮更符合直觉（用户认的是「封面」这个物件）。
     */
    coverUrl: String? = null,
    coverMediaAccess: app.gamanga.desktop.source.MediaAccess = app.gamanga.desktop.data.CoverCache.mediaAccessFor(coverUrl),
    onOpenDetail: () -> Unit = {},
    pageRangeLabel: String? = null,
    chromeVisible: Boolean = true,
    onPageEditingChanged: (Boolean) -> Unit = {},
    showBrowser: Boolean = true,
    onOpenLocalFolder: (() -> Unit)? = null,
    onCopyWebDavAddress: (() -> Unit)? = null,
) {
    val barBorderColor = Tokens.Color.ReaderSurfaceBorder
    Row(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(Tokens.Color.ReaderSurface)
            // 白底与深色画布之间只留 1px 细线（「上面加了一层 UI 风格不好看」，
            // 所以不做阴影、不做圆角，就是一条干净的白色横条）。
            .drawBehind {
                val y = size.height - 1f
                drawLine(
                    color = barBorderColor,
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = 1f,
                )
            }
            // 用户「菜单栏靠上一点」：垂直内边距 6 → 3dp，
            // 配合阅读器窗口的 4dp 阴影边距，白条上沿到窗口顶边只剩 ~7dp。
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 出口：只剩一颗 ✕（「以后把返回去掉，只保留 X」）。
        // 独立窗口之后它 = **关闭这个阅读器窗口**（不影响主界面和其它阅读器）。
        // 小封面入口：点它弹二级详情页（整本换源 / 看章节进度都在那儿）
        Box(
            Modifier
                .size(width = 26.dp, height = 36.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Tokens.Color.BgSunken)
                .primaryPress(onOpenDetail),
        ) {
            var resolvedCover by remember(coverUrl) {
                mutableStateOf(app.gamanga.desktop.data.CoverCache.peekLocalUri(coverUrl) ?: coverUrl)
            }
            LaunchedEffect(coverUrl) {
                resolvedCover = app.gamanga.desktop.data.CoverCache.resolve(coverUrl, null) ?: coverUrl
            }
            val effectiveAccess = if (resolvedCover?.startsWith("file:", ignoreCase = true) == true) {
                app.gamanga.desktop.source.MediaAccess.TRUSTED_LOCAL
            } else {
                coverMediaAccess
            }
            RemoteImage(
                url = resolvedCover,
                contentDescription = "打开详情",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                mediaAccess = effectiveAccess,
            )
        }
        Column(Modifier.widthIn(min = 200.dp, max = 340.dp)) {
            Text(
                title,
                color = Tokens.Color.ReaderInk,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            var editing by remember { mutableStateOf(false) }
            val pageInputFocus = remember { FocusRequester() }
            LaunchedEffect(chromeVisible) {
                if (!chromeVisible && editing) editing = false
            }
            LaunchedEffect(editing) {
                onPageEditingChanged(editing)
                if (editing) {
                    runCatching { pageInputFocus.requestFocus() }
                }
            }
            var input by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "$chapterName · ${index + 1}/${total}",
                    color = Tokens.Color.ReaderInkSecondary,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (pageCount > 0) {
                    Text(" · ", color = Tokens.Color.ReaderInkTertiary, fontSize = 11.5.sp, maxLines = 1, softWrap = false)
                    if (editing) {
                        var hadFocus by remember { mutableStateOf(false) }
                        // 点页码变输入框，回车跳转、Esc 取消
                        BasicTextField(
                            value = input,
                            onValueChange = { input = it.filter { c -> c.isDigit() }.take(5) },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = Tokens.Color.ReaderInkAccent,
                                fontSize = 11.5.sp,
                            ),
                            modifier = Modifier
                                .width(46.dp)
                                .focusRequester(pageInputFocus)
                                .onFocusChanged { state ->
                                    if (state.isFocused) {
                                        hadFocus = true
                                    } else if (hadFocus) {
                                        editing = false
                                    }
                                }
                                .background(Tokens.Color.BgSunken, RoundedCornerShape(6.dp))
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                                .onPreviewKeyEvent { e ->
                                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (e.key) {
                                        Key.Enter, Key.NumPadEnter -> {
                                            input.toIntOrNull()?.let(onJumpPage)
                                            editing = false
                                            true
                                        }
                                        Key.Escape -> { editing = false; true }
                                        else -> false
                                    }
                                }
                        )
                        Text(
                            "/$pageCount",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            softWrap = false,
                        )
                    } else {
                        val interaction = remember { MutableInteractionSource() }
                        val hovered by interaction.collectIsHoveredAsState()
                        val inkState = rememberPacedColorState(
                            targetValue = if (hovered) Tokens.Color.ReaderInkAccent
                            else Tokens.Color.ReaderInkSecondary,
                            durationMs = 140,
                        )
                        Text(
                            pageRangeLabel ?: "${page + 1}/$pageCount",
                            color = inkState.value,
                            fontSize = 11.5.sp,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .hoverable(interaction)
                                .clickable(interactionSource = interaction, indication = null) {
                                    input = (page + 1).toString()
                                    editing = true
                                }
                                .padding(horizontal = 2.dp),
                        )
                    }
                }
            }
        }
        // 顶栏中间的空白 = **窗口拖拽把手**（「需要拖拽把手，现在阅读器拽不动」）。
        // 阅读器是独立窗口，这个把手就是拖窗口的唯一入口（无系统边框）。
        // 高度 40 → 34dp：它是顶栏里最高的一颗（撑起整条的高度），
        // 不跟着收窄的话，上面 6 → 3dp 的收窄等于白做。
        WindowDragHandle(Modifier.weight(1f).padding(horizontal = 18.dp), height = 42.dp, onDoubleClick = onDoubleClickDrag)
        val actionTooltip = when {
            showBrowser -> "在浏览器查看"
            onCopyWebDavAddress != null -> "复制 WebDAV 地址"
            onOpenLocalFolder != null -> "打开本地文件夹"
            else -> null
        }
        val actionIcon = if (showBrowser || onCopyWebDavAddress != null) DockIcons.Globe else DockIcons.Folder
        val actionHandler = when {
            showBrowser -> onBrowser
            onCopyWebDavAddress != null -> onCopyWebDavAddress
            else -> onOpenLocalFolder
        }
        if (actionTooltip != null && actionHandler != null) {
            TooltipArea(
                tooltip = {
                    val tipShape = RoundedCornerShape(Tokens.Radius.Control)
                    Box(
                        modifier = Modifier
                            .softDropShadow(4.dp, Tokens.Radius.Control)
                            .clip(tipShape)
                            .background(Tokens.Color.ReaderSurface)
                            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, tipShape),
                    ) {
                        Text(
                            text = actionTooltip,
                            color = Tokens.Color.ReaderInk,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                },
                delayMillis = 320,
            ) {
                ReaderIconButton(
                    icon = actionIcon,
                    contentDescription = actionTooltip,
                    size = Tokens.ReaderChrome.ControlSize,
                    iconSize = Tokens.ReaderChrome.IconSize,
                    onClick = actionHandler,
                )
            }
        }
        ReaderIconButton(
            icon = DockIcons.Close,
            contentDescription = "关闭阅读器",
            size = Tokens.ReaderChrome.ControlSize,
            iconSize = Tokens.ReaderChrome.IconSize,
            fireOnRelease = true,
            onClick = onClose,
        )
    }
}

/** 通用白卡图标按钮（顶栏 ✕）：固定热区 + hover 浅灰底。 */
@Composable
private fun ReaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    size: androidx.compose.ui.unit.Dp,
    iconSize: androidx.compose.ui.unit.Dp,
    fireOnRelease: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = 140,
    )
    val tintState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.ReaderInk else Tokens.Color.ReaderInkSecondary,
        durationMs = 140,
    )
    Box(
        Modifier
            .size(size)
            .semantics(mergeDescendants = true) {}
            .clip(RoundedCornerShape(10.dp))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .then(
                if (fireOnRelease) {
                    Modifier.clickable(interactionSource = interaction, indication = null, onClick = onClick)
                } else {
                    Modifier.primaryPress(onClick)
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = tintState.value, modifier = Modifier.size(iconSize))
    }
}

/**
 * 阅读器底部正中悬浮按钮组（上一话 / 下一话 / 阅读设置入口），采用统一白色胶囊卡片以在深色画布上保持清晰对比。
 */
@Composable
internal fun ReaderBottomGroup(
    canPrev: Boolean,
    canNext: Boolean,
    settingsOpen: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onToggleSettings: () -> Unit,
    modifier: Modifier = Modifier,
    chaptersOpen: Boolean = false,
    onToggleChapters: () -> Unit = {},
    showAutoScroll: Boolean = false,
    autoScrollActive: Boolean = false,
    onToggleAutoScroll: () -> Unit = {},
    bookmarked: Boolean = false,
    onToggleBookmark: () -> Unit = {},
    onScreenshot: () -> Unit = {},
    showTranslate: Boolean = false,
    translateOpen: Boolean = false,
    onToggleTranslate: () -> Unit = {},
    hudSettings: ReaderHudSettings = ReaderHudSettings(),
) {
    val normalizedHud = remember(hudSettings) { hudSettings.normalized() }
    val shape = RoundedCornerShape(Tokens.Radius.Capsule)
    // 静态投影避免面板切换期间重复生成阴影。
    val elevation = Tokens.Elevation.Overlay
    Row(
        modifier
            .softDropShadow(
                elevation = elevation,
                cornerRadius = Tokens.Radius.Capsule,
                color = Color(0x44000000),
            )
            .clip(shape)
            .background(Tokens.Color.ReaderSurface)
            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, shape)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ReaderPillText(text = "上一话", enabled = canPrev, onClick = onPrev)
        ReaderPillText(text = "下一话", enabled = canNext, onClick = onNext)
        // 细分隔线：把「翻话」和「工具动作」分开，不加就是并排按钮
        Spacer(
            Modifier
                .padding(horizontal = 3.dp)
                .width(1.dp)
                .height(18.dp)
                .background(Tokens.Color.ReaderSurfaceBorder)
        )
        normalizedHud.buttonOrder.forEach { button ->
            if (!normalizedHud.isVisible(button)) return@forEach
            when (button) {
                ReaderToolbarButton.TOC -> ReaderPillIcon(
                    icon = DockIcons.Toc,
                    contentDescription = "查看目录",
                    active = chaptersOpen,
                    onClick = onToggleChapters,
                )
                ReaderToolbarButton.BOOKMARK -> ReaderPillIcon(
                    icon = DockIcons.Bookmark,
                    contentDescription = if (bookmarked) "取消书签" else "添加书签",
                    active = bookmarked,
                    onClick = onToggleBookmark,
                )
                ReaderToolbarButton.SCREENSHOT -> ReaderPillIcon(
                    icon = DockIcons.Camera,
                    contentDescription = "一键截图",
                    active = false,
                    onClick = onScreenshot,
                )
                ReaderToolbarButton.AI -> if (showTranslate) {
                    ReaderPillAiButton(
                        active = translateOpen,
                        onClick = onToggleTranslate,
                    )
                }
                ReaderToolbarButton.AUTO_SCROLL -> if (showAutoScroll) {
                    ReaderPillIcon(
                        icon = DockIcons.Play,
                        contentDescription = if (autoScrollActive) "停止自动滚动" else "自动滚动",
                        active = autoScrollActive,
                        onClick = onToggleAutoScroll,
                    )
                }
            }
        }
        ReaderPillIcon(
            icon = DockIcons.Sliders,
            contentDescription = "阅读设置",
            active = settingsOpen,
            onClick = onToggleSettings,
        )
    }
}

/**
 * 计算同类型分组（卷 vs 话/番外）下的相邻章节下标；当同时存在「卷」与「话」时，
 * 翻话与条漫无缝衔接仅在当前所属分组内步进，避免话末直接串入单行本卷。
 */
internal fun adjacentChapterIndex(
    chapters: List<SourceChapter>,
    currentIndex: Int,
    delta: Int,
): Int {
    if (chapters.isEmpty() || delta == 0 || currentIndex !in chapters.indices) return -1
    val resolved = if (chapters.any { it.kind == ChapterKind.UNKNOWN || it.kindSource == ChapterKindSource.INFERRED }) {
        resolveChapterKinds(chapters)
    } else {
        chapters
    }
    val hasVolumes = resolved.any { !it.navigationOnly && it.kind == ChapterKind.VOLUME }
    val hasNonVolumes = resolved.any { !it.navigationOnly && it.kind != ChapterKind.VOLUME }
    if (!hasVolumes || !hasNonVolumes) {
        val step = if (delta > 0) 1 else -1
        return (currentIndex + step).takeIf { it in resolved.indices } ?: -1
    }
    val currentIsVolume = resolved[currentIndex].kind == ChapterKind.VOLUME
    val step = if (delta > 0) 1 else -1
    var i = currentIndex + step
    while (i in resolved.indices) {
        if ((resolved[i].kind == ChapterKind.VOLUME) == currentIsVolume) {
            return i
        }
        i += step
    }
    return -1
}

/** 计算当前章节在其所属分组（话/卷）内的位置与总数，用于顶栏进度显示不串组。 */
internal fun groupedChapterPosition(
    chapters: List<SourceChapter>,
    currentIndex: Int,
): Pair<Int, Int> {
    if (chapters.isEmpty() || currentIndex !in chapters.indices) return 0 to chapters.size
    val resolved = if (chapters.any { it.kind == ChapterKind.UNKNOWN || it.kindSource == ChapterKindSource.INFERRED }) {
        resolveChapterKinds(chapters)
    } else {
        chapters
    }
    val hasVolumes = resolved.any { !it.navigationOnly && it.kind == ChapterKind.VOLUME }
    val hasNonVolumes = resolved.any { !it.navigationOnly && it.kind != ChapterKind.VOLUME }
    if (!hasVolumes || !hasNonVolumes) return currentIndex to resolved.size
    val currentIsVolume = resolved[currentIndex].kind == ChapterKind.VOLUME
    var pos = 0
    var total = 0
    for (i in resolved.indices) {
        if ((resolved[i].kind == ChapterKind.VOLUME) == currentIsVolume) {
            if (i < currentIndex) pos++
            total++
        }
    }
    return pos to total.coerceAtLeast(1)
}

@Composable
internal fun ReaderChapterPanel(
    chapters: List<SourceChapter>,
    currentIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    initialDescending: Boolean = false,
    bookmarks: List<LibraryRepository.BookmarkEntry> = emptyList(),
    onSelectBookmark: (LibraryRepository.BookmarkEntry) -> Unit = {},
    onDeleteBookmark: (String) -> Unit = {},
    onRestoreBookmark: (LibraryRepository.BookmarkEntry) -> Unit = {},
    formatName: (SourceChapter) -> String = { it.name },
) {
    val kindChapters = remember(chapters) { resolveChapterKinds(chapters) }
    val numberedEntries = remember(kindChapters) { kindChapters.mapIndexed { idx, ch -> idx to ch } }
    val volumeEntries = remember(numberedEntries) { numberedEntries.filter { it.second.kind == ChapterKind.VOLUME } }
    val chapterEntries = remember(numberedEntries) { numberedEntries.filter { it.second.kind != ChapterKind.VOLUME } }
    val hasBoth = volumeEntries.isNotEmpty() && chapterEntries.isNotEmpty()
    var showVolumes by remember(kindChapters, currentIndex) {
        mutableStateOf(hasBoth && kindChapters.getOrNull(currentIndex)?.kind == ChapterKind.VOLUME)
    }
    var descending by remember(initialDescending) { mutableStateOf(initialDescending) }
    val displayedEntries = remember(numberedEntries, volumeEntries, chapterEntries, hasBoth, showVolumes, descending) {
        val base = when {
            !hasBoth -> numberedEntries
            showVolumes -> volumeEntries
            else -> chapterEntries
        }
        if (descending) base.asReversed() else base
    }
    val activePosInDisplayed = remember(displayedEntries, currentIndex) {
        displayedEntries.indexOfFirst { it.first == currentIndex }.coerceAtLeast(0)
    }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = activePosInDisplayed)
    var tab by remember { mutableStateOf(0) }
    LaunchedEffect(currentIndex, showVolumes, tab, displayedEntries) {
        if (tab == 0) {
            list.requestScrollToItem(activePosInDisplayed.coerceIn(0, displayedEntries.lastIndex.coerceAtLeast(0)))
        }
    }
    val shape = RoundedCornerShape(Tokens.Radius.Drawer)
    val countText = if (tab == 1) {
        "${bookmarks.size} 条"
    } else when {
        hasBoth -> if (showVolumes) "${volumeEntries.size} 卷" else "${chapterEntries.size} 话"
        volumeEntries.isNotEmpty() && chapterEntries.isEmpty() -> "${kindChapters.size} 卷"
        else -> "${kindChapters.size} 话"
    }
    Column(modifier.width(Tokens.ReaderChrome.ChapterWidth).softDropShadow(Tokens.Elevation.Overlay, Tokens.Radius.Drawer)
        .clip(shape).background(Tokens.Color.ReaderSurface).border(Tokens.ReaderChrome.BorderWidth, Tokens.Color.ReaderSurfaceBorder, shape)
        .padding(Tokens.Space.Md).testTag("reader-chapter-panel")) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = Tokens.Space.Sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Xs),
        ) {
            ReaderPanelTabChip("目录", selected = tab == 0, onClick = { tab = 0 })
            ReaderPanelTabChip("书签 (${bookmarks.size})", selected = tab == 1, onClick = { tab = 1 })
            Spacer(Modifier.weight(1f))
            if (tab == 0) {
                val sortInteraction = remember { MutableInteractionSource() }
                val sortHovered by sortInteraction.collectIsHoveredAsState()
                val sortTip = if (descending) "当前倒序，点击切换正序" else "当前正序，点击切换倒序"
                TooltipArea(
                    tooltip = {
                        Box(
                            Modifier
                                .softDropShadow(Tokens.Elevation.Overlay, Tokens.Radius.Control)
                                .clip(RoundedCornerShape(Tokens.Radius.Control))
                                .background(Tokens.Color.BgElevated),
                        ) {
                            Text(
                                text = sortTip,
                                color = Tokens.Color.TextPrimary,
                                style = Tokens.Type.Caption.toTextStyle(),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    },
                ) {
                    Box(
                        Modifier
                            .size(26.dp)
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .background(if (sortHovered) Tokens.Color.HoverNeutral else Color.Transparent)
                            .hoverable(sortInteraction)
                            .testTag("reader-toc-sort")
                            .primaryPress { descending = !descending },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (descending) DockIcons.SortDesc else DockIcons.SortAsc,
                            contentDescription = sortTip,
                            tint = if (sortHovered) Tokens.Color.ReaderInk else Tokens.Color.ReaderInkSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
            Text(
                countText,
                color = Tokens.Color.ReaderInkSecondary,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }
        if (tab == 0 && hasBoth) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = Tokens.Space.Sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Xs),
            ) {
                ReaderPanelTabChip(
                    text = "话 (${chapterEntries.size})",
                    selected = !showVolumes,
                    onClick = { showVolumes = false },
                    modifier = Modifier.testTag("reader-toc-chapters"),
                )
                ReaderPanelTabChip(
                    text = "卷 (${volumeEntries.size})",
                    selected = showVolumes,
                    onClick = { showVolumes = true },
                    modifier = Modifier.testTag("reader-toc-volumes"),
                )
            }
        }
        if (tab == 0) {
            Box(Modifier.fillMaxWidth().heightIn(max = Tokens.ReaderChrome.ChapterHeight)) {
                LazyColumn(state = list, modifier = Modifier.fillMaxWidth().padding(end = Tokens.Space.Md),
                    verticalArrangement = Arrangement.spacedBy(Tokens.Space.Xs)) {
                    itemsIndexed(displayedEntries, key = { _, pair -> "${pair.first}:${pair.second.id}" }) { _, (originalIdx, chapter) ->
                        val active = originalIdx == currentIndex
                        Row(Modifier.fillMaxWidth().height(Tokens.ReaderChrome.ChapterRowHeight)
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .background(if (active) Tokens.Color.Accent else Color.Transparent)
                            .testTag("reader-chapter-$originalIdx")
                            .semantics { selected = active }
                            .primaryPress { onSelect(originalIdx) }.padding(horizontal = Tokens.Space.Md), verticalAlignment = Alignment.CenterVertically) {
                            Text(formatName(chapter), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = Tokens.Type.Body.toTextStyle(), color = if (active) Tokens.Color.OnAccent else Tokens.Color.ReaderInk)
                            if (active) Icon(DockIcons.Check, "当前章节", Modifier.size(Tokens.ReaderChrome.IconSize), tint = Tokens.Color.OnAccent)
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        } else {
            val bmList = rememberLazyListState()
            var removedBookmark by remember { mutableStateOf<LibraryRepository.BookmarkEntry?>(null) }
            LaunchedEffect(removedBookmark) {
                if (removedBookmark != null) {
                    kotlinx.coroutines.delay(6_000L)
                    removedBookmark = null
                }
            }
            Box(Modifier.fillMaxWidth().heightIn(max = Tokens.ReaderChrome.ChapterHeight)) {
                if (bookmarks.isEmpty()) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        Text("暂无书签，点击底栏书签按钮或按 B 添加", color = Tokens.Color.ReaderInkSecondary, fontSize = 12.sp)
                    }
                } else {
                    LazyColumn(
                        state = bmList,
                        modifier = Modifier.fillMaxWidth().padding(end = Tokens.Space.Md),
                        verticalArrangement = Arrangement.spacedBy(Tokens.Space.Xs),
                    ) {
                        items(bookmarks, key = { it.id }) { bm ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(Tokens.ReaderChrome.ChapterRowHeight)
                                    .clip(RoundedCornerShape(Tokens.Radius.Control))
                                    .testTag("reader-bookmark-${bm.page}")
                                    .primaryPress { onSelectBookmark(bm) }
                                    .padding(horizontal = Tokens.Space.Md),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "${bm.chapterName} · 第 ${bm.page + 1} 页",
                                    Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = Tokens.Type.Body.toTextStyle(),
                                    color = Tokens.Color.ReaderInk,
                                )
                                Icon(
                                    DockIcons.Trash,
                                    contentDescription = "删除书签",
                                    tint = Tokens.Color.ReaderInkSecondary,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .primaryPress {
                                            removedBookmark = bm
                                            onDeleteBookmark(bm.id)
                                        },
                                )
                            }
                        }
                    }
                    VerticalScrollbar(rememberScrollbarAdapter(bmList), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
                val reducedBookmark = LocalReduceMotion.current
                val bookmarkUndoBleed = 24.dp
                androidx.compose.animation.AnimatedVisibility(
                    visible = removedBookmark != null,
                    enter = if (reducedBookmark) fadeIn(tween(80))
                    else fadeIn(tween(180, easing = Tokens.Motion.EmphasizedDecelerate)) +
                        slideInVertically(tween(220, easing = Tokens.Motion.EmphasizedDecelerate)) { it / 2 },
                    exit = if (reducedBookmark) fadeOut(tween(60))
                    else fadeOut(tween(140, easing = Tokens.Motion.EmphasizedAccelerate)) +
                        slideOutVertically(tween(160, easing = Tokens.Motion.EmphasizedAccelerate)) { it / 2 },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                        .shadowBleedHost(bookmarkUndoBleed),
                ) {
                    removedBookmark?.let { undoBm ->
                        val undoShape = RoundedCornerShape(999.dp)
                        Box(Modifier.padding(bookmarkUndoBleed)) {
                            Row(
                                Modifier
                                    .softDropShadow(Tokens.Elevation.Overlay, 999.dp)
                                    .clip(undoShape)
                                    .background(Tokens.Color.ReaderSurface)
                                    .border(1.dp, Tokens.Color.ReaderSurfaceBorder, undoShape)
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {},
                                    )
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "已删除书签 · 第 ${undoBm.page + 1} 页",
                                    color = Tokens.Color.ReaderInk,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                )
                                Text(
                                    text = "撤销",
                                    color = Tokens.Color.AccentText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .primaryPress {
                                            onRestoreBookmark(undoBm)
                                            removedBookmark = null
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReaderPanelTabChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 140,
    )
    Box(
        modifier
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .primaryPress(onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.ReaderInk
                else -> Tokens.Color.ReaderInkSecondary
            },
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

/**
 * 底部可读页进度条与缩略图气泡：优先命中内存缓存，本地文件/归档支持防抖按需轻量解码，在线源严禁触发网络取图。
 */
@Composable
internal fun ReaderSeekBar(
    currentPage: Int,
    pages: List<PageImage>,
    mode: ReaderMode,
    onSeekPage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    showThumbnail: Boolean = true,
) {
    if (pages.size <= 1) return
    val safeCurrent = currentPage.coerceIn(0, pages.lastIndex)
    var hoverPage by remember(pages) { mutableStateOf<Int?>(null) }
    var hoverFraction by remember(pages) { mutableStateOf(0f) }
    var dragging by remember(pages) { mutableStateOf(false) }
    var trackWidthPx by remember { mutableStateOf(1) }
    var asyncThumb by remember(pages) { mutableStateOf<Pair<String, ImageBitmap>?>(null) }
    val latestOnSeekPage by rememberUpdatedState(onSeekPage)
    val density = LocalDensity.current
    val displayPage = hoverPage ?: safeCurrent
    val progress = displayPage.toFloat() / pages.lastIndex.coerceAtLeast(1)

    val hoveredPreviewPage = hoverPage?.let { pages.getOrNull(it) }
    val syncHoverBmp = if (showThumbnail && hoveredPreviewPage != null) {
        remember(hoveredPreviewPage, mode) {
            val headers = hoveredPreviewPage.requestHeaders()
            val fullBmp = if (mode == ReaderMode.VERTICAL) {
                ImageCache.peekTiles(
                    hoveredPreviewPage.url,
                    headers,
                    maxSide = ImageCache.readerVerticalMaxSide,
                    maxPixels = ImageCache.readerVerticalMaxPixels,
                    allowVerticalTiling = true,
                    mediaAccess = hoveredPreviewPage.mediaAccess,
                )?.primary
            } else {
                ImageCache.peek(
                    hoveredPreviewPage.url,
                    headers,
                    maxSide = ImageCache.readerDisplayMaxSide,
                    maxPixels = ImageCache.readerDisplayMaxPixels,
                    mediaAccess = hoveredPreviewPage.mediaAccess,
                )
            }
            fullBmp ?: ImageCache.peekSeekThumb(hoveredPreviewPage.url)
        }
    } else {
        null
    }

    LaunchedEffect(showThumbnail, hoveredPreviewPage?.url, hoveredPreviewPage?.mediaAccess, syncHoverBmp) {
        val targetUrl = hoveredPreviewPage?.url
        val targetAccess = hoveredPreviewPage?.mediaAccess ?: app.gamanga.desktop.source.MediaAccess.REMOTE_HTTP_ONLY
        if (!showThumbnail || targetUrl == null || syncHoverBmp != null || !ImageCache.isLocalSeekThumbSupported(targetUrl, targetAccess)) {
            return@LaunchedEffect
        }
        if (asyncThumb?.first == targetUrl) return@LaunchedEffect
        delay(55L)
        val loaded = ImageCache.loadLocalSeekThumb(targetUrl, targetAccess)
        if (loaded != null) {
            asyncThumb = targetUrl to loaded
        }
    }

    Box(modifier.width(ReaderPanelWidth), contentAlignment = Alignment.BottomCenter) {
        hoverPage?.let { previewIdx ->
            val previewPage = pages.getOrNull(previewIdx)
            val cachedBmp = if (showThumbnail) {
                syncHoverBmp ?: asyncThumb?.takeIf { it.first == previewPage?.url }?.second
            } else {
                null
            }
            val bubbleW = if (cachedBmp != null) 176.dp else 104.dp
            val thumbShape = RoundedCornerShape(if (cachedBmp != null) 12.dp else Tokens.Radius.Capsule)
            val bubbleWidthPx = with(density) { bubbleW.toPx() }
            val centerX = hoverFraction * trackWidthPx
            val maxOffset = ((trackWidthPx - bubbleWidthPx) / 2f).coerceAtLeast(0f)
            val offsetX = (centerX - trackWidthPx / 2f).coerceIn(-maxOffset, maxOffset).roundToInt()

            Column(
                Modifier
                    .offset { IntOffset(offsetX, with(density) { (-44).dp.roundToPx() }) }
                    .then(if (cachedBmp != null) Modifier.width(bubbleW) else Modifier.widthIn(min = 84.dp))
                    .softDropShadow(14.dp, if (cachedBmp != null) 12.dp else Tokens.Radius.Capsule)
                    .clip(thumbShape)
                    .background(Tokens.Color.ReaderSurface)
                    .border(1.dp, Tokens.Color.ReaderSurfaceBorder, thumbShape)
                    .padding(
                        horizontal = if (cachedBmp != null) 8.dp else 10.dp,
                        vertical = if (cachedBmp != null) 8.dp else 5.dp,
                    )
                    .testTag("reader-seek-preview"),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (cachedBmp != null) {
                    Image(
                        bitmap = cachedBmp,
                        contentDescription = "第 ${previewIdx + 1} 页缩略图",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(228.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop,
                    )
                }
                Text(
                    "第 ${previewIdx + 1} / ${pages.size} 页",
                    color = Tokens.Color.ReaderInk,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        val barShape = RoundedCornerShape(Tokens.Radius.Capsule)
        Row(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .softDropShadow(Tokens.Elevation.Overlay, Tokens.Radius.Capsule)
                .clip(barShape)
                .background(Tokens.Color.ReaderSurface)
                .border(1.dp, Tokens.Color.ReaderSurfaceBorder, barShape)
                .padding(horizontal = 14.dp)
                .testTag("reader-seek-bar"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(22.dp)
                    .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                    .pointerInput(pages) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull() ?: continue
                                val w = size.width.toFloat().coerceAtLeast(1f)
                                val frac = (change.position.x / w).coerceIn(0f, 1f)
                                when (event.type) {
                                    PointerEventType.Enter, PointerEventType.Move -> {
                                        hoverFraction = frac
                                        hoverPage = seekPageForFraction(frac, pages.size)
                                        if (dragging && event.buttons.isPrimaryPressed) {
                                            change.consume()
                                        }
                                    }
                                    PointerEventType.Press -> if (event.buttons.isPrimaryPressed) {
                                        dragging = true
                                        hoverFraction = frac
                                        hoverPage = seekPageForFraction(frac, pages.size)
                                        change.consume()
                                    }
                                    PointerEventType.Release -> if (dragging) {
                                        dragging = false
                                        val target = seekPageForFraction(frac, pages.size)
                                        latestOnSeekPage(target)
                                        change.consume()
                                    }
                                    PointerEventType.Exit -> if (!dragging) {
                                        hoverPage = null
                                    }
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Tokens.Color.BgSunken)
                )
                Box(
                    Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Tokens.Color.ReaderInkAccent)
                )
            }
            Box(contentAlignment = Alignment.CenterEnd) {
                // 隐形占位锁定最大宽度（如 "119/119"），防止悬停到末页附近位数变宽挤压左侧轨道，
                // 导致鼠标瞬间移出轨道触发 Exit/Enter 循环闪烁。
                Text(
                    "${pages.size}/${pages.size}",
                    color = Color.Transparent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"),
                )
                Text(
                    "${displayPage + 1}/${pages.size}",
                    color = Tokens.Color.ReaderInkSecondary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"),
                )
            }
        }
    }
}

/** 悬浮组里的文字按钮（上一话 / 下一话）：34dp 高、hover 浅底、不可用转最弱灰。 */
@Composable
private fun ReaderPillText(text: String, enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered && enabled) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        durationMs = 140,
    )
    val inkState = rememberPacedColorState(
        targetValue = when {
            !enabled -> Tokens.Color.ReaderInkTertiary
            hovered -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInkSecondary
        },
        durationMs = 140,
    )
    Box(
        Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .then(if (enabled) Modifier.primaryPress(onClick) else Modifier)
            .semantics { if (!enabled) disabled() }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, color = inkState.value, fontSize = 12.5.sp)
    }
}

/** 悬浮组里的图标按钮（阅读设置）：34×34，选中态常驻浅蓝底 + 主色图标。 */
@Composable
private fun ReaderPillIcon(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 140,
    )
    val tintState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.OnAccent
            hovered -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInkSecondary
        },
        durationMs = 140,
    )
    Box(
        Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .primaryPress(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tintState.value,
            modifier = Modifier.size(17.dp),
        )
    }
}

/** 悬浮组里的「AI」工具按钮：与图标按钮同高（34dp），聚合 AI 漫画翻译与超分辨率。 */
@Composable
private fun ReaderPillAiButton(
    active: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 140,
    )
    val inkState = rememberPacedColorState(
        targetValue = when {
            active -> Tokens.Color.OnAccent
            hovered -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInkSecondary
        },
        durationMs = 140,
    )
    Box(
        Modifier
            .height(34.dp)
            .widthIn(min = 34.dp)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction)
            .primaryPress(onClick)
            .semantics { contentDescription = "AI 工具" }
            .padding(horizontal = 10.dp)
            .testTag("reader-ai-btn"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "AI",
            color = inkState.value,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            maxLines = 1,
        )
    }
}

private enum class ReaderSettingsAccordion { ADVANCED, APPEARANCE, TOOLBAR }

/**
 * 阅读设置二级面板：采用白色卡片与等宽均分选项行（左侧固定宽度标签 + 右侧均分居中选项组），
 * 位于底部控制栏正上方居中弹出。
 */
@Composable
internal fun ReaderSettingsPanel(
    settings: ReaderSettings,
    onSettings: (ReaderSettings) -> Unit,
    modifier: Modifier = Modifier,
    perMangaEnabled: Boolean = false,
    onTogglePerManga: (Boolean) -> Unit = {},
    spreadShiftOdd: Boolean = false,
    onShiftSpread: (Int) -> Unit = {},
    onResetSpreadShift: () -> Unit = {},
    visual: ReaderVisualSettings = ReaderVisualSettings(),
    onVisual: (ReaderVisualSettings) -> Unit = {},
    autoNextChapter: Boolean = true,
    onAutoNextChapter: (Boolean) -> Unit = {},
    autoScrollEnabled: Boolean = false,
    onToggleAutoScroll: (Boolean) -> Unit = {},
    crop: ReaderCropSettings = ReaderCropSettings(),
    onCrop: (ReaderCropSettings) -> Unit = {},
    autoWebtoonEnabled: Boolean = false,
    onToggleAutoWebtoon: (Boolean) -> Unit = {},
    rotation: ReaderRotation = ReaderRotation.DEG_0,
    onRotation: (ReaderRotation) -> Unit = {},
    hudSettings: ReaderHudSettings = ReaderHudSettings(),
    onHudSettings: (ReaderHudSettings) -> Unit = {},
    onResetHudToolbar: () -> Unit = {},
    rightClickAction: ReaderRightClickAction = ReaderRightClickAction.MAGNIFIER,
    onRightClickAction: (ReaderRightClickAction) -> Unit = {},
    liveZoomState: ReaderLiveZoomState? = null,
    displayZoomProvider: (() -> Float)? = null,
    isLiveZoomActiveProvider: (() -> Boolean)? = null,
    onLiveZoomStart: () -> Unit = {},
    onLiveZoomChange: ((Float) -> Unit)? = null,
    onLiveZoomEnd: () -> Unit = {},
    maxPanelHeight: androidx.compose.ui.unit.Dp = 840.dp,
) {
    val shape = RoundedCornerShape(Tokens.Radius.Dialog)
    val panelScroll = rememberScrollState()
    var panelViewportTop by remember { mutableFloatStateOf(Float.NaN) }
    var panelViewportBottom by remember { mutableFloatStateOf(Float.NaN) }
    var expandedSection by remember { mutableStateOf<ReaderSettingsAccordion?>(null) }
    val normalizedHud = remember(hudSettings) { hudSettings.normalized() }

    val advancedSummary = remember(rotation, crop, autoScrollEnabled, settings.mode, settings.antiMoireMode) {
        buildList {
            if (rotation != ReaderRotation.DEG_0) add(rotation.label)
            if (crop.mode != CropMode.OFF) add(crop.mode.label)
            if (settings.mode == ReaderMode.VERTICAL && autoScrollEnabled) add("自动滚动")
            when (settings.antiMoireMode) {
                AntiMoireMode.OFF -> add("抗摩尔纹关")
                AntiMoireMode.FORCE -> add("抗摩尔纹强制")
                AntiMoireMode.AUTO -> Unit
            }
        }.ifEmpty { listOf("默认") }.joinToString(" · ")
    }
    val appearanceSummary = remember(visual) {
        buildList {
            add(visual.bgPreset.label)
            if (visual.filterPreset != ReaderFilterPreset.NONE) add(visual.filterPreset.label)
            val b = (visual.brightness * 100).roundToInt()
            if (b != 100) add("亮度 $b%")
            val c = (visual.contrast * 100).roundToInt()
            if (c != 100) add("对比度 $c%")
        }.joinToString(" · ")
    }
    val toolbarSummary = remember(normalizedHud) {
        val countText = "${normalizedHud.visibleCount()}/${ReaderToolbarButton.entries.size} 图标"
        val seekText = when {
            !normalizedHud.showSeekBar -> "进度条关"
            normalizedHud.showSeekThumbnail -> "缩略图开"
            else -> "缩略图关"
        }
        "$countText · $seekText"
    }

    Box(
        modifier
            .width(ReaderPanelWidth)
            .heightIn(max = maxPanelHeight)
            .onGloballyPositioned { coords ->
                val b = coords.boundsInWindow()
                panelViewportTop = b.top
                panelViewportBottom = b.bottom
            }
            .softDropShadow(
                elevation = 24.dp,
                cornerRadius = Tokens.Radius.Drawer,
                color = Color(0x33000000),
            )
            .clip(shape)
            .background(Tokens.Color.PanelCanvas)
            .testTag("reader-settings-panel"),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(panelScroll)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    DockIcons.Sliders,
                    null,
                    Modifier.size(Tokens.ReaderChrome.IconSize),
                    tint = Tokens.Color.ReaderInkAccent,
                )
                Spacer(Modifier.width(Tokens.Space.Sm))
                Text("阅读设置", style = Tokens.Type.Subtitle.toTextStyle(), color = Tokens.Color.ReaderInk)
                Spacer(Modifier.weight(1f))
                if (!visual.isDefaultAppearance) {
                    Text(
                        "重置外观",
                        color = Tokens.Color.ReaderInkAccent,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .primaryPress { onVisual(ReaderVisualSettings()) }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
            }

            // 分区 1：阅读与排版
            ReaderSettingsSectionCard(title = "阅读与排版") {
                ReaderSettingRow(label = "生效范围") {
                    ReaderChoice(
                        text = "全局默认",
                        selected = !perMangaEnabled,
                        modifier = Modifier.weight(1f),
                    ) { onTogglePerManga(false) }
                    ReaderChoice(
                        text = "仅对本作",
                        selected = perMangaEnabled,
                        modifier = Modifier.weight(1f),
                    ) { onTogglePerManga(true) }
                }
                Column(Modifier.fillMaxWidth()) {
                    ReaderSettingRow(label = "阅读方式") {
                        ReaderMode.entries.forEach { mode ->
                            ReaderChoice(
                                text = mode.label,
                                selected = settings.mode == mode,
                                modifier = Modifier.weight(1f),
                            ) { onSettings(settings.copy(mode = mode)) }
                        }
                    }
                    ReaderConditionalOptionMotion(visible = settings.mode != ReaderMode.VERTICAL) {
                        ReaderSettingRow(label = "翻页方向") {
                            ReaderDirection.entries.forEach { dir ->
                                ReaderChoice(
                                    text = dir.label,
                                    selected = settings.direction == dir,
                                    modifier = Modifier.weight(1f),
                                ) { onSettings(settings.copy(direction = dir)) }
                            }
                        }
                    }
                    ReaderConditionalOptionMotion(visible = settings.mode == ReaderMode.SINGLE) {
                        ReaderSettingRow(label = "分镜导览") {
                            ReaderChoice(
                                text = "关闭",
                                selected = !settings.guidedView,
                                modifier = Modifier.weight(1f),
                            ) { onSettings(settings.copy(guidedView = false)) }
                            ReaderChoice(
                                text = "开启",
                                selected = settings.guidedView,
                                modifier = Modifier.weight(1f),
                            ) { onSettings(settings.copy(guidedView = true)) }
                        }
                    }
                    ReaderConditionalOptionMotion(visible = settings.mode == ReaderMode.DOUBLE) {
                        ReaderSettingRow(label = "首页单页") {
                            ReaderChoice(
                                text = "关闭",
                                selected = !settings.coverOffset,
                                modifier = Modifier.weight(1f),
                            ) { onSettings(settings.copy(coverOffset = false)) }
                            ReaderChoice(
                                text = "开启",
                                selected = settings.coverOffset,
                                modifier = Modifier.weight(1f),
                            ) { onSettings(settings.copy(coverOffset = true)) }
                        }
                        ReaderSettingRow(label = "单页偏移") {
                            ReaderChoice(
                                text = "-1 页",
                                selected = false,
                                modifier = Modifier.weight(1f),
                            ) { onShiftSpread(-1) }
                            ReaderChoice(
                                text = "复位",
                                selected = false,
                                enabled = spreadShiftOdd,
                                modifier = Modifier.weight(1f),
                            ) { onResetSpreadShift() }
                            ReaderChoice(
                                text = "+1 页",
                                selected = false,
                                modifier = Modifier.weight(1f),
                            ) { onShiftSpread(+1) }
                        }
                        ReaderStyleDSlider(
                            label = "中缝间距",
                            valueText = "${settings.doublePageGapDp} dp",
                            isDefaultValue = settings.doublePageGapDp == ReaderSettings.DEFAULT_DOUBLE_PAGE_GAP_DP,
                            value = settings.doublePageGapDp.toFloat(),
                            valueRange = ReaderSettings.DOUBLE_PAGE_GAP_MIN_DP.toFloat()..ReaderSettings.DOUBLE_PAGE_GAP_MAX_DP.toFloat(),
                            leftTick = "0 dp（无缝贴合）",
                            centerTick = "25 dp",
                            rightTick = "50 dp",
                            onReset = {
                                onSettings(settings.copy(doublePageGapDp = ReaderSettings.DEFAULT_DOUBLE_PAGE_GAP_DP))
                            },
                            onValueChange = { v ->
                                onSettings(
                                    settings.copy(
                                        doublePageGapDp = ReaderSettings.normalizeDoublePageGap(v.roundToInt()),
                                    ),
                                )
                            },
                        )
                    }
                }
                val guidedZoomActive = settings.mode == ReaderMode.SINGLE && settings.guidedView
                ReaderZoomSliderSection(
                    guidedZoomActive = guidedZoomActive,
                    settingsZoom = settings.zoom,
                    liveZoomState = liveZoomState,
                    displayZoomProvider = displayZoomProvider,
                    isLiveZoomActiveProvider = isLiveZoomActiveProvider,
                    onReset = {
                        if (displayZoomProvider != null) {
                            onLiveZoomChange?.invoke(1.0f)
                        } else {
                            liveZoomState?.resetTo(1.0f) ?: onLiveZoomEnd()
                        }
                        onSettings(settings.copy(zoom = 1.0f))
                    },
                    onDragStart = onLiveZoomStart,
                    onValueChange = { v ->
                        val snapped = ((v * 100f).roundToInt() / 100f)
                            .coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
                        if (onLiveZoomChange != null) {
                            onLiveZoomChange(snapped)
                        } else {
                            onSettings(settings.copy(zoom = snapped))
                        }
                    },
                    onDragEnd = onLiveZoomEnd,
                )
                Column(Modifier.fillMaxWidth()) {
                    ReaderSettingRow(label = "右键手势") {
                        ReaderRightClickAction.entries.forEach { action ->
                            ReaderChoice(
                                text = action.label,
                                selected = rightClickAction == action,
                                modifier = Modifier.weight(1f),
                            ) { onRightClickAction(action) }
                        }
                    }
                    ReaderConditionalOptionMotion(
                        visible = rightClickAction == ReaderRightClickAction.DRAG_ZOOM,
                        topGap = 8.dp,
                    ) {
                        Text(
                            text = "按住右键上移放大、下移缩小，以按下右键时的位置作为缩放锚点",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }

            // 分区 2：画面（默认折叠，手风琴互斥展开）
            ReaderCollapsibleSectionCard(
                title = "画面",
                summary = advancedSummary,
                expanded = expandedSection == ReaderSettingsAccordion.ADVANCED,
                onToggle = {
                    expandedSection = if (expandedSection == ReaderSettingsAccordion.ADVANCED) null else ReaderSettingsAccordion.ADVANCED
                },
                panelScroll = panelScroll,
                viewportTopPx = { panelViewportTop },
                viewportBottomPx = { panelViewportBottom },
                testTag = "reader-section-advanced",
            ) {
                Column(Modifier.fillMaxWidth()) {
                    ReaderSettingRow(label = "画面旋转") {
                        ReaderChoice(
                            text = "↺ -90°",
                            selected = false,
                            modifier = Modifier.weight(1f),
                        ) { onRotation(rotation.rotateCounterClockwise()) }
                        ReaderChoice(
                            text = if (rotation == ReaderRotation.DEG_0) "0°" else "${rotation.label} 复位",
                            selected = rotation != ReaderRotation.DEG_0,
                            modifier = Modifier.weight(1f),
                        ) { onRotation(ReaderRotation.DEG_0) }
                        ReaderChoice(
                            text = "↻ +90°",
                            selected = false,
                            modifier = Modifier.weight(1f),
                        ) { onRotation(rotation.rotateClockwise()) }
                    }
                    ReaderConditionalOptionMotion(visible = settings.mode == ReaderMode.VERTICAL) {
                        ReaderSettingRow(label = "条漫衔接") {
                            ReaderChoice(
                                text = "关闭",
                                selected = !autoNextChapter,
                                modifier = Modifier.weight(1f),
                            ) { onAutoNextChapter(false) }
                            ReaderChoice(
                                text = "开启",
                                selected = autoNextChapter,
                                modifier = Modifier.weight(1f),
                            ) { onAutoNextChapter(true) }
                        }
                        ReaderSettingRow(label = "自动滚动") {
                            ReaderChoice(
                                text = "关闭",
                                selected = !autoScrollEnabled,
                                modifier = Modifier.weight(1f),
                            ) { onToggleAutoScroll(false) }
                            ReaderChoice(
                                text = "开启",
                                selected = autoScrollEnabled,
                                modifier = Modifier.weight(1f),
                            ) { onToggleAutoScroll(true) }
                        }
                    }
                }
                ReaderSettingRow(
                    label = "网点抗摩尔纹",
                    helpTooltip = "开启：原图阅读时生效；开启 AI 超分（高清）时自动让位，避免重复滤波。\n强制：原图与 AI 超分/高清渲染时均强制生效，适合高密网点漫画。",
                ) {
                    AntiMoireMode.entries.forEach { mode ->
                        ReaderChoice(
                            text = mode.label,
                            selected = settings.antiMoireMode == mode,
                            modifier = Modifier.weight(1f),
                        ) { onSettings(settings.copy(antiMoireMode = mode)) }
                    }
                }
                ReaderSettingRow(label = "条漫识别") {
                    ReaderChoice(
                        text = "关闭",
                        selected = !autoWebtoonEnabled,
                        modifier = Modifier.weight(1f),
                    ) { onToggleAutoWebtoon(false) }
                    ReaderChoice(
                        text = "开启",
                        selected = autoWebtoonEnabled,
                        modifier = Modifier.weight(1f),
                    ) { onToggleAutoWebtoon(true) }
                }
                Column(Modifier.fillMaxWidth()) {
                    ReaderSettingRow(label = "切白边") {
                        CropMode.entries.forEach { mode ->
                            ReaderChoice(
                                text = mode.label,
                                selected = crop.mode == mode,
                                modifier = Modifier.weight(1f),
                            ) {
                                val allZero = crop.manualTopPercent == 0 &&
                                    crop.manualBottomPercent == 0 &&
                                    crop.manualLeftPercent == 0 &&
                                    crop.manualRightPercent == 0
                                val next = if (mode == CropMode.MANUAL && allZero) {
                                    crop.copy(
                                        mode = mode,
                                        manualTopPercent = 5,
                                        manualBottomPercent = 5,
                                        manualLeftPercent = 5,
                                        manualRightPercent = 5,
                                    )
                                } else {
                                    crop.copy(mode = mode)
                                }
                                onCrop(next.normalized())
                            }
                        }
                    }
                    ReaderConditionalOptionMotion(visible = crop.mode == CropMode.MANUAL) {
                        ReaderSettingRow(label = "联动锁定") {
                            ReaderChoice(
                                text = if (crop.lockVertical) "锁上下" else "自由上下",
                                selected = crop.lockVertical,
                                modifier = Modifier.weight(1f),
                            ) {
                                val nextLock = !crop.lockVertical
                                onCrop(
                                    crop.copy(
                                        lockVertical = nextLock,
                                        manualBottomPercent = if (nextLock) crop.manualTopPercent else crop.manualBottomPercent,
                                    ).normalized()
                                )
                            }
                            ReaderChoice(
                                text = if (crop.lockHorizontal) "锁左右" else "自由左右",
                                selected = crop.lockHorizontal,
                                modifier = Modifier.weight(1f),
                            ) {
                                val nextLock = !crop.lockHorizontal
                                onCrop(
                                    crop.copy(
                                        lockHorizontal = nextLock,
                                        manualRightPercent = if (nextLock) crop.manualLeftPercent else crop.manualRightPercent,
                                    ).normalized()
                                )
                            }
                        }
                        if (crop.lockVertical) {
                            ReaderCropPercentRow(
                                label = "上下边距",
                                value = crop.manualTopPercent,
                                onChange = { next ->
                                    onCrop(crop.copy(manualTopPercent = next, manualBottomPercent = next))
                                },
                            )
                        } else {
                            ReaderCropPercentRow(
                                label = "上边距",
                                value = crop.manualTopPercent,
                                onChange = { next -> onCrop(crop.copy(manualTopPercent = next)) },
                            )
                            ReaderCropPercentRow(
                                label = "下边距",
                                value = crop.manualBottomPercent,
                                onChange = { next -> onCrop(crop.copy(manualBottomPercent = next)) },
                            )
                        }
                        if (crop.lockHorizontal) {
                            ReaderCropPercentRow(
                                label = "左右边距",
                                value = crop.manualLeftPercent,
                                onChange = { next ->
                                    onCrop(crop.copy(manualLeftPercent = next, manualRightPercent = next))
                                },
                            )
                        } else {
                            ReaderCropPercentRow(
                                label = "左边距",
                                value = crop.manualLeftPercent,
                                onChange = { next -> onCrop(crop.copy(manualLeftPercent = next)) },
                            )
                            ReaderCropPercentRow(
                                label = "右边距",
                                value = crop.manualRightPercent,
                                onChange = { next -> onCrop(crop.copy(manualRightPercent = next)) },
                            )
                        }
                    }
                }
            }

            // 分区 3：外观（默认折叠，手风琴互斥展开）
            ReaderCollapsibleSectionCard(
                title = "外观",
                summary = appearanceSummary,
                expanded = expandedSection == ReaderSettingsAccordion.APPEARANCE,
                onToggle = {
                    expandedSection = if (expandedSection == ReaderSettingsAccordion.APPEARANCE) null else ReaderSettingsAccordion.APPEARANCE
                },
                panelScroll = panelScroll,
                viewportTopPx = { panelViewportTop },
                viewportBottomPx = { panelViewportBottom },
                testTag = "reader-section-appearance",
            ) {
                ReaderSettingRow(label = "阅读底色") {
                    ReaderBgPreset.entries.forEach { bg ->
                        ReaderChoice(
                            text = bg.label,
                            selected = visual.bgPreset == bg,
                            modifier = Modifier.weight(1f),
                        ) { onVisual(visual.copy(bgPreset = bg)) }
                    }
                }
                ReaderSettingRow(label = "画面滤镜") {
                    ReaderFilterPreset.entries.forEach { preset ->
                        ReaderChoice(
                            text = preset.label,
                            selected = visual.filterPreset == preset,
                            modifier = Modifier.weight(1f),
                        ) { onVisual(visual.copy(filterPreset = preset)) }
                    }
                }
                ReaderSettingRow(label = "亮度") {
                    ReaderChoice(
                        text = "−",
                        selected = false,
                        enabled = visual.brightness > ReaderVisualSettings.BRIGHTNESS_MIN + 0.005f,
                        modifier = Modifier.weight(1f),
                    ) {
                        val next = (visual.brightness - ReaderVisualSettings.STEP)
                            .coerceIn(ReaderVisualSettings.BRIGHTNESS_MIN, ReaderVisualSettings.BRIGHTNESS_MAX)
                        onVisual(visual.copy(brightness = next))
                    }
                    Box(Modifier.weight(1f).height(ReaderChipHeight), contentAlignment = Alignment.Center) {
                        Text(
                            "${(visual.brightness * 100).roundToInt()}%",
                            color = Tokens.Color.ReaderInk,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                        )
                    }
                    ReaderChoice(
                        text = "+",
                        selected = false,
                        enabled = visual.brightness < ReaderVisualSettings.BRIGHTNESS_MAX - 0.005f,
                        modifier = Modifier.weight(1f),
                    ) {
                        val next = (visual.brightness + ReaderVisualSettings.STEP)
                            .coerceIn(ReaderVisualSettings.BRIGHTNESS_MIN, ReaderVisualSettings.BRIGHTNESS_MAX)
                        onVisual(visual.copy(brightness = next))
                    }
                }
                ReaderSettingRow(label = "对比度") {
                    ReaderChoice(
                        text = "−",
                        selected = false,
                        enabled = visual.contrast > ReaderVisualSettings.CONTRAST_MIN + 0.005f,
                        modifier = Modifier.weight(1f),
                    ) {
                        val next = (visual.contrast - ReaderVisualSettings.STEP)
                            .coerceIn(ReaderVisualSettings.CONTRAST_MIN, ReaderVisualSettings.CONTRAST_MAX)
                        onVisual(visual.copy(contrast = next))
                    }
                    Box(Modifier.weight(1f).height(ReaderChipHeight), contentAlignment = Alignment.Center) {
                        Text(
                            "${(visual.contrast * 100).roundToInt()}%",
                            color = Tokens.Color.ReaderInk,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center,
                        )
                    }
                    ReaderChoice(
                        text = "+",
                        selected = false,
                        enabled = visual.contrast < ReaderVisualSettings.CONTRAST_MAX - 0.005f,
                        modifier = Modifier.weight(1f),
                    ) {
                        val next = (visual.contrast + ReaderVisualSettings.STEP)
                            .coerceIn(ReaderVisualSettings.CONTRAST_MIN, ReaderVisualSettings.CONTRAST_MAX)
                        onVisual(visual.copy(contrast = next))
                    }
                }
            }

            // 分区 4：工具栏与界面（默认折叠，手风琴互斥展开）
            ReaderCollapsibleSectionCard(
                title = "工具栏与界面",
                summary = toolbarSummary,
                expanded = expandedSection == ReaderSettingsAccordion.TOOLBAR,
                onToggle = {
                    expandedSection = if (expandedSection == ReaderSettingsAccordion.TOOLBAR) null else ReaderSettingsAccordion.TOOLBAR
                },
                panelScroll = panelScroll,
                viewportTopPx = { panelViewportTop },
                viewportBottomPx = { panelViewportBottom },
                testTag = "reader-section-toolbar",
            ) {
                Column(Modifier.fillMaxWidth()) {
                    ReaderSettingRow(label = "底部进度条") {
                        ReaderChoice(
                            text = "开启",
                            selected = normalizedHud.showSeekBar,
                            modifier = Modifier.weight(1f),
                        ) { onHudSettings(normalizedHud.copy(showSeekBar = true)) }
                        ReaderChoice(
                            text = "关闭",
                            selected = !normalizedHud.showSeekBar,
                            modifier = Modifier.weight(1f),
                        ) { onHudSettings(normalizedHud.copy(showSeekBar = false)) }
                    }
                    ReaderConditionalOptionMotion(visible = normalizedHud.showSeekBar) {
                        ReaderSettingRow(label = "进度缩略图") {
                            ReaderChoice(
                                text = "开启",
                                selected = normalizedHud.showSeekThumbnail,
                                modifier = Modifier.weight(1f),
                            ) { onHudSettings(normalizedHud.copy(showSeekThumbnail = true)) }
                            ReaderChoice(
                                text = "关闭",
                                selected = !normalizedHud.showSeekThumbnail,
                                modifier = Modifier.weight(1f),
                            ) { onHudSettings(normalizedHud.copy(showSeekThumbnail = false)) }
                        }
                    }
                }
                ReaderToolbarCustomizer(
                    hudSettings = normalizedHud,
                    onHudSettings = onHudSettings,
                    onReset = onResetHudToolbar,
                )
            }
        }
        // CONSTRAINT: matchParentSize + maxValue > 0 时渲染滚动条，避免 fillMaxHeight() 把面板强行撑高到 620dp 上限。
        if (panelScroll.maxValue > 0) {
            Box(Modifier.matchParentSize()) {
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(panelScroll),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .padding(vertical = 8.dp, horizontal = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun ReaderSettingsSectionCard(
    title: String,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val cardShape = RoundedCornerShape(Tokens.Radius.PanelCard)
    Column(
        Modifier
            .fillMaxWidth()
            .then(
                if (Tokens.Color.IsDark) {
                    Modifier
                } else {
                    Modifier.softDropShadow(
                        elevation = 2.dp,
                        cornerRadius = Tokens.Radius.PanelCard,
                        color = Color(0x10000000),
                    )
                },
            )
            .clip(cardShape)
            .background(Tokens.Color.PanelCard)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        Text(
            text = title,
            color = Tokens.Color.ReaderInkSecondary,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 4.dp),
        )
        content()
    }
}

@Composable
private fun ReaderZoomSliderSection(
    guidedZoomActive: Boolean,
    settingsZoom: Float,
    liveZoomState: ReaderLiveZoomState?,
    displayZoomProvider: (() -> Float)? = null,
    isLiveZoomActiveProvider: (() -> Boolean)? = null,
    onReset: () -> Unit,
    onDragStart: () -> Unit,
    onValueChange: (Float) -> Unit,
    onDragEnd: () -> Unit,
) {
    // CONSTRAINT: 仅在滑块局部订阅 liveZoomState.liveZoom 或 displayZoomProvider，避免拖动无极缩放时触发外层设置面板与阅读器画布重组。
    val displayZoom = when {
        guidedZoomActive -> settingsZoom
        displayZoomProvider != null && (isLiveZoomActiveProvider?.invoke() ?: true) -> displayZoomProvider()
        liveZoomState != null && liveZoomState.isLiveZoomActive -> liveZoomState.liveZoom
        else -> settingsZoom
    }
    ReaderStyleDSlider(
        label = if (guidedZoomActive) "缩放（分镜倍率）" else "缩放",
        valueText = if (guidedZoomActive) {
            "×${(displayZoom * 100).roundToInt()}%"
        } else {
            "${(displayZoom * 100).roundToInt()}%"
        },
        isDefaultValue = abs(displayZoom - 1.0f) < 0.005f,
        value = displayZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX),
        valueRange = ReaderSettings.ZOOM_MIN..ReaderSettings.ZOOM_MAX,
        leftTick = "40%",
        centerTick = "320%",
        rightTick = "600%",
        onReset = onReset,
        onValueChange = onValueChange,
        onDragStart = onDragStart,
        onDragEnd = onDragEnd,
    )
}

@Composable
private fun ReaderStyleDSlider(
    label: String,
    valueText: String,
    isDefaultValue: Boolean,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    leftTick: String,
    centerTick: String,
    rightTick: String,
    onReset: () -> Unit,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    onDragStart: (() -> Unit)? = null,
    onDragEnd: (() -> Unit)? = null,
) {
    val reduced = LocalReduceMotion.current
    val valueInteraction = remember { MutableInteractionSource() }
    val valueHovered by valueInteraction.collectIsHoveredAsState()
    val valueBgState = rememberPacedColorState(
        targetValue = if (valueHovered) Tokens.Color.ReaderSurfaceHover else Tokens.Color.ReaderSurfaceHover.copy(alpha = 0f),
        durationMs = 120,
        reduced = reduced,
    )
    val inactiveTrackColor = if (Tokens.Color.IsDark) Color(0x24FFFFFF) else Color(0x1A000000)
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentRange by rememberUpdatedState(valueRange)
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                color = Tokens.Color.ReaderInkSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = valueText,
                color = if (isDefaultValue) Tokens.Color.ReaderInkSecondary else Tokens.Color.ReaderInk,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .drawBehind { drawRect(valueBgState.value) }
                    .hoverable(valueInteraction)
                    .clickable(
                        interactionSource = valueInteraction,
                        indication = null,
                        onClick = onReset,
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
        }
        BoxWithConstraints(
            Modifier
                .fillMaxWidth()
                .height(18.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val thumbSize = 15.dp
            val trackHeight = 5.dp
            val density = LocalDensity.current
            val totalWidthPx = with(density) { maxWidth.toPx() }
            val thumbRadiusPx = with(density) { (thumbSize / 2).toPx() }
            val usableDp = (maxWidth - thumbSize).coerceAtLeast(0.dp)
            val thumbOffsetDp = usableDp * fraction

            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(totalWidthPx, thumbRadiusPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            fun emitAt(x: Float) {
                                val usable = (totalWidthPx - thumbRadiusPx * 2f).coerceAtLeast(1f)
                                val f = ((x - thumbRadiusPx) / usable).coerceIn(0f, 1f)
                                val r = currentRange
                                currentOnChange(r.start + f * (r.endInclusive - r.start))
                            }
                            currentOnDragStart?.invoke()
                            try {
                                emitAt(down.position.x)
                                down.consume()
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: event.changes.firstOrNull()
                                        ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        break
                                    }
                                    emitAt(change.position.x)
                                    change.consume()
                                }
                            } finally {
                                currentOnDragEnd?.invoke()
                            }
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(trackHeight)
                        .clip(RoundedCornerShape(999.dp))
                        .background(inactiveTrackColor),
                ) {
                    Box(
                        Modifier
                            .width(thumbOffsetDp + thumbSize / 2)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(999.dp))
                            .background(Tokens.Color.Indicator),
                    )
                }
                Box(
                    Modifier
                        .offset(x = thumbOffsetDp)
                        .size(thumbSize)
                        .softCircleShadow(
                            elevation = 3.dp,
                            color = Color(0x38000000),
                        )
                        .clip(CircleShape)
                        .background(Tokens.Color.Indicator),
                )
            }
        }
        Box(Modifier.fillMaxWidth()) {
            Text(
                text = leftTick,
                color = Tokens.Color.ReaderInkTertiary,
                fontSize = 10.5.sp,
                modifier = Modifier.align(Alignment.CenterStart),
            )
            Text(
                text = centerTick,
                color = Tokens.Color.ReaderInkTertiary,
                fontSize = 10.5.sp,
                modifier = Modifier.align(Alignment.Center),
            )
            Text(
                text = rightTick,
                color = Tokens.Color.ReaderInkTertiary,
                fontSize = 10.5.sp,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

private const val READER_SECTION_EXPAND_MS = Tokens.Motion.ExpandEnterMs
private const val READER_SECTION_COLLAPSE_MS = Tokens.Motion.ExpandExitMs
private const val READER_SECTION_CHEVRON_MS = Tokens.Motion.ChevronMs
private val READER_SECTION_EASING: Easing = Tokens.Motion.SectionEasing

/** 条件选项显隐过渡：把间距放在 AnimatedVisibility 内部，隐藏态保持 0 像素额外空隙。 */
@Composable
private fun ReaderConditionalOptionMotion(
    visible: Boolean,
    topGap: androidx.compose.ui.unit.Dp = 13.dp,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val reduced = LocalReduceMotion.current
    AnimatedVisibility(
        visible = visible,
        enter = if (reduced) {
            fadeIn(tween(80))
        } else {
            expandVertically(tween(300, easing = READER_SECTION_EASING)) +
                fadeIn(tween(260, delayMillis = 30, easing = READER_SECTION_EASING))
        },
        exit = if (reduced) {
            fadeOut(tween(60))
        } else {
            shrinkVertically(tween(240, easing = READER_SECTION_EASING)) +
                fadeOut(tween(150, easing = Tokens.Motion.FluidEasing))
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = topGap),
            verticalArrangement = Arrangement.spacedBy(13.dp),
            content = content,
        )
    }
}

@Composable
private fun ReaderCollapsibleSectionCard(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    panelScroll: ScrollState,
    viewportTopPx: () -> Float,
    viewportBottomPx: () -> Float,
    testTag: String,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val cardShape = RoundedCornerShape(Tokens.Radius.PanelCard)
    val headerInteraction = remember { MutableInteractionSource() }
    val headerHovered by headerInteraction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val density = LocalDensity.current
    val bottomMarginPx = with(density) { 16.dp.toPx() }
    val topMarginPx = with(density) { 12.dp.toPx() }
    var cardTopInWindow by remember { mutableFloatStateOf(Float.NaN) }
    var cardBottomInWindow by remember { mutableFloatStateOf(Float.NaN) }
    val latestViewportTop by rememberUpdatedState(viewportTopPx)
    val latestViewportBottom by rememberUpdatedState(viewportBottomPx)
    // CONSTRAINT: 小屏窗口触顶跟滚时使用帧率无关指数阻尼追赶，消除不同刷新率手感差异与末帧残差硬跳。
    LaunchedEffect(expanded, reduced) {
        if (!expanded) return@LaunchedEffect
        val followWindowNanos = (if (reduced) 120L else READER_SECTION_EXPAND_MS + 140L) * 1_000_000L
        var startNanos = 0L
        var lastNanos = 0L
        while (true) {
            val now = withFrameNanos { it }
            if (startNanos == 0L) startNanos = now
            val dt = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1_000_000_000f).coerceIn(0.004f, 0.064f)
            lastNanos = now
            if (panelScroll.isScrollInProgress) break
            val done = now - startNanos >= followWindowNanos
            val vpTop = latestViewportTop()
            val vpBottom = latestViewportBottom()
            if (vpTop.isFinite() && vpBottom.isFinite() && cardTopInWindow.isFinite() && cardBottomInWindow.isFinite()) {
                val overflow = cardBottomInWindow - (vpBottom - bottomMarginPx)
                val maxPush = (cardTopInWindow - (vpTop + topMarginPx)).coerceAtLeast(0f)
                val step = minOf(overflow, maxPush)
                if (step > 0.5f) {
                    val alpha = (1.0 - kotlin.math.exp((-dt / 0.055f).toDouble())).toFloat()
                    val applied = if (step <= 1.5f) step else step * alpha
                    panelScroll.dispatchRawDelta(applied)
                }
            }
            if (done) break
        }
    }
    val headerBgState = rememberPacedColorState(
        targetValue = if (headerHovered) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard) else Tokens.Color.PanelCard,
        durationMs = 140,
        reduced = reduced,
    )
    val chevronRotationState = rememberPacedFloatState(
        targetValue = if (expanded) 180f else 0f,
        durationMs = READER_SECTION_CHEVRON_MS,
        easing = READER_SECTION_EASING,
        reduced = reduced,
    )
    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                val b = coords.boundsInWindow()
                cardTopInWindow = b.top
                cardBottomInWindow = b.bottom
            }
            .then(
                if (Tokens.Color.IsDark) {
                    Modifier
                } else {
                    Modifier.softDropShadow(
                        elevation = 2.dp,
                        cornerRadius = Tokens.Radius.PanelCard,
                        color = Color(0x10000000),
                    )
                },
            )
            .clip(cardShape)
            .background(Tokens.Color.PanelCard),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .drawBehind { drawRect(headerBgState.value) }
                .hoverable(headerInteraction)
                .primaryPress(onToggle)
                .testTag(testTag)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = Tokens.Color.ReaderInk,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = summary,
                color = Tokens.Color.ReaderInkTertiary,
                fontSize = 11.5.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.End,
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = DockIcons.ChevronDown,
                contentDescription = if (expanded) "收起$title" else "展开$title",
                tint = Tokens.Color.ReaderInkTertiary,
                modifier = Modifier.size(14.dp).graphicsLayer { rotationZ = chevronRotationState.value },
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (reduced) {
                fadeIn(tween(80))
            } else {
                expandVertically(tween(READER_SECTION_EXPAND_MS, easing = READER_SECTION_EASING)) +
                    fadeIn(tween(340, delayMillis = 40, easing = READER_SECTION_EASING))
            },
            exit = if (reduced) {
                fadeOut(tween(60))
            } else {
                shrinkVertically(tween(READER_SECTION_COLLAPSE_MS, easing = READER_SECTION_EASING)) +
                    fadeOut(tween(180, easing = Tokens.Motion.FluidEasing))
            },
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(13.dp),
            ) {
                HorizontalDivider(color = Tokens.Color.ReaderSurfaceBorder)
                content()
            }
        }
    }
}

@Composable
internal fun ReaderToolbarCustomizer(
    hudSettings: ReaderHudSettings,
    onHudSettings: (ReaderHudSettings) -> Unit,
    onReset: () -> Unit,
) {
    val latestHud by androidx.compose.runtime.rememberUpdatedState(hudSettings)
    val latestOnHud by androidx.compose.runtime.rememberUpdatedState(onHudSettings)
    var pinnedHint by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pinnedHint) {
        if (pinnedHint != null) {
            kotlinx.coroutines.delay(2_200L)
            pinnedHint = null
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "底部菜单栏按钮",
                color = Tokens.Color.ReaderInkSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = "点击显隐 · 拖动排序",
                color = Tokens.Color.ReaderInkTertiary,
                fontSize = 11.sp,
            )
            Spacer(Modifier.weight(1f))
            if (!hudSettings.isDefaultToolbar()) {
                Text(
                    text = "恢复默认",
                    color = Tokens.Color.ReaderInkAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .primaryPress(onReset)
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
        }

        val trayShape = RoundedCornerShape(12.dp)
        val density = LocalDensity.current
        val touchSlop = LocalViewConfiguration.current.touchSlop
        val slotGapDp = 6.dp
        val slotGapPx = with(density) { slotGapDp.toPx() }
        var rowSize by remember { mutableStateOf(IntSize.Zero) }
        var draggedButton by remember { mutableStateOf<ReaderToolbarButton?>(null) }
        var dragOffsetX by remember { mutableStateOf(0f) }

        Box(
            Modifier
                .fillMaxWidth()
                .softDropShadow(
                    elevation = 4.dp,
                    cornerRadius = 12.dp,
                    color = Color(0x16000000),
                )
                .clip(trayShape)
                .background(Tokens.Color.PanelCanvas)
                .padding(6.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { rowSize = it }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var workingSettings = latestHud
                            val count = workingSettings.buttonOrder.size.coerceAtLeast(1)
                            val width = rowSize.width.toFloat().coerceAtLeast(1f)
                            val totalGap = slotGapPx * (count - 1).coerceAtLeast(0)
                            val slotW = ((width - totalGap) / count).coerceAtLeast(1f)
                            val stride = slotW + slotGapPx
                            val startIdx = (down.position.x / stride).toInt().coerceIn(0, count - 1)
                            val targetBtn = workingSettings.buttonOrder.getOrNull(startIdx) ?: return@awaitEachGesture

                            var dragging = false
                            var cancelledTap = false
                            var anchorX = down.position.x

                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                                        ?: break
                                    if (!change.pressed) {
                                        if (!dragging && !cancelledTap && !change.isConsumed) {
                                            if (targetBtn.removable) {
                                                latestOnHud(latestHud.toggleButton(targetBtn))
                                            } else {
                                                pinnedHint = "${targetBtn.label}为常驻按钮，可左右拖动调整位置"
                                            }
                                        }
                                        break
                                    }
                                    val dyFromDown = abs(change.position.y - down.position.y)
                                    val movedX = abs(change.position.x - down.position.x)
                                    val outOfBounds = change.position.x !in 0f..rowSize.width.toFloat() ||
                                        change.position.y !in 0f..rowSize.height.toFloat()

                                    if (!dragging) {
                                        if (change.isConsumed || dyFromDown > touchSlop || outOfBounds) {
                                            cancelledTap = true
                                        }
                                        if (!cancelledTap && movedX > touchSlop && movedX >= dyFromDown * 0.75f) {
                                            dragging = true
                                            draggedButton = targetBtn
                                        }
                                    }
                                    if (dragging) {
                                        change.consume()
                                        var curOrder = workingSettings.buttonOrder
                                        var curIdx = curOrder.indexOf(targetBtn)
                                        if (curIdx >= 0) {
                                            var delta = change.position.x - anchorX
                                            val threshold = stride * 0.52f
                                            var moved = false
                                            while (delta > threshold && curIdx < curOrder.lastIndex) {
                                                workingSettings = workingSettings.moveButton(curIdx, curIdx + 1)
                                                curOrder = workingSettings.buttonOrder
                                                curIdx += 1
                                                anchorX += stride
                                                delta -= stride
                                                moved = true
                                            }
                                            while (delta < -threshold && curIdx > 0) {
                                                workingSettings = workingSettings.moveButton(curIdx, curIdx - 1)
                                                curOrder = workingSettings.buttonOrder
                                                curIdx -= 1
                                                anchorX -= stride
                                                delta += stride
                                                moved = true
                                            }
                                            if (moved) {
                                                latestOnHud(workingSettings)
                                            }
                                            val maxLeft = -curIdx * stride
                                            val maxRight = (curOrder.lastIndex - curIdx) * stride
                                            dragOffsetX = delta.coerceIn(maxLeft, maxRight)
                                        }
                                    }
                                }
                            } finally {
                                draggedButton = null
                                dragOffsetX = 0f
                            }
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(slotGapDp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                hudSettings.buttonOrder.forEach { button ->
                    val enabled = hudSettings.isVisible(button)
                    val isDragging = draggedButton == button
                    ReaderToolbarPreviewTile(
                        button = button,
                        enabled = enabled,
                        dragging = isDragging,
                        dragOffsetX = if (isDragging) dragOffsetX else 0f,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        if (pinnedHint != null) {
            Text(
                text = pinnedHint.orEmpty(),
                color = Tokens.Color.ReaderInkAccent,
                fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

@Composable
private fun ReaderToolbarPreviewTile(
    button: ReaderToolbarButton,
    enabled: Boolean,
    dragging: Boolean,
    dragOffsetX: Float,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val tileShape = RoundedCornerShape(Tokens.Radius.Control)
    val reduced = LocalReduceMotion.current
    val scaleState = rememberPacedFloatState(
        targetValue = if (dragging) 1.06f else 1f,
        durationMs = 120,
        reduced = reduced,
    )
    val bgState = rememberPacedColorState(
        targetValue = when {
            dragging -> Tokens.Color.ReaderSurface
            enabled -> Tokens.Color.PanelCard
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgSunken)
            else -> Tokens.Color.BgSunken
        },
        durationMs = 130,
        reduced = reduced,
    )
    val borderColor = when {
        dragging -> Tokens.Color.Indicator
        enabled -> Tokens.Color.ReaderSurfaceBorder
        else -> Tokens.Color.ReaderSurfaceBorder.copy(alpha = 0.6f)
    }
    val inkColor = when {
        enabled -> Tokens.Color.ReaderInk
        else -> Tokens.Color.ReaderInkTertiary
    }

    Box(
        modifier
            .zIndex(if (dragging) 10f else 0f)
            .graphicsLayer {
                val s = scaleState.value
                translationX = dragOffsetX
                scaleX = s
                scaleY = s
            }
            .then(
                if (dragging) {
                    Modifier.softDropShadow(8.dp, 10.dp)
                } else {
                    Modifier
                }
            )
            .height(54.dp)
            .clip(tileShape)
            .drawBehind { drawRect(bgState.value) }
            .border(1.dp, borderColor, tileShape)
            .hoverable(interaction)
            .testTag("toolbar-tile-${button.id}"),
        contentAlignment = Alignment.Center,
    ) {
        if (!button.removable) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(4.dp)
                    .clip(CircleShape)
                    .background(Tokens.Color.Indicator),
            )
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (button == ReaderToolbarButton.AI) {
                Text(
                    text = "AI",
                    color = inkColor.copy(alpha = if (enabled) 1f else 0.55f),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                )
            } else {
                val icon = when (button) {
                    ReaderToolbarButton.TOC -> DockIcons.Toc
                    ReaderToolbarButton.BOOKMARK -> DockIcons.Bookmark
                    ReaderToolbarButton.SCREENSHOT -> DockIcons.Camera
                    ReaderToolbarButton.AUTO_SCROLL -> DockIcons.Play
                    ReaderToolbarButton.AI -> DockIcons.Sparkle
                }
                Icon(
                    imageVector = icon,
                    contentDescription = button.label,
                    tint = inkColor,
                    modifier = Modifier
                        .size(17.dp)
                        .alpha(if (enabled) 1f else 0.5f),
                )
            }
            Text(
                text = button.label,
                color = inkColor.copy(alpha = if (enabled) 1f else 0.7f),
                fontSize = 10.5.sp,
                fontWeight = if (enabled) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
internal fun ReaderAutoScrollBar(
    paused: Boolean,
    speedPx: Float,
    onTogglePause: () -> Unit,
    onSpeedDelta: (Float) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Tokens.Radius.Capsule)
    Row(
        modifier
            .softDropShadow(
                elevation = Tokens.Elevation.Overlay,
                cornerRadius = Tokens.Radius.Capsule,
                color = Color(0x44000000),
            )
            .clip(shape)
            .background(Tokens.Color.ReaderSurface)
            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ReaderPillText(
            text = if (paused) "继续 (空格)" else "暂停 (空格)",
            enabled = true,
            onClick = onTogglePause,
        )
        ReaderPillText(
            text = "−",
            enabled = speedPx > ReaderScrollController.AUTO_SCROLL_MIN_PX,
            onClick = { onSpeedDelta(-ReaderScrollController.AUTO_SCROLL_STEP_PX) },
        )
        Text(
            "${speedPx.roundToInt()} px/s",
            color = Tokens.Color.ReaderInk,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
        ReaderPillText(
            text = "+",
            enabled = speedPx < ReaderScrollController.AUTO_SCROLL_MAX_PX,
            onClick = { onSpeedDelta(+ReaderScrollController.AUTO_SCROLL_STEP_PX) },
        )
        ReaderPillText(text = "关闭", enabled = true, onClick = onStop)
    }
}

/**
 * 设置面板的一行：上方小标签 + 下方**无灰底轨道**的选项组。
 *
 * 旧版每组套一层 `BgSunken` 圆角灰框，框里再放白/灰胶囊，视觉上「框套框」；
 * 现在去掉轨道，选项直接落在白卡上，靠间距和选中色分层。
 * 选项组仍然 `weight(1f)` 等分，三行的左右边缘严格对齐。
 */
@Composable
private fun ReaderCropPercentRow(
    label: String,
    value: Int,
    onChange: (Int) -> Unit,
) {
    ReaderSettingRow(label = label) {
        ReaderChoice(
            text = "−",
            selected = false,
            enabled = value > ReaderCropSettings.MANUAL_MIN,
            modifier = Modifier.weight(1f),
        ) {
            onChange((value - ReaderCropSettings.MANUAL_STEP).coerceIn(ReaderCropSettings.MANUAL_MIN, ReaderCropSettings.MANUAL_MAX))
        }
        Box(Modifier.weight(1f).height(ReaderChipHeight), contentAlignment = Alignment.Center) {
            Text(
                "$value%",
                color = Tokens.Color.ReaderInk,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            )
        }
        ReaderChoice(
            text = "+",
            selected = false,
            enabled = value < ReaderCropSettings.MANUAL_MAX,
            modifier = Modifier.weight(1f),
        ) {
            onChange((value + ReaderCropSettings.MANUAL_STEP).coerceIn(ReaderCropSettings.MANUAL_MIN, ReaderCropSettings.MANUAL_MAX))
        }
    }
}

@Composable
private fun ReaderSettingRow(
    label: String,
    helpTooltip: String? = null,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    // CONSTRAINT: 暗色分段底槽必须压暗于卡片底色（#242428），否则半透白叠加后与选中态 Accent 几乎同色。
    val trackBg = if (Tokens.Color.IsDark) Color(0xFF161619) else Color(0x0F000000)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.width(116.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                color = Tokens.Color.ReaderInkSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (helpTooltip != null) {
                TooltipArea(
                    tooltip = {
                        val tipShape = RoundedCornerShape(Tokens.Radius.Control)
                        Box(
                            modifier = Modifier
                                .widthIn(max = 280.dp)
                                .softDropShadow(6.dp, Tokens.Radius.Control)
                                .clip(tipShape)
                                .background(Tokens.Color.ReaderSurface)
                                .border(1.dp, Tokens.Color.ReaderSurfaceBorder, tipShape),
                        ) {
                            Text(
                                text = helpTooltip,
                                color = Tokens.Color.ReaderInk,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    },
                    delayMillis = 160,
                ) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(trackBg)
                            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, CircleShape)
                            .testTag("reader-setting-help-$label"),
                        contentAlignment = Alignment.Center,
                    ) {
                        val iconTint = Tokens.Color.ReaderInkSecondary
                        Canvas(Modifier.fillMaxSize()) {
                            val w = size.width
                            val h = size.height
                            val strokeW = (w * 0.095f).coerceAtLeast(1.2f)
                            val path = Path().apply {
                                moveTo(w * 0.37f, h * 0.36f)
                                cubicTo(
                                    w * 0.37f, h * 0.24f,
                                    w * 0.64f, h * 0.24f,
                                    w * 0.64f, h * 0.38f,
                                )
                                cubicTo(
                                    w * 0.64f, h * 0.47f,
                                    w * 0.50f, h * 0.48f,
                                    w * 0.50f, h * 0.59f,
                                )
                            }
                            drawPath(
                                path = path,
                                color = iconTint,
                                style = Stroke(
                                    width = strokeW,
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )
                            drawCircle(
                                color = iconTint,
                                radius = strokeW * 0.62f,
                                center = Offset(w * 0.50f, h * 0.74f),
                            )
                        }
                    }
                }
            }
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                .background(trackBg)
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            content = content,
        )
    }
}

@Composable
private fun ReaderChoice(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(Tokens.Radius.Capsule)
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered && enabled -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 200,
    )
    val inkState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.OnAccent
            !enabled -> Tokens.Color.ReaderInkTertiary
            hovered -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInkSecondary
        },
        durationMs = 200,
    )
    val selectedBorder = if (selected && Tokens.Color.IsDark) Color(0x2EFFFFFF) else Color.Transparent
    Box(
        modifier
            .height(32.dp)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .then(if (selected && Tokens.Color.IsDark) Modifier.border(1.dp, selectedBorder, shape) else Modifier)
            .hoverable(interaction)
            .then(if (enabled) Modifier.primaryPress(onClick) else Modifier)
            .semantics { if (!enabled) disabled() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = inkState.value,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

/**
 * 右下角全屏 / 恢复窗口切换按钮：采用白底圆钮加图标，确保在深色画布上清晰可见。
 */
@Composable
internal fun ReaderFullscreenButton(
    fullscreen: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.BgSunken else Tokens.Color.ReaderSurface,
        durationMs = 140,
    )
    val tintState = rememberPacedColorState(
        targetValue = if (hovered) Tokens.Color.ReaderInk else Tokens.Color.ReaderInkSecondary,
        durationMs = 140,
    )
    Box(
        modifier
            .size(38.dp)
            .softCircleShadow(
                elevation = 12.dp,
                color = Color(0x44000000),
            )
            .clip(CircleShape)
            .drawBehind { drawRect(bgState.value) }
            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, CircleShape)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onToggle),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (fullscreen) DockIcons.FullscreenExit else DockIcons.Fullscreen,
            contentDescription = if (fullscreen) "恢复窗口" else "全屏",
            tint = tintState.value,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * 缩放一步（0.4×~4.0×，条漫 / 单页 / 双页共用同一套等比乘法曲线）。
 *
 * 将输入的线性步进量 `delta`（以 [ReaderSettings.ZOOM_STEP] 为 1 档）映射为等比乘法缩放，
 * 保证任何倍率下每格滚轮的视觉缩放幅度一致，画面填满后依然轻快跟手。
 */
internal fun zoomBy(s: ReaderSettings, delta: Float): ReaderSettings {
    if (!delta.isFinite() || delta == 0f) return s
    val steps = delta / ReaderSettings.ZOOM_STEP
    return s.copy(zoom = ReaderSettings.scaleZoom(s.zoom, steps))
}

/** 设置面板宽度：宽敞排版，保证 6 字标签（含提示图标）与三格/四格选项充裕展示。 */
internal val ReaderPanelWidth = 548.dp

/** 面板内选项胶囊高度。 */
private val ReaderChipHeight = Tokens.ReaderChrome.SettingsRowHeight

/** 面板左侧标签列宽。 */

/** 面板顶部到按钮组的间距（弹出时两者不贴在一起）。 */
internal val ReaderSettingsGap = 10.dp

/** 底部控件离窗口底的距离（给一点呼吸，不贴边）。 */
internal val ReaderBottomInset = 18.dp

/** 右下角全屏键的边距：比按钮组略靠外一点，视觉上才算「角落」。 */
internal val ReaderCornerInset = 14.dp

/** 顶/底工具栏进场时长（与流体缓动配合，舒展且不抢阅读）。 */
internal const val ReaderChromeAnimMs = 240

/** 顶/底工具栏收起时长（非对称快收，响应干脆）。 */
internal const val ReaderChromeExitMs = 190

/** 顶/底工具栏缓动曲线，复用全局标准流体缓动保持全站一致手感。 */
internal val ReaderChromeEasing: androidx.compose.animation.core.Easing = Tokens.Motion.FluidEasing
