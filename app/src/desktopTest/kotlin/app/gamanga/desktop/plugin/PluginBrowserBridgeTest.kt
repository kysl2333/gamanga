package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.core.webview.CookieCollectState
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.BrowserNavPacerConfig
import app.gamanga.desktop.source.BrowserNavPacerRegistry
import app.gamanga.desktop.source.SourceBrowserPolicy
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceRestrictedException
import app.gamanga.desktop.source.SourceRestrictionKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginBrowserBridgeTest {

    private class RecordingBrowserBackend(
        private val evalHandler: suspend (PluginBrowserEvalRequest) -> String? = { null },
        private val cookieHandler: suspend (String, Long) -> Map<String, String> = { _, _ -> emptyMap() },
        private val invokeBeforeNavigate: Boolean = true,
    ) : PluginBrowserBackend {
        val evalRequests = mutableListOf<PluginBrowserEvalRequest>()
        val cookieDomains = mutableListOf<String>()
        val cookieTimeouts = mutableListOf<Long>()

        override suspend fun evalJson(request: PluginBrowserEvalRequest): String? {
            evalRequests += request
            if (invokeBeforeNavigate) {
                request.beforeNavigate?.invoke()
            }
            return evalHandler(request)
        }

        override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> {
            cookieDomains += domain
            cookieTimeouts += timeoutMs
            return cookieHandler(domain, timeoutMs)
        }
    }

    @Test
    fun browserBridgeRejectsUnauthorizedPluginAndEmptyAllowlist(): Unit = runBlocking {
        val sourceId = SourceId.plugin("no_browser")
        val backend = RecordingBrowserBackend()
        val payloads = listOf(
            buildJsonObject {
                put("action", "open")
                put("url", "https://example.com/")
            },
            buildJsonObject {
                put("action", "eval")
                put("url", "https://example.com/")
                put("script", "({ok:true})")
            },
            buildJsonObject {
                put("action", "getCookies")
                put("domain", "example.com")
            },
        )

        for (payload in payloads) {
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = SourceBrowserPolicy(requiresBrowser = false, allowedDomains = setOf("example.com")),
                    limits = PluginSandboxLimits(),
                    payload = payload,
                    backend = backend,
                )
            }
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = SourceBrowserPolicy(requiresBrowser = true, allowedDomains = emptySet()),
                    limits = PluginSandboxLimits(),
                    payload = payload,
                    backend = backend,
                )
            }
            // 仅含单标签顶级域或通配符的白名单等同于空，必须阻断
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = SourceBrowserPolicy(requiresBrowser = true, allowedDomains = setOf("com", "*.example.com")),
                    limits = PluginSandboxLimits(),
                    payload = payload,
                    backend = backend,
                )
            }
        }
        assertTrue(backend.evalRequests.isEmpty(), "Unauthorized calls must never invoke browser backend")
        assertTrue(backend.cookieDomains.isEmpty(), "Unauthorized calls must never invoke cookie export")
    }

    @Test
    fun browserBridgeEnforcesDomainAllowlistAndCookieIsolation(): Unit = runBlocking {
        val allowed = setOf("example.com")

        // 合法域名与子域名放行（验证 validateCookieDomain 与 pacer 钳制）
        assertEquals("example.com", PluginBrowserBridge.validateCookieDomain("Example.COM.", allowed))
        assertEquals("m.example.com", PluginBrowserBridge.validateCookieDomain("m.example.com", allowed))

        // 后缀伪造、跨站、协议/路径/端口/IPv4/IPv6/通配/单标签顶级域必须拦截
        val badCookieDomains = listOf(
            "",
            "com",
            "*.example.com",
            "evil-example.com",
            "other.org",
            "https://example.com",
            "example.com/path",
            "example.com:443",
            "user@example.com",
            "[::1]",
            "2001:db8::1",
            listOf(127, 0, 0, 1).joinToString("."),
        )
        for (bad in badCookieDomains) {
            assertFailsWith<SecurityException>("Expected cookie domain block for $bad") {
                PluginBrowserBridge.validateCookieDomain(bad, allowed)
            }
        }

        // 未启动 CEF 时导出 Cookie 必须直接返回空表且不触发冷启动
        if (!CefRuntime.isStarted) {
            assertTrue(JcefPluginBrowserBackend.exportCookies("example.com", 500L).isEmpty())
            assertFalse(CefRuntime.isStarted, "exportCookies must not cold-start CEF")
        }

        // 限速配置钳制：防止恶意插件置零绕过频控
        val clamped = PluginBrowserBridge.sanitizePacerConfig(
            BrowserNavPacerConfig(minIntervalMs = 0L, jitterMaxMs = -5L, windowMs = 1L, maxPerWindow = 9999),
        )
        assertEquals(500L, clamped.minIntervalMs)
        assertEquals(0L, clamped.jitterMaxMs)
        assertEquals(10_000L, clamped.windowMs)
        assertEquals(60, clamped.maxPerWindow)
    }

    @Test
    fun browserBridgeBlocksGuardCooldownAndCrossDomainLanding(): Unit = runBlocking {
        val sourceId = SourceId.plugin("guarded_browser_test")
        SourceGuardRegistry.clear(sourceId)
        BrowserNavPacerRegistry.clearAllForTest()
        try {
            val policy = SourceBrowserPolicy(
                requiresBrowser = true,
                allowedDomains = setOf("localhost"),
            )
            val limits = PluginSandboxLimits(allowLoopbackForTest = true)

            // 1) open 落地 URL 跳转到白名单外域名必须拦截
            val redirectBackend = RecordingBrowserBackend(
                evalHandler = {
                    """{"url":"https://evil.invalid/phish","title":"Bad","html":"<html></html>"}"""
                },
            )
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "open")
                        put("url", "http://localhost:8080/start")
                    },
                    backend = redirectBackend,
                )
            }

            // 2) SourceGuardRegistry 熔断期拦截真实导航
            SourceGuardRegistry.report(sourceId, SourceRestrictionKind.LONG, waitSeconds = 60L)
            val guardedBackend = RecordingBrowserBackend(evalHandler = { """{"ok":true}""" })
            assertFailsWith<SourceRestrictedException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "eval")
                        put("url", "http://localhost:8080/page")
                        put("script", "({ok:true})")
                    },
                    backend = guardedBackend,
                )
            }

            // 3) expectHost 越出白名单必须拦截
            SourceGuardRegistry.clear(sourceId)
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "eval")
                        put("url", "http://localhost:8080/page")
                        put("script", "({ok:true})")
                        put("options", buildJsonObject { put("expectHost", "other.example.com") })
                    },
                    backend = guardedBackend,
                )
            }
            // 4) open 落地 URL 为空、缺失或非 JSON 时必须 fail-closed
            val emptyLandedBackend = RecordingBrowserBackend(
                evalHandler = { """{"url":"","title":"Empty","html":"<html></html>"}""" },
            )
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "open")
                        put("url", "http://localhost:8080/start")
                    },
                    backend = emptyLandedBackend,
                )
            }
            val invalidJsonBackend = RecordingBrowserBackend(evalHandler = { "not-json" })
            assertFailsWith<PluginExecutionException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "open")
                        put("url", "http://localhost:8080/start")
                    },
                    backend = invalidJsonBackend,
                )
            }

            // 5) reusePage=true 同页复用不触发 beforeNavigate 时，SourceGuardRegistry 熔断依然必须阻断
            SourceGuardRegistry.report(sourceId, SourceRestrictionKind.LONG, waitSeconds = 60L)
            val reuseBackend = RecordingBrowserBackend(
                evalHandler = { """{"ok":true}""" },
                invokeBeforeNavigate = false,
            )
            assertFailsWith<SourceRestrictedException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "eval")
                        put("url", "http://localhost:8080/page")
                        put("script", "({ok:true})")
                        put("options", buildJsonObject { put("reusePage", true) })
                    },
                    backend = reuseBackend,
                )
            }
            assertTrue(reuseBackend.evalRequests.isEmpty(), "Guarded reusePage call must be blocked before backend")
        } finally {
            SourceGuardRegistry.clear(sourceId)
            BrowserNavPacerRegistry.clearAllForTest()
        }
    }

    @Test
    fun browserBridgeValidatesScriptBoundsActionsOptionsAndExpectHostNarrowing(): Unit = runBlocking {
        val sourceId = SourceId.plugin("bounds_browser_test")
        val policy = SourceBrowserPolicy(
            requiresBrowser = true,
            allowedDomains = setOf("localhost", "sub.localhost"),
        )
        val limits = PluginSandboxLimits(allowLoopbackForTest = true)
        val backend = RecordingBrowserBackend(evalHandler = { """{"ok":true}""" })

        try {
            // 空脚本与超长脚本拦截
            assertFailsWith<PluginExecutionException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "eval")
                        put("url", "http://localhost:8080/p")
                        put("script", "   ")
                    },
                    backend = backend,
                )
            }
            assertFailsWith<SecurityException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject {
                        put("action", "eval")
                        put("url", "http://localhost:8080/p")
                        put("script", "a".repeat(PluginBrowserBridge.MAX_BROWSER_SCRIPT_CHARS + 1))
                    },
                    backend = backend,
                )
            }

            // 非法 action 拦截
            assertFailsWith<PluginExecutionException> {
                PluginBrowserBridge.dispatch(
                    sourceId = sourceId,
                    browserPolicy = policy,
                    limits = limits,
                    payload = buildJsonObject { put("action", "unknown") },
                    backend = backend,
                )
            }

            // lane/timeoutMs/settleMs/stableRounds 越界钳制 + expectHost 显式收窄 allowedHostAliases
            PluginBrowserBridge.dispatch(
                sourceId = sourceId,
                browserPolicy = policy,
                limits = limits,
                payload = buildJsonObject {
                    put("action", "eval")
                    put("url", "http://localhost:8080/p")
                    put("script", "({ok:true})")
                    put(
                        "options",
                        buildJsonObject {
                            put("lane", 99)
                            put("timeoutMs", 1L)
                            put("settleMs", 999_999L)
                            put("stableRoundsRequired", 99)
                            put("expectHost", "localhost")
                        },
                    )
                },
                backend = backend,
            )
            val req = backend.evalRequests.last()
            assertEquals(1, req.lane)
            assertEquals(PluginBrowserBridge.MIN_TIMEOUT_MS, req.timeoutMs)
            assertEquals(PluginBrowserBridge.MAX_SETTLE_MS, req.settleMs)
            assertEquals(PluginBrowserBridge.MAX_STABLE_ROUNDS, req.stableRoundsRequired)
            assertEquals("localhost", req.expectHost)
            assertTrue(req.allowedHostAliases.isEmpty(), "Explicit expectHost must narrow allowedHostAliases to empty")

            // 显式声明更窄的 browserAllowedDomains 时不得隐式并入 domainHints
            val narrowManifest = JsPluginSourceAdapter.parseManifest(
                buildJsonObject {
                    put("key", "narrow_browser")
                    put("name", "Narrow")
                    put("url", "https://cdn.other.example.com")
                    put(
                        "capabilities",
                        buildJsonObject {
                            put("requiresBrowser", true)
                            put("matchDomainHints", JsonArray(listOf(JsonPrimitive("cdn.other.example.com"))))
                            put("browserAllowedDomains", JsonArray(listOf(JsonPrimitive("app.example.com"))))
                        },
                    )
                },
            )
            assertEquals(setOf("app.example.com"), narrowManifest.capabilities.browser.allowedDomains)

            // CookieCollectState 超时后迟到回调不泄漏、不篡改已返回快照
            val collector = CookieCollectState()
            assertTrue(collector.onVisit("a", "1", 0, 2))
            val snap = collector.awaitSnapshotCancellable(30L)
            assertEquals(mapOf("a" to "1"), snap)
            assertFalse(collector.onVisit("late", "2", 1, 2), "Late callback after close must return false")
            assertEquals(mapOf("a" to "1"), snap)
        } finally {
            SourceGuardRegistry.clear(sourceId)
            BrowserNavPacerRegistry.clearAllForTest()
        }
    }

    @Test
    fun nativeFfmEndToEndBrowserPluginRoundtripAndRegistryGate(): Unit = runBlocking {
        assertTrue(NativePluginBridge.isAvailable(), "gamanga_plugin_core.dll must be available")
        BrowserNavPacerRegistry.clearAllForTest()

        // 验证 localhost 可解析，供 allowLoopbackForTest 端到端闭环使用
        assertTrue(InetAddress.getAllByName("localhost").isNotEmpty())

        val stubBackend = RecordingBrowserBackend(
            evalHandler = { req ->
                when {
                    req.url.endsWith("/list") -> {
                        """{"url":"http://localhost:18080/list","title":"List","html":"<div class=\"item\"><a href=\"/c/42\">Browser Comic</a></div>"}"""
                    }
                    req.url.endsWith("/ep/1") -> {
                        """{"images":["https://cdn.example.com/p1.webp","https://cdn.example.com/p2.webp"]}"""
                    }
                    else -> null
                }
            },
            cookieHandler = { _, _ -> mapOf("sid" to "tok_abc") },
        )

        val script = """
            class BrowserDemoSource extends ComicSource {
              name = "Browser Demo";
              key = "browser_demo";
              version = "1.0.0";
              url = "http://localhost:18080";
              capabilities = {
                requiresBrowser: true,
                strictGuard: true,
                browserAllowedDomains: ["localhost"],
                navPacer: { minIntervalMs: 500, jitterMaxMs: 0, windowMs: 60000, maxPerWindow: 20 }
              };
              search = {
                load: async (kw, options, page) => {
                  const snap = await Browser.open("http://localhost:18080/list", { settleMs: 100 });
                  const doc = new HtmlDocument(snap.html);
                  const a = doc.querySelector(".item a");
                  const cookies = await Browser.getCookies("localhost", { timeoutMs: 1200 });
                  return {
                    comics: [{
                      id: "42",
                      title: a.text + ":" + (cookies.sid || ""),
                      cover: "https://cdn.example.com/cover.jpg"
                    }],
                    maxPage: 1
                  };
                }
              };
              comic = {
                loadInfo: async (id) => ({
                  id,
                  title: "Browser Comic",
                  cover: "https://cdn.example.com/cover.jpg",
                  chapters: { "1": "Ch 1" }
                }),
                loadEp: async (comicId, epId) => {
                  const data = await Browser.eval(
                    "http://localhost:18080/ep/" + epId,
                    "window.__PAGES__",
                    { evaluateOnce: true, lane: 1, reusePage: true }
                  );
                  return { images: data.images };
                }
              };
            }
            new BrowserDemoSource();
        """.trimIndent()

        var adapter: JsPluginSourceAdapter? = null
        try {
            adapter = JsPluginSourceAdapter.load(
                scriptSource = script,
                limits = PluginSandboxLimits(allowLoopbackForTest = true),
                browserBackend = stubBackend,
            )
            assertTrue(adapter.capabilities.browser.requiresBrowser)
            assertTrue(adapter.capabilities.guardEnabled)
            assertEquals(500L, adapter.capabilities.browser.navPacerConfig?.minIntervalMs)

            assertFalse(SourceRegistry.hasBrowserRequiredSource())
            SourceRegistry.registerDynamic(adapter)
            assertTrue(SourceRegistry.hasBrowserRequiredSource())

            val searchResults = adapter.search("demo")
            assertEquals(1, searchResults.size)
            assertEquals("Browser Comic:tok_abc", searchResults[0].title)
            assertEquals(listOf("localhost"), stubBackend.cookieDomains)
            assertEquals(listOf(1200L), stubBackend.cookieTimeouts)

            val pages = adapter.pages(JsPluginSourceAdapter.encodeChapterId("42", "1"))
            assertEquals(2, pages.size)
            assertEquals("https://cdn.example.com/p1.webp", pages[0].url)

            val evalReq = stubBackend.evalRequests.last()
            assertTrue(evalReq.evaluateOnce)
            assertEquals(1, evalReq.lane)
            assertTrue(evalReq.reusePage)
        } finally {
            adapter?.let {
                SourceRegistry.unregisterDynamic(it.id)
                SourceGuardRegistry.clear(it.id)
                it.close()
            }
            BrowserNavPacerRegistry.clearAllForTest()
        }

        assertFalse(SourceRegistry.hasBrowserRequiredSource())
        assertEquals(0L, NativePluginBridge.liveAllocs(), "Native FFI allocations must return to zero")
    }

    @Test
    fun imageFallbackSkipsStage2bOnSlowStage2aFailureAndBacksOff() = runBlocking {
        var fakeNowMs = 1_000L
        var solveCalls = 0
        var fetchImageCalls = 0
        val seenSolveTimeouts = mutableListOf<Long>()
        var solveBehavior: () -> PluginChallengeSolveResult = {
            fakeNowMs += 3_000L
            PluginChallengeSolveResult(solved = false, cookies = emptyMap())
        }
        val backend = object : PluginBrowserBackend {
            override fun isRuntimeAvailable(): Boolean = true
            override suspend fun evalJson(request: PluginBrowserEvalRequest): String? = null
            override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> = emptyMap()
            override suspend fun solveChallenge(
                url: String,
                expectHost: String,
                timeoutMs: Long,
            ): PluginChallengeSolveResult {
                solveCalls++
                seenSolveTimeouts += timeoutMs
                return solveBehavior()
            }
            override suspend fun fetchImageBytesThroughBrowser(
                url: String,
                headers: Map<String, String>,
                expectHost: String,
                timeoutMs: Long,
                allowLoopbackForTest: Boolean,
            ): ByteArray? {
                fetchImageCalls++
                return byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            }
        }
        val fallback = PluginImageBrowserFallback(
            backend = backend,
            allowLoopbackForTest = true,
            nanoTimeProvider = { fakeNowMs * 1_000_000L },
        )

        // Slow Stage 2a failure (>= 2s, unsolved, no cookies) skips Stage 2b and starts 30s cooldown.
        val first = fallback.fetchBytes("http://127.0.0.1:18081/c.jpg", emptyMap(), null, isCover = true)
        assertEquals(null, first)
        assertEquals(1, solveCalls)
        assertEquals(0, fetchImageCalls)

        // Within 30s cooldown: no backend call.
        fakeNowMs += 20_000L
        assertEquals(null, fallback.fetchBytes("http://127.0.0.1:18081/c.jpg", emptyMap(), null, isCover = true))
        assertEquals(1, solveCalls)

        // After 30s cooldown: second slow failure escalates cooldown to 60s.
        fakeNowMs += 15_000L
        assertEquals(null, fallback.fetchBytes("http://127.0.0.1:18081/c.jpg", emptyMap(), null, isCover = true))
        assertEquals(2, solveCalls)
        assertEquals(0, fetchImageCalls)

        // At +45s (< 60s): still cooling down.
        fakeNowMs += 45_000L
        assertEquals(null, fallback.fetchBytes("http://127.0.0.1:18081/c.jpg", emptyMap(), null, isCover = true))
        assertEquals(2, solveCalls)

        // After 60s: fast return allows Stage 2b, success clears streak.
        fakeNowMs += 20_000L
        solveBehavior = {
            fakeNowMs += 200L
            PluginChallengeSolveResult(solved = false, cookies = emptyMap())
        }
        val recovered = fallback.fetchBytes("http://127.0.0.1:18081/c.jpg", emptyMap(), null, isCover = true)
        assertTrue(recovered != null && recovered.isNotEmpty())
        assertEquals(3, solveCalls)
        assertEquals(1, fetchImageCalls)
        assertEquals(listOf(8_000L, 8_000L, 8_000L), seenSolveTimeouts)

        // Non-cover image uses 12s timeout and consecutive failures cap cooldown at 300s.
        solveBehavior = {
            fakeNowMs += 3_000L
            PluginChallengeSolveResult(solved = false, cookies = emptyMap())
        }
        val expectedCooldowns = listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L)
        for ((idx, expectedCd) in expectedCooldowns.withIndex()) {
            assertEquals(null, fallback.fetchBytes("http://127.0.0.1:18081/p$idx.jpg", emptyMap(), null, isCover = false))
            assertEquals(12_000L, seenSolveTimeouts.last())
            val callsBefore = solveCalls
            fakeNowMs += expectedCd - 5_000L
            assertEquals(null, fallback.fetchBytes("http://127.0.0.1:18081/p$idx.jpg", emptyMap(), null, isCover = false))
            assertEquals(callsBefore, solveCalls, "Must remain in cooldown at ${expectedCd - 5_000L}ms (step $idx)")
            fakeNowMs += 6_000L
        }
    }

    @Test
    fun probeFastFailStateDetectsTerminalMainFrameErrorOnly() {
        val errorState = app.gamanga.desktop.core.webview.BrowserUiState(
            url = "about:blank",
            isLoading = false,
            mainFrameLoadError = "ERR_CONNECTION_CLOSED",
            mainFrameErrorUrl = "https://img.example.org/cover.jpg",
            loadErrorSeq = 2L,
        )
        assertTrue(
            app.gamanga.desktop.source.isProbeFastFailState(
                errorState,
                baselineErrorSeq = 1L,
                targetUrl = "https://img.example.org/other.jpg",
            ),
        )
        assertTrue(
            app.gamanga.desktop.source.isProbeFastFailState(
                errorState.copy(url = "chrome-error://chromewebdata/"),
                baselineErrorSeq = 1L,
                targetUrl = "https://img.example.org/cover.jpg",
            ),
        )
        // Cross-host stale error, old error seq, active loading, empty error, or valid landed URL must not fast-fail.
        assertFalse(
            app.gamanga.desktop.source.isProbeFastFailState(
                errorState,
                baselineErrorSeq = 1L,
                targetUrl = "https://other.example.net/page",
            ),
        )
        assertFalse(app.gamanga.desktop.source.isProbeFastFailState(errorState, baselineErrorSeq = 2L))
        assertFalse(app.gamanga.desktop.source.isProbeFastFailState(errorState.copy(isLoading = true), baselineErrorSeq = 1L))
        assertFalse(app.gamanga.desktop.source.isProbeFastFailState(errorState.copy(mainFrameLoadError = null), baselineErrorSeq = 1L))
        assertFalse(
            app.gamanga.desktop.source.isProbeFastFailState(
                errorState.copy(url = "https://example.org/ok"),
                baselineErrorSeq = 1L,
            ),
        )
    }

    @Test
    fun cookieCollectStatePreservesDomainPathAndHttpOnlyAndSkipsColdStart() = runBlocking {
        val collector = app.gamanga.desktop.core.webview.CookieCollectState()
        collector.onVisitDetailed(
            app.gamanga.desktop.core.webview.ExportedCefCookie(
                name = "edge_id",
                value = "val1",
                domain = ".Example.ORG.",
                path = "/",
                secure = true,
                httpOnly = true,
            ),
            count = 0,
            total = 2,
        )
        collector.onVisitDetailed(
            app.gamanga.desktop.core.webview.ExportedCefCookie(
                name = "prefs",
                value = "v2",
                domain = "api.example.org",
                path = "/v1",
                secure = false,
                httpOnly = false,
            ),
            count = 1,
            total = 2,
        )
        val collected = collector.awaitDetailedSnapshotCancellable(500L)
        assertEquals(2, collected.size)
        assertEquals("example.org", collected[0].domain)
        assertTrue(collected[0].httpOnly)
        assertEquals(true, collected[0].secure)
        assertEquals("api.example.org", collected[1].domain)
        assertEquals("/v1", collected[1].path)
        assertFalse(collected[1].httpOnly)

        // Zero cold-start when CEF is not started.
        if (!CefRuntime.isStarted) {
            assertTrue(app.gamanga.desktop.core.webview.exportCefCookiesDetailed("example.org", 200L).isEmpty())
            assertEquals(null, app.gamanga.desktop.core.webview.observedCefUserAgent())
        }
    }
}
