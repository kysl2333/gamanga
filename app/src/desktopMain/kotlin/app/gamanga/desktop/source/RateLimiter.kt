package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil
import kotlin.math.min
import kotlin.random.Random

/** 标记当前协程属于多源交互式搜索：首包有余量令牌时免去无意义的固定 Jitter 等待，直接并发发出。 */
internal object SearchRequestTag : CoroutineContext.Key<SearchRequestTag>, CoroutineContext.Element {
    override val key: CoroutineContext.Key<*> get() = this
}

/**
 * 单个源站的令牌桶限速策略。
 *
 * @property capacity 突发令牌上限（允许的连续瞬间请求数）。
 * @property refillPerSec 每秒稳定补充的令牌数。
 * @property minJitterMs 附加随机抖动下界（毫秒）。
 * @property maxJitterMs 附加随机抖动上界（毫秒）。
 */
data class TokenBucketPolicy(
    val capacity: Double,
    val refillPerSec: Double,
    val minJitterMs: Long = 0L,
    val maxJitterMs: Long = 0L,
) {
    init {
        require(capacity >= 1.0) { "capacity must be >= 1.0" }
        require(refillPerSec > 0.0) { "refillPerSec must be > 0.0" }
        require(minJitterMs >= 0L && maxJitterMs >= minJitterMs) { "invalid jitter range" }
    }
}

/**
 * 线程安全的单调时钟 + 可取消队列式令牌桶。
 *
 * 锁内只做状态与队列维护，绝不在持锁期间挂起或阻塞线程；
 * 等待者按 FIFO 排队并在真正发放许可时扣减令牌，取消等待者立即移出队列并唤醒后继，
 * 避免提前预扣负债务导致的空闲空洞或重启碰撞。
 */
class SourceTokenBucket(
    val policy: TokenBucketPolicy,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
    private val jitterProvider: (Long, Long) -> Long = { minMs, maxMs ->
        if (maxMs <= minMs) minMs else Random.nextLong(minMs, maxMs + 1)
    },
) {
    private class Waiter {
        val turn = CompletableDeferred<Unit>()
    }

    private val lock = Any()
    private val waiters = ArrayDeque<Waiter>()
    private var tokens: Double = policy.capacity
    private var lastRefillMs: Long = clockMs()
    private var acquiredCount: Long = 0L
    private var throttledCount: Long = 0L

    /** 当前统计快照，仅用于观测或单测校验。 */
    fun snapshot(): Pair<Long, Long> = synchronized(lock) { acquiredCount to throttledCount }

    private fun refillLocked(now: Long) {
        val elapsedMs = (now - lastRefillMs).coerceAtLeast(0L)
        if (elapsedMs > 0L) {
            val added = elapsedMs * (policy.refillPerSec / 1000.0)
            tokens = min(policy.capacity, tokens + added)
            lastRefillMs = now
        }
    }

    /** 估算并尝试立即消费一枚可用令牌（无可用令牌时仅返回估算等待时长，不透支负债务）。 */
    internal fun reserveWaitMs(): Long = synchronized(lock) {
        refillLocked(clockMs())
        if (tokens >= 1.0 && waiters.isEmpty()) {
            tokens -= 1.0
            acquiredCount++
            0L
        } else {
            val deficit = (1.0 - tokens).coerceAtLeast(0.0)
            val queued = waiters.size.toDouble()
            ceil(((deficit + queued) / policy.refillPerSec) * 1000.0).toLong().coerceAtLeast(1L)
        }
    }

    private fun removeWaiterAndWakeNextLocked(waiter: Waiter) {
        val wasHead = waiters.firstOrNull() === waiter
        waiters.remove(waiter)
        if (wasHead) {
            waiters.firstOrNull()?.turn?.complete(Unit)
        }
    }

    /** 获取一个请求许可；开启抖动时会叠加随机延迟以打散规则性请求特征。[skipJitterOnBurst] 为 true 且桶内有余量令牌时免去首包抖动。 */
    suspend fun acquire(applyJitter: Boolean = true, skipJitterOnBurst: Boolean = false): Long {
        currentCoroutineContext().ensureActive()
        val enteredAt = clockMs()
        val waiter = Waiter()
        var countedThrottled = false
        synchronized(lock) {
            acquiredCount++
            waiters.addLast(waiter)
            if (waiters.firstOrNull() === waiter) {
                waiter.turn.complete(Unit)
            }
        }

        var waitedTokenMs = 0L
        var granted = false
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val isHead = synchronized(lock) { waiters.firstOrNull() === waiter }
                if (!isHead) {
                    if (!countedThrottled) {
                        synchronized(lock) {
                            if (!countedThrottled) {
                                throttledCount++
                                countedThrottled = true
                            }
                        }
                    }
                    waiter.turn.await()
                    continue
                }

                val waitNeededMs = synchronized(lock) {
                    if (waiters.firstOrNull() !== waiter) return@synchronized -1L
                    refillLocked(clockMs())
                    if (tokens >= 1.0) {
                        // CONSTRAINT: 仅在真正发放许可时扣减令牌，避免提前预约造成取消后空洞或并发挤兑。
                        tokens -= 1.0
                        waiters.removeFirst()
                        waiters.firstOrNull()?.turn?.complete(Unit)
                        granted = true
                        0L
                    } else {
                        if (!countedThrottled) {
                            throttledCount++
                            countedThrottled = true
                        }
                        val deficit = 1.0 - tokens
                        ceil((deficit / policy.refillPerSec) * 1000.0).toLong().coerceAtLeast(1L)
                    }
                }

                if (waitNeededMs == 0L) break
                if (waitNeededMs < 0L) continue

                val beforeSleep = clockMs()
                sleepMs(waitNeededMs)
                waitedTokenMs += waitNeededMs
                val afterSleep = clockMs()
                if (afterSleep <= beforeSleep) {
                    synchronized(lock) {
                        val added = waitNeededMs * (policy.refillPerSec / 1000.0)
                        tokens = min(policy.capacity, tokens + added)
                    }
                }
            }
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (!granted) {
                    removeWaiterAndWakeNextLocked(waiter)
                }
            }
            throw e
        }

        val waitedBeforeJitter = maxOf(waitedTokenMs, (clockMs() - enteredAt).coerceAtLeast(0L))
        val jitterMs = if (applyJitter && policy.maxJitterMs > 0L && (!skipJitterOnBurst || waitedBeforeJitter > 0L)) {
            jitterProvider(policy.minJitterMs, policy.maxJitterMs).coerceAtLeast(0L)
        } else {
            0L
        }
        if (jitterMs > 0L) {
            try {
                sleepMs(jitterMs)
            } catch (e: CancellationException) {
                synchronized(lock) {
                    tokens = min(policy.capacity, tokens + 1.0)
                    waiters.firstOrNull()?.turn?.complete(Unit)
                }
                throw e
            }
        }
        return waitedBeforeJitter + jitterMs
    }
}

/**
 * 全局分源限速注册表。
 *
 * 为各个敏感在线源维护独立令牌桶，保护站方免受突发并发与固定频率请求风控。
 */
object RateLimiterRegistry {

    @Volatile
    var enabled: Boolean = true

    val DEFAULT_POLICIES: Map<SourceType, TokenBucketPolicy> = mapOf(
        SourceType.COPYMANGA to TokenBucketPolicy(
            capacity = 2.0,
            refillPerSec = 0.8,
            minJitterMs = 120L,
            maxJitterMs = 360L,
        ),
        SourceType.MANGABZ to TokenBucketPolicy(
            capacity = 3.0,
            refillPerSec = 1.5,
            minJitterMs = 80L,
            maxJitterMs = 220L,
        ),
        SourceType.KOMIIC to TokenBucketPolicy(
            capacity = 4.0,
            refillPerSec = 2.0,
            minJitterMs = 50L,
            maxJitterMs = 150L,
        ),
        SourceType.GODA to TokenBucketPolicy(
            capacity = 4.0,
            refillPerSec = 2.5,
            minJitterMs = 40L,
            maxJitterMs = 120L,
        ),
    )

    /** 封面缩略图独立令牌桶策略：静态 CDN 封面不与站方 API 争抢令牌，提速同时保持克制。 */
    val COVER_POLICIES: Map<SourceType, TokenBucketPolicy> = mapOf(
        SourceType.COPYMANGA to TokenBucketPolicy(
            capacity = 4.0,
            refillPerSec = 3.0,
            minJitterMs = 20L,
            maxJitterMs = 60L,
        ),
        SourceType.MANGABZ to TokenBucketPolicy(
            capacity = 6.0,
            refillPerSec = 5.0,
            minJitterMs = 10L,
            maxJitterMs = 40L,
        ),
        SourceType.KOMIIC to TokenBucketPolicy(
            capacity = 6.0,
            refillPerSec = 5.0,
            minJitterMs = 10L,
            maxJitterMs = 40L,
        ),
        SourceType.GODA to TokenBucketPolicy(
            capacity = 6.0,
            refillPerSec = 6.0,
            minJitterMs = 10L,
            maxJitterMs = 40L,
        ),
    )

    /** 漫画正文图片独立令牌桶策略：与站方 API 令牌桶分离，提速出图同时保留随机抖动与突发封顶防风控。 */
    val IMAGE_POLICIES: Map<SourceType, TokenBucketPolicy> = mapOf(
        SourceType.COPYMANGA to TokenBucketPolicy(
            capacity = 5.0,
            refillPerSec = 3.3,
            minJitterMs = 15L,
            maxJitterMs = 60L,
        ),
        SourceType.MANGABZ to TokenBucketPolicy(
            capacity = 5.0,
            refillPerSec = 4.0,
            minJitterMs = 15L,
            maxJitterMs = 50L,
        ),
        SourceType.KOMIIC to TokenBucketPolicy(
            capacity = 4.0,
            refillPerSec = 3.5,
            minJitterMs = 20L,
            maxJitterMs = 60L,
        ),
        SourceType.GODA to TokenBucketPolicy(
            capacity = 6.0,
            refillPerSec = 5.0,
            minJitterMs = 10L,
            maxJitterMs = 40L,
        ),
    )

    private val buckets = ConcurrentHashMap<SourceType, SourceTokenBucket>()
    private val coverBuckets = ConcurrentHashMap<SourceType, SourceTokenBucket>()
    private val imageBuckets = ConcurrentHashMap<SourceType, SourceTokenBucket>()

    fun policyFor(type: SourceType): TokenBucketPolicy? = DEFAULT_POLICIES[type]

    fun imagePolicyFor(type: SourceType): TokenBucketPolicy? = IMAGE_POLICIES[type]

    fun bucketFor(type: SourceType): SourceTokenBucket? {
        val policy = DEFAULT_POLICIES[type] ?: return null
        return buckets.computeIfAbsent(type) { SourceTokenBucket(policy) }
    }

    fun coverBucketFor(type: SourceType): SourceTokenBucket? {
        val policy = COVER_POLICIES[type] ?: return null
        return coverBuckets.computeIfAbsent(type) { SourceTokenBucket(policy) }
    }

    fun imageBucketFor(type: SourceType): SourceTokenBucket? {
        val policy = IMAGE_POLICIES[type] ?: return null
        return imageBuckets.computeIfAbsent(type) { SourceTokenBucket(policy) }
    }

    suspend fun acquire(type: SourceType?, applyJitter: Boolean = true) {
        if (!enabled || type == null || type == SourceType.LOCAL) return
        val bucket = bucketFor(type) ?: return
        val isInteractiveSearch = currentCoroutineContext()[SearchRequestTag] != null
        val waitedMs = bucket.acquire(
            applyJitter = applyJitter,
            skipJitterOnBurst = isInteractiveSearch,
        )
        if (waitedMs >= 600L) {
            AppLog.i("RateLimit", "source=${type.name} smoothedWait=${waitedMs}ms")
        }
    }

    suspend fun acquireCover(type: SourceType?, applyJitter: Boolean = true) {
        if (!enabled || type == null || type == SourceType.LOCAL) return
        val bucket = coverBucketFor(type) ?: return
        bucket.acquire(applyJitter = applyJitter)
    }

    suspend fun acquireImage(type: SourceType?, applyJitter: Boolean = true) {
        if (!enabled || type == null || type == SourceType.LOCAL) return
        val bucket = imageBucketFor(type) ?: return
        bucket.acquire(applyJitter = applyJitter)
    }

    fun reset() {
        buckets.clear()
        coverBuckets.clear()
        imageBuckets.clear()
    }
}
