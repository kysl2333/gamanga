package app.gamanga.desktop.source

import app.gamanga.desktop.data.WebDavClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.xml.sax.SAXParseException
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebDavRangeArchiveTest {

    @AfterTest
    fun tearDown() {
        WebDavRemoteArchiveReader.evictAll()
        WebDavLibraryStore.clearForTest()
        WebDavArchiveCache.cacheDirOverrideForTest = null
    }

    private fun buildStoredCbz(pages: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            pages.forEach { (name, payload) ->
                val crc = CRC32().apply { update(payload) }.value
                val entry = ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = payload.size.toLong()
                    compressedSize = payload.size.toLong()
                    this.crc = crc
                }
                zos.putNextEntry(entry)
                zos.write(payload)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun remoteCbzRangeReadsPagesWithoutFullDownloadAndZeroNativeLeaks(): Unit = runBlocking {
        assertTrue(NativeArchiveBridge.hasRemoteArchiveSymbols(), "expected ABI v6 remote archive symbols")
        val beforeAllocs = NativeArchiveBridge.liveBufAllocsForTest()

        val pageMap = linkedMapOf<String, ByteArray>()
        for (i in 1..8) {
            val payload = ByteArray(140 * 1024) { idx -> ((i * 31 + idx) and 0xFF).toByte() }
            pageMap["%03d.jpg".format(i)] = payload
        }
        val cbzBytes = buildStoredCbz(pageMap)
        assertTrue(cbzBytes.size > 1024 * 1024)

        val rangeRequests = AtomicInteger(0)
        val rangeBytesServed = AtomicLong(0L)
        val fullGetRequests = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav/lib/book.cbz") { ex ->
            val method = ex.requestMethod.uppercase()
            if (method == "HEAD") {
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("ETag", "\"etag-cbz-1\"")
                ex.responseHeaders.set("Content-Length", cbzBytes.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val rangeHeader = ex.requestHeaders.getFirst("Range")
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").trim()
                val parts = spec.split('-', limit = 2)
                val start = parts[0].toInt()
                val endInclusive = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (cbzBytes.size - 1)
                val safeEnd = endInclusive.coerceAtMost(cbzBytes.size - 1)
                val slice = cbzBytes.copyOfRange(start, safeEnd + 1)
                rangeRequests.incrementAndGet()
                rangeBytesServed.addAndGet(slice.size.toLong())
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("ETag", "\"etag-cbz-1\"")
                ex.responseHeaders.set("Content-Range", "bytes $start-$safeEnd/${cbzBytes.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
                return@createContext
            }
            fullGetRequests.incrementAndGet()
            ex.responseHeaders.set("Content-Length", cbzBytes.size.toString())
            ex.sendResponseHeaders(200, cbzBytes.size.toLong())
            ex.responseBody.use { it.write(cbzBytes) }
        }
        server.start()

        try {
            val port = server.address.port
            val mount = WebDavMount(
                id = "mount-range-1",
                name = "Range NAS",
                baseUrl = "http://127.0.0.1:$port/dav",
                remotePath = "lib",
            )
            WebDavLibraryStore.registerForTest(mount)
            val cacheDir = Files.createTempDirectory("gamanga-wdv-range-cache").toFile()
            WebDavArchiveCache.cacheDirOverrideForTest = cacheDir

            val chapterId = WebDavLibrarySource.encodeArchiveChapterId(mount.id, "lib/book.cbz")
            val pages = WebDavLibrarySource.pages(chapterId)
            assertEquals(8, pages.size)
            assertTrue(pages.all { it.url.startsWith(WebDavRemoteArchiveReader.ZIP_SCHEME_PREFIX) })
            assertEquals(0, fullGetRequests.get(), "Range-capable CBZ must not trigger full GET download")
            assertNull(WebDavArchiveCache.findCached(mount, "lib/book.cbz"))

            val listCalls = rangeRequests.get()
            assertTrue(listCalls in 1..2, "expected <= 2 Range calls to list CBZ central dir, got $listCalls")

            val page5Bytes = WebDavMediaReader.readBytes(pages[4].url)
            assertContentEquals(pageMap.getValue("005.jpg"), page5Bytes)
            assertEquals(0, fullGetRequests.get())
            assertTrue(
                rangeBytesServed.get() < cbzBytes.size.toLong(),
                "expected partial fetch (< ${cbzBytes.size}), served ${rangeBytesServed.get()}",
            )

            assertEquals(beforeAllocs, NativeArchiveBridge.liveBufAllocsForTest(), "native buffer leak detected")
            WebDavRemoteArchiveReader.evictMount(mount.id)
            cacheDir.deleteRecursively()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun serverWithoutRangeSupportFallsBackToArchiveCache(): Unit = runBlocking {
        val pageMap = linkedMapOf(
            "001.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            "002.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2),
        )
        val cbzBytes = buildStoredCbz(pageMap)
        val fullGetRequests = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav/lib/legacy.cbz") { ex ->
            val method = ex.requestMethod.uppercase()
            if (method == "HEAD") {
                ex.responseHeaders.set("Accept-Ranges", "none")
                ex.responseHeaders.set("Content-Length", cbzBytes.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            fullGetRequests.incrementAndGet()
            ex.responseHeaders.set("Content-Length", cbzBytes.size.toString())
            ex.sendResponseHeaders(200, cbzBytes.size.toLong())
            ex.responseBody.use { it.write(cbzBytes) }
        }
        server.start()

        try {
            val port = server.address.port
            val mount = WebDavMount(
                id = "mount-legacy-1",
                name = "Legacy DAV",
                baseUrl = "http://127.0.0.1:$port/dav",
                remotePath = "lib",
            )
            WebDavLibraryStore.registerForTest(mount)
            val cacheDir = Files.createTempDirectory("gamanga-wdv-legacy-cache").toFile()
            WebDavArchiveCache.cacheDirOverrideForTest = cacheDir

            val chapterId = WebDavLibrarySource.encodeArchiveChapterId(mount.id, "lib/legacy.cbz")
            val pages = WebDavLibrarySource.pages(chapterId)
            assertEquals(2, pages.size)
            assertTrue(pages.all { LocalArchiveImageReader.isLocalArchiveUri(it.url) })
            assertEquals(1, fullGetRequests.get())
            assertNotNull(WebDavArchiveCache.findCached(mount, "lib/legacy.cbz"))

            LocalArchiveContainer.clearAllHandles()
            cacheDir.deleteRecursively()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun nativePropfindStreamingParserHandlesNamespacesAndRejectsDtd() {
        assertTrue(NativeArchiveBridge.hasWebDavSymbols(), "expected ABI v6 WebDAV XML symbols")
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <ns0:multistatus xmlns:ns0="DAV:" xmlns:x="DAV:">
              <ns0:response>
                <ns0:href>/dav/books/</ns0:href>
                <ns0:propstat><ns0:prop><ns0:resourcetype><ns0:collection/></ns0:resourcetype></ns0:prop></ns0:propstat>
              </ns0:response>
              <x:response>
                <x:href>/dav/books/Vol%201%20%26%202.cbz</x:href>
                <x:propstat><x:prop>
                  <x:getcontentlength>4096</x:getcontentlength>
                  <x:getetag>"v1"</x:getetag>
                  <x:resourcetype/>
                </x:prop></x:propstat>
              </x:response>
            </ns0:multistatus>
        """.trimIndent()
        val resources = WebDavClient.parsePropfindResources(xml, "https://example.com/dav/books/")
        assertEquals(1, resources.size)
        assertEquals("Vol 1 & 2.cbz", resources[0].name)
        assertFalse(resources[0].isDirectory)
        assertEquals(4096L, resources[0].sizeBytes)
        assertEquals("\"v1\"", resources[0].etag)

        val xxe = """
            <!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <D:multistatus xmlns:D="DAV:"><D:response><D:href>&xxe;</D:href></D:response></D:multistatus>
        """.trimIndent()
        assertFailsWith<SAXParseException> {
            WebDavClient.parsePropfindResources(xxe, "https://example.com/")
        }

        val multiPropstat = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>/dav/books/item.cbz</D:href>
                <D:propstat>
                  <D:prop><D:getcontentlength>8192</D:getcontentlength><D:getetag>"ok"</D:getetag></D:prop>
                  <D:status>HTTP/1.1 200 OK</D:status>
                </D:propstat>
                <D:propstat>
                  <D:prop><D:getcontentlength>0</D:getcontentlength><D:getetag>"bad"</D:getetag><D:resourcetype><D:collection/></D:resourcetype></D:prop>
                  <D:status>HTTP/1.1 404 Not Found</D:status>
                </D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val items = WebDavClient.parsePropfindResources(multiPropstat, "https://example.com/dav/books/")
        assertEquals(1, items.size)
        assertFalse(items[0].isDirectory)
        assertEquals(8192L, items[0].sizeBytes)
        assertEquals("\"ok\"", items[0].etag)
    }

    @Test
    fun remoteArchiveReaderRejectsPathTraversalAndCrossMountRoot(): Unit = runBlocking {
        val mount = WebDavMount(
            id = "mount-sec-1",
            name = "Secure DAV",
            baseUrl = "http://127.0.0.1:9/dav",
            remotePath = "manga/allowed",
        )
        WebDavLibraryStore.registerForTest(mount)

        val traversalUri = "webdav-zip://mount-sec-1/1024/_/manga/allowed/../secret.cbz?entry=001.jpg"
        assertFailsWith<IllegalArgumentException> {
            WebDavMediaReader.readBytes(traversalUri)
        }

        val outsideRootUri = WebDavRemoteArchiveReader.buildZipUri(
            mountId = mount.id,
            totalLen = 1024L,
            etag = null,
            relativePath = "other/secret.cbz",
            entryName = "001.jpg",
        )
        assertFailsWith<SecurityException> {
            WebDavMediaReader.readBytes(outsideRootUri)
        }

        val entryTraversalUri = WebDavRemoteArchiveReader.buildZipUri(
            mountId = mount.id,
            totalLen = 1024L,
            etag = null,
            relativePath = "manga/allowed/ok.cbz",
            entryName = "../../etc/passwd",
        )
        assertFailsWith<IllegalArgumentException> {
            WebDavMediaReader.readBytes(entryTraversalUri)
        }

        val entryAbsoluteUri = WebDavRemoteArchiveReader.buildZipUri(
            mountId = mount.id,
            totalLen = 1024L,
            etag = null,
            relativePath = "manga/allowed/ok.cbz",
            entryName = "/etc/passwd",
        )
        assertFailsWith<IllegalArgumentException> {
            WebDavMediaReader.readBytes(entryAbsoluteUri)
        }
    }

    private fun buildRar4StoredNested(dirName: String, imageEntryName: String, imageBytes: ByteArray, trailingPadBytes: Int): ByteArray {
        fun putLe16(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        fun putLe32(out: ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun wrapWithCrc(body: ByteArray): ByteArray {
            val crc = CRC32().apply { update(body) }.value.toInt() and 0xFFFF
            val res = ByteArray(2 + body.size)
            res[0] = (crc and 0xFF).toByte()
            res[1] = ((crc ushr 8) and 0xFF).toByte()
            System.arraycopy(body, 0, res, 2, body.size)
            return res
        }
        fun fileHead(entryName: String, isDir: Boolean, data: ByteArray): ByteArray {
            val nameBytes = entryName.toByteArray(Charsets.ISO_8859_1)
            val headSize = 32 + nameBytes.size
            val flags = if (isDir) 0x80E0 else 0x8000
            val body = ByteArrayOutputStream()
            body.write(0x74)
            putLe16(body, flags)
            putLe16(body, headSize)
            putLe32(body, data.size)
            putLe32(body, data.size)
            body.write(2) // Win32
            val fileCrc = if (isDir) 0 else CRC32().apply { update(data) }.value.toInt()
            putLe32(body, fileCrc)
            putLe32(body, 0) // ftime
            body.write(29) // unpack ver
            body.write(0x30) // store
            putLe16(body, nameBytes.size)
            putLe32(body, if (isDir) 0x10 else 0x20)
            body.write(nameBytes)
            return wrapWithCrc(body.toByteArray())
        }

        val baos = ByteArrayOutputStream()
        // MARK_HEAD
        baos.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00))
        // MAIN_HEAD (13 bytes)
        val mainBody = ByteArrayOutputStream().apply {
            write(0x73)
            putLe16(this, 0)
            putLe16(this, 13)
            putLe16(this, 0)
            putLe32(this, 0)
        }.toByteArray()
        baos.write(wrapWithCrc(mainBody))
        // Nested folder + first image stored inside folder
        baos.write(fileHead(dirName, isDir = true, data = ByteArray(0)))
        baos.write(fileHead(imageEntryName, isDir = false, data = imageBytes))
        baos.write(imageBytes)
        if (trailingPadBytes > 0) {
            baos.write(ByteArray(trailingPadBytes))
        }
        // ENDARC_HEAD
        baos.write(byteArrayOf(0xC4.toByte(), 0x3D, 0x7B, 0x00, 0x40, 0x07, 0x00))
        return baos.toByteArray()
    }

    @Test
    fun remoteRar4NestedFolderExtractsCoverViaRangeWithoutFullDownload(): Unit = runBlocking {
        val fakeCover = ByteArray(64 * 1024) { idx -> ((idx * 17 + 5) and 0xFF).toByte() }.also {
            it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[2] = 0xFF.toByte(); it[3] = 0xE0.toByte()
        }
        val rarBytes = buildRar4StoredNested(
            dirName = "inner\\folder",
            imageEntryName = "inner\\folder\\001.jpg",
            imageBytes = fakeCover,
            trailingPadBytes = 1024 * 1024,
        )

        val rangeBytesServed = AtomicLong(0L)
        val fullGetRequests = AtomicInteger(0)

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav/lib/nested.rar") { ex ->
            val method = ex.requestMethod.uppercase()
            if (method == "HEAD") {
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("ETag", "\"etag-rar-1\"")
                ex.responseHeaders.set("Content-Length", rarBytes.size.toString())
                ex.sendResponseHeaders(200, -1)
                ex.close()
                return@createContext
            }
            val rangeHeader = ex.requestHeaders.getFirst("Range")
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                val spec = rangeHeader.removePrefix("bytes=").trim()
                val parts = spec.split('-', limit = 2)
                val start = parts[0].toInt()
                val endInclusive = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (rarBytes.size - 1)
                val safeEnd = endInclusive.coerceAtMost(rarBytes.size - 1)
                val slice = rarBytes.copyOfRange(start, safeEnd + 1)
                rangeBytesServed.addAndGet(slice.size.toLong())
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("ETag", "\"etag-rar-1\"")
                ex.responseHeaders.set("Content-Range", "bytes $start-$safeEnd/${rarBytes.size}")
                ex.sendResponseHeaders(206, slice.size.toLong())
                ex.responseBody.use { it.write(slice) }
                return@createContext
            }
            fullGetRequests.incrementAndGet()
            ex.responseHeaders.set("Content-Length", rarBytes.size.toString())
            ex.sendResponseHeaders(200, rarBytes.size.toLong())
            ex.responseBody.use { it.write(rarBytes) }
        }
        server.start()

        try {
            val port = server.address.port
            val mount = WebDavMount(
                id = "mount-rar-cover-1",
                name = "RAR Range NAS",
                baseUrl = "http://127.0.0.1:$port/dav",
                remotePath = "lib",
            )
            WebDavLibraryStore.registerForTest(mount)
            val cacheDir = Files.createTempDirectory("gamanga-wdv-rar-cache").toFile()
            WebDavArchiveCache.cacheDirOverrideForTest = cacheDir

            val mangaId = WebDavLibrarySource.encodeMangaId(mount.id, "lib/nested.rar")
            val details = WebDavLibrarySource.loadDetails(mangaId)
            val coverUrl = assertNotNull(details.manga?.coverUrl)
            assertTrue(coverUrl.startsWith(WebDavRemoteArchiveReader.RAR_COVER_SCHEME_PREFIX), "unexpected cover uri: $coverUrl")
            assertEquals(0, fullGetRequests.get(), "RAR cover probe must not trigger full GET")

            val extracted = WebDavMediaReader.readBytes(coverUrl)
            assertContentEquals(fakeCover, extracted)
            assertEquals(0, fullGetRequests.get(), "RAR cover extraction must not trigger full GET")
            assertTrue(
                rangeBytesServed.get() < rarBytes.size.toLong(),
                "expected partial Range fetch (< ${rarBytes.size}), served ${rangeBytesServed.get()}",
            )
            cacheDir.deleteRecursively()
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun nativeDownloadLimitAllowsMultiGigabyteWebDavArchives() {
        val expected = 4L * 1024L * 1024L * 1024L
        assertEquals(expected, app.gamanga.desktop.plugin.NativePluginBridge.MAX_DOWNLOAD_FILE_BYTES)
        assertEquals(expected, WebDavClient.MAX_ARCHIVE_DOWNLOAD_BYTES)
        assertEquals(expected, WebDavClient.NATIVE_DOWNLOAD_MAX_BYTES)
    }

    @Test
    fun webDavSelectionStatePreservesPicksAcrossSubdirectoryNavigation() {
        val state = app.gamanga.desktop.ui.local.WebDavSelectionState()
        val rootBookA = WebDavBrowseEntry("m1", "a.cbz", "a.cbz", false, true, false, 100L, null)
        val rootBookImported = WebDavBrowseEntry("m1", "old.cbz", "old.cbz", false, true, false, 100L, null)
        val subBookB = WebDavBrowseEntry("m1", "folder/b.rar", "b.rar", false, true, false, 200L, null)
        val importedIds = setOf(rootBookImported.toSourceMangaId())

        assertTrue(state.isChecked(rootBookImported, importedIds))
        assertFalse(state.isChecked(rootBookA, importedIds))

        state.toggle(rootBookA, importedIds)
        state.toggle(subBookB, importedIds)
        state.toggle(rootBookImported, importedIds)

        // Toggling select-all on root directory must not discard selections made in subdirectory.
        state.toggleAllInDirectory(listOf(rootBookA, rootBookImported), importedIds)
        assertEquals(listOf(rootBookA, subBookB).map { it.relativePath }.toSet(), state.pendingAdds(importedIds).map { it.relativePath }.toSet())
        assertTrue(state.pendingRemovals(importedIds).isEmpty())

        state.toggleAllInDirectory(listOf(rootBookA, rootBookImported), importedIds)
        assertEquals(listOf(subBookB.relativePath), state.pendingAdds(importedIds).map { it.relativePath })
        assertEquals(listOf(rootBookImported.relativePath), state.pendingRemovals(importedIds).map { it.relativePath })
    }

    @Test
    fun readerWindowCloseRestoresOriginWindowBeforeMainFallback() {
        val visibleOrigin = java.awt.Frame("origin-visible")
        val hiddenOrigin = java.awt.Frame("origin-hidden")
        try {
            visibleOrigin.pack()
            visibleOrigin.isVisible = true
            assertEquals(
                visibleOrigin,
                app.gamanga.desktop.ui.reader.ReaderWindows.resolvePostCloseWindow(visibleOrigin, remainingOpenCount = 0),
            )
            assertNull(
                app.gamanga.desktop.ui.reader.ReaderWindows.resolvePostCloseWindow(visibleOrigin, remainingOpenCount = 1),
            )
            assertNull(
                app.gamanga.desktop.ui.reader.ReaderWindows.resolvePostCloseWindow(hiddenOrigin, remainingOpenCount = 0),
            )
            assertNull(
                app.gamanga.desktop.ui.reader.ReaderWindows.resolvePostCloseWindow(null, remainingOpenCount = 0),
            )
        } finally {
            visibleOrigin.dispose()
            hiddenOrigin.dispose()
        }
    }
}
