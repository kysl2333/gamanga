package app.gamanga.desktop.source

import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder

/**
 * Kavita 自建书库适配器（官方 REST API）。
 *
 * 鉴权：默认使用官方 Auth Key 请求头 `x-api-key`；当服务端为旧版返回 HTTP 401 时，
 * 自动调用 `POST /api/Plugin/authenticate` 换取短期 JWT 并在本次实例内复用。
 */
class KavitaSource(
    private val baseUrl: String,
    private val apiKey: String = "",
    private val fetcher: suspend (url: String, headers: Map<String, String>) -> String = { url, headers ->
        Http.getText(url, headers, sourceType = SourceId.KAVITA)
    },
    private val postFetcher: suspend (url: String, body: String, headers: Map<String, String>) -> String = { url, body, headers ->
        Http.postJson(url, body, headers, sourceType = SourceId.KAVITA)
    },
) : SourceAdapter {

    override val id: SourceId = SourceId.KAVITA
    override val capabilities: SourceCapabilities = SourceCapabilities.SELF_HOSTED
    override val displayName: String = "Kavita"
    override val probeKeyword: String = "a"
    override val probeEmptyIsSuspicious: Boolean = false

    private val cleanBase: String = baseUrl.trim().trimEnd('/')
    private val cleanKey: String = apiKey.trim()

    override fun mangaWebUrl(sourceMangaId: String): String? =
        if (cleanBase.isNotBlank()) "$cleanBase/library/0/series/$sourceMangaId" else null

    @Volatile
    private var cachedJwt: String? = null
    private val jwtMutex = Mutex()

    private fun currentHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/json")
        if (cleanKey.isNotEmpty()) put("x-api-key", cleanKey)
        cachedJwt?.let { put("Authorization", "Bearer $it") }
    }

    private suspend fun getWithAuth(url: String): String {
        val usedJwt = cachedJwt
        return try {
            fetcher(url, currentHeaders())
        } catch (e: HttpException) {
            if (e.status == 401 && cleanKey.isNotEmpty()) {
                val token = refreshJwtIfNeeded(usedJwt)
                if (!token.isNullOrBlank()) {
                    return fetcher(url, currentHeaders())
                }
            }
            throw e
        }
    }

    private suspend fun refreshJwtIfNeeded(failedJwt: String?): String? = jwtMutex.withLock {
        val current = cachedJwt
        if (!current.isNullOrBlank() && current != failedJwt) return current
        // CONSTRAINT: 短期 JWT 过期返回 401 时必须清空旧缓存并重新换取一次令牌，避免 cachedJwt != null 导致永久 401 死锁。
        cachedJwt = null
        val fresh = exchangeJwt()?.takeIf { it.isNotBlank() }
        if (fresh != null) cachedJwt = fresh
        fresh
    }

    private suspend fun exchangeJwt(): String? {
        val encKey = URLEncoder.encode(cleanKey, Charsets.UTF_8)
        val url = "$cleanBase/api/Plugin/authenticate?apiKey=$encKey&pluginName=Gamanga"
        val resp = suspendRunCatching { postFetcher(url, "", mapOf("Accept" to "application/json")) }.getOrNull()
            ?: return null
        return runCatching {
            kavitaJson.parseToJsonElement(resp).jsonObject["token"]?.jsonPrimitive?.contentOrNull?.trim()
        }.getOrNull()
    }

    private suspend fun postWithAuth(url: String, body: String): String {
        val usedJwt = cachedJwt
        return try {
            postFetcher(url, body, currentHeaders())
        } catch (e: HttpException) {
            if (e.status == 401 && cleanKey.isNotEmpty()) {
                val token = refreshJwtIfNeeded(usedJwt)
                if (!token.isNullOrBlank()) {
                    return postFetcher(url, body, currentHeaders())
                }
            }
            throw e
        }
    }

    override suspend fun remoteLibraries(): List<RemoteLibrary> {
        val body = getWithAuth("$cleanBase/api/Library/libraries")
        return parseKavitaLibraries(body)
    }

    override suspend fun browseLibrary(
        libraryId: String?,
        keyword: String,
        page: Int,
        pageSize: Int,
    ): RemoteBrowsePage {
        val kw = keyword.trim()
        val lib = libraryId?.trim().orEmpty()
        val safePage = page.coerceAtLeast(0)
        val safeSize = pageSize.coerceIn(1, 100)
        if (kw.isNotEmpty()) {
            if (lib.isEmpty()) {
                val all = parseKavitaSearch(
                    getWithAuth("$cleanBase/api/Search/search?queryString=${URLEncoder.encode(kw, Charsets.UTF_8)}"),
                    cleanBase,
                    cleanKey,
                )
                val slice = all.drop(safePage * safeSize).take(safeSize)
                return RemoteBrowsePage(
                    items = slice,
                    hasMore = (safePage + 1) * safeSize < all.size,
                    totalCount = all.size,
                )
            }
            return browseLibraryScopedKeyword(lib, kw, safePage, safeSize)
        }
        val filterBody = buildKavitaFilterBody(libraryId = lib.takeIf { it.isNotEmpty() })
        val body = postWithAuth(
            "$cleanBase/api/Series/all-v2?PageNumber=${safePage + 1}&PageSize=$safeSize",
            filterBody,
        )
        val entries = parseKavitaAllSeriesEntries(body, cleanBase, cleanKey)
        val items = if (lib.isNotEmpty()) {
            entries.filter { it.libraryId == null || it.libraryId == lib }.map { it.manga }
        } else {
            entries.map { it.manga }
        }
        val hasMore = entries.size >= safeSize
        val totalCount = if (!hasMore) safePage * safeSize + items.size else null
        return RemoteBrowsePage(items = items, hasMore = hasMore, totalCount = totalCount)
    }

    /**
     * 已选子书库时的关键词检索：
     * 优先走 `/api/Series/all-v2` 组合过滤（Libraries == lib AND SeriesName Matches kw）；
     * 若旧版服务不支持该过滤请求，回退全局 `/api/Search/search` 并按可靠子书库成员过滤，
     * 无法验证成员归属时显式报错，避免静默混入跨库同名书。
     */
    private suspend fun browseLibraryScopedKeyword(
        lib: String,
        kw: String,
        safePage: Int,
        safeSize: Int,
    ): RemoteBrowsePage {
        val scopedFilterBody = buildKavitaFilterBody(libraryId = lib, seriesNameQuery = kw)
        val serverScoped = try {
            val body = postWithAuth(
                "$cleanBase/api/Series/all-v2?PageNumber=${safePage + 1}&PageSize=$safeSize",
                scopedFilterBody,
            )
            val entries = parseKavitaAllSeriesEntries(body, cleanBase, cleanKey)
            // CONSTRAINT: 若服务端响应显式携带 libraryId，只保留当前子书库条目，防止旧服务端忽略过滤条件。
            val items = entries.filter { it.libraryId == null || it.libraryId == lib }.map { it.manga }
            val hasMore = entries.size >= safeSize
            val totalCount = if (!hasMore) safePage * safeSize + items.size else null
            RemoteBrowsePage(items = items, hasMore = hasMore, totalCount = totalCount)
        } catch (e: HttpException) {
            if (e.status !in setOf(400, 404, 405, 500, 501)) throw e
            null
        }
        if (serverScoped != null) return serverScoped

        val searchBody = getWithAuth("$cleanBase/api/Search/search?queryString=${URLEncoder.encode(kw, Charsets.UTF_8)}")
        val rawEntries = parseKavitaSearchEntries(searchBody, cleanBase, cleanKey)
        val scopedAll = if (rawEntries.isEmpty() || rawEntries.all { it.libraryId != null }) {
            rawEntries.filter { it.libraryId == lib }.map { it.manga }
        } else {
            val memberIds = fetchLibraryMemberIds(lib)
                ?: throw IllegalStateException("当前 Kavita 服务无法确认子书库成员范围，已阻止跨库关键词结果")
            rawEntries.filter { it.manga.sourceId in memberIds }.map { it.manga }
        }
        val slice = scopedAll.drop(safePage * safeSize).take(safeSize)
        return RemoteBrowsePage(
            items = slice,
            hasMore = (safePage + 1) * safeSize < scopedAll.size,
            totalCount = scopedAll.size,
        )
    }

    private suspend fun fetchLibraryMemberIds(lib: String): Set<String>? {
        val filterBody = buildKavitaFilterBody(libraryId = lib)
        val ids = HashSet<String>()
        val pageSize = 100
        val maxPages = 20
        for (page in 0 until maxPages) {
            val body = try {
                postWithAuth("$cleanBase/api/Series/all-v2?PageNumber=${page + 1}&PageSize=$pageSize", filterBody)
            } catch (_: HttpException) {
                return null
            }
            val entries = parseKavitaAllSeriesEntries(body, cleanBase, cleanKey)
            if (entries.isEmpty()) break
            for (entry in entries) {
                if (entry.libraryId == null || entry.libraryId == lib) {
                    ids.add(entry.manga.sourceId)
                }
            }
            if (entries.size < pageSize) break
        }
        return ids
    }

    override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val enc = URLEncoder.encode(kw, Charsets.UTF_8)
        val body = getWithAuth("$cleanBase/api/Search/search?queryString=$enc")
        return parseKavitaSearch(body, cleanBase, cleanKey)
            .drop(page.coerceAtLeast(0) * pageSize.coerceAtLeast(1))
            .take(pageSize.coerceAtLeast(1))
    }

    override suspend fun detail(mangaId: String): SourceManga? {
        val id = mangaId.trim()
        if (id.isEmpty()) return null
        val seriesBody = getWithAuth("$cleanBase/api/Series/$id")
        val metaBody = sourceOrNull { getWithAuth("$cleanBase/api/Series/metadata?seriesId=$id") }
        return parseKavitaSeriesDetail(seriesBody, metaBody, cleanBase, cleanKey)
    }

    override suspend fun chapters(mangaId: String): List<SourceChapter> {
        val id = mangaId.trim()
        if (id.isEmpty()) return emptyList()
        val body = getWithAuth("$cleanBase/api/Series/volumes?seriesId=$id")
        return parseKavitaVolumes(body)
    }

    override suspend fun pages(chapterId: String): List<PageImage> {
        val id = chapterId.trim()
        if (id.isEmpty()) return emptyList()
        val body = getWithAuth("$cleanBase/api/Reader/chapter-info?chapterId=$id")
        val count = parseKavitaPageCount(body)
        if (count <= 0) return emptyList()
        val h = currentHeaders() - "Accept"
        // CONSTRAINT: 正文与封面 URL 严禁内联 apiKey，防止凭据落入 SQLite、备份、断点缓存与错误日志；
        // 兼容旧版 Kavita 媒体端点时由 Http 出站层在同源目的地校验通过后临时附加。
        return (0 until count).map { pageIndex ->
            PageImage(
                url = "$cleanBase/api/Reader/image?chapterId=$id&page=$pageIndex",
                headers = h,
            )
        }
    }
}

private val kavitaJson = Json { ignoreUnknownKeys = true; isLenient = true }

private fun kavitaCoverUrl(baseUrl: String, seriesId: String, @Suppress("UNUSED_PARAMETER") apiKey: String = ""): String {
    val cleanBase = baseUrl.trimEnd('/')
    return "$cleanBase/api/Image/series-cover?seriesId=$seriesId"
}

internal fun parseKavitaLibraries(jsonText: String): List<RemoteLibrary> {
    val arr = runCatching { kavitaJson.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty() || name.isEmpty()) null else RemoteLibrary(id = id, name = name)
    }
}

internal data class KavitaSeriesEntry(
    val manga: SourceManga,
    val libraryId: String? = null,
)

internal fun buildKavitaFilterBody(
    libraryId: String? = null,
    seriesNameQuery: String? = null,
): String {
    val lib = libraryId?.trim().orEmpty()
    val kw = seriesNameQuery?.trim().orEmpty()
    if (lib.isEmpty() && kw.isEmpty()) return """{"statements":[]}"""
    return buildJsonObject {
        // Kavita FilterV2Dto: combination 1 = AND, field 19 = Libraries, field 1 = SeriesName, comparison 0 = Equal, 5 = Matches.
        put("combination", if (lib.isNotEmpty() && kw.isNotEmpty()) 1 else 0)
        put(
            "statements",
            buildJsonArray {
                if (lib.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("comparison", 0)
                            put("field", 19)
                            put("value", lib)
                        }
                    )
                }
                if (kw.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("comparison", 5)
                            put("field", 1)
                            put("value", kw)
                        }
                    )
                }
            }
        )
    }.toString()
}

internal fun parseKavitaAllSeriesEntries(
    jsonText: String,
    baseUrl: String,
    apiKey: String = "",
): List<KavitaSeriesEntry> {
    val arr = runCatching { kavitaJson.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val title = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: obj["localizedName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
        val libId = obj["libraryId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        KavitaSeriesEntry(
            manga = SourceManga(
                sourceId = id,
                title = title,
                coverUrl = kavitaCoverUrl(baseUrl, id, apiKey),
            ),
            libraryId = libId,
        )
    }
}

internal fun parseKavitaAllSeries(jsonText: String, baseUrl: String, apiKey: String = ""): List<SourceManga> =
    parseKavitaAllSeriesEntries(jsonText, baseUrl, apiKey).map { it.manga }

internal fun parseKavitaSearchEntries(
    jsonText: String,
    baseUrl: String,
    apiKey: String = "",
): List<KavitaSeriesEntry> {
    val root = runCatching { kavitaJson.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return emptyList()
    val series = root["series"] as? JsonArray ?: return emptyList()
    return series.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj["seriesId"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: obj["id"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: return@mapNotNull null
        val title = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: obj["localizedName"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        val libId = obj["libraryId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        KavitaSeriesEntry(
            manga = SourceManga(
                sourceId = id,
                title = title,
                coverUrl = kavitaCoverUrl(baseUrl, id, apiKey),
            ),
            libraryId = libId,
        )
    }
}

internal fun parseKavitaSearch(jsonText: String, baseUrl: String, apiKey: String = ""): List<SourceManga> =
    parseKavitaSearchEntries(jsonText, baseUrl, apiKey).map { it.manga }

internal fun parseKavitaSeriesDetail(
    seriesJson: String,
    metadataJson: String?,
    baseUrl: String,
    apiKey: String = "",
): SourceManga? {
    val series = runCatching { kavitaJson.parseToJsonElement(seriesJson).jsonObject }.getOrNull() ?: return null
    val id = series["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val title = series["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (id.isEmpty() || title.isEmpty()) return null

    val meta = metadataJson?.let { runCatching { kavitaJson.parseToJsonElement(it).jsonObject }.getOrNull() }
    val summary = meta?.get("summary")?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
    val year = meta?.get("releaseYear")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
    val writers = (meta?.get("writers") as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val pencillers = (meta?.get("pencillers") as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val genres = (meta?.get("genres") as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val tags = (meta?.get("tags") as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("title")?.jsonPrimitive?.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val status = when (meta?.get("publicationStatus")?.jsonPrimitive?.intOrNull) {
        0 -> "ONGOING"
        1 -> "HIATUS"
        2 -> "COMPLETED"
        3 -> "CANCELLED"
        4 -> "ENDED"
        else -> null
    }

    return SourceManga(
        sourceId = id,
        title = title,
        coverUrl = kavitaCoverUrl(baseUrl, id, apiKey),
        author = (writers + pencillers).distinct().joinToString(" / ").ifBlank { null },
        status = status,
        year = year,
        description = summary,
        tags = (genres + tags).distinct(),
    )
}

internal fun parseKavitaVolumes(jsonText: String): List<SourceChapter> {
    val volumes = runCatching { kavitaJson.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return emptyList()
    data class RawChapter(val id: String, val name: String, val sortKey: Double, val pages: Int, val kind: ChapterKind)
    val items = mutableListOf<RawChapter>()
    for (volEl in volumes) {
        val vol = volEl as? JsonObject ?: continue
        val volNum = vol["minNumber"]?.jsonPrimitive?.doubleOrNull
            ?: vol["number"]?.jsonPrimitive?.doubleOrNull
            ?: 0.0
        val volName = vol["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val chapters = vol["chapters"] as? JsonArray ?: continue
        val isLooseVolume = volNum <= -100000.0 || volNum == 0.0
        for (chEl in chapters) {
            val ch = chEl as? JsonObject ?: continue
            val chId = ch["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (chId.isEmpty()) continue
            val isSpecial = ch["isSpecial"]?.jsonPrimitive?.contentOrNull == "true"
            val chNum = ch["minNumber"]?.jsonPrimitive?.doubleOrNull
                ?: ch["number"]?.jsonPrimitive?.doubleOrNull
                ?: 0.0
            val titleName = ch["titleName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val range = ch["range"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val title = ch["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val pages = ch["pages"]?.jsonPrimitive?.intOrNull ?: 0
            val kind = when {
                isSpecial -> ChapterKind.EXTRA
                !isLooseVolume && chapters.size == 1 -> ChapterKind.VOLUME
                else -> ChapterKind.CHAPTER
            }
            val displayName = when {
                titleName.isNotEmpty() -> titleName
                title.isNotEmpty() && title != "-100000" -> title
                !isLooseVolume && chapters.size == 1 && volName.isNotEmpty() -> "第 $volName 卷"
                range.isNotEmpty() && range != "-100000" -> "第 $range 话"
                else -> "章节 #$chId"
            }
            val sortKey = if (!isLooseVolume) volNum * 10000.0 + chNum.coerceAtLeast(0.0) else chNum
            items += RawChapter(chId, displayName, sortKey, pages, kind)
        }
    }
    return items.sortedBy { it.sortKey }.mapIndexed { idx, item ->
        SourceChapter(
            id = item.id,
            name = item.name,
            index = idx,
            pageCount = item.pages,
            kind = item.kind,
        )
    }
}

internal fun parseKavitaPageCount(jsonText: String): Int {
    val obj = runCatching { kavitaJson.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return 0
    return obj["pages"]?.jsonPrimitive?.intOrNull ?: 0
}
