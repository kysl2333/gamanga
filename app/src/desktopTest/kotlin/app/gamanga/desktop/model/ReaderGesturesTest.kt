package app.gamanga.desktop.model

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 阅读器手势与布局纯函数回归测试。 */
class ReaderGesturesTest {

    @Test
    fun `normal page fits viewport height`() {
        assertEquals(600f, fitHeightColumnWidth(1280f, 800f, 0.75f))
    }

    @Test
    fun `wide image clamps to viewport width`() {
        assertEquals(1280f, fitHeightColumnWidth(1280f, 800f, 2.0f))
    }

    @Test
    fun `long strip floors at 40 percent width`() {
        assertEquals(512f, fitHeightColumnWidth(1280f, 800f, 0.125f))
    }

    @Test
    fun `ctrl wheel zooms`() {
        assertEquals(0.1f, wheelZoomStep(scrollY = -1f, scrollX = 0f, ctrl = true, step = 0.1f))
        assertEquals(-0.1f, wheelZoomStep(scrollY = 1f, scrollX = 0f, ctrl = true, step = 0.1f))
    }

    @Test
    fun `side wheel zooms`() {
        assertEquals(0.1f, wheelZoomStep(scrollY = 0f, scrollX = 1f, ctrl = false, step = 0.1f))
        assertEquals(-0.1f, wheelZoomStep(scrollY = 0f, scrollX = -1f, ctrl = false, step = 0.1f))
        assertEquals(0.1f, wheelZoomStep(scrollY = 1f, scrollX = 0f, ctrl = false, shift = true, step = 0.1f))
        assertEquals(-0.1f, wheelZoomStep(scrollY = -1f, scrollX = 0f, ctrl = false, shift = true, step = 0.1f))
    }

    @Test
    fun `wheel page turn is guarded briefly after zoom`() {
        assertFalse(isWheelPageTurnGuardedAfterZoom(lastZoomAtMs = 0L, nowMs = 100L))
        assertTrue(isWheelPageTurnGuardedAfterZoom(lastZoomAtMs = 1_000L, nowMs = 1_150L))
        assertFalse(isWheelPageTurnGuardedAfterZoom(lastZoomAtMs = 1_000L, nowMs = 1_280L))
    }

    @Test
    fun `plain vertical wheel never zooms`() {
        assertNull(wheelZoomStep(scrollY = 1f, scrollX = 0f, ctrl = false, step = 0.1f))
        assertNull(wheelZoomStep(scrollY = -1f, scrollX = 0f, ctrl = false, step = 0.1f))
    }

    @Test
    fun `wheel direction is independent of reading direction`() {
        assertEquals(true, wheelPageForward(1f))
        assertEquals(false, wheelPageForward(-1f))
        assertNull(wheelPageForward(0f))
    }

    @Test
    fun `accumulatePageWheel turns immediately on notched wheel and accumulates touchpad fractions`() {
        assertEquals(1 to 0f, accumulatePageWheel(0f, 1f))
        assertEquals(-1 to 0f, accumulatePageWheel(0.4f, -3f))

        val (step1, rem1) = accumulatePageWheel(0f, 0.35f)
        assertEquals(0, step1)
        assertEquals(0.35f, rem1, 1e-5f)

        val (step2, rem2) = accumulatePageWheel(rem1, 0.5f)
        assertEquals(1, step2)
        assertEquals(0.05f, rem2, 1e-5f)

        val (revStep, revRem) = accumulatePageWheel(0.6f, -0.3f)
        assertEquals(0, revStep)
        assertEquals(-0.3f, revRem, 1e-5f)
    }

    @Test
    fun `stepSmoothWheel converges faster on large bursts than gentle ticks`() {
        val gentleFraction = stepSmoothWheel(300f, 0.016f) / 300f
        val burstFraction = stepSmoothWheel(2400f, 0.016f) / 2400f
        assertTrue(burstFraction > gentleFraction, "连续猛滚单帧追赶比例应明显高于单格轻滚")
    }

    @Test
    fun `scroll past bottom jumps next chapter`() {
        assertEquals(ChapterEdge.NEXT, chapterEdge(requested = 300f, consumed = 12f))
    }

    @Test
    fun `scroll past top jumps prev chapter`() {
        assertEquals(ChapterEdge.PREV, chapterEdge(requested = -300f, consumed = -8f))
    }

    @Test
    fun `scroll that lands inside does not jump`() {
        assertEquals(ChapterEdge.NONE, chapterEdge(requested = 300f, consumed = 300f))
        assertEquals(ChapterEdge.NONE, chapterEdge(requested = -300f, consumed = -299.5f))
        assertEquals(ChapterEdge.NONE, chapterEdge(requested = 0f, consumed = 0f))
    }

    @Test
    fun `verticalScrollEdge requires real scroll boundary`() {
        assertEquals(
            ChapterEdge.NONE,
            verticalScrollEdge(requested = 120f, consumed = 20f, canScrollBackward = true, canScrollForward = true),
            "仍可向下滚时不误判到达下边界"
        )
        assertEquals(
            ChapterEdge.NEXT,
            verticalScrollEdge(requested = 120f, consumed = 20f, canScrollBackward = true, canScrollForward = false),
        )
        assertEquals(
            ChapterEdge.PREV,
            verticalScrollEdge(requested = -120f, consumed = -10f, canScrollBackward = false, canScrollForward = true),
        )
    }

    @Test
    fun `page mode flips chapters only at real edges`() {
        assertEquals(ChapterEdge.NEXT, pageChapterEdge(currentIndex = 9, lastIndex = 9, forward = true))
        assertEquals(ChapterEdge.PREV, pageChapterEdge(currentIndex = 0, lastIndex = 9, forward = false))
        assertEquals(ChapterEdge.NONE, pageChapterEdge(currentIndex = 5, lastIndex = 9, forward = true))
        assertEquals(ChapterEdge.NONE, pageChapterEdge(currentIndex = 5, lastIndex = 9, forward = false))
        assertEquals(ChapterEdge.NONE, pageChapterEdge(currentIndex = 0, lastIndex = -1, forward = true))
    }

    @Test
    fun `single page wheel steps one page at a time`() {
        var page = 0
        repeat(3) { page = wheelPageTurnTarget(page, pageCount = 10, spread = 1, forward = true) }
        assertEquals(3, page)
        repeat(2) { page = wheelPageTurnTarget(page, pageCount = 10, spread = 1, forward = false) }
        assertEquals(1, page)
    }

    @Test
    fun `double page wheel steps one spread at a time`() {
        var page = 0
        repeat(2) { page = wheelPageTurnTarget(page, pageCount = 20, spread = 2, forward = true) }
        assertEquals(4, page)
        page = wheelPageTurnTarget(page, pageCount = 20, spread = 2, forward = false)
        assertEquals(2, page)
    }

    @Test
    fun `wheel forward clamps to last legal start`() {
        assertEquals(18, wheelPageTurnTarget(current = 16, pageCount = 20, spread = 2, forward = true))
        assertEquals(18, wheelPageTurnTarget(current = 16, pageCount = 19, spread = 2, forward = true))
        assertEquals(18, wheelPageTurnTarget(current = 18, pageCount = 20, spread = 2, forward = true))
    }

    @Test
    fun `wheel backward clamps to first page`() {
        assertEquals(0, wheelPageTurnTarget(current = 0, pageCount = 20, spread = 2, forward = false))
        assertEquals(0, wheelPageTurnTarget(current = 1, pageCount = 20, spread = 1, forward = false))
    }

    @Test
    fun `wheel turn target stays put with no pages`() {
        assertEquals(0, wheelPageTurnTarget(current = 0, pageCount = 0, spread = 2, forward = true))
        assertEquals(0, wheelPageTurnTarget(current = 0, pageCount = 0, spread = 2, forward = false))
    }

    @Test
    fun `pan limit is half of the overflow`() {
        assertEquals(600f, panLimit(zoom = 2f, contentSize = 1000f, viewportSize = 800f))
    }

    @Test
    fun `pan limit vanishes when nothing overflows`() {
        assertEquals(0f, panLimit(zoom = 1f, contentSize = 800f, viewportSize = 800f))
        assertEquals(0f, panLimit(zoom = 0.5f, contentSize = 1000f, viewportSize = 800f))
        assertEquals(0f, panLimit(zoom = 2f, contentSize = 300f, viewportSize = 800f))
    }

    @Test
    fun `pan is clamped into the limit`() {
        assertEquals(600f, clampPan(999f, zoom = 2f, contentSize = 1000f, viewportSize = 800f))
        assertEquals(-600f, clampPan(-999f, zoom = 2f, contentSize = 1000f, viewportSize = 800f))
        assertEquals(120f, clampPan(120f, zoom = 2f, contentSize = 1000f, viewportSize = 800f))
        assertEquals(0f, clampPan(500f, zoom = 1f, contentSize = 700f, viewportSize = 800f))
    }

    @Test
    fun `single notch at edge only charges the jump`() {
        val accum = edgeOverscroll(previous = 0f, requested = 300f, edge = ChapterEdge.NEXT)
        assertEquals(300f, accum)
        assertTrue(accum < EDGE_JUMP_ACCUM_PX)
    }

    @Test
    fun `sustained scroll at edge arms the jump`() {
        val accum = edgeOverscroll(previous = 300f, requested = 300f, edge = ChapterEdge.NEXT)
        assertTrue(accum >= EDGE_JUMP_ACCUM_PX)
    }

    @Test
    fun `edge overscroll resets when leaving or reversing edge`() {
        assertEquals(0f, edgeOverscroll(previous = 500f, requested = 100f, edge = ChapterEdge.NONE))
        assertEquals(-300f, edgeOverscroll(previous = 0f, requested = -300f, edge = ChapterEdge.PREV))
        assertEquals(300f, edgeOverscroll(previous = -300f, requested = 300f, edge = ChapterEdge.NEXT))
        assertEquals(-300f, edgeOverscroll(previous = 300f, requested = -300f, edge = ChapterEdge.PREV))
    }

    @Test
    fun `resolveFlingVelocity clamps extremes and blocks opposite rebound`() {
        assertEquals(-FLING_MAX_VELOCITY, resolveFlingVelocity(rawVelocity = -18000f, lastDragDeltaY = -12f))
        assertEquals(0f, resolveFlingVelocity(rawVelocity = 250f, lastDragDeltaY = 5f), "低于阈值不启动惯性")
        assertEquals(0f, resolveFlingVelocity(rawVelocity = 1500f, lastDragDeltaY = -8f), "与末帧反向禁止惯性")
        assertEquals(-1200f, resolveFlingVelocity(rawVelocity = -1200f, lastDragDeltaY = -6f))
    }

    @Test
    fun `stepFlingFrame preserves sign and is frame-rate independent`() {
        // 手指上滑 velocity < 0 -> scrollPx > 0（向下滚看后页）
        val s = stepFlingFrame(velocity = -1600f, dtSeconds = 1f / 60f)
        assertTrue(s.scrollPx > 0f, "惯性必须与拖拽同向")
        assertTrue(abs(s.nextVelocity) < 1600f, "速度必须单调衰减")

        fun simulate(fps: Int): Float {
            var v = -2400f
            var total = 0f
            val dt = 1f / fps
            repeat(fps) {
                val step = stepFlingFrame(v, dt)
                total += step.scrollPx
                v = step.nextVelocity
            }
            return total
        }
        val d60 = simulate(60)
        val d240 = simulate(240)
        assertTrue(abs(d60 - d240) < 0.5f, "60Hz($d60) 与 240Hz($d240) 滑行总距离应一致")

        // 满速甩手应在 FLING_MAX_MS 内自然衰减到 FLING_STOP_VELOCITY 以下，不再空中急刹
        var v = FLING_MAX_VELOCITY
        var elapsedMs = 0f
        val dt = 1f / 60f
        while (abs(v) > FLING_STOP_VELOCITY && elapsedMs <= FLING_MAX_MS) {
            v = stepFlingFrame(v, dt).nextVelocity
            elapsedMs += dt * 1000f
        }
        assertTrue(abs(v) <= FLING_STOP_VELOCITY, "满速惯性应在 FLING_MAX_MS 内自然减速停稳，elapsedMs=$elapsedMs v=$v")
    }

    @Test
    fun `stepSmoothWheel converges cleanly to exact target`() {
        var remaining = WHEEL_SCROLL_PX_PER_LINE
        var moved = 0f
        var frames = 0
        while (remaining != 0f && frames < 80) {
            val step = stepSmoothWheel(remaining, 1f / 60f)
            moved += step
            remaining -= step
            frames++
        }
        assertEquals(0f, remaining)
        assertEquals(WHEEL_SCROLL_PX_PER_LINE, moved, 0.01f)
        assertTrue(frames in 10..45, "平滑滚轮应在合理帧数内收尾：frames=$frames")
    }

    @Test
    fun `stepSmoothWheelSpring eases gently with zero overshoot and speeds up on bursts`() {
        var pending = WHEEL_SCROLL_PX_PER_LINE
        var vel = 0f
        var moved = 0f
        var firstStep = 0f
        var frames = 0
        while (pending != 0f && frames < 120) {
            val s = stepSmoothWheelSpring(pending, vel, 1f / 60f)
            if (frames == 0) firstStep = s.scrollPx
            assertTrue(s.scrollPx >= 0f, "不应出现反向过冲")
            moved += s.scrollPx
            pending = s.remainingPendingPx
            vel = s.nextVelocityPxPerSec
            frames++
        }
        assertEquals(0f, pending)
        assertEquals(WHEEL_SCROLL_PX_PER_LINE, moved, 0.01f)
        assertTrue(firstStep / WHEEL_SCROLL_PX_PER_LINE < 0.16f, "单格起手首帧应柔和不突跳：${firstStep / WHEEL_SCROLL_PX_PER_LINE}")
        assertTrue(frames in 10..45, "单格临界阻尼滑行帧数应舒适：frames=$frames")

        val gentleFirst = stepSmoothWheelSpring(240f, 0f, 1f / 60f).scrollPx / 240f
        val burstFirst = stepSmoothWheelSpring(1800f, 0f, 1f / 60f).scrollPx / 1800f
        assertTrue(burstFirst > gentleFirst, "连续猛滚收敛比例应高于单格轻滚")
    }

    @Test
    fun `center tap band covers the middle 30 percent`() {
        assertTrue(inCenterTapBand(500f, 1000f))
        assertTrue(inCenterTapBand(400f, 1000f))
        assertTrue(inCenterTapBand(600f, 1000f))
        assertTrue(inCenterTapBand(649f, 1000f))
        assertTrue(inCenterTapBand(350f, 1000f))
    }

    @Test
    fun `taps outside center band turn pages instead`() {
        assertTrue(!inCenterTapBand(200f, 1000f))
        assertTrue(!inCenterTapBand(799f, 1000f))
        assertTrue(!inCenterTapBand(651f, 1000f))
        assertTrue(!inCenterTapBand(0f, 0f))
    }
}

class PrefetchWindowTest {

    @Test
    fun `empty chapter yields empty window instead of throwing`() {
        assertEquals(IntRange.EMPTY, prefetchWindow(0, 0))
        assertEquals(IntRange.EMPTY, prefetchWindow(5, 0))
        assertEquals(IntRange.EMPTY, prefetchWindow(0, -3))
    }

    @Test
    fun `window starts at current page and covers ahead pages`() {
        assertEquals(0 until 8, prefetchWindow(0, 16))
        assertEquals(10 until 16, prefetchWindow(10, 16))
        assertEquals(15 until 16, prefetchWindow(15, 16))
    }

    @Test
    fun `start is clamped into range`() {
        assertEquals(0 until 8, prefetchWindow(-5, 16))
        assertEquals(15 until 16, prefetchWindow(999, 16))
        assertEquals(0 until 3, prefetchWindow(0, 3, ahead = 8))
    }

    @Test
    fun `zero ahead means no prefetch`() {
        assertEquals(IntRange.EMPTY, prefetchWindow(3, 16, ahead = 0))
    }
}

class PrefetchWindowAfterTest {

    @Test
    fun `window never contains the current page`() {
        for (current in 0 until 20) {
            val w = prefetchWindowAfter(current, 20)
            assertTrue(current !in w)
        }
    }

    @Test
    fun `last page has nothing to prefetch`() {
        assertEquals(IntRange.EMPTY, prefetchWindowAfter(19, 20))
        assertEquals(IntRange.EMPTY, prefetchWindowAfter(0, 0))
    }

    @Test
    fun `window starts right after current page`() {
        assertEquals(1 until 9, prefetchWindowAfter(0, 20))
        assertEquals(11 until 19, prefetchWindowAfter(10, 20))
    }
}

class AutoScrollDtSmoothingTest {

    @Test
    fun `smoothAutoScrollDt stabilizes jitter and catches up frame drops without polluting avg`() {
        val (firstEff, firstAvg) = app.gamanga.desktop.ui.reader.smoothAutoScrollDt(1.0 / 144.0, 0.0)
        assertEquals(1.0 / 144.0, firstEff, 1e-6)
        assertEquals(1.0 / 144.0, firstAvg, 1e-6)

        val (jitterEff, jitterAvg) = app.gamanga.desktop.ui.reader.smoothAutoScrollDt(1.0 / 120.0, firstAvg)
        assertTrue(jitterEff > firstAvg && jitterEff < 1.0 / 120.0)
        assertTrue(jitterAvg > firstAvg && jitterAvg < 1.0 / 120.0)

        val (dropEff, dropAvg) = app.gamanga.desktop.ui.reader.smoothAutoScrollDt(0.025, jitterAvg)
        assertEquals(0.025, dropEff, 1e-6)
        assertEquals(jitterAvg, dropAvg, 1e-9)
    }

    @Test
    fun `shouldKeepEndPanelVisible dismisses end panel when leaving last page`() {
        assertFalse(shouldKeepEndPanelVisible(showEndPanel = false, currentPage = 9, pageCount = 10))
        assertTrue(shouldKeepEndPanelVisible(showEndPanel = true, currentPage = 9, pageCount = 10))
        assertFalse(shouldKeepEndPanelVisible(showEndPanel = true, currentPage = 8, pageCount = 10))
        assertFalse(shouldKeepEndPanelVisible(showEndPanel = true, currentPage = 0, pageCount = 10))
    }

    @Test
    fun `shouldDebouncePrefetch fires immediately on steady reading and debounces fast jumps`() {
        assertFalse(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = -1, nextStart = 0, elapsedMs = 0L))
        assertFalse(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 6, elapsedMs = 400L))
        assertTrue(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 12, elapsedMs = 400L))
        assertTrue(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 6, elapsedMs = 50L))
        assertFalse(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 6, elapsedMs = 10L, isLocal = true))
        assertFalse(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 8, elapsedMs = 60L, isLocal = true))
        assertTrue(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 7, elapsedMs = 10L, isLocal = true))
        assertTrue(app.gamanga.desktop.ui.reader.shouldDebouncePrefetch(previousStart = 5, nextStart = 15, elapsedMs = 10L, isLocal = true))
    }

    @Test
    fun `isPageWheelTurnDebounced blocks same-direction bursts and passes opposite immediately`() {
        assertEquals(18L, PAGE_WHEEL_MIN_INTERVAL_MS)
        assertFalse(isPageWheelTurnDebounced(lastStepAtMs = 0L, lastForward = true, nowMs = 50L, forward = true))
        assertTrue(isPageWheelTurnDebounced(lastStepAtMs = 1000L, lastForward = true, nowMs = 1010L, forward = true))
        assertTrue(isPageWheelTurnDebounced(lastStepAtMs = 1000L, lastForward = true, nowMs = 1017L, forward = true))
        assertFalse(isPageWheelTurnDebounced(lastStepAtMs = 1000L, lastForward = true, nowMs = 1018L, forward = true))
        assertFalse(isPageWheelTurnDebounced(lastStepAtMs = 1000L, lastForward = true, nowMs = 1005L, forward = false))
        assertTrue(
            isPageWheelTurnDebounced(
                lastStepAtMs = 1000L,
                lastForward = true,
                nowMs = 1110L,
                forward = true,
                minIntervalMs = GUIDED_WHEEL_MIN_INTERVAL_MS,
            ),
        )
        assertFalse(
            isPageWheelTurnDebounced(
                lastStepAtMs = 1000L,
                lastForward = true,
                nowMs = 1120L,
                forward = true,
                minIntervalMs = GUIDED_WHEEL_MIN_INTERVAL_MS,
            ),
        )
    }
}
