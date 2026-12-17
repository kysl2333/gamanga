package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.HttpException
import app.gamanga.desktop.source.MangabzImageRef
import app.gamanga.desktop.source.MangabzViewSign
import app.gamanga.desktop.source.PageCache
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.collectMangabzPages
import app.gamanga.desktop.source.isCopyDomPagesTruncated
import app.gamanga.desktop.source.parseCopymangaPagesDom
import app.gamanga.desktop.source.parseCopymangaPagesDomResult
import app.gamanga.desktop.ui.shell.DockDownloadDoneState
import app.gamanga.desktop.ui.shell.hasPausedActiveDownloadTasks
import app.gamanga.desktop.ui.shell.isDockDownloading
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
    fun `download truncated page guard rejects any shortage below known count and page cache invalidate clears stale entry`() {
        assertTrue(isSuspiciouslyTruncatedPageList(fetchedCount = 4, knownPageCount = 188))
        assertTrue(isSuspiciouslyTruncatedPageList(fetchedCount = 180, knownPageCount = 188))
        assertTrue(isCopyDomPagesTruncated(fetchedCount = 180, expectedTotal = 188))
        assertTrue(isSuspiciouslyTruncatedPageList(fetchedCount = 4, knownPageCount = 5))
        assertFalse(isSuspiciouslyTruncatedPageList(fetchedCount = 188, knownPageCount = 188))
        assertFalse(isSuspiciouslyTruncatedPageList(fetchedCount = 4, knownPageCount = 0))

        val chId = "test-comic#test-chapter-invalidate"
        PageCache.put(SourceType.COPYMANGA, chId, listOf(PageImage("https://img.example/1.jpg")))
        assertEquals(1, PageCache.get(SourceType.COPYMANGA, chId)?.size)
        PageCache.invalidate(SourceType.COPYMANGA, chId)
        assertNull(PageCache.get(SourceType.COPYMANGA, chId))
    }

    @Test
    fun `mangabz page collector retries missing middle batch and rejects permanent gaps or missing end evidence`() = runBlocking {
        val sign = MangabzViewSign(cid = "100", mid = "200", dt = "00:00:00", sign = "sig")
        // 场景 1：中段 batch start=3 首次失败、补查成功，且超界夹取到第 6 页 -> 返回完整 6 页
        val attempts = mutableMapOf<Int, Int>()
        val recovered = collectMangabzPages(
            referer = "https://www.mangabz.com/m100/",
            loadSign = { sign },
            loadBatch = { start, _ ->
                val count = (attempts[start] ?: 0) + 1
                attempts[start] = count
                if (start == 3 && count == 1) throw java.io.IOException("transient gap")
                when {
                    start <= 6 -> listOfNotNull(
                        MangabzImageRef(start, "https://img.example/$start.jpg"),
                        if (start + 1 <= 6) MangabzImageRef(start + 1, "https://img.example/${start + 1}.jpg") else null,
                    )
                    else -> listOf(MangabzImageRef(6, "https://img.example/6.jpg"))
                }
            },
        )
        assertEquals(6, recovered.size)
        assertEquals((1..6).map { "https://img.example/$it.jpg" }, recovered.map { it.url })

        // 场景 2：中段 batch start=3 永久失败 -> 必须抛错，不能返回缺页列表
        val gapFailure = runCatching {
            collectMangabzPages(
                referer = "https://www.mangabz.com/m100/",
                loadSign = { sign },
                loadBatch = { start, _ ->
                    if (start == 3 || start == 4) throw java.io.IOException("permanent gap")
                    when {
                        start <= 6 -> listOfNotNull(
                            MangabzImageRef(start, "https://img.example/$start.jpg"),
                            if (start + 1 <= 6) MangabzImageRef(start + 1, "https://img.example/${start + 1}.jpg") else null,
                        )
                        else -> listOf(MangabzImageRef(6, "https://img.example/6.jpg"))
                    }
                },
            )
        }
        assertTrue(gapFailure.isFailure, "中段永久缺页必须失败而不是返回残缺页表")

        // 场景 3：真实短篇（2 页）服务端夹取到第 2 页 -> 正常通过
        val shortChapter = collectMangabzPages(
            referer = "https://www.mangabz.com/m100/",
            loadSign = { sign },
            loadBatch = { start, _ ->
                if (start == 1) listOf(
                    MangabzImageRef(1, "https://img.example/1.jpg"),
                    MangabzImageRef(2, "https://img.example/2.jpg"),
                ) else listOf(MangabzImageRef(2, "https://img.example/2.jpg"))
            },
        )
        assertEquals(2, shortChapter.size)

        // 场景 4：首批拿到 1..12，后续批次全部失败且无末页夹取证据 -> 必须抛错
        val noEndEvidence = runCatching {
            collectMangabzPages(
                referer = "https://www.mangabz.com/m100/",
                loadSign = { sign },
                loadBatch = { start, _ ->
                    if (start <= 11) listOf(
                        MangabzImageRef(start, "https://img.example/$start.jpg"),
                        MangabzImageRef(start + 1, "https://img.example/${start + 1}.jpg"),
                    ) else throw java.io.IOException("round 2 network down")
                },
            )
        }
        assertTrue(noEndEvidence.isFailure, "未观测到末页证据就网络中断必须失败")

        // 场景 5：中段空批（start=5 首次返回 emptyList，而同轮 start=7/9 有页）-> 绝不误判为末页，补查后返回完整 10 页
        val midEmptyAttempts = mutableMapOf<Int, Int>()
        val recoveredMidEmpty = collectMangabzPages(
            referer = "https://www.mangabz.com/m100/",
            loadSign = { sign },
            loadBatch = { start, _ ->
                val count = (midEmptyAttempts[start] ?: 0) + 1
                midEmptyAttempts[start] = count
                if (start == 5 && count == 1) {
                    emptyList()
                } else when {
                    start <= 10 -> listOfNotNull(
                        MangabzImageRef(start, "https://img.example/$start.jpg"),
                        if (start + 1 <= 10) MangabzImageRef(start + 1, "https://img.example/${start + 1}.jpg") else null,
                    )
                    else -> emptyList()
                }
            },
        )
        assertEquals(10, recoveredMidEmpty.size, "中段空批应经补查恢复完整章节")
        assertEquals((1..10).map { "https://img.example/$it.jpg" }, recoveredMidEmpty.map { it.url })

        // 场景 6：前置批持续失败（start=15 抛错）+ 后置批返回空批（start=17 返回 emptyList）-> 必须抛错而非静默截断为 14 页
        val earlierFailWithTrailingEmpty = runCatching {
            collectMangabzPages(
                referer = "https://www.mangabz.com/m100/",
                loadSign = { sign },
                loadBatch = { start, _ ->
                    when {
                        start <= 13 -> listOf(
                            MangabzImageRef(start, "https://img.example/$start.jpg"),
                            MangabzImageRef(start + 1, "https://img.example/${start + 1}.jpg"),
                        )
                        start == 15 -> throw java.io.IOException("permanent failure at start=15")
                        else -> emptyList()
                    }
                },
            )
        }
        assertTrue(
            earlierFailWithTrailingEmpty.isFailure,
            "前置批持续失败叠加后置空批必须抛错，绝不能静默截断为 14 页",
        )
    }

    @Test
    fun `download rejects slightly truncated page list and preserves higher-index disk pages`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        val mangaId = "komiic:888"
        val ch = SourceChapter(id = "ch-short", name = "第1话", index = 0, pageCount = 5)
        repo.importFromSource(SourceType.KOMIIC, SourceManga("888", "残缺页保护"), listOf(ch))
        val tempRoot = Files.createTempDirectory("gamanga-dl-short-list-")
        try {
            val chapterDir = tempRoot
                .resolve(DownloadManager.sanitizePathSegment(mangaId))
                .resolve(DownloadManager.sanitizePathSegment(ch.id))
            Files.createDirectories(chapterDir)
            (0..4).forEach { idx -> Files.write(chapterDir.resolve("%04d.jpg".format(idx)), byteArrayOf(1, 2, 3)) }

            val dm = DownloadManager(
                db = db,
                rootDir = tempRoot,
                libraryRepository = repo,
                pagesOf = { _, _ -> (0..3).map { PageImage("https://cdn.example/$it.jpg") } }, // 少 1 页（4/5）
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3) },
            )
            val taskId = DownloadManager.chapterLocalId(mangaId, ch.id)
            dm.enqueue(mangaId, listOf(ch), "残缺页保护")
            val deadline = System.currentTimeMillis() + 5_000
            while (dm.tasks.value[taskId]?.status !in setOf(DownloadStatus.FAILED, DownloadStatus.COMPLETED) &&
                System.currentTimeMillis() < deadline
            ) {
                delay(25)
            }
            assertEquals(DownloadStatus.FAILED, dm.tasks.value[taskId]?.status, "少 1 页的列表绝不能标为 COMPLETED")
            assertTrue(Files.isRegularFile(chapterDir.resolve("0004.jpg")), "既有高位断点页 0004.jpg 必须完好保留")
        } finally {
            driver.close()
            tempRoot.toFile().deleteRecursively()
        }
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

        // Scenario 2: Multiple queued + downloading -> one finishes while another is still downloading,
        // does NOT trigger until all non-paused tasks complete.
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1"))
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1", "new2"))
        assertFalse(s.shouldTriggerDone)
        s = reduceDockDownloadDoneState(s, downloading = false, completedIds = setOf("old", "new1", "new2", "new3"))
        assertTrue(s.shouldTriggerDone)

        // Scenario 3a: Downloading + paused sibling (no non-paused queued) -> when active task finishes,
        // triggers green checkmark even though paused sibling remains!
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1", "new2", "new3"))
        s = reduceDockDownloadDoneState(
            prev = s,
            downloading = false,
            completedIds = setOf("old", "new1", "new2", "new3", "new4"),
            hasPausedActive = true,
        )
        assertTrue(s.shouldTriggerDone)

        // Scenario 3b: User clicks Pause mid-batch (after an earlier task finished while still downloading,
        // so NO new completion at the transition to paused) -> must NOT trigger done badge.
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1", "new2", "new3", "new4"))
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1", "new2", "new3", "new4", "new5"))
        assertFalse(s.shouldTriggerDone)
        s = reduceDockDownloadDoneState(
            prev = s,
            downloading = false,
            completedIds = setOf("old", "new1", "new2", "new3", "new4", "new5"),
            hasPausedActive = true,
        )
        // Scenario 3c: A completes while B is downloading, then user cancels B (no paused tasks,
        // and NO new completion on the transition to idle) -> must NOT trigger done badge.
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1", "new2", "new3", "new4", "new5"))
        s = reduceDockDownloadDoneState(s, downloading = true, completedIds = setOf("old", "new1", "new2", "new3", "new4", "new5", "new6"))
        assertFalse(s.shouldTriggerDone)
        s = reduceDockDownloadDoneState(
            prev = s,
            downloading = false,
            completedIds = setOf("old", "new1", "new2", "new3", "new4", "new5", "new6"),
            hasPausedActive = false,
        )
        assertFalse(s.shouldTriggerDone)
    }

    @Test
    fun `dock downloading animation stops when queue is globally or individually paused`() {
        val queued1 = DownloadTask(
            id = "komiic:1#c1",
            mangaId = "komiic:1",
            mangaTitle = "测试",
            chapterId = "c1",
            chapterName = "第1话",
            status = DownloadStatus.QUEUED,
        )
        val downloading2 = DownloadTask(
            id = "komiic:1#c2",
            mangaId = "komiic:1",
            mangaTitle = "测试",
            chapterId = "c2",
            chapterName = "第2话",
            status = DownloadStatus.DOWNLOADING,
        )
        val tasks = mapOf(queued1.id to queued1, downloading2.id to downloading2)

        assertTrue(isDockDownloading(tasks, pausedTasks = emptySet(), allPaused = false))
        // Global pause stops dock animation even though tasks remain QUEUED
        assertFalse(isDockDownloading(tasks, pausedTasks = emptySet(), allPaused = true))
        assertTrue(hasPausedActiveDownloadTasks(tasks, pausedTasks = emptySet(), allPaused = true))
        // Pausing all active tasks individually stops dock animation
        assertFalse(isDockDownloading(tasks, pausedTasks = setOf(queued1.id, downloading2.id), allPaused = false))
        assertTrue(hasPausedActiveDownloadTasks(tasks, pausedTasks = setOf(queued1.id, downloading2.id), allPaused = false))
        // Pausing only one while another is still active keeps dock animation running
        assertTrue(isDockDownloading(tasks, pausedTasks = setOf(queued1.id), allPaused = false))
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

    @Test
    fun `paused download state persists across restart and resumeInterrupted does not auto-start paused tasks`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        val mangaId = "komiic:1001"
        val chapters = listOf(
            SourceChapter(id = "c1", name = "第1话", index = 0, pageCount = 1),
            SourceChapter(id = "c2", name = "第2话", index = 1, pageCount = 1),
        )
        repo.importFromSource(
            SourceType.KOMIIC,
            SourceManga(sourceId = "1001", title = "持久化测试"),
            chapters,
        )
        val tempRoot = Files.createTempDirectory("gamanga-dl-persist-pause-")
        val gate = CompletableDeferred<Unit>()
        try {
            val dm1 = DownloadManager(
                db = db,
                rootDir = tempRoot,
                maxParallelChapters = 2,
                pagesOf = { _, _ ->
                    gate.await()
                    listOf(PageImage("https://img.example/0.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3, 4) },
            )
            val id1 = DownloadManager.chapterLocalId(mangaId, "c1")
            val id2 = DownloadManager.chapterLocalId(mangaId, "c2")
            dm1.enqueue(mangaId, chapters, "持久化测试")
            delay(80)
            // Globally pause all tasks, then simulate app restart
            dm1.pauseAll()
            assertTrue(dm1.isPaused())
            assertTrue(id1 in dm1.pausedTasks.value)
            assertTrue(id2 in dm1.pausedTasks.value)

            var fetchCalled = 0
            val dm2 = DownloadManager(
                db = db,
                rootDir = tempRoot,
                maxParallelChapters = 2,
                pagesOf = { _, _ ->
                    fetchCalled++
                    listOf(PageImage("https://img.example/0.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3, 4) },
            )
            dm2.resumeInterrupted()
            delay(200)
            assertTrue(dm2.isPaused())
            assertTrue(id1 in dm2.pausedTasks.value)
            assertTrue(id2 in dm2.pausedTasks.value)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id1]?.status)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id2]?.status)
            assertEquals(0, fetchCalled, "Paused tasks must not auto-start after restart")

            // Resume only chapter 1 -> chapter 1 completes, chapter 2 stays paused even across another restart
            dm2.resumeTask(id1)
            val deadline1 = System.currentTimeMillis() + 5_000
            while (dm2.tasks.value[id1]?.status != DownloadStatus.COMPLETED && System.currentTimeMillis() < deadline1) {
                delay(40)
            }
            assertEquals(DownloadStatus.COMPLETED, dm2.tasks.value[id1]?.status)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id2]?.status)
            assertTrue(id2 in dm2.pausedTasks.value)

            // Third restart: chapter 2 is still individually paused and must not auto-start
            var fetchCalled3 = 0
            val dm3 = DownloadManager(
                db = db,
                rootDir = tempRoot,
                maxParallelChapters = 2,
                pagesOf = { _, _ ->
                    fetchCalled3++
                    listOf(PageImage("https://img.example/0.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3, 4) },
            )
            dm3.resumeInterrupted()
            delay(200)
            assertFalse(dm3.isPaused())
            assertTrue(id2 in dm3.pausedTasks.value)
            assertEquals(DownloadStatus.QUEUED, dm3.tasks.value[id2]?.status)
            assertEquals(0, fetchCalled3, "Individually paused task must not auto-start after restart")

            // Pause all, then delete the last unfinished task -> global paused resets to false
            dm3.pauseAll()
            assertTrue(dm3.isPaused())
            dm3.delete(id2)
            assertFalse(dm3.isPaused(), "Deleting the last unfinished task must reset global pause")
            assertTrue(dm3.pausedTasks.value.isEmpty())
        } finally {
            driver.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pauseUnfinishedOnStartup freezes even un-paused leftover tasks so app launch never auto-downloads`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        val mangaId = "komiic:1002"
        val chapters = listOf(
            SourceChapter(id = "c1", name = "第1话", index = 0, pageCount = 1),
            SourceChapter(id = "c2", name = "第2话", index = 1, pageCount = 1),
        )
        repo.importFromSource(
            SourceType.KOMIIC,
            SourceManga(sourceId = "1002", title = "启动不自动下载测试"),
            chapters,
        )
        val tempRoot = Files.createTempDirectory("gamanga-dl-startup-freeze-")
        val gate = CompletableDeferred<Unit>()
        try {
            val dm1 = DownloadManager(
                db = db,
                rootDir = tempRoot,
                maxParallelChapters = 2,
                pagesOf = { _, _ ->
                    gate.await()
                    listOf(PageImage("https://img.example/0.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3, 4) },
            )
            val id1 = DownloadManager.chapterLocalId(mangaId, "c1")
            val id2 = DownloadManager.chapterLocalId(mangaId, "c2")
            // Enqueue without pausing, simulating abrupt app close mid-download
            dm1.enqueue(mangaId, chapters, "启动不自动下载测试")
            delay(80)

            var fetchCalled = 0
            val dm2 = DownloadManager(
                db = db,
                rootDir = tempRoot,
                maxParallelChapters = 2,
                pagesOf = { _, _ ->
                    fetchCalled++
                    listOf(PageImage("https://img.example/0.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3, 4) },
            )
            dm2.pauseUnfinishedOnStartup()
            delay(200)
            assertFalse(dm2.isPaused())
            assertTrue(id1 in dm2.pausedTasks.value)
            assertTrue(id2 in dm2.pausedTasks.value)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id1]?.status)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id2]?.status)
            assertEquals(0, fetchCalled, "App startup must never auto-download leftover tasks")

            // Enqueuing a brand-new chapter after startup freeze must start that new chapter while keeping old frozen tasks paused
            val ch3 = SourceChapter(id = "c3", name = "第3话", index = 2, pageCount = 1)
            val id3 = DownloadManager.chapterLocalId(mangaId, "c3")
            dm2.enqueue(mangaId, listOf(ch3), "启动不自动下载测试")
            val deadline3 = System.currentTimeMillis() + 5_000
            while (dm2.tasks.value[id3]?.status != DownloadStatus.COMPLETED && System.currentTimeMillis() < deadline3) {
                delay(40)
            }
            assertEquals(DownloadStatus.COMPLETED, dm2.tasks.value[id3]?.status)
            assertTrue(id1 in dm2.pausedTasks.value)
            assertTrue(id2 in dm2.pausedTasks.value)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id1]?.status)
            assertEquals(DownloadStatus.QUEUED, dm2.tasks.value[id2]?.status)
        } finally {
            gate.complete(Unit)
            driver.close()
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `chapterKindsOf persists resolved CHAPTER VOLUME and EXTRA across importFromSource`() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        try {
            val chapters = listOf(
                SourceChapter(id = "ch1", name = "第1话", index = 0, pageCount = 20, kind = app.gamanga.desktop.source.ChapterKind.CHAPTER),
                SourceChapter(id = "vol1", name = "第1卷", index = 1, pageCount = 180, kind = app.gamanga.desktop.source.ChapterKind.UNKNOWN),
                SourceChapter(id = "ex1", name = "番外篇", index = 2, pageCount = 12, kind = app.gamanga.desktop.source.ChapterKind.EXTRA),
            )
            val mangaId = repo.importFromSource(
                SourceType.KOMIIC,
                SourceManga(sourceId = "2001", title = "卷话持久测试"),
                chapters,
            )
            val kinds = repo.chapterKindsOf(mangaId)
            assertEquals(app.gamanga.desktop.source.ChapterKind.CHAPTER, kinds["ch1"])
            assertEquals(app.gamanga.desktop.source.ChapterKind.VOLUME, kinds["vol1"])
            assertEquals(app.gamanga.desktop.source.ChapterKind.EXTRA, kinds["ex1"])

            val loaded = repo.sourceChaptersOf(mangaId)
            assertEquals(app.gamanga.desktop.source.ChapterKind.VOLUME, loaded[1].kind)
            assertNull(repo.detailChapterShowVolumes(mangaId))
            repo.setDetailChapterShowVolumesAsync(mangaId, true)
            val deadline = System.currentTimeMillis() + 3_000
            while (repo.detailChapterShowVolumes(mangaId) != true && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertEquals(true, repo.detailChapterShowVolumes(mangaId))
        } finally {
            driver.close()
        }
    }

    @Test
    fun `resumed copymanga download reuses disk page cache without refetching chapter html and recovers on 403`() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        val tempRoot = Files.createTempDirectory("gamanga-resume-cache-test")
        try {
            repo.setPref(LibraryRepository.PREF_ALLOW_COPYMANGA_DOWNLOAD, "1")
            val mangaId = repo.importFromSource(
                SourceType.COPYMANGA,
                SourceManga(sourceId = "pw", title = "断点缓存测试"),
                listOf(SourceChapter(id = "pw#c1", name = "第14卷", index = 0, pageCount = 3)),
            )
            val taskId = DownloadManager.chapterLocalId(mangaId, "pw#c1")
            val chapterDir = tempRoot
                .resolve(DownloadManager.sanitizePathSegment(mangaId))
                .resolve(DownloadManager.sanitizePathSegment("pw#c1"))
            Files.createDirectories(chapterDir)
            Files.write(chapterDir.resolve("0000.jpg"), byteArrayOf(1, 2, 3))

            var pagesCalls = 0
            val fetchedIndices = java.util.Collections.synchronizedList(mutableListOf<String>())
            val dm = DownloadManager(
                db = db,
                rootDir = tempRoot,
                libraryRepository = repo,
                copymangaPageDelayMs = { 0L },
                pagesOf = { _, _ ->
                    pagesCalls++
                    listOf(
                        PageImage("https://cdn.example/fresh-0.webp"),
                        PageImage("https://cdn.example/fresh-1.webp"),
                        PageImage("https://cdn.example/fresh-2.webp"),
                    )
                },
                fetchPage = { page, _ ->
                    fetchedIndices += page.url
                    if (page.url.contains("stale-")) {
                        throw HttpException("https://cdn.example", 403, "expired")
                    }
                    byteArrayOf(7, 8, 9)
                },
            )
            // 先写入一份包含过期 URL 的磁盘页面列表缓存 + 已完成第 0 页（扩展名为 .jpg，缓存为 .webp）
            dm.writeCachedPageList(
                chapterDir,
                listOf(
                    PageImage("https://cdn.example/stale-0.webp"),
                    PageImage("https://cdn.example/stale-1.webp"),
                    PageImage("https://cdn.example/stale-2.webp"),
                ),
            )
            assertEquals(1, dm.countValidDownloadedPages(chapterDir), "页数统计必须忽略 .pages-cache.json")

            // 场景 1：仅靠有效缓存续传（不遇 403 时 pagesCalls 应为 0）
            val validCacheOnlyDir = tempRoot
                .resolve(DownloadManager.sanitizePathSegment(mangaId))
                .resolve(DownloadManager.sanitizePathSegment("pw#c2"))
            val ch2 = SourceChapter(id = "pw#c2", name = "第15卷", index = 1, pageCount = 2)
            repo.syncChapters(mangaId, listOf(SourceChapter(id = "pw#c1", name = "第14卷", index = 0, pageCount = 3), ch2))
            Files.createDirectories(validCacheOnlyDir)
            Files.write(validCacheOnlyDir.resolve("0000.jpg"), byteArrayOf(1, 2, 3))
            Files.write(validCacheOnlyDir.resolve("0000.webp"), byteArrayOf(1, 2, 3, 4))
            dm.writeCachedPageList(
                validCacheOnlyDir,
                listOf(
                    PageImage("https://cdn.example/cached-0.webp"),
                    PageImage("https://cdn.example/cached-1.jpg"),
                ),
            )
            dm.enqueue(mangaId, listOf(ch2), "断点缓存测试")
            val id2 = DownloadManager.chapterLocalId(mangaId, "pw#c2")
            val deadline2 = System.currentTimeMillis() + 5_000
            while (dm.tasks.value[id2]?.status != DownloadStatus.COMPLETED && System.currentTimeMillis() < deadline2) {
                delay(30)
            }
            assertEquals(DownloadStatus.COMPLETED, dm.tasks.value[id2]?.status)
            assertEquals(0, pagesCalls, "命中磁盘页面列表缓存续传时不应重新打开章节页")
            assertFalse(fetchedIndices.contains("https://cdn.example/cached-0.webp"), "按页序索引命中 0000.jpg 后不得重复下载第 0 页")
            assertFalse(Files.exists(validCacheOnlyDir.resolve(".pages-cache.json")), "完成后应自动清理页面列表缓存")
            assertEquals(2, dm.localPages(id2).size, "同页序历史多扩展名混存时完成后应自动去重清理并可读")

            // 场景 2：命中缓存但第 1 页返回 403 时自动作废缓存、仅回源重拉 1 次并跳过已下第 0 页
            fetchedIndices.clear()
            dm.enqueue(mangaId, listOf(SourceChapter(id = "pw#c1", name = "第14卷", index = 0, pageCount = 3)), "断点缓存测试")
            val deadline1 = System.currentTimeMillis() + 5_000
            while (dm.tasks.value[taskId]?.status != DownloadStatus.COMPLETED && System.currentTimeMillis() < deadline1) {
                delay(30)
            }
            assertEquals(DownloadStatus.COMPLETED, dm.tasks.value[taskId]?.status)
            assertEquals(1, pagesCalls, "403 缓存失效后应仅回源刷新一次页面列表")
            assertFalse(fetchedIndices.contains("https://cdn.example/fresh-0.webp"), "重拉后仍须按页序跳过已有第 0 页")
            assertTrue(fetchedIndices.contains("https://cdn.example/fresh-2.webp"))
        } finally {
            driver.close()
            tempRoot.toFile().deleteRecursively()
        }
    }
}
