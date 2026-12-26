package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 换源搜索的**流式 + 并发**回归。
 *
 * `for (type in types)` 串行 + 全部结束才返回，总耗时 = 最慢那个源（慢源 DOM 兜底能到 20s），
 * 期间界面只有一个「搜索中…」文字，什么也看不到。
 *
 * 这个测试锁两件事，任何一条挂了就说明又退回串行/一次性返回：
 * 1. **先到先出**：快源的结果必须在慢源完成**之前**就拿到（不是等全部）；
 * 2. **单源超时只丢这个源**：挂住的源不会把整次搜索拖死。
 *
 * 用注入的 fake adapter（`BackupManager` 的第三个参数），不碰网络。
 */
class MihonSearchStreamTest {

    private fun newDb(): GamangaDatabase {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        return GamangaDatabase(driver)
    }

    private fun manager(vararg adapters: SourceAdapter): BackupManager {
        val db = newDb()
        val byType = adapters.associateBy { it.id }
        return BackupManager(db, LibraryRepository(db), adapterResolver = { byType[it] })
    }

    /** 只实现 search 的假源；[delayMs] 模拟网络耗时。 */
    private class FakeAdapter(
        override val id: SourceId,
        override val displayName: String,
        private val delayMs: Long,
        private val results: List<SourceManga>,
    ) : SourceAdapter {
        override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
            if (delayMs > 0) delay(delayMs)
            return results
        }

        override suspend fun detail(mangaId: String): SourceManga? = null
        override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
        override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
    }

    @Test
    fun `fast source is emitted before slow one finishes`() = runTest {
        val fastId = SourceId.plugin("fast-emit")
        val slowId = SourceId.plugin("slow-emit")
        val fast = FakeAdapter(fastId, "快源", 0, listOf(SourceManga("s1", "标题 A")))
        val slow = FakeAdapter(slowId, "慢源", 2_000, listOf(SourceManga("s2", "标题 B")))
        val mgr = manager(fast, slow)

        val started = System.currentTimeMillis()
        val first = mgr.searchMihonCandidatesStreaming(
            alias = "标题",
            originalTitle = "标题",
            types = listOf(fastId, slowId),
        ).first()
        val elapsed = System.currentTimeMillis() - started

        assertEquals(fastId, first.source, "先到的是快源那条")
        // 慢源 2000ms：如果又退回「等全部」，这里必然 >2000
        assertTrue(elapsed < 1_000, "第一条应在慢源完成前到达，实测 ${elapsed}ms")
    }

    @Test
    fun `hanging source is dropped by per source timeout`() = runTest {
        val fastId = SourceId.plugin("fast-timeout")
        val slowId = SourceId.plugin("slow-timeout")
        val fast = FakeAdapter(fastId, "快源", 0, listOf(SourceManga("s1", "标题 A")))
        val hanging = FakeAdapter(slowId, "挂住的源", 3_000, listOf(SourceManga("s2", "标题 B")))
        val mgr = manager(fast, hanging)

        val all = mgr.searchMihonCandidatesStreaming(
            alias = "标题",
            originalTitle = "标题",
            types = listOf(fastId, slowId),
            perSourceTimeoutMs = 200,
        ).toList()

        assertEquals(1, all.size, "超时的源被丢掉，只留快源那条")
        assertEquals("s1", all.first().sourceId)
    }

    @Test
    fun `blank alias emits nothing`() = runTest {
        val fast = FakeAdapter(SourceId.plugin("fast"), "快源", 0, listOf(SourceManga("s1", "标题 A")))
        val mgr = manager(fast)
        assertEquals(0, mgr.searchMihonCandidatesStreaming("   ", "标题").toList().size)
    }
}
