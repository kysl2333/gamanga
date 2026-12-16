package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.RemoteBrowsePage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 书架搜索的匹配规则（简繁归一化 + 拼音首字母）。
 *
 * - 「自动简体繁体相互转换，只命中一个字也能搜到」
 * - 「还要首拼音查找，比如 g 就能找到鬼灭之刃，zbwzq 就能找到装备我最强」
 */
class ZhSearchTest {

    @Test
    fun `简体搜繁体书名`() {
        // 库里同时有简体和繁体条目（用户真实书架里就有「旋风管家」和「旋風管家」）
        assertTrue(ZhSearch.matches("旋風管家", "旋风"), "简体输入应命中繁体书名")
        assertTrue(ZhSearch.matches("旋风管家", "旋風"), "繁体输入应命中简体书名")
    }

    @Test
    fun `单字也能命中`() {
        assertTrue(ZhSearch.matches("鬼灭之刃", "灭"))
        assertTrue(ZhSearch.matches("装备我最强", "装"))
    }

    @Test
    fun `拼音首字母命中`() {
        // 用户举的两个例子
        assertTrue(ZhSearch.matches("鬼灭之刃", "g"), "g 应命中鬼灭之刃")
        assertTrue(ZhSearch.matches("鬼灭之刃", "gmz"), "gmz 应命中鬼灭之刃")
        assertTrue(ZhSearch.matches("装备我最强", "zbwzq"), "zbwzq 应命中装备我最强")
        // 首字母串的中间段也算命中（contains 语义）
        assertTrue(ZhSearch.matches("装备我最强", "bwz"))
    }

    @Test
    fun `拼音不该误命中`() {
        assertFalse(ZhSearch.matches("鬼灭之刃", "xyz"))
        assertFalse(ZhSearch.matches("装备我最强", "gmzr"))
    }

    @Test
    fun `空格分词按全部命中`() {
        assertTrue(ZhSearch.matches("鬼灭之刃 第1卷", "鬼灭 卷"))
        assertFalse(ZhSearch.matches("鬼灭之刃", "鬼灭 火影"))
    }

    @Test
    fun `简体字不该被错转（字典错位回归）`() {
        // 事故：ts-characters 里混进 293 个非 BMP 生僻字，
        // 「每 2 char 一对」的等距解析整体错位，把「装」映射成「裡」，
        // 导致搜「装备」永远搜不到。这条用例锁死「简体字必须原样保留」。
        assertEquals("装备我最强", ZhSearch.normalize("装备我最强"))
        assertEquals("鬼灭之刃", ZhSearch.normalize("鬼灭之刃"))
        assertEquals("旋风管家", ZhSearch.normalize("旋风管家"))
        // 繁体仍然要能转
        assertEquals("旋风管家", ZhSearch.normalize("旋風管家"))
    }

    @Test
    fun `首字母串生成`() {
        // 数字保留、标点跳过
        assertTrue(ZhSearch.initialsOf("鬼灭之刃 第1卷").startsWith("gmzr"))
    }

    @Test
    fun `多音字首字母与中英数字混排匹配`() {
        assertTrue(ZhSearch.matches("银行", "yh"))
        assertTrue(ZhSearch.matches("银行", "yx"))
        assertTrue(ZhSearch.matches("重生之都市修仙", "cszdsxx"))
        assertTrue(ZhSearch.matches("重生之都市修仙", "zszdsxx"))
        assertTrue(ZhSearch.matches("第1话", "d1h"))
        assertTrue(ZhSearch.matches("Re:从零开始的异世界生活", "reclk"))
        assertTrue(ZhSearch.matches("Fate/Zero", "fz"))
    }

    @Test
    fun `标题与作者联合多词AND匹配`() {
        assertTrue(ZhSearch.matches("鬼灭之刃", "吾峠呼世晴", "gmzr wqh"))
        assertTrue(ZhSearch.matches("鬼灭之刃", "吾峠呼世晴", "鬼灭 吾峠"))
        assertFalse(ZhSearch.matches("鬼灭之刃", "吾峠呼世晴", "鬼灭 尾田"))
        assertTrue(ZhSearch.matches("鬼灭之刃", null, "gmz"))
        assertTrue(ZhSearch.matches("迷宫饭", "mgf"))
    }

    @Test
    fun `局域网书库服务端无拼音命中时自动回退拼音首字母检索`() = runBlocking {
        val fakeKomga = object : SourceAdapter {
            override val type = SourceType.KOMGA
            override val displayName = "Komga"
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun browseLibrary(
                libraryId: String?,
                keyword: String,
                page: Int,
                pageSize: Int,
            ): RemoteBrowsePage {
                val all = listOf(
                    SourceManga("s1", "迷宫饭", null, author = "九井谅子"),
                    SourceManga("s2", "葬送的芙莉莲", null, author = "山田钟人"),
                )
                return if (keyword.isBlank()) {
                    RemoteBrowsePage(items = all, hasMore = false, totalCount = all.size)
                } else {
                    RemoteBrowsePage(
                        items = all.filter { it.title.contains(keyword, ignoreCase = true) },
                        hasMore = false,
                        totalCount = 0,
                    )
                }
            }
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String): List<SourceChapter> = emptyList()
            override suspend fun pages(chapterId: String): List<PageImage> = emptyList()
        }

        val cache = RemoteZhCatalogCache()
        val page = cache.browseWithZhFallback(
            source = SourceType.KOMGA,
            adapter = fakeKomga,
            libraryId = null,
            keyword = "mgf",
            page = 0,
            pageSize = 36,
        )
        assertEquals(listOf("迷宫饭"), page.items.map { it.title })
    }
}
