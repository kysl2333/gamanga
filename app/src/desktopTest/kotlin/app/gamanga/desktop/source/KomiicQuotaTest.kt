package app.gamanga.desktop.source

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KomiicQuotaTest {

    @Test
    fun `computeQuotaLevel warns at 80 percent and exhausts at 100 percent or server signal`() {
        assertEquals(300, defaultKomiicDailyLimit(loggedIn = false))
        assertEquals(800, defaultKomiicDailyLimit(loggedIn = true))
        assertEquals(KomiicQuotaLevel.NORMAL, computeQuotaLevel(100, 300, serverExhausted = false))
        assertEquals(KomiicQuotaLevel.NORMAL, computeQuotaLevel(239, 300, serverExhausted = false))
        assertEquals(KomiicQuotaLevel.WARNING, computeQuotaLevel(240, 300, serverExhausted = false))
        assertEquals(KomiicQuotaLevel.EXHAUSTED, computeQuotaLevel(300, 300, serverExhausted = false))
        assertEquals(KomiicQuotaLevel.EXHAUSTED, computeQuotaLevel(12, 300, serverExhausted = true))
    }

    @Test
    fun `tracker counts fetched tickets persists across reloads and rolls over on new day`() {
        var persisted: String? = null
        var day = "2026-12-09"
        var now = 1000L

        KomiicQuotaTracker.installStorage(
            load = { persisted },
            save = { persisted = it },
            loggedIn = false,
            todayProvider = { day },
            nowMsProvider = { now },
        )

        var snap = KomiicQuotaTracker.recordChapterTicketsFetched(pageCount = 120, loggedIn = false)
        assertEquals(120, snap.usedPages)
        assertEquals(1, snap.usedChapters)
        assertEquals(KomiicQuotaLevel.NORMAL, snap.level)
        assertNull(formatKomiicQuotaBanner(snap))

        now += 5000L
        snap = KomiicQuotaTracker.recordChapterTicketsFetched(pageCount = 130, loggedIn = false)
        assertEquals(250, snap.usedPages)
        assertEquals(2, snap.usedChapters)
        assertEquals(KomiicQuotaLevel.WARNING, snap.level)
        assertTrue(formatKomiicQuotaBanner(snap)?.contains("83%") == true)

        // 重启重新加载当日状态：不丢失已用页数，保留自定义上限
        KomiicQuotaTracker.setCustomDailyLimit(500)
        assertNotNull(persisted)
        KomiicQuotaTracker.installStorage(
            load = { persisted },
            save = { persisted = it },
            loggedIn = true,
            todayProvider = { day },
            nowMsProvider = { now },
        )
        val reloaded = KomiicQuotaTracker.state.value
        assertEquals(250, reloaded.usedPages)
        assertEquals(500, reloaded.effectiveLimit)
        assertEquals(KomiicQuotaLevel.NORMAL, reloaded.level)

        // 服务端明确返回配额错时立刻进 EXHAUSTED，且异常识别兼容中英文关键词
        val exhausted = KomiicQuotaTracker.markServerExhausted(loggedIn = true)
        assertEquals(KomiicQuotaLevel.EXHAUSTED, exhausted.level)
        assertTrue(IllegalStateException("Komiic 接口报错：quota limit exceeded").isQuotaError)
        assertTrue(IllegalStateException("今日图片配额不足").isQuotaError)
        assertFalse(IllegalStateException("HTTP 502 Bad Gateway").isQuotaError)

        // 跨日后自动清零计数与耗尽标志，保留 customLimit
        day = "2026-12-10"
        val nextDay = KomiicQuotaTracker.refreshDayAndLogin(loggedIn = true)
        assertEquals("2026-12-10", nextDay.dayKey)
        assertEquals(0, nextDay.usedPages)
        assertEquals(0, nextDay.usedChapters)
        assertFalse(nextDay.serverExhausted)
        assertEquals(500, nextDay.effectiveLimit)
    }

    @Test
    fun `server quota payload parsing and applyServerQuota syncs real limit without blocking`() {
        val payload = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"getImageLimit":{"limit":1200,"usage":960}}"""
        ) as kotlinx.serialization.json.JsonObject
        assertEquals(960 to 1200, parseKomiicImageLimitPayload(payload))

        var persisted: String? = null
        KomiicQuotaTracker.installStorage(
            load = { persisted },
            save = { persisted = it },
            loggedIn = true,
            todayProvider = { "2026-12-10" },
            nowMsProvider = { 2000L },
        )
        val synced = KomiicQuotaTracker.applyServerQuota(usedPages = 960, dailyLimit = 1200, loggedIn = true)
        assertTrue(synced.serverSynced)
        assertEquals(1200, synced.effectiveLimit)
        assertEquals(960, synced.usedPages)
        assertEquals(KomiicQuotaLevel.WARNING, synced.level)

        val over = KomiicQuotaTracker.applyServerQuota(usedPages = 1200, dailyLimit = 1200, loggedIn = true)
        assertEquals(KomiicQuotaLevel.EXHAUSTED, over.level)
        assertTrue(formatKomiicQuotaBanner(over)?.contains("1200 / 1200") == true)
    }

    @Test
    fun `auto sync runs once on first detail open today respects 4h interval and failure cooldown and resyncs on restart`() {
        var persisted: String? = null
        var day = "2026-12-12"
        var now = 10_000L

        KomiicQuotaTracker.installStorage(
            load = { persisted },
            save = { persisted = it },
            loggedIn = true,
            todayProvider = { day },
            nowMsProvider = { now },
        )

        // 当日首次打开详情页：需要静默同步一次；并发重复进入应被 in-flight 拦截
        assertTrue(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))
        assertFalse(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))

        // 若首次失败：进入 5 分钟冷却，不反复打接口；过冷却后允许重试
        KomiicQuotaTracker.finishAutoSync(succeeded = false)
        now += 60_000L
        assertFalse(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))
        now += KOMIIC_AUTO_SYNC_FAILURE_COOLDOWN_MS
        assertTrue(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))

        // 同步成功后：同会话 4 小时内不再重复拉取，本地自行递增消耗
        KomiicQuotaTracker.applyServerQuota(usedPages = 80, dailyLimit = 800, loggedIn = true)
        KomiicQuotaTracker.finishAutoSync(succeeded = true)
        now += 60_000L
        assertFalse(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))

        // 超过 4 小时后再次点开 Komiic 详情页：重新同步
        now += KOMIIC_AUTO_SYNC_INTERVAL_MS
        assertTrue(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))
        KomiicQuotaTracker.applyServerQuota(usedPages = 120, dailyLimit = 800, loggedIn = true)
        KomiicQuotaTracker.finishAutoSync(succeeded = true)

        // 模拟程序重启：installStorage 重置 sessionSynced，下次打开详情页会重新同步一次
        now += 30_000L
        KomiicQuotaTracker.installStorage(
            load = { persisted },
            save = { persisted = it },
            loggedIn = true,
            todayProvider = { day },
            nowMsProvider = { now },
        )
        assertEquals(120, KomiicQuotaTracker.state.value.usedPages)
        assertTrue(KomiicQuotaTracker.tryBeginAutoSync(loggedIn = true))
        KomiicQuotaTracker.finishAutoSync(succeeded = true)
    }
}
