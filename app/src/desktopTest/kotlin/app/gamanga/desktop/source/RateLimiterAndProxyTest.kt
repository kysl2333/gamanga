package app.gamanga.desktop.source

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RateLimiterAndProxyTest {

    private val srcAlpha = SourceId.plugin("alpha")
    private val srcBeta = SourceId.plugin("beta")
    private val srcGamma = SourceId.plugin("gamma")
    private val srcDelta = SourceId.plugin("delta")

    @After
    fun tearDown() {
        SourceRegistry.clearDynamicForTest()
        RateLimiterRegistry.reset()
        SourceGuardRegistry.clearAllForTest()
    }

    private fun registerPlugin(id: SourceId, caps: SourceCapabilities = SourceCapabilities.DEFAULT_ONLINE) {
        SourceRegistry.registerDynamic(
            object : SourceAdapter {
                override val id = id
                override val capabilities = caps
                override val displayName = id.raw
                override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
                override suspend fun pages(chapterId: String) = emptyList<PageImage>()
            }
        )
    }

    @Test
    fun `token bucket allows initial burst without wait and throttles subsequent requests accurately`() = runBlocking {
        var nowMs = 10_000L
        val recordedSleeps = mutableListOf<Long>()
        val bucket = SourceTokenBucket(
            policy = TokenBucketPolicy(
                capacity = 2.0,
                refillPerSec = 2.0, // 每 500ms 补 1 枚
                minJitterMs = 40L,
                maxJitterMs = 40L,
            ),
            clockMs = { nowMs },
            sleepMs = { ms ->
                recordedSleeps += ms
                nowMs += ms
            },
            jitterProvider = { minMs, _ -> minMs },
        )

        // 前 2 次突发消耗桶内既有令牌，只有固定 40ms jitter
        assertEquals(40L, bucket.acquire(applyJitter = true))
        assertEquals(40L, bucket.acquire(applyJitter = true))
        // 经过 80ms jitter 期间补充了 0.16 枚令牌，第 3 次需补足剩余 0.84 枚 = 420ms + 40ms jitter
        assertEquals(460L, bucket.acquire(applyJitter = true))
        // 第 4 次前已过 40ms jitter（补 0.08 枚），需补足 0.92 枚 = 460ms + 40ms jitter
        assertEquals(500L, bucket.acquire(applyJitter = true))

        // 经过 3000ms（足够回满到 capacity=2.0，不会无限累积超过上限）
        nowMs += 3_000L
        assertEquals(0L, bucket.acquire(applyJitter = false))
        assertEquals(0L, bucket.acquire(applyJitter = false))
        // 第 3 次再次欠费，验证回满上限确实被封顶在 2.0
        assertEquals(500L, bucket.acquire(applyJitter = false))

        val (total, throttled) = bucket.snapshot()
        assertEquals(7L, total)
        assertEquals(3L, throttled)
        assertEquals(listOf(40L, 40L, 420L, 40L, 460L, 40L, 500L), recordedSleeps)
    }

    @Test
    fun `token bucket cancels head middle and tail waiters without creating gaps or collisions`() = runBlocking {
        var nowMs = 0L
        val firstSleepEntered = CompletableDeferred<Unit>()
        val firstSleepGate = CompletableDeferred<Unit>()
        val bucket = SourceTokenBucket(
            policy = TokenBucketPolicy(capacity = 1.0, refillPerSec = 1.0, minJitterMs = 0L, maxJitterMs = 0L),
            clockMs = { nowMs },
            sleepMs = { ms ->
                if (!firstSleepEntered.isCompleted) {
                    firstSleepEntered.complete(Unit)
                    firstSleepGate.await()
                } else {
                    nowMs += ms
                }
            },
        )
        // 先耗尽初始突发令牌
        assertEquals(0L, bucket.acquire(applyJitter = false))

        // 按序排入 4 个等待者：head(w1), middle(w2), survivor(w3), tail(w4)
        val w1 = async(Dispatchers.Default) { bucket.acquire(applyJitter = false) }
        firstSleepEntered.await()
        val w2 = async(Dispatchers.Default) { bucket.acquire(applyJitter = false) }
        while (bucket.snapshot().first < 3L) delay(1L)
        val w3 = async(Dispatchers.Default) { bucket.acquire(applyJitter = false) }
        while (bucket.snapshot().first < 4L) delay(1L)
        val w4 = async(Dispatchers.Default) { bucket.acquire(applyJitter = false) }
        while (bucket.snapshot().first < 5L) delay(1L)

        // 先取消中间(w2)与尾部(w4)，推进 200ms 后取消队首(w1)
        w2.cancel()
        w4.cancel()
        nowMs = 200L
        w1.cancel()

        // 队首取消后，幸存者 w3 应立即补位并在剩余 800ms（时刻 1000ms）拿到令牌，不留空洞
        val w3Wait = w3.await()
        assertEquals(1000L, nowMs)
        assertEquals(1000L, w3Wait)
        // 验证 skipJitterOnBurst 在有突发余量时免抖动
        val burstBucket = SourceTokenBucket(
            policy = TokenBucketPolicy(capacity = 1.0, refillPerSec = 1.0, minJitterMs = 50L, maxJitterMs = 50L),
            clockMs = { nowMs },
            sleepMs = { nowMs += it },
            jitterProvider = { minMs, _ -> minMs },
        )
        assertEquals(0L, burstBucket.acquire(applyJitter = true, skipJitterOnBurst = true))
    }

    @Test
    fun `probe navigation gate skips permit on same-page reuse and re-admits on fallback navigation`() = runBlocking {
        val target = "https://www.example.test/comic/demo/chapter/1"
        val admits = AtomicInteger(0)

        // 同页复用命中：不触发准入、不消耗令牌
        val navigatedReuse = runProbeNavigationGate(
            hasReusedHost = true,
            reusePage = true,
            currentUrl = "https://example.test/comic/demo/chapter/1/",
            targetUrl = target,
            beforeNavigate = { admits.incrementAndGet() },
        )
        assertFalse(navigatedReuse)
        assertEquals(0, admits.get())

        // 并发交错切到了其他章节页 -> 回落重新导航并触发准入
        val navigatedMismatch = runProbeNavigationGate(
            hasReusedHost = true,
            reusePage = true,
            currentUrl = "https://www.example.test/comic/other/chapter/2",
            targetUrl = target,
            beforeNavigate = { admits.incrementAndGet() },
        )
        assertTrue(navigatedMismatch)
        assertEquals(1, admits.get())

        // 复用会话过期丢失 -> 新建导航并触发准入，熔断生效时阻止导航零发送
        val now = 1_000L
        val guard = SourceGuard(srcDelta, clock = { now })
        guard.report(SourceRestrictionKind.SHORT, waitSeconds = 60L)
        assertFailsWith<SourceRestrictedException> {
            runProbeNavigationGate(
                hasReusedHost = false,
                reusePage = true,
                currentUrl = null,
                targetUrl = target,
                beforeNavigate = {
                    guard.checkOrThrow()
                    admits.incrementAndGet()
                },
            )
        }
        assertEquals(1, admits.get())
    }

    @Test
    fun `source guard tripped during token wait blocks outbound send with zero extra sends`() = runBlocking {
        var now = 10_000L
        val guard = SourceGuard(srcDelta, clock = { now })
        val sends = AtomicInteger(0)
        val waitingStarted = CompletableDeferred<Unit>()
        val releaseWait = CompletableDeferred<Unit>()
        val bucket = SourceTokenBucket(
            policy = TokenBucketPolicy(capacity = 1.0, refillPerSec = 1.0),
            clockMs = { now },
            sleepMs = { ms ->
                waitingStarted.complete(Unit)
                releaseWait.await()
                now += ms
            },
        )
        assertEquals(0L, bucket.acquire(applyJitter = false))

        val pendingJob = async(Dispatchers.Default) {
            runCatching {
                guard.checkOrThrow()
                bucket.acquire(applyJitter = false)
                guard.checkOrThrow()
                sends.incrementAndGet()
            }
        }
        waitingStarted.await()
        // 等令牌期间另一路收到限流触发熔断
        guard.report(SourceRestrictionKind.SHORT, waitSeconds = 30L)
        releaseWait.complete(Unit)

        val err = pendingJob.await().exceptionOrNull()
        assertTrue(err is SourceRestrictedException, "expected SourceRestrictedException, got $err")
        assertEquals(0, sends.get(), "熔断触发后排队请求不得发出任何新增请求")
    }

    @Test
    fun `token bucket propagates CancellationException during backoff wait`(): Unit = runBlocking {
        val bucket = SourceTokenBucket(
            policy = TokenBucketPolicy(capacity = 1.0, refillPerSec = 1.0),
            clockMs = { 1000L },
            sleepMs = { throw CancellationException("cancelled by caller") },
        )
        // 先耗尽唯一的初始令牌
        assertEquals(0L, bucket.acquire(applyJitter = false))
        assertFailsWith<CancellationException> {
            bucket.acquire(applyJitter = false)
        }
    }

    @Test
    fun `resolveSourceProxy honors follow global direct and per-source custom overrides`() {
        val globalOn = Http.ProxyConfig(enabled = true, host = "127.0.0.1", port = 7890, protocol = "HTTP")
        val globalOff = Http.ProxyConfig(enabled = false, host = "127.0.0.1", port = 7890, protocol = "HTTP")

        val overrides = mapOf(
            srcAlpha to SourceProxyConfig(SourceProxyMode.FOLLOW_GLOBAL),
            srcBeta to SourceProxyConfig(SourceProxyMode.DIRECT),
            srcGamma to SourceProxyConfig(
                mode = SourceProxyMode.CUSTOM,
                host = "127.0.0.1",
                port = 10808,
                protocol = "SOCKS5",
            ),
            srcDelta to SourceProxyConfig(
                mode = SourceProxyMode.CUSTOM,
                host = "",
                port = 0,
            ),
        )

        assertNull(resolveSourceProxy(SourceId.LOCAL, globalOn, overrides))
        assertEquals(
            ProxyEndpoint("127.0.0.1", 7890, "HTTP"),
            resolveSourceProxy(srcAlpha, globalOn, overrides),
        )
        assertNull(resolveSourceProxy(srcAlpha, globalOff, overrides))
        assertNull(resolveSourceProxy(srcBeta, globalOn, overrides))

        // 独立代理无视全局开关关闭，直连自己的 SOCKS5 端点
        assertEquals(
            ProxyEndpoint("127.0.0.1", 10808, "SOCKS5"),
            resolveSourceProxy(srcGamma, globalOff, overrides),
        )
        // 无效自定义配置安全回退直连
        assertNull(resolveSourceProxy(srcDelta, globalOn, overrides))
        // 未传递 override 且旧开关返回 false 时仍直连
        assertNull(resolveSourceProxy(srcAlpha, globalOn, emptyMap()) { false })
    }

    @Test
    fun `inferSourceId identifies manga image requests without misclassifying external hosts`() {
        registerPlugin(srcAlpha, SourceCapabilities(imageTicketHeader = "X-Demo-Ticket"))
        registerPlugin(srcBeta, SourceCapabilities(matchDomainHints = setOf("beta.example.test")))
        registerPlugin(srcGamma, SourceCapabilities(matchDomainHints = setOf("gamma.example.test")))
        registerPlugin(srcDelta, SourceCapabilities(matchDomainHints = setOf("delta.example.test")))

        assertEquals(
            srcAlpha,
            inferSourceId("https://cdn.example.test/p.jpg", mapOf("X-Demo-Ticket" to "tk-1")),
        )
        assertEquals(
            srcBeta,
            inferSourceId("https://img.beta.example.test/2/1/2/a.jpg", mapOf("Referer" to "https://www.beta.example.test/m10/")),
        )
        assertEquals(
            srcGamma,
            inferSourceId("https://cdn.example.test/c.webp", mapOf("Referer" to "https://www.gamma.example.test/")),
        )
        assertEquals(
            srcDelta,
            inferSourceId("https://img.example.test/1.jpg", mapOf("Referer" to "https://m.delta.example.test/")),
        )
        assertNull(inferSourceId("https://lain.bgm.tv/pic/cover/c/abc.jpg"))
    }

    @Test
    fun `repository migrates legacy boolean proxy prefs and persists custom source proxy config`() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)

        // 旧格式写入：alpha=0（直连），beta=1（跟随全局）
        repo.setPref(LibraryRepository.proxySourcePrefKey(srcAlpha), "0")
        repo.setPref(LibraryRepository.proxySourcePrefKey(srcBeta), "1")
        val migrated = repo.loadSourceProxyOverrides()
        assertEquals(SourceProxyMode.DIRECT, migrated[srcAlpha]?.mode)
        assertEquals(SourceProxyMode.FOLLOW_GLOBAL, migrated[srcBeta]?.mode)
        assertFalse(migrated.containsKey(SourceId.LOCAL))
        assertTrue(repo.isRateLimitEnabled())

        repo.setRateLimitEnabled(false)
        assertFalse(repo.isRateLimitEnabled())

        repo.saveSourceProxyOverrides(
            mapOf(
                srcGamma to SourceProxyConfig(SourceProxyMode.CUSTOM, "127.0.0.1", 1081, "SOCKS5"),
                srcAlpha to SourceProxyConfig(SourceProxyMode.DIRECT),
            )
        )
        val reloaded = repo.loadSourceProxyOverrides()
        assertEquals(
            SourceProxyConfig(SourceProxyMode.CUSTOM, "127.0.0.1", 1081, "SOCKS5"),
            reloaded[srcGamma],
        )
        assertEquals(SourceProxyMode.DIRECT, reloaded[srcAlpha]?.mode)
    }

    @Test
    fun `image rate limit buckets are isolated from API buckets and faster while preserving jitter`() {
        RateLimiterRegistry.reset()
        registerPlugin(
            srcAlpha,
            SourceCapabilities(
                rateLimit = SourceRateLimitSpec(
                    api = TokenBucketPolicy(capacity = 2.0, refillPerSec = 1.0, minJitterMs = 20L, maxJitterMs = 60L),
                    image = TokenBucketPolicy(capacity = 5.0, refillPerSec = 3.0, minJitterMs = 15L, maxJitterMs = 50L),
                ),
            ),
        )
        registerPlugin(srcDelta, SourceCapabilities.DEFAULT_ONLINE.withStrictGuard())

        val pluginSources = listOf(srcAlpha, srcDelta)
        for (source in pluginSources) {
            val apiPolicy = RateLimiterRegistry.policyFor(source)!!
            val imgPolicy = RateLimiterRegistry.imagePolicyFor(source)!!
            assertTrue(imgPolicy.refillPerSec > apiPolicy.refillPerSec, "$source 图片桶速率应高于 API 桶")
            assertTrue(imgPolicy.minJitterMs > 0L && imgPolicy.maxJitterMs > imgPolicy.minJitterMs, "$source 图片桶需保留随机抖动")
            assertTrue(
                RateLimiterRegistry.bucketFor(source) !== RateLimiterRegistry.imageBucketFor(source),
                "$source 图片桶与 API 桶必须独立",
            )
        }
    }

    @Test
    fun `resolvePrefetchCounts narrows window for quota-limited sources without shrinking self-hosted`() {
        assertEquals(
            Triple(5, 2, 3),
            app.gamanga.desktop.ui.reader.resolvePrefetchCounts(
                mode = app.gamanga.desktop.model.ReaderMode.VERTICAL,
                pageCount = 50,
                isLocal = false,
                isSelfHosted = false,
                isQuotaLimited = true,
            ),
        )
        assertEquals(
            Triple(6, 2, 3),
            app.gamanga.desktop.ui.reader.resolvePrefetchCounts(
                mode = app.gamanga.desktop.model.ReaderMode.DOUBLE,
                pageCount = 50,
                isLocal = false,
                isSelfHosted = false,
                isQuotaLimited = true,
            ),
        )
        assertEquals(
            Triple(20, 4, 5),
            app.gamanga.desktop.ui.reader.resolvePrefetchCounts(
                mode = app.gamanga.desktop.model.ReaderMode.VERTICAL,
                pageCount = 80,
                isLocal = false,
                isSelfHosted = true,
                isQuotaLimited = false,
            ),
        )
    }
}
