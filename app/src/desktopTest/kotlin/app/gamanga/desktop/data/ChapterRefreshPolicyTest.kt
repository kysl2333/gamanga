package app.gamanga.desktop.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.model.UpdateFeedEntry
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRefreshPolicy
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.PageImage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 书架章节刷新的策略判定。
 *
 * 手动 / 每次开启应用 / 每一天 / 每七天，默认手动。
 * 通过内存数据库和fake adapter验证真实run链路、档位与启动节流，不访问站点。
 */
class ChapterRefreshPolicyTest {

    private lateinit var db: GamangaDatabase

    private val demoSource = SourceId.plugin("demo")
    private val serialSource = SourceId.plugin("serial")
    private val skipSource = SourceId.plugin("skipped")

    @BeforeTest
    fun setup() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        db = GamangaDatabase(driver)
        ChapterRefresh.resetForTest()
        SourceRegistry.clearDynamicForTest()
    }

    @AfterTest
    fun teardown() {
        SourceRegistry.clearDynamicForTest()
        ChapterRefresh.resetForTest()
    }

    private fun repo() = LibraryRepository(db)

    private fun chapters(n: Int) = (1..n).map { SourceChapter("c$it", "第${it}话", it - 1) }

    private fun adapter(
        sourceId: SourceId = demoSource,
        caps: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE,
        name: String = "test",
        read: suspend () -> List<SourceChapter>,
    ) = object : SourceAdapter {
        override val id = sourceId
        override val capabilities = caps
        override val displayName = name
        override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
        override suspend fun detail(mangaId: String): SourceManga? = null
        override suspend fun chapters(mangaId: String): List<SourceChapter> = error("不能读旧缓存")
        override suspend fun refreshChapters(mangaId: String) = read()
        override suspend fun pages(chapterId: String) = emptyList<PageImage>()
    }

    @Test
    fun `first remote refresh with empty local list establishes baseline without dot`() = runBlocking {
        val r = repo()
        r.importFromSource(demoSource, SourceManga("pw", "书"), emptyList())
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        assertEquals(0, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(3) } }.updated)
        assertTrue(ChapterRefresh.pending.value.isEmpty())
        assertEquals(3, r.chapterCountOf("plugin:demo:pw"))
        assertTrue(ChapterRefresh.lastRun(r) > 0)
    }

    @Test
    fun `failed refresh preserves existing dot and last successful time`() = runBlocking {
        val r = repo()
        val id = r.importFromSource(demoSource, SourceManga("pw", "书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        ChapterRefresh.clear(r, id)
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(3) } }.updated)
        val last = ChapterRefresh.lastRun(r)
        assertEquals(1, ChapterRefresh.pending.value[id])
        val failed = ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { error("offline") } }
        assertEquals(1, failed.updated)
        assertEquals(1, failed.failed)
        assertTrue(failed.message.contains("未完成刷新"))
        assertEquals(1, ChapterRefresh.pending.value[id])
        assertEquals(last, ChapterRefresh.lastRun(r))
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(3) } }.updated)
    }

    @Test
    fun `detail viewed during refresh is not overwritten by old baseline`() = runBlocking {
        val r = repo()
        val id = r.importFromSource(demoSource, SourceManga("pw", "书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        ChapterRefresh.clear(r, id)
        assertEquals(0, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter {
            r.syncChapters(id, chapters(3))
            ChapterRefresh.markLoaded(r, id)
            chapters(3)
        } }.updated)
        assertTrue(ChapterRefresh.pending.value.isEmpty())
    }

    @Test
    fun `incomplete navigation cannot pollute persisted chapter baseline`() = runBlocking {
        val r = repo()
        val nav = listOf(SourceChapter("entry", "阅读入口", 0, navigationOnly = true))
        val id = r.importFromSource(demoSource, SourceManga("pw", "书"), nav)
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        assertEquals(0, r.chapterCountOf(id), "入架不能保存导航为真实目录")
        r.syncChapters(id, nav)
        assertEquals(0, r.chapterCountOf(id))
        val result = ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { nav } }
        assertEquals(1, result.failed)
        assertEquals(0L, ChapterRefresh.lastRun(r))
        assertTrue(result.message.contains("未完成刷新"))
        assertTrue(!result.message.contains("已是最新"))
    }

    @Test
    fun `failed batch prevents immediate restart refresh without changing success time`() = runBlocking {
        val r = repo()
        r.importFromSource(demoSource, SourceManga("pw", "书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        ChapterRefresh.setMode(r, ChapterRefresh.MODE_LAUNCH)
        ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { emptyList() } }
        ChapterRefresh.resetForTest() // 模拟进程重启，尝试时间必须落库。
        assertEquals(0L, ChapterRefresh.lastRun(r))
        assertFalse(ChapterRefresh.dueOnLaunch(r), "失败后重启不应立即重刷整库")
    }

    @Test
    fun `incomplete serial fail-fast directory stops remaining source batch`() = runBlocking {
        val caps = SourceCapabilities(refresh = SourceRefreshPolicy(serialFailFastChapterRefresh = true))
        SourceRegistry.registerDynamic(adapter(serialSource, caps, "串行源") { emptyList() })
        val r = repo()
        repeat(6) { r.importFromSource(serialSource, SourceManga("pw$it", "书$it"), chapters(2)) }
        withTimeout(2_000) { r.shelfItems.first { it.size == 6 } }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val result = ChapterRefresh.run(r, "test", skipSources = emptySet()) {
            adapter(serialSource, caps, "串行源") { calls.incrementAndGet(); emptyList() }
        }
        assertEquals(1, calls.get(), "首个目录不可用后应停止同源后续访问")
        assertEquals(6, result.failed)
        assertTrue(r.shelfItems.value.all { r.chapterCountOf(it.entry.id) == 2 })
    }

    @Test
    fun `stopped serial fail-fast batch does not stop other source or overwrite local data`() = runBlocking {
        val caps = SourceCapabilities(refresh = SourceRefreshPolicy(serialFailFastChapterRefresh = true))
        SourceRegistry.registerDynamic(adapter(serialSource, caps, "串行源") { emptyList() })
        val r = repo()
        repeat(3) { r.importFromSource(serialSource, SourceManga("pw$it", "书$it"), chapters(2)) }
        val other = r.importFromSource(SourceId.KOMGA, SourceManga("other", "其它"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 4 } }
        val result = ChapterRefresh.run(r, "test", skipSources = emptySet()) { type ->
            if (type == serialSource) adapter(serialSource, caps, "串行源") { error("offline") }
            else adapter(SourceId.KOMGA) { chapters(3) }
        }
        assertEquals(3, result.failed)
        assertEquals(3, r.chapterCountOf(other))
        assertEquals(0L, ChapterRefresh.lastRun(r))
        ChapterRefresh.setMode(r, ChapterRefresh.MODE_LAUNCH)
        val attempt = r.getPref("library.refresh.lastAttempt")!!.toLong()
        assertFalse(ChapterRefresh.dueOnLaunch(r, now = attempt + 10 * 60_000L - 1))
        assertTrue(ChapterRefresh.dueOnLaunch(r, now = attempt + 10 * 60_000L))
    }

    @Test
    fun `default mode is manual and never auto refreshes`() {
        val r = repo()
        assertEquals(ChapterRefresh.MODE_MANUAL, ChapterRefresh.mode(r))
        assertFalse(ChapterRefresh.dueOnLaunch(r, now = 1_000_000L))
    }

    @Test
    fun `mode round trips and unknown values fall back to manual`() {
        val r = repo()
        ChapterRefresh.setMode(r, ChapterRefresh.MODE_DAILY)
        assertEquals(ChapterRefresh.MODE_DAILY, ChapterRefresh.mode(r))
        r.setPref(ChapterRefresh.PREF_MODE, "随便写点什么")
        assertEquals(ChapterRefresh.MODE_MANUAL, ChapterRefresh.mode(r), "坏值不能把刷新弄崩")
    }

    @Test
    fun `launch mode refreshes on every start`() {
        val r = repo()
        ChapterRefresh.setMode(r, ChapterRefresh.MODE_LAUNCH)
        assertTrue(ChapterRefresh.dueOnLaunch(r, now = 1_000_000L))
    }

    @Test
    fun `daily mode waits 24 hours`() {
        val r = repo()
        ChapterRefresh.setMode(r, ChapterRefresh.MODE_DAILY)
        val day = 24L * 60 * 60 * 1000
        r.setPref(ChapterRefresh.PREF_LAST_RUN, "1000000")
        assertFalse(ChapterRefresh.dueOnLaunch(r, now = 1_000_000L + day - 1))
        assertTrue(ChapterRefresh.dueOnLaunch(r, now = 1_000_000L + day))
    }

    @Test
    fun `weekly mode waits seven days`() {
        val r = repo()
        ChapterRefresh.setMode(r, ChapterRefresh.MODE_WEEKLY)
        val day = 24L * 60 * 60 * 1000
        r.setPref(ChapterRefresh.PREF_LAST_RUN, "1000000")
        assertFalse(ChapterRefresh.dueOnLaunch(r, now = 1_000_000L + 6 * day))
        assertTrue(ChapterRefresh.dueOnLaunch(r, now = 1_000_000L + 7 * day))
    }

    @Test
    fun `labels match the user's wording`() {
        assertEquals("手动刷新", ChapterRefresh.labelOf(ChapterRefresh.MODE_MANUAL))
        assertEquals("每次开启应用刷新", ChapterRefresh.labelOf(ChapterRefresh.MODE_LAUNCH))
        assertEquals("每一天刷新", ChapterRefresh.labelOf(ChapterRefresh.MODE_DAILY))
        assertEquals("每七天刷新", ChapterRefresh.labelOf(ChapterRefresh.MODE_WEEKLY))
    }

    // ---- ：「详情页还没加载完就以为有新漫画」的基线判定 ----

    /**
     *
     * 详情页是「先上本地那份、后台再拉源站落库」，点开那一刻本地可能 **0 章**。
     * 这时把 0 记成「看过的那一版」，下一轮刷新就会把整本书都算成新章节。
     */
    @Test
    fun `viewing with zero local chapters keeps the old baseline`() {
        assertEquals(52, seenAfterView(current = 52, loaded = 0), "0 章不能当基线")
        assertNull(seenAfterView(current = null, loaded = 0), "本来没基线就别写")
        assertEquals(60, seenAfterView(current = 52, loaded = 60), "章节加载出来后推到真实章数")
    }

    @Test
    fun `first refresh of a book with no local chapters uses the remote count`() {
        // 本地一话都没有（从没落过库）：记 0 会让下一轮把整本书算成新章节
        assertEquals(120, seenAfterRefresh(current = null, local = 0, remoteSize = 120))
        assertEquals(100, seenAfterRefresh(current = null, local = 100, remoteSize = 120), "有本地就用本地")
        assertEquals(52, seenAfterRefresh(current = 52, local = 100, remoteSize = 120), "已有基线不动")
    }

    @Test
    fun `default refresh skips protected plugin source completely`() = runBlocking {
        val caps = SourceCapabilities(refresh = SourceRefreshPolicy(skipBatchChapterRefresh = true))
        SourceRegistry.registerDynamic(adapter(skipSource, caps, "受保护源") { chapters(5) })
        val r = repo()
        r.importFromSource(skipSource, SourceManga("cp1", "保护书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val result = ChapterRefresh.run(r, "test") { adapter(skipSource, caps, "受保护源") { calls.incrementAndGet(); chapters(5) } }
        assertEquals(0, calls.get())
        assertEquals(1, result.skipped)
        assertEquals(0, result.failed)
        assertTrue(result.message.contains("受保护源"))
    }

    @Test
    fun `default refresh updates other sources while skipping protected plugin source`() = runBlocking {
        val caps = SourceCapabilities(refresh = SourceRefreshPolicy(skipBatchChapterRefresh = true))
        SourceRegistry.registerDynamic(adapter(skipSource, caps, "受保护源") { chapters(5) })
        val r = repo()
        r.importFromSource(skipSource, SourceManga("cp1", "保护书"), chapters(2))
        val komgaId = r.importFromSource(SourceId.KOMGA, SourceManga("kg1", "其他书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 2 } }
        ChapterRefresh.clear(r, komgaId)
        val called = mutableListOf<SourceId>()
        val result = ChapterRefresh.run(r, "test") { sourceId ->
            object : SourceAdapter {
                override val id = sourceId
                override val capabilities = SourceCapabilities.defaultFor(id)
                override val displayName = "t"
                override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
                override suspend fun refreshChapters(mangaId: String): List<SourceChapter> {
                    called += sourceId
                    return chapters(4)
                }
                override suspend fun pages(chapterId: String) = emptyList<PageImage>()
            }
        }
        assertEquals(listOf(SourceId.KOMGA), called)
        assertEquals(1, result.skipped)
        assertEquals(1, result.updated)
        assertEquals(4, r.chapterCountOf(komgaId))
        assertTrue(result.message.contains("已跳过 1 部受保护源"))
    }

    private class CountingSqlDriver(
        private val delegate: SqlDriver,
    ) : SqlDriver by delegate {
        val executedSqls = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile
        var recordOnlyThread: Thread? = null

        override fun <R> executeQuery(
            identifier: Int?,
            sql: String,
            mapper: (SqlCursor) -> QueryResult<R>,
            parameters: Int,
            binders: (SqlPreparedStatement.() -> Unit)?,
        ): QueryResult<R> {
            val target = recordOnlyThread
            if (target == null || Thread.currentThread() == target) {
                executedSqls += sql
            }
            return delegate.executeQuery(identifier, sql, mapper, parameters, binders)
        }
    }

    @Test
    fun `recompute uses single batch chapter count query instead of N per-book queries`() = runBlocking {
        val baseDriver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        try {
            GamangaDatabase.Schema.create(baseDriver)
            val countingDriver = CountingSqlDriver(baseDriver)
            val countingDb = GamangaDatabase(countingDriver)
            val r = LibraryRepository(countingDb)

            val mangaIds = (1..15).map { i ->
                r.importFromSource(SourceId.KOMGA, SourceManga("kg-$i", "书$i"), chapters(2))
            }
            withTimeout(2_000) { r.shelfItems.first { it.size == 15 } }
            mangaIds.forEach { ChapterRefresh.clear(r, it) }
            // 给前 5 本新增章节，验证绿点批量重算结果准确
            mangaIds.take(5).forEach { id -> r.syncChapters(id, chapters(5)) }

            countingDriver.recordOnlyThread = Thread.currentThread()
            countingDriver.executedSqls.clear()
            try {
                ChapterRefresh.recompute(r)
            } finally {
                countingDriver.recordOnlyThread = null
            }

            val perBookCountQueries = countingDriver.executedSqls.count { sql ->
                sql.contains("SELECT COUNT(*) FROM chapter WHERE mangaId = ?", ignoreCase = true)
            }
            val batchShelfQueries = countingDriver.executedSqls.count { sql ->
                sql.contains("FROM manga m", ignoreCase = true) && sql.contains("chapterCount", ignoreCase = true)
            }
            assertEquals(0, perBookCountQueries, "绿点重算不得逐书调用 SELECT COUNT(*) FROM chapter WHERE mangaId = ?")
            assertEquals(1, batchShelfQueries, "绿点重算应仅执行 1 次书架批量章节计数快照查询")
            assertEquals(5, ChapterRefresh.pending.value.size)
            mangaIds.take(5).forEach { id ->
                assertEquals(3, ChapterRefresh.pending.value[id])
            }
        } finally {
            baseDriver.close()
        }
    }

    @Test
    fun `repeated refresh with identical chapters does not duplicate update feed while preserving green dot`() = runBlocking {
        val r = repo()
        val id = r.importFromSource(SourceId.KOMGA, SourceManga("kg-feed", "连载书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        ChapterRefresh.clear(r, id)

        val zone = ZoneId.systemDefault()
        var nowMs = LocalDate.of(2026, 6, 1).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        ChapterRefresh.nowMillisForTest = { nowMs }

        // 首次刷新发现 +2 话
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(4) } }.updated)
        assertEquals(2, ChapterRefresh.pending.value[id], "未打开详情前绿点应保持 +2")
        assertEquals(1, r.updateFeed.value.size)
        assertEquals(2, r.updateFeed.value.single().addedCount)
        assertEquals(4, r.updateFeed.value.single().totalChapters)

        // 未打开详情连续刷新相同目录：更新流不得重复累加，绿点保持 +2
        nowMs += 30 * 60_000L
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(4) } }.updated)
        assertEquals(2, ChapterRefresh.pending.value[id], "重复刷新相同目录时绿点未读数必须保留")
        assertEquals(1, r.updateFeed.value.size)
        assertEquals(2, r.updateFeed.value.single().addedCount, "相同目录连续刷新不能重复累加更新流")

        // 真正再多 1 话：更新流只增 1（累计 3），绿点变为 3
        nowMs += 30 * 60_000L
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(5) } }.updated)
        assertEquals(3, ChapterRefresh.pending.value[id])
        assertEquals(1, r.updateFeed.value.size)
        assertEquals(3, r.updateFeed.value.single().addedCount, "真正多 1 话时更新流只应增量 +1")
        assertEquals(5, r.updateFeed.value.single().totalChapters)
        assertEquals("第5话", r.updateFeed.value.single().latestChapterName)
    }

    @Test
    fun `cross midnight refresh avoids spurious next day bucket and records only new increment`() = runBlocking {
        val r = repo()
        val id = r.importFromSource(SourceId.KOMGA, SourceManga("kg-midnight", "跨午夜书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        ChapterRefresh.clear(r, id)

        val zone = ZoneId.systemDefault()
        val day1Late = LocalDate.of(2026, 6, 1).atTime(23, 50).atZone(zone).toInstant().toEpochMilli()
        val day2Early = LocalDate.of(2026, 6, 2).atTime(0, 10).atZone(zone).toInstant().toEpochMilli()
        val day2Later = LocalDate.of(2026, 6, 2).atTime(0, 25).atZone(zone).toInstant().toEpochMilli()

        var nowMs = day1Late
        ChapterRefresh.nowMillisForTest = { nowMs }
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(4) } }.updated)
        assertEquals(1, r.updateFeed.value.size)
        assertEquals(2, r.updateFeed.value.single().addedCount)

        // 跨午夜后刷新相同目录：不得生成次日重复组，且保留绿点
        nowMs = day2Early
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(4) } }.updated)
        assertEquals(1, r.updateFeed.value.size, "跨午夜刷新相同目录不得生成新的一天记录")
        assertEquals(2, r.updateFeed.value.single().addedCount)
        assertEquals(2, ChapterRefresh.pending.value[id])

        // 跨午夜后真正新增 1 话：次日组只记 +1，前一日保持 +2，绿点为 +3
        nowMs = day2Later
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(5) } }.updated)
        assertEquals(2, r.updateFeed.value.size)
        assertEquals(1, r.updateFeed.value[0].addedCount)
        assertEquals(5, r.updateFeed.value[0].totalChapters)
        assertEquals(2, r.updateFeed.value[1].addedCount)
        assertEquals(4, r.updateFeed.value[1].totalChapters)
        assertEquals(3, ChapterRefresh.pending.value[id])
    }

    @Test
    fun `failed refresh preserves feed baseline and mergeUpdateFeed caps same day duplicate total`() = runBlocking {
        val r = repo()
        val id = r.importFromSource(SourceId.KOMGA, SourceManga("kg-fail", "回退书"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }
        ChapterRefresh.clear(r, id)

        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(4) } }.updated)
        assertEquals(2, r.updateFeed.value.single().addedCount)
        assertEquals(2, ChapterRefresh.pending.value[id])

        // 网络异常与不完整导航失败都不应破坏既有更新流与已上报基线
        val errRes = ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { error("offline") } }
        assertEquals(1, errRes.failed)
        assertEquals(2, r.updateFeed.value.single().addedCount)
        assertEquals(2, ChapterRefresh.pending.value[id])

        val navRes = ChapterRefresh.run(r, "test", skipSources = emptySet()) {
            adapter { listOf(SourceChapter("nav", "入口", 0, navigationOnly = true)) }
        }
        assertEquals(1, navRes.failed)
        assertEquals(2, r.updateFeed.value.single().addedCount)
        assertEquals(2, ChapterRefresh.pending.value[id])

        // 恢复后刷新相同目录不重复累加，再增 1 话只加 1
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(4) } }.updated)
        assertEquals(2, r.updateFeed.value.single().addedCount)
        assertEquals(1, ChapterRefresh.run(r, "test", skipSources = emptySet()) { adapter { chapters(5) } }.updated)
        assertEquals(3, r.updateFeed.value.single().addedCount)
        assertEquals(3, ChapterRefresh.pending.value[id])

        // 纯函数与 mergeUpdateFeed 兜底防重
        assertEquals(4, feedBaselineBeforeRefresh(reported = 4, seenBaseline = 2))
        assertEquals(5, feedBaselineBeforeRefresh(reported = 4, seenBaseline = 5))
        assertEquals(2, feedBaselineBeforeRefresh(reported = null, seenBaseline = 2))

        val zone = ZoneId.of("Asia/Shanghai")
        val t1 = LocalDate.of(2026, 6, 1).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val t2 = LocalDate.of(2026, 6, 1).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val first = UpdateFeedEntry(id, "回退书", SourceId.KOMGA, "kg-fail", addedCount = 2, latestChapterName = "第4话", totalChapters = 4, detectedAt = t1)
        val duplicate = UpdateFeedEntry(id, "回退书", SourceId.KOMGA, "kg-fail", addedCount = 2, latestChapterName = "第4话", totalChapters = 4, detectedAt = t2)
        val merged = mergeUpdateFeed(listOf(first), listOf(duplicate), zoneId = zone)
        assertEquals(1, merged.size)
        assertEquals(2, merged.single().addedCount)
    }

    @Test
    fun `local only shelf reports no remote targets instead of empty shelf or protected source`() = runBlocking {
        val r = repo()
        r.importFromSource(SourceId.LOCAL, SourceManga("local-1", "本地漫画"), chapters(3))
        withTimeout(2_000) { r.shelfItems.first { it.size == 1 } }

        val pureLocalRes = ChapterRefresh.run(
            repository = r,
            reason = "纯本地模式局域网书架刷新",
            onlySources = SourceId.SELF_HOSTED_IDS.toSet(),
        )
        assertTrue(pureLocalRes.noRemoteTargets)
        assertEquals("当前书架暂无可刷新的在线或自建漫画", pureLocalRes.message)

        val normalRes = ChapterRefresh.run(r, "书架手动刷新")
        assertTrue(normalRes.noRemoteTargets)
        assertEquals("当前书架暂无可刷新的在线或自建漫画", normalRes.message)
    }

    @Test
    fun `mixed shelf does not count local comics as skipped protected sources`() = runBlocking {
        val r = repo()
        r.importFromSource(SourceId.LOCAL, SourceManga("local-1", "本地漫画"), chapters(3))
        val komgaId = r.importFromSource(SourceId.KOMGA, SourceManga("kg-1", "自建漫画"), chapters(2))
        withTimeout(2_000) { r.shelfItems.first { it.size == 2 } }
        ChapterRefresh.clear(r, komgaId)

        val res = ChapterRefresh.run(r, "书架手动刷新") { adapter(SourceId.KOMGA) { chapters(3) } }
        assertEquals(0, res.skipped)
        assertEquals(1, res.updated)
        assertEquals("有 1 部漫画更新了章节", res.message)
    }
}
