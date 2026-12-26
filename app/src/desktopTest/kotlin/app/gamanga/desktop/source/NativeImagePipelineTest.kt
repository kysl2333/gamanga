package app.gamanga.desktop.source

import app.gamanga.desktop.model.DECODE_MAX_PIXELS
import app.gamanga.desktop.model.DECODE_MAX_SIDE
import app.gamanga.desktop.model.TILE_HEIGHT_PX
import app.gamanga.desktop.ui.ImageCache
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NativeImagePipelineTest {

    private fun makePng(w: Int, h: Int, colorAt: (Int, Int) -> Color): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until h) {
            for (x in 0 until w) {
                img.setRGB(x, y, colorAt(x, y).rgb)
            }
        }
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(img, "png", out)
            out.toByteArray()
        }
    }

    private fun makeJpeg(w: Int, h: Int, colorAt: (Int, Int) -> Color): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) {
            for (x in 0 until w) {
                img.setRGB(x, y, colorAt(x, y).rgb)
            }
        }
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(img, "jpg", out)
            out.toByteArray()
        }
    }

    @Test
    fun `native image pipeline ABI v5 probe compact tiles descramble work with zero buffer leaks`() {
        val lib = NativeArchiveBridge.ensureLoadedForTest()
        assertNotNull(lib, "本地检出应成功加载 gamanga_archive_core.dll")
        assertTrue(lib.abiVersion() >= 5, "期望 ABI >= 5，实际=${lib.abiVersion()}")
        assertTrue(lib.hasImagePipelineSymbols, "ABI v5 图像管线符号必须全部就绪")

        val beforeAllocs = NativeArchiveBridge.liveBufAllocsForTest()

        // 1) probe + passthrough cover
        val smallPng = makePng(120, 160) { _, _ -> Color(20, 120, 220, 255) }
        val probe = NativeArchiveBridge.probeImage(smallPng)
        assertNotNull(probe)
        assertEquals(120, probe.width)
        assertEquals(160, probe.height)
        assertEquals("png", probe.format)
        assertEquals(1, probe.orientation)
        assertTrue(
            NativeArchiveBridge.compactCoverImage(smallPng, maxSide = 512, quality = 85, passThroughMaxBytes = 96 * 1024)
                is NativeCoverCompactResult.Passthrough,
        )

        // 2) large cover compaction -> JPEG <= 512
        val bigPng = makePng(800, 1000) { _, _ -> Color(200, 80, 40, 255) }
        val compacted = NativeArchiveBridge.compactCoverImage(bigPng, maxSide = 512, quality = 85, passThroughMaxBytes = 96 * 1024)
        assertTrue(compacted is NativeCoverCompactResult.Encoded)
        assertTrue(maxOf(compacted.width, compacted.height) <= 512)
        assertTrue(compacted.jpegBytes.size >= 3 && compacted.jpegBytes[0] == 0xFF.toByte() && compacted.jpegBytes[1] == 0xD8.toByte())

        // 3) tall webtoon streaming tile decode (JPEG + PNG)
        val tallW = 160
        val tallH = 6500
        val bandColor: (Int, Int) -> Color = { _, y ->
            when (y / TILE_HEIGHT_PX) {
                0 -> Color(240, 20, 20)
                1 -> Color(20, 220, 20)
                2 -> Color(20, 40, 240)
                else -> Color(240, 220, 20)
            }
        }
        val tallJpeg = makeJpeg(tallW, tallH, bandColor)
        val tiled = NativeArchiveBridge.decodeImageTiles(
            bytes = tallJpeg,
            maxSide = DECODE_MAX_SIDE,
            maxPixels = DECODE_MAX_PIXELS,
            allowVerticalTiling = true,
        )
        assertNotNull(tiled)
        assertEquals(4, tiled.tiles.size)
        assertEquals(356, tiled.tiles[3].height)
        val callsBeforePayload = NativeArchiveBridge.imageTilesCallCountForTest.get()
        val payload = ImageCache.decodePayload(tallJpeg, maxSide = 2560, maxPixels = 6_400_000L, allowVerticalTiling = true)
        assertEquals(4, payload.tiles.size)
        assertEquals(callsBeforePayload + 1L, NativeArchiveBridge.imageTilesCallCountForTest.get(), "超长条漫必须走 Rust 流式切片")

        // Regular small page must stay zero-copy on Skia makeFromEncoded (0 Rust tile calls)
        val smallJpeg = makeJpeg(400, 600) { _, _ -> Color(100, 140, 180) }
        val callsBeforeSmall = NativeArchiveBridge.imageTilesCallCountForTest.get()
        val smallPayload = ImageCache.decodePayload(smallJpeg, maxSide = 2560, maxPixels = 6_400_000L, allowVerticalTiling = true)
        assertEquals(1, smallPayload.tiles.size)
        assertEquals(callsBeforeSmall, NativeArchiveBridge.imageTilesCallCountForTest.get(), "普通中/小单页必须直通 Skia 零 FFM 调用")

        // 4) single-step native descramble with 90° CW rotation
        val rectPng = makePng(2, 4) { x, y -> Color(x * 100, y * 50, 10, 255) }
        val descrambled = NativeArchiveBridge.descrambleImageToRgba(
            rectPng,
            """{"out_width":4,"out_height":2,"ops":[{"sx":0,"sy":0,"sw":2,"sh":4,"dx":0,"dy":0,"rot":1}]}""",
        )
        assertNotNull(descrambled)
        assertEquals(4, descrambled.width)
        assertEquals(2, descrambled.height)
        assertEquals(0, descrambled.rgbaBytes[0].toInt() and 0xFF)
        assertEquals(150, descrambled.rgbaBytes[1].toInt() and 0xFF)
        assertEquals(10, descrambled.rgbaBytes[2].toInt() and 0xFF)

        assertEquals(beforeAllocs, NativeArchiveBridge.liveBufAllocsForTest(), "所有原生缓冲必须零泄漏归零")
    }
}
