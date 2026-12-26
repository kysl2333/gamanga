package app.gamanga.desktop.ui

import app.gamanga.desktop.source.LocalArchiveContainer
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.source.MediaAccess
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalSeekThumbnailTest {
    private var tempDir: Path? = null

    @Before
    fun setUp() {
        ImageCache.clearAllForTest()
        tempDir = Files.createTempDirectory("gamanga-seek-thumb-")
    }

    @After
    fun tearDown() {
        ImageCache.clearAllForTest()
        tempDir?.toFile()?.deleteRecursively()
        tempDir = null
    }

    private fun createPngBytes(width: Int, height: Int): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color(0x33, 0x88, 0xCC)
            g.fillRect(0, 0, width, height)
        } finally {
            g.dispose()
        }
        return ByteArrayOutputStream().use { baos ->
            ImageIO.write(img, "png", baos)
            baos.toByteArray()
        }
    }

    private fun createJpegWithExifOrientation(orientation: Int): ByteArray {
        val img = BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB)
        val raw = ByteArrayOutputStream().use { baos ->
            ImageIO.write(img, "jpg", baos)
            baos.toByteArray()
        }
        // Build minimal APP1 Exif segment (little-endian TIFF with 1 IFD0 entry for tag 0x0112).
        val app1Payload = byteArrayOf(
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0,
            'I'.code.toByte(), 'I'.code.toByte(), 0x2A, 0x00,
            0x08, 0x00, 0x00, 0x00, // IFD0 offset = 8
            0x01, 0x00,             // entry count = 1
            0x12, 0x01,             // tag 0x0112 (Orientation)
            0x03, 0x00,             // type SHORT
            0x01, 0x00, 0x00, 0x00, // count = 1
            orientation.toByte(), 0x00, 0x00, 0x00, // value
            0x00, 0x00, 0x00, 0x00, // next IFD = 0
        )
        val segLen = app1Payload.size + 2
        val out = ByteArrayOutputStream()
        out.write(raw, 0, 2) // SOI FF D8
        out.write(0xFF)
        out.write(0xE1)
        out.write((segLen ushr 8) and 0xFF)
        out.write(segLen and 0xFF)
        out.write(app1Payload)
        out.write(raw, 2, raw.size - 2)
        return out.toByteArray()
    }

    @Test
    fun `isLocalSeekThumbSupported allows local files and archives but rejects network URLs`() {
        assertTrue(ImageCache.isLocalSeekThumbSupported("file:///C:/manga/001.jpg", MediaAccess.TRUSTED_LOCAL))
        assertTrue(
            ImageCache.isLocalSeekThumbSupported(
                LocalArchiveImageReader.buildUri(tempDir!!.resolve("sample.cbz"), "001.png"),
                MediaAccess.TRUSTED_LOCAL,
            ),
        )
        assertFalse(ImageCache.isLocalSeekThumbSupported("file:///C:/manga/001.jpg", MediaAccess.REMOTE_HTTP_ONLY))
        assertFalse(ImageCache.isLocalSeekThumbSupported("https://example.com/1.jpg", MediaAccess.TRUSTED_LOCAL))
        assertFalse(ImageCache.isLocalSeekThumbSupported("http://127.0.0.1/1.jpg", MediaAccess.TRUSTED_LOCAL))
        assertFalse(ImageCache.isLocalSeekThumbSupported("", MediaAccess.TRUSTED_LOCAL))
        assertFalse(ImageCache.isLocalSeekThumbSupported(null, MediaAccess.TRUSTED_LOCAL))
    }

    @Test
    fun `loadLocalSeekThumb refuses network URLs and caches local downscaled thumbnail until idle trim`() = runBlocking {
        assertNull(ImageCache.loadLocalSeekThumb("https://example.com/page.jpg", MediaAccess.TRUSTED_LOCAL))

        val file = tempDir!!.resolve("large.png")
        Files.write(file, createPngBytes(1200, 800))
        val uri = file.toUri().toString()

        assertNull(ImageCache.peekSeekThumb(uri))
        val bmp = ImageCache.loadLocalSeekThumb(uri, MediaAccess.TRUSTED_LOCAL)
        assertNotNull(bmp)
        assertTrue(maxOf(bmp.width, bmp.height) <= 220, "thumbnail long side should be <= 220, got ${bmp.width}x${bmp.height}")
        assertNotNull(ImageCache.peekSeekThumb(uri))

        ImageCache.trimPagesForIdle()
        assertNull(ImageCache.peekSeekThumb(uri), "trimPagesForIdle should clear seekThumbPool")
    }

    @Test
    fun `jpegExifOrientation detects rotated JPEG and decodeSeekThumbnail falls back safely`() {
        val rotated = createJpegWithExifOrientation(6)
        assertEquals(6, ImageCache.jpegExifOrientation(rotated))
        assertEquals(1, ImageCache.jpegExifOrientation(createPngBytes(10, 10)))

        val bmp = ImageCache.decodeSeekThumbnail(rotated, maxSide = 220)
        assertTrue(bmp.width > 0 && bmp.height > 0)
        assertTrue(maxOf(bmp.width, bmp.height) <= 220)
    }

    @Test
    fun `readEntryBytesForThumbnail reads zip entries directly and skips uncached solid archives`() = runBlocking {
        val cbz = tempDir!!.resolve("sample.cbz")
        val pngBytes = createPngBytes(800, 600)
        ZipOutputStream(Files.newOutputStream(cbz)).use { zos ->
            zos.putNextEntry(ZipEntry("001.png"))
            zos.write(pngBytes)
            zos.closeEntry()
        }
        val read = LocalArchiveContainer.readEntryBytesForThumbnail(cbz, "001.png", maxSidePx = 220)
        assertNotNull(read)
        assertEquals(pngBytes.size, read.size)

        val archiveUri = LocalArchiveImageReader.buildUri(cbz, "001.png")
        val bmp = ImageCache.loadLocalSeekThumb(archiveUri, MediaAccess.TRUSTED_LOCAL)
        assertNotNull(bmp)
        assertTrue(maxOf(bmp.width, bmp.height) <= 220)

        val uncached7z = tempDir!!.resolve("uncached.cb7")
        Files.write(uncached7z, byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C))
        assertNull(LocalArchiveContainer.readEntryBytesForThumbnail(uncached7z, "001.png", maxSidePx = 220))
    }
}
