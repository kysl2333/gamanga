package app.gamanga.desktop.core.stats

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReadingSessionTrackerTest {

    @Test
    fun idleTimeoutPausesAndResumesOnInteraction() {
        var now = 1_000L
        val flushed = mutableListOf<ReadingActivityDelta>()
        val tracker = ReadingSessionTracker(
            idleTimeoutMs = 60_000L,
            pageDwellMs = 2_000L,
            flushIntervalMs = 30_000L,
            maxSingleTickMs = 5_000L,
            clock = { now },
            dayProvider = { "2026-12-17" },
            onFlush = { flushed += it },
        )

        tracker.onChapterEntered("local:1", "ch1", pageIndex = 0, nowMs = now)
        repeat(70) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        assertTrue(tracker.isPaused(now))
        tracker.flush(nowMs = now)

        val totalSeconds = flushed.sumOf { it.seconds }
        assertEquals(60, totalSeconds)
        assertEquals(1, flushed.sumOf { it.pagesRead })

        // 用户恢复滚动交互后继续计时
        tracker.onUserInteraction(nowMs = now)
        assertFalse(tracker.isPaused(now))
        repeat(10) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        tracker.flush(nowMs = now)
        assertEquals(70, flushed.sumOf { it.seconds })
    }

    @Test
    fun windowBlurFlushesImmediatelyAndStopsCounting() {
        var now = 10_000L
        val flushed = mutableListOf<ReadingActivityDelta>()
        val tracker = ReadingSessionTracker(
            clock = { now },
            dayProvider = { "2026-12-17" },
            onFlush = { flushed += it },
        )

        tracker.onChapterEntered("komiic:42", "ch1", pageIndex = 0, nowMs = now)
        repeat(8) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        assertTrue(flushed.isEmpty())

        // 窗口失焦：立即刷盘，且失焦期间不计入时长
        tracker.onWindowFocusChanged(false, nowMs = now)
        assertEquals(1, flushed.size)
        assertEquals(8, flushed[0].seconds)
        assertEquals(1, flushed[0].pagesRead)

        repeat(20) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        tracker.flush(nowMs = now)
        assertEquals(8, flushed.sumOf { it.seconds })
    }

    @Test
    fun pageDwellDebounceAndDeduplication() {
        var now = 1_000L
        val flushed = mutableListOf<ReadingActivityDelta>()
        val tracker = ReadingSessionTracker(
            pageDwellMs = 2_000L,
            clock = { now },
            dayProvider = { "2026-12-17" },
            onFlush = { flushed += it },
        )

        tracker.onChapterEntered("local:2", "ch1", pageIndex = 0, nowMs = now)
        // 快速翻过第 0、1 页（各停留 1 秒 < 2 秒）→ 不计页数
        now += 1_000L
        tracker.onPageChanged(1, nowMs = now)
        now += 1_000L
        tracker.onPageChanged(2, nowMs = now)
        // 第 2 页停留 3 秒 → 计 1 页
        repeat(3) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        // 来回翻回第 2 页再停留 3 秒 → 不重复计数
        tracker.onPageChanged(1, nowMs = now)
        now += 500L
        tracker.onPageChanged(2, nowMs = now)
        repeat(3) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        tracker.flush(nowMs = now)
        assertEquals(1, flushed.sumOf { it.pagesRead })
    }

    @Test
    fun midnightCrossSplitsDayAndSleepJumpClamps() {
        var now = 100_000L
        var day = "2026-12-17"
        val flushed = mutableListOf<ReadingActivityDelta>()
        val tracker = ReadingSessionTracker(
            maxSingleTickMs = 5_000L,
            clock = { now },
            dayProvider = { day },
            onFlush = { flushed += it },
        )

        tracker.onChapterEntered("local:3", "ch1", pageIndex = 0, nowMs = now, day = day)
        repeat(10) {
            now += 1_000L
            tracker.tick(nowMs = now, day = day)
        }

        // 跨午夜切换日期，前 10 秒归属 12-17
        day = "2026-12-18"
        now += 1_000L
        tracker.tick(nowMs = now, day = day)

        // 模拟电脑休眠 8 小时后唤醒：单次 tick 被钳制到 5 秒
        now += 8L * 3600L * 1_000L
        tracker.tick(nowMs = now, day = day)
        tracker.flush(nowMs = now, day = day)

        val dec17 = flushed.filter { it.day == "2026-12-17" }.sumOf { it.seconds }
        val dec18 = flushed.filter { it.day == "2026-12-18" }.sumOf { it.seconds }
        assertEquals(10, dec17)
        assertEquals(6, dec18)
    }

    @Test
    fun chapterCompletionDeduplicatesPerSession() {
        var now = 5_000L
        val flushed = mutableListOf<ReadingActivityDelta>()
        val tracker = ReadingSessionTracker(
            clock = { now },
            dayProvider = { "2026-12-17" },
            onFlush = { flushed += it },
        )

        tracker.onChapterEntered("local:4", "ch9", pageIndex = 18, nowMs = now)
        tracker.onChapterCompletedNaturally("ch9", nowMs = now)
        tracker.onChapterCompletedNaturally("ch9", nowMs = now + 1_000L)
        assertEquals(1, flushed.sumOf { it.chaptersCompleted })
    }

    @Test
    fun `clock backward jump clamps lastInteractionMs without extending idle window`() {
        var now = 10_000_000L
        val flushed = mutableListOf<ReadingActivityDelta>()
        val tracker = ReadingSessionTracker(
            idleTimeoutMs = 60_000L,
            clock = { now },
            dayProvider = { "2026-12-17" },
            onFlush = { flushed += it },
        )

        tracker.onChapterEntered("local:5", "ch1", pageIndex = 0, nowMs = now)
        now += 2_000L
        tracker.tick(nowMs = now)
        now -= 3_600_000L
        tracker.tick(nowMs = now)
        repeat(70) {
            now += 1_000L
            tracker.tick(nowMs = now)
        }
        assertTrue(tracker.isPaused(nowMs = now))
        tracker.flush(nowMs = now)
        assertEquals(62, flushed.sumOf { it.seconds })
    }
}
