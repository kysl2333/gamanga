package app.gamanga.desktop.core.stats

import java.time.Instant
import java.time.ZoneId

data class ReadingActivityDelta(
    val day: String,
    val mangaId: String,
    val seconds: Int,
    val pagesRead: Int,
    val chaptersCompleted: Int,
    val recordedAtMs: Long,
)

/**
 * 防挂机阅读会话追踪器（纯状态机，不依赖 Compose / AWT，便于单元测试）。
 *
 * 核心规则：
 * 1. 仅当窗口处于前台激活且未最小化、并且距离上次交互不超过 [idleTimeoutMs]（默认 60 秒）时累计阅读时长；
 * 2. 单次 tick 时间步长上限 [maxSingleTickMs]（默认 5 秒），防止系统休眠/合盖唤醒后时钟跳变产生虚高时长；
 * 3. 页码停留达到 [pageDwellMs]（默认 2 秒）才计 1 页有效翻页，同一会话内按 `(chapterId, pageIndex)` 去重；
 * 4. 章节自然完结按 `chapterId` 在会话内去重，排除手动批量标记已读；
 * 5. 跨午夜 `00:00` 自动把前一日未落盘增量结算到前一天再切换日期；
 * 6. 每 [flushIntervalMs]（默认 30 秒）批量刷盘，失焦/切章/退出阅读器时立即刷盘。
 */
class ReadingSessionTracker(
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val pageDwellMs: Long = DEFAULT_PAGE_DWELL_MS,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val maxSingleTickMs: Long = DEFAULT_MAX_SINGLE_TICK_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val dayProvider: (Long) -> String = { ms ->
        Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    },
    private val onFlush: (ReadingActivityDelta) -> Unit,
) {
    private var windowActive: Boolean = true
    private var activeMangaId: String? = null
    private var activeChapterId: String? = null
    private var currentDay: String? = null
    private var currentPageIndex: Int = -1
    private var pageEnteredAtMs: Long = 0L
    private var pageActiveAccumulatedMs: Long = 0L

    private var lastTickMs: Long = 0L
    private var lastInteractionMs: Long = 0L
    private var accumulatedActiveMs: Long = 0L
    private var pendingPages: Int = 0
    private var pendingChapters: Int = 0

    private val countedPages = HashSet<Pair<String, Int>>()
    private val completedChapters = HashSet<String>()

    @Synchronized
    fun onChapterEntered(
        mangaId: String,
        chapterId: String,
        pageIndex: Int,
        nowMs: Long = clock(),
        day: String = dayProvider(nowMs),
    ) {
        if (activeMangaId != null) {
            advanceAndSettle(nowMs, day)
            if (activeMangaId != mangaId || activeChapterId != chapterId) {
                flushLocked(nowMs)
            }
        }
        activeMangaId = mangaId
        activeChapterId = chapterId
        currentDay = day
        currentPageIndex = pageIndex
        pageEnteredAtMs = nowMs
        pageActiveAccumulatedMs = 0L
        lastTickMs = nowMs
        lastInteractionMs = nowMs
    }

    @Synchronized
    fun onPageChanged(
        pageIndex: Int,
        nowMs: Long = clock(),
        day: String = dayProvider(nowMs),
    ) {
        if (activeMangaId == null) return
        advanceAndSettle(nowMs, day)
        lastInteractionMs = nowMs
        if (pageIndex != currentPageIndex) {
            currentPageIndex = pageIndex
            pageEnteredAtMs = nowMs
            pageActiveAccumulatedMs = 0L
        }
    }

    @Synchronized
    fun onUserInteraction(
        nowMs: Long = clock(),
        day: String = dayProvider(nowMs),
    ) {
        if (activeMangaId == null) return
        advanceAndSettle(nowMs, day)
        lastInteractionMs = nowMs
    }

    @Synchronized
    fun onWindowFocusChanged(
        active: Boolean,
        nowMs: Long = clock(),
        day: String = dayProvider(nowMs),
    ) {
        if (activeMangaId != null) {
            advanceAndSettle(nowMs, day)
        }
        val wasActive = windowActive
        windowActive = active
        if (!active && wasActive) {
            flushLocked(nowMs)
        } else if (active && !wasActive) {
            lastTickMs = nowMs
            lastInteractionMs = nowMs
        }
    }

    @Synchronized
    fun onChapterCompletedNaturally(
        chapterId: String,
        nowMs: Long = clock(),
        day: String = dayProvider(nowMs),
    ) {
        if (activeMangaId == null) return
        advanceAndSettle(nowMs, day)
        if (completedChapters.add(chapterId)) {
            pendingChapters += 1
            flushLocked(nowMs)
        }
    }

    @Synchronized
    fun tick(
        nowMs: Long = clock(),
        day: String = dayProvider(nowMs),
    ) {
        if (activeMangaId == null) return
        advanceAndSettle(nowMs, day)
        if (accumulatedActiveMs >= flushIntervalMs) {
            flushLocked(nowMs)
        }
    }

    @Synchronized
    fun flush(nowMs: Long = clock(), day: String = dayProvider(nowMs)) {
        if (activeMangaId == null) return
        advanceAndSettle(nowMs, day)
        flushLocked(nowMs)
    }

    @Synchronized
    fun isPaused(nowMs: Long = clock()): Boolean {
        if (!windowActive || activeMangaId == null) return true
        return (nowMs - lastInteractionMs) > idleTimeoutMs
    }

    private fun advanceAndSettle(nowMs: Long, day: String) {
        if (lastTickMs <= 0L) {
            lastTickMs = nowMs
            if (currentDay == null) currentDay = day
            return
        }
        if (nowMs < lastTickMs) {
            // CONSTRAINT: 系统时钟回拨时同步回退 lastInteractionMs 并刷新 currentDay，防止挂机空闲窗口被人为拉长或错日归属。
            lastInteractionMs = minOf(lastInteractionMs, nowMs)
            lastTickMs = nowMs
            currentDay = day
            return
        }
        val prevDay = currentDay ?: day
        if (day != prevDay) {
            // CONSTRAINT: 跨午夜切换日期前用前一天的最后心跳时间戳结算增量，并清零亚秒余数，避免次日时间戳污染或跨日串账。
            flushLocked(lastTickMs)
            accumulatedActiveMs = 0L
            currentDay = day
        }
        val rawDt = (nowMs - lastTickMs).coerceAtLeast(0L)
        val dt = rawDt.coerceAtMost(maxSingleTickMs)
        val wasIdleBeforeTick = (lastTickMs - lastInteractionMs) >= idleTimeoutMs
        val effectiveActiveDt = if (windowActive && !wasIdleBeforeTick) {
            val remainingBeforeIdle = (idleTimeoutMs - (lastTickMs - lastInteractionMs)).coerceAtLeast(0L)
            dt.coerceAtMost(remainingBeforeIdle)
        } else {
            0L
        }
        if (effectiveActiveDt > 0L) {
            accumulatedActiveMs += effectiveActiveDt
            pageActiveAccumulatedMs += effectiveActiveDt
            checkPageDwellLocked()
        }
        lastTickMs = nowMs
    }

    private fun checkPageDwellLocked() {
        val chId = activeChapterId ?: return
        if (currentPageIndex < 0) return
        if (pageActiveAccumulatedMs >= pageDwellMs) {
            if (countedPages.add(chId to currentPageIndex)) {
                pendingPages += 1
            }
        }
    }

    private fun flushLocked(nowMs: Long) {
        val mangaId = activeMangaId ?: return
        val day = currentDay ?: dayProvider(nowMs)
        val wholeSeconds = (accumulatedActiveMs / 1_000L).toInt()
        if (wholeSeconds <= 0 && pendingPages <= 0 && pendingChapters <= 0) return
        val pages = pendingPages
        val chapters = pendingChapters
        // CONSTRAINT: 先完成落盘回调再扣减待提交计数，避免持久化异常导致本段阅读时长与进度永久丢失。
        onFlush(
            ReadingActivityDelta(
                day = day,
                mangaId = mangaId,
                seconds = wholeSeconds,
                pagesRead = pages,
                chaptersCompleted = chapters,
                recordedAtMs = nowMs,
            )
        )
        accumulatedActiveMs = (accumulatedActiveMs - wholeSeconds * 1_000L).coerceAtLeast(0L)
        pendingPages = 0
        pendingChapters = 0
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 60_000L
        const val DEFAULT_PAGE_DWELL_MS = 2_000L
        const val DEFAULT_FLUSH_INTERVAL_MS = 30_000L
        const val DEFAULT_MAX_SINGLE_TICK_MS = 5_000L
    }
}
