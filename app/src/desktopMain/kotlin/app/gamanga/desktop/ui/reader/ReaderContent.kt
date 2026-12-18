package app.gamanga.desktop.ui.reader

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.model.CropMode
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.READER_DISPLAY_MAX_PIXELS
import app.gamanga.desktop.model.READER_DISPLAY_MAX_SIDE
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.inCenterTapBand
import app.gamanga.desktop.model.panLimit
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.RemoteImage
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SWIPE_TURN_PX = 48f

/**
 * 单页/双页渲染：布局层缩放 + 位移平移 + 轻点/横滑翻页。
 *
 * CONSTRAINT: 缩放必须在布局层直接放大目标尺寸并用 offset lambda 在布局阶段平移，
 * 不得改用 graphicsLayer(scaleX/scaleY)，否则高分扫描图放大时 Skia 反复重建离屏纹理易卡顿或触发 GPU 异常。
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
    antiMoire: Boolean = false,
) {
    val indices = (0 until count).mapNotNull { offset ->
        val idx = startIndex + offset
        if (idx in pages.indices) idx else null
    }
    if (indices.isEmpty()) return
    val orderedIndices = if (rtl) indices.reversed() else indices
    val ordered = orderedIndices.map { pages[it] }

    var pan by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(startIndex, pages) {
        pan = Offset.Zero
    }

    val animatedZoom by animateFloatAsState(
        targetValue = zoom,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f),
        label = "readerPageZoom",
    )

    val fallbackRatio = remember(knownRatios) {
        val portrait = knownRatios.values.filter { it in 0.45f..1.05f }.sorted()
        if (portrait.isEmpty()) 0.7f else portrait[portrait.size / 2]
    }
    val manualCropScale = if (cropSettings.mode == CropMode.MANUAL) {
        cropSettings.manualCropRect()?.let { it.width / it.height } ?: 1f
    } else {
        1f
    }
    val quarterTurn = ((rotationDegrees % 360) + 360) % 360 in setOf(90, 270)
    val ratios = orderedIndices.map { idx ->
        val p = pages[idx]
        // CONSTRAINT: 优先采用实际解码比例 knownRatios，未命中时同步嗅探内存/超分缓存比例，
        // 避免首帧按 fallbackRatio 布局、次帧比例回填触发缩放大跳动或双页中缝短暂分离。
        val peeked = if (knownRatios[idx] == null) {
            val headers = p.requestHeaders()
            val cachedPayload = app.gamanga.desktop.ui.ImageCache.peekPayload(
                p.url,
                headers,
                READER_DISPLAY_MAX_SIDE,
                READER_DISPLAY_MAX_PIXELS,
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
        val base = knownRatios[idx]
            ?: peeked
            ?: if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else fallbackRatio
        val cropped = (base * manualCropScale).coerceIn(0.15f, 4.0f)
        if (quarterTurn) (1f / cropped).coerceIn(0.15f, 4.0f) else cropped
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
        val cellHeight = (baseCellHeight * animatedZoom).coerceAtLeast(1f)
        val contentWidth = cellHeight * totalRatio + gapTotal
        val contentHeight = cellHeight

        val density = LocalDensity.current
        val contentWpx = with(density) { contentWidth.dp.toPx() }
        val contentHpx = with(density) { contentHeight.dp.toPx() }
        val viewportWpx = with(density) { maxWidth.toPx() }
        val viewportHpx = with(density) { maxHeight.toPx() }
        val limitX = panLimit(1f, contentWpx, viewportWpx)
        val limitY = panLimit(1f, contentHpx, viewportHpx)

        val limitXState by rememberUpdatedState(limitX)
        val limitYState by rememberUpdatedState(limitY)
        val rtlState by rememberUpdatedState(rtl)
        val onTapNextState by rememberUpdatedState(onTapNext)
        val onTapPrevState by rememberUpdatedState(onTapPrev)
        val onTapCenterState by rememberUpdatedState(onTapCenter)

        Box(
            Modifier
                .fillMaxSize()
                .then(
                    if (limitX > 0f || limitY > 0f) Modifier.pointerHoverIcon(PointerIcon.Hand)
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
                        drag(down.id) { change ->
                            val delta = change.position - last
                            last = change.position
                            change.consume()
                            totalDx += delta.x
                            totalDy += delta.y
                            if (!moved && (abs(totalDx) > touchSlop || abs(totalDy) > touchSlop)) {
                                moved = true
                            }
                            val lx = limitXState
                            val ly = limitYState
                            if (lx > 0f || ly > 0f) {
                                pan = Offset(
                                    (pan.x + delta.x).coerceIn(-lx, lx),
                                    (pan.y + delta.y).coerceIn(-ly, ly),
                                )
                            } else {
                                swipeX += delta.x
                            }
                        }
                        val lx = limitXState
                        val ly = limitYState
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
                    .offset {
                        IntOffset(
                            pan.x.coerceIn(-limitXState, limitXState).roundToInt(),
                            pan.y.coerceIn(-limitYState, limitYState).roundToInt(),
                        )
                    }
                    // CONSTRAINT: 必须用 requiredSize 忽略父约束，否则放大内容会被父容器压回视口尺寸。
                    .requiredSize(width = contentWidth.dp, height = contentHeight.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                orderedIndices.forEachIndexed { i, actualIdx ->
                    if (i > 0 && seamDp > 0f) {
                        Spacer(Modifier.width(seamDp.dp))
                    }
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
                    Box(
                        Modifier
                            .height(cellHeight.dp)
                            .aspectRatio(ratios[i], matchHeightConstraintsFirst = true)
                            .onGloballyPositioned { coords ->
                                onPageBoundsChanged(
                                    actualIdx,
                                    pageCoordinateBoundsOf(
                                        coords = coords,
                                        displayedAspectRatio = ratios[i],
                                        alignment = pageAlignment,
                                    ),
                                )
                            }
                    ) {
                        RemoteImage(
                            url = page.url,
                            contentDescription = "第 ${actualIdx + 1} 页",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                            alignment = pageAlignment,
                            filterQuality = FilterQuality.High,
                            headers = page.requestHeaders(),
                            loadDelayMillis = loadDelayMillis,
                            maxDecodeSide = READER_DISPLAY_MAX_SIDE,
                            maxDecodePixels = READER_DISPLAY_MAX_PIXELS,
                            colorFilter = colorFilter,
                            cropSettings = cropSettings,
                            rotationDegrees = rotationDegrees,
                            upscaleModel = upscaleModel,
                            upscaleGpu = upscaleGpu,
                            upscaleRevision = upscaleRevision,
                            antiMoire = antiMoire,
                            mediaAccess = page.mediaAccess,
                            onRatioKnown = { r -> onPageRatioKnown(actualIdx, r) },
                        )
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
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }
}
