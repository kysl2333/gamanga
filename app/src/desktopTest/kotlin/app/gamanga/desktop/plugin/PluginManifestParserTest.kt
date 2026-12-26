package app.gamanga.desktop.plugin

import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceRateLimitSpec
import app.gamanga.desktop.source.TokenBucketPolicy
import app.gamanga.desktop.source.isBrowserChallengeError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginManifestParserTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun parseObj(raw: String): JsonObject = json.parseToJsonElement(raw) as JsonObject

    @Test
    fun `parseRateLimitSpec falls back to default plugin rate limits when omitted`() {
        val spec = PluginManifestParser.parseRateLimitSpec(null)
        assertEquals(SourceCapabilities.DEFAULT_PLUGIN_RATE_LIMIT, spec)
    }

    @Test
    fun `parseRateLimitSpec clamps extreme values and rejects NaN or Infinity`() {
        val obj = parseObj(
            """
            {
              "api": {
                "capacity": 999.0,
                "refillPerSec": 0.01,
                "minJitterMs": -50,
                "maxJitterMs": 99999
              },
              "cover": {
                "capacity": "NaN",
                "refillPerSec": "Infinity",
                "minJitterMs": "500.7",
                "maxJitterMs": "100.2"
              },
              "image": {
                "capacity": 6.5,
                "refillPerSec": 3.5,
                "minJitterMs": 20,
                "maxJitterMs": 80
              }
            }
            """.trimIndent(),
        )
        val spec = PluginManifestParser.parseRateLimitSpec(obj)
        val defaults = SourceCapabilities.DEFAULT_PLUGIN_RATE_LIMIT

        val api = requireNotNull(spec.api)
        assertEquals(20.0, api.capacity)
        assertEquals(0.2, api.refillPerSec)
        assertEquals(0L, api.minJitterMs)
        assertEquals(3_000L, api.maxJitterMs)

        val cover = requireNotNull(spec.cover)
        assertEquals(requireNotNull(defaults.cover).capacity, cover.capacity)
        assertEquals(requireNotNull(defaults.cover).refillPerSec, cover.refillPerSec)
        assertEquals(500L, cover.minJitterMs)
        assertEquals(500L, cover.maxJitterMs)

        val image = requireNotNull(spec.image)
        assertEquals(6.5, image.capacity)
        assertEquals(3.5, image.refillPerSec)
        assertEquals(20L, image.minJitterMs)
        assertEquals(80L, image.maxJitterMs)
    }

    @Test
    fun `parseCapabilities with strictGuard always chooses stricter rate limit bounds`() {
        val capsObj = parseObj(
            """
            {
              "strictGuard": true,
              "rateLimit": {
                "api": { "capacity": 15.0, "refillPerSec": 8.0, "minJitterMs": 10, "maxJitterMs": 20 }
              }
            }
            """.trimIndent(),
        )
        val caps = PluginManifestParser.parseCapabilities(
            capsObj = capsObj,
            hasSearch = true,
            hasAccount = false,
            pluginUrl = "https://example.org",
        )
        val strictApi = requireNotNull(SourceCapabilities.STRICT_GUARD_PRESET.rateLimit.api)
        val effectiveApi = requireNotNull(caps.rateLimit.api)
        assertTrue(caps.guardEnabled)
        assertEquals(strictApi.capacity, effectiveApi.capacity)
        assertEquals(strictApi.refillPerSec, effectiveApi.refillPerSec)
        assertEquals(strictApi.minJitterMs, effectiveApi.minJitterMs)
        assertEquals(strictApi.maxJitterMs, effectiveApi.maxJitterMs)
    }

    @Test
    fun `parseManifest preserves search option trailing dash and detail web url scope`() {
        val manifestObj = parseObj(
            """
            {
              "key": "demo_src",
              "name": "Demo",
              "version": "1.0.0",
              "siteUrl": "https://comics.example.org/",
              "hasSearch": true,
              "hasComic": true,
              "searchOptionList": [
                {
                  "label": "排序",
                  "options": ["-默认", "latest-最新"]
                }
              ]
            }
            """.trimIndent(),
        )
        val manifest = PluginManifestParser.parseManifest(manifestObj)
        assertEquals("demo_src", manifest.key)
        assertEquals(1, manifest.searchOptions.size)
        val choices = manifest.searchOptions.first().choices
        assertEquals("", choices[0].value)
        assertEquals("默认", choices[0].label)
        assertEquals("latest", choices[1].value)
        assertEquals("最新", choices[1].label)

        val resolved = PluginManifestParser.resolveDetailWebUrl(
            baseUrl = "https://comics.example.org",
            explicitUrl = "",
            mangaId = "12345",
            visitedHtmlUrls = listOf(
                "https://ads.other-domain.net/banner",
                "https://comics.example.org/api/v1/info",
                "https://comics.example.org/manga/12345",
            ),
        )
        assertEquals("https://comics.example.org/manga/12345", resolved)
        assertNotNull(manifest.capabilities.rateLimit.api)
    }

    @Test
    fun `isBrowserChallengeError detects shields without matching ordinary HTTP or cooldown errors`() {
        assertTrue(isBrowserChallengeError("目标站点返回浏览器人机验证页"))
        assertTrue(isBrowserChallengeError("Cloudflare Turnstile verification required"))
        assertTrue(isBrowserChallengeError("HTTP 403 Forbidden (cf-ray: 12345)"))
        assertTrue(isBrowserChallengeError("503 Service Unavailable - Just a moment..."))
        assertTrue(isBrowserChallengeError("DDoS-Guard checking your browser"))

        assertFalse(isBrowserChallengeError(null))
        assertFalse(isBrowserChallengeError("   "))
        assertFalse(isBrowserChallengeError("HTTP 403"))
        assertFalse(isBrowserChallengeError("HTTP 403 Forbidden"))
        assertFalse(isBrowserChallengeError("HTTP 404 Not Found"))
        assertFalse(isBrowserChallengeError("HTTP 503"))
        assertFalse(isBrowserChallengeError("503 Service Unavailable"))
        assertFalse(isBrowserChallengeError("源站请求过于频繁，已暂停约 60 秒"))
        assertFalse(isBrowserChallengeError("插件请求超时，请检查代理"))
    }

    @Test
    fun `inferPluginGroupKind preserves compound group labels as UNKNOWN`() {
        assertEquals(ChapterKind.VOLUME, PluginManifestParser.inferPluginGroupKind("单行本"))
        assertEquals(ChapterKind.EXTRA, PluginManifestParser.inferPluginGroupKind("番外"))
        assertEquals(ChapterKind.CHAPTER, PluginManifestParser.inferPluginGroupKind("连载"))
        assertEquals(ChapterKind.UNKNOWN, PluginManifestParser.inferPluginGroupKind("Volume 1 - EN"))
        assertEquals(ChapterKind.UNKNOWN, PluginManifestParser.inferPluginGroupKind("No Volume - PT-BR"))
    }

    @Test
    fun `parseManifest accountSchema keeps safe relative login path and rejects unsafe urls`() {
        val safeManifest = PluginManifestParser.parseManifest(
            parseObj(
                """
                {
                  "key": "auth_ok",
                  "name": "AuthOk",
                  "siteUrl": "https://comics.example.org",
                  "hasAccount": true,
                  "accountSchema": {
                    "loginWithWebview": { "url": "/login" }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertEquals("/login", safeManifest.accountSchema?.loginWithWebview?.url)

        val unsafeManifest = PluginManifestParser.parseManifest(
            parseObj(
                """
                {
                  "key": "auth_bad",
                  "name": "AuthBad",
                  "siteUrl": "https://comics.example.org",
                  "hasAccount": true,
                  "accountSchema": {
                    "loginWithWebview": { "url": "//evil.example/login" }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNull(unsafeManifest.accountSchema?.loginWithWebview)

        val scriptManifest = PluginManifestParser.parseManifest(
            parseObj(
                """
                {
                  "key": "auth_js",
                  "name": "AuthJs",
                  "siteUrl": "https://comics.example.org",
                  "hasAccount": true,
                  "accountSchema": {
                    "loginWithWebview": { "url": "/login.js" }
                  }
                }
                """.trimIndent(),
            ),
        )
        assertNull(scriptManifest.accountSchema?.loginWithWebview)
    }

    @Test
    fun `TokenBucketPolicy rejects non-finite values and withStrictGuard preserves stricter bounds`() {
        assertFailsWith<IllegalArgumentException> {
            TokenBucketPolicy(capacity = Double.NaN, refillPerSec = 1.0)
        }
        assertFailsWith<IllegalArgumentException> {
            TokenBucketPolicy(capacity = 2.0, refillPerSec = Double.POSITIVE_INFINITY)
        }
        val stricter = SourceCapabilities(
            rateLimit = SourceRateLimitSpec(
                api = TokenBucketPolicy(capacity = 1.0, refillPerSec = 0.5, minJitterMs = 200L, maxJitterMs = 500L),
            ),
        ).withStrictGuard()
        val effectiveApi = requireNotNull(stricter.rateLimit.api)
        assertEquals(1.0, effectiveApi.capacity)
        assertEquals(0.5, effectiveApi.refillPerSec)
        assertEquals(200L, effectiveApi.minJitterMs)
        assertEquals(500L, effectiveApi.maxJitterMs)
    }

    @Test
    fun `sanitizePluginHeaders strips hop-by-hop and control-char headers`() {
        val cleaned = PluginImagePipeline.sanitizePluginHeaders(
            mapOf(
                "Referer" to "https://comics.example.org/",
                "Host" to "evil.example",
                "Transfer-Encoding" to "chunked",
                "X-Bad\r\nKey" to "v",
                "X-Bad-Val" to "ok\ninjected",
                "   " to "blank-key",
                "X-Custom" to "safe-value",
            ),
        )
        assertEquals(
            mapOf(
                "Referer" to "https://comics.example.org/",
                "X-Custom" to "safe-value",
            ),
            cleaned,
        )
    }
}
