package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.backup.SettingsSectionDefaults
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.ReadingProgress
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LocalLibraryWatcherTest {

    private lateinit var db: GamangaDatabase
    private val tempDirs = mutableListOf<Path>()

    @BeforeTest
    fun setup() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        db = GamangaDatabase(driver)
    }

    @AfterTest
    fun tearDown() {
        LocalLibraryWatcher.stop()
        tempDirs.forEach { dir ->
            runCatching { dir.toFile().deleteRecursively() }
        }
        tempDirs.clear()
    }

    private fun newTempDir(prefix: String): Path =
        Files.createTempDirectory(prefix).also { tempDirs.add(it) }

    private fun samplePng(): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)

    private fun buildValidCbzBytes(vararg entryNames: String): ByteArray {
        val names = if (entryNames.isEmpty()) arrayOf("001.png") else entryNames
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            names.forEachIndexed { idx, entryName ->
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(samplePng() + byteArrayOf(idx.toByte()))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (check()) return
            Thread.sleep(40L)
        }
        assertTrue(check(), "等待实时监听条件超时（>${timeoutMs}ms）")
    }

    @Test
    fun `watcher skips UNC path and ignores temp files`() {
        val repo = LibraryRepository(db)
        val statuses = CopyOnWriteArrayList<LocalWatcherStatus>()
        val uncSession = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = Path.of("\\\\nas-server\\manga"),
            onStatusChanged = { statuses += it },
        )
        uncSession.start()
        assertEquals(LocalWatcherState.SKIPPED_NETWORK, statuses.last().state)
        assertTrue(LocalLibraryTransfer.isUncPath(Path.of("\\\\nas-server\\manga")))
        assertFalse(LocalLibraryTransfer.isUncPath(Path.of("C:\\Manga")))
    }

    @Test
    fun `watcher detects new manga directory and new chapter without locking subdirectories`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-new")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root.toString())

        val statuses = CopyOnWriteArrayList<LocalWatcherStatus>()
        val events = CopyOnWriteArrayList<LocalWatcherSyncEvent>()
        val session = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = root,
            debounceMs = 150L,
            maxWaitMs = 500L,
            onStatusChanged = { statuses += it },
            onSynced = { events += it },
        )
        session.start()
        try {
            assertEquals(LocalWatcherState.RUNNING, statuses.last().state)

            // 1. 放入新漫画并等待自动入库
            val mangaDir = root.resolve("测试漫画")
            val ch1 = mangaDir.resolve("第 1 话")
            Files.createDirectories(ch1)
            Files.write(ch1.resolve("001.png"), samplePng())

            awaitCondition {
                events.isNotEmpty() &&
                    repo.localLibraryItems.value.any { it.shelfItem.entry.title == "测试漫画" }
            }
            val addedItem = repo.localLibraryItems.value.first { it.shelfItem.entry.title == "测试漫画" }
            val mangaId = addedItem.shelfItem.entry.id
            assertFalse(addedItem.inShelf)
            assertEquals(1, addedItem.chapterCount)

            // 2. 加入书架并写入进度，再新增第 2 话，验证无损更新
            repo.restoreToLibrary(listOf(mangaId))
            val firstCh = repo.chaptersOf(mangaId).first()
            repo.saveProgress(ReadingProgress(mangaId, firstCh.id, page = 3, totalPages = 10))

            val eventsBeforeCh2 = events.size
            val ch2 = mangaDir.resolve("第 2 话")
            Files.createDirectories(ch2)
            Files.write(ch2.resolve("001.png"), samplePng())

            awaitCondition {
                events.size > eventsBeforeCh2 &&
                    repo.localLibraryItems.value.firstOrNull { it.shelfItem.entry.id == mangaId }?.chapterCount == 2
            }
            val updatedItem = repo.localLibraryItems.value.first { it.shelfItem.entry.id == mangaId }
            assertTrue(updatedItem.inShelf)
            assertEquals(3, repo.progressOf(mangaId)?.page)

            // 3. Windows 无子目录锁回归：监听运行中可直接重命名与删除子目录
            val renamedDir = root.resolve("测试漫画_改名")
            Files.move(mangaDir, renamedDir)
            assertTrue(Files.isDirectory(renamedDir))
            assertTrue(renamedDir.toFile().deleteRecursively())
            assertFalse(Files.exists(renamedDir))

            // 4. 删除源文件仅触发 missingHint，绝不删除数据库记录或阅读进度
            awaitCondition {
                events.any { it.missingHintCount > 0 }
            }
            assertNotNull(repo.localLibraryItems.value.firstOrNull { it.shelfItem.entry.id == mangaId })
            assertEquals(3, repo.progressOf(mangaId)?.page)
        } finally {
            session.stop()
        }
    }

    @Test
    fun `watcher respects ignored paths and scan ignore rules`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-ignore")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root.toString())
        repo.setPref(ScanIgnoreRules.PREF_SCAN_IGNORE_RULES, "*.skipdir\nregex:^\\[草稿\\].*")

        val ignoredManga = root.resolve("已忽略漫画")
        Files.createDirectories(ignoredManga.resolve("第 1 话"))
        Files.write(ignoredManga.resolve("第 1 话/001.png"), samplePng())
        repo.addIgnoredLocalPaths(listOf(ignoredManga))

        val session = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = root,
            debounceMs = 150L,
            maxWaitMs = 500L,
        )
        session.start()
        try {
            // 触发已忽略路径修改 + 正则排除目录 + 临时下载文件
            Files.write(ignoredManga.resolve("第 1 话/002.png"), samplePng())
            val draftDir = root.resolve("[草稿]分镜/第 1 话")
            Files.createDirectories(draftDir)
            Files.write(draftDir.resolve("001.png"), samplePng())
            Files.write(root.resolve("downloading.cbz.part"), byteArrayOf(1, 2, 3))

            // 放入一个合法漫画作为对照栅栏
            val validDir = root.resolve("正常作品/第 1 话")
            Files.createDirectories(validDir)
            Files.write(validDir.resolve("001.png"), samplePng())

            awaitCondition {
                repo.localLibraryItems.value.any { it.shelfItem.entry.title == "正常作品" }
            }
            val titles = repo.localLibraryItems.value.map { it.shelfItem.entry.title }
            assertFalse("已忽略漫画" in titles)
            assertFalse("[草稿]分镜" in titles)
        } finally {
            session.stop()
        }
    }

    @Test
    fun `watcher suppresses self writes and retries empty archive until valid bytes written`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-retry")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root.toString())

        val session = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = root,
            debounceMs = 120L,
            maxWaitMs = 400L,
            retryDelaysMs = listOf(150L, 250L, 400L),
        )
        session.start()
        try {
            // 1. 自写抑制窗口内的目录不自动收录
            val suppressedDir = root.resolve("自写抑制漫画")
            session.suppressPath(suppressedDir, ttlMs = 1_200L)
            Files.createDirectories(suppressedDir.resolve("第 1 话"))
            Files.write(suppressedDir.resolve("第 1 话/001.png"), samplePng())
            runBlocking { delay(350L) }
            assertTrue(repo.localLibraryItems.value.none { it.shelfItem.entry.title == "自写抑制漫画" })

            // 2. 先创建 0 字节 CBZ 触发退避重试，随后写入有效 ZIP 内容后自动补录成功
            val archive = root.resolve("延迟写完.cbz")
            Files.write(archive, ByteArray(0))
            runBlocking { delay(180L) }
            Files.write(archive, buildValidCbzBytes())

            awaitCondition(timeoutMs = 5_000L) {
                repo.localLibraryItems.value.any { it.shelfItem.entry.title == "延迟写完" }
            }

            // 3. 目录型漫画内新增未写完归档（无 ZIP EOCD）时触发退避重试，写完后补录第 2 话
            val dirManga = root.resolve("目录延迟章")
            val ch1 = dirManga.resolve("第 1 话")
            Files.createDirectories(ch1)
            Files.write(ch1.resolve("001.png"), samplePng())
            awaitCondition(timeoutMs = 5_000L) {
                repo.localLibraryItems.value.any { it.shelfItem.entry.title == "目录延迟章" }
            }
            val dirMangaId = repo.localLibraryItems.value.first { it.shelfItem.entry.title == "目录延迟章" }.shelfItem.entry.id
            assertEquals(1, repo.chaptersOf(dirMangaId).size)

            val ch2Archive = dirManga.resolve("第 2 话.cbz")
            Files.write(ch2Archive, ByteArray(32) { 0x50 }) // 模拟尚未写完 EOCD 的半截归档
            runBlocking { delay(220L) }
            Files.write(ch2Archive, buildValidCbzBytes())

            awaitCondition(timeoutMs = 5_000L) {
                repo.localLibraryItems.value.firstOrNull { it.shelfItem.entry.id == dirMangaId }?.chapterCount == 2
            }
        } finally {
            session.stop()
        }
    }

    @Test
    fun `relocateLocalLibraryRoot pauses watcher cleanly and switches to new root`() {
        val repo = LibraryRepository(db)
        val root1 = newTempDir("gamanga-watch-reloc1")
        val root2 = newTempDir("gamanga-watch-reloc2")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root1.toString())

        val book1 = root1.resolve("迁移作品/第 1 话")
        Files.createDirectories(book1)
        Files.write(book1.resolve("001.png"), samplePng())
        LocalLibraryTransfer.scanRootIncrementally(repo, root1)

        LocalLibraryWatcher.start(repo)
        try {
            assertTrue(LocalLibraryWatcher.isWatchingLocalRoot(root1))

            val res = LocalLibraryTransfer.relocateLocalLibraryRoot(repo, root2)
            assertTrue(res.isSuccess)
            assertEquals(1, res.getOrNull())
            assertTrue(LocalLibraryWatcher.isWatchingLocalRoot(root2))

            // 迁库后新根目录能实时检测到新作品
            val book2 = root2.resolve("新根作品/第 1 话")
            Files.createDirectories(book2)
            Files.write(book2.resolve("001.png"), samplePng())
            awaitCondition(timeoutMs = 5_000L) {
                repo.localLibraryItems.value.any { it.shelfItem.entry.title == "新根作品" }
            }
        } finally {
            LocalLibraryWatcher.stop()
        }
    }

    @Test
    fun `watchEnabled pref integrates with settings json allowlist and storage defaults`() {
        val repo = LibraryRepository(db)
        assertTrue(LocalLibraryWatcher.isEnabled(repo))
        assertTrue(LocalLibraryWatcher.PREF_ENABLED in SettingsConfigCodec.ALLOWLIST_KEYS)
        assertEquals("1", SettingsSectionDefaults.storageDefaults[LocalLibraryWatcher.PREF_ENABLED])

        LocalLibraryWatcher.setEnabled(repo, false)
        assertFalse(LocalLibraryWatcher.isEnabled(repo))

        val encoded = SettingsConfigCodec.encodeSettingsJson(mapOf(LocalLibraryWatcher.PREF_ENABLED to "0"))
        val plan = SettingsConfigCodec.decodeSettingsJson(encoded)
        assertEquals("0", plan.accepted[LocalLibraryWatcher.PREF_ENABLED])

        SettingsSectionDefaults.resetStorage(repo)
        assertTrue(LocalLibraryWatcher.isEnabled(repo))
    }

    @Test
    fun `watcher reconciles pre-existing books on start and marks root settled`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-preexisting")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root.toString())

        // Pre-populate a book before watcher starts
        val preDir = root.resolve("预置作品/第 1 话")
        Files.createDirectories(preDir)
        Files.write(preDir.resolve("001.png"), samplePng())

        LocalLibraryWatcher.start(repo)
        try {
            awaitCondition(timeoutMs = 5_000L) {
                LocalLibraryWatcher.isLocalRootSettled(root) &&
                    repo.localLibraryItems.value.any { it.shelfItem.entry.title == "预置作品" }
            }
            assertTrue(LocalLibraryWatcher.isLocalRootSettled(root))
        } finally {
            LocalLibraryWatcher.stop()
        }
    }

    @Test
    fun `overflow rescan detects same-count replacements and routes unready writes to retry queue`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-overflow")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root.toString())

        val archivePath = root.resolve("同数替换单本.cbz")
        Files.write(archivePath, buildValidCbzBytes("001.png"))
        val dirManga = root.resolve("同数替换目录")
        val ch1 = dirManga.resolve("第 1 话")
        Files.createDirectories(ch1)
        Files.write(ch1.resolve("001.png"), samplePng())

        val events = CopyOnWriteArrayList<LocalWatcherSyncEvent>()
        val session = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = root,
            debounceMs = 100L,
            maxWaitMs = 300L,
            retryDelaysMs = listOf(120L, 200L, 350L),
            onSynced = { events += it },
        )
        session.start()
        try {
            awaitCondition(timeoutMs = 5_000L) {
                session.isInitialReconciled &&
                    repo.localLibraryItems.value.size == 2
            }
            val archiveItem = repo.localLibraryItems.value.first { it.shelfItem.entry.title == "同数替换单本" }
            val archiveCh = repo.chaptersOf(archiveItem.shelfItem.entry.id).first()
            assertEquals(1, archiveCh.pageCount)
            repo.saveProgress(ReadingProgress(archiveItem.shelfItem.entry.id, archiveCh.id, page = 1, totalPages = 1))

            // Suppress live watch events to simulate missed events before OVERFLOW
            session.suppressPath(root, ttlMs = 250L)
            Files.write(archivePath, buildValidCbzBytes("001.png", "002.png"))
            Files.write(ch1.resolve("002.png"), samplePng())
            val slowArchive = root.resolve("溢出慢写.cbz")
            Files.write(slowArchive, ByteArray(16) { 0x50 })

            runBlocking { delay(300L) }
            val eventsBeforeOverflow = events.size
            session.triggerOverflowForTesting()

            awaitCondition(timeoutMs = 5_000L) {
                events.size > eventsBeforeOverflow &&
                    repo.chaptersOf(archiveItem.shelfItem.entry.id).firstOrNull()?.pageCount == 2 &&
                    repo.chaptersOf(
                        repo.localLibraryItems.value.first { it.shelfItem.entry.title == "同数替换目录" }.shelfItem.entry.id
                    ).firstOrNull()?.pageCount == 2
            }
            // Reading progress is preserved across replacement
            assertEquals(1, repo.progressOf(archiveItem.shelfItem.entry.id)?.page)
            // Unready archive was not prematurely imported, now finish writing valid bytes
            assertTrue(repo.localLibraryItems.value.none { it.shelfItem.entry.title == "溢出慢写" })
            Files.write(slowArchive, buildValidCbzBytes("001.png"))

            awaitCondition(timeoutMs = 5_000L) {
                repo.localLibraryItems.value.any { it.shelfItem.entry.title == "溢出慢写" }
            }
        } finally {
            session.stop()
        }
    }

    @Test
    fun `stopped or superseded generation blocks late scan from committing or emitting sync events`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-gen-gate")
        repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root.toString())

        val generation = AtomicLong(1L)
        val scanEntered = CountDownLatch(1)
        val releaseScan = CountDownLatch(1)
        val events = CopyOnWriteArrayList<LocalWatcherSyncEvent>()

        val session = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = root,
            debounceMs = 80L,
            maxWaitMs = 250L,
            onSynced = { events += it },
            generationGuard = { generation.get() == 1L },
            stopDrainTimeoutMs = 150L,
            onBeforeScanTarget = { target ->
                if (target.fileName.toString() == "阻塞作品") {
                    scanEntered.countDown()
                    releaseScan.await(5L, TimeUnit.SECONDS)
                }
            },
        )
        session.start()
        try {
            awaitCondition(timeoutMs = 5_000L) { session.isInitialReconciled }

            val blockedDir = root.resolve("阻塞作品/第 1 话")
            Files.createDirectories(blockedDir)
            Files.write(blockedDir.resolve("001.png"), samplePng())

            assertTrue(scanEntered.await(5L, TimeUnit.SECONDS), "expected scan task to reach latch")

            // Supersede generation and stop watcher while scan is blocked in Phase 1
            generation.incrementAndGet()
            val stopStart = System.currentTimeMillis()
            session.stop(drainTimeoutMs = 150L)
            val stopElapsed = System.currentTimeMillis() - stopStart
            assertTrue(stopElapsed < 1_500L, "stop drain should remain bounded (took ${stopElapsed}ms)")

            // Unblock the stale scan thread and verify no stale DB commit or notification occurs
            releaseScan.countDown()
            runBlocking { delay(300L) }

            assertTrue(repo.localLibraryItems.value.none { it.shelfItem.entry.title == "阻塞作品" })
            assertTrue(events.isEmpty())
        } finally {
            releaseScan.countDown()
            session.stop()
        }
    }

    @Test
    fun `watch service registration failure closes created watch service without leaking handle`() {
        val repo = LibraryRepository(db)
        val root = newTempDir("gamanga-watch-reg-fail")
        val closeCount = AtomicInteger(0)
        val statuses = CopyOnWriteArrayList<LocalWatcherStatus>()

        val spyWatchService = object : WatchService {
            override fun close() {
                closeCount.incrementAndGet()
            }
            override fun poll(): WatchKey? = null
            override fun poll(timeout: Long, unit: TimeUnit): WatchKey? = null
            override fun take(): WatchKey = throw UnsupportedOperationException()
        }

        val session = LocalDirectoryWatcherSession(
            repository = repo,
            watchedRoot = root,
            onStatusChanged = { statuses += it },
            watchServiceFactory = { spyWatchService },
            watchRegistrar = { _, _ -> throw IOException("simulated register failure") },
        )

        session.start()
        assertEquals(1, closeCount.get())
        assertEquals(LocalWatcherState.ERROR, statuses.last().state)
        assertFalse(statuses.last().initialReconciled)
    }
}
