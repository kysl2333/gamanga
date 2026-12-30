package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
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

        val resolved = CoverCache.resolve(cbzUri, SourceId.LOCAL)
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

        val resolved = CoverCache.resolve(fileUri, SourceId.LOCAL)
        assertNotNull(resolved)
        assertNotNull(CoverCache.localUri(fileUri))

        CoverCache.invalidate(fileUri)
        assertNull(CoverCache.localUri(fileUri))
        assertTrue("invalidate 绝不能删除原始本地文件", Files.isRegularFile(srcFile))

        // 重新缓存后测试 evictIfUnreferenced
        CoverCache.resolve(fileUri, SourceId.LOCAL)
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
                assertNotNull(CoverCache.resolve(uri, SourceId.LOCAL))
                assertNotNull(CoverCache.localUri(uri))
                return uri
            }

            val favUri = createCachedCover("fav-cover.png")
            val dlUri = createCachedCover("dl-cover.png")
            val localUri = createCachedCover("local-cover.png")
            val orphanUri = createCachedCover("orphan-cover.png")

            // 1. 仅收藏（未入书架）+ 阅读历史
            val favSource = SourceId.plugin("demo")
            val favId = favSource.mangaIdOf("fav-1")
            repo.setFavoriteForSourceManga(
                favSource,
                SourceManga("fav-1", "仅收藏作品", favUri),
                favorite = true,
            )
            repo.ensureReadingRows(favId, "仅收藏作品", favSource, "fav-1", favUri, "$favId#c1", "第1话", 0)
            repo.saveProgress(ReadingProgress(favId, "$favId#c1", 3, 20))

            // 2. 仅有下载记录（未入书架）+ 阅读历史
            val dlId = "komga:dl-1"
            repo.ensureReadingRows(dlId, "已下载作品", SourceId.KOMGA, "dl-1", dlUri, "$dlId#c1", "第1话", 0)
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
            repo.ensureReadingRows(localId, "本地书库作品", SourceId.LOCAL, "local-1", localUri, "$localId#c1", "第1话", 0)
            repo.saveProgress(ReadingProgress(localId, "$localId#c1", 1, 12))

            // 4. 仅阅读历史（无书架、无收藏、无下载、非本地、无浏览历史）
            val orphanId = favSource.mangaIdOf("orphan-1")
            repo.ensureReadingRows(orphanId, "孤立试读作品", favSource, "orphan-1", orphanUri, "$orphanId#c1", "第1话", 0)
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

    @Test
    fun `clearAll only removes cached img files in owned cache dir`() = runBlocking {
        val srcFile = tempDir.resolve("keep-cover.png")
        Files.write(srcFile, pngBytes(180, 240))
        val uri = srcFile.toUri().toString()
        assertNotNull(CoverCache.resolve(uri, SourceId.LOCAL))

        val unrelated = File(cacheDir, "user-note.txt")
        unrelated.writeText("do-not-delete")

        CoverCache.clearAll()
        assertNull(CoverCache.localUri(uri))
        assertTrue("非 .img 文件不应被 clearAll 误删", unrelated.isFile)
    }

    @Test
    fun `collectActiveCoverUrls preserves history covers even when history flow has no active collector`() = runBlocking {
        val driver = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver("jdbc:sqlite::memory:")
        app.gamanga.desktop.db.GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val db = app.gamanga.desktop.db.GamangaDatabase(driver)
        try {
            val repo = LibraryRepository(db)
            val histFile = tempDir.resolve("hist-cover.png")
            Files.write(histFile, pngBytes(120, 160))
            val histUri = histFile.toUri().toString()
            repo.ensureReadingRows(
                mangaId = "plugin:hist-1",
                title = "History Manga",
                source = SourceId.parse("plugin:demo") ?: SourceId.UNKNOWN,
                sourceMangaId = "hist-1",
                coverUrl = histUri,
                chapterId = "ch-1",
                chapterName = "Ch 1",
                chapterIndex = 0,
            )
            db.mangaQueries.upsertProgress(
                mangaId = "plugin:hist-1",
                chapterId = "ch-1",
                page = 2L,
                totalPages = 10L,
                updatedAt = System.currentTimeMillis(),
            )
            val active = CoverCache.collectActiveCoverUrls(repo, browseHistory = null, downloadManager = null)
            assertTrue("未订阅 history 流时仍应通过快照保留历史封面", histUri in active)
        } finally {
            driver.close()
        }
    }

    @Test
    fun `resolve decodes local and http covers exactly once including referer fallback`(): Unit = runBlocking {
        // 1) Local cover -> single Skia decode
        CoverCache.decodeAttemptCountForTest.set(0L)
        val srcFile = tempDir.resolve("single-decode-local.png")
        Files.write(srcFile, pngBytes(900, 1200))
        assertNotNull(CoverCache.resolve(srcFile.toUri().toString(), SourceId.LOCAL))
        assertEquals(1L, CoverCache.decodeAttemptCountForTest.get())

        // 2) HTTP cover returning valid PNG -> single Skia decode
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val validPng = pngBytes(800, 1000)
        val htmlErr = "<html><body>403 Forbidden</body></html>".toByteArray(Charsets.UTF_8)
        server.createContext("/ok.png") { e ->
            e.responseHeaders.add("Content-Type", "image/png")
            e.sendResponseHeaders(200, validPng.size.toLong())
            e.responseBody.use { it.write(validPng) }
            e.close()
        }
        server.createContext("/need-referer.png") { e ->
            val ref = e.requestHeaders.getFirst("Referer")
            if (ref.isNullOrBlank()) {
                e.responseHeaders.add("Content-Type", "text/html")
                e.sendResponseHeaders(200, htmlErr.size.toLong())
                e.responseBody.use { it.write(htmlErr) }
            } else {
                e.responseHeaders.add("Content-Type", "image/png")
                e.sendResponseHeaders(200, validPng.size.toLong())
                e.responseBody.use { it.write(validPng) }
            }
            e.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"

            CoverCache.decodeAttemptCountForTest.set(0L)
            val okResolved = CoverCache.resolve("$base/ok.png", SourceId.plugin("demo"))
            assertNotNull(okResolved)
            assertTrue(okResolved!!.startsWith("file:"))
            assertEquals("HTTP 封面应严格仅解码 1 次", 1L, CoverCache.decodeAttemptCountForTest.get())

            // HTML 错误响应在头部嗅探阶段直接被拦截，仅在带 Referer 回退拿到真实 PNG 时解码 1 次
            CoverCache.decodeAttemptCountForTest.set(0L)
            val fbResolved = CoverCache.resolve("$base/need-referer.png", SourceId.plugin("demo"))
            assertNotNull(fbResolved)
            assertTrue(fbResolved!!.startsWith("file:"))
            assertEquals("Referer 回退成功路径应严格仅解码 1 次", 1L, CoverCache.decodeAttemptCountForTest.get())

            // 非图像 ISOBMFF (MP4 ftypisom) 必须在头部嗅探阶段被拒收，不触发 Skia 解码
            val mp4Bytes = byteArrayOf(
                0x00, 0x00, 0x00, 0x18,
                'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
                'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
                0x00, 0x00, 0x02, 0x00,
            )
            server.createContext("/fake.mp4") { e ->
                e.responseHeaders.add("Content-Type", "video/mp4")
                e.sendResponseHeaders(200, mp4Bytes.size.toLong())
                e.responseBody.use { it.write(mp4Bytes) }
                e.close()
            }
            CoverCache.decodeAttemptCountForTest.set(0L)
            CoverCache.resolve("$base/fake.mp4", SourceId.plugin("demo"))
            assertEquals("非图像 ISOBMFF(ftypisom) 不应触发 Skia 解码", 0L, CoverCache.decodeAttemptCountForTest.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `http 429 retries politely once and resolve can skip raw fallback`(): Unit = runBlocking {
        app.gamanga.desktop.source.Http.clearImage429CooldownForTest()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val validPng = pngBytes(256, 360)
        val transient429Hits = java.util.concurrent.atomic.AtomicInteger(0)
        val hard429Hits = java.util.concurrent.atomic.AtomicInteger(0)
        server.createContext("/retry-429.png") { e ->
            if (transient429Hits.incrementAndGet() == 1) {
                e.responseHeaders.add("Retry-After", "1")
                e.sendResponseHeaders(429, 0)
                e.responseBody.close()
            } else {
                e.responseHeaders.add("Content-Type", "image/png")
                e.sendResponseHeaders(200, validPng.size.toLong())
                e.responseBody.use { it.write(validPng) }
            }
            e.close()
        }
        server.createContext("/hard-429.png") { e ->
            hard429Hits.incrementAndGet()
            e.responseHeaders.add("Retry-After", "30")
            e.sendResponseHeaders(429, 0)
            e.responseBody.close()
            e.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val recovered = CoverCache.resolve(
                "$base/retry-429.png",
                SourceId.plugin("demo"),
                fallbackToRawHttpOnFailure = false,
            )
            assertNotNull("短 Retry-After 429 应礼貌退避重试一次并落盘成功", recovered)
            assertTrue(recovered!!.startsWith("file:"))
            assertEquals(2, transient429Hits.get())

            app.gamanga.desktop.source.Http.clearImage429CooldownForTest()
            val failed = CoverCache.resolve(
                "$base/hard-429.png",
                SourceId.plugin("demo"),
                fallbackToRawHttpOnFailure = false,
            )
            assertNull("长 Retry-After 429 且关闭原始回退时应返回 null", failed)
        } finally {
            app.gamanga.desktop.source.Http.clearImage429CooldownForTest()
            server.stop(0)
        }
    }
}
