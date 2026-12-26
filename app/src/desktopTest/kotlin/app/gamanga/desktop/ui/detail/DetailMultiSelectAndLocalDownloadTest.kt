package app.gamanga.desktop.ui.detail

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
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
        state.seedStateForTest(manga, SourceId.KOMGA, chapters)

        state.enterMultiSelect(seedChapterId = "c1")
        assertTrue(state.downloadMode)
        assertEquals(setOf("c1"), state.downloadSelected)
        delay(150)

        state.exitDownloadMode()
        assertFalse(state.downloadMode)
        assertTrue(state.downloadSelected.isEmpty())
        assertTrue(repository.libraryItems.value.none { it.entry.id == "komga:m101" })
        assertTrue(db.mangaQueries.selectMangaById("komga:m101").executeAsOneOrNull() == null)
    }

    @Test
    fun `marking selected chapters read creates ghost row without polluting library shelf`() = runBlocking {
        val state = DetailHostState(repository, downloadManager, uiScope)
        val manga = SourceManga(sourceId = "m102", title = "仅标记已读作品")
        val chapters = listOf(SourceChapter("c1", "第 1 话", 1), SourceChapter("c2", "第 2 话", 2))
        state.seedStateForTest(manga, SourceId.KOMGA, chapters)

        state.enterMultiSelect(seedChapterId = "c1")
        state.markSelectedRead(true)

        var readRecorded = false
        repeat(40) {
            if (repository.chaptersOf("komga:m102").any { it.id == "komga:m102#c1" && it.read }) {
                readRecorded = true
                return@repeat
            }
            delay(25)
        }
        assertTrue(readRecorded, "批量标记已读应成功落库")
        assertTrue(repository.libraryItems.value.none { it.entry.id == "komga:m102" }, "仅标记已读不应将作品加入书架")
    }

    @Test
    fun `local source download entry points and download manager enqueue are defensively rejected`() = runBlocking {
        val state = DetailHostState(repository, downloadManager, uiScope)
        val localManga = SourceManga(sourceId = "local-book-1", title = "本地漫画")
        val chapters = listOf(SourceChapter("lc1", "第 1 卷", 1))
        repository.importFromSource(SourceId.LOCAL, localManga, chapters)
        state.seedStateForTest(localManga, SourceId.LOCAL, chapters)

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

    @Test
    fun `slow or unreachable remote cover does not block applying detail chapters`() = runBlocking {
        val coverDir = Files.createTempDirectory("detail-cover-async-test")
        val prevOverride = app.gamanga.desktop.data.CoverCache.overrideDirForTest
        app.gamanga.desktop.data.CoverCache.overrideDirForTest = coverDir.toFile()
        val testSourceId = SourceId.plugin("detail_async_cover_test")
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val coverRequested = java.util.concurrent.atomic.AtomicBoolean(false)
        val pngBytes = java.io.ByteArrayOutputStream().use { out ->
            val img = java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB)
            javax.imageio.ImageIO.write(img, "png", out)
            out.toByteArray()
        }
        server.createContext("/slow-cover.png") { ex ->
            coverRequested.set(true)
            Thread.sleep(1_200L)
            ex.responseHeaders.add("Content-Type", "image/png")
            ex.sendResponseHeaders(200, pngBytes.size.toLong())
            ex.responseBody.use { it.write(pngBytes) }
        }
        server.start()
        val slowCoverUrl = "http://127.0.0.1:${server.address.port}/slow-cover.png"
        val fakeAdapter = object : app.gamanga.desktop.source.SourceAdapter {
            override val id: SourceId = testSourceId
            override val displayName: String = "AsyncCoverTest"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
            override suspend fun detail(mangaId: String): SourceManga? =
                SourceManga(sourceId = mangaId, title = "异步封面测试", coverUrl = slowCoverUrl)
            override suspend fun chapters(mangaId: String): List<SourceChapter> =
                listOf(SourceChapter("ep1", "第 1 话", 1))
            override suspend fun loadDetails(mangaId: String, forceRefresh: Boolean): app.gamanga.desktop.source.SourceDetails =
                app.gamanga.desktop.source.SourceDetails(
                    manga = SourceManga(sourceId = mangaId, title = "异步封面测试", coverUrl = slowCoverUrl),
                    chapters = listOf(SourceChapter("ep1", "第 1 话", 1)),
                    chaptersComplete = true,
                )
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
            override fun mangaWebUrl(sourceMangaId: String): String = ""
        }
        app.gamanga.desktop.source.SourceRegistry.registerDynamic(fakeAdapter)
        try {
            val state = DetailHostState(repository, downloadManager, uiScope)
            val startMs = System.currentTimeMillis()
            state.open(SourceManga(sourceId = "book1", title = "异步封面测试", coverUrl = null), testSourceId)
            var loaded = false
            for (i in 0 until 40) {
                if (state.chapters.size == 1 && !state.loading) {
                    loaded = true
                    break
                }
                delay(25)
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue(loaded, "章节列表应立即落位且收起骨架屏，而非等待慢封面")
            assertTrue(elapsedMs < 900L, "预期章节先于慢封面返回(<900ms)，实际=${elapsedMs}ms")

            // Async cover resolution finishes later and updates cached URI / reload key.
            var coverCached = false
            for (i in 0 until 80) {
                if (app.gamanga.desktop.data.CoverCache.localUri(slowCoverUrl) != null && state.coverReloadKey > 0) {
                    coverCached = true
                    break
                }
                delay(50)
            }
            assertTrue(coverRequested.get(), "慢封面请求应已发起")
            assertTrue(coverCached, "异步封面解析完成后应落盘并递增 coverReloadKey")
            state.close()
        } finally {
            server.stop(0)
            app.gamanga.desktop.source.SourceRegistry.unregisterDynamic(testSourceId)
            app.gamanga.desktop.data.CoverCache.overrideDirForTest = prevOverride
            coverDir.toFile().deleteRecursively()
        }
    }
}
