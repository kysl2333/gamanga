package app.gamanga.desktop.ui.detail

import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.ui.ChapterRow
import app.gamanga.desktop.ui.chapterRows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChapterSegmentsTest {

    @Test
    fun belowOrEqualThresholdReturnsEmpty() {
        assertTrue(buildChapterSegments(0, descending = false).isEmpty())
        assertTrue(buildChapterSegments(150, descending = false).isEmpty())
        assertTrue(buildChapterSegments(150, descending = true).isEmpty())
    }

    @Test
    fun ascendingSegmentsCoverAllChaptersWithExpectedLabels() {
        val segments = buildChapterSegments(totalCount = 350, descending = false)
        assertEquals(4, segments.size)
        assertEquals("1–100 话", segments[0].label)
        assertEquals(0, segments[0].startInclusive)
        assertEquals(100, segments[0].endExclusive)
        assertEquals("101–200 话", segments[1].label)
        assertEquals("201–300 话", segments[2].label)
        assertEquals("301–350 话", segments[3].label)
        assertEquals(50, segments[3].count)
    }

    @Test
    fun descendingSegmentsStartFromNewestChapters() {
        val segments = buildChapterSegments(totalCount = 350, descending = true)
        assertEquals(4, segments.size)
        assertEquals("350–251 话", segments[0].label)
        assertEquals(0, segments[0].startInclusive)
        assertEquals(100, segments[0].endExclusive)
        assertEquals("250–151 话", segments[1].label)
        assertEquals("150–51 话", segments[2].label)
        assertEquals("50–1 话", segments[3].label)
    }

    @Test
    fun singleItemTailUsesSingleOrdinalLabelAndRespectsVolumeUnit() {
        val asc = buildChapterSegments(totalCount = 201, descending = false, unitLabel = "卷")
        assertEquals(3, asc.size)
        assertEquals("1–100 卷", asc[0].label)
        assertEquals("101–200 卷", asc[1].label)
        assertEquals("201 卷", asc[2].label)

        val desc = buildChapterSegments(totalCount = 201, descending = true, unitLabel = "卷")
        assertEquals("201–102 卷", desc[0].label)
        assertEquals("101–2 卷", desc[1].label)
        assertEquals("1 卷", desc[2].label)
    }

    @Test
    fun segmentLookupAndDefaultSelectionWorkAcrossBounds() {
        val segments = buildChapterSegments(totalCount = 250, descending = false)
        assertEquals(-1, segmentIndexForDisplay(segments, -1))
        assertEquals(0, segmentIndexForDisplay(segments, 0))
        assertEquals(0, segmentIndexForDisplay(segments, 99))
        assertEquals(1, segmentIndexForDisplay(segments, 100))
        assertEquals(2, segmentIndexForDisplay(segments, 249))
        assertEquals(-1, segmentIndexForDisplay(segments, 250))

        assertEquals(0, defaultSegmentIndex(segments, -1))
        assertEquals(2, defaultSegmentIndex(segments, 205))
        assertTrue(segments[1].containsDisplayIndex(150))
        assertFalse(segments[1].containsDisplayIndex(200))
    }

    @Test
    fun invalidParametersAndSingleSegmentThresholdGuard() {
        assertTrue(buildChapterSegments(200, descending = false, segmentSize = 0).isEmpty())
        assertTrue(buildChapterSegments(200, descending = false, segmentSize = -10).isEmpty())
        assertTrue(buildChapterSegments(180, descending = false, threshold = 150, segmentSize = 200).isEmpty())
        assertEquals(0, defaultSegmentIndex(emptyList(), 42))
        assertEquals(-1, segmentIndexForDisplay(emptyList(), 42))
    }

    @Test
    fun sliceChapterRowsPreservesBoundaryAndInternalGaps() {
        val chapters = listOf(
            SourceChapter("c1", "第1话", 1),
            SourceChapter("c2", "第2话", 2),
            // 跨段缺章：第 2 话后直接跳第 5 话
            SourceChapter("c5", "第5话", 3),
            // 段内缺章：第 5 话后直接跳第 8 话
            SourceChapter("c8", "第8话", 4),
        )
        val fullRows = chapterRows(chapters)
        val seg0 = sliceChapterRows(fullRows, 0, 2)
        val seg1 = sliceChapterRows(fullRows, 2, 4)

        assertEquals(2, seg0.size)
        assertTrue(seg0.all { it is ChapterRow.Item })

        assertEquals(4, seg1.size)
        assertTrue(seg1[0] is ChapterRow.Gap)
        assertEquals("c5", (seg1[1] as ChapterRow.Item).chapter.id)
        assertTrue(seg1[2] is ChapterRow.Gap)
        assertEquals("c8", (seg1[3] as ChapterRow.Item).chapter.id)
    }

    @Test
    fun chapterListSegmentsUseExtractedRealNumbersAndFallbackForUnnumbered() {
        val chapters = (901..1150).map { n ->
            SourceChapter("c$n", "${n}话", n - 901)
        }
        val asc = buildChapterSegments(chapters = chapters, descending = false)
        assertEquals(3, asc.size)
        assertEquals("901–1000", asc[0].label)
        assertEquals("1001–1100", asc[1].label)
        assertEquals("1101–1150", asc[2].label)

        val desc = buildChapterSegments(chapters = chapters.reversed(), descending = true)
        assertEquals(3, desc.size)
        assertEquals("1150–1051", desc[0].label)
        assertEquals("1050–951", desc[1].label)
        assertEquals("950–901", desc[2].label)

        val unnumbered = (1..160).map { i -> SourceChapter("u$i", "番外篇", i - 1) }
        val fallback = buildChapterSegments(chapters = unnumbered, descending = false)
        assertEquals(2, fallback.size)
        assertEquals("#1–100", fallback[0].label)
        assertEquals("#101–160", fallback[1].label)
    }
}
