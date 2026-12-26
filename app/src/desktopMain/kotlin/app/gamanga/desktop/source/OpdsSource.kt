package app.gamanga.desktop.source

import app.gamanga.desktop.data.ZhSearch
import app.gamanga.desktop.model.SourceId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

/**
 * OPDS 1.2 (Atom XML) + OPDS 2.0 (JSON) + OPDS-PSE 通用自建书库适配器。
 *
 * 兼容 Komga / Kavita / Lanraragi / Calibre-Web / Ubooquity 等实现 OPDS 1.2/2.0 与
 * Page Streaming Extension（`http://vaemendis.net/opds-pse/stream`）的书库服务。
 */
class OpdsSource(
    private val baseUrl: String,
    private val authHeaders: () -> Map<String, String> = { emptyMap() },
    private val fetcher: suspend (url: String, headers: Map<String, String>) -> String = { url, headers ->
        Http.getText(url, headers, sourceType = SourceId.OPDS)
    },
) : SourceAdapter {

    override val id: SourceId = SourceId.OPDS
    override val capabilities: SourceCapabilities = SourceCapabilities.SELF_HOSTED
    override val displayName: String = "OPDS"
    override val probeKeyword: String = ""
    override val probeEmptyIsSuspicious: Boolean = false

    private val cleanBase: String = baseUrl.trim().trimEnd('/')
    private val chapterRefs = ConcurrentHashMap<String, OpdsChapterRef>()

    override fun mangaWebUrl(sourceMangaId: String): String? = when {
        isHttpOrHttpsUrl(sourceMangaId) -> sourceMangaId
        cleanBase.isNotBlank() -> cleanBase
        else -> null
    }

    private fun headersFor(targetUrl: String): Map<String, String> = buildMap {
        put("Accept", "application/opds+json, application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.5")
        if (isSameOriginUrl(targetUrl, cleanBase)) {
            putAll(authHeaders())
        }
    }

    override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> =
        browseLibrary(libraryId = null, keyword = keyword, page = page, pageSize = pageSize).items

    override suspend fun browseLibrary(
        libraryId: String?,
        keyword: String,
        page: Int,
        pageSize: Int,
    ): RemoteBrowsePage {
        val rootBody = fetcher(cleanBase, headersFor(cleanBase))
        val parsedRoot = parseOpdsFeed(rootBody, cleanBase)
        val kw = keyword.trim()
        val feed = if (kw.isNotEmpty() && !parsedRoot.searchTemplate.isNullOrBlank()) {
            val searchUrl = expandOpdsSearchTemplate(parsedRoot.searchTemplate, kw)
            val searchBody = fetcher(searchUrl, headersFor(searchUrl))
            parseOpdsFeed(searchBody, searchUrl)
        } else {
            parsedRoot
        }
        val filtered = if (kw.isEmpty() || !parsedRoot.searchTemplate.isNullOrBlank()) {
            feed.entries
        } else {
            feed.entries.filter { ZhSearch.matches(it.title, it.author, kw) }
        }
        val safePage = page.coerceAtLeast(0)
        val safeSize = pageSize.coerceAtLeast(1)
        val slice = filtered
            .drop(safePage * safeSize)
            .take(safeSize)
            .map { entry ->
                SourceManga(
                    sourceId = entry.id,
                    title = entry.title,
                    coverUrl = entry.coverUrl,
                    author = entry.author,
                    description = entry.summary,
                    tags = entry.tags,
                )
            }
        return RemoteBrowsePage(
            items = slice,
            hasMore = (safePage + 1) * safeSize < filtered.size,
            totalCount = filtered.size,
        )
    }

    override suspend fun detail(mangaId: String): SourceManga? {
        val feedUrl = resolveOpdsUrl(cleanBase, mangaId)
        val body = fetcher(feedUrl, headersFor(feedUrl))
        val feed = parseOpdsFeed(body, feedUrl)
        val first = feed.entries.firstOrNull()
        val title = feed.title?.takeIf { it.isNotBlank() } ?: first?.title ?: return null
        return SourceManga(
            sourceId = mangaId,
            title = title,
            coverUrl = first?.coverUrl,
            author = first?.author,
            description = first?.summary,
            tags = first?.tags.orEmpty(),
        )
    }

    override suspend fun chapters(mangaId: String): List<SourceChapter> {
        val feedUrl = resolveOpdsUrl(cleanBase, mangaId)
        val body = fetcher(feedUrl, headersFor(feedUrl))
        val feed = parseOpdsFeed(body, feedUrl)
        val chapters = mutableListOf<SourceChapter>()
        feed.entries.forEach { entry ->
            val ref = entry.chapterRef ?: return@forEach
            val chId = entry.chapterId
            chapterRefs[chId] = ref
            chapters += SourceChapter(
                id = chId,
                name = entry.title,
                index = chapters.size,
                pageCount = ref.pageCount,
            )
        }
        return chapters
    }

    override suspend fun loadDetails(mangaId: String, forceRefresh: Boolean): SourceDetails {
        val feedUrl = resolveOpdsUrl(cleanBase, mangaId)
        val body = fetcher(feedUrl, headersFor(feedUrl))
        val feed = parseOpdsFeed(body, feedUrl)
        val first = feed.entries.firstOrNull()
        val title = feed.title?.takeIf { it.isNotBlank() } ?: first?.title
        val manga = title?.let {
            SourceManga(
                sourceId = mangaId,
                title = it,
                coverUrl = first?.coverUrl,
                author = first?.author,
                description = first?.summary,
                tags = first?.tags.orEmpty(),
            )
        }
        val chapters = mutableListOf<SourceChapter>()
        feed.entries.forEach { entry ->
            val ref = entry.chapterRef ?: return@forEach
            val chId = entry.chapterId
            chapterRefs[chId] = ref
            chapters += SourceChapter(
                id = chId,
                name = entry.title,
                index = chapters.size,
                pageCount = ref.pageCount,
            )
        }
        return SourceDetails(manga, chapters)
    }

    override suspend fun pages(chapterId: String): List<PageImage> {
        val ref = chapterRefs[chapterId] ?: decodeOpdsChapterRefOrThrow(chapterId) ?: return emptyList()
        // CONSTRAINT: 在展开页列表前强制校验页数预算，防止超大数据在图片请求前造成内存膨胀。
        if (ref.pageCount > OPDS_MAX_PAGES_PER_CHAPTER || ref.directPageUrls.size > OPDS_MAX_PAGES_PER_CHAPTER) {
            val actual = maxOf(ref.pageCount, ref.directPageUrls.size)
            throw OpdsFormatException("OPDS 章节页数超出上限（$actual > $OPDS_MAX_PAGES_PER_CHAPTER）")
        }
        val h = authHeaders()
        fun pageHeadersFor(url: String): Map<String, String> =
            if (h.isNotEmpty() && isSameOriginUrl(url, cleanBase)) h else emptyMap()
        if (ref.directPageUrls.isNotEmpty()) {
            return ref.directPageUrls
                .filter(::isHttpOrHttpsUrl)
                .map { url -> PageImage(url = url, headers = pageHeadersFor(url)) }
        }
        val template = ref.streamTemplate?.takeIf(::isOpdsHttpTemplateUrl) ?: return emptyList()
        if (ref.pageCount <= 0) return emptyList()
        val start = if (ref.zeroBased) 0 else 1
        return (0 until ref.pageCount).mapNotNull { offset ->
            val pageNum = start + offset
            val url = template
                .replace("{pageNumber}", pageNum.toString())
                .replace("{page}", pageNum.toString())
                .replace("{maxWidth}", "0")
            if (isHttpOrHttpsUrl(url)) PageImage(url = url, headers = pageHeadersFor(url)) else null
        }
    }
}

internal data class OpdsChapterRef(
    val streamTemplate: String? = null,
    val pageCount: Int = 0,
    val zeroBased: Boolean = false,
    val directPageUrls: List<String> = emptyList(),
)

internal data class OpdsEntry(
    val id: String,
    val chapterId: String,
    val title: String,
    val coverUrl: String? = null,
    val author: String? = null,
    val summary: String? = null,
    val tags: List<String> = emptyList(),
    val chapterRef: OpdsChapterRef? = null,
)

internal data class OpdsFeed(
    val title: String? = null,
    val searchTemplate: String? = null,
    val entries: List<OpdsEntry> = emptyList(),
)

/** OPDS 响应格式非法或超出安全预算时抛出，确保健康检查与调用方能区分坏响应与合法空书库。 */
class OpdsFormatException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

internal const val OPDS_MAX_FEED_BYTES = 4 * 1024 * 1024
internal const val OPDS_MAX_NESTING_DEPTH = 32
internal const val OPDS_MAX_ENTRIES = 2_000
internal const val OPDS_MAX_PAGES_PER_CHAPTER = 2_000

private val opdsJson = Json { ignoreUnknownKeys = true; isLenient = true }
private const val OPDS_PSE_REL = "http://vaemendis.net/opds-pse/stream"
private const val OPDS_PSE_NS = "http://vaemendis.net/opds-pse/ns"
private const val ATOM_NS_2005 = "http://www.w3.org/2005/Atom"
private const val ATOM_NS_LEGACY = "http://purl.org/atom/ns#"
private val ATOM_ROOT_MARKERS = setOf("title", "id", "updated", "link", "entry")

private fun checkOpdsBodyBudget(body: String) {
    if (body.length > OPDS_MAX_FEED_BYTES || body.toByteArray(Charsets.UTF_8).size > OPDS_MAX_FEED_BYTES) {
        throw OpdsFormatException("OPDS 响应体超出大小上限（>${OPDS_MAX_FEED_BYTES} 字节）")
    }
}

private fun checkXmlMaxDepth(root: Element, maxDepth: Int) {
    val stack = ArrayDeque<Pair<Element, Int>>()
    stack.addLast(root to 1)
    while (stack.isNotEmpty()) {
        val (el, depth) = stack.removeLast()
        if (depth > maxDepth) {
            throw OpdsFormatException("OPDS XML 嵌套深度超出上限（>$maxDepth）")
        }
        val children = el.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element) {
                stack.addLast(child to (depth + 1))
            }
        }
    }
}

private fun checkJsonNestingDepth(jsonText: String, maxDepth: Int) {
    var depth = 0
    var inString = false
    var escaped = false
    for (ch in jsonText) {
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > maxDepth) {
                    throw OpdsFormatException("OPDS 2.0 JSON 嵌套深度超出上限（>$maxDepth）")
                }
            }
            '}', ']' -> if (depth > 0) depth--
        }
    }
}

internal fun parseOpdsFeed(body: String, baseUrl: String): OpdsFeed {
    checkOpdsBodyBudget(body)
    val trimmed = body.removePrefix("\uFEFF").trimStart()
    if (trimmed.isEmpty()) {
        throw OpdsFormatException("OPDS 响应内容为空")
    }
    return when {
        trimmed.startsWith("{") -> parseOpds2Json(trimmed, baseUrl)
        trimmed.startsWith("<") -> parseOpds1AtomXml(trimmed, baseUrl)
        else -> throw OpdsFormatException("OPDS 响应格式无效（需为 Atom XML 或 OPDS 2.0 JSON）")
    }
}

internal fun parseOpds1AtomXml(xml: String, baseUrl: String): OpdsFeed {
    checkOpdsBodyBudget(xml)
    val trimmed = xml.removePrefix("\uFEFF").trimStart()
    if (!trimmed.startsWith("<")) {
        throw OpdsFormatException("OPDS Atom XML 格式无效")
    }
    val doc = try {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // CONSTRAINT: 禁用外部实体与 DTD，防止解析不可信 OPDS XML 时触发 XXE。
            setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        factory.newDocumentBuilder().parse(ByteArrayInputStream(trimmed.toByteArray(Charsets.UTF_8)))
    } catch (e: Exception) {
        throw OpdsFormatException("OPDS Atom XML 解析失败：${e.message ?: e::class.simpleName}", e)
    }

    val root = doc.documentElement ?: throw OpdsFormatException("OPDS XML 缺少根元素")
    val rootLocal = (root.localName ?: root.tagName.substringAfter(':')).trim()
    if (rootLocal != "feed") {
        throw OpdsFormatException("OPDS XML 根元素不是 Atom feed（实际为 <$rootLocal>）")
    }
    val rootNs = root.namespaceURI?.trim().orEmpty()
    if (rootNs.isNotEmpty() && rootNs != ATOM_NS_2005 && rootNs != ATOM_NS_LEGACY) {
        throw OpdsFormatException("OPDS XML 根元素命名空间无效：$rootNs")
    }
    if (rootNs.isEmpty()) {
        val hasAtomChild = ATOM_ROOT_MARKERS.any { directChildren(root, it).isNotEmpty() }
        if (!hasAtomChild) {
            throw OpdsFormatException("OPDS XML 缺少 Atom 命名空间与必要子元素")
        }
    }
    checkXmlMaxDepth(root, OPDS_MAX_NESTING_DEPTH)

    val feedTitle = firstChildText(root, "title")
    var searchTemplate: String? = null
    for (link in directChildren(root, "link")) {
        val rel = link.getAttribute("rel").trim()
        val href = link.getAttribute("href").trim()
        if (rel == "search" && href.isNotEmpty() && (href.contains("{searchTerms}") || href.contains("{query}"))) {
            val resolved = resolveOpdsHttpUrl(baseUrl, href, allowTemplate = true)
            if (resolved != null) {
                searchTemplate = resolved
                break
            }
        }
    }

    val entryElements = directChildren(root, "entry")
    if (entryElements.size > OPDS_MAX_ENTRIES) {
        throw OpdsFormatException("OPDS 目录条目数超出上限（${entryElements.size} > $OPDS_MAX_ENTRIES）")
    }

    val entries = entryElements.mapNotNull { entryEl ->
        val title = firstChildText(entryEl, "title")?.trim().orEmpty()
        if (title.isEmpty()) return@mapNotNull null
        val summary = firstChildText(entryEl, "summary")?.trim()?.ifBlank { null }
            ?: firstChildText(entryEl, "content")?.trim()?.ifBlank { null }
        val author = directChildren(entryEl, "author")
            .mapNotNull { firstChildText(it, "name")?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" / ")
            .ifBlank { null }
        val tags = directChildren(entryEl, "category")
            .mapNotNull { it.getAttribute("label").ifBlank { it.getAttribute("term") }.trim().ifBlank { null } }
            .distinct()

        var navHref: String? = null
        var coverUrl: String? = null
        var streamHref: String? = null
        var pseCount = 0
        var zeroBased = false

        for (link in directChildren(entryEl, "link")) {
            val rel = link.getAttribute("rel").trim()
            val href = link.getAttribute("href").trim()
            val mime = link.getAttribute("type").trim()
            if (href.isEmpty()) continue
            val isPseStream = rel == OPDS_PSE_REL || rel.endsWith("/opds-pse/stream")
            val resolved = resolveOpdsHttpUrl(baseUrl, href, allowTemplate = isPseStream) ?: continue
            when {
                isPseStream -> {
                    streamHref = resolved
                    val countStr = link.getAttributeNS(OPDS_PSE_NS, "count").ifBlank {
                        link.getAttribute("pse:count")
                    }.trim()
                    if (countStr.isNotEmpty()) {
                        val parsedCount = countStr.toIntOrNull()
                            ?: throw OpdsFormatException("OPDS-PSE 页数格式无效：$countStr")
                        if (parsedCount < 0 || parsedCount > OPDS_MAX_PAGES_PER_CHAPTER) {
                            throw OpdsFormatException("OPDS-PSE 页数超出上限（$parsedCount > $OPDS_MAX_PAGES_PER_CHAPTER）")
                        }
                        pseCount = parsedCount
                    } else {
                        pseCount = 0
                    }
                    val zeroStr = link.getAttributeNS(OPDS_PSE_NS, "zeroBased").ifBlank {
                        link.getAttribute("pse:zeroBased")
                    }
                    zeroBased = zeroStr.equals("true", ignoreCase = true)
                }
                rel == "http://opds-spec.org/image" || rel == "http://opds-spec.org/image/thumbnail" -> {
                    if (coverUrl == null || rel == "http://opds-spec.org/image/thumbnail") {
                        coverUrl = resolved
                    }
                }
                rel == "subsection" || mime.contains("application/atom+xml") -> {
                    if (navHref == null) navHref = resolved
                }
            }
        }

        val entryId = navHref ?: firstChildText(entryEl, "id")?.trim().orEmpty().ifBlank { title }
        val chapterRef = streamHref?.let {
            OpdsChapterRef(streamTemplate = it, pageCount = pseCount, zeroBased = zeroBased)
        }
        val chapterId = chapterRef?.let { encodeOpdsChapterRef(it) } ?: entryId
        OpdsEntry(
            id = entryId,
            chapterId = chapterId,
            title = title,
            coverUrl = coverUrl,
            author = author,
            summary = summary,
            tags = tags,
            chapterRef = chapterRef,
        )
    }

    return OpdsFeed(title = feedTitle, searchTemplate = searchTemplate, entries = entries)
}

internal fun parseOpds2Json(jsonText: String, baseUrl: String): OpdsFeed {
    checkOpdsBodyBudget(jsonText)
    val trimmed = jsonText.removePrefix("\uFEFF").trimStart()
    if (!trimmed.startsWith("{")) {
        throw OpdsFormatException("OPDS 2.0 JSON 根节点必须为对象")
    }
    checkJsonNestingDepth(trimmed, OPDS_MAX_NESTING_DEPTH)
    val root = try {
        opdsJson.parseToJsonElement(trimmed) as? JsonObject
            ?: throw OpdsFormatException("OPDS 2.0 JSON 根节点必须为对象")
    } catch (e: OpdsFormatException) {
        throw e
    } catch (e: Exception) {
        throw OpdsFormatException("OPDS 2.0 JSON 解析失败：${e.message ?: e::class.simpleName}", e)
    }
    val meta = root["metadata"] as? JsonObject
        ?: throw OpdsFormatException("OPDS 2.0 缺少 metadata 对象")
    val feedTitle = meta["title"]?.jsonPrimitive?.contentOrNull?.trim()
    val hasStructuralSection = root["publications"] is JsonArray ||
        root["navigation"] is JsonArray ||
        root["groups"] is JsonArray ||
        root["links"] is JsonArray
    if (feedTitle.isNullOrBlank() && !hasStructuralSection) {
        throw OpdsFormatException("OPDS 2.0 缺少有效标题与目录结构")
    }

    var searchTemplate: String? = null
    (root["links"] as? JsonArray)?.forEach { el ->
        val obj = el as? JsonObject ?: return@forEach
        val rel = obj["rel"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val href = obj["href"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val templated = obj["templated"]?.jsonPrimitive?.booleanOrNull == true
        if (rel == "search" && href.isNotBlank() && (templated || href.contains("{query}") || href.contains("{searchTerms}"))) {
            resolveOpdsHttpUrl(baseUrl, href, allowTemplate = true)?.let { searchTemplate = it }
        }
    }

    val rawPublications = root["publications"] as? JsonArray
    val rawNavigation = root["navigation"] as? JsonArray
    val totalRawEntries = (rawPublications?.size ?: 0) + (rawNavigation?.size ?: 0)
    if (totalRawEntries > OPDS_MAX_ENTRIES) {
        throw OpdsFormatException("OPDS 2.0 目录条目数超出上限（$totalRawEntries > $OPDS_MAX_ENTRIES）")
    }

    val entries = mutableListOf<OpdsEntry>()

    // 1. publications (books / chapters)
    rawPublications?.forEach { el ->
        val pub = el as? JsonObject ?: return@forEach
        val pMeta = pub["metadata"] as? JsonObject ?: return@forEach
        val title = pMeta["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isEmpty()) return@forEach
        val summary = pMeta["description"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
        val author = extractOpds2Authors(pMeta)
        val coverUrl = (pub["images"] as? JsonArray)
            ?.firstOrNull()?.let { (it as? JsonObject)?.get("href")?.jsonPrimitive?.contentOrNull }
            ?.let { resolveOpdsHttpUrl(baseUrl, it) }

        val rawReadingOrder = pub["readingOrder"] as? JsonArray
        if (rawReadingOrder != null && rawReadingOrder.size > OPDS_MAX_PAGES_PER_CHAPTER) {
            throw OpdsFormatException("OPDS 2.0 章节页数超出上限（${rawReadingOrder.size} > $OPDS_MAX_PAGES_PER_CHAPTER）")
        }
        val readingOrderUrls = rawReadingOrder
            ?.mapNotNull { (it as? JsonObject)?.get("href")?.jsonPrimitive?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            ?.mapNotNull { resolveOpdsHttpUrl(baseUrl, it) }
            .orEmpty()

        val selfHref = (pub["links"] as? JsonArray)
            ?.firstOrNull { (it as? JsonObject)?.get("rel")?.jsonPrimitive?.contentOrNull == "self" }
            ?.let { (it as? JsonObject)?.get("href")?.jsonPrimitive?.contentOrNull }
            ?.let { resolveOpdsHttpUrl(baseUrl, it) }
        val id = selfHref ?: pMeta["identifier"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { title }

        val chapterRef = if (readingOrderUrls.isNotEmpty()) {
            OpdsChapterRef(pageCount = readingOrderUrls.size, directPageUrls = readingOrderUrls)
        } else null
        entries += OpdsEntry(
            id = id,
            chapterId = chapterRef?.let { encodeOpdsChapterRef(it) } ?: id,
            title = title,
            coverUrl = coverUrl,
            author = author,
            summary = summary,
            chapterRef = chapterRef,
        )
    }

    // 2. navigation / groups (series collections)
    rawNavigation?.forEach { el ->
        val nav = el as? JsonObject ?: return@forEach
        val title = nav["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val href = nav["href"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (title.isEmpty() || href.isEmpty()) return@forEach
        val resolved = resolveOpdsHttpUrl(baseUrl, href) ?: return@forEach
        entries += OpdsEntry(
            id = resolved,
            chapterId = resolved,
            title = title,
        )
    }

    return OpdsFeed(title = feedTitle, searchTemplate = searchTemplate, entries = entries)
}

private fun extractOpds2Authors(meta: JsonObject): String? {
    val raw = meta["author"] ?: return null
    val names = when (raw) {
        is JsonArray -> raw.mapNotNull { el ->
            when (el) {
                is JsonObject -> el["name"]?.jsonPrimitive?.contentOrNull?.trim()
                else -> el.jsonPrimitive.contentOrNull?.trim()
            }
        }
        is JsonObject -> listOfNotNull(raw["name"]?.jsonPrimitive?.contentOrNull?.trim())
        else -> listOfNotNull(raw.jsonPrimitive.contentOrNull?.trim())
    }.filter { it.isNotEmpty() }.distinct()
    return names.joinToString(" / ").ifBlank { null }
}

private val OPDS_URI_TEMPLATE_VAR_REGEX = Regex("\\{[A-Za-z0-9_]+\\}")
private val OPDS_EXPLICIT_SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

internal fun isOpdsHttpTemplateUrl(url: String?): Boolean {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return false
    return isHttpOrHttpsUrl(raw.replace(OPDS_URI_TEMPLATE_VAR_REGEX, "0"))
}

/**
 * 解析 OPDS 相对/绝对链接并强制约束为 HTTP/HTTPS 协议；
 * 拒绝 `file:`、`cbz:`、`javascript:` 等非 Web 协议以防止远端书目注入本地文件读取。
 */
internal fun resolveOpdsHttpUrl(
    baseUrl: String,
    href: String,
    allowTemplate: Boolean = false,
): String? {
    val trimmed = href.trim()
    if (trimmed.isEmpty()) return null
    if (OPDS_EXPLICIT_SCHEME_REGEX.containsMatchIn(trimmed) &&
        !trimmed.startsWith("http://", ignoreCase = true) &&
        !trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return null
    }
    val resolved = resolveOpdsUrl(baseUrl, trimmed)
    val ok = if (allowTemplate) isOpdsHttpTemplateUrl(resolved) else isHttpOrHttpsUrl(resolved)
    return resolved.takeIf { ok }
}

internal fun resolveOpdsUrl(baseUrl: String, href: String): String {
    val trimmed = href.trim()
    if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        return trimmed
    }
    if (trimmed.startsWith("/")) {
        val origin = runCatching {
            val u = URI(baseUrl)
            val port = if (u.port > 0) ":${u.port}" else ""
            "${u.scheme}://${u.host}$port"
        }.getOrNull()
        if (!origin.isNullOrBlank()) return "$origin$trimmed"
    }
    return runCatching { URI(baseUrl).resolve(trimmed).toString() }.getOrElse {
        "${baseUrl.trimEnd('/')}/${trimmed.trimStart('/')}"
    }
}

internal fun expandOpdsSearchTemplate(template: String, keyword: String): String {
    val enc = URLEncoder.encode(keyword.trim(), Charsets.UTF_8)
    return template
        .replace("{searchTerms}", enc)
        .replace("{query}", enc)
}

internal fun encodeOpdsChapterRef(ref: OpdsChapterRef): String {
    val template = ref.streamTemplate.orEmpty()
    if (template.isNotEmpty()) {
        val z = if (ref.zeroBased) "1" else "0"
        return "pse:${ref.pageCount}:$z:$template"
    }
    return "urls:${ref.directPageUrls.joinToString("\n")}"
}

internal fun decodeOpdsChapterRefOrThrow(chapterId: String): OpdsChapterRef? {
    if (chapterId.startsWith("pse:")) {
        val parts = chapterId.split(":", limit = 4)
        if (parts.size < 4) return null
        val count = parts[1].toIntOrNull() ?: return null
        if (count <= 0) return null
        if (count > OPDS_MAX_PAGES_PER_CHAPTER) {
            throw OpdsFormatException("OPDS 章节页数超出上限（$count > $OPDS_MAX_PAGES_PER_CHAPTER）")
        }
        val zero = parts[2] == "1"
        val template = parts[3].trim()
        if (!isOpdsHttpTemplateUrl(template)) return null
        return OpdsChapterRef(streamTemplate = template, pageCount = count, zeroBased = zero)
    }
    if (chapterId.startsWith("urls:")) {
        val rawPayload = chapterId.removePrefix("urls:")
        // CONSTRAINT: 反序列化持久化直链列表前先按换行数校验上限，避免超长 chapterId 在 split 时先展开大列表。
        var lineCount = 1
        for (i in rawPayload.indices) {
            if (rawPayload[i] == '\n') {
                lineCount++
                if (lineCount > OPDS_MAX_PAGES_PER_CHAPTER) {
                    throw OpdsFormatException("OPDS 章节直链页数超出上限（>$OPDS_MAX_PAGES_PER_CHAPTER）")
                }
            }
        }
        val urls = rawPayload
            .split("\n")
            .map(String::trim)
            .filter(::isHttpOrHttpsUrl)
        if (urls.isEmpty()) return null
        return OpdsChapterRef(pageCount = urls.size, directPageUrls = urls)
    }
    return null
}

internal fun decodeOpdsChapterRef(chapterId: String): OpdsChapterRef? =
    runCatching { decodeOpdsChapterRefOrThrow(chapterId) }.getOrNull()

private fun directChildren(parent: Element, localName: String): List<Element> {
    val out = mutableListOf<Element>()
    val nodes = parent.childNodes
    for (i in 0 until nodes.length) {
        val node = nodes.item(i)
        if (node is Element && (node.localName == localName || node.tagName == localName)) {
            out += node
        }
    }
    return out
}

private fun firstChildText(parent: Element, localName: String): String? =
    directChildren(parent, localName).firstOrNull()?.textContent?.trim()
