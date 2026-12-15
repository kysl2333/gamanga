package app.gamanga.desktop.data

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.SourceChapter
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AutoCleanReadDownloadsTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `v11 database migrates idempotently to v12 with readAt column`() {
        val dbPath = temp.newFile("v11-mig.db").toPath()
        val d = JdbcSqliteDriver("jdbc:sqlite:${dbPath.toAbsolutePath()}")
        // 建最小老库但缺少 readAt，模拟 v11 库升级
        app.gamanga.desktop.db.GamangaDatabase.Schema.create(d)
        d.execute(null, "PRAGMA user_version = 11", 0)
        d.close()

        val db = GamangaDatabaseFactory.create(dbPath)
        assertTrue(GamangaDatabaseFactory.latestMigrationVersion() >= 12L)
        db.mangaQueries.insertManga("k:1", "测试", "KOMIIC", "1", null, null, null, 100L)
        db.mangaQueries.insertChapter("k:1#c1", "k:1", "第1话", 0L, 0L, 10L, 0L)
        db.mangaQueries.markChapterReadAt(9_999L, "k:1#c1")
        assertEquals(9_999L, db.mangaQueries.selectChapterById("k:1#c1").executeAsOne().readAt)
    }

    @Test
    fun `selectExpiredReadDownloads enforces all five safety guards`() {
        val now = 20L * 86_400_000L
        val oldRead = now - 10L * 86_400_000L
        val recentRead = now - 2L * 86_400_000L
        val candidates = listOf(
            // 1. 应清理：网络源、已读满10天、无书签、非活跃
            CompletedDownloadAutoCleanRow(
                id = "komiic:1#c1", mangaId = "komiic:1", chapterId = "c1",
                source = SourceType.KOMIIC.name, totalBytes = 1000L, downloadUpdatedAt = oldRead,
                isRead = true, readAt = oldRead, lastOpenedAt = oldRead, hasBookmark = false,
            ),
            // 2. 保护：本地源不清理
            CompletedDownloadAutoCleanRow(
                id = "local:1#c1", mangaId = "local:1", chapterId = "c1",
                source = SourceType.LOCAL.name, totalBytes = 1000L, downloadUpdatedAt = oldRead,
                isRead = true, readAt = oldRead, lastOpenedAt = oldRead, hasBookmark = false,
            ),
            // 3. 保护：未读不清理
            CompletedDownloadAutoCleanRow(
                id = "komiic:1#c2", mangaId = "komiic:1", chapterId = "c2",
                source = SourceType.KOMIIC.name, totalBytes = 1000L, downloadUpdatedAt = oldRead,
                isRead = false, readAt = 0L, lastOpenedAt = oldRead, hasBookmark = false,
            ),
            // 4. 保护：未满 N 天不清理
            CompletedDownloadAutoCleanRow(
                id = "komiic:1#c3", mangaId = "komiic:1", chapterId = "c3",
                source = SourceType.KOMIIC.name, totalBytes = 1000L, downloadUpdatedAt = recentRead,
                isRead = true, readAt = recentRead, lastOpenedAt = recentRead, hasBookmark = false,
            ),
            // 5. 保护：带书签默认不清理
            CompletedDownloadAutoCleanRow(
                id = "komiic:1#c4", mangaId = "komiic:1", chapterId = "c4",
                source = SourceType.KOMIIC.name, totalBytes = 1000L, downloadUpdatedAt = oldRead,
                isRead = true, readAt = oldRead, lastOpenedAt = oldRead, hasBookmark = true,
            ),
            // 6. 保护：正在阅读中不清理
            CompletedDownloadAutoCleanRow(
                id = "komiic:1#c5", mangaId = "komiic:1", chapterId = "c5",
                source = SourceType.KOMIIC.name, totalBytes = 1000L, downloadUpdatedAt = oldRead,
                isRead = true, readAt = oldRead, lastOpenedAt = oldRead, hasBookmark = false,
            ),
        )

        val pickedProtected = AutoCleanReadDownloads.selectExpiredReadDownloads(
            candidates = candidates,
            retentionDays = 7,
            includeBookmarked = false,
            activeReaderChapterIds = setOf("komiic:1#c5"),
            nowMs = now,
        )
        assertEquals(listOf("komiic:1#c1"), pickedProtected.map { it.id })

        val pickedWithBookmarks = AutoCleanReadDownloads.selectExpiredReadDownloads(
            candidates = candidates,
            retentionDays = 7,
            includeBookmarked = true,
            activeReaderChapterIds = setOf("komiic:1#c5"),
            nowMs = now,
        )
        assertEquals(listOf("komiic:1#c1", "komiic:1#c4"), pickedWithBookmarks.map { it.id })
    }

    @Test
    fun `runCleanup deletes only expired downloads while respecting bookmark in db`() {
        val db = GamangaDatabaseFactory.create(temp.newFile("clean.db").toPath())
        val repo = LibraryRepository(db)
        val dlRoot = temp.newFolder("dl").toPath()
        val dm = DownloadManager(db = db, rootDir = dlRoot, libraryRepository = repo)

        val entry = MangaEntry("komiic:9", "测漫", SourceType.KOMIIC, "9")
        repo.addToLibrary(entry)
        repo.syncChapters(
            "komiic:9",
            listOf(
                SourceChapter("c1", "第1话", 0),
                SourceChapter("c2", "第2话", 1),
            ),
        )
        val oldTs = System.currentTimeMillis() - 10L * 86_400_000L
        db.downloadQueries.upsertDownload("komiic:9#c1", "komiic:9", "c1", "第1话", 5L, 5L, "COMPLETED", null, 2048L, oldTs, oldTs)
        db.downloadQueries.upsertDownload("komiic:9#c2", "komiic:9", "c2", "第2话", 5L, 5L, "COMPLETED", null, 4096L, oldTs, oldTs)
        db.mangaQueries.markChapterReadAt(oldTs, "komiic:9#c1")
        db.mangaQueries.markChapterReadAt(oldTs, "komiic:9#c2")
        // c2 添加书签（bookmark.chapterId = 源站 chapterId "c2"）
        repo.toggleBookmark("komiic:9", "c2", "第2话", 1)

        val report = AutoCleanReadDownloads.runCleanup(repo, dm, activeReaderChapterIds = emptySet())
        assertEquals(1, report.deletedChapters)
        assertEquals(2048L, report.freedBytes)
        assertEquals(null, db.downloadQueries.selectDownloadById("komiic:9#c1").executeAsOneOrNull())
        assertEquals("COMPLETED", db.downloadQueries.selectDownloadById("komiic:9#c2").executeAsOneOrNull()?.status)
    }
}
