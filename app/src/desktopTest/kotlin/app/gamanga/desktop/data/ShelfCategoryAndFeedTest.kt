package app.gamanga.desktop.data

import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.model.UpdateFeedEntry
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceDetails
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShelfCategoryAndFeedTest {

    private lateinit var tempDir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("gamanga-cat-feed-test")
        ChapterRefresh.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        ChapterRefresh.resetForTest()
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `normalizeCategoryName and filterShelfByCategory handle boundaries`() {
        assertNull(normalizeCategoryName("   "))
        assertEquals("青年 漫", normalizeCategoryName("  青年   漫  "))
        assertEquals("a".repeat(MAX_CATEGORY_NAME_LENGTH), normalizeCategoryName("a".repeat(40)))

        val items = listOf(
            shelfItem("komga:1", "作品一"),
            shelfItem("komga:2", "作品二"),
            shelfItem("kavita:3", "作品三"),
        )
        val map = mapOf(
            "komga:1" to setOf("c1", "c2"),
            "komga:2" to setOf("c2"),
        )
        assertEquals(3, filterShelfByCategory(items, map, ShelfCategoryFilter.All).size)
        assertEquals(listOf("komga:1"), filterShelfByCategory(items, map, ShelfCategoryFilter.Category("c1")).map { it.entry.id })
        assertEquals(listOf("komga:1", "komga:2"), filterShelfByCategory(items, map, ShelfCategoryFilter.Category("c2")).map { it.entry.id })
        assertEquals(listOf("kavita:3"), filterShelfByCategory(items, map, ShelfCategoryFilter.Uncategorized).map { it.entry.id })
    }

    @Test
    fun `mergeUpdateFeed, groupUpdateFeedByDay and json codec preserve order and cap`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val day1Morning = Instant.parse("2026-12-08T01:00:00Z").toEpochMilli()
        val day1Evening = Instant.parse("2026-12-08T11:00:00Z").toEpochMilli()
        val day2Morning = Instant.parse("2026-12-09T02:00:00Z").toEpochMilli()
        val day0 = Instant.parse("2026-12-06T08:00:00Z").toEpochMilli()

        val e1 = UpdateFeedEntry("komga:1", "书A", SourceId.KOMGA, "1", null, null, addedCount = 2, latestChapterName = "第10话", totalChapters = 10, detectedAt = day1Morning)
        val e2 = UpdateFeedEntry("komga:1", "书A", SourceId.KOMGA, "1", null, null, addedCount = 3, latestChapterName = "第13话", totalChapters = 13, detectedAt = day1Evening)
        val e3 = UpdateFeedEntry("kavita:2", "书B", SourceId.KAVITA, "2", null, null, addedCount = 1, latestChapterName = "第5话", totalChapters = 5, detectedAt = day2Morning)
        val e0 = UpdateFeedEntry("komga:3", "书C", SourceId.KOMGA, "3", null, null, addedCount = 4, latestChapterName = "第8话", totalChapters = 8, detectedAt = day0)

        val merged = mergeUpdateFeed(listOf(e0, e1), listOf(e2, e3), maxSize = 10, zoneId = zone)
        assertEquals(3, merged.size)
        val todayBook = merged.first { it.mangaId == "kavita:2" }
        val yesterdayBook = merged.first { it.mangaId == "komga:1" }
        assertEquals(1, todayBook.addedCount)
        assertEquals(5, yesterdayBook.addedCount)
        assertEquals("第13话", yesterdayBook.latestChapterName)

        val grouped = groupUpdateFeedByDay(merged, nowMillis = day2Morning, zoneId = zone)
        assertEquals(listOf(UpdateDayBucket.TODAY, UpdateDayBucket.YESTERDAY, UpdateDayBucket.EARLIER), grouped.map { it.first })

        val encoded = encodeUpdateFeedJson(merged)
        val decoded = decodeUpdateFeedJson(encoded)
        assertEquals(merged, decoded)
    }

    @Test
    fun `repository category lifecycle and chapter refresh feed integration work end to end`() = runBlocking {
        val db = GamangaDatabaseFactory.create(tempDir.resolve("cat-feed.db"))
        val repo = LibraryRepository(db)

        val cat1 = repo.createCategory("热血").getOrThrow()
        assertTrue(repo.createCategory("  热血 ").isFailure, "重复分类名应拒绝")
        val cat2 = repo.createCategory("日常").getOrThrow()
        repo.categories.first { it.size == 2 }

        repo.renameCategory(cat2.id, "搞笑").getOrThrow()
        assertEquals("搞笑", repo.categories.first { list -> list.any { it.name == "搞笑" } }.first { it.id == cat2.id }.name)

        val demoSource = SourceId.plugin("demo")
        val m1Id = repo.importFromSource(
            demoSource,
            SourceManga("101", "测试漫画", null, "作者A"),
            listOf(SourceChapter("c1", "第1话", 0, 10)),
        )
        repo.shelfItems.first { items -> items.any { it.entry.id == m1Id } }

        repo.setMangaCategories(m1Id, listOf(cat1.id, cat2.id))
        val map1 = repo.mangaCategoryMap.first { it[m1Id]?.size == 2 }
        assertEquals(setOf(cat1.id, cat2.id), map1[m1Id])

        repo.deleteCategory(cat1.id)
        val map2 = repo.mangaCategoryMap.first { it[m1Id] == setOf(cat2.id) }
        assertEquals(setOf(cat2.id), map2[m1Id])
        assertEquals(1, repo.shelfItems.value.size, "删除分类绝不能删除漫画本身")

        val fakeAdapter = object : SourceAdapter {
            override val id: SourceId = demoSource
            override val capabilities: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE
            override val displayName: String = "Demo"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = listOf(
                SourceChapter("c1", "第1话", 0, 10),
                SourceChapter("c2", "第2话", 1, 12),
                SourceChapter("c3", "第3话", 2, 14),
            )
            override suspend fun loadDetails(mangaId: String, forceRefresh: Boolean): SourceDetails =
                SourceDetails(null, emptyList())
            override suspend fun pages(chapterId: String): List<app.gamanga.desktop.source.PageImage> = emptyList()
            override suspend fun probe(): Int = 0
        }

        val res = try {
            app.gamanga.desktop.source.SourceRegistry.registerDynamic(fakeAdapter)
            ChapterRefresh.run(repo, "测试刷新") { type -> if (type == demoSource) fakeAdapter else null }
        } finally {
            app.gamanga.desktop.source.SourceRegistry.clearDynamicForTest()
        }
        assertEquals(1, res.updated)
        val feed = repo.updateFeed.value
        assertEquals(1, feed.size)
        assertEquals(2, feed.first().addedCount)
        assertEquals("第3话", feed.first().latestChapterName)

        repo.clearUpdateFeed()
        assertTrue(repo.updateFeed.value.isEmpty())

        repo.removeFromLibrary(m1Id)
        assertTrue(repo.mangaCategoryMap.first { m1Id !in it }.containsKey(m1Id).not())
    }

    private fun shelfItem(id: String, title: String): LibraryRepository.ShelfItem {
        val src = SourceId.parse(id.substringBefore(':'))!!
        return LibraryRepository.ShelfItem(
            entry = MangaEntry(id, title, src, id.substringAfter(':')),
            unreadCount = 0L,
            coverColorArgb = LibraryRepository.DEFAULT_COVER_COLOR,
            pinned = false,
            chapterIndex = null,
            chapterName = null,
            percent = 0,
            lastReadAt = 0L,
        )
    }
}
