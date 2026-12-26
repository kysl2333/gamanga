package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceSearchPolicy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourceMigrationTest {
    private val srcOld = SourceId.plugin("alpha")
    private val srcNew = SourceId.plugin("beta")
    private val srcLimited = SourceId.plugin("limited")

    @AfterTest
    fun tearDown() {
        SourceRegistry.clearDynamicForTest()
    }

    private fun fixture(): Triple<JdbcSqliteDriver, GamangaDatabase, LibraryRepository> {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)
        repo.importFromSource(srcOld, SourceManga("old", "原书"), listOf(SourceChapter("c1", "第一话", 0, pageCount = 20)))
        repo.saveProgress(ReadingProgress("plugin:alpha:old", "plugin:alpha:old#c1", 5, 20))
        repo.setChapterRead("plugin:alpha:old#c1", true)
        repo.setChapterOpened("plugin:alpha:old#c1")
        repo.togglePin("plugin:alpha:old")
        return Triple(driver, db, repo)
    }

    private fun plan(repo: LibraryRepository) = SourceMigration.plan(
        repo,
        MangaEntry("plugin:alpha:old", "原书", srcOld, "old"),
        MigrateCandidate(srcNew, SourceManga("new", "新书"), listOf(SourceChapter("c2", "新第一话", 0, pageCount = 3)), 3, "标题完全相同"),
    )

    @Test
    fun `failed destination insert preserves original book chapters progress and pin`() {
        val (driver, db, repo) = fixture()
        val before = repo.chaptersOf("plugin:alpha:old")
        val progress = repo.progressOf("plugin:alpha:old")
        driver.execute(null, """
            CREATE TRIGGER fail_migration BEFORE INSERT ON manga WHEN NEW.id = 'plugin:beta:new'
            BEGIN SELECT RAISE(ABORT, 'migration fault'); END
        """.trimIndent(), 0)
        assertFails { SourceMigration.execute(repo, plan(repo)) }
        assertEquals(before, repo.chaptersOf("plugin:alpha:old"))
        assertEquals(progress, repo.progressOf("plugin:alpha:old"))
        assertEquals("plugin:alpha:old", repo.getPref(LibraryRepository.PREF_PINNED))
        assertNull(db.mangaQueries.selectMangaById("plugin:beta:new").executeAsOneOrNull())
    }

    @Test
    fun `failed progress write rolls back destination and restores original pin state`() {
        val (driver, db, repo) = fixture()
        val before = repo.chaptersOf("plugin:alpha:old")
        val progress = repo.progressOf("plugin:alpha:old")
        driver.execute(null, """
            CREATE TRIGGER fail_progress BEFORE INSERT ON readingProgress WHEN NEW.mangaId = 'plugin:beta:new'
            BEGIN SELECT RAISE(ABORT, 'progress fault'); END
        """.trimIndent(), 0)
        assertFails { SourceMigration.execute(repo, plan(repo)) }
        assertEquals(before, repo.chaptersOf("plugin:alpha:old"))
        assertEquals(progress, repo.progressOf("plugin:alpha:old"))
        assertNull(db.mangaQueries.selectMangaById("plugin:beta:new").executeAsOneOrNull())
        assertTrue(repo.chaptersOf("plugin:beta:new").isEmpty())
        assertNull(repo.progressOf("plugin:beta:new"))
        assertEquals("plugin:alpha:old", repo.getPref(LibraryRepository.PREF_PINNED))
        repo.togglePin("plugin:alpha:old")
        assertEquals("", repo.getPref(LibraryRepository.PREF_PINNED), "回滚后内存仍应识别原书已置顶")
    }

    @Test
    fun `successful migration maps read state progress and pin`() {
        val (_, db, repo) = fixture()
        assertEquals("plugin:beta:new", SourceMigration.execute(repo, plan(repo)))
        assertNull(db.mangaQueries.selectMangaById("plugin:alpha:old").executeAsOneOrNull())
        assertTrue(repo.chaptersOf("plugin:beta:new").single().read)
        assertTrue(repo.chaptersOf("plugin:beta:new").single().lastOpenedAt > 0)
        assertEquals(2, repo.progressOf("plugin:beta:new")?.page)
        assertEquals(3, repo.progressOf("plugin:beta:new")?.totalPages)
        assertEquals("plugin:beta:new", repo.getPref(LibraryRepository.PREF_PINNED))
    }

    @Test
    fun `limited source migration fetches chapters for at most one best candidate`() = kotlinx.coroutines.runBlocking {
        val fetched = mutableListOf<String>()
        val caps = SourceCapabilities(search = SourceSearchPolicy(maxMigrationPreviewCandidates = 1))
        val limitedAdapter = object : app.gamanga.desktop.source.SourceAdapter {
            override val id = srcLimited
            override val capabilities = caps
            override val displayName = "受限插件源"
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
        SourceRegistry.registerDynamic(limitedAdapter)
        val entry = MangaEntry("plugin:alpha:1", "鬼灭之刃", srcOld, "1")
        val results = SourceMigration.candidatesFrom(limitedAdapter, entry, "鬼灭之刃")
        assertEquals(3, results.size)
        assertEquals(listOf("b"), fetched)
        assertEquals(1, results.first { it.manga.sourceId == "b" }.chapters.size)
        assertTrue(results.first { it.manga.sourceId == "a" }.chapters.isEmpty())
    }

    @Test
    fun `migration preserves old manga and downloads when old book has downloaded chapters`() {
        val (_, db, repo) = fixture()
        db.downloadQueries.upsertDownload(
            id = "plugin:alpha:old#c1",
            mangaId = "plugin:alpha:old",
            chapterId = "plugin:alpha:old#c1",
            name = "第一话",
            pageCount = 20L,
            downloadedPages = 20L,
            status = "COMPLETED",
            error = null,
            totalBytes = 1024L,
            updatedAt = 100L,
            createdAt = 100L,
        )
        assertEquals("plugin:beta:new", SourceMigration.execute(repo, plan(repo)))
        val oldRow = db.mangaQueries.selectMangaById("plugin:alpha:old").executeAsOneOrNull()
        assertTrue(oldRow != null, "旧源有下载记录时必须保留旧源漫画行")
        assertEquals(0L, oldRow.inLibrary, "旧源应移出书架，避免与新源重复展示")
        assertNull(repo.progressOf("plugin:alpha:old"), "旧源阅读进度应已迁移并清理")
        assertTrue(repo.hasDownloads("plugin:alpha:old"), "旧源下载记录应完整保留")
        assertEquals("plugin:beta:new", repo.getPref(LibraryRepository.PREF_PINNED))
        assertEquals(2, repo.progressOf("plugin:beta:new")?.page)
    }

    @Test
    fun `failed migration with downloads rolls back inLibrary and progress on old book`() {
        val (driver, db, repo) = fixture()
        db.downloadQueries.upsertDownload(
            id = "plugin:alpha:old#c1",
            mangaId = "plugin:alpha:old",
            chapterId = "plugin:alpha:old#c1",
            name = "第一话",
            pageCount = 20L,
            downloadedPages = 20L,
            status = "COMPLETED",
            error = null,
            totalBytes = 1024L,
            updatedAt = 100L,
            createdAt = 100L,
        )
        val beforeProgress = repo.progressOf("plugin:alpha:old")
        driver.execute(null, """
            CREATE TRIGGER fail_new_after_hide BEFORE INSERT ON manga WHEN NEW.id = 'plugin:beta:new'
            BEGIN SELECT RAISE(ABORT, 'insert fault after hide'); END
        """.trimIndent(), 0)
        assertFails { SourceMigration.execute(repo, plan(repo)) }
        val oldRow = db.mangaQueries.selectMangaById("plugin:alpha:old").executeAsOneOrNull()
        assertTrue(oldRow != null && oldRow.inLibrary == 1L, "回滚后旧书应仍在书架中")
        assertEquals(beforeProgress, repo.progressOf("plugin:alpha:old"), "回滚后旧书进度应完整恢复")
        assertTrue(repo.hasDownloads("plugin:alpha:old"), "回滚后旧书下载记录应完整保留")
        assertEquals("plugin:alpha:old", repo.getPref(LibraryRepository.PREF_PINNED))
        assertNull(db.mangaQueries.selectMangaById("plugin:beta:new").executeAsOneOrNull())
    }

    @Test
    fun `candidatesFrom appends up to two extra fallback candidates per source`() = kotlinx.coroutines.runBlocking {
        val fakeTarget = object : app.gamanga.desktop.source.SourceAdapter {
            override val id = srcNew
            override val capabilities = SourceCapabilities.DEFAULT_ONLINE
            override val displayName = "目标插件源"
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
        val entry = MangaEntry("plugin:alpha:1", "出包女王", srcOld, "1")
        val results = SourceMigration.candidatesFrom(fakeTarget, entry, "出包女王")
        assertEquals(3, results.size, "除 1 个高分命中外应额外追加最多 2 个相近结果候选")
        assertEquals("1", results[0].manga.sourceId)
        assertEquals(listOf("2", "3"), results.drop(1).map { it.manga.sourceId })
        assertTrue(results.drop(1).all { it.matchLabel == "相近结果" })
    }

    @Test
    fun `rejects navigation-only partial and empty candidates while keeping original book intact`() {
        val (_, db, repo) = fixture()
        val entry = MangaEntry("plugin:alpha:old", "原书", srcOld, "old")
        val beforeChapters = repo.chaptersOf("plugin:alpha:old")
        val beforeProgress = repo.progressOf("plugin:alpha:old")

        val navOnly = MigrateCandidate(
            source = srcNew,
            manga = SourceManga("nav", "仅导航书"),
            chapters = listOf(SourceChapter("entry", "开始阅读", 0, navigationOnly = true)),
            score = 3,
            matchLabel = "标题完全相同",
            chaptersLoaded = true,
        )
        assertEquals(CandidateCatalogStatus.NAVIGATION_ONLY, navOnly.catalogStatus)
        assertTrue(!navOnly.isMigratable)

        val partial = MigrateCandidate(
            source = srcNew,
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
            source = srcNew,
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
        assertEquals(beforeChapters, repo.chaptersOf("plugin:alpha:old"))
        assertEquals(beforeProgress, repo.progressOf("plugin:alpha:old"))
        assertEquals("plugin:alpha:old", repo.getPref(LibraryRepository.PREF_PINNED))
        assertNull(db.mangaQueries.selectMangaById("plugin:beta:nav").executeAsOneOrNull())
        assertNull(db.mangaQueries.selectMangaById("plugin:beta:part").executeAsOneOrNull())
        assertNull(db.mangaQueries.selectMangaById("plugin:beta:empty").executeAsOneOrNull())
    }

    @Test
    fun `allows migration when candidate has a single real chapter`() {
        val (_, _, repo) = fixture()
        val entry = MangaEntry("plugin:alpha:old", "原书", srcOld, "old")
        val singleReal = MigrateCandidate(
            source = srcNew,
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
        assertEquals("plugin:beta:one", newId)
        assertEquals("plugin:beta:one#only1", repo.progressOf(newId)?.chapterId)
        assertEquals(5, repo.progressOf(newId)?.page)
    }

    @Test
    fun `plan and execute align consistently when candidate chapters are unordered`() {
        val (_, _, repo) = fixture()
        repo.importFromSource(
            srcOld,
            SourceManga("multi", "多话书"),
            listOf(
                SourceChapter("c1", "第1话", 0, pageCount = 20),
                SourceChapter("c2", "第2话", 1, pageCount = 20),
                SourceChapter("c3", "第3话", 2, pageCount = 20),
            ),
        )
        repo.saveProgress(ReadingProgress("plugin:alpha:multi", "plugin:alpha:multi#c2", page = 7, totalPages = 20))
        val entry = MangaEntry("plugin:alpha:multi", "多话书", srcOld, "multi")
        val unorderedCandidate = MigrateCandidate(
            source = srcNew,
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
        assertEquals("plugin:beta:unordered", newId)
        assertEquals("plugin:beta:unordered#n2", repo.progressOf(newId)?.chapterId)
        assertEquals(7, repo.progressOf(newId)?.page)
    }

    @Test
    fun `fetchChaptersForCandidate keeps chaptersLoaded false on network error instead of locking EMPTY`() = kotlinx.coroutines.runBlocking {
        val failingAdapter = object : app.gamanga.desktop.source.SourceAdapter {
            override val id = srcNew
            override val capabilities = SourceCapabilities.DEFAULT_ONLINE
            override val displayName = "目标插件源"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun detail(mangaId: String) = SourceManga(mangaId, mangaId)
            override suspend fun chapters(mangaId: String): List<SourceChapter> {
                throw RuntimeException("simulated timeout")
            }
            override suspend fun pages(chapterId: String) = emptyList<app.gamanga.desktop.source.PageImage>()
        }
        val initial = MigrateCandidate(
            source = srcNew,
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
