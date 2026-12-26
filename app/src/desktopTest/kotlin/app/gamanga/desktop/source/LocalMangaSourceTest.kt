package app.gamanga.desktop.source

import kotlinx.coroutines.runBlocking
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalMangaSourceTest {

    private fun writeFakePng(path: Path, tag: Byte) {
        Files.createDirectories(path.parent)
        Files.write(path, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, tag))
    }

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

    @Test
    fun `naturalCompare orders chapter numbers and filenames numerically`() {
        val raw = listOf("第10话", "第2话", "第1话", "10.jpg", "2.jpg", "1.jpg")
        val sorted = raw.sortedWith(::naturalCompare)
        assertEquals(listOf("1.jpg", "2.jpg", "10.jpg", "第1话", "第2话", "第10话"), sorted)
        assertTrue(isSupportedImageName("001.PNG"))
        assertFalse(isSupportedImageName("__MACOSX/._001.png"))
        assertFalse(isSupportedImageName(".DS_Store"))
    }

    @Test
    fun `parseComicInfoXml extracts metadata and tolerates broken xml`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
              <Title>第 1 卷</Title>
              <Series>钢之炼金术师</Series>
              <Writer>荒川弘</Writer>
              <Summary>等价交换的故事</Summary>
              <Year>2001</Year>
              <Genre>少年, 冒险；奇幻</Genre>
            </ComicInfo>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val meta = parseComicInfoXml(xml)
        assertNotNull(meta)
        assertEquals("第 1 卷", meta.title)
        assertEquals("钢之炼金术师", meta.series)
        assertEquals("荒川弘", meta.writer)
        assertEquals(2001, meta.year)
        assertEquals(listOf("少年", "冒险", "奇幻"), meta.tags)

        assertNull(parseComicInfoXml("<broken>".toByteArray()))
    }

    @Test
    fun `inspectPath reads mixed chapter folders and nested cbz in natural order`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-local-dir")
        try {
            val mangaDir = dir.resolve("我的本地漫画")
            Files.createDirectories(mangaDir)
            writeFakePng(mangaDir.resolve("cover.png"), 1)
            writeFakePng(mangaDir.resolve("第10话/2.png"), 102)
            writeFakePng(mangaDir.resolve("第10话/10.png"), 110)
            createZip(
                mangaDir.resolve("第2话.cbz"),
                listOf(
                    "002.png" to byteArrayOf(1, 2, 3),
                    "001.png" to byteArrayOf(4, 5, 6),
                    "__MACOSX/._001.png" to byteArrayOf(9, 9),
                ),
            )

            val inspected = LocalMangaSource.inspectPath(mangaDir)
            assertNotNull(inspected)
            val (manga, chapters) = inspected
            assertEquals("我的本地漫画", manga.title)
            assertTrue(manga.coverUrl!!.startsWith("file:"))
            assertEquals(listOf("第2话", "第10话"), chapters.map { it.name })

            val ch0Pages = LocalMangaSource.pages(chapters[0].id)
            assertEquals(2, ch0Pages.size)
            assertTrue(LocalArchiveImageReader.isLocalArchiveUri(ch0Pages[0].url))
            assertEquals(listOf<Byte>(4, 5, 6), LocalArchiveImageReader.readBytes(ch0Pages[0].url).toList())

            val ch1Pages = LocalMangaSource.pages(chapters[1].id)
            assertEquals(2, ch1Pages.size)
            assertTrue(ch1Pages[0].url.endsWith("2.png"))
            assertTrue(ch1Pages[1].url.endsWith("10.png"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `inspectPath reads single cbz archive with ComicInfo without disk extraction`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-local-cbz")
        try {
            val cbz = dir.resolve("sample.cbz")
            val expectedBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 42, 43)
            val comicXml = """<ComicInfo><Series>测试归档</Series><Writer>测试作者</Writer></ComicInfo>"""
            createZip(
                cbz,
                listOf(
                    "001.png" to expectedBytes,
                    "002.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()),
                    "ComicInfo.xml" to comicXml.toByteArray(StandardCharsets.UTF_8),
                ),
            )

            val inspected = LocalMangaSource.inspectPath(cbz)
            assertNotNull(inspected)
            val (manga, chapters) = inspected
            assertEquals("测试归档", manga.title)
            assertEquals("测试作者", manga.author)
            assertEquals(1, chapters.size)
            assertEquals(2, chapters[0].pageCount)

            val pages = LocalMangaSource.pages(chapters[0].id)
            assertEquals(2, pages.size)
            assertEquals(expectedBytes.toList(), LocalArchiveImageReader.readBytes(pages[0].url).toList())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `inspectPath prefers ComicInfo Title for exported child cbz while preserving prefix order`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-local-comicinfo-name")
        try {
            val mangaDir = dir.resolve("示例作品")
            createZip(
                mangaDir.resolve("002_189.cbz"),
                listOf(
                    "0000.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 2),
                    "ComicInfo.xml" to "<ComicInfo><Title>189</Title><Series>示例作品</Series></ComicInfo>".toByteArray(StandardCharsets.UTF_8),
                ),
            )
            createZip(
                mangaDir.resolve("001_188.cbz"),
                listOf(
                    "0000.jpg" to byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1),
                    "ComicInfo.xml" to "<ComicInfo><Title>188</Title><Series>示例作品</Series></ComicInfo>".toByteArray(StandardCharsets.UTF_8),
                ),
            )

            val inspected = LocalMangaSource.inspectPath(mangaDir)
            assertNotNull(inspected)
            assertEquals(listOf("188", "189"), inspected.second.map { it.name })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `discoverMangaTargets separates collection folders from multi-chapter manga`() {
        val dir = Files.createTempDirectory("gamanga-discover-test")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1)

            // 1. 多部合集目录：内部子目录彼此为独立作品
            val collection = dir.resolve("合集")
            Files.createDirectories(collection.resolve("作品A"))
            Files.write(collection.resolve("作品A/001.png"), png)
            Files.createDirectories(collection.resolve("作品B"))
            Files.write(collection.resolve("作品B/001.png"), png)

            assertEquals(
                listOf(collection),
                LocalMangaSource.discoverMangaTargets(collection, FolderImportMode.SINGLE_MANGA),
            )
            assertEquals(
                setOf(collection.resolve("作品A").normalize(), collection.resolve("作品B").normalize()),
                LocalMangaSource.discoverMangaTargets(collection, FolderImportMode.BATCH_COLLECTION).toSet(),
            )
            assertEquals(
                setOf(collection.resolve("作品A").normalize(), collection.resolve("作品B").normalize()),
                LocalMangaSource.discoverMangaTargets(collection, FolderImportMode.AUTO_SMART).toSet(),
            )

            // 2. 单部多话目录：子目录为明显章节名
            val singleBook = dir.resolve("剑来")
            Files.createDirectories(singleBook.resolve("第1话"))
            Files.write(singleBook.resolve("第1话/001.png"), png)
            Files.createDirectories(singleBook.resolve("第2话"))
            Files.write(singleBook.resolve("第2话/001.png"), png)

            assertEquals(
                listOf(singleBook.toAbsolutePath().normalize()),
                LocalMangaSource.discoverMangaTargets(singleBook, FolderImportMode.AUTO_SMART),
            )

            // 3. 单部多卷 CBZ 目录应保持聚合为一部漫画
            val multiVolDir = dir.resolve("[示例作者][示例漫画][Vol.01-Vol.08]")
            createZip(multiVolDir.resolve("示例漫画 Vol.01.cbz"), listOf("001.png" to png))
            createZip(multiVolDir.resolve("示例漫画 Vol.02.cbz"), listOf("001.png" to png))
            assertEquals(
                listOf(multiVolDir.toAbsolutePath().normalize()),
                LocalMangaSource.discoverMangaTargets(multiVolDir, FolderImportMode.AUTO_SMART),
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `formatLocalChapterDisplayName and formatLocalTitleDisplayName prepend volume or chapter without misclassifying title numbers`() {
        assertEquals("Vol.01 · 示例漫画", formatLocalChapterDisplayName("示例漫画 Vol.01"))
        assertEquals("Vol.20 · 示例长篇漫画(典藏版)", formatLocalChapterDisplayName("示例长篇漫画(典藏版) Vol.20"))
        assertEquals("第03话 · 86-示例战区", formatLocalChapterDisplayName("86-示例战区 第03话"))
        assertEquals("Ch.12 · 3月的示例", formatLocalChapterDisplayName("3月的示例 Ch.12"))
        assertEquals("01 · 示例料理", formatLocalChapterDisplayName("示例料理 01"))
        assertEquals("第02卷", formatLocalChapterDisplayName("第02卷"))
        assertEquals("86-示例战区", formatLocalChapterDisplayName("86-示例战区"))
        assertEquals("20世纪示例", formatLocalChapterDisplayName("20世纪示例"))
        assertEquals("示例料理 2024", formatLocalChapterDisplayName("示例料理 2024"))
        assertEquals("[CG 1280x720 720p] 示例画集 (1)", formatLocalChapterDisplayName("[CG 1280x720 720p] 示例画集 (1)"))

        assertEquals("Vol.01 · 示例漫画", formatLocalTitleDisplayName("示例漫画 Vol.01"))
        assertEquals("第05话 · 3月的示例", formatLocalTitleDisplayName("3月的示例 第05话"))
        assertEquals("[示例作者][示例长篇漫画(典藏版)][Vol.01-Vol.20][完结]", formatLocalTitleDisplayName("[示例作者][示例长篇漫画(典藏版)][Vol.01-Vol.20][完结]"))
        assertEquals("86-示例战区", formatLocalTitleDisplayName("86-示例战区"))
        assertEquals("[CG 1280x720 720p] 示例画集 (1)", formatLocalTitleDisplayName("[CG 1280x720 720p] 示例画集 (1)"))
    }

    @Test
    fun `hasLocalDetailsChanged skips rescan when directory chapters match and detects additions or removals`() {
        val dir = Files.createTempDirectory("gamanga-local-change-test")
        try {
            val mangaDir = dir.resolve("demo_manga")
            Files.createDirectories(mangaDir)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1)
            val vol1 = mangaDir.resolve("Vol.01.cbz")
            val vol2 = mangaDir.resolve("Vol.02.cbz")
            createZip(vol1, listOf("001.png" to png))
            createZip(vol2, listOf("001.png" to png))

            val inspected = LocalMangaSource.inspectPath(mangaDir)
            assertNotNull(inspected)
            val mangaId = inspected.first.sourceId
            val chapters = inspected.second

            // 未变化且已有封面 -> 跳过全量重扫
            assertFalse(LocalMangaSource.hasLocalDetailsChanged(mangaId, chapters, hasCover = true))
            // 缺少封面 -> 需要刷新
            assertTrue(LocalMangaSource.hasLocalDetailsChanged(mangaId, chapters, hasCover = false))

            // 新增一卷 -> 立即感知变化
            val vol3 = mangaDir.resolve("Vol.03.cbz")
            createZip(vol3, listOf("001.png" to png))
            assertTrue(LocalMangaSource.hasLocalDetailsChanged(mangaId, chapters, hasCover = true))

            // 删掉新增卷恢复原状 -> 再次命中快速跳过
            Files.delete(vol3)
            assertFalse(LocalMangaSource.hasLocalDetailsChanged(mangaId, chapters, hasCover = true))

            // 删除已有卷 -> 感知变化
            Files.delete(vol2)
            assertTrue(LocalMangaSource.hasLocalDetailsChanged(mangaId, chapters, hasCover = true))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `mixed archive separates root group chapter from subdirectories and keeps legacy id compatible`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-local-mixed-zip")
        try {
            val cbz = dir.resolve("mixed_book.cbz")
            val root1 = byteArrayOf(1, 1, 1)
            val root2 = byteArrayOf(1, 2, 2)
            val ch1a = byteArrayOf(2, 1, 1)
            val ch1b = byteArrayOf(2, 2, 2)
            val ch2a = byteArrayOf(3, 1, 1)
            createZip(
                cbz,
                listOf(
                    "001.png" to root1,
                    "002.png" to root2,
                    "ch1/001.png" to ch1a,
                    "ch1/002.png" to ch1b,
                    "ch2/001.png" to ch2a,
                ),
            )

            val inspected = LocalMangaSource.inspectPath(cbz)
            assertNotNull(inspected)
            val (_, chapters) = inspected
            assertEquals(3, chapters.size)
            assertEquals(listOf("mixed_book", "ch1", "ch2"), chapters.map { it.name })
            assertEquals(listOf(2, 2, 1), chapters.map { it.pageCount })
            assertTrue(chapters[0].id.startsWith("r_"))
            assertTrue(chapters[1].id.startsWith("s_"))
            assertTrue(chapters[2].id.startsWith("s_"))

            // 每章实际读出的页数必须与声明的 pageCount 一致，且根章不重复读出子目录图片
            val rootPages = LocalMangaSource.pages(chapters[0].id)
            assertEquals(chapters[0].pageCount, rootPages.size)
            assertEquals(
                listOf(root1.toList(), root2.toList()),
                rootPages.map { LocalArchiveImageReader.readBytes(it.url).toList() },
            )

            val ch1Pages = LocalMangaSource.pages(chapters[1].id)
            assertEquals(chapters[1].pageCount, ch1Pages.size)
            assertEquals(
                listOf(ch1a.toList(), ch1b.toList()),
                ch1Pages.map { LocalArchiveImageReader.readBytes(it.url).toList() },
            )

            val ch2Pages = LocalMangaSource.pages(chapters[2].id)
            assertEquals(chapters[2].pageCount, ch2Pages.size)
            assertEquals(
                listOf(ch2a.toList()),
                ch2Pages.map { LocalArchiveImageReader.readBytes(it.url).toList() },
            )

            // 兼容旧版数据库遗留的 z_ 根分组 ID：仅返回根层图片，不重复读出子目录章节
            val legacyRootId = LocalMangaSource.encodeArchiveChapterId(cbz)
            assertTrue(legacyRootId.startsWith("z_"))
            val legacyPages = LocalMangaSource.pages(legacyRootId)
            assertEquals(2, legacyPages.size)
            assertEquals(
                listOf(root1.toList(), root2.toList()),
                legacyPages.map { LocalArchiveImageReader.readBytes(it.url).toList() },
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `single group and pure subdirectory archives preserve expected chapter and page counts`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-local-archive-groups")
        try {
            // 1. 根层 + 仅 1 个子目录：不拆章，整包作为单章
            val singleGroupCbz = dir.resolve("single_group.cbz")
            createZip(
                singleGroupCbz,
                listOf(
                    "001.png" to byteArrayOf(10, 1),
                    "sub/001.png" to byteArrayOf(10, 2),
                ),
            )
            val singleInspected = LocalMangaSource.inspectPath(singleGroupCbz)
            assertNotNull(singleInspected)
            assertEquals(1, singleInspected.second.size)
            assertTrue(singleInspected.second[0].id.startsWith("z_"))
            assertEquals(2, singleInspected.second[0].pageCount)
            assertEquals(2, LocalMangaSource.pages(singleInspected.second[0].id).size)

            // 2. 纯子目录多章归档（无根层图片）：各子目录分别拆章，且整包 ID 仍可读全量页
            val pureSubdirsCbz = dir.resolve("pure_subdirs.cbz")
            createZip(
                pureSubdirsCbz,
                listOf(
                    "vol1/001.png" to byteArrayOf(20, 1),
                    "vol1/002.png" to byteArrayOf(20, 2),
                    "vol2/001.png" to byteArrayOf(21, 1),
                ),
            )
            val pureInspected = LocalMangaSource.inspectPath(pureSubdirsCbz)
            assertNotNull(pureInspected)
            assertEquals(listOf("vol1", "vol2"), pureInspected.second.map { it.name })
            assertEquals(listOf(2, 1), pureInspected.second.map { it.pageCount })
            assertEquals(2, LocalMangaSource.pages(pureInspected.second[0].id).size)
            assertEquals(1, LocalMangaSource.pages(pureInspected.second[1].id).size)
            assertEquals(3, LocalMangaSource.pages(LocalMangaSource.encodeArchiveChapterId(pureSubdirsCbz)).size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
