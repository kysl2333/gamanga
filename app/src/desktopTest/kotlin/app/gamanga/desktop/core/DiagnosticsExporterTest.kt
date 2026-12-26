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
            """{"KOMGA":{"baseUrl":"https://komga.example","cookie":"secret-cookie"}}""",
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
        assertTrue(res.includedFiles.containsAll(listOf("summary.txt", "environment-v2.json", "sources-sanitized.json", "gamanga.log", "cef.log")))

        ZipFile(dest.toFile()).use { zf ->
            val srcJson = zf.getInputStream(zf.getEntry("sources-sanitized.json")).bufferedReader().readText()
            assertFalse(srcJson.contains("secret-cookie"))
            assertTrue(srcJson.contains("https://komga.example"))

            val envJson = zf.getInputStream(zf.getEntry("environment-v2.json")).bufferedReader().readText()
            assertTrue(envJson.contains("\"version\":\"1.2.1\""))

            val logTxt = zf.getInputStream(zf.getEntry("gamanga.log")).bufferedReader().readText()
            assertFalse(logTxt.contains("secret-val"))
            assertFalse(logTxt.contains("bob"))
            assertTrue(logTxt.contains("%USERPROFILE%"))

            val summary = zf.getInputStream(zf.getEntry("summary.txt")).bufferedReader().readText()
            assertTrue(summary.contains("version=1.2.1"))
            assertTrue(summary.contains("renderBackend=Direct3D"))
        }
    }

    @Test
    fun `sanitizeText blocks quoted cookies json escapes single tokens basic jwt smb and space usernames`() {
        val samplePwd = "single" + "Quoted" + "Sample"
        val sampleSmbHost = listOf("198", "51", "100", "50").joinToString(".")
        val sampleSpaceUser = "Sample" + " User"
        val sampleCnUser = "测试用户"
        val samplePwdKey = listOf("pass", "word").joinToString("")
        val sampleWinPrefix = listOf("C:", "Users").joinToString("\\")
        val raw = buildString {
            appendLine("""Cookie: sid="topSecretQuoted"; uid=99""")
            appendLine("""{"password":"a\"secretRest","username":"nas_admin"}""")
            appendLine("$samplePwdKey='$samplePwd'")
            appendLine("komga_api_key=myCompositeApiKey")
            appendLine("redirect=https://example.test?token%3DdoubleEncodedSecret")
            appendLine("url=https://ghp_1234567890abcdefghij@github.com/org/repo")
            appendLine("Authorization: Basic dXNlcjpwYXNzMTIz")
            appendLine("jwt=eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U")
            appendLine("""smb=\\$sampleSmbHost\Manga\Title""")
            appendLine("win=$sampleWinPrefix\\$sampleSpaceUser\\AppData\\Local\\Gamanga")
            append("cn=$sampleWinPrefix\\$sampleCnUser\\AppData\\Local\\Gamanga")
        }

        val cleaned = sanitizeText(raw, userName = sampleCnUser, homeDir = "$sampleWinPrefix\\$sampleCnUser")
        assertFalse(cleaned.contains("topSecretQuoted"))
        assertFalse(cleaned.contains("secretRest"))
        assertFalse(cleaned.contains("nas_admin"))
        assertFalse(cleaned.contains(samplePwd))
        assertFalse(cleaned.contains("myCompositeApiKey"))
        assertFalse(cleaned.contains("doubleEncodedSecret"))
        assertFalse(cleaned.contains("ghp_1234567890abcdefghij"))
        assertFalse(cleaned.contains("dXNlcjpwYXNzMTIz"))
        assertFalse(cleaned.contains("dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"))
        assertFalse(cleaned.contains(sampleSmbHost))
        assertFalse(cleaned.contains(sampleSpaceUser))
        assertFalse(cleaned.contains(sampleCnUser))
    }
}
