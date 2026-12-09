package app.gamanga.desktop.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CopyPacerTest {

    @Test
    fun `enforces minimum interval and sliding window cap`() = runBlocking {
        var now = 10_000L
        val pacer = CopyPacer(
            minIntervalMs = 3_000L,
            jitterMaxMs = 0L,
            windowMs = 60_000L,
            maxPerWindow = 10,
            clock = { now },
            sleep = { ms -> now += ms },
            jitter = { 0L },
        )

        assertEquals(0L, pacer.acquire())
        assertEquals(3_000L, pacer.acquire())
        assertEquals(13_000L, now)

        now += 1_000L
        assertEquals(2_000L, pacer.acquire())
        assertEquals(16_000L, now)

        repeat(7) {
            pacer.acquire()
        }
        // 已在 [10_000 .. 37_000] 记录 10 次；第 11 次间隔满足 3_000ms 后为 40_000，
        // 但窗口上限要求等到最早记录 10_000 + 60_000 = 70_000，共需等待 33_000ms。
        val windowWait = pacer.acquire()
        assertEquals(33_000L, windowWait)
        assertEquals(70_000L, now)
    }

    @Test
    fun `propagates CancellationException during pacing sleep`() = runBlocking {
        var now = 1_000L
        val enteredSleep = CompletableDeferred<Unit>()
        val neverWake = CompletableDeferred<Unit>()
        val pacer = CopyPacer(
            minIntervalMs = 3_000L,
            jitterMaxMs = 0L,
            windowMs = 60_000L,
            maxPerWindow = 10,
            clock = { now },
            sleep = { ms ->
                if (ms > 0L) {
                    enteredSleep.complete(Unit)
                    neverWake.await()
                }
            },
            jitter = { 0L },
        )

        assertEquals(0L, pacer.acquire())
        val job = launch { pacer.acquire() }
        enteredSleep.await()
        job.cancel(CancellationException("cancelled"))
        job.join()
        assertTrue(job.isCancelled)
    }
}
