package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavPutStatus
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class BackupV2HardeningTest {

    private fun newEnv(
        pluginEcoProvider: (() -> BackupPluginEcosystemRecord?)? = null,
        pluginEcoRestorer: ((BackupPluginEcosystemRecord) -> List<BackupPluginMetaRecord>)? = null,
        selfHostedProvider: (() -> List<BackupSelfHostedSourceRecord>)? = null,
        selfHostedRestorer: ((List<BackupSelfHostedSourceRecord>) -> Unit)? = null,
        webdavMountsProvider: (() -> List<BackupWebDavMountRecord>)? = null,
        webdavMountsRestorer: ((List<BackupWebDavMountRecord>) -> Unit)? = null,
        installedSourceCheck: ((String) -> Boolean)? = null,
    ): Triple<GamangaDatabase, LibraryRepository, BackupManager> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        val mgr = BackupManager(
            db = db,
            repository = repo,
            pluginEcosystemProvider = pluginEcoProvider,
            pluginEcosystemRestorer = pluginEcoRestorer,
            selfHostedProvider = selfHostedProvider,
            selfHostedRestorer = selfHostedRestorer,
            webdavMountsProvider = webdavMountsProvider,
            webdavMountsRestorer = webdavMountsRestorer,
            installedSourceCheck = installedSourceCheck,
        )
        return Triple(db, repo, mgr)
    }

    private fun zipEntries(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun preserveAutoBackupBeforeRestoreRotatesKeepLimit() {
        val dir = Files.createTempDirectory("gamanga-pre-restore-test")
        try {
            val dbFile = dir.resolve("gamanga.db")
            Files.write(dbFile, "sqlite-dummy".toByteArray())
            repeat(7) {
                GamangaDatabaseFactory.preserveAutoBackupBeforeRestore(dbFile, keep = 5)
                Thread.sleep(5L)
            }
            val backupsDir = dir.resolve("backups")
            val files = Files.list(backupsDir).use { stream ->
                stream.filter { it.fileName.toString().startsWith("auto-pre-restore-") }.toList()
            }
            assertEquals(5, files.size)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun exportIncludesManifestAndRejectsTamperedOrTraversalZip() = runBlocking {
        val (db, _, mgr) = newEnv()
        db.mangaQueries.insertLocalManga("m1", "测试漫画", "LOCAL", "m1", null, null, null, 1000L, 1L)
        val archive = mgr.exportBackup()

        val entryNames = mutableSetOf<String>()
        var manifestText: String? = null
        var backupText: String? = null
        ZipInputStream(archive.inputStream()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                entryNames += e.name
                val content = zis.readBytes().toString(Charsets.UTF_8)
                if (e.name == BackupManager.MANIFEST_ENTRY_NAME) manifestText = content
                if (e.name == BackupManager.ENTRY_NAME) backupText = content
                e = zis.nextEntry
            }
        }
        assertTrue(entryNames.contains(BackupManager.ENTRY_NAME))
        assertTrue(entryNames.contains(BackupManager.MANIFEST_ENTRY_NAME))
        val manifest = requireNotNull(manifestText)
        val backup = requireNotNull(backupText)
        assertTrue(manifest.contains("\"dbSchemaVersion\":19"))

        // 篡改 backup.json 必须被 SHA-256 校验拦截
        val tampered = zipEntries(
            mapOf(
                BackupManager.ENTRY_NAME to backup.replace("测试漫画", "篡改漫画").toByteArray(Charsets.UTF_8),
                BackupManager.MANIFEST_ENTRY_NAME to manifest.toByteArray(Charsets.UTF_8),
            ),
        )
        val tamperError = runCatching { mgr.readSingleJson(tampered) }.exceptionOrNull()
        assertTrue(tamperError is BackupFormatException)

        // 路径穿越条目必须被拒绝
        val traversal = zipEntries(
            mapOf("../evil.json" to "{}".toByteArray(Charsets.UTF_8)),
        )
        val traversalError = runCatching { mgr.readSingleJson(traversal) }.exceptionOrNull()
        assertTrue(traversalError is BackupFormatException)

        // 兼容不含 manifest.json 的旧版备份
        val legacy = zipEntries(
            mapOf(BackupManager.ENTRY_NAME to backup.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(backup, mgr.readSingleJson(legacy))
    }

    @Test
    fun deeplyNestedJsonIsRejectedWithoutStackOverflow() {
        val depth = 10_000
        val payload = "[".repeat(depth) + "]".repeat(depth)
        val err = runCatching { parseBackupSnapshotJson(payload) }.exceptionOrNull()
        assertTrue(err is BackupFormatException)
    }

    @Test
    fun historyOnlyNonLibraryMangaRetainsInLibraryFalse() {
        val (db, _, mgr) = newEnv()
        db.mangaQueries.insertLocalManga("hist-1", "历史作品", "KOMGA", "k1", null, null, null, 100L, 0L)
        db.mangaQueries.insertGhostChapter("hist-1#c1", "hist-1", "第1话", 1L)
        db.mangaQueries.upsertProgress("hist-1", "hist-1#c1", 5L, 20L, 200L)

        val snapshot = mgr.captureLocalSnapshot()
        val exported = snapshot.manga.firstOrNull { it.id == "hist-1" }
        assertNotNull(exported)
        assertFalse(exported!!.inLibrary)
    }

    @Test
    fun orphanLegacySourcesAndMissingPluginsAreReported() = runBlocking {
        val missing = listOf(BackupPluginMetaRecord(key = "sample", name = "示例插件", version = "1.0.0", enabled = true))
        val (_, _, mgr) = newEnv(
            pluginEcoRestorer = { missing },
            installedSourceCheck = { src -> src.equals("LOCAL", ignoreCase = true) },
        )
        val snap = BackupSnapshot(
            manga = listOf(
                BackupMangaRecord("old-1", "旧源作品", "COPYMANGA", "c1", null, null, null, 100L, true),
            ),
            pluginEcosystem = BackupPluginEcosystemRecord(
                repositories = listOf("https://example.invalid/index.json"),
                installedPlugins = missing,
            ),
        )
        val report = mgr.applySnapshotToDatabase(snap, skipDeviceLocalPrefs = true)
        assertEquals(1, report.compatibility.orphanMangaCount)
        assertTrue(report.compatibility.orphanSources.contains("COPYMANGA"))
        assertEquals(1, report.missingPlugins.size)
        val summary = report.compatibility.summaryText()
        assertNotNull(summary)
        assertTrue(summary!!.contains("扩展 → 插件源"))
    }

    @Test
    fun mergeRespectsTombstonesAndResurrection() {
        val now = System.currentTimeMillis()
        val t1 = now - 30_000L
        val t2 = now - 20_000L
        val t3 = now - 10_000L
        val local = BackupSnapshot(
            manga = listOf(BackupMangaRecord("m1", "A", "LOCAL", "a", null, null, null, t1, true)),
            chapters = listOf(BackupChapterRecord("m1#c1", "m1", "第1话", 1L, isRead = false, pageCount = 10L, readAt = t2)),
            progress = listOf(BackupProgressRecord("m1", "m1#c1", 2L, 10L, t1)),
            categories = listOf(BackupCategoryRecord("cat-l", "收藏", 0L, t1)),
            mangaCategories = listOf(BackupMangaCategoryRecord("m1", "cat-l")),
            bookmarks = listOf(BackupBookmarkRecord("bm-l", "m1", "m1#c1", "第1话", 3L, "note", t1)),
            metaOverrides = listOf(BackupMangaMetaOverrideRecord("m1", "自定义", null, null, null, t1)),
            syncTombstones = listOf(
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_CHAPTER_READ, "m1#c1", 0, t2),
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_PROGRESS, "m1", 0, t2),
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_CATEGORY, "name:收藏", 0, t2),
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY, LibraryRepository.mangaCategoryTombstoneKey("m1", "收藏"), 0, t2),
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_BOOKMARK, LibraryRepository.bookmarkTombstoneKey("m1", "m1#c1", 3L), 0, t2),
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_META_OVERRIDE, "m1", 0, t2),
            ),
        )
        val remote = BackupSnapshot(
            manga = listOf(BackupMangaRecord("m1", "A", "LOCAL", "a", null, null, null, t1, true)),
            chapters = listOf(BackupChapterRecord("m1#c1", "m1", "第1话", 1L, isRead = true, pageCount = 10L, readAt = t1)),
            progress = listOf(BackupProgressRecord("m1", "m1#c1", 8L, 10L, t1)),
            categories = listOf(BackupCategoryRecord("cat-r", "收藏", 0L, t1)),
            mangaCategories = listOf(BackupMangaCategoryRecord("m1", "cat-r")),
            bookmarks = listOf(BackupBookmarkRecord("bm-r", "m1", "m1#c1", "第1话", 3L, "note", t1)),
            metaOverrides = listOf(BackupMangaMetaOverrideRecord("m1", "旧自定义", null, null, null, t1)),
        )
        val merged = mergeBackupSnapshots(local, remote)
        assertFalse(merged.merged.chapters.first { it.id == "m1#c1" }.isRead)
        assertTrue(merged.merged.progress.isEmpty())
        assertTrue(merged.merged.categories.isEmpty())
        assertTrue(merged.merged.mangaCategories.isEmpty())
        assertTrue(merged.merged.bookmarks.isEmpty())
        assertTrue(merged.merged.metaOverrides.isEmpty())

        // 重加（更新时间戳晚于删除墓碑）可复活分类
        val reAdded = remote.copy(
            categories = listOf(BackupCategoryRecord("cat-r2", "收藏", 0L, t3)),
            syncTombstones = listOf(
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_CATEGORY, "name:收藏", 1, t3),
            ),
        )
        val resurrected = mergeBackupSnapshots(local, reAdded)
        assertEquals(1, resurrected.merged.categories.size)
    }

    @Test
    fun mergePrefsUsesTimestampsAndSemanticMerge() {
        val localHistory = BrowseHistoryStore.encode(
            listOf(
                BrowseHistoryEntry(SourceId.LOCAL, "a", "A", null, null, 100L),
                BrowseHistoryEntry(SourceId.LOCAL, "b", "B", null, null, 300L),
            ),
        )
        val remoteHistory = BrowseHistoryStore.encode(
            listOf(
                BrowseHistoryEntry(SourceId.LOCAL, "a", "A", null, null, 200L),
                BrowseHistoryEntry(SourceId.LOCAL, "c", "C", null, null, 400L),
            ),
        )
        val local = BackupSnapshot(
            prefs = mapOf(
                "ui.themeMode" to "DARK",
                LibraryRepository.PREF_PINNED to "m1,m2",
                "search.history" to "alpha\nbeta",
                LibraryRepository.PREF_BROWSE_HISTORY to localHistory,
            ),
            prefsUpdatedAt = mapOf("ui.themeMode" to 1000L),
        )
        val remote = BackupSnapshot(
            prefs = mapOf(
                "ui.themeMode" to "LIGHT",
                LibraryRepository.PREF_PINNED to "m2,m3",
                "search.history" to "beta\ngamma",
                LibraryRepository.PREF_BROWSE_HISTORY to remoteHistory,
            ),
            prefsUpdatedAt = mapOf("ui.themeMode" to 2000L),
        )
        val merged = mergeBackupSnapshots(local, remote).merged
        assertEquals("LIGHT", merged.prefs["ui.themeMode"])
        assertEquals("m1,m2,m3", merged.prefs[LibraryRepository.PREF_PINNED])
        assertEquals("alpha\nbeta\ngamma", merged.prefs["search.history"])
        val decodedHistory = BrowseHistoryStore.decode(merged.prefs[LibraryRepository.PREF_BROWSE_HISTORY])
        assertEquals(listOf("c", "b", "a"), decodedHistory.map { it.sourceMangaId })
    }

    @Test
    fun webDavHandlesWeakEtagRedirect429AndAtomicUpload() = runBlocking {
        val getAttempts = AtomicInteger(0)
        val sawIfMatchOnWeak = AtomicInteger(0)
        val sawMove = AtomicInteger(0)
        val sawConditionalOnMove = AtomicInteger(0)
        val existingTargets = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val targetEtags = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"

        server.createContext("/dav/redirect") { ex ->
            ex.responseHeaders.add("Location", "$baseUrl/dav/file.zip")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.createContext("/dav/file.zip") { ex ->
            val attempt = getAttempts.incrementAndGet()
            if (attempt == 1) {
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(429, -1)
                ex.close()
                return@createContext
            }
            val body = "ok-data".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("ETag", "W/\"weak-123\"")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/dav/") { ex ->
            val path = ex.requestURI.path
            when (ex.requestMethod.uppercase()) {
                "PUT" -> {
                    val ifMatch = ex.requestHeaders.getFirst("If-Match")
                    val ifNoneMatch = ex.requestHeaders.getFirst("If-None-Match")
                    ex.requestBody.use { it.readBytes() }
                    if (ifMatch != null) {
                        if (ifMatch == "W/\"weak-123\"") {
                            sawIfMatchOnWeak.incrementAndGet()
                        }
                        val cur = targetEtags[path]
                        if (cur == null || cur != ifMatch) {
                            ex.sendResponseHeaders(412, -1)
                            ex.close()
                            return@createContext
                        }
                    } else if (ifNoneMatch == "*" && existingTargets.contains(path)) {
                        ex.sendResponseHeaders(412, -1)
                        ex.close()
                        return@createContext
                    }
                    val newEtag = "\"etag-${path.hashCode()}-${System.nanoTime()}\""
                    existingTargets.add(path)
                    targetEtags[path] = newEtag
                    ex.responseHeaders.add("ETag", newEtag)
                    ex.sendResponseHeaders(201, -1)
                }
                "MOVE" -> {
                    sawMove.incrementAndGet()
                    // 严格模拟 RFC 9110 §13.1：MOVE 的 If-Match / If-None-Match 作用于已存在的源 tmp 资源
                    if (ex.requestHeaders.getFirst("If-Match") != null ||
                        ex.requestHeaders.getFirst("If-None-Match") != null
                    ) {
                        sawConditionalOnMove.incrementAndGet()
                        ex.sendResponseHeaders(412, -1)
                        ex.close()
                        return@createContext
                    }
                    val destHeader = ex.requestHeaders.getFirst("Destination").orEmpty()
                    val destPath = runCatching { java.net.URI(destHeader).path }.getOrDefault(destHeader)
                    val overwrite = ex.requestHeaders.getFirst("Overwrite") ?: "T"
                    if (overwrite == "F" && existingTargets.contains(destPath)) {
                        ex.sendResponseHeaders(412, -1)
                        ex.close()
                        return@createContext
                    }
                    val newEtag = targetEtags.remove(path) ?: "\"etag-moved-${System.nanoTime()}\""
                    existingTargets.remove(path)
                    val existed = !existingTargets.add(destPath)
                    targetEtags[destPath] = newEtag
                    ex.responseHeaders.add("ETag", newEtag)
                    ex.sendResponseHeaders(if (existed) 204 else 201, -1)
                }
                "DELETE" -> {
                    existingTargets.remove(path)
                    targetEtags.remove(path)
                    ex.sendResponseHeaders(204, -1)
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
            ex.close()
        }
        server.start()
        try {
            val client = WebDavClient(baseUrl, "u", "p", "dav")
            val dl = client.downloadWithMeta("dav/redirect")
            assertEquals("ok-data", dl.bytes.toString(Charsets.UTF_8))
            assertTrue(getAttempts.get() >= 2)
            assertTrue(WebDavClient.isWeakEtag(dl.etag))

            // 弱 ETag 无条件原子上传（MOVE 不得携带 If-Match/If-None-Match）
            val putRes = client.uploadAtomic("dav/target.zip", "abc".toByteArray(), ifMatch = dl.etag)
            assertEquals(WebDavPutStatus.SUCCESS, putRes.status)
            assertEquals(0, sawIfMatchOnWeak.get())
            assertEquals(0, sawConditionalOnMove.get())
            assertEquals(1, sawMove.get())

            // 首次创建（ifNoneMatch = "*"）：空目标成功，已存在目标返回 412（走 Overwrite: F）
            val firstCreate = client.uploadAtomic("dav/fresh.zip", "v1".toByteArray(), ifNoneMatch = "*")
            assertEquals(WebDavPutStatus.SUCCESS, firstCreate.status)
            assertEquals(0, sawConditionalOnMove.get())
            val dupCreate = client.uploadAtomic("dav/fresh.zip", "v2".toByteArray(), ifNoneMatch = "*")
            assertEquals(WebDavPutStatus.PRECONDITION_FAILED, dupCreate.status)
            assertEquals(0, sawConditionalOnMove.get())

            // 强 ETag 乐观锁更新：直走目标 URI 条件 PUT（匹配成功，过期 ETag 返 412）
            val movesBeforeStrong = sawMove.get()
            val strongUpdate = client.uploadAtomic("dav/fresh.zip", "v3".toByteArray(), ifMatch = firstCreate.etag)
            assertEquals(WebDavPutStatus.SUCCESS, strongUpdate.status)
            assertEquals(movesBeforeStrong, sawMove.get())
            val staleUpdate = client.uploadAtomic("dav/fresh.zip", "v4".toByteArray(), ifMatch = firstCreate.etag)
            assertEquals(WebDavPutStatus.PRECONDITION_FAILED, staleUpdate.status)
            assertEquals(movesBeforeStrong, sawMove.get())
            assertNull(
                runCatching {
                    WebDavClient(baseUrl, "u", "p", "dav").let {
                        val c = it
                        // 仅校验 RFC 5737 示例地址不会误连
                        assertTrue(c.normalizedEndpointKey().contains("127.0.0.1"))
                    }
                }.exceptionOrNull(),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun singleSidedChapterReadTombstoneMarksNeedsApplyOrPush() {
        val now = System.currentTimeMillis()
        val t1 = now - 30_000L
        val t2 = now - 10_000L
        val manga = BackupMangaRecord("m1", "A", "LOCAL", "a", null, null, null, t1, true)
        val readChapter = BackupChapterRecord("m1#c1", "m1", "第1话", 1L, isRead = true, pageCount = 10L, readAt = t1)
        val unreadTomb = BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_CHAPTER_READ, "m1#c1", 0, t2)

        val localHasOnly = mergeBackupSnapshots(
            local = BackupSnapshot(manga = listOf(manga), chapters = listOf(readChapter)),
            remote = BackupSnapshot(manga = listOf(manga), syncTombstones = listOf(unreadTomb)),
        )
        assertFalse(localHasOnly.merged.chapters.first { it.id == "m1#c1" }.isRead)
        assertTrue(localHasOnly.needsLocalApply)

        val remoteHasOnly = mergeBackupSnapshots(
            local = BackupSnapshot(manga = listOf(manga), syncTombstones = listOf(unreadTomb)),
            remote = BackupSnapshot(manga = listOf(manga), chapters = listOf(readChapter)),
        )
        assertFalse(remoteHasOnly.merged.chapters.first { it.id == "m1#c1" }.isRead)
        assertTrue(remoteHasOnly.needsRemotePush)
    }

    @Test
    fun readingStatsClearTombstonePreventsOldReadingTimesResurrectionAndClearsDb() {
        val now = System.currentTimeMillis()
        val clearDay = java.time.Instant.ofEpochMilli(now)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
            .minusDays(1)
            .toString()
        val local = BackupSnapshot(
            readingTimes = emptyList(),
            syncTombstones = listOf(
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_READING_STATS_CLEAR, "global", 0, now),
            ),
        )
        val remote = BackupSnapshot(
            readingTimes = listOf(BackupReadingTimeRecord(clearDay, 1200L)),
        )
        val merged = mergeBackupSnapshots(local, remote)
        assertTrue(merged.merged.readingTimes.isEmpty())
        assertTrue(merged.needsRemotePush)

        val (db, _, mgr) = newEnv()
        db.mangaQueries.ensureReadingDay(clearDay)
        db.mangaQueries.mergeReadingSecondsOfDay(1200L, clearDay)
        mgr.applySnapshotToDatabase(merged.merged, skipDeviceLocalPrefs = true, applyDeletions = true)
        assertTrue(db.mangaQueries.selectAllReadingTimes().executeAsList().isEmpty())
    }

    @Test
    fun pluginEcosystemMergesBySemVerAndIgnoresOrder() {
        val local = BackupSnapshot(
            pluginEcosystem = BackupPluginEcosystemRecord(
                repositories = listOf("https://b.example/index.json", "https://a.example/index.json"),
                installedPlugins = listOf(
                    BackupPluginMetaRecord(key = "beta", name = "Beta", version = "1.0.0", enabled = true),
                    BackupPluginMetaRecord(key = "alpha", name = "Alpha", version = "1.2.0", enabled = true, sourceUrl = "https://a.example/alpha.js"),
                ),
                pluginSettings = mapOf("beta" to mapOf("k2" to "2", "k1" to "1")),
            ),
        )
        val remoteNewer = BackupSnapshot(
            pluginEcosystem = BackupPluginEcosystemRecord(
                repositories = listOf("https://a.example/index.json", "https://b.example/index.json"),
                installedPlugins = listOf(
                    BackupPluginMetaRecord(key = "alpha", name = "Alpha", version = "1.10.0", enabled = false),
                    BackupPluginMetaRecord(key = "beta", name = "Beta", version = "1.0.0", enabled = true),
                ),
                pluginSettings = mapOf("beta" to mapOf("k1" to "1", "k2" to "2")),
            ),
        )
        val mergedNewer = mergeBackupSnapshots(local, remoteNewer)
        val alpha = mergedNewer.merged.pluginEcosystem!!.installedPlugins.first { it.key == "alpha" }
        assertEquals("1.10.0", alpha.version)
        assertFalse(alpha.enabled)
        assertEquals("https://a.example/alpha.js", alpha.sourceUrl)

        val reorderedSame = remoteNewer.copy(
            pluginEcosystem = remoteNewer.pluginEcosystem!!.copy(
                installedPlugins = listOf(
                    BackupPluginMetaRecord(key = "alpha", name = "Alpha", version = "1.2.0", enabled = true, sourceUrl = "https://a.example/alpha.js"),
                    BackupPluginMetaRecord(key = "beta", name = "Beta", version = "1.0.0", enabled = true),
                ),
            ),
        )
        val orderOnly = mergeBackupSnapshots(local, reorderedSame)
        assertFalse(orderOnly.needsLocalApply)
        assertFalse(orderOnly.needsRemotePush)
    }

    @Test
    fun downloadToFileRetries429AndSyncWithTransportNotifiesSuccess() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"
        server.createContext("/dav/big.zip") { ex ->
            if (attempts.incrementAndGet() == 1) {
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(429, -1)
                ex.close()
                return@createContext
            }
            val payload = "stream-ok".toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("ETag", "\"strong-1\"")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.start()
        val tempFile = Files.createTempFile("gamanga-dav-dl-", ".zip").toFile()
        try {
            val client = WebDavClient(baseUrl, "u", "p", "dav")
            val etag = client.downloadToFile("dav/big.zip", tempFile)
            assertEquals("\"strong-1\"", etag)
            assertEquals("stream-ok", tempFile.readText(Charsets.UTF_8))
            assertTrue(attempts.get() >= 2)
        } finally {
            server.stop(0)
            tempFile.delete()
        }

        val (_, repo, mgr) = newEnv()
        val succeededCount = AtomicInteger(0)
        val engine = WebDavSyncEngine(
            repository = repo,
            dbFilePath = null,
            captureLocalSnapshot = mgr::captureLocalSnapshot,
            applySnapshotToDatabase = { snap, skip, del, dirty, preserveLocal ->
                mgr.applySnapshotToDatabase(snap, skip, del, dirty, preserveLocal)
            },
            resolveLocalModifiedAt = { 1L },
            encodeArchive = { "{}".toByteArray(Charsets.UTF_8) },
            readArchiveJson = { "{}" },
            onSyncSucceeded = { succeededCount.incrementAndGet() },
        )
        val transport = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "unit-transport"
            override suspend fun ensureBackupDir(): Boolean = true
            override suspend fun listBackups() = emptyList<app.gamanga.desktop.data.WebDavEntry>()
            override suspend fun downloadBackup(fileName: String): ByteArray = ByteArray(0)
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean = true
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean = true
        }
        val report = engine.syncWithTransport(transport)
        assertTrue(report.uploadedMerged)
        assertEquals(1, succeededCount.get())
    }
}
