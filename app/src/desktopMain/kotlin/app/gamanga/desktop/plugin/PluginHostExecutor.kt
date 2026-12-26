package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.source.RawHttpResponse
import app.gamanga.desktop.source.SourceBrowserPolicy
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.SourceRestrictionKind
import app.gamanga.desktop.source.classifyHttpRestriction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

internal fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
internal fun JsonElement?.asBooleanOrNull(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
internal fun JsonElement?.asLongOrNull(): Long? = (this as? JsonPrimitive)?.longOrNull
internal fun JsonElement?.asIntOrNull(): Int? = (this as? JsonPrimitive)?.intOrNull
internal fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject
internal fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

/** 插件执行异常（含脚本抛错、超时中断或 Host-Effect 越权）。 */
class PluginExecutionException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 插件出站 HTTP 请求参数（经沙箱校验后交由宿主执行）。 */
data class PluginHttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String?,
    val responseType: String = "text",
    val bodyIsBase64: Boolean = false,
)

/** 插件出站 HTTP 响应结果。 */
data class PluginHttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val url: String,
    val setCookies: List<String> = emptyList(),
    val bodyBase64: String? = null,
    val isHumanVerification: Boolean = false,
)

/**
 * 非阻塞 Host-Effect 协程调度器。
 *
 * CONSTRAINT: 原生 FFM 调用全部在 [Dispatchers.IO] 执行并配合协作式 Host-Effect 循环，
 * 避免阻塞 UI 或在异步等待 HTTP 时占用 QuickJS 线程；协程取消时立即调用 [NativePluginHandle.cancel]
 * 触发 QuickJS 原生字节码中断。
 */
class PluginHostExecutor(
    private val sourceId: SourceId,
    private val handle: NativePluginHandle,
    private val limits: PluginSandboxLimits = PluginSandboxLimits(),
    private val kvStore: PluginKvStore = InMemoryPluginKvStore(),
    private val httpExecutor: suspend (PluginHttpRequest) -> PluginHttpResponse = { req ->
        executeHostHttp(sourceId, req, limits)
    },
    private val browserPolicy: SourceBrowserPolicy = SourceBrowserPolicy(),
    private val browserBackend: PluginBrowserBackend = JcefPluginBrowserBackend,
    private val browserPolicyProvider: () -> SourceBrowserPolicy = { browserPolicy },
    private val useDefaultHttpExecutor: Boolean = false,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val callMutex = Mutex()
    private val cookiePersistLock = Any()
    private val cookieJar = PluginCookieJar(onChanged = ::persistCookiesToKv)

    init {
        kvStore.get(HOST_COOKIES_KEY).asArrayOrNull()?.let { persisted ->
            cookieJar.restoreFromJson(persisted, allowLoopbackForTest = limits.allowLoopbackForTest)
        }
        restorePersistedBrowserState()
    }

    private fun restorePersistedBrowserState() {
        val nowWall = System.currentTimeMillis()
        val nowMono = monotonicNowMs()
        kvStore.get(HOST_UA_MAP_KEY).asObjectOrNull()?.let { obj ->
            for ((originKey, el) in obj.entries) {
                val entry = el.asObjectOrNull() ?: continue
                val ua = entry["ua"].asStringOrNull()?.takeIf { it.isNotBlank() && !hasHeaderControlChars(it) } ?: continue
                val expWall = entry["exp"].asLongOrNull() ?: continue
                val remain = expWall - nowWall
                if (remain > 0L) {
                    putBounded(hostUserAgents, originKey, ua to (nowMono + remain))
                }
            }
        }
        kvStore.get(HOST_BROWSER_ORIGINS_KEY).asObjectOrNull()?.let { obj ->
            for ((originKey, el) in obj.entries) {
                val expWall = el.asLongOrNull() ?: continue
                val remain = expWall - nowWall
                if (remain > 0L) {
                    putBounded(browserPreferredOrigins, originKey, nowMono + remain)
                }
            }
        }
    }

    private fun persistBrowserStateToKv(origins: Collection<String>) {
        if (origins.isEmpty()) return
        val nowWall = System.currentTimeMillis()
        val nowMono = monotonicNowMs()
        runCatching {
            val uaObj = buildJsonObject {
                val cur = kvStore.get(HOST_UA_MAP_KEY).asObjectOrNull()
                val merged = linkedMapOf<String, Pair<String, Long>>()
                cur?.entries?.forEach { (k, v) ->
                    val o = v.asObjectOrNull() ?: return@forEach
                    val ua = o["ua"].asStringOrNull() ?: return@forEach
                    val exp = o["exp"].asLongOrNull() ?: return@forEach
                    if (exp > nowWall) merged[k] = ua to exp
                }
                for (origin in origins) {
                    val entry = hostUserAgents[origin] ?: continue
                    val remain = entry.second - nowMono
                    if (remain > 0L) merged[origin] = entry.first to (nowWall + remain)
                }
                val trimmed = merged.entries.toList().takeLast(MAX_PERSISTED_ORIGINS)
                for ((k, pair) in trimmed) {
                    put(k, buildJsonObject {
                        put("ua", pair.first)
                        put("exp", pair.second)
                    })
                }
            }
            if (uaObj.isEmpty()) kvStore.delete(HOST_UA_MAP_KEY) else kvStore.set(HOST_UA_MAP_KEY, uaObj)

            val prefObj = buildJsonObject {
                val cur = kvStore.get(HOST_BROWSER_ORIGINS_KEY).asObjectOrNull()
                val merged = linkedMapOf<String, Long>()
                cur?.entries?.forEach { (k, v) ->
                    val exp = v.asLongOrNull() ?: return@forEach
                    if (exp > nowWall) merged[k] = exp
                }
                for (origin in origins) {
                    val expMono = browserPreferredOrigins[origin] ?: continue
                    val remain = expMono - nowMono
                    if (remain > 0L) merged[origin] = nowWall + remain
                }
                val trimmed = merged.entries.toList().takeLast(MAX_PERSISTED_ORIGINS)
                for ((k, exp) in trimmed) {
                    put(k, exp)
                }
            }
            if (prefObj.isEmpty()) kvStore.delete(HOST_BROWSER_ORIGINS_KEY) else kvStore.set(HOST_BROWSER_ORIGINS_KEY, prefObj)
        }
    }

    /** 将用户在内嵌浏览器完成过盾/登录后的详细 Cookie、UA 与路由偏好同步并固化至插件隔离容器。 */
    internal suspend fun syncSessionFromBrowser(
        visitedUrls: List<String>,
        cookiesByUrl: Map<String, List<app.gamanga.desktop.core.webview.ExportedCefCookie>>,
        userAgent: String?,
        preferBrowser: Boolean,
    ): Boolean = callMutex.withLock {
        var importedAny = false
        val touchedOrigins = linkedSetOf<String>()
        val safeUa = userAgent?.trim()?.takeIf { it.isNotEmpty() && !hasHeaderControlChars(it) }
        for ((url, cookies) in cookiesByUrl) {
            if (cookies.isEmpty()) continue
            val validatedUrl = runCatching {
                PluginSandboxPolicy.validateCookieTargetUrlSyntax(url, limits.allowLoopbackForTest)
            }.getOrNull() ?: continue
            val targetHost = runCatching {
                URI(validatedUrl).host?.trim()?.lowercase()?.trimEnd('.')
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            val cookieArr = buildDetailedCookieJsonArray(targetHost, cookies)
            cookieJar.setFromJson(validatedUrl, cookieArr)
            importedAny = true
            originOf(validatedUrl)?.let { touchedOrigins += it }
        }
        for (raw in visitedUrls) {
            originOf(raw)?.let { touchedOrigins += it }
        }
        val expireMono = monotonicNowMs() + BROWSER_PREFERRED_TTL_MS
        for (origin in touchedOrigins) {
            runCatching { URI(origin).host }.getOrNull()?.let { PluginSandboxPolicy.invalidateNegativeDns(it) }
            if (safeUa != null) {
                putBounded(hostUserAgents, origin, safeUa to expireMono)
            }
            if (preferBrowser) {
                putBounded(browserPreferredOrigins, origin, expireMono)
            }
            challengeCooldownUntilMs.remove(origin)
        }
        if (touchedOrigins.isNotEmpty()) {
            persistBrowserStateToKv(touchedOrigins)
            SourceGuardRegistry.clear(sourceId)
        }
        importedAny || touchedOrigins.isNotEmpty()
    }

    private fun persistCookiesToKv() {
        synchronized(cookiePersistLock) {
            runCatching {
                val exported = cookieJar.exportAllAsJson()
                if (exported.isEmpty()) {
                    kvStore.delete(HOST_COOKIES_KEY)
                    return
                }
                var trimmed = exported
                var dropped = 0
                while (trimmed.isNotEmpty() && exceedsUtf8ByteLimit(trimmed.toString(), MAX_PERSISTED_COOKIES_BYTES)) {
                    trimmed = JsonArray(trimmed.drop(1))
                    dropped++
                }
                if (dropped > 0) {
                    AppLog.w("Plugin", "$sourceId 持久化 Cookie 超过上限，已裁剪最早 $dropped 条")
                }
                if (trimmed.isEmpty()) {
                    kvStore.delete(HOST_COOKIES_KEY)
                } else {
                    kvStore.set(HOST_COOKIES_KEY, trimmed)
                }
            }.onFailure { err ->
                AppLog.w("Plugin", "$sourceId 持久化 Cookie 写盘失败：${sanitizeSensitiveText(err.message.orEmpty())}")
            }
        }
    }

    /** 将宿主页内嵌浏览器导出的 Cookie 按各自分组 URL 隔离写入插件容器并持久化。 */
    internal suspend fun importCookiesByHost(urlCookies: Map<String, Map<String, String>>): Boolean {
        val normalized = urlCookies.entries.filter { it.value.isNotEmpty() }
        if (normalized.isEmpty()) return false
        return callMutex.withLock {
            var importedAny = false
            for ((url, cookies) in normalized) {
                val validatedUrl = PluginSandboxPolicy.validateCookieTargetUrlSyntax(
                    rawUrl = url,
                    allowLoopbackForTest = limits.allowLoopbackForTest,
                )
                val targetHost = runCatching {
                    URI(validatedUrl).host?.trim()?.lowercase()?.trimEnd('.')
                }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
                val cookieArr = buildJsonArray {
                    for ((k, v) in cookies) {
                        add(
                            buildJsonObject {
                                put("name", k)
                                put("value", v)
                                put("domain", targetHost)
                                put("secure", validatedUrl.startsWith("https://", ignoreCase = true))
                                put("httpOnly", false)
                            },
                        )
                    }
                }
                cookieJar.setFromJson(validatedUrl, cookieArr)
                importedAny = true
            }
            importedAny
        }
    }

    /** 导出当前内存 Cookie 容器快照，供登录失败时无损回滚。 */
    internal fun snapshotCookies(): JsonArray = cookieJar.exportAllAsJson()

    /** 使用先前保存的快照完整恢复 Cookie 容器并持久化。 */
    internal fun restoreCookiesSnapshot(snapshot: JsonArray) {
        synchronized(cookiePersistLock) {
            cookieJar.replaceAllFromJson(snapshot, allowLoopbackForTest = limits.allowLoopbackForTest)
            persistCookiesToKv()
        }
    }

    /** 清空当前插件隔离容器中的全部 Cookie 与持久化记录（登出时调用）。 */
    internal fun clearAllCookies() {
        synchronized(cookiePersistLock) {
            cookieJar.clearAll()
            runCatching { kvStore.delete(HOST_COOKIES_KEY) }
        }
    }

    /** 串行化外部原生图像回调调用，避免与常规 JS 调用竞态覆写取消代际。 */
    internal suspend fun <T> withCallLock(block: suspend () -> T): T = callMutex.withLock { block() }

    /** 执行一次插件方法，驱动完整 Host-Effect 循环并返回最终结果。 */
    suspend fun invoke(
        method: String,
        args: JsonObject = buildJsonObject {},
        timeoutMs: Long = limits.defaultCallTimeoutMs,
        sensitiveValues: Collection<String> = emptyList(),
        onHttpPageVisited: ((url: String, contentType: String?) -> Unit)? = null,
    ): JsonElement = callMutex.withLock {
        invokeLocked(method, args, timeoutMs, sensitiveValues, onHttpPageVisited)
    }

    private suspend fun invokeLocked(
        method: String,
        args: JsonObject,
        timeoutMs: Long,
        sensitiveValues: Collection<String> = emptyList(),
        onHttpPageVisited: ((url: String, contentType: String?) -> Unit)? = null,
    ): JsonElement {
        // CONSTRAINT: Strip host-private keys (e.g. persisted HttpOnly cookies) before injecting __kv into JS.
        val visibleKv = kvStore.snapshot().filterKeys { !it.startsWith(HOST_PRIVATE_KEY_PREFIX) }
        val canUseNativeHttp = if (useDefaultHttpExecutor &&
            NativePluginBridge.isNativeHttpAvailable() &&
            SourceGuardRegistry.current(sourceId) == null
        ) {
            if (!limits.allowLoopbackForTest) {
                RateLimiterRegistry.acquire(sourceId)
            }
            SourceGuardRegistry.current(sourceId) == null
        } else {
            false
        }
        val enrichedArgs = buildJsonObject {
            for ((k, v) in args.entries) {
                put(k, v)
            }
            put("__kv", JsonObject(visibleKv))
            if (canUseNativeHttp) {
                put("__host_net", buildNativeHostNetConfig())
            }
        }
        val argsJson = enrichedArgs.toString()
        var stepRaw = try {
            withContext(Dispatchers.IO) {
                handle.callStart(method, argsJson, timeoutMs)
            }
        } catch (ce: CancellationException) {
            runCatching { handle.cancel() }
            throw ce
        }

        var effectCount = 0
        while (true) {
            coroutineContext.ensureActive()
            val step = json.parseToJsonElement(stepRaw).asObjectOrNull()
                ?: throw PluginExecutionException("Plugin step response is not a JSON object")
            val status = step["status"].asStringOrNull() ?: "error"

            when (status) {
                "done" -> {
                    applySyncedKvOps(step["kvOps"].asArrayOrNull())
                    applyNativeNetFeedback(step, onHttpPageVisited)
                    emitUiMessages(step["uiMessages"].asArrayOrNull())
                    val ok = step["ok"].asBooleanOrNull() == true
                    if (!ok) {
                        val rawErr = step["error"].asStringOrNull() ?: "Plugin call failed"
                        val err = sanitizeSensitiveText(rawErr, sensitiveValues)
                        AppLog.w("Plugin", "$sourceId.$method 失败：${err.lineSequence().firstOrNull().orEmpty()}")
                        throw PluginExecutionException(err)
                    }
                    return step["result"] ?: JsonNull
                }

                "effect" -> {
                    applyNativeNetFeedback(step, onHttpPageVisited)
                    effectCount++
                    if (effectCount > limits.maxEffectsPerCall) {
                        runCatching { handle.cancel() }
                        throw PluginExecutionException(
                            "插件单次调用触发的宿主 Effect 次数超过上限（${limits.maxEffectsPerCall}）",
                        )
                    }
                    val callId = step["call_id"].asLongOrNull()
                        ?: throw PluginExecutionException("Host-Effect 缺少 call_id")
                    val effectId = step["effect_id"].asLongOrNull()
                        ?: throw PluginExecutionException("Host-Effect 缺少 effect_id")
                    val kind = step["effect_kind"].asStringOrNull().orEmpty()
                    val payload = step["effect_payload"].asObjectOrNull() ?: buildJsonObject {}

                    val (ok, responseJson) = try {
                        val res = dispatchEffect(kind, payload, onHttpPageVisited)
                        true to res.toString()
                    } catch (ce: CancellationException) {
                        runCatching { handle.cancel() }
                        throw ce
                    } catch (e: Exception) {
                        val errMsg = sanitizeSensitiveText(e.message ?: e::class.simpleName.orEmpty(), sensitiveValues)
                        AppLog.w("Plugin", "$sourceId effect($kind) 失败：$errMsg")
                        false to JsonPrimitive(errMsg).toString()
                    }

                    stepRaw = try {
                        withContext(Dispatchers.IO) {
                            handle.callResume(callId, effectId, ok, responseJson, timeoutMs)
                        }
                    } catch (ce: CancellationException) {
                        runCatching { handle.cancel() }
                        throw ce
                    }
                }

                else -> {
                    applySyncedKvOps(step["kvOps"].asArrayOrNull())
                    applyNativeNetFeedback(step, onHttpPageVisited)
                    emitUiMessages(step["uiMessages"].asArrayOrNull())
                    val rawErr = step["error"].asStringOrNull()
                        ?: "Unexpected plugin step status: $status"
                    throw PluginExecutionException(sanitizeSensitiveText(rawErr, sensitiveValues))
                }
            }
        }
    }

    private suspend fun dispatchEffect(
        kind: String,
        payload: JsonObject,
        onHttpPageVisited: ((url: String, contentType: String?) -> Unit)? = null,
    ): JsonElement = when (kind) {
        "http" -> handleHttpEffect(payload, onHttpPageVisited)
        "storage" -> handleStorageEffect(payload)
        "guard" -> handleGuardEffect(payload)
        "sleep" -> handleSleepEffect(payload)
        "cookie" -> handleCookieEffect(payload)
        "browser" -> PluginBrowserBridge.dispatch(
            sourceId = sourceId,
            browserPolicy = browserPolicyProvider(),
            limits = limits,
            payload = payload,
            backend = browserBackend,
        )
        else -> throw PluginExecutionException("不支持的宿主 Effect 类型：$kind")
    }

    private fun buildNativeHostNetConfig(): JsonObject {
        val route = Http.resolveRoute(sourceId, null)
        val proxyUrl = when (route) {
            is app.gamanga.desktop.source.ResolvedRoute.Direct -> null
            is app.gamanga.desktop.source.ResolvedRoute.HttpProxy -> "http://${route.endpoint.host}:${route.endpoint.port}"
            is app.gamanga.desktop.source.ResolvedRoute.Socks5Proxy -> "socks5h://${route.endpoint.host}:${route.endpoint.port}"
        }
        val nowMono = monotonicNowMs()
        val preferredOrigins = browserPreferredOrigins.entries
            .filter { it.value > nowMono }
            .map { it.key }
        val validUas = hostUserAgents.entries
            .filter { it.value.second > nowMono }
            .associate { it.key to it.value.first }
        val cookieEntries = cookieJar.exportStructuredForNative()
        return buildJsonObject {
            put("enabled", true)
            if (proxyUrl != null) put("proxy_url", proxyUrl)
            put("allow_loopback_for_test", limits.allowLoopbackForTest)
            put("max_response_bytes", limits.maxResponseBytes)
            put("http_timeout_ms", limits.httpTimeoutMs)
            put("max_redirects", limits.maxRedirects)
            put("default_ua", Http.userAgentFor(sourceId))
            put("browser_preferred_origins", buildJsonArray { preferredOrigins.forEach { add(JsonPrimitive(it)) } })
            put("host_ua_by_origin", buildJsonObject { validUas.forEach { (k, v) -> put(k, v) } })
            put("cookies", cookieEntries)
        }
    }

    private fun applyNativeNetFeedback(
        step: JsonObject,
        onHttpPageVisited: ((url: String, contentType: String?) -> Unit)?,
    ) {
        step["nativeSetCookies"].asArrayOrNull()?.forEach { el ->
            val obj = el.asObjectOrNull() ?: return@forEach
            val u = obj["url"].asStringOrNull() ?: return@forEach
            val v = obj["value"].asStringOrNull() ?: return@forEach
            cookieJar.storeFromSetCookieHeader(u, v)
        }
        if (onHttpPageVisited != null) {
            step["nativeVisitedPages"].asArrayOrNull()?.forEach { el ->
                val obj = el.asObjectOrNull() ?: return@forEach
                val u = obj["url"].asStringOrNull()?.trim().orEmpty()
                val ct = obj["content_type"].asStringOrNull()
                if (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)) {
                    onHttpPageVisited(u, ct)
                }
            }
        }
    }

    private fun applySyncedKvOps(ops: JsonArray?) {
        if (ops == null || ops.isEmpty()) return
        for (el in ops) {
            val obj = el as? JsonObject ?: continue
            val op = obj["op"].asStringOrNull() ?: continue
            val key = obj["key"].asStringOrNull()?.takeIf { it.isNotBlank() } ?: continue
            if (isReservedHostKvKey(key)) continue
            runCatching {
                when (op) {
                    "set" -> kvStore.set(key, obj["value"] ?: JsonNull)
                    "delete" -> kvStore.delete(key)
                }
            }.onFailure { err ->
                AppLog.w("Plugin", "$sourceId 同步 KV 写回失败（$key）：${err.message}")
            }
        }
    }

    private suspend fun handleSleepEffect(payload: JsonObject): JsonElement {
        val ms = (payload["ms"].asLongOrNull() ?: 0L).coerceIn(0L, MAX_SLEEP_MS)
        if (ms > 0L) {
            delay(ms)
        }
        return JsonPrimitive(true)
    }

    private fun normalizeCookieTargetUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return trimmed
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        val bare = trimmed.trimStart('.', '*').trimEnd('.')
        return if (bare.contains('.') && !bare.contains("://") && !bare.contains(' ')) {
            "https://$bare"
        } else {
            trimmed
        }
    }

    private fun emitUiMessages(messages: JsonArray?) {
        if (messages == null || messages.isEmpty()) return
        for (el in messages) {
            val msg = el.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            AppLog.i("Plugin", "[$sourceId] UI 消息：$msg")
        }
    }

    private fun handleCookieEffect(payload: JsonObject): JsonElement {
        val op = payload["op"].asStringOrNull()?.lowercase().orEmpty()
        val rawUrl = payload["url"].asStringOrNull().orEmpty()
        val validatedUrl = PluginSandboxPolicy.validateCookieTargetUrlSyntax(
            rawUrl = normalizeCookieTargetUrl(rawUrl),
            allowLoopbackForTest = limits.allowLoopbackForTest,
        )
        return when (op) {
            "set" -> {
                val arr = payload["cookies"].asArrayOrNull() ?: JsonArray(emptyList())
                cookieJar.setFromJson(validatedUrl, arr)
                JsonPrimitive(true)
            }
            "get" -> cookieJar.getAsJson(validatedUrl)
            "delete" -> {
                cookieJar.deleteForUrl(validatedUrl)
                JsonPrimitive(true)
            }
            else -> throw PluginExecutionException("不支持的 cookie 操作：$op")
        }
    }

    private suspend fun handleHttpEffect(
        payload: JsonObject,
        onHttpPageVisited: ((url: String, contentType: String?) -> Unit)? = null,
    ): JsonElement {
        val method = payload["method"].asStringOrNull()?.uppercase()?.trim() ?: "GET"
        if (method !in PluginSandboxPolicy.ALLOWED_HTTP_METHODS) {
            throw SecurityException("插件禁止使用 HTTP 方法：$method")
        }
        val rawUrl = payload["url"].asStringOrNull().orEmpty()
        val isProxied = !limits.allowLoopbackForTest &&
            Http.resolveRoute(sourceId, rawUrl) !is app.gamanga.desktop.source.ResolvedRoute.Direct
        val validatedUrl = PluginSandboxPolicy.validateOutboundHttpUrlAsync(
            rawUrl = rawUrl,
            allowLoopbackForTest = limits.allowLoopbackForTest,
            skipDnsForProxy = isProxied,
        )
        val rawHeaders = payload["headers"].asObjectOrNull()?.entries?.mapNotNull { (k, v) ->
            val key = k.trim()
            val value = v.asStringOrNull()
            if (key.isEmpty() ||
                value == null ||
                key.lowercase() in FORBIDDEN_PLUGIN_REQUEST_HEADERS ||
                hasHeaderControlChars(key) ||
                hasHeaderControlChars(value)
            ) {
                null
            } else {
                key to value
            }
        }?.toMap().orEmpty()
        val body = payload["body"]?.let { el ->
            if (el is JsonNull) null else el.asStringOrNull()
        }
        val bodyIsBase64 = payload["bodyIsBase64"].asBooleanOrNull() ?: false
        val responseType = payload["responseType"].asStringOrNull()?.lowercase()?.trim() ?: "text"
        val isBinaryResponse = responseType == "bytes"
        if (body != null) {
            if (bodyIsBase64) {
                val decoded = try {
                    Base64.getDecoder().decode(body)
                } catch (e: IllegalArgumentException) {
                    throw PluginExecutionException("插件 HTTP 二进制请求体 Base64 格式无效", e)
                }
                if (decoded.size.toLong() > limits.maxRequestBodyBytes) {
                    throw SecurityException("插件 HTTP 请求体超过上限（${limits.maxRequestBodyBytes} 字节）")
                }
            } else if (exceedsUtf8ByteLimit(body, limits.maxRequestBodyBytes)) {
                throw SecurityException("插件 HTTP 请求体超过上限（${limits.maxRequestBodyBytes} 字节）")
            }
        }

        val hasExplicitCookie = rawHeaders.keys.any { it.equals("Cookie", ignoreCase = true) }
        fun buildEffectiveHeaders(targetUrl: String): Map<String, String> {
            val originKey = originOf(targetUrl)
            var result = rawHeaders
            val syncedUa = originKey?.let { getValidHostUserAgent(it) }
            if (!syncedUa.isNullOrBlank()) {
                result = result.filterKeys { !it.equals("User-Agent", ignoreCase = true) } +
                    ("User-Agent" to syncedUa)
            }
            if (!hasExplicitCookie) {
                val jarHeader = cookieJar.buildCookieHeader(targetUrl)
                if (!jarHeader.isNullOrEmpty()) {
                    result = result + ("Cookie" to jarHeader)
                }
            }
            return result
        }

        fun storeResponseCookies(response: PluginHttpResponse, targetUrl: String) {
            if (response.setCookies.isNotEmpty()) {
                for (rawCookie in response.setCookies) {
                    cookieJar.storeFromSetCookieHeader(targetUrl, rawCookie)
                }
            } else {
                val setCookieHeader = response.headers.entries
                    .firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }
                    ?.value
                if (!setCookieHeader.isNullOrBlank()) {
                    cookieJar.storeFromSetCookieHeader(targetUrl, setCookieHeader)
                }
            }
        }

        fun importDetailedBrowserCookies(
            targetUrl: String,
            targetHost: String,
            cookies: List<app.gamanga.desktop.core.webview.ExportedCefCookie>,
        ): Boolean {
            if (cookies.isEmpty()) return false
            // CONSTRAINT: Preserve browser HttpOnly attributes on isolated plugin cookies so Venera
            // loginWithWebview callbacks can inspect matching session tokens while keeping cookies per-plugin.
            val cookieArr = buildDetailedCookieJsonArray(targetHost, cookies)
            cookieJar.setFromJson(targetUrl, cookieArr)
            return true
        }

        fun importBrowserCookies(targetUrl: String, targetHost: String, cookies: Map<String, String>): Boolean =
            importDetailedBrowserCookies(
                targetUrl = targetUrl,
                targetHost = targetHost,
                cookies = cookies.map { (k, v) ->
                    app.gamanga.desktop.core.webview.ExportedCefCookie(
                        name = k,
                        value = v,
                        domain = targetHost,
                        path = "/",
                        secure = null,
                        httpOnly = true,
                    )
                },
            )

        fun firstHeaderValue(headers: Map<String, String>, name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        fun isAllowedSessionReuseHost(reqHost: String, candidateHost: String): Boolean {
            if (candidateHost == reqHost) return true
            val policyAllowed = browserPolicyProvider().allowedDomains
            if (policyAllowed.any { allowed ->
                    val a = allowed.trim().lowercase().trimStart('.').trimEnd('.')
                    a.isNotEmpty() && (candidateHost == a || candidateHost.endsWith(".$a"))
                }
            ) {
                return true
            }
            if (candidateHost.endsWith(".$reqHost")) return true
            if (reqHost.endsWith(".$candidateHost")) {
                return !isPublicOrMultiTenantSuffix(candidateHost)
            }
            return false
        }

        // CONSTRAINT: Read-only zero-cold-start reuse of cookies/UA already held in the user's CEF browser session,
        // restricted to the request host, its parent/sub-domain, or explicitly allowed plugin domains.
        suspend fun tryReuseExistingBrowserSession(reqUrl: String, landedUrl: String): Boolean {
            if (hasExplicitCookie) return false
            val reqHost = runCatching {
                URI(reqUrl).host?.trim()?.lowercase()?.trimEnd('.')
            }.getOrNull() ?: return false
            val beforeHeaders = buildEffectiveHeaders(reqUrl)
            val beforeCookie = firstHeaderValue(beforeHeaders, "Cookie")
            val beforeUa = firstHeaderValue(beforeHeaders, "User-Agent")
            val candidateUrls = listOf(reqUrl, landedUrl).distinct()
            var importedAny = false
            val pendingUaOrigins = mutableListOf<String>()
            val browserUa = browserBackend.browserUserAgent()
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !hasHeaderControlChars(it) }
            for (u in candidateUrls) {
                val h = runCatching {
                    URI(u).host?.trim()?.lowercase()?.trimEnd('.')
                }.getOrNull() ?: continue
                if (!PluginBrowserBridge.isValidAllowedHost(h, limits.allowLoopbackForTest)) continue
                if (!isAllowedSessionReuseHost(reqHost, h)) continue
                val detailed = try {
                    browserBackend.exportDetailedCookies(h, 2_000L)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
                if (importDetailedBrowserCookies(u, h, detailed)) {
                    importedAny = true
                    val originKey = originOf(u) ?: h
                    if (browserUa != null && getValidHostUserAgent(originKey).isNullOrBlank()) {
                        pendingUaOrigins += originKey
                    }
                }
            }
            if (!importedAny) return false
            if (browserUa != null) {
                for (originKey in pendingUaOrigins) {
                    putHostUserAgent(originKey, browserUa)
                }
            }
            val afterHeaders = buildEffectiveHeaders(reqUrl)
            val afterCookie = firstHeaderValue(afterHeaders, "Cookie")
            val afterUa = firstHeaderValue(afterHeaders, "User-Agent")
            return !afterCookie.isNullOrEmpty() && (afterCookie != beforeCookie || afterUa != beforeUa)
        }

        val initialHost = runCatching {
            URI(validatedUrl).host?.trim()?.lowercase()?.trimEnd('.')
        }.getOrNull()
        val initialOriginKey = originOf(validatedUrl) ?: initialHost
        val initialHostValid = !initialHost.isNullOrEmpty() &&
            PluginBrowserBridge.isValidAllowedHost(initialHost, limits.allowLoopbackForTest)

        fun toPluginHttpResponse(br: PluginBrowserHttpResult, targetHost: String): PluginHttpResponse {
            val effectiveUrl = br.url.ifBlank { validatedUrl }
            val originKey = originOf(effectiveUrl) ?: initialOriginKey
            val effectiveHost = runCatching {
                URI(effectiveUrl).host?.trim()?.lowercase()?.trimEnd('.')
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: targetHost
            if (!originKey.isNullOrEmpty() && !br.userAgent.isNullOrBlank()) {
                putHostUserAgent(originKey, br.userAgent)
            }
            importBrowserCookies(effectiveUrl, effectiveHost, br.cookies)
            return PluginHttpResponse(
                status = br.status,
                body = br.body,
                headers = br.headers,
                url = effectiveUrl,
            )
        }

        // Fast path: if this origin was recently routed through JCEF (WAF TLS-bound cookie or
        // JDK TLS handshake rejection), execute directly via Chromium's same-origin fetch().
        var resp: PluginHttpResponse? = null
        var triedBrowserThisCall = false
        if (!isBinaryResponse && !bodyIsBase64 && initialHostValid && !initialOriginKey.isNullOrEmpty() && browserBackend.isRuntimeAvailable()) {
            val preferredUntil = browserPreferredOrigins[initialOriginKey] ?: 0L
            if (monotonicNowMs() < preferredUntil) {
                val hostMutex = getOrCreateOriginMutex(initialOriginKey)
                val br = hostMutex.withLock {
                    val stillPreferred = monotonicNowMs() < (browserPreferredOrigins[initialOriginKey] ?: 0L)
                    if (!stillPreferred) {
                        null
                    } else {
                        triedBrowserThisCall = true
                        val fetched = try {
                            browserBackend.fetchThroughBrowser(
                                request = PluginHttpRequest(
                                    method = method,
                                    url = validatedUrl,
                                    headers = buildEffectiveHeaders(validatedUrl),
                                    body = body,
                                ),
                                challengeUrl = validatedUrl,
                                expectHost = initialHost,
                                timeoutMs = 18_000L,
                                allowLoopbackForTest = limits.allowLoopbackForTest,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (fetched == null) {
                            browserPreferredOrigins.remove(initialOriginKey)
                            putBounded(
                                challengeCooldownUntilMs,
                                initialOriginKey,
                                monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                            )
                        }
                        fetched
                    }
                }
                if (br != null) {
                    resp = toPluginHttpResponse(br, initialHost)
                }
            }
        }

        if (resp == null) {
            resp = try {
                httpExecutor(
                    PluginHttpRequest(
                        method = method,
                        url = validatedUrl,
                        headers = buildEffectiveHeaders(validatedUrl),
                        body = body,
                        responseType = responseType,
                        bodyIsBase64 = bodyIsBase64,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                // CONSTRAINT: When a CDN/WAF/proxy terminates JDK HttpClient's TLS handshake
                // (JA3/JA4 or certificate chain mismatch), transparently fall back to JCEF
                // Chromium's BoringSSL network stack for safe/idempotent methods.
                if (!isBinaryResponse &&
                    !triedBrowserThisCall &&
                    method in IDEMPOTENT_HTTP_METHODS &&
                    initialHostValid &&
                    !initialOriginKey.isNullOrEmpty() &&
                    browserBackend.isRuntimeAvailable() &&
                    isTlsHandshakeFailure(t)
                ) {
                    val now = monotonicNowMs()
                    val cooldownUntil = challengeCooldownUntilMs[initialOriginKey] ?: 0L
                    if (now >= cooldownUntil) {
                        val hostMutex = getOrCreateOriginMutex(initialOriginKey)
                        val br = hostMutex.withLock {
                            val insideNow = monotonicNowMs()
                            val insideCooldown = challengeCooldownUntilMs[initialOriginKey] ?: 0L
                            if (insideNow < insideCooldown) {
                                null
                            } else {
                                triedBrowserThisCall = true
                                val fetched = try {
                                    browserBackend.fetchThroughBrowser(
                                        request = PluginHttpRequest(
                                            method = method,
                                            url = validatedUrl,
                                            headers = buildEffectiveHeaders(validatedUrl),
                                            body = body,
                                        ),
                                        challengeUrl = validatedUrl,
                                        expectHost = initialHost,
                                        timeoutMs = 18_000L,
                                        allowLoopbackForTest = limits.allowLoopbackForTest,
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (bt: Throwable) {
                                    AppLog.w("PluginHost", "TLS 握手回退浏览器失败（$initialHost）：${bt.message}")
                                    null
                                }
                                if (fetched != null) {
                                    challengeCooldownUntilMs.remove(initialOriginKey)
                                    putBounded(
                                        browserPreferredOrigins,
                                        initialOriginKey,
                                        monotonicNowMs() + BROWSER_PREFERRED_TTL_MS,
                                    )
                                } else {
                                    putBounded(
                                        challengeCooldownUntilMs,
                                        initialOriginKey,
                                        monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                                    )
                                }
                                fetched
                            }
                        }
                        if (br != null) {
                            toPluginHttpResponse(br, initialHost)
                        } else {
                            throw t
                        }
                    } else {
                        throw t
                    }
                } else {
                    throw t
                }
            }
        }
        var activeResp = resp
        var cookieTargetUrl = activeResp.url.ifBlank { validatedUrl }
        val cookiesBeforeStore = if (!hasExplicitCookie) cookieJar.buildCookieHeader(validatedUrl) else null
        storeResponseCookies(activeResp, cookieTargetUrl)
        val cookiesAfterStore = if (!hasExplicitCookie) cookieJar.buildCookieHeader(validatedUrl) else null

        fun isHumanVerify(r: PluginHttpResponse): Boolean =
            r.isHumanVerification || isHumanOrPowVerificationHtml(r.status, r.headers, r.body)

        suspend fun retryOnceWithCurrentHeaders(): PluginHttpResponse {
            val retried = httpExecutor(
                PluginHttpRequest(
                    method = method,
                    url = validatedUrl,
                    headers = buildEffectiveHeaders(validatedUrl),
                    body = body,
                    responseType = responseType,
                    bodyIsBase64 = bodyIsBase64,
                ),
            )
            cookieTargetUrl = retried.url.ifBlank { validatedUrl }
            storeResponseCookies(retried, cookieTargetUrl)
            return retried
        }

        // CONSTRAINT: When an idempotent request gets 403/503 alongside new Set-Cookie headers
        // (common lightweight cookie-handshake anti-bot gate), retry once via JDK HTTP before
        // escalating to slow JCEF Chromium browser fallback.
        if (!hasExplicitCookie &&
            !isBinaryResponse &&
            method in IDEMPOTENT_HTTP_METHODS &&
            (activeResp.status == 403 || activeResp.status == 503) &&
            !cookiesAfterStore.isNullOrEmpty() &&
            cookiesAfterStore != cookiesBeforeStore &&
            !isHumanVerify(activeResp)
        ) {
            activeResp = retryOnceWithCurrentHeaders()
        }

        // CONSTRAINT: For human/PoW verification pages, only reuse an existing user-completed browser
        // session (read-only cookie/UA export, zero cold-start). Never invoke hidden browser solving.
        var triedSessionReuse = false
        if (isHumanVerify(activeResp)) {
            triedSessionReuse = true
            if (tryReuseExistingBrowserSession(validatedUrl, cookieTargetUrl)) {
                activeResp = retryOnceWithCurrentHeaders()
            }
            if (isHumanVerify(activeResp) || activeResp.status == 403 || activeResp.status == 503) {
                throw PluginExecutionException(HUMAN_VERIFICATION_ERROR_MESSAGE)
            }
        }

        // CONSTRAINT: Universal two-stage WAF/challenge bypass for all plugins.
        // Stage 1 syncs existing JCEF cookies at zero cost and retries once via JDK HttpClient.
        // Stage 2 (if still challenged and JCEF runtime is already installed) runs inside real
        // JCEF Chromium (fetchThroughBrowser with BoringSSL TLS + cookies, falling back to
        // solveChallenge + JDK retry for backends that only implement solveChallenge).
        var challenge = if (isBinaryResponse && activeResp.status in 200..299) {
            null
        } else {
            detectWafChallenge(
                status = activeResp.status,
                headers = activeResp.headers,
                body = activeResp.body,
                requestUrl = cookieTargetUrl,
                allowLoopbackForTest = limits.allowLoopbackForTest,
            ) ?: if (activeResp.status == 403 &&
                (method == "GET" || method == "HEAD") &&
                browserBackend.isRuntimeAvailable() &&
                !isStructuredJsonApiError(activeResp.headers, activeResp.body)
            ) {
                // CONSTRAINT: Some CDNs/WAFs reject non-browser TLS/JA3 fingerprints with a plain
                // HTTP 403 without challenge markers; fall back to the browser session for idempotent
                // GET/HEAD requests (excluding structured JSON API errors) under the failure cooldown.
                WafChallengeInfo("http_403_fallback", cookieTargetUrl)
            } else {
                null
            }
        }
        if (challenge != null) {
            val targetHost = runCatching {
                URI(cookieTargetUrl).host?.trim()?.lowercase()?.trimEnd('.')
            }.getOrNull()
            val targetOriginKey = originOf(cookieTargetUrl) ?: targetHost
            if (!targetHost.isNullOrEmpty() &&
                !targetOriginKey.isNullOrEmpty() &&
                PluginBrowserBridge.isValidAllowedHost(targetHost, limits.allowLoopbackForTest)
            ) {
                if (!triedSessionReuse && tryReuseExistingBrowserSession(validatedUrl, cookieTargetUrl)) {
                    activeResp = retryOnceWithCurrentHeaders()
                    if (isHumanVerify(activeResp)) {
                        throw PluginExecutionException(HUMAN_VERIFICATION_ERROR_MESSAGE)
                    }
                    challenge = detectWafChallenge(
                        status = activeResp.status,
                        headers = activeResp.headers,
                        body = activeResp.body,
                        requestUrl = cookieTargetUrl,
                        allowLoopbackForTest = limits.allowLoopbackForTest,
                    )
                }

                if (challenge != null && browserBackend.isRuntimeAvailable()) {
                    val now = monotonicNowMs()
                    val cooldownUntil = challengeCooldownUntilMs[targetOriginKey] ?: 0L
                    if (now >= cooldownUntil) {
                        val hostMutex = getOrCreateOriginMutex(targetOriginKey)
                        var browserResp: PluginHttpResponse? = null
                        var solvedForJdkRetry = false
                        hostMutex.withLock {
                            val insideNow = monotonicNowMs()
                            val insideCooldown = challengeCooldownUntilMs[targetOriginKey] ?: 0L
                            if (insideNow >= insideCooldown) {
                                val fetchStartMs = monotonicNowMs()
                                val br = try {
                                    browserBackend.fetchThroughBrowser(
                                        request = PluginHttpRequest(
                                            method = method,
                                            url = validatedUrl,
                                            headers = buildEffectiveHeaders(validatedUrl),
                                            body = body,
                                        ),
                                        challengeUrl = challenge.challengeUrl,
                                        expectHost = targetHost,
                                        timeoutMs = 18_000L,
                                        allowLoopbackForTest = limits.allowLoopbackForTest,
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (t: Throwable) {
                                    AppLog.w("PluginHost", "浏览器直连过盾失败（$targetHost）：${t.message}")
                                    null
                                }
                                val fetchElapsedMs = monotonicNowMs() - fetchStartMs
                                if (br != null) {
                                    val converted = toPluginHttpResponse(br, targetHost)
                                    if (isHumanVerify(converted)) {
                                        putBounded(
                                            challengeCooldownUntilMs,
                                            targetOriginKey,
                                            monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                                        )
                                        throw PluginExecutionException(HUMAN_VERIFICATION_ERROR_MESSAGE)
                                    }
                                    val stillChallenged = detectWafChallenge(
                                        status = converted.status,
                                        headers = converted.headers,
                                        body = converted.body,
                                        requestUrl = converted.url.ifBlank { validatedUrl },
                                        allowLoopbackForTest = limits.allowLoopbackForTest,
                                    ) != null || (challenge.kind == "http_403_fallback" && converted.status == 403)
                                    if (!stillChallenged) {
                                        challengeCooldownUntilMs.remove(targetOriginKey)
                                        putBounded(
                                            browserPreferredOrigins,
                                            targetOriginKey,
                                            monotonicNowMs() + BROWSER_PREFERRED_TTL_MS,
                                        )
                                        persistBrowserStateToKv(listOf(targetOriginKey))
                                        browserResp = converted
                                    } else {
                                        putBounded(
                                            challengeCooldownUntilMs,
                                            targetOriginKey,
                                            monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                                        )
                                    }
                                } else if (fetchElapsedMs < 2_000L) {
                                    // CONSTRAINT: Fall back to solveChallenge only when fetchThroughBrowser
                                    // returned quickly (e.g. stub backend), avoiding stacked browser timeouts.
                                    val solveResult = try {
                                        browserBackend.solveChallenge(
                                            url = challenge.challengeUrl,
                                            expectHost = targetHost,
                                            timeoutMs = 12_000L,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (t: Throwable) {
                                        AppLog.w("PluginHost", "通用过盾失败（$targetHost）：${t.message}")
                                        PluginChallengeSolveResult()
                                    }
                                    if (!solveResult.userAgent.isNullOrBlank()) {
                                        putHostUserAgent(targetOriginKey, solveResult.userAgent)
                                    }
                                    val imported = importBrowserCookies(
                                        cookieTargetUrl,
                                        targetHost,
                                        solveResult.cookies,
                                    )
                                    if (solveResult.solved || imported) {
                                        challengeCooldownUntilMs.remove(targetOriginKey)
                                        solvedForJdkRetry = true
                                    } else {
                                        putBounded(
                                            challengeCooldownUntilMs,
                                            targetOriginKey,
                                            monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                                        )
                                    }
                                } else {
                                    putBounded(
                                        challengeCooldownUntilMs,
                                        targetOriginKey,
                                        monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                                    )
                                }
                            }
                        }
                        if (browserResp != null) {
                            activeResp = browserResp
                            cookieTargetUrl = activeResp.url.ifBlank { validatedUrl }
                            storeResponseCookies(activeResp, cookieTargetUrl)
                        } else if (solvedForJdkRetry) {
                            activeResp = retryOnceWithCurrentHeaders()
                            if (isHumanVerify(activeResp)) {
                                throw PluginExecutionException(HUMAN_VERIFICATION_ERROR_MESSAGE)
                            }
                            val retryStillChallenged = detectWafChallenge(
                                status = activeResp.status,
                                headers = activeResp.headers,
                                body = activeResp.body,
                                requestUrl = cookieTargetUrl,
                                allowLoopbackForTest = limits.allowLoopbackForTest,
                            ) != null
                            if (retryStillChallenged) {
                                putBounded(
                                    challengeCooldownUntilMs,
                                    targetOriginKey,
                                    monotonicNowMs() + CHALLENGE_FAILURE_COOLDOWN_MS,
                                )
                            }
                        }
                    }
                }
            }
        }
        // CONSTRAINT: 403/429/503 的 HTML 响应通常是站点的风控/人机验证盾页，
        // 仍需上报已访问的真实页面 URL，确保详情页或阅读器「在浏览器中过盾」直达目标页而非回退首页。
        if (onHttpPageVisited != null &&
            method == "GET" &&
            !isBinaryResponse &&
            (activeResp.status in 200..299 || activeResp.status == 403 || activeResp.status == 429 || activeResp.status == 503)
        ) {
            val contentType = activeResp.headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value
            val normalizedType = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (normalizedType == "text/html" || normalizedType == "application/xhtml+xml") {
                val visitedUrl = activeResp.url.ifBlank { validatedUrl }.trim()
                if (visitedUrl.startsWith("http://", ignoreCase = true) ||
                    visitedUrl.startsWith("https://", ignoreCase = true)
                ) {
                    onHttpPageVisited(visitedUrl, contentType)
                }
            }
        }
        return buildJsonObject {
            put("status", activeResp.status)
            put("body", if (isBinaryResponse) "" else activeResp.body)
            if (isBinaryResponse) {
                val b64 = activeResp.bodyBase64
                    ?: Base64.getEncoder().encodeToString(activeResp.body.toByteArray(StandardCharsets.UTF_8))
                put("bodyBase64", b64)
            }
            put("url", activeResp.url)
            put(
                "headers",
                buildJsonObject {
                    activeResp.headers.forEach { (k, v) -> put(k, v) }
                },
            )
        }
    }

    private fun handleStorageEffect(payload: JsonObject): JsonElement {
        val op = payload["op"].asStringOrNull().orEmpty()
        // CONSTRAINT: Trim before checking reserved/private prefixes because PluginKvStore trims keys internally.
        val key = payload["key"].asStringOrNull()?.trim().orEmpty()
        if (key.startsWith(HOST_PRIVATE_KEY_PREFIX)) {
            return if (op == "get") JsonNull else JsonPrimitive(false)
        }
        if (op != "get" && isReservedHostKvKey(key)) {
            return JsonPrimitive(false)
        }
        return when (op) {
            "get" -> kvStore.get(key) ?: JsonNull
            "set" -> {
                kvStore.set(key, payload["value"] ?: JsonNull)
                JsonPrimitive(true)
            }
            "delete" -> {
                kvStore.delete(key)
                JsonPrimitive(true)
            }
            else -> throw PluginExecutionException("不支持的 storage 操作：$op")
        }
    }

    private fun handleGuardEffect(payload: JsonObject): JsonElement {
        val kindRaw = payload["kind"].asStringOrNull()?.lowercase().orEmpty()
        val retryAfterSec = payload["retryAfterSec"].asLongOrNull()?.takeIf { it > 0L }
        val kind = if (kindRaw == "long" || kindRaw == "ban" || kindRaw == "blocked") {
            SourceRestrictionKind.LONG
        } else {
            SourceRestrictionKind.SHORT
        }
        SourceGuardRegistry.report(sourceId, kind, retryAfterSec)
        return JsonPrimitive(true)
    }

    override fun close() {
        handle.close()
    }

    companion object {
        internal const val HOST_PRIVATE_KEY_PREFIX = "__gamanga_host_"
        internal const val HOST_COOKIES_KEY = "__gamanga_host_cookies"
        internal const val HOST_IS_LOGGED_KEY = "__gamanga_is_logged"
        internal const val HOST_ACCOUNT_LABEL_KEY = "__gamanga_host_account_label"
        // CONSTRAINT: Keep persisted cookie payload safely below FilePluginKvStore's 64 KiB single-value cap.
        // This cookie jar is strictly isolated per plugin; expose cookies visible to the plugin's own origins
        // so Venera account.loginWithWebview.onLoginSuccess can extract session tokens from Network.getCookies.
        private const val MAX_PERSISTED_COOKIES_BYTES = 60 * 1024

        private val SENSITIVE_HEADER_REGEX = Regex(
            "(?i)(authorization|cookie|set-cookie)\\s*[:=]\\s*(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\r\\n]+)",
        )
        private val BEARER_TOKEN_REGEX = Regex("(?i)bearer\\s+\\S+")
        private val SENSITIVE_KV_REGEX = Regex(
            "(?i)[\"']?(password|pwd|passwd|token|access_token|refresh_token|secret|cookie|session(?:_id)?|x-api-key|api[-_]?key)[\"']?\\s*[:=]\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s,;\"'&}]+)",
        )
        private val SYNTAX_ERROR_TOKEN_PREFIX_REGEX = Regex("(?i)\\b(?:unexpected|invalid)\\s+$")
        private val SYNTAX_ERROR_TOKEN_VALUE_REGEX = Regex(
            "(?i)^token\\s*:\\s*(?:'[^']{1,12}'|[^\\s=;\"']{1,12})$",
        )
        private const val HUMAN_VERIFICATION_PREVIEW_BYTES = 16_384
        private const val HUMAN_VERIFICATION_MAX_BODY_CHARS = 65_536
        internal const val HUMAN_VERIFICATION_ERROR_MESSAGE =
            "目标站点返回浏览器人机验证页，无法自动访问，请使用「在浏览器中打开」或切换网络/代理后重试"

        /** 脱敏日志与异常消息中的密码、Token、Authorization 及整段 Cookie（含 URL 编码变体）。 */
        internal fun sanitizeSensitiveText(
            raw: String,
            extraSecrets: Collection<String> = emptyList(),
        ): String {
            var out = raw
            val expanded = extraSecrets
                .asSequence()
                .filter { it.length >= 3 }
                .flatMap { s ->
                    val encoded = runCatching { java.net.URLEncoder.encode(s, StandardCharsets.UTF_8) }.getOrNull()
                    if (encoded != null && encoded != s && encoded.length >= 3) sequenceOf(s, encoded) else sequenceOf(s)
                }
                .distinct()
                .sortedByDescending { it.length }
            for (secret in expanded) {
                if (out.contains(secret)) {
                    out = out.replace(secret, "[REDACTED]")
                }
            }
            out = SENSITIVE_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}: [REDACTED]" }
            out = BEARER_TOKEN_REGEX.replace(out, "Bearer [REDACTED]")
            out = SENSITIVE_KV_REGEX.replace(out) { m ->
                val key = m.groupValues[1]
                // CONSTRAINT: Only exempt narrow JS syntax errors (e.g. "unexpected token: '<'"),
                // never '=' assignments or quoted/long credential strings.
                val prefixStart = (m.range.first - 16).coerceAtLeast(0)
                if (key.equals("token", ignoreCase = true) &&
                    SYNTAX_ERROR_TOKEN_VALUE_REGEX.matches(m.value) &&
                    SYNTAX_ERROR_TOKEN_PREFIX_REGEX.containsMatchIn(out.substring(prefixStart, m.range.first))
                ) {
                    m.value
                } else {
                    "$key=[REDACTED]"
                }
            }
            return out
        }

        private fun isReservedHostKvKey(key: String): Boolean {
            val k = key.trim()
            return k.startsWith(HOST_PRIVATE_KEY_PREFIX) || k == HOST_IS_LOGGED_KEY
        }

        private const val MAX_SLEEP_MS = 10_000L
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)

        /**
         * 通过宿主 [Http.executeRaw] 执行插件出站请求：
         * - 先检查 [SourceGuardRegistry] 冷却熔断；
         * - 强制使用 [AuthHeaderPolicy.ExplicitOnly]，绝不向第三方插件泄漏宿主凭据；
         * - 禁用底层自动重定向，手动按跳做 SSRF 校验（防止 302 跳转至内网/环回地址）；
         * - 识别 429 与 Retry-After 自动写入 [SourceGuardRegistry]。
         */
        internal suspend fun executeWithValidatedRedirects(
            method: String,
            initialUrl: String,
            headers: Map<String, String>,
            body: String?,
            bodyBytes: ByteArray? = null,
            sourceId: SourceId,
            limits: PluginSandboxLimits,
            maxBodyBytes: Long = limits.maxResponseBytes,
            allowExplicitOriginAuth: Boolean = true,
            onResponse: ((RawHttpResponse) -> Unit)? = null,
        ): Pair<String, RawHttpResponse> {
            var currentUrl = initialUrl
            var currentMethod = method
            var currentBody = body
            var currentBodyBytes = bodyBytes
            var currentHeaders = headers
            var redirects = 0

            while (true) {
                val origin = originOf(currentUrl)
                val authPolicy = if (allowExplicitOriginAuth) {
                    AuthHeaderPolicy.ExplicitOnly(allowedOrigins = setOfNotNull(origin))
                } else {
                    AuthHeaderPolicy.ExplicitOnly(emptySet())
                }
                val raw: RawHttpResponse = Http.executeRaw(
                    method = currentMethod,
                    url = currentUrl,
                    headers = currentHeaders,
                    body = currentBody,
                    bodyBytes = currentBodyBytes,
                    sourceType = sourceId,
                    timeoutMillis = limits.httpTimeoutMs,
                    authPolicy = authPolicy,
                    followRedirects = false,
                    maxBodyBytes = maxBodyBytes,
                )
                onResponse?.invoke(raw)

                if (raw.status in REDIRECT_STATUSES) {
                    val location = raw.firstHeader("Location")
                    if (!location.isNullOrBlank()) {
                        if (redirects >= limits.maxRedirects) {
                            throw PluginExecutionException("插件 HTTP 重定向次数超过上限（${limits.maxRedirects}）")
                        }
                        val absNextUrl = runCatching {
                            PluginSandboxPolicy.resolveRedirectUrl(currentUrl, location)
                        }.getOrElse { e -> throw SecurityException("插件重定向地址非法：${e.message}") }
                        val nextProxied = PluginSandboxPolicy.isProxiedRoute(
                            sourceId = sourceId,
                            url = absNextUrl,
                            allowLoopbackForTest = limits.allowLoopbackForTest,
                        )
                        val validatedNextUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
                            rawUrl = absNextUrl,
                            allowLoopbackForTest = limits.allowLoopbackForTest,
                            skipDnsForProxy = nextProxied,
                        )
                        val curScheme = runCatching { URI(currentUrl).scheme?.lowercase() }.getOrNull()
                        val nextScheme = runCatching { URI(validatedNextUrl).scheme?.lowercase() }.getOrNull()
                        if (curScheme == "https" && nextScheme == "http") {
                            throw SecurityException("插件 HTTP 禁止从 HTTPS 降级重定向到 HTTP")
                        }
                        val nextOrigin = originOf(validatedNextUrl)
                        val nextUrl = if (nextOrigin != origin) {
                            // 跨源重定向剥离敏感认证头与敏感查询参数。
                            currentHeaders = currentHeaders.filterKeys { k -> !Http.isSensitiveAuthHeader(k) }
                            Http.stripSensitiveQueryParams(validatedNextUrl)
                        } else {
                            validatedNextUrl
                        }
                        if (raw.status == 303 || ((raw.status == 301 || raw.status == 302) && currentMethod == "POST")) {
                            currentMethod = "GET"
                            currentBody = null
                            currentBodyBytes = null
                            currentHeaders = currentHeaders.filterKeys { !it.equals("Content-Type", ignoreCase = true) }
                        }
                        currentUrl = nextUrl
                        redirects++
                        continue
                    }
                }
                return currentUrl to raw
            }
        }

        internal suspend fun executeHostHttp(
            sourceId: SourceId,
            request: PluginHttpRequest,
            limits: PluginSandboxLimits,
        ): PluginHttpResponse {
            SourceGuardRegistry.checkOrThrow(sourceId)
            // CONSTRAINT: 回环测试不走令牌桶等待，确保单测稳定且无额外延迟；
            // 生产插件统一受「安全请求限制」令牌桶管控，等待后复核熔断状态避免并发击穿。
            if (!limits.allowLoopbackForTest) {
                if (request.responseType.equals("bytes", ignoreCase = true)) {
                    RateLimiterRegistry.acquireImage(sourceId)
                } else {
                    RateLimiterRegistry.acquire(sourceId)
                }
                SourceGuardRegistry.checkOrThrow(sourceId)
            }
            val requestBodyBytes = if (request.bodyIsBase64 && request.body != null) {
                try {
                    Base64.getDecoder().decode(request.body)
                } catch (e: IllegalArgumentException) {
                    throw PluginExecutionException("插件 HTTP 二进制请求体 Base64 格式无效", e)
                }
            } else {
                null
            }
            val sanitizedHeaders = normalizePluginAcceptEncoding(request.headers)
            val (finalUrl, raw) = executeWithValidatedRedirects(
                method = request.method,
                initialUrl = request.url,
                headers = sanitizedHeaders,
                body = if (requestBodyBytes != null) null else request.body,
                bodyBytes = requestBodyBytes,
                sourceId = sourceId,
                limits = limits,
                maxBodyBytes = limits.maxResponseBytes,
                allowExplicitOriginAuth = true,
                onResponse = { resp ->
                    val retryAfter = parseRetryAfterSeconds(resp.firstHeader("Retry-After"))
                    classifyHttpRestriction(resp.status, retryAfter)?.let { (kind, waitSec) ->
                        SourceGuardRegistry.report(sourceId, kind, waitSec)
                    }
                },
            )
            val flatHeaders = raw.headers.mapValues { (_, values) -> values.joinToString(", ") }
            val rawSetCookies = raw.headers.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value }
            val contentEncoding = raw.firstHeader("Content-Encoding")
            val isBinary = request.responseType.equals("bytes", ignoreCase = true)
            val contentType = raw.firstHeader("Content-Type")?.lowercase().orEmpty()
            return if (isBinary) {
                binaryResponseSemaphore.acquire()
                try {
                    val decodedBytes = decodeResponseBody(
                        rawBytes = raw.body,
                        contentEncoding = contentEncoding,
                        maxBytes = limits.maxResponseBytes,
                    )
                    val humanVerification = if (raw.status in 200..299 &&
                        isHtmlContentType(contentType) &&
                        decodedBytes.size <= HUMAN_VERIFICATION_MAX_BODY_CHARS
                    ) {
                        isHumanOrPowVerificationHtml(raw.status, flatHeaders, decodedBytes.toString(StandardCharsets.UTF_8))
                    } else {
                        false
                    }
                    val bodyText = if (raw.status in 200..299) "" else decodedBytes.toString(StandardCharsets.UTF_8)
                    val encodedB64 = Base64.getEncoder().encodeToString(decodedBytes)
                    PluginHttpResponse(
                        status = raw.status,
                        body = bodyText,
                        headers = flatHeaders,
                        url = finalUrl,
                        setCookies = rawSetCookies,
                        bodyBase64 = encodedB64,
                        isHumanVerification = humanVerification,
                    )
                } finally {
                    binaryResponseSemaphore.release()
                }
            } else {
                val decodedBytes = decodeResponseBody(
                    rawBytes = raw.body,
                    contentEncoding = contentEncoding,
                    maxBytes = limits.maxResponseBytes,
                )
                PluginHttpResponse(
                    status = raw.status,
                    body = decodedBytes.toString(StandardCharsets.UTF_8),
                    headers = flatHeaders,
                    url = finalUrl,
                    setCookies = rawSetCookies,
                    bodyBase64 = null,
                    isHumanVerification = false,
                )
            }
        }

        // CONSTRAINT: Bound concurrent large binary response Base64 expansions to cap JVM heap peaks.
        private val binaryResponseSemaphore = kotlinx.coroutines.sync.Semaphore(permits = 4)

        // CONSTRAINT: decodeResponseBody only handles gzip/deflate; advertising br/zstd
        // causes CDNs/APIs to return Brotli/Zstd payloads that scripts cannot parse.
        internal fun normalizePluginAcceptEncoding(headers: Map<String, String>): Map<String, String> =
            Http.sanitizeAcceptEncoding(headers, stripAll = false, allowModernEncodings = false)

        // CONSTRAINT: Delegate to Http.decompressBodyIfNeeded so chained encodings, raw RFC 1951
        // deflate fallback, and bounded zip-bomb protection stay identical across all HTTP paths.
        internal fun decodeResponseBody(
            rawBytes: ByteArray,
            contentEncoding: String?,
            maxBytes: Long,
        ): ByteArray = Http.decompressBodyIfNeeded(rawBytes, contentEncoding, maxBytes)

        internal fun parseRetryAfterSeconds(headerValue: String?): Long? =
            Http.parseRetryAfterSeconds(headerValue)

        private val FORBIDDEN_PLUGIN_REQUEST_HEADERS = setOf(
            "host",
            "connection",
            "content-length",
            "expect",
            "transfer-encoding",
            "upgrade",
            "keep-alive",
            "te",
            "trailer",
            "proxy-connection",
        )

        internal data class WafChallengeInfo(
            val kind: String,
            val challengeUrl: String,
        )

        private const val CHALLENGE_FAILURE_COOLDOWN_MS = 15_000L
        private const val HOST_UA_MAP_KEY = "__gamanga_host_user_agents"
        private const val HOST_BROWSER_ORIGINS_KEY = "__gamanga_host_browser_origins"
        private const val BROWSER_PREFERRED_TTL_MS = 6L * 60L * 60L * 1000L
        private const val MAX_PERSISTED_ORIGINS = 16
        private const val MAX_TRACKED_ORIGINS = 256
        private val IDEMPOTENT_HTTP_METHODS = setOf("GET", "HEAD", "OPTIONS")
        private val hostUserAgents = ConcurrentHashMap<String, Pair<String, Long>>()
        private val browserPreferredOrigins = ConcurrentHashMap<String, Long>()
        private val challengeMutexes = ConcurrentHashMap<String, Mutex>()
        private val challengeCooldownUntilMs = ConcurrentHashMap<String, Long>()
        private val challengeJson = Json { ignoreUnknownKeys = true }

        private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

        private fun <V> putBounded(map: ConcurrentHashMap<String, V>, key: String, value: V) {
            if (map.size >= MAX_TRACKED_ORIGINS && !map.containsKey(key)) {
                val firstKey = map.keys.firstOrNull()
                if (firstKey != null) map.remove(firstKey)
            }
            map[key] = value
        }

        private fun getOrCreateOriginMutex(originKey: String): Mutex {
            if (challengeMutexes.size >= MAX_TRACKED_ORIGINS && !challengeMutexes.containsKey(originKey)) {
                val staleKey = challengeMutexes.keys.firstOrNull { k ->
                    k != originKey && !browserPreferredOrigins.containsKey(k)
                }
                if (staleKey != null) challengeMutexes.remove(staleKey)
            }
            return challengeMutexes.computeIfAbsent(originKey) { Mutex() }
        }

        private fun putHostUserAgent(originKey: String, ua: String) {
            putBounded(hostUserAgents, originKey, ua to (monotonicNowMs() + BROWSER_PREFERRED_TTL_MS))
        }

        private fun getValidHostUserAgent(originKey: String): String? {
            val entry = hostUserAgents[originKey] ?: return null
            return if (monotonicNowMs() < entry.second) {
                entry.first
            } else {
                hostUserAgents.remove(originKey, entry)
                null
            }
        }

        private val CLOUD_MULTI_TENANT_SUFFIXES = setOf(
            "amazonaws.com",
            "azurewebsites.net",
            "cloudfront.net",
            "appspot.com",
            "firebaseapp.com",
            "web.app",
            "fly.dev",
            "onrender.com",
            "herokuapp.com",
            "pages.dev",
            "workers.dev",
            "vercel.app",
            "netlify.app",
            "github.io",
            "gitlab.io",
            "r2.dev",
        )

        private val COUNTRY_SECOND_LEVEL_SUFFIXES = setOf(
            "co.uk",
            "org.uk",
            "ac.uk",
            "com.cn",
            "net.cn",
            "org.cn",
            "gov.cn",
            "co.jp",
            "ne.jp",
            "or.jp",
            "com.hk",
            "com.tw",
            "com.au",
            "net.au",
            "co.kr",
            "com.br",
            "com.sg",
        )

        internal fun isPublicOrMultiTenantSuffix(host: String): Boolean {
            val h = host.trim().lowercase().trimEnd('.')
            if (h.isEmpty() || !h.contains('.')) return true
            if (h in CLOUD_MULTI_TENANT_SUFFIXES || h in COUNTRY_SECOND_LEVEL_SUFFIXES) return true
            // CONSTRAINT: 多租户云平台下任意层级子域（如 s3.dualstack.us-east-1.amazonaws.com）均不可作为跨租户共享父域。
            return CLOUD_MULTI_TENANT_SUFFIXES.any { s -> h.endsWith(".$s") }
        }

        private fun hasHeaderControlChars(text: String): Boolean = Http.hasHeaderControlChars(text)

        internal fun isTlsHandshakeFailure(throwable: Throwable): Boolean {
            var cur: Throwable? = throwable
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is javax.net.ssl.SSLPeerUnverifiedException) return false
                if (cur is javax.net.ssl.SSLHandshakeException || cur is javax.net.ssl.SSLProtocolException) {
                    return true
                }
                val msg = cur.message?.lowercase().orEmpty()
                if (msg.contains("terminated the handshake") ||
                    msg.contains("handshake_failure") ||
                    msg.contains("pkix path building failed") ||
                    msg.contains("unable to find valid certification path")
                ) {
                    return true
                }
                cur = cur.cause
                depth++
            }
            return false
        }

        internal fun isStructuredJsonApiError(
            headers: Map<String, String>,
            body: String,
        ): Boolean {
            val contentType = headers.entries
                .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                ?.value
                ?.lowercase()
                .orEmpty()
            if (!contentType.contains("application/json") && !contentType.contains("+json")) {
                return false
            }
            val trimmed = body.trimStart()
            return trimmed.startsWith("{") || trimmed.startsWith("[")
        }

        private fun isHtmlContentType(contentType: String): Boolean =
            contentType.contains("text/html") || contentType.contains("application/xhtml")

        private fun isCompactHtmlResponse(
            headers: Map<String, String>,
            body: String,
            maxChars: Int = HUMAN_VERIFICATION_MAX_BODY_CHARS,
            requireLeadingBracketWhenNoContentType: Boolean = true,
        ): Boolean {
            if (body.isEmpty() || body.length > maxChars) return false
            val contentType = headers.entries
                .firstOrNull { it.key.equals("content-type", ignoreCase = true) }
                ?.value
                ?.lowercase()
                .orEmpty()
            return if (contentType.isNotBlank()) {
                isHtmlContentType(contentType)
            } else {
                !requireLeadingBracketWhenNoContentType || body.trimStart().startsWith("<")
            }
        }

        /** 识别通用浏览器人机验证或 PoW 验证页面，避免误送入浏览器过盾并直接给出可读提示。 */
        internal fun isHumanOrPowVerificationHtml(
            status: Int,
            headers: Map<String, String>,
            body: String,
        ): Boolean {
            if (status != 200 && status != 403 && status != 503) return false
            if (!isCompactHtmlResponse(headers, body)) return false
            val head = body.take(HUMAN_VERIFICATION_PREVIEW_BYTES).lowercase()
            // Do not hijack standard WAF interstitials that have explicit challenge markers handled separately.
            val hasCfMitigated = headers.entries.any {
                it.key.equals("cf-mitigated", ignoreCase = true) && it.value.contains("challenge", ignoreCase = true)
            }
            if (hasCfMitigated || head.contains("cf_chl_") || head.contains("cdn-cgi/challenge-platform")) {
                return false
            }
            val normalizedHead = head.replace("&#39;", "'").replace("\u2019", "'")
            val hasBrowserVerification = normalizedHead.contains("browser verification") &&
                (normalizedHead.contains("not a bot") || normalizedHead.contains("javascript and cookies required"))
            val hasBotCheck = normalizedHead.contains("checking that you're not a bot") &&
                (normalizedHead.contains("<noscript") || normalizedHead.contains("challenge"))
            val hasTitleHumanVerify = normalizedHead.contains("<title") &&
                normalizedHead.contains("verify you are human") &&
                (normalizedHead.contains("<noscript") || normalizedHead.contains("challenge"))
            return hasBrowserVerification || hasBotCheck || hasTitleHumanVerify
        }

        internal fun detectWafChallenge(
            status: Int,
            headers: Map<String, String>,
            body: String,
            requestUrl: String,
            allowLoopbackForTest: Boolean = false,
        ): WafChallengeInfo? {
            if (status != 403 && status != 503 && status != 202 && status != 200) return null

            val awsWaf = headers.entries
                .firstOrNull { it.key.equals("x-amzn-waf-action", ignoreCase = true) }
                ?.value
            if (awsWaf != null && awsWaf.equals("challenge", ignoreCase = true)) {
                return WafChallengeInfo("aws_waf", requestUrl)
            }

            if (status == 202) return null

            val head = body.take(16_384)
            if (status == 200) {
                if (!isCompactHtmlResponse(headers, body, maxChars = Int.MAX_VALUE, requireLeadingBracketWhenNoContentType = false)) {
                    return null
                }
                val hasStrong200Challenge = head.contains("/__gatekeeper_challenge", ignoreCase = true) ||
                    head.contains("cf_chl_", ignoreCase = true) ||
                    head.contains("Enable JavaScript and cookies to continue", ignoreCase = true) ||
                    head.contains("Checking if the site connection is secure", ignoreCase = true) ||
                    head.contains("anubis_challenge", ignoreCase = true) ||
                    head.contains("<title>Just a moment", ignoreCase = true)
                val hasCompact200Challenge = body.length <= 65_536 && (
                    head.contains("cdn-cgi/challenge-platform", ignoreCase = true) ||
                        head.contains("ddos-guard", ignoreCase = true)
                    )
                return if (hasStrong200Challenge || hasCompact200Challenge) {
                    WafChallengeInfo("interstitial_200", requestUrl)
                } else {
                    null
                }
            }

            val mitigated = headers.entries
                .firstOrNull { it.key.equals("cf-mitigated", ignoreCase = true) }
                ?.value
            if (mitigated != null && mitigated.contains("challenge", ignoreCase = true)) {
                return WafChallengeInfo("cloudflare", requestUrl)
            }

            val trimmedHead = head.trimStart()
            if (trimmedHead.startsWith("{") &&
                (trimmedHead.contains("challenge_url", ignoreCase = true) ||
                    trimmedHead.contains("challenge_required", ignoreCase = true))
            ) {
                val resolvedUrl = extractSameHostChallengeUrl(
                    body = body.trimStart().take(65_536),
                    requestUrl = requestUrl,
                    allowLoopbackForTest = allowLoopbackForTest,
                ) ?: requestUrl
                return WafChallengeInfo("gatekeeper", resolvedUrl)
            }

            val server = headers.entries
                .firstOrNull { it.key.equals("server", ignoreCase = true) }
                ?.value
                ?.lowercase()
                .orEmpty()
            val hasCfMarker = head.contains("cf_chl_", ignoreCase = true) ||
                head.contains("cdn-cgi/challenge-platform", ignoreCase = true) ||
                head.contains("Just a moment", ignoreCase = true) ||
                head.contains("Enable JavaScript and cookies to continue", ignoreCase = true)
            if (server.contains("cloudflare") && hasCfMarker) {
                return WafChallengeInfo("cloudflare", requestUrl)
            }

            val hasGenericMarker = head.contains("/__gatekeeper_challenge", ignoreCase = true) ||
                head.contains("ddos-guard", ignoreCase = true) ||
                head.contains("sucuri_cloudproxy", ignoreCase = true) ||
                head.contains("Checking if the site connection is secure", ignoreCase = true) ||
                head.contains("Enable JavaScript and cookies to continue", ignoreCase = true) ||
                head.contains("anubis_challenge", ignoreCase = true)
            if (hasGenericMarker) {
                return WafChallengeInfo("generic_waf", requestUrl)
            }
            return null
        }

        private fun extractSameHostChallengeUrl(
            body: String,
            requestUrl: String,
            allowLoopbackForTest: Boolean,
        ): String? {
            val obj = runCatching { challengeJson.parseToJsonElement(body) as? JsonObject }.getOrNull()
                ?: return null
            val rawChallenge = obj["challenge_url"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: return null
            val absChallenge = runCatching {
                PluginSandboxPolicy.resolveRedirectUrl(requestUrl, rawChallenge)
            }.getOrNull() ?: return null
            val resolved = runCatching {
                PluginSandboxPolicy.validateOutboundHttpUrl(
                    rawUrl = absChallenge,
                    allowLoopbackForTest = allowLoopbackForTest,
                    skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, absChallenge, allowLoopbackForTest),
                )
            }.getOrNull() ?: return null
            val reqHost = runCatching { URI(requestUrl).host?.trim()?.lowercase()?.trimEnd('.') }.getOrNull()
            val resHost = runCatching { URI(resolved).host?.trim()?.lowercase()?.trimEnd('.') }.getOrNull()
            return if (!reqHost.isNullOrEmpty() && reqHost == resHost) resolved else null
        }

        private fun buildDetailedCookieJsonArray(
            targetHost: String,
            cookies: List<app.gamanga.desktop.core.webview.ExportedCefCookie>,
        ): JsonArray = buildJsonArray {
            for (c in cookies) {
                val dom = c.normalizedDomain().ifEmpty { targetHost }
                val path = c.path.trim().takeIf { it.startsWith("/") } ?: "/"
                add(
                    buildJsonObject {
                        put("name", c.name)
                        put("value", c.value)
                        put("domain", dom)
                        put("path", path)
                        if (c.secure != null) put("secure", c.secure)
                        put("httpOnly", c.httpOnly)
                    },
                )
            }
        }

        private fun exceedsUtf8ByteLimit(text: String, maxBytes: Int): Boolean {
            if (text.length > maxBytes) return true
            if (text.length.toLong() * 3L <= maxBytes.toLong()) return false
            return text.toByteArray(StandardCharsets.UTF_8).size > maxBytes
        }

        private fun originOf(url: String): String? = Http.canonicalOriginOf(url)
    }
}

/** 每插件实例隔离的内存 Cookie 容器（按域名匹配、RFC 6265 字符校验、有界存储，绝不跨插件共享）。 */
internal class PluginCookieJar(
    private val maxCookies: Int = 128,
    private val onChanged: (() -> Unit)? = null,
) {
    private data class StoredCookie(
        val name: String,
        val value: String,
        val domain: String,
        val path: String = "/",
        val secure: Boolean = false,
        val httpOnly: Boolean = false,
    )

    private val lock = Any()
    private val cookies = linkedMapOf<Triple<String, String, String>, StoredCookie>()

    fun setFromJson(url: String, arr: JsonArray) {
        val defaultDomain = hostOf(url) ?: return
        val defaultSecure = isHttps(url)
        var changed = false
        synchronized(lock) {
            for (el in arr) {
                val obj = el as? JsonObject ?: continue
                val name = obj["name"].asStringOrNull()?.trim() ?: continue
                val value = obj["value"].asStringOrNull() ?: ""
                if (!isValidCookieName(name) || !isValidCookieValue(value)) continue
                val rawDomain = obj["domain"].asStringOrNull()?.trim()?.lowercase()?.trimStart('.')?.trimEnd('.')
                    ?.takeIf { it.isNotEmpty() }
                // CONSTRAINT: Drop cookies with an explicit disallowed/public-suffix domain instead of rewriting to targetHost.
                val domain = if (rawDomain != null) {
                    if (!isAllowedCookieDomain(defaultDomain, rawDomain)) continue
                    rawDomain
                } else {
                    defaultDomain
                }
                val path = normalizeCookiePath(obj["path"].asStringOrNull())
                val secure = obj["secure"].asBooleanOrNull() ?: defaultSecure
                val httpOnly = obj["httpOnly"].asBooleanOrNull() ?: false
                putLocked(
                    StoredCookie(
                        name = name,
                        value = value,
                        domain = domain,
                        path = path,
                        secure = secure,
                        httpOnly = httpOnly,
                    ),
                )
                changed = true
            }
        }
        if (changed) onChanged?.invoke()
    }

    fun exportAllAsJson(): JsonArray = synchronized(lock) {
        buildJsonArray {
            for (c in cookies.values) {
                add(
                    buildJsonObject {
                        put("name", c.name)
                        put("value", c.value)
                        put("domain", c.domain)
                        if (c.path != "/") put("path", c.path)
                        put("secure", c.secure)
                        if (c.httpOnly) put("httpOnly", true)
                    },
                )
            }
        }
    }

    fun restoreFromJson(arr: JsonArray, allowLoopbackForTest: Boolean = false) {
        synchronized(lock) {
            putRestoredLocked(arr, allowLoopbackForTest)
        }
    }

    fun replaceAllFromJson(arr: JsonArray, allowLoopbackForTest: Boolean = false) {
        synchronized(lock) {
            cookies.clear()
            putRestoredLocked(arr, allowLoopbackForTest)
        }
    }

    private fun putRestoredLocked(arr: JsonArray, allowLoopbackForTest: Boolean) {
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val name = obj["name"].asStringOrNull()?.trim() ?: continue
            val value = obj["value"].asStringOrNull() ?: ""
            val domain = obj["domain"].asStringOrNull()?.trim()?.lowercase()?.trimStart('.')?.trimEnd('.')
                ?.takeIf { it.isNotEmpty() } ?: continue
            if (!isValidCookieName(name) || !isValidCookieValue(value)) continue
            if (PluginSandboxPolicy.isPublicOrMultiTenantSuffix(domain)) continue
            if (domain == "localhost" && !allowLoopbackForTest) continue
            if (isIpLiteral(domain) && !allowLoopbackForTest) {
                val addr = runCatching { java.net.InetAddress.getByName(domain) }.getOrNull()
                if (addr == null || PluginSandboxPolicy.isForbiddenAddress(addr, allowLoopbackForTest = false)) {
                    continue
                }
            }
            if ('.' !in domain && domain != "localhost" && !isIpLiteral(domain)) continue
            val path = normalizeCookiePath(obj["path"].asStringOrNull())
            val secure = obj["secure"].asBooleanOrNull() ?: false
            val httpOnly = obj["httpOnly"].asBooleanOrNull() ?: false
            putLocked(StoredCookie(name = name, value = value, domain = domain, path = path, secure = secure, httpOnly = httpOnly))
        }
    }

    fun clearAll() {
        synchronized(lock) {
            cookies.clear()
        }
        onChanged?.invoke()
    }

    fun getAsJson(url: String): JsonArray {
        val host = hostOf(url) ?: return JsonArray(emptyList())
        val reqPath = pathOf(url)
        val https = isHttps(url)
        synchronized(lock) {
            return buildJsonArray {
                for (c in cookies.values) {
                    // CONSTRAINT: Each plugin owns an isolated cookie jar populated solely with its allowed domains.
                    // Expose matching session cookies so Venera loginWithWebview.onLoginSuccess can read auth tokens.
                    if (domainMatches(host, c.domain) && pathMatches(reqPath, c.path) && (!c.secure || https)) {
                        add(
                            buildJsonObject {
                                put("name", c.name)
                                put("value", c.value)
                                put("domain", c.domain)
                                if (c.path != "/") put("path", c.path)
                                put("secure", c.secure)
                                if (c.httpOnly) put("httpOnly", true)
                            },
                        )
                    }
                }
            }
        }
    }

    fun deleteForUrl(url: String) {
        val host = hostOf(url) ?: return
        val removed = synchronized(lock) {
            cookies.entries.removeIf { domainMatches(host, it.value.domain) }
        }
        if (removed) onChanged?.invoke()
    }

    fun buildCookieHeader(url: String): String? {
        val host = hostOf(url) ?: return null
        val reqPath = pathOf(url)
        val https = isHttps(url)
        synchronized(lock) {
            val matched = cookies.values.filter {
                domainMatches(host, it.domain) && pathMatches(reqPath, it.path) && (!it.secure || https)
            }
            if (matched.isEmpty()) return null
            return matched.joinToString("; ") { "${it.name}=${it.value}" }
        }
    }

    fun exportStructuredForNative(): JsonArray = synchronized(lock) {
        buildJsonArray {
            for (c in cookies.values) {
                add(
                    buildJsonObject {
                        put("name", c.name)
                        put("value", c.value)
                        put("domain", c.domain)
                        put("path", c.path)
                        put("secure", c.secure)
                    },
                )
            }
        }
    }

    fun storeFromSetCookieHeader(url: String, headerValue: String) {
        val host = hostOf(url) ?: return
        val segments = headerValue.split(';')
        val firstPart = segments.firstOrNull()?.trim().orEmpty()
        val eq = firstPart.indexOf('=')
        if (eq <= 0) return
        val name = firstPart.substring(0, eq).trim()
        val value = firstPart.substring(eq + 1).trim()
        if (!isValidCookieName(name) || !isValidCookieValue(value)) return

        var domain = host
        var path = "/"
        var secure = false
        var httpOnly = false
        var expired = false
        for (i in 1 until segments.size) {
            val attr = segments[i].trim()
            if (attr.isEmpty()) continue
            val attrEq = attr.indexOf('=')
            val attrName = (if (attrEq >= 0) attr.substring(0, attrEq) else attr).trim().lowercase()
            val attrVal = if (attrEq >= 0) attr.substring(attrEq + 1).trim() else ""
            when (attrName) {
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "path" -> if (attrVal.startsWith("/")) path = normalizeCookiePath(attrVal)
                "max-age" -> {
                    val secs = attrVal.toLongOrNull()
                    if (secs != null && secs <= 0L) expired = true
                }
                "domain" -> {
                    val candidate = attrVal.lowercase().trimStart('.').trimEnd('.')
                    if (candidate.isNotEmpty() && isAllowedCookieDomain(host, candidate)) {
                        domain = candidate
                    }
                }
            }
        }
        val key = Triple(domain, path, name)
        val mutated = synchronized(lock) {
            if (expired) {
                cookies.remove(key) != null
            } else {
                val preserveHttpOnly = cookies[key]?.httpOnly == true
                putLocked(
                    StoredCookie(
                        name = name,
                        value = value,
                        domain = domain,
                        path = path,
                        secure = secure,
                        httpOnly = httpOnly || preserveHttpOnly,
                    ),
                )
                true
            }
        }
        if (mutated) onChanged?.invoke()
    }

    private fun putLocked(cookie: StoredCookie) {
        val key = Triple(cookie.domain, cookie.path, cookie.name)
        if (!cookies.containsKey(key) && cookies.size >= maxCookies) {
            val oldest = cookies.keys.firstOrNull() ?: return
            cookies.remove(oldest)
        }
        cookies[key] = cookie
    }

    private fun hostOf(url: String): String? = runCatching {
        URI(url).host?.trim()?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun pathOf(url: String): String = runCatching {
        URI(url).rawPath?.takeIf { it.startsWith("/") } ?: "/"
    }.getOrDefault("/")

    private fun normalizeCookiePath(rawPath: String?): String {
        val trimmed = rawPath?.trim().orEmpty()
        return if (trimmed.startsWith("/") && !trimmed.any { it.code < 0x20 || it.code == 0x7F || it == ';' }) {
            trimmed
        } else {
            "/"
        }
    }

    private fun pathMatches(requestPath: String, cookiePath: String): Boolean {
        if (cookiePath == "/" || requestPath == cookiePath) return true
        if (!requestPath.startsWith(cookiePath)) return false
        return cookiePath.endsWith("/") || requestPath[cookiePath.length] == '/'
    }

    private fun isHttps(url: String): Boolean = runCatching {
        URI(url).scheme.equals("https", ignoreCase = true)
    }.getOrDefault(false)

    private fun domainMatches(requestHost: String, cookieDomain: String): Boolean =
        requestHost == cookieDomain || requestHost.endsWith(".$cookieDomain")

    private fun isAllowedCookieDomain(requestHost: String, candidateDomain: String): Boolean {
        if (requestHost == candidateDomain) return true
        if (isIpLiteral(requestHost) || isIpLiteral(candidateDomain)) return false
        if (PluginSandboxPolicy.isPublicOrMultiTenantSuffix(candidateDomain)) return false
        return requestHost.endsWith(".$candidateDomain")
    }

    private fun isIpLiteral(host: String): Boolean =
        host.contains(':') || host.all { it in '0'..'9' || it == '.' }

    private fun isValidCookieName(name: String): Boolean =
        name.isNotEmpty() && name.length <= 128 && COOKIE_NAME_REGEX.matches(name)

    private fun isValidCookieValue(value: String): Boolean =
        value.length <= 4096 && value.none { ch -> ch.code < 0x20 || ch.code == 0x7F || ch == ';' }

    companion object {
        private val COOKIE_NAME_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
    }
}
