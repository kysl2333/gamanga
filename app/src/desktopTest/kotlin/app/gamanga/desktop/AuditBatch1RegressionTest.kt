package app.gamanga.desktop

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.data.backup.BackupSnapshot
import app.gamanga.desktop.data.backup.mergeBackupSnapshots
import app.gamanga.desktop.data.backup.parseProtobuf
import app.gamanga.desktop.data.backup.float
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.fetchKomgaFallbackCoverBytes
import app.gamanga.desktop.ui.detail.writeCoverTo
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.sql.SQLException
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditBatch1RegressionTest {

    private fun newMemoryDb(): GamangaDatabase {
        val props = Properties().apply {
            put("foreign_keys", "true")
            put("busy_timeout", "5000")
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, props)
        GamangaDatabase.Schema.create(driver)
        return GamangaDatabase(driver)
    }

    private fun unzipBackupJson(zip: ByteArray): String {
        ZipInputStream(zip.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".json")) {
                    return zis.readBytes().toString(Charsets.UTF_8)
                }
                entry = zis.nextEntry
            }
        }
        error("backup.json not found in zip")
    }

    @Test
    fun sqliteFileDb_enforcesForeignKeysAcrossNewThreadConnections() = runBlocking {
        val tmpDir = Files.createTempDirectory("gamanga-db-pragma-")
        try {
            val dbFile = tmpDir.resolve("test.db")
            val db = GamangaDatabaseFactory.create(dbFile)
            val rejected = withContext(Dispatchers.IO) {
                try {
                    db.mangaQueries.upsertProgress("nonexistent:1", "nonexistent:1#c1", 1, 10, 1000L)
                    false
                } catch (e: SQLException) {
                    true
                }
            }
            assertTrue(rejected, "File DB connections on other threads must enforce PRAGMA foreign_keys = ON")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun webDavParsePropfind_rejectsXxeExternalEntity() {
        val tmpFile = Files.createTempFile("xxe-sentinel-", ".txt")
        try {
            Files.writeString(tmpFile, "TOP_SECRET_SENTINEL_991")
            val fileUri = tmpFile.toUri().toString()
            val maliciousXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE d [ <!ENTITY xxe SYSTEM "$fileUri"> ]>
                <d:multistatus xmlns:d="DAV:">
                  <d:response>
                    <d:href>/dav/&xxe;</d:href>
                  </d:response>
                </d:multistatus>
            """.trimIndent()
            val thrown = runCatching { WebDavClient.parsePropfind(maliciousXml) }.exceptionOrNull()
            assertTrue(thrown != null, "PROPFIND XML with DOCTYPE/XXE must be rejected")
        } finally {
            Files.deleteIfExists(tmpFile)
        }
    }

    @Test
    fun backupExportAndSync_stripsSensitiveCredentialsAndDevicePaths() = runBlocking {
        val db = newMemoryDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)

        repo.setPref(WebDavClient.PREF_PASS, "plain-webdav-secret")
        repo.setPref(WebDavClient.PREF_URL, "https://dav.example.com/dav")
        repo.setPref("cookies.demo.example", "session=super-secret-cookie")
        repo.setPref("plugin.aiTranslate.credential", "dpapi:v1:AAAA")
        repo.setPref("custom.covers", """{"plugin:demo:1":"C:/Users/alice/secret.jpg"}""")
        repo.setPref("plugins.rootDir", "C:/Users/alice/plugins")
        repo.setPref("source.guard.state.plugin:demo", """{"blockedUntil":123}""")
        repo.setPref("reader.mode", "WEBTOON")

        val exportedJson = unzipBackupJson(mgr.exportBackup())
        assertFalse(exportedJson.contains("plain-webdav-secret"), "exportBackup must not leak webdav.pass")
        assertFalse(exportedJson.contains("super-secret-cookie"), "exportBackup must not leak cookies")
        assertFalse(exportedJson.contains("dpapi:v1:AAAA"), "exportBackup must not leak AI credentials")
        assertFalse(exportedJson.contains("custom.covers"), "exportBackup must not leak custom.covers paths")
        assertFalse(exportedJson.contains("plugins.rootDir"), "exportBackup must not leak plugins.rootDir")
        assertTrue(exportedJson.contains("reader.mode"), "exportBackup should keep safe user preferences")

        val merged = mergeBackupSnapshots(
            local = BackupSnapshot(
                prefs = mapOf(
                    "plugin.aiTranslate.credential" to "dpapi:v1:AAAA",
                    "custom.covers" to """{"a":"C:/x.png"}""",
                    "plugins.rootDir" to "C:/plugins",
                    "source.guard.state.plugin:demo" to "{}",
                    "reader.mode" to "WEBTOON",
                )
            ),
            remote = BackupSnapshot(),
        )
        assertFalse("plugin.aiTranslate.credential" in merged.merged.prefs)
        assertFalse("custom.covers" in merged.merged.prefs)
        assertFalse("plugins.rootDir" in merged.merged.prefs)
        assertFalse("source.guard.state.plugin:demo" in merged.merged.prefs)
        assertEquals("WEBTOON", merged.merged.prefs["reader.mode"])
    }

    @Test
    fun webDavSync_failsFastWhenListBackupsThrowsInsteadOfOverwritingCloud() = runBlocking {
        val db = newMemoryDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        val uploaded = AtomicBoolean(false)

        val brokenCloud = object : BackupManager.WebDavSyncTransport {
            override suspend fun ensureBackupDir(): Boolean = false
            override suspend fun listBackups(): List<WebDavEntry> = throw IOException("HTTP 502 Bad Gateway")
            override suspend fun downloadBackup(fileName: String): ByteArray = error("should not download")
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean = false
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                uploaded.set(true)
                return true
            }
        }

        assertFailsWith<IOException> {
            mgr.syncWithTransport(brokenCloud)
        }
        assertFalse(uploaded.get(), "Failed PROPFIND must never trigger upload that overwrites remote backup")
    }

    @Test
    fun backupRestore_preservesLocalReadStateFiltersGhostProgressAndRefreshesPinned() = runBlocking {
        val db = newMemoryDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)

        val demoSource = SourceId.plugin("demo")
        repo.importFromSource(
            type = demoSource,
            manga = SourceManga(sourceId = "9", title = "Test Manga"),
            chapters = listOf(SourceChapter(id = "c1", name = "Ch 1", index = 0)),
        )
        // Record progress so chapter c1 is exported as unread in old backup
        repo.saveProgress(ReadingProgress("plugin:demo:9", "plugin:demo:9#c1", 2, 20))
        // Also create an out-of-library ghost manga + progress (inLibrary = 0)
        repo.ensureReadingRows(
            mangaId = "plugin:demo:999",
            title = "Ghost Trial Manga",
            source = demoSource,
            sourceMangaId = "999",
            coverUrl = null,
            chapterId = "plugin:demo:999#g1",
            chapterName = "Trial Ch 1",
            chapterIndex = 0,
        )
        repo.saveProgress(ReadingProgress("plugin:demo:999", "plugin:demo:999#g1", 3, 15))
        repo.setPref(LibraryRepository.PREF_PINNED, "plugin:demo:9")

        val oldBackup = mgr.exportBackup()

        // Now mark c1 as read locally with newer timestamp
        db.mangaQueries.markChapterOpened(9_999_999L, "plugin:demo:9#c1")
        db.mangaQueries.markChapterRead(1L, "plugin:demo:9#c1")

        // Restore older backup on same DB -> must NOT wipe local read state or lastOpenedAt
        mgr.restoreBackup(oldBackup)
        val chAfter = db.mangaQueries.selectChapterById("plugin:demo:9#c1").executeAsOne()
        assertEquals(1L, chAfter.isRead, "Restoring older backup must not overwrite local isRead=1")
        assertEquals(9_999_999L, chAfter.lastOpenedAt, "Restoring older backup must not regress lastOpenedAt")

        // Restore into a fresh DB with foreign_keys=ON -> must not crash on ghost progress
        val targetDb = newMemoryDb()
        val targetRepo = LibraryRepository(targetDb)
        val targetMgr = BackupManager(targetDb, targetRepo)
        targetMgr.restoreBackup(oldBackup)
        // Memory pinnedIds must be refreshed so toggling another pin preserves plugin:demo:9
        targetRepo.togglePin("plugin:demo:10")
        val pinnedRaw = targetDb.mangaQueries.selectPref(LibraryRepository.PREF_PINNED).executeAsOneOrNull() ?: ""
        assertTrue(pinnedRaw.contains("plugin:demo:9"), "Restored pinnedIds should be refreshed in repository memory")
    }

    @Test
    fun protoReader_decodesStandardLittleEndianFloatAndDoubleAndGuardsLengthOverflow() {
        // Standard Protobuf wire format: field 9, wireType 5 (fixed32) = (9 << 3) | 5 = 0x4D, float 52.0f in LE
        val fBuf = ByteArrayOutputStream()
        fBuf.write((9 shl 3) or 5)
        fBuf.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(52.0f).array())
        val parsedFloat = parseProtobuf(fBuf.toByteArray()).float(9)
        assertEquals(52.0f, parsedFloat, "Protobuf wireType 5 (fixed32) must decode Little-Endian")

        // Standard Protobuf wire format: field 9, wireType 1 (fixed64) = (9 << 3) | 1 = 0x49, double 52.5 in LE
        val dBuf = ByteArrayOutputStream()
        dBuf.write((9 shl 3) or 1)
        dBuf.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(52.5).array())
        val parsedDouble = parseProtobuf(dBuf.toByteArray()).float(9)
        assertEquals(52.5f, parsedDouble, "Protobuf wireType 1 (fixed64) must decode Little-Endian")

        // Length overflow: valid field 1 varint (2 bytes) + field 2 wireType 2 with len = Int.MAX_VALUE
        val ovf = byteArrayOf(
            0x08, 0x01,
            0x12,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07,
            0x41,
        )
        assertFailsWith<IllegalArgumentException> {
            parseProtobuf(ovf)
        }
    }

    @Test
    fun downloadManager_blocksPathTraversalInChapterId() = runBlocking {
        assertNotEquals("..", DownloadManager.sanitizePathSegment(".."))
        assertNotEquals(".", DownloadManager.sanitizePathSegment("."))
        assertFalse(DownloadManager.sanitizePathSegment("CON").equals("CON", ignoreCase = true))

        val tmpRoot = Files.createTempDirectory("gamanga-dl-traversal-")
        try {
            val victimDir = tmpRoot.resolve("komga_100").resolve("ch_1")
            Files.createDirectories(victimDir)
            val victimFile = victimDir.resolve("0000.jpg")
            Files.writeString(victimFile, "victim")

            val db = newMemoryDb()
            val repo = LibraryRepository(db)
            // 先让受害漫画 komga:100 存在于库中，避免被合法孤儿清理误删，专注验证恶意 chapterId ".." 不发生路径穿越
            repo.importFromSource(
                type = SourceId.KOMGA,
                manga = SourceManga(sourceId = "100", title = "Victim Manga"),
                chapters = listOf(SourceChapter(id = "ch_1", name = "Ch 1", index = 0)),
            )
            val dm = DownloadManager(
                db = db,
                rootDir = tmpRoot,
                libraryRepository = repo,
                pagesOf = { _, _ -> emptyList() },
            )
            dm.pauseAll()

            repo.importFromSource(
                type = SourceId.OPDS,
                manga = SourceManga(sourceId = "evil", title = "Evil Manga"),
                chapters = listOf(SourceChapter(id = "..", name = "Traversal", index = 0)),
            )
            dm.enqueue(
                mangaId = "opds:evil",
                mangaTitle = "Evil Manga",
                chapters = listOf(SourceChapter(id = "..", name = "Traversal", index = 0)),
            )
            dm.delete("opds:evil#..")
            assertTrue(Files.exists(victimFile), "Deleting malicious chapterId '..' must never wipe sibling downloads")
        } finally {
            tmpRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun komgaFallbackCover_doesNotLeakApiKeyToCrossOriginServer() = runBlocking {
        val capturedApiKey = AtomicReference<String?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/series/1/books") { ex ->
            capturedApiKey.set(ex.requestHeaders.getFirst("X-API-Key"))
            val body = """{"content":[]}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val attackerPort = server.address.port
            val legitPort = if (attackerPort == 19999) 19998 else 19999
            val tmpCfg = Files.createTempFile("sources-komga-", ".json").toFile()
            val stubKey = listOf("stub", "komga", "val").joinToString("-")
            try {
                SourceConfig.save(
                    mapOf(
                        SourceId.KOMGA to SourceEndpoint(
                            baseUrl = "http://127.0.0.1:$legitPort",
                            apiKey = stubKey,
                        )
                    ),
                    to = tmpCfg,
                )
                val result = fetchKomgaFallbackCoverBytes("http://127.0.0.1:$attackerPort/api/v1/series/1/thumbnail")
                assertNull(result)
                assertNull(capturedApiKey.get(), "Must NEVER send Komga X-API-Key to cross-origin server")
            } finally {
                SourceConfig.reset()
                tmpCfg.delete()
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun coverSave_blocksNonLocalSourceFileUri() = runBlocking {
        val tmpDir = Files.createTempDirectory("gamanga-cover-sec-")
        try {
            val secret = tmpDir.resolve("secret.txt").toFile().apply { writeText("PRIVATE_LOCAL_DATA") }
            val out = tmpDir.resolve("out.jpg").toFile()
            val res = writeCoverTo(secret.toURI().toString(), SourceId.OPDS, out)
            assertTrue(res.isFailure, "Non-LOCAL source must not copy arbitrary file:// URI")
            assertFalse(out.exists() && out.readText().contains("PRIVATE_LOCAL_DATA"))
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun externalBrowserUrl_rejectsNonHttpSchemes() {
        assertNull(app.gamanga.desktop.ui.sanitizeExternalBrowserUrl("file:///C:/Windows/System32/calc.exe"))
        assertNull(app.gamanga.desktop.ui.sanitizeExternalBrowserUrl("file://attacker/share/a.exe"))
        assertNull(app.gamanga.desktop.ui.sanitizeExternalBrowserUrl("ms-msdt:/id"))
        assertNull(app.gamanga.desktop.ui.sanitizeExternalBrowserUrl("javascript:alert(1)"))
        assertEquals(
            "https://example.com/file.zip",
            app.gamanga.desktop.ui.sanitizeExternalBrowserUrl("https://example.com/file.zip")?.toString(),
        )
    }
}
