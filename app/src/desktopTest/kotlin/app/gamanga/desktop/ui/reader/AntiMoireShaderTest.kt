package app.gamanga.desktop.ui.reader

import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Surface
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AntiMoireShaderTest {

    @Test
    fun `shouldApplyAntiMoire triggers only when enabled without upscale and below scale threshold`() {
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.50f))
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.85f))
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.91f))

        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0.92f))
        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 1.00f))
        assertFalse(shouldApplyAntiMoire(enabled = false, upscaleActive = false, renderScale = 0.50f))
        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = true, renderScale = 0.50f))
        assertTrue(shouldApplyAntiMoire(enabled = true, upscaleActive = true, renderScale = 0.50f, forceWithUpscale = true))
        assertFalse(shouldApplyAntiMoire(enabled = false, upscaleActive = true, renderScale = 0.50f, forceWithUpscale = true))
        assertFalse(shouldApplyAntiMoire(enabled = true, upscaleActive = false, renderScale = 0f))
    }

    @Test
    fun `computeAntiMoireTapRadiusPx scales inversely within safe bounds`() {
        assertEquals(0f, computeAntiMoireTapRadiusPx(0.92f))
        assertEquals(0f, computeAntiMoireTapRadiusPx(1.20f))

        val r85 = computeAntiMoireTapRadiusPx(0.85f)
        val r50 = computeAntiMoireTapRadiusPx(0.50f)
        val r25 = computeAntiMoireTapRadiusPx(0.25f)
        assertTrue(r85 in 0.65f..0.95f)
        assertTrue(r50 > r85)
        assertTrue(r25 > r50)
        assertTrue(r25 <= 2.8f)

        val u50 = computeAntiMoireTapRadiusPx(0.50f, upscaleActive = true)
        val u20 = computeAntiMoireTapRadiusPx(0.20f, upscaleActive = true)
        assertTrue(u50 > r50, "2x upscale tap radius must widen for doubled dot period")
        assertTrue(u20 > u50 && u20 <= 4.4f)
        assertEquals(0f, computeAntiMoireTapRadiusPx(0.92f, upscaleActive = true))
    }

    @Test
    fun `computeAntiMoireBlendStrength ramps smoothly across threshold without popping`() {
        assertEquals(1f, computeAntiMoireBlendStrength(0.40f))
        assertEquals(1f, computeAntiMoireBlendStrength(0.80f))
        val mid = computeAntiMoireBlendStrength(0.86f)
        assertTrue(mid in 0.45f..0.55f, "Expected smooth midpoint around 0.5, got $mid")
        assertTrue(computeAntiMoireBlendStrength(0.89f) in 0.05f..0.35f)
        assertEquals(0f, computeAntiMoireBlendStrength(0.92f))
        assertEquals(0f, computeAntiMoireBlendStrength(1.00f))
        assertEquals(0f, computeAntiMoireBlendStrength(0f))
        assertEquals(0f, computeAntiMoireBlendStrength(Float.NaN))
        assertEquals(0f, computeAntiMoireBlendStrength(Float.POSITIVE_INFINITY))
        assertEquals(0f, computeAntiMoireBlendStrength(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun `renderToSkiaCanvas suppresses screentone moire while keeping crisp ink edge and color intact`() {
        val srcW = 256
        val srcH = 256
        val dstW = 64
        val dstH = 64
        val composeImg = Bitmap().apply {
            allocPixels(ImageInfo(srcW, srcH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
        }.use { srcBitmap ->
            val bytes = ByteArray(srcW * srcH * 4)
            for (y in 0 until srcH) {
                for (x in 0 until srcW) {
                    val idx = (y * srcW + x) * 4
                    val (r, g, b) = when {
                        // 左上：高对比黑白网点（模拟 2× 超分后的 4px 周期斜网点）
                        x < 128 && y < 128 -> {
                            val dot = ((x / 2 + y / 2) % 2 == 0)
                            val v = if (dot) 245 else 20
                            Triple(v, v, v)
                        }
                        // 右上：锐利黑白垂直线稿边界
                        x >= 128 && y < 128 -> {
                            val v = if (x < 192) 250 else 10
                            Triple(v, v, v)
                        }
                        // 下半区：彩色照片高饱和度织物（应直通原图不发灰）
                        else -> Triple(240, 200, 60)
                    }
                    bytes[idx] = b.toByte()
                    bytes[idx + 1] = g.toByte()
                    bytes[idx + 2] = r.toByte()
                    bytes[idx + 3] = 255.toByte()
                }
            }
            srcBitmap.installPixels(bytes)
            org.jetbrains.skia.Image.makeFromBitmap(srcBitmap).use { it.toComposeImageBitmap() }
        }

        val dstSurface = Surface.makeRasterN32Premul(dstW, dstH)
        try {
            val tapRadius = computeAntiMoireTapRadiusPx(dstW.toFloat() / srcW.toFloat())
            val ok = AntiMoireShader.renderToSkiaCanvas(
                canvas = dstSurface.canvas,
                image = composeImg,
                sx = 0,
                sy = 0,
                sw = srcW,
                sh = srcH,
                dstX = 0,
                dstY = 0,
                dstW = dstW,
                dstH = dstH,
                tapRadius = tapRadius,
                colorFilter = null,
            )
            assertTrue(ok, "AntiMoireShader SKSL must compile and render on raster surface")

            val outBmp = Bitmap().apply {
                allocPixels(ImageInfo(dstW, dstH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
            }
            try {
                assertTrue(dstSurface.readPixels(outBmp, 0, 0))
                val outBytes = outBmp.readPixels()!!
                fun pixelRgb(px: Int, py: Int): Triple<Int, Int, Int> {
                    val i = (py * dstW + px) * 4
                    return Triple(
                        outBytes[i + 2].toInt() and 0xFF,
                        outBytes[i + 1].toInt() and 0xFF,
                        outBytes[i].toInt() and 0xFF,
                    )
                }

                // 1) 网点区（中心子块 6..26）应平滑成均匀中灰，波动极小
                var minTone = 255
                var maxTone = 0
                for (py in 6..26) {
                    for (px in 6..26) {
                        val (r, _, _) = pixelRgb(px, py)
                        if (r < minTone) minTone = r
                        if (r > maxTone) maxTone = r
                    }
                }
                assertTrue(
                    maxTone - minTone <= 24,
                    "Screentone region should be smooth after anti-moire, got range=${maxTone - minTone}",
                )

                // 2) 黑白线稿边界两侧（x=45 白 vs x=51 黑）仍保持极高对比度
                val (whiteR, _, _) = pixelRgb(45, 16)
                val (blackR, _, _) = pixelRgb(51, 16)
                assertTrue(
                    whiteR - blackR >= 220,
                    "Crisp ink edge contrast must remain intact, got white=$whiteR black=$blackR",
                )

                // 3) 彩色织物区色度完全保留
                val (cr, cg, cb) = pixelRgb(32, 48)
                assertTrue(abs(cr - 240) <= 6 && abs(cg - 200) <= 6 && abs(cb - 60) <= 6, "Color region must stay intact")
            } finally {
                outBmp.close()
            }
        } finally {
            dstSurface.close()
        }
    }

    @Test
    fun `detectMonochromeImage distinguishes monochrome manga from full-color webtoon`() {
        val graySurface = Surface.makeRasterN32Premul(64, 64)
        val colorSurface = Surface.makeRasterN32Premul(64, 64)
        try {
            graySurface.canvas.clear(0xFF909090.toInt())
            colorSurface.canvas.clear(0xFFE86A33.toInt())
            val grayBmp = graySurface.makeImageSnapshot().use { it.toComposeImageBitmap() }
            val colorBmp = colorSurface.makeImageSnapshot().use { it.toComposeImageBitmap() }
            assertTrue(detectMonochromeImage(grayBmp))
            assertFalse(detectMonochromeImage(colorBmp))
            assertTrue(detectMonochromeTiles(listOf(grayBmp, grayBmp)))
            assertFalse(detectMonochromeTiles(listOf(grayBmp, colorBmp)))
        } finally {
            graySurface.close()
            colorSurface.close()
        }
    }

    @Test
    fun `high contrast upscaled checkerboard screentone is strongly flattened while ink stroke stays sharp`() {
        val srcW = 256
        val srcH = 128
        val dstW = 64
        val dstH = 32
        val composeImg = Bitmap().apply {
            allocPixels(ImageInfo(srcW, srcH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
        }.use { srcBitmap ->
            val bytes = ByteArray(srcW * srcH * 4)
            for (y in 0 until srcH) {
                for (x in 0 until srcW) {
                    val idx = (y * srcW + x) * 4
                    val v = if (x < 128) {
                        // 高对比黑白交替网点（localRange ≈ 0.88，模拟 2× 超分锐化后的强网点）
                        if (((x / 2) + (y / 2)) % 2 == 0) 240 else 16
                    } else {
                        // 锐利垂直墨线笔画
                        if (x in 188..198) 12 else 248
                    }
                    bytes[idx] = v.toByte()
                    bytes[idx + 1] = v.toByte()
                    bytes[idx + 2] = v.toByte()
                    bytes[idx + 3] = 255.toByte()
                }
            }
            srcBitmap.installPixels(bytes)
            org.jetbrains.skia.Image.makeFromBitmap(srcBitmap).use { it.toComposeImageBitmap() }
        }

        val dstSurface = Surface.makeRasterN32Premul(dstW, dstH)
        try {
            val tapRadius = computeAntiMoireTapRadiusPx(dstW.toFloat() / srcW.toFloat(), upscaleActive = true)
            assertTrue(
                AntiMoireShader.renderToSkiaCanvas(
                    canvas = dstSurface.canvas,
                    image = composeImg,
                    sx = 0,
                    sy = 0,
                    sw = srcW,
                    sh = srcH,
                    dstX = 0,
                    dstY = 0,
                    dstW = dstW,
                    dstH = dstH,
                    tapRadius = tapRadius,
                    colorFilter = null,
                ),
            )
            val outBmp = Bitmap().apply {
                allocPixels(ImageInfo(dstW, dstH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
            }
            try {
                assertTrue(dstSurface.readPixels(outBmp, 0, 0))
                val outBytes = outBmp.readPixels()!!
                fun lumaAt(px: Int, py: Int): Int = outBytes[(py * dstW + px) * 4 + 2].toInt() and 0xFF

                val toneSamples = buildList {
                    for (py in 6..25) for (px in 6..25) add(lumaAt(px, py))
                }
                val toneRange = toneSamples.max() - toneSamples.min()
                assertTrue(toneRange <= 28, "Upscaled high-contrast screentone must be flattened, got range=$toneRange")

                val whitePaper = lumaAt(42, 16)
                val blackStroke = lumaAt(48, 16)
                assertTrue(
                    whitePaper - blackStroke >= 180,
                    "Vertical ink stroke must stay sharp, got white=$whitePaper black=$blackStroke",
                )
            } finally {
                outBmp.close()
            }
        } finally {
            dstSurface.close()
        }
    }

    @Test
    fun `daily 0_82x downscale flattens halftone screentone while keeping thin black text stroke crisp`() {
        val srcW = 200
        val srcH = 100
        val dstW = 164
        val dstH = 82
        val composeImg = Bitmap().apply {
            allocPixels(ImageInfo(srcW, srcH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
        }.use { srcBitmap ->
            val bytes = ByteArray(srcW * srcH * 4)
            for (y in 0 until srcH) {
                for (x in 0 until srcW) {
                    val idx = (y * srcW + x) * 4
                    val v = if (x < 100) {
                        if ((x + y) % 2 == 0) 235 else 40
                    } else {
                        // 白底 2px 细黑字竖笔画
                        if (x in 150..151) 10 else 250
                    }
                    bytes[idx] = v.toByte()
                    bytes[idx + 1] = v.toByte()
                    bytes[idx + 2] = v.toByte()
                    bytes[idx + 3] = 255.toByte()
                }
            }
            srcBitmap.installPixels(bytes)
            org.jetbrains.skia.Image.makeFromBitmap(srcBitmap).use { it.toComposeImageBitmap() }
        }

        val dstSurface = Surface.makeRasterN32Premul(dstW, dstH)
        try {
            val scale = dstW.toFloat() / srcW.toFloat()
            val tapRadius = computeAntiMoireTapRadiusPx(scale)
            assertTrue(
                AntiMoireShader.renderToSkiaCanvas(
                    canvas = dstSurface.canvas,
                    image = composeImg,
                    sx = 0,
                    sy = 0,
                    sw = srcW,
                    sh = srcH,
                    dstX = 0,
                    dstY = 0,
                    dstW = dstW,
                    dstH = dstH,
                    tapRadius = tapRadius,
                    strength = computeAntiMoireBlendStrength(scale),
                    colorFilter = null,
                ),
            )
            val outBmp = Bitmap().apply {
                allocPixels(ImageInfo(dstW, dstH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
            }
            try {
                assertTrue(dstSurface.readPixels(outBmp, 0, 0))
                val outBytes = outBmp.readPixels()!!
                fun lumaAt(px: Int, py: Int): Int = outBytes[(py * dstW + px) * 4 + 2].toInt() and 0xFF

                val toneSamples = buildList {
                    for (py in 16..64) for (px in 16..64) add(lumaAt(px, py))
                }
                val toneRange = toneSamples.max() - toneSamples.min()
                // 原始交替网点极差 195；在 0.82× 淡出区间（strength≈0.92）下仍须大幅压降 60%+。
                assertTrue(toneRange <= 75, "0.82x halftone screentone must be suppressed, got range=$toneRange")

                var minStroke = 255
                for (px in 120..128) minStroke = minOf(minStroke, lumaAt(px, 40))
                val paper = lumaAt(110, 40)
                assertTrue(paper - minStroke >= 190, "Thin black stroke on white must stay sharp, paper=$paper minStroke=$minStroke")
            } finally {
                outBmp.close()
            }
        } finally {
            dstSurface.close()
        }
    }

    @Test
    fun `sparse light gray and inverse halftone screentones are smoothed instead of sharpened`() {
        val srcW = 200
        val srcH = 100
        val dstW = 140
        val dstH = 70
        val composeImg = Bitmap().apply {
            allocPixels(ImageInfo(srcW, srcH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
        }.use { srcBitmap ->
            val bytes = ByteArray(srcW * srcH * 4)
            for (y in 0 until srcH) {
                for (x in 0 until srcW) {
                    val idx = (y * srcW + x) * 4
                    val dot = (x % 3 == 0 && y % 3 == 0)
                    val v = if (x < 100) {
                        // 白底稀疏黑点（~11% 灰阶网点）
                        if (dot) 20 else 250
                    } else {
                        // 黑底稀疏白点（~89% 反白网点）
                        if (dot) 245 else 15
                    }
                    bytes[idx] = v.toByte()
                    bytes[idx + 1] = v.toByte()
                    bytes[idx + 2] = v.toByte()
                    bytes[idx + 3] = 255.toByte()
                }
            }
            srcBitmap.installPixels(bytes)
            org.jetbrains.skia.Image.makeFromBitmap(srcBitmap).use { it.toComposeImageBitmap() }
        }

        val dstSurface = Surface.makeRasterN32Premul(dstW, dstH)
        try {
            val scale = dstW.toFloat() / srcW.toFloat()
            val tapRadius = computeAntiMoireTapRadiusPx(scale, upscaleActive = true)
            assertTrue(
                AntiMoireShader.renderToSkiaCanvas(
                    canvas = dstSurface.canvas,
                    image = composeImg,
                    sx = 0,
                    sy = 0,
                    sw = srcW,
                    sh = srcH,
                    dstX = 0,
                    dstY = 0,
                    dstW = dstW,
                    dstH = dstH,
                    tapRadius = tapRadius,
                    strength = computeAntiMoireBlendStrength(scale),
                    colorFilter = null,
                ),
            )
            val outBmp = Bitmap().apply {
                allocPixels(ImageInfo(dstW, dstH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
            }
            try {
                assertTrue(dstSurface.readPixels(outBmp, 0, 0))
                val outBytes = outBmp.readPixels()!!
                fun lumaAt(px: Int, py: Int): Int = outBytes[(py * dstW + px) * 4 + 2].toInt() and 0xFF
                val lightRange = buildList { for (py in 14..56) for (px in 14..56) add(lumaAt(px, py)) }.let { it.max() - it.min() }
                val darkRange = buildList { for (py in 14..56) for (px in 84..126) add(lumaAt(px, py)) }.let { it.max() - it.min() }
                assertTrue(lightRange < 150, "Sparse light screentone must be smoothed, not sharpened: range=$lightRange")
                assertTrue(darkRange < 150, "Sparse inverse screentone must be smoothed, not sharpened: range=$darkRange")
            } finally {
                outBmp.close()
            }
        } finally {
            dstSurface.close()
        }
    }

    @Test
    fun `high contrast upscaled screentone with purple green chroma noise is neutralized without shimmering`() {
        val srcW = 256
        val srcH = 256
        val dstW = 64
        val dstH = 64
        val composeImg = Bitmap().apply {
            allocPixels(ImageInfo(srcW, srcH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
        }.use { srcBitmap ->
            val bytes = ByteArray(srcW * srcH * 4)
            for (y in 0 until srcH) {
                for (x in 0 until srcW) {
                    val idx = (y * srcW + x) * 4
                    val (r, g, b) = if (y < 160) {
                        // 高对比 4px 周期黑白网点叠加 ±18/255 洋红/绿交替彩噪（模拟超分/JPEG 色噪）
                        val base = if (((x / 2) + (y / 2)) % 2 == 0) 225 else 35
                        val noise = if ((x + y) % 2 == 0) 18 else -18
                        Triple(
                            (base + noise).coerceIn(0, 255),
                            (base - noise).coerceIn(0, 255),
                            (base + noise).coerceIn(0, 255),
                        )
                    } else {
                        Triple(240, 200, 60)
                    }
                    bytes[idx] = b.toByte()
                    bytes[idx + 1] = g.toByte()
                    bytes[idx + 2] = r.toByte()
                    bytes[idx + 3] = 255.toByte()
                }
            }
            srcBitmap.installPixels(bytes)
            org.jetbrains.skia.Image.makeFromBitmap(srcBitmap).use { it.toComposeImageBitmap() }
        }

        val dstSurface = Surface.makeRasterN32Premul(dstW, dstH)
        try {
            val scale = dstW.toFloat() / srcW.toFloat()
            val tapRadius = computeAntiMoireTapRadiusPx(scale, upscaleActive = true)
            for (shift in intArrayOf(0, 1)) {
                dstSurface.canvas.clear(0xFFFFFFFF.toInt())
                assertTrue(
                    AntiMoireShader.renderToSkiaCanvas(
                        canvas = dstSurface.canvas,
                        image = composeImg,
                        sx = shift,
                        sy = shift,
                        sw = srcW - 2,
                        sh = srcH - 2,
                        dstX = 0,
                        dstY = 0,
                        dstW = dstW,
                        dstH = dstH,
                        tapRadius = tapRadius,
                        strength = computeAntiMoireBlendStrength(scale),
                        colorFilter = null,
                        renderScale = scale,
                    ),
                )
                val outBmp = Bitmap().apply {
                    allocPixels(ImageInfo(dstW, dstH, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
                }
                try {
                    assertTrue(dstSurface.readPixels(outBmp, 0, 0))
                    val outBytes = outBmp.readPixels()!!
                    fun rgbAt(px: Int, py: Int): Triple<Int, Int, Int> {
                        val i = (py * dstW + px) * 4
                        return Triple(
                            outBytes[i + 2].toInt() and 0xFF,
                            outBytes[i + 1].toInt() and 0xFF,
                            outBytes[i].toInt() and 0xFF,
                        )
                    }
                    var maxChroma = 0
                    var minLuma = 255
                    var maxLuma = 0
                    for (py in 8..32) {
                        for (px in 8..56) {
                            val (r, g, b) = rgbAt(px, py)
                            maxChroma = maxOf(maxChroma, maxOf(r, maxOf(g, b)) - minOf(r, minOf(g, b)))
                            minLuma = minOf(minLuma, r)
                            maxLuma = maxOf(maxLuma, r)
                        }
                    }
                    assertTrue(maxChroma <= 4, "紫绿彩噪网点应被完全中和，shift=$shift maxChroma=$maxChroma")
                    assertTrue(maxLuma - minLuma <= 24, "深缩比网点亮度波动应平滑受控，shift=$shift range=${maxLuma - minLuma}")

                    val (cr, cg, cb) = rgbAt(32, 52)
                    assertTrue(abs(cr - 240) <= 6 && abs(cg - 200) <= 6 && abs(cb - 60) <= 6, "高饱和彩画色度应准确保留，got=($cr,$cg,$cb)")
                } finally {
                    outBmp.close()
                }
            }
        } finally {
            dstSurface.close()
        }
    }
}
