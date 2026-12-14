package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class CoverCacheTest {

    private lateinit var tempDir: Path
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("gamanga-cover-cache-test-")
        cacheDir = tempDir.resolve("covers").toFile().apply { mkdirs() }
        CoverCache.overrideDirForTest = cacheDir
    }

    @After
    fun tearDown() {
        CoverCache.overrideDirForTest = null
        tempDir.toFile().deleteRecursively()
    }

    private fun pngBytes(w: Int, h: Int): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(0x33, 0x66, 0x99)
        g.fillRect(0, 0, w, h)
        g.dispose()
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(img, "png", out)
            out.toByteArray()
        }
    }

    @Test
    fun `cbz archive cover is cached to local SSD thumbnail and survives without re-reading archive`() = runBlocking {
        val cbz = tempDir.resolve("vol01.cbz")
        ZipOutputStream(Files.newOutputStream(cbz)).use { zos ->
            zos.putNextEntry(ZipEntry("001.png"))
            zos.write(pngBytes(900, 1200))
            zos.closeEntry()
        }
        val cbzUri = LocalArchiveImageReader.buildUri(cbz, "001.png")
        assertNull("未缓存前 localUri 应返回 null", CoverCache.localUri(cbzUri))

        val resolved = CoverCache.resolve(cbzUri, SourceType.LOCAL)
        assertNotNull(resolved)
        assertTrue("resolve 后应返回缓存目录内的 file URI", resolved!!.startsWith("file:"))

        val cachedUri = CoverCache.localUri(cbzUri)
        assertEquals(resolved, cachedUri)

        val cachedFile = File(URI(cachedUri!!))
        assertTrue(cachedFile.isFile)
        assertTrue(cachedFile.toPath().toAbsolutePath().normalize().startsWith(cacheDir.toPath().toAbsolutePath().normalize()))

        // 确认超大封面已按 COVER_MAX_SIDE 缩放为紧凑缩略图
        val decoded = ImageCache.decodeSkiaImage(cachedFile.readBytes())
        decoded.use { img ->
            assertTrue("长边应 <= COVER_MAX_SIDE (${ImageCache.COVER_MAX_SIDE})，实际=${img.width}x${img.height}",
                maxOf(img.width, img.height) <= ImageCache.COVER_MAX_SIDE)
        }
    }

    @Test
    fun `invalidate and evictIfUnreferenced only remove derived cache files and never delete original file`() = runBlocking {
        val srcFile = tempDir.resolve("cover.png")
        Files.write(srcFile, pngBytes(240, 320))
        val fileUri = srcFile.toUri().toString()

        val resolved = CoverCache.resolve(fileUri, SourceType.LOCAL)
        assertNotNull(resolved)
        assertNotNull(CoverCache.localUri(fileUri))

        CoverCache.invalidate(fileUri)
        assertNull(CoverCache.localUri(fileUri))
        assertTrue("invalidate 绝不能删除原始本地文件", Files.isRegularFile(srcFile))

        // 重新缓存后测试 evictIfUnreferenced
        CoverCache.resolve(fileUri, SourceType.LOCAL)
        assertNotNull(CoverCache.localUri(fileUri))
        val removed = CoverCache.evictIfUnreferenced(listOf(fileUri), activeUrls = emptySet())
        assertEquals(1, removed)
        assertNull(CoverCache.localUri(fileUri))
        assertTrue("evictIfUnreferenced 绝不能删除原始本地文件", Files.isRegularFile(srcFile))
    }
}
