package app.gamanga.desktop.ui.reader

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.asSkiaColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Shader

internal const val ANTI_MOIRE_SCALE_THRESHOLD = 0.92f
private const val ANTI_MOIRE_FADE_START = 0.80f
internal const val READER_MIPMAP_SCALE_THRESHOLD = 0.55f
private val ANTI_MOIRE_MIPMAP_SAMPLING = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)

internal fun shouldApplyAntiMoire(
    enabled: Boolean,
    upscaleActive: Boolean,
    renderScale: Float,
    forceWithUpscale: Boolean = false,
    softwareRender: Boolean = app.gamanga.desktop.core.RenderBackend.softwareRenderActive,
): Boolean = enabled && !softwareRender && (!upscaleActive || forceWithUpscale) && renderScale > 0f && renderScale < ANTI_MOIRE_SCALE_THRESHOLD

/** 源图像素空间精确滤波半径：深缩比配合硬件 Mipmap 预积分并在 0.55–0.68 区间连续插值系数，消除切换阶跃。 */
internal fun computeAntiMoireTapRadiusPx(
    renderScale: Float,
    upscaleActive: Boolean = false,
): Float {
    if (!renderScale.isFinite() || renderScale <= 0f || renderScale >= ANTI_MOIRE_SCALE_THRESHOLD) return 0f
    val t = ((renderScale - READER_MIPMAP_SCALE_THRESHOLD) / 0.13f).coerceIn(0f, 1f)
    return if (upscaleActive) {
        val inv = 1f / renderScale.coerceIn(0.12f, ANTI_MOIRE_SCALE_THRESHOLD)
        val coeff = 0.62f + (0.95f - 0.62f) * t
        (inv * coeff).coerceIn(1.05f, 3.6f)
    } else {
        val inv = 1f / renderScale.coerceIn(0.14f, ANTI_MOIRE_SCALE_THRESHOLD)
        val coeff = 0.58f + (0.65f - 0.58f) * t
        (inv * coeff).coerceIn(0.65f, 2.8f)
    }
}

/** 接近 0.92× 退出阈值时平滑衰减混合强度，确保放大越过阈值时与原生双三次采样无缝衔接、绝不跳变。 */
internal fun computeAntiMoireBlendStrength(renderScale: Float): Float {
    if (!renderScale.isFinite() || renderScale <= 0f || renderScale >= ANTI_MOIRE_SCALE_THRESHOLD) return 0f
    if (renderScale <= ANTI_MOIRE_FADE_START) return 1f
    val t = ((ANTI_MOIRE_SCALE_THRESHOLD - renderScale) / (ANTI_MOIRE_SCALE_THRESHOLD - ANTI_MOIRE_FADE_START))
        .coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * 解码期 8×8 网格低开销（< 0.02ms）检测是否为黑白/灰阶漫画页。
 * 彩色条漫与彩页在 AUTO 模式下直接跳过 SKSL 抗摩尔纹着色器，直走原生硬件采样管线。
 */
internal fun detectMonochromeImage(image: ImageBitmap): Boolean {
    val bmp = image.asSkiaBitmap()
    val w = bmp.width
    val h = bmp.height
    if (w <= 0 || h <= 0) return true
    var colored = 0
    var sampled = 0
    val cols = minOf(8, w)
    val rows = minOf(8, h)
    for (ry in 0 until rows) {
        val y = ((ry + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
        for (rx in 0 until cols) {
            val x = ((rx + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
            val argb = bmp.getColor(x, y)
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            val maxC = maxOf(r, maxOf(g, b))
            val minC = minOf(r, minOf(g, b))
            if (maxC - minC > 18) colored++
            sampled++
        }
    }
    return sampled == 0 || colored * 100 < sampled * 15
}

/** 对长条漫多分片抽检首/中/尾代表切片，避免顶部白底标题片把整页彩色条漫误判为黑白。 */
internal fun detectMonochromeTiles(tiles: List<ImageBitmap>): Boolean {
    if (tiles.isEmpty()) return true
    if (tiles.size == 1) return detectMonochromeImage(tiles[0])
    val indices = intArrayOf(0, tiles.size / 2, tiles.lastIndex).distinct()
    return indices.all { detectMonochromeImage(tiles[it]) }
}

/**
 * 复用单张 ImageBitmap 对应的 Skia Image、无 Mipmap 线性纹理着色器与已编译 RuntimeShader，
 * 既避免 Mipmap 对文字/细线的双重预模糊，又消除静止/悬停帧重复上传 GPU 纹理或反复创建 JNI Shader。
 */
internal class AntiMoireTexture private constructor(
    internal val skiaImage: Image,
    internal val linearImageShader: Shader,
    internal val mipmapImageShader: Shader,
) : AutoCloseable {
    private data class ShaderKey(
        val fx: RuntimeEffect,
        val sx: Int,
        val sy: Int,
        val sw: Int,
        val sh: Int,
        val tapRadiusBits: Int,
        val strengthBits: Int,
        val useMipmap: Boolean,
    )

    private val lock = Any()
    @Volatile
    private var closed = false

    private var cachedKey: ShaderKey? = null
    private var cachedShader: Shader? = null

    val isClosed: Boolean get() = closed

    internal fun useShader(
        fx: RuntimeEffect,
        sx: Int,
        sy: Int,
        sw: Int,
        sh: Int,
        tapRadius: Float,
        strength: Float,
        useMipmap: Boolean,
        block: (Shader) -> Unit,
    ): Boolean = synchronized(lock) {
        if (closed) return false
        val clampedStrength = strength.coerceIn(0f, 1f)
        // CONSTRAINT: 按 0.02 步长量化缩放参数，且不在 ShaderKey 纳入目标尺寸，
        // 使条漫连续缩放期同样高命中缓存、滚动平移期 100% 命中零 JNI 分配。
        val qTap = kotlin.math.round(tapRadius * 50f).toInt()
        val qStrength = kotlin.math.round(clampedStrength * 50f).toInt()
        val key = ShaderKey(
            fx = fx,
            sx = sx,
            sy = sy,
            sw = sw,
            sh = sh,
            tapRadiusBits = qTap,
            strengthBits = qStrength,
            useMipmap = useMipmap,
        )
        val existing = cachedShader
        val shader = if (existing != null && !existing.isClosed && cachedKey == key) {
            existing
        } else {
            cachedShader?.let { runCatching { it.close() } }
            cachedShader = null
            cachedKey = null
            val built = RuntimeShaderBuilder(fx).use { builder ->
                builder.uniform("srcOffset", sx.toFloat(), sy.toFloat())
                builder.uniform("srcSize", sw.toFloat(), sh.toFloat())
                builder.uniform("tapRadius", qTap / 50f)
                builder.uniform("strength", qStrength / 50f)
                builder.child("image", if (useMipmap) mipmapImageShader else linearImageShader)
                builder.makeShader()
            }
            cachedKey = key
            cachedShader = built
            built
        }
        block(shader)
        true
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            cachedShader?.let { runCatching { it.close() } }
            cachedShader = null
            cachedKey = null
            runCatching { mipmapImageShader.close() }
            runCatching { linearImageShader.close() }
            runCatching { skiaImage.close() }
        }
    }

    companion object {
        fun create(image: ImageBitmap): AntiMoireTexture? = runCatching {
            val bmp = image.asSkiaBitmap()
            // CONSTRAINT: 标记不可变后再构造 Skia Image，使 Skia 共享像素引用零拷贝构建 GPU 纹理。
            if (!bmp.isImmutable) bmp.setImmutable()
            val skiaImg = Image.makeFromBitmap(bmp)
            var linearShader: Shader? = null
            var mipmapShader: Shader? = null
            try {
                // CONSTRAINT: 轻缩比使用无 Mipmap 的 SamplingMode.LINEAR 保住锐利笔画，
                // 深缩比 (< 0.58×) 切至三线性 Mipmap 预积分消除 2× 超分拖动跳采与 RGB 子像素闪烁。
                linearShader = skiaImg.makeShader(
                    FilterTileMode.CLAMP,
                    FilterTileMode.CLAMP,
                    SamplingMode.LINEAR,
                )
                mipmapShader = skiaImg.makeShader(
                    FilterTileMode.CLAMP,
                    FilterTileMode.CLAMP,
                    ANTI_MOIRE_MIPMAP_SAMPLING,
                )
            } catch (t: Throwable) {
                mipmapShader?.let { runCatching { it.close() } }
                linearShader?.let { runCatching { it.close() } }
                runCatching { skiaImg.close() }
                throw t
            }
            AntiMoireTexture(skiaImg, linearShader, mipmapShader)
        }.getOrNull()
    }
}

/**
 * 渲染期源图像素空间 4×4 均匀像素足迹（16 抽头）各向异性保边抗摩尔纹着色器。
 *
 * CONSTRAINT: 仅在低相干半色调网点区执行对称 4×4 均匀箱式预积分彻底消除非整数相位拍频闪烁，
 * 通过四象限宏梯度与 1D 笔画各向异性特征保住文字锐度并中和交替紫绿彩噪；绝不修改 ImageCache 原图位图。
 */
internal object AntiMoireShader {
    private const val SKSL = """
        uniform shader image;
        uniform float2 srcOffset;
        uniform float2 srcSize;
        uniform float tapRadius;
        uniform float strength;

        half luma(half4 c) {
            return dot(c.rgb, half3(0.299, 0.587, 0.114));
        }

        half chromaOf(half4 c) {
            return max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
        }

        half4 main(float2 fragCoord) {
            float2 p = srcOffset + fragCoord;
            float2 lo = srcOffset + 0.5;
            float2 hi = max(lo, srcOffset + srcSize - 0.5);
            float d = clamp(tapRadius * 0.42, 0.50, 1.35);
            float o0 = -1.5 * d;
            float o1 = -0.5 * d;
            float o2 =  0.5 * d;
            float o3 =  1.5 * d;

            half4 s00 = image.eval(clamp(p + float2(o0, o0), lo, hi));
            half4 s10 = image.eval(clamp(p + float2(o1, o0), lo, hi));
            half4 s20 = image.eval(clamp(p + float2(o2, o0), lo, hi));
            half4 s30 = image.eval(clamp(p + float2(o3, o0), lo, hi));
            half4 s01 = image.eval(clamp(p + float2(o0, o1), lo, hi));
            half4 s11 = image.eval(clamp(p + float2(o1, o1), lo, hi));
            half4 s21 = image.eval(clamp(p + float2(o2, o1), lo, hi));
            half4 s31 = image.eval(clamp(p + float2(o3, o1), lo, hi));
            half4 s02 = image.eval(clamp(p + float2(o0, o2), lo, hi));
            half4 s12 = image.eval(clamp(p + float2(o1, o2), lo, hi));
            half4 s22 = image.eval(clamp(p + float2(o2, o2), lo, hi));
            half4 s32 = image.eval(clamp(p + float2(o3, o2), lo, hi));
            half4 s03 = image.eval(clamp(p + float2(o0, o3), lo, hi));
            half4 s13 = image.eval(clamp(p + float2(o1, o3), lo, hi));
            half4 s23 = image.eval(clamp(p + float2(o2, o3), lo, hi));
            half4 s33 = image.eval(clamp(p + float2(o3, o3), lo, hi));

            half4 innerColor = (s11 + s21 + s12 + s22) * 0.25;
            half4 smoothColor = (
                s00 + s10 + s20 + s30 +
                s01 + s11 + s21 + s31 +
                s02 + s12 + s22 + s32 +
                s03 + s13 + s23 + s33
            ) * 0.0625;

            half l00 = luma(s00); half l10 = luma(s10); half l20 = luma(s20); half l30 = luma(s30);
            half l01 = luma(s01); half l11 = luma(s11); half l21 = luma(s21); half l31 = luma(s31);
            half l02 = luma(s02); half l12 = luma(s12); half l22 = luma(s22); half l32 = luma(s32);
            half l03 = luma(s03); half l13 = luma(s13); half l23 = luma(s23); half l33 = luma(s33);

            half innerLuma = luma(innerColor);
            half smoothLuma = luma(smoothColor);

            half r0 = (l00 + l10 + l20 + l30) * 0.25;
            half r1 = (l01 + l11 + l21 + l31) * 0.25;
            half r2 = (l02 + l12 + l22 + l32) * 0.25;
            half r3 = (l03 + l13 + l23 + l33) * 0.25;
            half c0 = (l00 + l01 + l02 + l03) * 0.25;
            half c1 = (l10 + l11 + l12 + l13) * 0.25;
            half c2 = (l20 + l21 + l22 + l23) * 0.25;
            half c3 = (l30 + l31 + l32 + l33) * 0.25;

            half topMean = (r0 + r1) * 0.5;
            half botMean = (r2 + r3) * 0.5;
            half leftMean = (c0 + c1) * 0.5;
            half rightMean = (c2 + c3) * 0.5;
            half diag1 = abs((l00 + l10 + l01 + l11) - (l22 + l32 + l23 + l33)) * 0.25;
            half diag2 = abs((l20 + l30 + l21 + l31) - (l02 + l12 + l03 + l13)) * 0.25;
            half macroGrad = max(length(half2(rightMean - leftMean, botMean - topMean)), max(diag1, diag2));
            half rowSpan = max(max(r0, r1), max(r2, r3)) - min(min(r0, r1), min(r2, r3));
            half colSpan = max(max(c0, c1), max(c2, c3)) - min(min(c0, c1), min(c2, c3));
            half strokeStructure = max(macroGrad, abs(colSpan - rowSpan));

            half lMin = min(
                min(min(min(l00, l10), min(l20, l30)), min(min(l01, l11), min(l21, l31))),
                min(min(min(l02, l12), min(l22, l32)), min(min(l03, l13), min(l23, l33)))
            );
            half lMax = max(
                max(max(max(l00, l10), max(l20, l30)), max(max(l01, l11), max(l21, l31))),
                max(max(max(l02, l12), max(l22, l32)), max(max(l03, l13), max(l23, l33)))
            );
            half localRange = lMax - lMin;
            half localVar = (
                abs(l00 - smoothLuma) + abs(l10 - smoothLuma) + abs(l20 - smoothLuma) + abs(l30 - smoothLuma) +
                abs(l01 - smoothLuma) + abs(l11 - smoothLuma) + abs(l21 - smoothLuma) + abs(l31 - smoothLuma) +
                abs(l02 - smoothLuma) + abs(l12 - smoothLuma) + abs(l22 - smoothLuma) + abs(l32 - smoothLuma) +
                abs(l03 - smoothLuma) + abs(l13 - smoothLuma) + abs(l23 - smoothLuma) + abs(l33 - smoothLuma)
            ) * 0.0625;
            half coherence = strokeStructure / (localVar + 0.012);

            // CONSTRAINT: 用邻域平滑色度区分真彩画与黑白超分/JPEG 交替紫绿彩噪；
            // 真彩块经平滑后仍具高色度，而交替彩噪正负抵消，可在网点及边缘同步中和紫绿闪烁且保住彩漫原色。
            half meanChroma = chromaOf(smoothColor);
            half colorKeep = smoothstep(0.06, 0.14, meanChroma);

            // CONSTRAINT: 白底黑字与黑底白字细笔画专护必须受方向相干性门控，
            // 防止 10%~35% 浅灰或 65%~90% 反白超分周期网点误触发保护导致抗摩尔纹归零与反向锐化。
            half strokeDirGate = smoothstep(0.24, 0.52, coherence);
            half minInner = min(min(l11, l21), min(l12, l22));
            half maxInner = max(max(l11, l21), max(l12, l22));
            half fineInkProtect = smoothstep(0.64, 0.82, smoothLuma) * (1.0 - smoothstep(0.18, 0.42, minInner)) * strokeDirGate;
            half fineWhiteText  = (1.0 - smoothstep(0.18, 0.36, smoothLuma)) * smoothstep(0.58, 0.82, maxInner) * strokeDirGate;
            half edgeKeep = smoothstep(0.55, 0.95, coherence) * smoothstep(0.10, 0.28, localRange);
            half textKeep = max(edgeKeep, max(fineInkProtect, fineWhiteText));
            half isFlat = 1.0 - smoothstep(0.015, 0.05, localRange);
            half preserve = max(colorKeep, max(textKeep, isFlat));
            half toneWeight = (1.0 - preserve) * half(strength) * 0.96;

            // CONSTRAINT: 仅在强宏观梯度或高各向异性且高方向相干的真实文字笔画/线条边缘引入中心精确采样与强锐化，
            // 稀疏孤立网点（11%/89% 点阵，strokeStructure <= 0.25）回退 2×2/4×4 预积分平滑，避免稀疏网点反向锐化。
            half highCoherenceEdge = smoothstep(0.85, 1.25, coherence) * smoothstep(0.28, 0.50, strokeStructure) * smoothstep(0.14, 0.32, localRange) * (1.0 - toneWeight);
            half4 centerColor = image.eval(clamp(p, lo, hi));
            half centerLuma = luma(centerColor);
            half4 sharpBase = mix(innerColor, centerColor, highCoherenceEdge);
            half4 base = mix(sharpBase, smoothColor, toneWeight);
            half desatWeight = (1.0 - colorKeep) * half(strength);
            half baseLuma = luma(base);
            half3 cleanRgb = mix(base.rgb, half3(baseLuma), desatWeight);
            // CONSTRAINT: 仅沿亮度单通道施加锐化并钳制至预乘 Alpha 上界，避免放大网点拍频与紫绿彩边。
            half baseSharp = (innerLuma - smoothLuma) * (0.20 * textKeep * half(strength));
            half edgeSharp = (centerLuma - smoothLuma) * (0.40 * highCoherenceEdge * half(strength));
            half sharpDelta = clamp(mix(baseSharp, edgeSharp, highCoherenceEdge), -0.24, 0.24);
            half3 sharpenedRgb = clamp(cleanRgb + half3(sharpDelta), half3(0.0), half3(sharpBase.a));
            return half4(sharpenedRgb, sharpBase.a);
        }
    """

    private val effect: RuntimeEffect? by lazy {
        runCatching { RuntimeEffect.makeForShader(SKSL) }.getOrNull()
    }

    private val threadPaint = ThreadLocal.withInitial {
        Paint().apply { isAntiAlias = true }
    }

    fun renderToSkiaCanvas(
        canvas: SkiaCanvas,
        image: ImageBitmap,
        sx: Int,
        sy: Int,
        sw: Int,
        sh: Int,
        dstX: Int,
        dstY: Int,
        dstW: Int,
        dstH: Int,
        tapRadius: Float,
        colorFilter: ColorFilter?,
        cachedTexture: AntiMoireTexture? = null,
        strength: Float = 1f,
        renderScale: Float = minOf(dstW.toFloat() / sw.toFloat(), dstH.toFloat() / sh.toFloat()),
    ): Boolean {
        val fx = effect ?: return false
        if (sw <= 0 || sh <= 0 || dstW <= 0 || dstH <= 0 ||
            !tapRadius.isFinite() || tapRadius <= 0f ||
            !strength.isFinite() || strength <= 0f
        ) return false
        val useMipmap = renderScale.isFinite() && renderScale > 0f && renderScale < READER_MIPMAP_SCALE_THRESHOLD
        return runCatching {
            val reusable = cachedTexture?.takeIf { !it.isClosed }
            val ephemeral = if (reusable == null) AntiMoireTexture.create(image) ?: return false else null
            try {
                val tex = reusable ?: ephemeral!!
                val paint = threadPaint.get()
                if (paint.isClosed) return false
                tex.useShader(
                    fx = fx,
                    sx = sx,
                    sy = sy,
                    sw = sw,
                    sh = sh,
                    tapRadius = tapRadius,
                    strength = strength,
                    useMipmap = useMipmap,
                ) { outShader ->
                    paint.shader = outShader
                    paint.colorFilter = colorFilter?.asSkiaColorFilter()
                    canvas.save()
                    try {
                        canvas.translate(dstX.toFloat(), dstY.toFloat())
                        canvas.scale(dstW.toFloat() / sw.toFloat(), dstH.toFloat() / sh.toFloat())
                        canvas.drawRect(
                            Rect.makeXYWH(0f, 0f, sw.toFloat(), sh.toFloat()),
                            paint,
                        )
                    } finally {
                        canvas.restore()
                        paint.shader = null
                        paint.colorFilter = null
                    }
                }
            } finally {
                ephemeral?.close()
            }
            true
        }.getOrDefault(false)
    }

    fun drawFiltered(
        scope: DrawScope,
        image: ImageBitmap,
        sx: Int,
        sy: Int,
        sw: Int,
        sh: Int,
        dstX: Int,
        dstY: Int,
        dstW: Int,
        dstH: Int,
        tapRadius: Float,
        colorFilter: ColorFilter?,
        cachedTexture: AntiMoireTexture? = null,
        strength: Float = 1f,
        renderScale: Float = minOf(dstW.toFloat() / sw.toFloat(), dstH.toFloat() / sh.toFloat()),
    ): Boolean {
        var drew = false
        scope.drawIntoCanvas { canvas ->
            drew = renderToSkiaCanvas(
                canvas = canvas.skiaCanvas,
                image = image,
                sx = sx,
                sy = sy,
                sw = sw,
                sh = sh,
                dstX = dstX,
                dstY = dstY,
                dstW = dstW,
                dstH = dstH,
                tapRadius = tapRadius,
                colorFilter = colorFilter,
                cachedTexture = cachedTexture,
                strength = strength,
                renderScale = renderScale,
            )
        }
        return drew
    }
}
