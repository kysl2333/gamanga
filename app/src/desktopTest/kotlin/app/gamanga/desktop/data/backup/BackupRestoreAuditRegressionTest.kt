package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavException
import app.gamanga.desktop.data.joinRelativePath
import app.gamanga.desktop.data.joinUrl
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import java.net.InetSocketAddress
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BackupRestoreAuditRegressionTest {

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
    fun webDavRelativePathAndSingleEncoding_handlesSpacesChineseAndPercent() = runTest {
        val rel = joinRelativePath("/Backups/./中文 目录/", "../备份 (1) 100%.zip")
        assertEquals("Backups/中文 目录/备份 (1) 100%.zip", rel)

        val fullUrl = joinUrl("https://dav.example.com/dav/", rel)
        assertTrue(fullUrl.contains("%20"), "空格应编码为 %20")
        assertTrue(fullUrl.contains("100%25.zip"), "% 应仅编码一次为 %25")
        assertFalse(fullUrl.contains("%2520"), "不能出现二次编码 %2520")
        assertFalse(fullUrl.contains("%2525"), "不能出现二次编码 %2525")

        val seenRawPaths = CopyOnWriteArrayList<String>()
        val store = mutableMapOf<String, ByteArray>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav") { ex ->
            val rawPath = ex.requestURI.rawPath
            seenRawPaths += "${ex.requestMethod} $rawPath"
            when (ex.requestMethod) {
                "PUT" -> {
                    store[rawPath] = ex.requestBody.readBytes()
                    ex.sendResponseHeaders(201, -1)
                }
                "GET" -> {
                    val data = store[rawPath]
                    if (data != null) {
                        ex.sendResponseHeaders(200, data.size.toLong())
                        ex.responseBody.use { it.write(data) }
                    } else {
                        ex.sendResponseHeaders(404, -1)
                    }
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
            ex.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/dav"
            val client = WebDavClient(base, "", "", dir = "中文 目录")
            val payload = "backup-bytes".toByteArray(Charsets.UTF_8)
            val path = joinRelativePath(client.dir, "备份 (1) 100%.zip")
            assertTrue(client.upload(path, payload))
            val downloaded = client.download(path)
            assertEquals("backup-bytes", downloaded.toString(Charsets.UTF_8))
            assertTrue(seenRawPaths.all { !it.contains("%2520") && !it.contains("%2525") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun webDavParsePropfind_skipsCollectionWithoutTrailingSlash() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/Gamanga</d:href>
                <d:propstat>
                  <d:prop>
                    <d:resourcetype><d:collection/></d:resourcetype>
                  </d:prop>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/Gamanga/SubFolder</d:href>
                <d:propstat>
                  <d:prop>
                    <d:resourcetype><d:collection/></d:resourcetype>
                  </d:prop>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/Gamanga/gamanga-latest.zip</d:href>
                <d:propstat>
                  <d:prop>
                    <d:getcontentlength>2048</d:getcontentlength>
                    <d:getlastmodified>Wed, 21 Oct 2015 07:28:00 GMT</d:getlastmodified>
                    <d:resourcetype/>
                  </d:prop>
                </d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        val entries = WebDavClient.parsePropfind(xml)
        assertEquals(1, entries.size)
        assertEquals("gamanga-latest.zip", entries.single().name)
        assertEquals(2048L, entries.single().sizeBytes)
    }

    @Test
    fun webDavEnsureDir_createsMultiLevelDirectoriesStepByStep() = runTest {
        val mkcolPaths = CopyOnWriteArrayList<String>()
        val existingDirs = mutableSetOf("/dav/Backups/")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav") { ex ->
            val rawPath = ex.requestURI.rawPath
            if (ex.requestMethod == "MKCOL") {
                mkcolPaths += rawPath
                if (existingDirs.contains(rawPath)) {
                    ex.sendResponseHeaders(405, -1)
                } else {
                    existingDirs += rawPath
                    ex.sendResponseHeaders(201, -1)
                }
            } else {
                ex.sendResponseHeaders(405, -1)
            }
            ex.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/dav"
            val client = WebDavClient(base, "", "", dir = "Backups/Gamanga/Sub")
            assertTrue(client.ensureDir("Backups/Gamanga/Sub"))
            assertEquals(
                listOf("/dav/Backups/", "/dav/Backups/Gamanga/", "/dav/Backups/Gamanga/Sub/"),
                mkcolPaths.toList(),
            )
            // 全部已存在时返回 false
            assertFalse(client.ensureDir("Backups/Gamanga/Sub"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun restoreBackup_refreshesRuntimeStoresInMemory() = runTest {
        val prevPureLocal = AppModeStore.settings.value.pureLocalMode
        val prevRateLimit = RateLimiterRegistry.enabled
        val prevMaxBytes = PageDiskCache.maxBytes()
        try {
            val srcDb = newDb()
            val srcRepo = LibraryRepository(srcDb)
            srcRepo.setPref(AppModeSettings.KEY_PURE_LOCAL_MODE, "1")
            srcRepo.setPref(LibraryRepository.PREF_RATE_LIMIT_ENABLED, "0")
            srcRepo.setPref(PageDiskCache.PREF_MAX_MB, "768")
            val zip = BackupManager(srcDb, srcRepo).exportBackup()

            val dstDb = newDb()
            val dstRepo = LibraryRepository(dstDb)
            dstRepo.setPref(AppModeSettings.KEY_PURE_LOCAL_MODE, "0")
            dstRepo.setPref(LibraryRepository.PREF_RATE_LIMIT_ENABLED, "1")
            dstRepo.setPref(PageDiskCache.PREF_MAX_MB, "512")
            refreshRuntimeStores(dstRepo)
            assertFalse(AppModeStore.settings.value.pureLocalMode)
            assertTrue(RateLimiterRegistry.enabled)
            assertEquals(512L * 1024L * 1024L, PageDiskCache.maxBytes())

            BackupManager(dstDb, dstRepo).restoreBackup(zip, skipDeviceLocalPrefs = true)
            assertTrue(AppModeStore.settings.value.pureLocalMode)
            assertFalse(RateLimiterRegistry.enabled)
            assertEquals(768L * 1024L * 1024L, PageDiskCache.maxBytes())
        } finally {
            val resetDb = newDb()
            val resetRepo = LibraryRepository(resetDb)
            resetRepo.setPref(AppModeSettings.KEY_PURE_LOCAL_MODE, if (prevPureLocal) "1" else "0")
            resetRepo.setPref(LibraryRepository.PREF_RATE_LIMIT_ENABLED, if (prevRateLimit) "1" else "0")
            refreshRuntimeStores(resetRepo)
            PageDiskCache.setMaxBytes(prevMaxBytes)
        }
    }

    @Test
    fun sensitivePrefIsolation_blocksSourceConfigProxyAuthAndPlaintextSecrets() {
        assertTrue(isDeviceLocalPrefKey("source.config.demo"))
        assertTrue(isDeviceLocalPrefKey("proxy.customSetting"))
        assertTrue(isDeviceLocalPrefKey("my.auth.header"))
        assertFalse(isDeviceLocalPrefKey("reader.mode"))

        assertTrue(isSensitiveOrDeviceLocalPref("reader.note", "sk-1234567890"))
        assertTrue(isSensitiveOrDeviceLocalPref("reader.note", "ttp-secret"))
        assertTrue(isSensitiveOrDeviceLocalPref("reader.note", "tp-secret"))
        assertTrue(isSensitiveOrDeviceLocalPref("reader.note", "AIzaSyExampleKey"))
        assertTrue(isSensitiveOrDeviceLocalPref("reader.note", "Bearer eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(isSensitiveOrDeviceLocalPref("reader.mode", "STRIP"))
    }

    @Test
    fun categoryPrimaryKeyCollision_remapsToNewIdAndFiltersOrphanBookmarks() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)

        // 本地已存在 id = "cat-1" 的分类「本地分类A」
        db.mangaQueries.insertCategory("cat-1", "本地分类A", 0L, 100L)
        // 本地存在孤儿书签（对应漫画不在书架）
        db.mangaQueries.upsertBookmark("bm-orphan-local", "ghost:9", "ghost:9#c1", "第1话", 1, "", 100L)

        val snapshot = BackupSnapshot(
            manga = listOf(
                BackupMangaRecord("k:1", "作品一", "KOMGA", "1", null, null, null, 200L),
            ),
            categories = listOf(
                BackupCategoryRecord("cat-1", "  备份分类B  ", 1L, 200L),
                BackupCategoryRecord("cat-blank", "   ", 2L, 200L),
            ),
            mangaCategories = listOf(
                BackupMangaCategoryRecord("k:1", "cat-1"),
                BackupMangaCategoryRecord("k:1", "cat-blank"),
                BackupMangaCategoryRecord("k:1", "cat-nonexistent"),
            ),
            bookmarks = listOf(
                BackupBookmarkRecord("bm-valid", "k:1", "k:1#c1", "第1话", 3, "重点", 300L),
                BackupBookmarkRecord("bm-orphan-remote", "unknown:99", "unknown:99#c1", "第1话", 1, "", 300L),
            ),
        )

        mgr.applySnapshotToDatabase(snapshot, skipDeviceLocalPrefs = true)

        val categories = db.mangaQueries.selectAllCategories().executeAsList()
        val catA = assertNotNull(categories.firstOrNull { it.name == "本地分类A" })
        val catB = assertNotNull(categories.firstOrNull { it.name == "备份分类B" })
        assertEquals("cat-1", catA.id)
        assertNotEquals("cat-1", catB.id, "主键冲突时应分配新 UUID 避免错分")

        val links = db.mangaQueries.selectAllMangaCategories().executeAsList()
        assertEquals(1, links.size)
        assertEquals("k:1", links.single().mangaId)
        assertEquals(catB.id, links.single().categoryId)

        // 远端孤儿书签不得写入，导出时本地孤儿书签不得导出
        assertEquals(1, db.mangaQueries.selectBookmarksByManga("k:1").executeAsList().size)
        assertEquals(0, db.mangaQueries.selectBookmarksByManga("unknown:99").executeAsList().size)
        val exported = mgr.captureLocalSnapshot()
        assertEquals(listOf("k:1"), exported.bookmarks.map { it.mangaId })
    }

    @Test
    fun sameMillisecondProgressAndMetadataComplement_areDetectedAndApplied() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        repo.addToLibrary(MangaEntry("k:1", "作品甲", SourceId.KOMGA, "1"))
        db.mangaQueries.insertChapter("k:1#c1", "k:1", "第1话", 0, 0, 20, 0)
        db.mangaQueries.insertChapter("k:1#c2", "k:1", "第2话", 1, 0, 20, 0)
        db.mangaQueries.upsertProgress("k:1", "k:1#c1", 5, 20, 1_000L)

        // 同毫秒同章节页码更大 -> 应更新
        val reportHigherPage = mgr.applySnapshotToDatabase(
            BackupSnapshot(
                progress = listOf(BackupProgressRecord("k:1", "k:1#c1", 12, 20, 1_000L)),
            ),
            skipDeviceLocalPrefs = true,
        )
        assertEquals(1, reportHigherPage.progressCount)
        assertEquals(12, repo.progressOf("k:1")?.page)

        // 同毫秒不同章节 -> 应跳过
        val reportOtherChapter = mgr.applySnapshotToDatabase(
            BackupSnapshot(
                progress = listOf(BackupProgressRecord("k:1", "k:1#c2", 18, 20, 1_000L)),
            ),
            skipDeviceLocalPrefs = true,
        )
        assertEquals(0, reportOtherChapter.progressCount)
        assertEquals("k:1#c1", repo.progressOf("k:1")?.chapterId)

        // 元数据互补触发 needsLocalApply / needsRemotePush
        val localSnap = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "作品甲", "KOMGA", "1", null, null, "作者A", 200L)),
            chapters = listOf(BackupChapterRecord("k:1#c1", "k:1", "第1话", 0, isRead = false, pageCount = 0, lastOpenedAt = 100L)),
        )
        val remoteSnap = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "作品甲", "KOMGA", "1", "https://c/1.jpg", "FFB5D4F4", null, 150L)),
            chapters = listOf(BackupChapterRecord("k:1#c1", "k:1", "第1话", 0, isRead = false, pageCount = 24, lastOpenedAt = 500L)),
        )
        val merged = mergeBackupSnapshots(localSnap, remoteSnap, nowMs = 9_000L)
        assertTrue(merged.needsLocalApply, "云端补全封面/页数/更早 addedAt/lastOpenedAt 时应触发落库")
        assertTrue(merged.needsRemotePush, "本地补全作者时应触发回推")
    }

    @Test
    fun resolveLocalModifiedAt_usesMaxOfFileAndDatabaseTimestamps() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        db.mangaQueries.insertManga("k:1", "作品甲", "KOMGA", "1", null, null, null, 2_000L)
        db.mangaQueries.insertChapter("k:1#c1", "k:1", "第1话", 0, 0, 20, 4_000L)
        db.mangaQueries.upsertProgress("k:1", "k:1#c1", 3, 20, 5_000L)
        db.mangaQueries.upsertBookmark("bm-1", "k:1", "k:1#c1", "第1话", 3, "", 6_500L)

        assertEquals(6_500L, mgr.resolveLocalModifiedAt(fileModifiedAt = 1_000L))
        assertEquals(9_000L, mgr.resolveLocalModifiedAt(fileModifiedAt = 9_000L))
    }

    @Test
    fun mihonImport_reverseOrderedChaptersPicksLatestUnreadProgressAndToleratesCorruptEntry() = runTest {
        val db = newDb()
        val repo = LibraryRepository(db)
        val demoSource = SourceId.plugin("demo")
        val adapter = object : SourceAdapter {
            override val id: SourceId = demoSource
            override val capabilities: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE
            override val displayName: String = "假源"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = listOf(
                SourceChapter(id = "$mangaId-c1", name = "第1话", index = 0),
                SourceChapter(id = "$mangaId-c2", name = "第2话", index = 1),
                SourceChapter(id = "$mangaId-c3", name = "第3话", index = 2),
            )
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }
        val mgr = BackupManager(db, repo, adapterResolver = { adapter })

        // 倒序章节：第3话(未读, 页4) -> 第2话(已读, 页18) -> 第1话(已读, 页10)
        val c3 = Proto().string(1, "u/3").string(2, "第3话").bool(4, false).long(6, 4L).float(9, 3f).build()
        val c2 = Proto().string(1, "u/2").string(2, "第2话").bool(4, true).long(6, 18L).float(9, 2f).build()
        val c1 = Proto().string(1, "u/1").string(2, "第1话").bool(4, true).long(6, 10L).float(9, 1f).build()
        val validManga = Proto()
            .string(2, "https://example.com/comic/77")
            .string(3, "倒序测试")
            .bytes(16, c3)
            .bytes(16, c2)
            .bytes(16, c1)
            .bool(100, true)
            .build()
        // 损坏的 protobuf 条目（wireType 7 非法）
        val corruptManga = byteArrayOf(0x0F, 0x00)
        // 缺少 url 但有 title 的条目
        val missingUrlManga = Proto().string(3, "无链接作品").build()

        val bytes = gzip(
            Proto()
                .bytes(1, validManga)
                .bytes(1, corruptManga)
                .bytes(1, missingUrlManga)
                .build()
        )

        val parsed = parseMihonBackup(bytes)
        assertEquals(1, parsed.manga.size)
        assertEquals(listOf("条目 #2", "无链接作品"), parsed.skipped)

        val choice = MihonImportChoice(
            url = "https://example.com/comic/77",
            alias = "倒序测试",
            source = demoSource,
            sourceId = "77",
        )
        val report = mgr.importMihonSelection(bytes, listOf(choice), MihonImportMode.SHELF_ONLY)
        assertEquals(1, report.mangaImported)
        assertEquals(3, report.historyRestored)

        val progress = assertNotNull(repo.progressOf("plugin:demo:77"))
        assertEquals("plugin:demo:77#77-c3", progress.chapterId, "应优先保留未读且章节号最大的进度，不能被第1话覆盖")
        assertEquals(4, progress.page)
    }

    @Test
    fun settingsConfigCodec_rejectsNewerSchemaVersion() {
        val futureJson = """
            {
              "schemaVersion": 99,
              "type": "gamanga-settings",
              "prefs": {
                "ui.pureLocalMode": "1"
              }
            }
        """.trimIndent()

        val ex = assertFailsWith<IllegalArgumentException> {
            SettingsConfigCodec.decodeSettingsJson(futureJson)
        }
        assertEquals("配置文件版本过新（v99），请先升级应用", ex.message)
    }

    @Test
    fun zipDecoder_enforcesCompressedTotalUncompressedAcrossSkippedEntriesAndEntryCountBudgets() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)

        // 1. 压缩体积超限
        val validZip = java.io.ByteArrayOutputStream().also { baos ->
            java.util.zip.ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("backup.json"))
                zos.write("{}".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        assertFailsWith<BackupFormatException> {
            mgr.readSingleJson(validZip, maxCompressedBytes = 8L)
        }

        // 2. 跳过的大条目与 json 条目合计超过总解压上限
        val multiEntryZip = java.io.ByteArrayOutputStream().also { baos ->
            java.util.zip.ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("backup.json"))
                zos.write("{\"ok\":true}".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(java.util.zip.ZipEntry("junk.bin"))
                zos.write(ByteArray(4096) { 0x41 })
                zos.closeEntry()
            }
        }.toByteArray()
        assertFailsWith<BackupFormatException> {
            mgr.readSingleJson(
                multiEntryZip,
                maxCompressedBytes = 1024 * 1024L,
                maxTotalUncompressedBytes = 1024L,
                maxEntryUncompressedBytes = 8192L,
                maxEntries = 10,
            )
        }

        // 3. 条目数超限
        assertFailsWith<BackupFormatException> {
            mgr.readSingleJson(
                multiEntryZip,
                maxCompressedBytes = 1024 * 1024L,
                maxTotalUncompressedBytes = 1024 * 1024L,
                maxEntryUncompressedBytes = 1024 * 1024L,
                maxEntries = 1,
            )
        }
    }

    @Test
    fun mihonParser_enforcesCompressedAndUncompressedBudgets() {
        val payload = gzip(ByteArray(2048) { 0x00 })
        assertFailsWith<IllegalArgumentException> {
            parseMihonBackup(payload, maxCompressedBytes = 4L)
        }
        assertFailsWith<IllegalArgumentException> {
            parseMihonBackup(payload, maxCompressedBytes = 1024 * 1024L, maxUncompressedBytes = 512L)
        }
    }

    @Test
    fun readFileBounded_rejectsOversizedFile() {
        val tmp = java.io.File.createTempFile("gamanga-bounded-", ".bin")
        try {
            tmp.writeBytes(ByteArray(2048) { 0x5A })
            assertFailsWith<BackupFormatException> {
                BackupManager.readFileBounded(tmp, maxBytes = 1024L, label = "测试备份")
            }
            assertEquals(2048, BackupManager.readFileBounded(tmp, maxBytes = 4096L, label = "测试备份").size)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun webDavClient_downloadEnforcesResponseSizeBudget() = runTest {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav/large.zip") { exchange ->
            val data = ByteArray(4096) { 0x2A }
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        try {
            val client = WebDavClient("http://127.0.0.1:${server.address.port}/dav/", "u", "p", dir = "")
            assertFailsWith<WebDavException> {
                client.download("large.zip", maxBytes = 1024L)
            }
        } finally {
            server.stop(0)
        }
    }
}
