package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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

    private lateinit var db: GamangaDatabase

    @BeforeTest
    fun setup() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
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
        assertEquals("${SourceType.LOCAL.name.lowercase()}:encoded_path_1", localId)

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
}
