package app.gamanga.desktop.ui.reader

import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import app.gamanga.desktop.model.CropRect
import kotlin.math.abs

/**
 * 页面在根坐标系中的真实内容布局矩形（未裁剪，含放大与平移后的完整画幅）与当前视口可见裁剪矩形。
 *
 * CONSTRAINT: 放大平移或条漫滚动使部分页面出视口时，`coords.boundsInRoot()` 会被父视口裁小；
 * 框选归一化必须以未裁剪的 [contentRect] 为基准，同时用 [visibleRect] 限制可见拾取区与高亮框。
 */
internal data class PageCoordinateBounds(
    val contentRect: Rect,
    val visibleRect: Rect = contentRect,
) {
    fun translate(dx: Float, dy: Float): PageCoordinateBounds = PageCoordinateBounds(
        contentRect = contentRect.translate(dx, dy),
        visibleRect = visibleRect.translate(dx, dy),
    )

    val isValid: Boolean
        get() = contentRect.width > 16f && contentRect.height > 16f &&
            visibleRect.width > 1f && visibleRect.height > 1f
}

/**
 * 计算图片按 [androidx.compose.ui.layout.ContentScale.Fit] 与水平对齐方式 [alignment]
 * 实际绘制在容器矩形 [boxRect] 内的内容子矩形。
 */
internal fun computeFittedContentRect(
    boxRect: Rect,
    displayedAspectRatio: Float?,
    alignment: Alignment = Alignment.Center,
): Rect {
    if (displayedAspectRatio == null || !displayedAspectRatio.isFinite() || displayedAspectRatio <= 0f) {
        return boxRect
    }
    if (boxRect.width <= 0f || boxRect.height <= 0f) return boxRect
    val boxRatio = boxRect.width / boxRect.height
    if (abs(boxRatio - displayedAspectRatio) < 0.002f) return boxRect
    return if (displayedAspectRatio > boxRatio) {
        val fitH = boxRect.width / displayedAspectRatio
        val top = boxRect.top + (boxRect.height - fitH) / 2f
        Rect(boxRect.left, top, boxRect.right, top + fitH)
    } else {
        val fitW = boxRect.height * displayedAspectRatio
        val left = when (alignment) {
            Alignment.CenterEnd, Alignment.TopEnd, Alignment.BottomEnd -> boxRect.right - fitW
            Alignment.CenterStart, Alignment.TopStart, Alignment.BottomStart -> boxRect.left
            else -> boxRect.left + (boxRect.width - fitW) / 2f
        }
        Rect(left, boxRect.top, left + fitW, boxRect.bottom)
    }
}

/** 从 Compose 布局坐标构造未裁剪内容矩形与视口可见矩形（经祖先 graphicsLayer 矩阵变换后的真实屏幕尺寸）。 */
internal fun pageCoordinateBoundsOf(
    coords: LayoutCoordinates,
    displayedAspectRatio: Float? = null,
    alignment: Alignment = Alignment.Center,
): PageCoordinateBounds {
    val topLeft = coords.localToRoot(Offset.Zero)
    val bottomRight = coords.localToRoot(Offset(coords.size.width.toFloat(), coords.size.height.toFloat()))
    val fullBox = Rect(
        left = minOf(topLeft.x, bottomRight.x),
        top = minOf(topLeft.y, bottomRight.y),
        right = maxOf(topLeft.x, bottomRight.x),
        bottom = maxOf(topLeft.y, bottomRight.y),
    )
    val contentRect = computeFittedContentRect(fullBox, displayedAspectRatio, alignment)
    val clipped = coords.boundsInRoot()
    val visibleLeft = maxOf(contentRect.left, clipped.left)
    val visibleTop = maxOf(contentRect.top, clipped.top)
    val visibleRight = minOf(contentRect.right, clipped.right)
    val visibleBottom = minOf(contentRect.bottom, clipped.bottom)
    val visibleRect = if (visibleRight > visibleLeft && visibleBottom > visibleTop) {
        Rect(visibleLeft, visibleTop, visibleRight, visibleBottom)
    } else {
        Rect.Zero
    }
    return PageCoordinateBounds(contentRect = contentRect, visibleRect = visibleRect)
}

/**
 * 阅读器绘制、框选输入与译文叠层共用的正逆坐标变换模型。
 *
 * 约定：
 * - 「原图坐标系」：未裁边、未旋转的原始位图归一化坐标 `[0, 1] × [0, 1]`；
 * - 「显示坐标系」：经 [crop] 裁边后顺时针旋转 [rotationDegrees]（0/90/180/270°）的可见内容矩形归一化坐标 `[0, 1] × [0, 1]`。
 */
internal object ReaderCoordinateTransform {

    fun normalizeRotation(rotationDegrees: Int): Int = ((rotationDegrees % 360) + 360) % 360

    /** 正变换：原图归一化点 `(u, v)` -> 显示内容归一化点 `(dx, dy)`。 */
    fun originalPointToDisplay(
        u: Float,
        v: Float,
        crop: CropRect = CropRect.FULL,
        rotationDegrees: Int = 0,
    ): Offset {
        val cu = (u - crop.left) / crop.width
        val cv = (v - crop.top) / crop.height
        return when (normalizeRotation(rotationDegrees)) {
            90 -> Offset(1f - cv, cu)
            180 -> Offset(1f - cu, 1f - cv)
            270 -> Offset(cv, 1f - cu)
            else -> Offset(cu, cv)
        }
    }

    /** 逆变换：显示内容归一化点 `(dx, dy)` -> 原图归一化点 `(u, v)`。 */
    fun displayPointToOriginal(
        dx: Float,
        dy: Float,
        crop: CropRect = CropRect.FULL,
        rotationDegrees: Int = 0,
    ): Offset {
        val (cu, cv) = when (normalizeRotation(rotationDegrees)) {
            90 -> dy to (1f - dx)
            180 -> (1f - dx) to (1f - dy)
            270 -> (1f - dy) to dx
            else -> dx to dy
        }
        return Offset(
            x = crop.left + cu * crop.width,
            y = crop.top + cv * crop.height,
        )
    }

    /**
     * 正变换（矩形）：将原图归一化气泡框映射为当前显示内容矩形内的归一化框（裁剪到 `[0, 1]`）。
     * 若气泡完全位于裁边区域之外则返回 `null`。
     */
    fun originalRectToDisplay(
        rect: CropRect,
        crop: CropRect = CropRect.FULL,
        rotationDegrees: Int = 0,
    ): CropRect? {
        val p1 = originalPointToDisplay(rect.left, rect.top, crop, rotationDegrees)
        val p2 = originalPointToDisplay(rect.right, rect.bottom, crop, rotationDegrees)
        val rawLeft = minOf(p1.x, p2.x)
        val rawTop = minOf(p1.y, p2.y)
        val rawRight = maxOf(p1.x, p2.x)
        val rawBottom = maxOf(p1.y, p2.y)
        if (rawRight <= 0f || rawLeft >= 1f || rawBottom <= 0f || rawTop >= 1f) {
            return null
        }
        val left = rawLeft.coerceIn(0f, 1f)
        val top = rawTop.coerceIn(0f, 1f)
        val right = rawRight.coerceIn(0f, 1f)
        val bottom = rawBottom.coerceIn(0f, 1f)
        if (right - left <= 1e-4f || bottom - top <= 1e-4f) return null
        return CropRect(left = left, top = top, right = right, bottom = bottom)
    }

    /** 逆变换（矩形）：将显示内容矩形内的归一化选区映射回原图归一化 [CropRect]（裁剪到 `[0, 1]`）。 */
    fun displayRectToOriginal(
        displayRect: CropRect,
        crop: CropRect = CropRect.FULL,
        rotationDegrees: Int = 0,
        minSpan: Float = 0.02f,
    ): CropRect {
        val p1 = displayPointToOriginal(displayRect.left, displayRect.top, crop, rotationDegrees)
        val p2 = displayPointToOriginal(displayRect.right, displayRect.bottom, crop, rotationDegrees)
        val rawLeft = minOf(p1.x, p2.x).coerceIn(0f, 1f)
        val rawTop = minOf(p1.y, p2.y).coerceIn(0f, 1f)
        val rawRight = maxOf(p1.x, p2.x).coerceIn(0f, 1f)
        val rawBottom = maxOf(p1.y, p2.y).coerceIn(0f, 1f)
        val maxStart = (1f - minSpan).coerceAtLeast(0f)
        val left = rawLeft.coerceIn(0f, maxStart)
        val top = rawTop.coerceIn(0f, maxStart)
        val right = rawRight.coerceIn(left + minSpan, 1f)
        val bottom = rawBottom.coerceIn(top + minSpan, 1f)
        return CropRect(left = left, top = top, right = right, bottom = bottom)
    }

    /**
     * 框选命中与逆变换：从视口坐标拖拽框 [selectionInViewport] 中选择可见重叠面积最大的页面，
     * 先裁剪到该页可见区域，再按未裁剪内容矩形归一化并通过逆变换映射回未变换原图 [CropRect]。
     */
    fun resolveSelectionToOriginalCrop(
        selectionInViewport: Rect,
        pageBoundsMap: Map<Int, PageCoordinateBounds>,
        fallbackPageIndex: Int,
        viewportSize: Rect,
        crop: CropRect = CropRect.FULL,
        rotationDegrees: Int = 0,
        minSelectionPx: Float = 10f,
    ): Pair<Int, CropRect>? {
        val validBounds = pageBoundsMap.entries.filter { it.value.isValid }
        val bestEntry = validBounds.maxByOrNull { (_, bounds) ->
            val ref = bounds.visibleRect
            val ix = (minOf(selectionInViewport.right, ref.right) - maxOf(selectionInViewport.left, ref.left)).coerceAtLeast(0f)
            val iy = (minOf(selectionInViewport.bottom, ref.bottom) - maxOf(selectionInViewport.top, ref.top)).coerceAtLeast(0f)
            ix * iy
        }
        val targetIdx = bestEntry?.key ?: fallbackPageIndex
        val bounds = bestEntry?.value ?: PageCoordinateBounds(viewportSize, viewportSize)
        val clipRef = bounds.visibleRect
        val contentRef = bounds.contentRect
        if (contentRef.width <= 1f || contentRef.height <= 1f) return null

        val selLeft = selectionInViewport.left.coerceIn(clipRef.left, clipRef.right)
        val selTop = selectionInViewport.top.coerceIn(clipRef.top, clipRef.bottom)
        val selRight = selectionInViewport.right.coerceIn(clipRef.left, clipRef.right)
        val selBottom = selectionInViewport.bottom.coerceIn(clipRef.top, clipRef.bottom)
        if (selRight - selLeft < minSelectionPx || selBottom - selTop < minSelectionPx) {
            return null
        }

        val dispLeft = ((selLeft - contentRef.left) / contentRef.width).coerceIn(0f, 1f)
        val dispTop = ((selTop - contentRef.top) / contentRef.height).coerceIn(0f, 1f)
        val dispRight = ((selRight - contentRef.left) / contentRef.width).coerceIn(0f, 1f)
        val dispBottom = ((selBottom - contentRef.top) / contentRef.height).coerceIn(0f, 1f)
        if (dispRight <= dispLeft || dispBottom <= dispTop) return null

        val original = displayRectToOriginal(
            displayRect = CropRect(dispLeft, dispTop, dispRight, dispBottom),
            crop = crop,
            rotationDegrees = rotationDegrees,
        )
        return targetIdx to original
    }
}
