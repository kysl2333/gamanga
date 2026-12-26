package app.gamanga.desktop.data

import app.gamanga.desktop.source.ComicInfoMeta
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.source.LocalMangaSource
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CbzExporterTest {

    @Test
    fun `sanitizeExportName strips illegal windows path characters`() {
        assertEquals("测试_漫画_第1话", sanitizeExportName(" 测试:漫画/第1话? "))
        assertEquals("untitled", sanitizeExportName("..."))
    }

    @Test
    fun `exportChapterToCbz creates lossless cbz readable by LocalMangaSource without altering source dir`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-cbz-export")
        try {
            val chDir = dir.resolve("chapter-cache")
            Files.createDirectories(chDir)
            val p1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 11, 22, 33)
            val p2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 44, 55)
            Files.write(chDir.resolve("0000.png"), p1)
            Files.write(chDir.resolve("0001.jpg"), p2)

            val outCbz = dir.resolve("exports/第一话.cbz")
            val result = CbzExporter.exportChapterToCbz(
                chapterDir = chDir,
                outputFile = outCbz,
                meta = ComicInfoMeta(title = "第一话", series = "海贼王", writer = "尾田荣一郎"),
            )
            assertTrue(result.isSuccess)
            assertTrue(Files.isRegularFile(outCbz))
            // 源下载目录无损保留
            assertEquals(p1.toList(), Files.readAllBytes(chDir.resolve("0000.png")).toList())

            // 用 LocalMangaSource 回读导出的 .cbz 验证内容与元数据
            val inspected = LocalMangaSource.inspectPath(outCbz)
            assertNotNull(inspected)
            val (manga, chapters) = inspected
            assertEquals("海贼王", manga.title)
            assertEquals("尾田荣一郎", manga.author)
            assertEquals(1, chapters.size)
            assertEquals(2, chapters[0].pageCount)

            val pages = LocalMangaSource.pages(chapters[0].id)
            assertEquals(p1.toList(), LocalArchiveImageReader.readBytes(pages[0].url).toList())
            assertEquals(p2.toList(), LocalArchiveImageReader.readBytes(pages[1].url).toList())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `exportMangaToCbzDirectory exports multiple completed chapters cleanly`() {
        val dir = Files.createTempDirectory("gamanga-cbz-batch")
        try {
            val ch1 = dir.resolve("src/c1").also { Files.createDirectories(it) }
            val ch2 = dir.resolve("src/c2").also { Files.createDirectories(it) }
            Files.write(ch1.resolve("0000.jpg"), byteArrayOf(1, 2, 3))
            Files.write(ch2.resolve("0000.jpg"), byteArrayOf(4, 5, 6))

            val res = CbzExporter.exportMangaToCbzDirectory(
                mangaTitle = "电锯人",
                author = "藤本树",
                chapters = listOf("第1话" to ch1, "第2话" to ch2),
                targetParentDir = dir.resolve("out"),
            ).getOrThrow()

            assertEquals(2, res.exportedCount)
            assertEquals(0, res.skippedCount)
            assertTrue(Files.isRegularFile(res.outputDir.resolve("001_第1话.cbz")))
            assertTrue(Files.isRegularFile(res.outputDir.resolve("002_第2话.cbz")))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `resolveExportDirectory preserves source suffix when title exceeds 120 chars`() {
        val dir = Files.createTempDirectory("gamanga-cbz-long-title")
        try {
            val longTitle = "超长漫画标题".repeat(30) // 180 chars > 120 char limit
            val first = CbzExporter.resolveExportDirectory(
                targetParentDir = dir,
                mangaTitle = longTitle,
                sourceLabel = "SourceAlpha",
                originId = "plugin:alpha:1001",
            )
            Files.createDirectories(first)
            Files.writeString(first.resolve(".gamanga-origin"), "plugin:alpha:1001")

            val second = CbzExporter.resolveExportDirectory(
                targetParentDir = dir,
                mangaTitle = longTitle,
                sourceLabel = "SourceBeta",
                originId = "plugin:beta:2002",
            )
            assertTrue(second != first, "不同源超长标题不得撞名复用同一目录")
            assertTrue(second.fileName.toString().endsWith("[SourceBeta]"))
            assertTrue(second.fileName.toString().length <= 120)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
