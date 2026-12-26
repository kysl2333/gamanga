package app.gamanga.desktop.source

import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.SourceId
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder

/**
 * Komga 自建书库适配器（官方 REST API v1）。
 *
 * 鉴权：优先 `X-API-Key` 请求头，其次 HTTP Basic Auth；由构造器传入或 `Http` 按源自动补齐。
 */
class KomgaSource(
    private val baseUrl: String,
    private val authHeaders: () -> Map<String, String> = { emptyMap() },
    private val fetcher: suspend (url: String, headers: Map<String, String>) -> String = { url, headers ->
        Http.getText(url, headers, sourceType = SourceId.KOMGA)
    },
) : SourceAdapter {

    override val id: SourceId = SourceId.KOMGA
    override val capabilities: SourceCapabilities = SourceCapabilities.SELF_HOSTED
    override val displayName: String = "Komga"
    override val probeKeyword: String = ""
    override val probeEmptyIsSuspicious: Boolean = false

    private val cleanBase: String = baseUrl.trim().trimEnd('/')

    override fun mangaWebUrl(sourceMangaId: String): String? =
        if (cleanBase.isNotBlank()) "$cleanBase/series/$sourceMangaId" else null

    private fun headers(): Map<String, String> = buildMap {
        put("Accept", "application/json")
        putAll(authHeaders())
    }

    override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> =
        browseLibrary(libraryId = null, keyword = keyword, page = page, pageSize = pageSize).items

    override suspend fun remoteLibraries(): List<RemoteLibrary> {
        val body = fetcher("$cleanBase/api/v1/libraries", headers())
        return parseKomgaLibraries(body)
    }

    override suspend fun browseLibrary(
        libraryId: String?,
        keyword: String,
        page: Int,
        pageSize: Int,
    ): RemoteBrowsePage {
        val kw = keyword.trim()
        val lib = libraryId?.trim().orEmpty()
        val query = buildString {
            append("page=").append(page.coerceAtLeast(0))
            append("&size=").append(pageSize.coerceIn(1, 100))
            if (lib.isNotEmpty()) {
                append("&library_id=").append(URLEncoder.encode(lib, Charsets.UTF_8))
            }
            if (kw.isNotEmpty()) {
                append("&search=").append(URLEncoder.encode(kw, Charsets.UTF_8))
            }
            append("&sort=metadata.titleSort,asc")
        }
        val body = fetcher("$cleanBase/api/v1/series?$query", headers())
        return parseKomgaSeriesPage(body, cleanBase)
    }

    override suspend fun detail(mangaId: String): SourceManga? {
        val id = mangaId.trim()
        if (id.isEmpty()) return null
        val body = fetcher("$cleanBase/api/v1/series/$id", headers())
        return parseKomgaSeries(body, cleanBase)
    }

    override suspend fun chapters(mangaId: String): List<SourceChapter> {
        val id = mangaId.trim()
        if (id.isEmpty()) return emptyList()
        val body = fetcher(
            "$cleanBase/api/v1/series/$id/books?unpaged=true&sort=metadata.numberSort,asc",
            headers(),
        )
        return parseKomgaBooks(body)
    }

    override suspend fun pages(chapterId: String): List<PageImage> {
        val id = chapterId.trim()
        if (id.isEmpty()) return emptyList()
        val h = headers()
        val body = fetcher("$cleanBase/api/v1/books/$id/pages", h)
        return parseKomgaPages(body, cleanBase, id, authHeaders())
    }
}

private val komgaJson = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun parseKomgaLibraries(jsonText: String): List<RemoteLibrary> {
    val arr = runCatching { komgaJson.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty() || name.isEmpty()) null else RemoteLibrary(id = id, name = name)
    }
}

internal fun parseKomgaSeriesPage(jsonText: String, baseUrl: String): RemoteBrowsePage {
    val root = runCatching { komgaJson.parseToJsonElement(jsonText).jsonObject }.getOrNull()
        ?: return RemoteBrowsePage(emptyList())
    val content = root["content"] as? JsonArray ?: return RemoteBrowsePage(emptyList())
    val items = content.mapNotNull { el ->
        (el as? JsonObject)?.let { parseKomgaSeriesObject(it, baseUrl) }
    }
    val isLast = root["last"]?.jsonPrimitive?.booleanOrNull
    val total = root["totalElements"]?.jsonPrimitive?.intOrNull
    val number = root["number"]?.jsonPrimitive?.intOrNull
    val totalPages = root["totalPages"]?.jsonPrimitive?.intOrNull
    val hasMore = when {
        isLast != null -> !isLast
        number != null && totalPages != null -> number + 1 < totalPages
        else -> false
    }
    return RemoteBrowsePage(items = items, hasMore = hasMore, totalCount = total)
}

internal fun parseKomgaSeries(jsonText: String, baseUrl: String): SourceManga? {
    val obj = runCatching { komgaJson.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null
    return parseKomgaSeriesObject(obj, baseUrl)
}

private fun parseKomgaSeriesObject(obj: JsonObject, baseUrl: String): SourceManga? {
    val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (id.isEmpty()) return null
    val meta = obj["metadata"] as? JsonObject
    val booksMeta = obj["booksMetadata"] as? JsonObject
    val title = meta?.get("title")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    if (title.isEmpty()) return null

    val authors = (booksMeta?.get("authors") as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        .orEmpty()
    val summary = meta?.get("summary")?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
        ?: booksMeta?.get("summary")?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
    val status = meta?.get("status")?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
    val releaseYear = booksMeta?.get("releaseDate")?.jsonPrimitive?.contentOrNull
        ?.take(4)?.toIntOrNull()
    val genres = (meta?.get("genres") as? JsonArray)
        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val tags = (meta?.get("tags") as? JsonArray)
        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
        ?.filter { it.isNotEmpty() }
        .orEmpty()

    val cleanBase = baseUrl.trimEnd('/')
    return SourceManga(
        sourceId = id,
        title = title,
        coverUrl = "$cleanBase/api/v1/series/$id/thumbnail",
        author = authors.joinToString(" / ").ifBlank { null },
        status = status,
        year = releaseYear,
        description = summary,
        tags = (genres + tags).distinct(),
    )
}

internal fun parseKomgaBooks(jsonText: String): List<SourceChapter> {
    val root = runCatching { komgaJson.parseToJsonElement(jsonText) }.getOrNull() ?: return emptyList()
    val arr = when (root) {
        is JsonObject -> root["content"] as? JsonArray
        is JsonArray -> root
        else -> null
    } ?: return emptyList()
    return arr.mapIndexedNotNull { idx, el ->
        val obj = el as? JsonObject ?: return@mapIndexedNotNull null
        val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (id.isEmpty()) return@mapIndexedNotNull null
        val meta = obj["metadata"] as? JsonObject
        val media = obj["media"] as? JsonObject
        val number = meta?.get("number")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val rawTitle = meta?.get("title")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val displayTitle = when {
            rawTitle.isNotEmpty() -> rawTitle
            number.isNotEmpty() -> "第 $number 话"
            else -> "第 ${idx + 1} 话"
        }
        val pageCount = media?.get("pagesCount")?.jsonPrimitive?.intOrNull ?: 0
        SourceChapter(
            id = id,
            name = displayTitle,
            index = idx,
            pageCount = pageCount,
        )
    }
}

internal fun parseKomgaPages(
    jsonText: String,
    baseUrl: String,
    bookId: String,
    authHeaders: Map<String, String> = emptyMap(),
): List<PageImage> {
    val arr = runCatching { komgaJson.parseToJsonElement(jsonText).jsonArray }.getOrNull() ?: return emptyList()
    val cleanBase = baseUrl.trimEnd('/')
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val number = obj["number"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        val width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0
        val height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0
        PageImage(
            url = "$cleanBase/api/v1/books/$bookId/pages/$number",
            width = width,
            height = height,
            headers = authHeaders,
        )
    }
}

private val KOMGA_SERIES_THUMB_REGEX = Regex("""^(https?://.+)/api/v1/series/([^/?#]+)/thumbnail(?:\?.*)?$""", RegexOption.IGNORE_CASE)

/**
 * Komga 封面兜底：部分 PDF / 尚未生成缩略图的系列请求 `/api/v1/series/{id}/thumbnail` 会返回 404/空数据。
 * 自动查询该系列第一册，依次尝试册缩略图与第 1 页内容作为预览封面。
 */
internal fun isSameOriginUrl(urlA: String, urlB: String): Boolean {
    val a = runCatching { URI(urlA.trim()) }.getOrNull() ?: return false
    val b = runCatching { URI(urlB.trim()) }.getOrNull() ?: return false
    val schemeA = a.scheme?.lowercase() ?: return false
    val schemeB = b.scheme?.lowercase() ?: return false
    if (schemeA != schemeB || (schemeA != "http" && schemeA != "https")) return false
    val hostA = a.host?.lowercase() ?: return false
    val hostB = b.host?.lowercase() ?: return false
    if (hostA != hostB) return false
    val portA = if (a.port > 0) a.port else if (schemeA == "https") 443 else 80
    val portB = if (b.port > 0) b.port else if (schemeB == "https") 443 else 80
    return portA == portB
}

internal suspend fun fetchKomgaFallbackCoverBytes(
    seriesThumbnailUrl: String,
    extraHeaders: Map<String, String> = emptyMap(),
): ByteArray? {
    val configuredBase = SourceConfig.baseUrl(SourceId.KOMGA).trim()
    // CONSTRAINT: 必须与已配置的 Komga 服务器严格同源，严禁携带 DPAPI 解密的 X-API-Key/Basic 凭据访问第三方域名。
    if (configuredBase.isBlank() || !isSameOriginUrl(seriesThumbnailUrl, configuredBase)) return null
    val m = KOMGA_SERIES_THUMB_REGEX.matchEntire(seriesThumbnailUrl.trim()) ?: return null
    val cleanBase = m.groupValues[1].trimEnd('/')
    val seriesId = m.groupValues[2]
    val jsonHeaders = buildMap {
        put("Accept", "application/json")
        putAll(extraHeaders)
    }
    val booksBody = suspendRunCatching {
        Http.getText(
            url = "$cleanBase/api/v1/series/$seriesId/books?size=1&sort=metadata.numberSort,asc",
            headers = jsonHeaders,
            sourceType = SourceId.KOMGA,
        )
    }.getOrNull() ?: return null
    val firstBookId = parseKomgaBooks(booksBody).firstOrNull()?.id ?: return null
    val candidates = listOf(
        "$cleanBase/api/v1/books/$firstBookId/thumbnail",
        "$cleanBase/api/v1/books/$firstBookId/pages/1?convert=jpeg",
        "$cleanBase/api/v1/books/$firstBookId/pages/1?convert=png",
        "$cleanBase/api/v1/books/$firstBookId/pages/1",
    )
    for (candidate in candidates) {
        val bytes = suspendRunCatching {
            Http.getImageBytes(candidate, extraHeaders, sourceType = SourceId.KOMGA, isCover = true)
        }.getOrNull() ?: continue
        if (bytes.isEmpty()) continue
        val decodable = runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(bytes).use { it.width > 0 && it.height > 0 }
        }.getOrDefault(false)
        if (decodable) return bytes
    }
    return null
}
