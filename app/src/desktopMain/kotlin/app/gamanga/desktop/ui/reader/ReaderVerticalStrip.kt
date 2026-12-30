package app.gamanga.desktop.ui.reader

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.translate.AiTranslateItem
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.translate.TranslateTextDirection
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.model.AntiMoireMode
import app.gamanga.desktop.model.CropMode
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.StripChapterChunk
import app.gamanga.desktop.model.StripFeedRow
import app.gamanga.desktop.model.WHEEL_SCROLL_PX_PER_LINE
import app.gamanga.desktop.model.fitHeightColumnWidth
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.RemoteImage
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/** 条漫视口中心缩放锚点：锁死缩放起帧视口中心所落真实页项与项内比例，缩放全程不随鼠标飘移跨页。 */
internal data class StripCenterAnchor(
    val itemIndex: Int,
    val itemFraction: Float,
    val baseItemSizePx: Float,
    val startZoom: Float,
    val isFixedSize: Boolean = false,
)

/** 纯函数：基于视口中心真实页项不变量计算缩放后应挂入 `LazyListState.requestScrollToItem` 的目标 (index, offset)。 */
internal fun computeVerticalCenterScrollTarget(
    anchor: StripCenterAnchor,
    newZoom: Float,
    viewportSizePx: Float,
    itemMainSizeEstimator: (Int) -> Int,
): Pair<Int, Int> {
    if (anchor.itemIndex < 0 ||
        !newZoom.isFinite() || newZoom <= 0f ||
        !anchor.startZoom.isFinite() || anchor.startZoom <= 0f ||
        !anchor.baseItemSizePx.isFinite() || !viewportSizePx.isFinite()
    ) {
        return 0 to 0
    }
    val newAnchorSize = if (anchor.isFixedSize) {
        anchor.baseItemSizePx.coerceAtLeast(1f)
    } else {
        (anchor.baseItemSizePx * (newZoom / anchor.startZoom)).coerceAtLeast(1f)
    }
    val desiredOffset = (anchor.itemFraction.coerceIn(0f, 1f) * newAnchorSize - viewportSizePx / 2f).roundToInt()
    if (desiredOffset >= 0) {
        return anchor.itemIndex to desiredOffset
    }
    var remaining = -desiredOffset
    var idx = anchor.itemIndex - 1
    while (idx >= 0) {
        val h = itemMainSizeEstimator(idx).coerceAtLeast(1)
        if (remaining <= h) {
            return idx to (h - remaining).coerceAtLeast(0)
        }
        remaining -= h
        idx--
    }
    return 0 to 0
}

/** 纯函数：基于纯几何居中模型将条漫副轴偏移钳制在 `[-maxPan, +maxPan]`，窄于视口恒为 0。 */
internal fun clampCrossPanPx(
    panPx: Float,
    contentCrossPx: Float,
    viewportCrossPx: Float,
): Float {
    if (!panPx.isFinite() || !contentCrossPx.isFinite() || !viewportCrossPx.isFinite()) return 0f
    val maxPan = ((contentCrossPx - viewportCrossPx) / 2f).coerceAtLeast(0f)
    return if (maxPan <= 0f) 0f else panPx.coerceIn(-maxPan, maxPan)
}

/** 纯函数：缩放前后保持副轴内容中心点同帧等比映射并实时钳制，消除跨满屏宽时的 1 帧拉锯抽搐。 */
internal fun computeCrossPanAfterZoom(
    oldPanPx: Float,
    oldZoom: Float,
    newZoom: Float,
    contentBaseCrossPx: Float,
    viewportCrossPx: Float,
): Float {
    if (!oldZoom.isFinite() || oldZoom <= 0f || !newZoom.isFinite() || newZoom <= 0f) return 0f
    val scaled = if (oldPanPx.isFinite()) oldPanPx * (newZoom / oldZoom) else 0f
    return clampCrossPanPx(scaled, contentBaseCrossPx * newZoom, viewportCrossPx)
}

/**
 * 条漫模式独立缩放控制器：维护双轨缩放真源并由单一常驻协程驱动。
 *
 * CONSTRAINT:
 * 1) 放大交互期（currentZoom >= layoutZoom）仅驱动外层 graphicsLayer(scale >= 1f) 做零重排预览，
 *    停稳/开始拖动时一次性落位 layoutZoom + requestScrollToItem；
 * 2) 缩小期绝不让 scale < 1f 露出外圈留白，而是直接驱动 layoutZoom 宽/高并同步补偿主轴偏移。
 */
internal class VerticalStripZoomController(initialZoom: Float) {
    private val clampedInit = initialZoom.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX)
    var currentZoom by mutableFloatStateOf(clampedInit)
        private set
    var layoutZoom by mutableFloatStateOf(clampedInit)
        private set
    val liveScale: Float
        get() = if (layoutZoom > 0f) (currentZoom / layoutZoom).coerceAtLeast(1f) else 1f
    val hasUnsettledPreview: Boolean
        get() = abs(currentZoom - layoutZoom) > 0.0005f
    var isZooming by mutableStateOf(false)
        private set
    var targetZoom: Float = clampedInit
        private set
    var instantMode: Boolean = false
        private set
    private var interactionHeld: Boolean = false
    private var logVelocity: Float = 0f
    private var chaseOmega: Float = 40f
    private val wakeup = Channel<Unit>(Channel.CONFLATED)

    private fun normalize(z: Float): Float =
        if (z.isFinite()) z.coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX) else 1f

    fun syncFromSettings(zoom: Float) {
        if (!isZooming && !interactionHeld) {
            val next = normalize(zoom)
            // CONSTRAINT: 停手持久化回写同值时保留既有 layoutZoom，避免二次 LazyColumn 重排产生微调抖动。
            if (abs(next - currentZoom) <= 0.001f) return
            currentZoom = next
            layoutZoom = next
            targetZoom = next
            logVelocity = 0f
        }
    }

    fun beginHeldInteraction() {
        interactionHeld = true
        instantMode = false
        chaseOmega = 56f
        isZooming = true
        wakeup.trySend(Unit)
    }

    fun applyWheelDelta(delta: Float) {
        val steps = delta / ReaderSettings.ZOOM_STEP
        val base = if (isZooming) targetZoom else currentZoom
        targetZoom = ReaderSettings.scaleZoom(base, steps)
        instantMode = false
        chaseOmega = 40f
        isZooming = true
        wakeup.trySend(Unit)
    }

    fun applyDragDelta(delta: Float) {
        val steps = delta / ReaderSettings.ZOOM_STEP
        val base = if (isZooming) targetZoom else currentZoom
        targetZoom = ReaderSettings.scaleZoom(base, steps)
        // CONSTRAINT: 右键拖拽缩放期间锁定 interactionHeld 并走高刚度临界阻尼缓冲，
        // 避免停顿超过 140ms 提前固化 layoutZoom 引发二次重排抽搐。
        interactionHeld = true
        instantMode = false
        chaseOmega = 56f
        isZooming = true
        wakeup.trySend(Unit)
    }

    fun setSliderZoom(zoom: Float) {
        targetZoom = normalize(zoom)
        interactionHeld = true
        instantMode = false
        chaseOmega = 56f
        isZooming = true
        wakeup.trySend(Unit)
    }

    fun stepBy(delta: Float) {
        val steps = delta / ReaderSettings.ZOOM_STEP
        val base = if (isZooming) targetZoom else currentZoom
        targetZoom = ReaderSettings.scaleZoom(base, steps)
        instantMode = false
        chaseOmega = 40f
        isZooming = true
        wakeup.trySend(Unit)
    }

    fun resetTo(zoom: Float = 1f) {
        val next = normalize(zoom)
        interactionHeld = false
        targetZoom = next
        logVelocity = 0f
        instantMode = true
        isZooming = true
        wakeup.trySend(Unit)
    }

    fun endInteraction() {
        interactionHeld = false
        instantMode = false
        wakeup.trySend(Unit)
    }

    internal fun snapTo(zoom: Float) {
        val next = normalize(zoom)
        currentZoom = next
        layoutZoom = next
        targetZoom = next
        logVelocity = 0f
        isZooming = false
        interactionHeld = false
        instantMode = false
    }

    internal fun applyVisualZoom(nextZoom: Float) {
        currentZoom = normalize(nextZoom)
    }

    internal fun applyLayoutZoom(nextZoom: Float) {
        val next = normalize(nextZoom)
        currentZoom = next
        layoutZoom = next
    }

    internal fun commitLayoutToCurrent() {
        layoutZoom = currentZoom
    }

    internal fun markZoomCommitted(): Float {
        val settled = normalize(targetZoom)
        currentZoom = settled
        targetZoom = settled
        logVelocity = 0f
        isZooming = false
        return settled
    }

    internal fun markSettled(): Float {
        val settled = normalize(targetZoom)
        currentZoom = settled
        layoutZoom = settled
        targetZoom = settled
        logVelocity = 0f
        isZooming = false
        return settled
    }

    suspend fun runZoomLoop(
        reducedMotion: Boolean,
        onApplyStep: (nextZoom: Float) -> Unit,
        onCommitZoom: (finalZoom: Float) -> Unit,
    ) {
        try {
            while (currentCoroutineContext().isActive) {
                if (!isZooming && abs(targetZoom - currentZoom) <= 0.0005f) {
                    wakeup.receive()
                    continue
                }
                var lastNanos = 0L
                while (currentCoroutineContext().isActive && isZooming) {
                    val target = normalize(targetZoom)
                    val cur = currentZoom
                    if (abs(target - cur) <= 0.0005f && abs(logVelocity) <= 0.05f) {
                        if (cur != target) onApplyStep(target)
                        // 排空残留 token；手势/滑块仍按住时绝不提前固化，避免中途回拉二次重排抽搐。
                        while (wakeup.tryReceive().isSuccess) { /* drain stale wakeup */ }
                        if (interactionHeld) {
                            wakeup.receive()
                            lastNanos = 0L
                            continue
                        }
                        val woke = withTimeoutOrNull(140L) { wakeup.receive() } != null
                        if (woke) {
                            lastNanos = 0L
                            continue
                        }
                        if (!interactionHeld && abs(normalize(targetZoom) - currentZoom) <= 0.0005f) {
                            val settled = markZoomCommitted()
                            onCommitZoom(settled)
                            break
                        }
                        lastNanos = 0L
                        continue
                    }
                    if (reducedMotion || instantMode) {
                        withFrameNanos { }
                        logVelocity = 0f
                        onApplyStep(normalize(targetZoom))
                        lastNanos = 0L
                    } else {
                        val (next, nextVel) = withFrameNanos { now ->
                            val dt = if (lastNanos == 0L) 0.016f else (now - lastNanos) / 1_000_000_000f
                            lastNanos = now
                            stepCriticallyDampedLogZoom(currentZoom, logVelocity, normalize(targetZoom), dt, omega = chaseOmega)
                        }
                        logVelocity = nextVel
                        onApplyStep(next)
                    }
                }
            }
        } finally {
            // CONSTRAINT: 切回单/双页取消协程时必须复位交互态并落位 layoutZoom，防止残留非 1.0 liveScale。
            isZooming = false
            interactionHeld = false
            instantMode = false
            logVelocity = 0f
            layoutZoom = currentZoom
            targetZoom = currentZoom
        }
    }
}

/**
 * 独立条漫阅读视图：隔离缩放状态与 LazyColumn/LazyRow 重组范围，
 * 避免条漫连续缩放触发外层 ReaderScreen 全量重组。
 */
@Composable
internal fun ReaderVerticalStrip(
    listState: LazyListState,
    pages: List<PageImage>,
    resolvedChapters: List<SourceChapter>,
    chapterIndex: Int,
    stripChunks: List<StripChapterChunk>,
    stripRows: List<StripFeedRow>,
    streamActive: Boolean,
    appendingNext: Boolean,
    appendBlockedChId: String?,
    rotationDegrees: Int,
    learnedRatio: Float,
    ratioLookup: (url: String) -> Float?,
    onLearnRatio: (Float) -> Unit,
    onPageRatioKnown: (url: String, ratio: Float) -> Unit,
    zoomController: VerticalStripZoomController,
    settingsZoom: Float,
    onCommitZoom: (Float) -> Unit,
    scrollController: ReaderScrollController,
    visibleOnly: Boolean,
    isLocalSource: Boolean,
    imageLoadDelay: Long,
    activeColorFilter: ColorFilter?,
    crop: ReaderCropSettings,
    activeUpscaleModel: UpscaleModelId?,
    upscaleGpu: Boolean,
    upscaleRevision: Int,
    antiMoireMode: AntiMoireMode,
    translateOverlayOnPage: Boolean,
    chapterTranslations: Map<Int, List<AiTranslateItem>>,
    translateTextDirection: TranslateTextDirection,
    translateTargetLang: TranslateTargetLang,
    primaryInk: Color,
    secondaryInk: Color,
    dividerColor: Color,
    onTapStepPxChanged: (Float) -> Unit,
    onTapCenter: () -> Unit,
    onPageBoundsChanged: (pageIndex: Int, bounds: PageCoordinateBounds) -> Unit,
    onJumpNextChapter: () -> Unit,
    onReturnToShelf: () -> Unit,
    onDragStartLog: (String) -> Unit,
) {
    val reduceMotion = LocalReduceMotion.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val quarterTurn = rotationDegrees == 90 || rotationDegrees == 270
        val reverseHorizontal = rotationDegrees == 90
        val density = LocalDensity.current
        val viewportWpx = with(density) { maxWidth.toPx() }
        val viewportHpx = with(density) { maxHeight.toPx() }
        val viewportExtentPx = if (quarterTurn) viewportWpx else viewportHpx
        val tapScrollStepPx = (viewportExtentPx * 0.85f).coerceAtLeast(WHEEL_SCROLL_PX_PER_LINE * 1.5f)
        LaunchedEffect(tapScrollStepPx) { onTapStepPxChanged(tapScrollStepPx) }

        val firstPage = pages.firstOrNull()
        val columnRatio = remember(firstPage?.url, firstPage?.width, firstPage?.height, learnedRatio) {
            firstPage?.let { ratioLookup(it.url) }
                ?: firstPage?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height }
                ?: learnedRatio.takeIf { it > 0f }
                ?: 0.7f
        }
        val fitWidth = fitHeightColumnWidth(maxWidth.value, maxHeight.value, columnRatio)
        val fitWidthPx = with(density) { fitWidth.dp.toPx() }
        val layoutWidth = with(density) { (fitWidthPx * zoomController.layoutZoom).toDp() }
        val layoutHeight = with(density) { (viewportHpx * zoomController.layoutZoom).toDp() }
        var crossPanPx by remember { mutableFloatStateOf(0f) }
        // CONSTRAINT: 用 derivedStateOf 隔离布尔跨阈订阅，避免放大预览期每帧 currentZoom 变化触发 BoxWithConstraints 全量重组。
        val needsCrossPan by remember(quarterTurn, viewportHpx, viewportWpx, fitWidthPx, zoomController) {
            derivedStateOf {
                val curCross = (if (quarterTurn) viewportHpx else fitWidthPx) * zoomController.currentZoom
                val curVp = if (quarterTurn) viewportHpx else viewportWpx
                curCross > curVp + 0.5f
            }
        }
        val liveScaleProvider = remember(zoomController) { { zoomController.liveScale } }
        val pageCoordsMap = remember { HashMap<Int, LayoutCoordinates>() }
        // 普通 holder 保存非组合期缩放状态，避免连续缩放时产生额外 Snapshot 订阅开销。
        val zoomState = remember {
            object {
                var prevZoom: Float = zoomController.currentZoom
                var centerAnchor: StripCenterAnchor? = null
                var lastChapterIndex: Int = chapterIndex
            }
        }
        val effectiveCrop = if (crop.mode == CropMode.MANUAL) {
            crop.manualCropRect() ?: CropRect.FULL
        } else {
            CropRect.FULL
        }

        val latestQuarterTurn by rememberUpdatedState(quarterTurn)
        val latestViewportWpx by rememberUpdatedState(viewportWpx)
        val latestViewportHpx by rememberUpdatedState(viewportHpx)
        val latestFitWidthPx by rememberUpdatedState(fitWidthPx)
        val latestOnCommitZoom by rememberUpdatedState(onCommitZoom)
        val latestPages by rememberUpdatedState(pages)
        val latestStripRows by rememberUpdatedState(stripRows)
        val latestStreamActive by rememberUpdatedState(streamActive)
        val latestLearnedRatio by rememberUpdatedState(learnedRatio)
        val latestEffectiveCrop by rememberUpdatedState(effectiveCrop)
        val latestOnPageBoundsChanged by rememberUpdatedState(onPageBoundsChanged)
        val lastQuarterTurn = remember { booleanArrayOf(quarterTurn) }

        fun clampedCrossPanFor(qt: Boolean, vpW: Float, vpH: Float, fitW: Float): Float {
            val curCross = (if (qt) vpH else fitW) * zoomController.currentZoom
            val curVp = if (qt) vpH else vpW
            return clampCrossPanPx(crossPanPx, curCross, curVp)
        }

        fun estimateItemMainSizePx(itemIndex: Int, newCrossExtentPx: Float, oldLayoutZoom: Float): Int {
            val isFixed = if (latestStreamActive && latestStripRows.isNotEmpty()) {
                latestStripRows.getOrNull(itemIndex) is StripFeedRow.Divider
            } else {
                itemIndex >= latestPages.size
            }
            val cropScale = (latestEffectiveCrop.width / latestEffectiveCrop.height).coerceIn(0.15f, 4f)
            val rowPage = if (latestStreamActive && latestStripRows.isNotEmpty()) {
                val r = latestStripRows.getOrNull(itemIndex) ?: return with(density) { 160.dp.roundToPx() }
                if (r is StripFeedRow.Divider) {
                    return if (latestQuarterTurn) with(density) { 180.dp.roundToPx() } else with(density) { 72.dp.roundToPx() }
                }
                (r as? StripFeedRow.Page)?.page
            } else {
                latestPages.getOrNull(itemIndex)
            }
            val knownRatio = rowPage?.let { p ->
                ratioLookup(p.url)
                    ?: p.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height }
            }
            // CONSTRAINT: 连续缩放锚定期间优先按真实宽高比直接解析计算新页高，消除逐帧取整 measured.size 误差累加抖动；
            // 仅在缺失真实比例或属于页脚等固定项时回退实测尺寸外推。
            if (isFixed) {
                val measuredFixed = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == itemIndex }
                if (measuredFixed != null && measuredFixed.size > 0) return measuredFixed.size
            }
            if (knownRatio == null || zoomState.centerAnchor == null) {
                val measured = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == itemIndex }
                if (measured != null && measured.size > 0 && oldLayoutZoom > 0f) {
                    if (measured.key == "chapter-footer") return measured.size
                    val crossBase = if (latestQuarterTurn) latestViewportHpx else latestFitWidthPx
                    val ratioZoom = if (crossBase > 0f) newCrossExtentPx / (crossBase * oldLayoutZoom) else 1f
                    return (measured.size * ratioZoom).roundToInt().coerceAtLeast(1)
                }
            }
            if (rowPage == null) return with(density) { 160.dp.roundToPx() }
            val itemRatio = knownRatio ?: latestLearnedRatio.takeIf { it > 0f } ?: 0.7f
            val safeRatio = (itemRatio * cropScale).coerceIn(0.1f, 6.0f)
            return if (latestQuarterTurn) {
                (newCrossExtentPx * safeRatio).roundToInt().coerceAtLeast(1)
            } else {
                (newCrossExtentPx / safeRatio).roundToInt().coerceAtLeast(1)
            }
        }

        fun captureCenterAnchor(startZoom: Float): StripCenterAnchor? {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo
            if (visible.isEmpty()) return null
            val vpStart = info.viewportStartOffset
            val vpSize = (info.viewportEndOffset - info.viewportStartOffset).coerceAtLeast(1)
            val vpCenter = vpStart + vpSize / 2
            val hit = visible.firstOrNull { vpCenter in it.offset until (it.offset + it.size) }
                ?: visible.minByOrNull { abs((it.offset + it.size / 2) - vpCenter) }
                ?: return null
            val sizePx = hit.size.coerceAtLeast(1).toFloat()
            val frac = ((vpCenter - hit.offset).toFloat() / sizePx).coerceIn(0f, 1f)
            val isFixed = hit.key == "chapter-footer" ||
                (latestStreamActive && latestStripRows.getOrNull(hit.index) is StripFeedRow.Divider)
            return StripCenterAnchor(
                itemIndex = hit.index,
                itemFraction = frac,
                baseItemSizePx = sizePx,
                startZoom = startZoom.coerceAtLeast(ReaderSettings.ZOOM_MIN),
                isFixedSize = isFixed,
            )
        }

        fun settleLayoutZoomIfNeeded() {
            if (!zoomController.hasUnsettledPreview) return
            Snapshot.withMutableSnapshot {
                val baseZoom = zoomController.layoutZoom
                val targetZoom = zoomController.currentZoom
                val qt = latestQuarterTurn
                val totalItems = listState.layoutInfo.totalItemsCount
                val visibleItems = listState.layoutInfo.visibleItemsInfo
                // CONSTRAINT: 进度条/书签 jumpToItem 可能跳过运动监听，落位前必须校验旧锚点仍在可见区，否则重新抓取视口中心页防拉回旧页。
                val existing = zoomState.centerAnchor?.takeIf { anchor ->
                    anchor.itemIndex in 0 until totalItems && visibleItems.any { it.index == anchor.itemIndex }
                }
                val activeAnchor = existing ?: captureCenterAnchor(baseZoom)
                val crossBase = if (qt) latestViewportHpx else latestFitWidthPx
                val crossViewport = if (qt) latestViewportHpx else latestViewportWpx
                if (activeAnchor != null) {
                    val mainViewport = if (qt) latestViewportWpx else latestViewportHpx
                    val newCrossSize = crossBase * targetZoom
                    val (targetIdx, targetOff) = computeVerticalCenterScrollTarget(
                        anchor = activeAnchor,
                        newZoom = targetZoom,
                        viewportSizePx = mainViewport,
                        itemMainSizeEstimator = { idx -> estimateItemMainSizePx(idx, newCrossSize, baseZoom) },
                    )
                    listState.requestScrollToItem(targetIdx, targetOff)
                }
                zoomController.commitLayoutToCurrent()
                crossPanPx = clampCrossPanPx(crossPanPx, crossBase * targetZoom, crossViewport)
                zoomState.centerAnchor = null
                zoomState.prevZoom = targetZoom
            }
        }

        // 切章时仅直接收敛 layoutZoom 而不调用 requestScrollToItem，避免覆盖 ReaderScreen 为新章下发的 restoreTo；
        // 仅同章页表变动时执行带锚点的布局落位。
        LaunchedEffect(chapterIndex, pages.size, stripRows.size, streamActive) {
            zoomState.centerAnchor = null
            if (zoomState.lastChapterIndex != chapterIndex) {
                zoomState.lastChapterIndex = chapterIndex
                pageCoordsMap.clear()
                if (zoomController.hasUnsettledPreview) {
                    zoomController.commitLayoutToCurrent()
                    crossPanPx = clampedCrossPanFor(latestQuarterTurn, latestViewportWpx, latestViewportHpx, latestFitWidthPx)
                    zoomState.prevZoom = zoomController.currentZoom
                }
            } else if (zoomController.hasUnsettledPreview) {
                settleLayoutZoomIfNeeded()
            }
        }
        // 纯 graphicsLayer 平移/放大预览不触发 onGloballyPositioned，仅在停稳后刷新已挂载页根坐标以对齐区域框选翻译。
        LaunchedEffect(zoomController, scrollController, pageCoordsMap) {
            snapshotFlow {
                if (zoomController.isZooming || scrollController.isMotionActive) null
                else crossPanPx to zoomController.liveScale
            }.collect { state ->
                if (state == null || pageCoordsMap.isEmpty()) return@collect
                val it = pageCoordsMap.entries.iterator()
                while (it.hasNext()) {
                    val (idx, coords) = it.next()
                    if (!coords.isAttached) {
                        it.remove()
                    } else {
                        latestOnPageBoundsChanged(idx, pageCoordinateBoundsOf(coords))
                    }
                }
            }
        }
        DisposableEffect(scrollController) {
            // CONSTRAINT: 在滚轮/自动滚动/跳转真正操作 listState 前同步完成落位，消除跨协程先 scrollBy 后 requestScrollToItem 的首帧竞态。
            scrollController.onBeforeMotion = { settleLayoutZoomIfNeeded() }
            onDispose { scrollController.onBeforeMotion = null }
        }
        LaunchedEffect(scrollController, listState) {
            snapshotFlow { scrollController.isMotionActive }.collect { moving ->
                if (moving) {
                    if (zoomController.hasUnsettledPreview) {
                        settleLayoutZoomIfNeeded()
                    } else if (!zoomController.isZooming) {
                        zoomState.centerAnchor = null
                    }
                } else if (!zoomController.isZooming && !zoomController.hasUnsettledPreview) {
                    zoomState.centerAnchor = null
                }
            }
        }
        LaunchedEffect(viewportWpx, viewportHpx, fitWidthPx, quarterTurn) {
            crossPanPx = clampedCrossPanFor(quarterTurn, viewportWpx, viewportHpx, fitWidthPx)
        }

        fun applyVerticalZoomStep(newZoom: Float) {
            val oldZoom = zoomState.prevZoom
            Snapshot.withMutableSnapshot {
                val qt = latestQuarterTurn
                val crossViewport = if (qt) latestViewportHpx else latestViewportWpx
                val crossBase = if (qt) latestViewportHpx else latestFitWidthPx
                if (oldZoom > 0f && abs(newZoom - oldZoom) > 0.0005f) {
                    crossPanPx = computeCrossPanAfterZoom(crossPanPx, oldZoom, newZoom, crossBase, crossViewport)
                } else {
                    crossPanPx = clampCrossPanPx(crossPanPx, crossBase * newZoom, crossViewport)
                }
                val baseLayoutZoom = zoomController.layoutZoom
                if (newZoom >= baseLayoutZoom && !zoomController.instantMode) {
                    // 放大交互期：仅走 GPU graphicsLayer 零重排预览，停稳后保留预览避免 140ms 二次微抖，待滚动/拖拽/缩小/旋转时合并落位。
                    if (zoomState.centerAnchor == null) {
                        zoomState.centerAnchor = captureCenterAnchor(baseLayoutZoom)
                    }
                    zoomController.applyVisualZoom(newZoom)
                    zoomState.prevZoom = newZoom
                } else {
                    val totalItems = listState.layoutInfo.totalItemsCount
                    val visibleItems = listState.layoutInfo.visibleItemsInfo
                    val existing = zoomState.centerAnchor?.takeIf { anchor ->
                        anchor.itemIndex in 0 until totalItems && visibleItems.any { it.index == anchor.itemIndex }
                    }
                    val activeAnchor = existing ?: captureCenterAnchor(baseLayoutZoom)?.also {
                        zoomState.centerAnchor = it
                    }
                    if (activeAnchor != null) {
                        val mainViewport = if (qt) latestViewportWpx else latestViewportHpx
                        val newCrossSize = crossBase * newZoom
                        val (targetIdx, targetOff) = computeVerticalCenterScrollTarget(
                            anchor = activeAnchor,
                            newZoom = newZoom,
                            viewportSizePx = mainViewport,
                            itemMainSizeEstimator = { idx -> estimateItemMainSizePx(idx, newCrossSize, baseLayoutZoom) },
                        )
                        // CONSTRAINT: requestScrollToItem 与 layoutZoom 变更在同一 Snapshot 内原子生效，消除错帧跳页。
                        listState.requestScrollToItem(targetIdx, targetOff)
                    }
                    zoomController.applyLayoutZoom(newZoom)
                    zoomState.prevZoom = newZoom
                }
            }
        }

        LaunchedEffect(zoomController, reduceMotion) {
            zoomController.runZoomLoop(
                reducedMotion = reduceMotion,
                onApplyStep = ::applyVerticalZoomStep,
                onCommitZoom = { settled ->
                    // CONSTRAINT: 停稳仅持久化缩放倍率并释放旧锚点（Center 缩放下主轴中心不变），保留 GPU graphicsLayer 预览避免 140ms 后二次重排微抖；
                    // 仅在真正开始滚动/拖拽/缩小/旋转时重新抓取当前视口中心并合并落位 layoutZoom。
                    zoomState.centerAnchor = null
                    latestOnCommitZoom(settled)
                },
            )
        }

        LaunchedEffect(quarterTurn, settingsZoom) {
            if (lastQuarterTurn[0] != quarterTurn) {
                scrollController.interruptMotion()
                crossPanPx = 0f
                zoomState.centerAnchor = null
                pageCoordsMap.clear()
                zoomController.snapTo(settingsZoom)
                zoomState.prevZoom = zoomController.currentZoom
                lastQuarterTurn[0] = quarterTurn
            } else {
                zoomController.syncFromSettings(settingsZoom)
                if (!zoomController.isZooming) {
                    if (!zoomController.hasUnsettledPreview) {
                        zoomState.centerAnchor = null
                    }
                    zoomState.prevZoom = zoomController.currentZoom
                }
            }
        }

        fun resolveItemRatio(page: PageImage): Float =
            ratioLookup(page.url)
                ?: page.takeIf { it.width > 0 && it.height > 0 }?.let { it.width.toFloat() / it.height }
                ?: learnedRatio.takeIf { it > 0f }
                ?: 0.7f

        val stripContent: LazyListScope.() -> Unit = {
            val pageModifier = if (quarterTurn) Modifier.fillMaxHeight() else Modifier.fillMaxWidth()
            if (streamActive && stripRows.isNotEmpty()) {
                itemsIndexed(
                    stripRows,
                    key = { _, row -> row.key },
                    contentType = { _, row -> if (row is StripFeedRow.Divider) "divider" else "page" },
                ) { _, row ->
                    when (row) {
                        is StripFeedRow.Divider -> if (quarterTurn) {
                            Row(
                                Modifier
                                    .fillMaxHeight()
                                    .width(180.dp)
                                    .padding(horizontal = 20.dp, vertical = 24.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                VerticalDivider(color = dividerColor)
                                Text(
                                    text = "${row.prevChapterName ?: "上一话"} 已读完\n接下来：${row.chapterName}",
                                    color = primaryInk,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.weight(1f),
                                )
                                VerticalDivider(color = dividerColor)
                            }
                        } else {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp, vertical = 22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                HorizontalDivider(color = dividerColor)
                                Text(
                                    text = "${row.prevChapterName ?: "上一话"} 已读完 · 接下来：${row.chapterName}",
                                    color = primaryInk,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                )
                                HorizontalDivider(color = dividerColor)
                            }
                        }
                        is StripFeedRow.Page -> {
                            val pageHeaders = remember(row.page) { row.page.requestHeaders() }
                            DisposableEffect(row.chapterIndex, row.pageIndex, chapterIndex) {
                                onDispose {
                                    if (row.chapterIndex == chapterIndex) {
                                        pageCoordsMap.remove(row.pageIndex)
                                    }
                                }
                            }
                            Box(pageModifier) {
                                RemoteImage(
                                    url = row.page.url,
                                    contentDescription = "第 ${row.pageIndex + 1} 页",
                                    modifier = pageModifier
                                        .onGloballyPositioned { coords ->
                                            if (row.chapterIndex == chapterIndex) {
                                                pageCoordsMap[row.pageIndex] = coords
                                                onPageBoundsChanged(row.pageIndex, pageCoordinateBoundsOf(coords))
                                            }
                                        },
                                    contentScale = ContentScale.FillWidth,
                                    filterQuality = FilterQuality.High,
                                    headers = pageHeaders,
                                    dynamicRatio = true,
                                    fallbackRatio = resolveItemRatio(row.page),
                                    allowVerticalTiling = true,
                                    maxDecodeSide = ImageCache.readerVerticalMaxSide,
                                    maxDecodePixels = ImageCache.readerVerticalMaxPixels,
                                    liveRenderScaleProvider = liveScaleProvider,
                                    loadEnabled = if (visibleOnly) readerPageVisible(listState, row.key) else true,
                                    loadDelayMillis = imageLoadDelay,
                                    deferWhileFastScrolling = if (visibleOnly || isLocalSource) null else { { scrollController.isFastScrolling } },
                                    isFastScrolling = { scrollController.isFastScrolling },
                                    colorFilter = activeColorFilter,
                                    cropSettings = crop,
                                    rotationDegrees = rotationDegrees,
                                    upscaleModel = activeUpscaleModel,
                                    upscaleGpu = upscaleGpu,
                                    upscaleRevision = upscaleRevision,
                                    antiMoireMode = antiMoireMode,
                                    mediaAccess = row.page.mediaAccess,
                                    onRatioKnown = { real ->
                                        if (real in 0.1f..6.0f) onPageRatioKnown(row.page.url, real)
                                        if (row.chapterIndex == chapterIndex &&
                                            learnedRatio <= 0f &&
                                            row.pageIndex <= 2 &&
                                            real in 0.2f..3.0f
                                        ) {
                                            onLearnRatio(real)
                                        }
                                    },
                                )
                                val stripItems = if (row.chapterIndex == chapterIndex) chapterTranslations[row.pageIndex] else null
                                if (translateOverlayOnPage && !stripItems.isNullOrEmpty()) {
                                    PageBubbleOverlay(
                                        items = stripItems,
                                        textDirection = translateTextDirection,
                                        targetLang = translateTargetLang,
                                        crop = effectiveCrop,
                                        rotationDegrees = rotationDegrees,
                                        pageKey = row.chapterIndex to row.pageIndex,
                                        modifier = Modifier.matchParentSize(),
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                itemsIndexed(
                    pages,
                    key = { i, page -> "$i:${page.url}" },
                    contentType = { _, _ -> "page" },
                ) { i, page ->
                    val pageHeaders = remember(page) { page.requestHeaders() }
                    DisposableEffect(i) {
                        onDispose { pageCoordsMap.remove(i) }
                    }
                    Box(pageModifier) {
                        RemoteImage(
                            url = page.url,
                            contentDescription = "第 ${i + 1} 页",
                            modifier = pageModifier
                                .onGloballyPositioned { coords ->
                                    pageCoordsMap[i] = coords
                                    onPageBoundsChanged(i, pageCoordinateBoundsOf(coords))
                                },
                            contentScale = ContentScale.FillWidth,
                            filterQuality = FilterQuality.High,
                            headers = pageHeaders,
                            dynamicRatio = true,
                            fallbackRatio = resolveItemRatio(page),
                            allowVerticalTiling = true,
                            maxDecodeSide = ImageCache.readerVerticalMaxSide,
                            maxDecodePixels = ImageCache.readerVerticalMaxPixels,
                            liveRenderScaleProvider = liveScaleProvider,
                            loadEnabled = if (visibleOnly) readerPageVisible(listState, i, page.url) else true,
                            loadDelayMillis = imageLoadDelay,
                            deferWhileFastScrolling = if (visibleOnly || isLocalSource) null else { { scrollController.isFastScrolling } },
                            isFastScrolling = { scrollController.isFastScrolling },
                            colorFilter = activeColorFilter,
                            cropSettings = crop,
                            rotationDegrees = rotationDegrees,
                            upscaleModel = activeUpscaleModel,
                            upscaleGpu = upscaleGpu,
                            upscaleRevision = upscaleRevision,
                            antiMoireMode = antiMoireMode,
                            mediaAccess = page.mediaAccess,
                            onRatioKnown = { real ->
                                if (real in 0.1f..6.0f) onPageRatioKnown(page.url, real)
                                // CONSTRAINT: 仅在顶部区域学习占位比例，滑到中后段再改会导致整列高度变化引发跳页。
                                if (learnedRatio <= 0f &&
                                    listState.firstVisibleItemIndex <= 2 &&
                                    real in 0.2f..3.0f
                                ) {
                                    onLearnRatio(real)
                                }
                            },
                        )
                        val vertItems = chapterTranslations[i]
                        if (translateOverlayOnPage && !vertItems.isNullOrEmpty()) {
                            PageBubbleOverlay(
                                items = vertItems,
                                textDirection = translateTextDirection,
                                targetLang = translateTargetLang,
                                crop = effectiveCrop,
                                rotationDegrees = rotationDegrees,
                                pageKey = i,
                                modifier = Modifier.matchParentSize(),
                            )
                        }
                    }
                }
            }
            val tailChapterIdx = stripChunks.lastOrNull()?.chapterIndex ?: chapterIndex
            val tailNextIdx = adjacentChapterIndex(resolvedChapters, tailChapterIdx, +1)
            val tailNextCh = if (tailNextIdx >= 0) resolvedChapters.getOrNull(tailNextIdx) else null
            val tailUnit = if (resolvedChapters.getOrNull(tailChapterIdx)?.kind == ChapterKind.VOLUME) "卷" else "话"
            if (pages.isNotEmpty() && (!streamActive || appendingNext || tailNextCh == null || appendBlockedChId == tailNextCh.id)) {
                item(key = "chapter-footer") {
                    Column(
                        (if (quarterTurn) Modifier.fillMaxHeight().width(240.dp) else Modifier.fillMaxWidth())
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
                    ) {
                        if (!quarterTurn) {
                            HorizontalDivider(color = dividerColor)
                            Spacer(Modifier.height(6.dp))
                        }
                        when {
                            tailNextCh != null && streamActive && appendingNext -> {
                                Text(
                                    text = "正在加载下一$tailUnit：${tailNextCh.name}…",
                                    color = secondaryInk,
                                    fontSize = 13.sp,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            tailNextCh != null -> {
                                Text(
                                    text = "本${tailUnit}已读完 · 下一$tailUnit：${tailNextCh.name}",
                                    color = primaryInk,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                )
                                val statusText = if (streamActive) {
                                    "下一${tailUnit}加载未完成，可点击下方按钮手动切换"
                                } else {
                                    "已关闭自动衔接，点击按钮或继续滚动进入"
                                }
                                Text(
                                    text = statusText,
                                    color = secondaryInk,
                                    fontSize = 12.sp,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(2.dp))
                                Button(onClick = onJumpNextChapter) {
                                    Text("进入下一$tailUnit")
                                }
                            }
                            else -> {
                                Text(
                                    text = "已读完 · 已是最后一$tailUnit",
                                    color = primaryInk,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(2.dp))
                                Button(onClick = onReturnToShelf) {
                                    Text("返回主界面")
                                }
                            }
                        }
                    }
                }
            }
        }

        // CONSTRAINT: 手势监听必须挂在静止外层视口上；副轴平移与放大预览全部走纯浮点 graphicsLayer，
        // 窄于视口天然居中、跨满屏零跳变零滞后，彻底告别 horizontalScroll 的异步 maxValue 抽搐。
        Box(
            Modifier
                .fillMaxSize()
                .clipToBounds()
                .then(if (needsCrossPan || quarterTurn) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                .readerVerticalDragAndTap(
                    controller = scrollController,
                    horizontalAxis = quarterTurn,
                    reverseHorizontal = reverseHorizontal,
                    onDragStart = { settleLayoutZoomIfNeeded() },
                    onCrossPan = { delta ->
                        val curCross = (if (latestQuarterTurn) latestViewportHpx else latestFitWidthPx) * zoomController.currentZoom
                        val curVp = if (latestQuarterTurn) latestViewportHpx else latestViewportWpx
                        crossPanPx = clampCrossPanPx(crossPanPx + delta, curCross, curVp)
                    },
                    onTapPrev = {
                        scrollController.enqueueWheel(if (quarterTurn && reverseHorizontal) tapScrollStepPx else -tapScrollStepPx)
                    },
                    onTapNext = {
                        scrollController.enqueueWheel(if (quarterTurn && reverseHorizontal) -tapScrollStepPx else tapScrollStepPx)
                    },
                    onTapCenter = onTapCenter,
                    onDragStartLog = { downPos ->
                        if (scrollController.logEnabled) {
                            onDragStartLog(
                                "drag START pos0=%.0f horiz=%b rev=%b idx=%d/%d off=%d canBack=%b canFwd=%b ratio=%.3f".format(
                                    downPos,
                                    quarterTurn,
                                    reverseHorizontal,
                                    listState.firstVisibleItemIndex,
                                    pages.size,
                                    listState.firstVisibleItemScrollOffset,
                                    listState.canScrollBackward,
                                    listState.canScrollForward,
                                    learnedRatio,
                                ),
                            )
                        }
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val s = zoomController.liveScale
                        scaleX = s
                        scaleY = s
                        transformOrigin = TransformOrigin.Center
                        val pan = clampedCrossPanFor(quarterTurn, viewportWpx, viewportHpx, fitWidthPx)
                        if (quarterTurn) {
                            translationX = 0f
                            translationY = pan
                        } else {
                            translationX = pan
                            translationY = 0f
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (quarterTurn) {
                    LazyRow(
                        state = listState,
                        reverseLayout = reverseHorizontal,
                        modifier = Modifier
                            .fillMaxWidth()
                            .requiredHeight(layoutHeight),
                        verticalAlignment = Alignment.CenterVertically,
                        content = stripContent,
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .requiredWidth(layoutWidth)
                            .fillMaxHeight(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        content = stripContent,
                    )
                }
            }
        }
    }
}
