package app.gamanga.desktop.data

import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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

    @Test
    fun `path fingerprint ignores excluded junk files and detects same-count content changes`() {
        val root = Files.createTempDirectory("gamanga-fp-ignore")
        try {
            val mangaDir = root.resolve("SampleSeries")
            val ch1 = mangaDir.resolve("ch1")
            Files.createDirectories(ch1)
            val page1 = ch1.resolve("001.png")
            Files.write(page1, byteArrayOf(1, 2, 3, 4))

            val rules = ScanIgnoreRules.compile(rawRules = "*.bak", defaultEnabled = true)
            val fpBefore = LocalLibraryTransfer.computePathFingerprint(mangaDir, rules, root)
            assertNotNull(fpBefore)

            // Adding ignored junk should not change fingerprint or trigger rescan
            Files.write(ch1.resolve("Thumbs.db"), byteArrayOf(9, 9))
            Files.write(mangaDir.resolve("temp.cbz.part"), byteArrayOf(8, 8))
            Files.write(mangaDir.resolve("old.bak"), byteArrayOf(7, 7))
            val fpWithJunk = LocalLibraryTransfer.computePathFingerprint(mangaDir, rules, root)
            assertEquals(fpBefore, fpWithJunk)
            assertFalse(
                LocalLibraryTransfer.needsDeepRescan(
                    path = mangaDir,
                    recordedChapters = 1,
                    ignoreRules = rules,
                    scanRoot = root,
                    previousFingerprint = fpBefore,
                    currentFingerprint = fpWithJunk,
                )
            )

            // Replacing a real page with different size (still 1 chapter) must trigger deep rescan
            Files.write(page1, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
            val fpAfterReplace = LocalLibraryTransfer.computePathFingerprint(mangaDir, rules, root)
            assertNotNull(fpAfterReplace)
            assertNotEquals(fpBefore, fpAfterReplace)
            assertTrue(
                LocalLibraryTransfer.needsDeepRescan(
                    path = mangaDir,
                    recordedChapters = 1,
                    ignoreRules = rules,
                    scanRoot = root,
                    previousFingerprint = fpBefore,
                    currentFingerprint = fpAfterReplace,
                )
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
