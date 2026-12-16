package app.gamanga.desktop.source

import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.model.SourceType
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
        Http.getText(url, headers, sourceType = SourceType.KAVITA)
    },
    private val postFetcher: suspend (url: String, body: String, headers: Map<String, String>) -> String = { url, body, headers ->
        Http.postJson(url, body, headers, sourceType = SourceType.KAVITA)
    },
) : SourceAdapter {

    override val type: SourceType = SourceType.KAVITA
    override val displayName: String = "Kavita"
    override val probeKeyword: String = "a"
    override val probeEmptyIsSuspicious: Boolean = false

    private val cleanBase: String = baseUrl.trim().trimEnd('/')
    private val cleanKey: String = apiKey.trim()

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
        val safePage = page.coerceAtLeast(0)
        val safeSize = pageSize.coerceIn(1, 100)
        if (kw.isNotEmpty()) {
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
        val lib = libraryId?.trim().orEmpty()
        val filterBody = if (lib.isNotEmpty()) {
            buildJsonObject {
                put("combination", 0)
                put(
                    "statements",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("comparison", 0)
                                put("field", 19)
                                put("value", lib)
                            }
                        )
                    }
                )
            }.toString()
        } else {
            """{"statements":[]}"""
        }
        val body = postWithAuth(
            "$cleanBase/api/Series/all-v2?PageNumber=${safePage + 1}&PageSize=$safeSize",
            filterBody,
        )
        val items = parseKavitaAllSeries(body, cleanBase, cleanKey)
        return RemoteBrowsePage(items = items, hasMore = items.size >= safeSize)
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
        val keySuffix = if (cleanKey.isNotEmpty()) "&apiKey=${URLEncoder.encode(cleanKey, Charsets.UTF_8)}" else ""
        return (0 until count).map { pageIndex ->
            PageImage(
                url = "$cleanBase/api/Reader/image?chapterId=$id&page=$pageIndex$keySuffix",
                headers = h,
            )
        }
    }
}

private val kavitaJson = Json { ignoreUnknownKeys = true; isLenient = true }

private fun kavitaCoverUrl(baseUrl: String, seriesId: String, apiKey: String): String {
    val cleanBase = baseUrl.trimEnd('/')
    val keySuffix = if (apiKey.isNotBlank()) "&apiKey=${URLEncoder.encode(apiKey.trim(), Charsets.UTF_8)}" else ""
    return "$cleanBase/api/Image/series-cover?seriesId=$seriesId$keySuffix"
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

internal fun parseKavitaAllSeries(jsonText: String, baseUrl: String, apiKey: String = ""): List<SourceManga> {
    val arr = runCatching { kavitaJson.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val title = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: obj["localizedName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
        SourceManga(
            sourceId = id,
            title = title,
            coverUrl = kavitaCoverUrl(baseUrl, id, apiKey),
        )
    }
}

internal fun parseKavitaSearch(jsonText: String, baseUrl: String, apiKey: String = ""): List<SourceManga> {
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
        SourceManga(
            sourceId = id,
            title = title,
            coverUrl = kavitaCoverUrl(baseUrl, id, apiKey),
        )
    }
}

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
