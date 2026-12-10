package app.gamanga.desktop.source

import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KomgaSourceTest {

    @Test
    fun `parses series list detail books and pages`() = runBlocking {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        val source = KomgaSource(
            baseUrl = "http://nas.local:25600/",
            authHeaders = { mapOf("X-API-Key" to "komga-secret") },
            fetcher = { url, headers ->
                requests += url to headers
                when {
                    url.contains("/api/v1/series?") -> """
                        {
                          "content": [
                            {
                              "id": "ser-1",
                              "name": "One Piece",
                              "metadata": {
                                "title": "海贼王",
                                "status": "ONGOING",
                                "summary": "大航海时代",
                                "genres": ["冒险"],
                                "tags": ["热血"]
                              },
                              "booksMetadata": {
                                "authors": [{"name": "尾田荣一郎", "role": "writer"}],
                                "releaseDate": "1997-07-22"
                              }
                            }
                          ]
                        }
                    """.trimIndent()
                    url.endsWith("/api/v1/series/ser-1") -> """
                        {
                          "id": "ser-1",
                          "name": "One Piece",
                          "metadata": { "title": "海贼王", "status": "ONGOING" },
                          "booksMetadata": { "authors": [{"name": "尾田荣一郎"}] }
                        }
                    """.trimIndent()
                    url.contains("/api/v1/series/ser-1/books") -> """
                        {
                          "content": [
                            {
                              "id": "bk-1",
                              "name": "Vol 01",
                              "metadata": { "title": "第 1 卷", "number": "1" },
                              "media": { "pagesCount": 192 }
                            },
                            {
                              "id": "bk-2",
                              "name": "Vol 02",
                              "metadata": { "title": "", "number": "2" },
                              "media": { "pagesCount": 188 }
                            }
                          ]
                        }
                    """.trimIndent()
                    url.endsWith("/api/v1/books/bk-1/pages") -> """
                        [
                          { "number": 1, "width": 1200, "height": 1800 },
                          { "number": 2, "width": 1200, "height": 1800 }
                        ]
                    """.trimIndent()
                    else -> error("unexpected url: $url")
                }
            },
        )

        val list = source.search("海贼王", page = 0, pageSize = 20)
        assertEquals(1, list.size)
        assertEquals("ser-1", list[0].sourceId)
        assertEquals("海贼王", list[0].title)
        assertEquals("尾田荣一郎", list[0].author)
        assertEquals(1997, list[0].year)
        assertEquals(listOf("冒险", "热血"), list[0].tags)
        assertEquals("http://nas.local:25600/api/v1/series/ser-1/thumbnail", list[0].coverUrl)
        assertEquals("komga-secret", requests[0].second["X-API-Key"])

        val detail = source.detail("ser-1")
        assertNotNull(detail)
        assertEquals("海贼王", detail?.title)

        val chapters = source.chapters("ser-1")
        assertEquals(2, chapters.size)
        assertEquals("第 1 卷", chapters[0].name)
        assertEquals(192, chapters[0].pageCount)
        assertEquals("Vol 02", chapters[1].name)

        val pages = source.pages("bk-1")
        assertEquals(2, pages.size)
        assertEquals("http://nas.local:25600/api/v1/books/bk-1/pages/1", pages[0].url)
        assertEquals(1200, pages[0].width)
        assertEquals("komga-secret", pages[0].requestHeaders()["X-API-Key"])
    }

    @Test
    fun `source config roundtrips auth fields and builds auth headers`() {
        val raw = mapOf(
            SourceType.KOMGA to SourceEndpoint(baseUrl = "http://127.0.0.1:25600", apiKey = "k-123"),
            SourceType.OPDS to SourceEndpoint(baseUrl = "http://127.0.0.1:8080/opds", username = "alice", password = "pw"),
        )
        val encoded = SourceConfig.encode(raw)
        val decoded = SourceConfig.decode(encoded)
        assertEquals("k-123", decoded[SourceType.KOMGA]?.apiKey)
        assertEquals("alice", decoded[SourceType.OPDS]?.username)
        assertEquals("pw", decoded[SourceType.OPDS]?.password)

        val komgaHeaders = SourceConfig.previewAuthHeaders(SourceType.KOMGA, decoded[SourceType.KOMGA]!!)
        assertEquals("k-123", komgaHeaders["X-API-Key"])

        val opdsHeaders = SourceConfig.previewAuthHeaders(SourceType.OPDS, decoded[SourceType.OPDS]!!)
        assertTrue(opdsHeaders["Authorization"]?.startsWith("Basic ") == true)
    }

    @Test
    fun `lists remote libraries and browses paginated series`() = runBlocking {
        val urls = mutableListOf<String>()
        val source = KomgaSource(
            baseUrl = "http://nas.local:25600",
            authHeaders = { mapOf("X-API-Key" to "k") },
            fetcher = { url, _ ->
                urls += url
                when {
                    url.endsWith("/api/v1/libraries") -> """
                        [
                          { "id": "lib-1", "name": "日漫" },
                          { "id": "lib-2", "name": "国漫" }
                        ]
                    """.trimIndent()
                    url.contains("/api/v1/series?") -> """
                        {
                          "content": [
                            { "id": "s-1", "name": "Manga A", "metadata": { "title": "漫画甲" } }
                          ],
                          "last": false,
                          "totalElements": 42
                        }
                    """.trimIndent()
                    else -> error("unexpected url: $url")
                }
            },
        )

        val libs = source.remoteLibraries()
        assertEquals(listOf(RemoteLibrary("lib-1", "日漫"), RemoteLibrary("lib-2", "国漫")), libs)

        val page = source.browseLibrary(libraryId = "lib-1", keyword = "", page = 0, pageSize = 20)
        assertEquals(1, page.items.size)
        assertEquals("漫画甲", page.items[0].title)
        assertTrue(page.hasMore)
        assertEquals(42, page.totalCount)
        assertTrue(urls.last().contains("library_id=lib-1"))
    }
}
