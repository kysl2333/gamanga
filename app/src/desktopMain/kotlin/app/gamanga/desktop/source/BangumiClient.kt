package app.gamanga.desktop.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.net.URLEncoder
import app.gamanga.desktop.core.AppVersion

/** Official directory API; deliberately separate from readable manga sources. */
object BangumiClient {
    class AuthException(val statusCode: Int, message: String) : IllegalStateException(message)
    class NetworkException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)
    class CommentsUnsupportedException(message: String) : IllegalStateException(message)

    data class Item(
        val id: Int, val title: String, val coverUrl: String?, val score: Double?, val rank: Int?,
        val original: String = "", val summary: String = "", val tags: List<String> = emptyList(),
        val info: List<Pair<String, String>> = emptyList(), val votes: Map<Int, Int> = emptyMap(),
        val collections: Map<String, Int> = emptyMap(), val platform: String = "", val relation: String = "",
        val tagCounts: List<Pair<String, Int>> = emptyList(),
    )
    data class Page(val items: List<Item>, val total: Int)
    data class Person(val id: Int, val name: String, val image: String?, val role: String, val character: Boolean)
    data class Collection(val item: Item, val type: Int, val rate: Int, val episodes: Int, val volumes: Int)
    data class Comment(
        val id: Long,
        val username: String,
        val nickname: String,
        val avatar: String?,
        val rate: Int,
        val type: Int,
        val comment: String,
        val updatedAt: Long,
        val reactionsCount: Int = 0,
    )
    data class CommentPage(val items: List<Comment>, val total: Int)
    /**
     * 接口根地址。官方 `api.bgm.tv` 在部分网络下不可达，由 [BangumiMirror] 在启动与切换线路时改写。
     * 图片域名不在这里——见 `RecommendImageRouting`。
     */
    @Volatile
    private var base = BangumiMirrors.Official.api
    private val json = Json { ignoreUnknownKeys = true }

    /** 切线路后旧线路的响应一律作废，否则会拿官方缓存喂给镜像。 */
    fun setApiBase(value: String) {
        val normalized = value.trim().trimEnd('/').ifBlank { BangumiMirrors.Official.api }
        if (normalized == base) return
        base = normalized
        cache.clear()
    }

    val apiBase: String get() = base
    private val gate = Mutex()
    private var lastRequest = 0L
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()

    private suspend fun request(path: String, body: String? = null, token: String = "", method: String = if (body == null) "GET" else "POST", forceRefresh: Boolean = false): String = withContext(Dispatchers.IO) {
        val cacheable = token.isBlank() && (method == "GET" || path.startsWith("/v0/search/subjects"))
        val cacheKey = path + (body ?: "")
        val lifetime = if (path.matches(Regex("/v0/subjects/\\d+"))) 86_400_000 else 600_000
        if (cacheable && !forceRefresh) cache[cacheKey]?.takeIf { System.currentTimeMillis() - it.first < lifetime }?.let { return@withContext it.second }
        gate.withLock {
            // 500ms 礼貌间隔（参考 Bangumi API 最佳实践），释放锁后再发起网络请求避免阻塞并发请求
            delay((500 - (System.nanoTime() - lastRequest) / 1_000_000).coerceAtLeast(0))
            lastRequest = System.nanoTime()
        }
        val headers = buildMap {
            put("User-Agent", "${AppVersion.UA_PRODUCT} (personal desktop comic reader)")
            put("Accept", "application/json")
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
            if (body != null) put("Content-Type", "application/json")
        }
        val authPolicy = if (token.isNotBlank()) AuthHeaderPolicy.ExplicitOnly(setOf(base)) else AuthHeaderPolicy.None
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            if (attempt > 0) delay(700)
            val response = try {
                Http.executeRaw(
                    method = method,
                    url = base + path,
                    headers = headers,
                    body = body,
                    sourceType = null,
                    timeoutMillis = 20_000L,
                    authPolicy = authPolicy,
                    maxBodyBytes = 4L * 1024L * 1024L,
                )
            } catch (e: java.io.IOException) {
                lastErr = e
                continue
            }
            val code = response.status
            if (code in 200..299) {
                return@withContext response.body.toString(Charsets.UTF_8).also {
                    if (cacheable) {
                        if (cache.size >= 128) cache.clear()
                        cache[cacheKey] = System.currentTimeMillis() to it
                    }
                }
            }
            if (code == 401 || code == 403) {
                throw AuthException(code, "Bangumi 鉴权失败（HTTP $code），请检查 Access Token 或权限")
            }
            if (code in setOf(502, 503, 504) && attempt == 0) {
                lastErr = NetworkException("Bangumi 服务暂时不可用（HTTP $code）")
                continue
            }
            error("Bangumi HTTP $code")
        }
        val err = lastErr
        if (err is java.io.IOException && err !is NetworkException) {
            throw NetworkException("无法连接 Bangumi（${err.message ?: err::class.simpleName}）", err)
        }
        throw (err ?: IllegalStateException("Bangumi request failed"))
    }
    suspend fun search(keyword: String = "", category: String = "全部", sort: String = "rank", offset: Int = 0, forceRefresh: Boolean = false): Page {
        val body = buildJsonObject {
            put("keyword", keyword); put("sort", sort)
            putJsonObject("filter") {
                putJsonArray("type") { add(1) }; putJsonArray("tag") { add("漫画"); if (category != "全部") add(category) }
                put("nsfw", false)
                if (keyword.isBlank() && sort == "rank") putJsonArray("rank") { add(">0") }
            }
        }
        return parsePage(request("/v0/search/subjects?limit=30&offset=$offset", body.toString(), forceRefresh = forceRefresh))
    }

    /** 按官方系列条目接口分页浏览全量漫画系列（`series=true` 自动排除海量单行本分卷）。 */
    suspend fun browseSeriesSubjects(offset: Int = 0, limit: Int = 30, forceRefresh: Boolean = false): Page {
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(1, 50)
        return parsePage(request("/v0/subjects?type=1&cat=1001&series=true&limit=$safeLimit&offset=$safeOffset", forceRefresh = forceRefresh))
    }

    /** 纯函数：识别明显的续集、外传、番外、公式书或重制合集，尽量避免误杀《20世纪少年》《3月的狮子》《86》等原著。 */
    internal fun isSequelOrSpinoff(item: Item): Boolean {
        val titles = listOf(item.title, item.original).map { it.trim() }.filter { it.isNotEmpty() }
        if (titles.any { t -> SEQUEL_TITLE_PATTERNS.any { it.containsMatchIn(t) } }) {
            return true
        }
        val tagHit = item.tags.any { tag ->
            val t = tag.trim()
            t in SEQUEL_TAGS
        }
        return tagHit
    }

    private val SEQUEL_TAGS = setOf(
        "外传", "外傳", "番外", "番外篇", "续篇", "續篇", "前传", "前傳",
        "公式书", "公式書", "画集", "畫集", "设定集", "設定集", "总集篇", "總集編",
    )

    private val SEQUEL_TITLE_PATTERNS = listOf(
        Regex("""第\s*[2-9二三四五六七八九十]+\s*[部季]"""),
        Regex("""\b(?:season|part|act|arc)\s*(?:[2-9]|[1-9]\d|ii|iii|iv|v)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:2nd|3rd|[4-9]th)\s+(?:season|part|arc|stage|impact|series)\b""", RegexOption.IGNORE_CASE),
        Regex("""(?:续篇|續篇|后篇|後篇|外传|外傳|番外|前传|前傳|特别篇|特別篇|公式书|公式書|画集|畫集|设定集|設定集|ファンブック|ガイドブック|スピンオフ|新装版|新裝版|愛蔵版|爱藏版|完全版|総集編|总集篇)"""),
        Regex("""\s(?:II|III|IV|V|2|3|4|5)\s*$"""),
    )
    suspend fun detail(id: Int): Item =
        parseItem(json.parseToJsonElement(request("/v0/subjects/$id")).jsonObject)
            ?: error("Bangumi subject #$id missing required fields")
    suspend fun related(id: Int): List<Item> = json.parseToJsonElement(request("/v0/subjects/$id/subjects")).jsonArray.mapNotNull { parseItem(it.jsonObject) }
    suspend fun people(id: Int, characters: Boolean): List<Person> = json.parseToJsonElement(request("/v0/subjects/$id/${if (characters) "characters" else "persons"}")).jsonArray.mapNotNull {
        val o = it.jsonObject
        val key = o["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
        Person(key, o.text("name"), o["images"]?.let { v -> (v as? JsonObject)?.text("medium") }?.ifBlank { null }, o.text("relation"), characters)
    }
    data class Account(val username: String, val avatar: String?)
    suspend fun account(token: String): Account {
        val o = json.parseToJsonElement(request("/v0/me", token = token)).jsonObject
        return Account(o.text("username"), (o["avatar"] as? JsonObject)?.text("medium")?.ifBlank { null })
    }
    suspend fun saveStatus(id: Int, type: Int, rate: Int, token: String) {
        val body = buildJsonObject { put("type", type); put("rate", rate) }
        request("/v0/users/-/collections/$id", body.toString(), token, "POST")
    }
    suspend fun collections(username: String, token: String, offset: Int, known: Map<Int, Item> = emptyMap(), excluded: MutableSet<Int> = mutableSetOf()): Pair<List<Collection>, Int> {
        val o = json.parseToJsonElement(request("/v0/users/${URLEncoder.encode(username, "UTF-8")}/collections?subject_type=1&limit=50&offset=$offset", token = token)).jsonObject
        val items = mutableListOf<Collection>()
        for (element in (o["data"] as? JsonArray).orEmpty()) {
            val c = element.jsonObject
            val subject = c["subject"] as? JsonObject ?: continue
            val slim = parseItem(subject) ?: continue
            if (slim.id in excluded) continue
            // Reuse persistent classification; only unseen subjects need a detail request.
            val item = known[slim.id] ?: run {
                val full = json.parseToJsonElement(request("/v0/subjects/${slim.id}")).jsonObject
                if (!isComic(full)) { excluded.add(slim.id); null } else parseItem(full)
            } ?: continue
            items.add(Collection(item, c.number("type"), c.number("rate"), c.number("ep_status"), c.number("vol_status")))
        }
        return items to o.number("total")
    }
    suspend fun save(id: Int, type: Int, rate: Int, episodes: Int, volumes: Int, token: String) {
        val body = buildJsonObject { put("type", type); put("rate", rate); put("ep_status", episodes); put("vol_status", volumes) }
        request("/v0/users/-/collections/$id", body.toString(), token, "POST")
    }
    suspend fun comments(subjectId: Int, limit: Int = 20, offset: Int = 0, token: String = ""): CommentPage = withContext(Dispatchers.IO) {
        val currentBase = base
        // CONSTRAINT: 官方主站评论接口位于 next.bgm.tv；镜像线路沿用当前镜像根地址。
        val commentBase = if (currentBase.equals(BangumiMirrors.Official.api, ignoreCase = true) ||
            currentBase.equals("https://api.bgm.tv", ignoreCase = true)
        ) "https://next.bgm.tv" else currentBase
        val path = "/p1/subjects/$subjectId/comments?limit=$limit&offset=$offset"
        val cacheable = token.isBlank()
        val cacheKey = "comments:$commentBase$path"
        if (cacheable) {
            cache[cacheKey]?.takeIf { System.currentTimeMillis() - it.first < 300_000L }?.let {
                return@withContext parseComments(it.second)
            }
        }
        gate.withLock {
            delay((500 - (System.nanoTime() - lastRequest) / 1_000_000).coerceAtLeast(0))
            lastRequest = System.nanoTime()
        }
        val headers = buildMap {
            put("User-Agent", "${AppVersion.UA_PRODUCT} (personal desktop comic reader)")
            put("Accept", "application/json")
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
        }
        val authPolicy = if (token.isNotBlank()) AuthHeaderPolicy.ExplicitOnly(setOf(commentBase)) else AuthHeaderPolicy.None
        var lastErr: Throwable? = null
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            if (attempt > 0) delay(700)
            val response = try {
                Http.executeRaw(
                    method = "GET",
                    url = commentBase + path,
                    headers = headers,
                    body = null,
                    sourceType = null,
                    timeoutMillis = 20_000L,
                    authPolicy = authPolicy,
                    maxBodyBytes = 4L * 1024L * 1024L,
                )
            } catch (e: java.io.IOException) {
                lastErr = e
                continue
            }
            val code = response.status
            if (code in 200..299) {
                val payload = response.body.toString(Charsets.UTF_8)
                if (cacheable) {
                    if (cache.size >= 128) cache.clear()
                    cache[cacheKey] = System.currentTimeMillis() to payload
                }
                return@withContext parseComments(payload)
            }
            if (code == 401 || code == 403) {
                throw AuthException(code, "Bangumi 鉴权失败（HTTP $code），请检查 Access Token 或权限")
            }
            if (code == 404) {
                throw CommentsUnsupportedException("当前线路暂不支持获取评论")
            }
            if (code in setOf(502, 503, 504) && attempt == 0) {
                lastErr = NetworkException("Bangumi 服务暂时不可用（HTTP $code）")
                continue
            }
            error("Bangumi HTTP $code")
        }
        val err = lastErr
        if (err is java.io.IOException && err !is NetworkException) {
            throw NetworkException("无法连接 Bangumi（${err.message ?: err::class.simpleName}）", err)
        }
        throw (err ?: IllegalStateException("Bangumi comments request failed"))
    }
    fun parseComments(body: String): CommentPage {
        val root = json.parseToJsonElement(body).jsonObject
        val total = root.number("total")
        val items = (root["data"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val id = (obj["id"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
            val text = obj.text("comment").trim()
            if (text.isEmpty()) return@mapNotNull null
            val user = obj["user"] as? JsonObject
            val username = user?.text("username")?.trim().orEmpty()
            val nickname = user?.text("nickname")?.trim().orEmpty().ifBlank { username }
            val avatar = parseAvatarUrl(user?.get("avatar"))
            val updatedAt = parseTimestampSeconds(obj["updatedAt"] ?: obj["updated_at"])
            val reactionsCount = parseReactionsCount(obj["reactions"])
            Comment(
                id = id,
                username = username,
                nickname = nickname,
                avatar = avatar,
                rate = obj.number("rate"),
                type = obj.number("type"),
                comment = text,
                updatedAt = updatedAt,
                reactionsCount = reactionsCount,
            )
        }
        return CommentPage(items, total)
    }
    private fun parseReactionsCount(element: JsonElement?): Int = when (element) {
        is JsonArray -> element.sumOf { item ->
            val obj = item as? JsonObject ?: return@sumOf 0
            val users = obj["users"] as? JsonArray
            when {
                users != null -> users.size
                else -> obj.number("count").takeIf { it > 0 } ?: obj.number("total")
            }.coerceAtLeast(0)
        }
        is JsonPrimitive -> element.intOrNull?.coerceAtLeast(0) ?: 0
        else -> 0
    }
    private fun parseAvatarUrl(element: JsonElement?): String? = when (element) {
        is JsonObject -> element.text("medium").ifBlank { element.text("small") }.ifBlank { element.text("large") }.ifBlank { null }
        is JsonPrimitive -> element.contentOrNull?.trim()?.ifBlank { null }
        else -> null
    }
    private fun parseTimestampSeconds(element: JsonElement?): Long {
        val prim = element as? JsonPrimitive ?: return 0L
        prim.longOrNull?.let { raw ->
            return if (raw >= 100_000_000_000L) raw / 1000L else raw.coerceAtLeast(0L)
        }
        val text = prim.contentOrNull?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        return runCatching { java.time.Instant.parse(text).epochSecond.coerceAtLeast(0L) }.getOrDefault(0L)
    }
    fun parseRanking(body: String): List<Item> {
        val root = json.parseToJsonElement(body)
        val array = if (root is JsonArray) root else (root as? JsonObject)?.get("data") as? JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonObject)?.let(::parseItem) }
    }
    fun parsePage(body: String): Page {
        val root = json.parseToJsonElement(body).jsonObject
        return Page((root["data"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.takeIf(::isComic)?.let(::parseItem) }, root.number("total"))
    }
    fun isComic(o: JsonObject): Boolean {
        if (o.number("type") !in listOf(0, 1)) return false
        val platform = o.text("platform")
        val category = o["book_category"]?.jsonPrimitive?.intOrNull
        if (category != null) return category == 1001
        if (platform.contains("小说") || platform.contains("小說") || platform.contains("画集")) return false
        return platform.contains("漫画") || platform.contains("漫畫")
    }
    fun parseItem(o: JsonObject): Item? {
        val id = o["id"]?.jsonPrimitive?.intOrNull ?: return null
        val title = o.text("name_cn").ifBlank { o.text("name") }.ifBlank { return null }
        val rating = o["rating"] as? JsonObject
        val counts = rating?.get("count") as? JsonObject
        val collection = o["collection"] as? JsonObject
        val rawTagCounts = (o["tags"] as? JsonArray).orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj.text("name").trim().ifBlank { return@mapNotNull null }
            name to obj.number("count")
        }.sortedByDescending { it.second }
        return Item(id, title, (o["images"] as? JsonObject)?.let { it.text("large").ifBlank { it.text("medium") } }?.ifBlank { null },
            rating?.get("score")?.jsonPrimitive?.doubleOrNull?.takeIf { it > 0 },
            (rating?.get("rank") ?: o["rank"])?.jsonPrimitive?.intOrNull?.takeIf { it > 0 },
            o.text("name"), o.text("summary"), rawTagCounts.map { it.first },
            (o["infobox"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let { info -> info.text("key") to valueText(info["value"]) } },
            (1..10).associateWith { counts?.number(it.toString()) ?: 0 }, collection?.mapValues { it.value.jsonPrimitive.intOrNull ?: 0 }.orEmpty(), o.text("platform"), o.text("relation"),
            rawTagCounts)
    }
    private fun valueText(v: JsonElement?): String = when(v) { is JsonPrimitive -> v.content; is JsonArray -> v.joinToString("、") { if (it is JsonObject) it.text("v") else valueText(it) }; else -> "" }
    private fun JsonObject.text(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.number(k: String) = (this[k] as? JsonPrimitive)?.intOrNull ?: 0
    fun searchTitle(title: String) = title.replace(Regex("第\\s*\\d+\\s*[卷话話集册]|[（(]\\d+[）)]|Vol\\.?\\s*\\d+", RegexOption.IGNORE_CASE), "").trim()
}
