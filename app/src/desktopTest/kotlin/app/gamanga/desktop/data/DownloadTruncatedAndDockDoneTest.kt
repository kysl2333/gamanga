package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.PageCache
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.isCopyDomPagesTruncated
import app.gamanga.desktop.source.parseCopymangaPagesDom
import app.gamanga.desktop.source.parseCopymangaPagesDomResult
import app.gamanga.desktop.ui.shell.DockDownloadDoneState
import app.gamanga.desktop.ui.shell.reduceDockDownloadDoneState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadTruncatedAndDockDoneTest {

    @Test
    fun `copymanga dom parser handles both legacy array and new expectedTotal object`() {
        val legacy = """["https://img.example/1.jpg","https://img.example/2.jpg"]"""
        assertEquals(2, parseCopymangaPagesDom(legacy).size)
        assertEquals(0, parseCopymangaPagesDomResult(legacy).expectedTotal)

        val wrapped = """{"urls":["https://img.example/1.jpg","https://img.example/2.jpg","https://img.example/3.jpg","https://img.example/4.jpg"],"expectedTotal":188}"""
        val res = parseCopymangaPagesDomResult(wrapped)
        assertEquals(4, res.urls.size)
        assertEquals(188, res.expectedTotal)
        assertTrue(isCopyDomPagesTruncated(res.urls.size, res.expectedTotal))
        assertFalse(isCopyDomPagesTruncated(188, 188))
        assertFalse(isCopyDomPagesTruncated(4, 0))
    }

    @Test
    fun `download truncated page guard rejects 4 of 188 and page cache invalidate clears stale entry`() {
        assertTrue(isSuspiciouslyTruncatedPageList(fetchedCount = 4, knownPageCount = 188))
        assertFalse(isSuspiciouslyTruncatedPageList(fetchedCount = 180, knownPageCount = 188))
        assertFalse(isSuspiciouslyTruncatedPageList(fetchedCount = 4, knownPageCount = 0))
        assertFalse(isSuspiciouslyTruncatedPageList(fetchedCount = 4, knownPageCount = 5))

        val chId = "test-comic#test-chapter-invalidate"
        PageCache.put(SourceType.COPYMANGA, chId, listOf(PageImage("https://img.example/1.jpg")))
        assertEquals(1, PageCache.get(SourceType.COPYMANGA, chId)?.size)
        PageCache.invalidate(SourceType.COPYMANGA, chId)
        assertNull(PageCache.get(SourceType.COPYMANGA, chId))
    }

    @Test
    fun `dock download done badge does not trigger on cancel or fail, only on real new completion`() {
        var s = DockDownloadDoneState()
        // Initial idle with one previously completed task
        s = reduceDockDownloadDoneState(s, downloading = false, completedIds = setOf("old"))
        assertFalse(s.shouldTriggerDone)

        // Start a new download
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old"))
        assertTrue(s.batchActive)
        assertFalse(s.shouldTriggerDone)

        // User cancels/deletes the active task -> downloading becomes false without any new completed ID
        s = reduceDockDownloadDoneState(s, downloading = false, completedIds = setOf("old"))
        assertFalse(s.batchActive)
        assertFalse(s.shouldTriggerDone)

        // Start another download and let it complete
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old"))
        s = reduceDockDownloadDoneState(s, downloading = false, completedIds = setOf("old", "new1"))
        assertTrue(s.shouldTriggerDone)

        // Subsequent idle emission must not re-trigger
        s = reduceDockDownloadDoneState(s, downloading = false, completedIds = setOf("old", "new1"))
        assertFalse(s.shouldTriggerDone)
    }

    @Test
    fun `per-chapter pauseTask and resumeTask isolate single chapter from global pauseAll`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        val mangaId = "komiic:999"
        val chapters = listOf(
            SourceChapter(id = "c1", name = "第1话", index = 0, pageCount = 1),
            SourceChapter(id = "c2", name = "第2话", index = 1, pageCount = 1),
        )
        repo.importFromSource(
            SourceType.KOMIIC,
            SourceManga(sourceId = "999", title = "测试漫画"),
            chapters,
        )
        val tempRoot = Files.createTempDirectory("gamanga-dl-pause-test-")
        val gate = CompletableDeferred<Unit>()
        try {
            val dm = DownloadManager(
                db = db,
                rootDir = tempRoot,
                maxParallelChapters = 2,
                pagesOf = { _, chId ->
                    if (chId == "c1" || chId == "c2") gate.await()
                    listOf(PageImage("https://img.example/$chId/0.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3, 4) },
            )
            val id1 = DownloadManager.chapterLocalId(mangaId, "c1")
            val id2 = DownloadManager.chapterLocalId(mangaId, "c2")
            dm.enqueue(mangaId, chapters, "测试漫画")
            delay(80)
            dm.pauseAll()
            assertTrue(dm.isPaused())
            assertTrue(id1 in dm.pausedTasks.value)
            assertTrue(id2 in dm.pausedTasks.value)

            // Resume only chapter 1 while chapter 2 remains paused
            gate.complete(Unit)
            dm.resumeTask(id1)
            assertFalse(dm.isPaused())
            assertFalse(id1 in dm.pausedTasks.value)
            assertTrue(id2 in dm.pausedTasks.value)

            val deadline1 = System.currentTimeMillis() + 5_000
            while (dm.tasks.value[id1]?.status != DownloadStatus.COMPLETED && System.currentTimeMillis() < deadline1) {
                delay(40)
            }
            assertEquals(DownloadStatus.COMPLETED, dm.tasks.value[id1]?.status)
            assertEquals(DownloadStatus.QUEUED, dm.tasks.value[id2]?.status)

            // Resume all -> chapter 2 now completes
            dm.resumeAll()
            assertFalse(id2 in dm.pausedTasks.value)
            val deadline2 = System.currentTimeMillis() + 5_000
            while (dm.tasks.value[id2]?.status != DownloadStatus.COMPLETED && System.currentTimeMillis() < deadline2) {
                delay(40)
            }
            assertEquals(DownloadStatus.COMPLETED, dm.tasks.value[id2]?.status)
        } finally {
            driver.close()
            tempRoot.toFile().deleteRecursively()
        }
    }
}
