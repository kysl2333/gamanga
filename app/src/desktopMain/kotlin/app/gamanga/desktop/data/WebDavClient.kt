package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * WebDAV 客户端（坚果云 / Nextcloud / 群晕自建等通用）。
 *
 * 零第三方依赖：JDK 自带 [HttpClient] 就能发 PROPFIND/MKCOL/PUT/DELETE，
 * Basic auth 预置请求头（不吃 401 挑战往返）。固定 HTTP/1.1——多家 WebDAV
 * 服务在 HTTP/2 下行为不一致（连接复用 + 大 body 有坑），1.1 最稳。
 *
 * 只实现备份需要的四个动作 + 目录创建；Digest auth / OC 软删除等一概不支持
 * （坚果云、Nextcloud 主流配置都是 Basic）。
 */
class WebDavClient(
    private val baseUrl: String,
    private val user: String,
    private val pass: String,
    /**
     * 备份子目录。**留空 = 直接放在上面那个地址里**，不再套一层（实测
     * 地址已经指向备份文件夹时，再套 `Gamanga/` 会多出一层同名目录）。
     */
    val dir: String = BACKUP_DIR
) {

    /** 预置 Basic auth：`user:pass` 的 Base64。空用户时退化成匿名。 */
    private val authHeader: String? =
        if (user.isBlank() && pass.isBlank()) null
        else "Basic " + Base64.getEncoder()
            .encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))

    // CONSTRAINT: 复用全局共享 HttpClient，避免 UI 表单每次击键重建 WebDavClient 时泄漏 SelectorManager 线程。
    private val http: HttpClient get() = sharedHttp

    private suspend fun send(
        method: String,
        url: String,
        body: HttpRequest.BodyPublisher?,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(120))
            .header("User-Agent", "${AppVersion.UA_PRODUCT} (WebDAV backup)")
        authHeader?.let { builder.header("Authorization", it) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, body ?: HttpRequest.BodyPublishers.noBody())
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        val code = response.statusCode()
        // 跟随失败（或服务器给的地址仍然 3xx）时，把 Location 直接告诉用户——
        // 比"HTTP 301"这种裸码有用得多：改地址就能好。
        if (code in 300..399) {
            val location = response.headers().firstValue("Location").orElse("")
            throw WebDavException(
                if (location.isBlank()) "$method 被重定向（HTTP $code），但服务器没给新地址"
                else "$method 被重定向（HTTP $code）→ $location。请把 WebDAV 地址改成它后重试"
            )
        }
        code to (response.body() ?: ByteArray(0))
    }

    /**
     * 列目录（Depth 1）。返回文件条目（不含目录自身）。
     * 目录不存在 / 认证失败抛 [WebDavException]。
     */
    suspend fun list(dir: String = this.dir): List<WebDavEntry> {
        val url = joinUrl(baseUrl, dir) + "/"
        val (code, body) = send(
            "PROPFIND", url,
            HttpRequest.BodyPublishers.ofString(PROPFIND_BODY, Charsets.UTF_8),
            mapOf("Depth" to "1", "Content-Type" to "application/xml")
        )
        if (code !in 200..299) throw WebDavException("PROPFIND $url → HTTP $code（地址/账号密码？）")
        val entries = parsePropfind(body.toString(Charsets.UTF_8))
        // 目录自身的 href 以 "/" 结尾 → name 为空，顺带过滤掉
        return entries.filter { it.name.isNotBlank() }
    }

    /** 下载文件。非 2xx 抛 [WebDavException]。 */
    suspend fun download(path: String): ByteArray {
        val (code, body) = send("GET", joinUrl(baseUrl, path), null)
        if (code !in 200..299) throw WebDavException("GET $path → HTTP $code")
        return body
    }

    /** 上传（覆盖写）。true = 服务器接受。 */
    suspend fun upload(path: String, bytes: ByteArray): Boolean {
        val (code, _) = send("PUT", joinUrl(baseUrl, path), HttpRequest.BodyPublishers.ofByteArray(bytes))
        return code in 200..299
    }

    /**
     * 移动/重命名（WebDAV MOVE）。true = 成功。
     *
     * 用来把 `gamanga-latest.zip` 改名成 `gamanga-prev.zip` 再上传新版（覆盖式备份）。
     * **部分服务器不支持 MOVE**（405/501）→ 返回 false，调用方降级为「不留上一版」，
     * 不能因此让整个备份失败。
     */
    suspend fun move(from: String, to: String): Boolean {
        val (code, _) = send(
            "MOVE", joinUrl(baseUrl, from), null,
            mapOf("Destination" to joinUrl(baseUrl, to), "Overwrite" to "T")
        )
        return code in 200..299
    }

    /** 删除。true = 成功（404 也当成功——目标本来就不在）。 */
    suspend fun delete(path: String): Boolean {
        val (code, _) = send("DELETE", joinUrl(baseUrl, path), null)
        return code in 200..299 || code == 404
    }

    /**
     * 确保目录存在（MKCOL）。返回是否**新创建**（405 = 已存在，返回 false）。
     * 父目录缺失时部分服务器（坚果云）不会自动建，调用方需从根逐级建。
     */
    suspend fun ensureDir(dir: String): Boolean {
        val segments = dir.trim('/').split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
        if (segments.isEmpty()) return false
        // CONSTRAINT: 结尾斜杠必须保留（避免 Apache-WebDAV 301 降级），且按层级逐级 MKCOL 以避免父目录缺失返回 409。
        var createdAny = false
        var currentPath = ""
        for (seg in segments) {
            currentPath = if (currentPath.isEmpty()) seg else "$currentPath/$seg"
            val (code, _) = send("MKCOL", joinUrl(baseUrl, currentPath) + "/", null)
            when {
                code in 200..299 -> createdAny = true
                code == 405 -> Unit
                else -> throw WebDavException("MKCOL $currentPath → HTTP $code")
            }
        }
        return createdAny
    }

    /**
     * 测试连接：目录不在就建，再列一次。返回目录下现有备份数。
     * 任何失败抛 [WebDavException]（消息已够 UI 直接展示）。
     */
    suspend fun testConnection(): Int {
        val listing = try {
            list()
        } catch (e: WebDavException) {
            // 列不出来多半是目录没建——建一个再试；仍失败就把原始错误抛出去
            ensureDir(dir)
            list()
        }
        return listing.size
    }

    companion object {
        private val sharedHttp: HttpClient by lazy {
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
        }

        /** appPrefs 里的 WebDAV 配置 key。 */
        const val PREF_URL = "webdav.url"
        const val PREF_USER = "webdav.user"
        const val PREF_PASS = "webdav.pass"

        /** 备份子目录的默认值（可在设置里改；留空 = 直接用配置的地址）。 */
        const val BACKUP_DIR = "Gamanga"

        /** appPrefs 里备份子目录的 key。 */
        const val PREF_DIR = "webdav.dir"

        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop>
            <d:getcontentlength/><d:getlastmodified/><d:resourcetype/>
            </d:prop></d:propfind>
        """.trimIndent()

        /**
         * 解析 PROPFIND 响应（Depth 1）。
         *
         * 按 **localName** 匹配而不是 tagName：不同服务器前缀五花八门
         * （`d:` `D:` `ns0:`，Nextcloud 还有 `x1:`），但 namespace-aware 解析后
         * localName 都是 `response`/`href`/`getcontentlength`。纯函数，测试直接喂 XML。
         */
        fun parsePropfind(xml: String): List<WebDavEntry> {
            // CONSTRAINT: PROPFIND 响应来自远端服务器，必须禁用 DTD 与外部实体防止 XXE 与实体膨胀 DoS。
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isXIncludeAware = false
                isExpandEntityReferences = false
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
            }
            val doc = factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
            val out = ArrayList<WebDavEntry>()
            val all = doc.getElementsByTagName("*")
            for (i in 0 until all.length) {
                val el = all.item(i) as? Element ?: continue
                if (el.localName() != "response") continue
                val descendants = el.descendants()
                val href = descendants.firstOrNull { it.localName() == "href" }?.textContent?.trim()
                    ?: continue
                val size = descendants.firstOrNull { it.localName() == "getcontentlength" }
                    ?.textContent?.trim()?.toLongOrNull() ?: 0L
                val modified = descendants.firstOrNull { it.localName() == "getlastmodified" }
                    ?.textContent?.trim() ?: ""
                // CONSTRAINT: 部分 WebDAV 服务返回目录时不带尾斜杠，必须同时依据 resourcetype/collection 过滤。
                val isCollection = descendants
                    .filter { it.localName() == "resourcetype" }
                    .any { rt -> rt.descendants().any { it.localName() == "collection" } }
                if (isCollection || href.endsWith("/")) continue
                val raw = href.substringAfterLast('/')
                val name = try {
                    java.net.URLDecoder.decode(raw, "UTF-8")
                } catch (_: Exception) {
                    raw
                }
                // 拒绝路径穿越名或带路径分隔符的异常条目
                if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
                    continue
                }
                out += WebDavEntry(name = name, sizeBytes = size, lastModified = modified)
            }
            return out
        }

        /** DOM 无前缀/命名空间前缀通用本地名。 */
        private fun Element.localName(): String {
            val ln = localName
            if (!ln.isNullOrBlank()) return ln
            return tagName.substringAfter(':')
        }

        private fun Element.descendants(): List<Element> {
            val out = ArrayList<Element>()
            val kids = childNodes
            for (i in 0 until kids.length) {
                val n = kids.item(i)
                if (n is Element) {
                    out += n
                    out += n.descendants()
                }
            }
            return out
        }
    }
}

/**
 * 拼接不做 URL 编码的相对路径：过滤空段以及 `.` / `..`，按 `/` 连接。
 * 供 `WebDavClient` 的 `upload`/`download`/`move`/`delete` 传参使用，由内部 `joinUrl` 统一单次编码。
 */
fun joinRelativePath(vararg parts: String): String =
    parts
        .filter { it.isNotBlank() }
        .flatMap { it.trim('/').split('/') }
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .joinToString("/")

/**
 * 拼接 base 与相对路径：base 尾 `/`、parts 首尾 `/` 都容忍，
 * 空 part 跳过。`joinUrl("https://x/dav/", "Gamanga", "a.zip")`
 * → `https://x/dav/Gamanga/a.zip`。
 */
fun joinUrl(base: String, vararg parts: String): String {
    val b = base.trim().trimEnd('/')
    val encodedSegments = parts
        .filter { it.isNotBlank() }
        .flatMap { it.trim('/').split('/') }
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .map { seg ->
            URLEncoder.encode(seg, Charsets.UTF_8).replace("+", "%20")
        }
    val p = encodedSegments.joinToString("/")
    return if (p.isEmpty()) b else "$b/$p"
}

/**
 * **历史**备份文件名：`gamanga_yyyy-MM-dd_HH-mm-ss.zip`（起不再新建）。
 *
 * 现在走覆盖式（`gamanga-latest.zip` 单槽位），这个函数只用于识别/清理老版本留下的
 * 时间戳文件，别再拿它生成新文件名。
 */
fun backupFilename(millis: Long): String {
    val ts = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
        .format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
    return "gamanga_$ts.zip"
}

data class WebDavEntry(
    val name: String,
    val sizeBytes: Long,
    val lastModified: String
)

class WebDavException(message: String) : RuntimeException(message)
