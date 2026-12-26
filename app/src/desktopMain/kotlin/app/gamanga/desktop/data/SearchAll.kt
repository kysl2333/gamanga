package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.source.SearchRequestTag
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceRestrictedException
import app.gamanga.desktop.source.SourceSearchPage
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit

/** 单个源的一次搜索结果。 */
sealed interface SourceSearchState {
    /** 还在搜（部分慢速/浏览器探针源耗时较长，UI 需先给个转圈）。 */
    data object Loading : SourceSearchState

    data class Success(
        val items: List<SourceManga>,
        val elapsedMs: Long,
        val hasMore: Boolean = false,
        val nextCursor: String? = null,
        val page: Int = 0,
        val loadingMore: Boolean = false,
    ) : SourceSearchState

    data class Failed(val message: String, val elapsedMs: Long) : SourceSearchState
}

/**
 * 多源并发搜索。
 *
 * 「各源独立一起搜，再点对应源看结果」——所以这里**不合并结果**，
 * 而是按源逐个发射状态，UI 按源分 tab 展示。
 *
 * 设计要点：
 * - **先到先显示**：每个源独立协程，谁先回来先发谁。慢速源耗时较长，
 *   等全部回来再渲染会让用户以为卡死。
 * - **每源独立失败**：一个源挂了不影响其它源的结果（`runCatching` 逐源包裹）。
 * - 先发 [SourceSearchState.Loading] 再发结果，UI 不用自己猜「还没开始还是已经失败」。
 *
 * [adapterOf] 可注入，测试时用假适配器，不联网。
 */
object SearchAll {

    private const val MAX_CONCURRENT_SEARCH_SOURCES = 8

    fun search(
        keyword: String,
        types: List<SourceId> = Sources.all().map { it.id },
        browserRuntimeInstalled: () -> Boolean = { CefRuntime.isRuntimeInstalled() },
        optionsBySource: Map<SourceId, List<List<String>>> = emptyMap(),
        adapterOf: (SourceId) -> SourceAdapter? = { Sources.of(it) },
    ): Flow<Pair<SourceId, SourceSearchState>> = channelFlow {
        val kw = keyword.trim()
        if (kw.isEmpty()) return@channelFlow
        val searchSem = kotlinx.coroutines.sync.Semaphore(MAX_CONCURRENT_SEARCH_SOURCES)
        types.forEachIndexed { idx, type ->
            launch(Dispatchers.IO + SearchRequestTag) {
                val adapter = adapterOf(type)
                val requiresBrowser = adapter?.capabilities?.browser?.requiresBrowser
                    ?: SourceRegistry.capabilitiesOf(type).browser.requiresBrowser
                if (requiresBrowser && !browserRuntimeInstalled()) {
                    send(
                        type to SourceSearchState.Failed(
                            message = "未安装内嵌浏览器内核（JCEF），已跳过搜索；请前往「设置 → AI 与扩展 → 内嵌浏览器内核」下载",
                            elapsedMs = 0L,
                        ),
                    )
                    return@launch
                }
                send(type to SourceSearchState.Loading)
                // 开启安全护栏时仅做极轻量 25ms 错峰，避免多站点在同一毫秒扎堆握手本地代理/DNS；
                // 关闭护栏时受并发信号量限制，防止 40+ 源瞬时齐发打满低配主机线程与 CPU。
                if (RateLimiterRegistry.enabled && idx > 0) {
                    delay((idx % MAX_CONCURRENT_SEARCH_SOURCES) * 25L)
                }
                val started = System.currentTimeMillis()
                val options = optionsBySource[type].orEmpty()
                val state = searchSem.withPermit {
                    runCatching {
                        adapter?.let { searchPageWithFallback(it, kw, options) } ?: SourceSearchPage(emptyList())
                    }.fold(
                        onSuccess = { pageRes ->
                            SourceSearchState.Success(
                                items = pageRes.items,
                                elapsedMs = System.currentTimeMillis() - started,
                                hasMore = pageRes.hasMore,
                                nextCursor = pageRes.nextCursor,
                                page = 0,
                            )
                        },
                        onFailure = { e ->
                            if (e is CancellationException) throw e
                            SourceSearchState.Failed(
                                e.message?.take(120) ?: e::class.simpleName ?: "未知错误",
                                System.currentTimeMillis() - started,
                            )
                        },
                    )
                }
                send(type to state)
            }
        }
    }

    /** 使用指定筛选选项重搜单个源。 */
    suspend fun searchOne(
        adapter: SourceAdapter,
        keyword: String,
        options: List<List<String>> = emptyList(),
    ): SourceSearchState {
        val kw = keyword.trim()
        if (kw.isEmpty()) return SourceSearchState.Success(emptyList(), 0L)
        val started = System.currentTimeMillis()
        return runCatching {
            searchPageWithFallback(adapter, kw, options)
        }.fold(
            onSuccess = { pageRes ->
                SourceSearchState.Success(
                    items = pageRes.items,
                    elapsedMs = System.currentTimeMillis() - started,
                    hasMore = pageRes.hasMore,
                    nextCursor = pageRes.nextCursor,
                    page = 0,
                )
            },
            onFailure = { e ->
                if (e is CancellationException) throw e
                SourceSearchState.Failed(
                    e.message?.take(120) ?: e::class.simpleName ?: "未知错误",
                    System.currentTimeMillis() - started,
                )
            },
        )
    }

    /** 加载单源的下一页搜索结果（支持游标 `nextCursor` 或页码递增）。 */
    suspend fun loadNextPage(
        adapter: SourceAdapter,
        keyword: String,
        current: SourceSearchState.Success,
        options: List<List<String>> = emptyList(),
    ): SourceSearchState.Success {
        val kw = keyword.trim()
        if (kw.isEmpty() || !current.hasMore) return current.copy(loadingMore = false)
        val nextPageIndex = current.page + 1
        val pageRes = adapter.searchPage(
            keyword = kw,
            page = nextPageIndex,
            options = options,
            nextCursor = current.nextCursor,
        )
        val existingIds = current.items.mapTo(HashSet(current.items.size)) { it.sourceId }
        val appended = pageRes.items.filter { it.sourceId !in existingIds }
        val canContinue = pageRes.hasMore && (appended.isNotEmpty() || pageRes.nextCursor != current.nextCursor)
        return current.copy(
            items = current.items + appended,
            hasMore = canContinue,
            nextCursor = pageRes.nextCursor,
            page = nextPageIndex,
            loadingMore = false,
        )
    }

    internal suspend fun searchPageWithFallback(
        adapter: SourceAdapter,
        keyword: String,
        options: List<List<String>> = emptyList(),
    ): SourceSearchPage {
        currentCoroutineContext().ensureActive()
        val first = adapter.searchPage(keyword, page = 0, options = options)
        currentCoroutineContext().ensureActive()
        if (first.items.isNotEmpty()) return first
        if (!SearchKeywords.needsFallback(keyword)) return first
        val maxRetries = SourceRegistry.capabilitiesOf(adapter.id).search.maxFallbackRetries
        val fallbacks = if (maxRetries != null) {
            SearchKeywords.fallbacks(keyword).take(maxRetries.coerceAtLeast(0))
        } else {
            SearchKeywords.fallbacks(keyword)
        }
        for (alt in fallbacks) {
            currentCoroutineContext().ensureActive()
            val hit = try {
                adapter.searchPage(alt, page = 0, options = options)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SourceRestrictedException) {
                throw e
            } catch (_: Exception) {
                SourceSearchPage(emptyList())
            }
            currentCoroutineContext().ensureActive()
            if (hit.items.isNotEmpty()) {
                AppLog.i(
                    "Search",
                    "${adapter.displayName} 原词 0 条，退让「$alt」命中 ${hit.items.size} 条",
                )
                return hit
            }
        }
        return first
    }

    internal suspend fun searchWithFallback(adapter: SourceAdapter, keyword: String): List<SourceManga> =
        searchPageWithFallback(adapter, keyword).items
}
