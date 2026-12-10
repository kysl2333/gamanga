package app.gamanga.desktop.data

import org.junit.Test
import kotlin.test.assertEquals

class SearchHistoryTest {

    @Test
    fun `record trims deduplicates case insensitively and respects max entries`() {
        var list = emptyList<String>()
        list = recordSearchKeyword(list, "  ")
        assertEquals(emptyList(), list)

        list = recordSearchKeyword(list, " One Piece ")
        list = recordSearchKeyword(list, "Naruto")
        list = recordSearchKeyword(list, "one piece")
        assertEquals(listOf("one piece", "Naruto"), list)

        val capped = (1..25).fold(emptyList<String>()) { acc, i ->
            recordSearchKeyword(acc, "kw-$i", maxEntries = 20)
        }
        assertEquals(20, capped.size)
        assertEquals("kw-25", capped.first())
        assertEquals("kw-6", capped.last())
    }

    @Test
    fun `remove and restore preserve unique entries`() {
        val initial = listOf("海贼王", "火影忍者", "BLEACH")
        val afterRemove = removeSearchKeyword(initial, "bleach")
        assertEquals(listOf("海贼王", "火影忍者"), afterRemove)

        val restored = restoreSearchKeywords(afterRemove, listOf("BLEACH", "火影忍者"))
        assertEquals(listOf("BLEACH", "火影忍者", "海贼王"), restored)
    }

    @Test
    fun `encode and decode round trip and fallback on malformed json`() {
        val raw = SearchHistoryStore.encode(listOf("电锯人", " 葬送的芙莉莲 ", ""))
        assertEquals(listOf("电锯人", "葬送的芙莉莲"), SearchHistoryStore.decode(raw))
        assertEquals(emptyList(), SearchHistoryStore.decode("{not-an-array"))
        assertEquals(emptyList(), SearchHistoryStore.decode(null))
    }
}
