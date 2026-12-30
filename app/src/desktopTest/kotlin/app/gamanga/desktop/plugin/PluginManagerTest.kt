package app.gamanga.desktop.plugin

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.SourceAdapter
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginManagerTest {

    private val tempDirs = mutableListOf<Path>()

    @AfterTest
    fun cleanUp() {
        for (dir in tempDirs) {
            runCatching { dir.toFile().deleteRecursively() }
        }
        tempDirs.clear()
    }

    private fun newTempDir(): Path = Files.createTempDirectory("gamanga-plugin-mgr-test-").also { tempDirs.add(it) }

    private fun samplePluginScript(
        key: String = "alpha_src",
        name: String = "Alpha Source",
        version: String = "1.0.0",
        requiresBrowser: Boolean = false,
    ): String = """
        class AlphaSource extends ComicSource {
            name = "$name";
            key = "$key";
            version = "$version";
            minAppVersion = "1.0.0";
            url = "https://example.org/$key";
            capabilities = {
                requiresBrowser: $requiresBrowser
            };
            async init() {
                const prev = Number(await this.loadData("init_count")) || 0;
                await this.saveData("init_count", prev + 1);
            }
            search = {
                load: async (keyword, page) => {
                    const c = Number(await this.loadData("init_count")) || 0;
                    return {
                        comics: [{ id: "m1", title: keyword + "#" + c }],
                        maxPage: 1
                    };
                }
            };
        }
    """.trimIndent()

    @Test
    fun `file kv store persists across reload and enforces caps`() {
        val root = newTempDir()
        val kvFile = root.resolve("demo.json")
        val store1 = FilePluginKvStore(storeFile = kvFile, boundaryRoot = root, maxKeys = 2, maxValueBytes = 64, maxTotalBytes = 96)
        store1.set("token", JsonPrimitive("abc-123"))
        assertEquals(JsonPrimitive("abc-123"), store1.get("token"))

        // 单值超限回滚，不影响既有键值
        assertFailsWith<IllegalArgumentException> {
            store1.set("big", JsonPrimitive("x".repeat(100)))
        }
        assertNull(store1.get("big"))

        // 键数超限拒绝
        store1.set("k2", JsonPrimitive("v2"))
        assertFailsWith<IllegalStateException> {
            store1.set("k3", JsonPrimitive("v3"))
        }
        store1.close()

        // 重载后持久化数据仍在
        val store2 = FilePluginKvStore(storeFile = kvFile, boundaryRoot = root)
        assertEquals(JsonPrimitive("abc-123"), store2.get("token"))
        assertEquals(JsonPrimitive("v2"), store2.get("k2"))

        // 删除并再次重载
        store2.delete("k2")
        store2.close()
        val store3 = FilePluginKvStore(storeFile = kvFile, boundaryRoot = root)
        assertNull(store3.get("k2"))
        assertEquals(JsonPrimitive("abc-123"), store3.get("token"))
        store3.close()
    }

    @Test
    fun `install enable disable reload and uninstall lifecycle with persistent kv and zero leaks`() = runBlocking {
        val root = newTempDir()
        val registered = ConcurrentHashMap<SourceId, SourceAdapter>()
        val clearedGuards = mutableListOf<SourceId>()

        val engine = PluginManagerEngine(
            rootDirProvider = { root },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = { clearedGuards.add(it) },
        )

        val baselineAllocs = NativePluginBridge.liveAllocs()

        // 1. 从本地文件导入
        val localJs = newTempDir().resolve("alpha.js")
        Files.writeString(localJs, samplePluginScript(key = "alpha_src", name = "Alpha Source", requiresBrowser = true), StandardCharsets.UTF_8)
        val installed = engine.installFromLocalFile(localJs)
        assertEquals("alpha_src", installed.key)
        assertEquals("Alpha Source", installed.name)
        assertTrue(installed.enabled)
        assertTrue(installed.loaded)
        assertTrue(installed.requiresBrowser)
        assertTrue(registered.containsKey(SourceId.plugin("alpha_src")))

        // 验证首次 init 写入的持久化 KV（init_count == 1）
        val firstSearch = registered[SourceId.plugin("alpha_src")]!!.search("naruto", 0, 10)
        assertEquals("naruto#1", firstSearch.first().title)

        // 2. 禁用后热卸载，启用后重新加载且保留 KV（init_count == 2）
        val disabled = engine.setEnabled("alpha_src", false)
        assertFalse(disabled.enabled)
        assertFalse(disabled.loaded)
        assertFalse(registered.containsKey(SourceId.plugin("alpha_src")))

        val reEnabled = engine.setEnabled("alpha_src", true)
        assertTrue(reEnabled.enabled)
        assertTrue(reEnabled.loaded)
        assertTrue(registered.containsKey(SourceId.plugin("alpha_src")))
        val secondSearch = registered[SourceId.plugin("alpha_src")]!!.search("naruto", 0, 10)
        assertEquals("naruto#2", secondSearch.first().title)

        // 3. 模拟重启：关闭当前引擎，用新引擎实例 loadAllEnabled
        engine.closeAll()
        assertFalse(registered.containsKey(SourceId.plugin("alpha_src")))
        assertEquals(baselineAllocs, NativePluginBridge.liveAllocs())

        // 已关停引擎拒绝后续加载/安装，避免退出竞态泄漏句柄
        engine.loadAllEnabled()
        assertTrue(registered.isEmpty())
        assertEquals(baselineAllocs, NativePluginBridge.liveAllocs())

        val engineAfterRestart = PluginManagerEngine(
            rootDirProvider = { root },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = { clearedGuards.add(it) },
        )
        val reloaded = engineAfterRestart.loadAllEnabled()
        assertEquals(1, reloaded.size)
        assertTrue(reloaded.first().loaded)
        assertTrue(registered.containsKey(SourceId.plugin("alpha_src")))
        val thirdSearch = registered[SourceId.plugin("alpha_src")]!!.search("naruto", 0, 10)
        assertEquals("naruto#3", thirdSearch.first().title)

        // 4. 卸载并清理脚本与 KV 数据
        assertTrue(engineAfterRestart.uninstall("alpha_src", clearData = true))
        assertTrue(engineAfterRestart.plugins.value.isEmpty())
        assertFalse(registered.containsKey(SourceId.plugin("alpha_src")))
        assertTrue(clearedGuards.contains(SourceId.plugin("alpha_src")))
        assertFalse(Files.exists(root.resolve("scripts/alpha_src.js")))
        assertFalse(Files.exists(root.resolve("kv/alpha_src.json")))
        assertEquals(baselineAllocs, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `tampered or broken plugin on disk is isolated and does not block healthy plugins during loadAllEnabled`() = runBlocking {
        val root = newTempDir()
        val registered = ConcurrentHashMap<SourceId, SourceAdapter>()
        val engine1 = PluginManagerEngine(
            rootDirProvider = { root },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = {},
        )
        engine1.installFromScript(samplePluginScript(key = "good_one", name = "Good One"))
        engine1.installFromScript(samplePluginScript(key = "bad_one", name = "Bad One"))
        engine1.closeAll()

        // 篡改 bad_one.js，应被启动 SHA-256 完整性校验拦截且不影响 good_one
        Files.writeString(root.resolve("scripts/bad_one.js"), samplePluginScript(key = "bad_one", name = "Tampered"), StandardCharsets.UTF_8)

        val engine2 = PluginManagerEngine(
            rootDirProvider = { root },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = {},
        )
        val baselineAllocs = NativePluginBridge.liveAllocs()
        val list = engine2.loadAllEnabled()
        val good = list.first { it.key == "good_one" }
        val bad = list.first { it.key == "bad_one" }

        assertTrue(good.loaded)
        assertNull(good.loadError)
        assertFalse(bad.loaded)
        assertNotNull(bad.loadError)
        assertTrue(bad.loadError.contains("完整性"))
        assertTrue(registered.containsKey(SourceId.plugin("good_one")))
        assertFalse(registered.containsKey(SourceId.plugin("bad_one")))

        engine2.closeAll()
        assertEquals(baselineAllocs, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `repository index enforces SSRF blocks https downgrade rejects mismatched sha256 and installs valid entry`() = runBlocking {
        val root = newTempDir()
        val registered = ConcurrentHashMap<SourceId, SourceAdapter>()
        val goodScript = samplePluginScript(key = "repo_src", name = "Repo Source", version = "2.1.0")
        val goodSha = PluginManagerEngine.sha256Hex(goodScript.toByteArray(StandardCharsets.UTF_8))

        val indexJson = """
            [
              {
                "name": "Repo Source",
                "key": "repo_src",
                "version": "2.1.0",
                "fileName": "repo_src.js",
                "description": "Test repo source",
                "sha256": "$goodSha"
              },
              {
                "name": "Bad Scheme",
                "key": "bad_scheme",
                "version": "1.0.0",
                "url": "file:///etc/passwd"
              },
              {
                "name": "Http Downgrade",
                "key": "downgrade_src",
                "version": "1.0.0",
                "url": "http://example.org/repo/downgrade.js"
              }
            ]
        """.trimIndent()

        val engine = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = false),
            httpFetcher = { url, _ ->
                when (url) {
                    "https://example.org/repo/index.json" -> RemoteTextFetchResult(url, indexJson)
                    "https://example.org/repo/repo_src.js" -> RemoteTextFetchResult(url, goodScript)
                    else -> error("unexpected url: $url")
                }
            },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = {},
        )

        // SSRF 拦截内网/环回仓库地址
        assertFailsWith<SecurityException> {
            engine.fetchRepositoryIndex("http://127.0.0.1:8080/index.json")
        }

        // 解析合法索引并过滤 file:// 与 HTTPS->HTTP 明文降级条目
        val entries = engine.fetchRepositoryIndex("https://example.org/repo/index.json")
        assertEquals(1, entries.size)
        assertEquals("https://example.org/repo/repo_src.js", entries.first().resolvedScriptUrl)

        // SHA-256 篡改拒绝
        val tampered = entries.first().copy(sha256 = "0".repeat(64))
        assertFailsWith<SecurityException> {
            engine.installFromRepository(tampered)
        }

        // 合法条目安装成功
        val installed = engine.installFromRepository(entries.first())
        assertEquals("repo_src", installed.key)
        assertEquals("2.1.0", installed.version)
        assertEquals("https://example.org/repo/repo_src.js", installed.sourceUrl)
        assertTrue(registered.containsKey(SourceId.plugin("repo_src")))

        engine.closeAll()
    }

    @Test
    fun `saved repositories persist across restarts support lowercase filename and can be removed`() = runBlocking {
        val root = newTempDir()
        val indexJson = """
            [
              {
                "name": "Lowercase File",
                "key": "lower_src",
                "version": "1.0.0",
                "filename": "lower_src.js"
              }
            ]
        """.trimIndent()

        val engine1 = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            httpFetcher = { url, _ -> RemoteTextFetchResult(url, indexJson) },
            registerAdapter = {},
            unregisterAdapter = { true },
            clearGuard = {},
        )
        val entries = engine1.fetchRepositoryIndex("http://127.0.0.1:18080/community/index.json")
        assertEquals(1, entries.size)
        assertEquals("http://127.0.0.1:18080/community/lower_src.js", entries.first().resolvedScriptUrl)
        assertEquals(listOf("http://127.0.0.1:18080/community/index.json"), engine1.savedRepositories.value)
        engine1.closeAll()

        val engine2 = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            registerAdapter = {},
            unregisterAdapter = { true },
            clearGuard = {},
        )
        engine2.loadAllEnabled()
        assertEquals(listOf("http://127.0.0.1:18080/community/index.json"), engine2.savedRepositories.value)

        engine2.removeRepositoryUrl("http://127.0.0.1:18080/community/index.json")
        assertTrue(engine2.savedRepositories.value.isEmpty())
        engine2.closeAll()
    }

    @Test
    fun `venera community compatibility covers sync kv Map chapters default options globals setTimeout and cookies`() = runBlocking {
        val capturedCookieHeaders = mutableListOf<String?>()
        val script = """
            class VeneraCompatSource extends ComicSource {
                name = "Venera Compat";
                key = "venera_compat";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "http://127.0.0.1:18081";
                settings = {
                    domain: { title: "线路", type: "select", default: "http://127.0.0.1:18081", options: [{ value: "http://127.0.0.1:18081", text: "默认" }] }
                };
                search = {
                    optionList: [
                        { type: "select", options: ["-全部", "japan-日漫"] },
                        { type: "select", options: ["0-最新", "1-最热"] }
                    ],
                    load: async (keyword, options, page) => {
                        const domain = this.loadSetting("domain");
                        const prevCount = Number(this.loadData("hits") || 0) + 1;
                        this.saveData("hits", prevCount);
                        await Network.setCookies(domain, [new Cookie({ name: "sid", value: "abc123", domain: "127.0.0.1" })]);
                        await new Promise(r => setTimeout(r, 15));
                        const resp = await Network.get(domain + "/search?q=" + keyword);
                        const qs = new URLSearchParams({ q: keyword, page: String(page) });
                        const fResp = await fetch(domain + "/fetch?" + qs.toString(), { headers: { "X-Test": "1" } });
                        const fJson = await fResp.json();
                        const rand = randomInt(1, 3);
                        const uuid = createUuid();
                        const encoded = new TextEncoder().encode("ok");
                        const decoded = new TextDecoder().decode(encoded);
                        UI.showMessage("compat-check");
                        return {
                            comics: [
                                new Comic({
                                    id: "c1",
                                    title: keyword + "|" + options.join(",") + "|" + prevCount + "|" + APP.version + "|" + (rand >= 1 && rand <= 3) + "|" + (uuid.length === 36) + "|" + decoded + "|" + resp.status + "|" + fResp.ok + "|" + fJson.ok,
                                    cover: "http://127.0.0.1:18081/c1.jpg"
                                })
                            ],
                            maxPage: 1
                        };
                    }
                };
                comic = {
                    loadInfo: async (id) => {
                        const ch1 = new Map();
                        ch1.set("10", "第10话");
                        ch1.set("2", "第2话");
                        const groups = new Map();
                        groups.set("连载", ch1);
                        const tags = new Map();
                        tags.set("题材", ["热血", "奇幻"]);
                        return new ComicDetails({
                            title: "MapTest",
                            cover: "http://127.0.0.1:18081/c1.jpg",
                            tags: tags,
                            chapters: groups
                        });
                    },
                    loadEp: async (comicId, epId) => ({ images: ["http://127.0.0.1:18081/p1.jpg"] }),
                    onThumbnailLoad: (url) => ({
                        headers: {
                            Referer: "http://127.0.0.1:18081/",
                            "X-Evil": "bad\r\nInjected: 1"
                        }
                    }),
                    onImageLoad: (url, comicId, epId) => ({
                        modifyImage: "function modifyImage(image) { return image; }"
                    })
                };
            }
        """.trimIndent()

        val root = newTempDir()
        val registered = ConcurrentHashMap<SourceId, SourceAdapter>()
        val engine = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            pluginHttpExecutor = { req ->
                capturedCookieHeaders.add(req.headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value)
                PluginHttpResponse(status = 200, body = "{\"ok\":true}", headers = mapOf("Content-Type" to "application/json"), url = req.url)
            },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = {},
        )
        val baselineAllocs = NativePluginBridge.liveAllocs()
        engine.installFromScript(script, displayFileName = "venera_compat.js")
        val adapter = registered[SourceId.plugin("venera_compat")]!!
        assertNull(adapter.loginWebUrl())
        val jsAdapter = adapter as JsPluginSourceAdapter
        assertTrue(jsAdapter.manifest.hasThumbnailLoad)
        assertTrue(jsAdapter.manifest.hasImageLoad)
        val thumbHeaders = adapter.thumbnailHeaders("http://127.0.0.1:18081/c1.jpg")
        assertEquals("http://127.0.0.1:18081/", thumbHeaders["Referer"])
        assertNull(thumbHeaders["X-Evil"])

        val first = adapter.search("test", 0, 10)
        assertEquals(1, first.size)
        assertEquals("test|,0|1|1.6.3|true|true|ok|200|true|true", first.first().title)
        assertEquals("sid=abc123", capturedCookieHeaders.lastOrNull())

        val second = adapter.search("test", 0, 10)
        assertTrue(second.first().title.contains("|,0|2|"))

        val details = adapter.loadDetails("c1")
        assertEquals(listOf("热血", "奇幻"), details.manga?.tags)
        assertEquals(listOf("第10话", "第2话"), details.chapters.map { it.name })

        val gzOut = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(gzOut).use { it.write("{\"gzip\":true}".toByteArray(Charsets.UTF_8)) }
        val decoded = PluginHostExecutor.decodeResponseBody(gzOut.toByteArray(), "gzip", 1024L)
        assertEquals("{\"gzip\":true}", decoded.toString(Charsets.UTF_8))

        engine.closeAll()
        assertEquals(baselineAllocs, NativePluginBridge.liveAllocs())
    }

    @Test
    fun `cloudflare challenge syncs browser cookies into plugin jar and transparently retries`() = runBlocking {
        val seenCookies = mutableListOf<String?>()
        var callCount = 0
        val stubBackend = object : PluginBrowserBackend {
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> =
                if (domain == "localhost") {
                    mapOf("cf_clearance" to "stub_ok")
                } else {
                    emptyMap()
                }
        }
        val script = """
            class CfSource extends ComicSource {
                name = "CF Source";
                key = "cf_sync_test";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://localhost:18082";
                capabilities = {
                    requiresBrowser: true,
                    browserAllowedDomains: ["localhost"]
                };
                search = {
                    load: async (keyword, options, page) => {
                        const hasWv = typeof Webview === "function";
                        const r1 = await Network.get("https://localhost:18082/step1");
                        const r2 = await Network.get("https://localhost:18082/step2");
                        return {
                            comics: [new Comic({ id: "1", title: hasWv + "|" + r1.status + "|" + r2.status })],
                            maxPage: 1
                        };
                    }
                };
            }
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = stubBackend,
            httpExecutor = { req ->
                seenCookies.add(req.headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value)
                callCount++
                if (callCount == 1) {
                    PluginHttpResponse(
                        status = 403,
                        body = "<html><title>Just a moment...</title></html>",
                        headers = mapOf("cf-mitigated" to "challenge"),
                        url = req.url,
                    )
                } else {
                    PluginHttpResponse(status = 200, body = "ok", headers = emptyMap(), url = req.url)
                }
            },
        )
        val res = adapter.search("q", 0, 1)
        assertEquals("true|200|200", res.first().title)
        assertEquals(3, callCount)
        assertNull(seenCookies[0])
        assertEquals("cf_clearance=stub_ok", seenCookies[1])
        assertEquals("cf_clearance=stub_ok", seenCookies[2])
        adapter.close()
    }

    @Test
    fun `universal waf solver solves gatekeeper json challenge and syncs ua and cookie without requiresBrowser`() = runBlocking {
        val seenCookies = mutableListOf<String?>()
        val seenUserAgents = mutableListOf<String?>()
        var solvedChallengeUrl: String? = null
        var callCount = 0
        val stubBackend = object : PluginBrowserBackend {
            override fun isRuntimeAvailable(): Boolean = true
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> = emptyMap()
            override suspend fun solveChallenge(
                url: String,
                expectHost: String,
                timeoutMs: Long,
            ): PluginChallengeSolveResult {
                solvedChallengeUrl = url
                return PluginChallengeSolveResult(
                    cookies = mapOf("gk_clearance" to "passed_token"),
                    userAgent = "Mozilla/5.0 ChromiumTest/130.0",
                    solved = true,
                )
            }
        }
        val script = """
            class GatekeeperSource extends ComicSource {
                name = "Gatekeeper Source";
                key = "gk_universal_test";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://localhost:18083";
                search = {
                    load: async (keyword, options, page) => {
                        const r = await Network.get("https://localhost:18083/search?q=" + keyword);
                        return {
                            comics: [new Comic({ id: "1", title: r.status + "|" + r.body })],
                            maxPage: 1
                        };
                    }
                };
            }
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = stubBackend,
            httpExecutor = { req ->
                seenCookies.add(req.headers.entries.firstOrNull { it.key.equals("Cookie", ignoreCase = true) }?.value)
                seenUserAgents.add(req.headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value)
                callCount++
                if (callCount == 1) {
                    PluginHttpResponse(
                        status = 403,
                        body = """{"challenge_url":"/__gatekeeper_challenge/start?return=%2Fsearch","error":"challenge_required"}""",
                        headers = mapOf("content-type" to "application/json; charset=utf-8"),
                        url = req.url,
                    )
                } else {
                    PluginHttpResponse(status = 200, body = "unlocked", headers = emptyMap(), url = req.url)
                }
            },
        )
        val res = adapter.search("hello", 0, 1)
        assertEquals("200|unlocked", res.first().title)
        assertEquals("https://localhost:18083/__gatekeeper_challenge/start?return=%2Fsearch", solvedChallengeUrl)
        assertEquals(2, callCount)
        assertEquals("gk_clearance=passed_token", seenCookies[1])
        assertEquals("Mozilla/5.0 ChromiumTest/130.0", seenUserAgents[1])
        adapter.close()
    }

    @Test
    fun `sandbox policy percent-encodes brackets spaces and utf8 in query while preserving ssrf checks`() {
        val validated = PluginSandboxPolicy.validateOutboundHttpUrl(
            rawUrl = "https://localhost:18084/manga?includes[]=cover_art&title=one piece 世界 \uD840\uDC00",
            allowLoopbackForTest = true,
        )
        assertEquals(
            "https://localhost:18084/manga?includes%5B%5D=cover_art&title=one%20piece%20%E4%B8%96%E7%95%8C%20%F0%A0%80%80",
            validated,
        )
    }

    @Test
    fun `universal tls handshake failure falls back to browser fetch and caches browser-preferred origin`() = runBlocking {
        var jdkCalls = 0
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
            ): PluginBrowserHttpResult {
                browserCalls++
                return PluginBrowserHttpResult(
                    status = 200,
                    body = "browser_ok_$browserCalls",
                    url = request.url,
                    headers = mapOf("content-type" to "application/json"),
                    cookies = mapOf("sid" to "b1"),
                    userAgent = "Mozilla/5.0 ChromiumBrowser/131.0",
                )
            }
        }
        val script = """
            class TlsFallbackSource extends ComicSource {
                name = "TLS Fallback";
                key = "tls_fallback_test";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://localhost:18085";
                search = {
                    load: async (keyword, options, page) => {
                        const r1 = await Network.get("https://localhost:18085/api/1");
                        const r2 = await Network.get("https://localhost:18085/api/2");
                        return {
                            comics: [new Comic({ id: "1", title: r1.body + "|" + r2.body })],
                            maxPage: 1
                        };
                    }
                };
            }
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = stubBackend,
            httpExecutor = {
                jdkCalls++
                throw javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake")
            },
        )
        val res = adapter.search("q", 0, 1)
        assertEquals("browser_ok_1|browser_ok_2", res.first().title)
        assertEquals(1, jdkCalls)
        assertEquals(2, browserCalls)
        adapter.close()
    }

    @Test
    fun `detectWafChallenge guards 200 html interstitials against json and large html false positives`() {
        val htmlChallenge = PluginHostExecutor.detectWafChallenge(
            status = 200,
            headers = mapOf("content-type" to "text/html; charset=utf-8"),
            body = "<html><head><title>Just a moment...</title></head><body>Checking...</body></html>",
            requestUrl = "https://localhost:18086/search",
            allowLoopbackForTest = true,
        )
        assertEquals("interstitial_200", htmlChallenge?.kind)

        val jsonPayload = PluginHostExecutor.detectWafChallenge(
            status = 200,
            headers = mapOf("content-type" to "application/json"),
            body = """{"title":"ddos-guard","url":"cdn-cgi/challenge-platform"}""",
            requestUrl = "https://localhost:18086/api",
            allowLoopbackForTest = true,
        )
        assertEquals(null, jsonPayload)

        val largeNormalHtml = PluginHostExecutor.detectWafChallenge(
            status = 200,
            headers = mapOf("content-type" to "text/html"),
            body = "<html><body><script src='/cdn-cgi/challenge-platform/passive.js'></script>" +
                "a".repeat(70_000) + "</body></html>",
            requestUrl = "https://localhost:18086/manga/1",
            allowLoopbackForTest = true,
        )
        assertEquals(null, largeNormalHtml)
    }

    @Test
    fun `isTlsHandshakeFailure distinguishes handshake errors from peer verification and connect errors`() {
        assertTrue(PluginHostExecutor.isTlsHandshakeFailure(javax.net.ssl.SSLHandshakeException("handshake_failure")))
        assertFalse(PluginHostExecutor.isTlsHandshakeFailure(javax.net.ssl.SSLPeerUnverifiedException("hostname mismatch")))
        assertFalse(PluginHostExecutor.isTlsHandshakeFailure(java.net.ConnectException("Connection refused")))
    }

    @Test
    fun `fast-path browser failure does not double-invoke browser on tls fallback`() = runBlocking {
        var browserCalls = 0
        var shouldFailBrowser = false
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
                if (shouldFailBrowser) return null
                return PluginBrowserHttpResult(
                    status = 200,
                    body = "ok",
                    url = request.url,
                )
            }
        }
        val script = """
            class FastPathGuardSource extends ComicSource {
                name = "FastPathGuard";
                key = "fast_path_guard_test";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://localhost:18087";
                search = {
                    load: async (keyword, options, page) => {
                        const r = await Network.get("https://localhost:18087/api/" + keyword);
                        return { comics: [new Comic({ id: "1", title: r.body })], maxPage: 1 };
                    }
                };
            }
        """.trimIndent()
        val adapter = JsPluginSourceAdapter.load(
            scriptSource = script,
            limits = PluginSandboxLimits(allowLoopbackForTest = true),
            browserBackend = stubBackend,
            httpExecutor = {
                throw javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake")
            },
        )
        val first = adapter.search("warm", 0, 1)
        assertEquals("ok", first.first().title)
        assertEquals(1, browserCalls)

        shouldFailBrowser = true
        val secondErr = runCatching { adapter.search("fail", 0, 1) }.exceptionOrNull()
        assertTrue(secondErr != null)
        // Fast path failed once; SSLHandshakeException catch path must NOT call fetchThroughBrowser a second time.
        assertEquals(2, browserCalls)
        adapter.close()
    }

    @Test
    fun `account login logout serialize via mutex persist across reload and enforce SSRF url checks`() = runBlocking {
        val root = newTempDir()
        val script = """
            class AccountMgrSource extends ComicSource {
                name = "Account Mgr";
                key = "acct_mgr_test";
                version = "1.0.0";
                minAppVersion = "1.0.0";
                url = "https://example.org";
                account = {
                    registerWebsite: "http://127.0.0.1:9000/reg",
                    login: async (acc, pwd) => {
                        await new Promise(r => setTimeout(r, 40));
                        return pwd === "good-pw";
                    },
                    loginWithWebview: {
                        url: "http://127.0.0.1:9000/login"
                    },
                    logout: async () => {
                        await new Promise(r => setTimeout(r, 20));
                    }
                };
            }
            new AccountMgrSource();
        """.trimIndent()

        val engine1 = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = false),
            registerAdapter = {},
            unregisterAdapter = { true },
            clearGuard = {},
        )
        val installed = engine1.installFromScript(script)
        assertTrue(installed.hasAccount)
        assertFalse(installed.isLogged)

        // With allowLoopbackForTest = false, loopback webview/register URLs must be stripped/blocked.
        val snap = assertNotNull(engine1.getPluginAccount("acct_mgr_test"))
        assertNull(snap.schema.loginWithWebview)
        assertNull(snap.schema.registerWebsite)
        assertFailsWith<SecurityException> { engine1.resolveValidatedWebviewLoginTarget("acct_mgr_test") }
        assertFailsWith<SecurityException> { engine1.validateRegisterWebsiteUrl("acct_mgr_test") }

        // Concurrent login + logout must serialize cleanly and leave consistent snapshot.
        coroutineScope {
            val loginJob = async { engine1.loginWithPassword("acct_mgr_test", "bob", "good-pw") }
            val logoutJob = async { engine1.logout("acct_mgr_test") }
            loginJob.await()
            logoutJob.await()
        }
        val afterRace = engine1.plugins.value.first { it.key == "acct_mgr_test" }
        assertEquals(engine1.getPluginAccount("acct_mgr_test")?.isLogged, afterRace.isLogged)

        // Perform clean login and restart engine to confirm persistence across reload.
        val logged = engine1.loginWithPassword("acct_mgr_test", "bob", "good-pw")
        assertTrue(logged.isLogged)
        assertEquals("bob", logged.accountLabel)
        engine1.closeAll()

        val engine2 = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = false),
            registerAdapter = {},
            unregisterAdapter = { true },
            clearGuard = {},
        )
        val reloaded = engine2.loadAllEnabled().first { it.key == "acct_mgr_test" }
        assertTrue(reloaded.hasAccount)
        assertTrue(reloaded.isLogged)
        assertEquals("bob", reloaded.accountLabel)

        val loggedOut = engine2.logout("acct_mgr_test")
        assertFalse(loggedOut.isLogged)
        engine2.closeAll()

        val engine3 = PluginManagerEngine(
            rootDirProvider = { root },
            limits = PluginSandboxLimits(allowLoopbackForTest = false),
            registerAdapter = {},
            unregisterAdapter = { true },
            clearGuard = {},
        )
        val afterLogoutReload = engine3.loadAllEnabled().first { it.key == "acct_mgr_test" }
        assertFalse(afterLogoutReload.isLogged)
        engine3.closeAll()
    }

    @Test
    fun filePluginKvStoreEncryptsPrivateKeysFailClosedAndUpgradesLegacyPlaintext() {
        val root = newTempDir()
        val kvFile = root.resolve("secure_test.json")
        var failProtect = false
        val fakeCipher = KvSecretCipher(
            enabled = { true },
            protect = { plain ->
                if (failProtect) throw IllegalStateException("simulated dpapi failure")
                ByteArray(plain.size) { i -> (plain[i].toInt() xor 0x5A).toByte() }
            },
            unprotect = { cipher ->
                ByteArray(cipher.size) { i -> (cipher[i].toInt() xor 0x5A).toByte() }
            },
        )

        // 1. Encrypt private key on write, keep public keys readable, support ~60 KiB payload > 64 KiB ciphertext.
        val largeSecret = "s".repeat(55_000)
        FilePluginKvStore(
            storeFile = kvFile,
            boundaryRoot = root,
            flushDebounceMs = 0L,
            secretCipher = fakeCipher,
        ).use { store1 ->
            store1.set("setting:lang", JsonPrimitive("zh"))
            store1.set(PluginHostExecutor.HOST_COOKIES_KEY, JsonPrimitive(largeSecret))
        }
        val rawDisk = Files.readString(kvFile, StandardCharsets.UTF_8)
        assertTrue(rawDisk.contains("\"setting:lang\":\"zh\""))
        assertTrue(rawDisk.contains("\"dpapi:v1:"))
        assertFalse(rawDisk.contains("sssss"))

        // 2. Reload decrypts large private key even though base64 ciphertext exceeds maxValueBytes.
        FilePluginKvStore(
            storeFile = kvFile,
            boundaryRoot = root,
            flushDebounceMs = 0L,
            secretCipher = fakeCipher,
        ).use { store2 ->
            assertEquals(JsonPrimitive("zh"), store2.get("setting:lang"))
            assertEquals(JsonPrimitive(largeSecret), store2.get(PluginHostExecutor.HOST_COOKIES_KEY))

            // 3. Fail-closed: protect failure rolls back memory and never writes plaintext to disk.
            failProtect = true
            assertFailsWith<IllegalStateException> {
                store2.set(PluginHostExecutor.HOST_ACCOUNT_LABEL_KEY, JsonPrimitive("secret-user"))
            }
            assertNull(store2.get(PluginHostExecutor.HOST_ACCOUNT_LABEL_KEY))
            assertFalse(Files.readString(kvFile, StandardCharsets.UTF_8).contains("secret-user"))
        }

        // 4. Unreadable encrypted private key is preserved across unrelated writes.
        val brokenFile = root.resolve("broken_cipher.json")
        Files.writeString(
            brokenFile,
            """{"${PluginHostExecutor.HOST_COOKIES_KEY}":"dpapi:v1:!!!not-base64!!!","setting:a":"1"}""",
            StandardCharsets.UTF_8,
        )
        FilePluginKvStore(
            storeFile = brokenFile,
            boundaryRoot = root,
            flushDebounceMs = 0L,
            secretCipher = fakeCipher,
        ).use { brokenStore ->
            assertNull(brokenStore.get(PluginHostExecutor.HOST_COOKIES_KEY))
            brokenStore.set("setting:a", JsonPrimitive("2"))
        }
        val afterUnrelatedWrite = Files.readString(brokenFile, StandardCharsets.UTF_8)
        assertTrue(afterUnrelatedWrite.contains("!!!not-base64!!!"))
        assertTrue(afterUnrelatedWrite.contains("\"setting:a\":\"2\""))

        // 5. Legacy plaintext private key upgrades to ciphertext on init in sync mode.
        failProtect = false
        val legacyFile = root.resolve("legacy_test.json")
        Files.writeString(
            legacyFile,
            """{"${PluginHostExecutor.HOST_COOKIES_KEY}":[{"name":"sid","value":"legacy-val","domain":"example.org"}],"data:ok":true}""",
            StandardCharsets.UTF_8,
        )
        FilePluginKvStore(
            storeFile = legacyFile,
            boundaryRoot = root,
            flushDebounceMs = 0L,
            secretCipher = fakeCipher,
        ).use { legacyStore ->
            assertTrue(legacyStore.get(PluginHostExecutor.HOST_COOKIES_KEY).toString().contains("legacy-val"))
        }
        val upgradedDisk = Files.readString(legacyFile, StandardCharsets.UTF_8)
        assertTrue(upgradedDisk.contains("\"dpapi:v1:"))
        assertFalse(upgradedDisk.contains("legacy-val"))
    }

    @Test
    fun `shouldAutoCheckUpdates respects toggle mode and installed state and key is in allowlist`() {
        assertTrue(PluginManager.shouldAutoCheckUpdates(autoEnabled = true, pureLocalMode = false, installedCount = 2, savedRepoCount = 1))
        assertFalse(PluginManager.shouldAutoCheckUpdates(autoEnabled = false, pureLocalMode = false, installedCount = 2, savedRepoCount = 1))
        assertFalse(PluginManager.shouldAutoCheckUpdates(autoEnabled = true, pureLocalMode = true, installedCount = 2, savedRepoCount = 1))
        assertFalse(PluginManager.shouldAutoCheckUpdates(autoEnabled = true, pureLocalMode = false, installedCount = 0, savedRepoCount = 1))
        assertFalse(PluginManager.shouldAutoCheckUpdates(autoEnabled = true, pureLocalMode = false, installedCount = 2, savedRepoCount = 0))
        assertTrue(
            PluginManager.PREF_AUTO_CHECK_UPDATES in app.gamanga.desktop.data.backup.SettingsConfigCodec.ALLOWLIST_KEYS,
        )
    }

    @Test
    fun `sandbox policy skips local dns when proxied and cookie url check never triggers dns`() { runBlocking {
        PluginSandboxPolicy.clearDnsCacheForTest()
        var dnsCalls = 0
        val url = PluginSandboxPolicy.validateOutboundHttpUrl(
            rawUrl = "https://unresolvable-proxy-target.invalid/path",
            skipDnsForProxy = true,
            dnsResolver = { _ ->
                dnsCalls++
                throw IllegalStateException("should not resolve dns when proxied")
            },
        )
        assertEquals("https://unresolvable-proxy-target.invalid/path", url)
        assertEquals(0, dnsCalls)

        val cookieUrl = PluginSandboxPolicy.validateCookieTargetUrlSyntax("https://cookie-only.invalid/login")
        assertEquals("https://cookie-only.invalid/login", cookieUrl)
        assertEquals(0, dnsCalls)

        // Verify loopback literal is still blocked even when skipDnsForProxy=true.
        assertFailsWith<SecurityException> {
            PluginSandboxPolicy.validateOutboundHttpUrl(
                rawUrl = "http://127.0.0.1:8080/secret",
                skipDnsForProxy = true,
            )
        }
    } }

    @Test
    fun `resolveHostCached does not negative-cache timeouts and backfills slow successes`() {
        PluginSandboxPolicy.clearDnsCacheForTest()
        val gate = java.util.concurrent.CountDownLatch(1)
        val expected = arrayOf(java.net.InetAddress.getByName("93.184.216.34"))
        var calls = 0
        try {
            assertFailsWith<SecurityException> {
                PluginSandboxPolicy.resolveHostCached(
                    host = "slow-demo.example",
                    timeoutMs = 80L,
                    dnsLookup = {
                        calls++
                        gate.await(2, java.util.concurrent.TimeUnit.SECONDS)
                        expected
                    },
                )
            }
            // Let the slow lookup complete in background and backfill positive cache.
            gate.countDown()
            Thread.sleep(150L)
            val cached = PluginSandboxPolicy.resolveHostCached(
                host = "slow-demo.example",
                timeoutMs = 50L,
                dnsLookup = {
                    calls++
                    error("should hit backfilled positive cache")
                },
            )
            assertEquals("93.184.216.34", cached.first().hostAddress)
            assertEquals(1, calls)
        } finally {
            gate.countDown()
            PluginSandboxPolicy.clearDnsCacheForTest()
        }
        assertTrue(PluginSandboxPolicy.isPublicOrMultiTenantSuffix("pages.dev"))
        assertTrue(PluginSandboxPolicy.isPublicOrMultiTenantSuffix("com.cn"))
        assertFalse(PluginSandboxPolicy.isPublicOrMultiTenantSuffix("example.com"))
    }

    @Test
    fun `concurrent installFromScript for distinct plugins preserves all registry entries`() = runBlocking {
        val root = newTempDir()
        val registered = ConcurrentHashMap<SourceId, SourceAdapter>()
        val engine = PluginManagerEngine(
            rootDirProvider = { root },
            registerAdapter = { registered[it.id] = it },
            unregisterAdapter = { registered.remove(it) != null },
            clearGuard = {},
        )
        try {
            val installed = coroutineScope {
                listOf("par_alpha", "par_beta", "par_gamma").map { key ->
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        engine.installFromScript(
                            scriptSource = samplePluginScript(key = key, name = "Plugin $key"),
                            displayFileName = "$key.js",
                        )
                    }
                }.map { it.await() }
            }
            assertEquals(setOf("par_alpha", "par_beta", "par_gamma"), installed.map { it.key }.toSet())
            assertEquals(setOf("par_alpha", "par_beta", "par_gamma"), engine.plugins.value.map { it.key }.toSet())
            assertEquals(3, registered.size)
            val registryText = Files.readString(root.resolve("registry.json"), StandardCharsets.UTF_8)
            assertTrue(registryText.contains("\"par_alpha\""))
            assertTrue(registryText.contains("\"par_beta\""))
            assertTrue(registryText.contains("\"par_gamma\""))
        } finally {
            engine.closeAll()
        }
    }

    @Test
    fun `parseRepositoryIndex extracts dedicated flag and form metadata badges cleanly`() {
        val rawIndex = """
            [
              {
                "key": "g_sample_multi",
                "name": "Sample Multi",
                "version": "1.2.0",
                "fileName": "g-sample-multi.js",
                "category": "manga",
                "languages": ["zh-cn", "en", "multi"],
                "requiresBrowser": true,
                "requiresLogin": false,
                "nsfw": false,
                "dedicated": true,
                "tags": ["官方API", "多语言"]
              },
              {
                "key": "legacy_gallery",
                "name": "Legacy Gallery",
                "version": "1.0.0",
                "fileName": "legacy_gallery.js",
                "type": "gallery",
                "lang": "ja",
                "tags": ["NSFW", "login"]
              }
            ]
        """.trimIndent()
        val parsed = PluginManagerEngine.parseRepositoryIndex(rawIndex, "https://example.com/index.json")
        assertEquals(2, parsed.size)

        val first = parsed[0]
        assertTrue(first.isDedicated)
        assertEquals("漫画", first.category)
        assertEquals(listOf("CN", "EN", "多语言"), first.languages)
        assertTrue(first.requiresBrowser)
        assertFalse(first.requiresLogin)
        assertFalse(first.nsfw)

        val second = parsed[1]
        assertFalse(second.isDedicated)
        assertEquals("图库", second.category)
        assertEquals(listOf("JP"), second.languages)
        assertTrue(second.nsfw)
        assertTrue(second.requiresLogin)
    }
}
