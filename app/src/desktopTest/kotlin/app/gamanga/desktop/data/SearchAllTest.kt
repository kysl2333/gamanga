package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceBrowserPolicy
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceRestrictedException
import app.gamanga.desktop.source.SourceRestriction
import app.gamanga.desktop.source.SourceRestrictionKind
import app.gamanga.desktop.source.SourceSearchPolicy
import app.gamanga.desktop.source.PageImage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 多源并发搜索。
 *
 * 锁定的行为：每个源先发 Loading 再发结果；**一个源失败不影响其它源**；
 * 关键词为空时不发任何东西（UI 不用处理空搜索）。
 */
class SearchAllTest {

    private val srcA = SourceId.plugin("alpha")
    private val srcB = SourceId.plugin("beta")
    private val srcC = SourceId.plugin("gamma")
    private val cappedSrc = SourceId.plugin("capped")

    @AfterTest
    fun tearDown() {
        SourceRegistry.clearDynamicForTest()
    }

    private fun fake(
        id: SourceId,
        items: List<SourceManga> = emptyList(),
        error: String? = null,
        caps: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE,
    ): SourceAdapter = object : SourceAdapter {
        override val id = id
        override val capabilities = caps
        override val displayName = id.raw
        override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
            if (error != null) throw IllegalStateException(error)
            return items
        }
        override suspend fun detail(mangaId: String): SourceManga? = null
        override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
        override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
    }

    @Test
    fun `each source emits loading then result`() = runTest {
        val g = SourceManga("1", "灌篮高手")
        val adapters = mapOf(
            srcA to fake(srcA, listOf(g)),
            srcB to fake(srcB, listOf(g, g)),
        )
        val events = SearchAll.search("灌篮", listOf(srcA, srcB)) {
            adapters[it]
        }.toList()

        // 每个源一条 Loading + 一条结果
        assertEquals(4, events.size, "两个源应各发 Loading 与结果：$events")
        events.filter { it.second is SourceSearchState.Loading }.let {
            assertEquals(setOf(srcA, srcB), it.map { e -> e.first }.toSet())
        }
        val ok = events.mapNotNull { (t, s) -> (s as? SourceSearchState.Success)?.let { t to it.items.size } }.toMap()
        assertEquals(1, ok[srcA])
        assertEquals(2, ok[srcB])
    }

    @Test
    fun `one source failing does not kill the others`() = runTest {
        val adapters = mapOf(
            srcA to fake(srcA, listOf(SourceManga("1", "A"))),
            srcC to fake(srcC, error = "HTTP 404"),
        )
        val events = SearchAll.search("x", listOf(srcA, srcC)) { adapters[it] }.toList()
        val success = events.mapNotNull { it.second as? SourceSearchState.Success }
        val failed = events.mapNotNull { it.second as? SourceSearchState.Failed }
        assertEquals(1, success.size, "好源要照常出结果")
        assertEquals(1, failed.size)
        assertTrue(failed.first().message.contains("404"))
    }

    @Test
    fun `cancelled slow search never emits after newer search succeeds`() = runTest {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val adapter = object : SourceAdapter by fake(srcB) {
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
                if (keyword == "旧词") {
                    started.complete(Unit)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { release.await() }
                }
                return listOf(SourceManga(keyword, keyword))
            }

            override suspend fun searchPage(
                keyword: String,
                page: Int,
                pageSize: Int,
                options: List<List<String>>,
                nextCursor: String?,
            ): app.gamanga.desktop.source.SourceSearchPage =
                app.gamanga.desktop.source.SourceSearchPage(items = search(keyword, page, pageSize))
        }
        val events = mutableListOf<SourceSearchState>()
        val old = launch { SearchAll.search("旧词", listOf(srcB)) { adapter }.collect { events += it.second } }
        started.await()
        old.cancel()
        SearchAll.search("新词", listOf(srcB)) { adapter }.collect { events += it.second }
        release.complete(Unit)
        old.join()
        assertEquals(listOf("新词"), events.filterIsInstance<SourceSearchState.Success>().flatMap { it.items }.map { it.title })
        assertTrue(events.none { it is SourceSearchState.Failed })
    }

    @Test
    fun `fallback cancellation stops immediately instead of trying another keyword`() = runTest {
        val words = mutableListOf<String>()
        val adapter = object : SourceAdapter by fake(srcB) {
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
                words += keyword
                if (words.size == 2) throw CancellationException("cancel fallback")
                return emptyList()
            }

            override suspend fun searchPage(
                keyword: String,
                page: Int,
                pageSize: Int,
                options: List<List<String>>,
                nextCursor: String?,
            ): app.gamanga.desktop.source.SourceSearchPage =
                app.gamanga.desktop.source.SourceSearchPage(items = search(keyword, page, pageSize))
        }
        assertFailsWith<CancellationException> {
            SearchAll.searchWithFallback(adapter, "很长的主要标题『副标题』！")
        }
        assertEquals(2, words.size, "取消后不能继续发第三个搜索")
    }

    @Test
    fun `source with maxFallbackRetries caps at one fallback keyword`() = runTest {
        val words = mutableListOf<String>()
        val caps = SourceCapabilities(search = SourceSearchPolicy(maxFallbackRetries = 1))
        val adapter = object : SourceAdapter by fake(cappedSrc, caps = caps) {
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
                words += keyword
                return emptyList()
            }

            override suspend fun searchPage(
                keyword: String,
                page: Int,
                pageSize: Int,
                options: List<List<String>>,
                nextCursor: String?,
            ): app.gamanga.desktop.source.SourceSearchPage =
                app.gamanga.desktop.source.SourceSearchPage(items = search(keyword, page, pageSize))
        }
        SourceRegistry.registerDynamic(adapter)
        SearchAll.searchWithFallback(adapter, "很长的主要标题『副标题』第二季！")
        assertEquals(2, words.size, "声明 maxFallbackRetries=1 的源最多只允许 1 次主搜 + 1 次降级，实际=$words")
    }

    @Test
    fun `fallback stops immediately on SourceRestrictedException`() = runTest {
        val words = mutableListOf<String>()
        val adapter = object : SourceAdapter by fake(cappedSrc) {
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
                words += keyword
                throw SourceRestrictedException(
                    SourceRestriction(
                        cappedSrc,
                        SourceRestrictionKind.SHORT,
                        60_000L,
                    ),
                    "目标源已暂停自动请求",
                )
            }

            override suspend fun searchPage(
                keyword: String,
                page: Int,
                pageSize: Int,
                options: List<List<String>>,
                nextCursor: String?,
            ): app.gamanga.desktop.source.SourceSearchPage =
                app.gamanga.desktop.source.SourceSearchPage(items = search(keyword, page, pageSize))
        }
        assertFailsWith<SourceRestrictedException> {
            SearchAll.searchWithFallback(adapter, "很长的主要标题『副标题』！")
        }
        assertEquals(1, words.size, "命中 SourceRestrictedException 后不得继续降级搜索")
    }

    @Test
    fun `blank keyword emits nothing`() = runTest {
        val events = SearchAll.search("   ", listOf(srcA)) {
            fake(srcA, listOf(SourceManga("1", "A")))
        }.toList()
        assertTrue(events.isEmpty(), "空关键词不该发事件：$events")
    }

    @Test
    fun `requiresBrowser source is skipped immediately when browser runtime is not installed`() = runTest {
        var searchCalls = 0
        val browserCaps = SourceCapabilities(
            browser = SourceBrowserPolicy(requiresBrowser = true, allowedDomains = setOf("example.com")),
        )
        val browserAdapter = object : SourceAdapter by fake(srcA, caps = browserCaps) {
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
                searchCalls++
                return listOf(SourceManga("1", "不应被调用"))
            }
        }
        val httpAdapter = fake(srcB, listOf(SourceManga("2", "正常源")))
        val adapters = mapOf(srcA to browserAdapter, srcB to httpAdapter)

        val events = SearchAll.search(
            keyword = "测试",
            types = listOf(srcA, srcB),
            browserRuntimeInstalled = { false },
        ) { adapters[it] }.toList()

        assertEquals(0, searchCalls, "未安装 JCEF 时不应调用 requiresBrowser 源的 search()")
        val failed = events.firstOrNull { it.first == srcA }?.second as? SourceSearchState.Failed
        assertTrue(failed != null && failed.message.contains("JCEF"), "应立即返回缺失 JCEF 提示：$events")
        assertTrue(events.none { it.first == srcA && it.second is SourceSearchState.Loading })
        val ok = events.firstOrNull { it.first == srcB && it.second is SourceSearchState.Success }?.second as? SourceSearchState.Success
        assertEquals(1, ok?.items?.size, "普通 HTTP 源不受影响")
    }
}
