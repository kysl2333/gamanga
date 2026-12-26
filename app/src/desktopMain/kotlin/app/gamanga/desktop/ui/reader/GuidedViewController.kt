package app.gamanga.desktop.ui.reader

import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.util.LinkedHashMap
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 归一化漫画分镜矩形（[0, 1] 相对整页宽高）。 */
data class GuidedPanel(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val score: Float = 1f,
) {
    val right: Float get() = (x + w).coerceAtMost(1f)
    val bottom: Float get() = (y + h).coerceAtMost(1f)
    val centerX: Float get() = x + w * 0.5f
    val centerY: Float get() = y + h * 0.5f
    val area: Float get() = (w * h).coerceAtLeast(0f)

    fun isFullPage(): Boolean = w >= 0.94f && h >= 0.94f

    companion object {
        val FULL_PAGE = GuidedPanel(0f, 0f, 1f, 1f, 1f)
    }
}

/** 单页分镜检测结果。 */
data class GuidedPanelResult(
    val panels: List<GuidedPanel>,
    val engine: String,
    val suggestedRtl: Boolean? = null,
)

/** 根据是否开启「进页先看整页」组装单页分镜步进序列。 */
internal fun buildGuidedSequence(
    panels: List<GuidedPanel>,
    fullPageFirst: Boolean,
): List<GuidedPanel> {
    if (!fullPageFirst || panels.size <= 1 || panels.first().isFullPage()) return panels
    return buildList(panels.size + 1) {
        add(GuidedPanel.FULL_PAGE)
        addAll(panels)
    }
}

/** 分镜聚焦到视口所需的布局缩放倍率与像素偏移。 */
data class PanelFocusTransform(
    val zoom: Float,
    val panX: Float,
    val panY: Float,
)

/** 分镜步进结果：留在当前页切换下一格，或翻到相邻页。 */
sealed interface GuidedStepResult {
    data class StayOnPage(val panelIndex: Int) : GuidedStepResult
    data class TurnPage(val forward: Boolean) : GuidedStepResult
}

internal fun stepGuidedPanel(
    currentPanelIndex: Int,
    panelCount: Int,
    forward: Boolean,
): GuidedStepResult {
    if (panelCount <= 1) return GuidedStepResult.TurnPage(forward)
    val clamped = currentPanelIndex.coerceIn(0, panelCount - 1)
    return if (forward) {
        if (clamped + 1 < panelCount) GuidedStepResult.StayOnPage(clamped + 1)
        else GuidedStepResult.TurnPage(forward = true)
    } else {
        if (clamped - 1 >= 0) GuidedStepResult.StayOnPage(clamped - 1)
        else GuidedStepResult.TurnPage(forward = false)
    }
}

/**
 * 将原图归一化分镜框映射至裁边/旋转后的显示内容坐标系；若完全落于裁边区域之外则返回 null。
 */
internal fun transformGuidedPanelToDisplay(
    panel: GuidedPanel,
    crop: CropRect = CropRect.FULL,
    rotationDegrees: Int = 0,
): GuidedPanel? {
    if (panel.isFullPage()) return GuidedPanel.FULL_PAGE
    val origRect = CropRect(
        left = panel.x.coerceIn(0f, 1f),
        top = panel.y.coerceIn(0f, 1f),
        right = panel.right.coerceIn(0f, 1f),
        bottom = panel.bottom.coerceIn(0f, 1f),
    )
    val displayRect = ReaderCoordinateTransform.originalRectToDisplay(
        rect = origRect,
        crop = crop,
        rotationDegrees = rotationDegrees,
    ) ?: return null
    return GuidedPanel(
        x = displayRect.left,
        y = displayRect.top,
        w = displayRect.width,
        h = displayRect.height,
        score = panel.score,
    )
}

/**
 * 计算将归一化分镜 [panel] 居中并自适应填满视口所需的布局缩放倍率与偏移。
 *
 * CONSTRAINT: 缩放与偏移直接作用于布局尺寸与 offset lambda，不依赖 graphicsLayer 缩放。
 */
internal fun computePanelFocusTransform(
    panel: GuidedPanel,
    basePageWidthPx: Float,
    basePageHeightPx: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    paddingRatio: Float = 0.06f,
    minZoom: Float = 1.0f,
    maxZoom: Float = 3.2f,
    zoomMultiplier: Float = 1.0f,
): PanelFocusTransform {
    val safeMultiplier = if (zoomMultiplier.isFinite() && zoomMultiplier > 0f) zoomMultiplier else 1.0f
    val clampedZoomFloor = min(minZoom, ReaderSettings.ZOOM_MIN)
    val clampedZoomCeil = max(maxZoom, ReaderSettings.ZOOM_MAX)
    if (basePageWidthPx <= 1f || basePageHeightPx <= 1f || viewportWidthPx <= 1f || viewportHeightPx <= 1f) {
        return PanelFocusTransform(
            zoom = (1f * safeMultiplier).coerceIn(clampedZoomFloor, clampedZoomCeil),
            panX = 0f,
            panY = 0f,
        )
    }
    if (panel.isFullPage() || panel.w <= 0.02f || panel.h <= 0.02f) {
        return PanelFocusTransform(
            zoom = (1f * safeMultiplier).coerceIn(clampedZoomFloor, clampedZoomCeil),
            panX = 0f,
            panY = 0f,
        )
    }
    val safeMargin = (1f - 2f * paddingRatio.coerceIn(0f, 0.2f)).coerceAtLeast(0.5f)
    val panelWpx = (panel.w * basePageWidthPx).coerceAtLeast(1f)
    val panelHpx = (panel.h * basePageHeightPx).coerceAtLeast(1f)
    val zoomW = (viewportWidthPx * safeMargin) / panelWpx
    val zoomH = (viewportHeightPx * safeMargin) / panelHpx
    val baseFocusZoom = min(zoomW, zoomH).coerceIn(minZoom, maxZoom)
    val targetZoom = (baseFocusZoom * safeMultiplier).coerceIn(clampedZoomFloor, clampedZoomCeil)

    val scaledW = basePageWidthPx * targetZoom
    val scaledH = basePageHeightPx * targetZoom
    val limitX = ((scaledW - viewportWidthPx) * 0.5f).coerceAtLeast(0f)
    val limitY = ((scaledH - viewportHeightPx) * 0.5f).coerceAtLeast(0f)

    val rawPanX = (0.5f - panel.centerX) * scaledW
    val rawPanY = (0.5f - panel.centerY) * scaledH
    return PanelFocusTransform(
        zoom = targetZoom,
        panX = rawPanX.coerceIn(-limitX, limitX),
        panY = rawPanY.coerceIn(-limitY, limitY),
    )
}

/**
 * 按漫画阅读方向（日漫 RTL 或美漫/国漫 LTR）对分镜做递归 XY-Cut + 拓扑阻塞兜底排序。
 */
internal fun sortPanelsReadingOrder(
    panels: List<GuidedPanel>,
    rtl: Boolean,
): List<GuidedPanel> {
    val n = panels.size
    if (n <= 1) return panels
    val order = ArrayList<Int>(n)
    xyCutSortPanels(panels, (0 until n).toList(), rtl, order)
    return order.map { panels[it] }
}

private fun xyCutSortPanels(
    panels: List<GuidedPanel>,
    subset: List<Int>,
    rtl: Boolean,
    out: MutableList<Int>,
) {
    if (subset.size <= 1) {
        out.addAll(subset)
        return
    }
    val tol = 0.025f
    findBestAxisCut(panels, subset, horizontal = true, tol = tol)?.let { (top, bottom) ->
        xyCutSortPanels(panels, top, rtl, out)
        xyCutSortPanels(panels, bottom, rtl, out)
        return
    }
    findBestAxisCut(panels, subset, horizontal = false, tol = tol)?.let { (left, right) ->
        if (rtl) {
            xyCutSortPanels(panels, right, rtl, out)
            xyCutSortPanels(panels, left, rtl, out)
        } else {
            xyCutSortPanels(panels, left, rtl, out)
            xyCutSortPanels(panels, right, rtl, out)
        }
        return
    }
    out.addAll(topologicalSortSubset(panels, subset, rtl))
}

private fun findBestAxisCut(
    panels: List<GuidedPanel>,
    subset: List<Int>,
    horizontal: Boolean,
    tol: Float,
): Pair<List<Int>, List<Int>>? {
    val intervals = subset.map { idx ->
        val p = panels[idx]
        if (horizontal) Triple(p.y, p.bottom, idx) else Triple(p.x, p.right, idx)
    }.sortedBy { it.first }

    var runningMaxEnd = intervals[0].second
    var bestGap = Float.NEGATIVE_INFINITY
    var bestSplit = -1
    for (i in 1 until intervals.size) {
        val gap = intervals[i].first - runningMaxEnd
        if (gap >= -tol && gap > bestGap) {
            bestGap = gap
            bestSplit = i
        }
        if (intervals[i].second > runningMaxEnd) {
            runningMaxEnd = intervals[i].second
        }
    }
    if (bestSplit <= 0 || bestSplit >= intervals.size) return null
    val first = intervals.subList(0, bestSplit).map { it.third }
    val second = intervals.subList(bestSplit, intervals.size).map { it.third }
    return first to second
}

private fun topologicalSortSubset(
    panels: List<GuidedPanel>,
    subset: List<Int>,
    rtl: Boolean,
): List<Int> {
    val n = subset.size
    val adj = Array(n) { mutableListOf<Int>() }
    val indeg = IntArray(n)

    for (i in 0 until n) {
        for (j in (i + 1) until n) {
            val a = panels[subset[i]]
            val b = panels[subset[j]]
            val yOverlap = min(a.bottom, b.bottom) - max(a.y, b.y)
            val minH = min(a.h, b.h).coerceAtLeast(1e-4f)
            val xOverlap = min(a.right, b.right) - max(a.x, b.x)
            val minW = min(a.w, b.w).coerceAtLeast(1e-4f)

            when {
                yOverlap / minH < 0.25f -> {
                    when {
                        a.centerY + 0.01f < b.centerY -> {
                            adj[i].add(j)
                            indeg[j]++
                        }
                        b.centerY + 0.01f < a.centerY -> {
                            adj[j].add(i)
                            indeg[i]++
                        }
                    }
                }
                xOverlap / minW < 0.35f -> {
                    when {
                        rtl && a.centerX > b.centerX + 0.01f -> {
                            adj[i].add(j)
                            indeg[j]++
                        }
                        rtl && b.centerX > a.centerX + 0.01f -> {
                            adj[j].add(i)
                            indeg[i]++
                        }
                        !rtl && a.centerX + 0.01f < b.centerX -> {
                            adj[i].add(j)
                            indeg[j]++
                        }
                        !rtl && b.centerX + 0.01f < a.centerX -> {
                            adj[j].add(i)
                            indeg[i]++
                        }
                    }
                }
            }
        }
    }

    fun readingComparator(): Comparator<Int> = Comparator { i, j ->
        val a = panels[subset[i]]
        val b = panels[subset[j]]
        val bandA = (a.y * 1000f).roundToInt()
        val bandB = (b.y * 1000f).roundToInt()
        if (bandA != bandB) return@Comparator bandA.compareTo(bandB)
        val horizA = if (rtl) -(a.right * 1000f).roundToInt() else (a.x * 1000f).roundToInt()
        val horizB = if (rtl) -(b.right * 1000f).roundToInt() else (b.x * 1000f).roundToInt()
        if (horizA != horizB) return@Comparator horizA.compareTo(horizB)
        ((a.y + a.bottom) * 500f).roundToInt().compareTo(((b.y + b.bottom) * 500f).roundToInt())
    }

    val cmp = readingComparator()
    val queue = PriorityQueue(cmp)
    for (i in 0 until n) {
        if (indeg[i] == 0) queue.add(i)
    }

    val used = BooleanArray(n)
    val order = ArrayList<Int>(n)
    while (order.size < n) {
        val u = if (queue.isNotEmpty()) {
            queue.poll()
        } else {
            (0 until n)
                .filter { !used[it] }
                .minWithOrNull(compareBy<Int> { indeg[it] }.then(cmp))
                ?: break
        }
        if (used[u]) continue
        used[u] = true
        order.add(subset[u])
        for (v in adj[u]) {
            indeg[v] = (indeg[v] - 1).coerceAtLeast(0)
            if (indeg[v] == 0 && !used[v]) {
                queue.add(v)
            }
        }
    }

    return order
}

/**
 * 纯 Kotlin 递归 X-Y 沟槽投影切分兜底算法（在原生推理库未加载时提供即开即用分镜聚焦）。
 */
internal fun detectPanelsKotlinFallback(
    imageBytes: ByteArray,
    rtl: Boolean,
): List<GuidedPanel> {
    if (imageBytes.isEmpty()) return listOf(GuidedPanel.FULL_PAGE)
    val decodedLuma = runCatching {
        ImageCache.decodeSkiaImage(imageBytes).use { img ->
            val origW = img.width
            val origH = img.height
            if (origW < 64 || origH < 64) return@use null
            val maxSide = 480f
            val scale = min(1f, maxSide / max(origW, origH).toFloat())
            val w = (origW * scale).roundToInt().coerceAtLeast(32)
            val h = (origH * scale).roundToInt().coerceAtLeast(32)
            val lumaBuf = ByteArray(w * h)
            org.jetbrains.skia.Surface.makeRasterN32Premul(w, h).use { surface ->
                surface.canvas.clear(0xFFFFFFFF.toInt())
                surface.canvas.drawImageRect(
                    img,
                    org.jetbrains.skia.Rect.makeWH(origW.toFloat(), origH.toFloat()),
                    org.jetbrains.skia.Rect.makeWH(w.toFloat(), h.toFloat()),
                )
                org.jetbrains.skia.Bitmap().use { bmp ->
                    bmp.allocN32Pixels(w, h)
                    surface.makeImageSnapshot().use { snap -> snap.readPixels(bmp) }
                    for (y in 0 until h) {
                        val rowOffset = y * w
                        for (x in 0 until w) {
                            val rgb = bmp.getColor(x, y)
                            val r = (rgb ushr 16) and 0xFF
                            val g = (rgb ushr 8) and 0xFF
                            val b = rgb and 0xFF
                            val yVal = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt().coerceIn(0, 255)
                            lumaBuf[rowOffset + x] = yVal.toByte()
                        }
                    }
                }
            }
            Triple(w, h, lumaBuf)
        }
    }.getOrNull() ?: return listOf(GuidedPanel.FULL_PAGE)

    val (w, h, luma) = decodedLuma

    val borderSamples = ArrayList<Int>(2 * (w + h))
    for (x in 0 until w) {
        borderSamples.add(luma[x].toInt() and 0xFF)
        borderSamples.add(luma[(h - 1) * w + x].toInt() and 0xFF)
    }
    for (y in 0 until h) {
        borderSamples.add(luma[y * w].toInt() and 0xFF)
        borderSamples.add(luma[y * w + (w - 1)].toInt() and 0xFF)
    }
    borderSamples.sort()
    val bgLuma = borderSamples[borderSamples.size / 2]
    val darkBg = bgLuma < 80

    fun isBg(px: Int): Boolean = when {
        darkBg -> px <= bgLuma + 28
        bgLuma >= 200 -> px >= (bgLuma - 28).coerceAtLeast(210)
        else -> kotlin.math.abs(px - bgLuma) <= 28
    }

    data class RectI(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        val rw: Int get() = x1 - x0
        val rh: Int get() = y1 - y0
    }

    fun trimRect(r: RectI): RectI {
        var x0 = r.x0
        var x1 = r.x1
        var y0 = r.y0
        var y1 = r.y1
        val minContentFrac = 0.015f
        while (y0 < y1 - 8) {
            var content = 0
            for (x in x0 until x1) if (!isBg(luma[y0 * w + x].toInt() and 0xFF)) content++
            if (content.toFloat() / (x1 - x0).coerceAtLeast(1) < minContentFrac) y0++ else break
        }
        while (y1 > y0 + 8) {
            var content = 0
            for (x in x0 until x1) if (!isBg(luma[(y1 - 1) * w + x].toInt() and 0xFF)) content++
            if (content.toFloat() / (x1 - x0).coerceAtLeast(1) < minContentFrac) y1-- else break
        }
        while (x0 < x1 - 8) {
            var content = 0
            for (y in y0 until y1) if (!isBg(luma[y * w + x0].toInt() and 0xFF)) content++
            if (content.toFloat() / (y1 - y0).coerceAtLeast(1) < minContentFrac) x0++ else break
        }
        while (x1 > x0 + 8) {
            var content = 0
            for (y in y0 until y1) if (!isBg(luma[y * w + (x1 - 1)].toInt() and 0xFF)) content++
            if (content.toFloat() / (y1 - y0).coerceAtLeast(1) < minContentFrac) x1-- else break
        }
        return RectI(x0, y0, x1, y1)
    }

    fun findGutterRuns(isEmpty: BooleanArray, minGap: Int, minSide: Int): List<Pair<Int, Int>> {
        val runs = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i < isEmpty.size) {
            if (!isEmpty[i]) {
                i++
                continue
            }
            val start = i
            while (i < isEmpty.size && isEmpty[i]) i++
            val end = i
            if (end - start >= minGap && start >= minSide && (isEmpty.size - end) >= minSide) {
                runs.add(start to end)
            }
        }
        return runs
    }

    val minW = (w * 0.14f).roundToInt().coerceAtLeast(24)
    val minH = (h * 0.10f).roundToInt().coerceAtLeast(24)
    val minGap = (min(w, h) * 0.012f).roundToInt().coerceAtLeast(3)
    val rawLeaves = mutableListOf<RectI>()

    fun splitRec(rect: RectI, depth: Int) {
        val r = trimRect(rect)
        if (r.rw < minW || r.rh < minH) return
        if (depth >= 4 || rawLeaves.size >= 16) {
            rawLeaves.add(r)
            return
        }
        val rowBg = BooleanArray(r.rh) { dy ->
            val y = r.y0 + dy
            var bgCount = 0
            for (x in r.x0 until r.x1) if (isBg(luma[y * w + x].toInt() and 0xFF)) bgCount++
            bgCount.toFloat() / r.rw.coerceAtLeast(1) >= 0.965f
        }
        val hRuns = findGutterRuns(rowBg, minGap, minH)

        val colBg = BooleanArray(r.rw) { dx ->
            val x = r.x0 + dx
            var bgCount = 0
            for (y in r.y0 until r.y1) if (isBg(luma[y * w + x].toInt() and 0xFF)) bgCount++
            bgCount.toFloat() / r.rh.coerceAtLeast(1) >= 0.965f
        }
        val vRuns = findGutterRuns(colBg, minGap, minW)

        val bestH = hRuns.maxByOrNull { it.second - it.first }?.let { it.second - it.first } ?: 0
        val bestV = vRuns.maxByOrNull { it.second - it.first }?.let { it.second - it.first } ?: 0

        if (bestH == 0 && bestV == 0) {
            rawLeaves.add(r)
            return
        }

        if (bestH >= bestV) {
            var cursor = r.y0
            for ((s, e) in hRuns) {
                splitRec(RectI(r.x0, cursor, r.x1, r.y0 + s), depth + 1)
                cursor = r.y0 + e
            }
            splitRec(RectI(r.x0, cursor, r.x1, r.y1), depth + 1)
        } else {
            var cursor = r.x0
            for ((s, e) in vRuns) {
                splitRec(RectI(cursor, r.y0, r.x0 + s, r.y1), depth + 1)
                cursor = r.x0 + e
            }
            splitRec(RectI(cursor, r.y0, r.x1, r.y1), depth + 1)
        }
    }

    splitRec(RectI(0, 0, w, h), 0)

    val panels = rawLeaves.mapNotNull { r ->
        val nx = (r.x0.toFloat() / w).coerceIn(0f, 1f)
        val ny = (r.y0.toFloat() / h).coerceIn(0f, 1f)
        val nw = (r.rw.toFloat() / w).coerceIn(0f, 1f - nx)
        val nh = (r.rh.toFloat() / h).coerceIn(0f, 1f - ny)
        if (nw * nh >= 0.025f && nw >= 0.10f && nh >= 0.08f) {
            GuidedPanel(nx, ny, nw, nh, 0.8f)
        } else {
            null
        }
    }

    if (panels.size <= 1) return listOf(GuidedPanel.FULL_PAGE)
    return sortPanelsReadingOrder(panels, rtl)
}

/** 分镜检测服务：优先调用原生 ABI v3（ONNX / 原生沟槽切分），未就绪时自动回落至纯 Kotlin 检测器。 */
object GuidedViewService {
    private const val MAX_CACHE_ENTRIES = 48
    internal const val FALLBACK_EMPTY_ENGINE = "fallback-empty"

    private class InFlightEntry(
        val deferred: Deferred<GuidedPanelResult>,
        val waiters: AtomicInteger = AtomicInteger(0),
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheEpoch = AtomicLong(0L)
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, GuidedPanelResult>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GuidedPanelResult>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private val inFlight = LinkedHashMap<String, InFlightEntry>()

    fun peek(
        pageUrl: String,
        rtl: Boolean,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        generation: Long = Sources.currentGeneration(),
    ): GuidedPanelResult? = synchronized(cacheLock) {
        cache[cacheKey(pageUrl, rtl, mediaAccess, generation)]
    }

    fun clearCache() {
        val stale = synchronized(cacheLock) {
            cacheEpoch.incrementAndGet()
            cache.clear()
            val pending = inFlight.values.toList()
            inFlight.clear()
            pending
        }
        stale.forEach { it.deferred.cancel() }
    }

    suspend fun detectPanels(
        page: PageImage,
        rtl: Boolean,
        preferNative: Boolean = true,
    ): GuidedPanelResult = detectPanelsInternal(
        page = page,
        rtl = rtl,
        preferNative = preferNative,
        generation = Sources.currentGeneration(),
        fetchBytes = { p ->
            ImageCache.fetchRawBytesForUpscale(
                url = p.url,
                headers = p.requestHeaders(),
                mediaAccess = p.mediaAccess,
            )
        },
        detectNative = { bytes, isRtl ->
            LocalOcrClient.detectPanelsFromBytes(bytes, rtl = isRtl)
        },
    )

    internal suspend fun detectPanelsInternal(
        page: PageImage,
        rtl: Boolean,
        preferNative: Boolean = true,
        generation: Long = Sources.currentGeneration(),
        fetchBytes: suspend (PageImage) -> ByteArray?,
        detectNative: suspend (ByteArray, Boolean) -> app.gamanga.desktop.core.translate.LocalPanelDetectReport?,
    ): GuidedPanelResult {
        val key = cacheKey(page.url, rtl, page.mediaAccess, generation)
        var startedByThisCall = false
        val entry: InFlightEntry = synchronized(cacheLock) {
            cache[key]?.let { return it }
            val existing = inFlight[key]?.takeIf { !it.deferred.isCancelled }
            if (existing != null) {
                existing.waiters.incrementAndGet()
                existing
            } else {
                val startEpoch = cacheEpoch.get()
                lateinit var created: InFlightEntry
                val job = serviceScope.async(start = CoroutineStart.LAZY) {
                    try {
                        val bytes = fetchBytes(page)
                            ?: return@async GuidedPanelResult(listOf(GuidedPanel.FULL_PAGE), FALLBACK_EMPTY_ENGINE)

                        val computed = if (preferNative) {
                            val nativeReport = suspendRunCatching {
                                detectNative(bytes, rtl)
                            }.getOrNull()
                            if (nativeReport != null && nativeReport.panels.isNotEmpty()) {
                                val mapped = nativeReport.panels.map {
                                    GuidedPanel(
                                        x = it.left,
                                        y = it.top,
                                        w = (it.right - it.left).coerceAtLeast(0.01f),
                                        h = (it.bottom - it.top).coerceAtLeast(0.01f),
                                        score = it.confidence,
                                    )
                                }
                                GuidedPanelResult(
                                    panels = mapped,
                                    engine = nativeReport.providerUsed,
                                    suggestedRtl = nativeReport.suggestedRtl,
                                )
                            } else {
                                currentCoroutineContext().ensureActive()
                                GuidedPanelResult(detectPanelsKotlinFallback(bytes, rtl = rtl), "kotlin-classic")
                            }
                        } else {
                            currentCoroutineContext().ensureActive()
                            GuidedPanelResult(detectPanelsKotlinFallback(bytes, rtl = rtl), "kotlin-classic")
                        }

                        if (computed.engine != FALLBACK_EMPTY_ENGINE) {
                            synchronized(cacheLock) {
                                if (cacheEpoch.get() == startEpoch) {
                                    cache[key] = computed
                                }
                            }
                        }
                        computed
                    } finally {
                        synchronized(cacheLock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                        }
                    }
                }
                created = InFlightEntry(job, AtomicInteger(1))
                inFlight[key] = created
                startedByThisCall = true
                created
            }
        }
        if (startedByThisCall) {
            entry.deferred.start()
        }

        return try {
            entry.deferred.await()
        } finally {
            val remaining = entry.waiters.decrementAndGet()
            if (remaining <= 0 && !currentCoroutineContext().isActive && !entry.deferred.isCompleted) {
                synchronized(cacheLock) {
                    if (inFlight[key] === entry && entry.waiters.get() <= 0) {
                        inFlight.remove(key)
                        entry.deferred.cancel()
                    }
                }
            }
        }
    }

    internal fun cacheKey(
        pageUrl: String,
        rtl: Boolean,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
        generation: Long = Sources.currentGeneration(),
        modelInstalled: Boolean = app.gamanga.desktop.core.translate.LocalOcrPluginManager.isPackInstalled(
            app.gamanga.desktop.core.translate.LocalOcrPackId.PANEL_DETECTOR,
        ),
    ): String = "$generation|${mediaAccess.name}|$pageUrl|${if (rtl) "rtl" else "ltr"}|${if (modelInstalled) "ai" else "classic"}"
}
