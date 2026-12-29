package app.gamanga.desktop.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.ColorFilter
import org.jetbrains.skia.FilterBlurMode
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.IRect
import org.jetbrains.skia.Image
import org.jetbrains.skia.MaskFilter
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import kotlin.math.ceil
import kotlin.math.roundToInt

private class BakedNinePatchShadow(
    val image: Image,
    val center: IRect,
    val padPx: Float,
)

private class BakedCircleShadow(
    val image: Image,
    val srcRect: Rect,
    val padPx: Float,
)

// CONSTRAINT: 严禁在逐帧绘制中调用 MaskFilter.makeBlur 或 clipRRect(DIFFERENCE)；
// 在核显整窗重绘下，屏幕内数十张卡片同时跑解析模糊与反裁剪会打断 GPU 批处理并把 GPU 推高至 40%~50%。
// 改为按量化 (sigma, radius) 离线预烘焙一次真实 Skia 高斯阴影纹理，逐帧仅做 drawImageNine/drawImageRect 纹理采样。
private object SoftShadowAtlas {
    private const val MAX_NINE_PATCH_ENTRIES = 96
    private const val MAX_CIRCLE_ENTRIES = 64

    private val ninePatchCache = object : LinkedHashMap<Long, BakedNinePatchShadow>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, BakedNinePatchShadow>?): Boolean =
            size > MAX_NINE_PATCH_ENTRIES
    }
    private val circleCache = object : LinkedHashMap<Long, BakedCircleShadow>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, BakedCircleShadow>?): Boolean =
            size > MAX_CIRCLE_ENTRIES
    }

    private val threadPaint = ThreadLocal.withInitial {
        Paint().apply { isAntiAlias = true }
    }

    fun getNinePatch(sigmaPx: Float, radiusPx: Float): BakedNinePatchShadow? {
        if (!sigmaPx.isFinite() || sigmaPx <= 0.25f) return null
        // CONSTRAINT: 将阴影参数量化到 1px sigma / 2px radius 粒度，最大化全屏卡片与按钮间的纹理复用与 GPU 批处理。
        val qSigma = sigmaPx.roundToInt().coerceIn(1, 64)
        val qRadius2 = (radiusPx * 0.5f).roundToInt().coerceIn(0, 64)
        val key = (qSigma.toLong() shl 16) or (qRadius2.toLong() and 0xFFFFL)
        synchronized(ninePatchCache) {
            ninePatchCache[key]?.let { if (!it.image.isClosed) return it }
        }
        val baked = bakeNinePatch(qSigma.toFloat(), qRadius2 * 2f) ?: return null
        synchronized(ninePatchCache) {
            ninePatchCache[key] = baked
        }
        return baked
    }

    fun getCircle(sigmaPx: Float, radiusPx: Float): BakedCircleShadow? {
        if (!sigmaPx.isFinite() || sigmaPx <= 0.25f || radiusPx <= 0.5f) return null
        val qSigma = sigmaPx.roundToInt().coerceIn(1, 64)
        val qRadius2 = (radiusPx * 0.5f).roundToInt().coerceIn(1, 200)
        val key = (qSigma.toLong() shl 16) or (qRadius2.toLong() and 0xFFFFL)
        synchronized(circleCache) {
            circleCache[key]?.let { if (!it.image.isClosed) return it }
        }
        val baked = bakeCircle(qSigma.toFloat(), qRadius2 * 2f) ?: return null
        synchronized(circleCache) {
            circleCache[key] = baked
        }
        return baked
    }

    private fun bakeNinePatch(sigma: Float, radius: Float): BakedNinePatchShadow? {
        val pad = ceil(sigma * 2.8f).toInt().coerceAtLeast(2)
        val innerHalf = ceil(radius).toInt() + ceil(sigma * 1.5f).toInt()
        val innerSize = innerHalf * 2 + 2
        val texSize = innerSize + pad * 2
        if (texSize <= 4 || texSize > 512) return null
        val image = Surface.makeRasterN32Premul(texSize, texSize).use { surface ->
            val canvas = surface.canvas
            canvas.clear(0)
            Paint().use { paint ->
                paint.isAntiAlias = true
                paint.color = 0xFF000000.toInt()
                MaskFilter.makeBlur(FilterBlurMode.NORMAL, sigma).use { mf ->
                    paint.maskFilter = mf
                    val rrect = RRect.makeXYWH(
                        pad.toFloat(),
                        pad.toFloat(),
                        innerSize.toFloat(),
                        innerSize.toFloat(),
                        radius,
                    )
                    canvas.drawRRect(rrect, paint)
                    paint.maskFilter = null
                }
            }
            surface.makeImageSnapshot()
        }
        val slice = pad + innerHalf
        return BakedNinePatchShadow(
            image = image,
            center = IRect.makeXYWH(slice, slice, 2, 2),
            padPx = pad.toFloat(),
        )
    }

    private fun bakeCircle(sigma: Float, radius: Float): BakedCircleShadow? {
        val pad = ceil(sigma * 2.8f).toInt().coerceAtLeast(2)
        val texSize = ceil(radius * 2f).toInt() + pad * 2
        if (texSize <= 4 || texSize > 512) return null
        val image = Surface.makeRasterN32Premul(texSize, texSize).use { surface ->
            val canvas = surface.canvas
            canvas.clear(0)
            Paint().use { paint ->
                paint.isAntiAlias = true
                paint.color = 0xFF000000.toInt()
                MaskFilter.makeBlur(FilterBlurMode.NORMAL, sigma).use { mf ->
                    paint.maskFilter = mf
                    val c = texSize * 0.5f
                    canvas.drawCircle(c, c, radius, paint)
                    paint.maskFilter = null
                }
            }
            surface.makeImageSnapshot()
        }
        return BakedCircleShadow(
            image = image,
            srcRect = Rect.makeWH(texSize.toFloat(), texSize.toFloat()),
            padPx = pad.toFloat(),
        )
    }

    inline fun withShadowPaint(argb: Int, block: (Paint) -> Unit) {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha <= 0) return
        val paint = threadPaint.get()
        if (paint.isClosed) return
        val isBlack = (argb and 0x00FFFFFF) == 0
        val cf = if (isBlack) null else ColorFilter.makeBlend(argb, BlendMode.SRC_IN)
        paint.alpha = if (isBlack) alpha else 255
        paint.colorFilter = cf
        try {
            block(paint)
        } finally {
            paint.colorFilter = null
            paint.alpha = 255
            cf?.close()
        }
    }
}

/**
 * 轻量高斯圆角投影（预烘焙 9-Patch 高斯纹理，跨 Win10/Win11 与核显/独显/软件光栅通用）。
 * 离线烘焙真实 Skia 高斯柔光纹理并按量化键复用，逐帧仅执行单次 `drawImageNine` 纹理贴图，
 * 零逐帧模糊着色器、零 `clipRRect(DIFFERENCE)` 反裁剪、保持完整高斯柔光观感。
 */
@Suppress("UNUSED_PARAMETER")
fun Modifier.softDropShadow(
    elevation: Dp,
    cornerRadius: Dp,
    color: Color = Color(0x22000000),
    offsetY: Dp = elevation * 0.35f,
    spread: Dp = 0.dp,
    clipInterior: Boolean = true,
): Modifier = drawWithCache {
    val sigmaPx = (elevation.toPx() * 0.52f).coerceAtLeast(0.5f)
    val dyPx = offsetY.toPx()
    val spreadPx = spread.toPx()
    val baseR = cornerRadius.toPx().coerceAtLeast(0f)
    val argb = color.toArgb()
    val w = size.width
    val h = size.height
    val validSize = w > 0f && h > 0f && color.alpha > 0.002f
    val clampedR = baseR.coerceAtMost(minOf(w, h) * 0.5f)
    val shadowW = w + spreadPx * 2f
    val shadowH = h + spreadPx * 2f
    val baked = if (validSize && shadowW > 0f && shadowH > 0f) {
        SoftShadowAtlas.getNinePatch(sigmaPx, (clampedR + spreadPx * 0.5f).coerceAtLeast(0f))
    } else {
        null
    }
    val dstRect = baked?.let { b ->
        Rect.makeXYWH(
            -spreadPx - b.padPx,
            dyPx - spreadPx - b.padPx,
            shadowW + b.padPx * 2f,
            shadowH + b.padPx * 2f,
        )
    }
    onDrawBehind {
        val entry = baked ?: return@onDrawBehind
        val dst = dstRect ?: return@onDrawBehind
        if (entry.image.isClosed) return@onDrawBehind
        drawIntoCanvas { canvas ->
            val skia = canvas.skiaCanvas
            SoftShadowAtlas.withShadowPaint(argb) { paint ->
                skia.drawImageNine(entry.image, entry.center, dst, FilterMode.LINEAR, paint)
            }
        }
    }
}

/**
 * 圆形控件专用高斯投影（预烘焙圆形高斯纹理，用于 Dock 圆钮、波浪圆钮、悬浮圆钮等）。
 */
@Suppress("UNUSED_PARAMETER")
fun Modifier.softCircleShadow(
    elevation: Dp,
    color: Color = Color(0x24000000),
    offsetY: Dp = elevation * 0.32f,
    clipInterior: Boolean = true,
): Modifier = drawWithCache {
    val sigmaPx = (elevation.toPx() * 0.52f).coerceAtLeast(0.5f)
    val dyPx = offsetY.toPx()
    val argb = color.toArgb()
    val w = size.width
    val h = size.height
    val validSize = w > 0f && h > 0f && color.alpha > 0.002f
    val r = minOf(w, h) * 0.5f
    val cx = w * 0.5f
    val cy = h * 0.5f + dyPx
    val baked = if (validSize) SoftShadowAtlas.getCircle(sigmaPx, r) else null
    val dstRect = baked?.let { b ->
        val half = r + b.padPx
        Rect.makeXYWH(cx - half, cy - half, half * 2f, half * 2f)
    }
    onDrawBehind {
        val entry = baked ?: return@onDrawBehind
        val dst = dstRect ?: return@onDrawBehind
        if (entry.image.isClosed) return@onDrawBehind
        drawIntoCanvas { canvas ->
            val skia = canvas.skiaCanvas
            SoftShadowAtlas.withShadowPaint(argb) { paint ->
                skia.drawImageRect(entry.image, entry.srcRect, dst, SamplingMode.LINEAR, paint, true)
            }
        }
    }
}

/**
 * 动态悬停圆角高斯投影：
 * 复用恒定 [blurRadius] 对应的预烘焙 9-Patch 高斯纹理，仅在绘制阶段随 [progressProvider]（0..1）
 * 平滑插值透明度、偏移与轻微扩散，零组合重组、零逐帧模糊着色器、零阴影断层分层。
 */
@Suppress("UNUSED_PARAMETER")
fun Modifier.softAnimatedDropShadow(
    cornerRadius: Dp,
    blurRadius: Dp = 10.dp,
    restAlpha: Float = 0.14f,
    hoverAlpha: Float = 0.26f,
    restOffsetY: Dp = 3.dp,
    hoverOffsetY: Dp = 9.dp,
    restSpread: Dp = 0.dp,
    hoverSpread: Dp = 1.dp,
    clipInterior: Boolean = true,
    progressProvider: () -> Float,
): Modifier = drawWithCache {
    val sigmaPx = (blurRadius.toPx() * 0.55f).coerceAtLeast(0.5f)
    val baseR = cornerRadius.toPx().coerceAtLeast(0f)
    val restY = restOffsetY.toPx()
    val hoverY = hoverOffsetY.toPx()
    val restSp = restSpread.toPx()
    val hoverSp = hoverSpread.toPx()
    val w = size.width
    val h = size.height
    val validSize = w > 0f && h > 0f
    val clampedR = baseR.coerceAtMost(minOf(w, h) * 0.5f)
    val baked = if (validSize) SoftShadowAtlas.getNinePatch(sigmaPx, clampedR) else null
    fun buildDst(pad: Float, dy: Float, sp: Float): Rect? {
        val sw = w + sp * 2f
        val sh = h + sp * 1.4f
        if (sw <= 0f || sh <= 0f) return null
        return Rect.makeXYWH(
            -sp - pad,
            dy - sp * 0.4f - pad,
            sw + pad * 2f,
            sh + pad * 2f,
        )
    }
    val restDst = baked?.let { buildDst(it.padPx, restY, restSp) }
    val hoverDst = baked?.let { buildDst(it.padPx, hoverY, hoverSp) }
    onDrawBehind {
        val entry = baked ?: return@onDrawBehind
        if (entry.image.isClosed) return@onDrawBehind
        val raw = progressProvider()
        val p = if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
        val alpha = restAlpha + (hoverAlpha - restAlpha) * p
        if (alpha <= 0.002f) return@onDrawBehind
        val dy = restY + (hoverY - restY) * p
        val sp = restSp + (hoverSp - restSp) * p
        val dst = when {
            p <= 0.001f -> restDst
            p >= 0.999f -> hoverDst
            else -> buildDst(entry.padPx, dy, sp)
        } ?: return@onDrawBehind
        val argb = (alpha.coerceIn(0f, 1f) * 255f).roundToInt() shl 24
        drawIntoCanvas { canvas ->
            val skia = canvas.skiaCanvas
            SoftShadowAtlas.withShadowPaint(argb) { paint ->
                skia.drawImageNine(entry.image, entry.center, dst, FilterMode.LINEAR, paint)
            }
        }
    }
}

/**
 * 透明无边框窗口根容器专用贴边圆角描边投影：
 * 仅在 4dp 透明外边距内绘制 3 层 Stroke 环，零整窗实心填充 overdraw，跨 Win10/Win11 通用。
 */
fun Modifier.windowBorderShadow(cornerRadius: Dp): Modifier = drawWithCache {
    val baseR = cornerRadius.toPx()
    val d1 = 0.8.dp.toPx()
    val d2 = 1.6.dp.toPx()
    val d3 = 2.6.dp.toPx()
    val dy1 = 0.5.dp.toPx()
    val dy2 = 0.9.dp.toPx()
    val dy3 = 1.2.dp.toPx()
    val st1 = Stroke(width = d1)
    val st2 = Stroke(width = d2)
    val st3 = Stroke(width = d3)
    val c3 = Color(0x0B000000)
    val c2 = Color(0x14000000)
    val c1 = Color(0x22000000)
    onDrawBehind {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@onDrawBehind
        drawRoundRect(c3, Offset(-d3 * 0.5f, -d3 * 0.5f + dy3), Size(w + d3, h + d3), CornerRadius(baseR + d3 * 0.5f), style = st3)
        drawRoundRect(c2, Offset(-d2 * 0.5f, -d2 * 0.5f + dy2), Size(w + d2, h + d2), CornerRadius(baseR + d2 * 0.5f), style = st2)
        drawRoundRect(c1, Offset(-d1 * 0.5f, -d1 * 0.5f + dy1), Size(w + d1, h + d1), CornerRadius(baseR + d1 * 0.5f), style = st1)
    }
}

/** 封面小圆徽章（22–24dp）共用轻量投影，避免为每个小徽章分配 SkShadowUtils 3D 网格。 */
fun Modifier.badgeCircleShadow(): Modifier = drawWithCache {
    val dy = 1.dp.toPx()
    val expand = 0.8.dp.toPx()
    val color = Color(0x22000000)
    onDrawBehind {
        drawCircle(
            color = color,
            radius = size.minDimension * 0.5f + expand,
            center = Offset(size.width * 0.5f, size.height * 0.5f + dy),
        )
    }
}

/**
 * 为内含 `AnimatedVisibility(fadeIn/fadeOut)` + `softDropShadow` 的浮层提供零占位阴影溢出空间：
 * 内层加 `Modifier.padding(bleed)` 让淡入淡出离屏层容纳完整高斯柔光阴影（消除点击瞬间硬直角黑框），
 * 外层用本 Modifier 将布局尺寸还原回净内容宽高，外部对齐与间距保持不变。
 */
fun Modifier.shadowBleedHost(bleed: Dp): Modifier = layout { measurable, constraints ->
    val padPx = bleed.roundToPx().coerceAtLeast(0)
    val expanded = if (padPx == 0) {
        constraints
    } else {
        val maxW = if (constraints.hasBoundedWidth) {
            (constraints.maxWidth.toLong() + padPx * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Constraints.Infinity
        }
        val maxH = if (constraints.hasBoundedHeight) {
            (constraints.maxHeight.toLong() + padPx * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            Constraints.Infinity
        }
        val minW = if (constraints.minWidth > 0) (constraints.minWidth + padPx * 2).coerceAtMost(maxW) else 0
        val minH = if (constraints.minHeight > 0) (constraints.minHeight + padPx * 2).coerceAtMost(maxH) else 0
        constraints.copy(minWidth = minW, maxWidth = maxW, minHeight = minH, maxHeight = maxH)
    }
    val placeable = measurable.measure(expanded)
    val outW = (placeable.width - padPx * 2).coerceAtLeast(0)
    val outH = (placeable.height - padPx * 2).coerceAtLeast(0)
    layout(outW, outH) {
        placeable.place(-padPx, -padPx)
    }
}
