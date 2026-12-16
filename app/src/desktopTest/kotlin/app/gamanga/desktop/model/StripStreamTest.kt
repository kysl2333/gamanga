package app.gamanga.desktop.model

import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StripStreamTest {

    private fun pages(prefix: String, count: Int) =
        (0 until count).map { i -> PageImage("https://img.example.com/$prefix/$i.jpg") }

    @Test
    fun `flattenStripFeed expands first chunk directly and inserts dividers between chunks`() {
        val c0 = StripChapterChunk(0, SourceChapter("c0", "第1话", 0), pages("c0", 2))
        val c1 = StripChapterChunk(1, SourceChapter("c1", "第2话", 1), pages("c1", 2))
        val rows = flattenStripFeed(listOf(c0, c1))
        assertEquals(5, rows.size)
        assertTrue(rows[0] is StripFeedRow.Page && rows[0].chapterIndex == 0)
        assertTrue(rows[1] is StripFeedRow.Page && (rows[1] as StripFeedRow.Page).pageIndex == 1)
        val div = rows[2] as StripFeedRow.Divider
        assertEquals(1, div.chapterIndex)
        assertEquals("第2话", div.chapterName)
        assertEquals("第1话", div.prevChapterName)
        assertTrue(rows[3] is StripFeedRow.Page && rows[3].chapterIndex == 1 && (rows[3] as StripFeedRow.Page).pageIndex == 0)
        assertTrue(rows[4] is StripFeedRow.Page && rows[4].chapterIndex == 1 && (rows[4] as StripFeedRow.Page).pageIndex == 1)
    }

    @Test
    fun `locateStripRow maps page and divider rows accurately and handles empty list`() {
        assertNull(locateStripRow(emptyList(), 0))
        val rows = flattenStripFeed(
            listOf(
                StripChapterChunk(0, SourceChapter("c0", "第1话", 0), pages("c0", 2)),
                StripChapterChunk(1, SourceChapter("c1", "第2话", 1), pages("c1", 3)),
            )
        )
        assertEquals(0 to 0, locateStripRow(rows, -1))
        assertEquals(0 to 1, locateStripRow(rows, 1))
        assertEquals(1 to 0, locateStripRow(rows, 2)) // divider
        assertEquals(1 to 2, locateStripRow(rows, 99))
    }

    @Test
    fun `trimStripChunks removes oldest chunk only when active is at least 2 ahead and returns exact removed rows`() {
        val chunks = (0..3).map { idx ->
            StripChapterChunk(idx, SourceChapter("c$idx", "第${idx + 1}话", idx), pages("c$idx", 3))
        }
        val (keptUnchanged, removed0) = trimStripChunks(chunks, activeChapterIndex = 1, maxKeep = 3)
        assertEquals(4, keptUnchanged.size)
        assertEquals(0, removed0)

        val (trimmed, removedRows) = trimStripChunks(chunks, activeChapterIndex = 2, maxKeep = 3)
        assertEquals(listOf(1, 2, 3), trimmed.map { it.chapterIndex })
        // 原第0话 3页 + 第1话前面的 Divider 1行 = 4行
        assertEquals(4, removedRows)
        val newRows = flattenStripFeed(trimmed)
        assertEquals(2 to 0, locateStripRow(newRows, flattenStripFeed(chunks).indexOfFirst {
            it is StripFeedRow.Page && it.chapterIndex == 2 && it.pageIndex == 0
        } - removedRows))
    }

    @Test
    fun `trimStripChunks handles descending non-contiguous and empty first chunk accurately`() {
        val desc = listOf(10, 9, 8, 7).map { idx ->
            StripChapterChunk(idx, SourceChapter("c$idx", "第${idx}话", idx), pages("c$idx", 2))
        }
        assertEquals(flattenStripFeed(desc).size, countStripFeedRows(desc))
        val (trimmedDesc, removedDesc) = trimStripChunks(desc, activeChapterIndex = 8, maxKeep = 3)
        assertEquals(listOf(9, 8, 7), trimmedDesc.map { it.chapterIndex })
        assertEquals(flattenStripFeed(desc).size - flattenStripFeed(trimmedDesc).size, removedDesc)
        val descTargetRow = flattenStripFeed(desc).indexOfFirst {
            it is StripFeedRow.Page && it.chapterIndex == 8 && it.pageIndex == 0
        }
        assertEquals(8 to 0, locateStripRow(flattenStripFeed(trimmedDesc), descTargetRow - removedDesc))

        val nonContig = listOf(2, 15, 16, 17).map { idx ->
            StripChapterChunk(idx, SourceChapter("c$idx", "第${idx}话", idx), pages("c$idx", 3))
        }
        val (trimmedNc, removedNc) = trimStripChunks(nonContig, activeChapterIndex = 16, maxKeep = 3)
        assertEquals(listOf(15, 16, 17), trimmedNc.map { it.chapterIndex })
        assertEquals(flattenStripFeed(nonContig).size - flattenStripFeed(trimmedNc).size, removedNc)

        val emptyFirst = listOf(
            StripChapterChunk(0, SourceChapter("c0", "第1话", 0), emptyList()),
            StripChapterChunk(1, SourceChapter("c1", "第2话", 1), pages("c1", 2)),
            StripChapterChunk(2, SourceChapter("c2", "第3话", 2), pages("c2", 2)),
            StripChapterChunk(3, SourceChapter("c3", "第4话", 3), pages("c3", 2)),
        )
        assertEquals(flattenStripFeed(emptyFirst).size, countStripFeedRows(emptyFirst))
        val (trimmedEmpty, removedEmpty) = trimStripChunks(emptyFirst, activeChapterIndex = 2, maxKeep = 3)
        assertEquals(listOf(1, 2, 3), trimmedEmpty.map { it.chapterIndex })
        assertEquals(0, removedEmpty)
        assertEquals(flattenStripFeed(emptyFirst).size - flattenStripFeed(trimmedEmpty).size, removedEmpty)
    }
}
