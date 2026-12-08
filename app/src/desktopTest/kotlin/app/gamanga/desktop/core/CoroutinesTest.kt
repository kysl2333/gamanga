package app.gamanga.desktop.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoroutinesTest {

    @Test
    fun `suspendRunCatching rethrows CancellationException and wraps regular errors`() {
        assertFailsWith<CancellationException> {
            suspendRunCatching { throw CancellationException("cancelled") }
        }
        val err = suspendRunCatching { error("boom") }
        assertTrue(err.isFailure)
        assertEquals("boom", err.exceptionOrNull()?.message)
        assertEquals(42, suspendRunCatching { 42 }.getOrThrow())
    }

    @Test
    fun `suspendRunCatchingAllowTimeout catches timeout but still rethrows cancellation`(): Unit = runBlocking {
        val timedOut = suspendRunCatchingAllowTimeout {
            withTimeout(10) { delay(500) }
        }
        assertTrue(timedOut.isFailure)

        assertFailsWith<CancellationException> {
            suspendRunCatchingAllowTimeout { throw CancellationException("outer cancel") }
        }
    }
}
