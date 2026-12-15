package app.gamanga.desktop.ui.reader

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.translate.AiReasoningEffort
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.AiTranslateMode
import app.gamanga.desktop.core.translate.AiTranslateResult
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.ui.AppCompactDropdown
import app.gamanga.desktop.ui.AppDropdownOption
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.ui.recommend.primaryPress
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Cursor
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** 单页在翻译面板中的状态槽位（单页模式 1 个，双页模式按阅读顺序 2 个）。 */
internal data class PageTranslateSlot(
    val pageIndex: Int,
    val pageNumber: Int,
    val sideLabel: String? = null,
    val loading: Boolean = false,
    val timedOutPrompt: Boolean = false,
    val streamingThinking: String = "",
    val streamingRaw: String = "",
    val error: String? = null,
    val result: AiTranslateResult? = null,
) {
    val displayTitle: String
        get() = if (sideLabel != null) "第 $pageNumber 页（$sideLabel）" else "第 $pageNumber 页"
}

private fun shouldShowMultiSlotTabs(pageSlots: List<PageTranslateSlot>): Boolean {
    if (pageSlots.size < 2) return false
    return pageSlots.any { slot ->
        slot.loading ||
            slot.result != null ||
            slot.error != null ||
            slot.streamingThinking.isNotBlank() ||
            slot.streamingRaw.isNotBlank()
    }
}

private fun apiModelDisplayLabel(settings: AiTranslateSettings): String =
    (if (!settings.isFreeMode) settings.model else settings.savedApiModel)
        .trim()
        .ifBlank { settings.savedApiProvider.defaultModel }
        .ifBlank { "AI API 接口" }

/**
 * 阅读器 AI 工具宿主：聚合「超分辨率」与「AI 漫画翻译」，支持「完整面板 ↔ 迷你可拖动悬浮球」平滑缩放动效。
 */
@Composable
internal fun ReaderTranslateHost(
    settings: AiTranslateSettings,
    pageSlots: List<PageTranslateSlot>,
    backgroundTranslating: Boolean = false,
    pageCount: Int,
    readerMode: ReaderMode = ReaderMode.SINGLE,
    isDoublePage: Boolean,
    readingOrderRtl: Boolean,
    minimized: Boolean,
    continuousActive: Boolean,
    regionSelecting: Boolean,
    overlayOnPage: Boolean,
    upscaleEnabled: Boolean = false,
    upscaleModel: UpscaleModelId = UpscaleModelId.SPAN_2X,
    onSelectUpscale: (UpscaleModelId?) -> Unit = {},
    onToggleMinimized: () -> Unit,
    onToggleOverlayOnPage: () -> Unit,
    onSwitchTranslateMode: (useFree: Boolean) -> Unit,
    onChangeReasoningEffort: (AiReasoningEffort) -> Unit,
    onChangeTargetLang: (TranslateTargetLang) -> Unit,
    onChangeTextDirection: (TranslateTextDirection) -> Unit = {},
    onToggleContinuous: () -> Unit,
    onTogglePrefetchNext: () -> Unit,
    viewportSize: IntSize,
    onTranslateFullPage: (bypassCache: Boolean) -> Unit,
    onPauseContinuous: () -> Unit,
    onTranslateSingleSlot: (pageIndex: Int, bypassCache: Boolean) -> Unit,
    onCancelSingleSlot: (pageIndex: Int) -> Unit = {},
    onStartRegionSelect: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val anyLoading = pageSlots.any { it.loading } || backgroundTranslating

    Box(
        modifier = modifier.offset { IntOffset(dragOffset.x.roundToInt(), dragOffset.y.roundToInt()) },
        contentAlignment = Alignment.TopEnd,
    ) {
        AnimatedContent(
            targetState = minimized,
            transitionSpec = {
                if (!targetState) {
                    (fadeIn(tween(180)) + scaleIn(
                        initialScale = 0.72f,
                        transformOrigin = TransformOrigin(1f, 0f),
                        animationSpec = spring(dampingRatio = 0.80f, stiffness = 460f),
                    )) togetherWith (fadeOut(tween(110)) + scaleOut(
                        targetScale = 0.72f,
                        transformOrigin = TransformOrigin(1f, 0f),
                        animationSpec = tween(110),
                    ))
                } else {
                    (fadeIn(tween(150)) + scaleIn(
                        initialScale = 0.78f,
                        transformOrigin = TransformOrigin(1f, 0f),
                        animationSpec = spring(dampingRatio = 0.84f, stiffness = 500f),
                    )) togetherWith (fadeOut(tween(120)) + scaleOut(
                        targetScale = 0.72f,
                        transformOrigin = TransformOrigin(1f, 0f),
                        animationSpec = tween(120),
                    ))
                }
            },
            label = "readerTranslateMorph",
        ) { isBall ->
            if (isBall) {
                ReaderTranslateBall(
                    loading = anyLoading,
                    onDrag = { delta ->
                        if (viewportSize.width > 0 && viewportSize.height > 0) {
                            val ballPx = with(density) { 48.dp.toPx() }
                            val maxLeft = (viewportSize.width - ballPx - 24f).coerceAtLeast(0f)
                            val maxDown = (viewportSize.height - ballPx - 96f).coerceAtLeast(0f)
                            dragOffset = Offset(
                                x = (dragOffset.x + delta.x).coerceIn(-maxLeft, 12f),
                                y = (dragOffset.y + delta.y).coerceIn(-48f, maxDown),
                            )
                        } else {
                            dragOffset += delta
                        }
                    },
                    onExpand = onToggleMinimized,
                )
            } else {
                val targetWidthDp = if (shouldShowMultiSlotTabs(pageSlots)) 440.dp else 388.dp
                val panelWidthPx = with(density) { targetWidthDp.toPx() }
                ReaderTranslatePanel(
                    settings = settings,
                    pageSlots = pageSlots,
                    pageCount = pageCount,
                    readerMode = readerMode,
                    isDoublePage = isDoublePage,
                    readingOrderRtl = readingOrderRtl,
                    continuousActive = continuousActive,
                    regionSelecting = regionSelecting,
                    overlayOnPage = overlayOnPage,
                    upscaleEnabled = upscaleEnabled,
                    upscaleModel = upscaleModel,
                    onSelectUpscale = onSelectUpscale,
                    onMinimize = onToggleMinimized,
                    onToggleOverlayOnPage = onToggleOverlayOnPage,
                    onSwitchTranslateMode = onSwitchTranslateMode,
                    onChangeReasoningEffort = onChangeReasoningEffort,
                    onChangeTargetLang = onChangeTargetLang,
                    onChangeTextDirection = onChangeTextDirection,
                    onToggleContinuous = onToggleContinuous,
                    onTogglePrefetchNext = onTogglePrefetchNext,
                    onDrag = { delta ->
                        if (viewportSize.width > 0 && viewportSize.height > 0) {
                            val maxLeft = (viewportSize.width - panelWidthPx - 24f).coerceAtLeast(0f)
                            val maxDown = (viewportSize.height - 220f).coerceAtLeast(0f)
                            dragOffset = Offset(
                                x = (dragOffset.x + delta.x).coerceIn(-maxLeft, 24f),
                                y = (dragOffset.y + delta.y).coerceIn(-48f, maxDown),
                            )
                        } else {
                            dragOffset += delta
                        }
                    },
                    onTranslateFullPage = onTranslateFullPage,
                    onPauseContinuous = onPauseContinuous,
                    onTranslateSingleSlot = onTranslateSingleSlot,
                    onCancelSingleSlot = onCancelSingleSlot,
                    onStartRegionSelect = onStartRegionSelect,
                    onCancel = onCancel,
                    onClose = onClose,
                )
            }
        }
    }
}

/**
 * 收起态翻译球：仅支持自由拖动与点击展开，严格消费指针事件不穿透至漫画画布。
 */
@Composable
private fun ReaderTranslateBall(
    loading: Boolean,
    onDrag: (Offset) -> Unit,
    onExpand: () -> Unit,
) {
    val latestOnDrag by rememberUpdatedState(onDrag)
    val latestOnExpand by rememberUpdatedState(onExpand)
    val dragThresholdPx = with(LocalDensity.current) { 3.dp.toPx() }
    Box(
        Modifier
            .size(48.dp)
            .shadow(
                elevation = 14.dp,
                shape = CircleShape,
                clip = false,
                ambientColor = Color(0x28000000),
                spotColor = Color(0x40000000),
            )
            .clip(CircleShape)
            .background(Tokens.Color.ReaderSurface)
            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, CircleShape)
            .pointerHoverIcon(PointerIcon.Hand)
            .pointerInput(dragThresholdPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var moved = false
                    var totalDx = 0f
                    var totalDy = 0f
                    // CONSTRAINT: 宿主通过 .offset 移动自身时必须使用 positionChange()，且桌面端须用 3dp 极小拖动阈值并在首帧补齐累计位移，避免迟滞与抖动。
                    drag(down.id) { change ->
                        val delta = change.positionChange()
                        change.consume()
                        if (!moved) {
                            totalDx += delta.x
                            totalDy += delta.y
                            if (abs(totalDx) >= dragThresholdPx || abs(totalDy) >= dragThresholdPx) {
                                moved = true
                                latestOnDrag(Offset(totalDx, totalDy))
                            }
                        } else if (delta != Offset.Zero) {
                            latestOnDrag(delta)
                        }
                    }
                    if (!moved) {
                        latestOnExpand()
                    }
                }
            }
            .testTag("reader-translate-ball"),
        contentAlignment = Alignment.Center,
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(40.dp),
                strokeWidth = 2.dp,
                color = Tokens.Color.Indicator,
            )
        }
        Text(
            "AI",
            color = Tokens.Color.ReaderInkAccent,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            modifier = Modifier.semantics { contentDescription = "展开 AI 工具" },
        )
    }
}

/**
 * 阅读器可自由拖动的 AI 翻译浮层面板：
 * - 自动识别单页与双页模式，双页时分别展示两页的思考过程与译文；
 * - 内置「持续翻译」与「提前预译」（仅持续翻译开启时可用）；
 * - 顶栏支持收起为翻译球与关闭。
 */
@Composable
internal fun ReaderTranslatePanel(
    settings: AiTranslateSettings,
    pageSlots: List<PageTranslateSlot>,
    pageCount: Int,
    readerMode: ReaderMode = ReaderMode.SINGLE,
    isDoublePage: Boolean,
    readingOrderRtl: Boolean,
    continuousActive: Boolean,
    regionSelecting: Boolean,
    overlayOnPage: Boolean,
    upscaleEnabled: Boolean = false,
    upscaleModel: UpscaleModelId = UpscaleModelId.SPAN_2X,
    onSelectUpscale: (UpscaleModelId?) -> Unit = {},
    onMinimize: () -> Unit,
    onToggleOverlayOnPage: () -> Unit,
    onSwitchTranslateMode: (useFree: Boolean) -> Unit,
    onChangeReasoningEffort: (AiReasoningEffort) -> Unit,
    onChangeTargetLang: (TranslateTargetLang) -> Unit,
    onChangeTextDirection: (TranslateTextDirection) -> Unit = {},
    onToggleContinuous: () -> Unit,
    onTogglePrefetchNext: () -> Unit,
    onDrag: (Offset) -> Unit,
    onTranslateFullPage: (bypassCache: Boolean) -> Unit,
    onPauseContinuous: () -> Unit,
    onTranslateSingleSlot: (pageIndex: Int, bypassCache: Boolean) -> Unit,
    onCancelSingleSlot: (pageIndex: Int) -> Unit = {},
    onStartRegionSelect: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnDrag by rememberUpdatedState(onDrag)
    var showThinkingBox by remember { mutableStateOf(false) }
    var showItemsList by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf<String?>(null) }
    // 多页视图筛选（双页模式 / 条漫同屏多页）：-1 表示同屏全部，否则为对应 pageIndex
    var focusedPageIndex by remember { mutableIntStateOf(-1) }

    val hasTwoSlots = isDoublePage && pageSlots.size >= 2
    val hasMultiSlots = pageSlots.size >= 2
    val anyLoading = pageSlots.any { it.loading }
    val totalItemsCount = pageSlots.sumOf { it.result?.items?.size ?: 0 }
    val anyItems = totalItemsCount > 0
    val anyResult = pageSlots.any { it.result != null }
    val anyError = pageSlots.any { it.error != null }
    val anyThinkingOrRaw = pageSlots.any { slot ->
        slot.streamingThinking.isNotBlank() ||
            slot.streamingRaw.isNotBlank() ||
            slot.result?.thinking?.isNotBlank() == true ||
            slot.result?.rawText?.isNotBlank() == true
    }
    val showMultiSlotTabs = shouldShowMultiSlotTabs(pageSlots)

    LaunchedEffect(showMultiSlotTabs) {
        if (!showMultiSlotTabs) {
            focusedPageIndex = -1
        }
    }

    LaunchedEffect(pageSlots.map { it.pageIndex }) {
        copiedNotice = null
        if (focusedPageIndex != -1 && pageSlots.none { it.pageIndex == focusedPageIndex }) {
            focusedPageIndex = -1
        }
    }

    LaunchedEffect(pageSlots.map { it.result }) {
        copiedNotice = null
        val emptyWithOutput = pageSlots.any { s ->
            val r = s.result
            r != null && r.items.isEmpty() && (r.thinking.isNotBlank() || r.rawText.isNotBlank())
        }
        if (emptyWithOutput) {
            showThinkingBox = true
        }
    }

    fun copyToClipboard(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }

    val panelWidth by animateDpAsState(
        targetValue = if (showMultiSlotTabs) 440.dp else 388.dp,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f),
        label = "translatePanelWidth",
    )
    val shape = RoundedCornerShape(Tokens.Radius.Drawer)
    val displaySlots = remember(pageSlots, focusedPageIndex, showMultiSlotTabs) {
        if (!showMultiSlotTabs || focusedPageIndex == -1) pageSlots
        else pageSlots.filter { it.pageIndex == focusedPageIndex }.ifEmpty { pageSlots }
    }

    val modeTagLabel = when (readerMode) {
        ReaderMode.VERTICAL -> "条漫"
        ReaderMode.DOUBLE -> "双页"
        ReaderMode.SINGLE -> "单页"
    }

    val headerPageText = remember(pageSlots, pageCount, readerMode, isDoublePage, readingOrderRtl) {
        if (pageCount <= 0 || pageSlots.isEmpty()) ""
        else when (readerMode) {
            ReaderMode.VERTICAL -> {
                if (pageSlots.size >= 2) {
                    "第 ${pageSlots.first().pageNumber}-${pageSlots.last().pageNumber}/$pageCount 页 · 条漫"
                } else {
                    "第 ${pageSlots.first().pageNumber}/$pageCount 页 · 条漫"
                }
            }
            ReaderMode.DOUBLE -> {
                if (pageSlots.size >= 2) {
                    val dir = if (readingOrderRtl) "右→左" else "左→右"
                    "第 ${pageSlots.first().pageNumber}-${pageSlots.last().pageNumber}/$pageCount 页 · 双页 $dir"
                } else {
                    "第 ${pageSlots.first().pageNumber}/$pageCount 页 · 双页"
                }
            }
            ReaderMode.SINGLE -> "第 ${pageSlots.first().pageNumber}/$pageCount 页 · 单页"
        }
    }

    Column(
        modifier
            .width(panelWidth)
            .heightIn(min = 180.dp, max = 660.dp)
            .shadow(
                elevation = 20.dp,
                shape = shape,
                clip = false,
                ambientColor = Color(0x1F000000),
                spotColor = Color(0x33000000),
            )
            .clip(shape)
            .background(Tokens.Color.ReaderSurface)
            .border(1.dp, Tokens.Color.ReaderSurfaceBorder, shape)
            // 吞掉面板空白区域的点击，避免穿透至底层漫画翻页或显隐菜单
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                }
            }
            .padding(14.dp)
            .testTag("reader-translate-panel"),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // 顶栏（按住整条标题栏可任意拖动）
        Row(
            Modifier
                .fillMaxWidth()
                .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)))
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        latestOnDrag(dragAmount)
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Tokens.Color.AccentSoft)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "AI",
                    color = Tokens.Color.ReaderInkAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.4.sp,
                )
            }
            Spacer(Modifier.width(7.dp))
            Text(
                "AI 工具",
                color = Tokens.Color.ReaderInk,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            if (headerPageText.isNotEmpty()) {
                Text(
                    headerPageText,
                    color = Tokens.Color.ReaderInkSecondary,
                    fontSize = 11.sp,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
            }
            // 收起为 AI 悬浮球按钮
            Box(
                Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .primaryPress(onMinimize)
                    .testTag("reader-translate-minimize-btn"),
                contentAlignment = Alignment.Center,
            ) {
                val minIconInk = Tokens.Color.ReaderInkSecondary
                Canvas(Modifier.size(11.dp)) {
                    drawLine(
                        color = minIconInk,
                        start = Offset(1f, size.height / 2f),
                        end = Offset(size.width - 1f, size.height / 2f),
                        strokeWidth = 1.6.dp.toPx(),
                    )
                }
            }
            Spacer(Modifier.width(2.dp))
            Box(
                Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .primaryPress(onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    DockIcons.Close,
                    contentDescription = "关闭并暂停 AI 翻译",
                    tint = Tokens.Color.ReaderInkSecondary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        // 分段 1：AI 漫画翻译（置顶；占剩余弹性高度并自带滚轮滚动条，确保底部超分卡永远不被遮挡）
        val bodyScroll = rememberScrollState()
        val apiModelLabel = apiModelDisplayLabel(settings)
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f, fill = false),
        ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(bodyScroll)
                .padding(end = if (bodyScroll.maxValue > 0) 8.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    DockIcons.Translate,
                    contentDescription = null,
                    tint = Tokens.Color.ReaderInkAccent,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    "AI 漫画翻译",
                    color = Tokens.Color.ReaderInk,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                when {
                    !settings.enabled -> "未启用"
                    settings.isFreeMode -> "免费翻译（B站）"
                    else -> apiModelLabel
                },
                color = Tokens.Color.ReaderInkSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 170.dp),
            )
        }

        when {
            !settings.enabled -> {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Tokens.Color.BgSunken)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "AI 漫画翻译尚未开启",
                        color = Tokens.Color.ReaderInk,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "可前往主界面「设置 → AI 与插件 → AI 漫画翻译」启用后使用。",
                        color = Tokens.Color.ReaderInkSecondary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                    )
                }
            }

            !settings.isReady -> {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Tokens.Color.BgSunken)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "尚未配置 AI API 翻译接口",
                        color = Tokens.Color.ReaderInk,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "可前往主界面「设置 → AI 与插件 → AI 漫画翻译」填写 API Key，或直接切换为免 Key 的免费翻译（B站）。",
                        color = Tokens.Color.ReaderInkSecondary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                    )
                    TranslateActionChip(
                        text = "切换为免费翻译（B站）",
                        primary = true,
                        enabled = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onSwitchTranslateMode(true) },
                    )
                }
            }

            else -> {
                // 操作按钮行：持续翻译运行中切换为「暂停持续翻译」，否则为整页/双页翻译
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (settings.continuousTranslate && continuousActive) {
                        TranslateActionChip(
                            text = "暂停持续翻译",
                            primary = false,
                            active = true,
                            enabled = true,
                            modifier = Modifier.weight(1f),
                            onClick = onPauseContinuous,
                        )
                    } else {
                        TranslateActionChip(
                            text = if (hasTwoSlots) "翻译双页" else AiTranslateMode.FULL_PAGE.label,
                            primary = true,
                            enabled = !anyLoading,
                            modifier = Modifier.weight(1f),
                            onClick = { onTranslateFullPage(anyResult) },
                        )
                    }
                    TranslateActionChip(
                        text = if (regionSelecting) "框选中…" else AiTranslateMode.REGION.label,
                        primary = false,
                        active = regionSelecting,
                        enabled = !anyLoading,
                        modifier = Modifier.weight(1f),
                        onClick = onStartRegionSelect,
                    )
                    if (anyLoading && !(settings.continuousTranslate && continuousActive)) {
                        TranslateActionChip(
                            text = "取消",
                            primary = false,
                            enabled = true,
                            onClick = onCancel,
                        )
                    }
                }

                // 分组设置卡：上行「译为 + 翻译引擎」，下行「思考强度 + 持续翻译 + 提前预译 + 原文切换」
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Tokens.Color.BgSunken)
                        .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "译为",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                        )
                        AppCompactDropdown(
                            selectedLabel = settings.targetLang.label,
                            enabled = !anyLoading,
                            maxTriggerWidth = 78.dp,
                            triggerFontSize = 11.sp,
                            triggerHorizontalPadding = 7.dp,
                            triggerVerticalPadding = 4.dp,
                            options = TranslateTargetLang.entries.map { lang ->
                                val selected = lang == settings.targetLang
                                AppDropdownOption(
                                    label = lang.label,
                                    selected = selected,
                                    onSelect = { if (!selected) onChangeTargetLang(lang) },
                                )
                            },
                        )
                        Text(
                            "排版",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                        )
                        AppCompactDropdown(
                            selectedLabel = settings.textDirection.label,
                            enabled = true,
                            maxTriggerWidth = 54.dp,
                            triggerFontSize = 11.sp,
                            triggerHorizontalPadding = 7.dp,
                            triggerVerticalPadding = 4.dp,
                            options = TranslateTextDirection.entries.map { dir ->
                                val selected = dir == settings.textDirection
                                AppDropdownOption(
                                    label = when (dir) {
                                        TranslateTextDirection.AUTO -> "自动（推荐）"
                                        TranslateTextDirection.VERTICAL -> "竖排（右→左）"
                                        TranslateTextDirection.HORIZONTAL -> "横排"
                                    },
                                    selected = selected,
                                    onSelect = { if (!selected) onChangeTextDirection(dir) },
                                )
                            },
                        )
                        Text(
                            "引擎",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                        )
                        AppCompactDropdown(
                            selectedLabel = if (settings.isFreeMode) "免费翻译(B站)" else apiModelLabel,
                            enabled = !anyLoading,
                            maxTriggerWidth = if (hasMultiSlots) 170.dp else 130.dp,
                            triggerFontSize = 11.sp,
                            triggerHorizontalPadding = 8.dp,
                            triggerVerticalPadding = 4.dp,
                            options = listOf(
                                AppDropdownOption(
                                    label = "免费翻译（B站）",
                                    selected = settings.isFreeMode,
                                    onSelect = { if (!settings.isFreeMode) onSwitchTranslateMode(true) },
                                ),
                                AppDropdownOption(
                                    label = apiModelLabel,
                                    selected = !settings.isFreeMode,
                                    onSelect = { if (settings.isFreeMode) onSwitchTranslateMode(false) },
                                ),
                            ),
                        )
                    }

                    HorizontalDivider(thickness = 0.5.dp, color = Tokens.Color.BorderHairline)

                    val currentEffort = settings.effectiveReasoningEffort
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "思考",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                        )
                        AppCompactDropdown(
                            selectedLabel = if (settings.isFreeMode) "关" else currentEffort.label,
                            enabled = !anyLoading && !settings.isFreeMode,
                            maxTriggerWidth = 56.dp,
                            triggerFontSize = 11.sp,
                            triggerHorizontalPadding = 8.dp,
                            triggerVerticalPadding = 4.dp,
                            options = AiReasoningEffort.entries.map { effort ->
                                val selected = effort == currentEffort
                                AppDropdownOption(
                                    label = when (effort) {
                                        AiReasoningEffort.OFF -> "关（最快）"
                                        AiReasoningEffort.LOW -> "低"
                                        AiReasoningEffort.MEDIUM -> "中"
                                        AiReasoningEffort.HIGH -> "高"
                                    },
                                    selected = selected,
                                    onSelect = { if (!selected) onChangeReasoningEffort(effort) },
                                )
                            },
                        )
                        MiniTogglePill(
                            label = "持续翻译",
                            active = settings.continuousTranslate,
                            onClick = onToggleContinuous,
                        )
                        MiniTogglePill(
                            label = "提前预译",
                            active = settings.effectivePrefetchNext,
                            enabled = settings.continuousTranslate,
                            onClick = onTogglePrefetchNext,
                        )
                        Spacer(Modifier.weight(1f))
                        if (anyItems) {
                            MiniTogglePill(
                                label = if (overlayOnPage) "看原文" else "看译文",
                                active = !overlayOnPage,
                                onClick = onToggleOverlayOnPage,
                            )
                        }
                    }
                }

        // 多页模式识别（双页模式 / 条漫同屏多页）：仅在翻译中或存在翻译缓存/报错时显示分段筛选条，空闲滑页隐藏
        if (showMultiSlotTabs) {
            val scrollableTabs = pageSlots.size >= 3
            val tabRowModifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Tokens.Color.BgSunken)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
                .padding(3.dp)
                .let { if (scrollableTabs) it.horizontalScroll(rememberScrollState()) else it }
            Row(
                tabRowModifier,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DualViewTab(
                    label = if (hasTwoSlots) "双页同览" else "同屏全部",
                    selected = focusedPageIndex == -1,
                    modifier = if (scrollableTabs) Modifier else Modifier.weight(1f),
                    onClick = { focusedPageIndex = -1 },
                )
                pageSlots.forEach { slot ->
                    val statusMark = when {
                        slot.loading -> "…"
                        slot.error != null -> "!"
                        slot.result != null -> " (${slot.result.items.size})"
                        else -> ""
                    }
                    DualViewTab(
                        label = "${slot.displayTitle}$statusMark",
                        selected = focusedPageIndex == slot.pageIndex,
                        modifier = if (scrollableTabs) Modifier else Modifier.weight(1f),
                        onClick = { focusedPageIndex = slot.pageIndex },
                    )
                }
            }
        }

        // 独立「思考过程与输出」折叠框：原始输出与思考直接收纳于此，并明确标注每页页码与当前模式（单页/双页/条漫）
        val thinkingSlots = remember(displaySlots) {
            displaySlots.filter { slot ->
                slot.loading ||
                    slot.streamingThinking.isNotBlank() ||
                    slot.streamingRaw.isNotBlank() ||
                    slot.result?.thinking?.isNotBlank() == true ||
                    slot.result?.rawText?.isNotBlank() == true
            }
        }
        if (anyThinkingOrRaw || anyLoading) {
            val slotsLoading = thinkingSlots.any { it.loading }
            val thinkingPageSummary = remember(thinkingSlots, displaySlots, modeTagLabel, showThinkingBox, slotsLoading) {
                val src = thinkingSlots.ifEmpty { displaySlots }
                val pageSpan = when {
                    src.isEmpty() -> ""
                    src.size == 1 -> src.first().displayTitle
                    else -> "第 ${src.first().pageNumber}-${src.last().pageNumber} 页"
                }
                val stateLabel = when {
                    slotsLoading -> "生成中…"
                    showThinkingBox -> "收起"
                    else -> "展开"
                }
                if (pageSpan.isNotEmpty()) "$pageSpan · $modeTagLabel · $stateLabel" else stateLabel
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Tokens.Color.BgSunken)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp)),
            ) {
                CollapsiblePanelBar(
                    title = "思考过程与输出",
                    badge = thinkingPageSummary,
                    expanded = showThinkingBox,
                    embeddedInCard = true,
                    onClick = { showThinkingBox = !showThinkingBox },
                )
                if (showThinkingBox) {
                    HorizontalDivider(thickness = 0.5.dp, color = Tokens.Color.BorderHairline)
                    if (thinkingSlots.isEmpty()) {
                        Text(
                            "当前页暂无思考或原始输出",
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.5.sp,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        )
                    } else {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            thinkingSlots.forEach { slot ->
                                key(slot.pageIndex) {
                                    val thinkingText = if (slot.loading) slot.streamingThinking else slot.result?.thinking.orEmpty()
                                    val rawText = if (slot.loading) slot.streamingRaw else slot.result?.rawText.orEmpty()
                                    val slotStatus = when {
                                        slot.loading -> if (slot.streamingRaw.isNotBlank()) "生成译文中…" else if (slot.streamingThinking.isNotBlank()) "思考中…" else "等待响应…"
                                        slot.result != null -> "${formatElapsedSeconds(slot.result.elapsedMs)} · ${slot.result.model}"
                                        else -> ""
                                    }
                                    LiveThinkingAndRawBox(
                                        pageLabel = "${slot.displayTitle} · $modeTagLabel",
                                        statusText = slotStatus,
                                        thinking = thinkingText,
                                        rawAnswer = rawText,
                                        streaming = slot.loading,
                                        showThinkingSection = settings.effectiveReasoningEffort != AiReasoningEffort.OFF || thinkingText.isNotBlank(),
                                        maxHeightDp = if (thinkingSlots.size >= 2) 140 else 190,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (anyItems) {
            CollapsiblePanelBar(
                title = "译文列表",
                badge = "$totalItemsCount 条",
                expanded = showItemsList,
                actionLabel = copiedNotice ?: "复制",
                onActionClick = {
                    val text = displaySlots.mapNotNull { slot ->
                        val items = slot.result?.items.orEmpty()
                        if (items.isEmpty()) null
                        else if (displaySlots.size >= 2) {
                            "[${slot.displayTitle}]\n" + items.joinToString("\n") { it.translated }
                        } else {
                            items.joinToString("\n") { it.translated }
                        }
                    }.joinToString("\n\n")
                    if (text.isNotBlank()) {
                        copyToClipboard(text)
                        copiedNotice = "已复制"
                    }
                },
                onClick = { showItemsList = !showItemsList },
            )
        }

        // 内容区：仅展示翻译状态、超时提示、错误及（展开后的）译文条目；思考与原始输出已独立收纳在上方折叠框
        val hasAnyContent = displaySlots.any { it.loading || it.error != null || it.result != null }
        if (!hasAnyContent) {
            Text(
                if (hasTwoSlots) "点击「翻译双页」同时翻译当前两页，或点击「框选区域」局部翻译。"
                else "点击「整页翻译」或「框选区域」开始翻译。",
                color = Tokens.Color.ReaderInkSecondary,
                fontSize = 11.5.sp,
            )
        } else {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                displaySlots.forEach { slot ->
                    PageSlotContentSection(
                        slot = slot,
                        showSlotHeader = hasMultiSlots,
                        showItemsList = showItemsList,
                        onCopyItem = { idx, text ->
                            copyToClipboard(text)
                            copiedNotice = if (hasMultiSlots) "已复制 P${slot.pageNumber} #$idx" else "已复制 #$idx"
                        },
                        onCopyPage = {
                            val txt = slot.result?.items.orEmpty().joinToString("\n") { it.translated }
                            if (txt.isNotBlank()) {
                                copyToClipboard(txt)
                                copiedNotice = "已复制第 ${slot.pageNumber} 页"
                            }
                        },
                        onRetranslatePage = {
                            onTranslateSingleSlot(slot.pageIndex, slot.result != null)
                        },
                        onCancelSingleSlot = {
                            onCancelSingleSlot(slot.pageIndex)
                        },
                    )
                }
            }
        }
            }
        }
        }
        if (bodyScroll.maxValue > 0) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(bodyScroll),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight(),
            )
        }
        }

        HorizontalDivider(thickness = 0.5.dp, color = Tokens.Color.BorderHairline)

        // 分段 2：AI 工具（超分辨率，常驻底部，关闭 AI 面板或翻译未开启时依然独立保留）
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Tokens.Color.BgSunken)
                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "AI 工具 · 超分辨率",
                    color = Tokens.Color.ReaderInk,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (upscaleEnabled) "已开启 · ${upscaleModel.shortLabel}" else "已关闭",
                    color = if (upscaleEnabled) Tokens.Color.ReaderInkAccent else Tokens.Color.ReaderInkSecondary,
                    fontSize = 11.sp,
                    fontWeight = if (upscaleEnabled) FontWeight.Medium else FontWeight.Normal,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AiSegmentOption(
                    label = "关闭",
                    selected = !upscaleEnabled,
                    modifier = Modifier.weight(1f),
                    onClick = { onSelectUpscale(null) },
                )
                UpscaleModelId.entries.forEach { model ->
                    AiSegmentOption(
                        label = model.shortLabel,
                        selected = upscaleEnabled && upscaleModel == model,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectUpscale(model) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DualViewTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        animationSpec = tween(120),
        label = "dualViewTabBg",
    )
    Box(
        modifier
            .height(26.dp)
            .clip(shape)
            .background(bg)
            .hoverable(interaction)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) Tokens.Color.OnAccent else Tokens.Color.ReaderInkSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PageSlotContentSection(
    slot: PageTranslateSlot,
    showSlotHeader: Boolean,
    showItemsList: Boolean,
    onCopyItem: (index: Int, translated: String) -> Unit,
    onCopyPage: () -> Unit,
    onRetranslatePage: () -> Unit,
    onCancelSingleSlot: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showSlotHeader) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Tokens.Color.BgSunken)
                    .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    slot.displayTitle,
                    color = Tokens.Color.ReaderInk,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                val metaText = when {
                    slot.loading -> if (slot.streamingRaw.isNotBlank()) "生成译文中…" else if (slot.streamingThinking.isNotBlank()) "思考中…" else "翻译中…"
                    slot.error != null -> "失败"
                    slot.result != null -> "${slot.result.items.size} 条 · ${formatElapsedSeconds(slot.result.elapsedMs)}"
                    else -> "待翻译"
                }
                Text(
                    metaText,
                    color = if (slot.error != null) Tokens.Color.Danger else Tokens.Color.ReaderInkSecondary,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (!slot.loading && slot.result?.items?.isNotEmpty() == true) {
                    Text(
                        "复制",
                        color = Tokens.Color.ReaderInkAccent,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable(onClick = onCopyPage),
                    )
                }
                if (!slot.loading) {
                    Text(
                        if (slot.result != null) "重译" else "翻译",
                        color = Tokens.Color.ReaderInkAccent,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.clickable(onClick = onRetranslatePage),
                    )
                }
            }
        }

        when {
            slot.loading -> {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Tokens.Color.BgSunken)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = Tokens.Color.Indicator,
                    )
                    Text(
                        if (slot.streamingRaw.isNotBlank()) "正在生成译文…" else if (slot.streamingThinking.isNotBlank()) "思考中…" else "翻译中…",
                        color = Tokens.Color.ReaderInk,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (slot.timedOutPrompt) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x1AF59E0B))
                            .border(1.dp, Color(0x55F59E0B), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Text(
                            "已等待超过 45 秒仍未完成翻译，可能是图片较大、CPU 负载高或网络较慢。",
                            color = Tokens.Color.ReaderInk,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            TranslateActionChip(
                                text = "重试",
                                primary = true,
                                enabled = true,
                                modifier = Modifier.weight(1f),
                                onClick = onRetranslatePage,
                            )
                            TranslateActionChip(
                                text = "超时取消",
                                primary = false,
                                enabled = true,
                                modifier = Modifier.weight(1f),
                                onClick = onCancelSingleSlot,
                            )
                        }
                    }
                }
            }

            slot.error != null -> Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x14E53935))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("翻译失败", color = Tokens.Color.Danger, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Text(slot.error, color = Tokens.Color.ReaderInk, fontSize = 11.5.sp, lineHeight = 16.sp)
            }

            slot.result != null -> {
                val res = slot.result
                if (!showSlotHeader) {
                    Text(
                        buildString {
                            append("${res.items.size} 条 · ${formatElapsedSeconds(res.elapsedMs)} · ${res.model}")
                            if (res.finishReason.equals("length", ignoreCase = true)) {
                                append(" · 已截断")
                            }
                        },
                        color = Tokens.Color.ReaderInkSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (res.items.isEmpty()) {
                    Text(
                        "未解析到有效译文，可展开上方「思考过程与输出」查看原始输出。",
                        color = Tokens.Color.ReaderInkSecondary,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                } else if (showItemsList) {
                    res.items.forEach { item ->
                        val kindTag = when (item.kind.lowercase()) {
                            "narration" -> "旁白"
                            "sfx" -> "拟声"
                            else -> null
                        }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Tokens.Color.BgSunken)
                                .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
                                .clickable { onCopyItem(item.index, item.translated) }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    "#${item.index}",
                                    color = Tokens.Color.ReaderInkAccent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (kindTag != null) {
                                    Text(
                                        kindTag,
                                        color = Tokens.Color.ReaderInkSecondary,
                                        fontSize = 10.5.sp,
                                    )
                                }
                            }
                            Text(
                                item.translated,
                                color = Tokens.Color.ReaderInk,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                            )
                            if (item.original.isNotBlank()) {
                                Text(
                                    item.original,
                                    color = Tokens.Color.ReaderInkSecondary,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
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
private fun LiveThinkingAndRawBox(
    pageLabel: String,
    statusText: String,
    thinking: String,
    rawAnswer: String,
    streaming: Boolean,
    showThinkingSection: Boolean = true,
    maxHeightDp: Int = 185,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(thinking.length, thinking.takeLast(32), rawAnswer.length, rawAnswer.takeLast(32)) {
        if (streaming && scroll.maxValue - scroll.value < 64) {
            scroll.scrollTo(scroll.maxValue)
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .border(1.dp, Tokens.Color.BorderHairline, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Tokens.Color.AccentSoft)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    pageLabel,
                    color = Tokens.Color.ReaderInkAccent,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
            if (statusText.isNotBlank()) {
                Text(
                    statusText,
                    color = Tokens.Color.ReaderInkSecondary,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp, max = maxHeightDp.dp)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showThinkingSection || thinking.isNotBlank()) {
                Text(
                    "思考过程",
                    color = Tokens.Color.ReaderInkSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                SelectionContainer {
                    Text(
                        thinking.ifBlank { if (streaming) "等待思考输出…" else "（无）" },
                        color = Tokens.Color.ReaderInkSecondary,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
            Text(
                "原始输出",
                color = Tokens.Color.ReaderInkSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            SelectionContainer {
                Text(
                    rawAnswer.ifBlank { if (streaming) "等待输出…" else "（无）" },
                    color = Tokens.Color.ReaderInk,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

private fun formatElapsedSeconds(elapsedMs: Long): String =
    String.format(Locale.US, "%.1fs", elapsedMs.coerceAtLeast(0L) / 1000.0)

/** 宽幅长条折叠栏：点击整条展开/收起思考或译文，统一 8dp 倒角与悬停反馈。 */
@Composable
private fun CollapsiblePanelBar(
    title: String,
    badge: String,
    expanded: Boolean,
    embeddedInCard: Boolean = false,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = if (hovered) {
            Tokens.Color.HoverCollapsible
        } else if (embeddedInCard) {
            Tokens.Color.HoverCollapsible.copy(alpha = 0f)
        } else {
            Tokens.Color.BgSunken
        },
        animationSpec = tween(120),
        label = "collapsiblePanelBarBg",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (embeddedInCard) Modifier.clip(RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp, bottomStart = if (expanded) 0.dp else 10.dp, bottomEnd = if (expanded) 0.dp else 10.dp)) else Modifier.clip(shape))
            .background(bg)
            .then(if (embeddedInCard) Modifier else Modifier.border(1.dp, Tokens.Color.BorderHairline, shape))
            .hoverable(interaction)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            color = Tokens.Color.ReaderInk,
            fontSize = 11.5.sp,
            fontWeight = if (expanded) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
        Text(
            text = badge,
            color = Tokens.Color.ReaderInkSecondary,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null && onActionClick != null) {
            Text(
                text = actionLabel,
                color = Tokens.Color.ReaderInkAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onActionClick)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
        Text(
            text = if (expanded) "▾" else "▸",
            color = Tokens.Color.ReaderInkSecondary,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun MiniTogglePill(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val isActive = active && enabled
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = when {
            isActive -> Tokens.Color.Accent
            hovered && enabled -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.BgElevatedSolid
        },
        animationSpec = tween(120),
        label = "miniTogglePillBg",
    )
    Box(
        Modifier
            .alpha(if (enabled) 1f else 0.48f)
            .clip(shape)
            .background(bg)
            .then(
                if (isActive) Modifier else Modifier.border(1.dp, Tokens.Color.BorderHairline, shape),
            )
            .hoverable(interaction, enabled = enabled)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (isActive) Tokens.Color.OnAccent else Tokens.Color.ReaderInkSecondary,
            fontSize = 11.sp,
            fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun TranslateActionChip(
    text: String,
    primary: Boolean,
    enabled: Boolean,
    active: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    val bg = when {
        !enabled -> Tokens.Color.BgSunken
        primary || active -> Tokens.Color.Accent
        else -> Tokens.Color.BgSunken
    }
    val fg = when {
        !enabled -> Tokens.Color.ReaderInkTertiary
        primary || active -> Tokens.Color.OnAccent
        else -> Tokens.Color.ReaderInk
    }
    Box(
        modifier
            .height(30.dp)
            .clip(shape)
            .background(bg)
            .then(if (enabled) Modifier.primaryPress(onClick) else Modifier)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 绑定在漫画单页画布内部（与 RemoteImage 同尺寸同坐标系）的沉浸式抹除+译文覆盖层：
 * - 缩放、平移、条漫滚动或放大后局部超出视口时均与原图 100% 锁定同步；
 * - 左键按住单个译文气泡时临时隐藏该气泡（透视原文），松开左键立即恢复显示，且全程消费指针事件不触发翻页或菜单。
 */
@Composable
internal fun PageBubbleOverlay(
    items: List<AiTranslateItem>,
    textDirection: TranslateTextDirection = TranslateTextDirection.AUTO,
    targetLang: TranslateTargetLang = TranslateTargetLang.ZH_CN,
    modifier: Modifier = Modifier,
) {
    val positioned = remember(items) { items.filter { it.box != null } }
    if (positioned.isEmpty()) return
    var peekingIndex by remember(items) { mutableStateOf<Int?>(null) }

    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val pageTextMeasurer = rememberTextMeasurer(cacheSize = 128)
        val pageW = with(density) { maxWidth.toPx() }
        val pageH = with(density) { maxHeight.toPx() }
        if (pageW < 16f || pageH < 16f) return@BoxWithConstraints

        var inpaintBitmaps by remember(positioned) { mutableStateOf<Map<Int, ImageBitmap>>(emptyMap()) }
        LaunchedEffect(positioned) {
            val targets = positioned.mapNotNull { item ->
                item.inpaintPatchPath?.let { item.index to it }
            }
            if (targets.isEmpty()) {
                inpaintBitmaps = emptyMap()
            } else {
                inpaintBitmaps = withContext(Dispatchers.IO) {
                    val map = HashMap<Int, ImageBitmap>(targets.size)
                    targets.forEach { (idx, path) ->
                        val file = java.io.File(path)
                        if (file.isFile) {
                            runCatching {
                                org.jetbrains.skia.Image.makeFromEncoded(file.readBytes()).use { it.toComposeImageBitmap() }
                            }.getOrNull()?.let { map[idx] = it }
                        }
                    }
                    map
                }
            }
        }

        // 第一层：按气泡形态精准贴合抹除原文（非白底优先贴 LaMa 擦除图，封闭白气泡走 drawOval，开放文字走紧凑圆角矩形）
        Canvas(Modifier.fillMaxSize()) {
            positioned.forEach { item ->
                if (peekingIndex == item.index) return@forEach
                val b = item.box ?: return@forEach
                val bg = Color(item.bgColorArgb)
                val x = (b.left * size.width).coerceIn(0f, size.width)
                val y = (b.top * size.height).coerceIn(0f, size.height)
                val w = (b.width * size.width).coerceAtLeast(16f).coerceAtMost(size.width - x)
                val h = (b.height * size.height).coerceAtLeast(14f).coerceAtMost(size.height - y)
                val patchBmp = inpaintBitmaps[item.index]
                if (patchBmp != null) {
                    drawImage(
                        image = patchBmp,
                        dstOffset = IntOffset(x.roundToInt(), y.roundToInt()),
                        dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
                    )
                } else if (item.isOval) {
                    drawOval(
                        color = bg,
                        topLeft = Offset(x, y),
                        size = Size(w, h),
                    )
                } else {
                    val r = (minOf(w, h) * 0.14f).coerceIn(3f, 8f)
                    drawRoundRect(
                        color = bg,
                        topLeft = Offset(x, y),
                        size = Size(w, h),
                        cornerRadius = CornerRadius(r, r),
                    )
                }
            }
        }

        // 第二层：原位排版译文（按气泡形态留出内边距，按住左键临时隐藏透视原文）
        positioned.forEach { item ->
            val b = item.box ?: return@forEach
            key(item.index, b) {
                val leftPx = (b.left * pageW).coerceIn(0f, (pageW - 18f).coerceAtLeast(0f))
                val topPx = (b.top * pageH).coerceIn(0f, (pageH - 16f).coerceAtLeast(0f))
                val widthPx = (b.width * pageW).coerceAtLeast(22f).coerceAtMost(pageW - leftPx)
                val heightPx = (b.height * pageH).coerceAtLeast(16f).coerceAtMost(pageH - topPx)
                val widthDp = with(density) { widthPx.toDp() }
                val heightDp = with(density) { heightPx.toDp() }

                val padH = if (item.isOval) (widthDp * 0.11f).coerceIn(4.dp, 12.dp) else 3.dp
                val padV = if (item.isOval) (heightDp * 0.08f).coerceIn(3.dp, 10.dp) else 2.dp
                val usableW = (widthDp.value - padH.value * 2f).coerceAtLeast(14f)
                val usableH = (heightDp.value - padV.value * 2f).coerceAtLeast(14f)
                val useVertical = shouldUseVerticalLayout(
                    direction = textDirection,
                    targetLang = targetLang,
                    text = item.translated,
                    boxWidthPx = widthPx,
                    boxHeightPx = heightPx,
                )
                val verticalLayout = if (useVertical) {
                    remember(item.translated, usableW, usableH) {
                        layoutVerticalBubble(item.translated, usableW, usableH)
                    }
                } else {
                    null
                }
                val fittedSp = verticalLayout?.fontSizeSp
                    ?: fitHorizontalBubbleFontSp(item.translated, usableW, usableH)

                Box(
                    Modifier
                        .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                        .size(width = widthDp, height = heightDp)
                        // CONSTRAINT: 必须以 items、item.index 与 box 为 key 重建指针手势并消费全链路事件；
                        // 仅按 item.index 为 key 时翻页后复用旧协程会写入上一页已失效的 peekingIndex，导致左键隐藏无反应。
                        .pointerInput(items, item.index, b) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                peekingIndex = item.index
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        change.consume()
                                        if (!change.pressed) break
                                    }
                                } finally {
                                    if (peekingIndex == item.index) peekingIndex = null
                                }
                            }
                        }
                        .padding(horizontal = padH, vertical = padV),
                    contentAlignment = Alignment.Center,
                ) {
                    if (peekingIndex != item.index) {
                        val bubbleFont = AppFont.MangaBubble ?: AppFont.Ui
                        val inkColor = Color(item.inkColorArgb)
                        val isEmphasis = item.kind.equals("sfx", ignoreCase = true) ||
                            item.translated.contains('!') ||
                            item.translated.contains('！')
                        val weight = if (isEmphasis || item.inpaintPatchPath != null || !item.isOval) {
                            FontWeight.SemiBold
                        } else {
                            FontWeight.Medium
                        }
                        val lineH = (fittedSp * 1.22f).sp
                        val needsHalo = item.inpaintPatchPath != null || !item.isOval
                        val haloColor = if (inkColor.luminance() < 0.45f) {
                            Color(0xE8FFFFFF)
                        } else {
                            Color(0xD8141418)
                        }
                        val strokePx = with(density) { (fittedSp * 0.14f).coerceIn(1.2f, 2.8f).dp.toPx() }
                        if (verticalLayout != null) {
                            VerticalBubbleText(
                                layout = verticalLayout,
                                textMeasurer = pageTextMeasurer,
                                inkColor = inkColor,
                                haloColor = if (needsHalo) haloColor else null,
                                haloStrokePx = strokePx,
                                fontFamily = bubbleFont,
                                fontWeight = weight,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            if (needsHalo) {
                                Text(
                                    text = item.translated,
                                    color = haloColor,
                                    fontSize = fittedSp.sp,
                                    lineHeight = lineH,
                                    fontFamily = bubbleFont,
                                    fontWeight = weight,
                                    letterSpacing = 0.25.sp,
                                    textAlign = TextAlign.Center,
                                    overflow = TextOverflow.Ellipsis,
                                    style = TextStyle(
                                        drawStyle = Stroke(width = strokePx, join = StrokeJoin.Round),
                                    ),
                                )
                            }
                            Text(
                                text = item.translated,
                                color = inkColor,
                                fontSize = fittedSp.sp,
                                lineHeight = lineH,
                                fontFamily = bubbleFont,
                                fontWeight = weight,
                                letterSpacing = 0.25.sp,
                                textAlign = TextAlign.Center,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 竖排漫画对白气泡绘制器（右到左列、竖排标点字形、句逗号偏右上、纵中横与 90° 西文旋转、可选白边描边）。
 */
@Composable
private fun VerticalBubbleText(
    layout: VerticalBubbleLayout,
    textMeasurer: TextMeasurer,
    inkColor: Color,
    haloColor: Color?,
    haloStrokePx: Float,
    fontFamily: FontFamily?,
    fontWeight: FontWeight,
    modifier: Modifier = Modifier,
) {
    val baseStyle = TextStyle(
        color = inkColor,
        fontSize = layout.fontSizeSp.sp,
        fontFamily = fontFamily,
        fontWeight = fontWeight,
    )
    val tcyStyle = baseStyle.copy(fontSize = (layout.fontSizeSp * 0.80f).sp)
    val rotStyle = baseStyle.copy(fontSize = (layout.fontSizeSp * 0.86f).sp)
    val haloStroke = haloColor?.let { Stroke(width = haloStrokePx, join = StrokeJoin.Round) }

    Canvas(modifier) {
        val cols = layout.columns
        if (cols.isEmpty() || size.width <= 1f || size.height <= 1f) return@Canvas
        val cellPx = layout.fontSizeSp.sp.toPx() * 1.12f
        val colPitchPx = layout.fontSizeSp.sp.toPx() * 1.28f
        val totalW = cols.size * colPitchPx
        val startRightX = (size.width + totalW) / 2f - colPitchPx / 2f

        cols.forEachIndexed { colIdx, col ->
            val colCenterX = startRightX - colIdx * colPitchPx
            val colHeightPx = col.sumOf { (it.verticalCells * cellPx).toDouble() }.toFloat()
            var cursorY = ((size.height - colHeightPx) / 2f).coerceAtLeast(0f)

            col.forEach { token ->
                val tokenH = token.verticalCells * cellPx
                val centerY = cursorY + tokenH / 2f
                when (token.kind) {
                    VerticalTokenKind.UPRIGHT -> {
                        val measured = textMeasurer.measure(
                            text = token.text,
                            style = baseStyle,
                            overflow = TextOverflow.Visible,
                            softWrap = false,
                            maxLines = 1,
                        )
                        val tl = Offset(
                            x = colCenterX - measured.size.width / 2f,
                            y = centerY - measured.size.height / 2f,
                        )
                        if (haloColor != null && haloStroke != null) {
                            drawText(
                                textLayoutResult = measured,
                                color = haloColor,
                                topLeft = tl,
                                drawStyle = haloStroke,
                            )
                        }
                        drawText(textLayoutResult = measured, color = inkColor, topLeft = tl)
                    }
                    VerticalTokenKind.CORNER_PUNCT -> {
                        val measured = textMeasurer.measure(
                            text = token.text,
                            style = baseStyle,
                            overflow = TextOverflow.Visible,
                            softWrap = false,
                            maxLines = 1,
                        )
                        val tl = Offset(
                            x = colCenterX - measured.size.width / 2f + cellPx * 0.22f,
                            y = centerY - measured.size.height / 2f - cellPx * 0.22f,
                        )
                        if (haloColor != null && haloStroke != null) {
                            drawText(
                                textLayoutResult = measured,
                                color = haloColor,
                                topLeft = tl,
                                drawStyle = haloStroke,
                            )
                        }
                        drawText(textLayoutResult = measured, color = inkColor, topLeft = tl)
                    }
                    VerticalTokenKind.TATE_CHU_YOKO -> {
                        val measured = textMeasurer.measure(
                            text = token.text,
                            style = tcyStyle,
                            overflow = TextOverflow.Visible,
                            softWrap = false,
                            maxLines = 1,
                        )
                        val tl = Offset(
                            x = colCenterX - measured.size.width / 2f,
                            y = centerY - measured.size.height / 2f,
                        )
                        if (haloColor != null && haloStroke != null) {
                            drawText(
                                textLayoutResult = measured,
                                color = haloColor,
                                topLeft = tl,
                                drawStyle = haloStroke,
                            )
                        }
                        drawText(textLayoutResult = measured, color = inkColor, topLeft = tl)
                    }
                    VerticalTokenKind.ROTATED_RUN -> {
                        val measured = textMeasurer.measure(
                            text = token.text,
                            style = rotStyle,
                            overflow = TextOverflow.Visible,
                            softWrap = false,
                            maxLines = 1,
                        )
                        val tl = Offset(
                            x = colCenterX - measured.size.width / 2f,
                            y = centerY - measured.size.height / 2f,
                        )
                        withTransform({
                            rotate(degrees = 90f, pivot = Offset(colCenterX, centerY))
                        }) {
                            if (haloColor != null && haloStroke != null) {
                                drawText(
                                    textLayoutResult = measured,
                                    color = haloColor,
                                    topLeft = tl,
                                    drawStyle = haloStroke,
                                )
                            }
                            drawText(textLayoutResult = measured, color = inkColor, topLeft = tl)
                        }
                    }
                }
                cursorY += tokenH
            }
        }
    }
}

/**
 * 阅读器画面框选遮罩：
 * 支持单页与双页模式，自动匹配选区落点对应的页面并换算为该页的归一化 [CropRect]。
 */
@Composable
internal fun ReaderRegionSelectOverlay(
    pageBoundsMap: Map<Int, Rect>,
    fallbackPageIndex: Int,
    onSelected: (pageIndex: Int, crop: CropRect) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var start by remember { mutableStateOf<Offset?>(null) }
    var current by remember { mutableStateOf<Offset?>(null) }

    val selectionFill = Tokens.Color.AccentSoft
    val selectionStroke = Tokens.Color.Indicator
    Box(
        modifier
            .fillMaxSize()
            .background(Color(0x44000000))
            .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)))
            .pointerInput(pageBoundsMap, fallbackPageIndex) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    start = down.position
                    current = down.position
                    drag(down.id) { change ->
                        change.consume()
                        current = change.position
                    }
                    val s = start
                    val e = current
                    start = null
                    current = null
                    if (s != null && e != null && size.width > 0 && size.height > 0) {
                        val dx = abs(e.x - s.x)
                        val dy = abs(e.y - s.y)
                        if (dx >= 18f && dy >= 18f) {
                            val selRect = Rect(
                                left = minOf(s.x, e.x),
                                top = minOf(s.y, e.y),
                                right = maxOf(s.x, e.x),
                                bottom = maxOf(s.y, e.y),
                            )
                            val validBounds = pageBoundsMap.entries.filter { it.value.width > 16f && it.value.height > 16f }
                            val bestEntry = validBounds.maxByOrNull { (_, ref) ->
                                val ix = (minOf(selRect.right, ref.right) - maxOf(selRect.left, ref.left)).coerceAtLeast(0f)
                                val iy = (minOf(selRect.bottom, ref.bottom) - maxOf(selRect.top, ref.top)).coerceAtLeast(0f)
                                ix * iy
                            }
                            val targetIdx = bestEntry?.key ?: fallbackPageIndex
                            val ref = bestEntry?.value
                                ?: Rect(0f, 0f, size.width.toFloat(), size.height.toFloat())
                            val selLeft = selRect.left.coerceIn(ref.left, ref.right)
                            val selTop = selRect.top.coerceIn(ref.top, ref.bottom)
                            val selRight = selRect.right.coerceIn(ref.left, ref.right)
                            val selBottom = selRect.bottom.coerceIn(ref.top, ref.bottom)
                            val normLeft = ((selLeft - ref.left) / ref.width).coerceIn(0f, 0.98f)
                            val normTop = ((selTop - ref.top) / ref.height).coerceIn(0f, 0.98f)
                            val normRight = ((selRight - ref.left) / ref.width).coerceIn(normLeft + 0.02f, 1f)
                            val normBottom = ((selBottom - ref.top) / ref.height).coerceIn(normTop + 0.02f, 1f)
                            if (selRight - selLeft >= 10f && selBottom - selTop >= 10f) {
                                onSelected(targetIdx, CropRect(normLeft, normTop, normRight, normBottom))
                            } else {
                                onCancel()
                            }
                        } else {
                            onCancel()
                        }
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            pageBoundsMap.values.forEach { ref ->
                if (ref.width > 16f && ref.height > 16f) {
                    drawRect(
                        color = Color(0x55FFFFFF),
                        topLeft = Offset(ref.left, ref.top),
                        size = Size(ref.width, ref.height),
                        style = Stroke(width = 1.dp.toPx()),
                    )
                }
            }
            val s = start ?: return@Canvas
            val e = current ?: return@Canvas
            val tl = Offset(minOf(s.x, e.x), minOf(s.y, e.y))
            val rectSize = Size(abs(e.x - s.x), abs(e.y - s.y))
            drawRect(
                color = selectionFill,
                topLeft = tl,
                size = rectSize,
            )
            drawRect(
                color = selectionStroke,
                topLeft = tl,
                size = rectSize,
                style = Stroke(width = 2.dp.toPx()),
            )
        }
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = 60.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Tokens.Color.ReaderScrim)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "在漫画画面内拖拽框选一个或多个气泡 · 按 Esc 或轻点取消",
                color = Tokens.Color.ReaderText,
                fontSize = 12.5.sp,
            )
            Text(
                "取消",
                color = Tokens.Color.ReaderAccent,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.clickable(onClick = onCancel),
            )
        }
    }
}

@Composable
private fun AiSegmentOption(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)
    val bg by animateColorAsState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        animationSpec = tween(140),
        label = "aiSegBg",
    )
    val ink by animateColorAsState(
        targetValue = when {
            selected -> Tokens.Color.OnAccent
            hovered -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInkSecondary
        },
        animationSpec = tween(140),
        label = "aiSegInk",
    )
    Box(
        modifier
            .height(28.dp)
            .clip(shape)
            .background(bg)
            .hoverable(interaction)
            .primaryPress(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = ink,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}
