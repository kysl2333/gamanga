package app.gamanga.desktop.data

import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.RemoteBrowsePage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 远端浏览首屏与续页请求绑定的查询代际与源适配器代际令牌。 */
internal data class RemoteBrowseRequestToken(
    val queryGeneration: Long,
    val adapterGeneration: Int,
    val source: SourceType,
    val libraryId: String?,
    val keyword: String,
)

/**
 * 远端书库浏览状态代际守卫。
 *
 * 首屏加载、手动刷新、切换子书库或源配置变更时递增代际；
 * 续页与首屏在提交结果、写入错误或清理 loading 标志前必须核对当前令牌，防止过期批次污染状态。
 */
internal class RemoteBrowseGenerationGuard {
    private var activeQueryGeneration: Long = 0L
    private var activeAdapterGeneration: Int = 0
    private var activeSource: SourceType? = null
    private var activeLibraryId: String? = null
    private var activeKeyword: String = ""

    fun beginFirstPage(
        source: SourceType,
        libraryId: String?,
        keyword: String,
        adapterGeneration: Int,
    ): RemoteBrowseRequestToken {
        activeQueryGeneration += 1L
        activeAdapterGeneration = adapterGeneration
        activeSource = source
        activeLibraryId = libraryId
        activeKeyword = keyword
        return RemoteBrowseRequestToken(
            queryGeneration = activeQueryGeneration,
            adapterGeneration = adapterGeneration,
            source = source,
            libraryId = libraryId,
            keyword = keyword,
        )
    }

    fun captureForNextPage(
        source: SourceType,
        libraryId: String?,
        keyword: String,
        adapterGeneration: Int,
    ): RemoteBrowseRequestToken? {
        if (activeSource != source ||
            activeLibraryId != libraryId ||
            activeKeyword != keyword ||
            activeAdapterGeneration != adapterGeneration
        ) {
            return null
        }
        return RemoteBrowseRequestToken(
            queryGeneration = activeQueryGeneration,
            adapterGeneration = adapterGeneration,
            source = source,
            libraryId = libraryId,
            keyword = keyword,
        )
    }

    fun invalidate(adapterGeneration: Int = activeAdapterGeneration) {
        activeQueryGeneration += 1L
        activeAdapterGeneration = adapterGeneration
        activeSource = null
        activeLibraryId = null
        activeKeyword = ""
    }

    fun matches(token: RemoteBrowseRequestToken): Boolean =
        activeQueryGeneration == token.queryGeneration &&
            activeAdapterGeneration == token.adapterGeneration &&
            activeSource == token.source &&
            activeLibraryId == token.libraryId &&
            activeKeyword == token.keyword
}

/**
 * 局域网自建书库（Komga / Kavita / OPDS）的拼音首字母与简繁联合检索辅助。
 *
 * 远端服务端（如 Komga `/api/v1/series?search=mgf`）仅支持字面全文检索，无法识别
 * 中文拼音首字母或简繁异体。本辅助在首屏服务端命中不足时拉取并缓存当前书库目录，
 * 叠加 [ZhSearch.matches]（含本地元数据覆写）补全命中结果。
 */
internal class RemoteZhCatalogCache(
    private val maxCatalogItems: Int = 500,
    private val catalogPageSize: Int = 100,
    private val fetchScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private data class CacheKey(val source: SourceType, val libraryId: String?)
    private data class CacheEpoch(val global: Long, val source: Long, val key: Long)

    private class InFlightFetch(
        val epoch: CacheEpoch,
        val deferred: CompletableDeferred<List<SourceManga>>,
        var job: Job? = null,
        var waiters: Int = 1,
    )

    private val lock = Any()
    private val cache = HashMap<CacheKey, List<SourceManga>>()
    private val inFlight = HashMap<CacheKey, InFlightFetch>()
    private var globalGeneration: Long = 0L
    private val sourceGenerations = HashMap<SourceType, Long>()
    private val keyGenerations = HashMap<CacheKey, Long>()

    private fun normalizeLibraryId(libraryId: String?): String? =
        libraryId?.trim()?.takeIf { it.isNotEmpty() }

    private fun currentEpochLocked(key: CacheKey): CacheEpoch = CacheEpoch(
        global = globalGeneration,
        source = sourceGenerations[key.source] ?: 0L,
        key = keyGenerations[key] ?: 0L,
    )

    fun peek(source: SourceType, libraryId: String?): List<SourceManga>? = synchronized(lock) {
        cache[CacheKey(source, normalizeLibraryId(libraryId))]
    }

    fun invalidate(source: SourceType? = null, libraryId: String? = null) = synchronized(lock) {
        if (source == null) {
            globalGeneration += 1L
            cache.clear()
            inFlight.clear()
            return@synchronized
        }
        if (libraryId == null) {
            sourceGenerations[source] = (sourceGenerations[source] ?: 0L) + 1L
            cache.keys.removeIf { it.source == source }
            inFlight.keys.removeIf { it.source == source }
        } else {
            val key = CacheKey(source, normalizeLibraryId(libraryId))
            keyGenerations[key] = (keyGenerations[key] ?: 0L) + 1L
            cache.remove(key)
            inFlight.remove(key)
        }
    }

    suspend fun getOrFetchCatalog(
        source: SourceType,
        libraryId: String?,
        adapter: SourceAdapter,
    ): List<SourceManga> {
        val normLib = normalizeLibraryId(libraryId)
        val key = CacheKey(source, normLib)
        var jobToStart: Job? = null
        val entry: InFlightFetch = synchronized(lock) {
            cache[key]?.let { return it }
            val epoch = currentEpochLocked(key)
            val existing = inFlight[key]
            if (existing != null && existing.epoch == epoch && !existing.deferred.isCompleted) {
                existing.waiters += 1
                existing
            } else {
                // CONSTRAINT: 同键冷缓存共享单飞任务并绑定代际；清缓存后旧任务完成不得回填。
                val created = InFlightFetch(
                    epoch = epoch,
                    deferred = CompletableDeferred(),
                    waiters = 1,
                )
                val job = fetchScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val snapshot = fetchCatalogPages(normLib, adapter)
                        synchronized(lock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                            if (currentEpochLocked(key) == epoch) {
                                cache[key] = snapshot
                            }
                        }
                        created.deferred.complete(snapshot)
                    } catch (ce: CancellationException) {
                        synchronized(lock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                        }
                        created.deferred.completeExceptionally(ce)
                        throw ce
                    } catch (t: Throwable) {
                        synchronized(lock) {
                            if (inFlight[key] === created) {
                                inFlight.remove(key)
                            }
                        }
                        created.deferred.completeExceptionally(t)
                    }
                }
                created.job = job
                jobToStart = job
                inFlight[key] = created
                created
            }
        }
        jobToStart?.start()

        return try {
            entry.deferred.await()
        } finally {
            var jobToCancel: Job? = null
            synchronized(lock) {
                entry.waiters -= 1
                if (entry.waiters <= 0 && !entry.deferred.isCompleted) {
                    // CONSTRAINT: 最后一个等待者离开/取消时立即取消共享拉取，避免无主目录下载继续占用网络。
                    if (inFlight[key] === entry) {
                        inFlight.remove(key)
                    }
                    jobToCancel = entry.job
                }
            }
            jobToCancel?.cancel()
        }
    }

    private suspend fun fetchCatalogPages(
        normLib: String?,
        adapter: SourceAdapter,
    ): List<SourceManga> {
        val collected = ArrayList<SourceManga>()
        val seenIds = HashSet<String>()
        var page = 0
        val maxPages = (maxCatalogItems + catalogPageSize - 1) / catalogPageSize
        while (page < maxPages && collected.size < maxCatalogItems) {
            val res = adapter.browseLibrary(
                libraryId = normLib,
                keyword = "",
                page = page,
                pageSize = catalogPageSize,
            )
            if (res.items.isEmpty()) break
            for (item in res.items) {
                if (seenIds.add(item.sourceId)) {
                    collected.add(item)
                    if (collected.size >= maxCatalogItems) break
                }
            }
            if (!res.hasMore) break
            page++
        }
        return collected.toList()
    }

    suspend fun browseWithZhFallback(
        source: SourceType,
        adapter: SourceAdapter,
        libraryId: String?,
        keyword: String,
        page: Int,
        pageSize: Int,
        applyOverride: (SourceType, SourceManga) -> SourceManga = { _, m -> m },
    ): RemoteBrowsePage {
        val kw = keyword.trim()
        val normLib = normalizeLibraryId(libraryId)
        val key = CacheKey(source, normLib)
        if (kw.isEmpty() || page > 0) {
            val epochBefore = synchronized(lock) { currentEpochLocked(key) }
            val res = adapter.browseLibrary(
                libraryId = normLib,
                keyword = kw,
                page = page,
                pageSize = pageSize,
            )
            if (kw.isEmpty() && page == 0 && !res.hasMore && res.items.isNotEmpty()) {
                synchronized(lock) {
                    if (currentEpochLocked(key) == epochBefore) {
                        cache[key] = res.items.distinctBy { it.sourceId }
                    }
                }
            }
            return res
        }

        val serverPage = adapter.browseLibrary(
            libraryId = normLib,
            keyword = kw,
            page = 0,
            pageSize = pageSize,
        )
        if (serverPage.items.size >= pageSize) {
            return serverPage
        }

        val catalog = suspendRunCatching { getOrFetchCatalog(source, normLib, adapter) }
            .getOrDefault(emptyList())
        if (catalog.isEmpty()) return serverPage

        val zhMatches = catalog.filter { raw ->
            val display = applyOverride(source, raw)
            ZhSearch.matches(display.title, display.author, kw)
        }
        if (zhMatches.isEmpty()) return serverPage

        val seen = HashSet<String>(serverPage.items.size + zhMatches.size)
        val merged = ArrayList<SourceManga>(serverPage.items.size + zhMatches.size)
        for (item in serverPage.items) {
            if (seen.add(item.sourceId)) merged.add(item)
        }
        for (item in zhMatches) {
            if (seen.add(item.sourceId)) merged.add(item)
        }
        val mergedTotal = if (!serverPage.hasMore) {
            merged.size
        } else {
            serverPage.totalCount?.let { maxOf(it, merged.size) }
        }
        return RemoteBrowsePage(
            items = merged,
            hasMore = serverPage.hasMore,
            totalCount = mergedTotal,
        )
    }
}
