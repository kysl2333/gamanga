package app.gamanga.desktop.core

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingleInstanceGuardTest {

    @Test
    fun `second guard fails to acquire and triggers first instance activation callback`() {
        val lockDir = Files.createTempDirectory("gamanga-single-instance-test")
        val first = SingleInstanceGuard(lockDir)
        val second = SingleInstanceGuard(lockDir)
        try {
            val activated = CountDownLatch(1)
            assertTrue(first.tryAcquire { activated.countDown() })
            assertFalse(second.tryAcquire())
            assertTrue(activated.await(3, TimeUnit.SECONDS))

            first.release()
            assertTrue(second.tryAcquire())
        } finally {
            second.release()
            first.release()
            lockDir.toFile().deleteRecursively()
        }
    }
}
