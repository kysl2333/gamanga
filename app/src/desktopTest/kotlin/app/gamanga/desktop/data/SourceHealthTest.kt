package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.OpdsSource
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceRegistry
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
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

    @AfterTest
    fun tearDown() {
        SourceRegistry.clearDynamicForTest()
    }

    @Test
    fun `zero hits is suspect not ok`() {
        val r = SourceHealth.report(SourceId.plugin("s1"), 0, 12)
        assertEquals(SourceStatus.SUSPECT, r.status)
        assertFalse(r.ok, "0 条不能算健康")
        assertTrue(r.detail.contains("0 条"))
    }

    @Test
    fun `hits mean ok`() {
        val r = SourceHealth.report(SourceId.plugin("s1"), 3, 12)
        assertEquals(SourceStatus.OK, r.status)
        assertTrue(r.ok)
    }

    @Test
    fun `empty hits stay green when the source opts out`() {
        // 站点允许搜索返回空结果时，只要可达就算绿灯
        val r = SourceHealth.report(SourceId.plugin("s2"), 0, 12, emptyIsSuspicious = false)
        assertEquals(SourceStatus.OK, r.status)
        assertTrue(r.ok)
        assertTrue(r.detail.contains("站点可达"), "要说清是「可达但 0 条」：${r.detail}")
    }

    @Test
    fun `status text avoids speculation words`() {
        // 状态文案不得出现模糊猜测词（如「可能/大概/建议」）
        val detail = SourceHealth.report(SourceId.plugin("s3"), 0, 1).detail
        assertFalse(detail.contains("可能"), "自检文案不能用「可能」：$detail")
    }

    @Test
    fun `checkAll skip avoids probing skipped source and preserves prior report`() = runBlocking {
        val guardedId = SourceId.plugin("guarded")
        val normalId = SourceId.plugin("s1")
        var guardedProbes = 0
        var normalProbes = 0
        fun fakeAdapter(
            id: SourceId,
            caps: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE,
            onProbe: () -> Int,
        ) = object : SourceAdapter {
            override val id = id
            override val capabilities = caps
            override val displayName = id.name
            override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
            override suspend fun detail(mangaId: String): SourceManga? = null
            override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
            override suspend fun pages(chapterId: String) = emptyList<PageImage>()
            override suspend fun probe(): Int = onProbe()
        }
        val guardedAdapter = fakeAdapter(guardedId, SourceCapabilities.STRICT_GUARD_PRESET) { guardedProbes++; 2 }
        val normalAdapter = fakeAdapter(normalId) { normalProbes++; 3 }
        SourceRegistry.registerDynamic(guardedAdapter)
        SourceRegistry.registerDynamic(normalAdapter)
        val adapters = listOf(guardedAdapter, normalAdapter)

        val first = SourceHealth.checkAll(adapters = adapters)
        assertEquals(1, guardedProbes)
        assertEquals(1, normalProbes)
        assertEquals(SourceStatus.OK, first[guardedId]?.status)

        val second = SourceHealth.checkAll(skip = setOf(guardedId), adapters = adapters)
        assertEquals(1, guardedProbes, "被跳过的源不得再次调用 probe")
        assertEquals(2, normalProbes)
        assertEquals(SourceStatus.OK, second[guardedId]?.status, "被跳过的源应保留上次报告")
    }

    @Test
    fun `opds health check marks bad html response as fail while valid empty atom feed stays ok`() = runBlocking {
        val badOpds = OpdsSource(
            baseUrl = "http://nas.local:8080/opds",
            fetcher = { _, _ -> "<html><body>Login Required</body></html>" },
        )
        val badReport = SourceHealth.checkOne(SourceId.OPDS, adapter = badOpds)
        assertEquals(SourceStatus.FAIL, badReport?.status)
        assertFalse(badReport?.ok == true)

        val validEmptyOpds = OpdsSource(
            baseUrl = "http://nas.local:8080/opds",
            fetcher = { _, _ -> """<feed xmlns="http://www.w3.org/2005/Atom"><title>Empty</title></feed>""" },
        )
        val okReport = SourceHealth.checkOne(SourceId.OPDS, adapter = validEmptyOpds)
        assertEquals(SourceStatus.OK, okReport?.status)
        assertTrue(okReport?.ok == true)
    }
}
