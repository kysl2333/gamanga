package app.gamanga.desktop.source

import app.gamanga.desktop.data.BrowseHistoryEntry
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.RemoteZhCatalogCache
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.decodeUpdateFeedJson
import app.gamanga.desktop.data.encodeUpdateFeedJson
import app.gamanga.desktop.data.backup.BackupMangaRecord
import app.gamanga.desktop.data.backup.BackupSnapshot
import app.gamanga.desktop.data.backup.encodeBackupSnapshotJson
import app.gamanga.desktop.data.backup.parseBackupSnapshotJson
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.model.UpdateFeedEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertFailsWith

class KavitaSourceTest {

    @Test
    fun `parses search detail volumes and falls back to jwt on 401`() = runBlocking {
        var authExchanged = false
        val stubAuth = "demo-auth-01"
        val source = KavitaSource(
            baseUrl = "http://nas.local:5000",
            apiKey = stubAuth,
            fetcher = { url, headers ->
                if (url.contains("/api/Search/search") && headers["Authorization"] == null) {
                    throw HttpException(url, 401, "unauthorized")
                }
                when {
                    url.contains("/api/Search/search") -> """
                        {
                          "series": [
                            { "seriesId": 42, "name": "葬送的芙莉莲" }
                          ]
                        }
                    """.trimIndent()
                    url.endsWith("/api/Series/42") -> """
                        { "id": 42, "name": "葬送的芙莉莲" }
                    """.trimIndent()
                    url.contains("/api/Series/metadata?seriesId=42") -> """
                        {
                          "summary": "勇者一行打倒魔王之后的故事",
                          "releaseYear": 2020,
                          "publicationStatus": 0,
                          "writers": [{"name": "山田钟人"}],
                          "pencillers": [{"name": "阿部司"}],
                          "genres": [{"title": "奇幻"}],
                          "tags": [{"title": "治愈"}]
                        }
                    """.trimIndent()
                    url.contains("/api/Series/volumes?seriesId=42") -> """
                        [
                          {
                            "number": 1,
                            "minNumber": 1,
                            "name": "1",
                            "chapters": [
                              { "id": 101, "number": "1", "minNumber": 1, "titleName": "第 1 话 冒险的终点", "pages": 58, "isSpecial": false },
                              { "id": 102, "number": "2", "minNumber": 2, "titleName": "第 2 话 没必要说谎", "pages": 24, "isSpecial": false }
                            ]
                          }
                        ]
                    """.trimIndent()
                    url.contains("/api/Reader/chapter-info?chapterId=101") -> """
                        { "pages": 3 }
                    """.trimIndent()
                    else -> error("unexpected url: $url")
                }
            },
            postFetcher = { url, _, _ ->
                if (url.contains("/api/Plugin/authenticate")) {
                    authExchanged = true
                    """{ "token": "jwt-abc" }"""
                } else error("unexpected post: $url")
            },
        )

        val hits = source.search("芙莉莲")
        assertEquals(true, authExchanged)
        assertEquals(1, hits.size)
        assertEquals("42", hits[0].sourceId)
        assertEquals("http://nas.local:5000/api/Image/series-cover?seriesId=42", hits[0].coverUrl)
        assertFalse(hits[0].coverUrl.orEmpty().contains("apiKey", ignoreCase = true))

        val detail = source.detail("42")
        assertNotNull(detail)
        assertEquals("山田钟人 / 阿部司", detail?.author)
        assertEquals("ONGOING", detail?.status)
        assertEquals(2020, detail?.year)
        assertEquals(listOf("奇幻", "治愈"), detail?.tags)

        val chapters = source.chapters("42")
        assertEquals(2, chapters.size)
        assertEquals("101", chapters[0].id)
        assertEquals(58, chapters[0].pageCount)
        assertEquals(ChapterKind.CHAPTER, chapters[0].kind)

        val pages = source.pages("101")
        assertEquals(3, pages.size)
        assertEquals("http://nas.local:5000/api/Reader/image?chapterId=101&page=0", pages[0].url)
        assertEquals("http://nas.local:5000/api/Reader/image?chapterId=101&page=2", pages[2].url)
        assertFalse(pages.any { it.url.contains("apiKey", ignoreCase = true) })
        assertEquals("Bearer jwt-abc", pages[0].requestHeaders()["Authorization"])
    }

    @Test
    fun `wire-time kavita media auth attaches apiKey only for same-origin media endpoints`() {
        val allowed = setOf("http://nas.local:5000")
        val headers = mapOf("x-api-key" to "secret-kavita-key")

        val coverWire = attachKavitaMediaAuthIfNeeded(
            url = "http://nas.local:5000/api/Image/series-cover?seriesId=42",
            headers = headers,
            type = SourceType.KAVITA,
            allowedOrigins = allowed,
            authPolicy = AuthHeaderPolicy.ExplicitOnly(allowed),
        )
        assertEquals("http://nas.local:5000/api/Image/series-cover?seriesId=42&apiKey=secret-kavita-key", coverWire)

        val pageWire = attachKavitaMediaAuthIfNeeded(
            url = "http://nas.local:5000/api/Reader/image?chapterId=101&page=0",
            headers = headers,
            type = SourceType.KAVITA,
            allowedOrigins = allowed,
            authPolicy = AuthHeaderPolicy.ExplicitOnly(allowed),
        )
        assertEquals("http://nas.local:5000/api/Reader/image?chapterId=101&page=0&apiKey=secret-kavita-key", pageWire)

        val crossOrigin = attachKavitaMediaAuthIfNeeded(
            url = "http://evil.example:5000/api/Image/series-cover?seriesId=42",
            headers = headers,
            type = SourceType.KAVITA,
            allowedOrigins = allowed,
            authPolicy = AuthHeaderPolicy.ExplicitOnly(allowed),
        )
        assertEquals("http://evil.example:5000/api/Image/series-cover?seriesId=42", crossOrigin)

        val nonMedia = attachKavitaMediaAuthIfNeeded(
            url = "http://nas.local:5000/api/Series/42",
            headers = headers,
            type = SourceType.KAVITA,
            allowedOrigins = allowed,
            authPolicy = AuthHeaderPolicy.ExplicitOnly(allowed),
        )
        assertEquals("http://nas.local:5000/api/Series/42", nonMedia)

        val noAuthPolicy = attachKavitaMediaAuthIfNeeded(
            url = "http://nas.local:5000/api/Image/series-cover?seriesId=42",
            headers = headers,
            type = SourceType.KAVITA,
            allowedOrigins = allowed,
            authPolicy = AuthHeaderPolicy.None,
        )
        assertEquals("http://nas.local:5000/api/Image/series-cover?seriesId=42", noAuthPolicy)
    }

    @Test
    fun `sensitive query params are stripped from http errors, browse history, backups, and download cache`() {
        val dirtyUrl = "http://nas.local:5000/api/Image/series-cover?seriesId=42&apiKey=top-secret-123&token=tok-9"
        val cleanUrl = Http.stripSensitiveQueryParams(dirtyUrl)
        assertEquals("http://nas.local:5000/api/Image/series-cover?seriesId=42", cleanUrl)

        val ex = HttpException(dirtyUrl, 500, "failed for $dirtyUrl")
        assertFalse(ex.url.contains("top-secret-123"))
        assertFalse(ex.message.orEmpty().contains("top-secret-123"))
        assertFalse(ex.snippet.contains("top-secret-123"))

        val historyEncoded = BrowseHistoryStore.encode(
            listOf(
                BrowseHistoryEntry(
                    source = SourceType.KAVITA,
                    sourceMangaId = "42",
                    title = "测试",
                    coverUrl = dirtyUrl,
                    author = null,
                    visitedAt = 1L,
                )
            )
        )
        assertFalse(historyEncoded.contains("top-secret-123"))
        val decodedHistory = BrowseHistoryStore.decode(historyEncoded)
        assertEquals(cleanUrl, decodedHistory.single().coverUrl)

        val snapshot = BackupSnapshot(
            createdAt = 1L,
            manga = listOf(
                BackupMangaRecord(
                    id = "kavita:42",
                    title = "测试",
                    source = SourceType.KAVITA.name,
                    sourceMangaId = "42",
                    coverUrl = dirtyUrl,
                    coverColorHex = null,
                    author = null,
                    addedAt = 1L,
                )
            ),
            chapters = emptyList(),
            prefs = mapOf(
                "browse.history" to """[{"source":"KAVITA","sourceMangaId":"42","title":"测试","coverUrl":"$dirtyUrl","visitedAt":1}]"""
            ),
        )
        val backupBytes = encodeBackupSnapshotJson(snapshot)
        assertFalse(backupBytes.decodeToString().contains("top-secret-123"))
        val parsed = parseBackupSnapshotJson(backupBytes.decodeToString())
        assertEquals(cleanUrl, parsed.manga.single().coverUrl)
        assertFalse(parsed.prefs["browse.history"].orEmpty().contains("top-secret-123"))

        val tempDir = Files.createTempDirectory("gamanga-dl-cache-clean-")
        try {
            val dirtyCacheFile = tempDir.resolve(".pages-cache.json")
            Files.writeString(
                dirtyCacheFile,
                """{"savedAt":${System.currentTimeMillis()},"pages":[{"url":"http://nas.local:5000/api/Reader/image?chapterId=1&page=0&apiKey=leak-key"}]}""",
            )
            val readDirty = DownloadManager.readCachedPageList(tempDir)
            assertNull(readDirty)
            assertFalse(Files.exists(dirtyCacheFile))

            DownloadManager.writeCachedPageList(
                tempDir,
                listOf(PageImage(url = "http://nas.local:5000/api/Reader/image?chapterId=1&page=0&apiKey=leak-key")),
            )
            assertTrue(Files.exists(dirtyCacheFile))
            assertFalse(Files.readString(dirtyCacheFile).contains("leak-key"))
            val readClean = DownloadManager.readCachedPageList(tempDir)
            assertEquals("http://nas.local:5000/api/Reader/image?chapterId=1&page=0", readClean?.single()?.url)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `update feed encoding decoding and backup snapshot strip sensitive query params`() {
        val dirtyUrl = "http://nas.local:5000/api/Image/series-cover?seriesId=42&apiKey=feed-secret-789&token=tok-5"
        val cleanUrl = "http://nas.local:5000/api/Image/series-cover?seriesId=42"

        val entry = UpdateFeedEntry(
            mangaId = "kavita:42",
            title = "测试更新",
            source = SourceType.KAVITA,
            sourceMangaId = "42",
            coverUrl = dirtyUrl,
            author = "作者",
            addedCount = 2,
            latestChapterName = "第 3 话",
            totalChapters = 3,
            detectedAt = 1000L,
        )
        val encoded = encodeUpdateFeedJson(listOf(entry))
        assertFalse(encoded.contains("feed-secret-789"))
        assertFalse(encoded.contains("tok-5"))

        val rawDirtyJson = """[{"mangaId":"kavita:42","title":"测试更新","source":"KAVITA","sourceMangaId":"42","coverUrl":"$dirtyUrl","addedCount":2,"totalChapters":3,"detectedAt":1000}]"""
        val decoded = decodeUpdateFeedJson(rawDirtyJson)
        assertEquals(1, decoded.size)
        assertEquals(cleanUrl, decoded.single().coverUrl)

        val snapshot = BackupSnapshot(
            createdAt = 1L,
            manga = emptyList(),
            chapters = emptyList(),
            prefs = mapOf(LibraryRepository.PREF_UPDATE_FEED to rawDirtyJson),
        )
        val backupJson = encodeBackupSnapshotJson(snapshot).decodeToString()
        assertFalse(backupJson.contains("feed-secret-789"))
        assertFalse(backupJson.contains("tok-5"))
        val parsed = parseBackupSnapshotJson(backupJson)
        val parsedFeed = decodeUpdateFeedJson(parsed.prefs[LibraryRepository.PREF_UPDATE_FEED])
        assertEquals(cleanUrl, parsedFeed.single().coverUrl)
    }

    @Test
    fun `inferSourceType distinguishes komga and kavita on same host with different ports`() {
        val prevLoaded = SourceConfig.loaded
        val prevRaw = SourceConfig.rawSnapshot()
        val tempFile = Files.createTempFile("gamanga-source-config-", ".json").toFile()
        try {
            val testConfig = mapOf(
                SourceType.KOMGA to SourceEndpoint(baseUrl = "http://nas.local:25600"),
                SourceType.KAVITA to SourceEndpoint(baseUrl = "http://nas.local:5000"),
            )
            tempFile.writeText(SourceConfig.encode(testConfig), Charsets.UTF_8)
            SourceConfig.load(tempFile)

            assertEquals(
                SourceType.KAVITA,
                inferSourceType("http://nas.local:5000/api/Image/series-cover?seriesId=42"),
            )
            assertEquals(
                SourceType.KAVITA,
                inferSourceType("http://nas.local:5000/api/Reader/image?chapterId=101&page=0"),
            )
            assertEquals(
                SourceType.KOMGA,
                inferSourceType("http://nas.local:25600/api/v1/series/1/thumbnail"),
            )
        } finally {
            if (prevLoaded && prevRaw.isNotEmpty()) {
                tempFile.writeText(SourceConfig.encode(prevRaw), Charsets.UTF_8)
                SourceConfig.load(tempFile)
            } else {
                SourceConfig.reset()
            }
            tempFile.delete()
        }
    }

    @Test
    fun `browseLibrary keyword with selected libraryId scopes query to sub-library and supports pinyin fallback`() = runBlocking {
        val postedBodies = mutableListOf<String>()
        val source = KavitaSource(
            baseUrl = "http://nas.local:5000",
            apiKey = "k-test",
            fetcher = { url, _ ->
                error("should not call unscoped global search when all-v2 succeeds: $url")
            },
            postFetcher = { url, body, _ ->
                postedBodies += body
                when {
                    // 组合查询：库 2 + 关键词 "芙莉莲"
                    body.contains("\"field\":19") && body.contains("\"value\":\"2\"") && body.contains("\"field\":1") -> {
                        if (body.contains("\"value\":\"仅一库有\"")) {
                            "[]"
                        } else if (body.contains("\"value\":\"fll\"")) {
                            "[]"
                        } else if (url.contains("PageNumber=1")) {
                            """[{"id":201,"name":"芙莉莲","libraryId":2},{"id":101,"name":"芙莉莲","libraryId":1}]"""
                        } else {
                            "[]"
                        }
                    }
                    // 库 2 全量目录（供拼音回补）
                    body.contains("\"field\":19") && body.contains("\"value\":\"2\"") -> {
                        """[{"id":201,"name":"葬送的芙莉莲","libraryId":2}]"""
                    }
                    else -> "[]"
                }
            },
        )

        // 两库同名书：仅保留子书库 2 条目，过滤掉跨库条目
        val scoped = source.browseLibrary(libraryId = "2", keyword = "芙莉莲", page = 0, pageSize = 20)
        assertEquals(listOf("201"), scoped.items.map { it.sourceId })
        assertEquals(1, scoped.totalCount)
        assertFalse(scoped.hasMore)
        assertTrue(postedBodies.first().contains("\"combination\":1"))

        // 仅另一库命中时当前子书库返回 0 条
        val otherOnly = source.browseLibrary(libraryId = "2", keyword = "仅一库有", page = 0, pageSize = 20)
        assertTrue(otherOnly.items.isEmpty())
        assertEquals(0, otherOnly.totalCount)

        // 结合 RemoteZhCatalogCache 拼音回补：只回补当前子书库 2，且 totalCount 准确
        val cache = RemoteZhCatalogCache()
        val pinyinPage = cache.browseWithZhFallback(
            source = SourceType.KAVITA,
            adapter = source,
            libraryId = "2",
            keyword = "fll",
            page = 0,
            pageSize = 20,
        )
        assertEquals(listOf("201"), pinyinPage.items.map { it.sourceId })
        assertEquals(1, pinyinPage.totalCount)
        assertFalse(pinyinPage.hasMore)
    }

    @Test
    fun `browseLibrary keyword falls back to filtered search when all-v2 rejects seriesName filter`(): Unit = runBlocking {
        // 情况 A：/api/Search/search 返回 libraryId，按库过滤并分页
        val legacyWithLibId = KavitaSource(
            baseUrl = "http://nas.local:5000",
            fetcher = { url, _ ->
                assertTrue(url.contains("/api/Search/search"))
                """
                    {
                      "series": [
                        { "seriesId": 10, "name": "同名词-库1", "libraryId": 1 },
                        { "seriesId": 20, "name": "同名词-库2-A", "libraryId": 2 },
                        { "seriesId": 21, "name": "同名词-库2-B", "libraryId": 2 }
                      ]
                    }
                """.trimIndent()
            },
            postFetcher = { url, _, _ -> throw HttpException(url, 400, "unsupported filter field") },
        )
        val p0 = legacyWithLibId.browseLibrary(libraryId = "2", keyword = "同名词", page = 0, pageSize = 1)
        assertEquals(listOf("20"), p0.items.map { it.sourceId })
        assertEquals(2, p0.totalCount)
        assertTrue(p0.hasMore)

        val p1 = legacyWithLibId.browseLibrary(libraryId = "2", keyword = "同名词", page = 1, pageSize = 1)
        assertEquals(listOf("21"), p1.items.map { it.sourceId })
        assertEquals(2, p1.totalCount)
        assertFalse(p1.hasMore)

        // 情况 B：/api/Search/search 无 libraryId 且无法查询库成员 -> 显式报错阻止跨库泄露
        val unverifiable = KavitaSource(
            baseUrl = "http://nas.local:5000",
            fetcher = { _, _ -> """{"series":[{"seriesId":10,"name":"同名词"}]}""" },
            postFetcher = { url, _, _ -> throw HttpException(url, 404, "not found") },
        )
        assertFailsWith<IllegalStateException> {
            unverifiable.browseLibrary(libraryId = "2", keyword = "同名词", page = 0, pageSize = 10)
        }
    }
}
