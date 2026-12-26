package app.gamanga.desktop.ui.migrate

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.CandidateCatalogStatus
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.MigrateCandidate
import app.gamanga.desktop.data.MigrationPlan
import app.gamanga.desktop.data.SourceMigration
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.browserUrl
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 遮罩色：`rgba(0,0,0,.20)`。
 *
 * Tokens 里没有「弹窗遮罩」这一档（`ReaderScrim` 是阅读器深底用的 80% 黑，直接拿来会压死亮色页面），
 * 而本轮不允许改 Tokens，所以按需求原文的 `0x33000000` 就地定义一次。
 * （本文件的色值字面量只允许出现在文件头这三处：遮罩、两层阴影色——都是 Tokens 尚无对应档位的。）
 */
private val ScrimColor = Color(0x33000000)

private val CardMaxHeight = 660.dp

private val DialogShape = RoundedCornerShape(Tokens.Radius.Dialog)

/**
 * 柔和阴影用的两层中性黑。
 *
 * 为什么不直接用纯黑：`Color.Black` 带 100% 不透明度，Compose 会在阴影边缘把不透明度从
 * `1f` 直接落到 `0f`，圆角处就是一条硬边。压到 4%/8% 后边缘过渡落在肉眼不敏感的范围里。
 * Tokens 里没有「阴影色」这一档（`Elevation.ShadowAlpha` 只是个数字，不是 Color），
 * 沿用本文件 [ScrimColor] 的既有做法：就地定义一次、全文件只有这一处。
 */
private val ShadowAmbient = Color(0x0A000000)
private val ShadowSpot = Color(0x14000000)

/**
 * 柔和投影 = 两层 shadow（远景扩散 + 近景接触）。
 *
 * 为什么单层 `shadow(24.dp)` 一定会有硬边：Compose Desktop 的阴影是「按 shape 裁剪出的
 * 模糊矩形」，blur 半径再大，圆角外侧那圈 alpha 也是从 0 陡跳到目标值的——用户截图里
 * 四角的生硬暗边就是这条跳变线。拆成两层的作用：
 * - 远景层（24dp）：只负责「离地」，浓度压到 4%，扩散得开、边界看不出来；
 * - 近景层（6dp）：只负责「贴住」，在边缘 1~2px 内补一点深度，卡片才不像浮在空中。
 *
 * `clip = false` 必须显式给：默认 `clip = elevation > 0.dp` 会把阴影裁进 shape 内部，等于没画。
 * 搭配外层 `PanelCanvas` 实色底与内层无边框 `PanelCard` 层次收住轮廓，避免额外细边框割裂感。
 */
private fun Modifier.softDialogShadow(shape: Shape): Modifier = this
    .shadow(
        elevation = Tokens.Space.Xxl,
        shape = shape,
        clip = false,
        ambientColor = ShadowAmbient,
        spotColor = ShadowSpot,
    )
    .shadow(
        elevation = 6.dp,
        shape = shape,
        clip = false,
        ambientColor = ShadowAmbient,
        spotColor = ShadowSpot,
    )

/**
 * 手动换源弹窗。
 *
 * ## 为什么是「一屏五步」而不是多步向导
 *
 * 用户要的是「清晰明了的路径」。向导会把「为什么换 / 有哪些候选 / 迁过去会怎样」拆成三屏，
 * 用户每步都要点「下一步」才能看到关键信息（迁移预览），反而更难判断。
 * 这里把五步竖着排在一页里：顶部是原因，中间是候选（可滚动），下面是预览和按钮——
 * **看一眼就知道会发生什么**，误操作率更低。
 *
 * ## 为什么默认选中匹配度最高的
 *
 * 绝大多数情况下第一条就是对的；用户只需要在「标题完全相同」明显不对时改选。
 * 默认选中也让迁移预览立刻可见（否则用户不知道下面那块卡片是干什么的）。
 *
 * ## 为什么没有「自动换源」
 *
 * 检测到源失效**只提示，不自动改数据**。这个弹窗是唯一入口，
 * 必须由用户点「确认迁移」。
 *
 * ## 入口（由壳层接）
 *
 * 1. 书架卡片右键 →「换源…」（`reason = null`）；
 * 2. 详情页「源失效？」提示条 →「换源…」（`reason` = `HTTP 404` / `搜索返回 0 条`）。
 */
@Composable
fun SourceMigrateDialog(
    entry: MangaEntry,
    repository: LibraryRepository,
    /** 当前源为什么不可用（`HTTP 404` / `搜索返回 0 条` / null=用户主动换源）。 */
    reason: String? = null,
    onDismiss: () -> Unit,
    onMigrated: (newLocalId: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val reduced = LocalReduceMotion.current

    // ---- 入场动画：200ms 淡入 + 0.96→1（DrawerEasing） ----
    var shown by remember { mutableStateOf(reduced) }
    LaunchedEffect(Unit) { shown = true }
    val appear by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.PageSwitchMs, reduced, Tokens.Motion.DrawerEasing),
        label = "migrateAppear",
    )

    // ---- 状态 ----
    val defaultQuery = remember(entry.id, entry.title) {
        SourceMigration.cleanTitle(entry.title).ifBlank { entry.title }
    }
    var queryInput by remember(entry.id) { mutableStateOf(defaultQuery) }
    var activeQuery by remember(entry.id) { mutableStateOf(defaultQuery) }
    var searchVersion by remember(entry.id) { mutableStateOf(0) }

    var loading by remember { mutableStateOf(true) }
    var candidates by remember { mutableStateOf<List<MigrateCandidate>>(emptyList()) }
    var selected by remember { mutableStateOf<MigrateCandidate?>(null) }
    var preview by remember { mutableStateOf<Preview?>(null) }
    var shownPreview by remember { mutableStateOf<Preview?>(null) }

    var planning by remember { mutableStateOf(false) }
    var fetchingChapters by remember { mutableStateOf(false) }
    var retryVersion by remember { mutableStateOf(0) }
    var forceRetryKey by remember { mutableStateOf<String?>(null) }
    var migrating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submitSearch() {
        if (migrating) return
        val trimmed = queryInput.trim()
        if (trimmed.isBlank()) return
        activeQuery = trimmed
        searchVersion++
    }

    // 候选：逐源增量到达，支持自定义关键词重新触发搜索
    LaunchedEffect(entry.id, activeQuery, searchVersion) {
        loading = true
        candidates = emptyList()
        selected = null
        preview = null
        shownPreview = null
        error = null
        try {
            SourceMigration.findCandidatesFlow(repository, entry, customQuery = activeQuery).collect { batch ->
                candidates = (candidates + batch)
                    .distinctBy { it.key() }
                    .sortedWith(
                        compareByDescending<MigrateCandidate> { it.score }
                            .thenByDescending { it.isMigratable }
                            .thenByDescending { it.realChapters.size },
                    )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = "搜索候选失败 · 其他源的结果没有拿到 · 可调整关键词重试或关闭后手动搜索"
        } finally {
            loading = false
        }
    }

    // 默认选中第一条（匹配度最高）；用户改选后不再被后续批次顶掉
    LaunchedEffect(candidates) {
        val cur = selected
        if (cur == null || candidates.none { it.key() == cur.key() }) selected = candidates.firstOrNull()
    }

    // 选中变化或主动重试 → 若章节未预拉或触发强制重试则拉取，再重算预览（读库放 IO，别在主线程查两次 SQLite）
    LaunchedEffect(selected?.key(), retryVersion) {
        val initialCand = selected
        if (initialCand == null) {
            preview = null
            fetchingChapters = false
            planning = false
            return@LaunchedEffect
        }
        val targetKey = initialCand.key()
        val isForceRetry = forceRetryKey == targetKey
        if (isForceRetry) forceRetryKey = null
        planning = true
        // 先清掉旧预览：否则用户改选后、新计划算完前，卡片上还是上一个候选的话数
        preview = null
        try {
            val cand = if (isForceRetry || !initialCand.chaptersLoaded) {
                fetchingChapters = true
                val loaded = try {
                    SourceMigration.fetchChaptersForCandidate(initialCand, force = isForceRetry)
                } finally {
                    if (selected?.key() == targetKey) fetchingChapters = false
                }
                candidates = candidates.map { if (it.key() == loaded.key()) loaded else it }
                if (selected?.key() == loaded.key()) selected = loaded
                loaded
            } else {
                fetchingChapters = false
                initialCand
            }
            preview = withContext(Dispatchers.IO) {
                try {
                    val plan = SourceMigration.plan(repository, entry, cand)
                    val progress = repository.progressOf(entry.id)
                    val oldPos = if (progress == null) -1 else {
                        repository.chaptersOf(entry.id)
                            .sortedBy { it.index }
                            .indexOfFirst { it.id == progress.chapterId }
                    }
                    Preview(plan, oldPos, progress?.page ?: 0)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = "读取迁移预览失败 · 这本书的旧章节状态没读到 · 重选一次候选"
                    null
                }
            }
        } finally {
            if (selected?.key() == targetKey) planning = false
        }
    }

    val canConfirm = selected?.isMigratable == true &&
        preview?.plan?.to?.isMigratable == true &&
        !planning &&
        !migrating

    // 新计划到了才替换画面上那一份；planning 期间什么都不做（宁可多显示 100ms 旧数据，
    // 也不要让版面空一拍）。`preview` 为 null 时这里不会把 shownPreview 也置空。
    LaunchedEffect(preview) {
        preview?.let { shownPreview = it }
    }

    // 重算期间把预览压暗到 40% 表示「这份数据正在更新」，而不是让它消失。
    // 注意这里**不**用 `by` 解构：只在 graphicsLayer 的 lambda 里读 `.value`，
    // 动画每帧只触发重绘，不触发重组——否则 160ms 内整个候选列表会跟着重组十来次，
    // 修完闪烁反而多出掉帧。
    val previewAlpha = animateFloatAsState(
        targetValue = if (preview == null) 0.4f else 1f,
        animationSpec = tween(Tokens.Motion.HoverMs, easing = Tokens.Motion.DrawerEasing),
        label = "migratePreviewAlpha",
    )

    val sourcesGeneration by Sources.generation.collectAsState()
    val hasOtherSources = remember(sourcesGeneration, entry.source) {
        Sources.all().any { it.id != entry.source }
    }

    // ---- 结构：遮罩 → 居中白卡（固定头 + 可滚候选 + 固定预览/按钮） ----
    Box(
        Modifier
            .fillMaxSize()
            .background(ScrimColor)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = !migrating,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .graphicsLayer {
                    alpha = appear
                    scaleX = 0.96f + 0.04f * appear
                    scaleY = 0.96f + 0.04f * appear
                }
                .width(560.dp)
                .heightIn(max = CardMaxHeight)
                .testTag("source-migrate-dialog")
                .softDialogShadow(DialogShape)
                .clip(DialogShape)
                .background(Tokens.Color.PanelCanvas)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            DialogHeader(
                entry = entry,
                reason = reason,
                canClose = !migrating,
                onClose = onDismiss,
            )

            MigrateSearchBar(
                query = queryInput,
                enabled = !migrating,
                loading = loading,
                onQueryChange = { queryInput = it },
                onSubmit = ::submitSearch,
            )

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .clip(RoundedCornerShape(Tokens.Radius.Card))
                    .background(Tokens.Color.PanelCard)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MixText(
                        text = if (candidates.isEmpty() && loading) "正在搜索其他源…" else "候选源",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 13.sp,
                        style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.SemiBold).toTextStyle(),
                    )
                    val statusText = when {
                        loading && candidates.isNotEmpty() -> "已找到 ${candidates.size} 个 · 继续搜索中…"
                        loading -> "关键词：$activeQuery"
                        candidates.isNotEmpty() -> "共 ${candidates.size} 个候选"
                        else -> "0 个结果"
                    }
                    MixText(
                        text = statusText,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.5.sp,
                        style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                    )
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 260.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    when {
                        loading && candidates.isEmpty() -> {
                            repeat(3) { SkeletonRow() }
                        }

                        candidates.isEmpty() -> EmptyCandidates(entry, hasOtherSources = hasOtherSources)

                        else -> {
                            candidates.forEach { cand ->
                                key(cand.key()) {
                                    CandidateRow(
                                        candidate = cand,
                                        selected = cand.key() == selected?.key(),
                                        onClick = { if (!migrating) selected = cand },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 迁移预览（固定，不随候选列表滚走）
            // 渲染用 shownPreview：见文件上方「闪一下」根因（一）。
            // alpha 只读 `.value`，让压暗动画停在重绘阶段。
            shownPreview?.let { p ->
                PreviewCard(
                    preview = p,
                    modifier = Modifier.graphicsLayer { alpha = previewAlpha.value },
                )
            }

            // 选中了「章节未知 / 仅阅读入口 / 目录未取全」的候选：按需加载中提示加载，加载完仍不可迁移则提示换候选
            val selStatus = selected?.catalogStatus
            if (fetchingChapters) {
                MixText(
                    text = "正在获取该候选的章节列表…",
                    color = Tokens.Color.TextSecondary,
                    style = Tokens.Type.Caption.toTextStyle(),
                )
            } else if (selected != null && selStatus != CandidateCatalogStatus.COMPLETE) {
                val curSel = selected!!
                val fetchErr = curSel.fetchError
                val warnText = when {
                    fetchErr != null ->
                        "获取章节列表失败（${fetchErr.take(60)}）· 可点击重试或换一个候选"
                    selStatus == CandidateCatalogStatus.NAVIGATION_ONLY ->
                        "这个源仅返回阅读入口，没有真实章节目录 · 无法安全迁移 · 换一个候选"
                    selStatus == CandidateCatalogStatus.PARTIAL ->
                        "这个源的章节目录未取全 · 无法安全迁移 · 换一个候选"
                    else ->
                        "这个源没有返回章节列表 · 迁移后无法阅读 · 换一个候选"
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.Control))
                        .background(Tokens.Color.PanelCard)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Md),
                ) {
                    MixText(
                        text = warnText,
                        modifier = Modifier.weight(1f),
                        color = Tokens.Color.Warning,
                        style = Tokens.Type.Caption.toTextStyle(),
                    )
                    MixText(
                        text = "重试获取章节",
                        color = if (!migrating) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                        style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier
                            .clip(RoundedCornerShape(Tokens.Radius.Control))
                            .pointerHoverIcon(PointerIcon.Hand)
                            .clickable(enabled = !fetchingChapters && !migrating) {
                                forceRetryKey = curSel.key()
                                retryVersion++
                            }
                            .padding(horizontal = Tokens.Space.Sm, vertical = Tokens.Space.Xs),
                    )
                }
            }

            DialogFooter(
                error = error,
                migrating = migrating,
                canConfirm = canConfirm,
                onCancel = { if (!migrating) onDismiss() },
                onConfirm = {
                    val p = preview
                    if (p == null) {
                        error = "迁移预览没有准备好 · 这次迁移不会执行 · 重选一次候选"
                    } else {
                        migrating = true
                        error = null
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                try {
                                    Result.success(SourceMigration.execute(repository, p.plan))
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Throwable) {
                                    Result.failure(e)
                                }
                            }
                            migrating = false
                            result.fold(
                                onSuccess = { newId -> onMigrated(newId) },
                                onFailure = { e ->
                                    // 三段式：发生了什么 + 影响什么 + 一个动作
                                    val detail = e.message?.take(80)?.takeIf { it.isNotBlank() }
                                    error = "迁移没有完成" + (detail?.let { "（$it）" } ?: "") +
                                        " · 这本书的本地记录不完整 · 关闭后从源站重新加入书架"
                                },
                            )
                        }
                    }
                },
            )
        }
    }
}

/** 预览需要的额外旧状态（[MigrationPlan] 只带目标侧，旧章节位置由调用方补）。 */
private data class Preview(
    val plan: MigrationPlan,
    /** 旧书读到的章节下标（0-based），-1 = 没有进度。 */
    val oldChapterIndex: Int,
    /** 旧书读到的页（0-based）。 */
    val oldPage: Int,
)

private fun MigrateCandidate.key(): String = "${source.name}:${manga.sourceId}"

// ---- 顶部：标题 + 原书与当前源 + 关闭 ----

@Composable
private fun DialogHeader(
    entry: MangaEntry,
    reason: String?,
    canClose: Boolean,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            MixText(
                text = "换源迁移",
                color = Tokens.Color.TextPrimary,
                style = Tokens.Type.Title.toTextStyle().copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
            )
            val closeHover = remember { MutableInteractionSource() }
            val hovered by closeHover.collectIsHoveredAsState()
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (hovered && canClose) Tokens.Color.BgSunken else Color.Transparent)
                    .then(if (canClose) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                    .hoverable(closeHover, enabled = canClose)
                    .clickable(enabled = canClose, interactionSource = closeHover, indication = null, onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = "×",
                    color = Tokens.Color.TextSecondary,
                    fontSize = 16.sp,
                )
            }
        }
        MixText(
            text = "《${entry.title}》 · 当前源：${sourceNameOf(entry.source)}",
            color = Tokens.Color.TextSecondary,
            style = Tokens.Type.Caption.toTextStyle(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!reason.isNullOrBlank()) {
            MixText(
                text = "当前源不可用 · $reason",
                color = Tokens.Color.Danger,
                style = Tokens.Type.Caption.toTextStyle(),
            )
        }
    }
}

// ---- 自定义关键词搜索栏 ----

@Composable
private fun MigrateSearchBar(
    query: String,
    enabled: Boolean,
    loading: Boolean,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val btnInteraction = remember { MutableInteractionSource() }
    val btnHovered by btnInteraction.collectIsHoveredAsState()
    val canSearch = enabled && query.isNotBlank()
    val btnBg by animateColorAsState(
        targetValue = when {
            !canSearch -> Tokens.Color.BgSunken
            btnHovered -> Tokens.Color.Accent.copy(alpha = 0.88f)
            else -> Tokens.Color.Accent
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "migrateSearchBtnBg",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.Card))
            .background(Tokens.Color.PanelCard)
            .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = DockIcons.Browse,
            contentDescription = null,
            tint = Tokens.Color.TextTertiary,
            modifier = Modifier.size(15.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                MixText(
                    text = "输入书名、别名或关键词搜索其他源…",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 13.sp,
                    style = Tokens.Type.Body.toTextStyle(),
                    maxLines = 1,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                enabled = enabled,
                singleLine = true,
                textStyle = Tokens.Type.Body.toTextStyle().copy(
                    color = Tokens.Color.TextPrimary,
                    fontSize = 13.sp,
                ),
                cursorBrush = SolidColor(Tokens.Color.Accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("source-migrate-search-input")
                    .onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && (ev.key == Key.Enter || ev.key == Key.NumPadEnter)) {
                            onSubmit()
                            true
                        } else {
                            false
                        }
                    },
            )
        }
        if (query.isNotEmpty() && enabled) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Tokens.Color.BgSunken)
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onQueryChange("") },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                MixText(
                    text = "×",
                    color = Tokens.Color.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }
        Box(
            modifier = Modifier
                .pressScale(btnInteraction, reduced)
                .testTag("source-migrate-search-button")
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .background(btnBg)
                .then(if (canSearch) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                .hoverable(btnInteraction, enabled = canSearch)
                .clickable(
                    enabled = canSearch,
                    interactionSource = btnInteraction,
                    indication = null,
                    onClick = onSubmit,
                )
                .padding(horizontal = 14.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            MixText(
                text = if (loading) "重新搜索" else "搜索",
                color = if (canSearch) Tokens.Color.OnAccent else Tokens.Color.TextTertiary,
                fontSize = 12.sp,
                style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium),
            )
        }
    }
}

// ---- 候选行 ----

@Composable
private fun CandidateRow(
    candidate: MigrateCandidate,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    val spec = Tokens.Motion.tweenOrSnap<Color>(Tokens.Motion.HoverMs, reduced, Tokens.Motion.DrawerEasing)
    val rowBg by animateColorAsState(
        targetValue = when {
            selected -> Tokens.Color.AccentSoft
            hovered -> Tokens.Color.BgSunken.copy(alpha = 0.72f)
            else -> Color.Transparent
        },
        animationSpec = spec,
        label = "migrateRowBg",
    )
    val titleColor by animateColorAsState(
        targetValue = if (selected) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
        animationSpec = spec,
        label = "migrateRowTitle",
    )
    val tagColor by animateColorAsState(
        targetValue = if (selected) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
        animationSpec = spec,
        label = "migrateRowTag",
    )

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.Control))
            .background(rowBg)
            .pointerHoverIcon(PointerIcon.Hand)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Md),
    ) {
        val rawCover = candidate.manga.coverUrl
        var resolvedCover by remember(rawCover, candidate.source) {
            mutableStateOf(CoverCache.peekLocalUri(rawCover) ?: rawCover)
        }
        LaunchedEffect(rawCover, candidate.source) {
            resolvedCover = CoverCache.resolve(rawCover, candidate.source) ?: rawCover
        }
        RemoteImage(
            url = resolvedCover,
            contentDescription = null,
            modifier = Modifier
                .size(40.dp, 54.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Control)),
            maxDecodeSide = ImageCache.COVER_MAX_SIDE,
            mediaAccess = CoverCache.mediaAccessFor(resolvedCover, candidate.source),
        )
        // 标题 / 副标题的行距用 Xs，替掉原来的 2dp 碎值
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.Space.Xs)) {
            MixText(
                text = candidate.manga.title,
                color = titleColor,
                style = Tokens.Type.Body.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MixText(
                text = metaLine(candidate),
                color = Tokens.Color.TextSecondary,
                style = Tokens.Type.Caption.toTextStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MixText(
            text = candidate.matchLabel,
            color = tagColor,
            style = Tokens.Type.Caption.toTextStyle(),
            maxLines = 1,
        )
    }
}

/** 「源名 · 作者 · N 话」；章节未加载或目录不完整时给出明确状态。 */
private fun metaLine(candidate: MigrateCandidate): String {
    val author = candidate.manga.author?.takeIf { it.isNotBlank() } ?: "作者未知"
    val chapters = when (candidate.catalogStatus) {
        CandidateCatalogStatus.COMPLETE -> "${candidate.realChapters.size} 话"
        CandidateCatalogStatus.NAVIGATION_ONLY -> "仅阅读入口"
        CandidateCatalogStatus.PARTIAL -> "目录未取全（${candidate.realChapters.size} 话）"
        CandidateCatalogStatus.EMPTY -> "无章节"
        CandidateCatalogStatus.UNLOADED -> "章节未知"
    }
    return "${sourceNameOf(candidate.source)} · $author · $chapters"
}

// ---- 加载骨架（呼吸式明度循环） ----

@Composable
private fun SkeletonRow() {
    val reduced = app.gamanga.desktop.ui.theme.LocalReduceMotion.current
    val breathe = if (reduced) {
        0.72f
    } else {
        val transition = rememberInfiniteTransition(label = "migrateSkeleton")
        val animated by transition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(Tokens.Motion.SkeletonMs / 2, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "migrateSkeletonAlpha",
        )
        animated
    }
    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = breathe }
            // 与 CandidateRow 的纵向内边距对齐：骨架行和真行切换时高度不跳
            .padding(vertical = Tokens.Space.Md),
        horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Md),
    ) {
        Box(
            Modifier
                .size(40.dp, 54.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Control))
                .background(Tokens.Color.BgSunken),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm)) {
            Box(
                Modifier
                    .fillMaxWidth(0.6f)
                    .height(Tokens.Space.Md)
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgSunken),
            )
            Box(
                Modifier
                    .fillMaxWidth(0.4f)
                    .height(Tokens.Space.Sm)
                    .clip(RoundedCornerShape(Tokens.Radius.Capsule))
                    .background(Tokens.Color.BgSunken),
            )
        }
    }
}

// ---- 空态：给出「在浏览器打开」的出路 ----

@Composable
private fun EmptyCandidates(entry: MangaEntry, hasOtherSources: Boolean = true) {
    val browseUrl = remember(entry.source, entry.sourceMangaId) {
        browserUrl(entry.source, entry.sourceMangaId)
    }
    val canBrowse = remember(browseUrl) {
        !browseUrl.isNullOrBlank() &&
            runCatching { java.awt.Desktop.isDesktopSupported() }.getOrDefault(false)
    }
    Column(verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm)) {
        MixText(
            text = if (hasOtherSources) "其他源没找到这本书" else "当前没有其他可用的漫画源",
            color = Tokens.Color.TextSecondary,
            style = Tokens.Type.Body.toTextStyle(),
        )
        if (canBrowse && browseUrl != null) {
            DialogButton(
                label = "在浏览器打开",
                primary = false,
                enabled = true,
                onClick = {
                    runCatching {
                        java.awt.Desktop.getDesktop().browse(java.net.URI(browseUrl))
                    }
                },
            )
        }
    }
}

// ---- 迁移预览 ----

@Composable
private fun PreviewCard(preview: Preview, modifier: Modifier = Modifier) {
    val plan = preview.plan
    val previewShape = RoundedCornerShape(Tokens.Radius.Card)
    Column(
        Modifier
            .fillMaxWidth()
            .then(modifier)
            .clip(previewShape)
            .background(Tokens.Color.PanelCard)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
    ) {
        MixText(
            text = "迁移预览",
            color = Tokens.Color.TextPrimary,
            fontSize = 13.sp,
            style = Tokens.Type.Body.copy(size = 13.sp, weight = FontWeight.SemiBold).toTextStyle(),
        )
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Tokens.Space.Sm),
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Tokens.Radius.Control))
                    .background(Tokens.Color.BgSunken.copy(alpha = 0.55f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                MixText(
                    text = "旧 · ${plan.fromChapterCount} 话",
                    color = Tokens.Color.TextTertiary,
                    style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                )
                MixText(
                    text = if (preview.oldChapterIndex >= 0) {
                        "第 ${preview.oldChapterIndex + 1} 话 · 第 ${preview.oldPage + 1} 页"
                    } else {
                        "没有阅读进度"
                    },
                    color = Tokens.Color.TextPrimary,
                    style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                )
            }
            MixText(
                text = "→",
                color = Tokens.Color.TextTertiary,
                style = Tokens.Type.Body.toTextStyle(),
            )
            Column(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(Tokens.Radius.Control))
                    .background(Tokens.Color.AccentSoft.copy(alpha = 0.65f))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                MixText(
                    text = "新 · ${plan.to.chapters.size} 话",
                    color = Tokens.Color.AccentText,
                    style = Tokens.Type.Micro.toTextStyle().copy(fontFeatureSettings = "tnum"),
                )
                MixText(
                    text = if (plan.alignedChapterIndex >= 0) {
                        "第 ${plan.alignedChapterIndex + 1} 话 · 第 ${plan.alignedPage + 1} 页"
                    } else {
                        "从第一话开始"
                    },
                    color = Tokens.Color.TextPrimary,
                    style = Tokens.Type.Caption.toTextStyle().copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                )
            }
        }
        MixText(
            text = plan.note,
            color = Tokens.Color.TextTertiary,
            style = Tokens.Type.Caption.toTextStyle(),
        )
    }
}

// ---- 底部：错误行 + 取消 / 确认 ----

@Composable
private fun DialogFooter(
    error: String?,
    migrating: Boolean,
    canConfirm: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        if (error != null) {
            MixText(
                text = error,
                color = Tokens.Color.Danger,
                style = Tokens.Type.Caption.toTextStyle(),
            )
            Spacer(Modifier.height(Tokens.Space.Sm))
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DialogButton(
                label = "取消",
                primary = false,
                enabled = !migrating,
                onClick = onCancel,
            )
            Spacer(Modifier.width(Tokens.Space.Sm))
            DialogButton(
                label = if (migrating) "迁移中…" else "确认迁移",
                primary = true,
                enabled = canConfirm,
                onClick = onConfirm,
            )
        }
    }
}

/** 弹窗按钮：主按钮实心强调色，次按钮面板浅底；禁用时整体降透明度且不接收点击。 */
@Composable
private fun DialogButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(Tokens.Radius.Control)
    val bg by animateColorAsState(
        targetValue = when {
            primary && hovered && enabled -> Tokens.Color.Accent.copy(alpha = 0.88f)
            primary -> Tokens.Color.Accent
            hovered && enabled -> Tokens.Color.BgSunken
            else -> Tokens.Color.PanelCard
        },
        animationSpec = Tokens.Motion.tweenOrSnap(Tokens.Motion.HoverMs, reduced),
        label = "migrateDialogBtnBg",
    )
    Box(
        Modifier
            .pressScale(interaction, reduced)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(shape)
            .background(bg)
            .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
            .hoverable(interaction, enabled = enabled)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = if (primary) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
            style = Tokens.Type.Body.toTextStyle().copy(
                fontSize = 13.sp,
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            ),
        )
    }
}
