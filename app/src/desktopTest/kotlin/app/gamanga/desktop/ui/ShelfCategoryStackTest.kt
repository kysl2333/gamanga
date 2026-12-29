package app.gamanga.desktop.ui

import app.gamanga.desktop.data.ShelfCategoryFilter
import app.gamanga.desktop.model.MangaCategory
import app.gamanga.desktop.ui.library.orderedShelfCategoryPills
import app.gamanga.desktop.ui.library.reduceShelfPillTap
import app.gamanga.desktop.ui.library.reorderShelfCategoryIds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShelfCategoryStackTest {

    private val cats = listOf(
        MangaCategory(id = "c1", name = "追更", sortOrder = 0),
        MangaCategory(id = "c2", name = "已完结", sortOrder = 1),
    )

    @Test
    fun orderedPillsKeepsAllFirstWhenAllSelected() {
        val pills = orderedShelfCategoryPills(
            allCount = 12,
            categories = cats,
            categoryCounts = mapOf("c1" to 5, "c2" to 4),
            uncategorizedCount = 3,
            selected = ShelfCategoryFilter.All,
        )
        assertEquals(
            listOf("全部", "追更", "已完结", "未分类"),
            pills.map { it.label },
        )
    }

    @Test
    fun orderedPillsMovesActiveCategoryToFrontAndAllToSecond() {
        val pills = orderedShelfCategoryPills(
            allCount = 12,
            categories = cats,
            categoryCounts = mapOf("c1" to 5, "c2" to 4),
            uncategorizedCount = 3,
            selected = ShelfCategoryFilter.Category("c2"),
        )
        assertEquals(
            listOf("已完结", "全部", "追更", "未分类"),
            pills.map { it.label },
        )
    }

    @Test
    fun tapReducerExpandsOnCollapsedTapAndCollapsesOnActiveSecondTap() {
        val expanded = reduceShelfPillTap(
            tapped = ShelfCategoryFilter.All,
            currentSelected = ShelfCategoryFilter.All,
            expanded = false,
            hasMultiplePills = true,
        )
        assertTrue(expanded.nextExpanded)
        assertEquals(ShelfCategoryFilter.All, expanded.nextFilter)

        val switched = reduceShelfPillTap(
            tapped = ShelfCategoryFilter.Category("c1"),
            currentSelected = ShelfCategoryFilter.All,
            expanded = true,
            hasMultiplePills = true,
        )
        assertTrue(switched.nextExpanded)
        assertEquals(ShelfCategoryFilter.Category("c1"), switched.nextFilter)

        val collapsed = reduceShelfPillTap(
            tapped = ShelfCategoryFilter.Category("c1"),
            currentSelected = ShelfCategoryFilter.Category("c1"),
            expanded = true,
            hasMultiplePills = true,
        )
        assertFalse(collapsed.nextExpanded)
        assertEquals(ShelfCategoryFilter.Category("c1"), collapsed.nextFilter)
    }

    @Test
    fun reorderShelfCategoryIdsMovesDraggedItemAndClampsBounds() {
        val ids = listOf("c1", "c2", "c3", "c4")
        assertEquals(listOf("c2", "c3", "c1", "c4"), reorderShelfCategoryIds(ids, "c1", 2))
        assertEquals(listOf("c4", "c1", "c2", "c3"), reorderShelfCategoryIds(ids, "c4", -5))
        assertEquals(listOf("c2", "c3", "c4", "c1"), reorderShelfCategoryIds(ids, "c1", 99))
        assertEquals(ids, reorderShelfCategoryIds(ids, "missing", 1))
        assertEquals(ids, reorderShelfCategoryIds(ids, "c2", 1))
    }
}
