package app.gamanga.desktop.source

import kotlinx.coroutines.launch
import app.gamanga.desktop.core.AppLog
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * HTTP 代理的参数校验与配置测试（/）。
 *
 * 只测**不发网络请求**的部分：参数校验（空地址/坏端口）、协议归一化、
 * 开关语义、per-source 策略。真实连通性由设置页「测试连接」按钮在用户
 * 环境验证（开发机网络到代理不可达，写不进自动化测试）。
 */
class HttpProxyTest {

    private lateinit var logDir: java.nio.file.Path

    @org.junit.Before
    fun setup() {
        // 日志隔离：configureProxy 会写 AppLog，别污染真实日志位置
        logDir = Files.createTempDirectory("httpproxy-test")
        AppLog.dirOverride = logDir
    }

    @org.junit.After
    fun teardown() {
        Http.configureSourceProxies(emptyMap())
        Http.configureProxy(false, null, 0, "HTTP")
        Http.proxyPolicy = { true }
        app.gamanga.desktop.data.SourceConfig.reset()
        AppLog.dirOverride = null
        logDir.toFile().deleteRecursively()
    }

    @Test
    fun `thumbnail cancellation releases caller while server is stalled`() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/slow") { exchange ->
            entered.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { exchange.sendResponseHeaders(200, 1); exchange.responseBody.use { it.write(1) } }
            exchange.close()
        }
        server.start()
        try {
            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                Http.getThumbnailBytes("http://127.0.0.1:${server.address.port}/slow")
            }
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val start = System.nanoTime()
            job.cancel()
            kotlinx.coroutines.withTimeout(1000) { job.join() }
            val elapsed = (System.nanoTime() - start) / 1_000_000
            println("thumbnail cancellation: ${elapsed}ms while response withheld")
            assertTrue(elapsed < 1000, "取消不应继续等待网络响应")
        } finally { release.countDown(); server.stop(0) }
    }

    @Test
    fun `native get and post cancellation release stalled requests`() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = executor
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.LinkedBlockingQueue<String>()
        server.createContext("/slow") { exchange ->
            entered.offer(exchange.requestMethod)
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { exchange.sendResponseHeaders(200, 1); exchange.responseBody.use { it.write(1) } }
            exchange.close()
        }
        server.start()
        try {
            for (method in listOf("GET", "POST")) {
                val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                    val url = "http://127.0.0.1:${server.address.port}/slow"
                    if (method == "GET") Http.getText(url) else Http.postJson(url, "{}")
                }
                assertEquals(method, entered.poll(3, java.util.concurrent.TimeUnit.SECONDS))
                job.cancel()
                kotlinx.coroutines.withTimeout(1000) { job.join() }
                assertTrue(job.isCancelled)
            }
        } finally { release.countDown(); server.stop(0); executor.shutdownNow() }
    }

    @Test
    fun `native post preserves body headers and rejects explicit 210`() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val captured = java.util.concurrent.LinkedBlockingQueue<List<String>>()
        server.createContext("/post") { exchange ->
            captured.offer(listOf(exchange.requestMethod, exchange.requestHeaders.getFirst("Cookie"), exchange.requestBody.readAllBytes().decodeToString()))
            val bytes = "返回内容".toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.createContext("/deny") { exchange ->
            exchange.sendResponseHeaders(210, -1); exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            assertEquals("返回内容", Http.postJson("$base/post", "{\"q\":\"中文\"}", mapOf("Cookie" to "test=value")))
            assertEquals(listOf("POST", "test=value", "{\"q\":\"中文\"}"), captured.poll())
            val failure = kotlin.test.assertFailsWith<HttpException> { Http.getText("$base/deny") }
            assertEquals(210, failure.status)
        } finally { server.stop(0) }
    }

    @Test
    fun `test connection rejects blank host and bad port without network`() {
        assertNotNull(Http.testProxyConnection("", 7890, "HTTP"), "空地址要拦")
        assertNotNull(Http.testProxyConnection("   ", 7890, "HTTP"), "空白地址要拦")
        assertNotNull(Http.testProxyConnection("127.0.0.1", 0, "HTTP"), "端口 0 要拦")
        assertNotNull(Http.testProxyConnection("127.0.0.1", 70000, "HTTP"), "超大端口要拦")
        assertNotNull(Http.testProxyConnection("127.0.0.1", -1, "SOCKS5"), "负端口要拦")
    }

    @Test
    fun `configure proxy normalizes protocol and gating`() {
        Http.configureProxy(true, " 10.0.0.1 ", 1080, "socks5")
        val c = Http.currentProxy()
        assertTrue(c.enabled, "合法配置应启用")
        assertEquals("10.0.0.1", c.host, "host 要 trim")
        assertEquals(1080, c.port)
        assertEquals("SOCKS5", c.protocol, "协议归一化为大写 SOCKS5")

        // 端口非法 → 整体关闭（不能留半开状态）
        Http.configureProxy(true, "10.0.0.1", 0, "HTTP")
        assertTrue(!Http.currentProxy().enabled, "端口无效时不开代理")

        // 开关关 → 不开
        Http.configureProxy(false, "10.0.0.1", 1080, "HTTP")
        assertTrue(!Http.currentProxy().enabled)

        // 空 host → 不开
        Http.configureProxy(true, "  ", 1080, "HTTP")
        assertTrue(!Http.currentProxy().enabled)
    }

    @Test
    fun `per-source policy defaults to follow global`() {
        val sourceA = app.gamanga.desktop.model.SourceId.plugin("s1")
        val sourceB = app.gamanga.desktop.model.SourceId.plugin("s2")
        Http.proxyPolicy = { true }
        assertTrue(Http.proxyPolicy(sourceA))
        Http.proxyPolicy = { it != sourceB }
        assertTrue(Http.proxyPolicy(sourceA), "源A 跟全局")
        assertTrue(!Http.proxyPolicy(sourceB), "源B 单独关")
        Http.proxyPolicy = { true }
    }

    @Test
    fun `private LAN self-hosted URLs auto-bypass global proxy unless custom override is set`() {
        val lan192 = listOf(192, 168, 1, 2).joinToString(".")
        val lan10 = listOf(10, 0, 0, 2).joinToString(".")
        val lan172 = listOf(172, 16, 0, 2).joinToString(".")
        assertTrue(isPrivateOrLocalHost("http://$lan192:25600/api/v1/books/1/pages/1"))
        assertTrue(isPrivateOrLocalHost("http://$lan10:5000/api/book"))
        assertTrue(isPrivateOrLocalHost("http://$lan172:8080/opds"))
        assertTrue(isPrivateOrLocalHost("http://localhost:25600/api/v1/series"))
        assertTrue(isPrivateOrLocalHost("http://nas.local:25600/api/v1/series"))
        assertTrue(!isPrivateOrLocalHost("https://komga.example.com/api/v1/series"))

        Http.configureProxy(true, "127.0.0.1", 7890, "HTTP")
        val direct = Http.withManagedClient(app.gamanga.desktop.model.SourceId.LOCAL) { it }
        val lanKomga = Http.withManagedClient(
            app.gamanga.desktop.model.SourceId.KOMGA,
            "http://$lan192:25600/api/v1/books/1/pages/1",
        ) { it }
        val publicKomga = Http.withManagedClient(
            app.gamanga.desktop.model.SourceId.KOMGA,
            "https://komga.example.com/api/v1/books/1/pages/1",
        ) { it }
        assertTrue(lanKomga === direct, "局域网 Komga 跟随全局时应自动直连")
        assertTrue(publicKomga !== direct, "公网域名 Komga 跟随全局时仍应走代理")
    }

    @Test
    fun `getImageBytes retries once on transient 502 and short 429 and skips 403 or long 429`() = kotlinx.coroutines.runBlocking {
        Http.clearImage429CooldownForTest()
        assertTrue(isTransientImageFailure(java.io.IOException("connection reset")))
        assertTrue(isTransientImageFailure(HttpException("http://x", 502, "bad gateway")))
        assertTrue(isTransientImageFailure(HttpException("http://x", 504, "gateway timeout")))
        assertTrue(!isTransientImageFailure(java.net.http.HttpTimeoutException("timed out")))
        assertTrue(!isTransientImageFailure(HttpException("http://x", 503, "unavailable")))
        assertTrue(!isTransientImageFailure(HttpException("http://x", 403, "forbidden")))
        assertTrue(!isTransientImageFailure(HttpException("http://x", 404, "not found")))
        assertTrue(!isTransientImageFailure(HttpException("http://x", 429, "rate limited")))
        assertTrue(!isTransientImageFailure(HttpException("http://x", 210, "restricted")))
        assertTrue(!isTransientImageFailure(kotlinx.coroutines.CancellationException("cancel")))

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val flakyHits = java.util.concurrent.atomic.AtomicInteger(0)
        val forbiddenHits = java.util.concurrent.atomic.AtomicInteger(0)
        val rateLimitHits = java.util.concurrent.atomic.AtomicInteger(0)
        val longRateLimitHits = java.util.concurrent.atomic.AtomicInteger(0)
        server.createContext("/flaky") { exchange ->
            if (flakyHits.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(502, -1)
            } else {
                val payload = byteArrayOf(1, 2, 3, 4)
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
            exchange.close()
        }
        server.createContext("/deny403") { exchange ->
            forbiddenHits.incrementAndGet()
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        server.createContext("/deny429") { exchange ->
            rateLimitHits.incrementAndGet()
            exchange.responseHeaders.add("Retry-After", "1")
            exchange.sendResponseHeaders(429, -1)
            exchange.close()
        }
        server.createContext("/deny429-long") { exchange ->
            longRateLimitHits.incrementAndGet()
            exchange.responseHeaders.add("Retry-After", "30")
            exchange.sendResponseHeaders(429, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val okBytes = Http.getImageBytes("$base/flaky", emptyMap())
            assertEquals(4, okBytes.size)
            assertEquals(2, flakyHits.get(), "502 应礼貌重试一次后成功")

            kotlin.test.assertFailsWith<HttpException> { Http.getImageBytes("$base/deny403", emptyMap()) }
            assertEquals(1, forbiddenHits.get(), "403 绝不应自动重试")

            kotlin.test.assertFailsWith<HttpException> { Http.getImageBytes("$base/deny429", emptyMap()) }
            assertEquals(2, rateLimitHits.get(), "短 Retry-After 429 应礼貌退避重试一次")

            Http.clearImage429CooldownForTest()
            kotlin.test.assertFailsWith<HttpException> { Http.getImageBytes("$base/deny429-long", emptyMap()) }
            assertEquals(1, longRateLimitHits.get(), "长 Retry-After 429 应快速失败不重试")
        } finally {
            Http.clearImage429CooldownForTest()
            server.stop(0)
        }
    }

    @Test
    fun `resolveRoute distinguishes direct http and socks5 and resolveClient rejects socks5`() {
        val targetSource = app.gamanga.desktop.model.SourceId.plugin("s2")
        val directRoute = Http.resolveRoute(targetSource, "https://example.com")
        assertTrue(directRoute is ResolvedRoute.Direct)

        Http.configureProxy(true, "127.0.0.1", 7890, "HTTP")
        val httpRoute = Http.resolveRoute(targetSource, "https://example.com")
        assertTrue(httpRoute is ResolvedRoute.HttpProxy)
        assertTrue(httpRoute.generation > directRoute.generation)

        Http.configureProxy(true, "127.0.0.1", 7891, "SOCKS5")
        val socksRoute = Http.resolveRoute(targetSource, "https://example.com")
        assertTrue(socksRoute is ResolvedRoute.Socks5Proxy)
        assertTrue(socksRoute.generation > httpRoute.generation)

        kotlin.test.assertFailsWith<IllegalStateException> {
            Http.withManagedClient(targetSource, "https://example.com") { it }
        }
    }

    @Test
    fun `unreachable socks5 proxy fails without silent direct fallback across raw stream and bangumi`() = kotlinx.coroutines.runBlocking {
        val hits = java.util.concurrent.atomic.AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            val payload = """{"id":1,"name":"demo"}""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
            exchange.close()
        }
        server.start()
        val deadPort = java.net.ServerSocket(0).use { it.localPort }
        val prevBangumiBase = BangumiClient.apiBase
        try {
            Http.configureProxy(true, "127.0.0.1", deadPort, "SOCKS5")
            val base = "http://127.0.0.1:${server.address.port}"

            kotlin.test.assertFailsWith<java.io.IOException> {
                Http.executeRaw(method = "GET", url = "$base/ping", timeoutMillis = 2_000L, authPolicy = AuthHeaderPolicy.None)
            }
            kotlin.test.assertFailsWith<java.io.IOException> {
                Http.openStream(method = "GET", url = "$base/stream", connectTimeoutMillis = 2_000L, readTimeoutMillis = 2_000L, authPolicy = AuthHeaderPolicy.None) {
                    it.body.readBytes()
                }
            }
            BangumiClient.setApiBase(base)
            kotlin.test.assertFailsWith<BangumiClient.NetworkException> {
                BangumiClient.detail(1)
            }
            assertEquals(0, hits.get(), "SOCKS5 不可达时必须失败，严禁静默直连目标服务器")
        } finally {
            BangumiClient.setApiBase(prevBangumiBase)
            server.stop(0)
        }
    }

    @Test
    fun `managed http client defers shutdown until in-flight requests release`() {
        val client = java.net.http.HttpClient.newBuilder().build()
        val managed = ManagedHttpClient(client, closeable = true)
        assertTrue(managed.tryAcquire())
        assertTrue(managed.tryAcquire())
        managed.retire()
        assertTrue(!managed.tryAcquire(), "已退休实例不应接受新请求")
        assertTrue(!managed.isShutdown(), "仍有 2 个在途请求时不得提前关闭")
        managed.release()
        assertTrue(!managed.isShutdown(), "仍有 1 个在途请求时不得提前关闭")
        managed.release()
        assertTrue(managed.isShutdown(), "最后一个在途请求释放后应触发关闭")
    }

    @Test
    fun `explicit auth policy skips runtime backfill and redirect strips sensitive headers and blocks downgrade`() = kotlinx.coroutines.runBlocking {
        val savedKey = listOf("fixture", "komga", "saved", "k1").joinToString("-")
        val capturedKeys = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/libraries") { exchange ->
            capturedKeys.add(exchange.requestHeaders.getFirst("X-API-Key").orEmpty())
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val tmpDir = Files.createTempDirectory("http-auth-policy").toFile()
            try {
                val cfgFile = java.io.File(tmpDir, "sources.json")
                app.gamanga.desktop.data.SourceConfig.save(
                    mapOf(
                        app.gamanga.desktop.model.SourceId.KOMGA to app.gamanga.desktop.data.SourceEndpoint(
                            baseUrl = base,
                            apiKey = savedKey,
                        )
                    ),
                    to = cfgFile,
                )
                val code = Http.statusOf(
                    url = "$base/api/v1/libraries",
                    headers = emptyMap(),
                    sourceType = app.gamanga.desktop.model.SourceId.KOMGA,
                    authPolicy = AuthHeaderPolicy.ExplicitOnly(setOf(base)),
                )
                assertEquals(200, code)
                assertEquals(listOf(""), capturedKeys, "ExplicitOnly 策略不得回填运行期保存的 Komga API Key")
            } finally {
                tmpDir.deleteRecursively()
            }
        } finally {
            server.stop(0)
        }

        val initialHeaders = mapOf(
            "Authorization" to "Bearer tok",
            "X-API-Key" to "key-1",
            "Cookie" to "sid=1",
            "Proxy-Authorization" to "Basic x",
            "Accept" to "application/json",
        )
        val crossOrigin = Http.resolveRedirectStep(
            currentUrl = "https://primary.example/api/v1",
            currentMethod = "GET",
            currentBody = null,
            currentHeaders = initialHeaders,
            status = 302,
            locationHeader = "https://cdn.other.example/file",
            allowedAuthOrigins = setOf("https://primary.example"),
        )
        assertNotNull(crossOrigin)
        assertEquals("https://cdn.other.example/file", crossOrigin.nextUrl)
        assertNull(crossOrigin.nextHeaders["Authorization"])
        assertNull(crossOrigin.nextHeaders["X-API-Key"])
        assertNull(crossOrigin.nextHeaders["Cookie"])
        assertNull(crossOrigin.nextHeaders["Proxy-Authorization"])
        assertEquals("application/json", crossOrigin.nextHeaders["Accept"])

        val downgrade = Http.resolveRedirectStep(
            currentUrl = "https://primary.example/api/v1",
            currentMethod = "GET",
            currentBody = null,
            currentHeaders = initialHeaders,
            status = 302,
            locationHeader = "http://primary.example/api/v1",
            allowedAuthOrigins = setOf("https://primary.example"),
        )
        assertNull(downgrade, "禁止从 https 降级重定向到 http")
    }

    @Test
    fun `openStream reads sse chunks cleanly`() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/sse") { exchange ->
            val sse = "data: {\"a\":1}\n\ndata: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, sse.size.toLong())
            exchange.responseBody.use { it.write(sse) }
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val lines = Http.openStream(
                method = "GET",
                url = "$base/sse",
                authPolicy = AuthHeaderPolicy.None,
            ) { resp ->
                assertEquals(200, resp.status)
                resp.body.bufferedReader(Charsets.UTF_8).readLines().filter { it.isNotBlank() }
            }
            assertEquals(listOf("data: {\"a\":1}", "data: [DONE]"), lines)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `openStream cancellation interrupts stalled body read promptly`() = kotlinx.coroutines.runBlocking {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.executor = executor
        val reading = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.createContext("/stall") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/octet-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(byteArrayOf(1, 2, 3))
            exchange.responseBody.flush()
            reading.countDown()
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            runCatching { exchange.responseBody.close() }
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val job = launch(kotlinx.coroutines.Dispatchers.IO) {
                Http.openStream(method = "GET", url = "$base/stall", authPolicy = AuthHeaderPolicy.None) { resp ->
                    val buf = ByteArray(1024)
                    while (resp.body.read(buf) >= 0) {
                        // 等待阻塞读
                    }
                }
            }
            assertTrue(reading.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val start = System.nanoTime()
            job.cancel()
            kotlinx.coroutines.withTimeout(1500) { job.join() }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue(elapsedMs < 1500, "取消流式读取应立即唤醒阻塞线程，实际 ${elapsedMs}ms")
        } finally {
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `executeRaw strips api key and cookie on real cross-origin redirect and kavita draft probe exchanges jwt`() = kotlinx.coroutines.runBlocking {
        val primary = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val target = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val targetHeaders = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        target.createContext("/dest") { exchange ->
            targetHeaders.add(
                exchange.requestHeaders.getFirst("X-API-Key").orEmpty() to
                    exchange.requestHeaders.getFirst("Cookie").orEmpty()
            )
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        target.start()

        val draftKey = listOf("fixture", "kavita", "draft", "k9").joinToString("-")
        val authUserAgents = java.util.concurrent.CopyOnWriteArrayList<String>()
        val targetPort = target.address.port
        primary.createContext("/jump") { exchange ->
            exchange.responseHeaders.add("Location", "http://127.0.0.1:$targetPort/dest")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        primary.createContext("/api/Search/search") { exchange ->
            val auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
            if (auth == "Bearer jwt-draft-ok") {
                exchange.sendResponseHeaders(200, -1)
            } else {
                exchange.sendResponseHeaders(401, -1)
            }
            exchange.close()
        }
        primary.createContext("/api/Plugin/authenticate") { exchange ->
            authUserAgents.add(exchange.requestHeaders.getFirst("User-Agent").orEmpty())
            val query = exchange.requestURI.rawQuery.orEmpty()
            if (query.contains("apiKey=$draftKey")) {
                val body = """{"token":"jwt-draft-ok"}""".toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                exchange.sendResponseHeaders(401, -1)
            }
            exchange.close()
        }
        primary.start()
        try {
            val base = "http://127.0.0.1:${primary.address.port}"
            val resp = Http.executeRaw(
                method = "GET",
                url = "$base/jump",
                headers = mapOf("X-API-Key" to "secret-1", "Cookie" to "sid=1"),
                authPolicy = AuthHeaderPolicy.ExplicitOnly(setOf(base)),
            )
            assertEquals(200, resp.status)
            assertEquals(listOf("" to ""), targetHeaders, "真实跨源重定向不得透传 X-API-Key 或 Cookie")

            val okMsg = app.gamanga.desktop.ui.settings.probeSelfHostedSourceDraft(
                type = app.gamanga.desktop.model.SourceId.KAVITA,
                draft = app.gamanga.desktop.data.SourceEndpoint(
                    baseUrl = base,
                    apiKey = draftKey,
                    userAgent = "DraftProbeUA/1.0",
                ),
                probePath = "/api/Search/search?queryString=a",
            )
            assertTrue(okMsg.startsWith("连通"), "Kavita 旧版 401 换取草稿 JWT 后应连通，实际: $okMsg")
            assertEquals(listOf("DraftProbeUA/1.0"), authUserAgents, "换取 JWT 应透传草稿 UA")

            val invalidSelfHosted = app.gamanga.desktop.ui.settings.probeSelfHostedSourceDraft(
                type = app.gamanga.desktop.model.SourceId.KOMGA,
                draft = app.gamanga.desktop.data.SourceEndpoint(baseUrl = "ftp://bad.example"),
                probePath = "/api/v1/series?size=1",
            )
            assertTrue(invalidSelfHosted.startsWith("地址格式无效"), "自建源测连应先校验草稿 URL，实际: $invalidSelfHosted")
        } finally {
            primary.stop(0)
            target.stop(0)
        }
    }
}
