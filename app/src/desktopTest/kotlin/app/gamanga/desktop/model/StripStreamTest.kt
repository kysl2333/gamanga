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

    @Test
    fun `shouldMarkReadOnJump never marks manual jump as read and requires tail observation`() {
        // 手动跳章即使到达尾页也不标已读
        assertTrue(!shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.MANUAL, observedMaxPage = 19, pageCount = 20))
        // 边缘翻章/自动滚屏仅在向前且观察到尾页时标已读
        assertTrue(shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.EDGE_REACHED, observedMaxPage = 18, pageCount = 20))
        assertTrue(shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.AUTO_SCROLL_END, observedMaxPage = 19, pageCount = 20))
        assertTrue(!shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.EDGE_REACHED, observedMaxPage = 5, pageCount = 20))
        assertTrue(!shouldMarkReadOnJump(delta = -1, reason = ChapterJumpReason.EDGE_REACHED, observedMaxPage = 19, pageCount = 20))
    }

    @Test
    fun `evaluateStripChapterTransition marks read only on forward scroll with observed tail`() {
        val ascChunks = listOf(
            StripChapterChunk(0, SourceChapter("c0", "第1话", 0), pages("c0", 10)),
            StripChapterChunk(1, SourceChapter("c1", "第2话", 1), pages("c1", 10)),
        )
        // 反向回滚（第2话 -> 第1话）：绝不误标已读
        val backward = evaluateStripChapterTransition(
            chunks = ascChunks,
            fromChapterIndex = 1,
            toChapterIndex = 0,
            expectedNextChapterIndex = 2,
            observedMaxPage = 9,
            prevPageCount = 10,
        )
        assertTrue(!backward.isForward)
        assertTrue(!backward.shouldMarkPrevRead)
        assertEquals(9, backward.prevProgressPage)

        // 向前跨章但未读到尾页：不标已读，进度保持已观察页
        val forwardIncomplete = evaluateStripChapterTransition(
            chunks = ascChunks,
            fromChapterIndex = 0,
            toChapterIndex = 1,
            expectedNextChapterIndex = 1,
            observedMaxPage = 3,
            prevPageCount = 10,
        )
        assertTrue(forwardIncomplete.isForward)
        assertTrue(!forwardIncomplete.shouldMarkPrevRead)
        assertEquals(3, forwardIncomplete.prevProgressPage)

        // 向前跨章且观察到尾页（含倒序章节流）：标已读并落尾页
        val descChunks = listOf(
            StripChapterChunk(5, SourceChapter("c5", "第1话", 5), pages("c5", 10)),
            StripChapterChunk(4, SourceChapter("c4", "第2话", 4), pages("c4", 10)),
        )
        val forwardDesc = evaluateStripChapterTransition(
            chunks = descChunks,
            fromChapterIndex = 5,
            toChapterIndex = 4,
            expectedNextChapterIndex = 4,
            observedMaxPage = 8,
            prevPageCount = 10,
        )
        assertTrue(forwardDesc.isForward)
        assertTrue(forwardDesc.shouldMarkPrevRead)
        assertEquals(9, forwardDesc.prevProgressPage)
    }

    @Test
    fun `short chapters of 1 or 2 pages and null observedMaxPage follow boundary rules`() {
        // 1 页短章：观察到第 0 页即到达尾页；未观察（null）绝不标已读
        assertTrue(hasObservedChapterTail(observedMaxPage = 0, pageCount = 1))
        assertTrue(!hasObservedChapterTail(observedMaxPage = null, pageCount = 1))
        assertTrue(shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.EDGE_REACHED, observedMaxPage = 0, pageCount = 1))
        assertTrue(!shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.EDGE_REACHED, observedMaxPage = null, pageCount = 1))

        // 2 页短章：默认 tailTolerance=2 时观察到第 0 页即可；tailTolerance=1 时须观察到第 1 页；null 时永不标已读
        assertTrue(hasObservedChapterTail(observedMaxPage = 0, pageCount = 2, tailTolerance = 2))
        assertTrue(!hasObservedChapterTail(observedMaxPage = 0, pageCount = 2, tailTolerance = 1))
        assertTrue(hasObservedChapterTail(observedMaxPage = 1, pageCount = 2, tailTolerance = 1))
        assertTrue(!hasObservedChapterTail(observedMaxPage = null, pageCount = 2, tailTolerance = 2))
        assertTrue(!shouldMarkReadOnJump(delta = 1, reason = ChapterJumpReason.AUTO_SCROLL_END, observedMaxPage = null, pageCount = 2))

        val shortChunks = listOf(
            StripChapterChunk(0, SourceChapter("c0", "第1话", 0), pages("c0", 1)),
            StripChapterChunk(1, SourceChapter("c1", "第2话", 1), pages("c1", 2)),
        )
        val onePageForward = evaluateStripChapterTransition(
            chunks = shortChunks,
            fromChapterIndex = 0,
            toChapterIndex = 1,
            expectedNextChapterIndex = 1,
            observedMaxPage = 0,
            prevPageCount = 1,
        )
        assertTrue(onePageForward.isForward)
        assertTrue(onePageForward.shouldMarkPrevRead)
        assertEquals(0, onePageForward.prevProgressPage)

        val unobservedForward = evaluateStripChapterTransition(
            chunks = shortChunks,
            fromChapterIndex = 0,
            toChapterIndex = 1,
            expectedNextChapterIndex = 1,
            observedMaxPage = null,
            prevPageCount = 2,
        )
        assertTrue(unobservedForward.isForward)
        assertTrue(!unobservedForward.shouldMarkPrevRead)
        assertNull(unobservedForward.prevProgressPage)
    }
}
