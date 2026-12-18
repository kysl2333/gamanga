package app.gamanga.desktop.source

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.ui.reader.adjacentChapterIndex
import app.gamanga.desktop.ui.reader.groupedChapterPosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 章节「话 / 卷」分离。
 *
 * 真实现场数据来自本机库：Komiic 圣诞 `komiic:1882` 共 432 条，
 * 其中 216 条是话（18~52 页）、216 条是卷（184~200 页），
 * 两边 serial 都只有 `01/02/03…`，所以旧的「按名字排序」会把它们交错排成
 * 01(52页) / 01(192页) / 02(26页) / 02(192页)…
 */
class ChapterKindTest {

    @Test
    fun `名字带卷标记的判卷，带话标记的判话`() {
        assertEquals(ChapterKind.VOLUME, chapterKindOf("第3卷"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("3卷"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("卷3"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("Vol.3"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("Book 12"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("第十二冊"))

        assertEquals(ChapterKind.CHAPTER, chapterKindOf("第12話"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("12话"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("012"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("2.2"))
    }

    @Test
    fun `番外优先于卷话，且不把全一篇当卷`() {
        assertEquals(ChapterKind.EXTRA, chapterKindOf("番外篇"))
        assertEquals(ChapterKind.EXTRA, chapterKindOf("第1卷 特別篇"))
        assertEquals(ChapterKind.EXTRA, chapterKindOf("贺图"))
        assertEquals(ChapterKind.EXTRA, chapterKindOf("後記"))
        // 站点常用的「全一篇」既不是卷也不是话：没有编号，交给结构证据
        assertEquals(ChapterKind.UNKNOWN, chapterKindOf("全一篇"))
    }

    @Test
    fun `Komiic 真实数据 话卷成对同号 靠页数证据分离`() {
        // 复刻 komiic:1882 的前 6 条真实数据
        val raw = listOf(
            "01" to 52, "01" to 192,
            "02" to 26, "02" to 192,
            "03" to 24, "03" to 192,
        ).mapIndexed { i, (name, pages) -> SourceChapter("c$i", name, i, pages) }

        val resolved = resolveChapterKinds(raw)

        // 192 页那份是卷、几十页那份是话
        assertEquals(
            listOf(
                ChapterKind.CHAPTER, ChapterKind.VOLUME,
                ChapterKind.CHAPTER, ChapterKind.VOLUME,
                ChapterKind.CHAPTER, ChapterKind.VOLUME,
            ),
            resolved.map { it.kind },
        )
    }

    @Test
    fun `页数差距不够大时不猜，避免把厚话误判成卷`() {
        // 60 页 vs 100 页只有 1.67 倍，不足以证明是两套体系
        val raw = listOf(
            SourceChapter("a", "01", 0, 60),
            SourceChapter("b", "01", 1, 100),
        )
        val resolved = resolveChapterKinds(raw)
        assertTrue(resolved.none { it.kind == ChapterKind.VOLUME }, "证据不足时不许判卷")
    }

    @Test
    fun `页数差距够但大的一方不足 80 页也不判卷`() {
        val raw = listOf(
            SourceChapter("a", "01", 0, 20),
            SourceChapter("b", "01", 1, 70),
        )
        val resolved = resolveChapterKinds(raw)
        assertTrue(resolved.none { it.kind == ChapterKind.VOLUME })
    }

    @Test
    fun `源自带类型优先于名字与结构推断`() {
        // Komiic 的 type=book 已在源里写成 VOLUME；名字只是 "01"，页数也只是 52，
        // 结构推断会认为它是话——但源说了算。
        val raw = listOf(
            SourceChapter("a", "01", 0, 52, kind = ChapterKind.VOLUME),
            SourceChapter("b", "02", 1, 26),
        )
        val resolved = resolveChapterKinds(raw)
        assertEquals(ChapterKind.VOLUME, resolved[0].kind)
        assertEquals(ChapterKind.CHAPTER, resolved[1].kind)
    }

    @Test
    fun `显式卷名不会被重复编号推断改掉`() {
        val raw = listOf(
            SourceChapter("a", "第1卷", 0, 190),
            SourceChapter("b", "第1话", 1, 19),
        )
        val resolved = resolveChapterKinds(raw)
        assertEquals(ChapterKind.VOLUME, resolved[0].kind)
        assertEquals(ChapterKind.CHAPTER, resolved[1].kind)
    }

    @Test
    fun `中文卷号能取到数字`() {
        assertEquals(11.0, chapterNumberOrNull("第十一卷"))
        assertEquals(1.0, chapterNumberOrNull("第一卷"))
        assertEquals(123.0, chapterNumberOrNull("第一百二十三话"))
        assertEquals(3.0, chapterNumberOrNull("卷三"))
        assertEquals(12.0, chapterNumberOrNull("第十二回"))
    }

    @Test
    fun `扩展卷话番外命名识别覆盖常见单行本与英文简写`() {
        assertEquals(ChapterKind.VOLUME, chapterKindOf("单行本01"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("完全版 第1卷"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("Volume 3"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("v02"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("卷三"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("上卷"))
        assertEquals(ChapterKind.VOLUME, chapterKindOf("全一卷"))

        assertEquals(ChapterKind.CHAPTER, chapterKindOf("第12回"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("Ch.5"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("Ep.2"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("第12话 v2"))
        assertEquals(ChapterKind.CHAPTER, chapterKindOf("某作完全版 第01话"))

        assertEquals(ChapterKind.EXTRA, chapterKindOf("特典小册子"))
        assertEquals(ChapterKind.EXTRA, chapterKindOf("SP 01"))
        assertEquals(ChapterKind.UNKNOWN, chapterKindOf("rev2"))
    }

    @Test
    fun `3话配对与未配对纯数字36卷通过成对基线一并判卷`() {
        val raw = mutableListOf<SourceChapter>()
        for (n in 1..3) {
            val serial = n.toString().padStart(2, '0')
            raw += SourceChapter("ch-$n", serial, raw.size, 28)
            raw += SourceChapter("vol-$n", serial, raw.size, 188)
        }
        for (n in 4..36) {
            val serial = n.toString().padStart(2, '0')
            raw += SourceChapter("vol-$n", serial, raw.size, 192)
        }

        val resolved = resolveChapterKinds(raw)
        assertEquals(3, resolved.count { it.kind == ChapterKind.CHAPTER })
        assertEquals(36, resolved.count { it.kind == ChapterKind.VOLUME })

        val singleSystem = listOf(
            SourceChapter("s1", "01", 0, 180),
            SourceChapter("s2", "02", 1, 190),
        )
        assertTrue(resolveChapterKinds(singleSystem).none { it.kind == ChapterKind.VOLUME })
    }

    @Test
    fun `显式声明为话的纯数字章节不会被页数启发式提档为卷`() {
        val raw = listOf(
            SourceChapter("ch-1", "01", 0, 28, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            SourceChapter("ch-2", "01", 1, 196, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            SourceChapter("ch-3", "02", 2, 24, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            SourceChapter("ch-4", "02", 3, 210, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
        )
        val resolved = resolveChapterKinds(raw)
        assertTrue(resolved.all { it.kind == ChapterKind.CHAPTER })
        assertTrue(resolved.all { it.kindSource == ChapterKindSource.EXPLICIT })
    }

    @Test
    fun `显式声明的话可作为页数中位数参考识别未配对高页数条目`() {
        val raw = listOf(
            SourceChapter("ch-1", "01", 0, 26, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            SourceChapter("vol-1", "01", 1, 190, kind = ChapterKind.UNKNOWN, kindSource = ChapterKindSource.UNKNOWN),
            SourceChapter("ch-2", "02", 2, 24, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            SourceChapter("vol-2", "02", 3, 192, kind = ChapterKind.UNKNOWN, kindSource = ChapterKindSource.UNKNOWN),
            SourceChapter("ch-3", "03", 4, 28, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            SourceChapter("vol-3", "03", 5, 188, kind = ChapterKind.UNKNOWN, kindSource = ChapterKindSource.UNKNOWN),
            SourceChapter("vol-4", "04", 6, 196, kind = ChapterKind.UNKNOWN, kindSource = ChapterKindSource.UNKNOWN),
        )
        val resolved = resolveChapterKinds(raw).associateBy { it.id }
        assertEquals(ChapterKind.CHAPTER, resolved.getValue("ch-1").kind)
        assertEquals(ChapterKindSource.EXPLICIT, resolved.getValue("ch-1").kindSource)
        assertEquals(ChapterKind.VOLUME, resolved.getValue("vol-1").kind)
        assertEquals(ChapterKind.VOLUME, resolved.getValue("vol-4").kind)
        assertEquals(ChapterKindSource.INFERRED, resolved.getValue("vol-4").kindSource)
    }

    @Test
    fun `持久化三列来源与兼容旧两列迁移后重加载保持分组与翻话一致`() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)

        val mangaId = repo.importToLocalLibrary(
            manga = SourceManga(sourceId = "explicit-ch", title = "显式话测试"),
            chapters = listOf(
                SourceChapter("c1", "01", 0, 24, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
                SourceChapter("c2", "01", 1, 198, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
                SourceChapter("v1", "01", 2, 200, kind = ChapterKind.VOLUME, kindSource = ChapterKindSource.EXPLICIT),
                SourceChapter("c3", "02", 3, 28, kind = ChapterKind.CHAPTER, kindSource = ChapterKindSource.EXPLICIT),
            ),
            addToShelf = false,
        )

        val entries = repo.chapterKindEntriesOf(mangaId)
        assertEquals(ChapterKindClassification(ChapterKind.CHAPTER, ChapterKindSource.EXPLICIT), entries["c2"])
        assertEquals(ChapterKindClassification(ChapterKind.VOLUME, ChapterKindSource.EXPLICIT), entries["v1"])

        val reloaded = repo.sourceChaptersOf(mangaId)
        assertEquals(
            listOf(ChapterKind.CHAPTER, ChapterKind.CHAPTER, ChapterKind.VOLUME, ChapterKind.CHAPTER),
            reloaded.map { it.kind },
        )
        assertEquals(1, adjacentChapterIndex(reloaded, 0, +1))
        assertEquals(3, adjacentChapterIndex(reloaded, 1, +1))
        assertEquals(1 to 3, groupedChapterPosition(reloaded, 1))
        assertEquals(0 to 1, groupedChapterPosition(reloaded, 2))

        // 模拟历史版本仅写入两列 `id\tkind` 的记录，验证迁移读取后不二次改写
        db.mangaQueries.upsertPref(
            "chapterKinds.$mangaId",
            listOf("c1\tCHAPTER", "c2\tCHAPTER", "v1\tVOLUME", "c3\tCHAPTER").joinToString("\n"),
        )
        val migratedEntries = repo.chapterKindEntriesOf(mangaId)
        assertEquals(ChapterKindClassification(ChapterKind.CHAPTER, ChapterKindSource.EXPLICIT), migratedEntries["c2"])
        val migratedReloaded = repo.sourceChaptersOf(mangaId)
        assertEquals(
            listOf(ChapterKind.CHAPTER, ChapterKind.CHAPTER, ChapterKind.VOLUME, ChapterKind.CHAPTER),
            migratedReloaded.map { it.kind },
        )
    }
}
