package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryWatcher
import app.gamanga.desktop.data.LocalWatcherState
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.data.PrefsReloadListener
import app.gamanga.desktop.data.ScanIgnoreRules
import app.gamanga.desktop.data.SearchHistoryStore
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.RateLimiterRegistry
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimeConfigReloadTest {

    private fun newDb(): GamangaDatabase {
        val props = Properties().apply {
            put("foreign_keys", "true")
            put("busy_timeout", "5000")
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, props)
        GamangaDatabase.Schema.create(driver)
        return GamangaDatabase(driver)
    }

    @Test
    fun setPrefsBatch_separatesPersistenceFromRuntimeSideEffects() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val dlRoot = Files.createTempDirectory("gamanga-reload-dl-")
        val prevRateLimit = RateLimiterRegistry.enabled
        try {
            RateLimiterRegistry.enabled = true
            val downloadManager = DownloadManager(
                db = db,
                rootDir = dlRoot,
                libraryRepository = repo,
                maxParallelChapters = 2,
            )

            // 仅事务写入值，不触发运行期服务副作用
            val changedKeys = repo.setPrefsBatch(
                mapOf(
                    LibraryRepository.PREF_DOWNLOAD_CONCURRENCY to "6",
                    LibraryRepository.PREF_RATE_LIMIT_ENABLED to "0",
                )
            )
            assertEquals(
                setOf(
                    LibraryRepository.PREF_DOWNLOAD_CONCURRENCY,
                    LibraryRepository.PREF_RATE_LIMIT_ENABLED,
                ),
                changedKeys,
            )
            assertEquals("6", repo.getPref(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY))
            assertEquals(2, downloadManager.maxParallelChapters(), "仅持久化值时不应提前改写运行期并发上限")
            assertTrue(RateLimiterRegistry.enabled, "仅持久化值时不应提前改写全局限速开关")

            // 显式按变更键派发运行期热刷新
            val applied = applyRuntimeConfigChanges(repo, changedKeys)
            assertEquals(listOf("rateLimiter"), applied)
            assertEquals(6, downloadManager.maxParallelChapters())
            assertFalse(RateLimiterRegistry.enabled)
        } finally {
            RateLimiterRegistry.enabled = prevRateLimit
            dlRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun applyRuntimeConfigChanges_routesByChangedKeysAndSkipsEmptySet() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val invoked = mutableListOf<String>()
        val listenerEvents = mutableListOf<Set<String>?>()
        val listener = PrefsReloadListener { _, keys -> listenerEvents += keys }
        repo.registerPrefsReloadListener(listener)

        val testBindings = listOf(
            RuntimeConfigBinding(
                name = "alpha",
                matches = { it == null || "pref.alpha" in it },
                apply = { _, _ -> invoked += "alpha" },
            ),
            RuntimeConfigBinding(
                name = "beta",
                matches = { it == null || "pref.beta" in it },
                apply = { _, _ -> invoked += "beta" },
            ),
        )

        assertEquals(emptyList(), applyRuntimeConfigChanges(repo, emptySet(), testBindings))
        assertTrue(invoked.isEmpty())
        assertTrue(listenerEvents.isEmpty())

        assertEquals(listOf("alpha"), applyRuntimeConfigChanges(repo, setOf("pref.alpha"), testBindings))
        assertEquals(listOf("alpha"), invoked)
        assertEquals(listOf<Set<String>?>(setOf("pref.alpha")), listenerEvents)

        invoked.clear()
        listenerEvents.clear()
        assertEquals(listOf("alpha", "beta"), applyRuntimeConfigChanges(repo, null, testBindings))
        assertEquals(listOf("alpha", "beta"), invoked)
        assertEquals(listOf<Set<String>?>(null), listenerEvents)
    }

    @Test
    fun importSettingsJson_hotReloadsWatcherToggleAndDownloadConcurrency() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val localRoot = Files.createTempDirectory("gamanga-reload-local-")
        val dlRoot = Files.createTempDirectory("gamanga-reload-dl-")
        val prevRateLimit = RateLimiterRegistry.enabled
        val prevMaxBytes = PageDiskCache.maxBytes()
        try {
            repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, localRoot.toAbsolutePath().toString())
            repo.setPref(LocalLibraryWatcher.PREF_ENABLED, "1")
            LocalLibraryWatcher.start(repo)
            assertTrue(LocalLibraryWatcher.isWatchingLocalRoot(localRoot))
            assertTrue(LocalLibraryWatcher.enabled.value)

            val downloadManager = DownloadManager(
                db = db,
                rootDir = dlRoot,
                libraryRepository = repo,
                maxParallelChapters = 2,
            )

            // 导入关闭监听、调整并发数为 5、关闭限速、设置磁盘缓存 768 MiB
            val disableJson = SettingsConfigCodec.encodeSettingsJson(
                mapOf(
                    LocalLibraryWatcher.PREF_ENABLED to "0",
                    LibraryRepository.PREF_DOWNLOAD_CONCURRENCY to "5",
                    LibraryRepository.PREF_RATE_LIMIT_ENABLED to "0",
                    PageDiskCache.PREF_MAX_MB to "768",
                )
            )
            SettingsConfigCodec.importToRepository(repo, disableJson)

            assertEquals(LocalWatcherState.STOPPED, LocalLibraryWatcher.status.value.state)
            assertFalse(LocalLibraryWatcher.isWatchingLocalRoot(localRoot))
            assertFalse(LocalLibraryWatcher.enabled.value)
            assertEquals(5, downloadManager.maxParallelChapters())
            assertFalse(RateLimiterRegistry.enabled)
            assertEquals(768L * 1024L * 1024L, PageDiskCache.maxBytes())

            // 导入重新开启监听并更新忽略规则
            val enableJson = SettingsConfigCodec.encodeSettingsJson(
                mapOf(
                    LocalLibraryWatcher.PREF_ENABLED to "1",
                    ScanIgnoreRules.PREF_SCAN_IGNORE_RULES to "draft/*",
                )
            )
            SettingsConfigCodec.importToRepository(repo, enableJson)

            assertTrue(LocalLibraryWatcher.isWatchingLocalRoot(localRoot))
            assertTrue(LocalLibraryWatcher.enabled.value)

            // 恢复存储分节默认设置：并发回默认 3、监听开启、磁盘缓存回默认上限
            SettingsSectionDefaults.resetStorage(repo)
            assertEquals(3, downloadManager.maxParallelChapters())
            assertTrue(LocalLibraryWatcher.enabled.value)
            assertTrue(LocalLibraryWatcher.isWatchingLocalRoot(localRoot))
            assertEquals(PageDiskCache.DEFAULT_MAX_MB.toLong() * 1024L * 1024L, PageDiskCache.maxBytes())
        } finally {
            LocalLibraryWatcher.stop()
            RateLimiterRegistry.enabled = prevRateLimit
            PageDiskCache.setMaxBytes(prevMaxBytes)
            localRoot.toFile().deleteRecursively()
            dlRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun restoreBackup_hotReloadsWatcherConcurrencyAndHistoriesWithoutStaleOverwrite() = runTest {
        val localRoot = Files.createTempDirectory("gamanga-restore-local-")
        val dlRoot = Files.createTempDirectory("gamanga-restore-dl-")
        try {
            // 源库：关闭监听、并发 4、带浏览历史与搜索历史
            val srcDb = newDb()
            val srcRepo = LibraryRepository(srcDb)
            srcRepo.setPref(LocalLibraryWatcher.PREF_ENABLED, "0")
            srcRepo.setPref(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY, "4")
            srcRepo.setPref(
                LibraryRepository.PREF_BROWSE_HISTORY,
                BrowseHistoryStore.encode(
                    listOf(
                        BrowseHistoryEntry(SourceType.KOMIIC, "restored-1", "恢复作品一", visitedAt = 2_000L),
                        BrowseHistoryEntry(SourceType.KOMIIC, "restored-2", "恢复作品二", visitedAt = 1_000L),
                    )
                ),
            )
            srcRepo.setPref(
                LibraryRepository.PREF_SEARCH_HISTORY,
                SearchHistoryStore.encode(listOf("恢复关键词A", "恢复关键词B")),
            )
            val backupZip = BackupManager(srcDb, srcRepo).exportBackup()

            // 目标库：已启动监听、并发 2，且浏览/搜索历史 Store 均已常驻内存并持有旧快照
            val dstDb = newDb()
            val dstRepo = LibraryRepository(dstDb)
            dstRepo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, localRoot.toAbsolutePath().toString())
            dstRepo.setPref(LocalLibraryWatcher.PREF_ENABLED, "1")
            LocalLibraryWatcher.start(dstRepo)
            assertTrue(LocalLibraryWatcher.isWatchingLocalRoot(localRoot))

            val dstDownloadManager = DownloadManager(
                db = dstDb,
                rootDir = dlRoot,
                libraryRepository = dstRepo,
                maxParallelChapters = 2,
            )
            val dstBrowseHistory = BrowseHistoryStore(dstRepo)
            val dstSearchHistory = SearchHistoryStore(dstRepo)
            dstBrowseHistory.record(BrowseHistoryEntry(SourceType.KOMIIC, "stale-local", "旧浏览记录"))
            dstSearchHistory.record("旧搜索词")
            assertEquals(listOf("stale-local"), dstBrowseHistory.items.value.map { it.sourceMangaId })
            assertEquals(listOf("旧搜索词"), dstSearchHistory.items.value)

            // 执行恢复：监听、并发数、浏览历史与搜索历史均应即时生效
            BackupManager(dstDb, dstRepo).restoreBackup(backupZip, skipDeviceLocalPrefs = true)

            assertEquals(LocalWatcherState.STOPPED, LocalLibraryWatcher.status.value.state)
            assertFalse(LocalLibraryWatcher.isWatchingLocalRoot(localRoot))
            assertFalse(LocalLibraryWatcher.enabled.value)
            assertEquals(4, dstDownloadManager.maxParallelChapters())
            assertEquals(
                listOf("restored-1", "restored-2"),
                dstBrowseHistory.items.value.map { it.sourceMangaId },
            )
            assertEquals(
                listOf("恢复关键词A", "恢复关键词B"),
                dstSearchHistory.items.value,
            )

            // 恢复后再对历史 Store 执行写入：必须保留恢复条目，严禁被旧内存快照回盖
            dstBrowseHistory.record(BrowseHistoryEntry(SourceType.KOMIIC, "post-restore-new", "恢复后新作"))
            dstSearchHistory.record("恢复后新词")

            assertEquals(
                listOf("post-restore-new", "restored-1", "restored-2"),
                dstBrowseHistory.items.value.map { it.sourceMangaId },
            )
            assertEquals(
                listOf("post-restore-new", "restored-1", "restored-2"),
                BrowseHistoryStore.decode(dstRepo.getPref(LibraryRepository.PREF_BROWSE_HISTORY))
                    .map { it.sourceMangaId },
            )
            assertEquals(
                listOf("恢复后新词", "恢复关键词A", "恢复关键词B"),
                dstSearchHistory.items.value,
            )
            assertEquals(
                listOf("恢复后新词", "恢复关键词A", "恢复关键词B"),
                SearchHistoryStore.decode(dstRepo.getPref(LibraryRepository.PREF_SEARCH_HISTORY)),
            )
        } finally {
            LocalLibraryWatcher.stop()
            localRoot.toFile().deleteRecursively()
            dlRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun historyStores_explicitReplaceMergeAndReloadEntryPoints() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val browse = BrowseHistoryStore(repo)
        val search = SearchHistoryStore(repo)

        browse.replaceAll(
            listOf(
                BrowseHistoryEntry(SourceType.KOMIIC, "a", "A", visitedAt = 100L),
                BrowseHistoryEntry(SourceType.KOMIIC, "b", "B", visitedAt = 300L),
            )
        )
        assertEquals(listOf("b", "a"), browse.items.value.map { it.sourceMangaId })

        browse.mergeWith(
            listOf(
                BrowseHistoryEntry(SourceType.KOMIIC, "a", "A-newer", visitedAt = 500L),
                BrowseHistoryEntry(SourceType.KOMIIC, "c", "C", visitedAt = 200L),
            )
        )
        assertEquals(listOf("a", "b", "c"), browse.items.value.map { it.sourceMangaId })
        assertEquals("A-newer", browse.items.value.first().title)

        // 模拟外部直接写库后显式重载
        repo.setPref(
            LibraryRepository.PREF_BROWSE_HISTORY,
            BrowseHistoryStore.encode(listOf(BrowseHistoryEntry(SourceType.KOMIIC, "ext", "External", visitedAt = 999L))),
        )
        browse.reloadFromRepository()
        assertEquals(listOf("ext"), browse.items.value.map { it.sourceMangaId })

        search.replaceAll(listOf("One", "two", "ONE"))
        assertEquals(listOf("One", "two"), search.items.value)
        search.mergeWith(listOf("Three", "two"))
        assertEquals(listOf("Three", "two", "One"), search.items.value)

        repo.setPref(LibraryRepository.PREF_SEARCH_HISTORY, SearchHistoryStore.encode(listOf("ExternalKw")))
        search.reloadFromRepository()
        assertEquals(listOf("ExternalKw"), search.items.value)
    }
}
