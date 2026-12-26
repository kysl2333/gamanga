package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.CachedPages
import app.gamanga.desktop.source.PageCache
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PageDiskCacheTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setup() {
        tempDir = Files.createTempDirectory("gamanga-page-cache-test")
        PageDiskCache.dirOverride = tempDir
        PageDiskCache.setMaxMb(PageDiskCache.DEFAULT_MAX_MB)
    }

    @AfterTest
    fun teardown() {
        PageDiskCache.deleteFileForTest = null
        PageDiskCache.dirOverride = null
        PageDiskCache.setMaxMb(PageDiskCache.DEFAULT_MAX_MB)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `selectEvictions keeps entries within limit and evicts oldest first`() {
        val entries = listOf(
            DiskCacheEntry("a.img", 40, 100),
            DiskCacheEntry("b.img", 40, 200),
            DiskCacheEntry("c.img", 40, 300),
        )
        assertEquals(emptyList(), selectEvictions(entries, maxBytes = 120))
        // total=120 > max=100 -> target=90, deleting a(40) leaves 80 <= 90
        assertEquals(listOf("a.img"), selectEvictions(entries, maxBytes = 100, targetBytes = 90))
        // max=0 -> evict all
        assertEquals(listOf("a.img", "b.img", "c.img"), selectEvictions(entries, maxBytes = 0))
    }

    @Test
    fun `put and get roundtrip without leaving part files`() {
        val url = "https://example.com/page/001.jpg"
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        PageDiskCache.put(url, payload)

        assertContentEquals(payload, PageDiskCache.get(url))
        val (count, bytes) = PageDiskCache.usage()
        assertEquals(1, count)
        assertEquals(5L, bytes)
        assertTrue(Files.list(tempDir).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } })
    }

    @Test
    fun `evicts oldest entries when exceeding maxBytes`() {
        PageDiskCache.setMaxBytes(100L)
        val u1 = "https://example.com/1.jpg"
        val u2 = "https://example.com/2.jpg"
        val u3 = "https://example.com/3.jpg"

        PageDiskCache.put(u1, ByteArray(45) { 1 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u1)), FileTime.fromMillis(1000))
        PageDiskCache.put(u2, ByteArray(45) { 2 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u2)), FileTime.fromMillis(2000))
        PageDiskCache.put(u3, ByteArray(45) { 3 })

        assertNull(PageDiskCache.get(u1))
        assertContentEquals(ByteArray(45) { 3 }, PageDiskCache.get(u3))
        val (_, totalBytes) = PageDiskCache.usage()
        assertTrue(totalBytes <= 100L)
    }

    @Test
    fun `zero byte file self heals and clearAll respects ownership marker`() {
        val url = "https://example.com/corrupt.jpg"
        PageDiskCache.put(url, byteArrayOf(9, 9))
        val file = tempDir.resolve(PageDiskCache.keyFileName(url))
        Files.write(file, ByteArray(0))
        assertNull(PageDiskCache.get(url))

        PageDiskCache.put(url, byteArrayOf(7, 8, 9))
        val (cleared, freed) = PageDiskCache.clearAll()
        assertEquals(1, cleared)
        assertEquals(3L, freed)
        assertEquals(0 to 0L, PageDiskCache.usage())

        // 缺少归属标记时拒绝清理非受控目录
        val unmarked = Files.createTempDirectory("gamanga-unmarked-cache")
        try {
            val foreign = unmarked.resolve("keep.img")
            Files.writeString(foreign, "important")
            PageDiskCache.dirOverride = unmarked
            val (blockedCount, blockedBytes) = PageDiskCache.clearAll()
            assertEquals(0, blockedCount)
            assertEquals(0L, blockedBytes)
            assertTrue(Files.exists(foreign))
        } finally {
            PageDiskCache.dirOverride = tempDir
            unmarked.toFile().deleteRecursively()
        }
    }

    @Test
    fun `deriveMediaCacheIdentity isolates headers and generation without leaking secrets`() {
        val url = "https://cdn.example.com/book/page1.jpg"
        val secretA = "Bearer super-secret-token-alpha"
        val secretB = "Bearer super-secret-token-beta"
        val idA = PageDiskCache.deriveMediaCacheIdentity(url, mapOf("Authorization" to secretA), generation = 1L)
        val idB = PageDiskCache.deriveMediaCacheIdentity(url, mapOf("Authorization" to secretB), generation = 1L)
        val idGen2 = PageDiskCache.deriveMediaCacheIdentity(url, mapOf("Referer" to "https://site-a.example"), generation = 2L)
        val idGen1 = PageDiskCache.deriveMediaCacheIdentity(url, mapOf("Referer" to "https://site-a.example"), generation = 1L)

        assertNotEquals(idA.scopeDigest, idB.scopeDigest)
        assertNotEquals(idGen1.scopeDigest, idGen2.scopeDigest)
        assertNotEquals(idGen1.diskKey, idGen2.diskKey)
        assertTrue(idA.hasAuthContext)
        assertFalse(idA.diskCacheable)
        assertFalse(idA.scopeDigest.contains("super-secret"))
        assertFalse(idA.diskKey.contains("super-secret"))
        assertFalse(idGen1.hasAuthContext)
        assertTrue(idGen1.diskCacheable)
    }

    @Test
    fun `authenticated requests skip disk cache and generation change isolates disk entries`() {
        val url = "https://private.example.com/page/01.jpg"
        val authHeaders = mapOf("Authorization" to "Bearer secret-user-1")
        PageDiskCache.put(url, headers = authHeaders, bytes = byteArrayOf(1, 2, 3), generation = 1L)
        assertNull(PageDiskCache.get(url, headers = authHeaders, generation = 1L))
        assertEquals(0 to 0L, PageDiskCache.usage())

        val pubUrl = "https://public.example.com/page/01.jpg"
        val refA = mapOf("Referer" to "https://a.example/")
        val refB = mapOf("Referer" to "https://b.example/")
        PageDiskCache.put(pubUrl, headers = refA, bytes = byteArrayOf(10, 11), generation = 1L)
        PageDiskCache.put(pubUrl, headers = refB, bytes = byteArrayOf(20, 21), generation = 1L)
        PageDiskCache.put(pubUrl, headers = refA, bytes = byteArrayOf(30, 31), generation = 2L)

        assertContentEquals(byteArrayOf(10, 11), PageDiskCache.get(pubUrl, headers = refA, generation = 1L))
        assertContentEquals(byteArrayOf(20, 21), PageDiskCache.get(pubUrl, headers = refB, generation = 1L))
        assertContentEquals(byteArrayOf(30, 31), PageDiskCache.get(pubUrl, headers = refA, generation = 2L))
    }

    @Test
    fun `page cache write token blocks stale backfill and enforces ticket ttl and scope isolation`() = runBlocking {
        val prevClock = PageCache.clockMillis
        var nowMs = 1_000_000L
        PageCache.clockMillis = { nowMs }
        PageCache.clear()
        try {
            val pagesA = listOf(PageImage("https://cdn.example/a1.jpg", ticket = "ticket-a"))
            val pagesB = listOf(PageImage("https://cdn.example/b1.jpg", ticket = "ticket-b"))

            // 1. Different generation and scopeKey stay isolated on identical (SourceId, chapterId)
            PageCache.put(SourceId.KOMGA, "ch-1", pagesA, generation = 1L, scopeKey = "scope-a")
            PageCache.put(SourceId.KOMGA, "ch-1", pagesB, generation = 1L, scopeKey = "scope-b")
            assertEquals(pagesA, PageCache.get(SourceId.KOMGA, "ch-1", generation = 1L, scopeKey = "scope-a"))
            assertEquals(pagesB, PageCache.get(SourceId.KOMGA, "ch-1", generation = 1L, scopeKey = "scope-b"))
            assertNull(PageCache.get(SourceId.KOMGA, "ch-1", generation = 2L, scopeKey = "scope-a"))

            // 2. Ticketed pages expire automatically after DEFAULT_TICKET_TTL_MS
            nowMs += PageCache.DEFAULT_TICKET_TTL_MS - 1L
            assertEquals(pagesA, PageCache.get(SourceId.KOMGA, "ch-1", generation = 1L, scopeKey = "scope-a"))
            nowMs += 1L
            assertNull(PageCache.get(SourceId.KOMGA, "ch-1", generation = 1L, scopeKey = "scope-a"))

            // 3. In-flight late completion after invalidate() or clear() cannot backfill stale pages
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val demoSource = SourceId.plugin("demo")
            val delegate = object : SourceAdapter {
                override val id = demoSource
                override val displayName = "Test"
                override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
                override suspend fun pages(chapterId: String): List<PageImage> {
                    val call = calls.incrementAndGet()
                    if (call == 1) {
                        entered.complete(Unit)
                        release.await()
                        return listOf(PageImage("https://cdn.example/stale.jpg", ticket = "old-ticket"))
                    }
                    return listOf(PageImage("https://cdn.example/fresh.jpg", ticket = "new-ticket"))
                }
            }
            val cached = CachedPages(delegate, generation = 5L, scopeKeyProvider = { "acc-1" })
            val slowJob = async(Dispatchers.IO) { cached.pages("ch-race") }
            entered.await()
            PageCache.invalidate(demoSource, "ch-race")
            release.complete(Unit)
            assertEquals("https://cdn.example/stale.jpg", slowJob.await().single().url)
            assertNull(PageCache.get(demoSource, "ch-race", generation = 5L, scopeKey = "acc-1"))

            // Next call fetches fresh data and populates cache
            assertEquals("https://cdn.example/fresh.jpg", cached.pages("ch-race").single().url)
            assertEquals(2, calls.get())
            assertEquals("https://cdn.example/fresh.jpg", cached.pages("ch-race").single().url)
            assertEquals(2, calls.get())

            // 4. Sources.rebuild() bumps generation and clears PageCache
            val genBefore = Sources.currentGeneration()
            Sources.rebuild()
            assertTrue(Sources.currentGeneration() > genBefore)
            assertNull(PageCache.get(demoSource, "ch-race", generation = 5L, scopeKey = "acc-1"))
        } finally {
            PageCache.clockMillis = prevClock
            PageCache.clear()
        }
    }

    @Test
    fun `page cache clear blocks backfill concurrent single flight invalidation fetches fresh and rejects non positive ttl`() = runBlocking {
        val prevClock = PageCache.clockMillis
        var nowMs = 2_000_000L
        PageCache.clockMillis = { nowMs }
        PageCache.clear()
        try {
            // 1. Non-positive TTL is rejected by putIfFresh
            val demoSource = SourceId.plugin("demo")
            val token0 = PageCache.captureToken(demoSource, "ch-ttl")
            val samplePages = listOf(PageImage("https://cdn.example/ttl.jpg"))
            assertFalse(PageCache.putIfFresh(demoSource, "ch-ttl", samplePages, token0, generation = 1L, ttlMs = 0L))
            assertFalse(PageCache.putIfFresh(demoSource, "ch-ttl", samplePages, token0, generation = 1L, ttlMs = -500L))
            assertNull(PageCache.get(demoSource, "ch-ttl", generation = 1L))

            // 2. clear() blocks in-flight backfill captured before clear()
            val tokenBeforeClear = PageCache.captureToken(SourceId.KOMGA, "ch-clear")
            PageCache.clear()
            assertFalse(PageCache.putIfFresh(SourceId.KOMGA, "ch-clear", samplePages, tokenBeforeClear, generation = 1L))
            assertNull(PageCache.get(SourceId.KOMGA, "ch-clear", generation = 1L))

            // 3. Two concurrent coroutines on CachedPages single-flight gate during invalidate():
            // second coroutine must NOT receive stale cached pages and must fetch fresh pages.
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val delegate = object : SourceAdapter {
                override val id = demoSource
                override val displayName = "Test"
                override suspend fun search(keyword: String, page: Int, pageSize: Int) = emptyList<SourceManga>()
                override suspend fun detail(mangaId: String): SourceManga? = null
                override suspend fun chapters(mangaId: String) = emptyList<SourceChapter>()
                override suspend fun pages(chapterId: String): List<PageImage> {
                    val call = calls.incrementAndGet()
                    if (call == 1) {
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                        return listOf(PageImage("https://cdn.example/old.jpg", ticket = "t-old"))
                    }
                    return listOf(PageImage("https://cdn.example/new.jpg", ticket = "t-new"))
                }
            }
            val cached = CachedPages(delegate, generation = 9L, scopeKeyProvider = { "acc-concurrent" })
            val first = async(Dispatchers.IO) { cached.pages("ch-concurrent") }
            firstEntered.await()
            val second = async(Dispatchers.IO) { cached.pages("ch-concurrent") }
            kotlinx.coroutines.delay(50)
            PageCache.invalidate(demoSource, "ch-concurrent")
            releaseFirst.complete(Unit)

            assertEquals("https://cdn.example/old.jpg", first.await().single().url)
            assertEquals("https://cdn.example/new.jpg", second.await().single().url)
            assertEquals(2, calls.get())
            assertEquals("https://cdn.example/new.jpg", PageCache.get(demoSource, "ch-concurrent", generation = 9L, scopeKey = "acc-concurrent")?.single()?.url)
        } finally {
            PageCache.clockMillis = prevClock
            PageCache.clear()
        }
    }

    @Test
    fun `deriveMediaCacheIdentity detects custom auth headers query credentials and config fingerprint changes`() {
        val baseUrl = "https://cdn.example.com/book/page1.jpg"
        val customHeaders = listOf(
            "X-Access-Token" to "tok-1",
            "Api-Key" to "k-2",
            "X-Session-Token" to "sess-3",
            "X-Token" to "xt-4",
            "X-Custom-Secret" to "sec-5",
            "X-My-Ticket" to "tkt-6",
        )
        customHeaders.forEach { (k, v) ->
            val id = PageDiskCache.deriveMediaCacheIdentity(baseUrl, mapOf(k to v), generation = 1L)
            assertTrue(id.hasAuthContext, "Expected auth header $k to be detected")
            assertFalse(id.diskCacheable, "Expected auth header $k to disable disk caching")
            assertFalse(id.diskKey.contains(v), "Credential value must never leak into diskKey")
        }

        val queryCredentialUrls = listOf(
            "https://cdn.example.com/page1.jpg?token=secret-tok",
            "https://cdn.example.com/page1.jpg?apiKey=secret-key&page=1",
            "https://cdn.example.com/page1.jpg?API_KEY=upper-key",
            "https://cdn.example.com/page1.jpg?sig=deadbeef",
            "https://cdn.example.com/page1.jpg?access_token=abc",
        )
        queryCredentialUrls.forEach { u ->
            val id = PageDiskCache.deriveMediaCacheIdentity(u, emptyMap(), generation = 1L)
            assertTrue(id.hasAuthContext, "Expected query credential in $u to be detected")
            assertFalse(id.diskCacheable, "Expected query credential in $u to disable disk caching")
        }

        val benignUrl = "https://cdn.example.com/page1.jpg?width=800&format=webp"
        val benignId = PageDiskCache.deriveMediaCacheIdentity(benignUrl, emptyMap(), generation = 1L)
        assertFalse(benignId.hasAuthContext)
        assertTrue(benignId.diskCacheable)

        // Cross-restart config fingerprint change isolates diskKey even at identical generation=1L
        val fpA = PageDiskCache.deriveMediaCacheIdentity(baseUrl, emptyMap(), generation = 1L, configFingerprint = "0123456789abcdef")
        val fpB = PageDiskCache.deriveMediaCacheIdentity(baseUrl, emptyMap(), generation = 1L, configFingerprint = "fedcba9876543210")
        assertNotEquals(fpA.scopeDigest, fpB.scopeDigest)
        assertNotEquals(fpA.diskKey, fpB.diskKey)

        // Real SourceConfig change refreshes Sources.currentConfigFingerprint() without leaking secrets
        val origFp = Sources.currentConfigFingerprint()
        val cfgFile = Files.createTempFile("gamanga-sources-fp-", ".json").toFile()
        try {
            cfgFile.writeText("""{"KOMGA":{"baseUrl":"https://komga.local.test","apiKey":"super-secret-komga-key"}}""")
            SourceConfig.load(cfgFile)
            val nextFp = Sources.currentConfigFingerprint()
            assertNotEquals(origFp, nextFp)
            assertFalse(nextFp.contains("super-secret"))
        } finally {
            SourceConfig.reset()
            Sources.rebuild()
            cfgFile.delete()
        }
    }

    @Test
    fun `clearAll recalculates estimatedBytes on partial delete failure and subsequent writes obey quota`() {
        PageDiskCache.setMaxBytes(100L)
        val u1 = "https://example.com/locked-1.jpg"
        val u2 = "https://example.com/removable-2.jpg"
        val u3 = "https://example.com/next-3.jpg"
        val u4 = "https://example.com/next-4.jpg"

        PageDiskCache.put(u1, ByteArray(45) { 1 })
        val lockedPath = tempDir.resolve(PageDiskCache.keyFileName(u1))
        Files.setLastModifiedTime(lockedPath, FileTime.fromMillis(1000))
        PageDiskCache.put(u2, ByteArray(45) { 2 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u2)), FileTime.fromMillis(2000))
        assertEquals(90L, PageDiskCache.estimatedBytesForTest())

        // 注入首个/指定文件删除抛出异常，其余文件正常删除
        PageDiskCache.deleteFileForTest = { path ->
            if (path == lockedPath) throw IOException("simulated lock")
            Files.deleteIfExists(path)
        }
        val (cleared, freed) = PageDiskCache.clearAll()
        assertEquals(1, cleared)
        assertEquals(45L, freed)
        assertEquals(45L, PageDiskCache.estimatedBytesForTest(), "部分删除失败后账本必须重算为磁盘真实剩余字节，不能归零")
        assertEquals(1 to 45L, PageDiskCache.usage())

        // 恢复删除钩子后继续写入，总字节超过 100L 时应立即触发配额淘汰
        PageDiskCache.deleteFileForTest = null
        PageDiskCache.put(u3, ByteArray(40) { 3 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u3)), FileTime.fromMillis(3000))
        assertEquals(85L, PageDiskCache.estimatedBytesForTest())

        PageDiskCache.put(u4, ByteArray(40) { 4 })
        assertNull(PageDiskCache.get(u1), "后续写入超限时应淘汰最旧的残留条目")
        assertContentEquals(ByteArray(40) { 3 }, PageDiskCache.get(u3))
        assertContentEquals(ByteArray(40) { 4 }, PageDiskCache.get(u4))
        val (_, totalBytes) = PageDiskCache.usage()
        assertTrue(totalBytes <= 100L, "磁盘占用应严格服从 100B 配额，实际=$totalBytes")
        assertEquals(totalBytes, PageDiskCache.estimatedBytesForTest())
    }

    @Test
    fun `clearAll resets ledger accurately on full success and missing directory`() {
        PageDiskCache.setMaxBytes(80L)
        val u1 = "https://example.com/all-ok-1.jpg"
        val u2 = "https://example.com/all-ok-2.jpg"
        PageDiskCache.put(u1, ByteArray(30) { 1 })
        PageDiskCache.put(u2, ByteArray(30) { 2 })
        assertEquals(60L, PageDiskCache.estimatedBytesForTest())

        // 全部删除成功 -> 账本准确归零
        val (cleared, freed) = PageDiskCache.clearAll()
        assertEquals(2, cleared)
        assertEquals(60L, freed)
        assertEquals(0L, PageDiskCache.estimatedBytesForTest())
        assertEquals(0 to 0L, PageDiskCache.usage())

        // 目录被外部移除后调用 clearAll -> 账本应归零且后续写入重建目录并严格遵守配额
        PageDiskCache.put(u1, ByteArray(50) { 5 })
        assertEquals(50L, PageDiskCache.estimatedBytesForTest())
        tempDir.toFile().deleteRecursively()

        val (missingCleared, missingFreed) = PageDiskCache.clearAll()
        assertEquals(0, missingCleared)
        assertEquals(0L, missingFreed)
        assertEquals(0L, PageDiskCache.estimatedBytesForTest())

        val u3 = "https://example.com/after-missing-1.jpg"
        val u4 = "https://example.com/after-missing-2.jpg"
        PageDiskCache.put(u3, ByteArray(50) { 6 })
        Files.setLastModifiedTime(tempDir.resolve(PageDiskCache.keyFileName(u3)), FileTime.fromMillis(1000))
        PageDiskCache.put(u4, ByteArray(50) { 7 })

        assertNull(PageDiskCache.get(u3))
        assertContentEquals(ByteArray(50) { 7 }, PageDiskCache.get(u4))
        val (_, afterBytes) = PageDiskCache.usage()
        assertTrue(afterBytes <= 80L)
        assertEquals(afterBytes, PageDiskCache.estimatedBytesForTest())
    }

    @Test
    fun `in-memory lru index avoids full dir scans during evictions and refreshes on get`() {
        PageDiskCache.resetIndexForTest()
        PageDiskCache.setMaxBytes(100L)
        val u1 = "https://example.com/lru-1.jpg"
        val u2 = "https://example.com/lru-2.jpg"
        val u3 = "https://example.com/lru-3.jpg"
        val u4 = "https://example.com/lru-4.jpg"

        PageDiskCache.put(u1, ByteArray(40) { 1 })
        PageDiskCache.put(u2, ByteArray(40) { 2 })
        // 命中 u1 后，u1 应刷新为热条目，淘汰时应优先删 u2
        assertContentEquals(ByteArray(40) { 1 }, PageDiskCache.get(u1))
        PageDiskCache.put(u3, ByteArray(40) { 3 })
        PageDiskCache.put(u4, ByteArray(40) { 4 })

        assertEquals(1, PageDiskCache.dirScanCountForTest.get(), "连续写入触发淘汰期间仅允许初始建索引扫描 1 次")
        assertNull(PageDiskCache.get(u2), "未被访问的 u2 应作为最冷条目先被淘汰")
        assertContentEquals(ByteArray(40) { 4 }, PageDiskCache.get(u4))
        val (count, totalBytes) = PageDiskCache.usage()
        assertEquals(1, PageDiskCache.dirScanCountForTest.get(), "usage() 应直接走内存索引零扫盘")
        assertTrue(totalBytes <= 100L)
        assertEquals(count, Files.list(tempDir).use { s -> s.filter { it.fileName.toString().endsWith(".img") }.count().toInt() })
    }

    @Test
    fun `outside-lock eviction failure triggers index rescan and reconciles ledger`() {
        PageDiskCache.resetIndexForTest()
        PageDiskCache.setMaxBytes(90L)
        val u1 = "https://example.com/evict-fail-1.jpg"
        val u2 = "https://example.com/evict-fail-2.jpg"
        val u3 = "https://example.com/evict-fail-3.jpg"

        PageDiskCache.put(u1, ByteArray(40) { 1 })
        PageDiskCache.put(u2, ByteArray(40) { 2 })
        val lockedPath = tempDir.resolve(PageDiskCache.keyFileName(u1))
        val scansBefore = PageDiskCache.dirScanCountForTest.get()

        PageDiskCache.deleteFileForTest = { path ->
            if (path == lockedPath) throw IOException("simulated eviction lock")
            Files.deleteIfExists(path)
        }
        PageDiskCache.put(u3, ByteArray(40) { 3 })

        assertTrue(PageDiskCache.dirScanCountForTest.get() > scansBefore, "锁外删盘失败后必须重新扫盘校准索引")
        assertEquals(120L, PageDiskCache.estimatedBytesForTest(), "账本必须校准为磁盘实际剩余字节 120L")
        assertEquals(3 to 120L, PageDiskCache.usage())

        PageDiskCache.deleteFileForTest = null
        val freed = PageDiskCache.trimToLimit()
        assertTrue(freed >= 40L)
        assertTrue(PageDiskCache.usage().second <= 90L)
        assertEquals(PageDiskCache.usage().second, PageDiskCache.estimatedBytesForTest())
    }
}
