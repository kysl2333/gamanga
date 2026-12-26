package app.gamanga.desktop.ui

import app.gamanga.desktop.ui.settings.SettingsCategory
import app.gamanga.desktop.ui.settings.SettingsSearchIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SettingsSearchIndexTest {

    @Test
    fun everyCategoryIsCoveredInGroupsAndIndex() {
        val grouped = SettingsSearchIndex.groups.flatMap { it.second }.toSet()
        assertEquals(SettingsCategory.entries.toSet(), grouped)

        val groupByName = SettingsSearchIndex.groups.toMap()
        assertEquals(
            listOf(SettingsCategory.LIBRARY, SettingsCategory.STORAGE, SettingsCategory.NETWORK),
            groupByName["书库与联网"],
        )
        assertEquals(
            listOf(SettingsCategory.PLUGIN_SOURCES, SettingsCategory.AI_PLUGINS),
            groupByName["扩展"],
        )
        SettingsSearchIndex.groups.forEach { (groupName, cats) ->
            cats.forEach { cat ->
                assertEquals(groupName, cat.group, "category ${cat.name} group mismatch")
            }
        }

        SettingsCategory.entries.forEach { cat ->
            assertTrue(
                SettingsSearchIndex.items.any { it.category == cat },
                "category ${cat.label} should have at least one searchable row",
            )
        }
    }

    @Test
    fun searchMatchesNestedCardKeywordsAndRanksTitleFirst() {
        assertTrue(SettingsSearchIndex.search("").isEmpty())
        assertTrue(SettingsSearchIndex.search("   ").isEmpty())

        val upscaleHits = SettingsSearchIndex.search("cugan")
        assertEquals(1, upscaleHits.size)
        assertEquals(SettingsCategory.AI_PLUGINS, upscaleHits.first().category)
        assertEquals("plugin.upscale", upscaleHits.first().cardKey)

        val rateHits = SettingsSearchIndex.search("安全请求限制")
        assertTrue(rateHits.any { it.cardKey == "source.rate_limit" && it.category == SettingsCategory.PLUGIN_SOURCES })

        val proxyHits = SettingsSearchIndex.search("socks5")
        assertTrue(proxyHits.any { it.cardKey == "source.proxy" && it.category == SettingsCategory.NETWORK })

        val webdavHits = SettingsSearchIndex.search("webdav")
        assertTrue(webdavHits.any { it.cardKey == "backup.webdav" && it.category == SettingsCategory.BACKUP_SYNC })

        val selfHostedHits = SettingsSearchIndex.search("komga")
        assertTrue(selfHostedHits.any { it.cardKey == "source.self_hosted" && it.category == SettingsCategory.LIBRARY })

        val searchSecondaryHits = SettingsSearchIndex.search("二级页")
        assertTrue(searchSecondaryHits.any { it.id == "general.search_secondary" && it.cardKey == "general.modules" && it.category == SettingsCategory.GENERAL })
    }
}
