package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.HttpException
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceDownloadPolicy
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceRestrictionKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 下载管理器回归测试（内存 SQLite + 临时目录 + 假取图/假下载）。
 *
 * 覆盖：落盘完整性、进度单调、失败与重试、删除（含在飞取消的竞态）、
 * 重启续传、入队幂等、孤儿清理、路径净化、体积格式化。
 *
 * 用 runBlocking 而不是 runTest：下载跑在管理器自己的 Dispatchers.IO 上
 * （真实线程），虚拟时间会让 withTimeout 立即到期，等不到真实 IO。
 */
class DownloadManagerTest {

    private lateinit var db: GamangaDatabase
    private lateinit var rootDir: Path
    private lateinit var repository: LibraryRepository

    /** 取图桩：返回 [pageCount] 个假页面；可用 [failChapters] 注入失败。 */
    private var pageCount = 3
    private val failChapters = mutableSetOf<String>()
    private var failFirstAttempt = false
    private val attemptOf = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 下载桩：返回 10 字节的假图片；[blockFirst] 让第一页挂住等 [release]。 */
    private var blockFirst = false
    private val release = CompletableDeferred<Unit>()

    /** 每页前 N 次调用抛瞬时错误（测单页重试）。 */
    private var failPageAttempts = 0
    private val pageAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** 配额错误桩：所有页都抛带 quota 的错误（测不重试 + 错误上下文）。 */
    private var quotaMode = false

    private fun pagesOf(type: SourceId, chapterId: String): List<PageImage> {
        if (chapterId in failChapters) throw IllegalStateException("取图失败：$chapterId")
        val attempt = (attemptOf[chapterId] ?: 0) + 1
        attemptOf[chapterId] = attempt
        if (failFirstAttempt && attempt == 1) throw IllegalStateException("首次必失败")
        return (0 until pageCount).map { PageImage(url = "https://img.example.com/$chapterId/p$it.jpg?x=1") }
    }

    private suspend fun fetchPage(page: PageImage, type: SourceId?): ByteArray {
        if (blockFirst && page.url.endsWith("p0.jpg?x=1")) {
            release.await()
        }
        if (quotaMode) throw IllegalStateException("HTTP 429 quota exceeded")
        val attempt = (pageAttempts[page.url] ?: 0) + 1
        pageAttempts[page.url] = attempt
        if (attempt <= failPageAttempts) throw IllegalStateException("HTTP 502 bad gateway")
        return ByteArray(10) { page.url[it % page.url.length].code.toByte() }
    }

    private lateinit var logDir: java.nio.file.Path

    private val strictSource = SourceId.plugin("strict")

    private fun registerStrictSource() {
        val strictCaps = SourceCapabilities(
            download = SourceDownloadPolicy(supported = true, requireOptInConfirm = true),
        ).withStrictGuard()
        SourceRegistry.registerDynamic(
            object : SourceAdapter {
                override val id = strictSource
                override val capabilities = strictCaps
                override val displayName = "受限插件源"
                override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
                override suspend fun pages(chapterId: String) = emptyList<PageImage>()
            }
        )
    }

    @BeforeTest
    fun setup() {
        SourceRegistry.clearDynamicForTest()
        SourceGuardRegistry.clearAllForTest()
        // 日志隔离：下载全链路会写 AppLog，别污染真实日志位置（收尾发现）
        logDir = Files.createTempDirectory("dlmgr-test")
        app.gamanga.desktop.core.AppLog.dirOverride = logDir
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        db = GamangaDatabase(driver)
        rootDir = Files.createTempDirectory("gamanga-dl-test")
        repository = LibraryRepository(db)
    }

    @AfterTest
    fun teardown() {
        SourceGuardRegistry.clearAllForTest()
        SourceRegistry.clearDynamicForTest()
        release.complete(Unit) // 放掉还挂着的假下载，别把协程留在半空
        rootDir.toFile().deleteRecursively()
        app.gamanga.desktop.core.AppLog.dirOverride = null
        logDir.toFile().deleteRecursively()
    }

    private fun manager(
        maxParallelChapters: Int = 2,
        maxParallelPages: Int = 4,
        withRepository: Boolean = false,
    ) = DownloadManager(
        db = db,
        rootDir = rootDir,
        libraryRepository = if (withRepository) repository else null,
        maxParallelChapters = maxParallelChapters,
        maxParallelPages = maxParallelPages,
        pagesOf = ::pagesOf,
        fetchPage = ::fetchPage,
    )

    private fun importManga(mangaId: String = "komga:228", title: String = "装备我最强") {
        repository.importFromSource(
            SourceId.KOMGA,
            SourceManga(sourceId = "228", title = title),
            listOf(SourceChapter(id = "286", name = "286 密码", index = 0))
        )
        check(repository.chaptersOf(mangaId).isNotEmpty()) { "导入失败" }
    }

    /** 等所有任务离开 QUEUED/DOWNLOADING（真实时间轮询）。 */
    private suspend fun awaitIdle(m: DownloadManager, timeoutMs: Long = 10_000) {
        withTimeout(timeoutMs) {
            while (m.tasks.value.values.any { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING }) {
                delay(30)
            }
        }
    }

    private fun chapterDirOf(mangaId: String, chapterId: String): Path =
        rootDir.resolve(DownloadManager.sanitizePathSegment(mangaId))
            .resolve(DownloadManager.sanitizePathSegment(chapterId))

    // ---- 落盘 ----

    @Test
    fun `missing middle page rejects partial local chapter without changing saved page count`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter("286", "第一话", 0)))
        awaitIdle(m)
        Files.delete(chapterDirOf("komga:228", "286").resolve("0001.jpg"))
        assertTrue(m.localPages("komga:228#286").isEmpty(), "缺图必须回到阅读器既有远端分支，不能压缩页序")
        assertEquals(3, repository.chaptersOf("komga:228").single().pageCount)
        assertFalse(m.isCompleted("komga:228#286"), "完整状态应核实实际文件")
    }

    @Test
    fun `zero byte page rejects local chapter and foreign files never become pages`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter("286", "第一话", 0)))
        awaitIdle(m)
        val dir = chapterDirOf("komga:228", "286")
        Files.writeString(dir.resolve("notes.txt"), "not a page")
        assertEquals(3, m.localPages("komga:228#286").size)
        Files.write(dir.resolve("0001.jpg"), byteArrayOf())
        assertTrue(m.localPages("komga:228#286").isEmpty())
    }

    @Test
    fun `reimport and chapter sync preserve progress read state and completed download`() = runBlocking {
        importManga()
        val m = manager()
        try {
            m.enqueue("komga:228", listOf(SourceChapter("286", "旧章节名", 0)))
            awaitIdle(m)
            repository.saveProgress(app.gamanga.desktop.model.ReadingProgress("komga:228", "komga:228#286", 1, 3))
            repository.setChapterRead("komga:228#286", true)
            repository.setChapterOpened("komga:228#286")
            val progress = repository.progressOf("komga:228")
            val before = repository.chaptersOf("komga:228").single()
            val download = db.downloadQueries.selectDownloadById("komga:228#286").executeAsOne()
            val pages = m.localPages("komga:228#286")
            repository.hideFromLibrary(listOf("komga:228"))
            repository.importFromSource(SourceId.KOMGA, SourceManga("228", "新书名"), listOf(SourceChapter("286", "新章节名", 0)))
            repository.syncChapters("komga:228", listOf(SourceChapter("286", "同步章节名", 0)))
            assertEquals(progress, repository.progressOf("komga:228"))
            val after = repository.chaptersOf("komga:228").single()
            assertTrue(after.read)
            assertEquals(before.lastOpenedAt, after.lastOpenedAt)
            assertEquals(3, after.pageCount)
            assertEquals("同步章节名", after.name)
            assertEquals(download, db.downloadQueries.selectDownloadById("komga:228#286").executeAsOne())
            assertEquals(pages, m.localPages("komga:228#286"))
            assertEquals(1L, db.mangaQueries.selectMangaById("komga:228").executeAsOne().inLibrary)
            val backup = app.gamanga.desktop.data.backup.BackupManager(db, repository)
            val zip = backup.exportBackup()
            backup.restoreBackup(zip)
            assertEquals(progress, repository.progressOf("komga:228"))
            assertEquals(download, db.downloadQueries.selectDownloadById("komga:228#286").executeAsOne())
            assertEquals(pages, m.localPages("komga:228#286"))
        } finally {
            m.pauseAll()
        }
    }

    @Test
    fun `download writes every page to disk and completes`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286 密码", index = 0)))
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]
        assertNotNull(task)
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(3, task.pageCount)
        assertEquals(3, task.downloadedPages)
        assertEquals(30L, task.totalBytes) // 3 页 × 10 字节
        assertTrue(m.isCompleted("komga:228#286"))

        // 磁盘：一章一个目录，页序零填充，按文件名排序即阅读顺序
        val dir = chapterDirOf("komga:228", "286")
        val files = dir.toFile().listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("0000.jpg", "0001.jpg", "0002.jpg"), files)

        // localPages：file:// 链接按页序排好，阅读器直接喂给 RemoteImage
        val pages = m.localPages("komga:228#286")
        assertEquals(3, pages.size)
        assertTrue(pages.all { it.url.startsWith("file://") })
        assertTrue(pages[0].url.endsWith("0000.jpg"))

        // 页数回填章节表（与阅读器同一条路）
        assertEquals(3, repository.chaptersOf("komga:228").single().pageCount)
    }

    @Test
    fun `progress is monotonic while downloading`() = runBlocking {
        importManga()
        blockFirst = true // 最后一页（p0）挂住，前面 3 页先跑完
        pageCount = 4
        val m = manager(maxParallelPages = 4)
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))

        // 等挂起页真的进了 fetchPage：此时前 3 页已完成（done=3），第 4 页在飞。
        // done 按「写完一页 +1」计数，p0 不落地前恒为 3，轮询必然等到。
        //
        // 20s 超时的来历：原来 5s，机器负载高时（并行跑全量测试 + 编译）
        // 4 页模拟下载跑不完，偶发 TimeoutCancellationException。
        //
        // 加固：原来写的是 `while (downloadedPages != 3)`——一旦 done 因为
        // 任何原因跳过 3（比如挂起没生效、p0 被放行后直接冲到 4），循环就**永远等不到**，
        // 只能干耗满 20s 抛一句 TimeoutCancellationException，看不出真因。
        // 现在改成「等 >= 3」+ 每轮检查任务还在跑：任务提前结束（COMPLETED/FAILED）
        // 立刻断言失败并带上状态与错误，把 20s 的哑超时变成一秒内的有效报错。
        // 语义不变：p0 挂住时 done 不可能超过 3，循环退出时必然是 3。
        withTimeout(20_000) {
            while ((m.tasks.value["komga:228#286"]?.downloadedPages ?: 0) < 3) {
                val snap = m.tasks.value["komga:228#286"]
                assertTrue(
                    snap != null &&
                        (snap.status == DownloadStatus.QUEUED || snap.status == DownloadStatus.DOWNLOADING),
                    "任务提前结束，挂起页没有生效：status=${snap?.status} done=${snap?.downloadedPages} err=${snap?.error}"
                )
                delay(10)
            }
        }
        val mid = m.tasks.value["komga:228#286"]!!
        assertEquals(DownloadStatus.DOWNLOADING, mid.status)
        assertEquals(3, mid.downloadedPages) // 严格等于 3：p0 还挂在 release 上

        release.complete(Unit)
        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#286"]!!.status)
        assertEquals(4, m.tasks.value["komga:228#286"]!!.downloadedPages)
    }

    // ---- 失败与重试 ----

    @Test
    fun `failed chapter marks FAILED and queue continues to next chapter`() = runBlocking {
        importManga()
        failChapters += "bad"
        val m = manager(maxParallelChapters = 1)
        m.enqueue(
            "komga:228",
            listOf(
                SourceChapter(id = "bad", name = "坏话", index = 0),
                SourceChapter(id = "good", name = "好话", index = 1),
            )
        )
        awaitIdle(m)

        val bad = m.tasks.value["komga:228#bad"]!!
        assertEquals(DownloadStatus.FAILED, bad.status)
        assertNotNull(bad.error)
        assertTrue(bad.error.contains("取图失败"))
        // 队列不能因为一章失败就停：后面的好话必须下完
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#good"]!!.status)
    }

    @Test
    fun `retry after failure completes`() = runBlocking {
        importManga()
        failFirstAttempt = true
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        assertEquals(DownloadStatus.FAILED, m.tasks.value["komga:228#286"]!!.status)

        failFirstAttempt = false
        m.retry("komga:228#286")
        awaitIdle(m)
        val task = m.tasks.value["komga:228#286"]!!
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(3, task.downloadedPages)
    }

    // ---- 删除（含在飞取消的竞态）----

    @Test
    fun `delete removes files, row and mirror`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        assertTrue(chapterDirOf("komga:228", "286").toFile().exists())

        m.delete("komga:228#286")
        assertFalse(m.isCompleted("komga:228#286"))
        assertFalse(chapterDirOf("komga:228", "286").toFile().exists())
        assertFalse(m.tasks.value.containsKey("komga:228#286"))
        assertNull(db.downloadQueries.selectDownloadById("komga:228#286").executeAsOneOrNull())
    }

    @Test
    fun `delete during download cancels job without resurrecting row`() = runBlocking {
        importManga()
        blockFirst = true
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        // 等第一页挂进 fetchPage（任务在飞）
        withTimeout(5_000) {
            while (m.tasks.value["komga:228#286"]?.status != DownloadStatus.DOWNLOADING) delay(10)
        }

        m.delete("komga:228#286") // 取消在飞协程 + 删行删文件
        release.complete(Unit)    // 放掉挂起页：协程随后被取消/报错都不该写回状态
        delay(300)                // 给取消落地的时间

        assertNull(db.downloadQueries.selectDownloadById("komga:228#286").executeAsOneOrNull())
        assertFalse(m.tasks.value.containsKey("komga:228#286"))
        assertFalse(chapterDirOf("komga:228", "286").toFile().exists())
    }

    // ---- 重启续传 ----

    @Test
    fun `interrupted DOWNLOADING task is resumed by a fresh manager`() = runBlocking {
        importManga()
        // 模拟上次进程被杀：手工留一个 DOWNLOADING 行（文件可有可无）
        db.downloadQueries.upsertDownload(
            id = "komga:228#286",
            mangaId = "komga:228",
            chapterId = "286",
            name = "286 密码",
            pageCount = 3,
            downloadedPages = 1,
            status = DownloadStatus.DOWNLOADING.name,
            error = null,
            totalBytes = 10,
            updatedAt = 1L,
            createdAt = 1L,
        )

        val m = manager()
        m.resumeInterrupted()
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]!!
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(3, task.downloadedPages)
        // 重跑前会清空旧目录：不会混入上次残页
        assertEquals(listOf("0000.jpg", "0001.jpg", "0002.jpg"), chapterDirOf("komga:228", "286").toFile().listFiles()!!.map { it.name }.sorted())
    }

    // ---- 入队幂等 ----

    @Test
    fun `enqueue skips completed and queued but retries failed`() = runBlocking {
        importManga()
        val m = manager()
        val ch286 = SourceChapter(id = "286", name = "286", index = 0)
        val ch290 = SourceChapter(id = "290", name = "290", index = 1)

        m.enqueue("komga:228", listOf(ch286))
        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#286"]!!.status)

        // 已完成 → 跳过（不重复入队、不重置进度）
        m.enqueue("komga:228", listOf(ch286))
        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#286"]!!.status)
        assertEquals(3, m.tasks.value["komga:228#286"]!!.downloadedPages)
        assertEquals(1, m.tasks.value.size)

        // 失败 → 再次 enqueue 同一章就是重试（区别于 retry() 的显式入口）
        failChapters += "290"
        m.enqueue("komga:228", listOf(ch290))
        awaitIdle(m)
        assertEquals(DownloadStatus.FAILED, m.tasks.value["komga:228#290"]!!.status)

        failChapters -= "290"
        m.enqueue("komga:228", listOf(ch290))
        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#290"]!!.status)
        assertEquals(2, m.tasks.value.size)
    }

    // ---- 孤儿清理 ----

    @Test
    fun `removing manga from library cleans download files and rows`() = runBlocking {
        importManga()
        val m = manager(withRepository = true)
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        assertTrue(chapterDirOf("komga:228", "286").toFile().exists())

        repository.removeFromLibrary("komga:228")

        // 行由外键级联删；文件与镜像由管理器监听 libraryItems 收尾（异步，轮询等它）。
        // 注意要等镜像也收干净：cleanupOrphans 里删目录→删行→收镜像是顺序执行的，
        // 只等目录会在机器繁忙时抢跑（全套跑比孤立跑更容易复现）。
        withTimeout(5_000) {
            while (chapterDirOf("komga:228", "286").toFile().exists()
                || m.tasks.value.containsKey("komga:228#286")
            ) delay(20)
        }
        assertNull(db.downloadQueries.selectDownloadById("komga:228#286").executeAsOneOrNull())
        assertFalse(m.tasks.value.containsKey("komga:228#286"))
    }

    // ---- 并发上限 ----

    @Test
    fun `chapter parallelism is capped by maxParallelChapters`() = runBlocking {
        importManga()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val countingPagesOf: suspend (SourceId, String) -> List<PageImage> = { type, chapterId ->
            val now = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            delay(80) // 让两章有机会叠在一起（若上限失效）
            active.decrementAndGet()
            pagesOf(type, chapterId)
        }
        val m = DownloadManager(
            db = db, rootDir = rootDir, maxParallelChapters = 1,
            pagesOf = countingPagesOf, fetchPage = ::fetchPage,
        )
        m.enqueue(
            "komga:228",
            listOf(
                SourceChapter(id = "a", name = "A", index = 0),
                SourceChapter(id = "b", name = "B", index = 1),
                SourceChapter(id = "c", name = "C", index = 2),
            )
        )
        awaitIdle(m)
        assertEquals(1, peak.get(), "maxParallelChapters=1 时取图不能并发")
        assertEquals(3, m.tasks.value.values.count { it.status == DownloadStatus.COMPLETED })
    }

    // ---- 列表顺序稳定 / 并发可调 ----

    @Test
    fun `download list keeps enqueue order regardless of progress updates`() = runBlocking {
        importManga()
        // 并发 1：三章顺序下完，每下完一章 updatedAt 都会变——排序按 createdAt
        // （入队序）绝不能跟着抖。旧实现按 updatedAt 排，用户实测「正在下载的
        // 两个任务在列表中来回跳动」。
        val m = manager(maxParallelChapters = 1)
        m.enqueue(
            "komga:228",
            listOf(
                SourceChapter(id = "a", name = "A", index = 0),
                SourceChapter(id = "b", name = "B", index = 1),
                SourceChapter(id = "c", name = "C", index = 2),
            )
        )
        awaitIdle(m)

        val rows = db.downloadQueries.selectAllDownloads().executeAsList()
        assertEquals(
            listOf("komga:228#a", "komga:228#b", "komga:228#c"),
            rows.map { it.id },
            "下载列表必须按入队序稳定排列"
        )
        // createdAt 严格递增（同一次 enqueue 的多章也不能并列）
        assertTrue(rows[0].createdAt < rows[1].createdAt)
        assertTrue(rows[1].createdAt < rows[2].createdAt)
        // updatedAt 同样递增（并发 1 顺序下完）——若按它倒序排（旧实现），
        // 行序会变成 c,b,a 并随每页进度抖动；现在入队序钉死不变。
        assertTrue(rows[0].updatedAt <= rows[1].updatedAt)
        assertTrue(rows[1].updatedAt <= rows[2].updatedAt)
    }

    @Test
    fun `setMaxParallelChapters widens the gate at runtime`() = runBlocking {
        importManga()
        val active = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val countingPagesOf: suspend (SourceId, String) -> List<PageImage> = { type, chapterId ->
            active.incrementAndGet()
            gate.await() // 挂住，等测试把并发调大
            pagesOf(type, chapterId)
        }
        val m = DownloadManager(
            db = db, rootDir = rootDir, maxParallelChapters = 1,
            pagesOf = countingPagesOf, fetchPage = ::fetchPage,
        )
        m.enqueue(
            "komga:228",
            listOf(
                SourceChapter(id = "a", name = "A", index = 0),
                SourceChapter(id = "b", name = "B", index = 1),
                SourceChapter(id = "c", name = "C", index = 2),
            )
        )
        withTimeout(5_000) { while (active.get() < 1) delay(10) }
        assertEquals(1, m.maxParallelChapters())

        m.setMaxParallelChapters(2)
        assertEquals(2, m.maxParallelChapters())
        // 调大后 pump 立刻补位：第二章挂进来（不用等第一章完成）
        withTimeout(5_000) { while (active.get() < 2) delay(10) }

        gate.complete(Unit)
        awaitIdle(m)
        assertEquals(3, m.tasks.value.values.count { it.status == DownloadStatus.COMPLETED })
    }

    // ---- 单页重试 + 错误上下文 ----

    @Test
    fun `transient page failure is retried instead of failing the chapter`() = runBlocking {
        importManga()
        failPageAttempts = 2 // 每页前两次抛瞬时错误，第三次成功
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]!!
        assertEquals(DownloadStatus.COMPLETED, task.status, "单页瞬时失败重试后应成功：${task.error}")
        assertEquals(3, task.downloadedPages)
        assertTrue(pageAttempts.values.all { it == 3 }, "每页应恰好试 3 次（2 次失败 + 1 次成功）")
    }

    @Test
    fun `quota page failure fails fast with page context`() = runBlocking {
        importManga()
        quotaMode = true
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]!!
        assertEquals(DownloadStatus.FAILED, task.status)
        assertNotNull(task.error)
        assertTrue(task.error.contains("页下载失败"), "错误要带页码上下文：${task.error}")
        assertTrue(task.error.contains("quota"), "配额原因要透传给用户：${task.error}")
        assertTrue(pageAttempts.values.all { it == 1 }, "配额错误不重试（重试只是白烧）")
    }

    @Test
    fun `page list failure reports the stage`() = runBlocking {
        importManga()
        failChapters += "286"
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]!!
        assertEquals(DownloadStatus.FAILED, task.status)
        assertTrue(task.error!!.contains("取图片列表失败"), "错误要带阶段：${task.error}")
    }

    // ---- 缓存用量 / 清理 / 换位置 ----

    @Test
    fun `relocate waits for cancelled download cleanup before copying`() = runBlocking {
        importManga()
        val started = CompletableDeferred<Unit>()
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val copiedAfterStop = java.util.concurrent.atomic.AtomicBoolean(false)
        val m = DownloadManager(db, rootDir, pagesOf = ::pagesOf, fetchPage = { _, _ ->
            started.complete(Unit)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { delay(100) }
                stopped.set(true)
            }
        }, copyDirectory = { source, target ->
            copiedAfterStop.set(stopped.get())
            source.toFile().copyRecursively(target.toFile())
        })
        m.enqueue("komga:228", listOf(SourceChapter("286", "第一话", 0)))
        withTimeout(5000) { started.await() }
        val target = Files.createTempDirectory("gamanga-relocate-active")
        try {
            assertNull(m.relocate(target))
            assertTrue(copiedAfterStop.get(), "复制必须在取消收尾完成后")
        } finally {
            m.pauseAll()
            target.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocate copy failure removes staging and leaves original readable`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter("286", "第一话", 0)))
        awaitIdle(m)
        val failing = DownloadManager(db, rootDir, pagesOf = ::pagesOf, fetchPage = ::fetchPage, copyDirectory = { _, target ->
            Files.createDirectories(target)
            Files.writeString(target.resolve("partial.jpg"), "partial")
            throw java.io.IOException("injected copy fault")
        })
        val target = Files.createTempDirectory("gamanga-relocate-fault")
        try {
            Files.writeString(target.resolve("keep.txt"), "user data")
            assertNotNull(failing.relocate(target))
            assertEquals(rootDir, failing.rootDir())
            assertEquals(3, failing.localPages("komga:228#286").size)
            assertEquals(listOf("keep.txt"), target.toFile().listFiles()!!.map { it.name })
            assertEquals("user data", Files.readString(target.resolve("keep.txt")))
        } finally {
            target.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocate rejects nested root and preserves original files`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter("286", "第一话", 0)))
        awaitIdle(m)
        assertNotNull(m.relocate(rootDir.resolve("nested")), "目标在旧目录内部会被随后清理一起删除，必须拒绝")
        assertEquals(rootDir, m.rootDir())
        assertEquals(3, m.localPages("komga:228#286").size)
    }

    @Test
    fun `relocate collision preserves destination file and original download`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter("286", "第一话", 0)))
        awaitIdle(m)
        val target = Files.createTempDirectory("gamanga-relocate-conflict")
        try {
            val collision = target.resolve(DownloadManager.sanitizePathSegment("komga:228"))
            Files.writeString(collision, "user data")
            assertNotNull(m.relocate(target))
            assertEquals("user data", Files.readString(collision))
            assertEquals(rootDir, m.rootDir())
            assertEquals(3, m.localPages("komga:228#286").size)
        } finally {
            target.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cache usage counts disk bytes and clear removes them`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val usage = m.cacheUsage()
        assertEquals(1, usage.size)
        assertEquals("装备我最强", usage[0].mangaTitle)
        assertEquals(30L, usage[0].bytes, "按磁盘实际字节（3 页 × 10）")
        assertEquals(30L, m.totalCacheBytes())

        m.clearAllCache()
        assertTrue(m.cacheUsage().isEmpty())
        assertEquals(0L, m.totalCacheBytes())
        assertTrue(m.tasks.value.isEmpty())
        assertFalse(chapterDirOf("komga:228", "286").toFile().exists())
    }

    @Test
    fun `relocate moves files and keeps downloads readable`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        assertTrue(chapterDirOf("komga:228", "286").toFile().exists())

        val newRoot = Files.createTempDirectory("gamanga-dl-test-new")
        try {
            assertNull(m.relocate(newRoot)) // null = 成功（改为返回失败原因）
            assertEquals(newRoot.toAbsolutePath().normalize(), m.rootDir().toAbsolutePath().normalize())
            // 文件搬到新位置
            val moved = newRoot.resolve(DownloadManager.sanitizePathSegment("komga:228"))
                .resolve(DownloadManager.sanitizePathSegment("286"))
            assertTrue(moved.toFile().exists())
            assertEquals(3, moved.toFile().listFiles()!!.size)
            // 旧位置清空
            assertFalse(chapterDirOf("komga:228", "286").toFile().exists())
            // DB 不动，localPages 从新根继续读
            assertTrue(m.isCompleted("komga:228#286"))
            assertEquals(3, m.localPages("komga:228#286").size)
            // 同一目录再 relocate = no-op 成功
            assertNull(m.relocate(newRoot))
        } finally {
            newRoot.toFile().deleteRecursively()
        }
    }

    // ---- 缓存清理安全----

    @Test
    fun `clear all cache removes only whitelisted manga dirs`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        // 缓存根目录里的「外来物」：用户自置的目录和文件（位置是用户自选目录时会有）
        val foreignDir = rootDir.resolve("我的照片").toFile().apply { mkdirs() }
        val foreignFile = rootDir.resolve("重要文档.txt").toFile().apply { writeText("do not touch") }
        val mangaDir = rootDir.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile()
        assertTrue(mangaDir.isDirectory)

        val ok = m.clearAllCache()

        assertTrue(ok, "带归属标记的缓存目录应放行")
        assertFalse(mangaDir.exists(), "白名单漫画目录要删")
        assertTrue(foreignDir.exists(), "外来目录绝不能动")
        assertTrue(foreignFile.exists() && foreignFile.readText() == "do not touch", "外来文件绝不能动")
        assertTrue(m.tasks.value.isEmpty(), "任务镜像清空")
    }

    @Test
    fun `clear all cache refuses when ownership marker is missing`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        // 模拟「pref 指错地方」：目录不是 Gamanga 缓存目录（标记被删/从未建）
        rootDir.resolve(".gamanga-downloads").toFile().delete()
        val mangaDir = rootDir.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile()

        val ok = m.clearAllCache()

        assertFalse(ok, "没有归属标记 = 不是我们的目录，拒绝执行")
        assertTrue(mangaDir.exists(), "拒绝时一个字节都不删")
        assertTrue(m.tasks.value.isNotEmpty(), "任务行也不清（拒绝是整体的）")
    }

    @Test
    fun `relocate rejects system and personal directories`() = runBlocking {
        val m = manager()
        val home = java.nio.file.Paths.get(System.getProperty("user.home"))
        assertNotNull(m.relocate(home), "用户主目录要拒")
        assertNotNull(m.relocate(home.resolve("Desktop")), "桌面要拒")
        assertNotNull(m.relocate(home.resolve("Documents")), "文档要拒")
        assertNotNull(m.relocate(home.resolve("Downloads")), "下载文件夹要拒")
        assertNotNull(m.relocate(java.nio.file.Paths.get("C:\\")), "盘符根要拒")
        // 被拒后位置不变
        assertEquals(rootDir, m.rootDir())
    }

    @Test
    fun `relocate moves only whitelist dirs and leaves foreign files`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        val foreignFile = rootDir.resolve("我的照片").toFile().apply {
            mkdirs(); resolve("a.jpg").writeText("photo bytes")
        }
        val newRoot = Files.createTempDirectory("gamanga-dl-test-whitelist")
        try {
            assertNull(m.relocate(newRoot))
            // 新位置：白名单漫画目录 + 归属标记；外来目录没跟过来
            assertTrue(
                newRoot.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile().isDirectory
            )
            assertTrue(newRoot.resolve(".gamanga-downloads").toFile().exists(), "新目录要打归属标记")
            assertFalse(newRoot.resolve("我的照片").toFile().exists(), "外来目录不复制")
            // 旧位置：白名单目录删了，外来文件原样
            assertFalse(rootDir.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile().exists())
            assertTrue(foreignFile.exists() && foreignFile.resolve("a.jpg").readText() == "photo bytes")
        } finally {
            newRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pause all cancels in-flight and resume requeues`() = runBlocking {
        importManga()
        val m = manager(maxParallelChapters = 1)
        blockFirst = true // 第一章第一页挂住，制造「一个在飞 + 若干排队」
        m.enqueue(
            "komga:228",
            listOf(
                SourceChapter(id = "a", name = "a", index = 0),
                SourceChapter(id = "b", name = "b", index = 1),
            )
        )
        delay(300) // 让第一章开始（挂第一页）
        m.pauseAll()
        assertTrue(m.isPaused())
        // 真停：在飞协程被取消、状态回退，不能有 DOWNLOADING 残留
        delay(300)
        var statuses = m.tasks.value.values.map { it.status }
        assertEquals(0, statuses.count { it == DownloadStatus.DOWNLOADING }, "暂停后不应有 DOWNLOADING（实际=$statuses）")
        assertTrue(statuses.all { it == DownloadStatus.QUEUED }, "未完成任务应全部回 QUEUED（实际=$statuses）")
        // 半章文件保留（取消不删目录，续跑时重下该章）
        assertTrue(chapterDirOf("komga:228", "a").toFile().exists(), "半章目录应保留")
        // 暂停中再入队：不启动
        m.enqueue("komga:228", listOf(SourceChapter(id = "c", name = "c", index = 2)))
        delay(300)
        statuses = m.tasks.value.values.map { it.status }
        assertEquals(0, statuses.count { it == DownloadStatus.DOWNLOADING }, "暂停中入队也不启动")
        // 恢复：放掉挂起页 + resumeAll → 队列继续跑完
        release.complete(Unit)
        m.resumeAll()
        assertFalse(m.isPaused())
        awaitIdle(m)
        assertTrue(m.tasks.value.values.all { it.status == DownloadStatus.COMPLETED })
    }

    // ---- 断点续传（暂停/失败/重启后只补剩余页，不再从 0 重下）----

    @Test
    fun `resumed chapter only downloads missing pages`() = runBlocking {
        importManga()
        val chapterId = "286"
        // 预置「上一轮下了一半」的现场：章目录里已有 p0/p1（内容是 OLD 标记），
        // DB 行停在 DOWNLOADING、downloadedPages=2（模拟暂停/进程被杀）
        val dir = chapterDirOf("komga:228", chapterId).toFile().apply { mkdirs() }
        dir.resolve("0000.jpg").writeText("OLD_PAGE_0")
        dir.resolve("0001.jpg").writeText("OLD_PAGE_1")
        db.downloadQueries.upsertDownload(
            id = "komga:228#$chapterId",
            mangaId = "komga:228",
            chapterId = chapterId,
            name = "286 密码",
            pageCount = 3,
            downloadedPages = 2,
            status = DownloadStatus.DOWNLOADING.name,
            error = null,
            totalBytes = 20,
            updatedAt = 1L,
            createdAt = 1L,
        )

        // 新 manager（重启语义）：resumeInterrupted 把任务退回队列
        val m = manager()
        m.resumeInterrupted()
        awaitIdle(m)

        // 断点续传断言：已下的两页原封不动，只补了第 3 页
        assertEquals("OLD_PAGE_0", dir.resolve("0000.jpg").readText(), "p0 不应重下")
        assertEquals("OLD_PAGE_1", dir.resolve("0001.jpg").readText(), "p1 不应重下")
        assertEquals(3, dir.listFiles()!!.size, "应补齐到 3 页")
        assertTrue(
            dir.resolve("0002.jpg").readText() != "OLD_PAGE_2" && dir.resolve("0002.jpg").length() > 0,
            "p2 应是新下载的内容"
        )
        val task = m.tasks.value["komga:228#$chapterId"]!!
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(3, task.downloadedPages)
    }

    @Test
    fun `retry after failure continues from disk`() = runBlocking {
        importManga()
        val chapterId = "286"
        // 失败现场：p0 已下、p1/p2 缺
        val dir = chapterDirOf("komga:228", chapterId).toFile().apply { mkdirs() }
        dir.resolve("0000.jpg").writeText("OLD_PAGE_0")
        db.downloadQueries.upsertDownload(
            id = "komga:228#$chapterId",
            mangaId = "komga:228",
            chapterId = chapterId,
            name = "286 密码",
            pageCount = 3,
            downloadedPages = 1,
            status = DownloadStatus.FAILED.name,
            error = "第 2/3 页下载失败：HTTP 502",
            totalBytes = 10,
            updatedAt = 1L,
            createdAt = 1L,
        )

        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = chapterId, name = "286", index = 0)))
        awaitIdle(m)

        assertEquals("OLD_PAGE_0", dir.resolve("0000.jpg").readText(), "retry 也不重下已有页")
        assertEquals(3, dir.listFiles()!!.size)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#$chapterId"]!!.status)
    }

    // ---- 纯函数 ----

    @Test
    fun `sanitize path segment keeps ascii word chars`() {
        assertEquals("komga_228", DownloadManager.sanitizePathSegment("komga:228"))
        assertEquals("komga_228_3276", DownloadManager.sanitizePathSegment("komga:228#3276"))
        assertEquals("a_b_c", DownloadManager.sanitizePathSegment("a/b\\c"))
        assertEquals("keep.as-is_1", DownloadManager.sanitizePathSegment("keep.as-is 1"))
        // 空段映射为空串（真实 id 不会为空；目录拼接时由调用方保证前缀非空）
        assertEquals("", DownloadManager.sanitizePathSegment(""))
    }

    @Test
    fun `extension of url ignores query and falls back to jpg`() {
        assertEquals("jpg", DownloadManager.extensionOf("https://a.com/x.jpg?sig=1"))
        assertEquals("png", DownloadManager.extensionOf("https://a.com/x.PNG"))
        assertEquals("webp", DownloadManager.extensionOf("https://a.com/x.webp#frag"))
        assertEquals("jpg", DownloadManager.extensionOf("https://a.com/no-ext"))
        assertEquals("jpg", DownloadManager.extensionOf("https://a.com/x.php?id=1"))
    }

    @Test
    fun `format bytes scales units`() {
        assertEquals("512 B", DownloadManager.formatBytes(512))
        assertEquals("1.5 KB", DownloadManager.formatBytes(1536))
        assertEquals("1.5 MB", DownloadManager.formatBytes(1536L * 1024))
        assertEquals("1.50 GB", DownloadManager.formatBytes(1536L * 1024 * 1024))
    }

    @Test
    fun `source type of manga id`() {
        assertEquals(SourceId.KOMGA, DownloadManager.sourceTypeOf("komga:228"))
        assertEquals(SourceId.plugin("demo"), DownloadManager.sourceTypeOf("plugin:demo:x"))
        assertNull(DownloadManager.sourceTypeOf("local-1"))
        assertNull(DownloadManager.sourceTypeOf(""))
    }

    @Test
    fun `progress clamps to zero one range`() {
        val base = DownloadTask(id = "i", mangaId = "m", chapterId = "c", chapterName = "n")
        assertEquals(0f, base.progress)
        assertEquals(0.5f, base.copy(pageCount = 4, downloadedPages = 2).progress)
        assertEquals(1f, base.copy(pageCount = 3, downloadedPages = 9).progress)
    }

    @Test
    fun `strict plugin download enqueue is blocked by default and allowed after opt-in`() = runBlocking {
        registerStrictSource()
        repository.importFromSource(
            strictSource,
            SourceManga(sourceId = "cp1", title = "受限测试"),
            listOf(SourceChapter("c1", "第1话", 0)),
        )
        val m = manager()
        m.enqueue("plugin:strict:cp1", listOf(SourceChapter("c1", "第1话", 0)), "受限测试")
        assertTrue(m.tasks.value.isEmpty(), "未解锁风控开关前不应允许受限源入队")

        repository.setSourceDownloadOptInAllowed(strictSource, true)
        assertTrue(repository.isSourceDownloadOptInAllowed(strictSource))
        m.enqueue("plugin:strict:cp1", listOf(SourceChapter("c1", "第1话", 0)), "受限测试")
        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["plugin:strict:cp1#c1"]?.status)
    }

    @Test
    fun `strict plugin download chapters run one at a time even when maxParallelChapters is 2`() = runBlocking {
        registerStrictSource()
        repository.setSourceDownloadOptInAllowed(strictSource, true)
        repository.importFromSource(
            strictSource,
            SourceManga(sourceId = "cp2", title = "串行受限"),
            listOf(SourceChapter("c1", "第1话", 0), SourceChapter("c2", "第2话", 1)),
        )
        val activeChapters = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Unit>()
        val startedChapters = java.util.Collections.synchronizedList(mutableListOf<String>())

        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            maxParallelChapters = 2,
            maxParallelPages = 4,
            pagesOf = { _, chId ->
                startedChapters += chId
                val cur = activeChapters.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, ::maxOf)
                if (chId == "c1") {
                    firstEntered.complete(Unit)
                    allowFirstFinish.await()
                }
                listOf(PageImage(url = "https://img.example.com/$chId/p0.jpg"))
            },
            fetchPage = { _, _ ->
                activeChapters.decrementAndGet()
                ByteArray(8)
            },
        )

        m.enqueue(
            "plugin:strict:cp2",
            listOf(SourceChapter("c1", "第1话", 0), SourceChapter("c2", "第2话", 1)),
            "串行受限",
        )
        firstEntered.await()
        delay(120)
        assertEquals(listOf("c1"), startedChapters.toList(), "第 1 章未完成前不得启动第 2 章受限源下载")

        allowFirstFinish.complete(Unit)
        awaitIdle(m)
        assertEquals(1, maxConcurrent.get(), "同时在飞的受限章节上限必须为 1")
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["plugin:strict:cp2#c1"]?.status)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["plugin:strict:cp2#c2"]?.status)
    }

    @Test
    fun `strict plugin 210 page error fails immediately without retry`() = runBlocking {
        registerStrictSource()
        repository.setSourceDownloadOptInAllowed(strictSource, true)
        repository.importFromSource(
            strictSource,
            SourceManga(sourceId = "cp3", title = "风控停下"),
            listOf(SourceChapter("c1", "第1话", 0)),
        )
        val attempts = AtomicInteger(0)
        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            maxParallelChapters = 1,
            maxParallelPages = 2,
            pagesOf = { _, chId -> listOf(PageImage(url = "https://img.example.com/$chId/p0.jpg")) },
            fetchPage = { _, _ ->
                attempts.incrementAndGet()
                throw HttpException("https://img.example.com/c1/p0.jpg", 210, "blocked")
            },
        )

        m.enqueue("plugin:strict:cp3", listOf(SourceChapter("c1", "第1话", 0)), "风控停下")
        awaitIdle(m)
        assertEquals(1, attempts.get(), "收到 210 不得重试")
        assertEquals(DownloadStatus.FAILED, m.tasks.value["plugin:strict:cp3#c1"]?.status)
    }

    @Test
    fun `strict plugin queued tasks stay queued during SourceGuard restriction while other sources continue`() = runBlocking {
        registerStrictSource()
        repository.setSourceDownloadOptInAllowed(strictSource, true)
        repository.importFromSource(
            strictSource,
            SourceManga(sourceId = "cp4", title = "受限排队"),
            listOf(SourceChapter("c1", "第1话", 0)),
        )
        importManga("komga:228", "其他源正常下")

        val strictStarted = AtomicInteger(0)
        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            maxParallelChapters = 2,
            maxParallelPages = 2,
            pagesOf = { type, chId ->
                if (type == strictSource) strictStarted.incrementAndGet()
                listOf(PageImage(url = "https://img.example.com/$chId/p0.jpg"))
            },
            fetchPage = { _, _ -> ByteArray(8) },
        )

        SourceGuardRegistry.report(
            strictSource,
            SourceRestrictionKind.SHORT,
            waitSeconds = 60L,
        )
        try {
            m.enqueue("plugin:strict:cp4", listOf(SourceChapter("c1", "第1话", 0)), "受限排队")
            m.enqueue("komga:228", listOf(SourceChapter("k1", "第1话", 0)), "其他源正常下")
            withTimeout(5_000L) {
                while (m.tasks.value["komga:228#k1"]?.status != DownloadStatus.COMPLETED) {
                    delay(20)
                }
            }
            delay(80)
            assertEquals(0, strictStarted.get(), "熔断期间不应启动受限章节下载")
            assertEquals(DownloadStatus.QUEUED, m.tasks.value["plugin:strict:cp4#c1"]?.status)
            assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#k1"]?.status)
        } finally {
            SourceGuardRegistry.clearAllForTest()
        }
    }

    @Test
    fun `strict plugin downloads pages in 2-page pairs in order with inter-pair pacing`() = runBlocking {
        registerStrictSource()
        repository.setSourceDownloadOptInAllowed(strictSource, true)
        repository.importFromSource(
            strictSource,
            SourceManga(sourceId = "cp5", title = "顺序双页节奏"),
            listOf(SourceChapter("c1", "第1话", 0)),
        )
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val fetchedOrder = java.util.Collections.synchronizedList(mutableListOf<String>())
        val pacingCalls = AtomicInteger(0)
        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            maxParallelChapters = 2,
            maxParallelPages = 4,
            pagesOf = { _, chId ->
                (0..4).map { idx -> PageImage(url = "https://img.example.com/$chId/p$idx.jpg") }
            },
            fetchPage = { page, _ ->
                val cur = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { prev -> maxOf(prev, cur) }
                delay(15)
                fetchedOrder += page.url.substringAfterLast('/')
                inFlight.decrementAndGet()
                ByteArray(16)
            },
            throttledPageDelayMs = {
                pacingCalls.incrementAndGet()
                5L
            },
        )

        m.enqueue("plugin:strict:cp5", listOf(SourceChapter("c1", "第1话", 0)), "顺序双页节奏")
        awaitIdle(m)

        assertTrue(maxInFlight.get() <= 2, "严格风控源强制下载每轮最多并发 2 页，不得按 maxParallelPages=4 并发")
        assertEquals(5, fetchedOrder.size, "应完整下载全部 5 页")
        assertEquals(setOf("p0.jpg", "p1.jpg"), fetchedOrder.subList(0, 2).toSet(), "第 1 组应先下载第 0~1 页")
        assertEquals(setOf("p2.jpg", "p3.jpg"), fetchedOrder.subList(2, 4).toSet(), "第 2 组应接着下载第 2~3 页")
        assertEquals("p4.jpg", fetchedOrder[4], "第 3 组应最后下载第 4 页")
        assertEquals(2, pacingCalls.get(), "5 页按 2 页成组下载应在 3 组之间触发 2 次组间节奏间隔")
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["plugin:strict:cp5#c1"]?.status)
    }

    @Test
    fun `resumed download preserves existing page bytes and ignores out-of-range stale files`() = runBlocking {
        importManga()
        val dir = chapterDirOf("komga:228", "286")
        Files.createDirectories(dir)
        // 预先落盘第 0 页（100 字节）与 1 个越界残留文件 0009.jpg（999 字节）
        Files.write(dir.resolve("0000.jpg"), ByteArray(100))
        Files.write(dir.resolve("0009.jpg"), ByteArray(999))

        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286 续传", index = 0)))
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]
        assertNotNull(task)
        assertEquals(DownloadStatus.COMPLETED, task.status)
        assertEquals(3, task.downloadedPages)
        // 100 (已有 p0) + 10 (p1) + 10 (p2) = 120，不能丢失 p0，也不得计入越界 0009.jpg
        assertEquals(120L, task.totalBytes)
    }

    @Test
    fun `failed chapter download preserves already downloaded pages and bytes in snapshot`() = runBlocking {
        importManga()
        val fetched = AtomicInteger(0)
        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = null,
            maxParallelChapters = 1,
            maxParallelPages = 1,
            pagesOf = ::pagesOf,
            fetchPage = { _, _ ->
                if (fetched.getAndIncrement() >= 2) {
                    throw IllegalStateException("HTTP 429 quota exceeded")
                }
                ByteArray(10)
            },
        )
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286 失败保留进度", index = 0)))
        awaitIdle(m)

        val task = m.tasks.value["komga:228#286"]
        assertNotNull(task)
        assertEquals(DownloadStatus.FAILED, task.status)
        assertEquals(2, task.downloadedPages)
        assertEquals(20L, task.totalBytes)
    }

    @Test
    fun `clearAllCache atomically clears database rows and local files`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286 清缓存", index = 0)))
        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value["komga:228#286"]?.status)
        assertNotNull(db.downloadQueries.selectDownloadById("komga:228#286").executeAsOneOrNull())

        m.clearAllCache()

        assertTrue(m.tasks.value.isEmpty())
        assertNull(db.downloadQueries.selectDownloadById("komga:228#286").executeAsOneOrNull())
        assertFalse(Files.exists(chapterDirOf("komga:228", "286")))
    }

    @Test
    fun `orphan cleanup preserves foreign subdirectories on first collect soft hide and hard delete`() = runBlocking {
        importManga()
        // 模拟已有归属标记的旧缓存目录中混有用户旁路子目录
        Files.writeString(rootDir.resolve(".gamanga-downloads"), "Gamanga downloads cache root\n")
        val foreignDir = rootDir.resolve("我的照片").toFile().apply {
            mkdirs()
            resolve("family.jpg").writeText("precious-photo")
        }
        val m = manager(withRepository = true)
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)
        assertTrue(chapterDirOf("komga:228", "286").toFile().exists())

        // 首次订阅与软移出书架均不得伤及旁路子目录，也不清已下载漫画
        repository.hideFromLibrary(listOf("komga:228"))
        delay(200)
        assertTrue(foreignDir.resolve("family.jpg").isFile, "软移出书架不得删除旁路子目录")
        assertTrue(chapterDirOf("komga:228", "286").toFile().exists(), "软移出书架应保留离线下载")

        // 真删漫画：仅回收确有归属记录的孤儿漫画目录，旁路子目录必须完好
        repository.removeFromLibrary("komga:228")
        withTimeout(5_000) {
            while (chapterDirOf("komga:228", "286").toFile().exists() ||
                m.tasks.value.containsKey("komga:228#286")
            ) delay(20)
        }
        assertTrue(foreignDir.resolve("family.jpg").isFile && foreignDir.resolve("family.jpg").readText() == "precious-photo")
    }

    @Test
    fun `unmanaged non-empty root without marker is not auto-stamped and refuses clearAllCache`() = runBlocking {
        importManga()
        val foreignRoot = Files.createTempDirectory("gamanga-dl-unmanaged-")
        try {
            val userDoc = foreignRoot.resolve("工作文档").toFile().apply {
                mkdirs()
                resolve("report.txt").writeText("keep-me")
            }
            val m = DownloadManager(
                db = db,
                rootDir = foreignRoot,
                libraryRepository = repository,
                pagesOf = ::pagesOf,
                fetchPage = ::fetchPage,
            )
            delay(200)
            assertFalse(Files.exists(foreignRoot.resolve(".gamanga-downloads")), "含外来文件的无标记目录不得自动盖章")
            assertFalse(m.clearAllCache(), "未归属目录必须拒绝全清")
            assertTrue(userDoc.resolve("report.txt").isFile && userDoc.resolve("report.txt").readText() == "keep-me")
        } finally {
            foreignRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocate rejects non-empty foreign target and resolveUserSelectedRoot isolates dedicated subdir`() = runBlocking {
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val userFolder = Files.createTempDirectory("gamanga-dl-user-folder-")
        try {
            val userFile = userFolder.resolve("notes.txt").toFile().apply { writeText("stay-safe") }
            val directErr = m.relocate(userFolder)
            assertNotNull(directErr, "直接迁移到非空外来目录必须被拒绝")
            assertTrue(userFile.isFile && userFile.readText() == "stay-safe")

            val dedicated = DownloadManager.resolveUserSelectedRoot(userFolder)
            assertEquals(DownloadManager.DEDICATED_CACHE_SUBDIR, dedicated.fileName.toString())
            assertNull(m.relocate(dedicated), "迁入专用缓存子目录应成功")
            assertTrue(m.isCompleted("komga:228#286"))
            assertTrue(userFile.isFile && userFile.readText() == "stay-safe", "用户外层目录文件必须完好")
        } finally {
            userFolder.toFile().deleteRecursively()
        }
    }

    @Test
    fun `Windows nested junction inside manga dir is not traversed during clearAllCache`() = runBlocking {
        if (!System.getProperty("os.name").lowercase().contains("win")) return@runBlocking
        importManga()
        val m = manager()
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val external = Files.createTempDirectory("gamanga-dl-ext-target-").toFile()
        val externalFile = external.resolve("precious.txt").apply { writeText("must-survive") }
        val mangaDir = rootDir.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile()
        val nestedJunction = mangaDir.resolve("linked-external")

        val proc = ProcessBuilder(
            "cmd", "/c", "mklink", "/J", nestedJunction.absolutePath, external.absolutePath,
        ).redirectErrorStream(true).start()
        assertEquals(0, proc.waitFor(), "创建嵌套目录联结失败")

        try {
            assertTrue(m.clearAllCache())
            assertTrue(externalFile.isFile && externalFile.readText() == "must-survive", "嵌套联结指向的外部文件必须完好")
            assertFalse(chapterDirOf("komga:228", "286").toFile().exists(), "真实下载章节目录仍应被清理")
        } finally {
            Files.deleteIfExists(nestedJunction.toPath())
            external.deleteRecursively()
        }
    }

    @Test
    fun `legacy upgrade without ownership file seeds from DB and preserves foreign dirs`() = runBlocking {
        importManga()
        val m1 = manager()
        m1.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m1)
        // 模拟老版本目录：有 .gamanga-downloads 标记与 DB 记录，但尚无 .gamanga-owned-dirs.json，且混有用户旁路目录
        Files.deleteIfExists(rootDir.resolve(".gamanga-owned-dirs.json"))
        val foreign = rootDir.resolve("旁路照片").toFile().apply {
            mkdirs()
            resolve("a.jpg").writeText("keep")
        }

        val m2 = manager(withRepository = true)
        assertTrue(Files.isRegularFile(rootDir.resolve(".gamanga-owned-dirs.json")), "升级启动应由 DB 补齐归属登记表")

        repository.removeFromLibrary("komga:228")
        withTimeout(5_000) {
            while (chapterDirOf("komga:228", "286").toFile().exists() || m2.tasks.value.isNotEmpty()) delay(20)
        }
        assertTrue(foreign.resolve("a.jpg").isFile && foreign.resolve("a.jpg").readText() == "keep")
        assertTrue(m2.tasks.value.isEmpty())
    }

    @Test
    fun `relocate onto existing regular file reports file conflict instead of non-empty dir`() = runBlocking {
        importManga()
        val m = manager()
        val parent = Files.createTempDirectory("gamanga-dl-file-target-")
        try {
            val regularFile = parent.resolve("not-a-dir.txt").also { Files.writeString(it, "hello") }
            val err = m.relocate(regularFile)
            assertNotNull(err)
            assertTrue(err.contains("同名文件"), "应明确提示目标已存在同名文件，实际：$err")
        } finally {
            parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pause then immediate resume while old run is draining does not drop new run or exceed concurrency`() = runBlocking {
        importManga()
        val chapterId = "286"
        val taskId = "komga:228#$chapterId"
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirstCleanup = java.util.concurrent.CountDownLatch(1)
        val runCounter = java.util.concurrent.atomic.AtomicInteger(0)
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val peakInFlight = java.util.concurrent.atomic.AtomicInteger(0)

        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            maxParallelChapters = 1,
            maxParallelPages = 1,
            pagesOf = { _, _ ->
                listOf(
                    PageImage("https://img.example/0.jpg"),
                    PageImage("https://img.example/1.jpg"),
                )
            },
            fetchPage = { page, _ ->
                val activeNow = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(activeNow, ::maxOf)
                try {
                    val callNo = runCounter.incrementAndGet()
                    if (callNo == 1) {
                        firstEntered.complete(Unit)
                        // 模拟旧请求在阻塞 IO 中晚于 pause+resume 才退出
                        try {
                            kotlinx.coroutines.awaitCancellation()
                        } finally {
                            releaseFirstCleanup.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        }
                    }
                    "img-${page.url}".toByteArray()
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )

        m.enqueue("komga:228", listOf(SourceChapter(id = chapterId, name = "286", index = 0)))
        withTimeout(5_000) { firstEntered.await() }

        // 旧任务仍卡在取消收尾前就立刻暂停并恢复
        m.pauseTask(taskId)
        m.resumeTask(taskId)
        delay(80)
        // 放行旧任务收尾：旧 finally 绝不能把已重入队的新运行移出队列
        releaseFirstCleanup.countDown()

        awaitIdle(m)
        assertEquals(DownloadStatus.COMPLETED, m.tasks.value[taskId]?.status)
        assertEquals(2, m.localPages(taskId).size)
        assertEquals(1, peakInFlight.get(), "同章新实例必须等待旧实例退出后启动，实际并发峰值=${peakInFlight.get()}")
    }

    @Test
    fun `default download fetchPage uses single-shot image bucket so 502 retries exactly 3 times`() = runBlocking {
        importManga()
        val hits502 = java.util.concurrent.atomic.AtomicInteger(0)
        val hits429 = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/img-502.jpg") { ex ->
            hits502.incrementAndGet()
            ex.sendResponseHeaders(502, -1)
            ex.close()
        }
        server.createContext("/img-429.jpg") { ex ->
            hits429.incrementAndGet()
            ex.sendResponseHeaders(429, -1)
            ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val dm = DownloadManager(
                db = db,
                rootDir = rootDir,
                libraryRepository = repository,
                pagesOf = { _, chId ->
                    if (chId == "c502") listOf(PageImage("http://127.0.0.1:$port/img-502.jpg"))
                    else listOf(PageImage("http://127.0.0.1:$port/img-429.jpg"))
                },
            )
            dm.enqueue(
                "komga:228",
                listOf(
                    SourceChapter(id = "c502", name = "502测试", index = 0),
                    SourceChapter(id = "c429", name = "429测试", index = 1),
                ),
            )
            awaitIdle(dm)
            assertEquals(DownloadStatus.FAILED, dm.tasks.value["komga:228#c502"]?.status)
            assertEquals(DownloadStatus.FAILED, dm.tasks.value["komga:228#c429"]?.status)
            assertEquals(3, hits502.get(), "502 应严格遵守单层 3 次重试预算，而非双重重试放大到 6 次")
            assertEquals(1, hits429.get(), "429 限流应立即停止，不重试")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `relocate persists new root before deleting old data and preserves old root on pref failure`() = runBlocking {
        importManga()
        val m = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            pagesOf = { _, _ -> listOf(PageImage("https://img.example/0.jpg")) },
            fetchPage = { _, _ -> "page-bytes".toByteArray() },
            persistRootPath = { throw java.io.IOException("simulated pref write failure") },
        )
        m.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(m)

        val newRoot = Files.createTempDirectory("gamanga-dl-pref-fail-")
        try {
            val err = m.relocate(newRoot)
            assertNotNull(err, "持久化新路径失败时 relocate 应报错")
            assertEquals(rootDir.toAbsolutePath().normalize(), m.rootDir().toAbsolutePath().normalize())
            assertTrue(
                chapterDirOf("komga:228", "286").resolve("0000.jpg").toFile().isFile,
                "持久化失败时旧目录数据必须完整保留",
            )
            assertFalse(
                newRoot.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile().exists(),
                "持久化失败时新目录已发布的副本应回滚清理",
            )
        } finally {
            newRoot.toFile().deleteRecursively()
        }

        // 正常迁移：服务内先持久化 PREF_DOWNLOAD_ROOT 再清旧根
        val okRoot = Files.createTempDirectory("gamanga-dl-pref-ok-")
        try {
            val mOk = DownloadManager(
                db = db,
                rootDir = rootDir,
                libraryRepository = repository,
                pagesOf = { _, _ -> listOf(PageImage("https://img.example/0.jpg")) },
                fetchPage = { _, _ -> "page-bytes".toByteArray() },
            )
            assertNull(mOk.relocate(okRoot))
            assertEquals(
                okRoot.toAbsolutePath().normalize().toString(),
                repository.getPref(LibraryRepository.PREF_DOWNLOAD_ROOT),
                "relocate 必须在服务内部持久化 PREF_DOWNLOAD_ROOT",
            )
            assertTrue(okRoot.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile().isDirectory)
            assertFalse(rootDir.resolve(DownloadManager.sanitizePathSegment("komga:228")).toFile().exists())
        } finally {
            okRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `recoverPendingRelocation cleans uncommitted copying artifacts and completes committed old-root cleanup`() = runBlocking {
        importManga()
        val seg = DownloadManager.sanitizePathSegment("komga:228")
        val initial = manager()
        initial.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        awaitIdle(initial)

        // 场景 1：COPYING 未提交（当前根仍为 oldRoot）-> 清理 newRoot 的临时目录、已发布目录及标记文件，后续可再次迁移到同一目标
        val targetUncommitted = Files.createTempDirectory("gamanga-dl-recover-uncommitted-")
        try {
            val tempMoveDir = Files.createDirectories(targetUncommitted.resolve(".gamanga-move-crash"))
            Files.writeString(tempMoveDir.resolve("partial.bin"), "tmp")
            val publishedDir = Files.createDirectories(targetUncommitted.resolve(seg).resolve("286"))
            Files.writeString(publishedDir.resolve("0000.jpg"), "stale-copy")
            Files.writeString(targetUncommitted.resolve(".gamanga-downloads"), "Gamanga downloads cache root\n")
            Files.writeString(targetUncommitted.resolve(".gamanga-owned-dirs.json"), "[\"$seg\"]")

            val payload = """{"phase":"COPYING","oldRoot":"${rootDir.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}","newRoot":"${targetUncommitted.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}","whitelist":["$seg"]}"""
            db.mangaQueries.upsertPref("download.relocateState", payload)

            val recovered = manager()
            assertFalse(Files.exists(tempMoveDir), "未提交恢复必须清理 .gamanga-move-* 临时目录")
            assertFalse(Files.exists(targetUncommitted.resolve(seg)), "未提交恢复必须清理已发布到新根的白名单目录")
            assertFalse(Files.exists(targetUncommitted.resolve(".gamanga-downloads")), "无其他归属目录时必须清理新根标记文件")
            assertFalse(Files.exists(targetUncommitted.resolve(".gamanga-owned-dirs.json")), "无其他归属目录时必须清理新根归属清单")
            assertEquals("", db.mangaQueries.selectPref("download.relocateState").executeAsOneOrNull().orEmpty())
            assertTrue(chapterDirOf("komga:228", "286").resolve("0000.jpg").toFile().isFile, "旧根权威数据必须完好")
            assertNull(recovered.relocate(targetUncommitted), "清理干净后再次迁移到同一目标目录必须成功")
            assertTrue(targetUncommitted.resolve(seg).resolve("286").resolve("0000.jpg").toFile().isFile)
        } finally {
            targetUncommitted.toFile().deleteRecursively()
        }

        // 场景 2：COPYING 已提交（当前根已是 newRoot）-> 清理 newRoot 残留临时目录并补清 oldRoot 白名单目录（保留 oldRoot 旁路文件）
        val oldCommitted = Files.createTempDirectory("gamanga-dl-recover-old-committed-")
        val newCommitted = Files.createTempDirectory("gamanga-dl-recover-new-committed-")
        try {
            Files.writeString(oldCommitted.resolve(".gamanga-downloads"), "Gamanga downloads cache root\n")
            val oldMangaFile = Files.createDirectories(oldCommitted.resolve(seg).resolve("286")).resolve("0000.jpg")
            Files.writeString(oldMangaFile, "old-copy")
            val oldForeignFile = oldCommitted.resolve("keep.txt").also { Files.writeString(it, "keep") }

            Files.writeString(newCommitted.resolve(".gamanga-downloads"), "Gamanga downloads cache root\n")
            val newStageDir = Files.createDirectories(newCommitted.resolve(".gamanga-move-leftover"))
            Files.writeString(newStageDir.resolve("tmp.bin"), "tmp")
            val newMangaFile = Files.createDirectories(newCommitted.resolve(seg).resolve("286")).resolve("0000.jpg")
            Files.writeString(newMangaFile, "new-copy")

            val payload = """{"phase":"COPYING","oldRoot":"${oldCommitted.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}","newRoot":"${newCommitted.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}","whitelist":["$seg"]}"""
            db.mangaQueries.upsertPref("download.relocateState", payload)

            DownloadManager(db = db, rootDir = newCommitted, libraryRepository = repository, pagesOf = ::pagesOf, fetchPage = ::fetchPage)
            assertFalse(Files.exists(newStageDir), "已提交恢复应清理新根残留临时目录")
            assertTrue(Files.isRegularFile(newMangaFile), "新根漫画文件必须保留")
            assertFalse(Files.exists(oldCommitted.resolve(seg)), "已提交恢复必须补清旧根白名单目录")
            assertTrue(Files.isRegularFile(oldForeignFile), "旧根旁路文件必须保留")
            assertEquals("", db.mangaQueries.selectPref("download.relocateState").executeAsOneOrNull().orEmpty())
        } finally {
            oldCommitted.toFile().deleteRecursively()
            newCommitted.toFile().deleteRecursively()
        }

        // 场景 3：CLEANING_OLD（当前根已是 newRoot）-> 续清 oldRoot 白名单目录并保留旁路文件
        val oldCleaning = Files.createTempDirectory("gamanga-dl-recover-old-cleaning-")
        val newCleaning = Files.createTempDirectory("gamanga-dl-recover-new-cleaning-")
        try {
            Files.writeString(oldCleaning.resolve(".gamanga-downloads"), "Gamanga downloads cache root\n")
            Files.createDirectories(oldCleaning.resolve(seg).resolve("286")).resolve("0000.jpg")
                .also { Files.writeString(it, "old-copy") }
            val oldForeign = oldCleaning.resolve("notes.txt").also { Files.writeString(it, "stay") }
            Files.writeString(newCleaning.resolve(".gamanga-downloads"), "Gamanga downloads cache root\n")

            val payload = """{"phase":"CLEANING_OLD","oldRoot":"${oldCleaning.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}","newRoot":"${newCleaning.toAbsolutePath().normalize().toString().replace("\\", "\\\\")}","whitelist":["$seg"]}"""
            db.mangaQueries.upsertPref("download.relocateState", payload)

            DownloadManager(db = db, rootDir = newCleaning, libraryRepository = repository, pagesOf = ::pagesOf, fetchPage = ::fetchPage)
            assertFalse(Files.exists(oldCleaning.resolve(seg)), "CLEANING_OLD 恢复必须续清旧根白名单目录")
            assertTrue(Files.isRegularFile(oldForeign), "CLEANING_OLD 恢复不得触碰旧根旁路文件")
            assertEquals("", db.mangaQueries.selectPref("download.relocateState").executeAsOneOrNull().orEmpty())
        } finally {
            oldCleaning.toFile().deleteRecursively()
            newCleaning.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocate blocks resumeAll and resumeTask during migration and rolls back empty-cache pref failure cleanly`() = runBlocking {
        importManga()
        // 子场景 1：空缓存迁移持久化失败时，返回配置保存失败文案且回滚清理新根标记文件
        val emptyFailTarget = Files.createTempDirectory("gamanga-dl-empty-pref-fail-")
        try {
            val dmEmpty = DownloadManager(
                db = db,
                rootDir = rootDir,
                libraryRepository = repository,
                pagesOf = ::pagesOf,
                fetchPage = ::fetchPage,
                persistRootPath = { throw java.io.IOException("simulated empty pref failure") },
            )
            val err = dmEmpty.relocate(emptyFailTarget)
            assertNotNull(err)
            assertTrue(err.contains("无法保存新的缓存路径配置"), "空缓存持久化失败应返回配置保存失败文案，实际：$err")
            assertFalse(Files.exists(emptyFailTarget.resolve(".gamanga-downloads")), "回滚后应清理新建的标记文件")
            assertFalse(Files.exists(emptyFailTarget.resolve(".gamanga-owned-dirs.json")), "回滚后应清理新建的归属清单")
        } finally {
            emptyFailTarget.toFile().deleteRecursively()
        }

        // 子场景 2：迁移进行期间调用 resumeAll / resumeTask 不得并发启动下载写入旧根
        val copyEntered = java.util.concurrent.CountDownLatch(1)
        val releaseCopy = java.util.concurrent.CountDownLatch(1)
        val fetchDuringRelocate = AtomicInteger(0)
        val inRelocate = java.util.concurrent.atomic.AtomicBoolean(false)
        val targetRoot = Files.createTempDirectory("gamanga-dl-relocate-isolate-")
        try {
            val dm = DownloadManager(
                db = db,
                rootDir = rootDir,
                libraryRepository = repository,
                pagesOf = { _, _ -> listOf(PageImage("https://img.example/0.jpg")) },
                fetchPage = { _, _ ->
                    if (inRelocate.get()) fetchDuringRelocate.incrementAndGet()
                    "bytes".toByteArray()
                },
                copyDirectory = { src, dst ->
                    copyEntered.countDown()
                    releaseCopy.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    check(app.gamanga.desktop.core.SafeFileOps.copyTreeSafelyNoFollow(src, dst))
                },
            )
            dm.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
            awaitIdle(dm)

            // 入队第二个暂停章节，用于测试迁移期间 resumeAll/resumeTask 隔离
            dm.pauseAll()
            dm.enqueue("komga:228", listOf(SourceChapter(id = "287", name = "287", index = 1)))
            val task2Id = DownloadManager.chapterLocalId("komga:228", "287")

            inRelocate.set(true)
            val relocateThread = Thread {
                runBlocking { assertNull(dm.relocate(targetRoot)) }
            }.apply { start() }

            assertTrue(copyEntered.await(5, java.util.concurrent.TimeUnit.SECONDS), "应进入迁移复制阶段")
            dm.resumeTask(task2Id)
            dm.resumeAll()
            delay(150)
            assertEquals(0, fetchDuringRelocate.get(), "迁移期间调用 resumeTask/resumeAll 不得启动并发下载")

            inRelocate.set(false)
            releaseCopy.countDown()
            relocateThread.join(5_000)
            assertFalse(relocateThread.isAlive, "迁移线程应正常结束")

            // 迁移完成后手动恢复任务应落到新根
            dm.resumeAll()
            awaitIdle(dm)
            assertEquals(DownloadStatus.COMPLETED, dm.tasks.value[task2Id]?.status)
            assertTrue(
                targetRoot.resolve(DownloadManager.sanitizePathSegment("komga:228"))
                    .resolve("287").resolve("0000.jpg").toFile().isFile,
                "迁移后恢复的任务必须落盘到新根目录",
            )
        } finally {
            releaseCopy.countDown()
            targetRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `clearAllCache waits for in-flight download cleanup before deleting root`() = runBlocking {
        importManga()
        val entered = CompletableDeferred<Unit>()
        val cleanupFinished = java.util.concurrent.atomic.AtomicBoolean(false)
        val dm = DownloadManager(
            db = db,
            rootDir = rootDir,
            libraryRepository = repository,
            pagesOf = { _, _ -> listOf(PageImage("https://img.example/0.jpg")) },
            fetchPage = { _, _ ->
                entered.complete(Unit)
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    Thread.sleep(150)
                    cleanupFinished.set(true)
                }
            },
        )
        dm.enqueue("komga:228", listOf(SourceChapter(id = "286", name = "286", index = 0)))
        withTimeout(5_000) { entered.await() }

        assertTrue(dm.clearAllCache())
        assertTrue(cleanupFinished.get(), "clearAllCache 必须等待在途协程退出收尾后再完成清理")
        assertTrue(dm.tasks.value.isEmpty())
        assertFalse(Files.exists(rootDir.resolve(DownloadManager.sanitizePathSegment("komga:228"))))
    }
}
