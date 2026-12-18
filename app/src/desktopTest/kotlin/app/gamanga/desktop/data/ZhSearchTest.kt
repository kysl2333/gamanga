package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.RemoteBrowsePage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 书架搜索的匹配规则（简繁归一化 + 拼音首字母）。
 *
 * - 「自动简体繁体相互转换，只命中一个字也能搜到」
 * - 「还要首拼音查找，比如 g 就能找到鬼灭之刃，zbwzq 就能找到装备我最强」
 */
class ZhSearchTest {

    @Test
    fun `简体搜繁体书名`() {
        // 库里同时有简体和繁体条目（用户真实书架里就有「旋风管家」和「旋風管家」）
        assertTrue(ZhSearch.matches("旋風管家", "旋风"), "简体输入应命中繁体书名")
        assertTrue(ZhSearch.matches("旋风管家", "旋風"), "繁体输入应命中简体书名")
    }

    @Test
    fun `单字也能命中`() {
        assertTrue(ZhSearch.matches("鬼灭之刃", "灭"))
        assertTrue(ZhSearch.matches("装备我最强", "装"))
    }

    @Test
    fun `拼音首字母命中`() {
        // 用户举的两个例子
        assertTrue(ZhSearch.matches("鬼灭之刃", "g"), "g 应命中鬼灭之刃")
        assertTrue(ZhSearch.matches("鬼灭之刃", "gmz"), "gmz 应命中鬼灭之刃")
        assertTrue(ZhSearch.matches("装备我最强", "zbwzq"), "zbwzq 应命中装备我最强")
        // 首字母串的中间段也算命中（contains 语义）
        assertTrue(ZhSearch.matches("装备我最强", "bwz"))
    }

    @Test
    fun `拼音不该误命中`() {
        assertFalse(ZhSearch.matches("鬼灭之刃", "xyz"))
        assertFalse(ZhSearch.matches("装备我最强", "gmzr"))
    }

    @Test
    fun `空格分词按全部命中`() {
        assertTrue(ZhSearch.matches("鬼灭之刃 第1卷", "鬼灭 卷"))
        assertFalse(ZhSearch.matches("鬼灭之刃", "鬼灭 火影"))
    }

    @Test
    fun `简体字不该被错转（字典错位回归）`() {
        // 事故：ts-characters 里混进 293 个非 BMP 生僻字，
        // 「每 2 char 一对」的等距解析整体错位，把「装」映射成「裡」，
        // 导致搜「装备」永远搜不到。这条用例锁死「简体字必须原样保留」。
        assertEquals("装备我最强", ZhSearch.normalize("装备我最强"))
        assertEquals("鬼灭之刃", ZhSearch.normalize("鬼灭之刃"))
        assertEquals("旋风管家", ZhSearch.normalize("旋风管家"))
        // 繁体仍然要能转
        assertEquals("旋风管家", ZhSearch.normalize("旋風管家"))
    }

    @Test
    fun `首字母串生成`() {
        // 数字保留、标点跳过
        assertTrue(ZhSearch.initialsOf("鬼灭之刃 第1卷").startsWith("gmzr"))
    }

    @Test
    fun `多音字首字母与中英数字混排匹配`() {
        assertTrue(ZhSearch.matches("银行", "yh"))
        assertTrue(ZhSearch.matches("银行", "yx"))
        assertTrue(ZhSearch.matches("重生之都市修仙", "cszdsxx"))
        assertTrue(ZhSearch.matches("重生之都市修仙", "zszdsxx"))
        assertTrue(ZhSearch.matches("第1话", "d1h"))
        assertTrue(ZhSearch.matches("Re:从零开始的异世界生活", "reclk"))
        assertTrue(ZhSearch.matches("Fate/Zero", "fz"))
    }

    @Test
    fun `标题与作者联合多词AND匹配`() {
        assertTrue(ZhSearch.matches("鬼灭之刃", "吾峠呼世晴", "gmzr wqh"))
        assertTrue(ZhSearch.matches("鬼灭之刃", "吾峠呼世晴", "鬼灭 吾峠"))
        assertFalse(ZhSearch.matches("鬼灭之刃", "吾峠呼世晴", "鬼灭 尾田"))
        assertTrue(ZhSearch.matches("鬼灭之刃", null, "gmz"))
        assertTrue(ZhSearch.matches("迷宫饭", "mgf"))
    }

    @Test
    fun `局域网书库服务端无拼音命中时自动回退拼音首字母检索`() = runBlocking {
        val fakeKomga = object : SourceAdapter {
            override val type = SourceType.KOMGA
            override val displayName = "Komga"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun browseLibrary(
                libraryId: String?,
                keyword: String,
                page: Int,
                pageSize: Int,
            ): RemoteBrowsePage {
                val all = listOf(
                    SourceManga("s1", "迷宫饭", null, author = "九井谅子"),
                    SourceManga("s2", "葬送的芙莉莲", null, author = "山田钟人"),
                )
                return if (keyword.isBlank()) {
                    RemoteBrowsePage(items = all, hasMore = false, totalCount = all.size)
                } else {
                    RemoteBrowsePage(
                        items = all.filter { it.title.contains(keyword, ignoreCase = true) },
                        hasMore = false,
                        totalCount = 0,
                    )
                }
            }
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }

        val cache = RemoteZhCatalogCache()
        val page = cache.browseWithZhFallback(
            source = SourceType.KOMGA,
            adapter = fakeKomga,
            libraryId = null,
            keyword = "mgf",
            page = 0,
            pageSize = 36,
        )
        assertEquals(listOf("迷宫饭"), page.items.map { it.title })
    }

    @Test
    fun `remote zh cache coalesces concurrent misses and survives single waiter cancellation`() = runBlocking {
        val fetchCount = AtomicInteger(0)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val adapter = object : SourceAdapter {
            override val type = SourceType.KOMGA
            override val displayName = "Komga"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun browseLibrary(
                libraryId: String?,
                keyword: String,
                page: Int,
                pageSize: Int,
            ): RemoteBrowsePage {
                fetchCount.incrementAndGet()
                started.complete(Unit)
                release.await()
                return RemoteBrowsePage(
                    items = listOf(SourceManga("s1", "迷宫饭", null)),
                    hasMore = false,
                    totalCount = 1,
                )
            }
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }

        val cache = RemoteZhCatalogCache()
        val first = async(Dispatchers.Default) { cache.getOrFetchCatalog(SourceType.KOMGA, "lib-1", adapter) }
        started.await()
        val second = async(Dispatchers.Default) { cache.getOrFetchCatalog(SourceType.KOMGA, "lib-1", adapter) }
        kotlinx.coroutines.delay(30L)
        first.cancel()
        release.complete(Unit)

        val result = second.await()
        assertEquals(1, fetchCount.get(), "同键并发冷缓存必须共享单飞拉取")
        assertEquals(listOf("迷宫饭"), result.map { it.title })
        assertEquals(listOf("迷宫饭"), cache.peek(SourceType.KOMGA, "lib-1")?.map { it.title })
    }

    @Test
    fun `remote zh cache cancels shared fetch when last waiter leaves and blocks stale backfill after invalidate`() = runBlocking {
        val cancelled = AtomicBoolean(false)
        val started1 = CompletableDeferred<Unit>()
        val neverComplete = CompletableDeferred<Unit>()
        val cancellingAdapter = object : SourceAdapter {
            override val type = SourceType.KOMGA
            override val displayName = "Komga"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun browseLibrary(
                libraryId: String?,
                keyword: String,
                page: Int,
                pageSize: Int,
            ): RemoteBrowsePage {
                started1.complete(Unit)
                try {
                    neverComplete.await()
                } catch (ce: CancellationException) {
                    cancelled.set(true)
                    throw ce
                }
                return RemoteBrowsePage(emptyList(), false, 0)
            }
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }

        val cache = RemoteZhCatalogCache()
        val loneJob = launch(Dispatchers.Default) {
            cache.getOrFetchCatalog(SourceType.KOMGA, "lib-a", cancellingAdapter)
        }
        started1.await()
        loneJob.cancel()
        loneJob.join()
        kotlinx.coroutines.delay(50L)
        assertTrue(cancelled.get(), "最后一个等待者取消后必须中止共享目录拉取")

        val started2 = CompletableDeferred<Unit>()
        val release2 = CompletableDeferred<Unit>()
        val staleAdapter = object : SourceAdapter {
            override val type = SourceType.KOMGA
            override val displayName = "Komga"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun browseLibrary(
                libraryId: String?,
                keyword: String,
                page: Int,
                pageSize: Int,
            ): RemoteBrowsePage {
                started2.complete(Unit)
                release2.await()
                return RemoteBrowsePage(
                    items = listOf(SourceManga("old-1", "旧目录", null)),
                    hasMore = false,
                    totalCount = 1,
                )
            }
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }

        val staleFetch = async(Dispatchers.Default) {
            cache.getOrFetchCatalog(SourceType.KOMGA, "lib-b", staleAdapter)
        }
        started2.await()
        cache.invalidate(SourceType.KOMGA)
        release2.complete(Unit)
        staleFetch.await()
        assertNull(cache.peek(SourceType.KOMGA, "lib-b"), "清缓存后旧请求完成不得回填缓存")
    }

    @Test
    fun `remote browse generation guard rejects stale pagination across reload and adapter change`() {
        val guard = RemoteBrowseGenerationGuard()
        val firstGen = guard.beginFirstPage(
            source = SourceType.KAVITA,
            libraryId = "1",
            keyword = "龙珠",
            adapterGeneration = 1,
        )
        val nextPageToken = guard.captureForNextPage(
            source = SourceType.KAVITA,
            libraryId = "1",
            keyword = "龙珠",
            adapterGeneration = 1,
        )
        assertNotNull(nextPageToken)
        assertTrue(guard.matches(nextPageToken))

        // 手动刷新同条件首屏 -> 旧续页代际立刻失效
        val reloadedGen = guard.beginFirstPage(
            source = SourceType.KAVITA,
            libraryId = "1",
            keyword = "龙珠",
            adapterGeneration = 1,
        )
        assertFalse(guard.matches(firstGen))
        assertFalse(guard.matches(nextPageToken))
        assertTrue(guard.matches(reloadedGen))

        // 源配置重建（adapterGeneration 递增，源与子库 ID 相同）-> 旧代际失效
        val rebuiltGen = guard.beginFirstPage(
            source = SourceType.KAVITA,
            libraryId = "1",
            keyword = "龙珠",
            adapterGeneration = 2,
        )
        assertFalse(guard.matches(reloadedGen))
        assertTrue(guard.matches(rebuiltGen))
    }

    @Test
    fun `compiled query matches identically across traditional mixed polyphone and multi-word author queries`() {
        val candidates = listOf(
            "鬼灭之刃 第1卷" to "吾峠呼世晴",
            "旋風管家" to "畑健二郎",
            "装备我最强" to null,
            "重生之都市修仙" to "洛书",
            "Re:从零开始的异世界生活" to "长月达平",
            "Fate/Zero" to "虚渊玄",
            "银行" to "测试作者",
        )
        val queries = listOf(
            "",
            "   ",
            "旋风",
            "旋風",
            "gmzr wqh",
            "鬼灭 吾峠",
            "鬼灭 尾田",
            "cszdsxx",
            "zszdsxx",
            "reclk",
            "fz",
            "yh",
            "yx",
            "zbwzq",
            "d1j",
            "xyz",
        )
        for (q in queries) {
            val compiled = ZhSearch.compile(q)
            assertEquals(q.isBlank(), compiled.isEmpty, "isEmpty 应与空白查询一致: '$q'")
            for ((title, author) in candidates) {
                assertEquals(
                    ZhSearch.matches(title, author, q),
                    compiled.matches(title, author),
                    "预编译查询结果应与直接匹配完全等价: query='$q', title='$title', author='$author'",
                )
            }
        }
    }

    @Test
    fun `candidate representation cache reuses entries across queries and enforces bounded LRU eviction`() {
        ZhSearch.clearCandidateCacheForTest()
        val titles = listOf("鬼灭之刃", "装备我最强", "旋風管家", "迷宫饭")
        val q1 = ZhSearch.compile("gmz")
        val q2 = ZhSearch.compile("zbwzq")
        titles.forEach { q1.matches(it, null) }
        val afterFirst = ZhSearch.candidateCacheStatsForTest()
        assertEquals(titles.size.toLong(), afterFirst.misses)
        assertEquals(0L, afterFirst.hits)
        assertEquals(titles.size, afterFirst.size)

        titles.forEach { q2.matches(it, null) }
        val afterSecond = ZhSearch.candidateCacheStatsForTest()
        assertEquals(afterFirst.misses, afterSecond.misses, "重复过滤相同候选不应再次未命中缓存")
        assertTrue(afterSecond.hits >= titles.size.toLong(), "第二次过滤应命中候选表示缓存")

        // 超过缓存上限后应受有界 LRU 约束，不会无限增长
        val cap = afterSecond.capacity
        val probe = ZhSearch.compile("cs")
        for (i in 0 until cap + 128) {
            probe.matches("测试漫画条目_$i", null)
        }
        val afterOverflow = ZhSearch.candidateCacheStatsForTest()
        assertTrue(afterOverflow.size <= cap, "候选缓存大小(${afterOverflow.size})不得超过上限($cap)")
    }
}
