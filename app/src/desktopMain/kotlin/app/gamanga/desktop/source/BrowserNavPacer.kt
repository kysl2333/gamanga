package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** 隐藏浏览器页面导航节流配置。 */
data class BrowserNavPacerConfig(
    val minIntervalMs: Long = 1_600L,
    val jitterMaxMs: Long = 800L,
    val windowMs: Long = 60_000L,
    val maxPerWindow: Int = 17,
)

/**
 * 按源隔离的隐藏浏览器导航限速器。
 *
 * 串行约束每次页面导航的最小间隔、随机抖动以及滑动窗口内最大次数，
 * 避免短时间连续翻页或刷新触发站点频控。
 */
class BrowserNavPacer(
    val sourceId: SourceId,
    private val minIntervalMs: Long = 1_600L,
    private val jitterMaxMs: Long = 800L,
    private val windowMs: Long = 60_000L,
    private val maxPerWindow: Int = 17,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val jitter: (Long) -> Long = { max -> if (max <= 0L) 0L else Random.nextLong(0L, max + 1L) },
) {
    constructor(
        sourceId: SourceId,
        config: BrowserNavPacerConfig,
        clock: () -> Long = System::currentTimeMillis,
        sleep: suspend (Long) -> Unit = { delay(it) },
        jitter: (Long) -> Long = { max -> if (max <= 0L) 0L else Random.nextLong(0L, max + 1L) },
    ) : this(
        sourceId = sourceId,
        minIntervalMs = config.minIntervalMs,
        jitterMaxMs = config.jitterMaxMs,
        windowMs = config.windowMs,
        maxPerWindow = config.maxPerWindow,
        clock = clock,
        sleep = sleep,
        jitter = jitter,
    )

    private val mutex = Mutex()
    private val recentStarts = ArrayDeque<Long>()
    private var lastAcquiredAt: Long = Long.MIN_VALUE

    suspend fun acquire(): Long {
        val waited = mutex.withLock {
            currentCoroutineContext().ensureActive()
            val now = clock()
            pruneLocked(now)
            val intervalWait = if (lastAcquiredAt > Long.MIN_VALUE) {
                val extra = if (jitterMaxMs > 0L) jitter(jitterMaxMs).coerceAtLeast(0L) else 0L
                (lastAcquiredAt + minIntervalMs + extra) - now
            } else {
                0L
            }
            val windowWait = if (maxPerWindow > 0 && recentStarts.size >= maxPerWindow) {
                (recentStarts.first() + windowMs) - now
            } else {
                0L
            }
            val waitMs = maxOf(intervalWait, windowWait, 0L)
            if (waitMs > 0L) {
                sleep(waitMs)
            }
            currentCoroutineContext().ensureActive()
            val recordedAt = clock()
            pruneLocked(recordedAt)
            recentStarts.addLast(recordedAt)
            lastAcquiredAt = recordedAt
            waitMs
        }
        if (waited >= 1_000L) {
            AppLog.i("NavPacer", "source=${sourceId.raw} pacing wait=${waited}ms")
        }
        return waited
    }

    private fun pruneLocked(now: Long) {
        val cutoff = now - windowMs
        while (recentStarts.isNotEmpty() && recentStarts.first() <= cutoff) {
            recentStarts.removeFirst()
        }
    }
}

/** 全局按 [SourceId] 隔离的浏览器导航限速器注册表。 */
object BrowserNavPacerRegistry {
    private val pacers = ConcurrentHashMap<SourceId, BrowserNavPacer>()

    fun pacerFor(
        sourceId: SourceId,
        config: BrowserNavPacerConfig = BrowserNavPacerConfig(),
    ): BrowserNavPacer = pacers.computeIfAbsent(sourceId) { id ->
        BrowserNavPacer(id, config)
    }

    fun remove(sourceId: SourceId) {
        pacers.remove(sourceId)
    }

    fun clearAllForTest() {
        pacers.clear()
    }
}
