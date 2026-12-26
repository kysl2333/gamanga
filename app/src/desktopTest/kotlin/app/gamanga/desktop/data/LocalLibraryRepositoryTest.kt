package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderRotation
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.ui.local.shouldRetainSmbShareRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class LocalLibraryRepositoryTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var db: GamangaDatabase

    @BeforeTest
    fun setup() {
        driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        db = GamangaDatabase(driver)
    }

    @AfterTest
    fun tearDown() {
        // 内存库随 JVM 回收
    }

    @Test
    fun `importToLocalLibrary keeps book out of main shelf until explicitly restored and preserves flag on rescan`() = runTest {
        val repo = LibraryRepository(db)
        val manga = SourceManga(
            sourceId = "encoded_path_1",
            title = "本地漫画A",
            coverUrl = "file:///tmp/cover.jpg",
            author = "测试作者",
        )
        val chapters = listOf(
            SourceChapter("c1", "第 1 话", 0, 12),
            SourceChapter("c2", "第 2 话", 1, 14),
        )

        val localId = repo.importToLocalLibrary(manga, chapters, addToShelf = false)
        assertEquals("${SourceId.LOCAL.name.lowercase()}:encoded_path_1", localId)

        val localOnly = repo.localLibraryItems.first { list -> list.any { it.shelfItem.entry.id == localId } }
        assertFalse(localOnly.first { it.shelfItem.entry.id == localId }.inShelf)
        assertTrue(repo.shelfItems.value.none { it.entry.id == localId })

        repo.restoreToLibrary(listOf(localId))
        repo.shelfItems.first { list -> list.any { it.entry.id == localId } }
        repo.saveProgress(ReadingProgress(localId, "$localId#c1", page = 4, totalPages = 12))

        // 重新扫描不覆盖已放入书架的状态
        repo.importToLocalLibrary(
            manga.copy(title = "本地漫画A（修订）"),
            chapters + SourceChapter("c3", "第 3 话", 2, 10),
            addToShelf = false,
        )
        val rescanned = repo.localLibraryItems.first { list ->
            list.firstOrNull { it.shelfItem.entry.id == localId }?.chapterCount == 3
        }
        assertTrue(rescanned.first { it.shelfItem.entry.id == localId }.inShelf)

        // 从主书架移出后，漫画仍保留在本地书库与进度中
        repo.hideFromLibrary(listOf(localId))
        repo.shelfItems.first { list -> list.none { it.entry.id == localId } }
        val hiddenLocal = repo.localLibraryItems.first { list ->
            list.firstOrNull { it.shelfItem.entry.id == localId }?.inShelf == false
        }
        assertNotNull(hiddenLocal.firstOrNull { it.shelfItem.entry.id == localId })
        assertEquals(4, repo.progressOf(localId)?.page)
    }

    @Test
    fun `scanRootIncrementally, relocateLocalManga, relocateLocalLibraryRoot and removeLocalMangaData keep originals intact`() = runTest(timeout = 60.seconds) {
        val repo = LibraryRepository(db)
        val root1 = Files.createTempDirectory("gamanga-root-1")
        val root2 = Files.createTempDirectory("gamanga-root-2")
        val externalDir = Files.createTempDirectory("gamanga-ext")
        try {
            repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, root1.toString())

            // 1. 放一本漫画到根目录并增量扫描
            val book1 = root1.resolve("测试漫画一/第1话")
            Files.createDirectories(book1)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.write(book1.resolve("001.png"), png)

            val report1 = LocalLibraryTransfer.scanRootIncrementally(repo, root1)
            assertEquals(1, report1.addedCount)
            val items1 = repo.localLibraryItems.first { it.size == 1 }
            val oldId = items1.first().shelfItem.entry.id

            // 放入书架、写进度、已读、单本设置、书签
            repo.restoreToLibrary(listOf(oldId))
            repo.shelfItems.first { it.any { s -> s.entry.id == oldId } }
            val chId = repo.chaptersOf(oldId).first().id
            repo.setChapterRead(chId, read = true)
            repo.saveProgress(ReadingProgress(oldId, chId, page = 0, totalPages = 1))
            repo.saveMangaReaderPref(oldId, ReaderSettings(mode = ReaderMode.SINGLE, direction = ReaderDirection.RTL, zoom = 1.2f, coverOffset = true))
            repo.toggleBookmark(oldId, chId, "第1话", 0, "书签A")

            // 2. 迁移本地书库根目录 root1 -> root2，确认进度/设置/书签无损
            val migrated = LocalLibraryTransfer.relocateLocalLibraryRoot(repo, root2).getOrThrow()
            assertEquals(1, migrated)
            assertEquals(root2.toAbsolutePath().normalize(), LocalLibraryTransfer.localLibraryRoot(repo))
            val items2 = repo.localLibraryItems.first { list -> list.any { it.shelfItem.entry.id != oldId } }
            val newId = items2.first().shelfItem.entry.id
            assertTrue(items2.first().inShelf)
            assertEquals(ReaderMode.SINGLE, repo.readerPrefOf(newId)?.mode)
            assertEquals(1, repo.bookmarksOf(newId).size)
            assertTrue(repo.chaptersOf(newId).first().read)

            // 3. 手动重定位单本到 externalDir（先移动文件）
            val extBook = externalDir.resolve("测试漫画一_搬家/第1话")
            Files.createDirectories(extBook)
            Files.write(extBook.resolve("001.png"), png)
            val relocId = repo.relocateLocalManga(newId, externalDir.resolve("测试漫画一_搬家")).getOrThrow()
            assertEquals(1, repo.bookmarksOf(relocId).size)
            assertTrue(repo.chaptersOf(relocId).first().read)

            // 4. 外部散放路径移出：清除记录/设置/书签，保留原文件，且不写入忽略名单
            repo.removeLocalMangaData(listOf(relocId), recordIgnored = true)
            repo.localLibraryItems.first { it.isEmpty() }
            assertEquals(null, repo.readerPrefOf(relocId))
            assertEquals(0, repo.bookmarksOf(relocId).size)
            assertTrue(Files.isRegularFile(extBook.resolve("001.png")))
            assertFalse(repo.isLocalPathIgnored(externalDir.resolve("测试漫画一_搬家")), "外部路径不会被刷新扫到，不应写入忽略名单")

            // 5. 托管目录中存在已移出记录的漫画：记入忽略名单且点刷新跳过；多选还原后重新入库
            root2.resolve("测试漫画一").toFile().deleteRecursively()
            val book2 = root2.resolve("测试漫画二/第1话")
            Files.createDirectories(book2)
            Files.write(book2.resolve("001.png"), png)
            val scan2 = LocalLibraryTransfer.scanRootIncrementally(repo, root2)
            assertEquals(1, scan2.addedCount)
            val id2 = repo.localLibraryItems.first { it.size == 1 }.first().shelfItem.entry.id

            repo.removeLocalMangaData(listOf(id2), recordIgnored = true)
            repo.localLibraryItems.first { it.isEmpty() }
            val ignoredPath = root2.resolve("测试漫画二").toAbsolutePath().normalize()
            assertTrue(repo.isLocalPathIgnored(ignoredPath))

            val scanAfterRemove = LocalLibraryTransfer.scanRootIncrementally(repo, root2)
            assertEquals(0, scanAfterRemove.addedCount, "主动移出后点刷新不能把已忽略路径自动扫回")
            assertTrue(repo.localLibraryItems.value.isEmpty())

            val restoredCount = LocalLibraryTransfer.restoreIgnoredAndImport(repo, listOf(ignoredPath.toString()))
            assertEquals(1, restoredCount)
            assertFalse(repo.isLocalPathIgnored(ignoredPath))
            repo.localLibraryItems.first { it.size == 1 }

            // 5b. 托管目录中已不存在的漫画清理记录：不应污染忽略名单，放回后可再次被扫描收录
            val missingBookDir = root2.resolve("测试漫画三")
            val missingCh1 = missingBookDir.resolve("第1话")
            Files.createDirectories(missingCh1)
            Files.write(missingCh1.resolve("001.png"), png)
            val scan3 = LocalLibraryTransfer.scanRootIncrementally(repo, root2)
            assertEquals(1, scan3.addedCount)
            val id3 = repo.localLibraryItems.first { list -> list.any { it.shelfItem.entry.title == "测试漫画三" } }
                .first { it.shelfItem.entry.title == "测试漫画三" }.shelfItem.entry.id

            missingBookDir.toFile().deleteRecursively()
            assertFalse(Files.exists(missingBookDir))
            repo.removeLocalMangaData(listOf(id3), recordIgnored = true)
            assertFalse(repo.isLocalPathIgnored(missingBookDir.toAbsolutePath().normalize()), "不存在的文件移除记录不应写入忽略名单")

            Files.createDirectories(missingCh1)
            Files.write(missingCh1.resolve("001.png"), png)
            val scanReAdded = LocalLibraryTransfer.scanRootIncrementally(repo, root2)
            assertEquals(1, scanReAdded.addedCount, "放回同名漫画后应能重新自动收录")

            // 6. 验证封面字节头真实扩展名嗅探（防止 .img 导致无法识别）
            assertEquals("png", LocalLibraryTransfer.detectImageExtension(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
            assertEquals("jpg", LocalLibraryTransfer.detectImageExtension(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
            assertEquals("webp", LocalLibraryTransfer.detectImageExtension(byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0, 'W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte())))
        } finally {
            root1.toFile().deleteRecursively()
            root2.toFile().deleteRecursively()
            externalDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `saveMangaMetaOverride survives rescan and relocateLocalManga and clears on reset or remove`() = runTest {
        val repo = LibraryRepository(db)
        val dir1 = Files.createTempDirectory("gamanga-ov-1")
        val dir2 = Files.createTempDirectory("gamanga-ov-2")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            val ch1 = dir1.resolve("第1话")
            Files.createDirectories(ch1)
            Files.write(ch1.resolve("001.png"), png)

            val inspected1 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir1)!!
            val localId = repo.importToLocalLibrary(inspected1.first, inspected1.second, addToShelf = true)

            repo.saveMangaMetaOverride(
                mangaId = localId,
                customTitle = "我的自定义标题",
                customAuthor = "我的作者",
                customDescription = "自定义简介",
                customYear = 2024,
            )

            // 重扫不覆盖用户编辑
            repo.importToLocalLibrary(
                inspected1.first.copy(title = "扫描新标题", author = "扫描作者"),
                inspected1.second,
                addToShelf = true,
            )
            val afterRescan = repo.shelfItems.first { list ->
                list.any { it.entry.id == localId && it.entry.title == "我的自定义标题" }
            }
            assertEquals("我的作者", afterRescan.first { it.entry.id == localId }.entry.author)

            // 重定位无损迁移元数据覆写
            val ch2 = dir2.resolve("第1话")
            Files.createDirectories(ch2)
            Files.write(ch2.resolve("001.png"), png)
            val newId = repo.relocateLocalManga(localId, dir2).getOrThrow()
            assertEquals("我的自定义标题", repo.entryById(newId)?.title)
            assertEquals(2024, repo.metaOverrideOf(newId)?.customYear)

            // 恢复默认后回退为扫描元数据
            repo.clearMangaMetaOverride(newId)
            val reverted = repo.entryById(newId)
            assertNotNull(reverted)
            assertFalse(reverted.title == "我的自定义标题")

            // 重新设置后移出本地记录，覆写表同步清理
            repo.saveMangaMetaOverride(newId, customTitle = "待清理标题", customAuthor = null, customDescription = null, customYear = null)
            repo.removeLocalMangaData(listOf(newId), recordIgnored = false)
            assertEquals(null, repo.metaOverrideOf(newId))
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocateLocalManga preserves favorite bangumi tags categories and normalizes bookmark chapterId`() = runTest {
        val repo = LibraryRepository(db)
        val dir1 = Files.createTempDirectory("gamanga-reloc-src")
        val dir2 = Files.createTempDirectory("gamanga-reloc-dst")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.createDirectories(dir1.resolve("第1话"))
            Files.write(dir1.resolve("第1话/001.png"), png)
            Files.createDirectories(dir2.resolve("第1话"))
            Files.write(dir2.resolve("第1话/001.png"), png)

            val inspected1 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir1)!!
            val oldId = repo.importToLocalLibrary(inspected1.first, inspected1.second, addToShelf = true)
            repo.setFavorite(oldId, true)
            repo.setBangumiSubjectId(oldId, 98765)
            val catId = repo.createCategory("收藏分类").getOrThrow().id
            repo.setMangaCategories(oldId, setOf(catId))
            val tagId = repo.addMangaTagsByNames(oldId, listOf("科幻")).single().id
            val oldChapter = repo.chaptersOf(oldId).first()
            val oldSourceChId = oldChapter.id.substringAfter('#')
            repo.toggleBookmark(oldId, oldSourceChId, oldChapter.name, 0, "重定位书签")

            val newId = repo.relocateLocalManga(oldId, dir2).getOrThrow()
            val row = db.mangaQueries.selectMangaById(newId).executeAsOneOrNull()
            assertNotNull(row)
            assertEquals(1L, row.isFavorite, "收藏标记必须迁移保留")
            assertEquals(98765L, row.bangumiSubjectId, "Bangumi 关联 ID 必须迁移保留")
            assertEquals(setOf(catId), db.mangaQueries.selectAllMangaCategories().executeAsList().filter { it.mangaId == newId }.map { it.categoryId }.toSet(), "分类映射必须迁移保留")
            assertEquals(setOf(tagId), db.mangaQueries.selectAllMangaTags().executeAsList().filter { it.mangaId == newId }.map { it.tagId }.toSet(), "标签映射必须迁移保留")
            val bookmarks = repo.bookmarksOf(newId)
            assertEquals(1, bookmarks.size)
            assertFalse(bookmarks.single().chapterId.startsWith("$newId#"), "书签 chapterId 应为源章节 ID，不含新漫画前缀")
            assertEquals("c1", LibraryRepository.normalizeBookmarkChapterId(newId, "$newId#c1"))
            assertEquals("c1", LibraryRepository.normalizeBookmarkChapterId(newId, "c1"))
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocateLocalManga with FAIL_IF_EXISTS rejects existing target without overwriting`() = runTest {
        val repo = LibraryRepository(db)
        val dir1 = Files.createTempDirectory("gamanga-conflict-1")
        val dir2 = Files.createTempDirectory("gamanga-conflict-2")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.createDirectories(dir1.resolve("第1话"))
            Files.write(dir1.resolve("第1话/001.png"), png)
            Files.createDirectories(dir2.resolve("第1话"))
            Files.write(dir2.resolve("第1话/001.png"), png)

            val book1 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir1)!!
            val book2 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir2)!!
            val id1 = repo.importToLocalLibrary(book1.first, book1.second, addToShelf = true)
            val id2 = repo.importToLocalLibrary(book2.first, book2.second, addToShelf = true)
            repo.setFavorite(id2, true)

            val res = repo.relocateLocalManga(
                oldLocalId = id1,
                newPath = dir2,
                conflictPolicy = LibraryRepository.RelocateConflictPolicy.FAIL_IF_EXISTS,
            )
            assertTrue(res.isFailure, "目标路径已存在记录时默认冲突策略应拒绝覆盖")
            assertNotNull(db.mangaQueries.selectMangaById(id1).executeAsOneOrNull(), "源记录应保持完整")
            assertEquals(1L, db.mangaQueries.selectMangaById(id2).executeAsOneOrNull()?.isFavorite, "目标记录不得被覆盖")
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocateLocalManga aligns duplicate chapter names 1-to-1 and preserves readAt rotation crop and progress updatedAt`() = runTest {
        val repo = LibraryRepository(db)
        val dir1 = Files.createTempDirectory("gamanga-dup-src")
        val dir2 = Files.createTempDirectory("gamanga-dup-dst")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.createDirectories(dir1.resolve("第1话"))
            Files.write(dir1.resolve("第1话/001.png"), png)
            Files.createDirectories(dir1.resolve("第2话"))
            Files.write(dir1.resolve("第2话/001.png"), png)
            Files.createDirectories(dir2.resolve("第1话"))
            Files.write(dir2.resolve("第1话/001.png"), png)
            Files.createDirectories(dir2.resolve("第2话"))
            Files.write(dir2.resolve("第2话/001.png"), png)

            val inspected1 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir1)!!
            val oldId = repo.importToLocalLibrary(inspected1.first, inspected1.second, addToShelf = true)
            val oldChapters = db.mangaQueries.selectChaptersByManga(oldId).executeAsList()
            assertEquals(2, oldChapters.size)
            // 人为将两话改为同名，验证 1-to-1 对应不会把第一话的已读状态串到第二话
            db.mangaQueries.updateChapterMeta("第1话", 0L, 1L, oldChapters[0].id)
            db.mangaQueries.updateChapterMeta("第1话", 1L, 1L, oldChapters[1].id)
            db.mangaQueries.markChapterReadAt(111_222_333L, oldChapters[0].id)
            db.mangaQueries.upsertProgress(oldId, oldChapters[0].id, 0L, 1L, 987_654_321L)
            repo.setPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + oldId, "90")
            repo.setPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + oldId, "0.1,0.1,0.0,0.0")

            val newId = repo.relocateLocalManga(oldId, dir2).getOrThrow()
            val newChapters = db.mangaQueries.selectChaptersByManga(newId).executeAsList().sortedBy { it.chapterIndex }
            assertEquals(2, newChapters.size)
            assertEquals(1L, newChapters[0].isRead)
            assertEquals(111_222_333L, newChapters[0].readAt, "已读时间戳 readAt 必须原样保留")
            assertEquals(0L, newChapters[1].isRead, "同名第二话不得误继承第一话已读状态")
            assertEquals(0L, newChapters[1].readAt)

            val newProgress = db.mangaQueries.selectProgressByManga(newId).executeAsOneOrNull()
            assertNotNull(newProgress)
            assertEquals(987_654_321L, newProgress.updatedAt, "阅读进度 updatedAt 必须保留原值")
            assertEquals("90", repo.getPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + newId))
            assertEquals("", repo.getPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + oldId))
            assertEquals("0.1,0.1,0.0,0.0", repo.getPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + newId))
            assertEquals("", repo.getPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + oldId))
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `relocateLocalManga with REPLACE_TARGET replaces existing destination and removes source`() = runTest {
        val repo = LibraryRepository(db)
        val dir1 = Files.createTempDirectory("gamanga-replace-src")
        val dir2 = Files.createTempDirectory("gamanga-replace-dst")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.createDirectories(dir1.resolve("第1话"))
            Files.write(dir1.resolve("第1话/001.png"), png)
            Files.createDirectories(dir2.resolve("第1话"))
            Files.write(dir2.resolve("第1话/001.png"), png)

            val book1 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir1)!!
            val book2 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir2)!!
            val id1 = repo.importToLocalLibrary(book1.first, book1.second, addToShelf = true)
            val id2 = repo.importToLocalLibrary(book2.first, book2.second, addToShelf = true)
            repo.setFavorite(id1, true)
            repo.setFavorite(id2, false)

            val relocatedId = repo.relocateLocalManga(
                oldLocalId = id1,
                newPath = dir2,
                conflictPolicy = LibraryRepository.RelocateConflictPolicy.REPLACE_TARGET,
            ).getOrThrow()
            assertEquals(id2, relocatedId)
            assertEquals(null, db.mangaQueries.selectMangaById(id1).executeAsOneOrNull(), "源记录应已迁移移除")
            assertEquals(1L, db.mangaQueries.selectMangaById(id2).executeAsOneOrNull()?.isFavorite, "目标记录应继承源记录状态")
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `toggleBookmark removes legacy prefixed bookmark without inserting duplicate`() = runTest {
        val repo = LibraryRepository(db)
        val mangaId = "local:legacy_bm"
        db.mangaQueries.insertManga(
            id = mangaId, title = "旧书签测试", source = SourceId.LOCAL.name, sourceMangaId = "legacy_bm",
            coverUrl = null, coverColorHex = "FFB5D4F4", author = null, addedAt = 1L,
        )
        db.mangaQueries.upsertBookmark(
            id = "$mangaId|$mangaId#ch1|3",
            mangaId = mangaId,
            chapterId = "$mangaId#ch1",
            chapterName = "第1话",
            page = 3L,
            note = "旧前缀书签",
            createdAt = 100L,
        )
        assertEquals(1, repo.bookmarksOf(mangaId).size)

        // 用不含前缀的源章节 ID 取消旧前缀书签：必须删除而非重复插入
        assertFalse(repo.toggleBookmark(mangaId, "ch1", "第1话", 3))
        assertTrue(repo.bookmarksOf(mangaId).isEmpty())

        // 再次添加即使传入带前缀 chapterId，落库也应统一规范化为无前缀源章节 ID
        assertTrue(repo.toggleBookmark(mangaId, "$mangaId#ch1", "第1话", 3))
        val saved = repo.bookmarksOf(mangaId)
        assertEquals(1, saved.size)
        assertEquals("ch1", saved.single().chapterId)
    }

    @Test
    fun `relocateLocalManga rolls back transaction on failure and keeps original record intact`() = runTest {
        val repo = LibraryRepository(db)
        val dir1 = Files.createTempDirectory("gamanga-rb-src")
        val dir2 = Files.createTempDirectory("gamanga-rb-dst")
        try {
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.createDirectories(dir1.resolve("第1话"))
            Files.write(dir1.resolve("第1话/001.png"), png)
            Files.createDirectories(dir2.resolve("第1话"))
            Files.write(dir2.resolve("第1话/001.png"), png)

            val book1 = app.gamanga.desktop.source.LocalMangaSource.inspectPath(dir1)!!
            val oldId = repo.importToLocalLibrary(book1.first, book1.second, addToShelf = true)
            repo.setFavorite(oldId, true)
            repo.setPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + oldId, "180")
            val oldChId = repo.chaptersOf(oldId).single().id
            db.mangaQueries.upsertProgress(oldId, oldChId, 0L, 1L, 555_000L)

            driver.execute(
                null,
                """
                CREATE TRIGGER fail_relocate_chapter BEFORE INSERT ON chapter
                WHEN NEW.mangaId != '$oldId'
                BEGIN SELECT RAISE(ABORT, 'relocate fault'); END
                """.trimIndent(),
                0,
            )

            val res = repo.relocateLocalManga(oldId, dir2)
            assertTrue(res.isFailure, "事务中止时应返回失败结果")
            assertNotNull(db.mangaQueries.selectMangaById(oldId).executeAsOneOrNull(), "回滚后原漫画记录必须保留")
            assertEquals(1, repo.chaptersOf(oldId).size, "回滚后原章节必须保留")
            assertEquals(555_000L, db.mangaQueries.selectProgressByManga(oldId).executeAsOneOrNull()?.updatedAt)
            assertEquals("180", repo.getPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + oldId))
        } finally {
            dir1.toFile().deleteRecursively()
            dir2.toFile().deleteRecursively()
        }
    }

    @Test
    fun `managedScanRoots and scanRootIncrementally never auto-scan smbWatchRoots`() = runTest(timeout = 60.seconds) {
        val repo = LibraryRepository(db)
        val localRoot = Files.createTempDirectory("gamanga-local-root")
        val smbShareDir = Files.createTempDirectory("gamanga-fake-smb-share")
        try {
            val unrelatedDir = smbShareDir.resolve("photos")
            Files.createDirectories(unrelatedDir)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
            Files.write(unrelatedDir.resolve("001.png"), png)

            repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, localRoot.toString())
            repo.addSmbWatchRoot(smbShareDir.toString())

            assertEquals(
                listOf(localRoot.toAbsolutePath().normalize()),
                LocalLibraryTransfer.managedScanRoots(repo, localRoot),
            )

            val report = LocalLibraryTransfer.scanRootIncrementally(repo, localRoot)
            assertEquals(0, report.addedCount)
            assertTrue(repo.localLibraryItems.value.isEmpty())
        } finally {
            localRoot.toFile().deleteRecursively()
            smbShareDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `shouldRetainSmbShareRoot only matches picked paths under that share root`() {
        assertTrue(
            shouldRetainSmbShareRoot(
                listOf(File("""\\nas\share\comics""")),
                """\\NAS\SHARE""",
            ),
        )
        assertFalse(
            shouldRetainSmbShareRoot(
                listOf(File("""W:\comics""")),
                """\\nas\share""",
            ),
        )
        assertFalse(
            shouldRetainSmbShareRoot(
                listOf(File("""\\nas\other\comics""")),
                """\\nas\share""",
            ),
        )
        assertFalse(shouldRetainSmbShareRoot(emptyList(), """\\nas\share"""))
        assertFalse(shouldRetainSmbShareRoot(listOf(File("""\\nas\share\comics""")), null))
    }
}
