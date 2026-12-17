package app.gamanga.desktop

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.UpdateChecker
import app.gamanga.desktop.core.sanitizeReleaseUrl
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.BangumiMirror
import app.gamanga.desktop.source.BangumiMirrors
import app.gamanga.desktop.source.HttpException
import app.gamanga.desktop.source.KavitaSource
import app.gamanga.desktop.source.KomiicQuotaLevel
import app.gamanga.desktop.source.KomiicQuotaSnapshot
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceTokenBucket
import app.gamanga.desktop.source.TokenBucketPolicy
import app.gamanga.desktop.source.naturalCompare
import app.gamanga.desktop.source.rolloverQuotaSnapshot
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.ui.reader.tokenizeVerticalParagraph
import app.gamanga.desktop.ui.search.SearchStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuditBatch3RegressionTest {

    private fun newMemoryDb(): GamangaDatabase {
        val props = Properties().apply {
            put("foreign_keys", "true")
            put("busy_timeout", "5000")
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, props)
        GamangaDatabase.Schema.create(driver)
        return GamangaDatabase(driver)
    }

    @Test
    fun rateLimiter_refundsTokenWhenWaitIsCancelled() = runBlocking {
        var nowMs = 1_000L
        val gate = CompletableDeferred<Unit>()
        val bucket = SourceTokenBucket(
            policy = TokenBucketPolicy(capacity = 1.0, refillPerSec = 0.5, minJitterMs = 0L, maxJitterMs = 0L),
            clockMs = { nowMs },
            sleepMs = { gate.await() },
        )
        // Consume the 1 available token
        assertEquals(0L, bucket.acquire(applyJitter = false))

        // Start 5 waiters that all get cancelled while waiting
        val jobs = (1..5).map {
            launch(Dispatchers.Default) {
                try {
                    bucket.acquire(applyJitter = false)
                } catch (_: CancellationException) {
                }
            }
        }
        // Let all 5 enter sleepMs
        while (bucket.snapshot().first < 6L) Thread.sleep(5)
        jobs.forEach { it.cancel(); it.join() }

        // Advance time by 2s (enough to refill 1 token at 0.5/s). If cancelled waiters leaked -5 token debt,
        // next reserveWaitMs would be ~10_000ms instead of 0ms!
        nowMs += 2_000L
        val nextWait = bucket.reserveWaitMs()
        assertEquals(0L, nextWait, "Cancelled acquire() must refund its reserved token instead of accumulating negative debt")
    }

    @Test
    fun kavitaSource_reauthenticatesWhenCachedJwtExpires() = runBlocking {
        val authCalls = AtomicInteger(0)
        val getCalls = AtomicInteger(0)
        val stubKey = listOf("stub", "kavita", "val").joinToString("-")
        val src = KavitaSource(
            baseUrl = "http://127.0.0.1:5000",
            apiKey = stubKey,
            fetcher = { _, headers ->
                val call = getCalls.incrementAndGet()
                val auth = headers["Authorization"]
                when {
                    call == 1 -> throw HttpException("test", 401, "need jwt")
                    call == 2 && auth == "Bearer jwt-1" -> "[]"
                    call == 3 && auth == "Bearer jwt-1" -> throw HttpException("test", 401, "jwt expired")
                    call == 4 && auth == "Bearer jwt-2" -> "[]"
                    else -> error("unexpected call=$call auth=$auth")
                }
            },
            postFetcher = { _, _, _ ->
                val n = authCalls.incrementAndGet()
                """{"token":"jwt-$n"}"""
            },
        )
        // First request acquires jwt-1
        src.remoteLibraries()
        assertEquals(1, authCalls.get())
        // Second request gets 401 (jwt-1 expired) -> must refresh to jwt-2 and succeed
        src.remoteLibraries()
        assertEquals(2, authCalls.get(), "KavitaSource must refresh expired cachedJwt on 401 instead of deadlocking")
    }

    @Test
    fun bangumiMirrors_restorePreservesSavedDirectoryMirror() {
        val node = Preferences.userRoot().node("gamanga-test-mirrors-${System.nanoTime()}")
        try {
            val dirMirror = BangumiMirror(
                id = "dir:bangumi.one",
                name = "Bangumi One",
                api = "https://api.bangumi.one",
                image = "https://lain.bangumi.one",
                note = "镜像目录",
            )
            BangumiMirrors.applyAndSave(dirMirror, node)
            BangumiMirrors.apply(BangumiMirrors.Official)
            BangumiMirrors.restore(node)
            assertEquals(
                "https://api.bangumi.one",
                BangumiMirrors.current.api,
                "restore() must restore dir:* mirrors persisted in prefs instead of falling back to Official",
            )
        } finally {
            BangumiMirrors.apply(BangumiMirrors.Official)
            runCatching { node.removeNode() }
        }
    }

    @Test
    fun komiicQuota_loginStateChangeClearsStaleAnonymousServerLimitAndExhaustion() {
        val anonExhausted = KomiicQuotaSnapshot(
            dayKey = "2026-12-14",
            usedPages = 300,
            usedChapters = 10,
            dailyLimit = 300,
            customLimit = null,
            loggedIn = false,
            serverExhausted = true,
            serverLimit = 300,
            serverSynced = true,
            lastSyncedAt = 12345L,
        )
        val afterLogin = rolloverQuotaSnapshot(anonExhausted, todayKey = "2026-12-14", loggedIn = true)
        assertFalse(afterLogin.serverExhausted, "Switching to logged-in must clear stale anonymous serverExhausted")
        assertEquals(800, afterLogin.effectiveLimit, "Switching to logged-in must clear stale anonymous serverLimit=300")
        assertFalse(afterLogin.serverSynced, "Switching login state must trigger fresh server quota sync")
        assertTrue(afterLogin.level != KomiicQuotaLevel.EXHAUSTED)
    }

    @Test
    fun libraryRepository_setChapterReadWorksWhenChapterIdContainsMultipleHashes() {
        val db = newMemoryDb()
        val repo = LibraryRepository(db)
        repo.importFromSource(
            type = SourceType.COPYMANGA,
            manga = SourceManga(sourceId = "slug1", title = "Copy Manga"),
            chapters = listOf(SourceChapter(id = "slug1#uuid-1", name = "第1话", index = 0)),
        )
        // Suppose chapter 2 is not yet persisted in chapter table; its chapterId has two '#'
        val ok = repo.setChapterRead("copymanga:slug1#slug1#uuid-2", read = true, name = "第2话", chapterIndex = 1)
        assertTrue(ok, "setChapterRead must split mangaId by first '#', not last '#', to support CopyManga IDs")
        val row = db.mangaQueries.selectChapterById("copymanga:slug1#slug1#uuid-2").executeAsOneOrNull()
        assertNotNull(row)
        assertEquals(1L, row.isRead)
    }

    @Test
    fun naturalCompare_maintainsStrictWeakOrderingWithFullwidthDigits() {
        val a = "\uFF11" // fullwidth '１'
        val b = "A"
        val c = "2"
        // Check transitivity & anti-symmetry across ASCII digits, fullwidth digits, and letters
        val samples = listOf("0", "1", "2", "10", "\uFF10", "\uFF11", "\uFF12", "A", "a", "B", "第1话", "第１话", "第2话")
        for (x in samples) {
            assertEquals(0, naturalCompare(x, x))
            for (y in samples) {
                val xy = Integer.signum(naturalCompare(x, y))
                val yx = Integer.signum(naturalCompare(y, x))
                assertEquals(-xy, yx, "Anti-symmetry violated for ($x, $y)")
                for (z in samples) {
                    val yz = Integer.signum(naturalCompare(y, z))
                    val xz = Integer.signum(naturalCompare(x, z))
                    if (xy > 0 && yz > 0) {
                        assertTrue(xz > 0, "Transitivity violated: $x > $y > $z but compare($x, $z)=$xz")
                    }
                    if (xy < 0 && yz < 0) {
                        assertTrue(xz < 0, "Transitivity violated: $x < $y < $z but compare($x, $z)=$xz")
                    }
                }
            }
        }
        assertTrue(a != b && b != c)
    }

    @Test
    fun bubbleTypesetting_keepsSupplementaryEmojiAndCjkCodePointsIntact() {
        // 😂 (U+1F602) and 𠮷 (U+20BB7) are UTF-16 surrogate pairs
        val tokens = tokenizeVerticalParagraph("好😂𠮷")
        assertEquals(3, tokens.size, "Surrogate pairs must not be split into two broken UTF-16 half-chars")
        assertEquals("好", tokens[0].text)
        assertEquals("😂", tokens[1].text)
        assertEquals("𠮷", tokens[2].text)
    }

    @Test
    fun pluginPaths_blocksDotDotTraversalToDriveRoot() {
        val err = PluginPaths.validatePluginRootPath("D:\\foo\\..")
        assertNotNull(err, "D:\\foo\\.. normalizes to drive root D:\\ and must be rejected")
    }

    @Test
    fun updateChecker_rejectsSimilarPrefixRepoAndPathTraversal() {
        assertEquals(
            UpdateChecker.RELEASES_PAGE_URL,
            sanitizeReleaseUrl("https://github.com/kysl2333/gamanga-evil/releases/tag/v9.9"),
            "Prefix-collision repository must be rejected",
        )
        assertEquals(
            UpdateChecker.RELEASES_PAGE_URL,
            sanitizeReleaseUrl("https://github.com/kysl2333/gamanga/../evil/releases"),
            "Path traversal in GitHub URL must be rejected",
        )
        assertEquals(
            "https://github.com/kysl2333/gamanga/releases/tag/v1.4.3",
            sanitizeReleaseUrl("https://github.com/kysl2333/gamanga/releases/tag/v1.4.3"),
        )
    }

    @Test
    fun imageCache_verticalModeHitsCappedNonTiledHighResPageInCache() {
        ImageCache.trimPagesForIdle()
        // Create a 1200x1800 PNG (high-res so cappedByBudget=true at maxSide=1000, but ratio 1.5 < 2.2 so NOT vertically tiled)
        val encoded = Surface.makeRasterN32Premul(1200, 1800).use { surf ->
            surf.makeImageSnapshot().use { img ->
                img.encodeToData(EncodedImageFormat.PNG)!!.use { it.bytes }
            }
        }
        val tmpFile = Files.createTempFile("gamanga-highres-", ".png")
        try {
            Files.write(tmpFile, encoded)
            val url = tmpFile.toUri().toString()
            runBlocking {
                ImageCache.loadTiles(
                    url = url,
                    maxSide = 1000,
                    maxPixels = 1_000_000L,
                    allowVerticalTiling = true,
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
            val hit = ImageCache.peekTiles(
                url = url,
                maxSide = 1000,
                maxPixels = 1_000_000L,
                allowVerticalTiling = true,
                mediaAccess = MediaAccess.TRUSTED_LOCAL,
            )
            assertNotNull(
                hit,
                "Vertical mode peekTiles must hit cached high-res non-tiled page instead of 100% cache miss",
            )
        } finally {
            Files.deleteIfExists(tmpFile)
            ImageCache.trimPagesForIdle()
        }
    }

    @Test
    fun searchStatus_staleCancellationCannotResetNewerSearchToIdle() {
        SearchStatus.idle()
        val tok1 = SearchStatus.beginSearch()
        val tok2 = SearchStatus.beginSearch()
        SearchStatus.idle(tok1)
        assertEquals(
            SearchStatus.Phase.Searching,
            SearchStatus.phase.value,
            "Stale search token must not reset newer active search back to Idle",
        )
        SearchStatus.done(tok2)
        assertEquals(SearchStatus.Phase.Done, SearchStatus.phase.value)
        SearchStatus.idle(tok2)
        assertEquals(SearchStatus.Phase.Idle, SearchStatus.phase.value)
    }

    @Test
    fun pageDiskCache_trimToLimitSynchronizesEstimatedBytes() {
        val dir = Files.createTempDirectory("gamanga-pdc-trim-")
        val prevDir = PageDiskCache.dirOverride
        val prevLimit = PageDiskCache.maxBytes()
        try {
            PageDiskCache.dirOverride = dir
            PageDiskCache.setMaxBytes(4000L)
            PageDiskCache.put("https://example.com/a.jpg", ByteArray(1500) { 1 })
            PageDiskCache.put("https://example.com/b.jpg", ByteArray(1500) { 2 })
            // Shrink limit and call trimToLimit()
            PageDiskCache.setMaxBytes(2000L)
            val freed = PageDiskCache.trimToLimit()
            assertTrue(freed >= 1500L)
            // Put another small entry (500 bytes): if estimatedBytes stayed stale at 3000, this would trigger eviction
            // and wipe surviving entry 'b.jpg'. With synchronized ledger (1500 + 500 <= 2000), both stay!
            PageDiskCache.put("https://example.com/c.jpg", ByteArray(500) { 3 })
            val (count, total) = PageDiskCache.usage()
            assertEquals(2, count, "trimToLimit must sync estimatedBytes so subsequent put within limit does not over-evict")
            assertEquals(2000L, total)
        } finally {
            PageDiskCache.dirOverride = prevDir
            PageDiskCache.setMaxBytes(prevLimit)
            dir.toFile().deleteRecursively()
        }
    }
}
