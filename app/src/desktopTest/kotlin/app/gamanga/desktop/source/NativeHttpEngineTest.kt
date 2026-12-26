package app.gamanga.desktop.source

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.plugin.InMemoryPluginKvStore
import app.gamanga.desktop.plugin.NativePluginBridge
import app.gamanga.desktop.plugin.PluginHostExecutor
import app.gamanga.desktop.plugin.PluginHttpResponse
import app.gamanga.desktop.plugin.PluginSandboxLimits
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

class NativeHttpEngineTest {

    private lateinit var server: HttpServer
    private lateinit var otherServer: HttpServer
    private lateinit var baseUrl: String
    private lateinit var otherBaseUrl: String
    private val leakedAuthCount = AtomicInteger(0)

    @Before
    fun setUp() {
        leakedAuthCount.set(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        otherServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        baseUrl = "http://127.0.0.1:${server.address.port}"
        otherBaseUrl = "http://127.0.0.1:${otherServer.address.port}"

        server.createContext("/echo") { ex ->
            val method = ex.requestMethod
            val bodyBytes = ex.requestBody.readBytes()
            val resp = "$method:${bodyBytes.toString(StandardCharsets.UTF_8)}".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }

        server.createContext("/gzip") { ex ->
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write("hello-native-gzip".toByteArray(StandardCharsets.UTF_8)) }
            val gz = bos.toByteArray()
            ex.responseHeaders.add("Content-Type", "text/plain")
            ex.responseHeaders.add("Content-Encoding", "gzip")
            ex.sendResponseHeaders(200, gz.size.toLong())
            ex.responseBody.use { it.write(gz) }
        }

        server.createContext("/redir-cross") { ex ->
            ex.responseHeaders.add("Location", "$otherBaseUrl/target")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }

        server.createContext("/bin") { ex ->
            val payload = byteArrayOf(0x10, 0x20, 0x30, 0x40)
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.responseHeaders.add("Set-Cookie", "sess=native123; Path=/")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }

        server.createContext("/cookie-check") { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val ua = ex.requestHeaders.getFirst("User-Agent").orEmpty()
            val resp = "$cookie|$ua".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }

        server.createContext("/waf") { ex ->
            val body = "blocked".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain")
            ex.sendResponseHeaders(403, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        val pngPayload = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5, 6, 7, 8)
        server.createContext("/page.png") { ex ->
            val range = ex.requestHeaders.getFirst("Range")
            if (range != null && range.startsWith("bytes=")) {
                val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                val slice = pngPayload.copyOfRange(start.coerceAtMost(pngPayload.size), pngPayload.size)
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.responseHeaders.add("Content-Range", "bytes $start-${pngPayload.lastIndex}/${pngPayload.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
            } else {
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.sendResponseHeaders(200, pngPayload.size.toLong())
                ex.responseBody.use { it.write(pngPayload) }
            }
        }

        server.createContext("/html-fake-img") { ex ->
            val body = "<html>challenge</html>".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        otherServer.createContext("/target") { ex ->
            val auth = ex.requestHeaders.getFirst("Authorization")
            val cookie = ex.requestHeaders.getFirst("Cookie")
            if (!auth.isNullOrBlank() || !cookie.isNullOrBlank()) {
                leakedAuthCount.incrementAndGet()
            }
            val resp = "landed".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }

        server.start()
        otherServer.start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        otherServer.stop(0)
    }

    @Test
    fun nativeHttpCoreIsAbiV2AndHandlesGzipPostAndRedirects() = runBlocking {
        assertTrue("expected native plugin HTTP ABI v2", NativePluginBridge.isNativeHttpAvailable())
        assertEquals(2, NativePluginBridge.abiVersion())

        val postResp = Http.executeRaw(
            method = "POST",
            url = "$baseUrl/echo",
            body = "ping",
            authPolicy = AuthHeaderPolicy.None,
        )
        assertEquals(200, postResp.status)
        assertEquals("POST:ping", postResp.body.toString(StandardCharsets.UTF_8))

        val gzResp = Http.executeRaw(
            method = "GET",
            url = "$baseUrl/gzip",
            authPolicy = AuthHeaderPolicy.None,
        )
        assertEquals(200, gzResp.status)
        assertEquals("hello-native-gzip", gzResp.body.toString(StandardCharsets.UTF_8))
        assertTrue(gzResp.firstHeader("Content-Encoding").isNullOrEmpty())

        val redirResp = Http.executeRaw(
            method = "GET",
            url = "$baseUrl/redir-cross",
            headers = mapOf("Authorization" to "Bearer secret", "Cookie" to "a=b"),
            authPolicy = AuthHeaderPolicy.ExplicitOnly(allowedOrigins = setOf(baseUrl)),
        )
        assertEquals(200, redirResp.status)
        assertEquals("landed", redirResp.body.toString(StandardCharsets.UTF_8))
        assertEquals("cross-origin redirect must strip sensitive auth headers", 0, leakedAuthCount.get())

        val blocked = NativePluginBridge.executeHttpRequest(
            method = "GET",
            url = "$baseUrl/echo",
            headers = emptyMap(),
            body = null,
            ssrfMode = NativePluginBridge.SsrfMode.STRICT,
            chromeEmulation = false,
            timeoutMs = 5_000L,
        )
        assertFalse(blocked.ok)
        assertEquals("ssrf", blocked.errorKind)

        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun nativeDownloadSupportsRangeResumeAndRejectsHtmlFakeImage() {
        val dir = Files.createTempDirectory("gamanga-native-dl-test")
        try {
            val target = dir.resolve("page.png")
            val part = dir.resolve(".page.png.part")
            val prefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            Files.write(part, prefix)

            val res = NativePluginBridge.downloadToFile(
                url = "$baseUrl/page.png",
                headers = emptyMap(),
                targetPath = target.toString(),
                partPath = part.toString(),
                ssrfMode = NativePluginBridge.SsrfMode.ALLOW_LOOPBACK,
                chromeEmulation = false,
                resume = true,
                verifyImageMagic = true,
                timeoutMs = 5_000L,
            )
            assertTrue("expected Range resume success: ${res.error}", res.ok)
            assertEquals(206, res.status)
            assertEquals(8L, res.resumedFrom)
            val expected = prefix + byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            assertArrayEquals(expected, Files.readAllBytes(target))

            val badTarget = dir.resolve("bad.png")
            val bad = NativePluginBridge.downloadToFile(
                url = "$baseUrl/html-fake-img",
                headers = emptyMap(),
                targetPath = badTarget.toString(),
                ssrfMode = NativePluginBridge.SsrfMode.ALLOW_LOOPBACK,
                chromeEmulation = false,
                resume = false,
                verifyImageMagic = true,
                keepPartOnError = false,
                timeoutMs = 5_000L,
            )
            assertFalse(bad.ok)
            assertEquals("non_image_html", bad.errorKind)
            assertFalse(Files.exists(badTarget))
            assertEquals(0L, NativePluginBridge.liveAllocs())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun pluginHostExecutorRunsNativeConcurrencyAndEscalates403() = runBlocking {
        val escalatedCalls = AtomicInteger(0)
        val handle = NativePluginBridge.createHandle()
        val sourceId = SourceId.plugin("native_http_test")
        try {
            val script = """
                class TestNativeNet extends ComicSource {
                    name = "TestNativeNet";
                    key = "native_http_test";
                    version = "1.0.0";
                    minAppVersion = "1.0.0";
                    url = "$baseUrl/plugin.js";
                    search = {
                        load: async (kw, opts, page) => {
                            if (kw === "waf") {
                                const r = await Network.get("$baseUrl/waf", {});
                                return { comics: [{ id: String(r.status), title: r.body }], maxPage: 1 };
                            }
                            const [bin, check] = await Promise.all([
                                Network.fetchBytes("GET", "$baseUrl/bin", {}, null),
                                Network.get("$baseUrl/echo", {})
                            ]);
                            const after = await Network.get("$baseUrl/cookie-check", {});
                            const view = new Uint8Array(bin.body);
                            return {
                                comics: [{ id: view.length + ":" + view[3], title: after.body }],
                                maxPage: 1
                            };
                        }
                    };
                }
            """.trimIndent()
            handle.loadScript(script, "native_http_test.js")

            val executor = PluginHostExecutor(
                sourceId = sourceId,
                handle = handle,
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
                kvStore = InMemoryPluginKvStore(),
                httpExecutor = { req ->
                    escalatedCalls.incrementAndGet()
                    PluginHttpResponse(status = 403, body = "escalated", headers = emptyMap(), url = req.url)
                },
                useDefaultHttpExecutor = true,
            )

            val res = executor.invoke(
                "search",
                buildJsonObject {
                    put("keyword", "ok")
                    put("page", 1)
                },
            ).jsonObject
            assertEquals("fast path must not hit Kotlin httpExecutor", 0, escalatedCalls.get())
            val first = res["comics"]!!.jsonArray[0].jsonObject
            assertEquals("4:64", first["id"]!!.jsonPrimitive.content)
            val title = first["title"]!!.jsonPrimitive.content
            assertTrue("expected cookie merged in-call: $title", title.contains("sess=native123"))
            assertTrue("expected default UA propagated: $title", title.contains("Mozilla/5.0"))

            val wafRes = executor.invoke(
                "search",
                buildJsonObject {
                    put("keyword", "waf")
                    put("page", 1)
                },
            ).jsonObject
            assertEquals("403 must escalate to Kotlin httpExecutor", 1, escalatedCalls.get())
            assertEquals("escalated", wafRes["comics"]!!.jsonArray[0].jsonObject["title"]!!.jsonPrimitive.content)
        } finally {
            handle.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }
}
