package app.gamanga.desktop.source

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmbLibraryConnectorTest {

    @Test
    fun `normalizeSmbUncPath supports unc, slash, smb scheme and rejects malformed strings`() {
        assertEquals("""\\192.168.1.10\comics\manga""", SmbLibraryConnector.normalizeSmbUncPath("smb://192.168.1.10/comics/manga/"))
        assertEquals("""\\nas-box\share""", SmbLibraryConnector.normalizeSmbUncPath(" //nas-box/share/ "))
        assertEquals("""\\192.168.1.10\comics""", SmbLibraryConnector.normalizeSmbUncPath(""""\\192.168.1.10\comics\"""""))

        assertNull(SmbLibraryConnector.normalizeSmbUncPath(""))
        assertNull(SmbLibraryConnector.normalizeSmbUncPath("""\\onlyhost"""))
        assertNull(SmbLibraryConnector.normalizeSmbUncPath("""D:\Local\Manga"""))
    }

    @Test
    fun `extractSmbShareRoot and isUncPath identify share roots accurately`() {
        assertEquals("""\\192.168.1.10\comics""", SmbLibraryConnector.extractSmbShareRoot("smb://192.168.1.10/comics/a/b"))
        assertTrue(SmbLibraryConnector.isUncPath(Paths.get("""\\192.168.1.10\comics\a""")))
        assertFalse(SmbLibraryConnector.isUncPath(Paths.get("""D:\comics\a""")))
        assertFalse(SmbLibraryConnector.isUncPath(null))
    }

    @Test
    fun `normalizeSmbHostOnly and parseNetViewSharesOutput handle IP, host, and Windows share listings`() {
        assertEquals("192.168.1.10", SmbLibraryConnector.normalizeSmbHostOnly("192.168.1.10"))
        assertEquals("192.168.1.10", SmbLibraryConnector.normalizeSmbHostOnly("smb://192.168.1.10/"))
        assertEquals("nas-server", SmbLibraryConnector.normalizeSmbHostOnly("""\\nas-server\"""))
        assertNull(SmbLibraryConnector.normalizeSmbHostOnly("""\\192.168.1.10\comics"""))

        val sampleView = """
            共享资源在 \\192.168.1.10 上

            共享名       类型  用途     注释
            -------------------------------------------------------------------------------
            Comics       Disk
            资料盘       磁盘           NAS Manga
            ADMIN$       Disk           Remote Admin
            IPC$         IPC            Remote IPC
            命令成功完成。
        """.trimIndent()
        val shares = SmbLibraryConnector.parseNetViewSharesOutput("192.168.1.10", sampleView)
        assertEquals(listOf("Comics", "资料盘"), shares.map { it.name })
        assertEquals(listOf("""\\192.168.1.10\Comics""", """\\192.168.1.10\资料盘"""), shares.map { it.uncPath })

        val sampleNetUse = """
            OK           R:        \\nas-demo\Comics         Microsoft Windows Network
            OK           V:        \\nas-demo\漫画库         Microsoft Windows Network
                                   \\192.168.1.10\IPC$       Microsoft Windows Network
        """.trimIndent()
        val mapped = SmbLibraryConnector.parseNetUseOutput(sampleNetUse)
        assertEquals(2, mapped.size)
        assertEquals("R:" to """\\nas-demo\Comics""", mapped[0].localDrive to mapped[0].remoteUnc)
    }

    @Test
    fun `decodeWindowsCommandOutput decodes GBK and UTF-8 Chinese share names without replacement chars`() {
        val gbkSample = """
            OK           R:        \\nas-demo\Comics         Microsoft Windows Network
            OK           V:        \\nas-demo\共享盘A        Microsoft Windows Network
            OK           W:        \\nas-demo\漫画库         Microsoft Windows Network
            OK           Y:        \\nas-demo\资料盘         Microsoft Windows Network
        """.trimIndent()
        val gbkDecoded = SmbLibraryConnector.decodeWindowsCommandOutput(gbkSample.toByteArray(Charset.forName("GBK")))
        assertFalse('\uFFFD' in gbkDecoded)
        val parsedGbk = SmbLibraryConnector.parseNetUseOutput(gbkDecoded)
        assertEquals(
            listOf(
                "R:" to """\\nas-demo\Comics""",
                "V:" to """\\nas-demo\共享盘A""",
                "W:" to """\\nas-demo\漫画库""",
                "Y:" to """\\nas-demo\资料盘""",
            ),
            parsedGbk.map { it.localDrive to it.remoteUnc },
        )

        val utf8Decoded = SmbLibraryConnector.decodeWindowsCommandOutput(gbkSample.toByteArray(StandardCharsets.UTF_8))
        assertFalse('\uFFFD' in utf8Decoded)
        assertEquals(4, SmbLibraryConnector.parseNetUseOutput(utf8Decoded).size)
    }

    @Test
    fun `parseNetUseOutput keeps disconnected drives and share names with spaces`() {
        val sample = """
            不可用       R:        \\nas-demo\My Comics      Microsoft Windows Network
            Unavailable  W:        \\nas-demo\影音           Microsoft Windows Network
            OK           X:        \\nas-demo\GAGA_temp      Microsoft Windows Network
        """.trimIndent()
        val parsed = SmbLibraryConnector.parseNetUseOutput(sample)
        assertEquals(
            listOf(
                "R:" to """\\nas-demo\My Comics""",
                "W:" to """\\nas-demo\影音""",
                "X:" to """\\nas-demo\GAGA_temp""",
            ),
            parsed.map { it.localDrive to it.remoteUnc },
        )
    }
}
