package app.gamanga.desktop.data

import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScanIgnoreRulesTest {

    @Test
    fun `default exclusions match NAS and OS junk`() {
        val root = Paths.get("D:/Manga")
        val compiled = ScanIgnoreRules.compile(rawRules = "", defaultEnabled = true)
        assertTrue(compiled.errors.isEmpty())

        assertTrue(compiled.isIgnored(root, root.resolve("@eaDir")))
        assertTrue(compiled.isIgnored(root, root.resolve("Series/@eaDir/thumb.jpg")))
        assertTrue(compiled.isIgnored(root, root.resolve("#recycle")))
        assertTrue(compiled.isIgnored(root, root.resolve(".Trash-1000")))
        assertTrue(compiled.isIgnored(root, root.resolve("Series/Thumbs.db")))
        assertTrue(compiled.isIgnored(root, root.resolve("Series/desktop.ini")))
        assertTrue(compiled.isIgnored(root, root.resolve("ch1.cbz.part")))
        assertTrue(compiled.isIgnored(root, root.resolve("ch2.zip.crdownload")))
        assertTrue(compiled.isIgnored(root, root.resolve("ch3.tmp")))

        assertFalse(compiled.isIgnored(root, root.resolve("鬼灭之刃/第1话.cbz")))
    }

    @Test
    fun `default exclusions can be disabled`() {
        val root = Paths.get("D:/Manga")
        val compiled = ScanIgnoreRules.compile(rawRules = "", defaultEnabled = false)
        assertFalse(compiled.isIgnored(root, root.resolve("@eaDir")))
        assertFalse(compiled.isIgnored(root, root.resolve("Thumbs.db")))
        assertFalse(compiled.isIgnored(root, root.resolve("a.part")))
    }

    @Test
    fun `glob and regex rules match correctly`() {
        val root = Paths.get("D:/Manga")
        val raw = """
            # comment line
            *.bak
            draft/**
            vol_??
            regex:^_raw_\d+$
        """.trimIndent()
        val compiled = ScanIgnoreRules.compile(rawRules = raw, defaultEnabled = false)
        assertTrue(compiled.errors.isEmpty())

        assertTrue(compiled.isIgnored(root, root.resolve("book.cbz.bak")))
        assertTrue(compiled.isIgnored(root, root.resolve("draft/sub/ch1.cbz")))
        assertTrue(compiled.isIgnored(root, root.resolve("vol_01")))
        assertFalse(compiled.isIgnored(root, root.resolve("vol_100")))
        assertTrue(compiled.isIgnored(root, root.resolve("_raw_123")))
        assertFalse(compiled.isIgnored(root, root.resolve("_raw_abc")))
    }

    @Test
    fun `invalid regex and catastrophic ReDoS patterns are rejected`() {
        val raw = """
            regex:[unclosed
            regex:(a+)+
            regex:((a)+)+
            regex:(?:(a+))+
            regex:
            *.ok
        """.trimIndent()
        val compiled = ScanIgnoreRules.compile(rawRules = raw, defaultEnabled = false)
        assertTrue(compiled.errors.size >= 5)
        // 合法规则仍可编译生效
        val root = Paths.get("D:/Manga")
        assertTrue(compiled.isIgnored(root, root.resolve("test.ok")))
    }

    @Test
    fun `scanRoot relative rules match nested paths`() {
        val root = Paths.get("D:/Manga")
        val compiled = ScanIgnoreRules.compile(rawRules = "Series/raw/**", defaultEnabled = false)
        assertTrue(compiled.errors.isEmpty())
        assertTrue(compiled.isIgnored(root, root.resolve("Series/raw/ch1.cbz")))
        assertFalse(compiled.isIgnored(root, root.resolve("Series/ch1.cbz")))
    }
}
