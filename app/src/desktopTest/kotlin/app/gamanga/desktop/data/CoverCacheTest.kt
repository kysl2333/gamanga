package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class CoverCacheTest {

    private lateinit var tempDir: Path
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("gamanga-cover-cache-test-")
        cacheDir = tempDir.resolve("covers").toFile().apply { mkdirs() }
        CoverCache.overrideDirForTest = cacheDir
    }

    @After
    fun tearDown() {
        CoverCache.overrideDirForTest = null
        tempDir.toFile().deleteRecursively()
    }

    private fun pngBytes(w: Int, h: Int): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        g.color = Color(0x33, 0x66, 0x99)
        g.fillRect(0, 0, w, h)
        g.dispose()
        return ByteArrayOutputStream().use { out ->
            ImageIO.write(img, "png", out)
            out.toByteArray()
        }
    }

    @Test
    fun `cbz archive cover is cached to local SSD thumbnail and survives without re-reading archive`() = runBlocking {
        val cbz = tempDir.resolve("vol01.cbz")
        ZipOutputStream(Files.newOutputStream(cbz)).use { zos ->
            zos.putNextEntry(ZipEntry("001.png"))
            zos.write(pngBytes(900, 1200))
            zos.closeEntry()
        }
        val cbzUri = LocalArchiveImageReader.buildUri(cbz, "001.png")
        assertNull("未缓存前 localUri 应返回 null", CoverCache.localUri(cbzUri))

        val resolved = CoverCache.resolve(cbzUri, SourceType.LOCAL)
        assertNotNull(resolved)
        assertTrue("resolve 后应返回缓存目录内的 file URI", resolved!!.startsWith("file:"))

        val cachedUri = CoverCache.localUri(cbzUri)
        assertEquals(resolved, cachedUri)

        val cachedFile = File(URI(cachedUri!!))
        assertTrue(cachedFile.isFile)
        assertTrue(cachedFile.toPath().toAbsolutePath().normalize().startsWith(cacheDir.toPath().toAbsolutePath().normalize()))

        // 确认超大封面已按 COVER_MAX_SIDE 缩放为紧凑缩略图
        val decoded = ImageCache.decodeSkiaImage(cachedFile.readBytes())
        decoded.use { img ->
            assertTrue("长边应 <= COVER_MAX_SIDE (${ImageCache.COVER_MAX_SIDE})，实际=${img.width}x${img.height}",
                maxOf(img.width, img.height) <= ImageCache.COVER_MAX_SIDE)
        }
    }

    @Test
    fun `invalidate and evictIfUnreferenced only remove derived cache files and never delete original file`() = runBlocking {
        val srcFile = tempDir.resolve("cover.png")
        Files.write(srcFile, pngBytes(240, 320))
        val fileUri = srcFile.toUri().toString()

        val resolved = CoverCache.resolve(fileUri, SourceType.LOCAL)
        assertNotNull(resolved)
        assertNotNull(CoverCache.localUri(fileUri))

        CoverCache.invalidate(fileUri)
        assertNull(CoverCache.localUri(fileUri))
        assertTrue("invalidate 绝不能删除原始本地文件", Files.isRegularFile(srcFile))

        // 重新缓存后测试 evictIfUnreferenced
        CoverCache.resolve(fileUri, SourceType.LOCAL)
        assertNotNull(CoverCache.localUri(fileUri))
        val removed = CoverCache.evictIfUnreferenced(listOf(fileUri), activeUrls = emptySet())
        assertEquals(1, removed)
        assertNull(CoverCache.localUri(fileUri))
        assertTrue("evictIfUnreferenced 绝不能删除原始本地文件", Files.isRegularFile(srcFile))
    }

    @Test
    fun `deleting last history keeps covers referenced by favorites downloads or local library and evicts unreferenced`() = runBlocking {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        try {
            GamangaDatabase.Schema.create(driver)
            val db = GamangaDatabase(driver)
            val repo = LibraryRepository(db)
            val browseHistory = BrowseHistoryStore(repo)

            suspend fun createCachedCover(name: String): String {
                val src = tempDir.resolve(name)
                Files.write(src, pngBytes(180, 240))
                val uri = src.toUri().toString()
                assertNotNull(CoverCache.resolve(uri, SourceType.LOCAL))
                assertNotNull(CoverCache.localUri(uri))
                return uri
            }

            val favUri = createCachedCover("fav-cover.png")
            val dlUri = createCachedCover("dl-cover.png")
            val localUri = createCachedCover("local-cover.png")
            val orphanUri = createCachedCover("orphan-cover.png")

            // 1. 仅收藏（未入书架）+ 阅读历史
            val favId = "komiic:fav-1"
            repo.setFavoriteForSourceManga(
                SourceType.KOMIIC,
                SourceManga("fav-1", "仅收藏作品", favUri),
                favorite = true,
            )
            repo.ensureReadingRows(favId, "仅收藏作品", SourceType.KOMIIC, "fav-1", favUri, "$favId#c1", "第1话", 0)
            repo.saveProgress(ReadingProgress(favId, "$favId#c1", 3, 20))

            // 2. 仅有下载记录（未入书架）+ 阅读历史
            val dlId = "komga:dl-1"
            repo.ensureReadingRows(dlId, "已下载作品", SourceType.KOMGA, "dl-1", dlUri, "$dlId#c1", "第1话", 0)
            repo.saveProgress(ReadingProgress(dlId, "$dlId#c1", 2, 18))
            db.downloadQueries.upsertDownload(
                id = "$dlId#c1",
                mangaId = dlId,
                chapterId = "c1",
                name = "第1话",
                pageCount = 18L,
                downloadedPages = 18L,
                status = "COMPLETED",
                error = null,
                totalBytes = 2048L,
                updatedAt = 1000L,
                createdAt = 1000L,
            )

            // 3. 本地书库（未入书架）+ 阅读历史
            val localId = "local:local-1"
            repo.ensureReadingRows(localId, "本地书库作品", SourceType.LOCAL, "local-1", localUri, "$localId#c1", "第1话", 0)
            repo.saveProgress(ReadingProgress(localId, "$localId#c1", 1, 12))

            // 4. 仅阅读历史（无书架、无收藏、无下载、非本地、无浏览历史）
            val orphanId = "komiic:orphan-1"
            repo.ensureReadingRows(orphanId, "孤立试读作品", SourceType.KOMIIC, "orphan-1", orphanUri, "$orphanId#c1", "第1话", 0)
            repo.saveProgress(ReadingProgress(orphanId, "$orphanId#c1", 0, 10))

            withTimeout(2_000) {
                repo.favoriteItems.first { items -> items.any { it.entry.id == favId } }
                repo.mangaMetadata.first { it.size >= 4 }
            }

            // 删除全部阅读历史后回收无引用封面
            repo.clearAllProgress()
            withTimeout(2_000) { repo.history.first { it.isEmpty() } }

            val active = CoverCache.collectActiveCoverUrls(repo, browseHistory)
            assertTrue("仅收藏作品删除最后一条历史后封面应仍在活跃集合中", favUri in active)
            assertTrue("有下载记录的作品封面应仍在活跃集合中", dlUri in active)
            assertTrue("本地书库作品封面应仍在活跃集合中", localUri in active)
            assertFalse("无任何引用的作品封面不应留在活跃集合中", orphanUri in active)

            val removed = CoverCache.evictIfUnreferenced(listOf(favUri, dlUri, localUri, orphanUri), active)
            assertEquals(1, removed)
            assertNotNull("仅收藏作品封面不应被回收", CoverCache.localUri(favUri))
            assertNotNull("已下载作品封面不应被回收", CoverCache.localUri(dlUri))
            assertNotNull("本地书库作品封面不应被回收", CoverCache.localUri(localUri))
            assertNull("无引用的派生封面应被正常回收", CoverCache.localUri(orphanUri))
        } finally {
            driver.close()
        }
    }
}
