package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.translate.AiProviderPreset
import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.isBrowserChallengeError
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 插件兼容性端到端冒烟测试套件：
 * 在无外网、环回 HttpServer 条件下验证 Venera 超集插件的完整生命周期、详情页 URL 持久化、
 * 过盾挑战识别与详情页地址保留、声明式 rateLimit 透传以及翻译/缩放回归契约。
 */
class PluginCompatibilitySmokeTest {

    @Test
    fun endToEndPluginLifecyclePersistsDetailUrlAndCapturesChapterFallback() = runBlocking {
        assertTrue(
            NativePluginBridge.isAvailable(),
            "gamanga_plugin_core.dll must be available (err=${NativePluginBridge.lastLoadError()})",
        )
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        server.createContext("/search") { ex ->
            val html = """
                <html><body>
                  <div class="item" data-id="c101">
                    <span class="title">Smoke Comic</span>
                    <img src="$baseUrl/cover/c101.jpg" />
                  </div>
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/comic/c101") { ex ->
            val html = """
                <html><body>
                  <h1>Smoke Comic</h1>
                  <a class="ep" data-ep="ep1">第1话</a>
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/comic/c202") { ex ->
            val html = """
                <html><body>
                  <h1>Direct Reader Comic</h1>
                  <a class="ep" data-ep="ep9">第9话</a>
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/comic/c403") { ex ->
            val html = "<html><title>Just a moment...</title><body>Checking your browser before accessing</body></html>"
                .toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(403, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/read/c202/ep9") { ex ->
            val html = """
                <html><body>
                  <img class="page" src="$baseUrl/img/c202/1.jpg" />
                  <img class="page" src="$baseUrl/img/c202/2.jpg" />
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.createContext("/read/c101/ep1") { ex ->
            val html = """
                <html><body>
                  <img class="page" src="$baseUrl/img/c101/1.jpg" />
                </body></html>
            """.trimIndent().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            ex.sendResponseHeaders(200, html.size.toLong())
            ex.responseBody.use { it.write(html) }
        }
        server.start()

        val tempDir = Files.createTempDirectory("gamanga-smoke-kv")
        val kvPath = tempDir.resolve("smoke_source.json")
        val script = """
            class SmokeComicSource extends ComicSource {
              name = "Smoke Source";
              key = "smoke_source";
              version = "1.0.0";
              url = "$baseUrl";
              capabilities = {
                rateLimit: {
                  api: {
                    capacity: 6,
                    refillPerSec: 1.5,
                    minJitterMs: 250,
                    maxJitterMs: 600
                  }
                }
              };

              search = {
                load: async (keyword, options, page) => {
                  const res = await Network.get("$baseUrl/search?q=" + encodeURIComponent(keyword));
                  const doc = new HtmlDocument(res.body);
                  const comics = doc.querySelectorAll(".item").map(el => new Comic({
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
                  if (res.status === 403) {
                    throw "HTTP 403 Cloudflare Just a moment";
                  }
                  const doc = new HtmlDocument(res.body);
                  const title = doc.querySelector("h1").text.trim();
                  const chapters = {};
                  doc.querySelectorAll(".ep").forEach(a => {
                    chapters[a.attr("data-ep")] = a.text.trim();
                  });
                  doc.dispose();
                  return new ComicDetails({ title, chapters });
                },
                loadEp: async (comicId, epId) => {
                  const res = await Network.get("$baseUrl/read/" + comicId + "/" + epId);
                  const doc = new HtmlDocument(res.body);
                  const images = doc.querySelectorAll("img.page").map(img => img.attr("src"));
                  doc.dispose();
                  return { images };
                }
              };
            }
        """.trimIndent()

        val limits = PluginSandboxLimits(allowLoopbackForTest = true)
        try {
            val adapter1 = JsPluginSourceAdapter.load(
                scriptSource = script,
                filename = "smoke_source.js",
                limits = limits,
                kvStore = FilePluginKvStore(kvPath, tempDir),
            )
            try {
                val rl = adapter1.manifest.capabilities.rateLimit
                assertNotNull(rl)
                val apiRl = assertNotNull(rl.api)
                assertEquals(6.0, apiRl.capacity)
                assertEquals(1.5, apiRl.refillPerSec)
                assertEquals(250L, apiRl.minJitterMs)
                assertEquals(600L, apiRl.maxJitterMs)

                val search = adapter1.searchPage("smoke", 1)
                assertEquals(1, search.items.size)
                assertEquals("c101", search.items.first().sourceId)

                val details = adapter1.loadDetails("c101")
                assertEquals("Smoke Comic", details.manga?.title)
                assertEquals(1, details.chapters.size)
                assertEquals("$baseUrl/comic/c101", adapter1.mangaWebUrl("c101"))

                val pages1 = adapter1.pages(details.chapters.first().id)
                assertEquals(1, pages1.size)
                assertEquals(MediaAccess.REMOTE_HTTP_ONLY, pages1.first().mediaAccess)
                assertEquals("$baseUrl/comic/c101", adapter1.mangaWebUrl("c101"))

                val directPages = adapter1.pages("c202::ep9")
                assertEquals(2, directPages.size)
                assertEquals("$baseUrl/read/c202/ep9", adapter1.mangaWebUrl("c202"))

                val details202 = adapter1.loadDetails("c202")
                assertEquals("Direct Reader Comic", details202.manga?.title)
                assertEquals("$baseUrl/comic/c202", adapter1.mangaWebUrl("c202"))
                adapter1.pages("c202::ep9")
                assertEquals("$baseUrl/comic/c202", adapter1.mangaWebUrl("c202"))

                val challengeErr = assertFailsWith<Throwable> {
                    adapter1.loadDetails("c403")
                }
                assertTrue(isBrowserChallengeError(challengeErr.message))
                assertEquals("$baseUrl/comic/c403", adapter1.mangaWebUrl("c403"))
            } finally {
                adapter1.close()
            }

            // 模拟应用重启后直接从书架进入阅读器：未调用 loadDetails 时仍应还原持久化详情页 URL
            val adapter2 = JsPluginSourceAdapter.load(
                scriptSource = script,
                filename = "smoke_source.js",
                limits = limits,
                kvStore = FilePluginKvStore(kvPath, tempDir),
            )
            try {
                assertEquals("$baseUrl/comic/c101", adapter2.mangaWebUrl("c101"))
                assertEquals("$baseUrl/comic/c202", adapter2.mangaWebUrl("c202"))
                assertEquals("$baseUrl/comic/c403", adapter2.mangaWebUrl("c403"))
            } finally {
                adapter2.close()
            }
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun bilibiliDefaultUses2BAndVisionPathRoutesTo35B() {
        assertEquals(AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL, AiProviderPreset.BILIBILI_INDEX_TRANSLATE.defaultModel)
        assertEquals("Index-Translate-2B", AiProviderPreset.BILIBILI_INDEX_TRANSLATE.defaultModel)

        val bili2B = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
            baseUrl = AiProviderPreset.BILIBILI_INDEX_TRANSLATE.baseUrl,
            model = AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL,
        )
        assertEquals("Index-Translate-35B-A3B", AiTranslateClient.resolveVisionModel(bili2B))

        val bili9B = bili2B.copy(model = AiProviderPreset.BILIBILI_FAST_TEXT_MODEL)
        assertEquals("Index-Translate-35B-A3B", AiTranslateClient.resolveVisionModel(bili9B))

        val bili35B = bili2B.copy(model = AiProviderPreset.BILIBILI_VISION_MODEL)
        assertEquals("Index-Translate-35B-A3B", AiTranslateClient.resolveVisionModel(bili35B))

        val openAi = AiTranslateSettings(
            enabled = true,
            provider = AiProviderPreset.OPENAI,
            baseUrl = AiProviderPreset.OPENAI.baseUrl,
            model = "gpt-4o-mini",
        )
        assertEquals("gpt-4o-mini", AiTranslateClient.resolveVisionModel(openAi))
        assertEquals(0.14f, ReaderSettings.ZOOM_STEP)
    }
}
