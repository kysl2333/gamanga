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
    fun `scanRootIncrementally, relocateLocalManga, relocateLocalLibraryRoot and removeLocalMangaData keep originals intact`() = runTest {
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
}
