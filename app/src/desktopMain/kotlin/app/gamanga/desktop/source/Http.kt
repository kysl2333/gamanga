package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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

/** 单次请求的显式路由决策与配置代际快照。 */
internal sealed interface ResolvedRoute {
    val generation: Long

    data class Direct(override val generation: Long) : ResolvedRoute
    data class HttpProxy(val endpoint: ProxyEndpoint, override val generation: Long) : ResolvedRoute
    data class Socks5Proxy(val endpoint: ProxyEndpoint, override val generation: Long) : ResolvedRoute
}

/** 出站认证头裁剪与运行时回填策略。 */
sealed interface AuthHeaderPolicy {
    /** 按运行期源配置自动补全认证头，并对所有敏感头强制校验目的地归属。 */
    data object RuntimeDefault : AuthHeaderPolicy

    /** 仅使用调用方显式传入的请求头，禁止回填运行期源凭据；敏感头仍受 allowedOrigins 约束。 */
    data class ExplicitOnly(val allowedOrigins: Set<String> = emptySet()) : AuthHeaderPolicy

    /** 禁止任何运行期凭据回填，并剥离所有敏感认证头。 */
    data object None : AuthHeaderPolicy
}

/** 通用底层 HTTP 响应。 */
internal data class RawHttpResponse(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, List<String>> = emptyMap(),
) {
    fun firstHeader(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    val etag: String? get() = firstHeader("ETag")
    val contentType: String get() = firstHeader("Content-Type").orEmpty()
    val acceptRanges: String get() = firstHeader("Accept-Ranges").orEmpty()
    val contentLength: Long get() = firstHeader("Content-Length")?.toLongOrNull() ?: -1L
}

/** 通用流式 HTTP 响应（调用方在回调内消费 [body]，返回后自动关闭连接）。 */
internal class StreamHttpResponse(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: InputStream,
) {
    fun firstHeader(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    val contentType: String get() = firstHeader("Content-Type").orEmpty()
    val contentLength: Long get() = firstHeader("Content-Length")?.toLongOrNull() ?: -1L
}

/** 引用计数托管的 HttpClient：配置切换退役时仅标记退役，待在途请求排空后再关闭连接池。 */
internal class ManagedHttpClient(
    val client: HttpClient,
    private val closeable: Boolean = true,
) {
    private val inFlight = AtomicInteger(0)
    private val retired = AtomicBoolean(false)
    private val shutdownDone = AtomicBoolean(false)

    fun tryAcquire(): Boolean {
        while (true) {
            if (retired.get()) return false
            val cur = inFlight.get()
            if (inFlight.compareAndSet(cur, cur + 1)) {
                if (retired.get()) {
                    release()
                    return false
                }
                return true
            }
        }
    }

    fun release() {
        val left = inFlight.decrementAndGet()
        if (left == 0 && retired.get()) {
            shutdownOnce()
        }
    }

    fun retire() {
        retired.set(true)
        if (inFlight.get() == 0) {
            shutdownOnce()
        }
    }

    fun isShutdown(): Boolean = shutdownDone.get()

    private fun shutdownOnce() {
        if (closeable && shutdownDone.compareAndSet(false, true)) {
            runCatching { client.shutdown() }
        }
    }
}

internal data class RedirectDecision(
    val nextUrl: String,
    val nextMethod: String,
    val nextBody: String?,
    val nextHeaders: Map<String, String>,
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
 * 全局；设置页里可按源单独关（例如某个自建源或插件直连更快）。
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
    var proxyPolicy: (SourceId) -> Boolean = { true }

    @Volatile
    private var sourceProxyOverrides: Map<SourceId, SourceProxyConfig> = emptyMap()

    private val configGeneration = AtomicLong(0L)

    private val proxyClients = ConcurrentHashMap<ProxyEndpoint, ManagedHttpClient>()

    // CONSTRAINT: 统一禁用 JDK 自动跟随重定向，由手动逐跳逻辑对 HTTP/SOCKS 两路同步执行同源与敏感头裁决。
    private val directClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    private val directManagedClient = ManagedHttpClient(directClient, closeable = false)

    private const val MAX_REDIRECTS = 5

    internal val SENSITIVE_AUTH_HEADERS: Set<String> = setOf(
        "authorization",
        "x-api-key",
        "cookie",
        "proxy-authorization",
    )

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

    fun configureSourceProxies(overrides: Map<SourceId, SourceProxyConfig>) {
        sourceProxyOverrides = overrides
        proxyPolicy = { type ->
            val cfg = overrides[type]
            cfg == null || cfg.mode != SourceProxyMode.DIRECT
        }
        configGeneration.incrementAndGet()
        pruneStaleProxyClients()
    }

    /** 配置/清除代理（设置页保存时调；启动时由 Main.kt 从 pref 恢复）。 */
    fun configureProxy(enabled: Boolean, host: String?, port: Int, protocol: String = "HTTP") {
        val normalized = normalizeProtocol(protocol)
        val cleanHost = host?.trim()?.ifBlank { null }
        val active = enabled && cleanHost != null && port in 1..65535
        globalProxy = ProxyConfig(active, cleanHost, port, normalized)
        configGeneration.incrementAndGet()
        pruneStaleProxyClients()
        AppLog.i(
            "Proxy",
            if (active) "enabled ${normalized}://${cleanHost}:$port" else "disabled"
        )
    }

    private fun pruneStaleProxyClients() {
        val activeEndpoints = buildSet {
            val g = globalProxy
            if (g.enabled && !g.host.isNullOrBlank() && g.port in 1..65535 && g.protocol == "HTTP") {
                add(ProxyEndpoint(g.host, g.port, "HTTP"))
            }
            sourceProxyOverrides.values.forEach { cfg ->
                if (cfg.isCustomValid) {
                    val proto = normalizeProtocol(cfg.protocol)
                    if (proto == "HTTP") {
                        add(ProxyEndpoint(cfg.host!!.trim(), cfg.port, "HTTP"))
                    }
                }
            }
        }
        proxyClients.keys.toList().forEach { ep ->
            if (ep !in activeEndpoints) {
                proxyClients.remove(ep)?.retire()
            }
        }
    }

    /** 仅构造 HTTP 代理的 ProxySelector；JDK HttpClient 不支持 SOCKS，严禁传入 SOCKS。 */
    private fun proxySelectorForHttp(host: String, port: Int): ProxySelector =
        ProxySelector.of(InetSocketAddress(host, port))

    private fun acquireManagedClient(route: ResolvedRoute): ManagedHttpClient {
        return when (route) {
            is ResolvedRoute.Direct -> {
                directManagedClient.tryAcquire()
                directManagedClient
            }
            is ResolvedRoute.HttpProxy -> {
                require(route.endpoint.protocol == "HTTP") { "HTTP client pool only accepts HTTP proxy" }
                while (true) {
                    val managed = proxyClients.computeIfAbsent(route.endpoint) { ep ->
                        ManagedHttpClient(
                            HttpClient.newBuilder()
                                .connectTimeout(Duration.ofSeconds(15))
                                .followRedirects(HttpClient.Redirect.NEVER)
                                .proxy(proxySelectorForHttp(ep.host, ep.port))
                                .build()
                        )
                    }
                    if (managed.tryAcquire()) {
                        if (route.generation != configGeneration.get()) {
                            if (proxyClients.remove(route.endpoint, managed)) {
                                managed.retire()
                            }
                        }
                        return managed
                    }
                    proxyClients.remove(route.endpoint, managed)
                }
                @Suppress("UNREACHABLE_CODE")
                throw IllegalStateException("Unreachable")
            }
            is ResolvedRoute.Socks5Proxy -> {
                throw IllegalStateException("SOCKS5 代理禁止走 JDK HttpClient，请走显式 SOCKS5 通道")
            }
        }
    }

    /** 单次请求解析唯一路由与配置代际快照（自建局域网源跟随全局时自动直连）。 */
    internal fun resolveRoute(type: SourceId?, url: String? = null): ResolvedRoute {
        val gen = configGeneration.get()
        val overrides = sourceProxyOverrides
        val global = globalProxy
        val legacyPolicy = proxyPolicy
        val cfg = type?.let { overrides[it] }
        val isSelfHosted = type?.isSelfHosted == true
        if (isSelfHosted &&
            (cfg == null || cfg.mode == SourceProxyMode.FOLLOW_GLOBAL) &&
            url != null &&
            isPrivateOrLocalHost(url)
        ) {
            return ResolvedRoute.Direct(gen)
        }
        val endpoint = resolveSourceProxy(
            type = type,
            global = global,
            overrides = overrides,
            legacyFollowGlobal = legacyPolicy,
        ) ?: return ResolvedRoute.Direct(gen)
        return if (endpoint.protocol == "SOCKS5") {
            ResolvedRoute.Socks5Proxy(endpoint, gen)
        } else {
            ResolvedRoute.HttpProxy(endpoint, gen)
        }
    }

    /** 使用引用计数租约安全借用 HTTP 客户端，防止动态切换代理时在途请求命中已关闭客户端。 */
    internal inline fun <T> withManagedClient(
        type: SourceId?,
        url: String? = null,
        block: (HttpClient) -> T,
    ): T {
        val route = resolveRoute(type, url)
        val managed = acquireManagedClient(route)
        return try {
            block(managed.client)
        } finally {
            managed.release()
        }
    }

    internal fun isSensitiveAuthHeader(name: String): Boolean =
        name.trim().lowercase() in SENSITIVE_AUTH_HEADERS

    internal fun isOriginAllowed(url: String, allowedOrigins: Set<String>): Boolean =
        allowedOrigins.any { origin -> origin.isNotBlank() && isSameOriginUrl(url, origin) }

    internal fun authorizedOriginsFor(
        url: String,
        type: SourceId?,
        authPolicy: AuthHeaderPolicy,
    ): Set<String> = when (authPolicy) {
        AuthHeaderPolicy.None -> emptySet()
        is AuthHeaderPolicy.ExplicitOnly -> authPolicy.allowedOrigins.filter { it.isNotBlank() }.toSet()
        AuthHeaderPolicy.RuntimeDefault -> when {
            type != null -> SourceConfig.baseUrl(type).takeIf { it.isNotBlank() }?.let(::setOf) ?: emptySet()
            else -> setOf(url)
        }
    }

    internal fun resolveRedirectStep(
        currentUrl: String,
        currentMethod: String,
        currentBody: String?,
        currentHeaders: Map<String, String>,
        status: Int,
        locationHeader: String?,
        allowedAuthOrigins: Set<String>,
    ): RedirectDecision? {
        if (status !in setOf(301, 302, 303, 307, 308)) return null
        val loc = locationHeader?.trim().orEmpty()
        if (loc.isEmpty()) return null
        val curUri = runCatching { URI.create(currentUrl) }.getOrNull() ?: return null
        val nextUri = runCatching { curUri.resolve(loc) }.getOrNull() ?: return null
        val curScheme = curUri.scheme?.lowercase()
        val nextScheme = nextUri.scheme?.lowercase()
        // CONSTRAINT: 仅允许 http/https 且拒绝 https -> http 降级重定向。
        if ((nextScheme != "http" && nextScheme != "https") ||
            (curScheme == "https" && nextScheme == "http")
        ) {
            return null
        }
        val keepAuth = isSameOriginUrl(currentUrl, nextUri.toString()) && isOriginAllowed(nextUri.toString(), allowedAuthOrigins)
        val nextUrl = if (keepAuth) nextUri.toString() else stripSensitiveQueryParams(nextUri.toString())
        var nextMethod = currentMethod
        var nextBody = currentBody
        if (status == 303 || (status in setOf(301, 302) && currentMethod.equals("POST", ignoreCase = true))) {
            nextMethod = "GET"
            nextBody = null
        }
        val nextHeaders = currentHeaders.filterKeys { k ->
            if (!keepAuth && isSensitiveAuthHeader(k)) return@filterKeys false
            if (nextBody == null && currentBody != null && k.equals("Content-Type", ignoreCase = true)) {
                return@filterKeys false
            }
            true
        }
        return RedirectDecision(
            nextUrl = nextUrl,
            nextMethod = nextMethod,
            nextBody = nextBody,
            nextHeaders = nextHeaders,
        )
    }

    private fun extractHeaderMap(conn: java.net.HttpURLConnection): Map<String, List<String>> = buildMap {
        conn.headerFields?.forEach { (k, v) ->
            if (!k.isNullOrBlank() && v != null) {
                put(k, v.filterNotNull())
            }
        }
    }

    /**
     * 统一底层请求入口（直连 / HTTP 代理 / SOCKS5 显式路由 + 统一认证目的地裁剪 + 逐跳重定向守卫）。
     *
     * CONSTRAINT: JDK java.net.http.HttpClient（JDK-8214516）不支持 SOCKS 代理并会静默回退直连，
     * 因此所有 SOCKS5 通道必须走 HttpURLConnection(Proxy.Type.SOCKS)，严禁静默绕过代理。
     */
    internal suspend fun executeRaw(
        method: String = "GET",
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        bodyBytes: ByteArray? = null,
        sourceType: SourceId? = null,
        timeoutMillis: Long = 30_000L,
        authPolicy: AuthHeaderPolicy = AuthHeaderPolicy.RuntimeDefault,
        discardBody: Boolean = false,
        followRedirects: Boolean = true,
        maxBodyBytes: Long = DEFAULT_TEXT_MAX_BODY_BYTES,
    ): RawHttpResponse = withTransferDeadline(timeoutMillis) {
        val route = resolveRoute(sourceType, url)
        val allowedOrigins = authorizedOriginsFor(url, sourceType, authPolicy)
        val mergedHeaders = buildMergedHeaders(url, headers, sourceType, authPolicy)
        val wireUrl = attachKavitaMediaAuthIfNeeded(url, mergedHeaders, sourceType, allowedOrigins, authPolicy)
        if (app.gamanga.desktop.plugin.NativePluginBridge.isNativeHttpAvailable()) {
            return@withTransferDeadline executeViaNativeHttp(
                route = route,
                method = method,
                url = wireUrl,
                initialHeaders = mergedHeaders,
                body = body,
                bodyBytes = bodyBytes,
                timeoutMillis = timeoutMillis,
                allowedAuthOrigins = allowedOrigins,
                discardBody = discardBody,
                followRedirects = followRedirects,
                maxBodyBytes = maxBodyBytes,
            )
        }
        when (route) {
            is ResolvedRoute.Socks5Proxy -> executeViaSocks5(
                endpoint = route.endpoint,
                method = method,
                url = wireUrl,
                initialHeaders = mergedHeaders,
                body = body,
                bodyBytes = bodyBytes,
                timeoutMillis = timeoutMillis,
                allowedAuthOrigins = allowedOrigins,
                discardBody = discardBody,
                followRedirects = followRedirects,
                maxBodyBytes = maxBodyBytes,
            )
            is ResolvedRoute.Direct, is ResolvedRoute.HttpProxy -> executeViaHttpClient(
                route = route,
                method = method,
                url = wireUrl,
                initialHeaders = mergedHeaders,
                body = body,
                bodyBytes = bodyBytes,
                timeoutMillis = timeoutMillis,
                allowedAuthOrigins = allowedOrigins,
                discardBody = discardBody,
                followRedirects = followRedirects,
                maxBodyBytes = maxBodyBytes,
            )
        }
    }

    /**
     * 统一流式请求入口（支持 SSE 与大文件分片/单流下载，覆盖直连 / HTTP 代理 / SOCKS5）。
     */
    internal suspend fun <T> openStream(
        method: String = "GET",
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        sourceType: SourceId? = null,
        connectTimeoutMillis: Long = 15_000L,
        readTimeoutMillis: Long = 180_000L,
        authPolicy: AuthHeaderPolicy = AuthHeaderPolicy.RuntimeDefault,
        followRedirects: Boolean = true,
        onResponse: suspend (StreamHttpResponse) -> T,
    ): T {
        val route = resolveRoute(sourceType, url)
        val allowedOrigins = authorizedOriginsFor(url, sourceType, authPolicy)
        val mergedHeaders = buildMergedHeaders(url, headers, sourceType, authPolicy)
        return when (route) {
            is ResolvedRoute.Socks5Proxy -> openStreamViaSocks5(
                endpoint = route.endpoint,
                method = method,
                url = url,
                initialHeaders = mergedHeaders,
                body = body,
                connectTimeoutMillis = connectTimeoutMillis,
                readTimeoutMillis = readTimeoutMillis,
                allowedAuthOrigins = allowedOrigins,
                followRedirects = followRedirects,
                onResponse = onResponse,
            )
            is ResolvedRoute.Direct, is ResolvedRoute.HttpProxy -> openStreamViaHttpClient(
                route = route,
                method = method,
                url = url,
                initialHeaders = mergedHeaders,
                body = body,
                readTimeoutMillis = readTimeoutMillis,
                allowedAuthOrigins = allowedOrigins,
                followRedirects = followRedirects,
                onResponse = onResponse,
            )
        }
    }

    /**
     * 可取消、带空闲与总耗时看门狗及最大字节预算的阻塞流读取器。
     *
     * CONSTRAINT: 通过独立 UNDISPATCHED 子协程在 Cancelling 阶段立刻关闭输入流以唤醒阻塞中的 `read()`，
     * 同时对空闲停顿、总耗时和最大字节数设限，避免取消或慢响应滞留 IO 线程与并发许可。
     */
    internal suspend fun copyStreamCancellable(
        stream: InputStream,
        maxBytes: Long = Long.MAX_VALUE,
        idleTimeoutMs: Long = 30_000L,
        totalTimeoutMs: Long = 10L * 60_000L,
        bufferSize: Int = 64 * 1024,
        onChunk: (ByteArray, Int) -> Unit,
    ): Long = coroutineScope {
        val startedMs = System.currentTimeMillis()
        val lastActivityMs = AtomicLong(startedMs)
        val timedOut = AtomicBoolean(false)
        val tickMs = (idleTimeoutMs / 4L).coerceIn(50L, 500L)
        // CONSTRAINT: Combine cancellation close and idle/total watchdog into a single coroutine to avoid per-response dual-coroutine overhead.
        val guardJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                while (true) {
                    delay(tickMs)
                    val now = System.currentTimeMillis()
                    if (now - lastActivityMs.get() >= idleTimeoutMs || now - startedMs >= totalTimeoutMs) {
                        timedOut.set(true)
                        runCatching { stream.close() }
                        break
                    }
                }
            } finally {
                if (timedOut.get() || !isActive) {
                    runCatching { stream.close() }
                }
            }
        }
        try {
            val buf = ByteArray(bufferSize.coerceIn(1024, 256 * 1024))
            var totalRead = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = stream.read(buf)
                if (n < 0) break
                lastActivityMs.set(System.currentTimeMillis())
                totalRead += n.toLong()
                if (totalRead > maxBytes) {
                    runCatching { stream.close() }
                    throw IOException("响应体超过允许上限（>$maxBytes 字节）")
                }
                if (n > 0) {
                    onChunk(buf, n)
                }
            }
            totalRead
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            if (timedOut.get()) {
                throw java.net.http.HttpTimeoutException("流式读取超时（空闲或总耗时超限）")
            }
            throw t
        } finally {
            guardJob.cancel()
        }
    }

    /**
     * 以有界字节数与耗时预算读取 UTF-8 文本流（用于非 2xx 错误正文与整包 JSON 响应）。
     * 达到 [maxBytes] 后立刻停止读取并关闭流，防止异常错误页拖垮内存或阻塞取消。
     */
    internal suspend fun readStreamBoundedUtf8(
        stream: InputStream,
        maxBytes: Int,
        idleTimeoutMs: Long = 10_000L,
        totalTimeoutMs: Long = 15_000L,
    ): String = coroutineScope {
        val cap = maxBytes.coerceAtLeast(1)
        val startedMs = System.currentTimeMillis()
        val lastActivityMs = AtomicLong(startedMs)
        val timedOut = AtomicBoolean(false)
        val cancelCloser = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                runCatching { stream.close() }
            }
        }
        val tickMs = (idleTimeoutMs / 4L).coerceIn(50L, 500L)
        val watchdog = launch(Dispatchers.Default) {
            while (true) {
                delay(tickMs)
                val now = System.currentTimeMillis()
                if (now - lastActivityMs.get() >= idleTimeoutMs || now - startedMs >= totalTimeoutMs) {
                    timedOut.set(true)
                    runCatching { stream.close() }
                    break
                }
            }
        }
        try {
            val out = ByteArrayOutputStream(cap.coerceAtMost(8 * 1024))
            val buf = ByteArray(4 * 1024)
            var remaining = cap
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val n = stream.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) break
                lastActivityMs.set(System.currentTimeMillis())
                if (n > 0) {
                    out.write(buf, 0, n)
                    remaining -= n
                }
            }
            out.toByteArray().toString(Charsets.UTF_8)
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            if (timedOut.get()) {
                throw java.net.http.HttpTimeoutException("响应正文读取超时")
            }
            throw t
        } finally {
            watchdog.cancel()
            cancelCloser.cancel()
            runCatching { stream.close() }
        }
    }

    private fun proxyUrlOf(route: ResolvedRoute): String? = when (route) {
        is ResolvedRoute.Direct -> null
        is ResolvedRoute.HttpProxy -> "http://${route.endpoint.host}:${route.endpoint.port}"
        is ResolvedRoute.Socks5Proxy -> "socks5h://${route.endpoint.host}:${route.endpoint.port}"
    }

    private fun mapNativeHttpError(errorKind: String?, message: String?): Throwable {
        val msg = message ?: "Native HTTP error"
        return when (errorKind) {
            "cancelled" -> CancellationException(msg)
            "timeout" -> java.net.http.HttpTimeoutException(msg)
            "ssrf" -> SecurityException(msg)
            "tls" -> javax.net.ssl.SSLHandshakeException(msg)
            "non_image_html", "non_image_magic" -> NonTransientHttpContentException(msg)
            else -> IOException(msg)
        }
    }

    private suspend fun <T> withNativeCancel(reqId: Long, block: suspend () -> T): T = coroutineScope {
        val completed = AtomicBoolean(false)
        val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completed.get()) {
                    app.gamanga.desktop.plugin.NativePluginBridge.cancelHttpRequest(reqId)
                }
            }
        }
        try {
            block()
        } finally {
            completed.set(true)
            cancelWatcher.cancel()
        }
    }

    private suspend fun executeViaNativeHttp(
        route: ResolvedRoute,
        method: String,
        url: String,
        initialHeaders: Map<String, String>,
        body: String?,
        bodyBytes: ByteArray? = null,
        timeoutMillis: Long,
        allowedAuthOrigins: Set<String>,
        discardBody: Boolean,
        followRedirects: Boolean,
        maxBodyBytes: Long,
    ): RawHttpResponse {
        val proxyUrl = proxyUrlOf(route)
        var currentUrl = url
        var currentMethod = method
        var currentBody = body
        var currentBodyBytes = bodyBytes
        var currentHeaders = initialHeaders
        var redirects = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val reqId = app.gamanga.desktop.plugin.NativePluginBridge.allocateHttpRequestId()
            val payload = currentBodyBytes ?: currentBody?.toByteArray(Charsets.UTF_8)
            val result = withNativeCancel(reqId) {
                withContext(Dispatchers.IO) {
                    app.gamanga.desktop.plugin.NativePluginBridge.executeHttpRequest(
                        method = currentMethod,
                        url = currentUrl,
                        headers = currentHeaders,
                        body = payload,
                        proxyUrl = proxyUrl,
                        ssrfMode = app.gamanga.desktop.plugin.NativePluginBridge.SsrfMode.NONE,
                        chromeEmulation = true,
                        autoDecompress = true,
                        discardBody = discardBody,
                        timeoutMs = timeoutMillis,
                        maxBodyBytes = maxBodyBytes,
                        requestId = reqId,
                    )
                }
            }
            if (!result.ok) {
                currentCoroutineContext().ensureActive()
                throw mapNativeHttpError(result.errorKind, result.error)
            }
            val resp = RawHttpResponse(
                status = result.status,
                body = result.body,
                headers = result.headers,
            )
            if (followRedirects && redirects < MAX_REDIRECTS) {
                val loc = resp.firstHeader("Location")
                val next = resolveRedirectStep(
                    currentUrl = currentUrl,
                    currentMethod = currentMethod,
                    currentBody = currentBody,
                    currentHeaders = currentHeaders,
                    status = resp.status,
                    locationHeader = loc,
                    allowedAuthOrigins = allowedAuthOrigins,
                )
                if (next != null) {
                    if (next.nextMethod != currentMethod && next.nextMethod == "GET") {
                        currentBodyBytes = null
                    }
                    currentUrl = next.nextUrl
                    currentMethod = next.nextMethod
                    currentBody = next.nextBody
                    currentHeaders = next.nextHeaders
                    redirects++
                    continue
                }
            }
            return resp
        }
    }

    /**
     * 通过 Rust 网络核流式下载图片到目标文件（支持 `.part` Range 断点续传、零 JVM 堆拷贝与原子 rename）。
     * 若服务端返回 403/503/TLS/HTML 且存在浏览器回退器，则自动尝试回退并原子落盘。
     */
    internal suspend fun downloadImageToFile(
        url: String,
        headers: Map<String, String>,
        targetFile: java.nio.file.Path,
        partFile: java.nio.file.Path,
        sourceType: SourceId? = null,
        timeoutSeconds: Long = 30L,
    ): Long {
        val resolvedId = sourceType ?: inferSourceId(url, headers)
        val caps = resolvedId?.let(SourceRegistry::capabilitiesOf)
        val guardSourceId = if (caps?.guardEnabled == true) resolvedId else null
        if (guardSourceId != null) {
            SourceGuardRegistry.checkOrThrow(guardSourceId)
        }
        RateLimiterRegistry.acquireImage(resolvedId)
        if (guardSourceId != null) {
            SourceGuardRegistry.checkOrThrow(guardSourceId)
        }
        val isDynamicPlugin = resolvedId?.isPlugin == true
        val authPolicy = if (isDynamicPlugin && headers.isNotEmpty()) {
            AuthHeaderPolicy.ExplicitOnly(allowedOrigins = setOf(url))
        } else {
            AuthHeaderPolicy.RuntimeDefault
        }
        val allowedOrigins = authorizedOriginsFor(url, resolvedId, authPolicy)
        val cleanHeaders = sanitizeAcceptEncoding(headers, stripAll = true)
        val initialMergedHeaders = buildMergedHeaders(url, cleanHeaders, resolvedId, authPolicy)
        var currentUrl = attachKavitaMediaAuthIfNeeded(
            url,
            initialMergedHeaders,
            resolvedId,
            allowedOrigins,
            authPolicy,
        )
        var currentHeaders = initialMergedHeaders
        var redirects = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val route = resolveRoute(resolvedId, currentUrl)
            val proxyUrl = proxyUrlOf(route)
            val reqId = app.gamanga.desktop.plugin.NativePluginBridge.allocateHttpRequestId()
            val allowResume = redirects == 0
            val result = withNativeCancel(reqId) {
                withContext(Dispatchers.IO) {
                    app.gamanga.desktop.plugin.NativePluginBridge.downloadToFile(
                        url = currentUrl,
                        headers = currentHeaders,
                        targetPath = targetFile.toAbsolutePath().toString(),
                        partPath = partFile.toAbsolutePath().toString(),
                        proxyUrl = proxyUrl,
                        ssrfMode = app.gamanga.desktop.plugin.NativePluginBridge.SsrfMode.NONE,
                        chromeEmulation = true,
                        resume = allowResume,
                        maxBytes = DEFAULT_IMAGE_MAX_BODY_BYTES,
                        timeoutMs = (timeoutSeconds * 1000L).coerceAtLeast(15_000L),
                        idleTimeoutMs = (timeoutSeconds * 1000L).coerceAtLeast(15_000L),
                        verifyImageMagic = true,
                        keepPartOnError = allowResume,
                        requestId = reqId,
                    )
                }
            }
            if (result.ok) {
                return result.bytesWritten
            }
            currentCoroutineContext().ensureActive()
            val status = result.status ?: 0
            if (status in setOf(301, 302, 303, 307, 308) && redirects < MAX_REDIRECTS) {
                val loc = result.headers.entries
                    .firstOrNull { it.key.equals("Location", ignoreCase = true) }
                    ?.value?.firstOrNull()
                val next = resolveRedirectStep(
                    currentUrl = currentUrl,
                    currentMethod = "GET",
                    currentBody = null,
                    currentHeaders = currentHeaders,
                    status = status,
                    locationHeader = loc,
                    allowedAuthOrigins = allowedOrigins,
                )
                if (next != null) {
                    // CONSTRAINT: Never resume a previous URL's partial bytes against a redirected target.
                    if (next.nextUrl != currentUrl) {
                        runCatching { java.nio.file.Files.deleteIfExists(partFile) }
                    }
                    currentUrl = next.nextUrl
                    currentHeaders = next.nextHeaders
                    redirects++
                    continue
                }
            }
            val mappedError: Throwable = if (result.errorKind == "http_status" && status > 0) {
                if (guardSourceId != null && caps != null && status in caps.download.nonRetryableStatuses) {
                    classifyHttpRestriction(status, parseRetryAfterSeconds(result.headers))?.let { (kind, sec) ->
                        SourceGuardRegistry.report(guardSourceId, kind, sec)
                    }
                }
                HttpException(currentUrl, status, result.error.orEmpty())
            } else {
                mapNativeHttpError(result.errorKind, result.error)
            }
            if (isBrowserFallbackEligibleImageFailure(mappedError)) {
                val fallback = imageFetchFallback
                if (fallback != null) {
                    val recovered = fallback.fetchBytes(currentUrl, currentHeaders, resolvedId, isCover = false)
                    if (recovered != null && recovered.isNotEmpty() && looksLikeImageMagic(recovered)) {
                        withContext(Dispatchers.IO) {
                            java.nio.file.Files.write(
                                partFile,
                                recovered,
                                java.nio.file.StandardOpenOption.CREATE,
                                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                            )
                            try {
                                java.nio.file.Files.move(
                                    partFile,
                                    targetFile,
                                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                )
                            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                                java.nio.file.Files.move(
                                    partFile,
                                    targetFile,
                                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                )
                            }
                        }
                        return recovered.size.toLong()
                    }
                }
            }
            throw mappedError
        }
    }

    private suspend fun executeViaHttpClient(
        route: ResolvedRoute,
        method: String,
        url: String,
        initialHeaders: Map<String, String>,
        body: String?,
        bodyBytes: ByteArray? = null,
        timeoutMillis: Long,
        allowedAuthOrigins: Set<String>,
        discardBody: Boolean,
        followRedirects: Boolean,
        maxBodyBytes: Long = Long.MAX_VALUE,
    ): RawHttpResponse {
        val managed = acquireManagedClient(route)
        try {
            var currentUrl = url
            var currentMethod = method
            var currentBody = body
            var currentBodyBytes = bodyBytes
            var currentHeaders = initialHeaders
            var redirects = 0
            while (true) {
                val req = buildJdkRequest(
                    currentUrl,
                    currentMethod,
                    currentHeaders,
                    currentBody,
                    Duration.ofMillis(timeoutMillis),
                    currentBodyBytes,
                )
                val resp = sendAsyncCancellable(managed.client, req, discardBody, maxBodyBytes, timeoutMillis)
                val status = resp.status
                if (followRedirects && redirects < MAX_REDIRECTS) {
                    val loc = resp.firstHeader("Location")
                    val next = resolveRedirectStep(
                        currentUrl = currentUrl,
                        currentMethod = currentMethod,
                        currentBody = currentBody,
                        currentHeaders = currentHeaders,
                        status = status,
                        locationHeader = loc,
                        allowedAuthOrigins = allowedAuthOrigins,
                    )
                    if (next != null) {
                        if (next.nextMethod != currentMethod && next.nextMethod == "GET") {
                            currentBodyBytes = null
                        }
                        currentUrl = next.nextUrl
                        currentMethod = next.nextMethod
                        currentBody = next.nextBody
                        currentHeaders = next.nextHeaders
                        redirects++
                        continue
                    }
                }
                return resp
            }
        } finally {
            managed.release()
        }
    }

    private suspend fun sendAsyncCancellable(
        client: HttpClient,
        req: HttpRequest,
        discardBody: Boolean,
        maxBodyBytes: Long = Long.MAX_VALUE,
        timeoutMillis: Long = 30_000L,
    ): RawHttpResponse {
        if (discardBody) {
            return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                val future = client.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                continuation.invokeOnCancellation { future.cancel(true) }
                future.whenComplete { response, error ->
                    if (!continuation.isActive) return@whenComplete
                    if (error != null) {
                        continuation.resumeWith(Result.failure(error.cause ?: error))
                    } else {
                        continuation.resumeWith(
                            Result.success(
                                RawHttpResponse(
                                    status = response.statusCode(),
                                    body = ByteArray(0),
                                    headers = response.headers().map(),
                                )
                            )
                        )
                    }
                }
            }
        }
        // CONSTRAINT: 必须通过流式 BodyHandlers.ofInputStream() 边读边校验 maxBodyBytes，
        // 禁止先用 ofByteArray() 整包落堆再检查大小，否则恶意或异常大响应会直接触发 OOM。
        val pendingResp = java.util.concurrent.atomic.AtomicReference<HttpResponse<InputStream>?>(null)
        val response = try {
            kotlinx.coroutines.suspendCancellableCoroutine<HttpResponse<InputStream>> { continuation ->
                val future = client.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                continuation.invokeOnCancellation {
                    future.cancel(true)
                    pendingResp.getAndSet(null)?.let { runCatching { it.body().close() } }
                }
                future.whenComplete { resp, error ->
                    if (error != null) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(error.cause ?: error))
                        }
                    } else {
                        pendingResp.set(resp)
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.success(resp))
                        } else {
                            pendingResp.getAndSet(null)?.let { runCatching { it.body().close() } }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            pendingResp.getAndSet(null)?.let { runCatching { it.body().close() } }
            throw t
        }
        val contentLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
        if (contentLength > maxBodyBytes) {
            runCatching { response.body().close() }
            throw IOException("响应体超过允许上限（>${maxBodyBytes} 字节）")
        }
        val bytes = withContext(Dispatchers.IO) {
            response.body().use { s ->
                val out = ByteArrayOutputStream()
                copyStreamCancellable(
                    stream = s,
                    maxBytes = maxBodyBytes,
                    idleTimeoutMs = timeoutMillis,
                    totalTimeoutMs = timeoutMillis,
                ) { chunk, n -> out.write(chunk, 0, n) }
                out.toByteArray()
            }
        }
        return RawHttpResponse(
            status = response.statusCode(),
            body = bytes,
            headers = response.headers().map(),
        )
    }

    private suspend fun <T> openStreamViaHttpClient(
        route: ResolvedRoute,
        method: String,
        url: String,
        initialHeaders: Map<String, String>,
        body: String?,
        readTimeoutMillis: Long,
        allowedAuthOrigins: Set<String>,
        followRedirects: Boolean,
        onResponse: suspend (StreamHttpResponse) -> T,
    ): T {
        val managed = acquireManagedClient(route)
        try {
            var currentUrl = url
            var currentMethod = method
            var currentBody = body
            var currentHeaders = initialHeaders
            var redirects = 0
            while (true) {
                val req = buildJdkRequest(currentUrl, currentMethod, currentHeaders, currentBody, Duration.ofMillis(readTimeoutMillis))
                val pendingResp = java.util.concurrent.atomic.AtomicReference<HttpResponse<InputStream>?>(null)
                val resp = try {
                    kotlinx.coroutines.suspendCancellableCoroutine<HttpResponse<InputStream>> { continuation ->
                        val future = managed.client.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                        continuation.invokeOnCancellation {
                            future.cancel(true)
                            pendingResp.getAndSet(null)?.let { runCatching { it.body().close() } }
                        }
                        future.whenComplete { response, error ->
                            if (error != null) {
                                if (continuation.isActive) {
                                    continuation.resumeWith(Result.failure(error.cause ?: error))
                                }
                            } else {
                                pendingResp.set(response)
                                if (continuation.isActive) {
                                    continuation.resumeWith(Result.success(response))
                                } else {
                                    pendingResp.getAndSet(null)?.let { runCatching { it.body().close() } }
                                }
                            }
                        }
                    }
                } catch (t: Throwable) {
                    pendingResp.getAndSet(null)?.let { runCatching { it.body().close() } }
                    throw t
                }
                pendingResp.set(null)
                val status = resp.statusCode()
                val headerMap = resp.headers().map()
                if (followRedirects && redirects < MAX_REDIRECTS) {
                    val loc = resp.headers().firstValue("Location").orElse(null)
                    val next = resolveRedirectStep(
                        currentUrl = currentUrl,
                        currentMethod = currentMethod,
                        currentBody = currentBody,
                        currentHeaders = currentHeaders,
                        status = status,
                        locationHeader = loc,
                        allowedAuthOrigins = allowedAuthOrigins,
                    )
                    if (next != null) {
                        runCatching { resp.body().close() }
                        currentUrl = next.nextUrl
                        currentMethod = next.nextMethod
                        currentBody = next.nextBody
                        currentHeaders = next.nextHeaders
                        redirects++
                        continue
                    }
                }
                return resp.body().use { stream ->
                    coroutineScope {
                        // CONSTRAINT: 响应头到达后由独立 UNDISPATCHED 协程在 Cancelling 阶段立刻关闭流，唤醒阻塞中的 InputStream.read()。
                        val cancelCloser = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                runCatching { stream.close() }
                            }
                        }
                        try {
                            onResponse(StreamHttpResponse(status = status, headers = headerMap, body = stream))
                        } catch (e: Throwable) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            throw e
                        } finally {
                            cancelCloser.cancel()
                        }
                    }
                }
            }
        } finally {
            managed.release()
        }
    }

    private suspend fun executeViaSocks5(
        endpoint: ProxyEndpoint,
        method: String,
        url: String,
        initialHeaders: Map<String, String>,
        body: String?,
        bodyBytes: ByteArray? = null,
        timeoutMillis: Long,
        allowedAuthOrigins: Set<String>,
        discardBody: Boolean,
        followRedirects: Boolean,
        maxBodyBytes: Long = Long.MAX_VALUE,
    ): RawHttpResponse {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(endpoint.host, endpoint.port))
        return withContext(Dispatchers.IO) {
            var currentUrl = url
            var currentMethod = method
            var currentBody = body
            var currentBodyBytes = bodyBytes
            var currentHeaders = initialHeaders
            val connTimeout = timeoutMillis.coerceAtMost(15_000L).toInt().coerceAtLeast(1_000)
            val readTimeout = timeoutMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1_000)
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
                        if (currentBodyBytes != null || currentBody != null) {
                            conn.doOutput = true
                            val payload = currentBodyBytes ?: currentBody!!.toByteArray(Charsets.UTF_8)
                            conn.outputStream.use { it.write(payload) }
                        }
                        val status = conn.responseCode
                        val headerMap = extractHeaderMap(conn)
                        val loc = if (followRedirects && redirects < MAX_REDIRECTS) {
                            conn.getHeaderField("Location")?.trim().orEmpty()
                        } else {
                            ""
                        }
                        if (loc.isNotEmpty() && status in setOf(301, 302, 303, 307, 308)) {
                            Pair(RawHttpResponse(status, ByteArray(0), headerMap), loc)
                        } else {
                            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                            val bytes = if (discardBody || currentMethod.equals("HEAD", ignoreCase = true)) {
                                runCatching { stream?.use { it.transferTo(java.io.OutputStream.nullOutputStream()) } }
                                ByteArray(0)
                            } else {
                                stream?.use { s ->
                                    val out = ByteArrayOutputStream()
                                    copyStreamCancellable(
                                        stream = s,
                                        maxBytes = maxBodyBytes,
                                        idleTimeoutMs = timeoutMillis,
                                        totalTimeoutMs = timeoutMillis,
                                    ) { chunk, n -> out.write(chunk, 0, n) }
                                    out.toByteArray()
                                } ?: ByteArray(0)
                            }
                            Pair(RawHttpResponse(status, bytes, headerMap), "")
                        }
                    } catch (e: Throwable) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        throw e
                    } finally {
                        cancelDisconnect.cancel()
                        runCatching { conn.disconnect() }
                    }
                }
                val (resp, loc) = step
                if (loc.isNotEmpty()) {
                    val next = resolveRedirectStep(
                        currentUrl = currentUrl,
                        currentMethod = currentMethod,
                        currentBody = currentBody,
                        currentHeaders = currentHeaders,
                        status = resp.status,
                        locationHeader = loc,
                        allowedAuthOrigins = allowedAuthOrigins,
                    )
                    if (next != null) {
                        if (next.nextMethod != currentMethod && next.nextMethod == "GET") {
                            currentBodyBytes = null
                        }
                        currentUrl = next.nextUrl
                        currentMethod = next.nextMethod
                        currentBody = next.nextBody
                        currentHeaders = next.nextHeaders
                        redirects++
                        continue
                    }
                }
                return@withContext resp
            }
            @Suppress("UNREACHABLE_CODE")
            RawHttpResponse(0, ByteArray(0), emptyMap())
        }
    }

    private suspend fun <T> openStreamViaSocks5(
        endpoint: ProxyEndpoint,
        method: String,
        url: String,
        initialHeaders: Map<String, String>,
        body: String?,
        connectTimeoutMillis: Long,
        readTimeoutMillis: Long,
        allowedAuthOrigins: Set<String>,
        followRedirects: Boolean,
        onResponse: suspend (StreamHttpResponse) -> T,
    ): T {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(endpoint.host, endpoint.port))
        return withContext(Dispatchers.IO) {
            var currentUrl = url
            var currentMethod = method
            var currentBody = body
            var currentHeaders = initialHeaders
            val connTimeout = connectTimeoutMillis.coerceIn(1_000L, 60_000L).toInt()
            val readTimeout = readTimeoutMillis.coerceIn(1_000L, Int.MAX_VALUE.toLong()).toInt()
            var redirects = 0
            while (true) {
                val conn = (URI.create(currentUrl).toURL().openConnection(proxy) as java.net.HttpURLConnection)
                val cancelHolder = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                }
                var redirectedTo: RedirectDecision? = null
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
                    val headerMap = extractHeaderMap(conn)
                    if (followRedirects && redirects < MAX_REDIRECTS) {
                        val loc = conn.getHeaderField("Location")
                        val next = resolveRedirectStep(
                            currentUrl = currentUrl,
                            currentMethod = currentMethod,
                            currentBody = currentBody,
                            currentHeaders = currentHeaders,
                            status = status,
                            locationHeader = loc,
                            allowedAuthOrigins = allowedAuthOrigins,
                        )
                        if (next != null) {
                            redirectedTo = next
                        }
                    }
                    if (redirectedTo == null) {
                        val rawStream = (if (status in 200..299) conn.inputStream else conn.errorStream)
                            ?: InputStream.nullInputStream()
                        return@withContext rawStream.use { stream ->
                            coroutineScope {
                                val streamCloser = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        runCatching { stream.close() }
                                    }
                                }
                                try {
                                    onResponse(StreamHttpResponse(status = status, headers = headerMap, body = stream))
                                } catch (e: Throwable) {
                                    currentCoroutineContext().ensureActive()
                                    throw e
                                } finally {
                                    streamCloser.cancel()
                                }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    throw e
                } finally {
                    cancelHolder.cancel()
                    runCatching { conn.disconnect() }
                }
                val next = redirectedTo
                currentUrl = next.nextUrl
                currentMethod = next.nextMethod
                currentBody = next.nextBody
                currentHeaders = next.nextHeaders
                redirects++
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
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

    /** HTTP：走 `HttpClient` + `ProxySelector`（异步可中断探测，避免阻塞无法响应取消）。 */
    private fun probeHttp(host: String, port: Int): String? = try {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .proxy(proxySelectorForHttp(host, port))
            .build()
            .use { client ->
                val targets = listOf("https://www.google.com/generate_204", "https://api.bgm.tv/")
                var last: String? = null
                for (url in targets) {
                    val future = client.sendAsync(
                        HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(10))
                            .header("User-Agent", UA)
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.discarding(),
                    )
                    val resp = try {
                        future.get(10, java.util.concurrent.TimeUnit.SECONDS)
                    } catch (e: InterruptedException) {
                        future.cancel(true)
                        Thread.currentThread().interrupt()
                        throw e
                    } catch (e: Throwable) {
                        future.cancel(true)
                        throw (e.cause ?: e)
                    }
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
        sourceType: SourceId? = null,
        timeoutMillis: Long = 15_000L,
        bypassSourceInference: Boolean = false,
    ): ConditionalTextResponse {
        val merged = if (!etag.isNullOrBlank()) headers + ("If-None-Match" to etag.trim()) else headers
        val resolvedId = if (bypassSourceInference) null else (sourceType ?: inferSourceId(url, merged))
        val caps = resolvedId?.let(SourceRegistry::capabilitiesOf)
        val guardSourceId = if (caps?.guardEnabled == true) resolvedId else null
        if (guardSourceId != null) {
            SourceGuardRegistry.checkOrThrow(guardSourceId)
        }
        RateLimiterRegistry.acquire(resolvedId)
        if (guardSourceId != null) {
            // CONSTRAINT: 等令牌期间熔断可能已被其他并发请求触发，真正出站前必须复核。
            SourceGuardRegistry.checkOrThrow(guardSourceId)
        }
        val res = executeRaw(
            method = "GET",
            url = url,
            headers = merged,
            body = null,
            sourceType = resolvedId,
            timeoutMillis = timeoutMillis,
            maxBodyBytes = DEFAULT_TEXT_MAX_BODY_BYTES,
        )
        if (res.status == 304) {
            return ConditionalTextResponse(304, "", res.etag ?: etag)
        }
        val text = res.body.decodeToString()
        if (res.status !in 200..299 || res.status == 210) {
            val snippet = text.take(300)
            val retryAfterSec = parseRetryAfterSeconds(res.headers)
                ?: res.headers.entries.firstOrNull { it.key.equals("X-RateLimit-Reset", ignoreCase = true) }
                    ?.value?.firstOrNull()?.trim()?.toLongOrNull()
                    ?.let { resetEpoch -> (resetEpoch - System.currentTimeMillis() / 1000L).coerceAtLeast(0L) }
            if (guardSourceId != null && caps != null && res.status in caps.download.nonRetryableStatuses) {
                classifyHttpRestriction(res.status, retryAfterSec)?.let { (kind, sec) ->
                    SourceGuardRegistry.report(guardSourceId, kind, sec)
                }
            }
            throw HttpException(url, res.status, snippet, retryAfterMs = retryAfterSec?.coerceAtMost(86_400L)?.times(1000L))
        }
        return ConditionalTextResponse(res.status, text, res.etag)
    }

    /** GET 文本（UT）。 */
    suspend fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceId? = null,
    ): String = request(url, headers, null, sourceType).let { String(it, Charsets.UTF_8) }

    internal fun parseRetryAfterSeconds(headerValue: String?): Long? {
        val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        trimmed.toLongOrNull()?.let { return it.coerceAtLeast(0L) }
        return runCatching {
            val target = java.time.ZonedDateTime.parse(trimmed, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            (target.epochSecond - java.time.Instant.now().epochSecond).coerceAtLeast(0L)
        }.getOrNull()
    }

    private fun parseRetryAfterSeconds(headers: Map<String, List<String>>): Long? =
        parseRetryAfterSeconds(
            headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.firstOrNull()
        )?.takeIf { it > 0L }

    /**
     * 只取状态码（设置页「测试连接」/ 源地址探活用）。
     *
     * 与 [getText] 的区别：**非 2xx 不抛异常**——探活要能区分「域名可达但返回 404」
     * 和「根本连不上」，这两种情况对用户的意义完全不同。
     */
    suspend fun statusOf(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceId? = null,
        skipRateLimit: Boolean = true,
        authPolicy: AuthHeaderPolicy = AuthHeaderPolicy.RuntimeDefault,
    ): Int {
        if (!skipRateLimit) RateLimiterRegistry.acquire(sourceType, applyJitter = false)
        return executeRaw(
            method = "GET",
            url = url,
            headers = headers,
            body = null,
            sourceType = sourceType,
            timeoutMillis = 10_000L,
            authPolicy = authPolicy,
            discardBody = true,
        ).status
    }

    /** GET 二进制（图片）。 */
    suspend fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        sourceType: SourceId? = null,
    ): ByteArray = request(url, headers, null, sourceType ?: inferSourceId(url, headers))

    /** 图片请求瞬断/网关抖动时的礼貌单次重试间隔。 */
    private const val IMAGE_TRANSIENT_RETRY_DELAY_MS = 400L
    private const val IMAGE_429_DEFAULT_RETRY_DELAY_MS = 1_500L
    private const val IMAGE_429_MIN_RETRY_DELAY_MS = 800L
    private const val IMAGE_429_MAX_RETRY_DELAY_MS = 4_000L
    private const val IMAGE_429_SKIP_RETRY_THRESHOLD_MS = 10_000L

    // CONSTRAINT: 同一图片宿主返回 HTTP 429 时短暂共享冷却窗口，避免并发封面继续撞击触发站点延长封禁。
    private val imageHost429CooldownUntilMs = ConcurrentHashMap<String, Long>()

    internal fun clearImage429CooldownForTest() {
        imageHost429CooldownUntilMs.clear()
    }

    private fun imageHostKey(url: String): String? =
        runCatching { URI(url).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()

    private suspend fun awaitImageHost429Cooldown(url: String) {
        val host = imageHostKey(url) ?: return
        val until = imageHost429CooldownUntilMs[host] ?: return
        val remaining = until - System.currentTimeMillis()
        if (remaining > 0L) {
            delay(remaining.coerceAtMost(IMAGE_429_MAX_RETRY_DELAY_MS))
        } else {
            imageHost429CooldownUntilMs.remove(host, until)
        }
    }

    private fun recordImageHost429Cooldown(url: String, waitMs: Long) {
        val host = imageHostKey(url) ?: return
        val now = System.currentTimeMillis()
        if (imageHost429CooldownUntilMs.size >= 128 && !imageHost429CooldownUntilMs.containsKey(host)) {
            imageHost429CooldownUntilMs.entries.removeIf { it.value <= now }
            if (imageHost429CooldownUntilMs.size >= 128) imageHost429CooldownUntilMs.clear()
        }
        val targetUntil = now + waitMs.coerceIn(IMAGE_429_MIN_RETRY_DELAY_MS, IMAGE_429_MAX_RETRY_DELAY_MS)
        imageHost429CooldownUntilMs.merge(host, targetUntil, ::maxOf)
    }

    /** 可选的图片拉取回退处理器（例如在已装内嵌浏览器时按需复用过盾会话与 Cookie）。 */
    internal fun interface ImageFetchFallback {
        suspend fun fetchBytes(
            url: String,
            headers: Map<String, String>,
            sourceType: SourceId?,
            isCover: Boolean,
        ): ByteArray?
    }

    /** 由外部运行时按需注册的图片回退器；默认 null，保持 Http 与浏览器/插件零耦合。 */
    @Volatile
    internal var imageFetchFallback: ImageFetchFallback? = null

    internal fun isBrowserFallbackEligibleImageFailure(error: Throwable): Boolean {
        if (error is NonTransientHttpContentException) return true
        if (error is HttpException && (error.status == 403 || error.status == 503)) return true
        var cur: Throwable? = error
        var seenHandshake = false
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is javax.net.ssl.SSLPeerUnverifiedException) return false
            if (cur is javax.net.ssl.SSLHandshakeException || cur is javax.net.ssl.SSLProtocolException) {
                seenHandshake = true
            }
            cur = cur.cause
        }
        return seenHandshake
    }

    /** 漫画单图一次完整等待30秒，避免慢CDN被15秒切断后重发；正文图与封面走各自独立限速桶，按需对连接瞬断/502/504礼貌重试一次。 */
    internal suspend fun getImageBytes(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Long = 30,
        sourceType: SourceId? = null,
        isCover: Boolean = false,
        retryTransient: Boolean = true,
        preferRawRgba: Boolean = false,
    ): ByteArray {
        val resolvedType = sourceType ?: inferSourceId(url, headers)
        val isDynamicPlugin = resolvedType?.isPlugin == true
        var currentUrl = url
        var currentHeaders = headers
        val visitedUrls = LinkedHashSet<String>(4)
        var lastError: Throwable? = null
        for (hop in 0..MAX_IMAGE_ON_LOAD_FAILED_HOPS) {
            visitedUrls.add(currentUrl.trim())
            // CONSTRAINT: Dynamic JS plugins carry explicit onImageLoad/onThumbnailLoad auth headers (e.g. Authorization,
            // Cookie, ticket) targeting the image CDN URL itself; keep host config credentials excluded via ExplicitOnly.
            val imageAuthPolicy = if (isDynamicPlugin && currentHeaders.isNotEmpty()) {
                AuthHeaderPolicy.ExplicitOnly(allowedOrigins = setOf(currentUrl))
            } else {
                AuthHeaderPolicy.RuntimeDefault
            }
            try {
                suspend fun fetchOnce(checkCooldown: Boolean = true): ByteArray {
                    if (checkCooldown) awaitImageHost429Cooldown(currentUrl)
                    return request(
                        url = currentUrl,
                        headers = currentHeaders,
                        body = null,
                        type = resolvedType,
                        timeoutMillis = timeoutSeconds * 1000,
                        isCover = isCover,
                        isImage = !isCover,
                        authPolicy = imageAuthPolicy,
                    )
                }
                val raw = try {
                    try {
                        fetchOnce()
                    } catch (e: Throwable) {
                        if (e is HttpException && e.status == 429) {
                            val rawRetryMs = e.retryAfterMs
                            val cooldownMs = (rawRetryMs ?: IMAGE_429_DEFAULT_RETRY_DELAY_MS)
                                .coerceIn(IMAGE_429_MIN_RETRY_DELAY_MS, IMAGE_429_MAX_RETRY_DELAY_MS)
                            recordImageHost429Cooldown(currentUrl, cooldownMs)
                            if (!retryTransient || (rawRetryMs != null && rawRetryMs > IMAGE_429_SKIP_RETRY_THRESHOLD_MS)) {
                                throw e
                            }
                            val jitterMs = java.util.concurrent.ThreadLocalRandom.current().nextLong(0L, 250L)
                            delay(cooldownMs + jitterMs)
                            try {
                                fetchOnce(checkCooldown = false)
                            } catch (retryErr: HttpException) {
                                if (retryErr.status == 429) {
                                    val nextMs = (retryErr.retryAfterMs ?: IMAGE_429_DEFAULT_RETRY_DELAY_MS)
                                        .coerceIn(IMAGE_429_MIN_RETRY_DELAY_MS, IMAGE_429_MAX_RETRY_DELAY_MS)
                                    recordImageHost429Cooldown(currentUrl, nextMs)
                                }
                                throw retryErr
                            }
                        } else {
                            if (!retryTransient || e is CancellationException || !isTransientImageFailure(e)) throw e
                            delay(IMAGE_TRANSIENT_RETRY_DELAY_MS)
                            fetchOnce()
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException || !isBrowserFallbackEligibleImageFailure(e)) throw e
                    val fallback = imageFetchFallback ?: throw e
                    val recovered = fallback.fetchBytes(currentUrl, currentHeaders, resolvedType, isCover)
                    if (recovered != null && recovered.isNotEmpty() &&
                        (looksLikeImageMagic(recovered) || ImageByteTransforms.has(currentUrl))
                    ) {
                        recovered
                    } else {
                        throw e
                    }
                }
                return ImageByteTransforms.applyIfRegistered(currentUrl, resolvedType, raw, preferRawRgba = preferRawRgba)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
            }
            if (hop >= MAX_IMAGE_ON_LOAD_FAILED_HOPS) break
            val next = try {
                ImageLoadFailureResolvers.resolveNext(currentUrl, resolvedType)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            } ?: break
            val nextKey = next.url.trim()
            if (nextKey.isEmpty() || nextKey in visitedUrls) break
            currentHeaders = if (isSameOriginUrl(currentUrl, next.url)) {
                mergeHeadersCaseInsensitive(currentHeaders, next.headers)
            } else {
                next.headers
            }
            currentUrl = next.url
        }
        throw lastError ?: IllegalStateException("Image fetch failed")
    }

    private fun mergeHeadersCaseInsensitive(
        base: Map<String, String>,
        override: Map<String, String>,
    ): Map<String, String> {
        if (override.isEmpty()) return base
        if (base.isEmpty()) return override
        val merged = LinkedHashMap<String, String>(base.size + override.size)
        val keyByLower = HashMap<String, String>(base.size + override.size)
        for ((k, v) in base) {
            val lower = k.lowercase()
            keyByLower[lower]?.let { merged.remove(it) }
            keyByLower[lower] = k
            merged[k] = v
        }
        for ((k, v) in override) {
            val lower = k.lowercase()
            keyByLower[lower]?.let { merged.remove(it) }
            keyByLower[lower] = k
            merged[k] = v
        }
        return merged
    }

    /** 可取消的缩略图请求：离开页面时立即取消传输、释放推荐队列许可。 */
    internal suspend fun getThumbnailBytes(url: String, timeoutSeconds: Long = 12): ByteArray {
        val timeoutMillis = timeoutSeconds * 1000
        val res = executeRaw(
            method = "GET",
            url = url,
            headers = emptyMap(),
            body = null,
            sourceType = null,
            timeoutMillis = timeoutMillis,
            authPolicy = AuthHeaderPolicy.None,
            maxBodyBytes = DEFAULT_THUMBNAIL_MAX_BODY_BYTES,
        )
        if (res.status !in 200..299) throw HttpException(url, res.status, "thumbnail")
        return res.body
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
        sourceType: SourceId? = null,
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
    internal fun userAgentFor(type: SourceId?): String =
        type?.let { SourceConfig.userAgent(it) } ?: UA

    internal fun buildMergedHeaders(
        url: String,
        headers: Map<String, String>,
        type: SourceId?,
        authPolicy: AuthHeaderPolicy = AuthHeaderPolicy.RuntimeDefault,
    ): Map<String, String> = buildMap {
        val allowedOrigins = authorizedOriginsFor(url, type, authPolicy)
        val allowAuth = isOriginAllowed(url, allowedOrigins)
        if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            put("User-Agent", userAgentFor(type))
        }
        if (authPolicy == AuthHeaderPolicy.RuntimeDefault && type != null && allowAuth) {
            SourceConfig.authHeaders(type).forEach { (k, v) -> put(k, v) }
        }
        headers.forEach { (k, v) ->
            if (isSensitiveAuthHeader(k) && !allowAuth) {
                return@forEach
            }
            keys.firstOrNull { it.equals(k, ignoreCase = true) }?.let { remove(it) }
            put(k, v)
        }
    }

    // CONSTRAINT: JDK HttpClient 禁止手动设置以下受限及 hop-by-hop 头，否则 HttpRequest.Builder.header 会抛 IllegalArgumentException 或破坏连接复用。
    private val JDK_RESTRICTED_HEADERS: Set<String> = setOf(
        "connection",
        "content-length",
        "expect",
        "host",
        "keep-alive",
        "proxy-connection",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
    )

    private const val DEFAULT_TEXT_MAX_BODY_BYTES = 16L * 1024L * 1024L
    private const val DEFAULT_IMAGE_MAX_BODY_BYTES = 64L * 1024L * 1024L
    private const val DEFAULT_THUMBNAIL_MAX_BODY_BYTES = 16L * 1024L * 1024L
    private const val DEFAULT_DECOMPRESS_MAX_BYTES = 32L * 1024L * 1024L

    internal fun hasHeaderControlChars(text: String): Boolean =
        text.any { ch -> ch.code < 0x20 || ch.code == 0x7F }

    internal fun canonicalOriginOf(url: String): String? = runCatching {
        val u = URI(url.trim())
        val scheme = u.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = u.host?.trim()?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        val isDefaultPort = (scheme == "http" && u.port == 80) || (scheme == "https" && u.port == 443)
        val port = if (u.port > 0 && !isDefaultPort) ":${u.port}" else ""
        "$scheme://$host$port"
    }.getOrNull()

    private fun buildJdkRequest(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        timeout: Duration,
        bodyBytes: ByteArray? = null,
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
        headers.forEach { (k, v) ->
            val name = k.trim()
            if (name.isEmpty() || hasHeaderControlChars(name) || hasHeaderControlChars(v)) {
                return@forEach
            }
            if (name.lowercase(java.util.Locale.ROOT) !in JDK_RESTRICTED_HEADERS) {
                builder.header(name, v)
            }
        }
        val publisher = when {
            bodyBytes != null -> HttpRequest.BodyPublishers.ofByteArray(bodyBytes)
            body != null -> HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8)
            else -> HttpRequest.BodyPublishers.noBody()
        }
        builder.method(method.uppercase(), publisher)
        return builder.build()
    }

    internal fun stripSensitiveQueryParams(url: String): String =
        app.gamanga.desktop.source.stripSensitiveQueryParams(url)

    internal fun sanitizeUrlForLog(url: String): String =
        app.gamanga.desktop.source.sanitizeUrlForLog(url)

    // CONSTRAINT: Native wreq auto-decompresses gzip/deflate/br/zstd; JDK fallback only supports gzip/deflate.
    internal fun sanitizeAcceptEncoding(
        headers: Map<String, String>,
        stripAll: Boolean,
        allowModernEncodings: Boolean = app.gamanga.desktop.plugin.NativePluginBridge.isNativeHttpAvailable(),
    ): Map<String, String> {
        val aeEntry = headers.entries.firstOrNull { it.key.equals("Accept-Encoding", ignoreCase = true) }
            ?: return headers
        val out = LinkedHashMap<String, String>(headers.size)
        for ((k, v) in headers) {
            if (!k.equals("Accept-Encoding", ignoreCase = true)) {
                out[k] = v
            }
        }
        if (!stripAll) {
            val supported = aeEntry.value.split(',')
                .map { it.substringBefore(';').trim().lowercase() }
                .filter {
                    it == "gzip" || it == "x-gzip" || it == "deflate" || it == "identity" ||
                        (allowModernEncodings && (it == "br" || it == "zstd"))
                }
                .distinct()
            if (supported.isNotEmpty()) {
                out["Accept-Encoding"] = supported.joinToString(", ")
            }
        }
        return out
    }

    internal fun decompressBodyIfNeeded(
        rawBytes: ByteArray,
        contentEncoding: String?,
        maxBytes: Long = DEFAULT_DECOMPRESS_MAX_BYTES,
    ): ByteArray {
        if (rawBytes.isEmpty()) return rawBytes
        val encodings = contentEncoding.orEmpty()
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != "identity" }
        if (encodings.isEmpty()) return rawBytes
        if (encodings.size > 4) {
            throw NonTransientHttpContentException("Content-Encoding 嵌套层数超限")
        }
        var current = rawBytes
        // CONSTRAINT: RFC 9110 requires decoding chained Content-Encoding tokens in reverse order.
        for (enc in encodings.asReversed()) {
            current = decompressSingleEncoding(current, enc, maxBytes)
        }
        return current
    }

    private fun decompressSingleEncoding(
        inputBytes: ByteArray,
        enc: String,
        maxBytes: Long,
    ): ByteArray {
        fun drainBounded(stream: InputStream): ByteArray = stream.use { input ->
            val out = ByteArrayOutputStream(minOf(inputBytes.size * 2, 64 * 1024).coerceAtLeast(1024))
            val buf = ByteArray(8 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    throw NonTransientHttpContentException("解压后响应体超过允许上限（>$maxBytes 字节）")
                }
                if (n > 0) out.write(buf, 0, n)
            }
            out.toByteArray()
        }
        return try {
            when (enc) {
                "gzip", "x-gzip" -> drainBounded(GZIPInputStream(ByteArrayInputStream(inputBytes)))
                "deflate" -> try {
                    drainBounded(InflaterInputStream(ByteArrayInputStream(inputBytes)))
                } catch (_: java.util.zip.ZipException) {
                    // CONSTRAINT: Some servers send raw RFC 1951 deflate without zlib wrapper headers.
                    val rawInflater = java.util.zip.Inflater(true)
                    try {
                        drainBounded(InflaterInputStream(ByteArrayInputStream(inputBytes), rawInflater))
                    } finally {
                        rawInflater.end()
                    }
                }
                else -> inputBytes
            }
        } catch (e: NonTransientHttpContentException) {
            throw e
        } catch (e: java.util.zip.ZipException) {
            throw NonTransientHttpContentException("decompress-failed: invalid $enc stream", e)
        }
    }

    internal fun looksLikeImageMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val isJpeg = b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF
        val isPng = b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
        val isGif = b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38
        val isBmp = b0 == 0x42 && b1 == 0x4D
        val isWebp = bytes.size >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
            bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
        return isJpeg || isPng || isGif || isBmp || isWebp ||
            NativeArchiveBridge.isNativeDecodedImageBytes(bytes)
    }

    private suspend fun request(
        url: String,
        headers: Map<String, String>,
        body: String?,
        type: SourceId?,
        timeoutMillis: Long = 30_000,
        isCover: Boolean = false,
        isImage: Boolean = false,
        authPolicy: AuthHeaderPolicy = AuthHeaderPolicy.RuntimeDefault,
    ): ByteArray {
        val resolvedId = type ?: inferSourceId(url, headers)
        val caps = resolvedId?.let(SourceRegistry::capabilitiesOf)
        val guardSourceId = if (caps?.guardEnabled == true) resolvedId else null
        if (guardSourceId != null) {
            SourceGuardRegistry.checkOrThrow(guardSourceId)
        }
        when {
            isCover -> RateLimiterRegistry.acquireCover(resolvedId)
            isImage -> RateLimiterRegistry.acquireImage(resolvedId)
            else -> RateLimiterRegistry.acquire(resolvedId)
        }
        if (guardSourceId != null) {
            // CONSTRAINT: 等令牌期间其他并发请求可能已触发熔断，真正出站前复核以保证熔断后零新增发送。
            SourceGuardRegistry.checkOrThrow(guardSourceId)
        }
        val effectiveHeaders = sanitizeAcceptEncoding(headers, stripAll = isImage || isCover)
        val maxBytes = if (isImage || isCover) DEFAULT_IMAGE_MAX_BODY_BYTES else DEFAULT_TEXT_MAX_BODY_BYTES
        val res = executeRaw(
            method = if (body == null) "GET" else "POST",
            url = url,
            headers = effectiveHeaders,
            body = body,
            sourceType = resolvedId,
            timeoutMillis = timeoutMillis,
            authPolicy = authPolicy,
            maxBodyBytes = maxBytes,
        )
        val contentEncoding = res.firstHeader("Content-Encoding")
        if (res.status !in 200..299 || res.status == 210) {
            // CONSTRAINT: Check HTTP status and report circuit-breaker state before full decompression
            // so a malformed or oversized error payload cannot mask 403/429/503 status handling.
            val snippetBytes = runCatching {
                decompressBodyIfNeeded(res.body, contentEncoding, maxBytes = 64L * 1024L)
            }.getOrElse { res.body }
            val snippet = snippetBytes.decodeToString().take(300)
            val retryAfterSec = parseRetryAfterSeconds(res.headers)
            if (guardSourceId != null && caps != null && res.status in caps.download.nonRetryableStatuses) {
                classifyHttpRestriction(res.status, retryAfterSec)?.let { (kind, sec) ->
                    SourceGuardRegistry.report(guardSourceId, kind, sec)
                }
            }
            throw HttpException(url, res.status, snippet, retryAfterMs = retryAfterSec?.coerceAtMost(86_400L)?.times(1000L))
        }
        val decodedBody = decompressBodyIfNeeded(res.body, contentEncoding, maxBytes = maxBytes)
        if ((isImage || isCover)) {
            val contentType = res.firstHeader("Content-Type")?.trim()?.lowercase().orEmpty()
            if (contentType.startsWith("text/html") && !looksLikeImageMagic(decodedBody)) {
                throw NonTransientHttpContentException("html-response: non-image Content-Type text/html")
            }
        }
        return decodedBody
    }
}

/**
 * 解析最终生效代理端点（纯函数，便于单测）。
 *
 * 优先级：
 * 1. [SourceId.LOCAL] 恒为 null；
 * 2. 若 [overrides] 为该源设置了 [SourceProxyMode.DIRECT] -> null；
 * 3. 若 [overrides] 设置了有效 [SourceProxyMode.CUSTOM] -> 该自定义代理端点（不受全局开/关影响）；
 * 4. [SourceProxyMode.FOLLOW_GLOBAL] 或未设置 -> 遵循 [global]，若无 override 且旧 [legacyFollowGlobal] 返回 false 则直连。
 */
internal fun resolveSourceProxy(
    type: SourceId?,
    global: Http.ProxyConfig,
    overrides: Map<SourceId, SourceProxyConfig>,
    legacyFollowGlobal: (SourceId) -> Boolean = { true },
): ProxyEndpoint? {
    if (type?.isLocal == true) return null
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
internal fun inferSourceId(url: String, headers: Map<String, String> = emptyMap()): SourceId? =
    SourceRegistry.inferSourceId(url, headers)

/** 明确非瞬时的响应体异常（如 200 HTML 拦截页、损坏压缩流或解压超限），不触发图片重试。 */
internal class NonTransientHttpContentException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** 仅对网络瞬时断连（非超时 IOException）与 CDN 网关临时错误（502/504）放行单次重试，严格跳过超时、非瞬时内容异常与 403/404/429/210/503。 */
internal fun isTransientImageFailure(error: Throwable): Boolean = when (error) {
    is CancellationException -> false
    is SourceRestrictedException -> false
    is NonTransientHttpContentException -> false
    is java.net.http.HttpTimeoutException -> false
    is java.net.SocketTimeoutException -> false
    is HttpException -> error.status in setOf(502, 504)
    is IOException -> true
    else -> false
}

class HttpException(
    rawUrl: String,
    val status: Int,
    rawSnippet: String,
    val retryAfterMs: Long? = null,
) :
    RuntimeException("HTTP $status @ ${sanitizeUrlForLog(rawUrl)}: ${app.gamanga.desktop.core.sanitizeText(rawSnippet)}") {
    val url: String = sanitizeUrlForLog(rawUrl)
    val snippet: String = app.gamanga.desktop.core.sanitizeText(rawSnippet)
}

private val SENSITIVE_QUERY_PARAM_NAMES = setOf(
    "apikey",
    "api_key",
    "token",
    "access_token",
    "auth_key",
    "authkey",
    "password",
    "passwd",
    "secret",
)

/**
 * 剥离 URL 查询串中的敏感认证参数（保留其余查询参数与片段），
 * 确保持久化记录、备份、断点缓存与跨源重定向不携带明文凭据。
 */
internal fun stripSensitiveQueryParams(url: String): String {
    val qIdx = url.indexOf('?')
    if (qIdx < 0) return url
    val hashIdx = url.indexOf('#', startIndex = qIdx + 1)
    val base = url.substring(0, qIdx)
    val query = if (hashIdx >= 0) url.substring(qIdx + 1, hashIdx) else url.substring(qIdx + 1)
    val fragment = if (hashIdx >= 0) url.substring(hashIdx) else ""
    if (query.isEmpty()) return url
    var changed = false
    val kept = query.split('&').filter { pair ->
        val rawName = pair.substringBefore('=').trim()
        val decodedName = runCatching { java.net.URLDecoder.decode(rawName, Charsets.UTF_8) }
            .getOrDefault(rawName)
            .lowercase()
        val drop = decodedName in SENSITIVE_QUERY_PARAM_NAMES
        if (drop) changed = true
        !drop
    }
    if (!changed) return url
    val rebuiltQuery = kept.joinToString("&")
    return if (rebuiltQuery.isEmpty()) "$base$fragment" else "$base?$rebuiltQuery$fragment"
}

/** 脱敏用于异常消息或日志的 URL（去除内联 userinfo 密码与敏感查询参数）。 */
internal fun sanitizeUrlForLog(url: String): String {
    val noQuerySecrets = stripSensitiveQueryParams(url)
    return noQuerySecrets.replace(
        Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\s:@]+:[^/\s@]+@)"""),
        "$1***@",
    )
}

internal fun isKavitaMediaUrl(url: String): Boolean {
    val path = runCatching { URI(url).path }.getOrNull()?.lowercase() ?: return false
    return path.startsWith("/api/image/") || path.startsWith("/api/reader/image")
}

/**
 * 兼容依赖查询参数鉴权的旧版 Kavita 媒体端点：仅在发往受信任同源且目标为 Kavita 媒体路径时，
 * 在出站前临时附加本机运行时 API Key；不修改任何持久化或缓存键 URL。
 */
internal fun attachKavitaMediaAuthIfNeeded(
    url: String,
    headers: Map<String, String>,
    type: SourceId?,
    allowedOrigins: Set<String>,
    authPolicy: AuthHeaderPolicy,
): String {
    if (type != SourceId.KAVITA || authPolicy == AuthHeaderPolicy.None) return url
    if (!Http.isOriginAllowed(url, allowedOrigins) || !isKavitaMediaUrl(url)) return url
    val query = runCatching { URI(url).rawQuery }.getOrNull().orEmpty()
    val hasApiKey = query.split('&').any { pair ->
        pair.substringBefore('=').equals("apiKey", ignoreCase = true)
    }
    if (hasApiKey) return url
    val headerKey = headers.entries
        .firstOrNull { it.key.equals("x-api-key", ignoreCase = true) }
        ?.value
        ?.trim()
        .orEmpty()
    val runtimeKey = if (authPolicy == AuthHeaderPolicy.RuntimeDefault) {
        SourceConfig.effective(SourceId.KAVITA).apiKey.trim()
    } else {
        ""
    }
    val key = headerKey.ifEmpty { runtimeKey }
    if (key.isEmpty()) return url
    val encoded = java.net.URLEncoder.encode(key, Charsets.UTF_8)
    val hashIdx = url.indexOf('#')
    val beforeHash = if (hashIdx >= 0) url.substring(0, hashIdx) else url
    val fragment = if (hashIdx >= 0) url.substring(hashIdx) else ""
    val sep = if ('?' in beforeHash) '&' else '?'
    return "$beforeHash${sep}apiKey=$encoded$fragment"
}

/**
 * 通用图片字节后处理钩子注册表（如响应解密、像素解扰）。
 *
 * CONSTRAINT: 保持主程序图片加载、缓存与下载链路与插件系统零耦合；仅按规范化 URL
 * 绑定有界 LRU 变换器，适配器关闭时按 ownerId 及时回收。
 */
internal object ImageByteTransforms {
    private const val MAX_ENTRIES = 2048

    private data class Entry(
        val ownerId: String?,
        val transform: suspend (bytes: ByteArray, preferRawRgba: Boolean) -> ByteArray,
    )

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    fun register(
        url: String,
        ownerId: String? = null,
        transform: suspend (ByteArray) -> ByteArray,
    ) = registerWithRawOption(url, ownerId) { bytes, _ -> transform(bytes) }

    fun registerWithRawOption(
        url: String,
        ownerId: String? = null,
        transform: suspend (bytes: ByteArray, preferRawRgba: Boolean) -> ByteArray,
    ) {
        val key = url.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            val existing = entries[key]
            if (existing != null && existing.ownerId != null && ownerId != null && existing.ownerId != ownerId) {
                return
            }
            entries[key] = Entry(ownerId = ownerId, transform = transform)
        }
    }

    fun unregister(url: String, ownerId: String? = null) {
        val key = url.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            val existing = entries[key] ?: return
            if (ownerId == null || existing.ownerId == ownerId) {
                entries.remove(key)
            }
        }
    }

    fun has(url: String): Boolean {
        val key = url.trim()
        if (key.isEmpty()) return false
        return synchronized(lock) { entries.containsKey(key) }
    }

    fun clearOwner(ownerId: String) {
        synchronized(lock) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.ownerId == ownerId) it.remove()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) { entries.clear() }
    }

    suspend fun applyIfRegistered(
        url: String,
        sourceType: SourceId?,
        bytes: ByteArray,
        preferRawRgba: Boolean = false,
    ): ByteArray {
        val key = url.trim()
        if (key.isEmpty()) return bytes
        val entry = synchronized(lock) { entries[key] } ?: return bytes
        if (entry.ownerId != null && sourceType != null && entry.ownerId != sourceType.raw) {
            return bytes
        }
        return entry.transform(bytes, preferRawRgba)
    }
}

internal const val MAX_IMAGE_ON_LOAD_FAILED_HOPS = 2

internal data class ImageFallbackTarget(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * 通用图片加载失败回退钩子注册表（对应插件 onImageLoad / onThumbnailLoad 返回的 onLoadFailed）。
 *
 * CONSTRAINT: 保持主程序图片加载链路与插件系统零耦合；按规范化 URL 绑定有界 LRU 解析器，
 * 适配器关闭时按 ownerId 及时回收，并由 Http.getImageBytes 限制最大回退跳数防止循环。
 */
internal object ImageLoadFailureResolvers {
    private const val MAX_ENTRIES = 2048

    private data class Entry(
        val ownerId: String?,
        val resolve: suspend () -> ImageFallbackTarget?,
    )

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    fun register(
        url: String,
        ownerId: String? = null,
        resolve: suspend () -> ImageFallbackTarget?,
    ) {
        val key = url.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            val existing = entries[key]
            if (existing != null && existing.ownerId != null && ownerId != null && existing.ownerId != ownerId) {
                return
            }
            entries[key] = Entry(ownerId = ownerId, resolve = resolve)
        }
    }

    fun unregister(url: String, ownerId: String? = null) {
        val key = url.trim()
        if (key.isEmpty()) return
        synchronized(lock) {
            val existing = entries[key] ?: return
            if (ownerId == null || existing.ownerId == ownerId) {
                entries.remove(key)
            }
        }
    }

    fun clearOwner(ownerId: String) {
        synchronized(lock) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.ownerId == ownerId) it.remove()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) { entries.clear() }
    }

    suspend fun resolveNext(
        url: String,
        sourceType: SourceId?,
    ): ImageFallbackTarget? {
        val key = url.trim()
        if (key.isEmpty()) return null
        val entry = synchronized(lock) { entries[key] } ?: return null
        if (entry.ownerId != null && sourceType != null && entry.ownerId != sourceType.raw) {
            return null
        }
        return entry.resolve()
    }
}
