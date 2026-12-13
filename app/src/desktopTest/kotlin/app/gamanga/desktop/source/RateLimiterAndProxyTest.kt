package app.gamanga.desktop.source

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RateLimiterAndProxyTest {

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
            sleepMs = { recordedSleeps += it },
            jitterProvider = { minMs, _ -> minMs },
        )

        // 前 2 次突发消耗桶内既有令牌，只有固定 40ms jitter
        assertEquals(40L, bucket.acquire(applyJitter = true))
        assertEquals(40L, bucket.acquire(applyJitter = true))
        // 第 3 次桶空，需补足 1.0 令牌 = 500ms + 40ms jitter
        assertEquals(540L, bucket.acquire(applyJitter = true))
        // 紧接着第 4 次在同时刻排队预支，需补足第 2 枚令牌 = 1000ms + 40ms jitter
        assertEquals(1040L, bucket.acquire(applyJitter = true))

        // 经过 3000ms（足够回满到 capacity=2.0，不会无限累积超过上限）
        nowMs += 3_000L
        assertEquals(0L, bucket.acquire(applyJitter = false))
        assertEquals(0L, bucket.acquire(applyJitter = false))
        // 第 3 次再次欠费，验证回满上限确实被封顶在 2.0
        assertEquals(500L, bucket.acquire(applyJitter = false))

        val (total, throttled) = bucket.snapshot()
        assertEquals(7L, total)
        assertEquals(3L, throttled)
        assertEquals(listOf(40L, 40L, 540L, 1040L, 500L), recordedSleeps)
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
            SourceType.KOMIIC to SourceProxyConfig(SourceProxyMode.FOLLOW_GLOBAL),
            SourceType.GODA to SourceProxyConfig(SourceProxyMode.DIRECT),
            SourceType.MANGABZ to SourceProxyConfig(
                mode = SourceProxyMode.CUSTOM,
                host = "127.0.0.1",
                port = 10808,
                protocol = "SOCKS5",
            ),
            SourceType.COPYMANGA to SourceProxyConfig(
                mode = SourceProxyMode.CUSTOM,
                host = "",
                port = 0,
            ),
        )

        assertNull(resolveSourceProxy(SourceType.LOCAL, globalOn, overrides))
        assertEquals(
            ProxyEndpoint("127.0.0.1", 7890, "HTTP"),
            resolveSourceProxy(SourceType.KOMIIC, globalOn, overrides),
        )
        assertNull(resolveSourceProxy(SourceType.KOMIIC, globalOff, overrides))
        assertNull(resolveSourceProxy(SourceType.GODA, globalOn, overrides))

        // 独立代理无视全局开关关闭，直连自己的 SOCKS5 端点
        assertEquals(
            ProxyEndpoint("127.0.0.1", 10808, "SOCKS5"),
            resolveSourceProxy(SourceType.MANGABZ, globalOff, overrides),
        )
        // 无效自定义配置安全回退直连
        assertNull(resolveSourceProxy(SourceType.COPYMANGA, globalOn, overrides))
        // 未传递 override 且旧开关返回 false 时仍直连
        assertNull(resolveSourceProxy(SourceType.KOMIIC, globalOn, emptyMap()) { false })
    }

    @Test
    fun `inferSourceType identifies manga image requests without misclassifying external hosts`() {
        assertEquals(
            SourceType.KOMIIC,
            inferSourceType("https://cdn.example.test/p.jpg", mapOf("X-Image-Ticket" to "tk-1")),
        )
        assertEquals(
            SourceType.MANGABZ,
            inferSourceType("https://image.mangabz.com/2/1/2/a.jpg", mapOf("Referer" to "https://www.mangabz.com/m10/")),
        )
        assertEquals(
            SourceType.COPYMANGA,
            inferSourceType("https://cdn.example.test/c.webp", mapOf("Referer" to "https://www.mangacopy.com/")),
        )
        assertEquals(
            SourceType.GODA,
            inferSourceType("https://img.example.test/1.jpg", mapOf("Referer" to "https://m.g-mh.org/")),
        )
        assertNull(inferSourceType("https://lain.bgm.tv/pic/cover/c/abc.jpg"))
    }

    @Test
    fun `repository migrates legacy boolean proxy prefs and persists custom source proxy config`() {
        val driver = JdbcSqliteDriver("jdbc:sqlite::memory:")
        GamangaDatabase.Schema.create(driver)
        driver.execute(null, "PRAGMA foreign_keys = ON", 0)
        val db = GamangaDatabase(driver)
        val repo = LibraryRepository(db)

        // 旧格式写入：KOMIIC=0（直连），GODA=1（跟随全局）
        repo.setPref(LibraryRepository.proxySourcePrefKey(SourceType.KOMIIC), "0")
        repo.setPref(LibraryRepository.proxySourcePrefKey(SourceType.GODA), "1")
        val migrated = repo.loadSourceProxyOverrides()
        assertEquals(SourceProxyMode.DIRECT, migrated[SourceType.KOMIIC]?.mode)
        assertEquals(SourceProxyMode.FOLLOW_GLOBAL, migrated[SourceType.GODA]?.mode)
        assertFalse(migrated.containsKey(SourceType.LOCAL))
        assertTrue(repo.isRateLimitEnabled())

        repo.setRateLimitEnabled(false)
        assertFalse(repo.isRateLimitEnabled())

        repo.saveSourceProxyOverrides(
            mapOf(
                SourceType.MANGABZ to SourceProxyConfig(SourceProxyMode.CUSTOM, "127.0.0.1", 1081, "SOCKS5"),
                SourceType.KOMIIC to SourceProxyConfig(SourceProxyMode.DIRECT),
            )
        )
        val reloaded = repo.loadSourceProxyOverrides()
        assertEquals(
            SourceProxyConfig(SourceProxyMode.CUSTOM, "127.0.0.1", 1081, "SOCKS5"),
            reloaded[SourceType.MANGABZ],
        )
        assertEquals(SourceProxyMode.DIRECT, reloaded[SourceType.KOMIIC]?.mode)
    }

    @Test
    fun `image rate limit buckets are isolated from API buckets and faster while preserving jitter`() {
        RateLimiterRegistry.reset()
        val onlineSources = listOf(
            SourceType.COPYMANGA,
            SourceType.MANGABZ,
            SourceType.KOMIIC,
            SourceType.GODA,
        )
        for (source in onlineSources) {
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
