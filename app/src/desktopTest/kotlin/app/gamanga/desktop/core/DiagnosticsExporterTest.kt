package app.gamanga.desktop.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsExporterTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("gamanga-diag-test")
    }

    @AfterTest
    fun teardown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `sanitizeText strips home paths, cookies, tickets and inline proxy credentials`() {
        val raw = """
            path1=C:\Users\alice\AppData\Local\Gamanga
            path2=/Users/alice/Documents/test
            Cookie: session_id=secret123; uid=42
            X-Image-Ticket: ticket-xyz-999
            X-API-Key: kavita-api-secret
            Proxy-Authorization: Basic dXNlcjpwYXNz
            Authorization: Bearer my-jwt-token
            {"cookie":"abc","token":"xyz","baseUrl":"https://example.com"}
            proxy=http://alice:superpass@127.0.0.1:7890
            url=https://site.test/api?token=abcd&apiKey=kavita-query-secret&auth_key=ak-secret&page=1
        """.trimIndent()

        val cleaned = sanitizeText(raw, userName = "alice", homeDir = """C:\Users\alice""")
        assertFalse(cleaned.contains("alice", ignoreCase = true))
        assertFalse(cleaned.contains("secret123"))
        assertFalse(cleaned.contains("ticket-xyz-999"))
        assertFalse(cleaned.contains("kavita-api-secret"))
        assertFalse(cleaned.contains("dXNlcjpwYXNz"))
        assertFalse(cleaned.contains("my-jwt-token"))
        assertFalse(cleaned.contains("superpass"))
        assertFalse(cleaned.contains("token=abcd"))
        assertFalse(cleaned.contains("kavita-query-secret"))
        assertFalse(cleaned.contains("ak-secret"))
        assertTrue(cleaned.contains("%USERPROFILE%"))
        assertTrue(cleaned.contains("https://example.com"))
        assertTrue(cleaned.contains("http://***@127.0.0.1:7890"))
    }

    @Test
    fun `readTailText truncates oversized files cleanly`() {
        val log = tempDir.resolve("big.log")
        val content = (1..200).joinToString("\n") { "line-$it-payload-1234567890" }
        Files.writeString(log, content)

        val tail = readTailText(log, maxBytes = 250)
        assertTrue(tail.startsWith("[truncated:"))
        assertTrue(tail.contains("line-200-payload-1234567890"))
        assertFalse(tail.contains("line-1-payload"))
    }

    @Test
    fun `exportZip writes sanitized summary, sources and logs`() {
        val dataDir = tempDir.resolve("data").also { Files.createDirectories(it) }
        val logDir = tempDir.resolve("logs").also { Files.createDirectories(it) }
        Files.writeString(
            dataDir.resolve("sources.json"),
            """{"KOMIIC":{"baseUrl":"https://komiic.com","cookie":"secret-cookie"}}""",
        )
        Files.writeString(
            logDir.resolve("gamanga.log"),
            "2026-12-08 I/Http: Cookie: sid=secret-val\n2026-12-08 I/App: dir=C:\\Users\\bob\\Gamanga\n",
        )
        Files.writeString(logDir.resolve("cef.log"), "cef ready\n")

        val dest = tempDir.resolve("out/diag.zip")
        val res = DiagnosticsExporter.exportZip(
            destZip = dest,
            context = DiagnosticsContext(
                version = "1.2.1",
                renderBackend = "Direct3D",
                proxyEnabled = true,
                proxyProtocol = "HTTP",
                shelfCount = 12,
                downloadedChapters = 34,
                pageCacheCount = 56,
                pageCacheBytes = 102400L,
                coverCount = 12,
                coverBytes = 20480L,
            ),
            dataDir = dataDir,
            logDir = logDir,
        )

        assertTrue(Files.isRegularFile(dest))
        assertTrue(res.sizeBytes > 0L)
        assertEquals(listOf("summary.txt", "sources-sanitized.json", "gamanga.log", "cef.log"), res.includedFiles)

        ZipFile(dest.toFile()).use { zf ->
            val srcJson = zf.getInputStream(zf.getEntry("sources-sanitized.json")).bufferedReader().readText()
            assertFalse(srcJson.contains("secret-cookie"))
            assertTrue(srcJson.contains("https://komiic.com"))

            val logTxt = zf.getInputStream(zf.getEntry("gamanga.log")).bufferedReader().readText()
            assertFalse(logTxt.contains("secret-val"))
            assertFalse(logTxt.contains("bob"))
            assertTrue(logTxt.contains("%USERPROFILE%"))

            val summary = zf.getInputStream(zf.getEntry("summary.txt")).bufferedReader().readText()
            assertTrue(summary.contains("version=1.2.1"))
            assertTrue(summary.contains("renderBackend=Direct3D"))
        }
    }
}
