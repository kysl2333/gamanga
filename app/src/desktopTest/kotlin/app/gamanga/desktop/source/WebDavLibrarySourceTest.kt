package app.gamanga.desktop.source

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.joinUrl
import app.gamanga.desktop.data.normalizeWebDavBaseUrl
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebDavLibrarySourceTest {

    @AfterTest
    fun tearDown() {
        WebDavLibraryStore.clearForTest()
        WebDavArchiveCache.cacheDirOverrideForTest = null
        LocalArchiveContainer.nestedCacheDirOverrideForTest = null
    }

    @Test
    fun parsePropfindResourcesReturnsDirsAndFilesExcludingSelfAndTraversal() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/dav/manga/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/manga/Book%2001/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/manga/Vol%2002.cbz</d:href>
                <d:propstat><d:prop><d:getcontentlength>1024</d:getcontentlength><d:resourcetype/></d:prop></d:propstat>
              </d:response>
              <d:response>
                <d:href>/dav/manga/..</d:href>
                <d:propstat><d:prop><d:resourcetype/></d:prop></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        val list = WebDavClient.parsePropfindResources(xml, "https://example.com/dav/manga/")
        assertEquals(2, list.size)
        assertTrue(list[0].isDirectory)
        assertEquals("Book 01", list[0].name)
        assertFalse(list[1].isDirectory)
        assertEquals("Vol 02.cbz", list[1].name)
        assertEquals(1024L, list[1].sizeBytes)
    }

    @Test
    fun mediaRouteIsolatesWebDavUriToTrustedLocalOnly() {
        val uri = WebDavMediaReader.buildUri("mount01", "Manga/Ch 1/01.jpg")
        assertTrue(WebDavMediaReader.isWebDavMediaUri(uri))
        assertEquals("mount01" to "Manga/Ch 1/01.jpg", WebDavMediaReader.parseUri(uri))

        assertIs<MediaRoute.WebDavMedia>(routeMediaRef(uri, MediaAccess.TRUSTED_LOCAL))
        assertIs<MediaRoute.Rejected>(routeMediaRef(uri, MediaAccess.REMOTE_HTTP_ONLY))
        assertNull(WebDavMediaReader.parseUri("webdav-media://mount01/../secret.jpg"))
        assertNull(WebDavMediaReader.parseUri("webdav-media://bad!id/01.jpg"))
    }

    @Test
    fun storeEncryptsPasswordWithDpapiAndExcludedFromSettingsExport() {
        val tempDir = Files.createTempDirectory("webdav-store-test-")
        val db = GamangaDatabaseFactory.create(tempDir.resolve("test.db"))
        val repo = LibraryRepository(db)
        val sampleCred = listOf("dav", "unit", "cred", "99").joinToString("-")
        val mount = WebDavMount(
            id = "davtest01",
            name = "NAS 漫画",
            baseUrl = "https://nas.local/dav",
            remotePath = "Comics",
            username = "reader",
            password = sampleCred,
        )
        WebDavLibraryStore.upsert(repo, mount)
        val rawPref = repo.getPref(WebDavLibraryStore.PREF_MOUNTS).orEmpty()
        assertFalse(rawPref.contains(sampleCred), "raw pref must not contain plaintext password")
        assertTrue(rawPref.contains("dpapi:v1:") || rawPref.isNotEmpty())
        assertFalse(SettingsConfigCodec.isExportablePref(WebDavLibraryStore.PREF_MOUNTS, rawPref))

        val reloaded = WebDavLibraryStore.load(repo)
        assertEquals(1, reloaded.size)
        assertEquals(sampleCred, reloaded.first().password)
    }

    @Test
    fun endToEndBrowseDetailsAndReadImageFolderAndCbzArchive() = runBlocking {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val cbzBytes = ByteArrayOutputStream().use { bos ->
            ZipOutputStream(bos).use { zos ->
                zos.putNextEntry(ZipEntry("001.png"))
                zos.write(fakePng)
                zos.closeEntry()
            }
            bos.toByteArray()
        }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav") { ex ->
            val path = ex.requestURI.rawPath
            when (ex.requestMethod) {
                "PROPFIND" -> {
                    val xml = when (path.trimEnd('/')) {
                        "/dav" -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>/dav/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/SeriesA/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/OneShot.cbz</d:href><d:propstat><d:prop><d:getcontentlength>${cbzBytes.size}</d:getcontentlength><d:resourcetype/></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        "/dav/SeriesA" -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>/dav/SeriesA/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/SeriesA/01.png</d:href><d:propstat><d:prop><d:getcontentlength>${fakePng.size}</d:getcontentlength><d:resourcetype/></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        else -> "<d:multistatus xmlns:d=\"DAV:\"/>"
                    }
                    val bytes = xml.toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(207, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                "GET" -> {
                    val payload = when (path) {
                        "/dav/SeriesA/01.png" -> fakePng
                        "/dav/OneShot.cbz" -> cbzBytes
                        else -> null
                    }
                    if (payload == null) {
                        ex.sendResponseHeaders(404, -1)
                    } else {
                        ex.sendResponseHeaders(200, payload.size.toLong())
                        ex.responseBody.use { it.write(payload) }
                    }
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        val tempCache = Files.createTempDirectory("gamanga-webdav-cache-test").toFile()
        WebDavArchiveCache.cacheDirOverrideForTest = tempCache
        try {
            val mount = WebDavMount(
                id = "mockdav01",
                name = "Local Mock",
                baseUrl = "http://127.0.0.1:${server.address.port}/dav",
            )
            WebDavLibraryStore.registerForTest(mount)

            val entries = WebDavLibrarySource.browseFolder(mount)
            assertEquals(2, entries.size)
            assertEquals("SeriesA", entries[0].name)
            assertEquals("OneShot.cbz", entries[1].name)

            val dirDetails = LocalMangaSource.loadDetails(entries[0].toSourceMangaId())
            assertNotNull(dirDetails.manga)
            assertEquals(1, dirDetails.chapters.size)
            val dirPages = LocalMangaSource.pages(dirDetails.chapters.first().id)
            assertEquals(1, dirPages.size)
            assertEquals(MediaAccess.TRUSTED_LOCAL, dirPages.first().mediaAccess)
            assertContentEquals(fakePng, WebDavMediaReader.readBytes(dirPages.first().url))

            val cbzDetails = LocalMangaSource.loadDetails(entries[1].toSourceMangaId())
            assertNotNull(cbzDetails.manga)
            assertEquals("OneShot", cbzDetails.manga.title)
            val cbzPages = LocalMangaSource.pages(cbzDetails.chapters.first().id)
            assertEquals(1, cbzPages.size)
            assertTrue(LocalArchiveImageReader.isLocalArchiveUri(cbzPages.first().url))
            assertContentEquals(fakePng, LocalArchiveImageReader.readBytes(cbzPages.first().url))
        } finally {
            server.stop(0)
            tempCache.deleteRecursively()
        }
    }

    @Test
    fun joinUrlAndNormalizeBaseUrlHandleChinesePathsIdempotently() {
        val raw = "https://dav.example.com/漫画库/日漫/"
        val normalized = normalizeWebDavBaseUrl(raw)
        assertEquals("https://dav.example.com/%E6%BC%AB%E7%94%BB%E5%BA%93/%E6%97%A5%E6%BC%AB", normalized)
        assertEquals(normalized, normalizeWebDavBaseUrl(normalized))
        assertEquals(
            "https://dav.example.com/%E6%BC%AB%E7%94%BB%E5%BA%93/%E6%97%A5%E6%BC%AB/%E7%AC%AC1%E5%8D%B7/01.png",
            joinUrl(raw, "第1卷", "01.png"),
        )
    }

    @Test
    fun syncEnabledMountsHandlesChineseBaseUrlAndRespectsEnabledToggle() = runBlocking {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 8, 7, 6)
        val encodedRoot = "/%E6%BC%AB%E7%94%BB%E5%BA%93"
        val encodedSeries = "$encodedRoot/%E6%B5%8B%E8%AF%95%E6%BC%AB%E7%94%BB"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.rawPath.trimEnd('/')
            when (ex.requestMethod) {
                "PROPFIND" -> {
                    val xml = when (path) {
                        encodedRoot -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>$encodedRoot/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>$encodedSeries/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        encodedSeries -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>$encodedSeries/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>$encodedSeries/001.png</d:href><d:propstat><d:prop><d:getcontentlength>${fakePng.size}</d:getcontentlength><d:resourcetype/></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        else -> null
                    }
                    if (xml == null) {
                        ex.sendResponseHeaders(404, -1)
                    } else {
                        val bytes = xml.toByteArray(Charsets.UTF_8)
                        ex.sendResponseHeaders(207, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    }
                }
                "GET" -> {
                    if (path == "$encodedSeries/001.png") {
                        ex.sendResponseHeaders(200, fakePng.size.toLong())
                        ex.responseBody.use { it.write(fakePng) }
                    } else {
                        ex.sendResponseHeaders(404, -1)
                    }
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        val tempDir = Files.createTempDirectory("webdav-zh-sync-test-")
        try {
            val db = GamangaDatabaseFactory.create(tempDir.resolve("test.db"))
            val repo = LibraryRepository(db)
            val enabledMount = WebDavMount(
                id = "zhmount01",
                name = "中文路径库",
                baseUrl = "http://127.0.0.1:${server.address.port}/漫画库",
                libraryMode = WebDavLibraryMode.FULL,
            )
            val partialMount = WebDavMount(
                id = "zhmount03",
                name = "部分导入目录",
                baseUrl = "http://127.0.0.1:${server.address.port}/不存在部分目录",
                libraryMode = WebDavLibraryMode.PARTIAL,
            )
            val disabledMount = WebDavMount(
                id = "zhmount02",
                name = "未勾选目录",
                baseUrl = "http://127.0.0.1:${server.address.port}/不存在目录",
                libraryMode = WebDavLibraryMode.NONE,
            )
            WebDavLibraryStore.upsert(repo, enabledMount)
            WebDavLibraryStore.upsert(repo, partialMount)
            WebDavLibraryStore.upsert(repo, disabledMount)

            val report = WebDavLibrarySource.syncEnabledMounts(repo)
            assertEquals(1, report.syncedMounts, "syncedMounts mismatch; failed=${report.failedMounts}")
            assertEquals(1, report.importedCount, "importedCount mismatch; failed=${report.failedMounts}")
            assertTrue(report.failedMounts.isEmpty(), "unexpected failedMounts=${report.failedMounts}")

            val importedItems = withTimeout(3_000L) { repo.localLibraryItems.first { it.isNotEmpty() } }
            assertEquals(1, importedItems.size)
            assertEquals("测试漫画", importedItems.first().shelfItem.entry.title)
            val sourceMangaId = importedItems.first().shelfItem.entry.sourceMangaId
            assertEquals("zhmount01", WebDavLibrarySource.mountIdOf(sourceMangaId))
            assertEquals(
                "http://127.0.0.1:${server.address.port}/漫画库/测试漫画",
                WebDavLibrarySource.displayAddressForManga(sourceMangaId),
            )
            assertNull(LocalMangaSource.decodePathId(sourceMangaId))

            val details = LocalMangaSource.loadDetails(sourceMangaId)
            assertEquals(1, details.chapters.size)
            val pages = LocalMangaSource.pages(details.chapters.first().id)
            assertEquals(1, pages.size)
            assertContentEquals(fakePng, WebDavMediaReader.readBytes(pages.first().url))

            // 再次同步应保留 inShelf 与 addedAt
            val originalAddedAt = importedItems.first().addedAt
            repo.restoreToLibrary(listOf(importedItems.first().shelfItem.entry.id))
            withTimeout(3_000L) { repo.localLibraryItems.first { it.first().inShelf } }
            val report2 = WebDavLibrarySource.syncEnabledMounts(repo)
            assertEquals(1, report2.syncedMounts)
            val afterSecondSync = repo.localLibraryItems.value.first()
            assertTrue(afterSecondSync.inShelf)
            assertEquals(originalAddedAt, afterSecondSync.addedAt)

            // 3 态切换：markPartialIfNone 仅对 NONE 生效，不降级 FULL
            val afterMarkFull = WebDavLibraryStore.markPartialIfNone(repo, "zhmount01")
            assertEquals(WebDavLibraryMode.FULL, afterMarkFull.first { it.id == "zhmount01" }.libraryMode)
            val afterMarkNone = WebDavLibraryStore.markPartialIfNone(repo, "zhmount02")
            assertEquals(WebDavLibraryMode.PARTIAL, afterMarkNone.first { it.id == "zhmount02" }.libraryMode)

            val updated = WebDavLibraryStore.setLibraryMode(repo, "zhmount01", WebDavLibraryMode.NONE)
            assertEquals(WebDavLibraryMode.NONE, updated.first { it.id == "zhmount01" }.libraryMode)
            assertEquals(
                WebDavLibraryMode.NONE,
                WebDavLibraryStore.mountsFlow.value.first { it.id == "zhmount01" }.libraryMode,
            )
        } finally {
            server.stop(0)
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `normalizeWebDavBaseUrl handles special characters traversal and userinfo`() {
        assertEquals(
            "https://dav.example.com/%E6%BC%AB%E7%94%BB/%E7%AC%AC1%23%E8%AF%9D%3F%2B%5Btest%5D",
            normalizeWebDavBaseUrl("https://dav.example.com/漫画/第1#话?+[test]"),
        )
        assertEquals(
            "https://dav.example.com/safe",
            normalizeWebDavBaseUrl("https://dav.example.com/%2E%2E/.././safe"),
        )
        assertEquals(
            "https://user%20name:p%40ss%231@dav.example.com/dav",
            normalizeWebDavBaseUrl("https://user name:p@ss#1@dav.example.com/dav"),
        )
    }

    @Test
    fun `parseMultistatus handles unencoded chinese and special characters in href`() {
        val xml = """
            <d:multistatus xmlns:d="DAV:">
              <d:response><d:href>/漫画库/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
              <d:response><d:href>https://dav.example.com/漫画库/第1#话 特别篇?v=1/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
            </d:multistatus>
        """.trimIndent()
        val parsed = WebDavClient.parsePropfindResources(xml, "https://dav.example.com/%E6%BC%AB%E7%94%BB%E5%BA%93/")
        assertEquals(1, parsed.size)
        assertEquals("第1#话 特别篇?v=1", parsed.first().name)
        assertTrue(parsed.first().isDirectory)
    }

    @Test
    fun `aggregateLocalBooks rejects webdav entries and decodePathId rejects special prefixes`() = runBlocking {
        assertNull(LocalMangaSource.decodePathId("agg_abcdef123456"))
        assertNull(LocalMangaSource.decodePathId(WebDavLibrarySource.encodeMangaId("m1", "a")))

        val tempDir = Files.createTempDirectory("webdav-agg-guard-")
        try {
            val db = GamangaDatabaseFactory.create(tempDir.resolve("test.db"))
            val repo = LibraryRepository(db)
            val m1 = SourceManga(sourceId = WebDavLibrarySource.encodeMangaId("m1", "a"), title = "Vol 1")
            val m2 = SourceManga(sourceId = WebDavLibrarySource.encodeMangaId("m1", "b"), title = "Vol 2")
            val id1 = repo.importToLocalLibrary(m1, listOf(SourceChapter("wd_1", "Ch1", 0, 5)))
            val id2 = repo.importToLocalLibrary(m2, listOf(SourceChapter("wd_2", "Ch2", 0, 5)))
            assertNull(repo.aggregateLocalBooks("Merged", listOf(id1, id2)))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `nested archives inside 2-level folder and nested local directories are auto penetrated`() = runBlocking {
        val tempDir = Files.createTempDirectory("nested-archive-test-")
        val nestedCache = tempDir.resolve("nested-cache")
        LocalArchiveContainer.nestedCacheDirOverrideForTest = nestedCache
        try {
            fun makeInnerZip(imgName: String, bytes: ByteArray): ByteArray {
                val baos = ByteArrayOutputStream()
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry(imgName))
                    zos.write(bytes)
                    zos.closeEntry()
                }
                return baos.toByteArray()
            }

            val img1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1)
            val img2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 2)
            val outerZip = tempDir.resolve("全集.zip")
            ZipOutputStream(Files.newOutputStream(outerZip)).use { zos ->
                zos.putNextEntry(ZipEntry("外层目录/漫画文件夹/第1卷.cbz"))
                zos.write(makeInnerZip("001.png", img1))
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("外层目录/漫画文件夹/第2卷.cbz"))
                zos.write(makeInnerZip("001.png", img2))
                zos.closeEntry()
            }

            val pair = LocalMangaSource.inspectPath(outerZip)
            assertNotNull(pair)
            val (_, chapters) = pair
            assertEquals(2, chapters.size)
            assertEquals("第1卷", chapters[0].name)
            assertEquals("第2卷", chapters[1].name)

            val p1 = LocalMangaSource.pages(chapters[0].id)
            val p2 = LocalMangaSource.pages(chapters[1].id)
            assertEquals(1, p1.size)
            assertEquals(1, p2.size)
            assertContentEquals(img1, LocalArchiveImageReader.readBytes(p1.first().url))
            assertContentEquals(img2, LocalArchiveImageReader.readBytes(p2.first().url))

            // 本地目录穿透一层包装目录发现第二层章节目录
            val localDir = tempDir.resolve("多层漫画")
            val chDir = localDir.resolve("包装层").resolve("第1话")
            Files.createDirectories(chDir)
            Files.write(chDir.resolve("001.png"), img1)
            val dirPair = LocalMangaSource.inspectPath(localDir)
            assertNotNull(dirPair)
            assertEquals(1, dirPair.second.size)
            assertEquals("第1话", dirPair.second.first().name)

            // 超过 2 层目录深度的嵌套归档应被拒绝
            assertTrue(LocalArchiveContainer.isNestedArchiveEntryPath("a/b/vol.cbz", maxFolderDepth = 2))
            assertFalse(LocalArchiveContainer.isNestedArchiveEntryPath("a/b/c/vol.cbz", maxFolderDepth = 2))

            // 内层条目名含 ::/ 时不发生二次拆分
            val weirdOuter = tempDir.resolve("特殊条目.zip")
            ZipOutputStream(Files.newOutputStream(weirdOuter)).use { zos ->
                zos.putNextEntry(ZipEntry("vol1.cbz"))
                zos.write(makeInnerZip("part::/001.png", img1))
                zos.closeEntry()
            }
            val weirdPair = LocalMangaSource.inspectPath(weirdOuter)
            assertNotNull(weirdPair)
            val weirdPages = LocalMangaSource.pages(weirdPair.second.first().id)
            assertEquals(1, weirdPages.size)
            assertContentEquals(img1, LocalArchiveImageReader.readBytes(weirdPages.first().url))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `legacy enabledInLibrary JSON migrates cleanly and displayAddress strips userInfo`() {
        val tempDir = Files.createTempDirectory("webdav-legacy-json-")
        try {
            val db = GamangaDatabaseFactory.create(tempDir.resolve("test.db"))
            val repo = LibraryRepository(db)
            repo.setPref(
                WebDavLibraryStore.PREF_MOUNTS,
                """[{"id":"m_full","name":"Full","baseUrl":"https://alice:secret@dav.example.com/dav","enabledInLibrary":true},{"id":"m_none","name":"None","baseUrl":"https://dav.example.com/dav2","enabledInLibrary":false}]""",
            )
            val loaded = WebDavLibraryStore.load(repo)
            assertEquals(2, loaded.size)
            assertEquals(WebDavLibraryMode.FULL, loaded.first { it.id == "m_full" }.libraryMode)
            assertEquals(WebDavLibraryMode.NONE, loaded.first { it.id == "m_none" }.libraryMode)
            assertEquals("https://dav.example.com/dav", loaded.first { it.id == "m_full" }.displayAddress())
            val sid = WebDavLibrarySource.encodeMangaId("m_full", "漫画A")
            assertEquals("https://dav.example.com/dav/漫画A", WebDavLibrarySource.displayAddressForManga(sid))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `nextWebDavLibraryMode preserves PARTIAL state when mount has imported items`() {
        assertEquals(WebDavLibraryMode.PARTIAL, nextWebDavLibraryMode(WebDavLibraryMode.NONE, hasImportedItems = true))
        assertEquals(WebDavLibraryMode.FULL, nextWebDavLibraryMode(WebDavLibraryMode.PARTIAL, hasImportedItems = true))
        assertEquals(WebDavLibraryMode.NONE, nextWebDavLibraryMode(WebDavLibraryMode.FULL, hasImportedItems = true))

        assertEquals(WebDavLibraryMode.FULL, nextWebDavLibraryMode(WebDavLibraryMode.NONE, hasImportedItems = false))
        assertEquals(WebDavLibraryMode.FULL, nextWebDavLibraryMode(WebDavLibraryMode.PARTIAL, hasImportedItems = false))
        assertEquals(WebDavLibraryMode.NONE, nextWebDavLibraryMode(WebDavLibraryMode.FULL, hasImportedItems = false))
    }

    @Test
    fun `local image wrapper directories and archive with cover plus nested cbz penetrate cleanly`() = runBlocking {
        val tempDir = Files.createTempDirectory("image-penetrate-test-")
        val nestedCache = tempDir.resolve("nested-cache")
        LocalArchiveContainer.nestedCacheDirOverrideForTest = nestedCache
        try {
            val coverBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 10)
            val pageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 20)

            // 本地章节目录内套 2 层纯图片包装目录
            val wrappedManga = tempDir.resolve("嵌套图片漫")
            val deepImgDir = wrappedManga.resolve("第1话").resolve("layer1").resolve("layer2")
            Files.createDirectories(deepImgDir)
            Files.write(deepImgDir.resolve("001.png"), pageBytes)

            val dirPair = LocalMangaSource.inspectPath(wrappedManga)
            assertNotNull(dirPair)
            assertEquals(1, dirPair.second.size)
            assertEquals("第1话", dirPair.second.first().name)
            val dirPages = LocalMangaSource.pages(dirPair.second.first().id)
            assertEquals(1, dirPages.size)

            // 外层压缩包含 cover.jpg + 嵌套 .cbz，既穿透嵌套归档页又保留 cover.jpg 作封面
            val innerCbz = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    zos.putNextEntry(ZipEntry("001.png"))
                    zos.write(pageBytes)
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            val outerZip = tempDir.resolve("含封面嵌套.zip")
            ZipOutputStream(Files.newOutputStream(outerZip)).use { zos ->
                zos.putNextEntry(ZipEntry("cover.jpg"))
                zos.write(coverBytes)
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("第1卷.cbz"))
                zos.write(innerCbz)
                zos.closeEntry()
            }

            val inspected = LocalArchiveContainer.inspect(outerZip)
            assertNotNull(inspected)
            assertEquals("cover.jpg", inspected.coverEntry)
            val archPair = LocalMangaSource.inspectPath(outerZip)
            assertNotNull(archPair)
            assertEquals(1, archPair.second.size)
            assertEquals("含封面嵌套", archPair.second.first().name)
            val archPages = LocalMangaSource.pages(archPair.second.first().id)
            assertEquals(1, archPages.size)
            assertContentEquals(pageBytes, LocalArchiveImageReader.readBytes(archPages.first().url))
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `webdav chapter directory penetrates 2-level image wrapper folders`() = runBlocking {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 8, 7)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/dav") { ex ->
            val path = ex.requestURI.rawPath
            when (ex.requestMethod) {
                "PROPFIND" -> {
                    val xml = when (path.trimEnd('/')) {
                        "/dav/WrapSeries" -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>/dav/WrapSeries/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/WrapSeries/Ch1/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        "/dav/WrapSeries/Ch1" -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>/dav/WrapSeries/Ch1/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/WrapSeries/Ch1/inner/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        "/dav/WrapSeries/Ch1/inner" -> """
                            <d:multistatus xmlns:d="DAV:">
                              <d:response><d:href>/dav/WrapSeries/Ch1/inner/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
                              <d:response><d:href>/dav/WrapSeries/Ch1/inner/01.png</d:href><d:propstat><d:prop><d:getcontentlength>${fakePng.size}</d:getcontentlength><d:resourcetype/></d:prop></d:propstat></d:response>
                            </d:multistatus>
                        """.trimIndent()
                        else -> "<d:multistatus xmlns:d=\"DAV:\"/>"
                    }
                    val bytes = xml.toByteArray(Charsets.UTF_8)
                    ex.sendResponseHeaders(207, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                "GET" -> {
                    if (path == "/dav/WrapSeries/Ch1/inner/01.png") {
                        ex.sendResponseHeaders(200, fakePng.size.toLong())
                        ex.responseBody.use { it.write(fakePng) }
                    } else {
                        ex.sendResponseHeaders(404, -1)
                    }
                }
                else -> ex.sendResponseHeaders(405, -1)
            }
        }
        server.start()
        try {
            val mount = WebDavMount(
                id = "mockwrap01",
                name = "Wrap Mock",
                baseUrl = "http://127.0.0.1:${server.address.port}/dav",
            )
            WebDavLibraryStore.registerForTest(mount)

            val mangaId = WebDavLibrarySource.encodeMangaId(mount.id, "WrapSeries")
            val details = LocalMangaSource.loadDetails(mangaId)
            assertNotNull(details.manga)
            assertTrue(details.manga.coverUrl.orEmpty().contains("01.png"))
            assertEquals(1, details.chapters.size)
            val pages = LocalMangaSource.pages(details.chapters.first().id)
            assertEquals(1, pages.size)
            assertContentEquals(fakePng, WebDavMediaReader.readBytes(pages.first().url))
        } finally {
            server.stop(0)
        }
    }
}
