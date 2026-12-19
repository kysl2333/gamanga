package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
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
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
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
    val dir: String = BACKUP_DIR,
    /** 单次 HTTP 请求超时上限（毫秒）；若协程上下文附带 [WebDavDeadlineElement]，会进一步收紧到剩余预算。 */
    private val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
) {

    /** 预置 Basic auth：`user:pass` 的 Base64。空用户时退化成匿名。 */
    private val authHeader: String? =
        if (user.isBlank() && pass.isBlank()) null
        else "Basic " + Base64.getEncoder()
            .encodeToString("$user:$pass".toByteArray(Charsets.UTF_8))

    // CONSTRAINT: 复用全局共享 HttpClient，避免 UI 表单每次击键重建 WebDavClient 时泄漏 SelectorManager 线程。
    private val http: HttpClient get() = sharedHttp

    /** 规范化的端点锁键（同进程对同一远端目录串行化，避免并发同步/备份交错写）。 */
    fun normalizedEndpointKey(): String {
        val normBase = baseUrl.trim().trimEnd('/').lowercase()
        val normDir = joinRelativePath(dir).lowercase()
        val normUser = user.trim().lowercase()
        return "$normUser|$normBase|$normDir"
    }

    /** 在同进程端点互斥锁保护下执行 WebDAV 组合流程。 */
    suspend fun <T> withEndpointLock(block: suspend () -> T): T =
        endpointMutexFor(normalizedEndpointKey()).withLock { block() }

    private data class RawResponse(
        val statusCode: Int,
        val body: ByteArray,
        val etag: String?,
    )

    private suspend fun send(
        method: String,
        url: String,
        body: HttpRequest.BodyPublisher?,
        headers: Map<String, String> = emptyMap(),
        maxResponseBytes: Long = MAX_DOWNLOAD_BYTES,
    ): RawResponse = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val deadlineMs = currentCoroutineContext()[WebDavDeadlineElement]?.deadlineEpochMs
        val effectiveTimeoutMs = if (deadlineMs != null) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0L) {
                throw CancellationException("WebDAV 请求已超出截止时间预算")
            }
            minOf(requestTimeoutMs, remaining).coerceAtLeast(100L)
        } else {
            requestTimeoutMs
        }

        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(effectiveTimeoutMs))
            .header("User-Agent", "${AppVersion.UA_PRODUCT} (WebDAV backup)")
        authHeader?.let { builder.header("Authorization", it) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        builder.method(method, body ?: HttpRequest.BodyPublishers.noBody())

        // CONSTRAINT: 必须使用 sendAsync + 可取消流读取，确保退出 5 秒超时或取消时立即中断网络阻塞。
        val future = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        val response: HttpResponse<InputStream> = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                future.cancel(true)
            }
            future.whenComplete { resp, err ->
                if (err != null) {
                    val cause = if (err is java.util.concurrent.CompletionException && err.cause != null) {
                        err.cause!!
                    } else {
                        err
                    }
                    if (cont.isActive) cont.resumeWithException(cause)
                } else {
                    if (cont.isActive) {
                        cont.resume(resp)
                    } else {
                        runCatching { resp.body()?.close() }
                    }
                }
            }
        }

        val code = response.statusCode()
        val etag = response.headers().firstValue("ETag").orElse(null)?.trim()?.takeIf { it.isNotEmpty() }
        val contentLength = response.headers().firstValueAsLong("Content-Length").let {
            if (it.isPresent) it.asLong else -1L
        }
        val stream = response.body()
        if (code in 300..399) {
            runCatching { stream?.close() }
            val location = response.headers().firstValue("Location").orElse("")
            throw WebDavException(
                if (location.isBlank()) "$method 被重定向（HTTP $code），但服务器没给新地址"
                else "$method 被重定向（HTTP $code）→ $location。请把 WebDAV 地址改成它后重试"
            )
        }
        if (contentLength > maxResponseBytes) {
            runCatching { stream?.close() }
            throw WebDavException("云端响应体积超过安全上限（${maxResponseBytes / (1024 * 1024)} MB）")
        }

        val payload = if (stream == null) {
            ByteArray(0)
        } else {
            readStreamBoundedCancellable(stream, maxResponseBytes, deadlineMs)
        }
        RawResponse(code, payload, etag)
    }

    private suspend fun readStreamBoundedCancellable(
        stream: InputStream,
        maxBytes: Long,
        deadlineMs: Long?,
    ): ByteArray {
        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion {
            runCatching { stream.close() }
        }
        return try {
            runInterruptible {
                stream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted || job?.isCancelled == true) {
                            throw CancellationException("WebDAV 响应读取已取消")
                        }
                        if (deadlineMs != null && System.currentTimeMillis() > deadlineMs) {
                            throw CancellationException("WebDAV 响应读取超出截止时间预算")
                        }
                        val n = try {
                            input.read(buf)
                        } catch (e: java.io.IOException) {
                            if (job?.isCancelled == true || Thread.interrupted()) {
                                throw CancellationException("WebDAV 响应读取已取消", e)
                            }
                            throw e
                        }
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) {
                            throw WebDavException("云端响应体积超过安全上限（${(maxBytes / (1024 * 1024)).coerceAtLeast(1)} MB）")
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
    }

    /**
     * 列目录（Depth 1），同时返回子目录与文件（自动排除目录自身）。
     * 目录不存在 / 认证失败抛 [WebDavException]。
     */
    suspend fun listResources(dir: String = this.dir): List<WebDavResource> {
        val url = joinUrl(baseUrl, dir).trimEnd('/') + "/"
        val resp = send(
            "PROPFIND", url,
            HttpRequest.BodyPublishers.ofString(PROPFIND_BODY, Charsets.UTF_8),
            mapOf("Depth" to "1", "Content-Type" to "application/xml"),
            maxResponseBytes = MAX_PROPFIND_BYTES,
        )
        if (resp.statusCode !in 200..299) {
            throw WebDavException("PROPFIND $url → HTTP ${resp.statusCode}（地址/账号密码？）")
        }
        return parsePropfindResources(resp.body.toString(Charsets.UTF_8), requestUrl = url)
    }

    /**
     * 流式下载文件到本地目标路径（原子 .part 落盘，避免大归档占用堆内存）。
     * 返回服务端 ETag（若存在）。
     */
    suspend fun downloadToFile(
        path: String,
        target: java.io.File,
        maxBytes: Long = MAX_ARCHIVE_DOWNLOAD_BYTES,
    ): String? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val deadlineMs = currentCoroutineContext()[WebDavDeadlineElement]?.deadlineEpochMs
        val effectiveTimeoutMs = if (deadlineMs != null) {
            val remaining = deadlineMs - System.currentTimeMillis()
            if (remaining <= 0L) throw CancellationException("WebDAV 请求已超出截止时间预算")
            minOf(maxOf(requestTimeoutMs, ARCHIVE_REQUEST_TIMEOUT_MS), remaining).coerceAtLeast(100L)
        } else {
            maxOf(requestTimeoutMs, ARCHIVE_REQUEST_TIMEOUT_MS)
        }

        val initialUri = URI.create(joinUrl(baseUrl, path))
        var currentUri = initialUri
        var response: HttpResponse<InputStream>? = null
        // CONSTRAINT: 兼容 AList/OpenList 等 WebDAV 302 直链重定向，但跨源跳转时严禁携带 Authorization 凭据。
        for (hop in 0..5) {
            val sameOrigin = currentUri.scheme.equals(initialUri.scheme, ignoreCase = true) &&
                currentUri.host.equals(initialUri.host, ignoreCase = true) &&
                effectiveUriPort(currentUri) == effectiveUriPort(initialUri)
            val builder = HttpRequest.newBuilder(currentUri)
                .timeout(Duration.ofMillis(effectiveTimeoutMs))
                .header("User-Agent", "${AppVersion.UA_PRODUCT} (WebDAV library)")
            if (sameOrigin) {
                authHeader?.let { builder.header("Authorization", it) }
            }
            builder.GET()
            val future = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
            val resp: HttpResponse<InputStream> = suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { future.cancel(true) }
                future.whenComplete { r, err ->
                    if (err != null) {
                        val cause = if (err is java.util.concurrent.CompletionException && err.cause != null) err.cause!! else err
                        if (cont.isActive) cont.resumeWithException(cause)
                    } else if (cont.isActive) {
                        cont.resume(r)
                    } else {
                        runCatching { r.body()?.close() }
                    }
                }
            }
            val status = resp.statusCode()
            if (status in setOf(301, 302, 303, 307, 308) && hop < 5) {
                val loc = resp.headers().firstValue("Location").orElse(null)?.trim()
                runCatching { resp.body()?.close() }
                if (loc.isNullOrEmpty()) {
                    throw WebDavException("GET $path → HTTP $status（缺少重定向地址）")
                }
                val resolved = runCatching { currentUri.resolve(loc) }.getOrNull()
                    ?: throw WebDavException("GET $path → HTTP $status（无效重定向地址）")
                val scheme = resolved.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    throw WebDavException("GET $path → 拒绝非 HTTP(S) 重定向")
                }
                currentUri = resolved
                continue
            }
            response = resp
            break
        }
        val finalResponse = response ?: throw WebDavException("GET $path → 重定向次数超限")

        val code = finalResponse.statusCode()
        val etag = finalResponse.headers().firstValue("ETag").orElse(null)?.trim()?.takeIf { it.isNotEmpty() }
        val contentLength = finalResponse.headers().firstValueAsLong("Content-Length").let {
            if (it.isPresent) it.asLong else -1L
        }
        val stream = finalResponse.body()
        if (code !in 200..299) {
            runCatching { stream?.close() }
            throw WebDavException("GET $path → HTTP $code")
        }
        if (contentLength > maxBytes) {
            runCatching { stream?.close() }
            throw WebDavException("远端文件超过缓存上限（${maxBytes / (1024 * 1024)} MB）")
        }

        target.parentFile?.mkdirs()
        val tmp = java.io.File(target.parentFile, "${target.name}.${Thread.currentThread().threadId()}.part")
        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { runCatching { stream?.close() } }
        val lastProgressMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val idleTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val idleTimeoutMs = 30_000L
        val watchdogJob = kotlinx.coroutines.SupervisorJob(job)
        kotlinx.coroutines.CoroutineScope(watchdogJob + Dispatchers.IO).launch {
            while (true) {
                kotlinx.coroutines.delay(2_000L)
                val now = System.currentTimeMillis()
                val idleExpired = now - lastProgressMs.get() >= idleTimeoutMs
                val deadlineExpired = deadlineMs != null && now > deadlineMs
                if (idleExpired || deadlineExpired) {
                    if (idleExpired) idleTimedOut.set(true)
                    runCatching { stream?.close() }
                    break
                }
            }
        }
        try {
            runInterruptible {
                (stream ?: throw WebDavException("远端返回空流")).use { input ->
                    java.io.FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(32 * 1024)
                        var total = 0L
                        while (true) {
                            if (Thread.currentThread().isInterrupted || job?.isCancelled == true) {
                                throw CancellationException("WebDAV 下载已取消")
                            }
                            if (deadlineMs != null && System.currentTimeMillis() > deadlineMs) {
                                throw CancellationException("WebDAV 下载超出截止时间预算")
                            }
                            val n = try {
                                input.read(buf)
                            } catch (ioe: java.io.IOException) {
                                if (job?.isCancelled == true || Thread.interrupted()) {
                                    throw CancellationException("WebDAV 下载已取消", ioe)
                                }
                                if (idleTimedOut.get()) {
                                    throw WebDavException("WebDAV 下载流空闲超时")
                                }
                                if (deadlineMs != null && System.currentTimeMillis() > deadlineMs) {
                                    throw CancellationException("WebDAV 下载超出截止时间预算", ioe)
                                }
                                throw ioe
                            }
                            if (n < 0) break
                            if (n > 0) {
                                lastProgressMs.set(System.currentTimeMillis())
                            }
                            total += n
                            if (total > maxBytes) {
                                throw WebDavException("远端文件超过缓存上限（${maxBytes / (1024 * 1024)} MB）")
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
            }
            try {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
            etag
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        } finally {
            watchdogJob.cancel()
            cancelHandle?.dispose()
        }
    }

    /**
     * 列目录（Depth 1）。返回文件条目（不含目录自身）。
     * 目录不存在 / 认证失败抛 [WebDavException]。
     */
    suspend fun list(dir: String = this.dir): List<WebDavEntry> {
        val url = joinUrl(baseUrl, dir) + "/"
        val resp = send(
            "PROPFIND", url,
            HttpRequest.BodyPublishers.ofString(PROPFIND_BODY, Charsets.UTF_8),
            mapOf("Depth" to "1", "Content-Type" to "application/xml"),
            maxResponseBytes = MAX_PROPFIND_BYTES,
        )
        if (resp.statusCode !in 200..299) {
            throw WebDavException("PROPFIND $url → HTTP ${resp.statusCode}（地址/账号密码？）")
        }
        val entries = parsePropfind(resp.body.toString(Charsets.UTF_8))
        // 目录自身的 href 以 "/" 结尾 → name 为空，顺带过滤掉
        return entries.filter { it.name.isNotBlank() }
    }

    /** 下载文件并附带 ETag 元数据（带体积上限防 OOM）。非 2xx 抛 [WebDavException]。 */
    suspend fun downloadWithMeta(
        path: String,
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
    ): WebDavDownloadResult {
        val resp = send("GET", joinUrl(baseUrl, path), null, maxResponseBytes = maxBytes)
        if (resp.statusCode !in 200..299) throw WebDavException("GET $path → HTTP ${resp.statusCode}")
        return WebDavDownloadResult(bytes = resp.body, etag = resp.etag)
    }

    /** 下载文件。非 2xx 抛 [WebDavException]。 */
    suspend fun download(path: String, maxBytes: Long = MAX_DOWNLOAD_BYTES): ByteArray =
        downloadWithMeta(path, maxBytes = maxBytes).bytes

    /** 条件上传（支持 If-Match / If-None-Match 乐观并发控制）。 */
    suspend fun uploadConditional(
        path: String,
        bytes: ByteArray,
        ifMatch: String? = null,
        ifNoneMatch: String? = null,
    ): WebDavPutResult {
        val headers = linkedMapOf<String, String>()
        if (!ifMatch.isNullOrBlank()) {
            headers["If-Match"] = ifMatch
        } else if (!ifNoneMatch.isNullOrBlank()) {
            headers["If-None-Match"] = ifNoneMatch
        }
        val resp = send(
            "PUT",
            joinUrl(baseUrl, path),
            HttpRequest.BodyPublishers.ofByteArray(bytes),
            headers = headers,
            maxResponseBytes = MAX_SMALL_RESPONSE_BYTES,
        )
        val status = when {
            resp.statusCode in 200..299 -> WebDavPutStatus.SUCCESS
            resp.statusCode == 412 -> WebDavPutStatus.PRECONDITION_FAILED
            else -> WebDavPutStatus.REJECTED
        }
        return WebDavPutResult(status = status, statusCode = resp.statusCode, etag = resp.etag)
    }

    /** 上传（覆盖写）。true = 服务器接受。 */
    suspend fun upload(path: String, bytes: ByteArray): Boolean =
        uploadConditional(path, bytes).status == WebDavPutStatus.SUCCESS

    /**
     * 复制文件（WebDAV COPY）。true = 成功。
     *
     * 用于在不清空主槽（`latest`）的前提下安全留存上一版 `prev`。
     */
    suspend fun copy(from: String, to: String): Boolean {
        val resp = send(
            "COPY", joinUrl(baseUrl, from), null,
            mapOf("Destination" to joinUrl(baseUrl, to), "Overwrite" to "T"),
            maxResponseBytes = MAX_SMALL_RESPONSE_BYTES,
        )
        return resp.statusCode in 200..299
    }

    /**
     * 移动/重命名（WebDAV MOVE）。true = 成功。
     *
     * 保留供兼容场景调用；主槽发布流程优先使用 [copy] 或安全回退写入，避免清空主槽。
     */
    suspend fun move(from: String, to: String): Boolean {
        val resp = send(
            "MOVE", joinUrl(baseUrl, from), null,
            mapOf("Destination" to joinUrl(baseUrl, to), "Overwrite" to "T"),
            maxResponseBytes = MAX_SMALL_RESPONSE_BYTES,
        )
        return resp.statusCode in 200..299
    }

    /** 删除。true = 成功（404 也当成功——目标本来就不在）。 */
    suspend fun delete(path: String): Boolean {
        val resp = send(
            "DELETE",
            joinUrl(baseUrl, path),
            null,
            maxResponseBytes = MAX_SMALL_RESPONSE_BYTES,
        )
        return resp.statusCode in 200..299 || resp.statusCode == 404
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
            val resp = send(
                "MKCOL",
                joinUrl(baseUrl, currentPath) + "/",
                null,
                maxResponseBytes = MAX_SMALL_RESPONSE_BYTES,
            )
            when {
                resp.statusCode in 200..299 -> createdAny = true
                resp.statusCode == 405 -> Unit
                else -> throw WebDavException("MKCOL $currentPath → HTTP ${resp.statusCode}")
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

    private fun effectiveUriPort(uri: URI): Int = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L
        const val ARCHIVE_REQUEST_TIMEOUT_MS = 120_000L
        const val MAX_DOWNLOAD_BYTES = 32L * 1024L * 1024L
        const val MAX_ARCHIVE_DOWNLOAD_BYTES = 512L * 1024L * 1024L
        const val MAX_PROPFIND_BYTES = 4L * 1024L * 1024L
        private const val MAX_SMALL_RESPONSE_BYTES = 2L * 1024L * 1024L

        private val endpointLocks = ConcurrentHashMap<String, Mutex>()

        internal fun endpointMutexFor(endpointKey: String): Mutex =
            endpointLocks.computeIfAbsent(endpointKey) { Mutex() }

        /** 区分未配置（null -> 默认子目录）与明确保存的空子目录（"" -> 根目录）。 */
        fun resolveConfiguredDir(savedPref: String?): String =
            if (savedPref == null) BACKUP_DIR else savedPref.trim()

        private val sharedHttp: HttpClient by lazy {
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NEVER)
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
            <d:getcontentlength/><d:getlastmodified/><d:getetag/><d:resourcetype/>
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
                val etag = descendants.firstOrNull { it.localName() == "getetag" }
                    ?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                // CONSTRAINT: 部分 WebDAV 服务返回目录时不带尾斜杠，必须同时依据 resourcetype/collection 过滤。
                val isCollection = descendants
                    .filter { it.localName() == "resourcetype" }
                    .any { rt -> rt.descendants().any { it.localName() == "collection" } }
                if (isCollection || href.endsWith("/")) continue
                val raw = href.substringAfterLast('/')
                val name = try {
                    java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
                } catch (_: Exception) {
                    raw
                }
                // 拒绝路径穿越名或带路径分隔符的异常条目
                if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
                    continue
                }
                out += WebDavEntry(name = name, sizeBytes = size, lastModified = modified, etag = etag)
            }
            return out
        }

        /** 解析 PROPFIND 响应，返回所有子目录与文件（排除请求目录自身）。 */
        fun parsePropfindResources(xml: String, requestUrl: String): List<WebDavResource> {
            val reqPath = normalizeHrefPath(requestUrl)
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
            val out = ArrayList<WebDavResource>()
            val all = doc.getElementsByTagName("*")
            for (i in 0 until all.length) {
                val el = all.item(i) as? Element ?: continue
                if (el.localName() != "response") continue
                val descendants = el.descendants()
                val href = descendants.firstOrNull { it.localName() == "href" }?.textContent?.trim()
                    ?: continue
                val hrefPath = normalizeHrefPath(href)
                if (hrefPath == reqPath) continue
                val size = descendants.firstOrNull { it.localName() == "getcontentlength" }
                    ?.textContent?.trim()?.toLongOrNull() ?: 0L
                val modified = descendants.firstOrNull { it.localName() == "getlastmodified" }
                    ?.textContent?.trim() ?: ""
                val etag = descendants.firstOrNull { it.localName() == "getetag" }
                    ?.textContent?.trim()?.takeIf { it.isNotEmpty() }
                val isCollection = descendants
                    .filter { it.localName() == "resourcetype" }
                    .any { rt -> rt.descendants().any { it.localName() == "collection" } } || href.endsWith("/")
                val trimmed = hrefPath.trimEnd('/')
                val name = trimmed.substringAfterLast('/')
                if (name.isBlank() || name == "." || name == ".." || name.contains('/') || name.contains('\\')) {
                    continue
                }
                out += WebDavResource(
                    name = name,
                    isDirectory = isCollection,
                    sizeBytes = size,
                    lastModified = modified,
                    etag = etag,
                )
            }
            return out
        }

        private fun normalizeHrefPath(hrefOrUrl: String): String {
            val trimmed = hrefOrUrl.trim()
            val schemeIdx = trimmed.indexOf("://")
            val pathPart = if (schemeIdx > 0) {
                val afterScheme = trimmed.substring(schemeIdx + 3)
                val slashIdx = afterScheme.indexOf('/')
                if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"
            } else {
                trimmed
            }
            val decoded = runCatching {
                java.net.URLDecoder.decode(pathPart.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(pathPart)
            return decoded.trimEnd('/').ifEmpty { "/" }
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
 * 规范化 WebDAV 基础地址：对域名执行 IDN Punycode 转换，并对基础路径中的中文/空格等非 ASCII 段做幂等百分比编码。
 */
fun normalizeWebDavBaseUrl(base: String): String {
    val trimmed = base.trim().trimEnd('/')
    val schemeIdx = trimmed.indexOf("://")
    if (schemeIdx <= 0) return trimmed
    val scheme = trimmed.substring(0, schemeIdx).lowercase()
    val afterScheme = trimmed.substring(schemeIdx + 3)
    val pathStart = afterScheme.indexOf('/')
    val authorityRaw = if (pathStart >= 0) afterScheme.substring(0, pathStart) else afterScheme
    val pathRaw = if (pathStart >= 0) afterScheme.substring(pathStart) else ""

    val authority = encodeAuthority(authorityRaw)
    val encodedPath = pathRaw
        .trim('/')
        .split('/')
        .mapNotNull { seg ->
            val decoded = runCatching {
                java.net.URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(seg)
            if (decoded.isBlank() || decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) {
                null
            } else {
                URLEncoder.encode(decoded, Charsets.UTF_8).replace("+", "%20")
            }
        }
        .joinToString("/")
    return if (encodedPath.isEmpty()) "$scheme://$authority" else "$scheme://$authority/$encodedPath"
}

private fun encodeAuthority(authority: String): String {
    val atIdx = authority.lastIndexOf('@')
    val userInfo = if (atIdx >= 0) {
        val rawUserInfo = authority.substring(0, atIdx)
        val colonIdx = rawUserInfo.indexOf(':')
        val encodedInfo = if (colonIdx >= 0) {
            val userPart = rawUserInfo.substring(0, colonIdx)
            val passPart = rawUserInfo.substring(colonIdx + 1)
            "${encodeAuthorityPart(userPart)}:${encodeAuthorityPart(passPart)}"
        } else {
            encodeAuthorityPart(rawUserInfo)
        }
        "$encodedInfo@"
    } else {
        ""
    }
    val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority
    if (hostPort.startsWith("[")) return "$userInfo$hostPort"
    val colonIdx = hostPort.lastIndexOf(':')
    val host = if (colonIdx >= 0) hostPort.substring(0, colonIdx) else hostPort
    val port = if (colonIdx >= 0) hostPort.substring(colonIdx) else ""
    val asciiHost = if (host.any { it.code > 0x7F }) {
        runCatching { java.net.IDN.toASCII(host) }.getOrDefault(host)
    } else {
        host
    }
    return "$userInfo$asciiHost$port"
}

private fun encodeAuthorityPart(raw: String): String {
    val decoded = runCatching {
        java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(raw)
    return URLEncoder.encode(decoded, Charsets.UTF_8).replace("+", "%20")
}

/**
 * 拼接 base 与相对路径：base 尾 `/`、parts 首尾 `/` 都容忍，
 * 空 part 跳过，同时对 base 路径中的中文/非 ASCII 字符做幂等编码。
 */
fun joinUrl(base: String, vararg parts: String): String {
    val b = normalizeWebDavBaseUrl(base)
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
    val lastModified: String,
    val etag: String? = null,
)

data class WebDavResource(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: String,
    val etag: String? = null,
)

data class WebDavDownloadResult(
    val bytes: ByteArray,
    val etag: String? = null,
)

enum class WebDavPutStatus {
    SUCCESS,
    PRECONDITION_FAILED,
    REJECTED,
}

data class WebDavPutResult(
    val status: WebDavPutStatus,
    val statusCode: Int,
    val etag: String? = null,
)

/** 传播整次 WebDAV 同步会话的绝对截止时间（用于退出自动同步 5 秒预算）。 */
class WebDavDeadlineElement(
    val deadlineEpochMs: Long,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WebDavDeadlineElement>
}

suspend fun <T> withWebDavDeadline(deadlineEpochMs: Long, block: suspend () -> T): T =
    withContext(WebDavDeadlineElement(deadlineEpochMs)) { block() }

class WebDavException(message: String) : RuntimeException(message)
