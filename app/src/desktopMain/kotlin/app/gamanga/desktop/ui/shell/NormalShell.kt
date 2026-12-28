package app.gamanga.desktop.ui.shell

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.core.visibleDockItemsFor
import app.gamanga.desktop.ui.library.LocalShelfDragDrop
import app.gamanga.desktop.ui.library.ShelfDropTarget
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.softCircleShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import kotlinx.coroutines.delay

/**
 * 正常模式外壳。
 *
 * 主界面外壳：底部浮空纯图标菜单 + 右上角窗口关闭键 + 全宽页面区。
 * CONSTRAINT: 底部浮空纯图标 dock + 右上角常驻关窗键 + 全宽页面区。
 *
 * **硬约束**（改这个文件前先读）：
 * 1. **关窗键必须在壳层**，不放进页面——窗口无系统边框，这是唯一出口；放页面里会切页重建、新增页面漏掉。
 * 2. **关窗键常驻**，包括多选态。
 * 3. **dock 宽度必须固定**。选中项名称**不能**撑宽 dock：一撑宽，居中的 dock 会整体横移半个名称宽度，
 *    用户看到的「菜单栏展开时外边框回弹一下」就是这么来的。名称改成 dock 上方的浮标。
 * 4. dock 是浮层，不占布局；页面区靠 [DockReservedHeight] 主动让位。
 */
@Composable
internal fun NormalShell(
    selected: NavItem,
    onSelect: (NavItem) -> Unit,
    onClose: () -> Unit,
    closeReturnsHome: Boolean = false,
    localLibraryOpen: Boolean = false,
    onOpenLocalLibrary: () -> Unit = {},
    appMode: AppModeSettings = AppModeSettings(),
    topRightExtra: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    // 壳层自身的尺寸：dock 的实测几何要拿它换算「距窗口底多少 dp」
    var shellSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    var browseSwitcherOpen by remember { mutableStateOf(false) }
    var browseSwitcherSeq by remember { mutableIntStateOf(0) }
    LaunchedEffect(selected) {
        if (selected != NavItem.BROWSE && selected != NavItem.DISCOVER) {
            browseSwitcherOpen = false
        }
    }
    LaunchedEffect(browseSwitcherOpen, browseSwitcherSeq) {
        if (browseSwitcherOpen) {
            delay(3_500L)
            browseSwitcherOpen = false
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { shellSize = it.size }
    ) {
        Box(
            Modifier
                .fillMaxSize()
                //
                // **上下都不让位**（两轮反馈：dock 下面一条白带、顶部一条白带）。
                //
                // 让位的本质是「页面区缩小 → 空出来的地方露出页面底色 = 白带」。
                // 所以壳层不再给任何浮层腾布局空间：
                // - 底部：dock 是纯浮层，封面从它下面滑过；「最后一行别被永久挡住」
                //   由网格自己的 `contentPadding.bottom` 承担（那是滚动内容，不是固定白带）。
                // - 顶部：拖拽带也是纯浮层，页面铺到窗口最顶；各页面自己的顶栏负责
                //   `padding(top = DragStripHeight)`，把**可点的控件**放到拖拽带下面。
                //   这样 0~36dp 露出来的是**内容**（封面/列表），不是白带。
                .fillMaxSize()
        ) {
            content()
        }
        // 拖拽把手：只占顶部这条带子（页面内容从它下面开始排），
        // 不和任何按钮抢位置，也不依赖事件冒泡顺序 —— 见 WindowDrag.kt 的三轮方案说明。
        WindowDragHandle(Modifier.align(Alignment.TopCenter).fillMaxWidth())
        if (browseSwitcherOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        browseSwitcherOpen = false
                    },
            )
        }
        val effectiveCloseReturnsHome = closeReturnsHome ||
            (appMode.searchAsSecondaryPage && (selected == NavItem.BROWSE || selected == NavItem.DISCOVER))
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = 12.dp, top = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            topRightExtra?.invoke()
            WindowCloseButton(
                onClose = onClose,
                returnsHome = effectiveCloseReturnsHome,
            )
        }
        BottomDock(
            selected = selected,
            onSelect = onSelect,
            localLibraryOpen = localLibraryOpen,
            onOpenLocalLibrary = onOpenLocalLibrary,
            appMode = appMode,
            browseSwitcherOpen = browseSwitcherOpen,
            onSetBrowseSwitcherOpen = { open ->
                browseSwitcherOpen = open
                if (open) browseSwitcherSeq++
            },
            // 实测白色胶囊本体的矩形 → 写进 [DockMetrics]
            onBounds = { b ->
                if (shellSize.height != 0 && b.height > 0f) {
                    with(density) {
                        DockMetrics.update(
                            topInsetDp = (shellSize.height - b.top).toDp(),
                            centerOffsetDp = (b.center.x - shellSize.width / 2f).toDp(),
                        )
                    }
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 22.dp)
        )
    }
}

/**
 * 顶部拖拽条高度。
 *
 * 无边框窗口没有标题栏可拖，`Main.kt` 会在这里铺一条拖拽手势区。壳里留同样高度的空白，
 * 避免拖拽条压住页面内容。
 *
 * 实测窗口的部分太窄，扩大能拖拽的范围」→ 18dp 提到 **32dp**。
 * 代价是页面顶栏要一起加高（[app.gamanga.desktop.ui.library.BookshelfScreen] 的 TopBar 84dp），
 * 否则搜索框会被拖拽条压住一半。
 */
internal val DragStripHeight = 36.dp

/** 底部为浮空 dock 让出的高度：dock 自身 60 + 底距 22 + 呼吸 6。 */
internal val DockReservedHeight = 88.dp

/**
 * dock 的**实测几何**。
 *
 * ## 为什么改成实测
 *
 * 用户第三次报「多选的取消 / 删除两个圆钮跑到菜单栏后面被遮住、也没和菜单栏中心对齐」。
 * 前两次修的都是**手算的常量**（`DockReservedHeight + Space.Md` / `DockCenterOffsetX = 32dp`），
 * 而常量只要和 dock 的真实尺寸有一点偏差（dock 高度、底距、左侧推荐按钮的尺寸/间距），
 * 浮层就会偏——这已经是本项目「位置只该有一处定义」那条教训的第二次复发了。
 *
 * 现在由 [BottomDock] 在布局完成后把**真实矩形**写进来（[topInset] / [centerOffsetX]），
 * 书架页的多选工具条、封面提示条、回撤条全部读这里：
 * - 纵向：`bottom = topInset + gap` → 永远在 dock 上方；
 * - 横向：`offset(x = centerOffsetX)` → 永远和 dock 同一条中心线。
 *
 * dock 尺寸再改（加按钮、改内边距）也不用动调用点。
 */
internal object DockMetrics {

    /** dock 顶边距窗口底的距离（dp）。未测量前退回 [DockReservedHeight]。 */
    var topInset by mutableStateOf(DockReservedHeight)
        private set

    /** dock 视觉中心相对窗口中心的横向偏移（dp，右为正）。 */
    var centerOffsetX by mutableStateOf(0.dp)
        private set

    /** 浮层（多选条 / 提示条 / 回撤条）该留的底部内边距：dock 顶边再往上 [Tokens.Space.Xl]。 */
    val floatingBottom: Dp get() = topInset + Tokens.Space.Xl

    internal fun update(topInsetDp: Dp, centerOffsetDp: Dp) {
        topInset = topInsetDp
        centerOffsetX = centerOffsetDp
    }
}

// ---- dock 尺寸常量（气泡定位要靠它们算，改一处要一起改）----
private val DockButtonSize = 44.dp
private val DockGap = 6.dp
private val DockPadding = 8.dp
private val DockStep = DockButtonSize + DockGap                             // = 50dp

/** 窗口关闭键：无底圆圈，触碰时旋转一整圈，移开反向转回，按下微缩；二级页返回主页模式显示中性主色并标注「返回主页」。 */
@Composable
private fun WindowCloseButton(
    onClose: () -> Unit,
    returnsHome: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()

    // 关闭图标悬停旋转一圈；二级页返回图标保持水平方向不旋转。
    // CONSTRAINT: 帧率级动画 State 延后到 graphicsLayer 阶段读取，避免悬停/按下每帧触发重组。
    val rotationState = rememberPacedFloatState(
        targetValue = if (!returnsHome && hovered && !reduced) 360f else 0f,
        durationMs = 420,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val scaleState = rememberPacedFloatState(
        targetValue = when {
            reduced -> 1f
            pressed -> 0.88f
            hovered -> 1.12f
            else -> 1f
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val activeTint = if (returnsHome) Tokens.Color.TextPrimary else Tokens.Color.Danger
    val tintState = rememberPacedColorState(
        targetValue = if (hovered || pressed) activeTint else Tokens.Color.TextTertiary,
        durationMs = 140,
        reduced = reduced,
    )

    Box(
        modifier
            .size(32.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .clip(CircleShape)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (returnsHome) DockIcons.ArrowLeft else DockIcons.Close,
            contentDescription = if (returnsHome) "返回" else "关闭程序",
            tint = tintState.value,
            modifier = Modifier
                .size(16.dp)
                .graphicsLayer { rotationZ = rotationState.value },
        )
    }
}

/**
 * 底部浮空菜单：**宽度固定** 260dp，5 个纯图标按钮位置恒定。
 *
 * 选中项名称显示在 dock **上方的浮标**里（不是撑宽 dock）——见文件头第 3 条约束。
 *
 * 名称的显示规则：
 * - **只有点击后才出现**，不再跟着选中态常驻；
 * - 出现后 **[BUBBLE_VISIBLE_MS] = 1 秒自动消失**；
 * - **没有外框/底色/阴影**，文字直接浮在页面上；
 * - 字号 26sp，字体是内置的得意黑（[SignatureFont]，可商用 OFL）。
 */
@Composable
private fun BottomDock(
    selected: NavItem,
    onSelect: (NavItem) -> Unit,
    localLibraryOpen: Boolean = false,
    onOpenLocalLibrary: () -> Unit = {},
    appMode: AppModeSettings = AppModeSettings(),
    browseSwitcherOpen: Boolean = false,
    onSetBrowseSwitcherOpen: (Boolean) -> Unit = {},
    /** 胶囊本体的窗口矩形（用来量浮层让位，见 [DockMetrics]）。 */
    onBounds: (androidx.compose.ui.geometry.Rect) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val visibleItems = remember(appMode) { visibleDockItemsFor(appMode) }
    val dockWidth = DockPadding * 2 +
        DockButtonSize * visibleItems.size +
        DockGap * (visibleItems.size - 1).coerceAtLeast(0)
    // 下载中状态：dock 的「下载」图标要变成动的。
    // 仅当存在未被暂停的 QUEUED / DOWNLOADING 任务时才显示下载动效；
    // 全部暂停或所有活跃任务都被单话暂停时，不显示下载中动效。
    val downloadTasks by app.gamanga.desktop.data.AppGraph.downloadManager.tasks.collectAsState()
    val pausedDownloadTasks by app.gamanga.desktop.data.AppGraph.downloadManager.pausedTasks.collectAsState()
    val allDownloadsPaused by app.gamanga.desktop.data.AppGraph.downloadManager.pausedState.collectAsState()
    val filteredDownloadTasks = remember(downloadTasks, appMode.pureLocalMode) {
        app.gamanga.desktop.core.filterDownloadTasksForMode(downloadTasks, appMode.pureLocalMode)
    }
    val downloading = remember(filteredDownloadTasks, pausedDownloadTasks, allDownloadsPaused) {
        isDockDownloading(filteredDownloadTasks, pausedDownloadTasks, allDownloadsPaused)
    }
    val hasPausedActiveDownloads = remember(filteredDownloadTasks, pausedDownloadTasks, allDownloadsPaused) {
        hasPausedActiveDownloadTasks(filteredDownloadTasks, pausedDownloadTasks, allDownloadsPaused)
    }
    val completedDownloadIds = remember(filteredDownloadTasks) {
        filteredDownloadTasks.values
            .asSequence()
            .filter { it.status == app.gamanga.desktop.data.DownloadStatus.COMPLETED }
            .map { it.id }
            .toSet()
    }

    // 「正在搜索 / 刚搜完」：dock 的**浏览**按钮要跟着动
    val searchPhase by app.gamanga.desktop.ui.search.SearchStatus.phase.collectAsState()
    var searchDone by remember { mutableStateOf(false) }
    LaunchedEffect(searchPhase) {
        if (searchPhase == app.gamanga.desktop.ui.search.SearchStatus.Phase.Done) {
            searchDone = true
            // 「打勾时图标背景颜色从 UI 蓝渐变成绿色然后再过 2 秒渐变回来」
            delay(2_000)
            searchDone = false
            app.gamanga.desktop.ui.search.SearchStatus.idle()
        } else {
            searchDone = false
        }
    }

    // 「刚下载完」状态：仅当本轮下载中确实有任务新进入 COMPLETED 且全部队列结束时，才触发 5 秒绿色打勾；
    // 取消、删除、暂停或全部失败导致队列清空时不触发打勾。
    var showDone by remember { mutableStateOf(false) }
    var doneSeq by remember { mutableIntStateOf(0) }
    var doneTracker by remember { mutableStateOf(DockDownloadDoneState()) }
    LaunchedEffect(downloading, hasPausedActiveDownloads, completedDownloadIds) {
        val next = reduceDockDownloadDoneState(
            prev = doneTracker,
            downloading = downloading,
            completedIds = completedDownloadIds,
            hasPausedActive = hasPausedActiveDownloads,
        )
        doneTracker = next
        if (downloading) {
            showDone = false
        } else if (next.shouldTriggerDone) {
            doneSeq++
        }
    }
    LaunchedEffect(doneSeq) {
        if (doneSeq > 0) {
            showDone = true
            delay(5_000)
            showDone = false
        }
    }

    // 浮标要显示哪个名字 / 是否可见 / 第几次触发（自增用来重置 1 秒计时）
    var bubbleItem by remember { mutableStateOf(NavItem.LIBRARY) }
    var bubbleVisible by remember { mutableStateOf(false) }
    var bubbleSeq by remember { mutableIntStateOf(0) }
    var lastBrowseOrDiscover by remember { mutableStateOf(NavItem.BROWSE) }
    LaunchedEffect(selected) {
        if (selected == NavItem.BROWSE || selected == NavItem.DISCOVER) {
            lastBrowseOrDiscover = selected
        }
    }

    LaunchedEffect(bubbleSeq) {
        if (bubbleSeq > 0) {
            delay(BUBBLE_VISIBLE_MS)
            bubbleVisible = false
        }
    }

    // 浮标左边缘 = 按钮中心 − 半个浮标宽；按钮中心 = padding + i*step + 半个按钮
    val reduced = LocalReduceMotion.current
    val bubbleWidth = 80.dp
    val bubbleSlot = if (bubbleItem == NavItem.DISCOVER) NavItem.BROWSE else bubbleItem
    val bubbleIndex = visibleItems.indexOf(bubbleSlot).coerceAtLeast(0)
    val bubbleX = DockPadding + DockStep * bubbleIndex + DockButtonSize / 2 - bubbleWidth / 2
    val xState = rememberPacedFloatState(
        targetValue = bubbleX.value,
        durationMs = 200,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    // 出现/消失：淡入 + 从 92% 放大 + 从下方 6dp 浮上来（减弱动效时直接瞬显瞬隐，无缩放与位移）
    val appearState = rememberPacedFloatState(
        targetValue = if (bubbleVisible && !browseSwitcherOpen) 1f else 0f,
        durationMs = 220,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    var suppressPopupExit by remember { mutableStateOf(false) }
    LaunchedEffect(browseSwitcherOpen) {
        if (browseSwitcherOpen) {
            suppressPopupExit = false
        }
    }
    val popupAppearAnim = remember { Animatable(0f) }
    LaunchedEffect(browseSwitcherOpen, reduced, suppressPopupExit) {
        if (browseSwitcherOpen) {
            suppressPopupExit = false
            if (reduced) {
                popupAppearAnim.snapTo(1f)
            } else {
                // 从主按钮背后探出位无缝接管起飞，避免从中心缩回或凭空淡入
                if (popupAppearAnim.value < 0.30f) {
                    popupAppearAnim.snapTo(0.31f)
                }
                popupAppearAnim.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(
                        durationMillis = 320,
                        easing = androidx.compose.animation.core.CubicBezierEasing(0.22f, 1f, 0.36f, 1f),
                    ),
                )
            }
        } else {
            if (reduced || suppressPopupExit) {
                popupAppearAnim.snapTo(0f)
            } else {
                popupAppearAnim.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(
                        durationMillis = 240,
                        easing = androidx.compose.animation.core.CubicBezierEasing(0.4f, 0f, 0.2f, 1f),
                    ),
                )
            }
        }
    }
    val popupAppear = popupAppearAnim.value
    val liftPx = with(LocalDensity.current) { 6.dp.toPx() }
    val browseIndex = visibleItems.indexOf(NavItem.BROWSE)
    val popupDiagDx = 24.dp
    val popupDiagDy = 54.dp
    val popupDiagDxPx = with(LocalDensity.current) { popupDiagDx.toPx() }
    val popupDiagDyPx = with(LocalDensity.current) { popupDiagDy.toPx() }

    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        // 推荐按钮：在 dock 框外最前面，受「显示 Bangumi 推荐页」开关控制
        if (appMode.showRecommend) {
            RecommendButton(
                active = selected == NavItem.RECOMMEND,
                onClick = {
                    onSetBrowseSwitcherOpen(false)
                    onSelect(NavItem.RECOMMEND)
                },
            )
        }
        Box {
        // 浮标：只有文字，没有外框/底色/阴影
        Box(
            Modifier
                .offset { IntOffset(xState.value.dp.roundToPx(), (-(30 + 8)).dp.roundToPx()) }
                .width(bubbleWidth)
                .height(30.dp)
                .graphicsLayer {
                    val a = appearState.value
                    alpha = a
                    val s = if (reduced) 1f else 0.92f + 0.08f * a
                    scaleX = s
                    scaleY = s
                    translationY = if (reduced) 0f else (1f - a) * liftPx
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = bubbleItem.label,
                color = Tokens.Color.TextPrimary,
                fontSize = 26.sp,
                fontFamily = SignatureFont,
                maxLines = 1,
            )
        }

        // 浏览 / 发现共用一级入口：点击当前已选中按钮时，从主圆背后的探出位沿同一直线滑出另一模式圆形按钮，
        // 并在弹出圆形正上方浮现手写体名字气泡；点击弹出圆钮即覆盖切到对应页面。
        if (browseIndex >= 0 && (browseSwitcherOpen || (!suppressPopupExit && popupAppear > 0.01f))) {
            val altItem = if (selected == NavItem.DISCOVER) NavItem.BROWSE else NavItem.DISCOVER
            val popupShadowBleed = 24.dp
            val browseCenterX = DockPadding + DockStep * browseIndex + DockButtonSize / 2
            val popupCircleX = browseCenterX + popupDiagDx - DockButtonSize / 2
            val popupCircleY = DockPadding - popupDiagDy
            val popupLabelX = browseCenterX + popupDiagDx - bubbleWidth / 2
            val popupLabelY = popupCircleY - 30.dp - 4.dp
            val popupInteraction = remember { MutableInteractionSource() }
            val popupHovered by popupInteraction.collectIsHoveredAsState()
            val popupHoverBg = Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)

            // 弹出圆形正上方的模式名称气泡（沿用 Dock 浮标手写体风格）
            Box(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(0, 0) {
                            placeable.placeRelative(0, 0)
                        }
                    }
                    .offset(x = popupLabelX, y = popupLabelY)
                    .width(bubbleWidth)
                    .height(30.dp)
                    .graphicsLayer {
                        val labelProgress = ((popupAppear - 0.35f) / 0.65f).coerceIn(0f, 1f)
                        alpha = if (reduced) popupAppear.coerceIn(0f, 1f) else labelProgress
                        val s = if (reduced) 1f else 0.90f + 0.10f * labelProgress
                        scaleX = s
                        scaleY = s
                        translationX = if (reduced) 0f else -(1f - labelProgress) * popupDiagDxPx * 0.35f
                        translationY = if (reduced) 0f else (1f - labelProgress) * liftPx * 1.5f
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = altItem.label,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 26.sp,
                    fontFamily = SignatureFont,
                    maxLines = 1,
                )
            }

            // CONSTRAINT: graphicsLayer 在 alpha < 1f 时会按布局尺寸分配离屏合成层并裁切超界阴影；
            // 外层以 0x0 布局零占位防撑高 Dock，同时预留 popupShadowBleed 内边距包裹带 shadow 的圆钮，确保阴影柔和无硬边裁剪。
            Box(
                modifier = Modifier
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(0, 0) {
                            placeable.placeRelative(0, 0)
                        }
                    }
                    .offset(
                        x = popupCircleX - popupShadowBleed,
                        y = popupCircleY - popupShadowBleed,
                    )
                    .graphicsLayer {
                        val p = popupAppear.coerceIn(0f, 1f)
                        // 位于主按钮背面：滑出期保持不透明实心，仅完全缩回主圆后方时淡出，营造真实从背面弹出的观感
                        alpha = if (reduced) p else (p / 0.10f).coerceIn(0f, 1f)
                        val s = if (reduced) 1f else 0.91f + 0.09f * ((p - 0.31f) / 0.69f).coerceIn(0f, 1f)
                        scaleX = s
                        scaleY = s
                        translationX = if (reduced) 0f else -(1f - p) * popupDiagDxPx
                        translationY = if (reduced) 0f else (1f - p) * popupDiagDyPx
                    }
                    .padding(popupShadowBleed),
            ) {
                Box(
                    modifier = Modifier
                        .size(DockButtonSize)
                        .softCircleShadow(elevation = Tokens.Elevation.Overlay)
                        .clip(CircleShape)
                        .background(if (popupHovered) popupHoverBg else Tokens.Color.BgElevatedSolid)
                        .border(1.dp, Tokens.Color.BorderHairline, CircleShape)
                        .hoverable(popupInteraction)
                        .testTag("dock-browse-discover-popup")
                        .clickable(
                            enabled = browseSwitcherOpen,
                            interactionSource = popupInteraction,
                            indication = null,
                        ) {
                            suppressPopupExit = true
                            onSetBrowseSwitcherOpen(false)
                            onSelect(altItem)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = altItem.icon,
                        contentDescription = altItem.label,
                        tint = Tokens.Color.TextPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // dock 本体：按当前模式可见项数固定宽度，不随选中态变化；
        // CONSTRAINT: 用带 shape 的 background/border 代替外层 clip，避免浏览/发现按钮右上角探出的大半圆提示和覆盖切换动效被胶囊边缘裁切。
        Row(
            Modifier
                .onGloballyPositioned { onBounds(it.boundsInRoot()) }
                .width(dockWidth)
                .height(DockButtonSize + DockPadding * 2)
                .softDropShadow(elevation = Tokens.Elevation.Overlay, cornerRadius = Tokens.Radius.Capsule)
                .background(Tokens.Color.BgElevatedSolid, RoundedCornerShape(Tokens.Radius.Capsule))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(Tokens.Radius.Capsule))
                .padding(horizontal = DockPadding, vertical = DockPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(DockGap),
        ) {
            visibleItems.forEach { item ->
                key(item) {
                    val isBrowseSlot = item == NavItem.BROWSE
                    val displayItem = if (isBrowseSlot) {
                        if (selected == NavItem.BROWSE || selected == NavItem.DISCOVER) {
                            selected
                        } else {
                            lastBrowseOrDiscover
                        }
                    } else {
                        item
                    }
                    val isActive = if (isBrowseSlot) {
                        selected == NavItem.BROWSE || selected == NavItem.DISCOVER
                    } else {
                        item == selected
                    }
                    DockButton(
                        item = displayItem,
                        active = isActive,
                        hasStackedMode = isBrowseSlot,
                        stackedPopupOpen = isBrowseSlot && browseSwitcherOpen,
                        downloading = downloading && item == NavItem.DOWNLOADS,
                        searching = searchPhase == app.gamanga.desktop.ui.search.SearchStatus.Phase.Searching &&
                            isBrowseSlot,
                        // 下载完成 / 搜索完成都走同一套「绿底打勾」
                        done = (showDone && item == NavItem.DOWNLOADS) ||
                            (searchDone && isBrowseSlot),
                        onClick = {
                            if (isBrowseSlot) {
                                if (selected == NavItem.BROWSE || selected == NavItem.DISCOVER) {
                                    bubbleVisible = false
                                    onSetBrowseSwitcherOpen(!browseSwitcherOpen)
                                } else {
                                    onSetBrowseSwitcherOpen(false)
                                    onSelect(displayItem)
                                    bubbleItem = displayItem
                                    bubbleVisible = true
                                    bubbleSeq++
                                }
                            } else {
                                onSetBrowseSwitcherOpen(false)
                                onSelect(item)
                                // 名字只在「点了」之后出现，1 秒后自动消失
                                bubbleItem = item
                                bubbleVisible = true
                                bubbleSeq++
                            }
                        },
                    )
                }
            }
        }
        }
        // 正常模式下在 dock 框外最右侧保留独立的本地书库圆钮（可在设置中隐藏）；纯本地模式已将本地书库内嵌进 dock
        if (app.gamanga.desktop.core.isLocalLibraryDockButtonVisible(appMode)) {
            LocalLibraryDockButton(
                active = localLibraryOpen,
                onClick = {
                    onSetBrowseSwitcherOpen(false)
                    onOpenLocalLibrary()
                },
            )
        }
    }
}

/** dock 框内的 5 个导航项（推荐在框外，不在此列）。 */
private val DockItems = NavItem.entries.filter { it != NavItem.RECOMMEND }

/**
 * 推荐按钮（实测）。
 *
 * | 状态 | 表现 |
 * |---|---|
 * | 常态 | 白底圆 + 细边，**没有波浪** |
 * | 点击 | 水位从**最底部**涨满（波浪形式） |
 * | 在推荐页 | 水位**常驻 1.0**，颜色固定在柔和色板里的一个色（= 搜索键按住时的效果） |
 */
@Composable
private fun RecommendButton(active: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()

    val reduced = LocalReduceMotion.current
    val levelState = rememberPacedFloatState(
        targetValue = if (active || pressed) 1f else 0f,
        durationMs = 525,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val waveActive by remember(active, pressed, reduced) {
        derivedStateOf { (active || pressed) && levelState.value < 0.99f && !reduced }
    }
    val amplitudeState = rememberPacedFloatState(
        targetValue = if (waveActive) 0.04f else 0f,
        durationMs = 420,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    // CONSTRAINT: 悬停反馈改用节流 GPU graphicsLayer 缩放 + 静态高斯阴影，避免 240Hz 整窗重绘与 SkShadowUtils 重网格化。
    val scaleState = rememberPacedFloatState(
        targetValue = when {
            reduced -> 1f
            pressed -> 0.96f
            hovered -> 1.05f
            else -> 1f
        },
        durationMs = 180,
        reduced = reduced,
    )
    val tint by rememberPacedColorState(
        targetValue = when {
            active && reduced -> Tokens.Color.OnAccent
            active -> Color.White
            else -> Tokens.Color.TextSecondary
        },
        durationMs = 180,
        reduced = reduced,
    )
    val phaseState = rememberWavePhaseState(active = waveActive)
    val fillState = rememberCyclingColorState(active = waveActive, stepMs = 1600L)
    val fullyFilled by remember(active, pressed, reduced) {
        derivedStateOf {
            (reduced && (active || pressed)) || (!reduced && levelState.value >= 0.999f && amplitudeState.value <= 0.001f)
        }
    }

    Box(
        Modifier
            .size(52.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .softCircleShadow(
                elevation = 6.dp,
                color = Color(0x28000000),
            )
            .clip(CircleShape)
            // CONSTRAINT: 满水态去掉底层深色 BgElevatedSolid 与细描边，防止深色模式下 Skia 圆形边缘抗锯齿渗出黑边。
            .background(
                when {
                    fullyFilled -> Color.Transparent
                    reduced && hovered && !active -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.BgElevatedSolid
                },
            )
            .border(1.dp, if (fullyFilled) Color.Transparent else Tokens.Color.BorderHairline, CircleShape)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (reduced) {
            if (active || pressed) {
                Box(Modifier.fillMaxSize().background(Tokens.Color.Accent))
            }
        } else {
            WaveFill(
                level = 0f,
                levelProvider = { levelState.value },
                phase = 0f,
                phaseProvider = { phaseState.value },
                amplitude = 0f,
                amplitudeProvider = { amplitudeState.value },
                colorProvider = { fillState.value },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Icon(
            imageVector = DockIcons.Sparkle,
            contentDescription = "推荐",
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

/** 底部栏最右侧独立的本地书库圆钮，视觉与动效完全镜像对齐左侧推荐按钮。 */
@Composable
private fun LocalLibraryDockButton(active: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()

    val reduced = LocalReduceMotion.current
    val levelState = rememberPacedFloatState(
        targetValue = if (active || pressed) 1f else 0f,
        durationMs = 525,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val waveActive by remember(active, pressed, reduced) {
        derivedStateOf { (active || pressed) && levelState.value < 0.99f && !reduced }
    }
    val amplitudeState = rememberPacedFloatState(
        targetValue = if (waveActive) 0.04f else 0f,
        durationMs = 420,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    // CONSTRAINT: 悬停反馈改用节流 GPU graphicsLayer 缩放 + 静态高斯阴影，避免 240Hz 整窗重绘与 SkShadowUtils 重网格化。
    val scaleState = rememberPacedFloatState(
        targetValue = when {
            reduced -> 1f
            pressed -> 0.96f
            hovered -> 1.05f
            else -> 1f
        },
        durationMs = 180,
        reduced = reduced,
    )
    val tint by rememberPacedColorState(
        targetValue = when {
            active && reduced -> Tokens.Color.OnAccent
            active -> Color.White
            else -> Tokens.Color.TextSecondary
        },
        durationMs = 180,
        reduced = reduced,
    )
    val phaseState = rememberWavePhaseState(active = waveActive)
    val fillState = rememberCyclingColorState(active = waveActive, stepMs = 1600L)
    val fullyFilled by remember(active, pressed, reduced) {
        derivedStateOf {
            (reduced && (active || pressed)) || (!reduced && levelState.value >= 0.999f && amplitudeState.value <= 0.001f)
        }
    }

    Box(
        Modifier
            .size(52.dp)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .softCircleShadow(
                elevation = 6.dp,
                color = Color(0x28000000),
            )
            .clip(CircleShape)
            // CONSTRAINT: 满水态去掉底层深色 BgElevatedSolid 与细描边，防止深色模式下 Skia 圆形边缘抗锯齿渗出黑边。
            .background(
                when {
                    fullyFilled -> Color.Transparent
                    reduced && hovered && !active -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.BgElevatedSolid
                },
            )
            .border(1.dp, if (fullyFilled) Color.Transparent else Tokens.Color.BorderHairline, CircleShape)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (reduced) {
            if (active || pressed) {
                Box(Modifier.fillMaxSize().background(Tokens.Color.Accent))
            }
        } else {
            WaveFill(
                level = 0f,
                levelProvider = { levelState.value },
                phase = 0f,
                phaseProvider = { phaseState.value },
                amplitude = 0f,
                amplitudeProvider = { amplitudeState.value },
                colorProvider = { fillState.value },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Icon(
            imageVector = DockIcons.Folder,
            contentDescription = "书库浏览器",
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}


/**
 * 单个 dock 按钮：水位波浪三态。
 *
 * - **常态**：无波浪，灰图标；
 * - **悬停**：蓝色波浪在图标中间流动（水位 42%，图标在水面之上）；
 * - **点击/选中**：水位拉满 → 纯蓝圆 + 白色图标。
 */
@Composable
private fun DockButton(
    item: NavItem,
    active: Boolean,
    hasStackedMode: Boolean = false,
    stackedPopupOpen: Boolean = false,
    downloading: Boolean,
    /** 正在搜索（只给「浏览」按钮用）：图标脉冲 + 循环色波浪，和下载的上下浮动区分开。 */
    searching: Boolean,
    done: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()

    val reduced = LocalReduceMotion.current
    val dragController = LocalShelfDragDrop.current
    val isFavoriteTarget = item == NavItem.FAVORITES
    val isDropAvailable = isFavoriteTarget && dragController?.isDragging == true
    val isDropHovered = isFavoriteTarget && dragController?.hoveredTarget == ShelfDropTarget.FavoriteDock
    if (isFavoriteTarget) {
        DisposableEffect(dragController) {
            onDispose {
                dragController?.unregisterTarget(ShelfDropTarget.FavoriteDock)
            }
        }
    }
    val dropScaleState = rememberPacedFloatState(
        targetValue = if (isDropHovered && !reduced) 1.12f else 1f,
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val flooded = active || pressed
    // CONSTRAINT: 下列所有水位/振幅/呼吸/弹跳/切换 State 均延后到 WaveFill provider 与 graphicsLayer 读取，
    // 保证悬停、下载、搜索与切换动画期间 DockButton 零组合阶段重组。
    val levelState = rememberPacedFloatState(
        targetValue = when {
            flooded -> 1f
            hovered && !reduced -> 0.42f
            else -> 0f
        },
        durationMs = 400,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    // ---- 下载中动效----
    // 「图标变成能动的下载按钮动效」+「图标背景为鼠标碰到按钮那样的中间开始波浪」+
    // 「颜色是搜索按钮点击按住时的那几个柔和颜色」。
    // 水位固定 0.55（比 hover 的 0.42 高一点，能看出「在忙」），颜色从柔和色板里随机挑一个。
    // 颜色要**流动**，不是随机定一色（「波浪没有变色，而是一个随机颜色的单色」）
    // 用 State + colorProvider：换色只重绘不重组（否则每 1.4 秒整颗按钮重组 = 卡一下）
    // 下载 / 搜索共用这套「忙碌」表现
    val busy = downloading || searching
    val downloadColorState = rememberCyclingColorState(active = busy && !flooded)
    // 完成态：进场 320ms（干脆），**退场 700ms + 缓出**（    // 「完成时的动效转换太过生硬」——上一版进退都是 400ms 线性，绿底「啪」地消失）
    val doneLevelState = rememberPacedFloatState(
        targetValue = if (done) 1f else 0f,
        durationMs = if (done) 320 else 700,
        easing = if (done) Tokens.Motion.DrawerEasing else FastOutSlowInEasing,
        reduced = reduced,
    )
    // 水位：
    // - 下载中 → 固定 0.55（「有活儿在跑」的稳定水位）
    // - **搜索中 → 呼吸 0.30 ↔ 0.72**（「搜索中的特效还是像鼠标碰到按钮时的
    //   中间波浪带颜色变化」——hover 是固定的 0.42，所以搜索必须用「会呼吸的水位」区分开）
    val busyLevelState = rememberPacedFloatState(
        targetValue = if (busy && !flooded) 1f else 0f,
        durationMs = 520,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val breathState = androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    androidx.compose.runtime.LaunchedEffect(reduced, searching, done) {
        if (reduced || !searching || done) {
            breathState.floatValue = 0f
            return@LaunchedEffect
        }
        val stepMs = 50L
        var p = 0f
        while (true) {
            kotlinx.coroutines.delay(stepMs)
            p = (p + stepMs / 1500f) % 1f
            breathState.floatValue = p
        }
    }
    val bouncePhaseState = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    val bounceActive = !reduced && downloading && !done
    LaunchedEffect(bounceActive) {
        if (!bounceActive) {
            bouncePhaseState.floatValue = 0f
            return@LaunchedEffect
        }
        val stepMs = 28L
        var p = 0f
        while (true) {
            delay(stepMs)
            p = (p + stepMs / 1100f) % 1f
            bouncePhaseState.floatValue = p
        }
    }

    // 波浪只在「没被水淹没」时才流动——满水时再晃就是水面抖，很脏
    val phaseState = rememberWavePhaseState(active = (hovered || busy) && !flooded)
    // amplitude **必须动画过渡**：上一版直接按 hover 赋 0/0.05，鼠标一碰水面起伏瞬间从 0
    // 跳到 5% —— 那就是的「还是有跳动，没有连贯」。相位连续不代表振幅连续。
    val amplitudeState = rememberPacedFloatState(
        targetValue = when {
            reduced -> 0f
            hovered && !flooded -> 0.05f
            busy && !flooded -> 0.035f
            else -> 0f
        },
        durationMs = 420,
        easing = Tokens.Motion.DrawerEasing,
        reduced = reduced,
    )
    val tint by rememberPacedColorState(
        // done 时整颗按钮被绿底淹满，图标必须转白；选中态跟随 OnAccent 适配薄荷绿等高明度主色
        targetValue = when {
            isDropHovered -> FavoriteActiveTint
            done -> Color.White
            flooded -> Tokens.Color.OnAccent
            else -> Tokens.Color.TextSecondary
        },
        durationMs = 180,
        reduced = reduced,
    )

    // ---- 完成态：蓝 ⇄ 绿 的颜色渐变 + 图标弹簧互换----
    //
    //
    // 旧实现的两个毛病：
    // 1. 图标是 `if (done) Check else icon` —— **硬切**，一帧内换完，所以「死硬」；
    // 2. 绿色是**另一层 WaveFill 铺上去**的，颜色从蓝到绿也是硬切（绿层水位涨起来而已），
    //    而且它声明在蓝色层**下面**，蓝层满水时其实盖住了绿层。
    //
    // 现在：底色只有一层，颜色由 rememberPacedColorState 在蓝/绿之间过渡；
    // 图标是「放大镜缩小淡出 + 打勾放大淡入」，两者**反向旋转 80°**，用 spring 收尾带一点回弹。
    val doneColor = rememberPacedColorState(
        targetValue = if (done) Tokens.Color.Success else Tokens.Color.Accent,
        durationMs = if (done) 420 else 700,
        easing = if (done) Tokens.Motion.DrawerEasing else FastOutSlowInEasing,
        reduced = reduced,
    )
    val swapState = animateFloatAsState(
        targetValue = if (done) 1f else 0f,
        animationSpec = Tokens.Motion.springOrSnap(reduced, dampingRatio = 0.62f, stiffness = Spring.StiffnessMediumLow),
        label = "dockIconSwap",
    )

    val dropBgColorState = rememberPacedColorState(
        targetValue = if (isDropHovered) FavoriteActiveTint.copy(alpha = 0.18f) else FavoriteActiveTint.copy(alpha = 0f),
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    val dropBorderColor by rememberPacedColorState(
        targetValue = when {
            isDropHovered -> FavoriteActiveTint
            isDropAvailable -> FavoriteActiveTint.copy(alpha = 0.35f)
            else -> FavoriteActiveTint.copy(alpha = 0f)
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )

    // 浏览 / 发现共用槽位：悬停时右上角探出明显的大半圆提示；切换时由斜右上方滑落覆盖原按钮
    val stackedAltItem = if (item == NavItem.DISCOVER) NavItem.BROWSE else NavItem.DISCOVER
    var prevModeItem by remember { mutableStateOf(item) }
    var outgoingModeItem by remember { mutableStateOf<NavItem?>(null) }
    var suppressHoverPeekAfterSwap by remember { mutableStateOf(false) }
    val modeSwapAnim = remember { Animatable(1f) }
    val isPendingModeSwap = hasStackedMode && prevModeItem != item
    LaunchedEffect(hovered) {
        if (!hovered) {
            suppressHoverPeekAfterSwap = false
        }
    }
    LaunchedEffect(item, hasStackedMode, reduced) {
        val previous = prevModeItem
        if (hasStackedMode && previous != item) {
            suppressHoverPeekAfterSwap = hovered
            if (reduced) {
                outgoingModeItem = null
                modeSwapAnim.snapTo(1f)
                prevModeItem = item
            } else {
                outgoingModeItem = previous
                modeSwapAnim.snapTo(0f)
                prevModeItem = item
                try {
                    modeSwapAnim.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(
                            durationMillis = 420,
                            easing = androidx.compose.animation.core.CubicBezierEasing(0.22f, 1f, 0.36f, 1f),
                        ),
                    )
                } finally {
                    if (outgoingModeItem == previous) {
                        outgoingModeItem = null
                    }
                }
            }
        } else {
            prevModeItem = item
        }
    }
    val isModeSwapping = hasStackedMode && (outgoingModeItem != null || isPendingModeSwap)
    // CONSTRAINT: 切换期间与切换刚结束（鼠标尚未移出）禁止触发悬停外探，避免切页后无操作时自己弹一下触碰态再收回；
    // 弹出层展开时立即交由弹出圆钮无缝接管，不再出现双圆重影。
    val stackedPeekState = rememberPacedFloatState(
        targetValue = when {
            !hasStackedMode || !active || stackedPopupOpen || isModeSwapping -> 0f
            hovered && !suppressHoverPeekAfterSwap -> 1f
            else -> 0.28f
        },
        durationMs = 260,
        easing = androidx.compose.animation.core.CubicBezierEasing(0.22f, 1f, 0.36f, 1f),
        reduced = reduced || isModeSwapping || stackedPopupOpen,
    )
    val showStackedPeek by remember(hasStackedMode, isModeSwapping, stackedPopupOpen) {
        derivedStateOf { hasStackedMode && !isModeSwapping && !stackedPopupOpen && stackedPeekState.value > 0.01f }
    }
    val showDownloadWave by remember(reduced) {
        derivedStateOf { !reduced && busyLevelState.value > 0.001f }
    }
    val showMainWave by remember(reduced) {
        derivedStateOf { !reduced && (levelState.value > 0.001f || doneLevelState.value > 0.001f) }
    }
    val showMainIcon by remember { derivedStateOf { swapState.value < 0.999f } }
    val showCheckIcon by remember { derivedStateOf { swapState.value > 0.001f } }
    val coverDxPx = with(LocalDensity.current) { 24.dp.toPx() }
    val coverDyPx = with(LocalDensity.current) { 54.dp.toPx() }
    // 与弹出方向 (24, -54) 严格共线，确保悬停探出位到弹出位在同一直线上无缝衔接
    val peekMaxDxPx = with(LocalDensity.current) { 7.5.dp.toPx() }
    val peekMaxDyPx = with(LocalDensity.current) { 17.dp.toPx() }

    // CONSTRAINT: 热区采集放在外层无变换 Box 上，避免内层 graphicsLayer 缩放触发 onGloballyPositioned 重注册与边缘抖动；
    // 拖拽期间禁用 hoverable 防止常规水波悬停动画与收藏投放高亮互相抢占导致闪烁。
    Box(
        Modifier
            .size(DockButtonSize)
            .then(
                if (isFavoriteTarget && dragController != null) {
                    Modifier.onGloballyPositioned { coords ->
                        dragController.registerTarget(ShelfDropTarget.FavoriteDock, coords.boundsInRoot())
                    }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center,
    ) {
        // 浏览 / 发现选中态：在主圆形背后沿弹出射线探出大半圆，明确提示下方隐藏着另一模式入口
        if (showStackedPeek) {
            Box(
                Modifier
                    .size(DockButtonSize - 4.dp)
                    .graphicsLayer {
                        val p = stackedPeekState.value.coerceIn(0f, 1.02f)
                        val s = 0.92f + 0.08f * p.coerceAtMost(1f)
                        scaleX = s
                        scaleY = s
                        translationX = peekMaxDxPx * p
                        translationY = -peekMaxDyPx * p
                        alpha = (0.45f + 0.55f * (p / 0.35f).coerceIn(0f, 1f))
                    }
                    .softCircleShadow(elevation = Tokens.Elevation.Card)
                    .clip(CircleShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(
                        width = 1.dp,
                        color = Tokens.Color.BorderHairline,
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = stackedAltItem.icon,
                    contentDescription = null,
                    tint = Tokens.Color.TextPrimary,
                    modifier = Modifier
                        .size(18.dp)
                        .graphicsLayer {
                            val iconAlpha = ((stackedPeekState.value - 0.32f) / 0.50f).coerceIn(0f, 1f)
                            alpha = iconAlpha
                        },
                )
            }
        }
        // 切换瞬间：旧模式主圆留在原位轻微缩小淡出，等待右上角新圆覆盖上来
        if (isModeSwapping) {
            val outgoing = if (isPendingModeSwap) prevModeItem else outgoingModeItem
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val t = if (isPendingModeSwap) 0f else modeSwapAnim.value
                        val s = 1f - 0.16f * t
                        scaleX = s
                        scaleY = s
                        alpha = (1f - t).coerceIn(0f, 1f)
                    }
                    .clip(CircleShape)
                    .background(doneColor.value),
                contentAlignment = Alignment.Center,
            ) {
                if (outgoing != null) {
                    Icon(
                        imageVector = outgoing.icon,
                        contentDescription = null,
                        tint = Tokens.Color.OnAccent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val t = if (isPendingModeSwap) 0f else if (isModeSwapping) modeSwapAnim.value else 1f
                    val swapScale = if (isModeSwapping) 0.94f + 0.06f * t else 1f
                    val dropScale = dropScaleState.value
                    scaleX = dropScale * swapScale
                    scaleY = dropScale * swapScale
                    if (isModeSwapping) {
                        // 新模式圆形从斜右上方弹出位顺滑落回并覆盖到主圆位
                        translationX = (1f - t) * coverDxPx
                        translationY = -(1f - t) * coverDyPx
                    }
                }
                .clip(CircleShape)
                .drawBehind { drawRect(dropBgColorState.value) }
                .then(
                    if (dropBorderColor.alpha > 0.001f) {
                        Modifier.border(1.5.dp, dropBorderColor, CircleShape)
                    } else {
                        Modifier
                    }
                )
            .then(
                if (reduced && !isDropHovered) {
                    val staticBg = when {
                        done -> Tokens.Color.Success
                        flooded -> Tokens.Color.Accent
                        busy -> Tokens.Color.AccentSoft
                        hovered && !isDropAvailable -> Tokens.Color.HoverNeutral
                        else -> Color.Transparent
                    }
                    Modifier.background(staticBg)
                } else {
                    Modifier
                }
            )
            .then(if (!isDropAvailable) Modifier.hoverable(interaction) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (!reduced) {
            // 下载中的水在下面（流动的柔和色），常态/完成的水在上面——
            // 两层叠着，选中下载页时仍然看得出「正在下载」
            if (showDownloadWave) {
                WaveFill(
                    level = 0f,
                    levelProvider = {
                        val factor = if (searching && !reduced) {
                            val breathWave = ((kotlin.math.sin(breathState.floatValue * 2.0 * Math.PI) + 1.0) / 2.0).toFloat()
                            0.30f + 0.42f * breathWave
                        } else {
                            0.55f
                        }
                        busyLevelState.value * factor
                    },
                    phase = 0f,
                    phaseProvider = { phaseState.value },
                    amplitude = 0f,
                    amplitudeProvider = { amplitudeState.value },
                    colorProvider = { downloadColorState.value },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 完成态整颗铺满（level 抬到 1），颜色由 doneColor 渐变；其余情况就是原来的水位
            if (showMainWave) {
                WaveFill(
                    level = 0f,
                    levelProvider = { maxOf(levelState.value, doneLevelState.value) },
                    phase = 0f,
                    phaseProvider = { phaseState.value },
                    amplitude = 0f,
                    amplitudeProvider = { amplitudeState.value },
                    // draw 阶段取色：颜色动画每帧都在变，在 compose 层读会每帧重组整颗按钮
                    colorProvider = { doneColor.value },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        // 图标：放大镜 ⇄ 打勾（减弱动效时直接静态切换，无旋转缩放动画）
        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            if (reduced) {
                Icon(
                    imageVector = if (done) DockIcons.Check else item.icon,
                    contentDescription = item.label,
                    tint = when {
                        isDropHovered -> FavoriteActiveTint
                        done -> Color.White
                        flooded -> Tokens.Color.OnAccent
                        busy -> Tokens.Color.Indicator
                        else -> Tokens.Color.TextSecondary
                    },
                    modifier = Modifier.size(20.dp),
                )
            } else {
                if (showMainIcon) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.label,
                        tint = tint,
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer {
                                val swap = swapState.value
                                val breathPhase = if (searching && !done) breathState.floatValue else 0f
                                val breathWave = if (searching && !done) {
                                    ((kotlin.math.sin(breathPhase * 2.0 * Math.PI) + 1.0) / 2.0).toFloat()
                                } else {
                                    0f
                                }
                                val iconScale = if (searching && !done) (1f + breathWave * 0.12f - 0.06f) else 1f
                                val iconRotate = if (searching && !done) {
                                    (kotlin.math.sin(breathPhase * 2.0 * Math.PI) * 12.0).toFloat()
                                } else {
                                    0f
                                }
                                val iconDy = if (bounceActive) {
                                    (kotlin.math.sin(bouncePhaseState.floatValue * 2.0 * Math.PI) * 2.5).toFloat()
                                } else {
                                    0f
                                }
                                alpha = 1f - swap
                                // 搜索中还有脉冲/摆动，完成时这两项自然收敛到 0
                                val s = (1f - 0.42f * swap) * iconScale
                                scaleX = s
                                scaleY = s
                                rotationZ = iconRotate - 80f * swap
                                translationY = iconDy
                            },
                    )
                }
                if (showCheckIcon) {
                    Icon(
                        imageVector = DockIcons.Check,
                        contentDescription = item.label,
                        tint = Color.White,
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer {
                                val swap = swapState.value
                                alpha = swap
                                val s = 0.55f + 0.45f * swap
                                scaleX = s
                                scaleY = s
                                // 从另一侧转进来，和放大镜的退出方向对称
                                rotationZ = 80f * (1f - swap)
                            },
                    )
                }
            }
        }
    }
    }
}

/** 菜单栏下载键是否应展示「下载中」动效：存在未暂停的排队/下载中任务时为 true，全部暂停时不播放动效。 */
internal fun isDockDownloading(
    tasks: Map<String, app.gamanga.desktop.data.DownloadTask>,
    pausedTasks: Set<String>,
    allPaused: Boolean,
): Boolean {
    if (allPaused) return false
    return tasks.values.any { task ->
        (task.status == app.gamanga.desktop.data.DownloadStatus.QUEUED ||
            task.status == app.gamanga.desktop.data.DownloadStatus.DOWNLOADING) &&
            task.id !in pausedTasks
    }
}

/** 是否存在处于暂停态的未完成任务（用于阻止暂停中断批次时误触发绿色完成打勾）。 */
internal fun hasPausedActiveDownloadTasks(
    tasks: Map<String, app.gamanga.desktop.data.DownloadTask>,
    pausedTasks: Set<String>,
    allPaused: Boolean,
): Boolean = tasks.values.any { task ->
    (task.status == app.gamanga.desktop.data.DownloadStatus.QUEUED ||
        task.status == app.gamanga.desktop.data.DownloadStatus.DOWNLOADING) &&
        (allPaused || task.id in pausedTasks)
}

internal data class DockDownloadDoneState(
    val batchActive: Boolean = false,
    val baselineCompletedIds: Set<String> = emptySet(),
    val lastCompletedIds: Set<String> = emptySet(),
    val shouldTriggerDone: Boolean = false,
)

/**
 * 归约 Dock 下载完成打勾状态：
 * - 单话下载完成、多话排队全部下载完成、或仅剩暂停任务时活跃下载全部完成 → 触发绿色打勾；
 * - 取消、删除、全部失败或用户在下载中途主动点暂停（本帧无新完成任务）导致归零 → 不触发打勾。
 */
internal fun reduceDockDownloadDoneState(
    prev: DockDownloadDoneState,
    downloading: Boolean,
    completedIds: Set<String>,
    @Suppress("UNUSED_PARAMETER") hasPausedActive: Boolean = false,
): DockDownloadDoneState = when {
    downloading && !prev.batchActive -> DockDownloadDoneState(
        batchActive = true,
        baselineCompletedIds = completedIds,
        lastCompletedIds = completedIds,
        shouldTriggerDone = false,
    )
    downloading -> prev.copy(
        lastCompletedIds = completedIds,
        shouldTriggerDone = false,
    )
    prev.batchActive -> {
        val anyCompletedInBatch = completedIds.any { it !in prev.baselineCompletedIds }
        val justCompletedNow = completedIds.any { it !in prev.lastCompletedIds }
        DockDownloadDoneState(
            batchActive = false,
            baselineCompletedIds = completedIds,
            lastCompletedIds = completedIds,
            // 仅在活跃队列归零当帧确实产生新完成任务时打勾：
            // 覆盖单话完成、多话排队全部完成、以及仅剩暂停任务时活跃下载完成；
            // 同时彻底避免「前序完成 + 末尾取消/失败/点暂停归零」误打勾。
            shouldTriggerDone = anyCompletedInBatch && justCompletedNow,
        )
    }
    else -> prev.copy(
        baselineCompletedIds = completedIds,
        lastCompletedIds = completedIds,
        shouldTriggerDone = false,
    )
}
