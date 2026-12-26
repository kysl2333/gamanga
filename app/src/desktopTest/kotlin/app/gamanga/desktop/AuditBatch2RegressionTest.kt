package app.gamanga.desktop

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.translate.AiProviderPreset
import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateMode
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.data.isDangerousUserOrSystemRoot
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.LocalMangaSource
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuditBatch2RegressionTest {

    private fun newMemoryDb(): GamangaDatabase {
        val props = Properties().apply {
            put("foreign_keys", "true")
            put("busy_timeout", "5000")
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, props)
        GamangaDatabase.Schema.create(driver)
        return GamangaDatabase(driver)
    }

    @Test
    fun httpClient_socks5ProxyDoesNotSilentlyBypassToDirect() = runBlocking {
        val targetServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        targetServer.createContext("/ping") { ex ->
            val body = "DIRECT_OK".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        targetServer.start()
        val closedPort = ServerSocket(0).use { it.localPort }
        val prev = Http.currentProxy()
        try {
            Http.configureProxy(enabled = true, host = "127.0.0.1", port = closedPort, protocol = "SOCKS5")
            val result = runCatching {
                Http.getText("http://127.0.0.1:${targetServer.address.port}/ping", sourceType = SourceId.plugin("demo"))
            }
            assertTrue(
                result.isFailure,
                "SOCKS5 proxy pointing to unreachable port must FAIL instead of silently falling back to direct connection (got=${result.getOrNull()})",
            )
        } finally {
            Http.configureProxy(prev.enabled, prev.host, prev.port, prev.protocol)
            targetServer.stop(0)
        }
    }

    @Test
    fun aiTranslateSse_cancellationClosesBlockedStreamAndReleasesFreeModeGate() = runBlocking {
        val hangServer = ServerSocket(0)
        val okServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val headersSent = CountDownLatch(1)
        val releaseHang = CountDownLatch(1)

        val acceptThread = Thread {
            runCatching {
                hangServer.accept().use { sock ->
                    val input = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/event-stream\r\n" +
                                "Cache-Control: no-cache\r\n" +
                                "\r\n" +
                                "data: {\"choices\":[{\"delta\":{\"content\":\"{\"}}]}\n\n"
                            ).toByteArray(Charsets.UTF_8),
                    )
                    out.flush()
                    headersSent.countDown()
                    releaseHang.await(20, TimeUnit.SECONDS)
                }
            }
        }.apply { isDaemon = true; start() }

        okServer.createContext("/v1/chat/completions") { ex ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"items\\\":[]}\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            val bytes = sse.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        okServer.start()

        try {
            val hangSettings = AiTranslateSettings(
                enabled = true,
                provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
                baseUrl = "http://127.0.0.1:${hangServer.localPort}/v1",
                model = "Index-Translate-35B-A3B",
            )
            val okSettings = hangSettings.copy(baseUrl = "http://127.0.0.1:${okServer.address.port}/v1")

            val job1 = launch(Dispatchers.IO) {
                AiTranslateClient.translateImageStream(
                    settings = hangSettings,
                    jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                    mode = AiTranslateMode.FULL_PAGE,
                    readingOrderRtl = true,
                )
            }
            assertTrue(headersSent.await(15, TimeUnit.SECONDS), "Hang SSE server should have accepted request")
            delay(100)
            job1.cancel()

            // If job1 did not close the underlying stream on cancel, freeModeSemaphore(1) stays deadlocked
            val res2 = withTimeout(10_000L) {
                AiTranslateClient.translateImageStream(
                    settings = okSettings,
                    jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                    mode = AiTranslateMode.FULL_PAGE,
                    readingOrderRtl = true,
                )
            }
            assertTrue(res2.isSuccess, "Second free-mode translate must not deadlock after cancelling hung SSE stream")
        } finally {
            releaseHang.countDown()
            runCatching { hangServer.close() }
            runCatching { okServer.stop(0) }
            runCatching { acceptThread.join(1000) }
        }
    }

    @Test
    fun localLibraryRelocate_rollsBackDbOnPartialFailure() = runBlocking {
        val baseDir = Files.createTempDirectory("gamanga-reloc-rollback-")
        try {
            val oldRoot = baseDir.resolve("oldRoot")
            val newRoot = baseDir.resolve("newRoot")
            val bookA = oldRoot.resolve("BookA")
            val bookB = oldRoot.resolve("BookB")
            Files.createDirectories(bookA)
            Files.createDirectories(bookB)
            // Minimal valid 1x1 PNG bytes
            val png1x1 = byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x02, 0x00, 0x00, 0x00, 0x90.toByte(), 0x77, 0x53, 0xDE.toByte(),
                0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54,
                0x08, 0xD7.toByte(), 0x63, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(), 0x00, 0x00, 0x03, 0x01, 0x01, 0x00,
                0x18, 0xDD.toByte(), 0x8D.toByte(), 0xB0.toByte(),
                0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
                0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
            )
            Files.write(bookA.resolve("01.png"), png1x1)
            Files.write(bookB.resolve("01.png"), png1x1)

            val db = newMemoryDb()
            val repo = LibraryRepository(db)
            repo.setPref(LibraryRepository.PREF_LOCAL_LIBRARY_ROOT, oldRoot.toString())
            val (mangaB, chaptersB) = LocalMangaSource.inspectPath(bookB)!!
            val (mangaA, chaptersA) = LocalMangaSource.inspectPath(bookA)!!
            // BookB 先入库 (addedAt 更早)，BookA 后入库 (addedAt 更新) -> 列表按 addedAt DESC 排，BookA 会先被迁移提交，再由 BookB 触发失败
            repo.importFromSource(SourceId.LOCAL, mangaB, chaptersB, addedAt = 1000L)
            repo.importFromSource(SourceId.LOCAL, mangaA, chaptersA, addedAt = 2000L)

            // Wait for StateFlow localLibraryItems to reflect both books
            withTimeout(3000) {
                while (repo.localLibraryItems.value.size < 2) delay(20)
            }

            // Now empty BookB so its inspectPath during relocateLocalManga fails mid-way after BookA already relocated
            Files.delete(bookB.resolve("01.png"))

            val result = LocalLibraryTransfer.relocateLocalLibraryRoot(repo, newRoot)
            assertTrue(result.isFailure, "Relocation should fail when BookB cannot be inspected")

            // BookA DB record must NOT remain pointing to deleted newRoot/BookA
            val allManga = db.mangaQueries.selectAllManga().executeAsList()
            val bookARecord = allManga.firstOrNull { it.title == "BookA" }
            assertTrue(bookARecord != null, "BookA should still exist in DB")
            val bookAPath = LocalMangaSource.decodePathId(bookARecord.sourceMangaId)!!
            assertTrue(
                bookAPath.startsWith(oldRoot.toAbsolutePath().normalize()),
                "BookA DB path must roll back to oldRoot on failure, but got dangling path: $bookAPath",
            )
            assertTrue(Files.exists(bookAPath), "BookA rolled-back path must exist on disk")
        } finally {
            baseDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun dangerousSystemRoot_blocksWindowsSubdirectories() {
        assertTrue(
            Paths.get("C:\\Windows\\System32").isDangerousUserOrSystemRoot(),
            "C:\\Windows\\System32 must be treated as dangerous system path",
        )
        assertTrue(
            Paths.get("C:\\Program Files\\Common Files").isDangerousUserOrSystemRoot(),
            "Subdirectories of Program Files must be treated as dangerous system path",
        )
        assertFalse(
            Paths.get("D:\\MyComics\\GamangaLibrary").isDangerousUserOrSystemRoot(),
            "Regular dedicated library path must be allowed",
        )
    }

    @Test
    fun jcefCookieCollector_completesImmediatelyOnZeroBasedLastIndex() {
        val collector = app.gamanga.desktop.core.webview.CookieCollectState()
        val started = System.nanoTime()
        assertTrue(collector.onVisit("sid", "abc", count = 0, total = 2))
        assertTrue(collector.onVisit("uid", "42", count = 1, total = 2))
        val snap = collector.awaitSnapshot(timeoutMs = 2_000L)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(elapsedMs < 500L, "0-based last index (count=total-1) must finish immediately, took ${elapsedMs}ms")
        assertTrue(snap["sid"] == "abc" && snap["uid"] == "42")
        // Late callback after awaitSnapshot must be ignored safely
        assertFalse(collector.onVisit("late", "val", count = 0, total = 1))
    }

    @Test
    fun aiTranslateNon2xx_cancellationClosesBlockedErrorBodyAndReleasesFreeModeGate() = runBlocking {
        val hangErrServer = ServerSocket(0)
        val okServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val headersSent = CountDownLatch(1)
        val releaseHang = CountDownLatch(1)

        val acceptThread = Thread {
            runCatching {
                hangErrServer.accept().use { sock ->
                    val input = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 502 Bad Gateway\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: 4096\r\n" +
                                "\r\n" +
                                "{\"error\":\"stalling..."
                            ).toByteArray(Charsets.UTF_8),
                    )
                    out.flush()
                    headersSent.countDown()
                    releaseHang.await(20, TimeUnit.SECONDS)
                }
            }
        }.apply { isDaemon = true; start() }

        okServer.createContext("/v1/chat/completions") { ex ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"items\\\":[]}\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            val bytes = sse.toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        okServer.start()

        try {
            val hangSettings = AiTranslateSettings(
                enabled = true,
                provider = AiProviderPreset.BILIBILI_INDEX_TRANSLATE,
                baseUrl = "http://127.0.0.1:${hangErrServer.localPort}/v1",
                model = "Index-Translate-35B-A3B",
            )
            val okSettings = hangSettings.copy(baseUrl = "http://127.0.0.1:${okServer.address.port}/v1")

            val job1 = launch(Dispatchers.IO) {
                AiTranslateClient.translateImageStream(
                    settings = hangSettings,
                    jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                    mode = AiTranslateMode.FULL_PAGE,
                    readingOrderRtl = true,
                )
            }
            assertTrue(headersSent.await(15, TimeUnit.SECONDS), "Non-2xx server should have sent headers")
            delay(80)
            job1.cancel()

            val res2 = withTimeout(10_000L) {
                AiTranslateClient.translateImageStream(
                    settings = okSettings,
                    jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                    mode = AiTranslateMode.FULL_PAGE,
                    readingOrderRtl = true,
                )
            }
            assertTrue(res2.isSuccess, "Second free-mode translate must not block after cancelling stalled non-2xx error body")
        } finally {
            releaseHang.countDown()
            runCatching { hangErrServer.close() }
            runCatching { okServer.stop(0) }
            runCatching { acceptThread.join(1000) }
        }
    }

    @Test
    fun pluginDownloads_cancellationClosesBlockedStreamAndRemovesPartFile() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-plugin-cancel-").toFile()
        val server = ServerSocket(0)
        val headersSent = CountDownLatch(2)
        val releaseServer = CountDownLatch(1)
        val acceptThread = Thread {
            repeat(2) {
                runCatching {
                    val sock = server.accept()
                    Thread {
                        runCatching {
                            sock.use { s ->
                                val reader = s.getInputStream().bufferedReader()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                val out = s.getOutputStream()
                                out.write(
                                    (
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Content-Length: 1048576\r\n" +
                                            "\r\n" +
                                            "partial-bytes"
                                        ).toByteArray(Charsets.UTF_8),
                                )
                                out.flush()
                                headersSent.countDown()
                                releaseServer.await(5, TimeUnit.SECONDS)
                            }
                        }
                    }.apply { isDaemon = true; start() }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val url = "http://127.0.0.1:${server.localPort}/model.onnx"
            val ocrPart = java.io.File(dir, "ocr.onnx.part")
            val upscaleTarget = java.io.File(dir, "upscale.onnx")

            val ocrJob = launch(Dispatchers.IO) {
                LocalOcrPluginManager.downloadSingleStream(
                    url = url,
                    part = ocrPart,
                    expectedApproxBytes = 1024L * 1024L,
                    onBytes = { _, _ -> },
                )
            }
            val upscaleJob = launch(Dispatchers.IO) {
                MangaUpscalePluginManager.downloadSingleFile(
                    url = url,
                    target = upscaleTarget,
                    expectedSha256 = "0".repeat(64),
                    expectedApproxBytes = 1024L * 1024L,
                    onBytes = { _, _ -> },
                )
            }

            assertTrue(headersSent.await(3, TimeUnit.SECONDS), "Both plugin download requests should receive headers")
            delay(80)
            ocrJob.cancel()
            upscaleJob.cancel()

            withTimeout(2_000L) {
                ocrJob.join()
                upscaleJob.join()
            }
            assertFalse(java.io.File(dir, "upscale.onnx.part").exists(), "Cancelled upscale download must clean up .part file")
        } finally {
            releaseServer.countDown()
            runCatching { server.close() }
            runCatching { acceptThread.join(1000) }
            dir.deleteRecursively()
        }
    }

    @Test
    fun localOcrRangeDownload_rejectsOversizedSegmentAndHttpBoundedStreamCapsPayload() = runBlocking {
        val dir = Files.createTempDirectory("gamanga-range-cap-").toFile()
        val rangeServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        rangeServer.createContext("/model.onnx") { ex ->
            if (ex.requestMethod.equals("HEAD", ignoreCase = true)) {
                ex.responseHeaders.add("Accept-Ranges", "bytes")
                ex.responseHeaders.add("Content-Length", "4096")
                ex.sendResponseHeaders(200, -1)
                ex.close()
            } else {
                // Intentionally return more bytes than any single 1024-byte Range slice
                val oversized = ByteArray(2048) { 0x5A }
                ex.sendResponseHeaders(206, oversized.size.toLong())
                ex.responseBody.use { it.write(oversized) }
            }
        }
        rangeServer.start()

        try {
            val part = java.io.File(dir, "ranged.onnx.part")
            val rangeRes = runCatching {
                LocalOcrPluginManager.tryMultiThreadRangeDownload(
                    url = "http://127.0.0.1:${rangeServer.address.port}/model.onnx",
                    part = part,
                    expectedApproxBytes = 4096L,
                    onBytes = { _, _ -> },
                    rangeThresholdBytes = 1024L,
                )
            }
            assertTrue(rangeRes.isFailure, "Range download must reject a 206 segment that exceeds its requested byte slice")

            val hugeStream = java.io.ByteArrayInputStream("A".repeat(4096).toByteArray(Charsets.UTF_8))
            val capped = Http.readStreamBoundedUtf8(
                stream = hugeStream,
                maxBytes = 128,
                idleTimeoutMs = 2_000L,
                totalTimeoutMs = 5_000L,
            )
            assertTrue(capped.length == 128, "Bounded UTF-8 reader must stop at maxBytes (got=${capped.length})")
        } finally {
            rangeServer.stop(0)
            dir.deleteRecursively()
        }
    }
}
