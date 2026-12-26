package app.gamanga.desktop.source

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.DownloadStatus
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.data.backup.isDeviceLocalPrefKey
import app.gamanga.desktop.data.backup.parseBackupSnapshotJson
import app.gamanga.desktop.data.decodeUpdateFeedJson
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceArchitectureV2Test {

    @AfterTest
    fun cleanup() {
        SourceRegistry.clearDynamicForTest()
        SourceGuardRegistry.clearAllForTest()
        BrowserNavPacerRegistry.clearAllForTest()
    }

    @Test
    fun sourceIdNormalizationPluginValidationAndColonSafeParsing() {
        assertEquals(SourceId.LOCAL, SourceId.parse("local"))
        assertEquals(SourceId.KOMGA, SourceId.parse("  Komga  "))
        assertEquals(SourceId.UNKNOWN, SourceId.parse("unknown"))
        assertNull(SourceId.parse("   "))

        val pluginId = SourceId.plugin("My_Ext-1.0")
        assertEquals("plugin:my_ext-1.0", pluginId.raw)
        assertTrue(pluginId.isPlugin)
        assertEquals("my_ext-1.0", pluginId.pluginKey)
        assertEquals("plugin:my_ext-1.0:comic-42", pluginId.mangaIdOf("comic-42"))
        assertEquals(pluginId, SourceId.fromMangaId("plugin:my_ext-1.0:comic-42"))
        assertEquals(pluginId, SourceId.fromMangaId("PLUGIN:My_Ext-1.0:comic:sub:42"))
        assertEquals(SourceId.parse("LEGACY_CUSTOM"), SourceId.parse("LEGACY_CUSTOM"))
        assertEquals(SourceId("legacy_custom"), SourceId.fromMangaId("legacy_custom:abc"))
        assertNull(SourceId.fromMangaId("plugin:only-key"))
        assertNull(SourceId.fromMangaId("plugin:only-key:"))
        assertNull(SourceId.parse("plugin:"))
        assertNull(SourceId.parse("plugin:a:b"))
        assertNull(SourceId.fromMangaId("no-colon"))
        assertFalse(SourceId.isValidPluginKey("bad:key"))
        assertFalse(SourceId.isValidPluginKey("bad/key"))
        assertTrue(SourceId.isValidPluginKey("  ok_key-1  "))
    }

    @Test
    fun sourceRegistryDynamicLifecycleUnknownPlaceholderAndStrictGuard() {
        val pluginId = SourceId.plugin("sample_demo")
        assertFalse(SourceRegistry.isKnownAndInstalled(pluginId))
        val missing = SourceRegistry.descriptorOf(pluginId)
        assertFalse(missing.installed)
        assertFalse(missing.capabilities.supportsOnlineSearch)
        assertFalse(missing.capabilities.download.supported)
        assertTrue(missing.capabilities.refresh.skipBatchChapterRefresh)
        assertTrue(missing.capabilities.refresh.skipBatchHealthCheck)

        val adapter = object : SourceAdapter {
            override val id: SourceId = pluginId
            override val displayName: String = "示例插件"
            override val capabilities: SourceCapabilities = SourceCapabilities(
                imageTicketHeader = "X-Sample-Ticket",
                matchDomainHints = setOf("sample-manga.example"),
            )

            override fun mangaWebUrl(sourceMangaId: String): String = "https://sample-manga.example/c/$sourceMangaId"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }

        SourceRegistry.registerDynamic(adapter)
        assertTrue(SourceRegistry.isKnownAndInstalled(pluginId))
        assertEquals("示例插件", SourceRegistry.displayNameOf(pluginId))
        assertEquals("https://sample-manga.example/c/99", browserUrl(pluginId, "99"))
        assertEquals(pluginId, SourceRegistry.inferSourceId("https://cdn.sample-manga.example/1.jpg"))
        assertEquals(pluginId, SourceRegistry.inferSourceId("https://other.example/1.jpg", mapOf("X-Sample-Ticket" to "abc")))

        SourceRegistry.setStrictGuardOverride(pluginId, true)
        val guarded = SourceRegistry.capabilitiesOf(pluginId)
        assertTrue(guarded.guardEnabled)
        assertEquals(1, guarded.download.maxParallelChapters)
        assertEquals(2, guarded.download.maxParallelPages)
        assertTrue(guarded.reader.compactPrefetchOnly)
        assertEquals(1, guarded.search.maxFallbackRetries)
        assertEquals(1, guarded.search.maxMigrationPreviewCandidates)
        assertTrue(guarded.refresh.skipBatchChapterRefresh)
        assertTrue(guarded.refresh.skipBatchHealthCheck)

        assertTrue(SourceRegistry.unregisterDynamic(pluginId))
        assertFalse(SourceRegistry.isKnownAndInstalled(pluginId))
        assertNull(browserUrl(pluginId, "99"))
    }

    @Test
    fun sourceGuardAndNavPacerIsolateSourcesAndPersistState() = runBlocking {
        var now = 1_000L
        val pluginA = SourceId.plugin("guard_a")
        val pluginB = SourceId.plugin("guard_b")
        val futureUntil = System.currentTimeMillis() + 60_000L
        val store = mutableMapOf(SourceGuardRegistry.prefKeyFor(pluginA) to "SHORT|$futureUntil")
        SourceGuardRegistry.installStorage(
            load = { store[it] },
            save = { key, value ->
                if (value == null) store.remove(key) else store[key] = value
            },
        )
        val restoredA = SourceGuardRegistry.guardFor(pluginA).current()
        assertNotNull(restoredA)
        assertEquals(SourceRestrictionKind.SHORT, restoredA.kind)
        assertNull(SourceGuardRegistry.current(pluginB))

        val guardA = SourceGuard(pluginA, displayNameProvider = { "A" }, clock = { now })
        val guardB = SourceGuard(pluginB, displayNameProvider = { "B" }, clock = { now })
        guardA.report(SourceRestrictionKind.SHORT, waitSeconds = 120)
        assertNotNull(guardA.current())
        assertNull(guardB.current())
        guardA.report(SourceRestrictionKind.SHORT, waitSeconds = 30)
        assertEquals(121_000L, guardA.current()?.until)

        val slept = mutableListOf<Long>()
        val pacerA = BrowserNavPacer(
            sourceId = pluginA,
            minIntervalMs = 500L,
            jitterMaxMs = 0L,
            windowMs = 10_000L,
            maxPerWindow = 5,
            clock = { now },
            sleep = { ms ->
                slept += ms
                now += ms
            },
        )
        val pacerB = BrowserNavPacer(
            sourceId = pluginB,
            minIntervalMs = 500L,
            jitterMaxMs = 0L,
            windowMs = 10_000L,
            maxPerWindow = 5,
            clock = { now },
            sleep = { ms ->
                slept += ms
                now += ms
            },
        )
        pacerA.acquire()
        pacerB.acquire()
        assertTrue(slept.isEmpty())
        pacerA.acquire()
        assertEquals(listOf(500L), slept)
    }

    @Test
    fun legacyPitfallsUnknownSourcePreservedAcrossRepoFeedHistoryLinksBackupAndDownload() = runBlocking {
        val tempDir = Files.createTempDirectory("gamanga-v2-arch-").toFile()
        try {
            val dbFile = tempDir.toPath().resolve("test.db")
            val db = GamangaDatabaseFactory.create(dbFile)
            val repo = LibraryRepository(db)

            val unknownId = SourceId.plugin("removed_ext")
            val mangaId = unknownId.mangaIdOf("book-7")
            db.mangaQueries.insertManga(
                id = mangaId,
                title = "历史插件书",
                source = unknownId.raw,
                sourceMangaId = "book-7",
                coverUrl = null,
                coverColorHex = null,
                author = "作者",
                addedAt = 100L,
            )

            val shelf = repo.shelfItems.first { it.isNotEmpty() }
            assertEquals(1, shelf.size)
            assertEquals(unknownId, shelf.first().entry.source)
            assertEquals(unknownId, repo.entryById(mangaId)?.source)
            assertTrue(repo.mangaMetadataSnapshot().containsKey(mangaId))

            repo.saveMangaMetaOverride(
                mangaId = "plugin:ghost_ext:book-9",
                customTitle = "仅覆写",
                customAuthor = null,
                customDescription = null,
                customYear = null,
            )
            assertEquals(
                SourceId.plugin("ghost_ext").raw,
                db.mangaQueries.selectMangaById("plugin:ghost_ext:book-9").executeAsOne().source,
            )

            val feed = decodeUpdateFeedJson(
                """[{"mangaId":"$mangaId","title":"历史插件书","source":"${unknownId.raw}","sourceMangaId":"book-7","addedCount":1,"detectedAt":123}]"""
            )
            assertEquals(1, feed.size)
            assertEquals(unknownId, feed.first().source)

            val decodedHistory = BrowseHistoryStore.decode(
                """[{"source":"${unknownId.raw}","sourceMangaId":"book-7","title":"历史插件书","visitedAt":123}]"""
            )
            assertEquals(listOf(BrowseHistoryEntry(unknownId, "book-7", "历史插件书", visitedAt = 123)), decodedHistory)

            assertNull(browserUrl(SourceId.LOCAL, "x"))
            assertNull(browserUrl(SourceId.KOMGA, "x"))
            assertNull(browserUrl(SourceId.KAVITA, "x"))
            assertNull(browserUrl(SourceId.OPDS, "x"))
            assertNull(browserUrl(unknownId, "book-7"))
            assertEquals("", SourceConfig.apiBaseUrl(SourceId.LOCAL))
            val guardedPlugin = SourceId.plugin("strict_demo")
            assertTrue(isDeviceLocalPrefKey("source.guard.state.${guardedPlugin.raw}"))
            assertTrue(isDeviceLocalPrefKey("source.detail.lastRefresh.${guardedPlugin.raw}.${guardedPlugin.mangaIdOf("1")}"))

            repo.setSourceDownloadOptInAllowed(guardedPlugin, true)
            assertTrue(repo.isSourceDownloadOptInAllowed(guardedPlugin))
            repo.setSourceDownloadOptInAllowed(guardedPlugin, false)
            assertFalse(repo.isSourceDownloadOptInAllowed(guardedPlugin))

            val parsedSnapshot = parseBackupSnapshotJson(
                """{"format":"${BackupManager.FORMAT_NAME}","version":1,"exportedAt":1,"manga":[{"id":"${unknownId.mangaIdOf("1")}","title":"无源字段","sourceMangaId":"1"},{"id":"plain-id","title":"彻底未知"}]}"""
            )
            assertEquals(unknownId.raw, parsedSnapshot.manga[0].source)
            assertEquals(SourceId.UNKNOWN.raw, parsedSnapshot.manga[1].source)

            val dm = DownloadManager(db = db, rootDir = tempDir.toPath().resolve("dl"))
            dm.enqueue(
                mangaId = mangaId,
                chapters = listOf(SourceChapter("c1", "第1话", 0)),
                mangaTitle = "历史插件书",
            )
            assertTrue(dm.tasks.value.isEmpty())

            val strictPlugin = SourceId.plugin("strict_ext")
            val strictAdapter = object : SourceAdapter {
                override val id: SourceId = strictPlugin
                override val displayName: String = "高风控插件"
                override val capabilities: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE.withStrictGuard()
                override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
                override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
            }
            SourceRegistry.registerDynamic(strictAdapter)
            val dmStrict = DownloadManager(
                db = db,
                rootDir = tempDir.toPath().resolve("dl-strict"),
                maxParallelChapters = 2,
                pagesOf = { _, _ ->
                    delay(40L)
                    listOf(PageImage("https://example.com/1.jpg"))
                },
                fetchPage = { _, _ -> byteArrayOf(1, 2, 3) },
            )
            val strictMangaId = strictPlugin.mangaIdOf("m1")
            db.mangaQueries.insertManga(
                id = strictMangaId,
                title = "风控测试",
                source = strictPlugin.raw,
                sourceMangaId = "m1",
                coverUrl = null,
                coverColorHex = null,
                author = null,
                addedAt = 200L,
            )
            SourceGuardRegistry.report(strictPlugin, SourceRestrictionKind.SHORT, waitSeconds = 60)
            dmStrict.enqueue(
                mangaId = strictMangaId,
                chapters = listOf(SourceChapter("c1", "1", 0), SourceChapter("c2", "2", 1)),
                mangaTitle = "风控测试",
            )
            delay(60L)
            assertTrue(dmStrict.tasks.value.values.all { it.status == DownloadStatus.QUEUED })
            assertEquals(SourceId.plugin("strict_ext"), DownloadManager.sourceIdOf(strictPlugin.mangaIdOf("m1")))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
