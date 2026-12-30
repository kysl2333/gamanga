package app.gamanga.desktop.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.TooltipArea
import androidx.compose.foundation.TooltipPlacement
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
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import app.gamanga.desktop.ui.SmoothLoadingArc
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.draw.drawBehind
import app.gamanga.desktop.ui.theme.rememberPacedColorState
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import app.gamanga.desktop.ui.theme.shadowBleedHost
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.core.translate.AiReasoningEffort
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.AiTranslateMode
import app.gamanga.desktop.core.translate.AiTranslateResult
import app.gamanga.desktop.core.translate.AiSuggestedName
import app.gamanga.desktop.core.translate.AiTranslateRules
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.ui.AppCompactDropdown
import app.gamanga.desktop.ui.AppDropdownOption
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.GuidedDirectionMode
import app.gamanga.desktop.model.GuidedWheelMode
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.ui.recommend.primaryPress
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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

/** 灵动条按需弹出的子卡类型（互斥展开）。 */
internal enum class AiIslandPopover {
    UPSCALE,
    GUIDED,
    PARAMS,
    ITEMS,
}

/**
 * 判定 AI 灵动条子卡应向上还是向下展开：仅依据胶囊位置与预估子卡高度并引入滞回，
 * 避免展开/收起动画中实测高度变化导致方向来回跳变。
 */
internal fun resolveAiPopoverOpenAbove(
    spaceAbovePx: Float,
    spaceBelowPx: Float,
    estimatedPopoverPx: Float,
    popoverGapPx: Float,
    currentlyAbove: Boolean,
    hysteresisPx: Float = 24f,
): Boolean {
    if (spaceBelowPx == Float.MAX_VALUE) return false
    val margin = if (currentlyAbove) -hysteresisPx else 0f
    val belowInsufficient = (spaceBelowPx - popoverGapPx) < (estimatedPopoverPx - margin)
    val aboveHasMoreSpace = if (currentlyAbove) {
        spaceAbovePx + hysteresisPx >= spaceBelowPx
    } else {
        spaceAbovePx > spaceBelowPx
    }
    return belowInsufficient && aboveHasMoreSpace
}

@Composable
@ReadOnlyComposable
internal fun aiPopoverSurfaceColor(): Color = when {
    Tokens.Color.IsDark -> Tokens.Color.BgElevatedSolid
    Tokens.Color.BgBase == Tokens.Color.BgElevatedSolid -> Tokens.Color.BgSunken
    else -> Tokens.Color.BgBase
}

@Composable
@ReadOnlyComposable
internal fun aiOptionBoxColor(): Color =
    if (Tokens.Color.IsDark) Tokens.Color.BgSunken else Tokens.Color.BgElevatedSolid

/**
 * 阅读器 AI 工具宿主：顶部可拖拽灵动胶囊条 + 按需弹出子卡，支持与迷你悬浮球平滑切换。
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
    upscaleModel: UpscaleModelId = UpscaleModelId.ARTCNN_C4F32_2X,
    onSelectUpscale: (UpscaleModelId?) -> Unit = {},
    guidedViewEnabled: Boolean = false,
    guidedDirectionMode: GuidedDirectionMode = GuidedDirectionMode.FOLLOW_READER,
    guidedWheelMode: GuidedWheelMode = GuidedWheelMode.STEP_PANEL,
    guidedDimMask: Boolean = true,
    guidedFullPageFirst: Boolean = true,
    guidedModelInstalled: Boolean = false,
    guidedActiveEngine: String = "",
    guidedSuggestedRtl: Boolean? = null,
    onToggleGuidedView: () -> Unit = {},
    onChangeGuidedDirection: (GuidedDirectionMode) -> Unit = {},
    onChangeGuidedWheelMode: (GuidedWheelMode) -> Unit = {},
    onToggleGuidedDimMask: () -> Unit = {},
    onToggleGuidedFullPageFirst: () -> Unit = {},
    onToggleMinimized: () -> Unit,
    onToggleOverlayOnPage: () -> Unit,
    onSwitchTranslateMode: (useFree: Boolean) -> Unit,
    onChangeBilibiliModel: (String) -> Unit = {},
    onChangeReasoningEffort: (AiReasoningEffort) -> Unit,
    onChangeTargetLang: (TranslateTargetLang) -> Unit,
    onChangeTextDirection: (TranslateTextDirection) -> Unit = {},
    onToggleContinuous: () -> Unit,
    onTogglePrefetchNext: () -> Unit,
    onSaveGlossary: (customRules: String, glossaryInVision: Boolean) -> Unit = { _, _ -> },
    suggestedNames: List<AiSuggestedName> = emptyList(),
    onClearSuggestedNames: () -> Unit = {},
    viewportSize: IntSize,
    onTranslateFullPage: (bypassCache: Boolean) -> Unit,
    onPauseContinuous: () -> Unit,
    onTranslateSingleSlot: (pageIndex: Int, bypassCache: Boolean) -> Unit,
    onCancelSingleSlot: (pageIndex: Int) -> Unit = {},
    onStartRegionSelect: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    initialTopPadding: Dp = 58.dp,
    expandedDragOffset: Offset? = null,
    onExpandedDragOffsetChange: ((Offset) -> Unit)? = null,
    collapsedDragOffset: Offset? = null,
    onCollapsedDragOffsetChange: ((Offset) -> Unit)? = null,
    activePopover: AiIslandPopover? = null,
    onActivePopoverChange: ((AiIslandPopover?) -> Unit)? = null,
) {
    var internalExpandedOffset by remember { mutableStateOf(Offset.Zero) }
    var internalCollapsedOffset by remember { mutableStateOf<Offset?>(null) }
    var internalPopover by remember { mutableStateOf<AiIslandPopover?>(null) }
    val currentExpandedOffset = if (onExpandedDragOffsetChange != null) (expandedDragOffset ?: Offset.Zero) else internalExpandedOffset
    val currentCollapsedOffset = if (onCollapsedDragOffsetChange != null) collapsedDragOffset else internalCollapsedOffset
    val currentPopover = if (onActivePopoverChange != null) activePopover else internalPopover
    fun updateExpandedOffset(next: Offset) {
        if (onExpandedDragOffsetChange != null) onExpandedDragOffsetChange(next) else internalExpandedOffset = next
    }
    fun updateCollapsedOffset(next: Offset) {
        if (onCollapsedDragOffsetChange != null) onCollapsedDragOffsetChange(next) else internalCollapsedOffset = next
    }
    fun updatePopover(next: AiIslandPopover?) {
        if (onActivePopoverChange != null) onActivePopoverChange(next) else internalPopover = next
    }

    var capsuleWidthPx by remember { mutableIntStateOf(0) }
    val lockedPopoverAboveRef = remember { booleanArrayOf(false) }
    val wasPopoverOpenRef = remember { booleanArrayOf(false) }
    val density = LocalDensity.current
    val reduceMotion = LocalReduceMotion.current
    val anyLoading = pageSlots.any { it.loading } || backgroundTranslating
    val initialTopPx = with(density) { initialTopPadding.toPx() }
    val marginPx = with(density) { 12.dp.toPx() }
    val bottomGuardPx = with(density) { 84.dp.toPx() }
    val capsuleHeightPx = with(density) { 44.dp.toPx() }
    val popoverGapPx = with(density) { 8.dp.toPx() }
    val flipHysteresisPx = with(density) { 24.dp.toPx() }

    LaunchedEffect(minimized) {
        if (minimized) {
            updatePopover(null)
            lockedPopoverAboveRef[0] = false
            wasPopoverOpenRef[0] = false
        }
    }

    fun clampDragOffset(candidate: Offset, contentWidthPx: Float, contentHeightPx: Float): Offset {
        if (viewportSize.width <= 0 || viewportSize.height <= 0) return candidate
        val effectiveW = contentWidthPx.coerceAtLeast(with(density) { 48.dp.toPx() })
        val effectiveH = contentHeightPx.coerceAtLeast(capsuleHeightPx)
        val maxHorizontal = ((viewportSize.width - effectiveW) / 2f - marginPx).coerceAtLeast(0f)
        val minY = marginPx - initialTopPx
        val maxDown = (viewportSize.height - initialTopPx - effectiveH - bottomGuardPx).coerceAtLeast(minY)
        return Offset(
            x = candidate.x.coerceIn(-maxHorizontal, maxHorizontal),
            y = candidate.y.coerceIn(minY, maxDown),
        )
    }

    LaunchedEffect(minimized, viewportSize, capsuleWidthPx) {
        val ballPx = with(density) { 48.dp.toPx() }
        val clampW = if (minimized) ballPx else capsuleWidthPx.toFloat()
        if (clampW > 0f) {
            if (minimized) {
                currentCollapsedOffset?.let { savedBall ->
                    val clamped = clampDragOffset(savedBall, ballPx, ballPx)
                    if (clamped != savedBall) updateCollapsedOffset(clamped)
                }
            } else {
                val clamped = clampDragOffset(currentExpandedOffset, clampW, capsuleHeightPx)
                if (clamped != currentExpandedOffset) updateExpandedOffset(clamped)
            }
        }
    }

    val capsuleTopY = initialTopPx + currentExpandedOffset.y
    val capsuleBottomY = capsuleTopY + capsuleHeightPx
    val spaceAbovePx = (capsuleTopY - marginPx).coerceAtLeast(0f)
    val spaceBelowPx = if (viewportSize.height > 0) {
        (viewportSize.height - capsuleBottomY - bottomGuardPx).coerceAtLeast(0f)
    } else {
        Float.MAX_VALUE
    }
    val estimatedPopoverPx = when (currentPopover) {
        AiIslandPopover.UPSCALE -> with(density) { 124.dp.toPx() }
        AiIslandPopover.GUIDED -> with(density) { 244.dp.toPx() }
        AiIslandPopover.PARAMS -> with(density) { (if (settings.isFreeMode) 268.dp else 224.dp).toPx() }
        AiIslandPopover.ITEMS -> with(density) { 320.dp.toPx() }
        null -> 0f
    }
    // CONSTRAINT: 仅在子卡打开态按预估高度+滞回计算展开方向；关闭退场期间保持原方向避免向另一侧闪跳。
    // 使用非快照引用并在 SideEffect 中同步上次方向，保证组合幂等且不触发额外重组；胶囊直接定位在视口锚点坐标，展开/切卡/收起零 1 帧跳动。
    val isPopoverOpen = !minimized && viewportSize.height > 0 && currentPopover != null
    val openPopoverAbove = if (isPopoverOpen) {
        resolveAiPopoverOpenAbove(
            spaceAbovePx = spaceAbovePx,
            spaceBelowPx = spaceBelowPx,
            estimatedPopoverPx = estimatedPopoverPx,
            popoverGapPx = popoverGapPx,
            currentlyAbove = wasPopoverOpenRef[0] && lockedPopoverAboveRef[0],
            hysteresisPx = flipHysteresisPx,
        )
    } else if (!minimized) {
        lockedPopoverAboveRef[0]
    } else {
        false
    }
    SideEffect {
        wasPopoverOpenRef[0] = isPopoverOpen
        lockedPopoverAboveRef[0] = if (minimized) false else openPopoverAbove
    }
    val popoverMaxHeight = if (viewportSize.height > 0) {
        val availPx = (if (openPopoverAbove) spaceAbovePx else spaceBelowPx) - popoverGapPx
        with(density) { availPx.coerceAtLeast(120.dp.toPx()).toDp() }.coerceAtMost(520.dp)
    } else {
        520.dp
    }
    val viewportWidthDp = if (viewportSize.width > 0) with(density) { viewportSize.width.toDp() } else 0.dp
    val expandedTopY = (initialTopPx + currentExpandedOffset.y).coerceAtLeast(marginPx)

    Box(modifier = modifier) {
        if (!minimized && currentPopover != null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                            down.consume()
                            val up = waitForUpOrCancellation()
                            if (up != null) {
                                up.consume()
                                updatePopover(null)
                            }
                        }
                    }
                    .testTag("reader-translate-popover-scrim"),
            )
        }

        val ballSizePx = with(density) { 48.dp.toPx() }
        val topRightDockOffset = clampDragOffset(
            Offset(
                x = if (viewportSize.width > 0) ((viewportSize.width - ballSizePx) / 2f - marginPx).coerceAtLeast(0f) else 0f,
                y = 0f,
            ),
            ballSizePx,
            ballSizePx,
        )
        val effectiveCollapsedOffset = currentCollapsedOffset ?: topRightDockOffset
        val expandedHolder = remember {
            object {
                var value: Offset = Offset.Zero
            }
        }
        val collapsedHolder = remember {
            object {
                var value: Offset = Offset.Zero
            }
        }
        expandedHolder.value = currentExpandedOffset
        collapsedHolder.value = effectiveCollapsedOffset
        val handleMinimize = {
            updatePopover(null)
            onToggleMinimized()
        }
        val handleExpand = {
            onToggleMinimized()
        }
        // CONSTRAINT: 使用与垂直同步对齐的 animateFloatAsState 驱动胶囊/气泡形变，
        // 避免固定 delay(16ms) 与整窗重绘耗时叠加导致有效帧率跌至 ~20 FPS。
        val morphProgressState = animateFloatAsState(
            targetValue = if (minimized) 1f else 0f,
            animationSpec = tween(
                durationMillis = if (reduceMotion) 0 else if (minimized) Tokens.Motion.ExpandExitMs else Tokens.Motion.ExpandEnterMs,
                easing = Tokens.Motion.FluidEasing,
            ),
            label = "aiIslandMorph",
        )
        val expandedOffsetX = currentExpandedOffset.x
        val collapsedOffsetX = effectiveCollapsedOffset.x
        val collapsedTopY = (initialTopPx + effectiveCollapsedOffset.y).coerceAtLeast(marginPx)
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
            guidedViewEnabled = guidedViewEnabled,
            guidedDirectionMode = guidedDirectionMode,
            guidedWheelMode = guidedWheelMode,
            guidedDimMask = guidedDimMask,
            guidedFullPageFirst = guidedFullPageFirst,
            guidedModelInstalled = guidedModelInstalled,
            guidedActiveEngine = guidedActiveEngine,
            guidedSuggestedRtl = guidedSuggestedRtl,
            onToggleGuidedView = onToggleGuidedView,
            onChangeGuidedDirection = onChangeGuidedDirection,
            onChangeGuidedWheelMode = onChangeGuidedWheelMode,
            onToggleGuidedDimMask = onToggleGuidedDimMask,
            onToggleGuidedFullPageFirst = onToggleGuidedFullPageFirst,
            onMinimize = handleMinimize,
            onToggleOverlayOnPage = onToggleOverlayOnPage,
            onSwitchTranslateMode = onSwitchTranslateMode,
            onChangeBilibiliModel = onChangeBilibiliModel,
            onChangeReasoningEffort = onChangeReasoningEffort,
            onChangeTargetLang = onChangeTargetLang,
            onChangeTextDirection = onChangeTextDirection,
            onToggleContinuous = onToggleContinuous,
            onTogglePrefetchNext = onTogglePrefetchNext,
            onSaveGlossary = onSaveGlossary,
            suggestedNames = suggestedNames,
            onClearSuggestedNames = onClearSuggestedNames,
            onDrag = { delta ->
                val w = if (capsuleWidthPx > 0) capsuleWidthPx.toFloat() else with(density) { 540.dp.toPx() }
                val next = clampDragOffset(expandedHolder.value + delta, w, capsuleHeightPx)
                expandedHolder.value = next
                updateExpandedOffset(next)
            },
            onTranslateFullPage = onTranslateFullPage,
            onPauseContinuous = onPauseContinuous,
            onTranslateSingleSlot = onTranslateSingleSlot,
            onCancelSingleSlot = onCancelSingleSlot,
            onStartRegionSelect = onStartRegionSelect,
            onCancel = onCancel,
            onClose = onClose,
            modifier = Modifier.fillMaxSize(),
            activePopover = if (minimized) null else currentPopover,
            onActivePopoverChange = ::updatePopover,
            openPopoverAbove = openPopoverAbove,
            popoverMaxHeight = popoverMaxHeight,
            onCapsuleWidthChanged = { capsuleWidthPx = it },
            viewportWidthDp = viewportWidthDp,
            anchoredCapsuleOffsetX = expandedOffsetX,
            anchoredBallOffsetX = collapsedOffsetX,
            anchoredCapsuleTopY = expandedTopY,
            anchoredBallTopY = collapsedTopY,
            anchoredMarginPx = marginPx,
            minimized = minimized,
            morphProgressState = morphProgressState,
            ballLoading = anyLoading,
            onBallDrag = { delta ->
                val next = clampDragOffset(collapsedHolder.value + delta, ballSizePx, ballSizePx)
                collapsedHolder.value = next
                updateCollapsedOffset(next)
            },
            onBallExpand = handleExpand,
        )
    }
}

/**
 * 阅读器可自由拖动的 AI 工具灵动悬浮条。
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
    upscaleModel: UpscaleModelId = UpscaleModelId.ARTCNN_C4F32_2X,
    onSelectUpscale: (UpscaleModelId?) -> Unit = {},
    guidedViewEnabled: Boolean = false,
    guidedDirectionMode: GuidedDirectionMode = GuidedDirectionMode.FOLLOW_READER,
    guidedWheelMode: GuidedWheelMode = GuidedWheelMode.STEP_PANEL,
    guidedDimMask: Boolean = true,
    guidedFullPageFirst: Boolean = true,
    guidedModelInstalled: Boolean = false,
    guidedActiveEngine: String = "",
    guidedSuggestedRtl: Boolean? = null,
    onToggleGuidedView: () -> Unit = {},
    onChangeGuidedDirection: (GuidedDirectionMode) -> Unit = {},
    onChangeGuidedWheelMode: (GuidedWheelMode) -> Unit = {},
    onToggleGuidedDimMask: () -> Unit = {},
    onToggleGuidedFullPageFirst: () -> Unit = {},
    onMinimize: () -> Unit,
    onToggleOverlayOnPage: () -> Unit,
    onSwitchTranslateMode: (useFree: Boolean) -> Unit,
    onChangeBilibiliModel: (String) -> Unit = {},
    onChangeReasoningEffort: (AiReasoningEffort) -> Unit,
    onChangeTargetLang: (TranslateTargetLang) -> Unit,
    onChangeTextDirection: (TranslateTextDirection) -> Unit = {},
    onToggleContinuous: () -> Unit,
    onTogglePrefetchNext: () -> Unit,
    onSaveGlossary: (customRules: String, glossaryInVision: Boolean) -> Unit = { _, _ -> },
    suggestedNames: List<AiSuggestedName> = emptyList(),
    onClearSuggestedNames: () -> Unit = {},
    onDrag: (Offset) -> Unit,
    onTranslateFullPage: (bypassCache: Boolean) -> Unit,
    onPauseContinuous: () -> Unit,
    onTranslateSingleSlot: (pageIndex: Int, bypassCache: Boolean) -> Unit,
    onCancelSingleSlot: (pageIndex: Int) -> Unit = {},
    onStartRegionSelect: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    activePopover: AiIslandPopover? = null,
    onActivePopoverChange: ((AiIslandPopover?) -> Unit)? = null,
    openPopoverAbove: Boolean = false,
    popoverMaxHeight: Dp = 520.dp,
    onCapsuleWidthChanged: (Int) -> Unit = {},
    viewportWidthDp: Dp = 0.dp,
    anchoredCapsuleOffsetX: Float = 0f,
    anchoredBallOffsetX: Float = anchoredCapsuleOffsetX,
    anchoredCapsuleTopY: Float? = null,
    anchoredBallTopY: Float? = anchoredCapsuleTopY,
    anchoredMarginPx: Float = 0f,
    minimized: Boolean = false,
    morphProgressState: State<Float>? = null,
    ballLoading: Boolean = false,
    onBallDrag: (Offset) -> Unit = {},
    onBallExpand: () -> Unit = {},
) {
    val latestOnDrag by rememberUpdatedState(onDrag)
    val latestOnBallDrag by rememberUpdatedState(onBallDrag)
    val latestOnBallExpand by rememberUpdatedState(onBallExpand)
    val density = LocalDensity.current
    val dragThresholdPx = with(density) { 3.dp.toPx() }
    val reduceMotion = LocalReduceMotion.current
    var measuredExpandedWidthPx by remember { mutableIntStateOf(0) }

    var internalPopover by remember { mutableStateOf<AiIslandPopover?>(null) }
    val currentPopover = if (onActivePopoverChange != null) activePopover else internalPopover
    fun setPopover(next: AiIslandPopover?) {
        if (onActivePopoverChange != null) onActivePopoverChange(next) else internalPopover = next
    }
    var showThinkingBox by remember { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf<String?>(null) }
    var focusedPageIndex by remember { mutableIntStateOf(-1) }
    var glossaryDialogOpen by remember { mutableStateOf(false) }

    LaunchedEffect(copiedNotice) {
        if (copiedNotice != null) {
            delay(1800)
            copiedNotice = null
        }
    }

    val hasTwoSlots = isDoublePage && pageSlots.size >= 2
    val hasMultiSlots = pageSlots.size >= 2
    val anyLoading = pageSlots.any { it.loading }
    val anyError = pageSlots.any { it.error != null }
    val anyTimeout = pageSlots.any { it.timedOutPrompt }
    val totalItemsCount = pageSlots.sumOf { it.result?.items?.size ?: 0 }
    val anyItems = totalItemsCount > 0
    val anyResult = pageSlots.any { it.result != null }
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

    var prevLoadingPages by remember { mutableStateOf<Set<Int>>(emptySet()) }
    LaunchedEffect(pageSlots.map { Triple(it.pageIndex, it.loading, it.result) }) {
        copiedNotice = null
        // CONSTRAINT: 仅在实时翻译刚从 loading -> 完成且无气泡但有思考/原文时自动展开，
        // 避免翻回已翻译缓存页时强制弹出「思考和译文」窗口。
        val justFinishedEmptyWithOutput = pageSlots.any { s ->
            val r = s.result
            s.pageIndex in prevLoadingPages &&
                !s.loading &&
                r != null &&
                r.items.isEmpty() &&
                (r.thinking.isNotBlank() || r.rawText.isNotBlank())
        }
        prevLoadingPages = pageSlots.filter { it.loading }.mapTo(hashSetOf()) { it.pageIndex }
        if (justFinishedEmptyWithOutput) {
            showThinkingBox = true
            setPopover(AiIslandPopover.ITEMS)
        }
    }

    LaunchedEffect(anyTimeout) {
        if (anyTimeout) {
            setPopover(AiIslandPopover.ITEMS)
        }
    }

    fun copyToClipboard(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }

    fun togglePopover(target: AiIslandPopover) {
        setPopover(if (currentPopover == target) null else target)
    }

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

    val apiModelLabel = apiModelDisplayLabel(settings)
    val compactBar = viewportWidthDp > 0.dp && viewportWidthDp < 620.dp
    val capsuleShape = RoundedCornerShape(999.dp)
    val popoverShape = RoundedCornerShape(14.dp)
    val popoverBg = aiPopoverSurfaceColor()
    val optionBoxBg = aiOptionBoxColor()

    val renderCapsule: @Composable () -> Unit = {
        var capsuleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val isBallInteractive = minimized
        val ballSizeDp = 48.dp
        val fullWidthDp = if (measuredExpandedWidthPx > 0) {
            with(density) { measuredExpandedWidthPx.toDp() }
        } else {
            540.dp
        }
        val showExpandedRow by remember(morphProgressState) {
            derivedStateOf { (morphProgressState?.value ?: 0f).coerceIn(0f, 1f) < 0.99f }
        }
        val showBall by remember(morphProgressState) {
            derivedStateOf { (morphProgressState?.value ?: 0f).coerceIn(0f, 1f) > 0.01f }
        }
        val isMorphing by remember(morphProgressState) {
            derivedStateOf {
                val p = (morphProgressState?.value ?: 0f).coerceIn(0f, 1f)
                p > 0.001f && p < 0.999f
            }
        }

        Box(
            Modifier
                .layout { measurable, constraints ->
                    val p = (morphProgressState?.value ?: 0f).coerceIn(0f, 1f)
                    val hPx = lerp(44.dp, ballSizeDp, p).roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
                    val childConstraints = if (p <= 0.001f) {
                        constraints.copy(minHeight = hPx, maxHeight = hPx)
                    } else {
                        val wPx = lerp(fullWidthDp, ballSizeDp, p).roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
                        constraints.copy(minWidth = wPx, maxWidth = wPx, minHeight = hPx, maxHeight = hPx)
                    }
                    val placeable = measurable.measure(childConstraints)
                    layout(placeable.width, placeable.height) {
                        placeable.placeRelative(0, 0)
                    }
                }
                .onSizeChanged {
                    val p = (morphProgressState?.value ?: 0f).coerceIn(0f, 1f)
                    if (p <= 0.001f && it.width > 0) {
                        measuredExpandedWidthPx = it.width
                        onCapsuleWidthChanged(it.width)
                    }
                }
                .onGloballyPositioned { capsuleCoords = it }
                .softDropShadow(
                    elevation = 16.dp,
                    cornerRadius = 22.dp,
                    color = Color(0x30000000),
                )
                .clip(capsuleShape)
                .background(Tokens.Color.ReaderSurface)
                .border(1.dp, Tokens.Color.ReaderSurfaceBorder, capsuleShape)
                .then(if (isBallInteractive) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                .then(if (isBallInteractive) Modifier.testTag("reader-translate-ball") else Modifier)
                // CONSTRAINT: 宿主通过单次 Layout 移动自身时必须用 localToRoot 计算屏幕根坐标增量，避免位置反馈导致游标漂移；桌面端须用 3dp 极小拖动阈值并在首帧补齐累计位移。
                .pointerInput(dragThresholdPx, isBallInteractive) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = !isBallInteractive)
                        if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                        down.consume()
                        var lastRoot = capsuleCoords?.localToRoot(down.position) ?: down.position
                        var moved = false
                        var totalDx = 0f
                        var totalDy = 0f
                        drag(down.id) { change ->
                            val curRoot = capsuleCoords?.localToRoot(change.position) ?: change.position
                            val delta = curRoot - lastRoot
                            lastRoot = curRoot
                            change.consume()
                            if (!moved) {
                                totalDx += delta.x
                                totalDy += delta.y
                                if (abs(totalDx) >= dragThresholdPx || abs(totalDy) >= dragThresholdPx) {
                                    moved = true
                                    if (isBallInteractive) {
                                        latestOnBallDrag(Offset(totalDx, totalDy))
                                    } else {
                                        latestOnDrag(Offset(totalDx, totalDy))
                                    }
                                }
                            } else if (delta != Offset.Zero) {
                                if (isBallInteractive) {
                                    latestOnBallDrag(delta)
                                } else {
                                    latestOnDrag(delta)
                                }
                            }
                        }
                        if (!moved && isBallInteractive) {
                            latestOnBallExpand()
                        }
                    }
                },
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (showExpandedRow) {
                Row(
                    Modifier
                        .wrapContentWidth(align = Alignment.End, unbounded = isMorphing)
                        .height(44.dp)
                        .graphicsLayer {
                            val p = (morphProgressState?.value ?: 0f).coerceIn(0f, 1f)
                            alpha = (1f - p * 2.15f).coerceIn(0f, 1f)
                        }
                        .padding(start = 10.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
            var handleCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
            Row(
                Modifier
                    .onGloballyPositioned { handleCoords = it }
                    .clip(RoundedCornerShape(999.dp))
                    .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)))
                    .pointerInput(dragThresholdPx) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (!currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                            down.consume()
                            val startRoot = handleCoords?.localToRoot(down.position) ?: down.position
                            var lastRoot = startRoot
                            var moved = false
                            var totalDx = 0f
                            var totalDy = 0f
                            drag(down.id) { change ->
                                val curRoot = handleCoords?.localToRoot(change.position) ?: change.position
                                val delta = curRoot - lastRoot
                                lastRoot = curRoot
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
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag("reader-translate-drag-handle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val gripColor = Tokens.Color.ReaderInkAccent.copy(alpha = 0.65f)
                Canvas(Modifier.size(width = 6.dp, height = 10.dp)) {
                    val r = 0.9.dp.toPx()
                    val xs = listOf(size.width * 0.25f, size.width * 0.75f)
                    val ys = listOf(size.height * 0.18f, size.height * 0.5f, size.height * 0.82f)
                    xs.forEach { cx ->
                        ys.forEach { cy ->
                            drawCircle(color = gripColor, radius = r, center = Offset(cx, cy))
                        }
                    }
                }
                Text(
                    "AI",
                    color = Tokens.Color.ReaderInkAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.4.sp,
                )
            }

            when {
                !settings.enabled -> {
                    IslandCapsulePill(
                        label = "未启用 ▾",
                        active = currentPopover == AiIslandPopover.PARAMS,
                        onClick = { togglePopover(AiIslandPopover.PARAMS) },
                    )
                }
                !settings.isReady -> {
                    IslandCapsulePill(
                        label = "配置翻译 ▾",
                        primary = true,
                        onClick = { togglePopover(AiIslandPopover.PARAMS) },
                    )
                }
                else -> {
                    if (settings.continuousTranslate && continuousActive) {
                        IslandCapsulePill(
                            label = if (compactBar) "暂停" else "暂停持续翻译",
                            active = true,
                            loading = anyLoading,
                            onClick = onPauseContinuous,
                        )
                    } else {
                        IslandCapsulePill(
                            label = when {
                                compactBar -> if (hasTwoSlots) "双页" else "整页"
                                hasTwoSlots -> "翻译双页"
                                else -> AiTranslateMode.FULL_PAGE.label
                            },
                            primary = true,
                            enabled = !anyLoading,
                            loading = anyLoading,
                            onClick = { onTranslateFullPage(anyResult) },
                        )
                    }
                    if (anyLoading && !(settings.continuousTranslate && continuousActive)) {
                        IslandCapsulePill(
                            label = "取消",
                            onClick = onCancel,
                        )
                    }
                    IslandCapsulePill(
                        label = if (regionSelecting) "框选中…" else "框选",
                        active = regionSelecting,
                        enabled = !anyLoading,
                        onClick = onStartRegionSelect,
                    )
                    if (anyItems) {
                        IslandCapsulePill(
                            label = if (overlayOnPage) "看原文" else "看译文",
                            active = !overlayOnPage,
                            onClick = onToggleOverlayOnPage,
                        )
                    }
                }
            }

            Box(
                Modifier
                    .padding(horizontal = 2.dp)
                    .width(1.dp)
                    .height(18.dp)
                    .background(Tokens.Color.BorderHairline),
            )

            IslandCapsulePill(
                label = "参数 ▾",
                active = currentPopover == AiIslandPopover.PARAMS,
                modifier = Modifier.testTag("reader-translate-popover-params"),
                onClick = { togglePopover(AiIslandPopover.PARAMS) },
            )
            val itemsPillLabel = when {
                anyTimeout -> "译文 ! ▾"
                anyError -> "译文 ! ▾"
                anyLoading -> "译文中… ▾"
                anyItems -> "译文 ($totalItemsCount) ▾"
                else -> "译文 ▾"
            }
            IslandCapsulePill(
                label = itemsPillLabel,
                active = currentPopover == AiIslandPopover.ITEMS,
                danger = anyError || anyTimeout,
                modifier = Modifier.testTag("reader-translate-popover-items"),
                onClick = { togglePopover(AiIslandPopover.ITEMS) },
            )

            Box(
                Modifier
                    .padding(horizontal = 2.dp)
                    .width(1.dp)
                    .height(18.dp)
                    .background(Tokens.Color.BorderHairline),
            )

            IslandCapsulePill(
                label = if (compactBar) {
                    "${if (upscaleEnabled) upscaleModel.shortLabel else "超分"} ▾"
                } else {
                    "超分: ${if (upscaleEnabled) upscaleModel.shortLabel else "关闭"} ▾"
                },
                active = currentPopover == AiIslandPopover.UPSCALE,
                accentIndicator = upscaleEnabled,
                modifier = Modifier.testTag("reader-translate-popover-upscale"),
                onClick = { togglePopover(AiIslandPopover.UPSCALE) },
            )
            IslandCapsulePill(
                label = if (compactBar) {
                    "${if (guidedViewEnabled) "分镜:开" else "分镜"} ▾"
                } else {
                    if (guidedViewEnabled) "分镜: 开 ▾" else "分镜 ▾"
                },
                active = currentPopover == AiIslandPopover.GUIDED,
                accentIndicator = guidedViewEnabled,
                modifier = Modifier.testTag("reader-translate-popover-guided"),
                onClick = { togglePopover(AiIslandPopover.GUIDED) },
            )

            Box(
                Modifier
                    .padding(horizontal = 2.dp)
                    .width(1.dp)
                    .height(18.dp)
                    .background(Tokens.Color.BorderHairline),
            )

            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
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
            Box(
                Modifier
                    .size(26.dp)
                    .clip(CircleShape)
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
            }
            if (showBall) {
                Box(
                    Modifier
                        .size(ballSizeDp)
                        .align(Alignment.Center)
                        .graphicsLayer {
                            val p = (morphProgressState?.value ?: 0f).coerceIn(0f, 1f)
                            val ballAlpha = ((p - 0.34f) / 0.66f).coerceIn(0f, 1f)
                            val ballScale = 0.72f + 0.28f * ballAlpha
                            alpha = ballAlpha
                            scaleX = ballScale
                            scaleY = ballScale
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (ballLoading) {
                        SmoothLoadingArc(
                            modifier = Modifier.size(40.dp),
                            size = 40.dp,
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
        }
    }

    var renderedPopover by remember { mutableStateOf<AiIslandPopover?>(null) }
    if (currentPopover != null) {
        renderedPopover = currentPopover
    }

    if (glossaryDialogOpen) {
        ReaderGlossaryDialog(
            initialRules = settings.customRules,
            initialGlossaryInVision = settings.glossaryInVision,
            suggestedNames = suggestedNames,
            onClearSuggestedNames = onClearSuggestedNames,
            onDismiss = { glossaryDialogOpen = false },
            onSave = { encodedRules, inVision ->
                glossaryDialogOpen = false
                onSaveGlossary(encodedRules, inVision)
            },
        )
    }

    val renderPopover: @Composable () -> Unit = {
        val popoverAnchor = androidx.compose.ui.graphics.TransformOrigin(0.5f, if (openPopoverAbove) 1f else 0f)
        val popoverBleed = 34.dp
        // CONSTRAINT: AI 子卡外侧带 18dp 软阴影，必须使用无裁剪的缩放+淡入转场并预留阴影溢出区，避免离屏层在淡入期间硬裁切阴影。
        AnimatedVisibility(
            visible = currentPopover != null,
            modifier = Modifier.shadowBleedHost(popoverBleed),
            enter = Tokens.Motion.popoverEnter(reduceMotion, transformOrigin = popoverAnchor),
            exit = Tokens.Motion.popoverExit(reduceMotion, transformOrigin = popoverAnchor),
        ) {
            val currentPop = currentPopover ?: renderedPopover ?: return@AnimatedVisibility
            val targetWidthDpState = rememberPacedFloatState(
                targetValue = when (currentPop) {
                    AiIslandPopover.UPSCALE -> 320f
                    AiIslandPopover.GUIDED -> 348f
                    AiIslandPopover.PARAMS -> 436f
                    AiIslandPopover.ITEMS -> if (showMultiSlotTabs) 464f else 420f
                },
                durationMs = 180,
                reduced = reduceMotion,
            )
            Column(
                Modifier
                    .padding(popoverBleed)
                    .layout { measurable, constraints ->
                        val w = targetWidthDpState.value.dp.roundToPx().coerceIn(constraints.minWidth, constraints.maxWidth)
                        val placeable = measurable.measure(constraints.copy(minWidth = w, maxWidth = w))
                        layout(placeable.width, placeable.height) {
                            placeable.placeRelative(0, 0)
                        }
                    }
                    .heightIn(max = popoverMaxHeight)
                    .softDropShadow(
                        elevation = 18.dp,
                        cornerRadius = 14.dp,
                        color = Color(0x28000000),
                    )
                    .clip(popoverShape)
                    .background(popoverBg)
                    .border(1.dp, Tokens.Color.ReaderSurfaceBorder, popoverShape)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                        }
                    }
                    .then(if (currentPop == AiIslandPopover.PARAMS) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                    .padding(14.dp)
                    .testTag(
                        when (currentPop) {
                            AiIslandPopover.UPSCALE -> "reader-translate-popover-upscale-card"
                            AiIslandPopover.GUIDED -> "reader-translate-popover-guided-card"
                            AiIslandPopover.PARAMS -> "reader-translate-popover-params-card"
                            AiIslandPopover.ITEMS -> "reader-translate-popover-items-card"
                        },
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (currentPop) {
                    AiIslandPopover.UPSCALE -> {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "AI 超分辨率（2×）",
                                color = Tokens.Color.ReaderInk,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            AiStatusDot(
                                enabled = upscaleEnabled,
                                contentDescription = if (upscaleEnabled) "已开启 · ${upscaleModel.shortLabel}" else "已关闭",
                            )
                        }
                        val upscaleSettings by app.gamanga.desktop.core.upscale.MangaUpscaleStore.settings.collectAsState()
                        val highPrecisionGpuOk = app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
                            .isHighPrecisionGpuAvailable(
                                gpuAcceleration = upscaleSettings.gpuAcceleration,
                                cpuSafeMode = app.gamanga.desktop.core.translate.LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
                            )
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(optionBoxBg)
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AiSegmentOption(
                                label = "关闭",
                                selected = !upscaleEnabled,
                                modifier = Modifier.weight(1f),
                                onClick = { onSelectUpscale(null) },
                            )
                            UpscaleModelId.entries.forEach { model ->
                                val gpuBlocked = model.requiresGpu && !highPrecisionGpuOk
                                AiSegmentOption(
                                    label = if (gpuBlocked) "${model.shortLabel}(需GPU)" else model.shortLabel,
                                    selected = upscaleEnabled && upscaleModel == model && !gpuBlocked,
                                    modifier = Modifier.weight(1f),
                                    onClick = { onSelectUpscale(model) },
                                )
                            }
                        }
                        val isIgpu = app.gamanga.desktop.core.translate.LocalOcrClient.cachedIntegratedGpuDetected()
                        Text(
                            when {
                                !highPrecisionGpuOk ->
                                    "当前为纯 CPU / 安全模式：高精度超分已禁用，请使用「轻量（ArtCNN）」。"
                                isIgpu ->
                                    "核显保护已开启：高精度会自动控速并温和预加载下一页，开启翻译时自动暂缓预加载防卡顿。"
                                else ->
                                    "自动选择最优 GPU 加速通道并独立进程隔离防闪退；关闭翻译面板不会关闭超分。"
                            },
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                        )
                    }

                    AiIslandPopover.GUIDED -> {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "AI 分镜导览",
                                color = Tokens.Color.ReaderInk,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            AiStatusDot(
                                enabled = guidedViewEnabled,
                                contentDescription = if (guidedViewEnabled) "已开启" else "已关闭",
                            )
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(optionBoxBg)
                                .padding(4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AiSegmentOption(
                                label = "关闭",
                                selected = !guidedViewEnabled,
                                modifier = Modifier.weight(1f),
                                onClick = { if (guidedViewEnabled) onToggleGuidedView() },
                            )
                            AiSegmentOption(
                                label = "开启（单页）",
                                selected = guidedViewEnabled,
                                modifier = Modifier.weight(1f),
                                onClick = { if (!guidedViewEnabled) onToggleGuidedView() },
                            )
                        }

                        Column(
                            Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                "阅读顺序",
                                color = Tokens.Color.ReaderInkSecondary,
                                fontSize = 11.sp,
                            )
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(optionBoxBg)
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                GuidedDirectionMode.entries.forEach { dirMode ->
                                    AiSegmentOption(
                                        label = dirMode.shortLabel,
                                        selected = guidedDirectionMode == dirMode,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onChangeGuidedDirection(dirMode) },
                                    )
                                }
                            }
                        }

                        Column(
                            Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                "滚轮行为",
                                color = Tokens.Color.ReaderInkSecondary,
                                fontSize = 11.sp,
                            )
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(optionBoxBg)
                                    .padding(4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                GuidedWheelMode.entries.forEach { wheelMode ->
                                    AiSegmentOption(
                                        label = wheelMode.label,
                                        selected = guidedWheelMode == wheelMode,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onChangeGuidedWheelMode(wheelMode) },
                                    )
                                }
                            }
                        }

                        if (guidedSuggestedRtl != null) {
                            val currentEffectiveRtl = when (guidedDirectionMode) {
                                GuidedDirectionMode.FOLLOW_READER -> readingOrderRtl
                                GuidedDirectionMode.RTL -> true
                                GuidedDirectionMode.LTR -> false
                            }
                            val targetMode = if (guidedSuggestedRtl) GuidedDirectionMode.RTL else GuidedDirectionMode.LTR
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(optionBoxBg)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    if (guidedSuggestedRtl) "AI 识别本页为竖排日漫（右→左）" else "AI 识别本页为横排（左→右）",
                                    color = Tokens.Color.ReaderInkSecondary,
                                    fontSize = 11.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                if (currentEffectiveRtl != guidedSuggestedRtl) {
                                    Text(
                                        "切换",
                                        color = Tokens.Color.ReaderInkAccent,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .primaryPress { onChangeGuidedDirection(targetMode) }
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }

                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(optionBoxBg)
                                    .padding(4.dp),
                            ) {
                                AiSegmentOption(
                                    label = if (guidedDimMask) "暗化遮罩：开" else "暗化遮罩：关",
                                    selected = guidedDimMask,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onToggleGuidedDimMask,
                                )
                            }
                            Row(
                                Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(optionBoxBg)
                                    .padding(4.dp),
                            ) {
                                AiSegmentOption(
                                    label = if (guidedFullPageFirst) "先看整页：开" else "先看整页：关",
                                    selected = guidedFullPageFirst,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = onToggleGuidedFullPageFirst,
                                )
                            }
                        }

                        val engineHint = if (guidedModelInstalled) {
                            val providerTag = guidedActiveEngine
                                .takeIf { it.isNotBlank() && it != "classic" && it != "kotlin-classic" }
                                ?.let { "（$it）" }
                                .orEmpty()
                            "当前引擎：RF-DETR AI 分格模型$providerTag。分镜独立运行，关闭 AI 翻译条不会关闭分镜。"
                        } else {
                            "当前引擎：内置轮廓切分（可在「设置 → AI 与扩展」按需下载 RF-DETR 分格模型）。分镜独立运行，关闭 AI 翻译条不会关闭分镜。"
                        }
                        Text(
                            engineHint,
                            color = Tokens.Color.ReaderInkSecondary,
                            fontSize = 11.sp,
                            lineHeight = 15.5.sp,
                        )
                    }

                    AiIslandPopover.PARAMS -> {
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
                                    "翻译参数设置",
                                    color = Tokens.Color.ReaderInk,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            if (headerPageText.isNotEmpty()) {
                                Text(
                                    headerPageText,
                                    color = Tokens.Color.ReaderInkSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        when {
                            !settings.enabled -> {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(optionBoxBg)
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
                                        "可前往主界面「设置 → AI 与扩展 → AI 漫画翻译」启用后使用。",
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
                                        .background(optionBoxBg)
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
                                        "可前往主界面「设置 → AI 与扩展 → AI 漫画翻译」填写 API Key，或直接切换为免 Key 的免费翻译（B站）。",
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
                                val currentEffort = settings.effectiveReasoningEffort
                                Column(
                                    Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Row(
                                            Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(optionBoxBg)
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text("译为", color = Tokens.Color.ReaderInkSecondary, fontSize = 11.sp)
                                            AppCompactDropdown(
                                                selectedLabel = settings.targetLang.label,
                                                enabled = !anyLoading,
                                                maxTriggerWidth = 116.dp,
                                                triggerFontSize = 11.sp,
                                                triggerHorizontalPadding = 6.dp,
                                                triggerVerticalPadding = 3.dp,
                                                showBorder = false,
                                                triggerBackgroundColor = optionBoxBg,
                                                options = TranslateTargetLang.entries.map { lang ->
                                                    val selected = lang == settings.targetLang
                                                    AppDropdownOption(
                                                        label = lang.label,
                                                        selected = selected,
                                                        onSelect = { if (!selected) onChangeTargetLang(lang) },
                                                    )
                                                },
                                            )
                                        }
                                        Row(
                                            Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(optionBoxBg)
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text("排版", color = Tokens.Color.ReaderInkSecondary, fontSize = 11.sp)
                                            AppCompactDropdown(
                                                selectedLabel = settings.textDirection.label,
                                                enabled = true,
                                                maxTriggerWidth = 116.dp,
                                                triggerFontSize = 11.sp,
                                                triggerHorizontalPadding = 6.dp,
                                                triggerVerticalPadding = 3.dp,
                                                showBorder = false,
                                                triggerBackgroundColor = optionBoxBg,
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
                                        }
                                    }

                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Row(
                                            Modifier
                                                .weight(1.35f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(optionBoxBg)
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text("引擎", color = Tokens.Color.ReaderInkSecondary, fontSize = 11.sp)
                                            AppCompactDropdown(
                                                selectedLabel = if (settings.isFreeMode) "免费翻译(B站)" else apiModelLabel,
                                                enabled = !anyLoading,
                                                maxTriggerWidth = 152.dp,
                                                triggerFontSize = 11.sp,
                                                triggerHorizontalPadding = 6.dp,
                                                triggerVerticalPadding = 3.dp,
                                                showBorder = false,
                                                triggerBackgroundColor = optionBoxBg,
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
                                        Row(
                                            Modifier
                                                .weight(0.85f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(optionBoxBg)
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text("思考", color = Tokens.Color.ReaderInkSecondary, fontSize = 11.sp)
                                            AppCompactDropdown(
                                                selectedLabel = if (settings.isFreeMode) "关" else currentEffort.label,
                                                enabled = !anyLoading && !settings.isFreeMode,
                                                maxTriggerWidth = 76.dp,
                                                triggerFontSize = 11.sp,
                                                triggerHorizontalPadding = 6.dp,
                                                triggerVerticalPadding = 3.dp,
                                                showBorder = false,
                                                triggerBackgroundColor = optionBoxBg,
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
                                        }
                                    }

                                    if (settings.isFreeMode) {
                                        val isUltraFast2B = settings.model.contains("2B", ignoreCase = true)
                                        val isVision35B = settings.model.contains("35B", ignoreCase = true)
                                        val is9B = !isUltraFast2B && !isVision35B
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(optionBoxBg)
                                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                                .graphicsLayer { alpha = if (anyLoading) 0.5f else 1f },
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                "免费模型",
                                                color = Tokens.Color.ReaderInkSecondary,
                                                fontSize = 11.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                            Row(
                                                Modifier.weight(1f),
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                AiSegmentOption(
                                                    label = "2B（极速）",
                                                    selected = isUltraFast2B,
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        if (!anyLoading && !isUltraFast2B) {
                                                            onChangeBilibiliModel(app.gamanga.desktop.core.translate.AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL)
                                                        }
                                                    },
                                                )
                                                AiSegmentOption(
                                                    label = "9B",
                                                    selected = is9B,
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        if (!anyLoading && !is9B) {
                                                            onChangeBilibiliModel(app.gamanga.desktop.core.translate.AiProviderPreset.BILIBILI_FAST_TEXT_MODEL)
                                                        }
                                                    },
                                                )
                                                AiSegmentOption(
                                                    label = "35B",
                                                    selected = isVision35B,
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        if (!anyLoading && !isVision35B) {
                                                            onChangeBilibiliModel(app.gamanga.desktop.core.translate.AiProviderPreset.BILIBILI_VISION_MODEL)
                                                        }
                                                    },
                                                )
                                                app.gamanga.desktop.ui.settings.SettingsHelpTip(
                                                    text = app.gamanga.desktop.core.translate.AiProviderPreset.BILIBILI_VISION_MODEL_HELP,
                                                    modifier = Modifier.testTag("reader-bilibili-vision-help"),
                                                    alignEnd = true,
                                                    contentDescription = "查看视觉模型说明",
                                                )
                                            }
                                        }
                                    }

                                    Row(
                                        Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        MiniTogglePill(
                                            label = "持续翻译",
                                            active = settings.continuousTranslate,
                                            inactiveBg = optionBoxBg,
                                            onClick = onToggleContinuous,
                                        )
                                        MiniTogglePill(
                                            label = "提前预译",
                                            active = settings.effectivePrefetchNext,
                                            enabled = settings.continuousTranslate,
                                            inactiveBg = optionBoxBg,
                                            onClick = onTogglePrefetchNext,
                                        )
                                    }

                                    val (glossaryTotal, glossaryEnabledCount) = remember(settings.customRules) {
                                        val parsed = AiTranslateRules.parseGlossaryEntries(settings.customRules)
                                        parsed.size to parsed.count { it.enabled }
                                    }
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(optionBoxBg)
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                                onClick = {
                                                    setPopover(null)
                                                    glossaryDialogOpen = true
                                                },
                                            )
                                            .padding(horizontal = 10.dp, vertical = 7.dp)
                                            .testTag("reader-translate-glossary-btn"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("术语词表", color = Tokens.Color.ReaderInkSecondary, fontSize = 11.sp)
                                        Text(
                                            text = buildString {
                                                append(if (glossaryTotal == 0) "未添加" else "已启用 $glossaryEnabledCount / $glossaryTotal 条")
                                                if (suggestedNames.isNotEmpty()) {
                                                    append(" · ${suggestedNames.size} 个疑似人名")
                                                }
                                                append(" · 管理 →")
                                            },
                                            color = Tokens.Color.ReaderInkAccent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    AiIslandPopover.ITEMS -> {
                        val bodyScroll = rememberScrollState()
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "译文与思考",
                                color = Tokens.Color.ReaderInk,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (headerPageText.isNotEmpty()) {
                                Text(
                                    headerPageText,
                                    color = Tokens.Color.ReaderInkSecondary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                            if (anyItems) {
                                Text(
                                    text = copiedNotice ?: "复制全部",
                                    color = Tokens.Color.ReaderInkAccent,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable {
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
                                        }
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }

                        if (showMultiSlotTabs) {
                            val scrollableTabs = pageSlots.size >= 3
                            val tabRowModifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(optionBoxBg)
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
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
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
                                            .background(optionBoxBg),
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
                                                                surfaceBg = popoverBg,
                                                                showThinkingSection = settings.effectiveReasoningEffort != AiReasoningEffort.OFF || thinkingText.isNotBlank(),
                                                                maxHeightDp = if (thinkingSlots.size >= 2) 130 else 180,
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                val hasAnyContent = displaySlots.any { it.loading || it.error != null || it.result != null }
                                if (!hasAnyContent) {
                                    Text(
                                        if (hasTwoSlots) "点击上方「翻译双页」同时翻译当前两页，或点击「框选」局部翻译。"
                                        else "点击上方「整页翻译」或「框选」开始翻译。",
                                        color = Tokens.Color.ReaderInkSecondary,
                                        fontSize = 11.5.sp,
                                        modifier = Modifier.padding(vertical = 4.dp),
                                    )
                                } else {
                                    Column(
                                        Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        displaySlots.forEach { slot ->
                                            key(slot.pageIndex) {
                                                PageSlotContentSection(
                                                    slot = slot,
                                                    showSlotHeader = hasMultiSlots,
                                                    showItemsList = true,
                                                    itemBoxBg = optionBoxBg,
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
                            if (bodyScroll.maxValue > 0) {
                                VerticalScrollbar(
                                    adapter = rememberScrollbarAdapter(bodyScroll),
                                    modifier = Modifier
                                        .align(Alignment.CenterEnd)
                                        .fillMaxHeight(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // CONSTRAINT: 固定子槽顺序并在单次 Layout 中直接按胶囊锚点放置胶囊与子卡，
    // 消除 onSizeChanged 跨帧补偿造成的 1 帧跳动与抽动，同时保证子卡始终落在父节点命中边界内。
    Layout(
        content = {
            Box(
                Modifier.then(
                    if (anchoredCapsuleTopY != null && !minimized) Modifier.testTag("reader-translate-panel") else Modifier,
                ),
            ) { renderCapsule() }
            Box { renderPopover() }
        },
        modifier = if (anchoredCapsuleTopY == null) modifier.testTag("reader-translate-panel") else modifier,
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val capsulePlaceable = measurables[0].measure(loose)
        val popoverPlaceable = measurables[1].measure(loose)
        val gapPx = if (popoverPlaceable.height > 0) 8.dp.roundToPx() else 0
        if (anchoredCapsuleTopY != null && constraints.hasBoundedWidth && constraints.hasBoundedHeight) {
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val margin = anchoredMarginPx.roundToInt().coerceAtLeast(0)
            val expandedW = if (measuredExpandedWidthPx > 0) measuredExpandedWidthPx else capsulePlaceable.width
            val ballPx = 48.dp.roundToPx()
            val barPx = 44.dp.roundToPx()
            val minExpX = margin.coerceAtMost((width - expandedW).coerceAtLeast(0))
            val maxExpX = (width - expandedW - margin).coerceAtLeast(minExpX)
            val expandedX = ((width - expandedW) / 2f + anchoredCapsuleOffsetX)
                .coerceIn(minExpX.toFloat(), maxExpX.toFloat())
            val minBallX = margin.coerceAtMost((width - ballPx).coerceAtLeast(0))
            val maxBallX = (width - ballPx - margin).coerceAtLeast(minBallX)
            val collapsedX = ((width - ballPx) / 2f + anchoredBallOffsetX)
                .coerceIn(minBallX.toFloat(), maxBallX.toFloat())
            val targetBallTopY = anchoredBallTopY ?: anchoredCapsuleTopY
            layout(width, height) {
                val p = (morphProgressState?.value ?: 0f).coerceIn(0f, 1f)
                val minCapsuleX = margin.coerceAtMost((width - capsulePlaceable.width).coerceAtLeast(0))
                val maxCapsuleX = (width - capsulePlaceable.width - margin).coerceAtLeast(minCapsuleX)
                val capsuleX = (expandedX + (collapsedX - expandedX) * p)
                    .roundToInt()
                    .coerceIn(minCapsuleX, maxCapsuleX)
                val maxCapsuleY = (height - capsulePlaceable.height).coerceAtLeast(0)
                val verticalCenterShift = ((ballPx - barPx) / 2f) * p
                val interpolatedTopY = anchoredCapsuleTopY + (targetBallTopY - anchoredCapsuleTopY) * p
                val capsuleY = (interpolatedTopY - verticalCenterShift).roundToInt().coerceIn(0, maxCapsuleY)
                capsulePlaceable.placeRelative(capsuleX, capsuleY)
                if (popoverPlaceable.height > 0) {
                    val maxPopX = (width - popoverPlaceable.width - margin).coerceAtLeast(margin)
                    val popoverX = (capsuleX + (capsulePlaceable.width - popoverPlaceable.width) / 2)
                        .coerceIn(margin, maxPopX)
                    val maxPopY = (height - popoverPlaceable.height - margin).coerceAtLeast(margin)
                    val popoverY = if (openPopoverAbove) {
                        (capsuleY - gapPx - popoverPlaceable.height).coerceIn(margin, maxPopY)
                    } else {
                        (capsuleY + capsulePlaceable.height + gapPx).coerceIn(margin, maxPopY)
                    }
                    popoverPlaceable.placeRelative(popoverX, popoverY)
                }
            }
        } else {
            val width = maxOf(capsulePlaceable.width, popoverPlaceable.width)
            val height = capsulePlaceable.height + gapPx + popoverPlaceable.height
            layout(width, height) {
                val capsuleX = (width - capsulePlaceable.width) / 2
                val popoverX = (width - popoverPlaceable.width) / 2
                if (openPopoverAbove && popoverPlaceable.height > 0) {
                    popoverPlaceable.placeRelative(popoverX, 0)
                    capsulePlaceable.placeRelative(capsuleX, popoverPlaceable.height + gapPx)
                } else {
                    capsulePlaceable.placeRelative(capsuleX, 0)
                    if (popoverPlaceable.height > 0) {
                        popoverPlaceable.placeRelative(popoverX, capsulePlaceable.height + gapPx)
                    }
                }
            }
        }
    }
}

@Composable
private fun AiStatusDot(
    enabled: Boolean,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(
                if (enabled) Tokens.Color.Indicator
                else Tokens.Color.ReaderInkTertiary.copy(alpha = 0.45f),
            )
            .semantics { this.contentDescription = contentDescription },
    )
}

@Composable
private fun IslandCapsulePill(
    label: String,
    primary: Boolean = false,
    active: Boolean = false,
    enabled: Boolean = true,
    loading: Boolean = false,
    danger: Boolean = false,
    accentIndicator: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val reduceMotion = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(999.dp)
    val bgState = rememberPacedColorState(
        targetValue = when {
            !enabled && primary -> Tokens.Color.Accent.copy(alpha = 0.55f)
            !enabled -> Tokens.Color.ReaderSurfaceHover.copy(alpha = 0f)
            primary -> if (hovered) Tokens.Color.AccentHover else Tokens.Color.Accent
            active -> Tokens.Color.ReaderSurfaceHover
            hovered -> Tokens.Color.ReaderSurfaceHover
            else -> Tokens.Color.ReaderSurfaceHover.copy(alpha = 0f)
        },
        durationMs = 120,
        reduced = reduceMotion,
    )
    val fgState = rememberPacedColorState(
        targetValue = when {
            primary -> Tokens.Color.OnAccent
            !enabled -> Tokens.Color.ReaderInkTertiary
            danger -> Tokens.Color.Danger
            active -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInk
        },
        durationMs = 120,
        reduced = reduceMotion,
    )
    Row(
        modifier
            .height(30.dp)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .hoverable(interaction, enabled = enabled)
            .then(if (enabled) Modifier.primaryPress(onClick) else Modifier)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (loading) {
            SmoothLoadingArc(
                modifier = Modifier.size(11.dp),
                size = 11.dp,
                strokeWidth = 1.8.dp,
                color = fgState.value,
            )
        } else if (accentIndicator && !primary) {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(Tokens.Color.Indicator),
            )
        }
        Text(
            text = label,
            color = fgState.value,
            fontSize = 11.5.sp,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun DualViewTab(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val reduceMotion = LocalReduceMotion.current
    val shape = RoundedCornerShape(8.dp)
    val selectedBorder = if (selected && Tokens.Color.IsDark) Color(0x2EFFFFFF) else Color.Transparent
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 120,
        reduced = reduceMotion,
    )
    Box(
        modifier
            .height(26.dp)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .then(if (selected && Tokens.Color.IsDark) Modifier.border(1.dp, selectedBorder, shape) else Modifier)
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
    itemBoxBg: Color = aiOptionBoxColor(),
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
                    .background(itemBoxBg)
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
                        .background(itemBoxBg)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmoothLoadingArc(
                        Modifier.size(14.dp),
                        size = 14.dp,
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
                            .background(Tokens.Color.Warning.copy(alpha = 0.12f))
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
                    .background(Tokens.Color.DangerSoft)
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
                                .background(itemBoxBg)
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
    surfaceBg: Color = aiPopoverSurfaceColor(),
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
            .background(surfaceBg)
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
                    .background(Tokens.Color.ReaderSurfaceHover)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    pageLabel,
                    color = Tokens.Color.ReaderInkSecondary,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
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
    val reduceMotion = LocalReduceMotion.current
    val shape = RoundedCornerShape(8.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = if (hovered) {
            Tokens.Color.HoverCollapsible
        } else if (embeddedInCard) {
            Tokens.Color.HoverCollapsible.copy(alpha = 0f)
        } else {
            aiOptionBoxColor()
        },
        durationMs = 120,
        reduced = reduceMotion,
    )
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (embeddedInCard) Modifier.clip(RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp, bottomStart = if (expanded) 0.dp else 10.dp, bottomEnd = if (expanded) 0.dp else 10.dp)) else Modifier.clip(shape))
            .drawBehind { drawRect(bgState.value) }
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
    inactiveBg: Color = Tokens.Color.BgElevatedSolid,
    onClick: () -> Unit,
) {
    val reduceMotion = LocalReduceMotion.current
    val shape = RoundedCornerShape(8.dp)
    val isActive = active && enabled
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bgState = rememberPacedColorState(
        targetValue = when {
            isActive -> Tokens.Color.Accent
            hovered && enabled -> Tokens.Color.HoverNeutral
            else -> inactiveBg
        },
        durationMs = 120,
        reduced = reduceMotion,
    )
    Box(
        Modifier
            .alpha(if (enabled) 1f else 0.48f)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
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
/**
 * LaMa 擦除补丁解码位图 LRU 内存缓存（避免翻回已译页或条漫重入时重新读盘解码造成两波闪现）。
 */
internal object InpaintPatchBitmapCache {
    private const val MAX_ENTRIES = 64
    private const val MAX_BYTES = 32L * 1024L * 1024L
    private var totalBytes = 0L
    private val cache = LinkedHashMap<String, ImageBitmap>(MAX_ENTRIES, 0.75f, true)

    private fun estimateBytes(bitmap: ImageBitmap): Long =
        bitmap.width.toLong().coerceAtLeast(1L) * bitmap.height.toLong().coerceAtLeast(1L) * 4L

    @Synchronized
    fun get(path: String): ImageBitmap? = cache[path]

    @Synchronized
    fun put(path: String, bitmap: ImageBitmap) {
        cache.remove(path)?.let { totalBytes = (totalBytes - estimateBytes(it)).coerceAtLeast(0L) }
        val added = estimateBytes(bitmap)
        if (added > MAX_BYTES) return
        cache[path] = bitmap
        totalBytes += added
        val it = cache.entries.iterator()
        while ((cache.size > MAX_ENTRIES || totalBytes > MAX_BYTES) && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            totalBytes = (totalBytes - estimateBytes(eldest.value)).coerceAtLeast(0L)
        }
    }

    @Synchronized
    fun clear() {
        cache.clear()
        totalBytes = 0L
    }
}

@Composable
internal fun PageBubbleOverlay(
    items: List<AiTranslateItem>,
    textDirection: TranslateTextDirection = TranslateTextDirection.AUTO,
    targetLang: TranslateTargetLang = TranslateTargetLang.ZH_CN,
    crop: CropRect = CropRect.FULL,
    rotationDegrees: Int = 0,
    displayedAspectRatio: Float? = null,
    alignment: Alignment = Alignment.Center,
    pageKey: Any = Unit,
    modifier: Modifier = Modifier,
) {
    val normalizedRotation = ReaderCoordinateTransform.normalizeRotation(rotationDegrees)
    val positioned = remember(items, crop, normalizedRotation) {
        items.mapNotNull { item ->
            val rawBox = item.box ?: return@mapNotNull null
            val displayBox = ReaderCoordinateTransform.originalRectToDisplay(
                rect = CropRect(rawBox.left, rawBox.top, rawBox.right, rawBox.bottom),
                crop = crop,
                rotationDegrees = normalizedRotation,
            ) ?: return@mapNotNull null
            item to displayBox
        }
    }
    if (positioned.isEmpty()) return
    var peekingIndex by remember(pageKey) { mutableStateOf<Int?>(null) }
    LaunchedEffect(items) {
        if (peekingIndex != null && items.none { it.index == peekingIndex }) {
            peekingIndex = null
        }
    }

    BoxWithConstraints(modifier) {
        val density = LocalDensity.current
        val pageTextMeasurer = rememberTextMeasurer(cacheSize = 512)
        val pageW = with(density) { maxWidth.toPx() }
        val pageH = with(density) { maxHeight.toPx() }
        if (pageW < 16f || pageH < 16f) return@BoxWithConstraints
        val contentRect = computeFittedContentRect(
            boxRect = Rect(0f, 0f, pageW, pageH),
            displayedAspectRatio = displayedAspectRatio,
            alignment = alignment,
        )
        val contentW = contentRect.width.coerceAtLeast(16f)
        val contentH = contentRect.height.coerceAtLeast(16f)

        // CONSTRAINT: 按补丁路径跨增量更新持久化缓存并优先同步命中全局 LRU，
        // 避免流式新增气泡或翻回已译页时贴图延迟两波闪现。
        val targetPaths = remember(items) {
            items.mapNotNull { it.inpaintPatchPath }.distinct()
        }
        var inpaintBitmapsByPath by remember(pageKey) {
            val preloaded = HashMap<String, ImageBitmap>()
            targetPaths.forEach { path ->
                InpaintPatchBitmapCache.get(path)?.let { preloaded[path] = it }
            }
            mutableStateOf<Map<String, ImageBitmap>>(preloaded)
        }
        var failedInpaintPaths by remember(pageKey) { mutableStateOf<Set<String>>(emptySet()) }
        LaunchedEffect(pageKey, targetPaths) {
            val needed = targetPaths.toSet()
            val cacheHits = HashMap<String, ImageBitmap>()
            val missing = ArrayList<String>()
            targetPaths.forEach { path ->
                if (path in inpaintBitmapsByPath || path in failedInpaintPaths) return@forEach
                val cached = InpaintPatchBitmapCache.get(path)
                if (cached != null) {
                    cacheHits[path] = cached
                } else {
                    missing.add(path)
                }
            }
            if (missing.isEmpty()) {
                val needPruneBitmaps = inpaintBitmapsByPath.keys.any { it !in needed }
                if (cacheHits.isNotEmpty() || needPruneBitmaps) {
                    val merged = HashMap<String, ImageBitmap>(inpaintBitmapsByPath.size + cacheHits.size)
                    inpaintBitmapsByPath.forEach { (k, v) -> if (k in needed) merged[k] = v }
                    merged.putAll(cacheHits)
                    inpaintBitmapsByPath = merged
                }
                if (failedInpaintPaths.any { it !in needed }) {
                    failedInpaintPaths = failedInpaintPaths.filterTo(HashSet()) { it in needed }
                }
                return@LaunchedEffect
            }
            val (decoded, failed) = withContext(Dispatchers.IO) {
                val okMap = HashMap<String, ImageBitmap>(missing.size)
                val badSet = HashSet<String>()
                missing.forEach { path ->
                    val file = java.io.File(path)
                    val bmp = if (file.isFile) {
                        runCatching {
                            org.jetbrains.skia.Image.makeFromEncoded(file.readBytes()).use { it.toComposeImageBitmap() }
                        }.getOrNull()
                    } else {
                        null
                    }
                    if (bmp != null) {
                        InpaintPatchBitmapCache.put(path, bmp)
                        okMap[path] = bmp
                    } else {
                        badSet.add(path)
                    }
                }
                okMap to badSet
            }
            val mergedBitmaps = HashMap<String, ImageBitmap>(inpaintBitmapsByPath.size + cacheHits.size + decoded.size)
            inpaintBitmapsByPath.forEach { (k, v) -> if (k in needed) mergedBitmaps[k] = v }
            mergedBitmaps.putAll(cacheHits)
            mergedBitmaps.putAll(decoded)
            inpaintBitmapsByPath = mergedBitmaps
            val mergedFailed = HashSet<String>()
            failedInpaintPaths.forEach { if (it in needed) mergedFailed.add(it) }
            mergedFailed.addAll(failed)
            failedInpaintPaths = mergedFailed
        }

        fun isPatchPending(item: AiTranslateItem): Boolean {
            val path = item.inpaintPatchPath ?: return false
            return inpaintBitmapsByPath[path] == null && InpaintPatchBitmapCache.get(path) == null && path !in failedInpaintPaths
        }

        // 第一层：按气泡形态精准贴合抹除原文（非白底优先贴 LaMa 擦除图，封闭白气泡走 drawOval，开放文字走紧凑圆角矩形）
        Canvas(Modifier.fillMaxSize()) {
            val canvasContentRect = computeFittedContentRect(
                boxRect = Rect(0f, 0f, size.width, size.height),
                displayedAspectRatio = displayedAspectRatio,
                alignment = alignment,
            )
            val cw = canvasContentRect.width.coerceAtLeast(1f)
            val ch = canvasContentRect.height.coerceAtLeast(1f)
            val quarterTurn = normalizedRotation == 90 || normalizedRotation == 270
            positioned.forEach { (item, b) ->
                if (peekingIndex == item.index || isPatchPending(item)) return@forEach
                val bg = Color(item.bgColorArgb)
                val x = (canvasContentRect.left + b.left * cw).coerceIn(canvasContentRect.left, canvasContentRect.right)
                val y = (canvasContentRect.top + b.top * ch).coerceIn(canvasContentRect.top, canvasContentRect.bottom)
                val w = (b.width * cw).coerceAtLeast(16f).coerceAtMost(canvasContentRect.right - x)
                val h = (b.height * ch).coerceAtLeast(14f).coerceAtMost(canvasContentRect.bottom - y)
                val patchBmp = item.inpaintPatchPath?.let { inpaintBitmapsByPath[it] ?: InpaintPatchBitmapCache.get(it) }
                if (patchBmp != null) {
                    if (normalizedRotation == 0) {
                        drawImage(
                            image = patchBmp,
                            dstOffset = IntOffset(x.roundToInt(), y.roundToInt()),
                            dstSize = IntSize(w.roundToInt().coerceAtLeast(1), h.roundToInt().coerceAtLeast(1)),
                        )
                    } else {
                        val drawW = if (quarterTurn) h else w
                        val drawH = if (quarterTurn) w else h
                        val cx = x + w / 2f
                        val cy = y + h / 2f
                        withTransform({
                            rotate(normalizedRotation.toFloat(), pivot = Offset(cx, cy))
                        }) {
                            drawImage(
                                image = patchBmp,
                                dstOffset = IntOffset((cx - drawW / 2f).roundToInt(), (cy - drawH / 2f).roundToInt()),
                                dstSize = IntSize(drawW.roundToInt().coerceAtLeast(1), drawH.roundToInt().coerceAtLeast(1)),
                            )
                        }
                    }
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
        positioned.forEach { (item, b) ->
            key(item.index, b) {
                val leftPx = (contentRect.left + b.left * contentW)
                    .coerceIn(contentRect.left, (contentRect.right - 18f).coerceAtLeast(contentRect.left))
                val topPx = (contentRect.top + b.top * contentH)
                    .coerceIn(contentRect.top, (contentRect.bottom - 16f).coerceAtLeast(contentRect.top))
                val widthPx = (b.width * contentW).coerceAtLeast(22f).coerceAtMost(contentRect.right - leftPx)
                val heightPx = (b.height * contentH).coerceAtLeast(16f).coerceAtMost(contentRect.bottom - topPx)
                val widthDp = with(density) { widthPx.toDp() }
                val heightDp = with(density) { heightPx.toDp() }

                val padH = if (item.isOval) (widthDp * 0.11f).coerceIn(4.dp, 28.dp) else 3.dp
                val padV = if (item.isOval) (heightDp * 0.08f).coerceIn(3.dp, 24.dp) else 2.dp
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
                    ?: remember(item.translated, usableW, usableH) {
                        fitHorizontalBubbleFontSp(item.translated, usableW, usableH)
                    }

                Box(
                    Modifier
                        .offset { IntOffset(leftPx.roundToInt(), topPx.roundToInt()) }
                        .size(width = widthDp, height = heightDp)
                        // CONSTRAINT: 以 pageKey、item.index 与 box 为 key 避免翻页串状态，且绝不依赖整页 items 防止流式新增气泡打断按住透视。
                        .pointerInput(pageKey, item.index, b) {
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
                    if (peekingIndex != item.index && !isPatchPending(item)) {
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
                        val strokePx = with(density) { (fittedSp * 0.14f).coerceIn(1.2f, 5.0f).dp.toPx() }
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
    val baseStyle = remember(inkColor, layout.fontSizeSp, fontFamily, fontWeight) {
        TextStyle(
            color = inkColor,
            fontSize = layout.fontSizeSp.sp,
            fontFamily = fontFamily,
            fontWeight = fontWeight,
        )
    }
    val tcyStyle = remember(baseStyle, layout.fontSizeSp) {
        baseStyle.copy(fontSize = (layout.fontSizeSp * 0.80f).sp)
    }
    val rotStyle = remember(baseStyle, layout.fontSizeSp) {
        baseStyle.copy(fontSize = (layout.fontSizeSp * 0.86f).sp)
    }
    val haloStroke = remember(haloColor, haloStrokePx) {
        haloColor?.let { Stroke(width = haloStrokePx, join = StrokeJoin.Round) }
    }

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
    pageBoundsMap: Map<Int, PageCoordinateBounds>,
    fallbackPageIndex: Int,
    crop: CropRect = CropRect.FULL,
    rotationDegrees: Int = 0,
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
            .pointerInput(pageBoundsMap, fallbackPageIndex, crop, rotationDegrees) {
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
                            val resolved = ReaderCoordinateTransform.resolveSelectionToOriginalCrop(
                                selectionInViewport = selRect,
                                pageBoundsMap = pageBoundsMap,
                                fallbackPageIndex = fallbackPageIndex,
                                viewportSize = Rect(0f, 0f, size.width.toFloat(), size.height.toFloat()),
                                crop = crop,
                                rotationDegrees = rotationDegrees,
                            )
                            if (resolved != null) {
                                onSelected(resolved.first, resolved.second)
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
            pageBoundsMap.values.forEach { bounds ->
                val ref = bounds.visibleRect
                if (bounds.isValid && ref.width > 16f && ref.height > 16f) {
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
    val reduceMotion = LocalReduceMotion.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)
    val selectedBorder = if (selected && Tokens.Color.IsDark) Color(0x2EFFFFFF) else Color.Transparent
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
        },
        durationMs = 140,
        reduced = reduceMotion,
    )
    val inkState = rememberPacedColorState(
        targetValue = when {
            selected -> Tokens.Color.OnAccent
            hovered -> Tokens.Color.ReaderInk
            else -> Tokens.Color.ReaderInkSecondary
        },
        durationMs = 140,
        reduced = reduceMotion,
    )
    Box(
        modifier
            .height(28.dp)
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .then(if (selected && Tokens.Color.IsDark) Modifier.border(1.dp, selectedBorder, shape) else Modifier)
            .hoverable(interaction)
            .primaryPress(onClick)
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = inkState.value,
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


