package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.PREF_TAG_ORDER
import app.gamanga.desktop.data.SmartCollectionRule
import app.gamanga.desktop.data.WebDavDownloadResult
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.WebDavPutResult
import app.gamanga.desktop.data.WebDavPutStatus
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupSyncMergeTest {

    private fun newDb(): GamangaDatabase {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        return GamangaDatabase(driver)
    }

    @Test
    fun `mergeBackupSnapshots unions manga and read flags keeps newer progress and isolates device prefs`() {
        val local = BackupSnapshot(
            manga = listOf(
                BackupMangaRecord("k:1", "作品甲", "KOMGA", "1", null, "FFB5D4F4", null, 200L),
                BackupMangaRecord("k:2", "仅本机", "KOMGA", "2", "https://example.test/2.jpg", "FFB5D4F4", "作者B", 300L),
            ),
            chapters = listOf(
                BackupChapterRecord("k:1#c1", "k:1", "第1话", 0, isRead = false, pageCount = 20, lastOpenedAt = 100L),
                BackupChapterRecord("k:1#c2", "k:1", "第2话", 1, isRead = true, pageCount = 22, lastOpenedAt = 500L),
            ),
            progress = listOf(
                BackupProgressRecord("k:1", "k:1#c1", page = 5, totalPages = 20, updatedAt = 1_000L),
                BackupProgressRecord("k:2", "k:2#c1", page = 3, totalPages = 15, updatedAt = 2_000L),
            ),
            prefs = mapOf(
                LibraryRepository.PREF_LOCAL_LIBRARY_ROOT to "D:/deviceA/local",
                LibraryRepository.PREF_PROXY_HOST to "127.0.0.1",
                "reader.mode" to "STRIP",
            ),
            categories = listOf(BackupCategoryRecord("cat-local", "动作", 0, 100L)),
            mangaCategories = listOf(BackupMangaCategoryRecord("k:2", "cat-local")),
            bookmarks = listOf(BackupBookmarkRecord("k:1|k:1#c1|5", "k:1", "k:1#c1", "第1话", 5, "", 100L)),
        )

        val remote = BackupSnapshot(
            manga = listOf(
                BackupMangaRecord("k:1", "作品甲", "KOMGA", "1", "https://example.test/1.jpg", "FFB5D4F4", "作者A", 100L),
                BackupMangaRecord("k:3", "仅云端", "KAVITA", "3", "https://example.test/3.jpg", "FFB5D4F4", "作者C", 400L),
            ),
            chapters = listOf(
                BackupChapterRecord("k:1#c1", "k:1", "第1话", 0, isRead = true, pageCount = 20, lastOpenedAt = 900L),
                BackupChapterRecord("k:3#c1", "k:3", "第1话", 0, isRead = true, pageCount = 18, lastOpenedAt = 950L),
            ),
            progress = listOf(
                BackupProgressRecord("k:1", "k:1#c1", page = 18, totalPages = 20, updatedAt = 5_000L),
            ),
            prefs = mapOf(
                LibraryRepository.PREF_LOCAL_LIBRARY_ROOT to "E:/deviceB/local",
                "cookies.demo.example" to "secret=abc",
                "reader.theme" to "WARM",
            ),
            categories = listOf(BackupCategoryRecord("cat-remote", "动作", 0, 120L)),
            mangaCategories = listOf(BackupMangaCategoryRecord("k:1", "cat-remote")),
            bookmarks = listOf(BackupBookmarkRecord("k:3|k:3#c1|2", "k:3", "k:3#c1", "第1话", 2, "重点", 300L)),
        )

        val res = mergeBackupSnapshots(local, remote, nowMs = 9_999L)
        assertTrue(res.needsLocalApply)
        assertTrue(res.needsRemotePush)
        assertEquals(1, res.stats.addedLocalMangaCount)
        assertEquals(1, res.stats.addedRemoteMangaCount)
        assertEquals(1, res.stats.updatedLocalProgressCount)
        assertEquals(1, res.stats.updatedRemoteProgressCount)
        assertEquals(2, res.stats.newlyReadChaptersCount)

        // 书架并集 + 字段互补
        val k1 = res.merged.manga.first { it.id == "k:1" }
        assertEquals("https://example.test/1.jpg", k1.coverUrl)
        assertEquals("作者A", k1.author)
        assertEquals(3, res.merged.manga.size)

        // k:1 取云端更晚时间进度，k:2 保留本机进度
        assertEquals(18L, res.merged.progress.first { it.mangaId == "k:1" }.page)
        assertEquals(3L, res.merged.progress.first { it.mangaId == "k:2" }.page)

        // 章节已读取并集
        assertTrue(res.merged.chapters.first { it.id == "k:1#c1" }.isRead)
        assertEquals(900L, res.merged.chapters.first { it.id == "k:1#c1" }.lastOpenedAt)
        assertTrue(res.merged.chapters.first { it.id == "k:1#c2" }.isRead)

        // 同名分类去重到规范 id（cat-local），并重映射远端关联
        assertEquals(1, res.merged.categories.size)
        assertTrue(res.merged.mangaCategories.contains(BackupMangaCategoryRecord("k:1", "cat-local")))
        assertTrue(res.merged.mangaCategories.contains(BackupMangaCategoryRecord("k:2", "cat-local")))

        // 仅保留跨设备偏好，本机路径/代理/cookie 彻底隔离
        assertEquals("STRIP", res.merged.prefs["reader.mode"])
        assertEquals("WARM", res.merged.prefs["reader.theme"])
        assertNull(res.merged.prefs[LibraryRepository.PREF_LOCAL_LIBRARY_ROOT])
        assertNull(res.merged.prefs[LibraryRepository.PREF_PROXY_HOST])
        assertNull(res.merged.prefs["cookies.demo.example"])
    }

    @Test
    fun `two devices sync via WebDAV union books and converge without redundant re-upload`() = runTest {
        val fakeCloud = object : BackupManager.WebDavSyncTransport {
            val files = linkedMapOf<String, ByteArray>()
            var uploadCount = 0

            override suspend fun ensureBackupDir() = true
            override suspend fun listBackups(): List<WebDavEntry> =
                files.map { (name, bytes) -> WebDavEntry(name, bytes.size.toLong(), "") }

            override suspend fun downloadBackup(fileName: String): ByteArray =
                files[fileName] ?: error("missing $fileName")

            override suspend fun backupPrev(latestName: String, prevName: String): Boolean {
                val cur = files[latestName] ?: return false
                files[prevName] = cur
                return true
            }

            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                uploadCount++
                files[fileName] = bytes
                return true
            }
        }

        // 设备 A 数据
        val dbA = newDb()
        val repoA = LibraryRepository(dbA)
        val mgrA = BackupManager(dbA, repoA)
        repoA.addToLibrary(MangaEntry("k:100", "甲漫画", SourceId.KOMGA, "100"))
        dbA.mangaQueries.insertChapter("k:100#c1", "k:100", "第1话", 0, 1, 20, 1000)
        repoA.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, "C:/DeviceA/Books")
        dbA.mangaQueries.upsertProgress("k:100", "k:100#c1", 10, 20, 1000L)

        // A 首次同步 -> 上传云端
        val syncA1 = mgrA.syncWithTransport(fakeCloud)
        assertFalse(syncA1.remoteExisted)
        assertTrue(syncA1.uploadedMerged)
        assertEquals(1, fakeCloud.uploadCount)

        // 设备 B 独立数据（另一本书 + g:200 的新书签 + 不同本地路径）
        val dbB = newDb()
        val repoB = LibraryRepository(dbB)
        val mgrB = BackupManager(dbB, repoB)
        repoB.addToLibrary(MangaEntry("g:200", "乙漫画", SourceId.KAVITA, "200"))
        dbB.mangaQueries.insertChapter("g:200#c1", "g:200", "第1话", 0, 0, 16, 0)
        dbB.mangaQueries.upsertProgress("g:200", "g:200#c1", 4, 16, 2000L)
        repoB.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, "D:/DeviceB/Books")
        repoB.toggleBookmark("g:200", "g:200#c1", "第1话", 10)

        // B 双向同步 -> 拿到 A 的书与进度、保留自己路径不被 A 覆盖、把两本全集回推云端并留 prev
        val syncB1 = mgrB.syncWithTransport(fakeCloud)
        assertTrue(syncB1.remoteExisted)
        assertTrue(syncB1.uploadedMerged)
        assertEquals(2, syncB1.totalMangaCount)
        assertNotNull(dbB.mangaQueries.selectMangaById("k:100").executeAsOneOrNull())
        assertEquals(10, repoB.progressOf("k:100")?.page)
        assertEquals("D:/DeviceB/Books", repoB.getPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT))
        assertTrue(fakeCloud.files.containsKey(BackupManager.PREV_BACKUP_NAME))

        // A 再次同步 -> 拿到 B 新增的 乙漫画 和书签
        val syncA2 = mgrA.syncWithTransport(fakeCloud)
        assertNotNull(dbA.mangaQueries.selectMangaById("g:200").executeAsOneOrNull())
        assertEquals(4, repoA.progressOf("g:200")?.page)
        assertEquals("C:/DeviceA/Books", repoA.getPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT))
        assertEquals(1, dbA.mangaQueries.selectBookmarksByManga("g:200").executeAsList().size)

        // B 再次同步（双方已完全收敛）-> 不再触发重复上传
        val prevUploads = fakeCloud.uploadCount
        val syncB2 = mgrB.syncWithTransport(fakeCloud)
        assertFalse(syncB2.uploadedMerged)
        assertEquals(prevUploads, fakeCloud.uploadCount)
        assertTrue(syncA2.totalMangaCount == 2)
    }

    @Test
    fun `mergeBackupSnapshots merges mangaMetaOverrides by latest updatedAt and round-trips json`() {
        val local = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "书1", "KOMGA", "1", null, null, null, 100L)),
            metaOverrides = listOf(
                BackupMangaMetaOverrideRecord("k:1", "旧标题", "旧作者", null, 2020, updatedAt = 1_000L),
                BackupMangaMetaOverrideRecord("k:2", "本机标题", null, "本机简介", null, updatedAt = 2_000L),
            ),
        )
        val remote = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "书1", "KOMGA", "1", null, null, null, 100L)),
            metaOverrides = listOf(
                BackupMangaMetaOverrideRecord("k:1", "新标题", "新作者", "新简介", 2025, updatedAt = 3_000L),
                BackupMangaMetaOverrideRecord("k:3", null, "远端作者", null, null, updatedAt = 1_500L),
            ),
        )
        val res = mergeBackupSnapshots(local, remote, nowMs = 5_000L)
        assertTrue(res.needsLocalApply)
        assertTrue(res.needsRemotePush)
        assertEquals(3, res.merged.metaOverrides.size)
        val k1 = res.merged.metaOverrides.first { it.mangaId == "k:1" }
        assertEquals("新标题", k1.customTitle)
        assertEquals(2025, k1.customYear)

        val encoded = encodeBackupSnapshotJson(res.merged).toString(Charsets.UTF_8)
        val decoded = parseBackupSnapshotJson(encoded)
        assertEquals(3, decoded.metaOverrides.size)
        assertEquals("新标题", decoded.metaOverrides.first { it.mangaId == "k:1" }.customTitle)
    }

    @Test
    fun `syncWithTransport retries on precondition failure and merges concurrent remote update`() = runTest {
        val dbA = newDb()
        val repoA = LibraryRepository(dbA)
        val mgrA = BackupManager(dbA, repoA)
        repoA.addToLibrary(MangaEntry("k:1", "本机书", SourceId.KOMGA, "1"))

        val dbRemote = newDb()
        val repoRemote = LibraryRepository(dbRemote)
        val mgrRemote = BackupManager(dbRemote, repoRemote)
        repoRemote.addToLibrary(MangaEntry("g:1", "初始云端书", SourceId.KAVITA, "1"))
        val initialRemoteZip = mgrRemote.exportBackup()

        repoRemote.addToLibrary(MangaEntry("g:2", "并发写入书", SourceId.KAVITA, "2"))
        val concurrentRemoteZip = mgrRemote.exportBackup()

        var latestZip = initialRemoteZip
        var latestEtag = "\"v1\""
        var prevZip: ByteArray? = null
        var putAttempts = 0

        val transport = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "retry-test-endpoint"
            override suspend fun ensureBackupDir() = true
            override suspend fun listBackups(): List<WebDavEntry> =
                listOf(WebDavEntry(BackupManager.LATEST_BACKUP_NAME, latestZip.size.toLong(), "", latestEtag))

            override suspend fun downloadBackup(fileName: String): ByteArray = latestZip
            override suspend fun downloadBackupWithMeta(fileName: String): WebDavDownloadResult =
                WebDavDownloadResult(bytes = latestZip, etag = latestEtag)

            override suspend fun backupPrev(latestName: String, prevName: String): Boolean {
                prevZip = latestZip
                return true
            }

            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                if (fileName == BackupManager.PREV_BACKUP_NAME) prevZip = bytes
                return true
            }

            override suspend fun uploadBackupConditional(
                fileName: String,
                bytes: ByteArray,
                ifMatch: String?,
                ifNoneMatch: String?,
            ): WebDavPutResult {
                putAttempts++
                if (putAttempts == 1) {
                    assertEquals("\"v1\"", ifMatch)
                    latestZip = concurrentRemoteZip
                    latestEtag = "\"v2\""
                    return WebDavPutResult(WebDavPutStatus.PRECONDITION_FAILED, 412, latestEtag)
                }
                assertEquals("\"v2\"", ifMatch)
                latestZip = bytes
                latestEtag = "\"v3\""
                return WebDavPutResult(WebDavPutStatus.SUCCESS, 200, latestEtag)
            }
        }

        val report = mgrA.syncWithTransport(transport)
        assertTrue(report.uploadedMerged)
        assertEquals(2, putAttempts)
        assertNotNull(prevZip)
        val idsInA = dbA.mangaQueries.selectAllManga().executeAsList().map { it.id }.toSet()
        assertEquals(setOf("k:1", "g:1", "g:2"), idsInA)
    }

    @Test
    fun `syncWithTransport preserves latest slot when copy fails and upload rejects`() = runTest {
        val dbA = newDb()
        val repoA = LibraryRepository(dbA)
        val mgrA = BackupManager(dbA, repoA)
        repoA.addToLibrary(MangaEntry("k:1", "本机书", SourceId.KOMGA, "1"))

        val dbR = newDb()
        val repoR = LibraryRepository(dbR)
        val mgrR = BackupManager(dbR, repoR)
        repoR.addToLibrary(MangaEntry("g:1", "云端书", SourceId.KAVITA, "1"))
        val originalLatest = mgrR.exportBackup()

        val files = linkedMapOf<String, ByteArray>(BackupManager.LATEST_BACKUP_NAME to originalLatest)
        val transport = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "preserve-latest-endpoint"
            override suspend fun ensureBackupDir() = true
            override suspend fun listBackups(): List<WebDavEntry> =
                files.map { (name, bytes) -> WebDavEntry(name, bytes.size.toLong(), "", "\"v1\"") }

            override suspend fun downloadBackup(fileName: String): ByteArray = files[fileName]!!
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean = false
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                if (fileName == BackupManager.PREV_BACKUP_NAME) {
                    files[fileName] = bytes
                    return true
                }
                return false
            }

            override suspend fun uploadBackupConditional(
                fileName: String,
                bytes: ByteArray,
                ifMatch: String?,
                ifNoneMatch: String?,
            ): WebDavPutResult = WebDavPutResult(WebDavPutStatus.REJECTED, 501, null)
        }

        val ex = assertFailsWith<BackupUploadException> {
            mgrA.syncWithTransport(transport)
        }
        assertTrue(ex.message!!.contains("501"))
        assertTrue(files[BackupManager.LATEST_BACKUP_NAME]!!.contentEquals(originalLatest))
        assertTrue(files[BackupManager.PREV_BACKUP_NAME]!!.contentEquals(originalLatest))
    }

    @Test
    fun `syncWithTransport serializes concurrent calls on same endpoint key`() = runTest {
        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)
        val seedZip = mgr.exportBackup()

        val inFlight = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)
        val transport = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "shared-serial-endpoint"
            override suspend fun ensureBackupDir(): Boolean = true
            override suspend fun listBackups(): List<WebDavEntry> {
                val cur = inFlight.incrementAndGet()
                maxObserved.updateAndGet { prev -> maxOf(prev, cur) }
                delay(60)
                inFlight.decrementAndGet()
                return listOf(WebDavEntry(BackupManager.LATEST_BACKUP_NAME, seedZip.size.toLong(), "", "\"e1\""))
            }

            override suspend fun downloadBackup(fileName: String): ByteArray = seedZip
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean = true
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean = true
        }

        val first = async { mgr.syncWithTransport(transport) }
        val second = async { mgr.syncWithTransport(transport) }
        first.await()
        second.await()
        assertEquals(1, maxObserved.get(), "同端点并发同步必须串行执行")
    }

    @Test
    fun `captureLocalSnapshot exports full closure for non-library favorites tags and overrides without dangling refs`() {
        val db = newDb()
        val repo = LibraryRepository(db)
        val mgr = BackupManager(db, repo)

        // 书架外但已收藏 + 含已读章节与进度
        db.mangaQueries.insertGhostManga("fav:1", "仅收藏漫画", "KOMGA", "1", null, null, null)
        db.mangaQueries.setFavoriteFlag(1L, "fav:1")
        db.mangaQueries.insertChapter("fav:1#c1", "fav:1", "第1话", 0, 1, 20, 1_000L)
        db.mangaQueries.upsertProgress("fav:1", "fav:1#c1", 8, 20, 2_000L)

        // 书架外但挂了标签与元数据覆写
        db.mangaQueries.insertGhostManga("tag:2", "仅标签漫画", "KOMGA", "2", null, null, null)
        val tag = repo.createOrGetTag("精选").getOrThrow()
        repo.setMangaTags("tag:2", setOf(tag.id))
        db.mangaQueries.upsertMangaMetaOverride("tag:2", "自定义标题", null, null, 2024L, 3_000L)

        // 无任何引用或收藏的纯幽灵行，不应导出
        db.mangaQueries.insertGhostManga("ghost:3", "纯试读幽灵", "KOMGA", "3", null, null, null)

        val snap = mgr.captureLocalSnapshot()
        val exportedIds = snap.manga.map { it.id }.toSet()
        assertEquals(setOf("fav:1", "tag:2"), exportedIds)
        assertFalse(snap.manga.first { it.id == "fav:1" }.inLibrary)
        assertTrue(snap.manga.first { it.id == "fav:1" }.isFavorite)
        assertEquals(listOf("fav:1#c1"), snap.chapters.map { it.id })
        assertEquals(listOf("fav:1"), snap.progress.map { it.mangaId })
        assertEquals(listOf("tag:2"), snap.mangaTags.map { it.mangaId })
        assertEquals(listOf("tag:2"), snap.metaOverrides.map { it.mangaId })
    }

    @Test
    fun `two-way sync propagates unfavorite tag unbind tag deletion and smart collection deletion`() = runTest {
        val fakeCloud = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "tombstone-propagation-endpoint"
            val files = linkedMapOf<String, ByteArray>()
            override suspend fun ensureBackupDir() = true
            override suspend fun listBackups(): List<WebDavEntry> =
                files.map { (name, bytes) -> WebDavEntry(name, bytes.size.toLong(), "", "\"e\"") }

            override suspend fun downloadBackup(fileName: String): ByteArray = files[fileName]!!
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean {
                files[prevName] = files[latestName] ?: return false
                return true
            }

            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                files[fileName] = bytes
                return true
            }
        }

        val dbA = newDb()
        val repoA = LibraryRepository(dbA)
        val mgrA = BackupManager(dbA, repoA)
        repoA.addToLibrary(MangaEntry("k:1", "测试漫画", SourceId.KOMGA, "1"))
        repoA.setFavorite("k:1", true)
        val keepTag = repoA.createOrGetTag("保留标签").getOrThrow()
        val dropTag = repoA.createOrGetTag("待删标签").getOrThrow()
        repoA.setMangaTags("k:1", setOf(keepTag.id, dropTag.id))
        val sc = repoA.saveSmartCollection("待删合集", SmartCollectionRule(), pinToBar = true).getOrThrow()

        // A 首次同步，B 拉取形成一致基线
        mgrA.syncWithTransport(fakeCloud)
        val oldZipBeforeDeletions = fakeCloud.files[BackupManager.LATEST_BACKUP_NAME]!!

        val dbB = newDb()
        val repoB = LibraryRepository(dbB)
        val mgrB = BackupManager(dbB, repoB)
        mgrB.syncWithTransport(fakeCloud)
        assertTrue(dbB.mangaQueries.selectMangaById("k:1").executeAsOne().isFavorite == 1L)
        assertEquals(2, dbB.mangaQueries.selectAllTags().executeAsList().size)
        assertTrue(dbB.mangaQueries.selectAllSmartCollections().executeAsList().any { it.id == sc.id })

        // A 执行取消收藏、解绑保留标签、删除待删标签、删除智能合集
        Thread.sleep(5)
        repoA.setFavorite("k:1", false)
        repoA.setMangaTags("k:1", emptySet())
        repoA.deleteTag(dropTag.id)
        repoA.deleteSmartCollection(sc.id)

        // A 推送变更，B 拉取并收敛
        mgrA.syncWithTransport(fakeCloud)
        mgrB.syncWithTransport(fakeCloud)

        assertEquals(0L, dbB.mangaQueries.selectMangaById("k:1").executeAsOne().isFavorite)
        assertEquals(listOf("保留标签"), dbB.mangaQueries.selectAllTags().executeAsList().map { it.name })
        assertTrue(dbB.mangaQueries.selectAllMangaTags().executeAsList().isEmpty())
        assertTrue(dbB.mangaQueries.selectAllSmartCollections().executeAsList().none { it.id == sc.id })

        // 显式历史恢复（restoreBackup）仍保持非破坏性：从旧备份恢复不会删掉现有数据
        val dbC = newDb()
        val repoC = LibraryRepository(dbC)
        val mgrC = BackupManager(dbC, repoC)
        mgrC.restoreBackup(oldZipBeforeDeletions)
        assertEquals(1L, dbC.mangaQueries.selectMangaById("k:1").executeAsOne().isFavorite)
        assertEquals(2, dbC.mangaQueries.selectAllTags().executeAsList().size)
    }

    @Test
    fun `restoreBackup revives deleted favorite tag manga-tag and smart collection across subsequent two-way sync`() = runTest {
        val fakeCloud = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "restore-revive-tombstone-endpoint"
            val files = linkedMapOf<String, ByteArray>()
            override suspend fun ensureBackupDir() = true
            override suspend fun listBackups(): List<WebDavEntry> =
                files.map { (name, bytes) -> WebDavEntry(name, bytes.size.toLong(), "", "\"e\"") }

            override suspend fun downloadBackup(fileName: String): ByteArray = files[fileName]!!
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean {
                files[prevName] = files[latestName] ?: return false
                return true
            }

            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                files[fileName] = bytes
                return true
            }
        }

        val dbA = newDb()
        val repoA = LibraryRepository(dbA)
        val mgrA = BackupManager(dbA, repoA)
        repoA.addToLibrary(MangaEntry("k:1", "测试漫画", SourceId.KOMGA, "1"))
        repoA.setFavorite("k:1", true)
        val keepTag = repoA.createOrGetTag("保留标签").getOrThrow()
        val dropTag = repoA.createOrGetTag("待删标签").getOrThrow()
        repoA.setMangaTags("k:1", setOf(keepTag.id, dropTag.id))
        val sc = repoA.saveSmartCollection("待删合集", SmartCollectionRule(), pinToBar = true).getOrThrow()

        // A 与 B 同步基线并留存删除前的旧备份
        mgrA.syncWithTransport(fakeCloud)
        val oldZipBeforeDeletions = fakeCloud.files[BackupManager.LATEST_BACKUP_NAME]!!

        val dbB = newDb()
        val repoB = LibraryRepository(dbB)
        val mgrB = BackupManager(dbB, repoB)
        mgrB.syncWithTransport(fakeCloud)

        // A 删除标签/智能合集、解绑漫画标签、取消收藏并同步到云端与 B
        Thread.sleep(5)
        repoA.setFavorite("k:1", false)
        repoA.setMangaTags("k:1", emptySet())
        repoA.deleteTag(dropTag.id)
        repoA.deleteSmartCollection(sc.id)
        mgrA.syncWithTransport(fakeCloud)
        mgrB.syncWithTransport(fakeCloud)
        val deletedZipWithTombstones = fakeCloud.files[BackupManager.LATEST_BACKUP_NAME]!!

        assertEquals(0L, dbA.mangaQueries.selectMangaById("k:1").executeAsOne().isFavorite)
        assertTrue(dbA.mangaQueries.selectAllTags().executeAsList().none { it.name == "待删标签" })
        assertTrue(dbA.mangaQueries.selectAllMangaTags().executeAsList().isEmpty())
        assertTrue(dbA.mangaQueries.selectAllSmartCollections().executeAsList().none { it.id == sc.id })

        // A 用旧备份执行显式历史恢复，并再次与云端及 B 双向同步
        Thread.sleep(5)
        mgrA.restoreBackup(oldZipBeforeDeletions)
        mgrA.syncWithTransport(fakeCloud)
        mgrB.syncWithTransport(fakeCloud)

        // 恢复的收藏、标签、漫画-标签关联与智能合集均应保留且传播到 B，不被旧删除墓碑撤销
        for (db in listOf(dbA, dbB)) {
            assertEquals(1L, db.mangaQueries.selectMangaById("k:1").executeAsOne().isFavorite)
            val tagNames = db.mangaQueries.selectAllTags().executeAsList().map { it.name }.toSet()
            assertEquals(setOf("保留标签", "待删标签"), tagNames)
            assertEquals(2, db.mangaQueries.selectAllMangaTags().executeAsList().size)
            assertTrue(db.mangaQueries.selectAllSmartCollections().executeAsList().any { it.id == sc.id })
        }

        // 显式历史恢复不应把备份中的 state=0 删除墓碑写入本地 syncTombstone
        val dbClean = newDb()
        val repoClean = LibraryRepository(dbClean)
        val mgrClean = BackupManager(dbClean, repoClean)
        mgrClean.restoreBackup(deletedZipWithTombstones)
        assertTrue(dbClean.mangaQueries.selectAllSyncTombstones().executeAsList().none { it.state == 0L })
    }

    @Test
    fun `mergeBackupSnapshots separates local and remote id remaps on same-id collision and remaps tag order pref`() {
        val local = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "本机书", "KOMGA", "1", null, null, null, 100L)),
            categories = listOf(BackupCategoryRecord("c1", "动作", 0L, 100L)),
            mangaCategories = listOf(BackupMangaCategoryRecord("k:1", "c1")),
            tags = listOf(BackupTagRecord("t1", "科幻", "科幻", 100L)),
            mangaTags = listOf(BackupMangaTagRecord("k:1", "t1")),
            prefs = mapOf(PREF_TAG_ORDER to "t1"),
        )
        val remote = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:2", "远端书", "KOMGA", "2", null, null, null, 200L)),
            categories = listOf(BackupCategoryRecord("c1", "恋爱", 1L, 200L)),
            mangaCategories = listOf(BackupMangaCategoryRecord("k:2", "c1")),
            tags = listOf(BackupTagRecord("t1", "日常", "日常", 200L)),
            mangaTags = listOf(BackupMangaTagRecord("k:2", "t1")),
            prefs = mapOf(PREF_TAG_ORDER to "t1"),
        )

        val res = mergeBackupSnapshots(local, remote, nowMs = 5_000L)
        assertEquals(2, res.merged.categories.size)
        val catAction = res.merged.categories.first { it.name == "动作" }
        val catRomance = res.merged.categories.first { it.name == "恋爱" }
        assertNotEquals(catAction.id, catRomance.id)
        assertTrue(res.merged.mangaCategories.contains(BackupMangaCategoryRecord("k:1", catAction.id)))
        assertTrue(res.merged.mangaCategories.contains(BackupMangaCategoryRecord("k:2", catRomance.id)))

        assertEquals(2, res.merged.tags.size)
        val tagSciFi = res.merged.tags.first { it.name == "科幻" }
        val tagDaily = res.merged.tags.first { it.name == "日常" }
        assertNotEquals(tagSciFi.id, tagDaily.id)
        assertTrue(res.merged.mangaTags.contains(BackupMangaTagRecord("k:1", tagSciFi.id)))
        assertTrue(res.merged.mangaTags.contains(BackupMangaTagRecord("k:2", tagDaily.id)))
        assertEquals("${tagSciFi.id},${tagDaily.id}", res.merged.prefs[PREF_TAG_ORDER])
    }

    @Test
    fun `mergeBackupSnapshots handles large category bookmark and tag collections cleanly`() {
        val count = 1_500
        val localCats = (0 until count).map { i -> BackupCategoryRecord("lc-$i", "分类$i", i.toLong(), 100L) }
        val remoteCats = (count / 2 until count + count / 2).map { i ->
            BackupCategoryRecord("rc-$i", "分类$i", i.toLong(), 200L)
        }
        val localTags = (0 until count).map { i -> BackupTagRecord("lt-$i", "标签$i", "标签$i", 100L) }
        val remoteTags = (count / 2 until count + count / 2).map { i ->
            BackupTagRecord("rt-$i", "标签$i", "标签$i", 200L)
        }
        val localBms = (0 until count).map { i ->
            BackupBookmarkRecord("lb-$i", "k:1", "k:1#c1", "第1话", i.toLong(), "l", 100L)
        }
        val remoteBms = (count / 2 until count + count / 2).map { i ->
            BackupBookmarkRecord("rb-$i", "k:1", "k:1#c1", "第1话", i.toLong(), "r", 200L)
        }

        val res = mergeBackupSnapshots(
            local = BackupSnapshot(
                manga = listOf(BackupMangaRecord("k:1", "甲", "KOMGA", "1", null, null, null, 100L)),
                categories = localCats,
                tags = localTags,
                bookmarks = localBms,
            ),
            remote = BackupSnapshot(
                manga = listOf(BackupMangaRecord("k:1", "甲", "KOMGA", "1", null, null, null, 100L)),
                categories = remoteCats,
                tags = remoteTags,
                bookmarks = remoteBms,
            ),
            nowMs = 10_000L,
        )
        val expectedTotal = count + count / 2
        assertEquals(expectedTotal, res.merged.categories.size)
        assertEquals(expectedTotal, res.merged.tags.size)
        assertEquals(expectedTotal, res.merged.bookmarks.size)
    }

    @Test
    fun `webDav sync isolates local disk manga while preserving WebDAV mounts online books and local backups`() = runTest {
        val fakeCloud = object : BackupManager.WebDavSyncTransport {
            override fun endpointKey(): String = "isolate-local-disk-endpoint"
            val files = linkedMapOf<String, ByteArray>()
            var uploadCount = 0
            override suspend fun ensureBackupDir() = true
            override suspend fun listBackups(): List<WebDavEntry> =
                files.map { (name, bytes) -> WebDavEntry(name, bytes.size.toLong(), "", "\"e\"") }
            override suspend fun downloadBackup(fileName: String): ByteArray = files[fileName]!!
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean {
                files[prevName] = files[latestName] ?: return false
                return true
            }
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean {
                uploadCount++
                files[fileName] = bytes
                return true
            }
        }

        val dbA = newDb()
        val repoA = LibraryRepository(dbA)
        val mgrA = BackupManager(dbA, repoA)
        repoA.addToLibrary(MangaEntry("local:diskA", "A本机硬盘书", SourceId.LOCAL, "diskA"))
        repoA.addToLibrary(MangaEntry("local:wdv_shared1", "WebDAV挂载书", SourceId.LOCAL, "wdv_shared1"))
        repoA.addToLibrary(MangaEntry("k:online1", "在线书", SourceId.KOMGA, "online1"))
        dbA.mangaQueries.insertChapter("local:diskA#c1", "local:diskA", "第1话", 0, 1, 10, 100L)
        dbA.mangaQueries.upsertProgress("local:diskA", "local:diskA#c1", 5, 10, 500L)
        dbA.mangaQueries.upsertProgress("local:wdv_shared1", "wd_c1", 3, 12, 600L)
        repoA.setPref(LibraryRepository.PREF_PINNED, "local:diskA,local:wdv_shared1,k:online1")
        val bhA = app.gamanga.desktop.data.BrowseHistoryStore(repoA)
        bhA.record(app.gamanga.desktop.data.BrowseHistoryEntry(SourceId.LOCAL, "diskA", "A本机硬盘书", visitedAt = 100L))
        bhA.record(app.gamanga.desktop.data.BrowseHistoryEntry(SourceId.LOCAL, "wdv_shared1", "WebDAV挂载书", visitedAt = 200L))
        bhA.record(app.gamanga.desktop.data.BrowseHistoryEntry(SourceId.KOMGA, "online1", "在线书", visitedAt = 300L))

        // 本地完整备份仍应保留本机硬盘书
        val localZip = mgrA.exportBackup()
        val localRestoredSnap = parseBackupSnapshotJson(mgrA.readSingleJson(localZip)!!)
        assertTrue(localRestoredSnap.manga.any { it.id == "local:diskA" })

        // A 首次 WebDAV 同步：云端绝不包含本机硬盘书、其置顶与浏览历史，但保留 WebDAV 挂载书和在线书
        mgrA.syncWithTransport(fakeCloud)
        val cloudSnapA = parseBackupSnapshotJson(mgrA.readSingleJson(fakeCloud.files[BackupManager.LATEST_BACKUP_NAME]!!)!!)
        assertEquals(setOf("local:wdv_shared1", "k:online1"), cloudSnapA.manga.map { it.id }.toSet())
        assertEquals("local:wdv_shared1,k:online1", cloudSnapA.prefs[LibraryRepository.PREF_PINNED])
        assertEquals(
            setOf("wdv_shared1", "online1"),
            app.gamanga.desktop.data.BrowseHistoryStore.decode(cloudSnapA.prefs[LibraryRepository.PREF_BROWSE_HISTORY])
                .map { it.sourceMangaId }.toSet(),
        )
        assertTrue(splitCsvPref(repoA.getPref(LibraryRepository.PREF_PINNED)).contains("local:diskA"))

        // B 也有自己的本机硬盘书、置顶和浏览历史
        val dbB = newDb()
        val repoB = LibraryRepository(dbB)
        val mgrB = BackupManager(dbB, repoB)
        repoB.addToLibrary(MangaEntry("local:diskB", "B本机硬盘书", SourceId.LOCAL, "diskB"))
        repoB.setPref(LibraryRepository.PREF_PINNED, "local:diskB")
        val bhB = app.gamanga.desktop.data.BrowseHistoryStore(repoB)
        bhB.record(app.gamanga.desktop.data.BrowseHistoryEntry(SourceId.LOCAL, "diskB", "B本机硬盘书", visitedAt = 400L))

        // B 双向同步：不会出现 A 的本地书，同时保留 B 自己的本地书、置顶与浏览历史
        mgrB.syncWithTransport(fakeCloud)
        val idsInB = dbB.mangaQueries.selectAllManga().executeAsList().map { it.id }.toSet()
        assertEquals(setOf("local:diskB", "local:wdv_shared1", "k:online1"), idsInB)
        assertTrue(splitCsvPref(repoB.getPref(LibraryRepository.PREF_PINNED)).containsAll(listOf("local:diskB", "local:wdv_shared1", "k:online1")))
        assertEquals(
            setOf("diskB", "wdv_shared1", "online1"),
            app.gamanga.desktop.data.BrowseHistoryStore.decode(repoB.getPref(LibraryRepository.PREF_BROWSE_HISTORY))
                .map { it.sourceMangaId }.toSet(),
        )

        // 模拟云端残留旧版包含 local:legacyDisk 的脏快照 -> 拉取时不写入 B，并自动回推净化后的云端快照，再次同步收敛
        val legacySnap = cloudSnapA.copy(
            manga = cloudSnapA.manga + BackupMangaRecord("local:legacyDisk", "旧脏数据", "LOCAL", "legacyDisk", null, null, null, 50L),
            prefs = cloudSnapA.prefs + (LibraryRepository.PREF_PINNED to "local:legacyDisk,local:wdv_shared1,k:online1"),
        )
        val legacyZip = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry(BackupManager.ENTRY_NAME))
                zip.write(encodeBackupSnapshotJson(legacySnap))
                zip.closeEntry()
            }
        }.toByteArray()
        fakeCloud.files[BackupManager.LATEST_BACKUP_NAME] = legacyZip

        val purgeReport = mgrB.syncWithTransport(fakeCloud)
        assertTrue(purgeReport.uploadedMerged)
        assertNull(dbB.mangaQueries.selectMangaById("local:legacyDisk").executeAsOneOrNull())
        val cleanedCloud = parseBackupSnapshotJson(mgrB.readSingleJson(fakeCloud.files[BackupManager.LATEST_BACKUP_NAME]!!)!!)
        assertTrue(cleanedCloud.manga.none { it.id == "local:legacyDisk" })

        val uploadsBefore = fakeCloud.uploadCount
        val converged = mgrB.syncWithTransport(fakeCloud)
        assertFalse(converged.uploadedMerged)
        assertEquals(uploadsBefore, fakeCloud.uploadCount)

        // 云端列表单向恢复同样排除脏快照中的他机本机硬盘书并保留 B 自己的置顶
        mgrB.restoreCloudBackup(legacyZip, skipDeviceLocalPrefs = true)
        assertNull(dbB.mangaQueries.selectMangaById("local:legacyDisk").executeAsOneOrNull())
        assertTrue(splitCsvPref(repoB.getPref(LibraryRepository.PREF_PINNED)).contains("local:diskB"))

        // 远端下发全局进度清空墓碑 "*" 不得误删 B 自己的本机硬盘书进度
        dbB.mangaQueries.insertChapter("local:diskB#c1", "local:diskB", "第1话", 0, 0, 10, 100L)
        dbB.mangaQueries.upsertProgress("local:diskB", "local:diskB#c1", 7, 10, 200L)
        val clearSnap = cloudSnapA.copy(
            syncTombstones = listOf(
                BackupSyncTombstoneRecord(LibraryRepository.SYNC_ENTITY_PROGRESS, "*", 0, System.currentTimeMillis() + 5_000L),
            ),
        )
        val clearZip = java.io.ByteArrayOutputStream().apply {
            java.util.zip.ZipOutputStream(this).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry(BackupManager.ENTRY_NAME))
                zip.write(encodeBackupSnapshotJson(clearSnap))
                zip.closeEntry()
            }
        }.toByteArray()
        fakeCloud.files[BackupManager.LATEST_BACKUP_NAME] = clearZip
        mgrB.syncWithTransport(fakeCloud)
        assertEquals(7, repoB.progressOf("local:diskB")?.page)
    }
}
