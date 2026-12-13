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
        Http.configureProxy(false, null, 0, "HTTP")
        Http.proxyPolicy = { true }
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
        Http.proxyPolicy = { true }
        assertTrue(Http.proxyPolicy(app.gamanga.desktop.model.SourceType.KOMIIC))
        Http.proxyPolicy = { it != app.gamanga.desktop.model.SourceType.GODA }
        assertTrue(Http.proxyPolicy(app.gamanga.desktop.model.SourceType.KOMIIC), "Komiic 跟全局")
        assertTrue(!Http.proxyPolicy(app.gamanga.desktop.model.SourceType.GODA), "G社 单独关")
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
        val direct = Http.resolveClient(app.gamanga.desktop.model.SourceType.LOCAL)
        val lanKomga = Http.resolveClient(
            app.gamanga.desktop.model.SourceType.KOMGA,
            "http://$lan192:25600/api/v1/books/1/pages/1",
        )
        val publicKomga = Http.resolveClient(
            app.gamanga.desktop.model.SourceType.KOMGA,
            "https://komga.example.com/api/v1/books/1/pages/1",
        )
        assertTrue(lanKomga === direct, "局域网 Komga 跟随全局时应自动直连")
        assertTrue(publicKomga !== direct, "公网域名 Komga 跟随全局时仍应走代理")
    }

    @Test
    fun `getImageBytes retries once on transient 502 and never retries 403 429 503 or timeout`() = kotlinx.coroutines.runBlocking {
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
            assertEquals(1, rateLimitHits.get(), "429 绝不应自动重试")
        } finally {
            server.stop(0)
        }
    }
}
