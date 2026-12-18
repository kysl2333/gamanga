package app.gamanga.desktop.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.data.backup.BackupMangaRecord
import app.gamanga.desktop.data.backup.BackupMangaTagRecord
import app.gamanga.desktop.data.backup.BackupSmartCollectionRecord
import app.gamanga.desktop.data.backup.BackupSnapshot
import app.gamanga.desktop.data.backup.BackupTagRecord
import app.gamanga.desktop.data.backup.SettingsConfigCodec
import app.gamanga.desktop.data.backup.mergeBackupSnapshots
import app.gamanga.desktop.db.GamangaDatabase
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

    @Test
    fun repositoryRecordsSyncTombstonesOnFavoriteTagAndSmartCollectionMutations() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)

        repo.addToLibrary(MangaEntry("k:1", "作品", SourceType.KOMIIC, "1"))
        repo.setFavorite("k:1", true)
        assertEquals(
            1L,
            db.mangaQueries.selectSyncTombstone(LibraryRepository.SYNC_ENTITY_FAVORITE, "k:1")
                .executeAsOneOrNull()?.state,
        )
        repo.setFavorite("k:1", false)
        assertEquals(
            0L,
            db.mangaQueries.selectSyncTombstone(LibraryRepository.SYNC_ENTITY_FAVORITE, "k:1")
                .executeAsOneOrNull()?.state,
        )

        val tag = repo.createOrGetTag("科幻").getOrThrow()
        repo.setMangaTags("k:1", setOf(tag.id))
        val linkKey = LibraryRepository.mangaTagTombstoneKey("k:1", tag.normalizedName)
        assertEquals(
            1L,
            db.mangaQueries.selectSyncTombstone(LibraryRepository.SYNC_ENTITY_MANGA_TAG, linkKey)
                .executeAsOneOrNull()?.state,
        )
        repo.setMangaTags("k:1", emptySet())
        assertEquals(
            0L,
            db.mangaQueries.selectSyncTombstone(LibraryRepository.SYNC_ENTITY_MANGA_TAG, linkKey)
                .executeAsOneOrNull()?.state,
        )
        repo.deleteTag(tag.id)
        assertEquals(
            0L,
            db.mangaQueries.selectSyncTombstone(LibraryRepository.SYNC_ENTITY_TAG, tag.normalizedName)
                .executeAsOneOrNull()?.state,
        )

        val sc = repo.saveSmartCollection("合集", SmartCollectionRule(), pinToBar = true).getOrThrow()
        repo.deleteSmartCollection(sc.id)
        assertEquals(
            0L,
            db.mangaQueries.selectSyncTombstone(LibraryRepository.SYNC_ENTITY_SMART_COLLECTION, sc.id)
                .executeAsOneOrNull()?.state,
        )
    }

    @Test
    fun smartCollectionRuleDecodeResultClassifiesValidUnsupportedVersionAndInvalid() {
        val validJson = SmartCollectionRule.encode(
            SmartCollectionRule(
                favorite = FavoriteFilter.ONLY_FAVORITE,
                includeAnyTagIds = setOf("t1"),
            ),
        )
        val valid = SmartCollectionRule.decodeResult(validJson)
        assertTrue(valid is SmartCollectionRuleDecodeResult.Valid)
        assertEquals(FavoriteFilter.ONLY_FAVORITE, valid.rule.favorite)
        assertEquals(setOf("t1"), valid.rule.includeAnyTagIds)

        val futureRaw = """{"v":2,"favorite":"ONLY_FAVORITE","futureField":[1,2]}"""
        val future = SmartCollectionRule.decodeResult(futureRaw)
        assertTrue(future is SmartCollectionRuleDecodeResult.UnsupportedVersion)
        assertEquals(2, future.version)
        assertEquals(futureRaw, future.raw)

        val brokenCases = listOf(
            "{not-json",
            """{"v":1,"favorite":{}}""",
            """{"v":1,"readStatus":123}""",
            """{"v":1,"localOnly":"yes"}""",
            """{"v":1,"includeAnyTagIds":"t1"}""",
            """{"v":1,"excludeTagIds":[123]}""",
            """{"v":"1"}""",
        )
        brokenCases.forEach { raw ->
            val decoded = SmartCollectionRule.decodeResult(raw)
            assertTrue(decoded is SmartCollectionRuleDecodeResult.Invalid, "Expected Invalid for: $raw")
            assertEquals(raw, decoded.raw)
        }
    }

    @Test
    fun deleteTagCleansValidRulesAndPreservesUnsupportedOrInvalidRulesWithoutRollback() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)

        val tagA = repo.createOrGetTag("热血").getOrThrow()
        val tagB = repo.createOrGetTag("日常").getOrThrow()
        val validSc = repo.saveSmartCollection(
            "正常合集",
            SmartCollectionRule(includeAnyTagIds = setOf(tagA.id, tagB.id), excludeTagIds = setOf(tagA.id)),
            pinToBar = true,
        ).getOrThrow()

        val futureRaw = """{"v":2,"includeAnyTagIds":["${tagA.id}"],"extraRule":{"mode":"strict"}}"""
        val invalidRaw = """{"v":1,"favorite":{},"includeAnyTagIds":["${tagA.id}"]}"""
        db.mangaQueries.insertSmartCollectionOrIgnore(
            id = "sc_future",
            name = "未来版本合集",
            ruleJson = futureRaw,
            pinToBar = 1L,
            sortOrder = 10L,
            updatedAt = 100L,
        )
        db.mangaQueries.insertSmartCollectionOrIgnore(
            id = "sc_invalid",
            name = "损坏合集",
            ruleJson = invalidRaw,
            pinToBar = 0L,
            sortOrder = 11L,
            updatedAt = 101L,
        )

        val deleteResult = repo.deleteTag(tagA.id)

        assertNull(db.mangaQueries.selectTagById(tagA.id).executeAsOneOrNull())
        assertEquals(1, deleteResult.cleanedSmartCollectionCount)
        assertEquals(listOf("未来版本合集", "损坏合集"), deleteResult.skippedSmartCollectionNames)

        val allAfter = db.mangaQueries.selectAllSmartCollections().executeAsList().associateBy { it.id }
        val updatedValid = SmartCollectionRule.decodeResult(allAfter.getValue(validSc.id).ruleJson)
        assertTrue(updatedValid is SmartCollectionRuleDecodeResult.Valid)
        assertEquals(setOf(tagB.id), updatedValid.rule.includeAnyTagIds)
        assertTrue(updatedValid.rule.excludeTagIds.isEmpty())
        assertEquals(futureRaw, allAfter.getValue("sc_future").ruleJson)
        assertEquals(invalidRaw, allAfter.getValue("sc_invalid").ruleJson)
    }

    @Test
    fun remapRuleJsonAndBackupMergePreserveUnsupportedOrInvalidRulesVerbatim() {
        val futureRaw = """{"v":2,"includeAnyTagIds":["t_remote"],"futureFlag":true}"""
        val invalidRaw = """{"v":1,"favorite":{},"includeAnyTagIds":["t_remote"]}"""

        assertEquals(futureRaw, SmartCollectionRule.remapRuleJson(futureRaw, emptyMap(), mapOf("t_remote" to "t_local")))
        assertEquals(invalidRaw, SmartCollectionRule.remapRuleJson(invalidRaw, emptyMap(), mapOf("t_remote" to "t_local")))

        val local = BackupSnapshot(
            tags = listOf(BackupTagRecord(id = "t_local", name = "Sci-Fi", normalizedName = "sci-fi", createdAt = 10L)),
        )
        val remote = BackupSnapshot(
            tags = listOf(BackupTagRecord(id = "t_remote", name = "sci-fi", normalizedName = "sci-fi", createdAt = 20L)),
            smartCollections = listOf(
                BackupSmartCollectionRecord(
                    id = "sc_future",
                    name = "未来合集",
                    ruleJson = futureRaw,
                    pinToBar = true,
                    sortOrder = 0,
                    updatedAt = 50L,
                ),
                BackupSmartCollectionRecord(
                    id = "sc_invalid",
                    name = "异常合集",
                    ruleJson = invalidRaw,
                    pinToBar = false,
                    sortOrder = 1,
                    updatedAt = 51L,
                ),
            ),
        )
        val merged = mergeBackupSnapshots(local, remote).merged
        val byId = merged.smartCollections.associateBy { it.id }
        assertEquals(futureRaw, byId.getValue("sc_future").ruleJson)
        assertEquals(invalidRaw, byId.getValue("sc_invalid").ruleJson)
    }
}
