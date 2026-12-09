package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.ui.resolveDownloadGroupTitle
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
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

    @Test
    fun `download manager retains mangaTitle during lifecycle and resolves fallback titles`() = runBlocking {
        val root = Files.createTempDirectory("gamanga-dl-title")
        val targetRoot = Files.createTempDirectory("gamanga-local-target")
        try {
            val mangaId = repository.importFromSource(
                SourceType.KOMIIC,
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
                metadata = mapOf(mangaId to MangaEntry(mangaId, "示例料理", SourceType.KOMIIC, "500", null, "示例作者")),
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
                        MangaEntry(row.id, row.title, SourceType.LOCAL, row.sourceMangaId, row.coverUrl, row.author),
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
}
