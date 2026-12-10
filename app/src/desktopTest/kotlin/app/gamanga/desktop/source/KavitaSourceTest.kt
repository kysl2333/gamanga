package app.gamanga.desktop.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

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
        assertEquals("http://nas.local:5000/api/Image/series-cover?seriesId=42&apiKey=$stubAuth", hits[0].coverUrl)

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
        assertEquals("http://nas.local:5000/api/Reader/image?chapterId=101&page=0&apiKey=$stubAuth", pages[0].url)
        assertEquals("http://nas.local:5000/api/Reader/image?chapterId=101&page=2&apiKey=$stubAuth", pages[2].url)
        assertEquals("Bearer jwt-abc", pages[0].requestHeaders()["Authorization"])
    }
}
