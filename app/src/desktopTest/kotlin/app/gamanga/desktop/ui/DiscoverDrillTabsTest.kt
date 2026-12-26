package app.gamanga.desktop.ui

import app.gamanga.desktop.source.SourceCategoryPart
import app.gamanga.desktop.source.SourceDiscoverCategorySchema
import app.gamanga.desktop.source.SourceDiscoverFilterOption
import app.gamanga.desktop.source.SourceDiscoverSchema
import app.gamanga.desktop.source.SourceDiscoverTab
import app.gamanga.desktop.ui.discover.DiscoverDrillTabKind
import app.gamanga.desktop.ui.discover.buildDiscoverDrillTabs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiscoverDrillTabsTest {

    @Test
    fun `category tab is prioritized first and disambiguated when colliding with explore tab`() {
        val schema = SourceDiscoverSchema(
            tabs = listOf(
                SourceDiscoverTab(id = "explore_0", title = "Sample"),
            ),
            category = SourceDiscoverCategorySchema(
                title = "Sample",
                parts = listOf(SourceCategoryPart(name = "分类", categories = listOf("全部", "愛情"))),
                rankingOptions = listOf(SourceDiscoverFilterOption("hot", "热门")),
            ),
        )

        val tabs = buildDiscoverDrillTabs(schema)
        assertEquals(3, tabs.size)
        assertEquals(DiscoverDrillTabKind.CATEGORY, tabs[0].kind)
        assertEquals("Sample · 分类", tabs[0].label)
        assertEquals(DiscoverDrillTabKind.EXPLORE, tabs[1].kind)
        assertEquals("Sample", tabs[1].label)
        assertEquals(DiscoverDrillTabKind.RANKING, tabs[2].kind)
        assertEquals("榜单", tabs[2].label)
    }

    @Test
    fun `category tab keeps original label when no collision and disambiguates same-suffix collision`() {
        val uniqueSchema = SourceDiscoverSchema(
            tabs = listOf(SourceDiscoverTab(id = "explore_0", title = "推荐")),
            category = SourceDiscoverCategorySchema(
                title = "全部分类",
                parts = listOf(SourceCategoryPart(name = "题材", categories = listOf("热血"))),
            ),
        )
        val tabs = buildDiscoverDrillTabs(uniqueSchema)
        assertEquals(listOf("全部分类", "推荐"), tabs.map { it.label })

        val sameSuffixSchema = SourceDiscoverSchema(
            tabs = listOf(SourceDiscoverTab(id = "explore_0", title = "漫画分类")),
            category = SourceDiscoverCategorySchema(
                title = "漫画分类",
                parts = listOf(SourceCategoryPart(name = "题材", categories = listOf("热血"))),
            ),
        )
        val suffixTabs = buildDiscoverDrillTabs(sameSuffixSchema)
        assertEquals(listOf("漫画分类 · 筛选", "漫画分类"), suffixTabs.map { it.label })
    }

    @Test
    fun `global label uniqueness covers ranking and pre-suffixed explore titles`() {
        val schema = SourceDiscoverSchema(
            tabs = listOf(
                SourceDiscoverTab(id = "explore_0", title = "热门"),
                SourceDiscoverTab(id = "explore_1", title = "热门"),
                SourceDiscoverTab(id = "explore_2", title = "热门 · 2"),
                SourceDiscoverTab(id = "explore_3", title = "榜单"),
            ),
            category = SourceDiscoverCategorySchema(
                title = "榜单",
                parts = listOf(SourceCategoryPart(name = "题材", categories = listOf("全部"))),
                rankingOptions = listOf(SourceDiscoverFilterOption("week", "周榜")),
            ),
        )
        val labels = buildDiscoverDrillTabs(schema).map { it.label }
        assertEquals(labels.size, labels.map { it.lowercase() }.toSet().size)
        assertEquals("榜单 · 分类", labels.first())
        assertEquals("榜单 · 2", labels.last())
    }

    @Test
    fun `empty schema returns empty tab list`() {
        assertTrue(buildDiscoverDrillTabs(SourceDiscoverSchema()).isEmpty())
    }
}
