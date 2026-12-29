package app.gamanga.desktop.ui.reader

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import app.gamanga.desktop.ui.theme.rememberPacedFloatState
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.model.CropMode
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.inCenterTapBand
import app.gamanga.desktop.model.panLimit
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

private const val SWIPE_TURN_PX = 48f

internal enum class ReaderZoomInputKind { DRAG, WHEEL, STEP }

/**
 * 单页/双页渲染：1.0x 固定布局 + GPU 仿射矩阵缩放平移 + 轻点/横滑翻页。
 *
 * CONSTRAINT: 必须保持内容容器在 1.0x 固定布局尺寸，通过 graphicsLayer(CompositingStrategy.Auto, clip = false, alpha = 1f)
 * 以纯 2D 仿射矩阵（scaleX/scaleY/translationX/translationY）在绘制阶段完成缩放与亚像素平移；
 * 禁止在缩放动画期间每帧改写 requiredSize 触发布局重测，也禁止开启 Offscreen/clip 导致 Skia 反复重建高分扫描图离屏纹理。
 */
@Composable
internal fun PageSpread(
    pages: List<PageImage>,
    startIndex: Int,
    count: Int,
    rtl: Boolean,
    zoom: Float,
    onTapNext: () -> Unit,
    onTapPrev: () -> Unit,
    onTapCenter: () -> Unit,
    loadDelayMillis: Long = 0,
    doublePageGapDp: Int = 1,
    knownRatios: Map<Int, Float> = emptyMap(),
    onPageRatioKnown: (pageIndex: Int, ratio: Float) -> Unit = { _, _ -> },
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    cropSettings: ReaderCropSettings = ReaderCropSettings(),
    rotationDegrees: Int = 0,
    upscaleModel: UpscaleModelId? = null,
    upscaleGpu: Boolean = true,
    upscaleRevision: Int = 0,
    onPageBoundsChanged: (pageIndex: Int, boundsInRoot: PageCoordinateBounds) -> Unit = { _, _ -> },
    pageTranslations: Map<Int, List<AiTranslateItem>> = emptyMap(),
    showTranslationOverlay: Boolean = false,
    translateTextDirection: TranslateTextDirection = TranslateTextDirection.AUTO,
    translateTargetLang: TranslateTargetLang = TranslateTargetLang.ZH_CN,
    antiMoireMode: app.gamanga.desktop.model.AntiMoireMode = app.gamanga.desktop.model.AntiMoireMode.OFF,
    guidedPanel: GuidedPanel? = null,
    guidedDimMask: Boolean = true,
    zoomAnchor: Offset? = null,
    zoomAnchorSeq: Long = 0L,
    zoomInputKind: ReaderZoomInputKind = ReaderZoomInputKind.STEP,
    liveZoomState: ReaderLiveZoomState? = null,
) {
    val indices = (0 until count).mapNotNull { offset ->
        val idx = startIndex + offset
        if (idx in pages.indices) idx else null
    }
    if (indices.isEmpty()) return
    val orderedIndices = if (rtl) indices.reversed() else indices
    val ordered = orderedIndices.map { pages[it] }

    val reduceMotion = LocalReduceMotion.current
    val activeGuidedPanel = if (ordered.size == 1) guidedPanel else null
    // CONSTRAINT: manualPanOverride 与 pan 均不可带 key 重建，否则 pointerInput(Unit) 闭包会持有过期 MutableState，
    // 导致翻页后单页拖动失效、双页拖动误走分镜弹簧动画。
    var manualPanOverride by remember { mutableStateOf(false) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val zoomPanSync = remember { ZoomPanSyncState(zoom, zoomAnchorSeq) }
    LaunchedEffect(startIndex, pages) {
        pan = Offset.Zero
        manualPanOverride = false
        zoomPanSync.reset(zoom, zoomAnchorSeq)
    }

    val currentKnownRatios = orderedIndices.map { knownRatios[it] }
    val needFallbackRatio = currentKnownRatios.any { it == null }
    val fallbackRatio = if (needFallbackRatio) {
        remember(knownRatios.size) {
            val portrait = knownRatios.values.filter { it in 0.45f..1.05f }.sorted()
            if (portrait.isEmpty()) 0.7f else portrait[portrait.size / 2]
        }
    } else {
        0.7f
    }
    val manualCropScale = if (cropSettings.mode == CropMode.MANUAL) {
        cropSettings.manualCropRect()?.let { it.width / it.height } ?: 1f
    } else {
        1f
    }
    val quarterTurn = ((rotationDegrees % 360) + 360) % 360 in setOf(90, 270)
    val ratios = remember(orderedIndices, pages, currentKnownRatios, manualCropScale, quarterTurn, upscaleModel, fallbackRatio) {
        orderedIndices.mapIndexed { pos, idx ->
            val p = pages[idx]
            val knownRatio = currentKnownRatios[pos]
            // CONSTRAINT: 优先采用实际解码比例 knownRatios，未命中时同步嗅探内存/超分缓存比例，
            // 避免首帧按 fallbackRatio 布局、次帧比例回填触发缩放大跳动或双页中缝短暂分离。
            val peeked = if (knownRatio == null) {
                val headers = p.requestHeaders()
                val cachedPayload = app.gamanga.desktop.ui.ImageCache.peekPayload(
                    p.url,
                    headers,
                    app.gamanga.desktop.ui.ImageCache.readerDisplayMaxSide,
                    app.gamanga.desktop.ui.ImageCache.readerDisplayMaxPixels,
                    mediaAccess = p.mediaAccess,
                ) ?: upscaleModel?.let { model ->
                    app.gamanga.desktop.core.upscale.MangaUpscaleService.peek(
                        p.url,
                        model,
                        allowVerticalTiling = false,
                        headers = headers,
                    )
                }
                cachedPayload?.takeIf { it.totalWidth > 0 && it.totalHeight > 0 }
                    ?.let { it.totalWidth.toFloat() / it.totalHeight }
            } else {
                null
            }
            val base = knownRatio
                ?: peeked
                ?: if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else fallbackRatio
            val cropped = (base * manualCropScale).coerceIn(0.15f, 4.0f)
            if (quarterTurn) (1f / cropped).coerceIn(0.15f, 4.0f) else cropped
        }
    }
    val totalRatio = ratios.sum()
    val seamDp = doublePageGapDp.coerceAtLeast(0).toFloat()
    val gapTotal = if (ordered.size > 1) seamDp * (ordered.size - 1) else 0f

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val baseCellHeight = if (totalRatio > 0f) {
            minOf(maxHeight.value, (maxWidth.value - gapTotal) / totalRatio)
        } else {
            maxHeight.value
        }
        val density = LocalDensity.current
        val viewportWpx = with(density) { maxWidth.toPx() }
        val viewportHpx = with(density) { maxHeight.toPx() }
        val basePageWpx = with(density) { (baseCellHeight * totalRatio).dp.toPx() }
        val basePageHpx = with(density) { baseCellHeight.dp.toPx() }

        val singlePageEffectiveCrop = if (cropSettings.mode == CropMode.MANUAL) {
            cropSettings.manualCropRect() ?: CropRect.FULL
        } else {
            CropRect.FULL
        }
        val displayGuidedPanel = remember(
            activeGuidedPanel,
            singlePageEffectiveCrop,
            rotationDegrees,
        ) {
            activeGuidedPanel?.let { panel ->
                transformGuidedPanelToDisplay(
                    panel = panel,
                    crop = singlePageEffectiveCrop,
                    rotationDegrees = rotationDegrees,
                ) ?: GuidedPanel.FULL_PAGE
            }
        }
        val guidedTransform = remember(
            displayGuidedPanel,
            zoom,
            basePageWpx,
            basePageHpx,
            viewportWpx,
            viewportHpx,
        ) {
            displayGuidedPanel?.let { displayPanel ->
                computePanelFocusTransform(
                    panel = displayPanel,
                    basePageWidthPx = basePageWpx,
                    basePageHeightPx = basePageHpx,
                    viewportWidthPx = viewportWpx,
                    viewportHeightPx = viewportHpx,
                    zoomMultiplier = zoom,
                )
            }
        }
        val targetZoom = guidedTransform?.zoom ?: zoom
        // CONSTRAINT: 缩放与分镜平移 State 均不通过 `by` 委托在组合阶段解包，仅在 graphicsLayer 绘制阶段、
        // pointerInput 手势闭包与 snapshotFlow 中读取 .value，并挂入全局 MotionPacingClock 合拍提交，实现零重组低 GPU。
        val isGuidedActive = guidedTransform != null && !manualPanOverride
        val zoomAnimState = rememberPacedFloatState(
            targetValue = targetZoom,
            durationMs = when {
                isGuidedActive -> 200
                zoomInputKind == ReaderZoomInputKind.WHEEL -> 150
                else -> 180
            },
            easing = FastOutSlowInEasing,
            reduced = reduceMotion || (!isGuidedActive && zoomInputKind == ReaderZoomInputKind.DRAG),
        )
        val targetPan = when {
            guidedTransform == null -> Offset.Zero
            !manualPanOverride -> Offset(guidedTransform.panX, guidedTransform.panY)
            else -> pan
        }
        val guidedPanReduced = reduceMotion || guidedTransform == null || manualPanOverride
        val guidedPanXState = rememberPacedFloatState(
            targetValue = targetPan.x,
            durationMs = 200,
            easing = FastOutSlowInEasing,
            reduced = guidedPanReduced,
        )
        val guidedPanYState = rememberPacedFloatState(
            targetValue = targetPan.y,
            durationMs = 200,
            easing = FastOutSlowInEasing,
            reduced = guidedPanReduced,
        )
        // CONSTRAINT: 仅在切换分镜格/翻页/视口尺寸变化时将分镜平移归位居中；
        // 避免同一分镜格内触发 Ctrl+滚轮或右键拖拽缩放时把 manualPanOverride 强行清零。
        LaunchedEffect(displayGuidedPanel, startIndex, pages, basePageWpx, basePageHpx, viewportWpx, viewportHpx) {
            val nextPan = if (guidedTransform != null) {
                Offset(guidedTransform.panX, guidedTransform.panY)
            } else {
                Offset.Zero
            }
            pan = nextPan
            manualPanOverride = false
            zoomPanSync.reset(targetZoom, zoomAnchorSeq, nextPan)
        }

        val maskTarget = displayGuidedPanel?.takeIf { guidedDimMask && !it.isFullPage() }
        // CONSTRAINT: 遮罩动画 State 仅在 Canvas 绘制阶段读取 .value，避免每帧触发 PageSpread 与 RemoteImage 重组。
        val maskAlphaState = rememberPacedFloatState(
            targetValue = if (maskTarget != null) 0.56f else 0f,
            durationMs = 180,
            easing = FastOutSlowInEasing,
            reduced = reduceMotion,
        )
        val maskLeftState = rememberPacedFloatState(
            targetValue = maskTarget?.x ?: 0f,
            durationMs = 200,
            easing = FastOutSlowInEasing,
            reduced = reduceMotion,
        )
        val maskTopState = rememberPacedFloatState(
            targetValue = maskTarget?.y ?: 0f,
            durationMs = 200,
            easing = FastOutSlowInEasing,
            reduced = reduceMotion,
        )
        val maskRightState = rememberPacedFloatState(
            targetValue = maskTarget?.right ?: 1f,
            durationMs = 200,
            easing = FastOutSlowInEasing,
            reduced = reduceMotion,
        )
        val maskBottomState = rememberPacedFloatState(
            targetValue = maskTarget?.bottom ?: 1f,
            durationMs = 200,
            easing = FastOutSlowInEasing,
            reduced = reduceMotion,
        )

        // CONSTRAINT: 手动缩放使用高刚度临界阻尼平滑插值，并在组合期同步快照 (anchorStartZoom, anchorStartPan)
        // （仅读非 Snapshot 的 lastZoom/lastPan，不订阅动画状态），绘制阶段同步计算锚点平移与边界钳制，既零重组又无首帧旧锚点抖动。
        val isGuidedNow = guidedTransform != null
        remember(targetZoom, zoomAnchorSeq, isGuidedNow) {
            if (androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { liveZoomState?.isLiveZoomActive == true } && !isGuidedNow) {
                return@remember Unit
            }
            if (isGuidedNow != zoomPanSync.wasGuided) {
                zoomPanSync.wasGuided = isGuidedNow
                if (!isGuidedNow) {
                    zoomPanSync.reset(zoomPanSync.lastZoom, zoomAnchorSeq, Offset.Zero)
                }
            }
            val zoomChanged = abs(targetZoom - zoomPanSync.lastTargetZoom) > 0.0005f || zoomAnchorSeq != zoomPanSync.lastAnchorSeq
            if (isGuidedNow && zoomChanged && zoomAnchor != null) {
                // CONSTRAINT: 同分镜格内触发带锚点缩放时，从当前渲染位置切入手动锚定模式，
                // 与普通单页/双页共享同一套零重组像素级光标锚定管线。
                val (currentPan, renderedZoom) = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                    val p = if (manualPanOverride) zoomPanSync.lastPan else Offset(guidedPanXState.value, guidedPanYState.value)
                    p to zoomAnimState.value
                }
                manualPanOverride = true
                pan = currentPan
                zoomPanSync.beginZoomTarget(
                    currentRenderedZoom = renderedZoom,
                    currentRenderedPan = currentPan,
                    newTargetZoom = targetZoom,
                    newAnchor = zoomAnchor,
                    newAnchorSeq = zoomAnchorSeq,
                )
            } else if (!isGuidedNow && zoomChanged) {
                // CONSTRAINT: liveZoomState 驱动的单/双页缩放结束后回写 settings.zoom 时，
                // 若 targetZoom 与已渲染 lastZoom 一致则仅同步元数据，绝不重跑 beginZoomTarget 避免停稳瞬间位置错位。
                if (liveZoomState != null && abs(targetZoom - zoomPanSync.lastZoom) <= 0.001f) {
                    zoomPanSync.lastTargetZoom = targetZoom
                    zoomPanSync.lastAnchorSeq = zoomAnchorSeq
                } else {
                    zoomPanSync.beginZoomTarget(
                        currentRenderedZoom = zoomPanSync.lastZoom,
                        currentRenderedPan = zoomPanSync.lastPan,
                        newTargetZoom = targetZoom,
                        newAnchor = zoomAnchor,
                        newAnchorSeq = zoomAnchorSeq,
                    )
                }
            }
            Unit
        }
        val baseHeightDp = baseCellHeight.coerceAtLeast(1f)
        val baseContentWidth = baseHeightDp * totalRatio + gapTotal
        val baseContentHeight = baseHeightDp
        val baseContentWpx = with(density) { baseContentWidth.dp.toPx() }
        val baseContentHpx = with(density) { baseContentHeight.dp.toPx() }
        val baseContentWpxState by rememberUpdatedState(baseContentWpx)
        val baseContentHpxState by rememberUpdatedState(baseContentHpx)
        val viewportWpxState by rememberUpdatedState(viewportWpx)
        val viewportHpxState by rememberUpdatedState(viewportHpx)
        val canPanAtTarget = panLimit(1f, baseContentWpx * targetZoom, viewportWpx) > 0f ||
            panLimit(1f, baseContentHpx * targetZoom, viewportHpx) > 0f

        val guidedActiveState by rememberUpdatedState(guidedTransform != null)
        val rtlState by rememberUpdatedState(rtl)
        val onTapNextState by rememberUpdatedState(onTapNext)
        val onTapPrevState by rememberUpdatedState(onTapPrev)
        val onTapCenterState by rememberUpdatedState(onTapCenter)

        // CONSTRAINT: 非分镜单/双页模式下，liveZoomState.liveZoom 是绘制/手势唯一缩放真源，
        // 缩放起停全程不切换数据源、不翻转 filterQuality，彻底杜绝停稳瞬间的帧间回退与位置错位。
        var isPanning by remember { mutableStateOf(false) }
        val targetZoomState by rememberUpdatedState(targetZoom)
        val zoomInputKindState by rememberUpdatedState(zoomInputKind)
        val pageFilterQuality = FilterQuality.High
        val currentLiveZoomProvider: () -> Float = remember(liveZoomState, zoomAnimState) {
            {
                when {
                    liveZoomState != null && !(guidedActiveState && !manualPanOverride) -> liveZoomState.liveZoom
                    zoomInputKindState == ReaderZoomInputKind.DRAG &&
                        !(guidedActiveState && !manualPanOverride) -> targetZoomState
                    else -> zoomAnimState.value
                }
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .then(
                    if (canPanAtTarget) Modifier.pointerHoverIcon(PointerIcon.Hand)
                    else Modifier
                )
                // CONSTRAINT: 拖拽平移与轻点翻页必须在同一 awaitEachGesture 内以累积位移区分，
                // 不可叠加 clickable 热区或按单帧 delta 判定 touchSlop（慢拖会被误判为轻点翻页）；
                // 必须使用 requireUnconsumed = true 避让子层翻译气泡透视按压，避免松手误触发翻页或中心菜单。
                .pointerInput(Unit) {
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        if (down.isConsumed || currentEvent.buttons.isSecondaryPressed) return@awaitEachGesture
                        var moved = false
                        var last = down.position
                        var totalDx = 0f
                        var totalDy = 0f
                        var swipeX = 0f
                        try {
                            drag(down.id) { change ->
                                val delta = change.position - last
                                last = change.position
                                change.consume()
                                totalDx += delta.x
                                totalDy += delta.y
                                if (!moved && (abs(totalDx) > touchSlop || abs(totalDy) > touchSlop)) {
                                    moved = true
                                }
                                val liveZoom = currentLiveZoomProvider()
                                val lx = panLimit(1f, baseContentWpxState * liveZoom, viewportWpxState)
                                val ly = panLimit(1f, baseContentHpxState * liveZoom, viewportHpxState)
                                if (lx > 0f || ly > 0f) {
                                    if (moved && !isPanning) isPanning = true
                                    if (guidedActiveState && !manualPanOverride) {
                                        pan = Offset(guidedPanXState.value, guidedPanYState.value)
                                    }
                                    manualPanOverride = true
                                    val basePan = if (guidedActiveState) pan else zoomPanSync.lastPan
                                    val nextPan = Offset(
                                        (basePan.x + delta.x).coerceIn(-lx, lx),
                                        (basePan.y + delta.y).coerceIn(-ly, ly),
                                    )
                                    pan = nextPan
                                    zoomPanSync.recordDragPan(nextPan, liveZoom)
                                } else {
                                    swipeX += delta.x
                                }
                            }
                        } finally {
                            if (isPanning) isPanning = false
                        }
                        val liveZoom = currentLiveZoomProvider()
                        val lx = panLimit(1f, baseContentWpxState * liveZoom, viewportWpxState)
                        val ly = panLimit(1f, baseContentHpxState * liveZoom, viewportHpxState)
                        when {
                            !moved -> {
                                if (inCenterTapBand(down.position.x, size.width.toFloat())) {
                                    onTapCenterState()
                                } else if (down.position.x < size.width / 2f) {
                                    if (rtlState) onTapNextState() else onTapPrevState()
                                } else {
                                    if (rtlState) onTapPrevState() else onTapNextState()
                                }
                            }
                            lx <= 0f && ly <= 0f && abs(swipeX) > SWIPE_TURN_PX -> {
                                val forward = if (rtlState) swipeX > 0f else swipeX < 0f
                                if (forward) onTapNextState() else onTapPrevState()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier
                    .align(Alignment.Center)
                    .requiredSize(width = baseContentWidth.dp, height = baseContentHeight.dp)
                    .graphicsLayer {
                        compositingStrategy = CompositingStrategy.Auto
                        clip = false
                        val useLiveZoomSource = liveZoomState != null &&
                            !(guidedActiveState && !manualPanOverride)
                        val z = when {
                            useLiveZoomSource -> {
                                val seq = liveZoomState.dragSessionSeq
                                if (seq != zoomPanSync.lastDragSessionSeq) {
                                    zoomPanSync.lastDragSessionSeq = seq
                                    zoomPanSync.beginZoomTarget(
                                        currentRenderedZoom = zoomPanSync.lastZoom,
                                        currentRenderedPan = zoomPanSync.lastPan,
                                        newTargetZoom = liveZoomState.liveZoom,
                                        newAnchor = liveZoomState.dragAnchor,
                                        newAnchorSeq = zoomPanSync.lastAnchorSeq,
                                    )
                                } else if (liveZoomState.isLiveZoomActive &&
                                    zoomPanSync.anchorCursor == null &&
                                    liveZoomState.dragAnchor != null
                                ) {
                                    zoomPanSync.anchorCursor = liveZoomState.dragAnchor
                                }
                                liveZoomState.liveZoom
                            }
                            zoomInputKindState == ReaderZoomInputKind.DRAG && !(guidedActiveState && !manualPanOverride) ->
                                targetZoomState
                            else -> zoomAnimState.value
                        }
                        // CONSTRAINT: 必须无条件读取 pan，确保滚轮缩放结束后左键拖拽能立即触发 graphicsLayer 重绘；
                        // 平移基准统一取 zoomPanSync.resolveManualPan（保留 anchorStartPan），
                        // 防止连续滚轮或右键拖拽缩放首帧（z == anchorStartZoom）回退陈旧 pan 归零引发闪烁与抽动。
                        if (pan == Offset.Unspecified) Unit
                        val lx = panLimit(1f, baseContentWpxState * z, viewportWpxState)
                        val ly = panLimit(1f, baseContentHpxState * z, viewportHpxState)
                        val currentPan = when {
                            guidedActiveState && !manualPanOverride -> Offset(guidedPanXState.value, guidedPanYState.value)
                            else -> zoomPanSync.resolveManualPan(
                                z = z,
                                limitX = lx,
                                limitY = ly,
                                viewportWpx = viewportWpxState,
                                viewportHpx = viewportHpxState,
                                baseContentWpx = baseContentWpxState,
                                baseContentHpx = baseContentHpxState,
                                isGuided = guidedActiveState && !manualPanOverride,
                            )
                        }
                        scaleX = z
                        scaleY = z
                        translationX = currentPan.x.coerceIn(-lx, lx)
                        translationY = currentPan.y.coerceIn(-ly, ly)
                    },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                orderedIndices.forEachIndexed { i, actualIdx ->
                    if (i > 0 && seamDp > 0f) {
                        Spacer(Modifier.width(seamDp.dp))
                    }
                    key(actualIdx) {
                    val page = pages[actualIdx]
                    val pageAlignment = when {
                        orderedIndices.size == 2 && i == 0 -> Alignment.CenterEnd
                        orderedIndices.size == 2 && i == 1 -> Alignment.CenterStart
                        else -> Alignment.Center
                    }
                    val effectiveCrop = if (cropSettings.mode == CropMode.MANUAL) {
                        cropSettings.manualCropRect() ?: CropRect.FULL
                    } else {
                        CropRect.FULL
                    }
                    // CONSTRAINT: 绝不在组合阶段读取 pan 或用 mutableStateOf 保存 pageCoords，
                    // 改为在 LaunchedEffect 协程内通过 snapshotFlow 观察变换，保持放大填满后拖拽零重组 1:1 跟手。
                    val pageCoordsRef = remember(actualIdx) { arrayOfNulls<LayoutCoordinates>(1) }
                    val latestRatio by rememberUpdatedState(ratios[i])
                    val latestPageAlignment by rememberUpdatedState(pageAlignment)
                    val latestOnPageBoundsChanged by rememberUpdatedState(onPageBoundsChanged)
                    LaunchedEffect(actualIdx) {
                        snapshotFlow {
                            val dragging = liveZoomState?.isLiveZoomActive == true || isPanning
                            if (dragging) {
                                null
                            } else {
                                val effectiveZoom = if (zoomInputKindState == ReaderZoomInputKind.DRAG && !(guidedActiveState && !manualPanOverride)) {
                                    targetZoomState
                                } else {
                                    zoomAnimState.value
                                }
                                listOf(effectiveZoom, pan, guidedPanXState.value, guidedPanYState.value, latestRatio, latestPageAlignment)
                            }
                        }.collect { snapshot ->
                            if (snapshot == null) return@collect
                            val coords = pageCoordsRef[0]
                            if (coords != null && coords.isAttached) {
                                latestOnPageBoundsChanged(
                                    actualIdx,
                                    pageCoordinateBoundsOf(
                                        coords = coords,
                                        displayedAspectRatio = latestRatio,
                                        alignment = latestPageAlignment,
                                    ),
                                )
                            }
                        }
                    }
                    Box(
                        Modifier
                            .height(baseHeightDp.dp)
                            .aspectRatio(ratios[i], matchHeightConstraintsFirst = true)
                            .onGloballyPositioned { coords ->
                                pageCoordsRef[0] = coords
                                latestOnPageBoundsChanged(
                                    actualIdx,
                                    pageCoordinateBoundsOf(
                                        coords = coords,
                                        displayedAspectRatio = latestRatio,
                                        alignment = latestPageAlignment,
                                    ),
                                )
                            }
                    ) {
                        val pageHeaders = remember(page) { page.requestHeaders() }
                        RemoteImage(
                            url = page.url,
                            contentDescription = "第 ${actualIdx + 1} 页",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                            alignment = pageAlignment,
                            filterQuality = pageFilterQuality,
                            headers = pageHeaders,
                            loadDelayMillis = loadDelayMillis,
                            maxDecodeSide = app.gamanga.desktop.ui.ImageCache.readerDisplayMaxSide,
                            maxDecodePixels = app.gamanga.desktop.ui.ImageCache.readerDisplayMaxPixels,
                            colorFilter = colorFilter,
                            cropSettings = cropSettings,
                            rotationDegrees = rotationDegrees,
                            upscaleModel = upscaleModel,
                            upscaleGpu = upscaleGpu,
                            upscaleRevision = upscaleRevision,
                            antiMoireMode = antiMoireMode,
                            mediaAccess = page.mediaAccess,
                            renderScaleMultiplier = if (liveZoomState != null && guidedTransform == null) 1f else targetZoom,
                            liveRenderScaleProvider = currentLiveZoomProvider,
                            onRatioKnown = { r -> onPageRatioKnown(actualIdx, r) },
                        )
                        if (ordered.size == 1) {
                            Canvas(Modifier.fillMaxSize()) {
                                val alpha = maskAlphaState.value
                                if (alpha <= 0.01f) return@Canvas
                                val l = (maskLeftState.value * size.width).coerceIn(0f, size.width)
                                val t = (maskTopState.value * size.height).coerceIn(0f, size.height)
                                val r = (maskRightState.value * size.width).coerceIn(l, size.width)
                                val b = (maskBottomState.value * size.height).coerceIn(t, size.height)
                                val dim = Color.Black.copy(alpha = alpha)
                                if (t > 0f) {
                                    drawRect(dim, topLeft = Offset.Zero, size = Size(size.width, t))
                                }
                                if (b < size.height) {
                                    drawRect(dim, topLeft = Offset(0f, b), size = Size(size.width, size.height - b))
                                }
                                if (l > 0f && b > t) {
                                    drawRect(dim, topLeft = Offset(0f, t), size = Size(l, b - t))
                                }
                                if (r < size.width && b > t) {
                                    drawRect(dim, topLeft = Offset(r, t), size = Size(size.width - r, b - t))
                                }
                                if (r > l && b > t) {
                                    drawRect(
                                        color = Color.White.copy(alpha = alpha * 0.45f),
                                        topLeft = Offset(l, t),
                                        size = Size(r - l, b - t),
                                        style = Stroke(width = 1.dp.toPx()),
                                    )
                                }
                            }
                        }
                        val overlayItems = pageTranslations[actualIdx]
                        if (showTranslationOverlay && !overlayItems.isNullOrEmpty()) {
                            PageBubbleOverlay(
                                items = overlayItems,
                                textDirection = translateTextDirection,
                                targetLang = translateTargetLang,
                                crop = effectiveCrop,
                                rotationDegrees = rotationDegrees,
                                displayedAspectRatio = ratios[i],
                                alignment = pageAlignment,
                                pageKey = actualIdx,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    }
                }
            }
        }
    }
}

/**
 * 统一的阅读器缩放锚点数学工具：确保单/双页与条漫模式共享同一套光标锚定与边界钳制逻辑。
 */
internal object ReaderZoomMath {
    fun anchoredOffset(
        oldZoom: Float,
        newZoom: Float,
        oldOffset: Float,
        cursorPos: Float,
        viewportCenter: Float,
    ): Float {
        if (!oldZoom.isFinite() || !newZoom.isFinite() || !oldOffset.isFinite() ||
            !cursorPos.isFinite() || !viewportCenter.isFinite() ||
            oldZoom <= 0f || abs(newZoom - oldZoom) <= 0.0001f
        ) return if (oldOffset.isFinite()) oldOffset else 0f
        val rel = cursorPos - viewportCenter
        return rel - (rel - oldOffset) * (newZoom / oldZoom)
    }

    fun anchoredPan(
        oldZoom: Float,
        newZoom: Float,
        oldPan: Offset,
        anchor: Offset?,
        viewportWpx: Float,
        viewportHpx: Float,
        limitX: Float,
        limitY: Float,
        baseContentWpx: Float = 0f,
        baseContentHpx: Float = 0f,
    ): Offset {
        val safeLimX = if (limitX.isFinite() && limitX >= 0f) limitX else 0f
        val safeLimY = if (limitY.isFinite() && limitY >= 0f) limitY else 0f
        if (!oldZoom.isFinite() || !newZoom.isFinite() || oldZoom <= 0f || abs(newZoom - oldZoom) <= 0.0001f) {
            return Offset(
                (if (oldPan.x.isFinite()) oldPan.x else 0f).coerceIn(-safeLimX, safeLimX),
                (if (oldPan.y.isFinite()) oldPan.y else 0f).coerceIn(-safeLimY, safeLimY),
            )
        }
        val nextX: Float
        val nextY: Float
        if (anchor != null && viewportWpx > 0f && viewportHpx > 0f) {
            val cx = viewportWpx / 2f
            val cy = viewportHpx / 2f
            // CONSTRAINT: 将缩放锚点钳制在当前已渲染画幅矩形内，避免光标落在左右空白留白区时外推产生“快速抽离感”。
            val clampedAnchorX = if (baseContentWpx.isFinite() && baseContentWpx > 0f) {
                val halfOldW = baseContentWpx * oldZoom / 2f
                anchor.x.coerceIn(cx + oldPan.x - halfOldW, cx + oldPan.x + halfOldW)
            } else {
                anchor.x.coerceIn(0f, viewportWpx)
            }
            val clampedAnchorY = if (baseContentHpx.isFinite() && baseContentHpx > 0f) {
                val halfOldH = baseContentHpx * oldZoom / 2f
                anchor.y.coerceIn(cy + oldPan.y - halfOldH, cy + oldPan.y + halfOldH)
            } else {
                anchor.y.coerceIn(0f, viewportHpx)
            }
            nextX = anchoredOffset(oldZoom, newZoom, oldPan.x, clampedAnchorX, cx)
            nextY = anchoredOffset(oldZoom, newZoom, oldPan.y, clampedAnchorY, cy)
        } else {
            val k = newZoom / oldZoom
            nextX = oldPan.x * k
            nextY = oldPan.y * k
        }
        return Offset(nextX.coerceIn(-safeLimX, safeLimX), nextY.coerceIn(-safeLimY, safeLimY))
    }
}

/**
 * 单页/双页连续右键拖拽缩放的零重组状态：
 * `liveZoom` 仅在 Draw 阶段（graphicsLayer）读取，拖拽过程中不写入顶层 ReaderSettings。
 */
internal class ReaderLiveZoomState(initialZoom: Float) {
    var liveZoom by mutableFloatStateOf(initialZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX))
        private set
    var isDragZooming by mutableStateOf(false)
        private set
    var isWheelZooming by mutableStateOf(false)
        private set
    var dragSessionSeq: Long = 0L
        private set
    var dragAnchor: Offset? = null
        private set
    var wheelTargetZoom: Float = liveZoom
        private set
    private var logVelocity: Float = 0f
    private var chaseOmega: Float = 40f
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    val isLiveZoomActive: Boolean
        get() = isDragZooming || isWheelZooming

    fun syncFromSettings(zoom: Float) {
        if (!isLiveZoomActive) {
            val clamped = zoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
            liveZoom = clamped
            wheelTargetZoom = clamped
            logVelocity = 0f
        }
    }

    fun beginDragZoom(currentZoom: Float) {
        val base = if (isWheelZooming) liveZoom else currentZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
        isWheelZooming = false
        liveZoom = base
        wheelTargetZoom = base
        logVelocity = 0f
        chaseOmega = 56f
        dragAnchor = null
        dragSessionSeq++
        isDragZooming = true
        wakeup.trySend(Unit)
    }

    fun resetTo(zoom: Float) {
        val clamped = zoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
        isDragZooming = false
        isWheelZooming = false
        dragAnchor = null
        liveZoom = clamped
        wheelTargetZoom = clamped
        logVelocity = 0f
        wakeup.trySend(Unit)
    }

    fun setLiveZoom(targetZoom: Float): Float {
        isWheelZooming = false
        val next = targetZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
        wheelTargetZoom = next
        chaseOmega = 56f
        if (!isDragZooming) {
            dragSessionSeq++
            isDragZooming = true
        }
        wakeup.trySend(Unit)
        return next
    }

    fun applyDragZoomDelta(delta: Float, anchor: Offset): Float {
        isWheelZooming = false
        if (dragAnchor == null) dragAnchor = anchor
        // CONSTRAINT: 右键拖拽缩放必须与滚轮共用等比乘法曲线并经临界阻尼平滑缓冲，消除高频 1px 阶跃抖动。
        val steps = delta / ReaderSettings.ZOOM_STEP
        val base = if (isDragZooming) wheelTargetZoom else liveZoom
        val next = ReaderSettings.scaleZoom(base, steps)
        wheelTargetZoom = next
        chaseOmega = 56f
        if (!isDragZooming) {
            dragSessionSeq++
            isDragZooming = true
        }
        wakeup.trySend(Unit)
        return next
    }

    fun endDragZoom(): Float {
        isDragZooming = false
        liveZoom = wheelTargetZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
        wheelTargetZoom = liveZoom
        logVelocity = 0f
        wakeup.trySend(Unit)
        return liveZoom
    }

    /** 滚轮缩放沿用与右键拖拽一致的零重组 Draw 阶段管线，同时保留等比乘法缩放跨度与 16px 光标防微抖。 */
    fun applyWheelZoomDelta(delta: Float, anchor: Offset?): Float {
        if (isDragZooming) isDragZooming = false
        val steps = delta / ReaderSettings.ZOOM_STEP
        val base = if (isWheelZooming) wheelTargetZoom else liveZoom
        val nextTarget = ReaderSettings.scaleZoom(base, steps)
        wheelTargetZoom = nextTarget
        chaseOmega = 40f
        val safeAnchor = anchor?.takeIf { it.x.isFinite() && it.y.isFinite() }
        val curAnchor = dragAnchor
        val anchorMoved = safeAnchor == null ||
            curAnchor == null ||
            !curAnchor.x.isFinite() ||
            !curAnchor.y.isFinite() ||
            (safeAnchor - curAnchor).getDistanceSquared() > 256f
        if (!isWheelZooming || anchorMoved) {
            dragAnchor = safeAnchor
            dragSessionSeq++
        }
        isWheelZooming = true
        wakeup.trySend(Unit)
        return nextTarget
    }

    /** 常驻缩放缓冲追赶循环：拖拽与滚轮统一平滑收敛，避免停顿抖动或同帧竞态丢信号。 */
    suspend fun runWheelZoomLoop(
        reducedMotion: Boolean,
        onCommitZoom: (finalZoom: Float) -> Unit,
    ) {
        try {
            while (currentCoroutineContext().isActive) {
                if (!isWheelZooming && !isDragZooming) {
                    wakeup.receive()
                    continue
                }
                var lastNanos = 0L
                while (currentCoroutineContext().isActive && (isWheelZooming || isDragZooming)) {
                    if (reducedMotion) {
                        if (isDragZooming) {
                            liveZoom = wheelTargetZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
                            logVelocity = 0f
                            wakeup.receive()
                            continue
                        }
                        val settled = finishWheelZoom()
                        onCommitZoom(settled)
                        break
                    }
                    val converged = withFrameNanos { now ->
                        val dt = if (lastNanos == 0L) 0.016f else (now - lastNanos) / 1_000_000_000f
                        lastNanos = now
                        stepWheelChase(dt, omega = chaseOmega)
                    }
                    if (!converged) continue
                    // 排空追赶期残留 token；拖拽/滑块按住期间绝不提前 commit。
                    while (wakeup.tryReceive().isSuccess) { /* drain stale wakeup */ }
                    if (isDragZooming) {
                        wakeup.receive()
                        lastNanos = 0L
                        continue
                    }
                    if (!isWheelZooming) break
                    val woke = withTimeoutOrNull(140L) { wakeup.receive() } != null
                    if (!isWheelZooming && !isDragZooming) break
                    if (woke) {
                        lastNanos = 0L
                        continue
                    }
                    val target = if (wheelTargetZoom.isFinite()) {
                        wheelTargetZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
                    } else {
                        1f
                    }
                    if (abs(liveZoom - target) <= 0.0005f) {
                        val settled = finishWheelZoom()
                        onCommitZoom(settled)
                        break
                    }
                    lastNanos = 0L
                }
            }
        } finally {
            if (isWheelZooming || isDragZooming) {
                isWheelZooming = false
                isDragZooming = false
                wheelTargetZoom = liveZoom
                logVelocity = 0f
            }
        }
    }

    /** 按帧间隔在对数倍率空间以临界阻尼解析解追赶目标倍率，确保位置与速度连续、零过冲且全倍率速率恒定。 */
    fun stepWheelChase(dtSec: Float, omega: Float = chaseOmega): Boolean {
        val target = if (wheelTargetZoom.isFinite()) {
            wheelTargetZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
        } else {
            1f
        }
        val (nextZoom, nextVel) = stepCriticallyDampedLogZoom(liveZoom, logVelocity, target, dtSec, omega)
        liveZoom = nextZoom
        logVelocity = nextVel
        return nextZoom == target && nextVel == 0f
    }

    fun finishWheelZoom(): Float {
        isWheelZooming = false
        liveZoom = wheelTargetZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
        logVelocity = 0f
        return liveZoom
    }
}

/** 对数倍率空间临界阻尼二阶解析闭合解，确保连续缩放 C1 丝滑无顿跳、绝对零过冲且防御 NaN/Infinity。 */
internal fun stepCriticallyDampedLogZoom(
    current: Float,
    velocity: Float,
    target: Float,
    dtSec: Float,
    omega: Float = 40f,
): Pair<Float, Float> {
    val safeTarget = if (target.isFinite()) target.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX) else 1f
    val safeCur = if (current.isFinite()) current.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX) else safeTarget
    val safeVel = if (velocity.isFinite()) velocity.toDouble() else 0.0
    val safeDt = (if (dtSec.isFinite()) dtSec.coerceIn(0.004f, 0.064f) else 0.016f).toDouble()
    val safeOmega = (if (omega.isFinite() && omega > 1f) omega else 40f).toDouble()
    val logTarget = kotlin.math.ln(safeTarget.toDouble())
    val x = kotlin.math.ln(safeCur.toDouble()) - logTarget
    val e = kotlin.math.exp(-safeOmega * safeDt)
    val c2 = safeVel + safeOmega * x
    val nextX = (x + c2 * safeDt) * e
    val nextV = (c2 - safeOmega * (x + c2 * safeDt)) * e
    return if (abs(nextX) <= 0.0006 && abs(nextV) <= 0.05) {
        safeTarget to 0f
    } else {
        kotlin.math.exp(logTarget + nextX).toFloat().coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX) to nextV.toFloat()
    }
}

internal class ZoomPanSyncState(
    var lastZoom: Float,
    var lastAnchorSeq: Long,
    var lastPan: Offset = Offset.Zero,
) {
    var wasGuided: Boolean = false
    var lastDragSessionSeq: Long = 0L
    var lastTargetZoom: Float = lastZoom
    var anchorStartZoom: Float = lastZoom
    var anchorStartPan: Offset = lastPan
    var anchorCursor: Offset? = null

    fun reset(zoom: Float, anchorSeq: Long, pan: Offset = Offset.Zero) {
        lastZoom = zoom
        lastTargetZoom = zoom
        lastAnchorSeq = anchorSeq
        lastPan = pan
        anchorStartZoom = zoom
        anchorStartPan = pan
        anchorCursor = null
    }

    fun beginZoomTarget(
        currentRenderedZoom: Float,
        currentRenderedPan: Offset,
        newTargetZoom: Float,
        newAnchor: Offset?,
        newAnchorSeq: Long,
    ) {
        anchorStartZoom = currentRenderedZoom
        anchorStartPan = currentRenderedPan
        anchorCursor = newAnchor
        lastTargetZoom = newTargetZoom
        lastAnchorSeq = newAnchorSeq
    }

    fun recordDragPan(nextPan: Offset, currentZoom: Float = lastZoom) {
        lastZoom = currentZoom
        lastPan = nextPan
        anchorStartZoom = currentZoom
        anchorStartPan = nextPan
    }

    fun resolveManualPan(
        z: Float,
        limitX: Float,
        limitY: Float,
        viewportWpx: Float,
        viewportHpx: Float,
        baseContentWpx: Float,
        baseContentHpx: Float,
        isGuided: Boolean,
    ): Offset {
        val resolved = if (!isGuided && abs(z - anchorStartZoom) > 0.0005f) {
            ReaderZoomMath.anchoredPan(
                oldZoom = anchorStartZoom,
                newZoom = z,
                oldPan = anchorStartPan,
                anchor = anchorCursor,
                viewportWpx = viewportWpx,
                viewportHpx = viewportHpx,
                limitX = limitX,
                limitY = limitY,
                baseContentWpx = baseContentWpx,
                baseContentHpx = baseContentHpx,
            )
        } else {
            val safeLimX = if (limitX.isFinite()) limitX.coerceAtLeast(0f) else 0f
            val safeLimY = if (limitY.isFinite()) limitY.coerceAtLeast(0f) else 0f
            val px = if (anchorStartPan.x.isFinite()) anchorStartPan.x else 0f
            val py = if (anchorStartPan.y.isFinite()) anchorStartPan.y else 0f
            val clamped = Offset(
                px.coerceIn(-safeLimX, safeLimX),
                py.coerceIn(-safeLimY, safeLimY),
            )
            anchorStartPan = clamped
            clamped
        }
        lastZoom = z
        lastPan = resolved
        return resolved
    }
}
