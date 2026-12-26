package app.gamanga.desktop.plugin

import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.MediaRoute
import app.gamanga.desktop.source.routeMediaRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** 插件出站网络与执行资源配额。 */
data class PluginSandboxLimits(
    val maxResponseBytes: Long = 16L * 1024L * 1024L,
    val maxRequestBodyBytes: Int = 4 * 1024 * 1024,
    // CONSTRAINT: Venera 社区插件在搜索扇出或分页拉取章节时单次调用常需数十次网络 Effect，保留有界上限防死循环。
    val maxEffectsPerCall: Int = 256,
    val maxRedirects: Int = 5,
    val defaultCallTimeoutMs: Long = 30_000L,
    val httpTimeoutMs: Long = 20_000L,
    val allowLoopbackForTest: Boolean = false,
)

/**
 * 插件沙箱安全策略：SSRF 防护、媒体协议收敛（仅 `REMOTE_HTTP_ONLY`）与每插件 KV 存储隔离。
 */
object PluginSandboxPolicy {
    val ALLOWED_HTTP_METHODS: Set<String> = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")

    private const val DNS_CACHE_TTL_MS = 60_000L
    private const val NEGATIVE_DNS_CACHE_TTL_MS = 5_000L
    private const val DNS_CACHE_MAX_ENTRIES = 256
    private const val DEFAULT_DNS_TIMEOUT_MS = 10_000L
    private const val DNS_CORE_THREADS = 16
    private const val DNS_MAX_THREADS = 128

    private val COMMON_PUBLIC_SUFFIXES = setOf(
        "co.uk", "org.uk", "ac.uk", "gov.uk",
        "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
        "com.tw", "org.tw", "net.tw",
        "com.hk", "org.hk", "net.hk",
        "co.jp", "ne.jp", "or.jp", "ac.jp",
        "com.au", "net.au", "org.au",
        "co.kr", "or.kr",
        "com.br", "co.in", "com.sg", "co.nz",
        "github.io", "pages.dev", "workers.dev", "vercel.app", "netlify.app",
        "cloudfront.net", "appspot.com", "onrender.com", "herokuapp.com",
        "azurewebsites.net", "s3.amazonaws.com",
    )

    internal fun isPublicOrMultiTenantSuffix(host: String): Boolean {
        val norm = host.trim().lowercase().trimStart('.').trimEnd('.')
        return norm.isEmpty() || '.' !in norm || norm in COMMON_PUBLIC_SUFFIXES
    }

    internal fun invalidateNegativeDns(host: String) {
        val norm = host.trim().lowercase().trimStart('.').trimEnd('.')
        if (norm.isNotEmpty()) negativeDnsCache.remove(norm)
    }

    internal fun resolveRedirectUrl(currentUrl: String, locationHeader: String): String =
        URI(sanitizeUrlForUri(currentUrl)).resolve(sanitizeUrlForUri(locationHeader.trim())).toString()

    internal fun isProxiedRoute(
        sourceId: app.gamanga.desktop.model.SourceId?,
        url: String,
        allowLoopbackForTest: Boolean = false,
    ): Boolean = !allowLoopbackForTest &&
        app.gamanga.desktop.source.Http.resolveRoute(sourceId, url) !is app.gamanga.desktop.source.ResolvedRoute.Direct

    private data class DnsCacheEntry(val addresses: Array<InetAddress>, val expiresAtMs: Long)
    private data class NegativeDnsEntry(val message: String, val expiresAtMs: Long)

    private val dnsCache = ConcurrentHashMap<String, DnsCacheEntry>()
    private val negativeDnsCache = ConcurrentHashMap<String, NegativeDnsEntry>()
    private val inFlightDns = ConcurrentHashMap<String, CompletableFuture<Array<InetAddress>>>()
    // CONSTRAINT: InetAddress.getAllByName is an uninterruptible native OS call; allow burst expansion so stalled
    // domains cannot starve fast domains in a fixed small queue, and cache failures briefly to avoid repeated storms.
    private val dnsExecutor = ThreadPoolExecutor(
        DNS_CORE_THREADS,
        DNS_MAX_THREADS,
        30L,
        TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
    ) { r ->
        Thread(r, "gamanga-ssrf-dns").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    internal fun clearDnsCacheForTest() {
        dnsCache.clear()
        negativeDnsCache.clear()
        inFlightDns.clear()
    }

    internal fun resolveHostCached(
        host: String,
        timeoutMs: Long = DEFAULT_DNS_TIMEOUT_MS,
        dnsLookup: (String) -> Array<InetAddress> = { h -> InetAddress.getAllByName(h) },
    ): Array<InetAddress> {
        val normalizedHost = host.trim().lowercase().trimEnd('.')
        val now = System.currentTimeMillis()
        dnsCache[normalizedHost]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.addresses
            dnsCache.remove(normalizedHost, entry)
        }
        negativeDnsCache[normalizedHost]?.let { neg ->
            if (now < neg.expiresAtMs) {
                throw SecurityException(neg.message)
            }
            negativeDnsCache.remove(normalizedHost, neg)
        }
        val future = inFlightDns.computeIfAbsent(normalizedHost) { key ->
            val created = try {
                CompletableFuture.supplyAsync({ dnsLookup(key) }, dnsExecutor)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                CompletableFuture.completedFuture(dnsLookup(key))
            }
            created.whenComplete { resolvedAddrs, err ->
                inFlightDns.remove(key, created)
                // CONSTRAINT: Backfill positive DNS cache when a slow lookup finishes after caller timeout
                // so subsequent refreshes hit cache immediately instead of timing out repeatedly.
                if (err == null && resolvedAddrs != null && resolvedAddrs.isNotEmpty()) {
                    val doneAt = System.currentTimeMillis()
                    putPositiveDns(key, resolvedAddrs, doneAt)
                    negativeDnsCache.remove(key)
                }
            }
            created
        }
        val addresses = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            inFlightDns.remove(normalizedHost, future)
            // Do not cache transient timeouts negatively so an immediate retry can succeed.
            throw SecurityException("插件请求主机解析超时（$normalizedHost）", e)
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause ?: e
            val msg = "插件请求主机解析失败（$normalizedHost）：${cause.message}"
            putNegativeDns(normalizedHost, msg, System.currentTimeMillis())
            throw SecurityException(msg, cause)
        }
        putPositiveDns(normalizedHost, addresses, System.currentTimeMillis())
        negativeDnsCache.remove(normalizedHost)
        return addresses
    }

    private fun putPositiveDns(host: String, addresses: Array<InetAddress>, nowMs: Long) {
        if (dnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
            dnsCache.entries.removeIf { it.value.expiresAtMs <= nowMs }
            if (dnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
                dnsCache.clear()
            }
        }
        dnsCache[host] = DnsCacheEntry(addresses, nowMs + DNS_CACHE_TTL_MS)
    }

    private fun putNegativeDns(host: String, message: String, nowMs: Long) {
        if (negativeDnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
            negativeDnsCache.entries.removeIf { it.value.expiresAtMs <= nowMs }
            if (negativeDnsCache.size >= DNS_CACHE_MAX_ENTRIES) {
                negativeDnsCache.clear()
            }
        }
        negativeDnsCache[host] = NegativeDnsEntry(message, nowMs + NEGATIVE_DNS_CACHE_TTL_MS)
    }

    /** 异步版 SSRF 校验：显式切至 Dispatchers.IO 执行带短 TTL 缓存与超时控制的 DNS 解析，避免阻塞调用方协程线程。 */
    suspend fun validateOutboundHttpUrlAsync(
        rawUrl: String,
        allowLoopbackForTest: Boolean = false,
        dnsTimeoutMs: Long = DEFAULT_DNS_TIMEOUT_MS,
        skipDnsForProxy: Boolean = false,
        dnsResolver: ((String) -> Array<InetAddress>)? = null,
    ): String {
        if (skipDnsForProxy && dnsResolver == null) {
            return validateOutboundHttpUrl(
                rawUrl = rawUrl,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = true,
            )
        }
        return withContext(Dispatchers.IO) {
            val effectiveResolver = dnsResolver ?: { host -> resolveHostCached(host, dnsTimeoutMs) }
            validateOutboundHttpUrl(
                rawUrl = rawUrl,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = skipDnsForProxy,
                dnsResolver = effectiveResolver,
            )
        }
    }

    /**
     * 仅做 Cookie 目标 URL 的语法与主机安全性校验，不触发本机 DNS 解析（纯内存 Cookie 读写专用）。
     */
    fun validateCookieTargetUrlSyntax(
        rawUrl: String,
        allowLoopbackForTest: Boolean = false,
    ): String = validateOutboundHttpUrl(
        rawUrl = rawUrl,
        allowLoopbackForTest = allowLoopbackForTest,
        skipDnsForProxy = true,
    )

    /**
     * 校验插件发起的出站 HTTP(S) URL：
     * - 仅允许 `http://` 与 `https://`，拒绝 `file:`/`ftp:`/`javascript:`/`data:` 等非 HTTP 协议；
     * - 拒绝 URL 内嵌 userinfo；
     * - 拒绝环回、私网、链路本地（含云元数据网段）、组播、CGNAT 及 IPv6 ULA/NAT64 地址，
     *   防止第三方脚本探测宿主内网或本地服务（测试模式仅可显式放行 loopback）。
     *
     * // CONSTRAINT: JDK HttpClient does not expose a custom DNS resolver hook; pre-flight DNS
     * // validation here plus per-hop redirect re-validation and ExplicitOnly auth headers bound SSRF risk.
     * // When `skipDnsForProxy` is true, the caller guarantees traffic routes via an HTTP/SOCKS5 proxy
     * // that performs remote resolution; syntax and IP-literal SSRF checks still run unconditionally.
     */
    fun validateOutboundHttpUrl(
        rawUrl: String,
        allowLoopbackForTest: Boolean = false,
        skipDnsForProxy: Boolean = false,
        dnsResolver: (String) -> Array<InetAddress> = { host -> resolveHostCached(host) },
    ): String {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "插件请求 URL 不能为空" }
        val sanitized = sanitizeUrlForUri(trimmed)
        val uri = try {
            URI(sanitized)
        } catch (e: Exception) {
            throw SecurityException("插件请求 URL 格式非法：${e.message}")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw SecurityException("插件仅允许访问 http/https 协议，已拒绝：$scheme")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            throw SecurityException("插件请求禁止在 URL 中嵌入认证信息")
        }
        val host = uri.host?.trim()?.lowercase()?.trimEnd('.')
            ?.takeIf { it.isNotEmpty() }
            ?: throw SecurityException("插件请求 URL 缺少有效主机名")

        val isLocalDomain = host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal")
        if (isLocalDomain && !allowLoopbackForTest) {
            throw SecurityException("插件请求禁止访问本地或内网域名：$host")
        }

        if (skipDnsForProxy) {
            if (!isSafeExternalUrlSyntax(sanitized, allowLoopbackForTest)) {
                throw SecurityException("插件请求命中禁访地址或非法主机：$host")
            }
            return sanitized
        }

        val resolved = try {
            dnsResolver(host)
        } catch (e: Exception) {
            val detail = e.message.orEmpty()
            if (detail.startsWith("插件请求主机解析超时") || detail.startsWith("插件请求主机解析失败")) {
                throw SecurityException(detail, e)
            }
            throw SecurityException("插件请求主机解析失败（$host）：$detail", e)
        }
        if (resolved.isEmpty()) {
            throw SecurityException("插件请求主机无有效 IP 解析记录：$host")
        }
        for (addr in resolved) {
            if (isForbiddenAddress(addr, allowLoopbackForTest)) {
                throw SecurityException("插件请求命中 SSRF 禁访地址段（$host -> ${addr.hostAddress}）")
            }
        }
        return sanitized
    }

    /** 校验重定向目标并支持相对 Location 解析。 */
    fun resolveAndValidateRedirect(
        currentUrl: String,
        locationHeader: String,
        allowLoopbackForTest: Boolean = false,
        skipDnsForProxy: Boolean = false,
        dnsResolver: (String) -> Array<InetAddress> = { host -> resolveHostCached(host) },
    ): String {
        val resolved = try {
            resolveRedirectUrl(currentUrl, locationHeader)
        } catch (e: Exception) {
            throw SecurityException("插件重定向地址非法：${e.message}")
        }
        return validateOutboundHttpUrl(resolved, allowLoopbackForTest, skipDnsForProxy, dnsResolver)
    }

    // CONSTRAINT: Community scripts frequently build query strings with unencoded brackets or
    // spaces (e.g. `includes[]=cover_art&title=one piece`). Percent-encode only the path/query/
    // fragment tail so scheme and authority parsing for SSRF validation remain untouched.
    internal fun sanitizeUrlForUri(rawUrl: String): String {
        val schemeEnd = rawUrl.indexOf("://")
        val splitIdx = if (schemeEnd >= 0) {
            val afterAuthority = schemeEnd + 3
            val delim = rawUrl.indexOfAny(charArrayOf('/', '?', '#'), startIndex = afterAuthority)
            if (delim < 0) return rawUrl else delim
        } else {
            0
        }
        val tail = rawUrl.substring(splitIdx)
        var needsEncode = false
        var scanIdx = 0
        while (scanIdx < tail.length) {
            val cp = tail.codePointAt(scanIdx)
            if (needsPercentEncodeInUriTail(cp)) {
                needsEncode = true
                break
            }
            scanIdx += Character.charCount(cp)
        }
        if (!needsEncode) return rawUrl
        val hex = "0123456789ABCDEF"
        val sb = StringBuilder(rawUrl.length + 16)
        sb.append(rawUrl, 0, splitIdx)
        var pos = 0
        while (pos < tail.length) {
            val cp = tail.codePointAt(pos)
            val charCount = Character.charCount(cp)
            if (needsPercentEncodeInUriTail(cp)) {
                val utf8 = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                for (b in utf8) {
                    sb.append('%')
                    sb.append(hex[(b.toInt() ushr 4) and 0x0F])
                    sb.append(hex[b.toInt() and 0x0F])
                }
            } else {
                sb.append(tail, pos, pos + charCount)
            }
            pos += charCount
        }
        return sb.toString()
    }

    private fun needsPercentEncodeInUriTail(cp: Int): Boolean {
        if (cp <= 0x20 || cp >= 0x7F) return true
        return when (cp.toChar()) {
            '[', ']', '{', '}', '|', '\\', '^', '`', '<', '>', '"' -> true
            else -> false
        }
    }

    /**
     * 纯同步外部 HTTP(S) URL 安全语法校验（不触发 DNS 解析，适合清单裁剪与 UI 渲染门控）。
     * 拒绝非 HTTP/HTTPS、userinfo、控制字符、本地域名及私网/环回/保留 IP 字面量。
     */
    fun isSafeExternalUrlSyntax(
        rawUrl: String?,
        allowLoopbackForTest: Boolean = false,
    ): Boolean {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return false
        val sanitized = sanitizeUrlForUri(trimmed)
        val uri = runCatching { URI(sanitized) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (!uri.rawUserInfo.isNullOrEmpty()) return false
        val host = uri.host?.trim()?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return false
        // Reject IPv6 zone IDs and non-standard numeric/hex/octal IPv4 encodings.
        if (host.contains('%')) return false
        val isLocalDomain = host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal")
        if (isLocalDomain && !allowLoopbackForTest) return false
        val bareHost = host.removePrefix("[").removeSuffix("]")
        if (bareHost.contains(':')) {
            val isStrictIpv6 = bareHost.all {
                it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.'
            }
            if (!isStrictIpv6) return false
            val addr = parseIpLiteralOrNull(bareHost) ?: return false
            if (isForbiddenAddress(addr, allowLoopbackForTest)) return false
            return true
        }
        val labels = bareHost.split('.')
        val looksLikeHexOrNumericIp = labels.all { label ->
            label.isNotEmpty() && (
                label.all { it in '0'..'9' } ||
                    (label.startsWith("0x") && label.length > 2 && label.substring(2).all { it in '0'..'9' || it in 'a'..'f' })
                )
        }
        if (looksLikeHexOrNumericIp) {
            val addr = parseIpLiteralOrNull(bareHost) ?: return false
            if (isForbiddenAddress(addr, allowLoopbackForTest)) return false
        }
        return true
    }

    /** 仅解析 IPv4 / IPv6 数字字面量，不触发 DNS 查询。 */
    private fun parseIpLiteralOrNull(host: String): InetAddress? {
        if (host.contains(':')) {
            return runCatching { InetAddress.getByName(host) }.getOrNull()
        }
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    /**
     * 强制按 [MediaAccess.REMOTE_HTTP_ONLY] 过滤插件返回的封面或章节图 URL，
     * 阻断任何 `file:`、`local-archive:` 或 `webdav:` 路径注入。
     */
    fun sanitizeMediaUrl(rawUrl: String?): String? {
        return when (val route = routeMediaRef(rawUrl, MediaAccess.REMOTE_HTTP_ONLY)) {
            is MediaRoute.HttpUrl -> route.url
            else -> null
        }
    }

    /**
     * 先基于插件站点 [baseUrl] 解析相对媒体路径（如 `//cdn/...`、`/uploads/...`），
     * 再统一经 [sanitizeMediaUrl] 强制执行 [MediaAccess.REMOTE_HTTP_ONLY]。
     */
    fun resolveAndSanitizeMediaUrl(rawUrl: String?, baseUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        sanitizeMediaUrl(trimmed)?.let { return it }
        val base = baseUrl?.trim()?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: return null
        val candidate = when {
            trimmed.startsWith("//") -> {
                val scheme = if (base.startsWith("http://", ignoreCase = true)) "http:" else "https:"
                sanitizeUrlForUri(scheme + trimmed)
            }
            trimmed.contains("://") ||
                trimmed.startsWith("file:", ignoreCase = true) ||
                trimmed.startsWith("data:", ignoreCase = true) ||
                trimmed.startsWith("javascript:", ignoreCase = true) ||
                trimmed.startsWith("local-archive:", ignoreCase = true) ||
                trimmed.startsWith("webdav:", ignoreCase = true) -> return null
            else -> runCatching {
                URI(sanitizeUrlForUri(base)).resolve(sanitizeUrlForUri(trimmed)).toASCIIString()
            }.getOrNull() ?: return null
        }
        return sanitizeMediaUrl(candidate)
    }

    internal fun isForbiddenAddress(addr: InetAddress, allowLoopbackForTest: Boolean): Boolean {
        if (addr.isLoopbackAddress) return !allowLoopbackForTest
        if (addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress) {
            return true
        }
        val bytes = addr.address
        if (addr is Inet4Address && bytes.size == 4) {
            return isForbiddenIpv4Bytes(bytes)
        }
        if (addr is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // IPv6 ULA fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // RFC 6666 Discard-Only 100::/64
            if (b0 == 0x01 && b1 == 0x00 && (2..7).all { bytes[it].toInt() == 0 }) return true
            // RFC 3056 IPv6 6to4 2002::/16
            if (b0 == 0x20 && b1 == 0x02) return true
            // RFC 4380 Teredo 2001:0000::/32
            if (b0 == 0x20 && b1 == 0x01 && bytes[2].toInt() == 0 && bytes[3].toInt() == 0) return true
            // RFC 8215 local-use NAT64 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B &&
                bytes[4].toInt() == 0 &&
                bytes[5].toInt() == 1
            ) {
                return true
            }
            // Deprecated IPv4-compatible IPv6 ::/96 (excluding ::1 handled above)
            if ((0..11).all { bytes[it].toInt() == 0 }) return true
            // IPv4-mapped IPv6 ::ffff:0:0/96
            val isMapped = (0..9).all { bytes[it].toInt() == 0 } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            if (isMapped) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                if (v4[0].toInt() and 0xFF == 127) return !allowLoopbackForTest
                return isForbiddenIpv4Bytes(v4)
            }
            // NAT64 well-known prefix 64:ff9b::/96 embedding IPv4 in low 32 bits
            val isNat64 = (bytes[0].toInt() and 0xFF) == 0x00 &&
                (bytes[1].toInt() and 0xFF) == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B &&
                (4..11).all { bytes[it].toInt() == 0 }
            if (isNat64) {
                val v4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                if (v4[0].toInt() and 0xFF == 127) return !allowLoopbackForTest
                return isForbiddenIpv4Bytes(v4)
            }
        }
        return false
    }

    private fun isForbiddenIpv4Bytes(b: ByteArray): Boolean {
        val o0 = b[0].toInt() and 0xFF
        val o1 = b[1].toInt() and 0xFF
        val o2 = b[2].toInt() and 0xFF
        // RFC 1122 "this network"
        if (o0 == 0) return true
        // RFC 6598 CGNAT
        if (o0 == 100 && o1 in 64..127) return true
        // RFC 3927 link-local / cloud metadata
        if (o0 == 169 && o1 == 254) return true
        // RFC 6890 IETF protocol assignments
        if (o0 == 192 && o1 == 0 && o2 == 0) return true
        // RFC 5737 documentation ranges (TEST-NET-1/2/3)
        if (o0 == 192 && o1 == 0 && o2 == 2) return true
        if (o0 == 198 && o1 == 51 && o2 == 100) return true
        if (o0 == 203 && o1 == 0 && o2 == 113) return true
        // RFC 2544 benchmarking & RFC 1112 reserved
        if (o0 == 198 && (o1 == 18 || o1 == 19)) return true
        if (o0 >= 240) return true
        return false
    }
}

/** 每插件逻辑隔离的键值存储接口（用于 `ComicSource.loadData` / `saveData` / `loadSetting`）。 */
interface PluginKvStore {
    fun get(key: String): JsonElement?
    fun set(key: String, value: JsonElement)
    fun delete(key: String)
    fun snapshot(): Map<String, JsonElement>
}

/** 带键数量、单值字节与总容量上限的内存 KV 存储（默认用于隔离沙箱与单元测试）。 */
class InMemoryPluginKvStore(
    private val maxKeys: Int = 512,
    private val maxValueBytes: Int = 64 * 1024,
    private val maxTotalBytes: Int = 4 * 1024 * 1024,
) : PluginKvStore {
    private val map = ConcurrentHashMap<String, JsonElement>()
    private val byteSizes = ConcurrentHashMap<String, Int>()
    private val lock = Any()
    private var totalBytes = 0

    override fun get(key: String): JsonElement? = map[normalizeKey(key)]

    override fun set(key: String, value: JsonElement) {
        val k = normalizeKey(key)
        val newBytes = value.toString().toByteArray(Charsets.UTF_8).size
        require(newBytes <= maxValueBytes) { "插件存储单值超过上限（$maxValueBytes 字节）" }
        synchronized(lock) {
            val prevBytes = byteSizes[k] ?: 0
            if (!map.containsKey(k) && map.size >= maxKeys) {
                throw IllegalStateException("插件存储键数量超过上限（$maxKeys）")
            }
            val nextTotal = totalBytes - prevBytes + newBytes
            if (nextTotal > maxTotalBytes) {
                throw IllegalStateException("插件存储总容量超过上限（$maxTotalBytes 字节）")
            }
            map[k] = value
            byteSizes[k] = newBytes
            totalBytes = nextTotal
        }
    }

    override fun delete(key: String) {
        val k = normalizeKey(key)
        synchronized(lock) {
            map.remove(k)
            val prev = byteSizes.remove(k) ?: 0
            totalBytes = (totalBytes - prev).coerceAtLeast(0)
        }
    }

    override fun snapshot(): Map<String, JsonElement> = synchronized(lock) {
        map.toMap()
    }

    private fun normalizeKey(key: String): String {
        val k = key.trim()
        require(k.isNotEmpty() && k.length <= 256) { "插件存储键长度非法" }
        return k
    }
}
