package app.gamanga.desktop.ui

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
}
