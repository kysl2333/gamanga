package app.gamanga.desktop.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class OpdsSourceTest {

    @Test
    fun `parses opds 1_2 atom xml and pse page streaming`() = runBlocking {
        val rootXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:pse="http://vaemendis.net/opds-pse/ns">
              <title>My Library</title>
              <link rel="search" type="application/atom+xml" href="/opds/search?q={searchTerms}" />
              <entry>
                <title>钢之炼金术师</title>
                <id>urn:series:1</id>
                <author><name>荒川弘</name></author>
                <link rel="subsection" type="application/atom+xml" href="/opds/series/1" />
                <link rel="http://opds-spec.org/image/thumbnail" href="/opds/cover/1.jpg" />
              </entry>
            </feed>
        """.trimIndent()

        val seriesXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:pse="http://vaemendis.net/opds-pse/ns">
              <title>钢之炼金术师</title>
              <entry>
                <title>第 1 卷</title>
                <id>urn:book:10</id>
                <link rel="http://vaemendis.net/opds-pse/stream"
                      type="image/jpeg"
                      href="/opds/book/10/page/{pageNumber}"
                      pse:count="3" />
              </entry>
            </feed>
        """.trimIndent()

        val source = OpdsSource(
            baseUrl = "http://nas.local:8080/opds",
            authHeaders = { mapOf("Authorization" to "Basic dXNlcjpwdw==") },
            fetcher = { url, _ ->
                when {
                    url == "http://nas.local:8080/opds" -> rootXml
                    url.contains("/opds/search?q=") -> rootXml
                    url == "http://nas.local:8080/opds/series/1" -> seriesXml
                    else -> error("unexpected url: $url")
                }
            },
        )

        val hits = source.search("钢之炼金术师")
        assertEquals(1, hits.size)
        assertEquals("http://nas.local:8080/opds/series/1", hits[0].sourceId)
        assertEquals("http://nas.local:8080/opds/cover/1.jpg", hits[0].coverUrl)
        assertEquals("荒川弘", hits[0].author)

        val chapters = source.chapters(hits[0].sourceId)
        assertEquals(1, chapters.size)
        assertEquals("第 1 卷", chapters[0].name)
        assertEquals(3, chapters[0].pageCount)

        val pages = source.pages(chapters[0].id)
        assertEquals(3, pages.size)
        assertEquals("http://nas.local:8080/opds/book/10/page/1", pages[0].url)
        assertEquals("http://nas.local:8080/opds/book/10/page/3", pages[2].url)
        assertEquals("Basic dXNlcjpwdw==", pages[0].requestHeaders()["Authorization"])
    }

    @Test
    fun `parses opds 2_0 json catalog and readingOrder pages`() = runBlocking {
        val catalogJson = """
            {
              "metadata": { "title": "OPDS 2.0 Feed" },
              "links": [
                { "rel": "search", "href": "/opds/v2/search?q={query}", "templated": true }
              ],
              "publications": [
                {
                  "metadata": {
                    "identifier": "pub-1",
                    "title": "电锯人 第 1 卷",
                    "author": { "name": "藤本树" }
                  },
                  "images": [{ "href": "/covers/csm1.jpg" }],
                  "readingOrder": [
                    { "href": "/pages/1.webp" },
                    { "href": "/pages/2.webp" }
                  ]
                }
              ]
            }
        """.trimIndent()

        val feed = parseOpdsFeed(catalogJson, "http://nas.local:8080/opds/v2")
        assertEquals("http://nas.local:8080/opds/v2/search?q={query}", feed.searchTemplate)
        assertEquals(1, feed.entries.size)
        val entry = feed.entries[0]
        assertEquals("电锯人 第 1 卷", entry.title)
        assertEquals("藤本树", entry.author)
        assertEquals("http://nas.local:8080/covers/csm1.jpg", entry.coverUrl)

        val ref = decodeOpdsChapterRef(entry.chapterId)
        assertEquals(2, ref?.pageCount)
        assertEquals(
            listOf("http://nas.local:8080/pages/1.webp", "http://nas.local:8080/pages/2.webp"),
            ref?.directPageUrls,
        )
    }
}
