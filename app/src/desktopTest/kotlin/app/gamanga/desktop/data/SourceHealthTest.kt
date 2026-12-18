package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.OpdsSource
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 自检三态。
 *
 * 关键约定：**搜索返回 0 条不是「健康」**——路径模板/选择器配错时不会抛异常，
 * 只会返回空列表；旧实现把 0 条算活着，配错路径会亮绿灯，自检等于失效。
 */
class SourceHealthTest {

    @Test
    fun `zero hits is suspect not ok`() {
        val r = SourceHealth.report(SourceType.GODA, 0, 12)
        assertEquals(SourceStatus.SUSPECT, r.status)
        assertFalse(r.ok, "0 条不能算健康")
        assertTrue(r.detail.contains("0 条"))
    }

    @Test
    fun `hits mean ok`() {
        val r = SourceHealth.report(SourceType.GODA, 3, 12)
        assertEquals(SourceStatus.OK, r.status)
        assertTrue(r.ok)
    }

    @Test
    fun `empty hits stay green when the source opts out`() {
        // Komiic 只要站点能通就算绿灯（搜索空结果属正常）
        val r = SourceHealth.report(SourceType.KOMIIC, 0, 12, emptyIsSuspicious = false)
        assertEquals(SourceStatus.OK, r.status)
        assertTrue(r.ok)
        assertTrue(r.detail.contains("站点可达"), "要说清是「可达但 0 条」：${r.detail}")
    }

    @Test
    fun `status text avoids speculation words`() {
        // UI-SPEC §7.1：不出现「可能/大概/建议」
        val detail = SourceHealth.report(SourceType.MANGABZ, 0, 1).detail
        assertFalse(detail.contains("可能"), "自检文案不能用「可能」：$detail")
    }

    @Test
    fun `checkAll skip avoids probing skipped source and preserves prior report`() = runBlocking {
        var copyProbes = 0
        var godaProbes = 0
        fun fakeAdapter(type: SourceType, onProbe: () -> Int) = object : SourceAdapter {
            override val type = type
            override val displayName = type.name
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
            override suspend fun pages(chapterId: String) = emptyList<PageImage>()
            override suspend fun probe(): Int = onProbe()
        }
        val adapters = listOf(
            fakeAdapter(SourceType.COPYMANGA) { copyProbes++; 2 },
            fakeAdapter(SourceType.GODA) { godaProbes++; 3 },
        )

        val first = SourceHealth.checkAll(adapters = adapters)
        assertEquals(1, copyProbes)
        assertEquals(1, godaProbes)
        assertEquals(SourceStatus.OK, first[SourceType.COPYMANGA]?.status)

        val second = SourceHealth.checkAll(skip = setOf(SourceType.COPYMANGA), adapters = adapters)
        assertEquals(1, copyProbes, "被跳过的源不得再次调用 probe")
        assertEquals(2, godaProbes)
        assertEquals(SourceStatus.OK, second[SourceType.COPYMANGA]?.status, "被跳过的源应保留上次报告")
    }

    @Test
    fun `opds health check marks bad html response as fail while valid empty atom feed stays ok`() = runBlocking {
        val badOpds = OpdsSource(
            baseUrl = "http://nas.local:8080/opds",
            fetcher = { _, _ -> "<html><body>Login Required</body></html>" },
        )
        val badReport = SourceHealth.checkOne(SourceType.OPDS, adapter = badOpds)
        assertEquals(SourceStatus.FAIL, badReport?.status)
        assertFalse(badReport?.ok == true)

        val validEmptyOpds = OpdsSource(
            baseUrl = "http://nas.local:8080/opds",
            fetcher = { _, _ -> """<feed xmlns="http://www.w3.org/2005/Atom"><title>Empty</title></feed>""" },
        )
        val okReport = SourceHealth.checkOne(SourceType.OPDS, adapter = validEmptyOpds)
        assertEquals(SourceStatus.OK, okReport?.status)
        assertTrue(okReport?.ok == true)
    }
}
