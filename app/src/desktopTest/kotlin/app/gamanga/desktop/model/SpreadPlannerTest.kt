package app.gamanga.desktop.model

import kotlin.test.Test
import kotlin.test.assertEquals

class SpreadPlannerTest {

    @Test
    fun `single mode maps one page per spread`() {
        val spreads = planSpreads(listOf(0.7f, 1.5f, 0.7f), ReaderMode.SINGLE, coverOffset = true)
        assertEquals(listOf(0..0, 1..1, 2..2), spreads)
    }

    @Test
    fun `double mode pairs normal pages and respects coverOffset`() {
        val ratios = listOf(0.7f, 0.7f, 0.7f, 0.7f, 0.7f)
        assertEquals(
            listOf(0..1, 2..3, 4..4),
            planSpreads(ratios, ReaderMode.DOUBLE, coverOffset = false),
        )
        assertEquals(
            listOf(0..0, 1..2, 3..4),
            planSpreads(ratios, ReaderMode.DOUBLE, coverOffset = true),
        )
    }

    @Test
    fun `double mode isolates wide spread pages without splitting`() {
        // p0 normal, p1 wide, p2 normal, p3 normal, p4 wide
        val ratios = listOf(0.7f, 1.45f, 0.7f, 0.7f, 1.3f)
        assertEquals(
            listOf(0..0, 1..1, 2..3, 4..4),
            planSpreads(ratios, ReaderMode.DOUBLE, coverOffset = false),
        )
    }

    @Test
    fun `unknown ratios default to pairing safely`() {
        val ratios = listOf<Float?>(null, null, 1.2f, null)
        assertEquals(
            listOf(0..1, 2..2, 3..3),
            planSpreads(ratios, ReaderMode.DOUBLE, coverOffset = false),
        )
    }

    @Test
    fun `stepSpreadStart and spreadChapterEdge navigate across uneven spreads`() {
        val spreads = listOf(0..0, 1..2, 3..3, 4..5)
        assertEquals(ChapterEdge.PREV, spreadChapterEdge(spreads, 0, forward = false))
        assertEquals(ChapterEdge.NONE, spreadChapterEdge(spreads, 0, forward = true))
        assertEquals(1, stepSpreadStart(spreads, 0, forward = true))
        assertEquals(3, stepSpreadStart(spreads, 2, forward = true))
        assertEquals(1, stepSpreadStart(spreads, 3, forward = false))
        assertEquals(ChapterEdge.NEXT, spreadChapterEdge(spreads, 5, forward = true))
    }
}
