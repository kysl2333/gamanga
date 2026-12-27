package app.gamanga.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.filterHistoryForMode
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.HistoryEntry
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.detail.DetailHost
import app.gamanga.desktop.ui.detail.rememberDetailHostState
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.DockReservedHeight
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.MenuSeparator
import app.gamanga.desktop.ui.shell.TextAction
import app.gamanga.desktop.ui.shell.UndoBar
import app.gamanga.desktop.ui.shell.UndoRequest
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.shell.rememberUndoState
import app.gamanga.desktop.ui.library.rememberMangaCoverUri
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 阅读历史页：2 列卡片网格布局，按 `readingProgress.updatedAt` 倒序展示阅读进度。
 *
 * - 主键点击卡片进入二级详情，右下角文字动作触发继续阅读，删除提供 6 秒 `UndoBar` 回撤。
 * - 首屏卡片按序淡入上浮（错峰 55ms），滚出首屏后新组合卡片直接以不透明态渲染。
 */

/** 卡片固定高度：156 = 上下内边距 14×2 + 封面 128（3:4 → 宽 96）。 */
private val CardHeight = 156.dp

/** 内容区左右留白（与书架/下载页一致）。 */
private val PagePaddingH = Tokens.Layout.PagePaddingH

/** 两列之间的横向间距 / 行间距。 */
private val CardGapH = 18.dp
private val CardGapV = 16.dp

/** 内容最大宽度（含左右 40dp 留白，内芯 1200dp，与阅读统计/下载页完全对齐）。 */
private val ContentMaxWidth = Tokens.Layout.WideFrameMaxWidth

/** 错峰：相邻两张卡的启动间隔（毫秒）。 */
private const val RevealStepMs = 55

/** 单张卡片的淡入上浮时长。 */
private const val RevealDurationMs = 460

/** 最多前多少张参与错峰（再多用户会觉得「怎么还没出来」）。 */
private const val MaxStagger = 10

/**
 * 入场曲线 `cubic-bezier(.22,1,.36,1)`：快起 + 长尾收敛，与启动闪屏 `SplashEasing` 保持一致。
 */
private val RevealEasing: Easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

@Composable
fun HistoryScreen(
    repository: LibraryRepository,
    onRead: (ReaderTarget) -> Unit,
    /** 详情面板里「用浏览器打开」——本页**不跳页**，直接由壳层盖浏览器。 */
    onOpenBrowser: (url: String, domain: String) -> Unit,
    /** 下载管理器：详情面板的「已缓存」标记与选章下载都读它。 */
    downloadManager: DownloadManager = AppGraph.downloadManager,
    /** 纯本地看书模式下仅展示并清理本地与局域网自建书库历史，不触碰线上源记录。 */
    pureLocalMode: Boolean = false,
) {
    val rawEntries by repository.history.collectAsState()
    val entries = remember(rawEntries, pureLocalMode) {
        filterHistoryForMode(rawEntries, pureLocalMode)
    }
    var period by remember { mutableStateOf("全部记录") }
    val visibleEntries = remember(entries, period) {
        val now = System.currentTimeMillis()
        val windowMs = if (period == "最近七天") 7L * 86_400_000L else 86_400_000L
        entries.filter { period == "全部记录" || now - it.updatedAt < windowMs }
    }
    val scope = rememberCoroutineScope()
    /** 回撤条（共用件 `ui/shell/UndoBar.kt`）：删除历史可撤销，防误点。 */
    val undo = rememberUndoState()
    /** 正在取章节的书（mangaId）；非 null 时禁用其它点击，避免并发起一堆请求。 */
    var resuming by remember { mutableStateOf<String?>(null) }
    /** 失败原因（内联显示，比提示条更容易看到）。 */
    var error by remember { mutableStateOf<String?>(null) }
    /** 右键菜单的目标（条目 + 按下点的窗口坐标；null = 关）。 */
    var ctx by remember { mutableStateOf<HistoryCtx?>(null) }
    /** 清空全部历史二次确认弹窗开关。 */
    var showClearAllConfirm by remember { mutableStateOf(false) }

    /** 详情二级页宿主，与书架/浏览页共享统一状态机与交互。 */
    val detail = rememberDetailHostState(repository, downloadManager)

    /** 打开某条历史的详情：标题/封面从这条记录直接带过去，面板第一帧就有内容。 */
    fun openDetail(entry: HistoryEntry) {
        detail.open(
            SourceManga(
                sourceId = entry.sourceMangaId,
                title = entry.title,
                coverUrl = entry.coverUrl,
            ),
            entry.source,
        )
    }

    /**
     * 入场动画是否已经跑完。
     *
     * 为什么需要这个开关：`LazyVerticalGrid` 的 item 是**滚动时才组合**的。
     * 如果每张卡都在组合那一刻开始淡入，那么用户往下滚时，新出现的卡永远在「慢慢浮现」——
     * 一屏一屏地闪，像卡了。所以错峰只在首屏跑一次，之后组合出来的卡直接是 1.0。
     */
    val reduced = LocalReduceMotion.current
    var entranceDone by remember(reduced) { mutableStateOf(reduced) }
    LaunchedEffect(entries.size, reduced) {
        if (reduced || entries.isEmpty()) {
            entranceDone = true
            return@LaunchedEffect
        }
        val last = (minOf(entries.size, MaxStagger) - 1).coerceAtLeast(0)
        delay(last.toLong() * RevealStepMs + RevealDurationMs + 80L)
        entranceDone = true
    }

    fun resume(entry: HistoryEntry) {
        if (resuming != null) return
        resuming = entry.mangaId
        error = null
        scope.launch {
            try {
                // CONSTRAINT: 本地章节优先，立即打开阅读器；仅本地无章节时再请求远端目录。
                val local = repository.sourceChaptersOf(entry.mangaId)
                val chapters = if (local.isNotEmpty()) {
                    local
                } else {
                    val adapter = Sources.of(entry.source)
                        ?: error("源「${sourceNameOf(entry.source)}」暂不可用")
                    withContext(Dispatchers.IO) {
                        suspendRunCatching { adapter.chapters(entry.sourceMangaId) }.getOrNull().orEmpty()
                    }
                }
                if (chapters.isEmpty()) {
                    error = "没能取到《${entry.title}》的章节列表（源站无响应，且本地没有缓存）"
                } else {
                    // 进度里的 chapterId 是本地复合 id（mangaId#源章节 id）
                    val idx = chapters.indexOfFirst { "${entry.mangaId}#${it.id}" == entry.chapterId }
                    onRead(
                        ReaderTarget(
                            type = entry.source,
                            sourceMangaId = entry.sourceMangaId,
                            title = entry.title,
                            chapters = chapters,
                            startIndex = if (idx >= 0) idx else 0,
                            localMangaId = entry.mangaId,
                            coverUrl = entry.coverUrl,
                        )
                    )
                }
            } catch (e: CancellationException) {
                // 取消（离开页面）不是错误，别写状态
                throw e
            } catch (e: Throwable) {
                error = "打开失败：${e.message ?: e::class.simpleName}"
            } finally {
                resuming = null
            }
        }
    }

    /** 删除一条历史（只删进度行，不动书架与已下载文件），并挂一条 6 秒回撤。 */
    fun deleteEntry(entry: HistoryEntry) {
        repository.deleteProgress(entry.mangaId)
        undo.show(
            UndoRequest("已从历史移除《${entry.title}》") {
                // 回撤原子条件写回原始时间戳：已有新进度或作品已删时不覆写最新进度
                when (repository.restoreHistory(entry)) {
                    LibraryRepository.RestoreHistoryResult.RESTORED -> Unit
                    LibraryRepository.RestoreHistoryResult.SKIPPED_NEWER_PROGRESS -> {
                        error = "《${entry.title}》已有新的阅读进度，已保留最新位置"
                    }
                    LibraryRepository.RestoreHistoryResult.SKIPPED_MANGA_MISSING -> {
                        error = "《${entry.title}》已不存在，无法恢复历史记录"
                    }
                }
            }
        )
        // 回撤窗口结束后，若该封面不再被任何书目来源引用，则清理本地持久化封面文件
        val coverUrl = entry.coverUrl
        if (!coverUrl.isNullOrBlank()) {
            scope.launch {
                delay(6500L)
                withContext(Dispatchers.IO) {
                    val active = CoverCache.collectActiveCoverUrls(repository, downloadManager = downloadManager)
                    CoverCache.evictIfUnreferenced(listOf(coverUrl), active)
                }
            }
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = ContentMaxWidth)
                .fillMaxSize(),
        ) {
            HistoryHeader(count = entries.size)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = PagePaddingH)
                    .padding(bottom = Tokens.Space.Lg),
                horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("全部记录", "最近一天", "最近七天").forEach { label ->
                    app.gamanga.desktop.ui.shell.PageFilter(label, period == label) { period = label }
                }
                Spacer(Modifier.weight(1f))
                MixText(
                    text = "${visibleEntries.size} 部漫画",
                    color = Tokens.Color.TextTertiary,
                    fontSize = Tokens.Type.Caption.size,
                    style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                )
                if (entries.isNotEmpty()) {
                    Spacer(Modifier.width(Tokens.Space.Xs))
                    ClearAllHistoryButton(
                        enabled = resuming == null,
                        onClick = { showClearAllConfirm = true },
                    )
                }
            }

            error?.let { msg ->
                MixText(
                    text = msg,
                    color = Tokens.Color.Danger,
                    fontSize = Tokens.Type.Caption.size,
                    style = Tokens.Type.Caption.toTextStyle(),
                    modifier = Modifier.padding(
                        start = PagePaddingH,
                        end = PagePaddingH,
                        bottom = Tokens.Space.Md,
                    ),
                )
            }

            if (visibleEntries.isEmpty()) {
                EmptyHistory(filtered = entries.isNotEmpty())
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(
                        start = PagePaddingH,
                        end = PagePaddingH,
                        top = Tokens.Space.Xs,
                        bottom = DockReservedHeight + Tokens.Space.Lg,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(CardGapH),
                    verticalArrangement = Arrangement.spacedBy(CardGapV),
                ) {
                    itemsIndexed(visibleEntries, key = { _, e -> e.mangaId }) { index, entry ->
                        HistoryCard(
                            entry = entry,
                            index = index,
                            entranceDone = entranceDone,
                            busy = resuming == entry.mangaId,
                            enabled = resuming == null,
                            onResume = { resume(entry) },
                            onOpenDetail = { openDetail(entry) },
                            onDelete = { deleteEntry(entry) },
                            onContextMenu = { pos -> ctx = HistoryCtx(entry, pos) },
                        )
                    }
                }
            }
        }

        // 回撤条：位置（dock 上方 + 一段间距）由 UndoBar 内部统一定义，这里只给「底部居中」
        UndoBar(state = undo, modifier = Modifier.align(Alignment.BottomCenter))

        ctx?.let { target ->
            HistoryContextMenu(
                target = target,
                onDismiss = { ctx = null },
                onResume = {
                    ctx = null
                    resume(target.entry)
                },
                onOpenDetail = {
                    ctx = null
                    openDetail(target.entry)
                },
                onDelete = {
                    ctx = null
                    deleteEntry(target.entry)
                },
            )
        }

        if (showClearAllConfirm) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showClearAllConfirm = false },
                shape = RoundedCornerShape(Tokens.Radius.Dialog),
                containerColor = Tokens.Color.PanelCanvas,
                titleContentColor = Tokens.Color.TextPrimary,
                textContentColor = Tokens.Color.TextSecondary,
                title = {
                    MixText(
                        "清空全部阅读历史？",
                        style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                        color = Tokens.Color.TextPrimary,
                    )
                },
                text = {
                    MixText(
                        "将移除全部 ${entries.size} 条阅读历史记录，书架收藏与已下载章节不受影响，且无法撤销。",
                        style = Tokens.Type.Body.toTextStyle(),
                        color = Tokens.Color.TextSecondary,
                    )
                },
                confirmButton = {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .primaryPress {
                                showClearAllConfirm = false
                                val coverUrls = entries.mapNotNull { it.coverUrl }.filter { it.isNotBlank() }
                                if (pureLocalMode) {
                                    entries.forEach { repository.deleteProgress(it.mangaId) }
                                } else {
                                    repository.clearAllProgress()
                                }
                                if (coverUrls.isNotEmpty()) {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            val active = CoverCache.collectActiveCoverUrls(repository, downloadManager = downloadManager)
                                            CoverCache.evictIfUnreferenced(coverUrls, active)
                                        }
                                    }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        MixText(
                            "确认清空",
                            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                            color = Tokens.Color.Danger,
                        )
                    }
                },
                dismissButton = {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .primaryPress { showClearAllConfirm = false }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        MixText(
                            "取消",
                            style = Tokens.Type.Caption.toTextStyle(),
                            color = Tokens.Color.TextSecondary,
                        )
                    }
                },
            )
        }

        // 详情二级页：宿主自带遮罩 + 底部上滑面板 + 换源弹窗（与书架页/浏览页同一份）。
        // 声明在右键菜单之后 = 画在菜单之上（点卡片进来的面板要盖住一切）。
        DetailHost(
            state = detail,
            repository = repository,
            downloadManager = downloadManager,
            onRead = onRead,
            onOpenBrowser = onOpenBrowser,
        )
    }
}

/** 右键菜单的目标（条目 + 窗口坐标）。 */
private data class HistoryCtx(val entry: HistoryEntry, val position: Offset)

/** 清空全部历史按钮：洁净白底框 + 极细边框 + 悬停微灰 + 按压轻缩。 */
@Composable
private fun ClearAllHistoryButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val shape = RoundedCornerShape(Tokens.Radius.Control)
    val bg by animateColorAsState(
        targetValue = if (hovered && enabled) Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.PanelCard) else Tokens.Color.PanelCard,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "clearAllHistoryBg",
    )
    Box(
        Modifier
            .pressScale(interaction, reduced)
            .clip(shape)
            .background(bg)
            .border(1.dp, Tokens.Color.BorderHairline, shape)
            .hoverable(interaction, enabled = enabled)
            .primaryPress(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = "清空全部",
            color = when {
                !enabled -> Tokens.Color.TextTertiary
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
        )
    }
}

/** 页头：标题 + 计数 + 一句操作提示（外层壳已让出拖拽带，内部与书架顶栏保持统一 20dp 呼吸间距）。 */
@Composable
private fun HistoryHeader(count: Int) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(
                start = PagePaddingH,
                end = PagePaddingH,
                top = 36.dp,
                bottom = Tokens.Space.Md,
            )
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            MixText(
                text = "历史",
                color = Tokens.Color.TextPrimary,
                fontSize = Tokens.Type.Title.size,
                style = Tokens.Type.Title.toTextStyle(),
            )
            Spacer(Modifier.width(Tokens.Space.Md))
            MixText(
                text = if (count == 0) "还没有阅读记录" else "$count 条 · 按最近阅读排序",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Caption.size,
                // 计数会变化，使用等宽数字避免布局抖动
                style = Tokens.Type.Caption.toTextStyle().copy(fontFeatureSettings = "tnum"),
                modifier = Modifier.padding(bottom = 3.dp),
            )
        }
        Spacer(Modifier.height(Tokens.Space.Xs))
        MixText(
            text = "点卡片查看详情 · 「继续阅读」接着上次的位置看 · 右键可移除这条记录",
            color = Tokens.Color.TextTertiary,
            fontSize = Tokens.Type.Caption.size,
            style = Tokens.Type.Caption.toTextStyle(),
        )
    }
}

@Composable
private fun EmptyHistory(filtered: Boolean = false) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            MixText(
                text = if (filtered) "这段时间没有阅读记录" else "还没有阅读记录",
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Subtitle.size,
                style = Tokens.Type.Subtitle.toTextStyle(),
            )
            Spacer(Modifier.height(Tokens.Space.Sm))
            MixText(
                text = "读过的书会出现在这里，点一下就能接着上次的位置看",
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }
    }
}

/**
 * 一张历史卡片：左封面（3:4）+ 右信息 + 底部动作行。
 *
 * CONSTRAINT:
 * 1. 主键点击进二级详情：桌面端 `Modifier.clickable` 会把右键也算点击，此处显式只认 `isPrimaryPressed`。
 * 2. 右键菜单挂在页面层：卡片仅上报窗口坐标，避免每张卡持有独立 Popup 在滚动时残留。
 * 3. 内层按钮优先消费事件：看到 `isConsumed` 即跳过卡片级响应。
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun HistoryCard(
    entry: HistoryEntry,
    index: Int,
    entranceDone: Boolean,
    busy: Boolean,
    enabled: Boolean,
    onResume: () -> Unit,
    onOpenDetail: () -> Unit,
    onDelete: () -> Unit,
    onContextMenu: (Offset) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    // hover 只抬 3dp（与书架卡同一套）：整页几十张卡同时大动会晕；减弱动效时关闭上浮
    val lift by animateDpAsState(
        targetValue = if (hovered && !reduced) 3.dp else 0.dp,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "historyLift",
    )
    // Keep the shadow static; hover motion only changes the drawing layer.
    var originInWindow by remember { mutableStateOf(IntOffset.Zero) }

    // 入场：初始值就按「错峰是否已经跑完」或减弱动效定，滚到后面的卡直接 1.0，不再延迟淡入
    val appear = remember { Animatable(if (entranceDone || reduced) 1f else 0f) }
    LaunchedEffect(reduced) {
        if (reduced) {
            appear.snapTo(1f)
        } else if (appear.value < 1f) {
            delay(index.coerceAtMost(MaxStagger - 1).coerceAtLeast(0).toLong() * RevealStepMs)
            appear.animateTo(1f, tween(RevealDurationMs, easing = RevealEasing))
        }
    }

    val shape = RoundedCornerShape(Tokens.Radius.Card)
    Row(
        Modifier
            .fillMaxWidth()
            .height(CardHeight)
            // 动画值只在 draw 阶段读：alpha/位移变化不重组整张卡
            .graphicsLayer {
                alpha = appear.value
                translationY = (1f - appear.value) * 18.dp.toPx() - lift.toPx()
            }
            .onGloballyPositioned { coords ->
                // 1.12 起没有 positionInWindow()，用 localToWindow(零点) 拿窗口坐标
                val o = coords.localToWindow(Offset.Zero)
                originInWindow = IntOffset(o.x.roundToInt(), o.y.roundToInt())
            }
            .onPointerEvent(PointerEventType.Press) { event ->
                // 内层按钮（继续阅读 / 垃圾桶）已经接管这次按下，卡片不再响应
                if (event.changes.any { it.isConsumed }) return@onPointerEvent
                if (event.buttons.isSecondaryPressed) {
                    val press = event.changes.first().position
                    event.changes.forEach { it.consume() }
                    onContextMenu(
                        Offset(
                            originInWindow.x + press.x,
                            originInWindow.y + press.y,
                        )
                    )
                } else if (event.buttons.isPrimaryPressed) {
                    event.changes.forEach { it.consume() }
                    // 卡片主键进入二级详情，「继续阅读」为右下角文字动作
                    if (enabled) onOpenDetail()
                }
            }
            .hoverable(interaction)
            .shadow(
                elevation = 4.dp,
                shape = shape,
                clip = false,
                // 阴影用中性黑：彩色阴影会让整页发脏（书架卡同款取值）
                ambientColor = Color(0x14000000),
                spotColor = Color(0x1F000000),
            )
            .clip(shape)
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, shape)
            .padding(14.dp),
        verticalAlignment = Alignment.Top,
    ) {
        HistoryCover(entry = entry, busy = busy, onClick = onOpenDetail)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f).fillMaxHeight()) {
            MixText(
                text = entry.title,
                color = Tokens.Color.TextPrimary,
                fontSize = Tokens.Type.Subtitle.size,
                style = Tokens.Type.Subtitle.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            MixText(
                text = buildString {
                    append(entry.chapterName ?: "（章节名未记录）")
                    if (entry.totalPages > 0) append(" · 第 ${entry.page + 1}/${entry.totalPages} 页")
                },
                color = Tokens.Color.TextSecondary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            MixText(
                text = "${sourceNameOf(entry.source)} · ${relativeTime(entry.updatedAt)}",
                color = Tokens.Color.TextTertiary,
                fontSize = Tokens.Type.Caption.size,
                style = Tokens.Type.Caption.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextAction(
                    text = if (busy) "打开中…" else "继续阅读",
                    onClick = { if (enabled) onResume() },
                    idleColor = Tokens.Color.AccentText,
                )
                Spacer(Modifier.weight(1f))
                if (entry.totalPages > 0) {
                    MixText(
                        text = "${entry.percent}%",
                        color = Tokens.Color.TextTertiary,
                        fontSize = Tokens.Type.Caption.size,
                        // 百分比会变化，使用等宽数字避免抖动
                        style = Tokens.Type.Caption.toTextStyle()
                            .copy(fontFeatureSettings = "tnum"),
                    )
                    Spacer(Modifier.width(Tokens.Space.Sm))
                }
                DeleteIconButton(enabled = enabled, onClick = onDelete)
            }
        }
    }
}

/**
 * 只认主键的点击（桌面端专用）。
 *
 * 为什么不用 `Modifier.clickable`：桌面端它把右键也算点击——封面右键会先打开详情页，
 * 卡片那层的右键菜单就永远轮不到（书架页 的同一个坑）。这里显式只认 `isPrimaryPressed`，
 * 并且**只在事件还没被更深的子件消费时**才触发（`isConsumed` 判断）。
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.primaryPress(enabled: Boolean = true, onClick: () -> Unit): Modifier =
    this.onPointerEvent(PointerEventType.Press) { event ->
        if (!enabled) return@onPointerEvent
        if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
            event.changes.forEach { it.consume() }
            onClick()
        }
    }

/**
 * 封面：3:4、圆角 10、底部一条白色进度。
 *
 * 点封面进入二级详情，优先命中 `CoverCache` 本地缩略图缓存。
 */
@Composable
private fun HistoryCover(entry: HistoryEntry, busy: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Tokens.Radius.Control)
    Box(
        Modifier
            .fillMaxHeight()
            .aspectRatio(3f / 4f)
            .clip(shape)
            .background(Tokens.Color.ImagePlaceholder)
            .primaryPress(onClick = onClick),
    ) {
        val cover = rememberMangaCoverUri(
            mangaId = entry.mangaId,
            remoteCoverUrl = entry.coverUrl,
            source = entry.source,
        )
        if (cover != null) {
            RemoteImage(
                url = cover,
                contentDescription = entry.title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                maxDecodeSide = ImageCache.COVER_MAX_SIDE,
                mediaAccess = CoverCache.mediaAccessFor(cover, entry.source),
            )
        }

        // 底部进度条：黑 20% 轨道 + 白条（与书架卡同一套观感）
        if (entry.percent > 0) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Color(0x33000000)),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(entry.percent / 100f)
                        .fillMaxSize()
                        .background(Color.White),
                )
            }
        }

        // 取章节中：白色半透明蒙层 + 转圈，避免「点了没反应」的错觉
        if (busy) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Tokens.Color.BgElevatedSolid.copy(alpha = 0.84f)),
                contentAlignment = Alignment.Center,
            ) {
                LoadingArc(size = 20.dp, color = Tokens.Color.Indicator, strokeWidth = 2.dp)
            }
        }
    }
}

/** 垃圾桶：28dp 圆形，hover 才浮出淡红底 + 红图标（常驻红点太吵）。 */
@Composable
private fun DeleteIconButton(enabled: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val reduced = LocalReduceMotion.current
    val active = hovered && enabled
    val bg by animateColorAsState(
        targetValue = if (active) Tokens.Color.DangerSoft else Tokens.Color.DangerSoft.copy(alpha = 0f),
        animationSpec = Tokens.Motion.tweenOrSnap(140, reduced),
        label = "historyDelBg",
    )
    val tint by animateColorAsState(
        targetValue = if (active) Tokens.Color.Danger else Tokens.Color.TextTertiary,
        animationSpec = Tokens.Motion.tweenOrSnap(140, reduced),
        label = "historyDelTint",
    )
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(bg)
            .hoverable(interaction)
            // 同样只认主键：右键点垃圾桶要弹菜单，不是直接删（没有二次确认的动作更不能误触）
            .primaryPress(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DockIcons.Trash,
            contentDescription = "从历史移除",
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
    }
}

/**
 * 右键菜单（页面级唯一实例）。
 *
 * 定位沿用书架页的教训：`DropdownMenu` 的 `offset` 是相对锚点的另一套坐标空间，
 * 喂格子内坐标会弹到窗口别处。这里直接把**窗口绝对坐标**当菜单左上角。
 */
@Composable
private fun HistoryContextMenu(
    target: HistoryCtx,
    onDismiss: () -> Unit,
    onResume: () -> Unit,
    onOpenDetail: () -> Unit,
    onDelete: () -> Unit,
) {
    WindowMenu(position = target.position, onDismiss = onDismiss) {
        MenuItemRow(label = "继续阅读", icon = DockIcons.Play, danger = false, onClick = onResume)
        MenuItemRow(label = "查看详情", icon = DockIcons.Enter, danger = false, onClick = onOpenDetail)
        MenuSeparator()
        MenuItemRow(label = "从历史移除", icon = DockIcons.Trash, danger = true, onClick = onDelete)
    }
}

/**
 * 相对时间：刚刚 / N 分钟前 / N 小时前 / N 天前 / 日期。
 *
 * 用 `System.currentTimeMillis()` 而不是 `Instant.now()`——项目只跑 JVM 桌面端，
 * 少一层时间库依赖。
 */
internal fun relativeTime(timestamp: Long, now: Long = System.currentTimeMillis()): String {
    if (timestamp <= 0L) return "时间未知"
    val delta = (now - timestamp).coerceAtLeast(0L)
    return when {
        delta < 60_000L -> "刚刚"
        delta < 3_600_000L -> "${delta / 60_000L} 分钟前"
        delta < 86_400_000L -> "${delta / 3_600_000L} 小时前"
        delta < 7 * 86_400_000L -> "${delta / 86_400_000L} 天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(timestamp))
    }
}
