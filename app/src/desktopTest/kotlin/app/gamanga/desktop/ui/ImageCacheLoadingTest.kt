package app.gamanga.desktop.ui

import androidx.compose.ui.graphics.toComposeImageBitmap
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.MediaRoute
import app.gamanga.desktop.source.routeMediaRef
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Before
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class ImageCacheLoadingTest {
    private val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=")
    private var prevDiskCacheDir: Path? = null
    private var tempDiskCacheDir: Path? = null

    @Before
    fun isolateCaches() {
        prevDiskCacheDir = PageDiskCache.dirOverride
        tempDiskCacheDir = Files.createTempDirectory("gamanga-image-cache-loading-")
        PageDiskCache.dirOverride = tempDiskCacheDir
        ImageCache.clearAllForTest()
    }

    @After
    fun restoreCaches() {
        ImageCache.clearAllForTest()
        PageDiskCache.dirOverride = prevDiskCacheDir
        tempDiskCacheDir?.toFile()?.deleteRecursively()
        tempDiskCacheDir = null
    }

    @Test
    fun `image body must respect timeout after headers arrive`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        val release = CountDownLatch(1)
        server.createContext("/stalled") { e ->
            runCatching {
                e.sendResponseHeaders(200, png.size.toLong())
                e.responseBody.write(png, 0, 1)
                e.responseBody.flush()
                release.await(3, TimeUnit.SECONDS)
                e.responseBody.write(png, 1, png.size - 1)
            }
            e.close()
        }
        server.start()
        try {
            val started = System.nanoTime()
            val result = runCatching { Http.getImageBytes("http://127.0.0.1:${server.address.port}/stalled", emptyMap(), timeoutSeconds = 1) }
            val elapsed = (System.nanoTime() - started) / 1_000_000
            println("stalled image body: elapsed=${elapsed}ms failed=${result.isFailure}")
            assertTrue(result.isFailure, "响应头到达后图片正文卡住也必须超时，不能一直转圈")
            assertTrue(elapsed < 2300, "完整传输应受1秒超时约束，实际${elapsed}ms")
        } finally { release.countDown(); server.stop(0); executor.shutdownNow() }
    }

    @Test
    fun `cancelled first waiter keeps live shared request and foreground priority`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        server.createContext("/shared") { e ->
            requests.incrementAndGet(); entered.countDown()
            release.await(4, TimeUnit.SECONDS)
            runCatching { e.sendResponseHeaders(200, png.size.toLong()); e.responseBody.use { it.write(png) } }
            e.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/shared"
            val first = async(Dispatchers.IO) { ImageCache.load(url) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val visible = async(start = CoroutineStart.UNDISPATCHED) { ImageCache.load(url, foreground = true) }
            val foreground = ImageCache.isForegroundBusy()
            first.cancelAndJoin()
            val next = async(start = CoroutineStart.UNDISPATCHED) { ImageCache.load(url) }
            release.countDown()
            assertNotNull(visible.await())
            assertNotNull(next.await())
            assertEquals(1, requests.get(), "首个等待者取消后，其余等待者仍应共用原请求")
            assertTrue(foreground, "可见页等待预加载时也必须标记前台忙碌")
            assertFalse(ImageCache.isForegroundBusy())
        } finally { release.countDown(); server.stop(0); executor.shutdownNow() }
    }

    @Test
    fun `failed images do not retry automatically and explicit retry is isolated`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val recoveries = AtomicInteger()
        val denied = AtomicInteger()
        server.createContext("/recover") { e ->
            if (recoveries.incrementAndGet() == 1) e.sendResponseHeaders(503, -1)
            else { e.sendResponseHeaders(200, png.size.toLong()); e.responseBody.use { it.write(png) } }
            e.close()
        }
        server.createContext("/denied") { e -> denied.incrementAndGet(); e.sendResponseHeaders(403, -1); e.close() }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val recoverUrl = "$base/recover"
            assertNull(ImageCache.load(recoverUrl, foreground = true))
            assertEquals(1, recoveries.get(), "网络失败不自动重试")
            assertFalse(ImageCache.canPrefetch(recoverUrl, emptyMap()))
            assertNull(ImageCache.load(recoverUrl, foreground = true))
            assertEquals(1, recoveries.get(), "可见页重建不应隐式重试")
            assertNotNull(ImageCache.load(recoverUrl, foreground = true, retryFailed = true))
            assertEquals(2, recoveries.get(), "仅明确单图重试发出第二次请求")
            val url = "$base/denied?token=must-not-appear"
            assertNull(ImageCache.load(url, foreground = true))
            assertEquals(1, denied.get(), "403不自动重试")
            assertFalse(ImageCache.canPrefetch(url, emptyMap()))
            assertNull(ImageCache.load(url))
            assertEquals(1, denied.get(), "预加载不应反复攻击失败图片")
            assertNull(ImageCache.load(url, foreground = true, retryFailed = true))
            assertEquals(2, denied.get(), "用户明确点击可再次加载")
        } finally { server.stop(0) }
    }

    @Test
    fun `last waiter cancellation stops transfer and allows a fresh request`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val requests = AtomicInteger()
        server.createContext("/cancel") { e ->
            val number = requests.incrementAndGet()
            if (number == 1) { entered.countDown(); release.await(4, TimeUnit.SECONDS) }
            runCatching { e.sendResponseHeaders(200, png.size.toLong()); e.responseBody.use { it.write(png) } }
            e.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/cancel"
            val first = async(Dispatchers.IO) { ImageCache.load(url, foreground = true) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            withTimeout(1000) { first.cancelAndJoin() }
            assertFalse(ImageCache.isForegroundBusy())
            assertNotNull(withTimeout(2000) { ImageCache.load(url, foreground = true) })
            assertEquals(2, requests.get())
        } finally { release.countDown(); server.stop(0); executor.shutdownNow() }
    }

    @Test
    fun `different images download concurrently while same image is shared`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        val arrived = CountDownLatch(3)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        server.createContext("/image") { e ->
            requests.incrementAndGet(); arrived.countDown()
            release.await(4, TimeUnit.SECONDS)
            runCatching { e.sendResponseHeaders(200, png.size.toLong()); e.responseBody.use { it.write(png) } }
            e.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}/image"
            val jobs = (0..2).flatMap { i -> (0..1).map { async(Dispatchers.IO) { ImageCache.load("$base/$i") } } }
            val parallel = arrived.await(3, TimeUnit.SECONDS)
            release.countDown()
            val images = jobs.awaitAll()
            assertTrue(parallel, "至少3张不同图片应同时发出下载")
            assertEquals(3, requests.get(), "同图同时请求应只下载一次")
            assertTrue(images.all { it != null }, "并发下载后图片应成功解码")
        } finally { release.countDown(); server.stop(0); executor.shutdownNow() }
    }

    @Test
    fun `clearFailedLocal allows immediate reload after local or SMB cover recovers`(): Unit = runBlocking {
        ImageCache.clearAllForTest()
        val tempDir = java.nio.file.Files.createTempDirectory("gamanga-img-recover")
        val target = tempDir.resolve("cover.png")
        val fileUrl = target.toUri().toString()
        try {
            assertNull(
                ImageCache.load(
                    fileUrl,
                    foreground = true,
                    maxSide = ImageCache.COVER_MAX_SIDE,
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            )
            java.nio.file.Files.write(target, png)
            assertNull(
                ImageCache.load(
                    fileUrl,
                    foreground = true,
                    maxSide = ImageCache.COVER_MAX_SIDE,
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                ),
                "冷却期内未清除失败缓存时应继续短路",
            )
            ImageCache.clearFailedLocal()
            assertNotNull(
                ImageCache.load(
                    fileUrl,
                    foreground = true,
                    maxSide = ImageCache.COVER_MAX_SIDE,
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                ),
                "清除本地失败记录后无需手动逐张重试即可立即重新加载",
            )
        } finally {
            ImageCache.clearAllForTest()
            runCatching { java.nio.file.Files.deleteIfExists(target) }
            runCatching { java.nio.file.Files.deleteIfExists(tempDir) }
        }
    }

    @Test
    fun `remote media access never reads local files or archives while trusted local allows them`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("gamanga-media-route-")
        val target = tempDir.resolve("secret.png")
        Files.write(target, png)
        val fileUrl = target.toUri().toString()
        val archiveUrl = app.gamanga.desktop.source.LocalArchiveImageReader.buildUri(tempDir.resolve("secret.cbz"), "001.jpg")
        val prevCoverDir = CoverCache.overrideDirForTest
        CoverCache.overrideDirForTest = tempDir.resolve("covers").toFile().apply { mkdirs() }
        try {
            var localFileReads = 0
            var localArchiveReads = 0
            var httpReads = 0

            assertNull(
                ImageCache.loadBytesForRoute(
                    url = fileUrl,
                    mediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
                    readLocalFile = { localFileReads++; png },
                    readLocalArchive = { localArchiveReads++; png },
                    fetchHttp = { httpReads++; png },
                )
            )
            assertNull(
                ImageCache.loadBytesForRoute(
                    url = archiveUrl,
                    mediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
                    readLocalFile = { localFileReads++; png },
                    readLocalArchive = { localArchiveReads++; png },
                    fetchHttp = { httpReads++; png },
                )
            )
            assertEquals(0, localFileReads, "REMOTE_HTTP_ONLY 不得触发本地文件读取")
            assertEquals(0, localArchiveReads, "REMOTE_HTTP_ONLY 不得触发本地归档读取")
            assertEquals(0, httpReads, "被拒绝的协议不得触发 HTTP 读取")

            assertNull(ImageCache.load(fileUrl, foreground = true, mediaAccess = MediaAccess.REMOTE_HTTP_ONLY))
            assertNotNull(ImageCache.load(fileUrl, foreground = true, mediaAccess = MediaAccess.TRUSTED_LOCAL))

            assertTrue(routeMediaRef(fileUrl, MediaAccess.REMOTE_HTTP_ONLY) is MediaRoute.Rejected)
            assertTrue(routeMediaRef(archiveUrl, MediaAccess.REMOTE_HTTP_ONLY) is MediaRoute.Rejected)
            assertTrue(routeMediaRef(fileUrl, MediaAccess.TRUSTED_LOCAL) is MediaRoute.LocalFile)
            assertTrue(routeMediaRef(archiveUrl, MediaAccess.TRUSTED_LOCAL) is MediaRoute.LocalArchive)
            assertTrue(routeMediaRef("https://cdn.example/1.png", MediaAccess.REMOTE_HTTP_ONLY) is MediaRoute.HttpUrl)

            assertNull(CoverCache.resolve(fileUrl, SourceId.OPDS))
            assertNull(CoverCache.resolve(archiveUrl, SourceId.OPDS))
            assertEquals(MediaAccess.REMOTE_HTTP_ONLY, CoverCache.mediaAccessFor(fileUrl, SourceId.OPDS))
            assertEquals(MediaAccess.TRUSTED_LOCAL, CoverCache.mediaAccessFor(fileUrl, SourceId.LOCAL))
            val cachedCover = CoverCache.resolve(fileUrl, SourceId.LOCAL)
            assertNotNull(cachedCover)
            assertEquals(MediaAccess.TRUSTED_LOCAL, CoverCache.mediaAccessFor(cachedCover, SourceId.OPDS))
        } finally {
            CoverCache.overrideDirForTest = prevCoverDir
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `authenticated requests with same url do not share memory or disk cache across credentials`() = runBlocking {
        val pngA = org.jetbrains.skia.Surface.makeRasterN32Premul(2, 2).use { surface ->
            surface.makeImageSnapshot().use { it.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.use { d -> d.bytes } }
        }
        val pngB = org.jetbrains.skia.Surface.makeRasterN32Premul(4, 3).use { surface ->
            surface.makeImageSnapshot().use { it.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.use { d -> d.bytes } }
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val authHits = AtomicInteger(0)
        val publicHits = AtomicInteger(0)
        server.createContext("/private.png") { e ->
            authHits.incrementAndGet()
            val payload = if (e.requestHeaders.getFirst("Authorization") == "Bearer user-A") pngA else pngB
            e.sendResponseHeaders(200, payload.size.toLong())
            e.responseBody.use { it.write(payload) }
            e.close()
        }
        server.createContext("/public.png") { e ->
            publicHits.incrementAndGet()
            e.sendResponseHeaders(200, pngA.size.toLong())
            e.responseBody.use { it.write(pngA) }
            e.close()
        }
        server.start()
        try {
            val privateUrl = "http://127.0.0.1:${server.address.port}/private.png"
            val imgA = ImageCache.load(privateUrl, headers = mapOf("Authorization" to "Bearer user-A"), foreground = true)
            val imgB = ImageCache.load(privateUrl, headers = mapOf("Authorization" to "Bearer user-B"), foreground = true)
            assertNotNull(imgA)
            assertNotNull(imgB)
            assertEquals(2, imgA.width)
            assertEquals(4, imgB.width)
            assertEquals(2, authHits.get(), "不同鉴权头的同 URL 必须各自请求，不得跨凭据命中内存或盘缓存")
            assertEquals(0 to 0L, PageDiskCache.usage(), "带鉴权头的请求不得写入跨会话 L2 盘缓存")

            val publicUrl = "http://127.0.0.1:${server.address.port}/public.png"
            assertNotNull(ImageCache.load(publicUrl, foreground = true))
            assertEquals(1, publicHits.get())
            val deadline = System.currentTimeMillis() + 1_000L
            while (PageDiskCache.usage().first < 1 && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(15L)
            }
            assertTrue(PageDiskCache.usage().first >= 1, "公开图片应正常写入 L2 盘缓存")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `ticketed image 403 emits expiration signal and chapter refresh gate enforces single refresh cap`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ticketed.png") { e ->
            e.sendResponseHeaders(403, -1)
            e.close()
        }
        server.createContext("/public-ok.png") { e ->
            e.sendResponseHeaders(200, png.size.toLong())
            e.responseBody.use { it.write(png) }
            e.close()
        }
        server.start()
        try {
            val expiredUrl = "http://127.0.0.1:${server.address.port}/ticketed.png"
            val captured = CompletableDeferred<ImageTicketExpiredEvent>()
            val collector = launch(Dispatchers.Default) {
                ImageCache.ticketExpired.collect { evt ->
                    if (evt.url == expiredUrl) {
                        captured.complete(evt)
                        cancel()
                    }
                }
            }
            yield()
            val secretTicket = "raw-ticket-secret-value"
            assertNull(
                ImageCache.load(
                    expiredUrl,
                    headers = mapOf("X-Image-Ticket" to secretTicket),
                    foreground = true,
                )
            )
            val event = withTimeout(2000) { captured.await() }
            collector.cancel()
            assertEquals(expiredUrl, event.url)
            assertEquals(403, event.status)
            assertTrue(event.ticketDigest.isNotBlank())
            assertFalse(event.ticketDigest.contains("raw-ticket-secret"))

            // ChapterTicketRefreshGate caps automatic refreshes per chapter to prevent quota runaway
            var nowMs = 10_000L
            val gate = ChapterTicketRefreshGate(maxAutoRefreshesPerChapter = 1, cooldownMs = 30_000L, clockMillis = { nowMs })
            assertTrue(gate.tryAcquire("ch-1"))
            assertFalse(gate.tryAcquire("ch-1"), "Concurrent in-flight acquisition for same chapter must be blocked")
            gate.release("ch-1")
            nowMs += 60_000L
            assertFalse(gate.tryAcquire("ch-1"), "Second automatic refresh for same chapter must be blocked")
            assertTrue(gate.tryAcquire("ch-2"), "Different chapter remains independent")
            gate.release("ch-2")
            gate.reset("ch-1")
            assertTrue(gate.tryAcquire("ch-1"), "Explicit reset restores refresh allowance")
            gate.release("ch-1")

            // Sources.rebuild() clears ImageCache in-memory pools
            val publicUrl = "http://127.0.0.1:${server.address.port}/public-ok.png"
            assertNotNull(ImageCache.load(publicUrl, foreground = true))
            assertTrue(ImageCache.pageCachedBytesForTest() > 0L)
            app.gamanga.desktop.source.Sources.rebuild()
            assertEquals(0L, ImageCache.pageCachedBytesForTest())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `downscale failure retries once at half bounds and never returns oversized original`() {
        val rawRgba = ByteArray(400 * 200 * 4) { 255.toByte() }
        val info = org.jetbrains.skia.ImageInfo(
            400,
            200,
            org.jetbrains.skia.ColorType.RGBA_8888,
            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
        )
        org.jetbrains.skia.Image.makeRaster(info, rawRgba, 400 * 4).use { bigImg ->
            // 1. Transient first failure retries once at half target dimensions (within budget).
            val attempts = mutableListOf<Pair<Int, Int>>()
            val retried = ImageCache.decodeSkiaImageDownscaled(
                img = bigImg,
                maxSide = 100,
                maxPixels = 10_000L,
            ) { _, w, h ->
                attempts.add(w to h)
                if (attempts.size == 1) throw RuntimeException("transient surface alloc failure")
                org.jetbrains.skia.Surface.makeRasterN32Premul(w, h).use { s ->
                    s.makeImageSnapshot().use { snap -> snap.toComposeImageBitmap() }
                }
            }
            assertEquals(listOf(100 to 50, 50 to 25), attempts)
            assertEquals(50, retried.width)
            assertEquals(25, retried.height)

            // 2. Repeated failure throws cleanly instead of falling back to 400x200 original.
            assertFailsWith<IllegalStateException> {
                ImageCache.decodeSkiaImageDownscaled(
                    img = bigImg,
                    maxSide = 100,
                    maxPixels = 10_000L,
                ) { _, _, _ -> throw RuntimeException("surface alloc failed") }
            }

            // 3. OutOfMemoryError propagates immediately without retrying.
            var oomCalls = 0
            assertFailsWith<OutOfMemoryError> {
                ImageCache.decodeSkiaImageDownscaled(
                    img = bigImg,
                    maxSide = 100,
                    maxPixels = 10_000L,
                ) { _, _, _ ->
                    oomCalls++
                    throw OutOfMemoryError("simulated oom")
                }
            }
            assertEquals(1, oomCalls)
        }
    }

    @Test
    fun `trimPagesForIdle blocks late cache backfill when in-flight page load finishes after clear`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        server.createContext("/late-after-trim") { e ->
            entered.countDown()
            release.await(4, TimeUnit.SECONDS)
            runCatching {
                e.sendResponseHeaders(200, png.size.toLong())
                e.responseBody.use { it.write(png) }
            }
            e.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/late-after-trim"
            val inFlightJob = async(Dispatchers.IO) { ImageCache.load(url, foreground = true) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            ImageCache.trimPagesForIdle()
            release.countDown()
            assertNotNull(inFlightJob.await(), "仍有活跃等待者时可正常返回本次解码位图")
            assertNull(ImageCache.peek(url), "清池前发起的迟到结果不得回填已清空的原图池")
            assertEquals(0L, ImageCache.pageCachedBytesForTest())
        } finally {
            release.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    @Test
    fun `sandbox policy and multi-tenant suffix guards block reserved ipv6 and nested aws domains`() {
        assertFalse(
            app.gamanga.desktop.plugin.PluginSandboxPolicy.isSafeExternalUrlSyntax("https://[2001:0000::1]/a.jpg"),
            "Teredo IPv6 保留网段必须拦截",
        )
        assertFalse(
            app.gamanga.desktop.plugin.PluginSandboxPolicy.isSafeExternalUrlSyntax("https://[64:ff9b:1::1]/a.jpg"),
            "本地 NAT64 保留网段必须拦截",
        )
        assertFalse(
            app.gamanga.desktop.plugin.PluginSandboxPolicy.isSafeExternalUrlSyntax("https://[100::1]/a.jpg"),
            "Discard-Only IPv6 网段必须拦截",
        )
        assertTrue(
            app.gamanga.desktop.plugin.PluginHostExecutor.isPublicOrMultiTenantSuffix("s3.dualstack.us-east-1.amazonaws.com"),
            "多层 AWS 域名不得作为父域共享 Cookie",
        )
        assertTrue(
            app.gamanga.desktop.plugin.PluginHostExecutor.isPublicOrMultiTenantSuffix("eu-west-1.elb.amazonaws.com"),
            "ELB 多层域名不得作为父域共享 Cookie",
        )
        assertFalse(
            app.gamanga.desktop.plugin.PluginHostExecutor.isPublicOrMultiTenantSuffix("manga.example.com"),
            "普通私有站点域名允许作为父域",
        )
        val encoded = app.gamanga.desktop.plugin.JsPluginSourceAdapter.encodeChapterId("", "v2::foo")
        assertEquals("" to "v2::foo", app.gamanga.desktop.plugin.JsPluginSourceAdapter.splitChapterId(encoded))
    }

    @Test
    fun `encodeGrgbForDiskCache compresses raw GRGB payload and leaves encoded images untouched`() {
        val passthrough = ImageCache.encodeGrgbForDiskCache(png)
        assertSame(png, passthrough, "已编码字节应原样直通不重编码")

        val w = 32
        val h = 32
        val rgba = ByteArray(w * h * 4) { i ->
            when (i % 4) {
                0 -> 0x20
                1 -> 0x60
                2 -> 0xC0.toByte()
                else -> 0xFF.toByte()
            }
        }
        val grgb = app.gamanga.desktop.plugin.PluginImagePipeline.packGrgbRgba(rgba, w, h)
        val encoded = ImageCache.encodeGrgbForDiskCache(grgb)
        assertNotNull(encoded)
        assertFalse(
            encoded.size >= 4 &&
                encoded[0] == 'G'.code.toByte() &&
                encoded[1] == 'R'.code.toByte() &&
                encoded[2] == 'G'.code.toByte() &&
                encoded[3] == 'B'.code.toByte(),
            "落盘格式不得保留裸 GRGB 魔数",
        )
        assertTrue(encoded.size < grgb.size, "压缩后的缓存载荷应显著小于原始 GRGB 帧")
        org.jetbrains.skia.Image.makeFromEncoded(encoded).use { img ->
            assertEquals(w, img.width)
            assertEquals(h, img.height)
        }
    }

    @Test
    fun adaptivePagePoolScalesConcurrencyOnHighCoreMachinesWithoutRaisingRamBudget() {
        val gib = 1024L * 1024L * 1024L
        val mib = 1024L * 1024L
        val cfgMidRamHighCore = ImageCache.computeAdaptivePagePoolConfig(totalSystemRamBytes = 16L * gib, cpuCores = 16)
        assertEquals(224L * mib, cfgMidRamHighCore.pageBudgetBytes)
        assertEquals(4, cfgMidRamHighCore.foregroundPermits)
        assertEquals(1, cfgMidRamHighCore.prefetchPermits)

        val cfgLow = ImageCache.computeAdaptivePagePoolConfig(totalSystemRamBytes = 8L * gib, cpuCores = 8)
        assertEquals(144L * mib, cfgLow.pageBudgetBytes)
        assertEquals(2, cfgLow.foregroundPermits)
        assertEquals(1, cfgLow.prefetchPermits)

        val cfgHigh = ImageCache.computeAdaptivePagePoolConfig(totalSystemRamBytes = 32L * gib, cpuCores = 16)
        assertEquals(320L * mib, cfgHigh.pageBudgetBytes)
        assertEquals(5, cfgHigh.foregroundPermits)
        assertEquals(3, cfgHigh.prefetchPermits)
    }
}
