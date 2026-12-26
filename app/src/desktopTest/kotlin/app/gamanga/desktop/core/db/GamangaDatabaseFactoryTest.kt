package app.gamanga.desktop.core.db

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 启动引导的反馈回路：覆盖「库文件存在但 schema 不完整」等崩溃重启场景。
 *
 * 对应真实症状：用户某次启动崩在写库中途 → 之后每次启动都抛
 * "no such table" 崩溃循环。
 */
class GamangaDatabaseFactoryTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("mihon-db-test")
    }

    @AfterTest
    fun teardown() {
        tempDir.toFile().deleteRecursively()
    }

    private fun dbFile(): Path = tempDir.resolve("mihon.db")

    @Test
    fun `fresh path creates full schema`() {
        val db = GamangaDatabaseFactory.create(dbFile())
        assertTablesComplete(db)
        // 空库查询不应抛
        assertEquals(0, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
    }

    @Test
    fun `zero byte file is bootstrapped`() {
        Files.createFile(dbFile()) // 0 字节：崩溃在 Schema.create 之前的最简形态
        val db = GamangaDatabaseFactory.create(dbFile())
        assertTablesComplete(db)
        assertEquals(0, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
    }

    @Test
    fun `partial schema file is repaired not crash looped`() {
        // 手工造一个「只建了 manga 表」的半成品库（崩在 create 中途的形态）
        val f = dbFile()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        d.execute(
            null,
            "CREATE TABLE manga (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, source TEXT NOT NULL, " +
                "sourceMangaId TEXT NOT NULL, coverUrl TEXT, coverColorHex TEXT, author TEXT, " +
                "addedAt INTEGER NOT NULL DEFAULT 0)",
            0
        )
        // 崩溃前写进去的书架条目：修复必须保留，不能清库
        d.execute(
            null,
            "INSERT INTO manga (id, title, source, sourceMangaId, addedAt) VALUES " +
                "('keep-1', '半途写入', 'KOMGA', 'm1', 1)",
            0
        )
        d.close()

        val db = GamangaDatabaseFactory.create(f)
        // 半成品库必须被修复成可用状态，而不是把 "no such table" 抛给用户
        assertTablesComplete(db)
        // 迁移优先于清库：缺的表补上，已有的数据原样保留
        assertEquals(1, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
    }

    @Test
    fun `v1 database is migrated in place, not wiped`() {
        // v1 形状（#30 迁移前）：四张表齐，但 chapter 没有 pageCount 列——
        // 正是「schema 加了列、用户库里还是旧形状」的线上形态。
        val f = dbFile()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        d.execute(
            null,
            "CREATE TABLE manga (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, source TEXT NOT NULL, " +
                "sourceMangaId TEXT NOT NULL, coverUrl TEXT, coverColorHex TEXT, author TEXT, " +
                "addedAt INTEGER NOT NULL DEFAULT 0)",
            0
        )
        d.execute(
            null,
            "CREATE TABLE chapter (id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, name TEXT NOT NULL, " +
                "chapterIndex INTEGER NOT NULL, isRead INTEGER NOT NULL DEFAULT 0, " +
                "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
            0
        )
        d.execute(
            null,
            "CREATE TABLE readingProgress (mangaId TEXT NOT NULL PRIMARY KEY, chapterId TEXT NOT NULL, " +
                "page INTEGER NOT NULL, totalPages INTEGER NOT NULL, updatedAt INTEGER NOT NULL DEFAULT 0, " +
                "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
            0
        )
        d.execute(
            null,
            "CREATE TABLE appPrefs (key TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
            0
        )
        d.execute(null, "INSERT INTO manga (id, title, source, sourceMangaId, addedAt) VALUES ('mig-1', '老库', 'KOMGA', 'm1', 1)", 0)
        d.execute(null, "INSERT INTO chapter (id, mangaId, name, chapterIndex, isRead) VALUES ('mig-1#c1', 'mig-1', '第 1 话', 0, 0)", 0)
        d.close()

        val db = GamangaDatabaseFactory.create(f)
        // 老数据必须在（清库重建会吃掉书架——这个测试就是防它）
        assertEquals(1, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
        val chapters = db.mangaQueries.selectChaptersByManga("mig-1").executeAsList()
        assertEquals(1, chapters.size)
        // 缺列已补齐，默认 0
        assertEquals(0L, chapters.single().pageCount)
        // 新 schema 的查询直接可用（带 pageCount 的 insertChapter）
        db.mangaQueries.insertChapter("mig-1#c2", "mig-1", "第 2 话", 1L, 0L, 24L, 0L)
        val after = db.mangaQueries.selectChaptersByManga("mig-1").executeAsList()
        assertEquals(2, after.size)
        assertEquals(24L, after.last().pageCount)
        // 版本号记到最新（v1→v5 全梯子走完），重启不再重跑迁移
        assertEquals(GamangaDatabaseFactory.latestMigrationVersion(), userVersionOf(f))
    }

    @Test
    fun `v2 database is migrated in place, not wiped`() {
        // v2 形状（下载迁移前）：四张表齐 + chapter.pageCount 有，
        // 但没有 downloadChapter——正是「schema 加了表、用户库里还是旧形状」的线上形态。
        val f = dbFile()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        createV2Schema(d)
        d.execute(null, "INSERT INTO manga (id, title, source, sourceMangaId, addedAt) VALUES ('dl-1', '老库', 'KOMGA', 'm1', 1)", 0)
        d.execute(null, "INSERT INTO chapter (id, mangaId, name, chapterIndex, isRead, pageCount) VALUES ('dl-1#c1', 'dl-1', '第 1 话', 0, 0, 20)", 0)
        d.close()

        val db = GamangaDatabaseFactory.create(f)
        // 老数据必须在（清库重建会吃掉书架）
        assertEquals(1, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
        assertEquals(20L, db.mangaQueries.selectChaptersByManga("dl-1").executeAsList().single().pageCount)
        // 新表已补上且可直接用（带外键的 insert：manga 行还在，FK 通）
        db.downloadQueries.upsertDownload(
            id = "dl-1#c1", mangaId = "dl-1", chapterId = "c1", name = "第 1 话",
            pageCount = 20L, downloadedPages = 20L, status = "COMPLETED", error = null,
            totalBytes = 1024L, updatedAt = 1L, createdAt = 1L,
        )
        assertEquals(
            "COMPLETED",
            db.downloadQueries.selectDownloadById("dl-1#c1").executeAsOneOrNull()?.status
        )
        // 版本号记到最新
        assertEquals(GamangaDatabaseFactory.latestMigrationVersion(), userVersionOf(f))
    }

    @Test
    fun `v3 download table gains createdAt column without losing rows`() {
        // v3 形状（迁移前）：downloadChapter 在，但没有 createdAt 列。
        // 老行必须被回填（= updatedAt，保序不洗牌），不能丢。
        val f = dbFile()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        createV2Schema(d)
        d.execute(
            null,
            "CREATE TABLE downloadChapter (" +
                "id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, chapterId TEXT NOT NULL, " +
                "name TEXT NOT NULL, pageCount INTEGER NOT NULL DEFAULT 0, " +
                "downloadedPages INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL, error TEXT, " +
                "totalBytes INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0, " +
                "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
            0
        )
        d.execute(null, "INSERT INTO manga (id, title, source, sourceMangaId, addedAt) VALUES ('dlv3-1', '老库', 'KOMGA', 'm1', 1)", 0)
        d.execute(
            null,
            "INSERT INTO downloadChapter (id, mangaId, chapterId, name, pageCount, downloadedPages, status, totalBytes, updatedAt) " +
                "VALUES ('dlv3-1#c1', 'dlv3-1', 'c1', '第 1 话', 20, 20, 'COMPLETED', 1024, 5000)",
            0
        )
        d.close()

        val db = GamangaDatabaseFactory.create(f)
        // 老行还在，且 createdAt 已回填为 updatedAt
        val row = db.downloadQueries.selectDownloadById("dlv3-1#c1").executeAsOneOrNull()!!
        assertEquals(5000L, row.createdAt, "回填规则：createdAt = updatedAt")
        // 新 schema 的 upsert（带 createdAt）直接可用
        db.downloadQueries.upsertDownload(
            id = "dlv3-1#c2", mangaId = "dlv3-1", chapterId = "c2", name = "第 2 话",
            pageCount = 10L, downloadedPages = 0L, status = "QUEUED", error = null,
            totalBytes = 0L, updatedAt = 6000L, createdAt = 6000L,
        )
        assertEquals(2, db.downloadQueries.selectAllDownloads().executeAsList().size)
        // 版本号到 v4
        assertEquals(GamangaDatabaseFactory.latestMigrationVersion(), userVersionOf(f))
    }

    /** v2 形状的四张基础表（chapter 已带 pageCount）。 */
    @Test
    fun `v7 adds inLibrary column and keeps existing shelf rows on the shelf`() {
        // manga 加 inLibrary 列。这是**会碰用户真实库**的迁移，
        // 必须保证：①老行一条不少；②老行全部被当成「书架内」（DEFAULT 1）；
        // ③幽灵行（inLibrary = 0）插得进去，且不出现在书架查询里。
        val f = dbFile()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        createV2Schema(d) // 老形状：manga 没有 inLibrary 列
        d.execute(
            null,
            "INSERT INTO manga (id, title, source, sourceMangaId, addedAt) " +
                "VALUES ('v7-1', '老书架里的书', 'KOMGA', 'm1', 123)",
            0
        )
        d.close()

        val db = GamangaDatabaseFactory.create(f)

        // ① + ②：老行还在，且默认算书架内
        val shelf = db.mangaQueries.selectLibraryWithUnread().executeAsList()
        assertEquals(1, shelf.size, "老书架不能丢")
        assertEquals("v7-1", shelf.single().id)
        assertEquals(1L, shelf.single().inLibrary, "老数据必须被当成书架内")

        // ③：幽灵行能插，且被书架查询过滤掉
        db.mangaQueries.insertGhostManga("v7-2", "书架外试读过的", "KOMGA", "m2", null, null, null)
        assertEquals(1, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
        assertEquals(1L, db.mangaQueries.selectLibraryCount().executeAsOne(), "书架本数不含幽灵行")

        // 对**已在架**的书调 insertGhostManga 必须无效（INSERT OR IGNORE）：
        // 否则一次试读就会把书架里的书降级成幽灵行，等于把书弄丢
        db.mangaQueries.insertGhostManga("v7-1", "想改掉的名字", "KOMGA", "m1", null, null, null)
        val stillShelf = db.mangaQueries.selectLibraryWithUnread().executeAsList().single()
        assertEquals("老书架里的书", stillShelf.title, "书名不能被幽灵行覆盖")
        assertEquals(1L, stillShelf.inLibrary, "已在架的书不能被降级")
        assertIndexesPresent(f)

        assertEquals(GamangaDatabaseFactory.latestMigrationVersion(), userVersionOf(f))
    }

    @Test
    fun `new database enables WAL, busy_timeout and composite indexes`() {
        val f = dbFile()
        GamangaDatabaseFactory.create(f)
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        try {
            d.getConnection().createStatement().use { st ->
                st.executeQuery("PRAGMA journal_mode").use { rs ->
                    assertTrue(rs.next())
                    assertEquals("wal", rs.getString(1).lowercase())
                }
                st.executeQuery("PRAGMA busy_timeout").use { rs ->
                    assertTrue(rs.next())
                    assertTrue(rs.getInt(1) >= 0)
                }
            }
        } finally {
            d.close()
        }
        assertIndexesPresent(f)
    }

    @Test
    fun `v9 mangaReaderPref persists per-manga settings and clears on reset`() {
        val db = GamangaDatabaseFactory.create(dbFile())
        val repo = app.gamanga.desktop.data.LibraryRepository(db)
        assertEquals(null, repo.readerPrefOf("m1"))
        val custom = app.gamanga.desktop.model.ReaderSettings(
            mode = app.gamanga.desktop.model.ReaderMode.DOUBLE,
            zoom = 1.3f,
            direction = app.gamanga.desktop.model.ReaderDirection.RTL,
            coverOffset = true,
        )
        repo.saveMangaReaderPref("m1", custom)
        assertEquals(custom, repo.readerPrefOf("m1"))
        repo.clearAllUserData()
        assertEquals(null, repo.readerPrefOf("m1"))
    }

    @Test
    fun `v10 bookmark table persists toggles queries and clears with user data`() {
        val f = dbFile()
        val db = GamangaDatabaseFactory.create(f)
        val repo = app.gamanga.desktop.data.LibraryRepository(db)
        assertTrue(repo.toggleBookmark("m-bm", "ch-1", "第 1 话", 4))
        val list = repo.bookmarksOf("m-bm")
        assertEquals(1, list.size)
        assertEquals(4, list.single().page)
        assertEquals("第 1 话", list.single().chapterName)

        // 再次 toggle 同一页应移除书签
        assertEquals(false, repo.toggleBookmark("m-bm", "ch-1", "第 1 话", 4))
        assertEquals(0, repo.bookmarksOf("m-bm").size)

        // 再次添加并随 clearAllUserData 清除
        assertTrue(repo.toggleBookmark("m-bm", "ch-2", "第 2 话", 8))
        assertEquals(1, repo.bookmarksOf("m-bm").size)
        assertIndexesPresent(f)
        repo.clearAllUserData()
        assertEquals(0, repo.bookmarksOf("m-bm").size)
    }

    @Test
    fun `clearAllUserData removes localAggregateBooks and refreshRuntimeStores restores defaults`() {
        val db = GamangaDatabaseFactory.create(dbFile())
        val repo = app.gamanga.desktop.data.LibraryRepository(db)
        db.mangaQueries.insertLocalManga("agg-1", "聚合作品", "LOCAL", "agg:1", null, null, null, 100L, 1L)
        db.mangaQueries.upsertLocalAggregateBook("agg-1", "聚合作品", "[]", 100L)
        assertTrue(repo.isLocalAggregateBook("agg-1"))

        repo.setPref(app.gamanga.desktop.ui.theme.AppThemeStore.PREF_THEME_MODE, app.gamanga.desktop.ui.theme.AppThemeMode.DARK.key)
        repo.setPref(app.gamanga.desktop.core.AppMotionStore.PREF_MOTION_MODE, app.gamanga.desktop.core.MotionMode.ON.key)
        repo.setPref(app.gamanga.desktop.core.AppModeSettings.KEY_PURE_LOCAL_MODE, "1")
        app.gamanga.desktop.data.backup.refreshRuntimeStores(repo, changedKeys = null)
        assertEquals(app.gamanga.desktop.ui.theme.AppThemeMode.DARK, app.gamanga.desktop.ui.theme.AppThemeStore.mode.value)
        assertEquals(true, app.gamanga.desktop.core.AppMotionStore.reduced.value)
        assertEquals(true, app.gamanga.desktop.core.AppModeStore.current().pureLocalMode)

        repo.clearAllUserData()
        assertEquals(false, repo.isLocalAggregateBook("agg-1"))
        app.gamanga.desktop.data.backup.refreshRuntimeStores(repo, changedKeys = null)
        assertEquals(app.gamanga.desktop.ui.theme.AppThemeMode.SYSTEM, app.gamanga.desktop.ui.theme.AppThemeStore.mode.value)
        assertEquals(false, app.gamanga.desktop.core.AppMotionStore.reduced.value)
        assertEquals(false, app.gamanga.desktop.core.AppModeStore.current().pureLocalMode)
    }

    @Test
    fun `v10 database migrates cleanly to v11 with category and mangaCategory tables`() {
        val f = dbFile()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        createV2Schema(d)
        d.execute(null, "ALTER TABLE manga ADD COLUMN inLibrary INTEGER NOT NULL DEFAULT 1", 0)
        d.execute(null, "ALTER TABLE chapter ADD COLUMN lastOpenedAt INTEGER NOT NULL DEFAULT 0", 0)
        d.execute(
            null,
            "CREATE TABLE downloadChapter (id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, chapterId TEXT NOT NULL, " +
                "name TEXT NOT NULL, pageCount INTEGER NOT NULL DEFAULT 0, downloadedPages INTEGER NOT NULL DEFAULT 0, " +
                "status TEXT NOT NULL, error TEXT, totalBytes INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0, " +
                "createdAt INTEGER NOT NULL DEFAULT 0)",
            0,
        )
        d.execute(
            null,
            "CREATE TABLE readingTime (day TEXT NOT NULL PRIMARY KEY, seconds INTEGER NOT NULL DEFAULT 0)",
            0,
        )
        d.execute(
            null,
            "CREATE TABLE mangaReaderPref (mangaId TEXT NOT NULL PRIMARY KEY, mode TEXT NOT NULL, direction TEXT NOT NULL, " +
                "zoom REAL NOT NULL, coverOffset INTEGER NOT NULL DEFAULT 0, updatedAt INTEGER NOT NULL DEFAULT 0)",
            0,
        )
        d.execute(
            null,
            "CREATE TABLE bookmark (id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, chapterId TEXT NOT NULL, " +
                "chapterName TEXT NOT NULL, page INTEGER NOT NULL, note TEXT NOT NULL DEFAULT '', createdAt INTEGER NOT NULL DEFAULT 0)",
            0,
        )
        d.execute(null, "CREATE INDEX IF NOT EXISTS chapter_mangaId_chapterIndex ON chapter(mangaId, chapterIndex)", 0)
        d.execute(null, "CREATE INDEX IF NOT EXISTS readingProgress_updatedAt ON readingProgress(updatedAt DESC)", 0)
        d.execute(null, "CREATE INDEX IF NOT EXISTS downloadChapter_status_createdAt ON downloadChapter(status, createdAt)", 0)
        d.execute(null, "CREATE INDEX IF NOT EXISTS bookmark_mangaId_createdAt ON bookmark(mangaId, createdAt DESC)", 0)
        d.execute(null, "INSERT INTO manga (id, title, source, sourceMangaId, addedAt, inLibrary) VALUES ('plugin:demo:10', '保留测试书', 'KOMGA', '10', 1, 1)", 0)
        d.execute(null, "PRAGMA user_version = 10", 0)
        d.close()

        val db = GamangaDatabaseFactory.create(f)
        assertTrue(GamangaDatabaseFactory.latestMigrationVersion() >= 14L)
        assertEquals(GamangaDatabaseFactory.latestMigrationVersion(), userVersionOf(f))
        assertEquals(1, db.mangaQueries.selectLibraryWithUnread().executeAsList().size)
        db.mangaQueries.insertCategory("cat-1", "热血", 0L, 100L)
        db.mangaQueries.insertMangaCategory("plugin:demo:10", "cat-1")
        assertEquals(1, db.mangaQueries.selectAllCategories().executeAsList().size)
        assertEquals(1, db.mangaQueries.selectAllMangaCategories().executeAsList().size)
        assertIndexesPresent(f)
    }

    private fun assertIndexesPresent(f: Path) {
        val expected = setOf(
            "chapter_mangaId_chapterIndex",
            "chapter_mangaId_isRead",
            "manga_inLibrary_addedAt",
            "manga_source_addedAt",
            "readingProgress_updatedAt",
            "downloadChapter_status_createdAt",
            "bookmark_mangaId_createdAt",
            "mangaCategory_categoryId",
        )
        val found = mutableSetOf<String>()
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        try {
            d.getConnection().createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                    while (rs.next()) found += rs.getString(1)
                }
            }
        } finally {
            d.close()
        }
        assertTrue(found.containsAll(expected), "缺少索引：${expected - found}")
    }

    private fun createV2Schema(d: JdbcSqliteDriver) {
        d.execute(
            null,
            "CREATE TABLE manga (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, source TEXT NOT NULL, " +
                "sourceMangaId TEXT NOT NULL, coverUrl TEXT, coverColorHex TEXT, author TEXT, " +
                "addedAt INTEGER NOT NULL DEFAULT 0)",
            0
        )
        d.execute(
            null,
            "CREATE TABLE chapter (id TEXT NOT NULL PRIMARY KEY, mangaId TEXT NOT NULL, name TEXT NOT NULL, " +
                "chapterIndex INTEGER NOT NULL, isRead INTEGER NOT NULL DEFAULT 0, pageCount INTEGER NOT NULL DEFAULT 0, " +
                "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
            0
        )
        d.execute(
            null,
            "CREATE TABLE readingProgress (mangaId TEXT NOT NULL PRIMARY KEY, chapterId TEXT NOT NULL, " +
                "page INTEGER NOT NULL, totalPages INTEGER NOT NULL, updatedAt INTEGER NOT NULL DEFAULT 0, " +
                "FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE)",
            0
        )
        d.execute(
            null,
            "CREATE TABLE appPrefs (key TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)",
            0
        )
    }

    @Test
    fun `valid existing database is preserved on reopen`() {
        val db1 = GamangaDatabaseFactory.create(dbFile())
        db1.mangaQueries.insertManga(
            id = "keep-1", title = "保留", source = "KOMGA", sourceMangaId = "m1",
            coverUrl = null, coverColorHex = "FFB5D4F4", author = null, addedAt = 1L
        )
        // 重新打开同一文件：数据必须在
        val db2 = GamangaDatabaseFactory.create(dbFile())
        assertEquals(1, db2.mangaQueries.selectLibraryWithUnread().executeAsList().size)
    }

    @Test
    fun `v14 adds mangaMetaOverride table and applies overrides in shelf queries`() {
        val db = GamangaDatabaseFactory.create(dbFile())
        assertTrue(GamangaDatabaseFactory.latestMigrationVersion() >= 14L)
        assertEquals(GamangaDatabaseFactory.latestMigrationVersion(), userVersionOf(dbFile()))
        val repo = app.gamanga.desktop.data.LibraryRepository(db)
        db.mangaQueries.insertManga(
            id = "ov-1", title = "原始标题", source = "KOMGA", sourceMangaId = "1",
            coverUrl = null, coverColorHex = "FFB5D4F4", author = "原始作者", addedAt = 1L
        )
        repo.saveMangaMetaOverride(
            mangaId = "ov-1",
            customTitle = "自定义标题",
            customAuthor = "自定义作者",
            customDescription = "自定义简介",
            customYear = 2025,
        )
        val row = db.mangaQueries.selectShelfWithProgress().executeAsList().single()
        assertEquals("自定义标题", row.title)
        assertEquals("自定义作者", row.author)
        val ov = repo.metaOverrideOf("ov-1")
        assertEquals("自定义简介", ov?.customDescription)
        assertEquals(2025, ov?.customYear)
    }

    /** 直接读库文件头的 user_version（与工厂内部同一来源）。 */
    private fun userVersionOf(f: Path): Long {
        val d = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        try {
            return d.getConnection().createStatement().use { st ->
                st.executeQuery("PRAGMA user_version").use { rs ->
                    if (rs.next()) rs.getLong(1) else -1L
                }
            }
        } finally {
            d.close()
        }
    }

    private fun assertTablesComplete(db: GamangaDatabase) {
        // 查询能跑通即证明四张表都在：selectLibraryWithUnread 带 chapter 子查询，
        // selectPref 读 appPrefs，下面再写 readingProgress。**不断言库里为空**——
        // 迁移测试会故意留数据来验证「补表不清库」。
        db.mangaQueries.selectLibraryWithUnread().executeAsList()
        // appPrefs / readingProgress 也要在（selectPref 直接读 appPrefs）
        assertEquals(null, db.mangaQueries.selectPref("probe").executeAsOneOrNull())
        // 先插入合法父行再验证 readingProgress 可写，避免受连接级外键约束拦截
        db.mangaQueries.insertGhostManga("__probe__", "probe", "KOMGA", "__probe__", null, null, null)
        db.mangaQueries.upsertProgress("__probe__", "__probe__#c", 0, 1, 0L)
        val rows = db.mangaQueries.selectRecentProgress().executeAsList()
        assertTrue(rows.none { it.mangaId == "__probe__" && it.chapterName.isNotEmpty() })
        db.mangaQueries.deleteProgressByManga("__probe__")
        db.mangaQueries.deleteManga("__probe__")
    }

    @Test
    fun `latest database missing single table repairs in place and backs up sidecars without wiping data`() {
        val f = dbFile()
        val initial = GamangaDatabaseFactory.create(f)
        initial.mangaQueries.insertManga(
            id = "keep-v15", title = "单表缺失保留测试", source = "KOMGA", sourceMangaId = "15",
            coverUrl = null, coverColorHex = "FFB5D4F4", author = null, addedAt = 100L,
        )
        initial.mangaQueries.upsertProgress("keep-v15", "keep-v15#c1", 7, 20, 5000L)

        // 模拟单表缺失（保留最新 user_version）并放置 WAL/SHM 伴生文件
        val raw = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        try {
            raw.execute(null, "DROP TABLE smartCollection", 0)
        } finally {
            raw.close()
        }
        val walFile = f.resolveSibling("${f.fileName}-wal")
        val shmFile = f.resolveSibling("${f.fileName}-shm")
        if (!Files.exists(walFile)) Files.write(walFile, byteArrayOf(1, 2, 3, 4))
        if (!Files.exists(shmFile)) Files.write(shmFile, byteArrayOf(5, 6, 7, 8))

        val repaired = GamangaDatabaseFactory.create(f)
        val shelf = repaired.mangaQueries.selectLibraryWithUnread().executeAsList()
        assertEquals(1, shelf.size, "修复缺失单表不得清空已有书架")
        assertEquals("keep-v15", shelf.single().id)
        assertEquals(7L, repaired.mangaQueries.selectProgressByManga("keep-v15").executeAsOneOrNull()?.page)
        // smartCollection 已就地补齐可查
        assertEquals(0, repaired.mangaQueries.selectAllSmartCollections().executeAsList().size)
        val backupDir = f.parent.resolve(".db-backups")
        assertTrue(Files.isDirectory(backupDir), "修复前应先备份原库")
        val backups = Files.list(backupDir).use { it.toList() }
        assertTrue(backups.any { it.fileName.toString().endsWith(".bak") }, "备份目录应包含 .bak 快照文件")
        assertTrue(backups.any { it.fileName.toString().endsWith(".bak-wal") }, "备份目录应包含 -wal 伴生快照")
        assertTrue(backups.any { it.fileName.toString().endsWith(".bak-shm") }, "备份目录应包含 -shm 伴生快照")
    }

    @Test
    fun `corrupt non-sqlite file is preserved and throws DatabaseRecoveryRequiredException`() {
        val f = dbFile()
        val garbage = "NOT_A_SQLITE_DATABASE_HEADER_CONTENT".toByteArray()
        Files.write(f, garbage)

        val ex = kotlin.test.assertFailsWith<DatabaseRecoveryRequiredException> {
            GamangaDatabaseFactory.create(f)
        }
        val backupPath = ex.backupPath
        assertTrue(backupPath != null && Files.exists(backupPath), "损坏文件必须先保留备份")
        assertTrue(Files.exists(f), "原损坏文件不得被静默删除重建")
        assertEquals(garbage.toList(), Files.readAllBytes(f).toList(), "原损坏文件内容必须完整保留")
    }

    @Test
    fun `latest database missing single column repairs in place and preserves rows`() {
        val f = dbFile()
        val initial = GamangaDatabaseFactory.create(f)
        initial.mangaQueries.insertManga(
            id = "keep-col-1", title = "缺列修复保留测试", source = "KOMGA", sourceMangaId = "c1",
            coverUrl = null, coverColorHex = "FFB5D4F4", author = "作者A", addedAt = 200L,
        )

        // 手工构造 user_version 已达最新但 manga 表缺失 isFavorite 列的异常库
        val raw = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        try {
            raw.execute(null, "PRAGMA foreign_keys = OFF", 0)
            raw.execute(
                null,
                "CREATE TABLE manga_missing_col (" +
                    "id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, source TEXT NOT NULL, " +
                    "sourceMangaId TEXT NOT NULL, coverUrl TEXT, coverColorHex TEXT, author TEXT, " +
                    "addedAt INTEGER NOT NULL DEFAULT 0, inLibrary INTEGER NOT NULL DEFAULT 1, " +
                    "bangumiSubjectId INTEGER)",
                0,
            )
            raw.execute(
                null,
                "INSERT INTO manga_missing_col (id, title, source, sourceMangaId, coverUrl, coverColorHex, author, addedAt, inLibrary, bangumiSubjectId) " +
                    "SELECT id, title, source, sourceMangaId, coverUrl, coverColorHex, author, addedAt, inLibrary, bangumiSubjectId FROM manga",
                0,
            )
            raw.execute(null, "DROP TABLE manga", 0)
            raw.execute(null, "ALTER TABLE manga_missing_col RENAME TO manga", 0)
            raw.execute(null, "PRAGMA user_version = ${GamangaDatabaseFactory.latestMigrationVersion()}", 0)
        } finally {
            raw.close()
        }

        val repaired = GamangaDatabaseFactory.create(f)
        val row = repaired.mangaQueries.selectMangaById("keep-col-1").executeAsOneOrNull()
        assertTrue(row != null, "就地补列后已有数据行必须完整保留")
        assertEquals("缺列修复保留测试", row.title)
        assertEquals(0L, row.isFavorite)
        repaired.mangaQueries.setFavoriteFlag(1L, "keep-col-1")
        assertEquals(1L, repaired.mangaQueries.selectMangaById("keep-col-1").executeAsOne().isFavorite)
    }

    @Test
    fun `corrupt sqlite body fails quick_check, preserves original and backup, and throws DatabaseRecoveryRequiredException`() {
        val f = dbFile()
        val initial = GamangaDatabaseFactory.create(f)
        repeat(80) { i ->
            initial.mangaQueries.insertManga(
                id = "m-$i",
                title = "完整性测试漫画-$i-" + "x".repeat(120),
                source = "KOMGA",
                sourceMangaId = "$i",
                coverUrl = null,
                coverColorHex = "FFB5D4F4",
                author = "作者$i",
                addedAt = i.toLong(),
            )
        }
        // 将 WAL 刷回主库（保持 WAL 模式），确保损坏写入直接作用在主库数据页上
        val raw = JdbcSqliteDriver("jdbc:sqlite:${f.toAbsolutePath()}")
        try {
            raw.getConnection().createStatement().use { st ->
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            }
        } finally {
            raw.close()
        }

        val bytes = Files.readAllBytes(f)
        assertTrue(bytes.size >= 8192, "测试库应包含多个数据页以构造页损坏")
        // 保留 SQLite 文件头（前 100 字节），破坏第 2 页以后的数据页触发 quick_check 失败
        for (idx in 4096 until minOf(bytes.size, 8192)) {
            bytes[idx] = 0xFF.toByte()
        }
        Files.write(f, bytes)

        val ex = kotlin.test.assertFailsWith<DatabaseRecoveryRequiredException> {
            GamangaDatabaseFactory.create(f)
        }
        assertEquals(f, ex.dbFile)
        val backupPath = ex.backupPath
        assertTrue(backupPath != null && Files.exists(backupPath), "quick_check 失败时必须保留快照备份")
        assertTrue(Files.exists(f), "原损坏库文件不得被删除或覆盖")
        assertEquals(bytes.toList(), Files.readAllBytes(f).toList(), "原损坏库字节必须完整保留")
    }
}
