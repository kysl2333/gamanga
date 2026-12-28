package app.gamanga.desktop.ui.reader

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.asSkiaColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import org.jetbrains.skia.Canvas as SkiaCanvas
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Shader

internal const val ANTI_MOIRE_SCALE_THRESHOLD = 0.75f

internal fun shouldApplyAntiMoire(
    enabled: Boolean,
    upscaleActive: Boolean,
    renderScale: Float,
    forceWithUpscale: Boolean = false,
    softwareRender: Boolean = app.gamanga.desktop.core.RenderBackend.softwareRenderActive,
): Boolean = enabled && !softwareRender && (!upscaleActive || forceWithUpscale) && renderScale > 0f && renderScale < ANTI_MOIRE_SCALE_THRESHOLD

internal fun computeAntiMoireTapRadiusPx(renderScale: Float): Float {
    if (renderScale <= 0f || renderScale >= ANTI_MOIRE_SCALE_THRESHOLD) return 0f
    val inv = 1f / renderScale.coerceIn(0.15f, ANTI_MOIRE_SCALE_THRESHOLD)
    return (inv * 0.42f).coerceIn(0.45f, 2.2f)
}

/**
 * 复用单张 ImageBitmap 对应的 Skia Image 与纹理着色器，避免每帧重绘重复上传 GPU 纹理。
 */
internal class AntiMoireTexture private constructor(
    private val skiaImage: Image,
    internal val imageShader: Shader,
) : AutoCloseable {
    @Volatile
    private var closed = false

    val isClosed: Boolean get() = closed

    override fun close() {
        if (closed) return
        closed = true
        runCatching { imageShader.close() }
        runCatching { skiaImage.close() }
    }

    companion object {
        fun create(image: ImageBitmap): AntiMoireTexture? = runCatching {
            val skiaImg = Image.makeFromBitmap(image.asSkiaBitmap())
            val shader = try {
                skiaImg.makeShader(
                    FilterTileMode.CLAMP,
                    FilterTileMode.CLAMP,
                    SamplingMode.LINEAR,
                )
            } catch (t: Throwable) {
                runCatching { skiaImg.close() }
                throw t
            }
            AntiMoireTexture(skiaImg, shader)
        }.getOrNull()
    }
}

/**
 * 渲染期 GPU 保边网点抗摩尔纹着色器（9 抽头结构相干性保边预滤波 + 钳制文字锐度恢复）。
 *
 * CONSTRAINT: 仅在渲染绘制阶段按当前目标缩放比对原图纹理做保边预滤波，
 * 网点/半色调周期区域执行完整 9 抽头低通抑制摩尔纹，高相干文字笔画与线稿保留锐利边缘并做无光晕钳制锐化；
 * 绝不修改 ImageCache 内存位图或 AI 超分输入数据；不支持或编译失败时自动回退标准 drawImage。
 */
internal object AntiMoireShader {
    private const val SKSL = """
        uniform shader image;
        uniform float2 srcOffset;
        uniform float2 srcSize;
        uniform float2 dstOffset;
        uniform float2 dstSize;
        uniform float tapRadius;

        half luma(half4 c) {
            return dot(c.rgb, half3(0.299, 0.587, 0.114));
        }

        half4 main(float2 fragCoord) {
            float2 uv = (fragCoord - dstOffset) / dstSize;
            float2 p = srcOffset + uv * srcSize;
            float2 lo = srcOffset + 0.5;
            float2 hi = max(lo, srcOffset + srcSize - 0.5);
            half4 sc  = image.eval(clamp(p, lo, hi));
            half4 sn  = image.eval(clamp(p + float2(0.0, -tapRadius), lo, hi));
            half4 ss  = image.eval(clamp(p + float2(0.0,  tapRadius), lo, hi));
            half4 sw  = image.eval(clamp(p + float2(-tapRadius, 0.0), lo, hi));
            half4 se  = image.eval(clamp(p + float2( tapRadius, 0.0), lo, hi));
            half4 snw = image.eval(clamp(p + float2(-tapRadius, -tapRadius), lo, hi));
            half4 sne = image.eval(clamp(p + float2( tapRadius, -tapRadius), lo, hi));
            half4 ssw = image.eval(clamp(p + float2(-tapRadius,  tapRadius), lo, hi));
            half4 sse = image.eval(clamp(p + float2( tapRadius,  tapRadius), lo, hi));

            half4 blur = sc * 0.25 + (sn + ss + sw + se) * 0.125 + (snw + sne + ssw + sse) * 0.0625;

            half lc  = luma(sc);
            half ln  = luma(sn);
            half ls  = luma(ss);
            half lw  = luma(sw);
            half le  = luma(se);
            half lnw = luma(snw);
            half lne = luma(sne);
            half lsw = luma(ssw);
            half lse = luma(sse);

            half lMin = min(lc, min(min(min(ln, ls), min(lw, le)), min(min(lnw, lne), min(lsw, lse))));
            half lMax = max(lc, max(max(max(ln, ls), max(lw, le)), max(max(lnw, lne), max(lsw, lse))));
            half localRange = lMax - lMin;

            // Sobel 方向梯度：文字笔画与线稿方向一致（高相干），二维网点在对称邻域内正负抵消（低相干）
            half gx = (lne + 2.0 * le + lse) - (lnw + 2.0 * lw + lsw);
            half gy = (lsw + 2.0 * ls + lse) - (lnw + 2.0 * ln + lne);
            half grad = length(float2(gx, gy)) * 0.25;
            half varSum = (abs(lc - ln) + abs(lc - ls) + abs(lc - lw) + abs(lc - le)
                + abs(lc - lnw) + abs(lc - lne) + abs(lc - lsw) + abs(lc - lse)) * 0.25;
            half coherence = grad / (varSum + 0.001);

            half textEdge = smoothstep(0.32, 0.72, coherence) * smoothstep(0.28, 0.65, localRange);
            half4 base = mix(blur, sc, textEdge * 0.82);

            // 对高相干文字边缘施加轻度钳制非锐化掩模，防止发虚同时杜绝黑白光晕
            half4 minC = min(sc, min(min(sn, ss), min(sw, se)));
            half4 maxC = max(sc, max(max(sn, ss), max(sw, se)));
            half4 sharpened = clamp(base + (sc - blur) * (0.35 * textEdge), minC, maxC);
            return half4(sharpened.rgb, blur.a);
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
    ): Boolean {
        val fx = effect ?: return false
        if (sw <= 0 || sh <= 0 || dstW <= 0 || dstH <= 0 || tapRadius <= 0f) return false
        return runCatching {
            val reusable = cachedTexture?.takeIf { !it.isClosed }
            val ephemeral = if (reusable == null) AntiMoireTexture.create(image) ?: return false else null
            try {
                val tex = reusable ?: ephemeral!!
                RuntimeShaderBuilder(fx).use { builder ->
                    builder.uniform("srcOffset", sx.toFloat(), sy.toFloat())
                    builder.uniform("srcSize", sw.toFloat(), sh.toFloat())
                    builder.uniform("dstOffset", dstX.toFloat(), dstY.toFloat())
                    builder.uniform("dstSize", dstW.toFloat(), dstH.toFloat())
                    builder.uniform("tapRadius", tapRadius)
                    builder.child("image", tex.imageShader)
                    builder.makeShader().use { outShader ->
                        val paint = threadPaint.get()
                        if (paint.isClosed) return false
                        paint.shader = outShader
                        paint.colorFilter = colorFilter?.asSkiaColorFilter()
                        try {
                            canvas.drawRect(
                                Rect.makeXYWH(
                                    dstX.toFloat(),
                                    dstY.toFloat(),
                                    dstW.toFloat(),
                                    dstH.toFloat(),
                                ),
                                paint,
                            )
                        } finally {
                            paint.shader = null
                            paint.colorFilter = null
                        }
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
            )
        }
        return drew
    }
}
