package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/** 单个漫画源的代理工作模式。 */
enum class SourceProxyMode {
    /** 跟随全局代理开关与服务器配置。 */
    FOLLOW_GLOBAL,

    /** 忽略全局代理，强制直连。 */
    DIRECT,

    /** 使用该源独立的代理地址与协议（忽略全局代理）。 */
    CUSTOM,
}

/** 单个源的代理配置。 */
data class SourceProxyConfig(
    val mode: SourceProxyMode = SourceProxyMode.FOLLOW_GLOBAL,
    val host: String? = null,
    val port: Int = 0,
    val protocol: String = "HTTP",
) {
    val isCustomValid: Boolean
        get() = mode == SourceProxyMode.CUSTOM && !host.isNullOrBlank() && port in 1..65535
}

/** 已解析的可执行代理端点。 */
data class ProxyEndpoint(
    val host: String,
    val port: Int,
    val protocol: String,
)

/**
 * 源站 HTTP 底座（M3）。
 *
 * 用 JDK 自带的 [HttpClient]，不引第三方网络库——需求只有 GET/POST JSON，
 * 少一个依赖少一份体积。内容请求使用可取消的异步传输，
 * 上层取消任务时同时取消对应请求；探活保留独立短超时。
 *
 * **HTTP 代理（增强）**全局开关 + 协议（HTTP / SOCKS5）
 * + 每个源独立开关。[proxyPolicy] 决定「这个源走不走代理」——默认全部跟随
 * 全局；设置页里可按源单独关（比如只用代理访问 Komiic，G社 直连更快）。
 * 启动时由 Main.kt 从 appPrefs 恢复配置。内嵌浏览器（CEF）的代理另由
 * CefRuntime 启动参数注入。
 */
object Http {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"

    /** 全局代理原子快照，避免并发读写时出现多字段撕裂。 */
    @Volatile
    private var globalProxy: ProxyConfig = ProxyConfig(false, null, 0, "HTTP")

    /**
     * 每个源是否走代理（per-source 独立开关）。
     * 返回 false = 该源直连，忽略全局开关。默认全部走（跟随全局）。
     */
    @Volatile
    var proxyPolicy: (SourceType) -> Boolean = { true }

    @Volatile
    private var sourceProxyOverrides: Map<SourceType, SourceProxyConfig> = emptyMap()

    private val proxyClients = ConcurrentHashMap<ProxyEndpoint, HttpClient>()

    private val directClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    /** 代理端口 TCP 连通性检查的超时（够本地代理软件响应，又不至于让用户干等）。 */
    private const val PROXY_TCP_TIMEOUT_MS = 3_000

    /** 经代理连目标端口的超时。 */
    private const val PROXY_PROBE_TIMEOUT_MS = 8_000

    /** 当前代理配置快照（CEF 启动参数 / 设置页展示用）。 */
    data class ProxyConfig(
        val enabled: Boolean,
        val host: String?,
        val port: Int,
        val protocol: String,
    )

    fun currentProxy(): ProxyConfig = globalProxy

    fun configureSourceProxies(overrides: Map<SourceType, SourceProxyConfig>) {
        sourceProxyOverrides = overrides
        proxyPolicy = { type ->
            val cfg = overrides[type]
            cfg == null || cfg.mode != SourceProxyMode.DIRECT
        }
        pruneStaleProxyClients()
    }

    /** 配置/清除代理（设置页保存时调；启动时由 Main.kt 从 pref 恢复）。 */
    fun configureProxy(enabled: Boolean, host: String?, port: Int, protocol: String = "HTTP") {
        val normalized = normalizeProtocol(protocol)
        val cleanHost = host?.trim()?.ifBlank { null }
        val active = enabled && cleanHost != null && port in 1..65535
        globalProxy = ProxyConfig(active, cleanHost, port, normalized)
        pruneStaleProxyClients()
        AppLog.i(
            "Proxy",
            if (active) "enabled ${normalized}://${cleanHost}:$port" else "disabled"
        )
    }

    private fun pruneStaleProxyClients() {
        val activeEndpoints = buildSet {
            val g = globalProxy
            if (g.enabled && !g.host.isNullOrBlank() && g.port in 1..65535) {
                add(ProxyEndpoint(g.host, g.port, g.protocol))
            }
            sourceProxyOverrides.values.forEach { cfg ->
                if (cfg.isCustomValid) {
                    add(ProxyEndpoint(cfg.host!!.trim(), cfg.port, normalizeProtocol(cfg.protocol)))
                }
            }
        }
        proxyClients.keys.toList().forEach { ep ->
            if (ep !in activeEndpoints) {
                proxyClients.remove(ep)?.let { old -> runCatching { old.shutdown() } }
            }
        }
    }

    /** 按协议造 ProxySelector：HTTP 用 JDK 内置；SOCKS5 自定义（HttpClient 认 SOCKS 类型的 selector）。 */
    private fun proxySelectorFor(host: String, port: Int, protocol: String): ProxySelector =
        when (protocol.uppercase()) {
            "SOCKS5", "SOCKS" -> object : ProxySelector() {
                private val socks = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                override fun select(uri: URI?): List<Proxy> = listOf(socks)
                override fun connectFailed(uri: URI?, sa: SocketAddress?, e: IOException?) {}
            }
            else -> ProxySelector.of(InetSocketAddress(host, port))
        }

    private fun clientForEndpoint(endpoint: ProxyEndpoint): HttpClient =
        proxyClients.computeIfAbsent(endpoint) { ep ->
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .proxy(proxySelectorFor(ep.host, ep.port, ep.protocol))
                .build()
        }

    /** 解析当前请求应使用的代理端点（自建局域网源自动绕过全局代理直连）。 */
    private fun resolveEffectiveProxyEndpoint(type: SourceType?, url: String? = null): ProxyEndpoint? {
        val cfg = type?.let { sourceProxyOverrides[it] }
        val isSelfHosted = type in setOf(SourceType.KOMGA, SourceType.KAVITA, SourceType.OPDS)
        if (isSelfHosted &&
            (cfg == null || cfg.mode == SourceProxyMode.FOLLOW_GLOBAL) &&
            url != null &&
            isPrivateOrLocalHost(url)
        ) {
            return null
        }
        return resolveSourceProxy(
            type = type,
            global = currentProxy(),
            overrides = sourceProxyOverrides,
            legacyFollowGlobal = proxyPolicy,
        )
    }

    /** 按源选 client：仅用于 HTTP 代理或直连；SOCKS5 由 [sendViaSocks5] 接管以避免 JDK HttpClient 静默直连。 */
    internal fun resolveClient(type: SourceType?, url: String? = null): HttpClient {
        val endpoint = resolveEffectiveProxyEndpoint(type, url)
        return endpoint?.let(::clientForEndpoint) ?: directClient
    }

    private fun clientFor(type: SourceType?, url: String? = null): HttpClient = resolveClient(type, url)

    private data class Socks5DetailedResponse(
        val status: Int,
        val bytes: ByteArray,
        val etag: String?,
    )

    /**
     * 通过原生 HttpURLConnection + Proxy.Type.SOCKS 执行可取消请求。
     *
     * CONSTRAINT: JDK java.net.http.HttpClient（JDK-8214516）不支持 SOCKS 代理并会静默回退直连，
     * 因此所有 SOCKS5 通道必须走 HttpURLConnection(Proxy.Type.SOCKS)，严禁静默绕过代理。
     */
    private suspend fun sendViaSocks5(
        endpoint: ProxyEndpoint,
        url: String,
        headers: Map<String, String>,
        body: String?,
        type: SourceType?,
        timeoutMillis: Long,
        discardBody: Boolean = false,
    ): Pair<Int, ByteArray> {
        val detailed = sendViaSocks5Detailed(endpoint, url, headers, body, type, timeoutMillis, discardBody)
        return detailed.status to detailed.bytes
    }

    private suspend fun sendViaSocks5Detailed(
        endpoint: ProxyEndpoint,
        url: String,
        headers: Map<String, String>,
        body: String?,
        type: SourceType?,
        timeoutMillis: Long,
        discardBody: Boolean = false,
    ): Socks5DetailedResponse {
        val mergedHeaders = buildMergedHeaders(url, headers, type)
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(endpoint.host, endpoint.port))
        return withContext(Dispatchers.IO) {
            var currentUrl = url
            var currentMethod = if (body == null) "GET" else "POST"
            var currentBody = body
            var currentHeaders = mergedHeaders
            val connTimeout = timeoutMillis.coerceAtMost(15_000L).toInt().coerceAtLeast(1_000)
            val readTimeout = timeoutMillis.toInt().coerceAtLeast(1_000)
            var redirects = 0
            while (true) {
                val conn = (URI.create(currentUrl).toURL().openConnection(proxy) as java.net.HttpURLConnection)
                val step = coroutineScope {
                    val cancelDisconnect = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            runCatching { conn.disconnect() }
                        }
                    }
                    try {
                        conn.instanceFollowRedirects = false
                        conn.connectTimeout = connTimeout
                        conn.readTimeout = readTimeout
                        conn.requestMethod = currentMethod
                        currentHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                        if (currentBody != null) {
                            conn.doOutput = true
                            val payload = currentBody.toByteArray(Charsets.UTF_8)
                            conn.outputStream.use { it.write(payload) }
                        }
                        val status = conn.responseCode
                        val loc = if (status in setOf(301, 302, 303, 307, 308) && redirects < 5) {
                            conn.getHeaderField("Location")?.trim().orEmpty()
                        } else {
                            ""
                        }
                        if (loc.isNotEmpty()) {
                            Triple(status, ByteArray(0) to null, loc)
                        } else {
                            val respEtag = conn.getHeaderField("ETag")?.trim()?.takeIf { it.isNotEmpty() }
                            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                            val bytes = if (discardBody) {
                                runCatching { stream?.use { it.transferTo(java.io.OutputStream.nullOutputStream()) } }
                                ByteArray(0)
                            } else {
                                stream?.use { it.readBytes() } ?: ByteArray(0)
                            }
                            Triple(status, bytes to respEtag, "")
                        }
                    } catch (e: Throwable) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        throw e
                    } finally {
                        cancelDisconnect.cancel()
                        runCatching { conn.disconnect() }
                    }
                }
                val (status, payloadPair, loc) = step
                val (bytes, respEtag) = payloadPair
                if (loc.isNotEmpty()) {
                    val nextUri = runCatching { URI.create(currentUrl).resolve(loc) }.getOrNull()
                        ?: return@withContext Socks5DetailedResponse(status, ByteArray(0), respEtag)
                    val nextUrl = nextUri.toString()
                    // 遵循 Redirect.NORMAL：仅允许 http/https 且拒绝 https -> http 降级重定向
                    val curScheme = URI.create(currentUrl).scheme?.lowercase()
                    val nextScheme = nextUri.scheme?.lowercase()
                    if ((nextScheme != "http" && nextScheme != "https") ||
                        (curScheme == "https" && nextScheme == "http")
                    ) {
                        return@withContext Socks5DetailedResponse(status, ByteArray(0), respEtag)
                    }
                    if (!isSameOriginUrl(currentUrl, nextUrl)) {
                        currentHeaders = currentHeaders.filterKeys { k ->
                            !k.equals("Authorization", ignoreCase = true) &&
                                !k.equals("X-API-Key", ignoreCase = true) &&
                                !k.equals("Cookie", ignoreCase = true)
                        }
                    }
                    if (status == 303 || (status in setOf(301, 302) && currentMethod == "POST")) {
                        currentMethod = "GET"
                        currentBody = null
                    }
                    currentUrl = nextUrl
                    redirects++
                    continue
                }
                return@withContext Socks5DetailedResponse(status, bytes, respEtag)
            }
            @Suppress("UNREACHABLE_CODE")
            Socks5DetailedResponse(0, ByteArray(0), null)
        }
    }

    /**
     * 测试代理连通性（设置页「测试连接」按钮，；重做）。
     *
     * ## 为什么重做：填个连不通的 IP 也会「通过」
     *
     * 报「输入一个连不通的 IP 和端口，点测试竟然通过了」。
     * 实测（JDK 21，`tools/jdk-21.0.12.1+1`）根因是 **JDK 的 `HttpClient` 对 SOCKS 代理不可靠**：
     * 同样不可达的地址，HTTP 协议稳定报 `HttpConnectTimeoutException`，
     * 而 SOCKS 协议有时**直接绕过代理走直连**（返回 204），于是「代理根本连不上」被判成通过。
     *
     * 所以现在的判据分两步，且**第一步与协议无关**：
     * 1. [probeEndpoint]：先对 `host:port` 做一次 TCP 连接。连不上就直接失败——
     *    这一步才是用户要的「这个代理 IP 到底通不通」。
     * 2. [probeThroughProxy]：再验证「经这个代理能出网」。
     *    HTTP 走 `HttpClient`；**SOCKS5 改用原生 `Socket(Proxy.Type.SOCKS)`**
     *    （实测这条路径严格遵守代理，不会偷偷直连）。
     *
     * **协议填错是最常见的失败原因**（代理软件常把 SOCKS5 与 HTTP 分在不同端口，如 1081 只开
     * SOCKS5、2081 只开 HTTP）。主协议失败时会用另一种协议再试一次，能通就直接告诉用户
     * 该把协议切成哪个，而不是甩一句「HTTP connect timed out」。
     *
     * @return null = 连通；非 null = 失败原因（直接展示给用户）。
     */
    fun testProxyConnection(host: String, port: Int, protocol: String): String? {
        val h = host.trim()
        if (h.isBlank()) return "地址为空"
        if (port !in 1..65535) return "端口无效：$port"
        // ① 代理端口本身通不通（与协议无关，也是用户最想看到的那一条）
        probeEndpoint(h, port)?.let { return it }
        val chosen = normalizeProtocol(protocol)
        val failure = probeThroughProxy(h, port, chosen)
        if (failure == null) return null
        val other = if (chosen == "SOCKS5") "HTTP" else "SOCKS5"
        if (probeThroughProxy(h, port, other) == null) {
            return "这个端口其实是 $other 代理，协议请切成 $other（当前选的是 $chosen）"
        }
        return failure
    }

    private fun normalizeProtocol(protocol: String): String =
        if (protocol.uppercase() in setOf("SOCKS5", "SOCKS")) "SOCKS5" else "HTTP"

    /** 代理端口的 TCP 连通性：null = 连得上，非 null = 失败原因（带排错提示）。 */
    private fun probeEndpoint(host: String, port: Int): String? {
        val started = System.currentTimeMillis()
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), PROXY_TCP_TIMEOUT_MS)
            AppLog.i("Proxy", "endpoint ok $host:$port ${System.currentTimeMillis() - started}ms")
            null
        } catch (e: Throwable) {
            AppLog.w("Proxy", "endpoint unreachable $host:$port", e)
            "连不上代理 $host:$port（${describe(e)}）—— 确认代理软件已开启、地址端口没填错"
        } finally {
            runCatching { socket.close() }
        }
    }

    /** 用指定协议探一次；null = 通，非 null = 失败原因。 */
    private fun probeThroughProxy(host: String, port: Int, protocol: String): String? =
        if (protocol == "SOCKS5") probeSocks(host, port) else probeHttp(host, port)

    /**
     * SOCKS5：用原生 socket 经代理连一个目标端口。
     *
     * **不用 `HttpClient`**：实测 JDK 的 HttpClient 遇到 SOCKS 会时好时坏地直连（见上面的说明），
     * 那样「代理通不通」就测不出来了。`Socket(Proxy.Type.SOCKS)` 是 JDK 里唯一稳定走 SOCKS 的路径。
     * 目标用 `createUnresolved`：DNS 交给代理去解，避免本机 DNS 污染导致误判。
     */
    private fun probeSocks(host: String, port: Int): String? = try {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
        Socket(proxy).use { s ->
            s.connect(InetSocketAddress.createUnresolved("www.google.com", 443), PROXY_PROBE_TIMEOUT_MS)
        }
        null
    } catch (e: Throwable) {
        AppLog.w("Proxy", "socks probe failed $host:$port", e)
        "经 SOCKS5 代理连不出去（${describe(e)}）"
    }

    /** HTTP：走 `HttpClient` + `ProxySelector`（JDK 对 HTTP 代理是可靠的）。 */
    private fun probeHttp(host: String, port: Int): String? = try {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .proxy(proxySelectorFor(host, port, "HTTP"))
            .build()
            .use { client ->
                val targets = listOf("https://www.google.com/generate_204", "https://api.bgm.tv/")
                var last: String? = null
                for (url in targets) {
                    val resp = client.send(
                        HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(10))
                            .header("User-Agent", UA)
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.ofString()
                    )
                    if (resp.statusCode() in 200..299) return null
                    last = "代理返回 HTTP ${resp.statusCode()}（$url）"
                }
                last
            }
    } catch (e: Throwable) {
        AppLog.w("Proxy", "http probe failed $host:$port", e)
        "经 HTTP 代理连不出去（${describe(e)}）"
    }

    /** 把异常翻成人话（超时/拒绝/域名解析不了，用户能据此改配置）。 */
    private fun describe(e: Throwable): String = when (e) {
        is java.net.SocketTimeoutException -> "连接超时"
        is java.net.ConnectException -> "端口拒绝连接"
        is java.net.UnknownHostException -> "地址解析不了"
        is javax.net.ssl.SSLException -> "SSL 握手失败"
        else -> e.message?.take(80) ?: (e::class.simpleName ?: "未知错误")
    }

    data class ConditionalTextResponse(
        val status: Int,
        val body: String,
        val etag: String?,
    )

    /** GET 文本（支持 If-None-Match 条件请求，304 正常返回且不抛异常）。 */
    internal suspend fun getTextConditional(
        url: String,
        headers: Map<String, String> = emptyMap(),
        etag: String? = null,
        sourceType: SourceType? = null,
        timeoutMillis: Long = 15_000L,
    ): ConditionalTextResponse {
        val merged = if (!etag.isNullOrBlank()) headers + ("If-None-Match" to etag.trim()) else headers
        val resolvedType = sourceType ?: inferSourceType(url, merged)
        RateLimiterRegistry.acquire(resolvedType)
        val socks = resolveEffectiveProxyEndpoint(resolvedType, url)?.takeIf { it.protocol == "SOCKS5" }
        if (socks != null) {
            return withTransferDeadline(timeoutMillis) {
                val res = sendViaSocks5Detailed(socks, url, merged, null, resolvedType, timeoutMillis)
                if (res.status == 304) {
                    return@withTransferDeadline ConditionalTextResponse(304, "", res.etag ?: etag)
                }
                val text = res.bytes.decodeToString()
                if (res.status !in 200..299 || res.status == 210) {
                    throw HttpException(url, res.status, text.take(300))
                }
                ConditionalTextResponse(res.status, text, res.etag)
            }
        }
        return withTransferDeadline(timeoutMillis) {
            kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                val request = buildRequest(url, merged, null, resolvedType, Duration.ofMillis(timeoutMillis))
                val future = clientFor(resolvedType, url).sendAsync(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
                continuation.invokeOnCancellation { future.cancel(true) }
                future.whenComplete { response, error ->
                    if (error != null) {
                        continuation.resumeWith(Result.failure(error.cause ?: error))
                        return@whenComplete
                    }
                    val status = response.statusCode()
                    val respEtag = response.headers().firstValue("ETag").orElse(null)?.trim()?.takeIf { it.isNotEmpty() }
                    if (status == 304) {
                        continuation.resumeWith(Result.success(ConditionalTextResponse(304, "", respEtag ?: etag)))
                    } else if (status !in 200..299 || status == 210) {
                        continuation.resumeWith(Result.failure(HttpException(url, status, response.body().orEmpty().take(300))))
                    } else {
                        continuation.resumeWith(Result.success(ConditionalTextResponse(status, response.body().orEmpty(), respEtag)))
                    }
                }
            }
        }
    }

    /** GET 文本（UT）。 */
    suspend fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceType? = null,
    ): String = request(url, headers, null, sourceType).let { String(it, Charsets.UTF_8) }

    /** 拷贝API专用：可取消、短超时，只接受标准200，210不得被当作成功JSON吞掉。 */
    internal suspend fun getCopyApiText(url: String, headers: Map<String, String>): String {
        CopyGuard.shared.checkOrThrow()
        RateLimiterRegistry.acquire(SourceType.COPYMANGA)
        val socks = resolveEffectiveProxyEndpoint(SourceType.COPYMANGA, url)?.takeIf { it.protocol == "SOCKS5" }
        if (socks != null) {
            return withTransferDeadline(8_000L) {
                val (status, bytes) = sendViaSocks5(socks, url, headers, null, SourceType.COPYMANGA, 8_000L)
                val bodyText = bytes.decodeToString()
                if (status != 200) {
                    val snippet = bodyText.take(300)
                    if (status in setOf(210, 429)) {
                        classifyCopyRestriction(snippet, status)?.let { (kind, sec) ->
                            CopyGuard.shared.report(kind, sec)
                        }
                    }
                    throw HttpException("copy-api", status, snippet)
                }
                bodyText
            }
        }
        return withTransferDeadline(8_000L) {
            kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                val request = buildRequest(url, headers, null, SourceType.COPYMANGA, Duration.ofSeconds(8))
                val future = clientFor(SourceType.COPYMANGA).sendAsync(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
                continuation.invokeOnCancellation { future.cancel(true) }
                future.whenComplete { response, error ->
                    if (error != null) continuation.resumeWith(Result.failure(error.cause ?: error))
                    else if (response.statusCode() != 200) {
                        val status = response.statusCode()
                        val snippet = response.body().orEmpty().take(300)
                        if (status in setOf(210, 429)) {
                            classifyCopyRestriction(snippet, status)?.let { (kind, sec) ->
                                CopyGuard.shared.report(kind, sec)
                            }
                        }
                        continuation.resumeWith(Result.failure(HttpException("copy-api", status, snippet)))
                    } else continuation.resumeWith(Result.success(response.body()))
                }
            }
        }
    }

    /**
     * 只取状态码（设置页「测试连接」/ 源地址探活用）。
     *
     * 与 [getText] 的区别：**非 2xx 不抛异常**——探活要能区分「域名可达但返回 404」
     * 和「根本连不上」，这两种情况对用户的意义完全不同。
     */
    suspend fun statusOf(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceType? = null,
        skipRateLimit: Boolean = true,
    ): Int {
        if (!skipRateLimit) RateLimiterRegistry.acquire(sourceType, applyJitter = false)
        val socks = resolveEffectiveProxyEndpoint(sourceType, url)?.takeIf { it.protocol == "SOCKS5" }
        if (socks != null) {
            return sendViaSocks5(socks, url, headers, null, sourceType, 10_000L, discardBody = true).first
        }
        return withContext(Dispatchers.IO) {
            val request = buildRequest(url, headers, null, sourceType, Duration.ofSeconds(10))
            clientFor(sourceType, url).send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
        }
    }

    /** GET 二进制（图片）。 */
    suspend fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceType? = null,
    ): ByteArray = request(url, headers, null, sourceType ?: inferSourceType(url, headers))

    /** 图片请求瞬断/网关抖动时的礼貌单次重试间隔。 */
    private const val IMAGE_TRANSIENT_RETRY_DELAY_MS = 400L

    /** 漫画单图一次完整等待30秒，避免慢CDN被15秒切断后重发；正文图与封面走各自独立限速桶，并仅对连接瞬断/502/504礼貌重试一次。 */
    internal suspend fun getImageBytes(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Long = 30,
        sourceType: SourceType? = null,
        isCover: Boolean = false,
    ): ByteArray {
        val resolvedType = sourceType ?: inferSourceType(url, headers)
        return try {
            request(
                url = url,
                headers = headers,
                body = null,
                type = resolvedType,
                timeoutMillis = timeoutSeconds * 1000,
                isCover = isCover,
                isImage = !isCover,
            )
        } catch (e: Throwable) {
            if (e is CancellationException || !isTransientImageFailure(e)) throw e
            delay(IMAGE_TRANSIENT_RETRY_DELAY_MS)
            request(
                url = url,
                headers = headers,
                body = null,
                type = resolvedType,
                timeoutMillis = timeoutSeconds * 1000,
                isCover = isCover,
                isImage = !isCover,
            )
        }
    }

    /** 可取消的缩略图请求：离开页面时立即取消传输、释放推荐队列许可。 */
    internal suspend fun getThumbnailBytes(url: String, timeoutSeconds: Long = 12): ByteArray {
        val socks = resolveEffectiveProxyEndpoint(null, url)?.takeIf { it.protocol == "SOCKS5" }
        if (socks != null) {
            return withTransferDeadline(timeoutSeconds * 1000) {
                val (status, bytes) = sendViaSocks5(socks, url, emptyMap(), null, null, timeoutSeconds * 1000)
                if (status !in 200..299) throw HttpException(url, status, "thumbnail")
                bytes
            }
        }
        return withTransferDeadline(timeoutSeconds * 1000) {
            kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                val request = buildRequest(url, emptyMap(), null, null, Duration.ofSeconds(timeoutSeconds))
                val future = clientFor(null).sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
                continuation.invokeOnCancellation { future.cancel(true) }
                future.whenComplete { response, error ->
                    if (error != null) continuation.resumeWith(Result.failure(error.cause ?: error))
                    else if (response.statusCode() !in 200..299)
                        continuation.resumeWith(Result.failure(HttpException(url, response.statusCode(), "thumbnail")))
                    else continuation.resumeWith(Result.success(response.body()))
                }
            }
        }
    }

    /** HttpRequest.timeout在收到响应头后可能不再覆盖正文；协程截止时间覆盖整段传输。 */
    private suspend fun <T> withTransferDeadline(timeoutMillis: Long, block: suspend () -> T): T {
        // withTimeoutOrNull只消费自身超时；外部取消必须继续向上传播。
        val result = kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) { Result.success(block()) }
        return result?.getOrThrow() ?: throw java.net.http.HttpTimeoutException("response body transfer timed out")
    }

    /** POST JSON（请求体已是 JSON 字符串），返回响应文本。 */
    suspend fun postJson(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceType? = null,
    ): String =
        String(request(url, headers + ("Content-Type" to "application/json"), body, sourceType), Charsets.UTF_8)

    /**
     * 这个源该用哪个 UA：`sources.json` 里配了就用它，否则用内置桌面 Chrome UA。
     *
     * 适配器**不要**再各自硬编码 UA——否则配置项形同虚设（站点按 UA 分流时
     * 用户改了配置却不生效，排查起来极其费时）。
     *
     * ⚠️ 只覆盖走 [Http] 的**原生请求**。内嵌浏览器与取图探针（[BrowserProbe]）
     * 跑在 CEF 里，UA 由 `CefSettings` 统一决定，这里改不到——配置页有提示。
     */
    private fun userAgentFor(type: SourceType?): String =
        type?.let { SourceConfig.userAgent(it) } ?: UA

    private fun buildMergedHeaders(
        url: String,
        headers: Map<String, String>,
        type: SourceType?,
    ): Map<String, String> = buildMap {
        if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            put("User-Agent", userAgentFor(type))
        }
        if (type != null) {
            val isSelfHosted = type == SourceType.KOMGA || type == SourceType.KAVITA || type == SourceType.OPDS
            val allowAuth = !isSelfHosted || isSameOriginUrl(url, SourceConfig.baseUrl(type))
            if (allowAuth) {
                SourceConfig.authHeaders(type).forEach { (k, v) -> put(k, v) }
            }
        }
        headers.forEach { (k, v) ->
            keys.firstOrNull { it.equals(k, ignoreCase = true) }?.let { remove(it) }
            put(k, v)
        }
    }

    /** 组装请求（`request` 与 `statusOf` 共用，避免两处 UA/头逻辑漂移）。 */
    private fun buildRequest(
        url: String,
        headers: Map<String, String>,
        body: String?,
        type: SourceType?,
        timeout: Duration,
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
        buildMergedHeaders(url, headers, type).forEach { (k, v) -> builder.header(k, v) }
        if (body == null) builder.GET() else builder.POST(HttpRequest.BodyPublishers.ofString(body))
        return builder.build()
    }

    private suspend fun request(
        url: String,
        headers: Map<String, String>,
        body: String?,
        type: SourceType?,
        timeoutMillis: Long = 30_000,
        isCover: Boolean = false,
        isImage: Boolean = false,
    ): ByteArray {
        val resolvedType = type ?: inferSourceType(url, headers)
        if (resolvedType == SourceType.COPYMANGA) {
            CopyGuard.shared.checkOrThrow()
        }
        when {
            isCover -> RateLimiterRegistry.acquireCover(resolvedType)
            isImage -> RateLimiterRegistry.acquireImage(resolvedType)
            else -> RateLimiterRegistry.acquire(resolvedType)
        }
        val socks = resolveEffectiveProxyEndpoint(resolvedType, url)?.takeIf { it.protocol == "SOCKS5" }
        if (socks != null) {
            return withTransferDeadline(timeoutMillis) {
                val (status, respBytes) = sendViaSocks5(socks, url, headers, body, resolvedType, timeoutMillis)
                if (status !in 200..299 || status == 210) {
                    val snippet = respBytes.decodeToString().take(300)
                    if (resolvedType == SourceType.COPYMANGA && status in setOf(210, 429)) {
                        classifyCopyRestriction(snippet, status)?.let { (kind, sec) ->
                            CopyGuard.shared.report(kind, sec)
                        }
                    }
                    throw HttpException(url, status, snippet)
                }
                respBytes
            }
        }
        return withTransferDeadline(timeoutMillis) {
            kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                val request = buildRequest(url, headers, body, resolvedType, Duration.ofMillis(timeoutMillis))
                val future = clientFor(resolvedType, url).sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
                continuation.invokeOnCancellation { future.cancel(true) }
                future.whenComplete { response, error ->
                    if (error != null) continuation.resumeWith(Result.failure(error.cause ?: error))
                    else if (response.statusCode() !in 200..299 || response.statusCode() == 210) {
                        val status = response.statusCode()
                        val snippet = response.body().decodeToString().take(300)
                        if (resolvedType == SourceType.COPYMANGA && status in setOf(210, 429)) {
                            classifyCopyRestriction(snippet, status)?.let { (kind, sec) ->
                                CopyGuard.shared.report(kind, sec)
                            }
                        }
                        continuation.resumeWith(Result.failure(
                            HttpException(url, status, snippet)
                        ))
                    } else continuation.resumeWith(Result.success(response.body()))
                }
            }
        }
    }
}

/**
 * 解析最终生效代理端点（纯函数，便于单测）。
 *
 * 优先级：
 * 1. [SourceType.LOCAL] 恒为 null；
 * 2. 若 [overrides] 为该源设置了 [SourceProxyMode.DIRECT] -> null；
 * 3. 若 [overrides] 设置了有效 [SourceProxyMode.CUSTOM] -> 该自定义代理端点（不受全局开/关影响）；
 * 4. [SourceProxyMode.FOLLOW_GLOBAL] 或未设置 -> 遵循 [global]，若无 override 且旧 [legacyFollowGlobal] 返回 false 则直连。
 */
internal fun resolveSourceProxy(
    type: SourceType?,
    global: Http.ProxyConfig,
    overrides: Map<SourceType, SourceProxyConfig>,
    legacyFollowGlobal: (SourceType) -> Boolean = { true },
): ProxyEndpoint? {
    if (type == SourceType.LOCAL) return null
    val globalEndpoint = if (global.enabled && !global.host.isNullOrBlank() && global.port in 1..65535) {
        ProxyEndpoint(
            host = global.host.trim(),
            port = global.port,
            protocol = if (global.protocol.uppercase() in setOf("SOCKS5", "SOCKS")) "SOCKS5" else "HTTP",
        )
    } else {
        null
    }
    if (type == null) return globalEndpoint
    val cfg = overrides[type]
    if (cfg != null) {
        return when (cfg.mode) {
            SourceProxyMode.DIRECT -> null
            SourceProxyMode.CUSTOM -> {
                val h = cfg.host?.trim().orEmpty()
                if (h.isNotEmpty() && cfg.port in 1..65535) {
                    ProxyEndpoint(
                        host = h,
                        port = cfg.port,
                        protocol = if (cfg.protocol.uppercase() in setOf("SOCKS5", "SOCKS")) "SOCKS5" else "HTTP",
                    )
                } else {
                    null
                }
            }
            SourceProxyMode.FOLLOW_GLOBAL -> if (legacyFollowGlobal(type)) globalEndpoint else null
        }
    }
    return if (legacyFollowGlobal(type)) globalEndpoint else null
}

/** 判断 URL 目标是否为本机回环或局域网私网地址，避免自建书库误走全局代理导致吞吐暴跌。 */
internal fun isPrivateOrLocalHost(url: String): Boolean {
    val rawHost = runCatching { URI(url).host }.getOrNull()?.trim()?.lowercase() ?: return false
    val host = rawHost.removePrefix("[").removeSuffix("]")
    if (host.isEmpty()) return false
    if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
    if (host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".internal")) return true
    val parts = host.split('.')
    if (parts.size == 4) {
        val a = parts[0].toIntOrNull()
        val b = parts[1].toIntOrNull()
        val c = parts[2].toIntOrNull()
        val d = parts[3].toIntOrNull()
        if (a != null && b != null && c != null && d != null &&
            a in 0..255 && b in 0..255 && c in 0..255 && d in 0..255
        ) {
            return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 169 && b == 254)
        }
    }
    return false
}

/** 根据请求头（Ticket/Referer）与域名线索推断图片/请求归属源。 */
internal fun inferSourceType(url: String, headers: Map<String, String> = emptyMap()): SourceType? {
    if (headers.keys.any { it.equals("X-Image-Ticket", ignoreCase = true) }) {
        return SourceType.KOMIIC
    }
    val referer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
    val candidates = listOf(url, referer)
    for (raw in candidates) {
        val host = runCatching { URI(raw).host }.getOrNull()?.lowercase()?.trim().orEmpty()
        if (host.isEmpty()) continue
        when {
            host.contains("komiic") -> return SourceType.KOMIIC
            host.contains("mangabz") -> return SourceType.MANGABZ
            host.contains("mangacopy") || host.contains("copymanga") || host.contains("copy4000") ||
                host.contains("mangafuna") || host.contains("mangafunb") -> return SourceType.COPYMANGA
            host.contains("g-mh") || host.contains("godamh") || host.contains("baozimh") || host.contains("apikk") -> return SourceType.GODA
        }
        SourceType.entries.filter { it != SourceType.LOCAL }.forEach { t ->
            val knownHosts = (SourceConfig.bases(t) + SourceConfig.apiBaseUrls(t))
                .mapNotNull { base -> runCatching { URI(base).host?.lowercase() }.getOrNull() }
            if (knownHosts.any { known -> host == known || host.endsWith(".$known") }) {
                return t
            }
        }
    }
    return null
}

/** 仅对网络瞬时断连（非超时 IOException）与 CDN 网关临时错误（502/504）放行单次重试，严格跳过超时与 403/404/429/210/503。 */
internal fun isTransientImageFailure(error: Throwable): Boolean = when (error) {
    is CancellationException -> false
    is CopyRestrictedException -> false
    is java.net.http.HttpTimeoutException -> false
    is java.net.SocketTimeoutException -> false
    is HttpException -> error.status in setOf(502, 504)
    is IOException -> true
    else -> false
}

class HttpException(url: String, val status: Int, val snippet: String) :
    RuntimeException("HTTP $status @ $url: $snippet")
