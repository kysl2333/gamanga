package app.gamanga.desktop.plugin

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.SourceRegistry
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginRuntimeTest {

    @Test
    fun sandboxBlocksSsrfAndNonHttpSchemes() {
        val linkLocalMetadataHost = listOf(169, 254, 169, 254).joinToString(".")
        val rfc1918HostB = listOf(172, 16, 0, 5).joinToString(".")
        val blockedUrls = listOf(
            "file:///C:/Windows/win.ini",
            "ftp://example.com/a.zip",
            "javascript:alert(1)",
            "http://user:pass@example.com/a",
            "http://localhost:8080/api",
            "http://foo.localhost/api",
            "http://printer.local/status",
            "http://metadata.internal/token",
            "http://127.0.0.1:8080/admin",
            "http://$linkLocalMetadataHost/latest/meta-data/",
            "http://10.0.0.1/internal",
            "http://$rfc1918HostB/internal",
            "http://192.168.1.1/router",
            "http://100.64.0.1/cgnat",
            "http://[::1]:8080/",
            "http://[fc00::1]/",
        )
        for (url in blockedUrls) {
            assertFailsWith<SecurityException>("Expected SSRF/scheme block for $url") {
                PluginSandboxPolicy.validateOutboundHttpUrl(url, allowLoopbackForTest = false)
            }
        }

        val publicIp = InetAddress.getByAddress("example.com", byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        val okUrl = PluginSandboxPolicy.validateOutboundHttpUrl(
            rawUrl = "https://example.com/comics",
            allowLoopbackForTest = false,
            dnsResolver = { arrayOf(publicIp) },
        )
        assertEquals("https://example.com/comics", okUrl)

        // 重定向到环回地址必须被阻断。
        assertFailsWith<SecurityException> {
            PluginSandboxPolicy.resolveAndValidateRedirect(
                currentUrl = "https://example.com/start",
                locationHeader = "http://127.0.0.1:9000/secret",
                allowLoopbackForTest = false,
            )
        }

        // 测试模式显式放行 loopback。
        val localOk = PluginSandboxPolicy.validateOutboundHttpUrl(
            rawUrl = "http://127.0.0.1:18080/ping",
            allowLoopbackForTest = true,
        )
        assertEquals("http://127.0.0.1:18080/ping", localOk)
    }

    @Test
    fun sanitizeMediaUrlEnforcesRemoteHttpOnly() {
        assertEquals(
            "https://img.example.com/page/01.jpg",
            PluginSandboxPolicy.sanitizeMediaUrl("https://img.example.com/page/01.jpg"),
        )
        assertNull(PluginSandboxPolicy.sanitizeMediaUrl("file:///C:/secret.png"))
        assertNull(PluginSandboxPolicy.sanitizeMediaUrl("local-archive://entry/01.png"))
        assertNull(PluginSandboxPolicy.sanitizeMediaUrl("webdav://host/01.png"))
        assertNull(PluginSandboxPolicy.sanitizeMediaUrl("javascript:alert(1)"))
        assertNull(PluginSandboxPolicy.sanitizeMediaUrl("   "))
    }

    @Test
    fun nativeFfmFullVeneraRoundtripAndZeroAllocLeak() = runBlocking {
        assertTrue(
            NativePluginBridge.isAvailable(),
            "gamanga_plugin_core.dll should be built and available (err=${NativePluginBridge.lastLoadError()})",
        )
        assertEquals(2, NativePluginBridge.abiVersion())

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/search") { ex ->
            val html = """
                <html><body>
                  <div class="card" data-id="c101">
                    <a class="title">Rust Comic</a>
                    <img src="https://cdn.example.com/c101.jpg" />
                  </div>
                  <div class="card" data-id="c102">
                    <a class="title">Unsafe Cover</a>
                    <img src="file:///C:/Windows/win.ini" />
                  </div>
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/comic/c101") { ex ->
            val body = """
                {
                  "title": "Rust Comic",
                  "cover": "https://cdn.example.com/c101.jpg",
                  "author": "Alice",
                  "description": "Native QuickJS test",
                  "tags": ["Action", "Sci-Fi"],
                  "chapters": { "ep1": "Chapter 1", "ep2": "Chapter 2" }
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/ep/c101/ep1") { ex ->
            val body = """
                {
                  "images": [
                    "https://img.example.com/c101/1.jpg",
                    "file:///C:/secret.jpg",
                    "https://img.example.com/c101/2.jpg"
                  ]
                }
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val script = """
            class MockVeneraSource extends ComicSource {
              name = "Mock Venera";
              key = "mock_venera";
              version = "1.2.3";
              url = "$baseUrl";
              capabilities = {
                strictGuard: true,
                coverRefererRequired: true,
                matchDomainHints: ["cdn.example.com"]
              };

              async init() {
                await this.saveData("boot", "ok");
              }

              search = {
                load: async (keyword, options, page) => {
                  const boot = await this.loadData("boot");
                  const sig = Convert.hexEncode(Convert.md5(keyword + ":" + boot));
                  const res = await Network.get("$baseUrl/search?q=" + encodeURIComponent(keyword) + "&p=" + page + "&s=" + sig);
                  const doc = new HtmlDocument(res.body);
                  const comics = doc.querySelectorAll(".card").map(el => new Comic({
                    id: el.attr("data-id"),
                    title: el.querySelector(".title").text.trim(),
                    cover: el.querySelector("img").attr("src")
                  }));
                  doc.dispose();
                  return { comics, maxPage: 1 };
                }
              };

              comic = {
                loadInfo: async (id) => {
                  const res = await Network.get("$baseUrl/comic/" + id);
                  return new ComicDetails(JSON.parse(res.body));
                },
                loadEp: async (comicId, epId) => {
                  const res = await Network.get("$baseUrl/ep/" + comicId + "/" + epId);
                  return JSON.parse(res.body);
                },
                onImageLoad: (url, comicId, epId) => {
                  return new ImageLoadingConfig({
                    headers: { "Referer": "$baseUrl/", "X-Comic": comicId }
                  });
                }
              };
            }
            new MockVeneraSource();
        """.trimIndent()

        val kv = InMemoryPluginKvStore()
        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(
                scriptSource = script,
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
                kvStore = kv,
            )
            assertEquals(SourceId.plugin("mock_venera"), adapter.id)
            assertEquals("Mock Venera", adapter.displayName)
            assertTrue(adapter.capabilities.guardEnabled)
            assertTrue(adapter.capabilities.coverRefererRequired)

            SourceRegistry.registerDynamic(adapter)
            assertNotNull(SourceRegistry.adapterOf(adapter.id))

            val results = adapter.search("hello", page = 0)
            assertEquals(2, results.size)
            assertEquals("c101", results[0].sourceId)
            assertEquals("Rust Comic", results[0].title)
            assertEquals("https://cdn.example.com/c101.jpg", results[0].coverUrl)
            // file:// 封面必须被强制清洗为 null。
            assertNull(results[1].coverUrl)

            val details = adapter.loadDetails("c101")
            assertEquals("Rust Comic", details.manga?.title)
            assertEquals("Alice", details.manga?.author)
            assertEquals(2, details.chapters.size)
            assertEquals("Chapter 1", details.chapters[0].name)

            val pages = adapter.pages(details.chapters[0].id)
            // 3 张图中 1 张 file:// 已被剥离，仅剩 2 张合法 HTTP 图。
            assertEquals(2, pages.size)
            assertEquals("https://img.example.com/c101/1.jpg", pages[0].url)
            assertEquals(MediaAccess.REMOTE_HTTP_ONLY, pages[0].mediaAccess)
            assertEquals("$baseUrl/", pages[0].referer)
            assertEquals("c101", pages[0].headers["X-Comic"])
        } finally {
            adapter?.let {
                SourceRegistry.unregisterDynamic(it.id)
                it.close()
            }
            server.stop(0)
        }

        assertEquals(0L, NativePluginBridge.liveAllocs(), "Native FFI allocations must return to zero")
    }

    @Test
    fun nativeFfmRearrangeRgbaDescramblingAndZeroLeak() {
        assertTrue(NativePluginBridge.isAvailable())
        // 2x2 RGBA：顶行红/绿，底行蓝/白 -> 上下行互换
        val input = byteArrayOf(
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
            0, 0, 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
        )
        val spec = """{"out_width":2,"out_height":2,"ops":[{"sx":0,"sy":1,"sw":2,"sh":1,"dx":0,"dy":0},{"sx":0,"sy":0,"sw":2,"sh":1,"dx":0,"dy":1}]}"""
        val out = NativePluginBridge.rearrangeRgba(input, 2, 2, spec)
        val expected = byteArrayOf(
            0, 0, 255.toByte(), 255.toByte(),
            255.toByte(), 255.toByte(), 255.toByte(), 255.toByte(),
            255.toByte(), 0, 0, 255.toByte(),
            0, 255.toByte(), 0, 255.toByte(),
        )
        assertContentEquals(expected, out)
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun nativeFfmInfiniteLoopAbortsWithinTimeout() = runBlocking {
        assertTrue(NativePluginBridge.isAvailable())
        val evilScript = """
            class EvilSource extends ComicSource {
              name = "Evil";
              key = "evil_loop";
              search = {
                load: async () => {
                  while (true) {}
                }
              };
            }
            new EvilSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = evilScript,
            limits = PluginSandboxLimits(defaultCallTimeoutMs = 250L),
        )
        try {
            val started = System.currentTimeMillis()
            assertFailsWith<PluginExecutionException> {
                adapter.search("boom")
            }
            val elapsed = System.currentTimeMillis() - started
            assertTrue(elapsed < 5_000L, "Infinite loop should abort promptly, took ${elapsed}ms")
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun nativeFfmEnforcesMaxPendingEffectsLimit() = runBlocking {
        assertTrue(NativePluginBridge.isAvailable())
        val floodScript = """
            class FloodSource extends ComicSource {
              name = "Flood";
              key = "flood_effects";
              search = {
                load: async () => {
                  const ps = [];
                  for (let i = 0; i < 80; i++) {
                    ps.push(Network.get("https://example.com/" + i));
                  }
                  await Promise.all(ps);
                  return { comics: [], maxPage: 1 };
                }
              };
            }
            new FloodSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = floodScript,
            limits = PluginSandboxLimits(defaultCallTimeoutMs = 3_000L),
        )
        try {
            assertFailsWith<PluginExecutionException> {
                adapter.search("flood")
            }
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun pluginSupportsFetchBytesRelativeMediaUrlsAndThumbnailUrlOverride() = runBlocking {
        assertTrue(NativePluginBridge.isAvailable())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        val baseUrl = "http://127.0.0.1:$port"
        // Non-UTF-8 binary payload: 0xFF 0xFE 0x01 0x02 (big-endian u32 = 4294836482)
        val binaryPayload = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x01, 0x02)
        val receivedPostBytes = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
        server.createContext("/index.bin") { ex ->
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, binaryPayload.size.toLong())
            ex.responseBody.use { it.write(binaryPayload) }
        }
        server.createContext("/upload.bin") { ex ->
            val reqBytes = ex.requestBody.use { it.readBytes() }
            receivedPostBytes.set(reqBytes)
            ex.sendResponseHeaders(200, 2)
            ex.responseBody.use { it.write("ok".toByteArray()) }
        }
        server.start()

        val script = """
            class CompatPluginSource extends ComicSource {
              name = "Compat Plugin";
              key = "compat_plugin";
              version = "1.0.0";
              url = "$baseUrl";

              search = {
                load: async (keyword, options, page) => {
                  const res = await Network.fetchBytes("GET", "$baseUrl/index.bin", {});
                  const view = new DataView(res.body);
                  const magic = view.getUint32(0, false);
                  await Network.post("$baseUrl/upload.bin", {}, new Uint8Array([0x00, 0xFF, 0x10, 0x20]));
                  const doc = new HtmlDocument('<div id="a:b.c"><span class="w-1/2">hello</span></div>');
                  const byId = doc.getElementById("a:b.c");
                  const byCls = doc.getElementsByClassName("w-1/2");
                  const nodeText = byId && byId.nodes.length > 0 ? byId.nodes[0].text : "";
                  doc.dispose();
                  return {
                    comics: [
                      new Comic({
                        id: String(magic) + ":" + (byCls.length) + ":" + nodeText,
                        title: "Binary OK",
                        cover: "/covers/c1.jpg"
                      }),
                      new Comic({
                        id: "bad",
                        title: "Blocked Local",
                        cover: "file:///etc/passwd"
                      })
                    ],
                    maxPage: 1
                  };
                }
              };

              comic = {
                loadInfo: async (id) => new ComicDetails({
                  id,
                  title: "Binary OK",
                  cover: "//cdn.example.com/my cover.jpg",
                  chapters: { "ep1": "Ch 1" }
                }),
                loadEp: async (comicId, epId) => ({
                  images: ["//img.example.com/p1.jpg", "/pages/p2.jpg", "file:///secret.png"]
                }),
                onThumbnailLoad: (url) => new ImageLoadingConfig({
                  url: "/cdn-proxy/thumb.jpg",
                  headers: { "Referer": "$baseUrl/" }
                })
              };
            }
            new CompatPluginSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(
                scriptSource = script,
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
            )
            val list = adapter.search("test")
            assertEquals(2, list.size)
            assertEquals("4294836482:1:hello", list[0].sourceId)
            assertEquals("$baseUrl/covers/c1.jpg", list[0].coverUrl)
            assertNull(list[1].coverUrl)
            assertEquals(
                listOf(0x00.toByte(), 0xFF.toByte(), 0x10.toByte(), 0x20.toByte()),
                receivedPostBytes.get()?.toList(),
            )

            val details = adapter.loadDetails("4294836482")
            assertEquals("http://cdn.example.com/my%20cover.jpg", details.manga?.coverUrl)

            val pages = adapter.pages(details.chapters[0].id)
            assertEquals(2, pages.size)
            assertEquals("http://img.example.com/p1.jpg", pages[0].url)
            assertEquals("$baseUrl/pages/p2.jpg", pages[1].url)

            val thumbCfg = adapter.thumbnailConfig("$baseUrl/covers/c1.jpg")
            assertEquals("$baseUrl/cdn-proxy/thumb.jpg", thumbCfg.url)
            assertEquals("$baseUrl/", thumbCfg.headers["Referer"])
        } finally {
            adapter?.close()
            server.stop(0)
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `venera script update url is separated from siteUrl and detail web url`() = runBlocking {
        val script = """
            class ScriptUrlSource extends ComicSource {
              name = "Script URL Demo";
              key = "script_url_demo";
              version = "1.0.0";
              url = "https://cdn.jsdelivr.net/gh/example/repo@main/demo.js";
              comic = {
                link: { domains: ["manga.example.org"] },
                loadInfo: async (id) => new ComicDetails({
                  id,
                  title: "Demo Title",
                  cover: "/covers/1.jpg",
                  url: "https://manga.example.org/title/" + id,
                  chapters: { "ep1": "Ch 1" }
                })
              };
            }
            new ScriptUrlSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(scriptSource = script)
            assertEquals("https://cdn.jsdelivr.net/gh/example/repo@main/demo.js", adapter.manifest.url)
            assertEquals("https://manga.example.org", adapter.manifest.siteUrl)
            assertEquals("https://manga.example.org", adapter.effectiveBaseUrl())
            assertEquals("https://manga.example.org", adapter.mangaWebUrl(""))
            assertTrue("manga.example.org" in adapter.capabilities.matchDomainHints)
            assertTrue("cdn.jsdelivr.net" !in adapter.capabilities.matchDomainHints)

            val details = adapter.loadDetails("abc-123")
            assertEquals("https://manga.example.org/covers/1.jpg", details.manga?.coverUrl)
            assertEquals("https://manga.example.org/title/abc-123", adapter.mangaWebUrl("abc-123"))
        } finally {
            adapter?.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `default maxEffectsPerCall accommodates fan-out venera plugins above 32 effects`() = runBlocking {
        assertTrue(PluginSandboxLimits().maxEffectsPerCall >= 128)
        var calls = 0
        val script = """
            class FanoutSource extends ComicSource {
              name = "Fanout";
              key = "fanout_demo";
              version = "1.0.0";
              url = "https://cdn.jsdelivr.net/gh/example/fanout.js";
              search = {
                load: async () => {
                  for (let i = 0; i < 40; i++) {
                    await Network.get("https://example.org/item/" + i, {});
                  }
                  return { comics: [new Comic({ id: "1", title: "OK" })], maxPage: 1 };
                }
              };
            }
            new FanoutSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(
                scriptSource = script,
                httpExecutor = { req ->
                    calls++
                    PluginHttpResponse(status = 200, body = "{}", headers = emptyMap(), url = req.url)
                },
            )
            val results = adapter.search("test")
            assertEquals(1, results.size)
            assertEquals(40, calls)
        } finally {
            adapter?.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `http and plugin accept-encoding normalization drops unsupported br and zstd and rejects html image payloads`() {
        val pluginHeaders = PluginHostExecutor.normalizePluginAcceptEncoding(
            mapOf("Accept-Encoding" to "gzip, deflate, br, zstd", "Referer" to "https://example.org/"),
        )
        assertEquals("gzip, deflate", pluginHeaders["Accept-Encoding"])
        assertEquals("https://example.org/", pluginHeaders["Referer"])

        val imageHeaders = app.gamanga.desktop.source.Http.sanitizeAcceptEncoding(
            mapOf("Accept-Encoding" to "gzip, deflate, br, zstd", "User-Agent" to "UA"),
            stripAll = true,
        )
        assertTrue(!imageHeaders.containsKey("Accept-Encoding"))
        assertEquals("UA", imageHeaders["User-Agent"])

        val nonImageHeaders = app.gamanga.desktop.source.Http.sanitizeAcceptEncoding(
            mapOf("Accept-Encoding" to "br, zstd"),
            stripAll = false,
            allowModernEncodings = false,
        )
        assertTrue(!nonImageHeaders.containsKey("Accept-Encoding"))

        val gzipOut = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gzipOut).use { it.write("hello-comic".toByteArray()) }
        assertEquals(
            "hello-comic",
            app.gamanga.desktop.source.Http.decompressBodyIfNeeded(gzipOut.toByteArray(), "gzip").decodeToString(),
        )
        assertEquals(false, app.gamanga.desktop.source.Http.looksLikeImageMagic("<!doctype html><html>".toByteArray()))
        assertEquals(true, app.gamanga.desktop.source.Http.looksLikeImageMagic(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
    }

    @Test
    fun `single-chapter null chapters passes null epId to loadEp and onImageLoad and supports grouped array chapters`() = runBlocking {
        val script = """
            class ChapterFormatsSource extends ComicSource {
              name = "ChapterFormats";
              key = "chapter_formats_demo";
              version = "1.0.0";
              url = "https://example.org/plugin.js";
              comic = {
                loadInfo: async (id) => {
                  if (id === "single") {
                    return {
                      id: "single",
                      title: "Single Doujin",
                      cover: "https://example.org/c1.jpg",
                      chapters: null
                    };
                  }
                  if (id === "empty") {
                    return {
                      id: "empty",
                      title: "Empty Chapters",
                      cover: "https://example.org/c0.jpg",
                      chapters: {}
                    };
                  }
                  return {
                    id: "grouped",
                    title: "Grouped Manga",
                    cover: "https://example.org/c2.jpg",
                    chapters: [
                      {
                        title: "  ",
                        name: "EN",
                        chapters: [
                          { id: "e1", name: "", title: "Ch 1" },
                          { id: "e2", title: "Ch 2" }
                        ]
                      },
                      {
                        title: "单行本",
                        chapters: [
                          { id: "v1", title: "Vol 1" }
                        ]
                      }
                    ]
                  };
                },
                loadEp: async (comicId, epId) => {
                  if (comicId === "single") {
                    if (epId !== null) throw new Error("Expected null epId, got: " + String(epId));
                    return { images: ["https://cdn.example.org/p1.jpg"] };
                  }
                  return { images: ["https://cdn.example.org/" + epId + ".jpg"] };
                },
                onImageLoad: (url, comicId, epId) => ({
                  headers: { "X-Ep-Null": epId === null ? "yes" : String(epId) }
                })
              };
            }
            new ChapterFormatsSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(scriptSource = script)
            val singleDetails = adapter.loadDetails("single")
            assertEquals(1, singleDetails.chapters.size)
            assertEquals("全一话", singleDetails.chapters[0].name)
            assertTrue(singleDetails.chaptersComplete)

            val singlePages = adapter.pages(singleDetails.chapters[0].id)
            assertEquals(1, singlePages.size)
            assertEquals("yes", singlePages[0].headers["X-Ep-Null"])

            val emptyDetails = adapter.loadDetails("empty")
            assertEquals(0, emptyDetails.chapters.size)

            val groupedDetails = adapter.loadDetails("grouped")
            assertEquals(3, groupedDetails.chapters.size)
            assertEquals("Ch 1", groupedDetails.chapters[0].name)
            assertEquals("EN", groupedDetails.chapters[0].group)
            assertEquals("Ch 2", groupedDetails.chapters[1].name)
            assertEquals("EN", groupedDetails.chapters[1].group)
            assertEquals("Vol 1", groupedDetails.chapters[2].name)
            assertEquals(null, groupedDetails.chapters[2].group)
        } finally {
            adapter?.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `cached cross-call promises resolve without deadlock and fetch preserves raw binary bytes`() = runBlocking {
        val rawBytes = byteArrayOf(0x00, 0x01, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(), 0x7F, 0xAB.toByte(), 0xCD.toByte())
        val rawBase64 = java.util.Base64.getEncoder().encodeToString(rawBytes)
        val script = """
            class CachedPromiseSource extends ComicSource {
              name = "CachedPromise";
              key = "cached_promise_demo";
              version = "1.0.0";
              url = "https://example.org/plugin.js";
              constructor() {
                super();
                // Load-time promise (call_id == 0) awaited later by search()
                this._bootPromise = fetch("https://example.org/boot.bin").then(r => r.arrayBuffer());
              }
              init() {
                // Background unawaited promise started in init(), awaited later in loadInfo()
                this._bgPromise = Network.get("https://example.org/meta.json", {}).then(r => JSON.parse(r.body));
              }
              search = {
                load: async () => {
                  const buf = await this._bootPromise;
                  const u8 = new Uint8Array(buf);
                  const hex = Array.from(u8).map(b => b.toString(16).padStart(2, "0")).join("");
                  return { comics: [new Comic({ id: "1", title: hex })], maxPage: 1 };
                }
              };
              comic = {
                loadInfo: async (id) => {
                  const meta = await this._bgPromise;
                  return { id, title: meta.label, cover: "https://example.org/c.jpg", chapters: { "1": "Ch 1" } };
                }
              };
            }
            new CachedPromiseSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(
                scriptSource = script,
                httpExecutor = { req ->
                    when {
                        req.url.endsWith("boot.bin") -> PluginHttpResponse(
                            status = 200,
                            body = "",
                            bodyBase64 = rawBase64,
                            headers = mapOf("content-type" to "application/octet-stream"),
                            url = req.url,
                        )
                        else -> PluginHttpResponse(
                            status = 200,
                            body = """{"label":"BgResolved"}""",
                            headers = mapOf("content-type" to "application/json"),
                            url = req.url,
                        )
                    }
                },
            )
            val searchRes = adapter.search("q")
            assertEquals(1, searchRes.size)
            assertEquals("0001fffe807fabcd", searchRes[0].title)

            val details = adapter.loadDetails("1")
            assertEquals("BgResolved", details.manga?.title)
        } finally {
            adapter?.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `plain http 403 on idempotent GET falls back to browser session when runtime is available`() = runBlocking {
        var browserCalls = 0
        val stubBackend = object : PluginBrowserBackend {
            override fun isRuntimeAvailable(): Boolean = true
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> = emptyMap()
            override suspend fun fetchThroughBrowser(
                request: PluginHttpRequest,
                challengeUrl: String,
                expectHost: String,
                timeoutMs: Long,
                allowLoopbackForTest: Boolean,
            ): PluginBrowserHttpResult? {
                browserCalls++
                return PluginBrowserHttpResult(
                    status = 200,
                    body = """{"title":"Bypassed403"}""",
                    url = "https://example.com/comic/1",
                    headers = mapOf("content-type" to "application/json"),
                    cookies = mapOf("cf_clearance" to "ok"),
                )
            }
        }
        val script = """
            class Plain403Source extends ComicSource {
              name = "Plain403";
              key = "plain_403_demo";
              version = "1.0.0";
              url = "https://example.net/plugin.js";
              search = {
                load: async () => {
                  const resp = await Network.get("https://example.net/search", {});
                  const data = JSON.parse(resp.body);
                  return { comics: [new Comic({ id: "1", title: data.title })], maxPage: 1 };
                }
              };
            }
            new Plain403Source();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(
                scriptSource = script,
                httpExecutor = { req ->
                    PluginHttpResponse(status = 403, body = "Forbidden", headers = emptyMap(), url = req.url)
                },
                browserBackend = stubBackend,
            )
            val results = adapter.search("test")
            assertEquals(1, results.size)
            assertEquals("Bypassed403", results[0].title)
            assertEquals(1, browserCalls)
            assertTrue(
                PluginHostExecutor.isStructuredJsonApiError(
                    mapOf("Content-Type" to "application/json; charset=utf-8"),
                    """{"error":"forbidden"}""",
                ),
            )
            assertTrue(
                !PluginHostExecutor.isStructuredJsonApiError(
                    mapOf("Content-Type" to "text/html"),
                    "<html>403 Forbidden</html>",
                ),
            )
        } finally {
            adapter?.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `onImageLoad modifyImage script and onResponse decrypt descramble and rotate pixels end to end`() = runBlocking {
        // Build a 4x4 RGBA test PNG where top half (y=0..1) is blue (0,0,255,255) and bottom half (y=2..3) is red (255,0,0,255)
        fun makeTestPng(w: Int, h: Int, pixelAt: (Int, Int) -> ByteArray): ByteArray {
            val rgba = ByteArray(w * h * 4)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val px = pixelAt(x, y)
                    System.arraycopy(px, 0, rgba, (y * w + x) * 4, 4)
                }
            }
            val info = org.jetbrains.skia.ImageInfo(
                w,
                h,
                org.jetbrains.skia.ColorType.RGBA_8888,
                org.jetbrains.skia.ColorAlphaType.UNPREMUL,
            )
            return org.jetbrains.skia.Image.makeRaster(info, rgba, w * 4).use { img ->
                img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.use { it.bytes }
            }
        }

        fun readRgbaPixel(pngBytes: ByteArray, x: Int, y: Int): Triple<Int, Int, Int> {
            return org.jetbrains.skia.Image.makeFromEncoded(pngBytes).use { img ->
                val info = org.jetbrains.skia.ImageInfo(
                    img.width,
                    img.height,
                    org.jetbrains.skia.ColorType.RGBA_8888,
                    org.jetbrains.skia.ColorAlphaType.UNPREMUL,
                )
                org.jetbrains.skia.Bitmap().use { bmp ->
                    bmp.allocPixels(info)
                    img.readPixels(bmp)
                    val raw = bmp.readPixels(info, img.width * 4, 0, 0)!!
                    val off = (y * img.width + x) * 4
                    Triple(raw[off].toInt() and 0xFF, raw[off + 1].toInt() and 0xFF, raw[off + 2].toInt() and 0xFF)
                }
            }
        }

        val stripPng = makeTestPng(4, 4) { _, y ->
            if (y < 2) byteArrayOf(0, 0, 255.toByte(), 255.toByte()) else byteArrayOf(255.toByte(), 0, 0, 255.toByte())
        }
        val xorEncryptedStrip = ByteArray(stripPng.size) { i -> (stripPng[i].toInt() xor 0x5A).toByte() }
        // 2x4 image: (x, y) encoded in (R=x*50, G=y*50, B=10)
        val rectPng = makeTestPng(2, 4) { x, y ->
            byteArrayOf((x * 50).toByte(), (y * 50).toByte(), 10, 255.toByte())
        }

        val script = """
            class DescrambleSource extends ComicSource {
              name = "Descramble";
              key = "descramble_demo";
              version = "1.0.0";
              url = "https://example.org/plugin.js";
              comic = {
                loadInfo: async () => new ComicDetails({ title: "D", cover: "https://example.org/c.png", chapters: { "ep1": "Ch1" } }),
                loadEp: async () => ({
                  images: [
                    "https://example.org/img/xor_strip.png",
                    "https://example.org/img/rotate90.png"
                  ]
                }),
                onImageLoad: (url, comicId, epId) => {
                  if (url.endsWith("xor_strip.png")) {
                    return {
                      onResponse: (data) => {
                        const u8 = new Uint8Array(data);
                        const out = new Uint8Array(u8.length);
                        for (let i = 0; i < u8.length; i++) out[i] = u8[i] ^ 0x5A;
                        return out.buffer;
                      },
                      modifyImage: `
                        function modifyImage(image) {
                          let w = image.width;
                          let h = image.height;
                          let half = Math.floor(h / 2);
                          let result = Image.empty(w, h);
                          result.fillImageRangeAt(0, 0, image, 0, half, w, half);
                          result.fillImageRangeAt(0, half, image, 0, 0, w, half);
                          return result;
                        }
                      `
                    };
                  }
                  return {
                    modifyImage: `
                      function modifyImage(image) {
                        return image.copyAndRotate90();
                      }
                    `
                  };
                }
              };
            }
            new DescrambleSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(scriptSource = script)
            val pages = adapter.pages(JsPluginSourceAdapter.encodeChapterId("c1", "ep1"))
            assertEquals(2, pages.size)
            assertTrue(app.gamanga.desktop.source.ImageByteTransforms.has(pages[0].url))
            assertTrue(app.gamanga.desktop.source.ImageByteTransforms.has(pages[1].url))

            // 1) XOR decrypt + top/bottom strip swap -> top is now red (255,0,0), bottom is blue (0,0,255)
            val out0 = app.gamanga.desktop.source.ImageByteTransforms.applyIfRegistered(
                pages[0].url,
                adapter.id,
                xorEncryptedStrip,
            )
            assertEquals(Triple(255, 0, 0), readRgbaPixel(out0, 0, 0))
            assertEquals(Triple(0, 0, 255), readRgbaPixel(out0, 0, 3))

            // 2) 2x4 rotated 90 deg CW -> 4x2, top-left (0,0) comes from (x=0, y=3) -> (0, 150, 10)
            val out1 = app.gamanga.desktop.source.ImageByteTransforms.applyIfRegistered(
                pages[1].url,
                adapter.id,
                rectPng,
            )
            org.jetbrains.skia.Image.makeFromEncoded(out1).use { img ->
                assertEquals(4, img.width)
                assertEquals(2, img.height)
            }
            assertEquals(Triple(0, 150, 10), readRgbaPixel(out1, 0, 0))
            assertEquals(Triple(50, 0, 10), readRgbaPixel(out1, 3, 1))

            // 3) preferRawRgba=true bypasses PNG re-encoding and matches PNG output pixel-for-pixel on strip swap and 90° rotation
            fun decodeAllRgba(bytes: ByteArray): Pair<Pair<Int, Int>, ByteArray> =
                app.gamanga.desktop.ui.ImageCache.decodeSkiaImage(bytes).use { img ->
                    org.jetbrains.skia.Bitmap().use { bmp ->
                        val info = org.jetbrains.skia.ImageInfo(
                            img.width,
                            img.height,
                            org.jetbrains.skia.ColorType.RGBA_8888,
                            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
                        )
                        bmp.allocPixels(info)
                        img.readPixels(bmp)
                        (img.width to img.height) to bmp.readPixels(info, img.width * 4, 0, 0)!!
                    }
                }

            val grgb0 = app.gamanga.desktop.source.ImageByteTransforms.applyIfRegistered(
                pages[0].url,
                adapter.id,
                xorEncryptedStrip,
                preferRawRgba = true,
            )
            assertEquals("GRGB", String(grgb0, 0, 4, Charsets.US_ASCII))
            assertEquals(16 + 4 * 4 * 4, grgb0.size)
            val (dimPng0, pxPng0) = decodeAllRgba(out0)
            val (dimGrgb0, pxGrgb0) = decodeAllRgba(grgb0)
            assertEquals(dimPng0, dimGrgb0)
            assertTrue(pxPng0.contentEquals(pxGrgb0), "条带解扰 GRGB 与 PNG 路径必须逐像素一致")

            val grgb1 = app.gamanga.desktop.source.ImageByteTransforms.applyIfRegistered(
                pages[1].url,
                adapter.id,
                rectPng,
                preferRawRgba = true,
            )
            assertEquals("GRGB", String(grgb1, 0, 4, Charsets.US_ASCII))
            assertEquals(16 + 4 * 2 * 4, grgb1.size)
            val (dimPng1, pxPng1) = decodeAllRgba(out1)
            val (dimGrgb1, pxGrgb1) = decodeAllRgba(grgb1)
            assertEquals(dimPng1, dimGrgb1)
            assertTrue(pxPng1.contentEquals(pxGrgb1), "90° 旋转 GRGB 与 PNG 路径必须逐像素一致")
        } finally {
            adapter?.close()
        }
        // Adapter close must unregister all transforms owned by this plugin
        assertTrue(!app.gamanga.desktop.source.ImageByteTransforms.has("https://example.org/img/xor_strip.png"))
        assertTrue(!app.gamanga.desktop.source.ImageByteTransforms.has("https://example.org/img/rotate90.png"))
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `search optionList and loadNext cursor pagination and empty external chapter notices work generically`() = runBlocking {
        val script = """
            class FilterAndCursorSource extends ComicSource {
              name = "FilterCursor";
              key = "filter_cursor_demo";
              version = "1.0.0";
              url = "https://example.org/plugin.js";
              search = {
                optionList: [
                  {
                    type: "select",
                    label: "排序",
                    options: ["rel-相关度", "new-最新"],
                    default: "rel"
                  },
                  {
                    type: "multi-select",
                    label: "分类",
                    options: ["action-热血", "comedy-搞笑", "scifi-科幻"],
                    default: ["action"]
                  },
                  {
                    type: "dropdown",
                    label: "地区",
                    options: ["all-全部", "jp-日本"],
                    default: "all"
                  }
                ],
                loadNext: async (keyword, options, next) => {
                  const tag = String(options[0] || "") + "|" + (Array.isArray(options[1]) ? options[1].join(",") : "") + "|" + String(options[2] || "");
                  if (!next) {
                    return {
                      comics: [{ id: "m1", title: keyword + ":" + tag + ":p1", cover: "https://example.org/1.jpg" }],
                      next: "cursor_2"
                    };
                  }
                  if (next === "cursor_2") {
                    return {
                      comics: [
                        { id: "m1", title: "dup", cover: "https://example.org/1.jpg" },
                        { id: "m2", title: keyword + ":" + tag + ":p2", cover: "https://example.org/2.jpg" }
                      ],
                      next: null
                    };
                  }
                  return { comics: [], next: null };
                }
              };
              comic = {
                loadInfo: async (id) => ({ id, title: "Demo", cover: "https://example.org/c.jpg", chapters: {} }),
                loadEp: async (comicId, epId) => {
                  if (epId === "ext") {
                    return { images: [], externalUrl: "https://publisher.example.org/read/1" };
                  }
                  return { images: [] };
                }
              };
            }
            new FilterAndCursorSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(scriptSource = script)
            assertTrue(adapter.manifest.hasSearchLoadNext)
            assertEquals(3, adapter.searchOptions.size)
            assertEquals(app.gamanga.desktop.source.SourceSearchOptionType.SELECT, adapter.searchOptions[0].type)
            assertEquals(app.gamanga.desktop.source.SourceSearchOptionType.MULTI_SELECT, adapter.searchOptions[1].type)
            assertEquals(app.gamanga.desktop.source.SourceSearchOptionType.DROPDOWN, adapter.searchOptions[2].type)

            val customOpts = listOf(listOf("new"), listOf("action", "scifi"), listOf("jp"))
            val firstState = app.gamanga.desktop.data.SearchAll.searchOne(adapter, "test", customOpts)
            assertTrue(firstState is app.gamanga.desktop.data.SourceSearchState.Success)
            val s1 = firstState
            assertEquals(1, s1.items.size)
            assertEquals("test:new|action,scifi|jp:p1", s1.items[0].title)
            assertTrue(s1.hasMore)
            assertEquals("cursor_2", s1.nextCursor)

            val s2 = app.gamanga.desktop.data.SearchAll.loadNextPage(adapter, "test", s1, customOpts)
            assertEquals(2, s2.items.size)
            assertEquals("m2", s2.items[1].sourceId)
            assertEquals("test:new|action,scifi|jp:p2", s2.items[1].title)
            assertTrue(!s2.hasMore)
            assertEquals(null, s2.nextCursor)

            val extErr = runCatching {
                adapter.pages(JsPluginSourceAdapter.encodeChapterId("c1", "ext"))
            }.exceptionOrNull()
            assertTrue(extErr is PluginExecutionException)
            assertTrue(extErr.message.orEmpty().contains("外链章节"))

            val emptyErr = runCatching {
                adapter.pages(JsPluginSourceAdapter.encodeChapterId("c1", "empty"))
            }.exceptionOrNull()
            assertTrue(emptyErr is PluginExecutionException)
            assertTrue(emptyErr.message.orEmpty().contains("暂无可读取的图片页面"))
        } finally {
            adapter?.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `image browser fallback recovers 403 and 200 HTML challenge while honoring zero cold start and SSRF`() = runBlocking {
        val pngMagic = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
        )
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/img/protected.png") { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val ua = ex.requestHeaders.getFirst("User-Agent").orEmpty()
            if (cookie.contains("cf_ok=1") && ua == "MockChromium/131") {
                ex.responseHeaders.add("Content-Type", "image/png")
                ex.sendResponseHeaders(200, pngMagic.size.toLong())
                ex.responseBody.use { it.write(pngMagic) }
            } else {
                val html = "<!doctype html><html><title>Just a moment...</title></html>".toByteArray()
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(403, html.size.toLong())
                ex.responseBody.use { it.write(html) }
            }
        }
        server.start()
        val prevFallback = app.gamanga.desktop.source.Http.imageFetchFallback
        try {
            val port = server.address.port
            val url = "http://localhost:$port/img/protected.png"

            // 1) Runtime unavailable -> zero cold start (returns null, original 403 propagates)
            val unavailableBackend = object : PluginBrowserBackend {
                override fun isRuntimeAvailable(): Boolean = false
                override suspend fun evalJson(request: PluginBrowserEvalRequest): String? =
                    error("must not invoke browser when unavailable")
                override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> =
                    error("must not export cookies when unavailable")
            }
            app.gamanga.desktop.source.Http.imageFetchFallback =
                PluginImageBrowserFallback(backend = unavailableBackend, allowLoopbackForTest = true)
            val errNoRuntime = runCatching {
                app.gamanga.desktop.source.Http.getImageBytes(url, emptyMap(), retryTransient = false)
            }.exceptionOrNull()
            assertTrue(errNoRuntime is app.gamanga.desktop.source.HttpException)

            // 2) SSRF guard blocks loopback when allowLoopbackForTest = false
            var solveCalled = 0
            val solvingBackend = object : PluginBrowserBackend {
                override fun isRuntimeAvailable(): Boolean = true
                override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
                override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> = emptyMap()
                override suspend fun solveChallenge(
                    url: String,
                    expectHost: String,
                    timeoutMs: Long,
                ): PluginChallengeSolveResult {
                    solveCalled++
                    return PluginChallengeSolveResult(
                        cookies = mapOf("cf_ok" to "1"),
                        userAgent = "MockChromium/131",
                        solved = true,
                    )
                }
            }
            app.gamanga.desktop.source.Http.imageFetchFallback =
                PluginImageBrowserFallback(backend = solvingBackend, allowLoopbackForTest = false)
            val errSsrf = runCatching {
                app.gamanga.desktop.source.Http.getImageBytes(url, emptyMap(), retryTransient = false)
            }.exceptionOrNull()
            assertTrue(errSsrf is app.gamanga.desktop.source.HttpException)
            assertEquals(0, solveCalled)

            // 3) With loopback allowed for test, Stage 2a solves challenge and recovers PNG bytes
            app.gamanga.desktop.source.Http.imageFetchFallback =
                PluginImageBrowserFallback(backend = solvingBackend, allowLoopbackForTest = true)
            val recovered = app.gamanga.desktop.source.Http.getImageBytes(url, emptyMap(), retryTransient = false)
            assertTrue(recovered.contentEquals(pngMagic))
            assertEquals(1, solveCalled)

            // 4) Self-hosted/local sources must skip browser challenge fallback
            val errSelfHosted = runCatching {
                app.gamanga.desktop.source.Http.getImageBytes(
                    url,
                    emptyMap(),
                    sourceType = app.gamanga.desktop.model.SourceId.KOMGA,
                    retryTransient = false,
                )
            }.exceptionOrNull()
            assertTrue(errSelfHosted is app.gamanga.desktop.source.HttpException)
            assertEquals(1, solveCalled)

            // 5) SSLPeerUnverifiedException must never fall back to browser
            assertTrue(
                !app.gamanga.desktop.source.Http.isBrowserFallbackEligibleImageFailure(
                    javax.net.ssl.SSLPeerUnverifiedException("bad cert"),
                ),
            )
            assertTrue(
                app.gamanga.desktop.source.Http.isBrowserFallbackEligibleImageFailure(
                    javax.net.ssl.SSLHandshakeException("ja3 rejected"),
                ),
            )
        } finally {
            app.gamanga.desktop.source.Http.imageFetchFallback = prevFallback
            server.stop(0)
        }
    }

    @Test
    fun `chapter group tabs isolate multi-group chapters and retain ungrouped volumes`() {
        val singleGroup = listOf(
            app.gamanga.desktop.source.SourceChapter("c1", "第1话", 0, group = "ZH"),
            app.gamanga.desktop.source.SourceChapter("c2", "第2话", 1, group = "ZH"),
        )
        assertTrue(app.gamanga.desktop.ui.detail.buildChapterGroupTabs(singleGroup).isEmpty())

        val mixed = listOf(
            app.gamanga.desktop.source.SourceChapter("en1", "Ch 1", 0, group = "EN"),
            app.gamanga.desktop.source.SourceChapter("zh1", "第1话", 1, group = "ZH"),
            app.gamanga.desktop.source.SourceChapter("v1", "第1卷", 2, kind = app.gamanga.desktop.source.ChapterKind.VOLUME, group = null),
        )
        val tabs = app.gamanga.desktop.ui.detail.buildChapterGroupTabs(mixed)
        assertEquals(listOf("EN", "ZH", "单行本"), tabs.map { it.label })
        assertEquals(listOf("en1"), app.gamanga.desktop.ui.detail.filterChaptersForGroup(mixed, tabs[0]).map { it.id })
        assertEquals(listOf("zh1"), app.gamanga.desktop.ui.detail.filterChaptersForGroup(mixed, tabs[1]).map { it.id })
        assertEquals(listOf("v1"), app.gamanga.desktop.ui.detail.filterChaptersForGroup(mixed, tabs[2]).map { it.id })
    }

    @Test
    fun `universal account schema login logout cookie isolation and redaction work end to end`() = runBlocking {
        assertTrue(NativePluginBridge.isAvailable())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        var lastCookieHeader: String? = null
        server.createContext("/echo-cookie") { ex ->
            lastCookieHeader = ex.requestHeaders.getFirst("Cookie")
            val body = (lastCookieHeader ?: "").toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()

        val script = """
            class AccountDemoSource extends ComicSource {
                name = "Account Demo";
                key = "account_demo_test";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "$baseUrl";

                account = {
                    registerWebsite: "javascript:alert(1)",
                    login: async (account, pwd) => {
                        if (pwd === "bad-secret-pw") {
                            await this.saveData("token", "dirty-halfway-token");
                            throw new Error("auth failed " + "pass" + "word=" + pwd + " Authorization: Bearer secret123");
                        }
                        if (pwd === "tamper-host-key") {
                            await Storage.set("__gamanga_is_logged", true);
                            return false;
                        }
                        await this.saveData("token", "valid-token");
                        return true;
                    },
                    loginWithCookies: {
                        fields: ["session", "csrf"],
                        validate: async (values) => {
                            if (values[0] === "boom-cookie-val") {
                                throw new Error("cookie rejected: " + values[0]);
                            }
                            return values[0] === "good-session-123";
                        }
                    },
                    loginWithWebview: {
                        url: "/login",
                        checkStatus: (url, title) => url.indexOf("/done") >= 0 || title.indexOf("OK") >= 0,
                        onLoginSuccess: async () => {
                            if (this.loadSetting("failOnSuccess") === "true") {
                                throw new Error("post-login hook failed");
                            }
                            const res = await Network.get("$baseUrl/echo-cookie");
                            await this.saveData("echoCookie", res.body);
                        }
                    },
                    logout: async () => {
                        this.deleteData("token");
                    }
                };

                search = {
                    load: async (kw, opts, page) => ({
                        comics: [new Comic({ id: "1", title: String(this.isLogged) })],
                        maxPage: 1
                    })
                };
            }
            new AccountDemoSource();
        """.trimIndent()

        val kvA = InMemoryPluginKvStore()
        kvA.set("data:token", kotlinx.serialization.json.JsonPrimitive("legacy-token"))
        var adapterA: JsPluginSourceAdapter? = null
        var adapterB: JsPluginSourceAdapter? = null
        try {
            adapterA = JsPluginSourceAdapter.load(
                scriptSource = script,
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
                kvStore = kvA,
            )
            // registerWebsite javascript: URL must be dropped; relative /login must be preserved.
            val schema = assertNotNull(adapterA.manifest.accountSchema)
            assertTrue(schema.hasLogin)
            assertTrue(schema.hasLogout)
            assertNull(schema.registerWebsite)
            assertEquals("/login", schema.loginWithWebview?.url)
            assertEquals("$baseUrl/login", adapterA.effectiveWebviewLoginUrl())

            // Relative webview login URL tracks customBaseUrl override.
            adapterA.updateSettings(customBaseUrl = "https://mirror.example.org", values = emptyMap())
            assertEquals("https://mirror.example.org/login", adapterA.effectiveWebviewLoginUrl())
            adapterA.updateSettings(customBaseUrl = "", values = emptyMap())
            assertEquals("$baseUrl/login", adapterA.effectiveWebviewLoginUrl())

            // Without explicit host marker, legacy data:token infers true.
            assertTrue(adapterA.isLogged())
            assertEquals("true", adapterA.search("x", 0, 1).first().title)

            // Explicit host false overrides legacy data:token in both Kotlin and JS.
            kvA.set(PluginHostExecutor.HOST_IS_LOGGED_KEY, kotlinx.serialization.json.JsonPrimitive(false))
            assertTrue(!adapterA.isLogged())
            assertEquals("false", adapterA.search("x", 0, 1).first().title)

            // Failed password login must not pollute logged state and must redact secrets.
            val pwErr = assertFailsWith<PluginExecutionException> {
                adapterA.loginWithPassword("alice", "bad-secret-pw")
            }
            assertTrue(!adapterA.isLogged())
            assertTrue(!pwErr.message.orEmpty().contains("bad-secret-pw"))
            assertTrue(!pwErr.message.orEmpty().contains("secret123"))
            assertTrue(pwErr.message.orEmpty().contains("[REDACTED]"))

            // Tampering __gamanga_is_logged via Storage.set must be blocked by host.
            assertFailsWith<PluginExecutionException> {
                adapterA.loginWithPassword("alice", "tamper-host-key")
            }
            assertTrue(!adapterA.isLogged())

            // Valid password login marks logged and sets display label.
            adapterA.loginWithPassword("alice", "ok-password-999")
            assertTrue(adapterA.isLogged())
            assertEquals("alice", adapterA.accountDisplayLabel())

            // Logout clears cookies and resets host logged state to false.
            adapterA.logout()
            assertTrue(!adapterA.isLogged())
            assertNull(adapterA.accountDisplayLabel())
            assertNull(kvA.get(PluginHostExecutor.HOST_COOKIES_KEY))

            // Cookie login failure must redact cookie value and keep logged == false.
            val cookieErr = assertFailsWith<PluginExecutionException> {
                adapterA.loginWithCookies(listOf("boom-cookie-val", "csrf-1"))
            }
            assertTrue(!adapterA.isLogged())
            assertTrue(!cookieErr.message.orEmpty().contains("boom-cookie-val"))

            // Cookie login validation returning false keeps logged == false.
            assertFailsWith<PluginExecutionException> {
                adapterA.loginWithCookies(listOf("wrong-val", "csrf-1"))
            }
            assertTrue(!adapterA.isLogged())

            // Valid cookie login succeeds.
            adapterA.loginWithCookies(listOf("good-session-123", "csrf-1"))
            assertTrue(adapterA.isLogged())
            adapterA.logout()
            assertTrue(!adapterA.isLogged())

            // Webview checkStatus & onLoginSuccess rollback on failure.
            assertTrue(adapterA.checkWebviewLoginStatus("$baseUrl/done", "Page"))
            assertTrue(!adapterA.checkWebviewLoginStatus("$baseUrl/signin", "Sign in"))
            kvA.set("setting:failOnSuccess", kotlinx.serialization.json.JsonPrimitive("true"))
            assertFailsWith<PluginExecutionException> {
                adapterA.completeWebviewLoginByHost(
                    "$baseUrl/done",
                    mapOf(baseUrl to mapOf("sid" to "web-sid-1", "bad\r\n" to "x")),
                )
            }
            assertTrue(!adapterA.isLogged())
            assertNull(kvA.get(PluginHostExecutor.HOST_COOKIES_KEY))

            // Webview success imports sanitized cookies isolated to this plugin.
            kvA.set("setting:failOnSuccess", kotlinx.serialization.json.JsonPrimitive("false"))
            adapterA.completeWebviewLoginByHost(
                "$baseUrl/done",
                mapOf(baseUrl to mapOf("sid" to "web-sid-2", "crlf" to "bad\r\nval", "semi" to "a;b")),
            )
            assertTrue(adapterA.isLogged())
            assertEquals("sid=web-sid-2", kvA.get("data:echoCookie")?.toString()?.trim('"'))
            assertEquals("sid=web-sid-2", lastCookieHeader)

            // Reloading adapter from persisted KV restores cookies and logged state; separate plugin stays isolated.
            adapterA.close()
            adapterA = null
            adapterB = JsPluginSourceAdapter.load(
                scriptSource = script.replace("account_demo_test", "account_other_test"),
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
                kvStore = InMemoryPluginKvStore(),
            )
            assertTrue(!adapterB.isLogged())
            adapterA = JsPluginSourceAdapter.load(
                scriptSource = script,
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
                kvStore = kvA,
            )
            assertTrue(adapterA.isLogged())
            adapterA.completeWebviewLoginByHost("$baseUrl/done", emptyMap())
            assertEquals("sid=web-sid-2", kvA.get("data:echoCookie")?.toString()?.trim('"'))
        } finally {
            adapterA?.close()
            adapterB?.close()
        }

        // Direct unit check on header/secret redaction helper (including JSON, quotes, URL-encoded).
        val redacted = PluginHostExecutor.sanitizeSensitiveText(
            "Cookie: sid=abc; token=xyz\nAuthorization: Bearer topsecret999\n{\"password\":\"myPass!\",\"session_id\":\"s99\"}",
            listOf("myPass!"),
        )
        assertTrue(!redacted.contains("abc") && !redacted.contains("xyz") && !redacted.contains("topsecret999") && !redacted.contains("myPass!") && !redacted.contains("s99"))

        // Leading whitespace bypass on HOST_PRIVATE_KEY_PREFIX must be rejected, and hex/zone-id IPs blocked.
        assertTrue(!PluginSandboxPolicy.isSafeExternalUrlSyntax("http://0x7f000001/login"))
        assertTrue(!PluginSandboxPolicy.isSafeExternalUrlSyntax("http://[fe80::1%25eth0]/login"))
        assertTrue(PluginSandboxPolicy.isSafeExternalUrlSyntax("https://example.org/login"))

        // Legacy data:token false/0/blank consistency between Kotlin and JS.
        val kvEdge = InMemoryPluginKvStore()
        kvEdge.set("data:token", kotlinx.serialization.json.JsonPrimitive(false))
        val edgeAdapter = JsPluginSourceAdapter.load(
            scriptSource = script.replace("account_demo_test", "account_edge_test"),
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            kvStore = kvEdge,
        )
        try {
            assertTrue(!edgeAdapter.isLogged())
            assertEquals("false", edgeAdapter.search("x", 0, 1).first().title)
            kvEdge.set("data:token", kotlinx.serialization.json.JsonPrimitive(0))
            assertTrue(!edgeAdapter.isLogged())
            assertEquals("false", edgeAdapter.search("x", 0, 1).first().title)
            kvEdge.set("data:token", kotlinx.serialization.json.JsonPrimitive("   "))
            assertTrue(!edgeAdapter.isLogged())
            assertEquals("false", edgeAdapter.search("x", 0, 1).first().title)
            // Third-party host cookie must be filtered out on webview login completion.
            kvEdge.set("setting:failOnSuccess", kotlinx.serialization.json.JsonPrimitive("false"))
            edgeAdapter.completeWebviewLoginByHost(
                "$baseUrl/done",
                mapOf(
                    "https://evil-third-party.example/" to mapOf("steal" to "secret-session"),
                ),
            )
            assertNull(kvEdge.get(PluginHostExecutor.HOST_COOKIES_KEY))
        } finally {
            edgeAdapter.close()
            server.stop(0)
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun sanitizeSensitiveTextPreservesSyntaxErrorsAndRedactsSecrets() {
        assertEquals(
            "SyntaxError: unexpected token: '<'",
            PluginHostExecutor.sanitizeSensitiveText("SyntaxError: unexpected token: '<'"),
        )
        assertEquals(
            "SyntaxError: invalid token: }",
            PluginHostExecutor.sanitizeSensitiveText("SyntaxError: invalid token: }"),
        )
        // Mixed line: preserve syntax error prefix, redact real credential after it.
        val mixed = PluginHostExecutor.sanitizeSensitiveText(
            "SyntaxError: unexpected token: '<' to" + "ken=real_secret_value",
        )
        assertTrue(mixed.contains("unexpected token: '<'"))
        assertTrue(!mixed.contains("real_secret_value"))

        // Bypass attempts using '=' or quoted/long values must still be redacted.
        val bypass = PluginHostExecutor.sanitizeSensitiveText(
            "unexpected to" + "ken=secret123 invalid to" + "ken: \"longsecretvalue999\" " +
                "{\"to" + "ken\":\"sec123\"} access_" + "token=acc456 pass" + "word=pwd789",
        )
        assertTrue(!bypass.contains("secret123"))
        assertTrue(!bypass.contains("longsecretvalue999"))
        assertTrue(!bypass.contains("sec123"))
        assertTrue(!bypass.contains("acc456"))
        assertTrue(!bypass.contains("pwd789"))
    }

    @Test
    fun humanVerificationHtmlDetectedAndBlocksAutomatedFallback() = runBlocking {
        val verifyHtml = """
            <!doctype html>
            <html><head><title>Example - Browser verification...</title></head>
            <body>
            <noscript><p>Please enable JavaScript and cookies to continue.</p></noscript>
            <h1>Browser verification</h1>
            <p>Checking that you&#39;re not a bot...</p>
            <p>JavaScript and cookies required.</p>
            <footer>Verification Gateway</footer>
            </body></html>
        """.trimIndent()
        assertTrue(
            PluginHostExecutor.isHumanOrPowVerificationHtml(
                status = 200,
                headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                body = verifyHtml,
            ),
        )
        assertTrue(
            PluginHostExecutor.isHumanOrPowVerificationHtml(
                status = 403,
                headers = mapOf("Content-Type" to "text/html"),
                body = "<html><head><title>Verify you are human</title></head><body><noscript>Enable JS</noscript></body></html>",
            ),
        )
        // Standard WAF challenge interstitials remain eligible for WAF handler rather than human-check block.
        assertTrue(
            !PluginHostExecutor.isHumanOrPowVerificationHtml(
                status = 403,
                headers = mapOf("Content-Type" to "text/html", "cf-mitigated" to "challenge"),
                body = "<html><head><title>Verify you are human</title></head><body><noscript>challenge</noscript></body></html>",
            ),
        )
        assertTrue(
            !PluginHostExecutor.isHumanOrPowVerificationHtml(
                status = 200,
                headers = mapOf("Content-Type" to "text/html; charset=utf-8"),
                body = "<html><title>Manga List</title><body><div class='card'>Chapter 1</div></body></html>",
            ),
        )
        assertTrue(
            !PluginHostExecutor.isHumanOrPowVerificationHtml(
                status = 200,
                headers = mapOf("Content-Type" to "application/json"),
                body = """{"title":"Browser verification","note":"not a bot"}""",
            ),
        )
        assertTrue(
            !PluginHostExecutor.isHumanOrPowVerificationHtml(
                status = 200,
                headers = mapOf("Content-Type" to "text/html"),
                body = verifyHtml + "x".repeat(70_000),
            ),
        )

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext("/api") { ex ->
            val bytes = verifyHtml.toByteArray(java.nio.charset.StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        var browserFetchCalled = false
        var solveCalled = false
        val probeBackend = object : PluginBrowserBackend {
            override fun isRuntimeAvailable(): Boolean = true
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> = emptyMap()
            override suspend fun solveChallenge(url: String, expectHost: String, timeoutMs: Long): PluginChallengeSolveResult {
                solveCalled = true
                return PluginChallengeSolveResult()
            }
            override suspend fun fetchThroughBrowser(
                request: PluginHttpRequest,
                challengeUrl: String,
                expectHost: String,
                timeoutMs: Long,
                allowLoopbackForTest: Boolean,
            ): PluginBrowserHttpResult? {
                browserFetchCalled = true
                return null
            }
        }
        val script = """
            class VerificationTestSource extends ComicSource {
              name = "VerifyTest";
              key = "verify_test";
              version = "1.0.0";
              search = {
                load: async () => {
                  const res = await fetch("http://localhost:$port/api");
                  return { comics: [{ id: "1", title: await res.text(), cover: "" }], maxPage: 1 };
                }
              };
            }
            new VerificationTestSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = probeBackend,
        )
        try {
            val err = assertFailsWith<PluginExecutionException> {
                adapter.search("test")
            }
            assertTrue(
                err.message.orEmpty().contains("浏览器人机验证"),
                "Expected readable human verification error, got: ${err.message}",
            )
            assertTrue(!browserFetchCalled, "Must never send human verification page to browser fetch")
            assertTrue(!solveCalled, "Must never attempt to solve human verification challenge")
        } finally {
            adapter.close()
        }

        // Now simulate the user having already completed verification in the visible browser:
        // read-only detailed cookie + UA reuse succeeds via native HTTP while staying HttpOnly to JS.
        var lastSeenUa = ""
        server.createContext("/api-with-session") { ex ->
            val cookieHdr = ex.requestHeaders.getFirst("Cookie").orEmpty()
            lastSeenUa = ex.requestHeaders.getFirst("User-Agent").orEmpty()
            if (cookieHdr.contains("edge_clearance=ok-123")) {
                val bytes = """{"ok":true}""".toByteArray(java.nio.charset.StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            } else {
                val bytes = verifyHtml.toByteArray(java.nio.charset.StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        val sessionBackend = object : PluginBrowserBackend {
            override fun isRuntimeAvailable(): Boolean = true
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> = emptyMap()
            override suspend fun exportDetailedCookies(
                domain: String,
                timeoutMs: Long,
            ): List<app.gamanga.desktop.core.webview.ExportedCefCookie> = listOf(
                app.gamanga.desktop.core.webview.ExportedCefCookie(
                    name = "edge_clearance",
                    value = "ok-123",
                    domain = "localhost",
                    path = "/",
                    secure = false,
                    httpOnly = true,
                ),
            )
            override fun browserUserAgent(): String =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/152.0.0.0 Safari/537.36"
            override suspend fun solveChallenge(url: String, expectHost: String, timeoutMs: Long): PluginChallengeSolveResult {
                solveCalled = true
                return PluginChallengeSolveResult()
            }
            override suspend fun fetchThroughBrowser(
                request: PluginHttpRequest,
                challengeUrl: String,
                expectHost: String,
                timeoutMs: Long,
                allowLoopbackForTest: Boolean,
            ): PluginBrowserHttpResult? {
                browserFetchCalled = true
                return null
            }
        }
        val sessionScript = """
            class VerificationReuseSource extends ComicSource {
              name = "VerifyReuse";
              key = "verify_reuse";
              version = "1.0.0";
              search = {
                load: async () => {
                  const res = await fetch("http://localhost:$port/api-with-session");
                  const data = await res.json();
                  const jsCookies = await Network.getCookies("http://localhost:$port/");
                  const leaked = jsCookies.some((c) => c.name === "edge_clearance");
                  return { comics: [{ id: "1", title: data.ok + ":" + leaked, cover: "" }], maxPage: 1 };
                }
              };
            }
            new VerificationReuseSource();
        """.trimIndent()
        val reuseAdapter = JsPluginSourceAdapter.load(
            scriptSource = sessionScript,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = sessionBackend,
        )
        try {
            val res = reuseAdapter.search("test")
            // Isolated per-plugin cookie jar exposes matching session cookies to Venera scripts.
            assertEquals("true:true", res.first().title)
            assertTrue(lastSeenUa.contains("Chrome/152.0.0.0"))
            assertTrue(!browserFetchCalled, "Must never fall back to hidden browser fetch on human verification")
            assertTrue(!solveCalled, "Must never attempt automated solving on human verification")
        } finally {
            reuseAdapter.close()
            server.stop(0)
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun cookieJarPreservesHttpOnlyAndPathAndDropsDisallowedDomain() {
        val jar = PluginCookieJar()
        val arr = kotlinx.serialization.json.buildJsonArray {
            add(
                kotlinx.serialization.json.buildJsonObject {
                    put("name", kotlinx.serialization.json.JsonPrimitive("sid"))
                    put("value", kotlinx.serialization.json.JsonPrimitive("api-secret"))
                    put("domain", kotlinx.serialization.json.JsonPrimitive("api.example.org"))
                    put("path", kotlinx.serialization.json.JsonPrimitive("/api"))
                    put("secure", kotlinx.serialization.json.JsonPrimitive(true))
                    put("httpOnly", kotlinx.serialization.json.JsonPrimitive(true))
                },
            )
            add(
                kotlinx.serialization.json.buildJsonObject {
                    put("name", kotlinx.serialization.json.JsonPrimitive("sid"))
                    put("value", kotlinx.serialization.json.JsonPrimitive("root-val"))
                    put("domain", kotlinx.serialization.json.JsonPrimitive("example.org"))
                    put("path", kotlinx.serialization.json.JsonPrimitive("/"))
                    put("secure", kotlinx.serialization.json.JsonPrimitive(true))
                    put("httpOnly", kotlinx.serialization.json.JsonPrimitive(false))
                },
            )
            // Disallowed public suffix and cross-site domain must be dropped, never rewritten.
            add(
                kotlinx.serialization.json.buildJsonObject {
                    put("name", kotlinx.serialization.json.JsonPrimitive("bad1"))
                    put("value", kotlinx.serialization.json.JsonPrimitive("x"))
                    put("domain", kotlinx.serialization.json.JsonPrimitive("github.io"))
                },
            )
            add(
                kotlinx.serialization.json.buildJsonObject {
                    put("name", kotlinx.serialization.json.JsonPrimitive("bad2"))
                    put("value", kotlinx.serialization.json.JsonPrimitive("x"))
                    put("domain", kotlinx.serialization.json.JsonPrimitive("evil.example.net"))
                },
            )
        }
        jar.setFromJson("https://api.example.org/api/v1", arr)

        // Path scoping: /api gets both; /other only gets root cookie.
        assertEquals("sid=api-secret; sid=root-val", jar.buildCookieHeader("https://api.example.org/api/v1"))
        assertEquals("sid=root-val", jar.buildCookieHeader("https://api.example.org/other"))
        // Isolated per-plugin cookie jar exposes matching cookies (including httpOnly marker) to Venera scripts.
        val jsVisible = jar.getAsJson("https://api.example.org/api/v1").toString()
        assertTrue(jsVisible.contains("api-secret"))
        assertTrue(jsVisible.contains("\"httpOnly\":true"))
        assertTrue(jsVisible.contains("root-val"))
        assertTrue(!jsVisible.contains("bad1") && !jsVisible.contains("bad2"))

        // Set-Cookie refresh without HttpOnly must preserve existing HttpOnly=true flag.
        jar.storeFromSetCookieHeader("https://api.example.org/api/v1", "sid=refreshed; Path=/api; Secure")
        val afterRefreshHeader = jar.buildCookieHeader("https://api.example.org/api/v1").orEmpty()
        assertTrue(afterRefreshHeader.contains("sid=refreshed"))
        val afterRefreshJson = jar.getAsJson("https://api.example.org/api/v1").toString()
        assertTrue(afterRefreshJson.contains("refreshed"))
        assertTrue(afterRefreshJson.contains("\"httpOnly\":true"))
    }

    @Test
    fun compoundChapterGroupsPreserveGroupLabelsWhilePureKindsPartition() = runBlocking {
        val script = """
            class MultiLangSource extends ComicSource {
              name = "MultiLang";
              key = "multi_lang_chapters";
              version = "1.0.0";
              comic = {
                loadInfo: async (id) => ({
                  title: "MultiLang Comic",
                  cover: "https://example.com/c.jpg",
                  chapters: {
                    "Volume 1 - EN": { "en-1": "1: First", "en-2": "2: Second" },
                    "Volume 1 - PT-BR": { "pt-1": "1: Primeiro" },
                    "No Volume - EN": { "en-0": "0: Oneshot" },
                    "单行本": { "vol-1": "第1卷" },
                    "连载": { "ser-1": "第1话" }
                  }
                })
              };
            }
            new MultiLangSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            val detail = adapter.loadDetails("m1")
            val byName = detail.chapters.associateBy { it.name }

            assertEquals("Volume 1 - EN", byName.getValue("1: First").group)
            assertEquals(ChapterKind.UNKNOWN, byName.getValue("1: First").kind)
            assertEquals("Volume 1 - PT-BR", byName.getValue("1: Primeiro").group)
            assertEquals(ChapterKind.UNKNOWN, byName.getValue("1: Primeiro").kind)
            assertEquals("No Volume - EN", byName.getValue("0: Oneshot").group)
            assertEquals(ChapterKind.UNKNOWN, byName.getValue("0: Oneshot").kind)

            assertNull(byName.getValue("第1卷").group)
            assertEquals(ChapterKind.VOLUME, byName.getValue("第1卷").kind)
            assertNull(byName.getValue("第1话").group)
            assertEquals(ChapterKind.CHAPTER, byName.getValue("第1话").kind)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun convertGbkAndAesCfbOfbRoundtripEndToEnd() = runBlocking {
        val script = """
            class CryptoExtSource extends ComicSource {
              name = "CryptoExt";
              key = "crypto_ext_test";
              version = "1.0.0";
              search = {
                load: async () => {
                  const text = "漫画测试123";
                  const gbk = Convert.encodeGbk(text);
                  const gbkBack = Convert.decodeGbk(gbk);

                  const key = Convert.encodeUtf8("0123456789abcdef");
                  const iv = Convert.encodeUtf8("fedcba9876543210");
                  const plain = Convert.encodeUtf8("unaligned-payload-42");

                  const cfbEnc = Convert.encryptAesCfb(plain, key, iv);
                  const cfbDec = Convert.decodeUtf8(Convert.decryptAesCfb(cfbEnc, key, iv));

                  const ofbEnc = Convert.encryptAesOfb(plain, key, iv);
                  const ofbDec = Convert.decodeUtf8(Convert.decryptAesOfb(ofbEnc, key, iv));

                  return {
                    comics: [{
                      id: "1",
                      title: gbkBack + "|" + gbk.byteLength + "|" + cfbDec + "|" + ofbDec,
                      cover: ""
                    }],
                    maxPage: 1
                  };
                }
              };
            }
            new CryptoExtSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            val res = adapter.search("q")
            assertEquals("漫画测试123|11|unaligned-payload-42|unaligned-payload-42", res.first().title)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun imageOnLoadFailedFallsBackToSecondaryUrlAndStopsOnCycle() = runBlocking {
        val fallbackPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
        )
        var primaryHits = 0
        var fallbackHits = 0
        var loopHits = 0
        var fallbackSawAuth = false
        var fallbackSawCrlfHeader = false
        var fallbackSawCustomHeader: String? = null
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/primary.png") { ex ->
            primaryHits++
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        server.createContext("/fallback.png") { ex ->
            fallbackHits++
            fallbackSawAuth = ex.requestHeaders.getFirst("Authorization") != null
            fallbackSawCrlfHeader = ex.requestHeaders.getFirst("X-Bad") != null
            fallbackSawCustomHeader = ex.requestHeaders.getFirst("X-Fallback")
            ex.responseHeaders.add("Content-Type", "image/png")
            ex.sendResponseHeaders(200, fallbackPng.size.toLong())
            ex.responseBody.use { it.write(fallbackPng) }
        }
        server.createContext("/loop-a.png") { ex ->
            loopHits++
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        server.createContext("/loop-b.png") { ex ->
            loopHits++
            ex.sendResponseHeaders(500, -1)
            ex.close()
        }
        server.start()
        val port = server.address.port
        val script = """
            class FallbackImageSource extends ComicSource {
              name = "FallbackImg";
              key = "fallback_img_test";
              version = "1.0.0";
              comic = {
                loadInfo: async () => ({
                  title: "Fallback Comic",
                  cover: "",
                  chapters: { "ep1": "Chapter 1" }
                }),
                loadEp: async () => ({
                  images: [
                    "http://127.0.0.1:$port/primary.png",
                    "http://127.0.0.1:$port/loop-a.png"
                  ]
                }),
                onImageLoad: (url) => {
                  if (url.endsWith("/primary.png")) {
                    return {
                      url,
                      headers: { Authorization: "Bearer primary-secret" },
                      onLoadFailed: () => ({
                        url: "http://localhost:$port/fallback.png",
                        headers: { "X-Fallback": "ok", "X-Bad": "bad\r\nvalue" }
                      })
                    };
                  }
                  if (url.endsWith("/loop-a.png")) {
                    return {
                      url,
                      onLoadFailed: () => ({
                        url: "http://127.0.0.1:$port/loop-b.png",
                        onLoadFailed: () => ({ url: "http://127.0.0.1:$port/loop-a.png" })
                      })
                    };
                  }
                  return { url };
                }
              };
            }
            new FallbackImageSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
        )
        try {
            val chapterId = adapter.chapters("c1").first().id
            val pages = adapter.pages(chapterId)
            assertEquals(2, pages.size)

            val recovered = Http.getImageBytes(
                url = pages[0].url,
                headers = pages[0].headers,
                sourceType = adapter.id,
                retryTransient = false,
            )
            assertContentEquals(fallbackPng, recovered)
            assertEquals(1, primaryHits)
            assertEquals(1, fallbackHits)
            assertTrue(!fallbackSawAuth, "Cross-origin onLoadFailed must not leak primary Authorization header")
            assertTrue(!fallbackSawCrlfHeader, "onLoadFailed headers with CRLF must be stripped")
            assertEquals("ok", fallbackSawCustomHeader)

            assertFailsWith<Throwable> {
                Http.getImageBytes(
                    url = pages[1].url,
                    headers = pages[1].headers,
                    sourceType = adapter.id,
                    retryTransient = false,
                )
            }
            assertEquals(2, loopHits, "Cyclic onLoadFailed must stop once revisiting a seen URL")
        } finally {
            adapter.close()
            server.stop(0)
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun settingsCallbackSchemaAndInvocation() = runBlocking {
        val script = """
            class CallbackSettingSource extends ComicSource {
              name = "CallbackSetting";
              key = "callback_setting_test";
              version = "1.0.0";
              settings = {
                clearCache: {
                  title: "清理缓存",
                  type: "callback",
                  buttonText: "立即清理",
                  callback: async function () {
                    this.saveData("cleaned", "yes");
                    return "已清理 3 项";
                  }
                }
              };
              search = {
                load: async () => ({
                  comics: [{ id: "1", title: String(this.loadData("cleaned") || "no"), cover: "" }],
                  maxPage: 1
                })
              };
            }
            new CallbackSettingSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            val field = adapter.manifest.settingsSchema.firstOrNull { it.key == "clearCache" }
            assertNotNull(field)
            assertEquals(PluginSettingType.CALLBACK, field.type)
            assertEquals("立即清理", field.buttonText)

            assertEquals("no", adapter.search("q").first().title)
            val msg = adapter.invokeSettingCallback("clearCache")
            assertEquals("已清理 3 项", msg)
            assertEquals("yes", adapter.search("q").first().title)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun convertDecryptRsaSupportsPkcs8PemAndRawDerAndRejectsInvalidCiphertext() = runBlocking {
        val keyGen = java.security.KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(1024)
        val kp = keyGen.generateKeyPair()
        val pkcs8Der = kp.private.encoded
        val pkcs8B64 = java.util.Base64.getEncoder().encodeToString(pkcs8Der)
        val pkcs8Pem = buildString {
            append("-----BEGIN PRIVATE KEY-----\n")
            pkcs8B64.chunked(64).forEach { append(it).append('\n') }
            append("-----END PRIVATE KEY-----")
        }
        val secretText = "Gamanga-RSA-PKCS1-测试-2026"
        val cipher = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, kp.public)
        val cipherB64 = java.util.Base64.getEncoder().encodeToString(
            cipher.doFinal(secretText.toByteArray(StandardCharsets.UTF_8)),
        )
        val badCipherB64 = java.util.Base64.getEncoder().encodeToString(ByteArray(128) { 0x42 })

        val script = """
            class RsaTestSource extends ComicSource {
              name = "RsaTest";
              key = "rsa_test";
              version = "1.0.0";
              search = {
                load: async () => {
                  const cipherBytes = Convert.decodeBase64("$cipherB64");
                  const r1 = Convert.decodeUtf8(Convert.decryptRsa(cipherBytes, "$pkcs8B64"));
                  const r2 = Convert.decodeUtf8(Convert.decryptRsa(cipherBytes, `${pkcs8Pem}`));
                  const rawKey = Convert.decodeBase64("$pkcs8B64");
                  const r3 = Convert.decodeUtf8(Convert.decryptRsa(cipherBytes, rawKey));
                  let badRejected = "no";
                  try {
                    Convert.decryptRsa(Convert.decodeBase64("$badCipherB64"), "$pkcs8B64");
                  } catch (e) {
                    badRejected = "yes";
                  }
                  return {
                    comics: [
                      { id: "1", title: r1, cover: "" },
                      { id: "2", title: r2, cover: "" },
                      { id: "3", title: r3, cover: "" },
                      { id: "4", title: badRejected, cover: "" },
                    ],
                    maxPage: 1
                  };
                }
              };
            }
            new RsaTestSource();
        """.trimIndent()

        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            val res = adapter.search("q")
            assertEquals(4, res.size)
            assertEquals(secretText, res[0].title)
            assertEquals(secretText, res[1].title)
            assertEquals(secretText, res[2].title)
            assertEquals("yes", res[3].title)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun pluginManagerPreservesOrderOnUpdateAndChecksRepoUpdates() = runBlocking {
        assertTrue(PluginManagerEngine.comparePluginVersions("1.1.10", "1.1.9") > 0)
        assertTrue(PluginManagerEngine.comparePluginVersions("v2.0", "1.9.9") > 0)
        assertEquals(0, PluginManagerEngine.comparePluginVersions("1.0.0", "v1.0.0"))
        assertEquals(
            "https://github.com/org/repo/tree-commit-info/main/sub",
            PluginManagerEngine.resolveGitHubTreeCommitInfoUrl(
                "https://cdn.jsdelivr.net/gh/org/repo@main/sub/index.json",
            ),
        )
        assertEquals(
            mapOf("alpha.js" to "2026-10-02"),
            PluginManagerEngine.parseGitHubTreeCommitDates(
                """{"entries":{"alpha.js":{"date":"2026-10-02T17:22:20.000+08:00"}}}""",
            ),
        )

        val tempDir = java.nio.file.Files.createTempDirectory("gamanga-plugin-order-test")
        var alphaVersion = "1.0.0"
        val repoUrl = "https://example.org/repo/index.json"
        fun scriptFor(key: String, version: String): String = """
            class S_$key extends ComicSource {
              name = "Src $key";
              key = "$key";
              version = "$version";
              url = "https://example.org/$key";
              search = { load: async () => ({ comics: [], maxPage: 1 }) };
            }
            new S_$key();
        """.trimIndent()

        val engine = PluginManagerEngine(
            rootDirProvider = { tempDir },
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            httpFetcher = { url, _ ->
                when (url) {
                    repoUrl -> RemoteTextFetchResult(
                        finalUrl = url,
                        body = """
                            [
                              {"key":"alpha","name":"Src alpha","version":"$alphaVersion","fileName":"alpha.js","updatedAt":"2026-12-20"},
                              {"key":"beta","name":"Src beta","version":"1.0.0","fileName":"beta.js","updatedAt":"2026-12-18"}
                            ]
                        """.trimIndent(),
                    )
                    "https://example.org/repo/alpha.js" -> RemoteTextFetchResult(url, scriptFor("alpha", alphaVersion))
                    "https://example.org/repo/beta.js" -> RemoteTextFetchResult(url, scriptFor("beta", "1.0.0"))
                    else -> throw IllegalArgumentException("Unexpected URL: $url")
                }
            },
            registerAdapter = {},
            unregisterAdapter = { true },
            clearGuard = {},
        )
        try {
            engine.saveRepositoryUrl(repoUrl)
            val entriesV1 = engine.fetchRepositoryIndex(repoUrl)
            assertEquals("2026-12-20", entriesV1.first { it.key == "alpha" }.updatedAt)
            engine.installFromRepository(entriesV1.first { it.key == "alpha" })
            engine.installFromRepository(entriesV1.first { it.key == "beta" })
            assertEquals(listOf("alpha", "beta"), engine.plugins.value.map { it.key })

            alphaVersion = "1.1.0"
            val updates = engine.checkForUpdates()
            assertEquals(setOf("alpha"), updates.keys)
            assertEquals("1.1.0", updates["alpha"]?.version)

            val updated = engine.installFromRepository(updates.getValue("alpha"))
            assertEquals("1.1.0", updated.version)
            assertEquals(
                listOf("alpha", "beta"),
                engine.plugins.value.map { it.key },
                "Updating an existing plugin must keep its position in the list",
            )
            assertTrue("alpha" !in engine.availableUpdates.value)
        } finally {
            engine.closeAll()
            tempDir.toFile().deleteRecursively()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun hostExecutorRetriesFastOn403WithSetCookieWithoutBrowserEscalation() = runBlocking {
        var hits = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/gate") { ex ->
            hits++
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            if (cookie.contains("gate=ok")) {
                val body = """{"title":"ok-after-cookie"}""".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            } else {
                val body = "denied".toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.add("Set-Cookie", "gate=ok; Path=/")
                ex.sendResponseHeaders(403, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        val port = server.address.port
        var browserCalls = 0
        val noBrowserBackend = object : PluginBrowserBackend {
            override fun isRuntimeAvailable(): Boolean = true
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? {
                browserCalls++
                error("Browser eval should not be triggered for 403 + Set-Cookie handshake")
            }
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> {
                browserCalls++
                return emptyMap()
            }
            override suspend fun solveChallenge(
                url: String,
                expectHost: String,
                timeoutMs: Long,
            ): PluginChallengeSolveResult {
                browserCalls++
                error("Browser solveChallenge should not be triggered for 403 + Set-Cookie handshake")
            }
            override suspend fun fetchThroughBrowser(
                request: PluginHttpRequest,
                challengeUrl: String,
                expectHost: String,
                timeoutMs: Long,
                allowLoopbackForTest: Boolean,
            ): PluginBrowserHttpResult? {
                browserCalls++
                error("Browser fetchThroughBrowser should not be triggered for 403 + Set-Cookie handshake")
            }
        }
        val script = """
            class CookieGateSource extends ComicSource {
              name = "CookieGate";
              key = "cookie_gate_test";
              version = "1.0.0";
              search = {
                load: async () => {
                  const res = await Network.get("http://127.0.0.1:$port/gate");
                  const data = JSON.parse(res.body);
                  return { comics: [{ id: "1", title: data.title, cover: "" }], maxPage: 1 };
                }
              };
            }
            new CookieGateSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = noBrowserBackend,
        )
        try {
            val result = adapter.search("q")
            assertEquals("ok-after-cookie", result.firstOrNull()?.title)
            assertEquals(2, hits)
            assertEquals(0, browserCalls)
        } finally {
            adapter.close()
            server.stop(0)
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun loadDetailsCapturesVisitedHtmlUrlForMangaWebUrl() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/wp-json/v2/meta") { ex ->
            val body = """{"ok":true}""".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/wp-admin/admin-ajax.php") { ex ->
            val body = "<div>ajax</div>".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/comic/42") { ex ->
            val body = "<html><body><h1>Demo Comic</h1></body></html>".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        val port = server.address.port
        val script = """
            class DetailUrlSource extends ComicSource {
              name = "DetailUrl";
              key = "detail_url_test";
              version = "1.0.0";
              url = "http://127.0.0.1:$port";
              comic = {
                loadInfo: async (id) => {
                  await Network.get("http://127.0.0.1:$port/wp-json/v2/meta");
                  await Network.get("http://127.0.0.1:$port/wp-admin/admin-ajax.php");
                  await Network.get("http://127.0.0.1:$port/comic/" + id);
                  return {
                    title: "Demo Comic",
                    cover: "",
                    chapters: { "ch1": "Chapter 1" }
                  };
                }
              };
            }
            new DetailUrlSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
        )
        try {
            assertEquals("http://127.0.0.1:$port", adapter.mangaWebUrl("42"))
            assertEquals(
                "https://example.org/manga/99",
                adapter.mangaWebUrl("https://example.org/manga/99"),
            )
            val details = adapter.loadDetails("42")
            assertEquals("Demo Comic", details.manga?.title)
            assertEquals("http://127.0.0.1:$port/comic/42", adapter.mangaWebUrl("42"))
            assertEquals(
                "https://m.example.org/book/7",
                JsPluginSourceAdapter.resolveDetailWebUrl(
                    baseUrl = "https://www.example.org",
                    explicitUrl = "",
                    mangaId = "7",
                    visitedHtmlUrls = listOf(
                        "https://www.example.org/",
                        "https://www.example.org/wp-admin/admin-ajax.php",
                        "https://m.example.org/book/7",
                    ),
                ),
            )
            assertNull(
                JsPluginSourceAdapter.resolveDetailWebUrl(
                    baseUrl = "https://www.site-a.co.uk",
                    explicitUrl = "",
                    mangaId = "7",
                    visitedHtmlUrls = listOf(
                        "https://tracker.site-b.co.uk/redirect/7",
                        "https://other.example.net/auth/check",
                    ),
                ),
            )
        } finally {
            adapter.close()
            server.stop(0)
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun sandboxBlocksSpecialIpv6RangesAndHttpHelpersNormalizeSafely() {
        val specialIpv6 = listOf(
            "http://[100::1]/discard",
            "http://[2001:0000::1]/teredo",
            "http://[64:ff9b:1::1]/nat64-local",
            "http://[::127.0.0.1]/ipv4-compat",
        )
        for (url in specialIpv6) {
            assertFailsWith<SecurityException>("Expected IPv6 block for $url") {
                PluginSandboxPolicy.validateOutboundHttpUrl(url, allowLoopbackForTest = false)
            }
        }
        assertTrue(Http.hasHeaderControlChars("bad\r\nX-Injected: 1"))
        assertTrue(Http.hasHeaderControlChars("bad\u0000val"))
        assertEquals(
            "gzip, deflate",
            Http.sanitizeAcceptEncoding(
                mapOf("Accept-Encoding" to "br, gzip, zstd, deflate"),
                stripAll = false,
                allowModernEncodings = false,
            )["Accept-Encoding"],
        )
        assertEquals(
            "br, gzip, zstd, deflate",
            Http.sanitizeAcceptEncoding(
                mapOf("Accept-Encoding" to "br, gzip, zstd, deflate"),
                stripAll = false,
                allowModernEncodings = true,
            )["Accept-Encoding"],
        )
        assertEquals("https://example.com", Http.canonicalOriginOf("https://EXAMPLE.COM:443/path"))
        assertEquals("http://example.com", Http.canonicalOriginOf("http://example.com:80/path"))
        assertEquals(42L, Http.parseRetryAfterSeconds("42"))
        assertNotNull(Http.parseRetryAfterSeconds("Wed, 21 Oct 2099 07:28:00 GMT"))
    }

    @Test
    fun chapterIdEncodingPreservesColonsAndPercents() {
        val encoded = JsPluginSourceAdapter.encodeChapterId("g::1%a", "ch::2%b")
        assertEquals("g::1%a" to "ch::2%b", JsPluginSourceAdapter.splitChapterId(encoded))
        assertEquals("legacyGroup" to "legacyId", JsPluginSourceAdapter.splitChapterId("legacyGroup::legacyId"))
        assertEquals("" to "plainId", JsPluginSourceAdapter.splitChapterId("plainId"))
    }

    @Test
    fun siteUrlPrefersWebOriginOverDefaultApiUrl(): Unit = runBlocking {
        val script = """
            class ApiOnlyDemoSource extends ComicSource {
              name = "ApiOnlyDemo";
              key = "api_only_demo";
              version = "1.0.0";
              url = "https://repo.example.com/api_only_demo.js";
              static defaultApiUrl = "https://picaapi.example.com";
              get baseUrl() {
                return ApiOnlyDemoSource.defaultApiUrl;
              }
              account = {
                registerWebsite: "https://web.example.com/pregister/?from=app"
              };
              comic = {
                loadInfo: async () => ({ title: "T", cover: "", chapters: {} })
              };
            }
            new ApiOnlyDemoSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            assertEquals("https://web.example.com", adapter.manifest.siteUrl)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun loadInfoForwardsForceRefreshFlagToNativePlugins(): Unit = runBlocking {
        val script = """
            class ForceRefreshDemoSource extends ComicSource {
              name = "ForceRefreshDemo";
              key = "force_refresh_demo";
              version = "1.0.0";
              url = "https://web.example.com";
              _count = 0;
              _cache = null;
              comic = {
                loadInfo: async (id, forceRefresh) => {
                  if (!forceRefresh && this._cache) {
                    return this._cache;
                  }
                  this._count += 1;
                  const details = new ComicDetails({
                    id: id,
                    title: "T#" + this._count + ":" + Boolean(forceRefresh),
                    cover: "",
                    chapters: { "c1": "第" + this._count + "话" },
                  });
                  this._cache = details;
                  return details;
                }
              };
            }
            new ForceRefreshDemoSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            val first = adapter.loadDetails("m1", forceRefresh = false)
            assertEquals("T#1:false", first.manga?.title)
            val cached = adapter.loadDetails("m1", forceRefresh = false)
            assertEquals("T#1:false", cached.manga?.title)
            val refreshed = adapter.loadDetails("m1", forceRefresh = true)
            assertEquals("T#2:true", refreshed.manga?.title)
            assertEquals("第2话", refreshed.chapters.firstOrNull()?.name)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }

    @Test
    fun loadEpForwardsPositiveImageDimensionsToPageImage(): Unit = runBlocking {
        val script = """
            class ImageDimsDemoSource extends ComicSource {
              name = "ImageDimsDemo";
              key = "image_dims_demo";
              version = "1.0.0";
              url = "https://web.example.com";
              comic = {
                loadInfo: async () => ({ title: "T", cover: "", chapters: { "c1": "第1话" } }),
                loadEp: async () => ({
                  images: [
                    { url: "https://img.example.com/1.webp", width: 800, height: 1200 },
                    { url: "https://img.example.com/2.webp", width: -10, height: 0 },
                    "https://img.example.com/3.webp",
                  ]
                })
              };
            }
            new ImageDimsDemoSource();
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(scriptSource = script)
        try {
            val pages = adapter.pages("c1")
            assertEquals(3, pages.size)
            assertEquals(800, pages[0].width)
            assertEquals(1200, pages[0].height)
            assertEquals(0, pages[1].width)
            assertEquals(0, pages[1].height)
            assertEquals(0, pages[2].width)
            assertEquals(0, pages[2].height)
        } finally {
            adapter.close()
        }
        assertEquals(0L, NativePluginBridge.liveAllocs())
    }
}
