package app.gamanga.desktop.data.backup

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MihonV2HardeningTest {

    private fun newDb(): GamangaDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        GamangaDatabase.Schema.create(driver)
        return GamangaDatabase(driver)
    }

    private fun encodePackedVarInts(values: List<Long>): ByteArray {
        val out = ByteArrayOutputStream()
        for (value in values) {
            var v = value
            while (true) {
                val b = (v and 0x7F).toInt()
                v = v ushr 7
                if (v == 0L) {
                    out.write(b)
                    break
                }
                out.write(b or 0x80)
            }
        }
        return out.toByteArray()
    }

    @Test
    fun parsesUncompressedProtoWithOfficialSchemaFieldsAndSyExtensions() {
        val cat = Proto().string(1, "追更中").long(2, 5L).long(3, 99L).build()
        val src = Proto().string(1, "示例站").long(2, 12345L).string(3, "zh").build()
        val ch = Proto()
            .string(1, "/c/1")
            .string(3, "某汉化组") // 仅提供 scanlator，验证 name 不串台
            .bool(4, true)
            .bool(5, true) // bookmark=true，lastPageRead 未设，必须为 0 而非 1
            .float(9, 1f)
            .string(14, "1")
            .string(15, "01")
            .string(16, "汉化A")
            .build()
        val hist = Proto().string(1, "/c/1").long(2, 1_700_000_000_000L).long(3, 45_000L).build()
        val manga = Proto()
            .long(1, 12345L)
            .string(2, "/m/1")
            .string(3, "原标题")
            .string(6, "原简介")
            .string(7, "奇幻")
            .string(9, "javascript:alert(1)") // 非 http/https 必须过滤
            .bytes(16, ch)
            .bytes(17, encodePackedVarInts(listOf(5L))) // packed BackupManga.categories
            .bytes(104, hist) // 官方 BackupHistory field 104
            .string(603, "https://example.test/custom-cover.jpg")
            .string(800, "自定义标题")
            .string(802, "自定义作者")
            .string(804, "自定义简介")
            .string(805, "科幻")
            .bool(100, true)
            .build()
        val rawProto = Proto()
            .bytes(1, manga)
            .bytes(2, cat)
            .bytes(101, src)
            .build()

        val parsed = parseMihonBackup(rawProto) // 未压缩 .proto 直接解析
        assertEquals(1, parsed.manga.size)
        val m = parsed.manga.first()
        assertEquals(12345L, m.sourceId)
        assertEquals(listOf("追更中"), m.categoryNames)
        assertEquals("https://example.test/custom-cover.jpg", m.thumbnailUrl)
        assertEquals("自定义标题", m.customTitle)
        assertEquals("自定义作者", m.customAuthor)
        assertEquals("自定义简介", m.customDescription)
        assertEquals(listOf("科幻"), m.customGenres)
        assertEquals(listOf("奇幻"), m.genres)

        val c = m.chapters.first()
        assertEquals("/c/1", c.name) // 未串台 scanlator
        assertEquals("某汉化组", c.scanlator)
        assertTrue(c.bookmark)
        assertEquals(0L, c.lastPageRead) // 未把 bookmark(5) 误读成页码 1
        assertEquals(1_700_000_000_000L, c.lastReadAt)
        assertEquals(45_000L, c.readDurationMs)
        assertEquals("1", c.volume)
        assertEquals("01", c.number)
        assertEquals(listOf("汉化A"), c.scanlators)
    }

    @Test
    fun supportsLegacyBrokenHistoryField102() {
        val ch = Proto().string(1, "/c/1").string(2, "第1话").bool(4, true).float(9, 1f).build()
        val hist = Proto().string(1, "/c/1").long(2, 1_650_000_000_000L).build()
        val manga = Proto()
            .long(1, 1L)
            .string(2, "/m/legacy")
            .string(3, "旧历史漫画")
            .bytes(16, ch)
            .bytes(102, hist)
            .build()
        val parsed = parseMihonBackup(gzip(Proto().bytes(1, manga).build()))
        assertEquals(1_650_000_000_000L, parsed.manga.first().chapters.first().lastReadAt)
    }

    @Test
    fun duplicateUrlsAcrossDifferentSourcesProduceUniqueEntryKeys() {
        val m1 = Proto().long(1, 100L).string(2, "/same").string(3, "书A").build()
        val m2 = Proto().long(1, 200L).string(2, "/same").string(3, "书B").build()
        val parsed = parseMihonBackup(gzip(Proto().bytes(1, m1).bytes(1, m2).build()))
        assertEquals(2, parsed.manga.size)
        assertNotEquals(parsed.manga[0].entryKey, parsed.manga[1].entryKey)
        val preview = buildMihonPreview(parsed, emptySet())
        assertEquals(2, preview.rows.map { it.entryKey }.toSet().size)
    }

    @Test
    fun historyOnlyModeRetainsInLibraryFalseAndRestoresBookmarkAndCategories() = runBlocking {
        val db = newDb()
        val repo = LibraryRepository(db)
        val srcId = SourceId.plugin("demo")
        val adapter = object : SourceAdapter {
            override val id: SourceId = srcId
            override val displayName: String = "Demo"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = listOf(
                SourceChapter(id = "ch1", name = "第1话", index = 0, pageCount = 10),
                SourceChapter(id = "nav", name = "阅读入口", index = 1, navigationOnly = true),
            )
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }
        val cat = Proto().string(1, "归档分类").long(2, 1L).build()
        val ch1 = Proto().string(1, "/c/1").string(2, "第01话").bool(4, true).bool(5, true).long(6, 15L).float(9, 1f).build()
        val mHist = Proto()
            .long(1, 10L)
            .string(2, "/hist")
            .string(3, "历史作品")
            .bytes(16, ch1)
            .bytes(17, encodePackedVarInts(listOf(1L)))
            .bool(100, false)
            .build()
        val mShelf = Proto()
            .long(1, 20L)
            .string(2, "/shelf")
            .string(3, "书架作品")
            .bytes(16, ch1)
            .bytes(17, encodePackedVarInts(listOf(1L)))
            .bool(100, true)
            .build()
        val parsed = parseMihonBackup(gzip(Proto().bytes(1, mHist).bytes(1, mShelf).bytes(2, cat).build()))
        val importer = MihonImporter(db, repo) { adapter }
        val choices = listOf(
            MihonImportChoice("/hist", "历史作品", srcId, "h1", entryKey = parsed.manga[0].entryKey),
            MihonImportChoice("/shelf", "书架作品", srcId, "s1", entryKey = parsed.manga[1].entryKey),
        )
        val report = importer.importSelection(parsed, choices, mode = MihonImportMode.SHELF_AND_HISTORY)
        assertEquals(2, report.mangaImported)

        val histRow = db.mangaQueries.selectMangaById(srcId.mangaIdOf("h1")).executeAsOneOrNull()
        val shelfRow = db.mangaQueries.selectMangaById(srcId.mangaIdOf("s1")).executeAsOneOrNull()
        assertNotNull(histRow)
        assertNotNull(shelfRow)
        assertEquals(0L, histRow!!.inLibrary) // 历史作品严禁硬塞进书架
        assertEquals(1L, shelfRow!!.inLibrary)
        assertEquals(1, repo.chaptersOf(srcId.mangaIdOf("h1")).size) // navigationOnly 已过滤
        assertEquals(10, repo.progressOf(srcId.mangaIdOf("h1"))?.totalPages)
        assertEquals(9, repo.progressOf(srcId.mangaIdOf("h1"))?.page) // 钳制在 0..9
        assertEquals(1, repo.bookmarksOf(srcId.mangaIdOf("h1")).size)
        assertTrue(db.mangaQueries.selectCategoryByName("归档分类").executeAsOneOrNull() != null)
    }

    @Test
    fun rejectsLowSimilarityAutoMatchAndHandlesChapterEdgeCases() = runBlocking {
        val db = newDb()
        val repo = LibraryRepository(db)
        val srcId = SourceId.plugin("demo")
        val adapter = object : SourceAdapter {
            override val id: SourceId = srcId
            override val displayName: String = "Demo"
            override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = listOf(
                SourceManga(sourceId = "bad", title = "完全无关的另一部漫画", coverUrl = null),
            )
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = listOf(
                SourceChapter(id = "c1", name = "第1话", index = 0),
            )
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }
        val m = Proto().long(1, 9L).string(2, "/u").string(3, "进击的巨人").build()
        val parsed = parseMihonBackup(gzip(Proto().bytes(1, m).build()))
        val importer = MihonImporter(db, repo) { adapter }
        val report = importer.importSelection(parsed, listOf(MihonImportChoice("/u", "进击的巨人")))
        assertEquals(0, report.mangaImported)
        assertEquals(1, report.skipped.size)

        // 章节匹配：前导零 / 卷话隔离 / 括号分部词
        assertEquals(0, matchChapterByName("第001话", listOf("第1话", "第2话")))
        assertEquals(1, matchChapterByName("第1卷", listOf("第1话", "第1卷")))
        assertEquals(1, matchChapterByName("第10话(下)", listOf("第10话(上)", "第10话(下)")))
        assertNotEquals(chapterKey("第1卷"), chapterKey("第1话"))
        assertNotEquals(chapterKey("第10话(上)"), chapterKey("第10话(下)"))
    }

    @Test
    fun protoReaderRejectsNonPositiveFieldNumberAndExcessiveDepth() {
        val badTagBytes = byteArrayOf(0x00) // fieldNumber = 0
        assertTrue(runCatching { parseProtobuf(badTagBytes) }.exceptionOrNull() is IllegalArgumentException)

        assertTrue(
            runCatching { parseProtobuf(byteArrayOf(0x08, 0x01), depth = DEFAULT_PROTO_MAX_DEPTH + 1) }
                .exceptionOrNull() is IllegalArgumentException,
        )
        assertFalse(looksLikeImage(byteArrayOf(1, 2, 3)))
    }
}
