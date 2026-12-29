package app.gamanga.desktop.ui

import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.layout.ContentScale
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.ui.reader.ReaderWindows
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.awt.Frame
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImageMemoryAndReaderWindowTest {

    private fun samplePng(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(image, "png", out)
            out.toByteArray()
        }
    }

    private fun dummyTarget(id: String) = ReaderTarget(
        type = SourceId.KOMGA,
        sourceMangaId = id,
        title = "测试漫画-$id",
        chapters = listOf(SourceChapter(id = "ch-1", name = "第 1 话", index = 0)),
        startIndex = 0,
    )

    @Test
    fun `cover requests downscale into cover pool while reader keeps original resolution`(): Unit = runBlocking {
        ImageCache.clearAllForTest()
        val png = samplePng(1200, 1600)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/img") { e ->
            e.sendResponseHeaders(200, png.size.toLong())
            e.responseBody.use { it.write(png) }
            e.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/img"
            val cover = ImageCache.load(url, maxSide = ImageCache.COVER_MAX_SIDE)
            val page = ImageCache.load(url)

            assertNotNull(cover)
            assertNotNull(page)
            assertEquals(384, cover.width)
            assertEquals(512, cover.height)
            assertEquals(1200, page.width)
            assertEquals(1600, page.height)
            assertTrue(
                page.asSkiaBitmap().isImmutable,
                "解码后的阅读器位图必须设为 immutable 以支持 Skia 零拷贝纹理共享",
            )
            assertTrue(ImageCache.coverCachedBytesForTest() > 0)
            assertTrue(ImageCache.pageCachedBytesForTest() > 0)

            ImageCache.trimPagesForIdle()
            assertEquals(0L, ImageCache.pageCachedBytesForTest(), "空闲收缩应清空阅读器原图池")
            assertNull(ImageCache.peek(url), "原图池清空后阅读器图应未命中")
            assertNotNull(
                ImageCache.peek(url, maxSide = ImageCache.COVER_MAX_SIDE),
                "空闲收缩必须保留书架封面池",
            )
        } finally {
            server.stop(0)
            ImageCache.clearAllForTest()
        }
    }

    @Test
    fun `closing last reader window trims page cache while keeping covers`(): Unit = runBlocking {
        ImageCache.clearAllForTest()
        ReaderWindows.closeAll()
        val png = samplePng(800, 1200)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/p") { e ->
            e.sendResponseHeaders(200, png.size.toLong())
            e.responseBody.use { it.write(png) }
            e.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/p"
            assertNotNull(ImageCache.load(url, maxSide = ImageCache.COVER_MAX_SIDE))
            assertNotNull(ImageCache.load(url))

            var returnedCount = 0
            var allClosedCount = 0
            ReaderWindows.onAllClosed = { allClosedCount++ }
            val id1 = ReaderWindows.launch(
                target = dummyTarget("a"),
                onReturnToShelf = { returnedCount++ },
            ) { _, _ -> }
            val id2 = ReaderWindows.launch(
                target = dummyTarget("b"),
                onReturnToShelf = { returnedCount++ },
            ) { _, _ -> }

            ReaderWindows.open.first { it.id == id1 }.onReturnToShelf()
            assertEquals(1, returnedCount)

            ReaderWindows.close(id1)
            assertEquals(0, allClosedCount, "仍有其它阅读器打开时不应触发 onAllClosed")
            assertTrue(
                ImageCache.pageCachedBytesForTest() > 0,
                "仍有其它阅读器窗口打开时不应清空阅读器原图池",
            )

            ReaderWindows.close(id2)
            assertEquals(1, allClosedCount, "最后一个阅读器关闭时应触发 onAllClosed")
            assertEquals(0L, ImageCache.pageCachedBytesForTest(), "最后一个阅读器关闭时应清空阅读器原图池")
            assertNotNull(
                ImageCache.peek(url, maxSide = ImageCache.COVER_MAX_SIDE),
                "关闭阅读器后应保留封面缓存",
            )
        } finally {
            ReaderWindows.onAllClosed = null
            ReaderWindows.closeAll()
            server.stop(0)
            ImageCache.clearAllForTest()
        }
    }

    @Test
    fun `activateWindow handles null and clears iconified state on frame`() {
        ReaderWindows.activateWindow(null)
        if (java.awt.GraphicsEnvironment.isHeadless()) return

        val frame = Frame("activate-window-test")
        try {
            frame.setSize(160, 120)
            frame.extendedState = Frame.ICONIFIED
            ReaderWindows.activateWindow(frame)
            SwingUtilities.invokeAndWait {}
            assertEquals(
                0,
                frame.extendedState and Frame.ICONIFIED,
                "activateWindow 应解除主窗口最小化状态",
            )
            assertTrue(frame.isVisible, "activateWindow 应保证主窗口可见")
        } finally {
            SwingUtilities.invokeAndWait { frame.dispose() }
        }
    }

    @Test
    fun `adaptive reader sampling keeps sharp catmull rom across motion and trilinear mipmap when shrunk`() {
        val catmullRom = org.jetbrains.skia.SamplingMode.CATMULL_ROM
        val linear = org.jetbrains.skia.SamplingMode.LINEAR
        val defaultMode = org.jetbrains.skia.SamplingMode.DEFAULT
        val trilinearMipmap = org.jetbrains.skia.FilterMipmap(
            org.jetbrains.skia.FilterMode.LINEAR,
            org.jetbrains.skia.MipmapMode.LINEAR,
        )

        // 1:1 原像素直出，常规缩小/放大走 Catmull-Rom，深度缩小走三线性 Mipmap；交互期不降画质
        assertEquals(defaultMode, resolveReaderSamplingMode(1.00f, isInteracting = false, filterQuality = FilterQuality.High))
        assertEquals(catmullRom, resolveReaderSamplingMode(0.75f, isInteracting = false, filterQuality = FilterQuality.High))
        assertEquals(catmullRom, resolveReaderSamplingMode(1.80f, isInteracting = false, filterQuality = FilterQuality.High))
        assertEquals(trilinearMipmap, resolveReaderSamplingMode(0.40f, isInteracting = false, filterQuality = FilterQuality.High))
        assertEquals(linear, resolveReaderSamplingMode(0.80f, isInteracting = false, filterQuality = FilterQuality.Low))
        assertEquals(defaultMode, resolveReaderSamplingMode(0.80f, isInteracting = false, filterQuality = FilterQuality.None))

        assertEquals(catmullRom, resolveReaderSamplingMode(0.80f, isInteracting = true, filterQuality = FilterQuality.High))
        assertEquals(trilinearMipmap, resolveReaderSamplingMode(0.40f, isInteracting = true, filterQuality = FilterQuality.High))

        val geom1x = computeCropRenderGeometry(
            imageWidth = 2000,
            imageHeight = 2800,
            crop = CropRect.FULL,
            contentScale = ContentScale.Fit,
            rotationDegrees = 0,
            antiMoire = true,
            cw = 750f,
            ch = 1050f,
            scaleMultiplier = 1f,
        )
        assertNotNull(geom1x)
        assertEquals(750, geom1x.dstW)
        assertEquals(1050, geom1x.dstH)
        assertEquals(750, geom1x.physW)
        assertEquals(1050, geom1x.physH)
        assertTrue(geom1x.tapRadius > 0f, "1.0x 缩小态应启用抗摩尔纹")
        assertEquals(
            1f,
            app.gamanga.desktop.ui.reader.computeAntiMoireBlendStrength(geom1x.renderScale),
            "深度缩小态抗摩尔纹应满强度平滑介入",
        )

        val geom15x = computeCropRenderGeometry(
            imageWidth = 2000,
            imageHeight = 2800,
            crop = CropRect.FULL,
            contentScale = ContentScale.Fit,
            rotationDegrees = 0,
            antiMoire = true,
            cw = 750f,
            ch = 1050f,
            scaleMultiplier = 2.28f,
        )
        assertNotNull(geom15x)
        assertEquals(750, geom15x.dstW)
        assertEquals(1710, geom15x.physW)
        assertEquals(2394, geom15x.physH)
        val midStrength = app.gamanga.desktop.ui.reader.computeAntiMoireBlendStrength(geom15x.renderScale)
        assertTrue(midStrength in 0.1f..0.9f, "接近 0.92 阈值区间应平滑淡出，无清晰度跳变，got=$midStrength")

        val geom3x = computeCropRenderGeometry(
            imageWidth = 2000,
            imageHeight = 2800,
            crop = CropRect.FULL,
            contentScale = ContentScale.Fit,
            rotationDegrees = 0,
            antiMoire = true,
            cw = 750f,
            ch = 1050f,
            scaleMultiplier = 3f,
        )
        assertNotNull(geom3x)
        assertEquals(2250, geom3x.physW)
        assertEquals(3150, geom3x.physH)
        assertEquals(0f, geom3x.tapRadius, "放大超过原图 75% 阈值后应自动关闭抗摩尔纹低通并直采原图")
        assertEquals(0f, app.gamanga.desktop.ui.reader.computeAntiMoireBlendStrength(geom3x.renderScale))
    }

    @Test
    fun `bidirectional prefetch order interleaves immediate neighbors above and below viewport`() {
        val order = app.gamanga.desktop.ui.reader.buildBidirectionalPrefetchOrder(
            firstVisible = 5,
            lastVisible = 7,
            totalPages = 15,
            aheadCount = 4,
            backCount = 2,
        )
        assertEquals(listOf(8, 4, 9, 3, 10, 11), order)
        assertEquals(
            emptyList(),
            app.gamanga.desktop.ui.reader.buildBidirectionalPrefetchOrder(5, 3, 10, 4, 2),
        )
    }

    @Test
    fun `pinned page urls survive two-pass pool eviction over cold pages`() {
        val sampleBmp = ImageCache.decodePayloadFromRawRgba(
            rgbaBytes = ByteArray(100 * 100 * 4) { 255.toByte() },
            width = 100,
            height = 100,
            maxSide = 256,
            maxPixels = 100_000L,
            allowVerticalTiling = false,
        )
        val unitBytes = sampleBmp.totalBytes
        assertTrue(unitBytes > 0L)
        assertTrue(
            sampleBmp.primary.asSkiaBitmap().isImmutable,
            "decodePayloadFromRawRgba 输出也应设为 immutable",
        )
        val pool = ImageCache.Pool(budgetBytes = unitBytes * 3L)
        val pinnedUrl = "https://example.com/p1.jpg"
        pool.putLocked("$pinnedUrl|k", sampleBmp, pinnedUrls = setOf(pinnedUrl))
        pool.putLocked("https://example.com/p2.jpg|k", sampleBmp, pinnedUrls = setOf(pinnedUrl))
        pool.putLocked("https://example.com/p3.jpg|k", sampleBmp, pinnedUrls = setOf(pinnedUrl))
        // 写入第 4 张新页触发淘汰：应优先驱逐未 pinned 的 p2，保留 p1
        pool.putLocked("https://example.com/p4.jpg|k", sampleBmp, pinnedUrls = setOf(pinnedUrl))
        assertTrue("$pinnedUrl|k" in pool.entries, "pinned 可见页必须优先保留")
        assertTrue("https://example.com/p2.jpg|k" !in pool.entries, "最旧的非 pinned 冷页应被优先淘汰")
        assertEquals(unitBytes * 3L, pool.cachedBytes)
        // 当全部条目都被 pinned 时，二轮淘汰仍必须放行避免突破预算
        val allPinned = setOf(pinnedUrl, "https://example.com/p3.jpg", "https://example.com/p4.jpg")
        pool.putLocked("https://example.com/p5.jpg|k", sampleBmp, pinnedUrls = allPinned)
        assertEquals(unitBytes * 3L, pool.cachedBytes, "全 pinned 溢出时二轮淘汰必须保证不超过池预算")
        assertTrue("https://example.com/p5.jpg|k" in pool.entries)
    }

    @Test
    fun `deriveMediaCacheIdentity hex table and empty header cache stay byte-exact`() {
        val url = "https://example.com/page_1.jpg"
        val id1 = app.gamanga.desktop.data.PageDiskCache.deriveMediaCacheIdentity(url, emptyMap(), generation = 7L, configFingerprint = "fpA")
        val id2 = app.gamanga.desktop.data.PageDiskCache.deriveMediaCacheIdentity(url, emptyMap(), generation = 7L, configFingerprint = "fpA")
        val id3 = app.gamanga.desktop.data.PageDiskCache.deriveMediaCacheIdentity(url, emptyMap(), generation = 8L, configFingerprint = "fpA")
        val id4 = app.gamanga.desktop.data.PageDiskCache.deriveMediaCacheIdentity(url, mapOf("Referer" to "https://ref.example"), generation = 7L, configFingerprint = "fpA")
        assertEquals(24, id1.scopeDigest.length)
        assertTrue(id1.scopeDigest.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(id1.scopeDigest, id2.scopeDigest)
        assertTrue(id1.scopeDigest != id3.scopeDigest)
        assertTrue(id1.scopeDigest != id4.scopeDigest)
    }
}
