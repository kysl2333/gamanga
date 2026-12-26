package app.gamanga.desktop.source

import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.awt.Color
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalArchiveContainerTest {

    @AfterTest
    fun tearDown() {
        LocalArchiveContainer.clearSolidCacheForTest()
    }

    private fun fakePng(tag: Byte): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, tag)

    private fun createZip(path: Path, entries: List<Pair<String, ByteArray>>) {
        Files.createDirectories(path.parent)
        ZipOutputStream(Files.newOutputStream(path), StandardCharsets.UTF_8).use { zos ->
            entries.forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
    }

    private fun create7z(path: Path, entries: List<Pair<String, ByteArray>>) {
        Files.createDirectories(path.parent)
        SevenZOutputFile(path.toFile()).use { out ->
            entries.forEach { (name, bytes) ->
                val entry = out.createArchiveEntry(path.toFile(), name)
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
    }

    private fun createPdf(path: Path, pageCount: Int) {
        Files.createDirectories(path.parent)
        PDDocument().use { doc ->
            repeat(pageCount) { idx ->
                val page = PDPage(PDRectangle(300f, 420f))
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.setNonStrokingColor(if (idx % 2 == 0) Color.DARK_GRAY else Color.BLUE)
                    cs.addRect(24f, 24f, 252f, 372f)
                    cs.fill()
                }
            }
            doc.save(path.toFile())
        }
    }

    @Test
    fun `cb7 archive streams images and reads ComicInfo metadata`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-cb7-test-")
        try {
            val cb7 = dir.resolve("sample.cb7")
            val p1 = fakePng(1)
            val p2 = fakePng(2)
            val p10 = fakePng(10)
            val xml = """
                <ComicInfo>
                  <Series>七号压缩漫画</Series>
                  <Writer>测试作者</Writer>
                  <Summary>7z 流式读取测试</Summary>
                </ComicInfo>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            create7z(
                cb7,
                listOf(
                    "ComicInfo.xml" to xml,
                    "10.png" to p10,
                    "2.png" to p2,
                    "1.png" to p1,
                ),
            )

            val inspected = LocalMangaSource.inspectPath(cb7)
            assertNotNull(inspected)
            val (manga, chapters) = inspected
            assertEquals("七号压缩漫画", manga.title)
            assertEquals("测试作者", manga.author)
            assertEquals("7z 流式读取测试", manga.description)
            assertEquals(1, chapters.size)

            val pages = LocalMangaSource.pages(chapters.single().id)
            assertEquals(3, pages.size)

            val read1 = LocalArchiveImageReader.readBytes(pages[0].url)
            val read2 = LocalArchiveImageReader.readBytes(pages[1].url)
            val read10 = LocalArchiveImageReader.readBytes(pages[2].url)
            assertNotNull(read1)
            assertNotNull(read2)
            assertNotNull(read10)
            assertContentEquals(p1, read1)
            assertContentEquals(p2, read2)
            assertContentEquals(p10, read10)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pdf file inspects page order and renders pages as image bytes`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-pdf-test-")
        try {
            val pdf = dir.resolve("manga-book.pdf")
            createPdf(pdf, pageCount = 3)

            val inspected = LocalMangaSource.inspectPath(pdf)
            assertNotNull(inspected)
            val (manga, chapters) = inspected
            assertEquals("manga-book", manga.title)
            assertEquals(1, chapters.size)

            val pages = LocalMangaSource.pages(chapters.single().id)
            assertEquals(3, pages.size)

            val page0Bytes = LocalArchiveImageReader.readBytes(pages[0].url)
            val page2Bytes = LocalArchiveImageReader.readBytes(pages[2].url)
            assertNotNull(page0Bytes)
            assertNotNull(page2Bytes)
            assertTrue(page0Bytes.size > 100)
            assertTrue(page2Bytes.size > 100)
            // Native PDFium returns zero-decode GRGB payload; PDFBox fallback returns JPEG (0xFF 0xD8).
            val isJpeg = page0Bytes[0] == 0xFF.toByte() && page0Bytes[1] == 0xD8.toByte()
            val isGrgb = page0Bytes[0] == 'G'.code.toByte() &&
                page0Bytes[1] == 'R'.code.toByte() &&
                page0Bytes[2] == 'G'.code.toByte() &&
                page0Bytes[3] == 'B'.code.toByte()
            assertTrue(isJpeg || isGrgb, "Expected JPEG or GRGB payload")
            app.gamanga.desktop.ui.ImageCache.decodeSkiaImage(page0Bytes).use { img ->
                assertTrue(img.width > 0 && img.height > 0)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `epub preserves opf spine image order and reads opf metadata`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-epub-test-")
        try {
            val epub = dir.resolve("comic.epub")
            val imgA = fakePng(11)
            val imgB = fakePng(22)
            val containerXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            val opf = """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>电子书漫画测试</dc:title>
                    <dc:creator>EPUB作者</dc:creator>
                    <dc:description>按 spine 顺序提取插图</dc:description>
                  </metadata>
                  <manifest>
                    <item id="p1" href="text/p1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="p2" href="text/p2.xhtml" media-type="application/xhtml+xml"/>
                    <item id="img_z" href="images/z_first.png" media-type="image/png"/>
                    <item id="img_a" href="images/a_second.png" media-type="image/png"/>
                  </manifest>
                  <spine>
                    <itemref idref="p1"/>
                    <itemref idref="p2"/>
                  </spine>
                </package>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            val p1Html = """<html><body><img src="../images/z_first.png"/></body></html>"""
                .toByteArray(StandardCharsets.UTF_8)
            val p2Html = """<html><body><svg><image xlink:href="../images/a_second.png"/></svg></body></html>"""
                .toByteArray(StandardCharsets.UTF_8)

            createZip(
                epub,
                listOf(
                    "META-INF/container.xml" to containerXml,
                    "OEBPS/content.opf" to opf,
                    "OEBPS/text/p1.xhtml" to p1Html,
                    "OEBPS/text/p2.xhtml" to p2Html,
                    "OEBPS/images/z_first.png" to imgA,
                    "OEBPS/images/a_second.png" to imgB,
                ),
            )

            val inspected = LocalMangaSource.inspectPath(epub)
            assertNotNull(inspected)
            val (manga, chapters) = inspected
            assertEquals("电子书漫画测试", manga.title)
            assertEquals("EPUB作者", manga.author)
            assertEquals("按 spine 顺序提取插图", manga.description)

            val pages = LocalMangaSource.pages(chapters.single().id)
            assertEquals(2, pages.size)
            // Must follow spine order (z_first before a_second), not alphabetical order.
            assertContentEquals(imgA, LocalArchiveImageReader.readBytes(pages[0].url))
            assertContentEquals(imgB, LocalArchiveImageReader.readBytes(pages[1].url))
        } finally {
            LocalArchiveContainer.clearSolidCacheForTest()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cached zip handle reads multiple entries and releases file lock on clear`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-zip-lru-test-")
        try {
            val cbz = dir.resolve("cached.cbz")
            val p1 = fakePng(11)
            val p2 = fakePng(22)
            createZip(cbz, listOf("01.png" to p1, "02.png" to p2))

            assertContentEquals(p1, LocalArchiveImageReader.readZipEntryBytes(cbz, "01.png"))
            assertContentEquals(p2, LocalArchiveImageReader.readZipEntryBytes(cbz, "02.png"))

            LocalArchiveContainer.clearSolidCacheForPath(cbz)
            Files.delete(cbz)
            assertTrue(Files.notExists(cbz), "释放 ZIP 句柄后 Windows 应可立即删除源文件")
        } finally {
            LocalArchiveContainer.clearSolidCacheForTest()
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `native archive bridge parses pdf json and roundtrips zero-decode grgb payload`() {
        val inspectJson = """{"ok":true,"page_count":18,"title":"测试PDF","author":"作者A","subject":"漫画卷1"}"""
        val inspected = NativeArchiveBridge.parsePdfInspectJson(inspectJson)
        assertNotNull(inspected)
        assertEquals(18, inspected.pageCount)
        assertEquals("测试PDF", inspected.title)
        assertEquals("作者A", inspected.author)
        assertEquals("漫画卷1", inspected.subject)

        val w = 4
        val h = 3
        val rgba = ByteArray(w * h * 4) { idx -> if (idx % 4 == 3) 255.toByte() else 180.toByte() }
        val renderJson = """{"ok":true,"width":4,"height":3,"elapsed_ms":12}"""
        val rendered = NativeArchiveBridge.parsePdfRenderJson(renderJson, rgba)
        assertEquals(4, rendered.width)
        assertEquals(3, rendered.height)
        assertEquals(12L, rendered.elapsedMs)

        val grgb = NativeArchiveBridge.encodeGrgbRawRgba(rendered.rgbaBytes, rendered.width, rendered.height)
        assertEquals(16 + rgba.size, grgb.size)
        val payload = app.gamanga.desktop.ui.ImageCache.decodePayload(
            bytes = grgb,
            maxSide = 2200,
            maxPixels = 8_000_000L,
            allowVerticalTiling = false,
        )
        assertEquals(4, payload.primary.width)
        assertEquals(3, payload.primary.height)
    }

    @Test
    fun `native archive bridge parses zip and 7z list and read json responses`() {
        val list = NativeArchiveBridge.parseArchiveListJson(
            """{"ok":true,"entries":["001.jpg","002.png","ComicInfo.xml"]}"""
        )
        assertEquals(listOf("001.jpg", "002.png", "ComicInfo.xml"), list)
        assertNull(NativeArchiveBridge.parseArchiveListJson("""{"ok":false,"error":"corrupt"}"""))

        val found = NativeArchiveBridge.parseArchiveReadJson(
            """{"ok":true,"found":true,"byte_len":4}""",
            byteArrayOf(1, 2, 3, 4),
        )
        val foundEntry = assertIs<NativeOptionalReadResult.Found>(found)
        assertEquals(4, foundEntry.bytes.size)

        val notFound = NativeArchiveBridge.parseArchiveReadJson(
            """{"ok":true,"found":false}""",
            null,
        )
        assertEquals(NativeOptionalReadResult.NotFound, notFound)

        val rejected = NativeArchiveBridge.parseArchiveReadJson(
            """{"ok":false,"found":false,"rejected_limit":true,"error":"exceeds limit"}""",
            null,
        )
        assertEquals(NativeOptionalReadResult.RejectedLimit, rejected)

        val missingLen = NativeArchiveBridge.parseArchiveReadJson(
            """{"ok":true,"found":true}""",
            byteArrayOf(1, 2),
        )
        assertEquals(NativeOptionalReadResult.Unavailable, missingLen)

        val mismatch = NativeArchiveBridge.parseArchiveReadJson(
            """{"ok":true,"found":true,"byte_len":10}""",
            byteArrayOf(1, 2),
        )
        assertEquals(NativeOptionalReadResult.Unavailable, mismatch)
    }

    @Test
    fun `native archive bridge detects jxl magic headers and parses image decode json`() {
        assertEquals(true, isSupportedImageName("001.jxl"))
        assertEquals(true, isSupportedImageName("001.avif"))
        assertEquals(true, NativeArchiveBridge.isJxlBytes(byteArrayOf(0xFF.toByte(), 0x0A.toByte(), 0x00)))
        val majorAvif = ByteArray(20).apply {
            this[3] = 20
            "ftypavif".toByteArray().copyInto(this, 4)
        }
        val compatAvif = ByteArray(24).apply {
            this[3] = 24
            "ftypmif1".toByteArray().copyInto(this, 4)
            "miafavif".toByteArray().copyInto(this, 16)
        }
        val mp4Box = ByteArray(20).apply {
            this[3] = 20
            "ftypisom".toByteArray().copyInto(this, 4)
        }
        assertEquals(true, NativeArchiveBridge.isAvifBytes(majorAvif))
        assertEquals(true, NativeArchiveBridge.isAvifBytes(compatAvif))
        assertEquals(true, NativeArchiveBridge.isNativeDecodedImageBytes(majorAvif))
        assertEquals(false, NativeArchiveBridge.isAvifBytes(mp4Box))
        assertEquals(false, NativeArchiveBridge.isAvifBytes(ByteArray(0)))
        assertEquals(
            true,
            NativeArchiveBridge.isJxlBytes(
                byteArrayOf(
                    0x00, 0x00, 0x00, 0x0C,
                    0x4A, 0x58, 0x4C, 0x20,
                    0x0D, 0x0A, 0x87.toByte(), 0x0A,
                ),
            ),
        )
        assertEquals(false, NativeArchiveBridge.isJxlBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertEquals(false, NativeArchiveBridge.isJxlBytes(ByteArray(0)))

        val rgba = ByteArray(2 * 2 * 4) { 255.toByte() }
        val parsed = NativeArchiveBridge.parseImageDecodeJson(
            """{"ok":true,"width":2,"height":2,"elapsed_ms":3}""",
            rgba,
        )
        assertNotNull(parsed)
        assertEquals(2, parsed.width)
        assertEquals(2, parsed.height)
        assertEquals(3L, parsed.elapsedMs)
        assertNull(NativeArchiveBridge.parseImageDecodeJson("""{"ok":false,"error":"bad"}""", rgba))
        assertNull(NativeArchiveBridge.parseImageDecodeJson("""{"ok":true,"width":2,"height":2}""", ByteArray(4)))
    }

    @Test
    fun `pdfbox render plan enforces thumbnail hard cap matching native pdfium`() {
        val thumb = LocalArchiveContainer.computePdfBoxRenderPlan(
            pageWidthPt = 3000f,
            pageHeightPt = 4000f,
            rotationDeg = 0,
            maxSidePx = 220,
        )
        assertEquals(220, thumb.heightPx)
        assertEquals(165, thumb.widthPx)
        assertTrue(thumb.widthPx.toLong() * thumb.heightPx.toLong() <= 220L * 220L)

        val rotatedThumb = LocalArchiveContainer.computePdfBoxRenderPlan(
            pageWidthPt = 3000f,
            pageHeightPt = 4000f,
            rotationDeg = 90,
            maxSidePx = 220,
        )
        assertEquals(220, rotatedThumb.widthPx)
        assertEquals(165, rotatedThumb.heightPx)

        val body = LocalArchiveContainer.computePdfBoxRenderPlan(
            pageWidthPt = 3000f,
            pageHeightPt = 4000f,
            rotationDeg = 0,
            maxSidePx = 2200,
        )
        assertEquals(3000, body.widthPx)
        assertEquals(4000, body.heightPx)
    }

    @Test
    fun `native archive bridge prioritizes explicit archiveCoreDir property`() {
        val dir = Files.createTempDirectory("gamanga-archive-core-dir-test-")
        val prev = System.getProperty("gamanga.archiveCoreDir")
        try {
            System.setProperty("gamanga.archiveCoreDir", dir.toString())
            val candidates = NativeArchiveBridge.candidateBinDirs()
            assertEquals(dir.toFile().canonicalFile.absolutePath, candidates.first().absolutePath)

            // Reject UNC paths and non-existent directories.
            System.setProperty("gamanga.archiveCoreDir", """\\untrusted.invalid\share""")
            assertTrue(NativeArchiveBridge.candidateBinDirs().none { it.path.contains("untrusted.invalid") })
            System.setProperty("gamanga.archiveCoreDir", dir.resolve("missing").toString())
            assertTrue(NativeArchiveBridge.candidateBinDirs().none { it.name == "missing" })
        } finally {
            if (prev == null) {
                System.clearProperty("gamanga.archiveCoreDir")
            } else {
                System.setProperty("gamanga.archiveCoreDir", prev)
            }
            dir.toFile().deleteRecursively()
        }
    }
}
