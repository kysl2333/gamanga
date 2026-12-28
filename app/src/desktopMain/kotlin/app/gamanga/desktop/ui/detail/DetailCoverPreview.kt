package app.gamanga.desktop.ui.detail

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.theme.softCircleShadow
import app.gamanga.desktop.ui.theme.softDropShadow
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.pressScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

data class CoverPreviewRequest(
    val displayUrl: String,
    val rawCoverUrl: String,
    val sourceType: SourceId,
    val title: String,
)

/** 窗口级封面全屏预览入口：由主窗口、本地书库窗口和阅读器窗口注入，保证盖住底栏。 */
val LocalCoverPreview = staticCompositionLocalOf<((CoverPreviewRequest) -> Unit)?> { null }

/**
 * 封面大图预览的纯数学变换核：计算 Fit 尺寸、内容边界钳制与光标锚点缩放。
 */
internal object CoverPreviewTransform {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 5f
    const val DOUBLE_TAP_SCALE = 2.5f
    const val SNAP_TO_FIT_EPSILON = 0.02f
    const val WHEEL_STEP = 1.15f
    const val KEY_STEP = 1.25f

    fun fitSize(
        imageWidth: Float,
        imageHeight: Float,
        maxWidth: Float,
        maxHeight: Float,
    ): Pair<Float, Float> {
        if (imageWidth <= 0f || imageHeight <= 0f || maxWidth <= 0f || maxHeight <= 0f) {
            return maxWidth.coerceAtLeast(0f) to maxHeight.coerceAtLeast(0f)
        }
        val ratio = minOf(maxWidth / imageWidth, maxHeight / imageHeight)
        return (imageWidth * ratio) to (imageHeight * ratio)
    }

    fun clampOffset(
        offset: Offset,
        scale: Float,
        fitWidth: Float,
        fitHeight: Float,
        viewportWidth: Float,
        viewportHeight: Float,
    ): Offset {
        val scaledW = fitWidth * scale
        val scaledH = fitHeight * scale
        // 未超出视口或 100% 原始比例时也允许在视口内自由拖动，并保证至少保留一部分画面在视口内不至于拖丢
        val maxPanX = maxOf(
            (scaledW - viewportWidth) / 2f,
            (viewportWidth - scaledW) / 2f,
            minOf(scaledW, viewportWidth) * 0.35f,
        )
        val maxPanY = maxOf(
            (scaledH - viewportHeight) / 2f,
            (viewportHeight - scaledH) / 2f,
            minOf(scaledH, viewportHeight) * 0.35f,
        )
        return Offset(
            x = offset.x.coerceIn(-maxPanX, maxPanX),
            y = offset.y.coerceIn(-maxPanY, maxPanY),
        )
    }

    fun zoomAroundAnchor(
        currentScale: Float,
        currentOffset: Offset,
        targetScale: Float,
        anchorInViewport: Offset,
        viewportCenter: Offset,
        fitWidth: Float,
        fitHeight: Float,
        viewportWidth: Float,
        viewportHeight: Float,
    ): Pair<Float, Offset> {
        val clampedScale = targetScale.coerceIn(MIN_SCALE, MAX_SCALE)
        if (clampedScale <= MIN_SCALE + SNAP_TO_FIT_EPSILON) {
            return MIN_SCALE to Offset.Zero
        }
        val safeCurrent = currentScale.coerceAtLeast(MIN_SCALE)
        val factor = clampedScale / safeCurrent
        val relX = anchorInViewport.x - viewportCenter.x - currentOffset.x
        val relY = anchorInViewport.y - viewportCenter.y - currentOffset.y
        val rawOffset = Offset(
            x = currentOffset.x + relX * (1f - factor),
            y = currentOffset.y + relY * (1f - factor),
        )
        return clampedScale to clampOffset(
            offset = rawOffset,
            scale = clampedScale,
            fitWidth = fitWidth,
            fitHeight = fitHeight,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
        )
    }

    fun isPointInsideImage(
        pointInViewport: Offset,
        viewportCenter: Offset,
        offset: Offset,
        scale: Float,
        fitWidth: Float,
        fitHeight: Float,
    ): Boolean {
        val halfW = (fitWidth * scale) / 2f
        val halfH = (fitHeight * scale) / 2f
        val cx = viewportCenter.x + offset.x
        val cy = viewportCenter.y + offset.y
        return abs(pointInViewport.x - cx) <= halfW && abs(pointInViewport.y - cy) <= halfH
    }
}

private fun Modifier.consumeSurfacePointer(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent()
            if (e.type == PointerEventType.Press || e.type == PointerEventType.Release) {
                e.changes.forEach { it.consume() }
            }
        }
    }
}

@Composable
fun DetailCoverPreview(
    request: CoverPreviewRequest,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    initialImage: androidx.compose.ui.graphics.ImageBitmap? = null,
    customLoader: (suspend () -> androidx.compose.ui.graphics.ImageBitmap?)? = null,
    customSave: (suspend (java.io.File) -> Result<Unit>)? = null,
    saveDialogTitle: String = "保存封面图片",
) {
    val loadUrl = remember(request) { request.displayUrl.ifBlank { request.rawCoverUrl } }
    val mediaAccess = remember(loadUrl, request.sourceType) {
        CoverCache.mediaAccessFor(loadUrl, request.sourceType)
    }
    var image by remember(loadUrl, mediaAccess, initialImage) {
        mutableStateOf(
            initialImage
                ?: ImageCache.peek(loadUrl, mediaAccess = mediaAccess)
                ?: ImageCache.peek(loadUrl, maxSide = ImageCache.COVER_MAX_SIDE, mediaAccess = mediaAccess)
        )
    }
    var loading by remember(loadUrl, mediaAccess) { mutableStateOf(true) }
    LaunchedEffect(loadUrl, mediaAccess) {
        loading = true
        val loaded = if (customLoader != null) {
            customLoader()
        } else {
            ImageCache.load(
                url = loadUrl,
                foreground = true,
                retryFailed = true,
                mediaAccess = mediaAccess,
            )
        }
        loaded?.let { image = it }
        loading = false
    }

    val reduced = LocalReduceMotion.current
    val focus = remember { FocusRequester() }
    var menu by remember { mutableStateOf<Offset?>(null) }
    // 关闭右键菜单后归还键盘焦点，避免 +/-/0/Esc 快捷键失灵
    LaunchedEffect(menu) {
        if (menu == null) focus.requestFocus()
    }

    val enterProgress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        enterProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(
                durationMillis = if (reduced) Tokens.Motion.PopoverEnterReducedMs else Tokens.Motion.PopoverEnterMs,
                easing = Tokens.Motion.EmphasizedDecelerate,
            ),
        )
    }

    val scope = rememberCoroutineScope()
    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var imageBoxSize by remember { mutableStateOf(IntSize.Zero) }
    var renderedImageSize by remember(loadUrl) { mutableStateOf(IntSize.Zero) }
    var message by remember { mutableStateOf<String?>(null) }

    // CONSTRAINT: 缩放与平移状态直接写入基础 FloatState，仅在 graphicsLayer 与底栏子组件内读取，
    // 避免拖动/滚轮缩放时逐像素触发整页根容器重组与协程 snapTo 抖动。
    val liveScale = remember(loadUrl) { mutableFloatStateOf(CoverPreviewTransform.MIN_SCALE) }
    val liveOffsetX = remember(loadUrl) { mutableFloatStateOf(0f) }
    val liveOffsetY = remember(loadUrl) { mutableFloatStateOf(0f) }
    var interacting by remember(loadUrl) { mutableStateOf(false) }
    var lastTapTimeMs by remember { mutableLongStateOf(0L) }
    var lastTapPos by remember { mutableStateOf(Offset.Zero) }
    val transformJobRef = remember(loadUrl) { arrayOfNulls<Job>(1) }
    val settleJobRef = remember(loadUrl) { arrayOfNulls<Job>(1) }
    DisposableEffect(loadUrl) {
        onDispose {
            transformJobRef[0]?.cancel()
            settleJobRef[0]?.cancel()
        }
    }

    fun scheduleSettle() {
        settleJobRef[0]?.cancel()
        settleJobRef[0] = scope.launch {
            delay(120L)
            interacting = false
        }
    }

    fun markInteracting() {
        if (!interacting) interacting = true
        scheduleSettle()
    }

    val fileDialog = LocalFileDialogState.current
    val canCopyUrl = request.rawCoverUrl.startsWith("http://") || request.rawCoverUrl.startsWith("https://")
    LaunchedEffect(message) {
        if (message != null) {
            delay(3000)
            message = null
        }
    }

    fun currentRenderedDimensions(): Pair<Float, Float> {
        // 优先使用 Image 1.0x 下的真实布局渲染尺寸，避免小图/缩略图占位期边界错位
        if (renderedImageSize.width > 0 && renderedImageSize.height > 0) {
            return renderedImageSize.width.toFloat() to renderedImageSize.height.toFloat()
        }
        val bmp = image
        val boxW = imageBoxSize.width.toFloat().takeIf { it > 0f } ?: viewportSize.width.toFloat()
        val boxH = imageBoxSize.height.toFloat().takeIf { it > 0f } ?: viewportSize.height.toFloat()
        if (bmp == null) return boxW to boxH
        return CoverPreviewTransform.fitSize(
            imageWidth = bmp.width.toFloat(),
            imageHeight = bmp.height.toFloat(),
            maxWidth = boxW,
            maxHeight = boxH,
        )
    }

    fun syncFromVisualState() {
        val active = transformJobRef[0]
        if (active?.isActive == true) {
            active.cancel()
            transformJobRef[0] = null
        }
    }

    fun applyTransformImmediate(newScale: Float, newOffset: Offset) {
        transformJobRef[0]?.cancel()
        transformJobRef[0] = null
        liveScale.floatValue = newScale
        liveOffsetX.floatValue = newOffset.x
        liveOffsetY.floatValue = newOffset.y
        markInteracting()
    }

    fun animateTransformTo(targetScale: Float, targetOffset: Offset) {
        if (reduced) {
            applyTransformImmediate(targetScale, targetOffset)
            return
        }
        transformJobRef[0]?.cancel()
        val startScale = liveScale.floatValue
        val startX = liveOffsetX.floatValue
        val startY = liveOffsetY.floatValue
        if (abs(startScale - targetScale) < 0.0005f &&
            abs(startX - targetOffset.x) < 0.5f &&
            abs(startY - targetOffset.y) < 0.5f
        ) {
            liveScale.floatValue = targetScale
            liveOffsetX.floatValue = targetOffset.x
            liveOffsetY.floatValue = targetOffset.y
            return
        }
        settleJobRef[0]?.cancel()
        if (!interacting) interacting = true
        transformJobRef[0] = scope.launch {
            val anim = Animatable(0f)
            anim.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
            ) {
                val t = value
                liveScale.floatValue = startScale + (targetScale - startScale) * t
                liveOffsetX.floatValue = startX + (targetOffset.x - startX) * t
                liveOffsetY.floatValue = startY + (targetOffset.y - startY) * t
            }
            liveScale.floatValue = targetScale
            liveOffsetX.floatValue = targetOffset.x
            liveOffsetY.floatValue = targetOffset.y
            scheduleSettle()
        }
    }

    fun zoomAt(anchorInViewport: Offset, targetScale: Float, animate: Boolean) {
        val vw = viewportSize.width.toFloat()
        val vh = viewportSize.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val (fitW, fitH) = currentRenderedDimensions()
        val (nextScale, nextOffset) = CoverPreviewTransform.zoomAroundAnchor(
            currentScale = liveScale.floatValue,
            currentOffset = Offset(liveOffsetX.floatValue, liveOffsetY.floatValue),
            targetScale = targetScale,
            anchorInViewport = anchorInViewport,
            viewportCenter = Offset(vw / 2f, vh / 2f),
            fitWidth = fitW,
            fitHeight = fitH,
            viewportWidth = vw,
            viewportHeight = vh,
        )
        if (animate) animateTransformTo(nextScale, nextOffset)
        else applyTransformImmediate(nextScale, nextOffset)
    }

    fun resetTransform() {
        animateTransformTo(CoverPreviewTransform.MIN_SCALE, Offset.Zero)
    }

    // 窗口缩放或原图切换导致尺寸变化时重新钳制偏移，防止图片残留在视口外
    LaunchedEffect(viewportSize, renderedImageSize) {
        val vw = viewportSize.width.toFloat()
        val vh = viewportSize.height.toFloat()
        val curScale = liveScale.floatValue
        val curOffset = Offset(liveOffsetX.floatValue, liveOffsetY.floatValue)
        if (vw > 0f && vh > 0f && (curScale > CoverPreviewTransform.MIN_SCALE + CoverPreviewTransform.SNAP_TO_FIT_EPSILON || curOffset != Offset.Zero)) {
            val (fitW, fitH) = currentRenderedDimensions()
            val clamped = CoverPreviewTransform.clampOffset(curOffset, curScale, fitW, fitH, vw, vh)
            if (clamped != curOffset) applyTransformImmediate(curScale, clamped)
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .onSizeChanged { viewportSize = it }
            .onGloballyPositioned { rootOrigin = it.localToWindow(Offset.Zero) }
            .graphicsLayer { alpha = enterProgress.value }
            .background(Color(0xCC000000))
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val center = Offset(viewportSize.width / 2f, viewportSize.height / 2f)
                when (event.key) {
                    Key.Escape -> {
                        if (menu != null) menu = null else onDismiss()
                        true
                    }
                    Key.Equals, Key.Plus, Key.NumPadAdd -> {
                        syncFromVisualState()
                        zoomAt(center, liveScale.floatValue * CoverPreviewTransform.KEY_STEP, animate = true)
                        true
                    }
                    Key.Minus, Key.NumPadSubtract -> {
                        syncFromVisualState()
                        zoomAt(center, liveScale.floatValue / CoverPreviewTransform.KEY_STEP, animate = true)
                        true
                    }
                    Key.Zero, Key.NumPad0 -> {
                        resetTransform()
                        true
                    }
                    else -> false
                }
            }
            .pointerHoverIcon(PointerIcon.Hand)
            .pointerInput(loadUrl) {
                awaitPointerEventScope {
                    var dragging = false
                    var movedBeyondSlop = false
                    var pressStart = Offset.Zero
                    var lastPos = Offset.Zero
                    val slopSq = 6f * 6f
                    while (true) {
                        val e = awaitPointerEvent()
                        // CONSTRAINT: 跳过已被子控件（关闭钮/重置钮/底栏）消费的事件，防止误触发空白区关闭或双重回调。
                        if (e.changes.any { it.isConsumed }) {
                            if (e.type == PointerEventType.Release) dragging = false
                            continue
                        }
                        val change = e.changes.firstOrNull() ?: continue
                        val pos = change.position
                        when (e.type) {
                            PointerEventType.Scroll -> {
                                if (menu != null) menu = null
                                val deltaY = change.scrollDelta.y
                                if (deltaY != 0f) {
                                    syncFromVisualState()
                                    val curScale = liveScale.floatValue
                                    val atMinScale = curScale <= CoverPreviewTransform.MIN_SCALE + CoverPreviewTransform.SNAP_TO_FIT_EPSILON
                                    if (!(atMinScale && deltaY > 0f)) {
                                        val factor = CoverPreviewTransform.WHEEL_STEP.pow(-deltaY)
                                        zoomAt(pos, curScale * factor, animate = false)
                                    }
                                    e.changes.forEach { it.consume() }
                                }
                            }
                            PointerEventType.Press -> {
                                if (e.buttons.isSecondaryPressed) {
                                    menu = rootOrigin + pos
                                    dragging = false
                                    e.changes.forEach { it.consume() }
                                } else if (e.buttons.isPrimaryPressed) {
                                    if (menu != null) {
                                        menu = null
                                        dragging = false
                                        e.changes.forEach { it.consume() }
                                    } else {
                                        dragging = true
                                        movedBeyondSlop = false
                                        pressStart = pos
                                        lastPos = pos
                                        e.changes.forEach { it.consume() }
                                    }
                                }
                            }
                            PointerEventType.Move -> {
                                if (dragging && e.buttons.isPrimaryPressed) {
                                    val dx = pos.x - lastPos.x
                                    val dy = pos.y - lastPos.y
                                    lastPos = pos
                                    val totalDx = pos.x - pressStart.x
                                    val totalDy = pos.y - pressStart.y
                                    if (!movedBeyondSlop && (totalDx * totalDx + totalDy * totalDy) > slopSq) {
                                        movedBeyondSlop = true
                                        syncFromVisualState()
                                    }
                                    if (movedBeyondSlop) {
                                        val vw = viewportSize.width.toFloat()
                                        val vh = viewportSize.height.toFloat()
                                        val (fitW, fitH) = currentRenderedDimensions()
                                        val curScale = liveScale.floatValue
                                        val clamped = CoverPreviewTransform.clampOffset(
                                            offset = Offset(liveOffsetX.floatValue + dx, liveOffsetY.floatValue + dy),
                                            scale = curScale,
                                            fitWidth = fitW,
                                            fitHeight = fitH,
                                            viewportWidth = vw,
                                            viewportHeight = vh,
                                        )
                                        applyTransformImmediate(curScale, clamped)
                                    }
                                    e.changes.forEach { it.consume() }
                                }
                            }
                            PointerEventType.Release -> {
                                if (dragging) {
                                    dragging = false
                                    if (!movedBeyondSlop) {
                                        val vw = viewportSize.width.toFloat()
                                        val vh = viewportSize.height.toFloat()
                                        val center = Offset(vw / 2f, vh / 2f)
                                        val (fitW, fitH) = currentRenderedDimensions()
                                        val insideImage = CoverPreviewTransform.isPointInsideImage(
                                            pointInViewport = pos,
                                            viewportCenter = center,
                                            offset = Offset(liveOffsetX.floatValue, liveOffsetY.floatValue),
                                            scale = liveScale.floatValue,
                                            fitWidth = fitW,
                                            fitHeight = fitH,
                                        )
                                        if (!insideImage) {
                                            onDismiss()
                                        } else {
                                            val now = System.currentTimeMillis()
                                            val dt = now - lastTapTimeMs
                                            val distSq = (pos.x - lastTapPos.x).let { it * it } +
                                                (pos.y - lastTapPos.y).let { it * it }
                                            if (dt in 1..320 && distSq <= 24f * 24f) {
                                                lastTapTimeMs = 0L
                                                syncFromVisualState()
                                                if (liveScale.floatValue > CoverPreviewTransform.MIN_SCALE + CoverPreviewTransform.SNAP_TO_FIT_EPSILON) {
                                                    resetTransform()
                                                } else {
                                                    zoomAt(pos, CoverPreviewTransform.DOUBLE_TAP_SCALE, animate = true)
                                                }
                                            } else {
                                                lastTapTimeMs = now
                                                lastTapPos = pos
                                            }
                                        }
                                    }
                                    e.changes.forEach { it.consume() }
                                }
                            }
                            else -> Unit
                        }
                    }
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 48.dp, vertical = 56.dp)
                .onSizeChanged { imageBoxSize = it },
            contentAlignment = Alignment.Center,
        ) {
            image?.let { bmp ->
                Image(
                    bitmap = bmp,
                    contentDescription = request.title,
                    filterQuality = if (interacting) FilterQuality.Medium else FilterQuality.High,
                    modifier = Modifier
                        .onSizeChanged { renderedImageSize = it }
                        .graphicsLayer {
                            val base = Tokens.Motion.PopoverInitialScale
                            val introScale = if (reduced) 1f else base + (1f - base) * enterProgress.value
                            val s = liveScale.floatValue * introScale
                            scaleX = s
                            scaleY = s
                            translationX = liveOffsetX.floatValue
                            translationY = liveOffsetY.floatValue
                        }
                        .softDropShadow(elevation = 20.dp, cornerRadius = 12.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    contentScale = ContentScale.Fit,
                )
            }
            if (loading) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0x99000000),
                    modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                ) {
                    Box(Modifier.padding(8.dp)) {
                        SmoothLoadingArc(
                            size = 18.dp,
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    }
                }
            }
        }

        menu?.let { anchor ->
            WindowMenu(anchor, onDismiss = { menu = null }) {
                if (canCopyUrl) {
                    MenuItemRow("复制图片链接", DockIcons.Picture, false) {
                        menu = null
                        runCatching {
                            Toolkit.getDefaultToolkit().systemClipboard.setContents(
                                StringSelection(request.rawCoverUrl),
                                null,
                            )
                        }
                        message = "已复制图片链接"
                    }
                }
                MenuItemRow("保存图片", DockIcons.Picture, false) {
                    menu = null
                    val defaultName = defaultCoverFileName(request.title.ifBlank { "封面" })
                    fun saveTo(target: java.io.File) {
                        scope.launch {
                            try {
                                val result = if (customSave != null) {
                                    customSave(target)
                                } else {
                                    withContext(Dispatchers.IO) {
                                        writeCoverTo(request.rawCoverUrl, request.sourceType, target)
                                    }
                                }
                                message = if (result.isSuccess) "图片已保存" else "保存失败，请重试"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                message = "保存失败，请重试"
                            }
                        }
                    }
                    if (fileDialog != null) {
                        fileDialog.open(
                            AppFileDialogRequest(
                                mode = AppFileDialogMode.SAVE_FILE,
                                title = saveDialogTitle,
                                confirmText = "保存图片",
                                extensions = setOf("jpg", "jpeg", "png", "webp"),
                                defaultFileName = defaultName,
                                scopeKey = "save-cover",
                                onPickFiles = { files -> files.firstOrNull()?.let(::saveTo) },
                            )
                        )
                    } else {
                        chooseCoverSaveFile(defaultName)?.let(::saveTo)
                    }
                }
            }
        }

        val closeInteraction = remember { MutableInteractionSource() }
        val closeHovered by closeInteraction.collectIsHoveredAsState()
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(20.dp)
                .size(36.dp)
                .semantics { contentDescription = "关闭图片预览" }
                .pressScale(closeInteraction, reduced)
                .softCircleShadow(elevation = 4.dp)
                .clip(CircleShape)
                .background(if (closeHovered) Tokens.Color.HoverNeutral else Tokens.Color.BgElevatedSolid)
                .hoverable(closeInteraction)
                .clickable(interactionSource = closeInteraction, indication = null, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            val closeIconInk = Tokens.Color.TextPrimary
            Canvas(Modifier.size(14.dp)) {
                val stroke = 1.8.dp.toPx()
                val pad = stroke / 2f
                drawLine(
                    color = closeIconInk,
                    start = Offset(pad, pad),
                    end = Offset(size.width - pad, size.height - pad),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = closeIconInk,
                    start = Offset(size.width - pad, pad),
                    end = Offset(pad, size.height - pad),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(Tokens.Radius.Capsule),
            color = Color(0xAA000000),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp, start = 24.dp, end = 24.dp)
                .consumeSurfacePointer(),
        ) {
            // CONSTRAINT: 底栏固定高度并常驻「重置」槽位，拖动或缩放时仅切换启用态，避免胶囊尺寸跳变或状态来回闪烁。
            Row(
                Modifier
                    .height(36.dp)
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (request.title.isNotBlank()) {
                    Text(
                        request.title,
                        color = Color.White,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).widthIn(max = 260.dp),
                    )
                }
                CoverPreviewZoomControls(
                    liveScale = liveScale,
                    liveOffsetX = liveOffsetX,
                    liveOffsetY = liveOffsetY,
                    reduced = reduced,
                    onReset = ::resetTransform,
                )
                Text("滚轮缩放 · 拖动查看 · Esc 关闭", color = Color(0xCCFFFFFF), fontSize = 12.sp)
            }
        }

        message?.let { text ->
            val msgShape = RoundedCornerShape(Tokens.Radius.Capsule)
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 20.dp)
                    .softDropShadow(elevation = 4.dp, cornerRadius = Tokens.Radius.Capsule)
                    .clip(msgShape)
                    .background(Tokens.Color.BgElevatedSolid)
                    .border(1.dp, Tokens.Color.BorderHairline, msgShape)
                    .consumeSurfacePointer(),
            ) {
                Text(
                    text,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}

@Composable
private fun CoverPreviewZoomControls(
    liveScale: MutableFloatState,
    liveOffsetX: MutableFloatState,
    liveOffsetY: MutableFloatState,
    reduced: Boolean,
    onReset: () -> Unit,
) {
    val zoomPercent by remember(liveScale) {
        derivedStateOf { (liveScale.floatValue * 100f).roundToInt() }
    }
    val transformed by remember(liveScale, liveOffsetX, liveOffsetY) {
        derivedStateOf {
            liveScale.floatValue > CoverPreviewTransform.MIN_SCALE + CoverPreviewTransform.SNAP_TO_FIT_EPSILON ||
                abs(liveOffsetX.floatValue) > 0.5f ||
                abs(liveOffsetY.floatValue) > 0.5f
        }
    }
    Text(
        "$zoomPercent%",
        color = Color.White,
        fontSize = 12.sp,
    )
    val resetInteraction = remember { MutableInteractionSource() }
    val resetHovered by resetInteraction.collectIsHoveredAsState()
    Box(
        Modifier
            .height(22.dp)
            .then(if (transformed) Modifier.pressScale(resetInteraction, reduced) else Modifier)
            .clip(RoundedCornerShape(Tokens.Radius.Capsule))
            .background(
                when {
                    !transformed -> Color(0x14FFFFFF)
                    resetHovered -> Color(0x4DFFFFFF)
                    else -> Color(0x2BFFFFFF)
                },
            )
            .hoverable(resetInteraction, enabled = transformed)
            .clickable(
                enabled = transformed,
                interactionSource = resetInteraction,
                indication = null,
            ) { onReset() }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "重置",
            color = if (transformed) Color.White else Color(0x66FFFFFF),
            fontSize = 11.5.sp,
        )
    }
}
