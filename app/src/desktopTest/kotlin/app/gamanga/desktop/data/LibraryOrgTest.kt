package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.data.backup.BackupMangaRecord
import app.gamanga.desktop.data.backup.BackupMangaTagRecord
import app.gamanga.desktop.data.backup.BackupSmartCollectionRecord
import app.gamanga.desktop.data.backup.BackupSnapshot
import app.gamanga.desktop.data.backup.BackupTagRecord
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.backup.mergeBackupSnapshots
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.BangumiClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryOrgTest {

    private fun shelfItem(
        id: String,
        title: String = id,
        author: String? = null,
        isFavorite: Boolean = false,
        unreadCount: Long = 0L,
        chapterCount: Int = 10,
        lastReadAt: Long = 0L,
    ) = LibraryRepository.ShelfItem(
        entry = MangaEntry(
            id = id,
            title = title,
            source = SourceType.LOCAL,
            sourceMangaId = id,
            coverUrl = null,
            author = author,
        ),
        unreadCount = unreadCount,
        coverColorArgb = 0xFF909090L,
        pinned = false,
        chapterIndex = null,
        chapterName = null,
        percent = 0,
        lastReadAt = lastReadAt,
        isFavorite = isFavorite,
        bangumiSubjectId = null,
        chapterCount = chapterCount,
    )

    @Test
    fun tagNormalizationAndCleaning() {
        assertEquals("科幻", cleanTagName("  科幻  "))
        assertNull(cleanTagName("   "))
        assertEquals(normalizeTagKey("Sci-Fi"), normalizeTagKey("  sci-fi "))
    }

    @Test
    fun smartCollectionRuleJsonRoundTrip() {
        val rule = SmartCollectionRule(
            favorite = FavoriteFilter.ONLY_FAVORITE,
            readStatus = ReadStatusFilter.READING,
            includeAllCategoryIds = setOf("c1"),
            includeAnyTagIds = setOf("t1", "t2"),
            excludeTagIds = setOf("t3"),
        )
        val encoded = SmartCollectionRule.encode(rule)
        assertTrue(encoded.contains("\"v\":1"))
        val decoded = SmartCollectionRule.decode(encoded)
        assertEquals(rule, decoded)
    }

    @Test
    fun excludeTakesPrecedenceOverInclude() {
        val item = shelfItem("m1", unreadCount = 5L, chapterCount = 10, lastReadAt = 100L)
        val rule = SmartCollectionRule(
            includeAnyTagIds = setOf("t1"),
            excludeTagIds = setOf("t_bad"),
        )
        assertFalse(matchesSmartCollectionRule(item, emptySet(), setOf("t1", "t_bad"), rule))
    }

    @Test
    fun readStatusClassification() {
        assertEquals(ReadStatusFilter.UNREAD, classifyReadStatus(shelfItem("a", unreadCount = 10, chapterCount = 10, lastReadAt = 0L)))
        assertEquals(ReadStatusFilter.READING, classifyReadStatus(shelfItem("b", unreadCount = 4, chapterCount = 10, lastReadAt = 50L)))
        assertEquals(ReadStatusFilter.COMPLETED, classifyReadStatus(shelfItem("c", unreadCount = 0, chapterCount = 10, lastReadAt = 50L)))
    }

    @Test
    fun filterShelfByTagsAndOr() {
        val a = shelfItem("a")
        val b = shelfItem("b")
        val tagMap = mapOf(
            "a" to setOf("t1", "t2"),
            "b" to setOf("t1"),
        )
        assertEquals(listOf("a"), filterShelfByTags(listOf(a, b), tagMap, setOf("t1", "t2"), TagFilterMode.AND).map { it.entry.id })
        assertEquals(listOf("a", "b"), filterShelfByTags(listOf(a, b), tagMap, setOf("t1", "t2"), TagFilterMode.OR).map { it.entry.id })
    }

    @Test
    fun bangumiParseItemPreservesTagCountsSortedDesc() {
        val raw = """
            {
              "id": 1234,
              "name": "Test Manga",
              "name_cn": "测试漫画",
              "type": 1,
              "platform": "漫画",
              "tags": [
                {"name": "低热", "count": 5},
                {"name": "高热", "count": 120},
                {"name": "中热", "count": 40}
              ]
            }
        """.trimIndent()
        val item = BangumiClient.parseItem(Json.parseToJsonElement(raw).jsonObject)
        assertNotNull(item)
        assertEquals(listOf("高热" to 120, "中热" to 40, "低热" to 5), item.tagCounts)
        assertEquals(listOf("高热", "中热", "低热"), item.tags)
    }

    @Test
    fun backupMergeDedupsTagsRemapsRelationsAndMergesFavorite() {
        val local = BackupSnapshot(
            manga = listOf(
                BackupMangaRecord(
                    id = "local:1", title = "A", source = "LOCAL", sourceMangaId = "1",
                    coverUrl = null, coverColorHex = "FF000000", author = null, addedAt = 10L,
                    inLibrary = false, isFavorite = true, bangumiSubjectId = 42,
                ),
            ),
            tags = listOf(BackupTagRecord(id = "t_local", name = "Sci-Fi", normalizedName = "sci-fi", createdAt = 10L)),
            mangaTags = listOf(BackupMangaTagRecord(mangaId = "local:1", tagId = "t_local")),
            smartCollections = listOf(
                BackupSmartCollectionRecord(
                    id = "sc1", name = "旧名", ruleJson = SmartCollectionRule.encode(SmartCollectionRule()),
                    pinToBar = false, sortOrder = 0, updatedAt = 10L,
                ),
            ),
        )
        val remote = BackupSnapshot(
            manga = listOf(
                BackupMangaRecord(
                    id = "local:1", title = "A", source = "LOCAL", sourceMangaId = "1",
                    coverUrl = null, coverColorHex = "FF000000", author = null, addedAt = 10L,
                    inLibrary = true, isFavorite = false, bangumiSubjectId = null,
                ),
            ),
            tags = listOf(BackupTagRecord(id = "t_remote", name = "sci-fi", normalizedName = "sci-fi", createdAt = 5L)),
            mangaTags = listOf(BackupMangaTagRecord(mangaId = "local:1", tagId = "t_remote")),
            smartCollections = listOf(
                BackupSmartCollectionRecord(
                    id = "sc1", name = "新名",
                    ruleJson = SmartCollectionRule.encode(SmartCollectionRule(favorite = FavoriteFilter.ONLY_FAVORITE)),
                    pinToBar = true, sortOrder = 1, updatedAt = 50L,
                ),
            ),
        )
        val merged = mergeBackupSnapshots(local, remote).merged
        val m = merged.manga.single()
        assertTrue(m.inLibrary)
        assertTrue(m.isFavorite)
        assertEquals(42, m.bangumiSubjectId)
        assertEquals(1, merged.tags.size)
        assertEquals(1, merged.mangaTags.size)
        assertEquals(merged.tags.single().id, merged.mangaTags.single().tagId)
        assertEquals("新名", merged.smartCollections.single().name)
        assertTrue(merged.smartCollections.single().pinToBar)
    }

    @Test
    fun settingsAllowlistContainsShowFavorites() {
        assertTrue(AppModeSettings.KEY_SHOW_FAVORITES in SettingsConfigCodec.ALLOWLIST_KEYS)
    }
}
