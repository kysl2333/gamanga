package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
 * 线程安全的非阻塞预定式令牌桶。
 *
 * 锁内只做令牌账本计算与预扣，绝不在持锁期间挂起或阻塞线程；
 * 多个协程并发进入时按预支差额自动顺延错峰，取消信号可立即唤醒中断。
 */
class SourceTokenBucket(
    val policy: TokenBucketPolicy,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
    private val jitterProvider: (Long, Long) -> Long = { minMs, maxMs ->
        if (maxMs <= minMs) minMs else Random.nextLong(minMs, maxMs + 1)
    },
) {
    private val lock = Any()
    private var tokens: Double = policy.capacity
    private var lastRefillMs: Long = clockMs()
    private var acquiredCount: Long = 0L
    private var throttledCount: Long = 0L

    /** 当前统计快照，仅用于观测或单测校验。 */
    fun snapshot(): Pair<Long, Long> = synchronized(lock) { acquiredCount to throttledCount }

    /** 按纯计算预订下一枚令牌并返还需等待的基准毫秒数（不计 Jitter）。 */
    internal fun reserveWaitMs(): Long = synchronized(lock) {
        val now = clockMs()
        val elapsedMs = (now - lastRefillMs).coerceAtLeast(0L)
        if (elapsedMs > 0L) {
            val added = elapsedMs * (policy.refillPerSec / 1000.0)
            tokens = min(policy.capacity, tokens + added)
            lastRefillMs = now
        }
        val waitMs = if (tokens >= 1.0) {
            tokens -= 1.0
            0L
        } else {
            val deficit = 1.0 - tokens
            tokens -= 1.0
            throttledCount++
            ceil((deficit / policy.refillPerSec) * 1000.0).toLong().coerceAtLeast(1L)
        }
        acquiredCount++
        waitMs
    }

    /** 取消等待时归还已预扣的令牌，避免批量取消预加载留下负令牌债务阻塞后续正常请求。 */
    private fun refundReservedToken() = synchronized(lock) {
        tokens = min(policy.capacity, tokens + 1.0)
    }

    /** 获取一个请求许可；开启抖动时会叠加随机延迟以打散规则性请求特征。[skipJitterOnBurst] 为 true 且桶内有余量令牌时免去首包抖动。 */
    suspend fun acquire(applyJitter: Boolean = true, skipJitterOnBurst: Boolean = false): Long {
        val baseWaitMs = reserveWaitMs()
        val jitterMs = if (applyJitter && policy.maxJitterMs > 0L && (!skipJitterOnBurst || baseWaitMs > 0L)) {
            jitterProvider(policy.minJitterMs, policy.maxJitterMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val totalWaitMs = baseWaitMs + jitterMs
        if (totalWaitMs > 0L) {
            // CONSTRAINT: 必须响应协程取消并归还预扣令牌，禁止吞掉 CancellationException 或遗留负令牌债务。
            try {
                sleepMs(totalWaitMs)
            } catch (e: CancellationException) {
                refundReservedToken()
                throw e
            }
        }
        return totalWaitMs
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
            capacity = 3.0,
            refillPerSec = 2.0,
            minJitterMs = 40L,
            maxJitterMs = 120L,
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
