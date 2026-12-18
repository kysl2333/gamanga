package app.gamanga.desktop.ui.detail

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DetailMultiSelectAndLocalDownloadTest {

    private lateinit var db: GamangaDatabase
    private lateinit var rootDir: Path
    private lateinit var logDir: Path
    private lateinit var repository: LibraryRepository
    private lateinit var downloadManager: DownloadManager
    private lateinit var uiScope: CoroutineScope

    @BeforeTest
    fun setup() {
        logDir = Files.createTempDirectory("detail-multiselect-log")
        app.gamanga.desktop.core.AppLog.dirOverride = logDir
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        db = GamangaDatabase(driver)
        rootDir = Files.createTempDirectory("detail-multiselect-dl")
        repository = LibraryRepository(db)
        downloadManager = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            pagesOf = { _, ch -> listOf(PageImage("https://example.com/$ch/0.jpg")) },
            fetchPage = { _, _ -> ByteArray(8) { 1 } },
        )
        uiScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    }

    @AfterTest
    fun teardown() {
        uiScope.cancel()
        rootDir.toFile().deleteRecursively()
        app.gamanga.desktop.core.AppLog.dirOverride = null
        logDir.toFile().deleteRecursively()
    }

    @Test
    fun `entering multi select and cancelling does not import unshelved manga`() = runBlocking {
        val state = DetailHostState(repository, downloadManager, uiScope)
        val manga = SourceManga(sourceId = "m101", title = "未入架测试作品")
        val chapters = listOf(SourceChapter("c1", "第 1 话", 1), SourceChapter("c2", "第 2 话", 2))
        state.seedStateForTest(manga, SourceType.KOMIIC, chapters)

        state.enterMultiSelect(seedChapterId = "c1")
        assertTrue(state.downloadMode)
        assertEquals(setOf("c1"), state.downloadSelected)
        delay(150)

        state.exitDownloadMode()
        assertFalse(state.downloadMode)
        assertTrue(state.downloadSelected.isEmpty())
        assertTrue(repository.libraryItems.value.none { it.entry.id == "komiic:m101" })
        assertTrue(db.mangaQueries.selectMangaById("komiic:m101").executeAsOneOrNull() == null)
    }

    @Test
    fun `marking selected chapters read creates ghost row without polluting library shelf`() = runBlocking {
        val state = DetailHostState(repository, downloadManager, uiScope)
        val manga = SourceManga(sourceId = "m102", title = "仅标记已读作品")
        val chapters = listOf(SourceChapter("c1", "第 1 话", 1), SourceChapter("c2", "第 2 话", 2))
        state.seedStateForTest(manga, SourceType.KOMIIC, chapters)

        state.enterMultiSelect(seedChapterId = "c1")
        state.markSelectedRead(true)

        var readRecorded = false
        repeat(40) {
            if (repository.chaptersOf("komiic:m102").any { it.id == "komiic:m102#c1" && it.read }) {
                readRecorded = true
                return@repeat
            }
            delay(25)
        }
        assertTrue(readRecorded, "批量标记已读应成功落库")
        assertTrue(repository.libraryItems.value.none { it.entry.id == "komiic:m102" }, "仅标记已读不应将作品加入书架")
    }

    @Test
    fun `local source download entry points and download manager enqueue are defensively rejected`() = runBlocking {
        val state = DetailHostState(repository, downloadManager, uiScope)
        val localManga = SourceManga(sourceId = "local-book-1", title = "本地漫画")
        val chapters = listOf(SourceChapter("lc1", "第 1 卷", 1))
        repository.importFromSource(SourceType.LOCAL, localManga, chapters)
        state.seedStateForTest(localManga, SourceType.LOCAL, chapters)

        state.enterDownloadMode()
        assertFalse(state.downloadMode, "本地源不应进入下载模式")

        state.enterMultiSelect(seedChapterId = "lc1")
        assertTrue(state.downloadMode)
        state.startDownload()
        assertFalse(state.downloadMode)

        state.enqueueChapter(chapters.first())
        downloadManager.enqueue("local:local-book-1", chapters, localManga.title)
        delay(100)

        assertTrue(downloadManager.tasks.value.isEmpty(), "本地源任何路径都不应入队下载")
    }
}
