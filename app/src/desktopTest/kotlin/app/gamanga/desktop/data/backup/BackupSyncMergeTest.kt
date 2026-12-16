package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
                BackupMangaRecord("k:1", "作品甲", "KOMIIC", "1", null, "FFB5D4F4", null, 200L),
                BackupMangaRecord("k:2", "仅本机", "KOMIIC", "2", "https://example.test/2.jpg", "FFB5D4F4", "作者B", 300L),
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
                BackupMangaRecord("k:1", "作品甲", "KOMIIC", "1", "https://example.test/1.jpg", "FFB5D4F4", "作者A", 100L),
                BackupMangaRecord("k:3", "仅云端", "GODA", "3", "https://example.test/3.jpg", "FFB5D4F4", "作者C", 400L),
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
                "cookies.komiic.cc" to "secret=abc",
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
        assertNull(res.merged.prefs["cookies.komiic.cc"])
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
        repoA.addToLibrary(MangaEntry("k:100", "甲漫画", SourceType.KOMIIC, "100"))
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
        repoB.addToLibrary(MangaEntry("g:200", "乙漫画", SourceType.GODA, "200"))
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
            manga = listOf(BackupMangaRecord("k:1", "书1", "KOMIIC", "1", null, null, null, 100L)),
            metaOverrides = listOf(
                BackupMangaMetaOverrideRecord("k:1", "旧标题", "旧作者", null, 2020, updatedAt = 1_000L),
                BackupMangaMetaOverrideRecord("k:2", "本机标题", null, "本机简介", null, updatedAt = 2_000L),
            ),
        )
        val remote = BackupSnapshot(
            manga = listOf(BackupMangaRecord("k:1", "书1", "KOMIIC", "1", null, null, null, 100L)),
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
}
