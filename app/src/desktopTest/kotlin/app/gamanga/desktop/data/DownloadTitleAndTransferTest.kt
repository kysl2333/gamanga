package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceDownloadPolicy
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.ui.resolveDownloadGroupTitle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadTitleAndTransferTest {

    private lateinit var db: GamangaDatabase
    private lateinit var repository: LibraryRepository

    @BeforeTest
    fun setup() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        db = GamangaDatabase(driver)
        repository = LibraryRepository(db)
    }

    @AfterTest
    fun tearDown() {
        SourceRegistry.clearDynamicForTest()
    }

    private fun registerPluginSource(
        id: SourceId,
        displayName: String,
        requireOptInConfirm: Boolean = false,
    ) {
        SourceRegistry.registerDynamic(
            object : SourceAdapter {
                override val id: SourceId = id
                override val displayName: String = displayName
                override val capabilities: SourceCapabilities = SourceCapabilities(
                    download = SourceDownloadPolicy(
                        supported = true,
                        requireOptInConfirm = requireOptInConfirm,
                    ),
                )
                override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
                override suspend fun pages(chapterId: String) = emptyList<PageImage>()
            }
        )
    }

    @Test
    fun `download manager retains mangaTitle during lifecycle and resolves fallback titles`() = runBlocking {
        val root = Files.createTempDirectory("gamanga-dl-title")
        val targetRoot = Files.createTempDirectory("gamanga-local-target")
        try {
            val mangaId = repository.importFromSource(
                SourceId.KOMGA,
                SourceManga("500", "示例料理", "https://example.test/c.jpg", "示例作者"),
                listOf(
                    SourceChapter("ch-1", "第 1 话", 0, 2),
                    SourceChapter("ch-2", "第 2 话", 1, 2),
                ),
            )
            repository.setChapterRead("$mangaId#ch-1", read = true)
            repository.saveProgress(ReadingProgress(mangaId, "$mangaId#ch-1", page = 1, totalPages = 2))

            val dm = DownloadManager(
                db = db,
                rootDir = root,
                libraryRepository = repository,
                pagesOf = { _, _ -> listOf(PageImage("https://img/1.jpg"), PageImage("https://img/2.jpg")) },
                fetchPage = { _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3) },
            )
            dm.enqueue(
                mangaId = mangaId,
                chapters = listOf(SourceChapter("ch-1", "第 1 话", 0, 2)),
                mangaTitle = "示例料理",
            )
            withTimeout(5_000) {
                while (dm.tasks.value["$mangaId#ch-1"]?.status != DownloadStatus.COMPLETED) {
                    kotlinx.coroutines.delay(25)
                }
            }
            val completedTask = dm.tasks.value["$mangaId#ch-1"]!!
            assertEquals("示例料理", completedTask.mangaTitle)

            // 模拟空白标题兜底逻辑
            val blankTask = completedTask.copy(mangaTitle = "")
            val resolved = resolveDownloadGroupTitle(
                mangaId = mangaId,
                tasks = listOf(blankTask),
                metadata = mapOf(mangaId to MangaEntry(mangaId, "示例料理", SourceId.KOMGA, "500", null, "示例作者")),
            )
            assertEquals("示例料理", resolved)

            // 转存到本地书库（仅复制，不删原下载缓存）
            val copyRes = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                repository = repository,
                downloadManager = dm,
                mangaId = mangaId,
                mangaTitle = "示例料理",
                author = "示例作者",
                coverUrl = null,
                removeOriginalDownloads = false,
                targetRoot = targetRoot,
            ).getOrThrow()

            assertEquals(1, copyRes.exportedChapters)
            assertFalse(copyRes.deletedDownloads)
            assertTrue(dm.isCompleted("$mangaId#ch-1"))
            val localItem = repository.localLibraryItems.value.firstOrNull {
                it.shelfItem.entry.id == copyRes.localMangaId
            } ?: db.mangaQueries.selectLocalLibraryWithProgress().executeAsList().firstOrNull {
                it.id == copyRes.localMangaId
            }?.let { row ->
                LibraryRepository.LocalLibraryItem(
                    shelfItem = LibraryRepository.ShelfItem(
                        MangaEntry(row.id, row.title, SourceId.LOCAL, row.sourceMangaId, row.coverUrl, row.author),
                        row.unreadCount,
                        LibraryRepository.DEFAULT_COVER_COLOR,
                        false,
                        row.progressChapterIndex?.toInt(),
                        row.progressChapterName,
                        0,
                        row.progressUpdatedAt ?: 0L,
                    ),
                    inShelf = row.inLibrary == 1L,
                    chapterCount = row.chapterCount.toInt(),
                    addedAt = row.addedAt,
                )
            }
            assertTrue(localItem != null)
            assertFalse(localItem.inShelf)
            assertEquals(1, localItem.chapterCount)
            assertEquals(1, repository.progressOf(copyRes.localMangaId)?.page)
            assertTrue(repository.chaptersOf(copyRes.localMangaId).first().read)

            // 再次转存（移动并清理原下载缓存）
            val moveRes = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                repository = repository,
                downloadManager = dm,
                mangaId = mangaId,
                mangaTitle = "示例料理",
                author = "示例作者",
                coverUrl = null,
                removeOriginalDownloads = true,
                targetRoot = targetRoot,
            ).getOrThrow()
            assertTrue(moveRes.deletedDownloads)
            assertFalse(dm.isCompleted("$mangaId#ch-1"))
        } finally {
            root.toFile().deleteRecursively()
            targetRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `same title from different sources stays isolated in cache and disambiguates on transfer`() = runBlocking {
        val root = Files.createTempDirectory("gamanga-dl-same-title")
        val targetRoot = Files.createTempDirectory("gamanga-local-same-title")
        try {
            val alphaSource = SourceId.plugin("alpha")
            val betaSource = SourceId.plugin("beta")
            registerPluginSource(alphaSource, "示例源A")
            registerPluginSource(betaSource, "示例源B", requireOptInConfirm = true)
            repository.setSourceDownloadOptInAllowed(betaSource, true)
            val alphaId = repository.importFromSource(
                alphaSource,
                SourceManga("101", "同名测试漫画", null, "作者A"),
                listOf(SourceChapter("k-ch1", "01", 0, 1)),
            )
            val betaId = repository.importFromSource(
                betaSource,
                SourceManga("same-slug", "同名测试漫画", null, "作者A"),
                listOf(SourceChapter("c-ch1", "01", 0, 1)),
            )
            val dm = DownloadManager(
                db = db,
                rootDir = root,
                libraryRepository = repository,
                pagesOf = { _, _ -> listOf(PageImage("https://img/1.jpg")) },
                fetchPage = { _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3) },
            )
            dm.enqueue(alphaId, listOf(SourceChapter("k-ch1", "01", 0, 1)), "同名测试漫画")
            dm.enqueue(betaId, listOf(SourceChapter("c-ch1", "01", 0, 1)), "同名测试漫画")
            withTimeout(5_000) {
                while (
                    dm.tasks.value["$alphaId#k-ch1"]?.status != DownloadStatus.COMPLETED ||
                    dm.tasks.value["$betaId#c-ch1"]?.status != DownloadStatus.COMPLETED
                ) {
                    kotlinx.coroutines.delay(25)
                }
            }
            val alphaDir = dm.completedChapterDir("$alphaId#k-ch1")!!
            val betaDir = dm.completedChapterDir("$betaId#c-ch1")!!
            assertTrue(alphaDir.parent != betaDir.parent)

            val res1 = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                repository = repository,
                downloadManager = dm,
                mangaId = alphaId,
                mangaTitle = "同名测试漫画",
                author = "作者A",
                coverUrl = null,
                removeOriginalDownloads = false,
                targetRoot = targetRoot,
            ).getOrThrow()
            val res2 = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                repository = repository,
                downloadManager = dm,
                mangaId = betaId,
                mangaTitle = "同名测试漫画",
                author = "作者A",
                coverUrl = null,
                removeOriginalDownloads = false,
                targetRoot = targetRoot,
            ).getOrThrow()
            val res1Repeat = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                repository = repository,
                downloadManager = dm,
                mangaId = alphaId,
                mangaTitle = "同名测试漫画",
                author = "作者A",
                coverUrl = null,
                removeOriginalDownloads = false,
                targetRoot = targetRoot,
            ).getOrThrow()

            assertEquals("同名测试漫画", res1.outputDir.fileName.toString())
            assertEquals("同名测试漫画 [示例源B]", res2.outputDir.fileName.toString())
            assertEquals(res1.outputDir, res1Repeat.outputDir)
            assertTrue(res1.localMangaId != res2.localMangaId)
        } finally {
            root.toFile().deleteRecursively()
            targetRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `partial transfer only deletes verified exported chapters and preserves failed or queued tasks`() = runBlocking {
        val root = Files.createTempDirectory("gamanga-dl-partial-transfer")
        val targetRoot = Files.createTempDirectory("gamanga-local-partial-target")
        try {
            val mangaId = repository.importFromSource(
                SourceId.KOMGA,
                SourceManga("501", "部分转存测试", null, "作者"),
                listOf(
                    SourceChapter("ch-1", "番外", 0, 2),
                    SourceChapter("ch-2", "番外", 1, 2),
                    SourceChapter("ch-3", "第 3 话", 2, 2),
                ),
            )
            repository.setChapterRead("$mangaId#ch-2", read = true)
            repository.saveProgress(ReadingProgress(mangaId, "$mangaId#ch-2", page = 1, totalPages = 2))

            val dm = DownloadManager(
                db = db,
                rootDir = root,
                libraryRepository = repository,
                pagesOf = { _, _ -> listOf(PageImage("https://img/0.jpg"), PageImage("https://img/1.jpg")) },
                fetchPage = { _, _ -> byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3) },
            )
            dm.enqueue(
                mangaId = mangaId,
                chapters = listOf(
                    SourceChapter("ch-1", "番外", 0, 2),
                    SourceChapter("ch-2", "番外", 1, 2),
                ),
                mangaTitle = "部分转存测试",
            )
            withTimeout(5_000) {
                while (
                    dm.tasks.value["$mangaId#ch-1"]?.status != DownloadStatus.COMPLETED ||
                    dm.tasks.value["$mangaId#ch-2"]?.status != DownloadStatus.COMPLETED
                ) {
                    kotlinx.coroutines.delay(25)
                }
            }
            // 破坏 ch-1 的第 2 页，制造一败（ch-1）一成（ch-2），同时再挂一个暂停未完成任务 ch-3
            val ch1Dir = dm.completedChapterDir("$mangaId#ch-1")!!
            Files.deleteIfExists(ch1Dir.resolve("0001.jpg"))
            dm.pauseAll()
            dm.enqueue(mangaId, listOf(SourceChapter("ch-3", "第 3 话", 2, 2)), "部分转存测试")

            val res = LocalLibraryTransfer.transferDownloadedToLocalLibrary(
                repository = repository,
                downloadManager = dm,
                mangaId = mangaId,
                mangaTitle = "部分转存测试",
                author = "作者",
                coverUrl = null,
                removeOriginalDownloads = true,
                targetRoot = targetRoot,
            ).getOrThrow()

            assertEquals(1, res.exportedChapters, "仅 ch-2 导出成功")
            assertEquals(1, res.skippedChapters, "ch-1 缺页应计为跳过")
            assertEquals(1, res.deletedDownloadCount, "仅允许清理已验证成功的 ch-2")
            assertTrue(dm.tasks.value.containsKey("$mangaId#ch-1"), "导出失败的 ch-1 原任务必须保留")
            assertFalse(dm.tasks.value.containsKey("$mangaId#ch-2"), "导出成功的 ch-2 原任务应被清理")
            assertTrue(dm.tasks.value.containsKey("$mangaId#ch-3"), "未完成的 ch-3 原任务绝不能被误删")
            assertEquals(1, repository.progressOf(res.localMangaId)?.page, "ch-2 进度应精确映射到其导出的 CBZ")
            assertTrue(repository.chaptersOf(res.localMangaId).single().read, "ch-2 已读状态应准确保留")
        } finally {
            root.toFile().deleteRecursively()
            targetRoot.toFile().deleteRecursively()
        }
    }
}
