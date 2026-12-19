package app.gamanga.desktop.data

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.backup.BackupLocalAggregateBookRecord
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.data.backup.mergeBackupSnapshots
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalAggregateBookTest {

    @Test
    fun `suggestAggregateTitle strips trailing volume markers and extracts labels`() {
        assertEquals(
            "葬送的芙莉莲",
            LocalAggregateStore.suggestAggregateTitle(
                listOf("葬送的芙莉莲 第01卷", "葬送的芙莉莲 第02卷", "葬送的芙莉莲 第03卷"),
            ),
        )
        assertEquals(
            "Monster",
            LocalAggregateStore.suggestAggregateTitle(
                listOf("Monster Vol.1", "Monster Vol.2"),
            ),
        )
        assertEquals("第01卷", LocalAggregateStore.extractVolumeLabel("葬送的芙莉莲 第01卷", 0))
        assertEquals("第 2 卷", LocalAggregateStore.extractVolumeLabel("无编号卷", 1))
    }

    @Test
    fun `aggregate and unaggregate preserve chapters, read states, progress and are reversible`() {
        val tempDir = Files.createTempDirectory("agg-book-test-")
        val db = GamangaDatabaseFactory.create(tempDir.resolve("test.db"))
        val repo = LibraryRepository(db)
        val q = db.mangaQueries

        val v1Id = "local:vol1"
        val v2Id = "local:vol2"
        q.insertLocalManga(v1Id, "钢之炼金术师 第01卷", SourceType.LOCAL.name, "vol1", "file:///v1.jpg", "FF112233", "荒川弘", 1000L, 1L)
        q.insertLocalManga(v2Id, "钢之炼金术师 第02卷", SourceType.LOCAL.name, "vol2", "file:///v2.jpg", "FF445566", "荒川弘", 2000L, 1L)

        q.insertChapter("$v1Id#z_v1", v1Id, "第1话", 0L, 1L, 48L, 1500L)
        q.markChapterReadAt(1600L, "$v1Id#z_v1")
        q.insertChapter("$v2Id#z_v2", v2Id, "第2话", 0L, 0L, 52L, 0L)
        q.upsertProgress(v1Id, "$v1Id#z_v1", 20L, 48L, 1700L)

        val aggId = repo.aggregateLocalBooks("钢之炼金术师", listOf(v1Id, v2Id))
        assertNotNull(aggId)
        assertTrue(repo.isLocalAggregateBook(aggId))
        assertEquals(2, repo.aggregateVolumesOf(aggId).size)

        assertEquals(0L, q.selectMangaById(v1Id).executeAsOne().inLibrary)
        assertEquals(0L, q.selectMangaById(v2Id).executeAsOne().inLibrary)
        assertEquals(1L, q.selectMangaById(aggId).executeAsOne().inLibrary)

        val aggChapters = q.selectChaptersByManga(aggId).executeAsList()
        assertEquals(2, aggChapters.size)
        assertEquals("$aggId#z_v1", aggChapters[0].id)
        assertEquals("$aggId#z_v2", aggChapters[1].id)
        assertEquals(1L, aggChapters[0].isRead)
        assertEquals(0L, aggChapters[1].isRead)

        val aggProg = q.selectProgressByManga(aggId).executeAsOneOrNull()
        assertNotNull(aggProg)
        assertEquals("$aggId#z_v1", aggProg.chapterId)
        assertEquals(20L, aggProg.page)

        q.markChapterReadAt(3000L, "$aggId#z_v2")
        q.upsertProgress(aggId, "$aggId#z_v2", 51L, 52L, 3100L)

        val restored = repo.unaggregateLocalBook(aggId)
        assertEquals(listOf(v1Id, v2Id), restored)
        assertFalse(repo.isLocalAggregateBook(aggId))
        assertNull(q.selectMangaById(aggId).executeAsOneOrNull())
        assertEquals(1L, q.selectMangaById(v1Id).executeAsOne().inLibrary)
        assertEquals(1L, q.selectMangaById(v2Id).executeAsOne().inLibrary)

        val v2Ch = q.selectChapterById("$v2Id#z_v2").executeAsOne()
        assertEquals(1L, v2Ch.isRead)
        val v2Prog = q.selectProgressByManga(v2Id).executeAsOneOrNull()
        assertNotNull(v2Prog)
        assertEquals(51L, v2Prog.page)
    }

    @Test
    fun `backup export restore and merge preserve localAggregateBooks`() = runBlocking {
        val tempDir = Files.createTempDirectory("agg-backup-test-")
        val db1 = GamangaDatabaseFactory.create(tempDir.resolve("db1.db"))
        val repo1 = LibraryRepository(db1)
        val q1 = db1.mangaQueries
        q1.insertLocalManga("local:a", "作品 第1卷", SourceType.LOCAL.name, "a", null, null, null, 100L, 1L)
        q1.insertLocalManga("local:b", "作品 第2卷", SourceType.LOCAL.name, "b", null, null, null, 200L, 1L)
        q1.insertChapter("local:a#d_a", "local:a", "Vol.1", 0L, 0L, 10L, 0L)
        q1.insertChapter("local:b#d_b", "local:b", "Vol.2", 0L, 0L, 12L, 0L)
        val aggId = repo1.aggregateLocalBooks("作品", listOf("local:a", "local:b"))
        assertNotNull(aggId)

        val mgr1 = BackupManager(db1, repo1)
        val snapshot = mgr1.captureLocalSnapshot()
        assertEquals(1, snapshot.localAggregateBooks.size)
        assertEquals(aggId, snapshot.localAggregateBooks.first().mangaId)

        val zipBytes = mgr1.exportBackup()
        val db2 = GamangaDatabaseFactory.create(tempDir.resolve("db2.db"))
        val repo2 = LibraryRepository(db2)
        val mgr2 = BackupManager(db2, repo2)
        val report = mgr2.restoreBackup(zipBytes)
        assertTrue(report.mangaCount >= 1)
        assertTrue(repo2.isLocalAggregateBook(aggId))
        assertEquals(2, repo2.aggregateVolumesOf(aggId).size)

        val older = snapshot.copy(
            localAggregateBooks = listOf(
                BackupLocalAggregateBookRecord(aggId, "旧书名", "[]", updatedAt = 100L),
            ),
        )
        val newer = snapshot.copy(
            localAggregateBooks = listOf(
                BackupLocalAggregateBookRecord(aggId, "新书名", "[]", updatedAt = 999L),
            ),
        )
        val merged = mergeBackupSnapshots(older, newer)
        assertEquals("新书名", merged.merged.localAggregateBooks.single().title)
    }
}
