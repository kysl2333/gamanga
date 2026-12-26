package app.gamanga.desktop.ui.local

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalLibrarySelectionTest {

    @Test
    fun `retainVisibleLocalSelection prunes hidden items when filter or search narrows list`() {
        val picked = setOf("local:a", "local:b", "local:c")
        val visibleAfterSearch = setOf("local:b")
        val retained = retainVisibleLocalSelection(picked, visibleAfterSearch)
        assertEquals(setOf("local:b"), retained)
    }

    @Test
    fun `visibleSelectedLocalIds intersects picked with visible items in visible order`() {
        val picked = setOf("local:hidden", "local:2", "local:1")
        val visibleOrder = listOf("local:1", "local:3", "local:2")
        val selected = visibleSelectedLocalIds(picked, visibleOrder)
        assertEquals(listOf("local:1", "local:2"), selected)
    }

    @Test
    fun `empty visible list yields empty selection for both retain and batch action`() {
        val picked = setOf("local:a", "local:b")
        assertTrue(retainVisibleLocalSelection(picked, emptySet()).isEmpty())
        assertTrue(visibleSelectedLocalIds(picked, emptyList()).isEmpty())
    }

    @Test
    fun `removed items on list refresh are excluded from visible selection`() {
        val picked = setOf("local:deleted", "local:alive")
        val refreshedVisible = listOf("local:alive", "local:other")
        assertEquals(setOf("local:alive"), retainVisibleLocalSelection(picked, refreshedVisible.toSet()))
        assertEquals(listOf("local:alive"), visibleSelectedLocalIds(picked, refreshedVisible))
    }
}
