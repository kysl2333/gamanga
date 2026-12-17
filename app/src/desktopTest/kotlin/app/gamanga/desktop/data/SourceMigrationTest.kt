package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceMigrationTest {
    private fun fixture(): Triple<JdbcSqliteDriver, GamangaDatabase, LibraryRepository> {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        repo.importFromSource(SourceType.KOMIIC, SourceManga("old", "原书"), listOf(SourceChapter("c1", "第一话", 0, pageCount = 20)))
        repo.saveProgress(ReadingProgress("komiic:old", "komiic:old#c1", 5, 20))
        repo.setChapterRead("komiic:old#c1", true)
        repo.setChapterOpened("komiic:old#c1")
        repo.togglePin("komiic:old")
        return Triple(driver, db, repo)
    }

    private fun plan(repo: LibraryRepository) = SourceMigration.plan(
        repo,
        MangaEntry("komiic:old", "原书", SourceType.KOMIIC, "old"),
        MigrateCandidate(SourceType.GODA, SourceManga("new", "新书"), listOf(SourceChapter("c2", "新第一话", 0, pageCount = 3)), 3, "标题完全相同"),
    )

    @Test
    fun `failed destination insert preserves original book chapters progress and pin`() {
        val (driver, db, repo) = fixture()
        val before = repo.chaptersOf("komiic:old")
        val progress = repo.progressOf("komiic:old")
        driver.execute(null, """
            CREATE TRIGGER fail_migration BEFORE INSERT ON manga WHEN NEW.id = 'goda:new'
            BEGIN SELECT RAISE(ABORT, 'migration fault'); END
        """.trimIndent(), 0)
        assertFails { SourceMigration.execute(repo, plan(repo)) }
        assertEquals(before, repo.chaptersOf("komiic:old"))
        assertEquals(progress, repo.progressOf("komiic:old"))
        assertEquals("komiic:old", repo.getPref(LibraryRepository.PREF_PINNED))
        assertNull(db.mangaQueries.selectMangaById("goda:new").executeAsOneOrNull())
    }

    @Test
    fun `failed progress write rolls back destination and restores original pin state`() {
        val (driver, db, repo) = fixture()
        val before = repo.chaptersOf("komiic:old")
        val progress = repo.progressOf("komiic:old")
        driver.execute(null, """
            CREATE TRIGGER fail_progress BEFORE INSERT ON readingProgress WHEN NEW.mangaId = 'goda:new'
            BEGIN SELECT RAISE(ABORT, 'progress fault'); END
        """.trimIndent(), 0)
        assertFails { SourceMigration.execute(repo, plan(repo)) }
        assertEquals(before, repo.chaptersOf("komiic:old"))
        assertEquals(progress, repo.progressOf("komiic:old"))
        assertNull(db.mangaQueries.selectMangaById("goda:new").executeAsOneOrNull())
        assertTrue(repo.chaptersOf("goda:new").isEmpty())
        assertNull(repo.progressOf("goda:new"))
        assertEquals("komiic:old", repo.getPref(LibraryRepository.PREF_PINNED))
        repo.togglePin("komiic:old")
        assertEquals("", repo.getPref(LibraryRepository.PREF_PINNED), "回滚后内存仍应识别原书已置顶")
    }

    @Test
    fun `successful migration maps read state progress and pin`() {
        val (_, db, repo) = fixture()
        assertEquals("goda:new", SourceMigration.execute(repo, plan(repo)))
        assertNull(db.mangaQueries.selectMangaById("komiic:old").executeAsOneOrNull())
        assertTrue(repo.chaptersOf("goda:new").single().read)
        assertTrue(repo.chaptersOf("goda:new").single().lastOpenedAt > 0)
        assertEquals(2, repo.progressOf("goda:new")?.page)
        assertEquals(3, repo.progressOf("goda:new")?.totalPages)
        assertEquals("goda:new", repo.getPref(LibraryRepository.PREF_PINNED))
    }

    @Test
    fun `copymanga migration fetches chapters for at most one best candidate`() = kotlinx.coroutines.runBlocking {
        val fetched = mutableListOf<String>()
        val fakeCopy = object : app.gamanga.desktop.source.SourceAdapter {
            override val type = SourceType.COPYMANGA
            override val displayName = "拷贝漫画"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = listOf(
                SourceManga("a", "鬼灭之刃 外传"),
                SourceManga("b", "鬼灭之刃"),
                SourceManga("c", "鬼灭之刃 全彩版"),
            )
            override suspend fun detail(mangaId: String) = SourceManga(mangaId, mangaId)
            override suspend fun chapters(mangaId: String): List<SourceChapter> {
                fetched += mangaId
                return listOf(SourceChapter("$mangaId#1", "第1话", 0))
            }
            override suspend fun pages(chapterId: String) = emptyList<app.gamanga.desktop.source.PageImage>()
        }
        val entry = MangaEntry("komiic:1", "鬼灭之刃", SourceType.KOMIIC, "1")
        val results = SourceMigration.candidatesFrom(fakeCopy, entry, "鬼灭之刃")
        assertEquals(3, results.size)
        assertEquals(listOf("b"), fetched)
        assertEquals(1, results.first { it.manga.sourceId == "b" }.chapters.size)
        assertTrue(results.first { it.manga.sourceId == "a" }.chapters.isEmpty())
    }

    @Test
    fun `migration preserves old manga and downloads when old book has downloaded chapters`() {
        val (_, db, repo) = fixture()
        db.downloadQueries.upsertDownload(
            id = "komiic:old#c1",
            mangaId = "komiic:old",
            chapterId = "komiic:old#c1",
            name = "第一话",
            pageCount = 20L,
            downloadedPages = 20L,
            status = "COMPLETED",
            error = null,
            totalBytes = 1024L,
            updatedAt = 100L,
            createdAt = 100L,
        )
        assertEquals("goda:new", SourceMigration.execute(repo, plan(repo)))
        val oldRow = db.mangaQueries.selectMangaById("komiic:old").executeAsOneOrNull()
        assertTrue(oldRow != null, "旧源有下载记录时必须保留旧源漫画行")
        assertEquals(0L, oldRow.inLibrary, "旧源应移出书架，避免与新源重复展示")
        assertNull(repo.progressOf("komiic:old"), "旧源阅读进度应已迁移并清理")
        assertTrue(repo.hasDownloads("komiic:old"), "旧源下载记录应完整保留")
        assertEquals("goda:new", repo.getPref(LibraryRepository.PREF_PINNED))
        assertEquals(2, repo.progressOf("goda:new")?.page)
    }

    @Test
    fun `failed migration with downloads rolls back inLibrary and progress on old book`() {
        val (driver, db, repo) = fixture()
        db.downloadQueries.upsertDownload(
            id = "komiic:old#c1",
            mangaId = "komiic:old",
            chapterId = "komiic:old#c1",
            name = "第一话",
            pageCount = 20L,
            downloadedPages = 20L,
            status = "COMPLETED",
            error = null,
            totalBytes = 1024L,
            updatedAt = 100L,
            createdAt = 100L,
        )
        val beforeProgress = repo.progressOf("komiic:old")
        driver.execute(null, """
            CREATE TRIGGER fail_new_after_hide BEFORE INSERT ON manga WHEN NEW.id = 'goda:new'
            BEGIN SELECT RAISE(ABORT, 'insert fault after hide'); END
        """.trimIndent(), 0)
        assertFails { SourceMigration.execute(repo, plan(repo)) }
        val oldRow = db.mangaQueries.selectMangaById("komiic:old").executeAsOneOrNull()
        assertTrue(oldRow != null && oldRow.inLibrary == 1L, "回滚后旧书应仍在书架中")
        assertEquals(beforeProgress, repo.progressOf("komiic:old"), "回滚后旧书进度应完整恢复")
        assertTrue(repo.hasDownloads("komiic:old"), "回滚后旧书下载记录应完整保留")
        assertEquals("komiic:old", repo.getPref(LibraryRepository.PREF_PINNED))
        assertNull(db.mangaQueries.selectMangaById("goda:new").executeAsOneOrNull())
    }

    @Test
    fun `candidatesFrom appends up to two extra fallback candidates per source`() = kotlinx.coroutines.runBlocking {
        val fakeGoda = object : app.gamanga.desktop.source.SourceAdapter {
            override val type = SourceType.GODA
            override val displayName = "GoDa 漫画"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = listOf(
                SourceManga("1", "出包女王"),
                SourceManga("2", "完全无关作品A"),
                SourceManga("3", "完全无关作品B"),
                SourceManga("4", "完全无关作品C"),
            )
            override suspend fun detail(mangaId: String) = SourceManga(mangaId, mangaId)
            override suspend fun chapters(mangaId: String) = listOf(SourceChapter("$mangaId#1", "第1话", 0))
            override suspend fun pages(chapterId: String) = emptyList<app.gamanga.desktop.source.PageImage>()
        }
        val entry = MangaEntry("copymanga:1", "出包女王", SourceType.COPYMANGA, "1")
        val results = SourceMigration.candidatesFrom(fakeGoda, entry, "出包女王")
        assertEquals(3, results.size, "除 1 个高分命中外应额外追加最多 2 个相近结果候选")
        assertEquals("1", results[0].manga.sourceId)
        assertEquals(listOf("2", "3"), results.drop(1).map { it.manga.sourceId })
        assertTrue(results.drop(1).all { it.matchLabel == "相近结果" })
    }

    @Test
    fun `rejects navigation-only partial and empty candidates while keeping original book intact`() {
        val (_, db, repo) = fixture()
        val entry = MangaEntry("komiic:old", "原书", SourceType.KOMIIC, "old")
        val beforeChapters = repo.chaptersOf("komiic:old")
        val beforeProgress = repo.progressOf("komiic:old")

        val navOnly = MigrateCandidate(
            source = SourceType.GODA,
            manga = SourceManga("nav", "仅导航书"),
            chapters = listOf(SourceChapter("entry", "开始阅读", 0, navigationOnly = true)),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = true,
        )
        assertEquals(CandidateCatalogStatus.NAVIGATION_ONLY, navOnly.catalogStatus)
        assertTrue(!navOnly.isMigratable)

        val partial = MigrateCandidate(
            source = SourceType.GODA,
            manga = SourceManga("part", "半成品书"),
            chapters = listOf(
                SourceChapter("c1", "第1话", 0, navigationOnly = false),
                SourceChapter("more", "更多章节", 1, navigationOnly = true),
            ),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = true,
        )
        assertEquals(CandidateCatalogStatus.PARTIAL, partial.catalogStatus)
        assertTrue(!partial.isMigratable)

        val emptyLoaded = MigrateCandidate(
            source = SourceType.GODA,
            manga = SourceManga("empty", "空目录书"),
            chapters = emptyList(),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = true,
        )
        assertEquals(CandidateCatalogStatus.EMPTY, emptyLoaded.catalogStatus)
        assertTrue(!emptyLoaded.isMigratable)

        for (bad in listOf(navOnly, partial, emptyLoaded)) {
            val badPlan = SourceMigration.plan(repo, entry, bad)
            assertFails { SourceMigration.execute(repo, badPlan) }
        }
        assertEquals(beforeChapters, repo.chaptersOf("komiic:old"))
        assertEquals(beforeProgress, repo.progressOf("komiic:old"))
        assertEquals("komiic:old", repo.getPref(LibraryRepository.PREF_PINNED))
        assertNull(db.mangaQueries.selectMangaById("goda:nav").executeAsOneOrNull())
        assertNull(db.mangaQueries.selectMangaById("goda:part").executeAsOneOrNull())
        assertNull(db.mangaQueries.selectMangaById("goda:empty").executeAsOneOrNull())
    }

    @Test
    fun `allows migration when candidate has a single real chapter`() {
        val (_, _, repo) = fixture()
        val entry = MangaEntry("komiic:old", "原书", SourceType.KOMIIC, "old")
        val singleReal = MigrateCandidate(
            source = SourceType.GODA,
            manga = SourceManga("one", "单话书"),
            chapters = listOf(SourceChapter("only1", "全一话", 0, pageCount = 12, navigationOnly = false)),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = true,
        )
        assertEquals(CandidateCatalogStatus.COMPLETE, singleReal.catalogStatus)
        assertTrue(singleReal.isMigratable)
        val migrationPlan = SourceMigration.plan(repo, entry, singleReal)
        assertEquals(0, migrationPlan.alignedChapterIndex)
        assertEquals(5, migrationPlan.alignedPage)
        val newId = SourceMigration.execute(repo, migrationPlan)
        assertEquals("goda:one", newId)
        assertEquals("goda:one#only1", repo.progressOf(newId)?.chapterId)
        assertEquals(5, repo.progressOf(newId)?.page)
    }

    @Test
    fun `plan and execute align consistently when candidate chapters are unordered`() {
        val (_, _, repo) = fixture()
        repo.importFromSource(
            SourceType.KOMIIC,
            SourceManga("multi", "多话书"),
            listOf(
                SourceChapter("c1", "第1话", 0, pageCount = 20),
                SourceChapter("c2", "第2话", 1, pageCount = 20),
                SourceChapter("c3", "第3话", 2, pageCount = 20),
            ),
        )
        repo.saveProgress(ReadingProgress("komiic:multi", "komiic:multi#c2", page = 7, totalPages = 20))
        val entry = MangaEntry("komiic:multi", "多话书", SourceType.KOMIIC, "multi")
        val unorderedCandidate = MigrateCandidate(
            source = SourceType.GODA,
            manga = SourceManga("unordered", "多话书"),
            chapters = listOf(
                SourceChapter("n3", "第3话", 2, pageCount = 20),
                SourceChapter("n1", "第1话", 0, pageCount = 20),
                SourceChapter("n2", "第2话", 1, pageCount = 20),
            ),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = true,
        )
        val migrationPlan = SourceMigration.plan(repo, entry, unorderedCandidate)
        assertEquals(1, migrationPlan.alignedChapterIndex)
        assertEquals(7, migrationPlan.alignedPage)
        val newId = SourceMigration.execute(repo, migrationPlan)
        assertEquals("goda:unordered", newId)
        assertEquals("goda:unordered#n2", repo.progressOf(newId)?.chapterId)
        assertEquals(7, repo.progressOf(newId)?.page)
    }

    @Test
    fun `fetchChaptersForCandidate keeps chaptersLoaded false on network error instead of locking EMPTY`() = kotlinx.coroutines.runBlocking {
        val failingAdapter = object : app.gamanga.desktop.source.SourceAdapter {
            override val type = SourceType.GODA
            override val displayName = "GoDa 漫画"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun detail(mangaId: String) = SourceManga(mangaId, mangaId)
            override suspend fun chapters(mangaId: String): List<SourceChapter> {
                throw RuntimeException("simulated timeout")
            }
            override suspend fun pages(chapterId: String) = emptyList<app.gamanga.desktop.source.PageImage>()
        }
        val initial = MigrateCandidate(
            source = SourceType.GODA,
            manga = SourceManga("err1", "超时书"),
            chapters = emptyList(),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = false,
        )
        val afterFail = SourceMigration.fetchChaptersForCandidate(failingAdapter, initial)
        assertTrue(!afterFail.chaptersLoaded, "拉取异常不应把 chaptersLoaded 锁死为 true")
        assertEquals(CandidateCatalogStatus.UNLOADED, afterFail.catalogStatus)
        assertEquals("simulated timeout", afterFail.fetchError)
        assertTrue(!afterFail.isMigratable)
    }
}
