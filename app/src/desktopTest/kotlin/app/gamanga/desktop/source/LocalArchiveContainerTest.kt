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
import kotlin.test.assertNotNull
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
            // JPEG SOI marker (0xFF 0xD8)
            assertEquals(0xFF.toByte(), page0Bytes[0])
            assertEquals(0xD8.toByte(), page0Bytes[1])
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
}
