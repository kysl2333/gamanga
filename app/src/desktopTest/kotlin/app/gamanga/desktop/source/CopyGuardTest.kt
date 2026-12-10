package app.gamanga.desktop.source

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CopyGuardTest {

    @AfterTest
    fun tearDown() {
        CopyGuard.shared.clear()
    }

    @Test
    fun `classify handles long short comment and normal responses`() {
        assertEquals(
            CopyRestrictionKind.LONG to null,
            classifyCopyRestriction("請到官網更新最新APP, 曾經下載過破解版本, 等待1小時", 210),
        )
        assertEquals(
            CopyRestrictionKind.LONG to null,
            classifyCopyRestriction("限制会自动解除", null),
        )
        assertEquals(
            CopyRestrictionKind.SHORT to 45L,
            classifyCopyRestriction("""{"code":210,"message":"Expected available in 45 seconds"}""", 210),
        )
        assertEquals(
            CopyRestrictionKind.SHORT to 10L,
            classifyCopyRestriction("Expected available in 3 seconds", 210),
        )
        assertEquals(
            CopyRestrictionKind.SHORT to 600L,
            classifyCopyRestriction("Expected available in 9999 seconds", 210),
        )
        assertEquals(
            CopyRestrictionKind.SHORT to null,
            classifyCopyRestriction("too many requests", 429),
        )
        assertEquals(
            CopyRestrictionKind.SHORT to null,
            classifyCopyRestriction("", 210),
        )
        assertNull(classifyCopyRestriction("注冊用戶一天可以發5條評論", 210))
        assertEquals(
            CopyRestrictionKind.LONG to null,
            classifyCopyRestriction("熱門評論 曾經下載過破解版本 等待1小時", 210),
        )
        assertEquals(
            CopyRestrictionKind.SHORT to 30L,
            classifyCopyRestriction("评论区 Expected available in 30 seconds", 429),
        )
        assertEquals(
            app.gamanga.desktop.model.SourceType.COPYMANGA,
            inferSourceType("https://hi77-overseas.mangafuna.xyz/cover/test.jpg"),
        )
        assertNull(classifyCopyRestriction("正常正文", 200))
    }

    @Test
    fun `report never shortens existing later deadline and expires cleanly`() {
        var now = 1_000L
        val guard = CopyGuard(clock = { now })

        guard.report(CopyRestrictionKind.LONG)
        val longUntil = now + CopyGuard.LONG_DEFAULT_MS
        assertEquals(CopyRestriction(CopyRestrictionKind.LONG, longUntil), guard.current())

        now += 10_000L
        guard.report(CopyRestrictionKind.SHORT, waitSeconds = 60L)
        val afterShort = guard.current()!!
        assertEquals(longUntil, afterShort.until, "更短的限制不得覆盖已有更晚截止时间")
        assertEquals(CopyRestrictionKind.LONG, afterShort.kind)

        val ex = assertFailsWith<CopyRestrictedException> { guard.checkOrThrow() }
        assertTrue(ex.message!!.contains("分钟"))

        now = longUntil
        assertNull(guard.current())
        assertNull(guard.state.value)
        guard.checkOrThrow()
    }

    @Test
    fun `short restriction message reports remaining seconds and clear resets state`() {
        var now = 5_000L
        val guard = CopyGuard(clock = { now })
        guard.report(CopyRestrictionKind.SHORT, waitSeconds = 42L)
        now += 1_500L

        val ex = assertFailsWith<CopyRestrictedException> { guard.checkOrThrow() }
        assertTrue(ex.message!!.contains("41 秒"), "向上取整剩余秒数：${ex.message}")

        guard.clear()
        assertNull(guard.current())
        guard.checkOrThrow()
    }

    @Test
    fun `installStorage persists restores and clears restriction across restarts`() {
        var now = 10_000L
        var stored: String? = null
        val first = CopyGuard(clock = { now })
        first.installStorage(
            load = { stored },
            save = { stored = it },
        )
        first.report(CopyRestrictionKind.LONG)
        val expectedUntil = now + CopyGuard.LONG_DEFAULT_MS
        assertEquals("LONG|$expectedUntil", stored)

        val restored = CopyGuard(clock = { now + 5_000L })
        restored.installStorage(
            load = { stored },
            save = { stored = it },
        )
        assertEquals(CopyRestriction(CopyRestrictionKind.LONG, expectedUntil), restored.current())

        restored.clear()
        assertNull(stored)

        stored = "SHORT|${now + 1_000L}"
        val expired = CopyGuard(clock = { now + 2_000L })
        expired.installStorage(
            load = { stored },
            save = { stored = it },
        )
        assertNull(expired.current())
        assertNull(stored)
    }

    @Test
    fun `shouldAutoRefreshDetail respects cooldown only for copymanga with complete local chapters`() {
        val now = 10_000_000L
        val recent = now - 60_000L
        val stale = now - app.gamanga.desktop.ui.detail.COPYMANGA_DETAIL_AUTO_REFRESH_COOLDOWN_MS

        assertTrue(
            app.gamanga.desktop.ui.detail.shouldAutoRefreshDetail(
                app.gamanga.desktop.model.SourceType.KOMIIC,
                hasLocalCompleteChapters = true,
                lastRefreshedAt = recent,
                now = now,
            ),
        )
        assertTrue(
            app.gamanga.desktop.ui.detail.shouldAutoRefreshDetail(
                app.gamanga.desktop.model.SourceType.COPYMANGA,
                hasLocalCompleteChapters = false,
                lastRefreshedAt = recent,
                now = now,
            ),
        )
        assertTrue(
            app.gamanga.desktop.ui.detail.shouldAutoRefreshDetail(
                app.gamanga.desktop.model.SourceType.COPYMANGA,
                hasLocalCompleteChapters = true,
                lastRefreshedAt = null,
                now = now,
            ),
        )
        assertEquals(
            false,
            app.gamanga.desktop.ui.detail.shouldAutoRefreshDetail(
                app.gamanga.desktop.model.SourceType.COPYMANGA,
                hasLocalCompleteChapters = true,
                lastRefreshedAt = recent,
                now = now,
            ),
        )
        assertTrue(
            app.gamanga.desktop.ui.detail.shouldAutoRefreshDetail(
                app.gamanga.desktop.model.SourceType.COPYMANGA,
                hasLocalCompleteChapters = true,
                lastRefreshedAt = stale,
                now = now,
            ),
        )
        assertTrue(
            app.gamanga.desktop.ui.detail.shouldAutoRefreshDetail(
                app.gamanga.desktop.model.SourceType.COPYMANGA,
                hasLocalCompleteChapters = true,
                lastRefreshedAt = recent,
                now = now,
                hasFreshMeta = false,
            ),
        )
    }

    @Test
    fun `DetailMetaCache caches intro and status expires by ttl and merges safely`() {
        app.gamanga.desktop.ui.detail.DetailMetaCache.clear()
        val id = "copymanga:test-book"
        val full = SourceManga(
            sourceId = "test-book",
            title = "测试漫画",
            coverUrl = "https://img.example/cover.jpg",
            author = "作者甲",
            status = "连载中",
            year = 2025,
            description = "一段完整简介",
            tags = listOf("热血", "冒险"),
        )
        app.gamanga.desktop.ui.detail.DetailMetaCache.put(id, full, now = 1_000L)

        val cached = app.gamanga.desktop.ui.detail.DetailMetaCache.get(id, now = 2_000L, ttlMs = 60_000L)
        assertEquals(full, cached)

        val merged = app.gamanga.desktop.ui.detail.mergeCachedDetail(
            SourceManga(sourceId = "test-book", title = "测试漫画"),
            cached,
        )
        assertEquals("连载中", merged.status)
        assertEquals("一段完整简介", merged.description)
        assertEquals("作者甲", merged.author)
        assertEquals(listOf("热血", "冒险"), merged.tags)

        assertNull(app.gamanga.desktop.ui.detail.DetailMetaCache.get(id, now = 61_000L, ttlMs = 60_000L))
        app.gamanga.desktop.ui.detail.DetailMetaCache.clear()
    }
}
