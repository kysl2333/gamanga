package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.PageCache
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.Sources
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 源配置化：`sources.json` 的读取/归一化/回落与自建源装配规则。
 */
class SourceConfigTest {

    private lateinit var tmp: File

    @BeforeTest
    fun setUp() {
        SourceConfig.reset()
        tmp = kotlin.io.path.createTempDirectory("gamanga-srcconf").toFile()
    }

    @AfterTest
    fun tearDown() {
        SourceConfig.reset()
        Sources.rebuild()
        PageCache.clear()
        tmp.deleteRecursively()
    }

    private fun write(text: String): File = File(tmp, "sources.json").apply { writeText(text) }

    @Test
    fun `no file means empty defaults`() {
        SourceConfig.load(File(tmp, "missing.json"))
        assertEquals("", SourceConfig.baseUrl(SourceId.KOMGA))
        assertEquals("", SourceConfig.baseUrl(SourceId.KAVITA))
        assertEquals("", SourceConfig.baseUrl(SourceId.OPDS))
        assertTrue(SourceConfig.loaded)
    }

    @Test
    fun `file overrides base url and strips trailing slash`() {
        SourceConfig.load(write("""{ "KOMGA": { "baseUrl": "https://komga.example/" } }"""))
        assertEquals("https://komga.example", SourceConfig.baseUrl(SourceId.KOMGA))
        assertEquals("", SourceConfig.baseUrl(SourceId.KAVITA))
    }

    @Test
    fun `scheme is added when hand-edited without it`() {
        SourceConfig.load(write("""{ "OPDS": { "baseUrl": "opds.example.org" } }"""))
        assertEquals("https://opds.example.org", SourceConfig.baseUrl(SourceId.OPDS))
    }

    @Test
    fun `blank field falls back to empty defaults`() {
        SourceConfig.load(
            write(
                """
                { "KOMGA": { "baseUrl": "  ", "backupBaseUrls": [], "apiBaseUrls": [""], "userAgent": "" } }
                """.trimIndent()
            )
        )
        val e = SourceConfig.effective(SourceId.KOMGA)
        assertEquals("", e.baseUrl)
        assertEquals(emptyList(), e.backupBaseUrls)
        assertEquals(emptyList(), e.apiBaseUrls)
        assertNull(SourceConfig.userAgent(SourceId.KOMGA))
    }

    @Test
    fun `backup bases accept both array and comma separated string`() {
        SourceConfig.load(
            write(
                """
                {
                  "KOMGA": {
                    "baseUrl": "https://komga.example",
                    "backupBaseUrls": ["https://b1.example", "https://b2.example/", "https://b1.example"]
                  },
                  "OPDS": { "backupBaseUrls": "https://a.example.com, https://b.example.com" }
                }
                """.trimIndent()
            )
        )
        assertEquals(listOf("https://b1.example", "https://b2.example"), SourceConfig.effective(SourceId.KOMGA).backupBaseUrls)
        assertEquals(listOf("https://a.example.com", "https://b.example.com"), SourceConfig.effective(SourceId.OPDS).backupBaseUrls)
        assertEquals(
            listOf("https://komga.example", "https://b1.example", "https://b2.example"),
            SourceConfig.bases(SourceId.KOMGA),
        )
    }

    @Test
    fun `api bases fall back to site base when not configured`() {
        SourceConfig.load(write("""{ "KOMGA": { "baseUrl": "https://komga.example" } }"""))
        assertEquals(listOf("https://komga.example"), SourceConfig.apiBaseUrls(SourceId.KOMGA))

        val demo = SourceId.plugin("demo")
        SourceConfig.load(
            write(
                """
                {
                  "plugin:demo": {
                    "baseUrl": "https://site.example",
                    "apiBaseUrls": ["https://api1.example", "https://api2.example"]
                  }
                }
                """.trimIndent()
            )
        )
        assertEquals("https://site.example", SourceConfig.baseUrl(demo))
        assertEquals(listOf("https://api1.example", "https://api2.example"), SourceConfig.apiBaseUrls(demo))
        assertEquals("https://api1.example", SourceConfig.apiBaseUrl(demo))
    }

    @Test
    fun `comment keys are ignored while plugin and self hosted entries load`() {
        SourceConfig.load(
            write(
                """
                {
                  "_comment": "手写注释",
                  "KOMGA": { "baseUrl": "https://komga.local" },
                  "plugin:demo": { "baseUrl": "https://demo.example" }
                }
                """.trimIndent()
            )
        )
        assertEquals("https://komga.local", SourceConfig.baseUrl(SourceId.KOMGA))
        assertEquals("https://demo.example", SourceConfig.baseUrl(SourceId.plugin("demo")))
    }

    @Test
    fun `broken json keeps defaults instead of crashing`() {
        SourceConfig.load(write("""{ "KOMGA": { "baseUrl": } """))
        assertEquals("", SourceConfig.baseUrl(SourceId.KOMGA))
        SourceConfig.load(write("""{ "KOMGA": { "baseUrl": 42, "backupBaseUrls": 7 } }"""))
        assertEquals("", SourceConfig.baseUrl(SourceId.KOMGA))
        assertEquals(emptyList(), SourceConfig.effective(SourceId.KOMGA).backupBaseUrls)
    }

    @Test
    fun `save then load round trip`() {
        val file = File(tmp, "sources.json")
        SourceConfig.save(
            mapOf(
                SourceId.KOMGA to SourceEndpoint(
                    baseUrl = "https://komga.example/",
                    backupBaseUrls = listOf("https://backup.example"),
                    userAgent = "MyUA/1.0",
                ),
            ),
            to = file,
        )
        val text = file.readText()
        assertTrue(text.contains("\"KOMGA\""), "配置要落地成可读 JSON：$text")
        assertTrue(text.contains("https://komga.example"), "结尾斜杠要被归一化掉：$text")
        assertFalse(text.contains("KAVITA"), "没设置的源不该写进文件：$text")

        SourceConfig.reset()
        SourceConfig.load(file)
        val e = SourceConfig.effective(SourceId.KOMGA)
        assertEquals("https://komga.example", e.baseUrl)
        assertEquals(listOf("https://backup.example"), e.backupBaseUrls)
        assertEquals("MyUA/1.0", e.userAgent)
        assertEquals("MyUA/1.0", SourceConfig.userAgent(SourceId.KOMGA))
        assertEquals("komga.example", SourceConfig.domain(SourceId.KOMGA))
    }

    @Test
    fun `saving all-empty config writes empty object`() {
        val file = File(tmp, "sources.json")
        SourceConfig.save(mapOf(SourceId.KOMGA to SourceEndpoint()), to = file)
        assertEquals("{}\n", file.readText())
        assertEquals("", SourceConfig.baseUrl(SourceId.KOMGA))
    }

    @Test
    fun `domain follows configured base and drops port`() {
        assertEquals("", SourceConfig.domain(SourceId.KAVITA))
        SourceConfig.load(write("""{ "KAVITA": { "baseUrl": "http://kavita.mirror:5000" } }"""))
        assertEquals("kavita.mirror", SourceConfig.domain(SourceId.KAVITA))
    }

    @Test
    fun `save takes effect immediately and rebuilds self hosted adapters`() {
        val file = File(tmp, "sources.json")
        SourceConfig.loadOnce(File(tmp, "missing.json"))
        assertNull(Sources.of(SourceId.KOMGA))

        val normalized = SourceConfig.save(
            mapOf(SourceId.KOMGA to SourceEndpoint(baseUrl = "http://127.0.0.1:25600")),
            to = file,
        )
        assertEquals("http://127.0.0.1:25600", normalized[SourceId.KOMGA]?.baseUrl)
        val first = Sources.of(SourceId.KOMGA)
        assertNotNull(first)

        SourceConfig.save(
            mapOf(SourceId.KOMGA to SourceEndpoint(baseUrl = "http://127.0.0.1:25601")),
            to = file,
        )
        assertEquals("http://127.0.0.1:25601", SourceConfig.baseUrl(SourceId.KOMGA))
        assertEquals("127.0.0.1", SourceConfig.domain(SourceId.KOMGA))
        assertNotSame(first, Sources.of(SourceId.KOMGA), "保存后必须重建适配器，否则请求还打旧地址")
    }

    @Test
    fun `save clears page cache so old-domain image urls are not reused`() {
        val file = File(tmp, "sources.json")
        val chapterId = "123|456|slug"
        PageCache.put(SourceId.KOMGA, chapterId, listOf(PageImage("https://old.example/1.jpg")))
        assertNotNull(PageCache.get(SourceId.KOMGA, chapterId))

        SourceConfig.save(
            mapOf(SourceId.KOMGA to SourceEndpoint(baseUrl = "http://127.0.0.1:25600")),
            to = file,
        )
        assertNull(PageCache.get(SourceId.KOMGA, chapterId))
    }

    @Test
    fun `blank list entries do not count as configured`() {
        assertTrue(SourceEndpoint(backupBaseUrls = listOf("", " "), apiBaseUrls = listOf("")).isEmpty)
        assertFalse(SourceEndpoint(backupBaseUrls = listOf("https://x.com")).isEmpty)
    }

    @Test
    fun `loadOnce reads the file only once`() {
        val a = File(tmp, "a.json").apply { writeText("""{ "KOMGA": { "baseUrl": "https://a.example" } }""") }
        val b = File(tmp, "b.json").apply { writeText("""{ "KOMGA": { "baseUrl": "https://b.example" } }""") }
        SourceConfig.loadOnce(a)
        assertEquals("https://a.example", SourceConfig.baseUrl(SourceId.KOMGA))
        SourceConfig.loadOnce(b)
        assertEquals("https://a.example", SourceConfig.baseUrl(SourceId.KOMGA))
    }

    @Test
    fun `path templates normalize valid entries and reject invalid ones`() {
        val file = File(tmp, "sources.json")
        val demo = SourceId.plugin("demo")
        SourceConfig.save(
            mapOf(
                demo to SourceEndpoint(
                    paths = mapOf(
                        "search" to "find?q={kw}",
                        "detail" to "/book/{id}",
                        "chapter" to "/../escape/{chapter}",
                        "api" to "https://evil.example/api",
                        "unknown" to "/ignored",
                    ),
                ),
            ),
            to = file,
        )
        val p = SourceConfig.paths(demo)
        assertEquals("/find?q={kw}", p["search"])
        assertEquals("/book/{id}", p["detail"])
        assertFalse("chapter" in p)
        assertFalse("api" in p)
        assertFalse("unknown" in p)
    }

    @Test
    fun `render path replaces only given vars`() {
        assertEquals("/s/%E6%B5%8B", renderPath("/s/{kw}", mapOf("kw" to "%E6%B5%8B")))
        assertEquals(
            "/manga/x/y",
            renderPath("/manga/{manga}/{chapter}", mapOf("manga" to "x", "chapter" to "y")),
        )
        assertEquals("/x/{unknown}", renderPath("/x/{unknown}", mapOf("kw" to "a")))
    }

    @Test
    fun `paths survive save and load round trip`() {
        val file = File(tmp, "sources.json")
        val demo = SourceId.plugin("demo")
        SourceConfig.save(
            mapOf(
                demo to SourceEndpoint(
                    paths = mapOf("search" to "/find/{kw}", "detail" to "/book/{id}"),
                ),
            ),
            to = file,
        )
        val text = file.readText()
        assertTrue(text.contains("\"paths\""), "paths 要落地成可读 JSON：$text")
        SourceConfig.reset()
        SourceConfig.load(file)
        assertEquals("/find/{kw}", SourceConfig.paths(demo)["search"])
        assertEquals("/book/{id}", SourceConfig.paths(demo)["detail"])
    }

    @Test
    fun `normalize helpers`() {
        assertEquals("", normalizeBase("   "))
        assertEquals("https://a.com", normalizeBase(" a.com/// "))
        assertEquals("http://a.com", normalizeBase("http://a.com/"))
        assertEquals(listOf("https://a.com", "https://b.com"), normalizeBases(listOf("a.com", "", " b.com ", "a.com")))
        assertEquals("www.example.com", hostOf("https://www.example.com/comic/x?y=1"))
        assertEquals("demo.example", hostOf("https://DEMO.example/api/query"))
    }

    @Test
    fun `self hosted secrets are encrypted on disk and legacy plaintext still decodes`() {
        val file = File(tmp, "sources.json")
        val beforeRev = SourceConfig.revision.value
        val fixtureKey = listOf("fixture", "komga", "k1").joinToString("-")
        val fixturePass = listOf("fixture", "basic", "p1").joinToString("-")
        SourceConfig.save(
            mapOf(
                SourceId.KOMGA to SourceEndpoint(
                    baseUrl = "http://127.0.0.1:25600",
                    apiKey = fixtureKey,
                    username = "reader",
                    password = fixturePass,
                ),
            ),
            to = file,
        )
        assertTrue(SourceConfig.revision.value > beforeRev, "保存配置应递增 revision 通知书库浏览器刷新")
        val rawText = file.readText()
        assertFalse(rawText.contains(fixtureKey), "apiKey 落盘不得为明文")
        assertFalse(rawText.contains(fixturePass), "password 落盘不得为明文")
        assertTrue(rawText.contains("dpapi:v1:"), "Windows 下敏感凭据应带 dpapi:v1: 前缀")

        SourceConfig.reset()
        SourceConfig.load(file)
        assertEquals(fixtureKey, SourceConfig.effective(SourceId.KOMGA).apiKey)
        assertEquals(fixturePass, SourceConfig.effective(SourceId.KOMGA).password)

        val legacyKey = listOf("legacy", "plain", "k1").joinToString("-")
        val legacyPass = listOf("legacy", "plain", "p1").joinToString("-")
        val legacy = write(
            """{ "KOMGA": { "baseUrl": "http://127.0.0.1:25600", "apiKey": "$legacyKey", "password": "$legacyPass" } }"""
        )
        SourceConfig.load(legacy)
        assertEquals(legacyKey, SourceConfig.effective(SourceId.KOMGA).apiKey)
        assertEquals(legacyPass, SourceConfig.effective(SourceId.KOMGA).password)
    }

    @Test
    fun `validateEndpointUrl supports lan http ipv6 and opds query while rejecting invalid urls`() {
        assertEquals("http://192.168.1.10:25600", SourceConfig.validateEndpointUrl(SourceId.KOMGA, "http://192.168.1.10:25600/").getOrThrow())
        assertEquals("http://[::1]:8080/komga", SourceConfig.validateEndpointUrl(SourceId.KOMGA, "http://[::1]:8080/komga/").getOrThrow())
        assertEquals(
            "https://opds.example.com/feed?token=abc",
            SourceConfig.validateEndpointUrl(SourceId.OPDS, "https://opds.example.com/feed?token=abc").getOrThrow(),
        )
        assertEquals(
            "https://opds.example.com/feed?path=/books/",
            SourceConfig.validateEndpointUrl(SourceId.OPDS, "https://opds.example.com/feed?path=/books/").getOrThrow(),
        )

        assertTrue(SourceConfig.validateEndpointUrl(SourceId.KOMGA, "http://127.0.0.1:25600?extra=1").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.KOMGA, "http://127.0.0.1:25600?").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.KOMGA, "http://127.0.0.1:25600#").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.KAVITA, "http://127.0.0.1:5000?a=1").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.KOMGA, "http://user:pass@127.0.0.1:25600").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.OPDS, "https://opds.example.com/feed#frag").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.OPDS, "ftp://opds.example.com/feed").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.OPDS, "ftp:8080/feed").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.OPDS, "javascript:123").isFailure)
        assertTrue(SourceConfig.validateEndpointUrl(SourceId.KOMGA, "   ").isFailure)
    }

    @Test
    fun `assembled adapters mount configured self hosted sources and omit blank ones`() {
        val file = File(tmp, "sources.json")
        SourceConfig.save(
            mapOf(
                SourceId.KOMGA to SourceEndpoint(baseUrl = "http://127.0.0.1:25600", apiKey = "k-1"),
                SourceId.KAVITA to SourceEndpoint(baseUrl = "http://127.0.0.1:5000", apiKey = "kv-1"),
                SourceId.OPDS to SourceEndpoint(baseUrl = "https://opds.example.com/feed"),
            ),
            to = file,
        )
        val ids = Sources.assembleConfiguredAdapters().map { it.delegate.id }.toSet()
        assertEquals(setOf(SourceId.KOMGA, SourceId.KAVITA, SourceId.OPDS), ids)
        assertEquals(mapOf("X-API-Key" to "k-1"), SourceConfig.authHeaders(SourceId.KOMGA))
        assertEquals(mapOf("x-api-key" to "kv-1"), SourceConfig.authHeaders(SourceId.KAVITA))
    }
}
