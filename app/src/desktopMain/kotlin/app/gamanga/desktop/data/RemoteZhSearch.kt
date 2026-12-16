package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.RemoteBrowsePage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceManga
import java.util.concurrent.ConcurrentHashMap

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
) {
    private data class CacheKey(val source: SourceType, val libraryId: String?)

    private val cache = ConcurrentHashMap<CacheKey, List<SourceManga>>()

    fun peek(source: SourceType, libraryId: String?): List<SourceManga>? =
        cache[CacheKey(source, libraryId?.trim()?.takeIf { it.isNotEmpty() })]

    fun invalidate(source: SourceType? = null, libraryId: String? = null) {
        if (source == null) {
            cache.clear()
            return
        }
        if (libraryId == null) {
            cache.keys.removeIf { it.source == source }
        } else {
            cache.remove(CacheKey(source, libraryId.trim().takeIf { it.isNotEmpty() }))
        }
    }

    suspend fun getOrFetchCatalog(
        source: SourceType,
        libraryId: String?,
        adapter: SourceAdapter,
    ): List<SourceManga> {
        val normLib = libraryId?.trim()?.takeIf { it.isNotEmpty() }
        val key = CacheKey(source, normLib)
        cache[key]?.let { return it }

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
        val snapshot = collected.toList()
        cache[key] = snapshot
        return snapshot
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
        val normLib = libraryId?.trim()?.takeIf { it.isNotEmpty() }
        if (kw.isEmpty() || page > 0) {
            val res = adapter.browseLibrary(
                libraryId = normLib,
                keyword = kw,
                page = page,
                pageSize = pageSize,
            )
            if (kw.isEmpty() && page == 0 && !res.hasMore && res.items.isNotEmpty()) {
                cache[CacheKey(source, normLib)] = res.items.distinctBy { it.sourceId }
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

        val catalog = runCatching { getOrFetchCatalog(source, normLib, adapter) }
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
        return RemoteBrowsePage(
            items = merged,
            hasMore = serverPage.hasMore,
            totalCount = maxOf(serverPage.totalCount ?: 0, merged.size),
        )
    }
}
