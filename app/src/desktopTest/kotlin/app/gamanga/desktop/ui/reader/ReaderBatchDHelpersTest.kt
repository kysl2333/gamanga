package app.gamanga.desktop.ui.reader

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.PageImage
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaderBatchDHelpersTest {

    @Test
    fun `seekPageForFraction clamps boundaries and maps accurately`() {
        assertEquals(0, seekPageForFraction(0f, 0))
        assertEquals(0, seekPageForFraction(0.8f, 1))
        assertEquals(0, seekPageForFraction(-0.5f, 10))
        assertEquals(0, seekPageForFraction(0f, 10))
        assertEquals(5, seekPageForFraction(0.55f, 10))
        assertEquals(9, seekPageForFraction(1f, 10))
        assertEquals(9, seekPageForFraction(2f, 10))
    }

    @Test
    fun `buildScreenshotFileName strips invalid Windows characters`() {
        val name = buildScreenshotFileName("Re:Zero?/从零开始*", "第1话<测试>", "3-4", "png")
        assertFalse(name.contains(':'))
        assertFalse(name.contains('?'))
        assertFalse(name.contains('*'))
        assertFalse(name.contains('/'))
        assertFalse(name.contains('<'))
        assertFalse(name.contains('>'))
        assertTrue(name.endsWith(".png"))
    }

    @Test
    fun `composeTilesVertically and composeSpreadHorizontally combine dimensions`() {
        val bmpA = solidBitmap(120, 100)
        val bmpB = solidBitmap(120, 140)
        val stitchedV = composeTilesVertically(listOf(bmpA, bmpB))
        org.jetbrains.skia.Image.makeFromEncoded(stitchedV).use { img ->
            assertEquals(120, img.width)
            assertEquals(240, img.height)
        }

        val stitchedH = composeSpreadHorizontally(bmpA, bmpB)
        org.jetbrains.skia.Image.makeFromEncoded(stitchedH).use { img ->
            assertEquals(240, img.width)
            assertEquals(140, img.height)
        }
    }

    @Test
    fun `saveReaderScreenshot writes lossless local page and avoids overwrite`() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-shot-test")
        try {
            val srcFile = dir.resolve("src.png")
            Files.write(srcFile, composeTilesVertically(listOf(solidBitmap(80, 60))))
            val outDir = dir.resolve("shots")
            val page = PageImage(srcFile.toUri().toString(), mediaAccess = MediaAccess.TRUSTED_LOCAL)

            val first = saveReaderScreenshot("测试漫画", "第1话", "1", listOf(page), rtl = false, allowVerticalTiling = false, outputDir = outDir)
            assertTrue(first.isSuccess)
            val second = saveReaderScreenshot("测试漫画", "第1话", "1", listOf(page), rtl = false, allowVerticalTiling = false, outputDir = outDir)
            assertTrue(second.isSuccess)
            val p1 = first.getOrThrow()
            val p2 = second.getOrThrow()
            assertTrue(Files.exists(p1))
            assertTrue(Files.exists(p2))
            assertTrue(p1 != p2)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `resolveScreenshotDir reads preference and falls back to Pictures folder`() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        val repo = LibraryRepository(GamangaDatabase(driver))

        assertEquals(defaultScreenshotDir().toAbsolutePath().normalize(), resolveScreenshotDir(repo))

        val custom = Files.createTempDirectory("gamanga-shot-pref")
        try {
            repo.setPref(LibraryRepository.PREF_SCREENSHOT_DIR, custom.toString())
            assertEquals(custom.toAbsolutePath().normalize(), resolveScreenshotDir(repo))
        } finally {
            custom.toFile().deleteRecursively()
        }
    }

    private fun solidBitmap(width: Int, height: Int): ImageBitmap =
        org.jetbrains.skia.Surface.makeRasterN32Premul(width, height).use { surface ->
            surface.canvas.clear(org.jetbrains.skia.Color.makeARGB(255, 64, 128, 220))
            surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
        }
}
