package app.gamanga.desktop.core

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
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

    @Test
    fun `second guard forwards cli archive path to first instance`() {
        val lockDir = Files.createTempDirectory("gamanga-single-instance-open-test")
        val first = SingleInstanceGuard(lockDir)
        val second = SingleInstanceGuard(lockDir)
        try {
            val opened = CountDownLatch(1)
            var receivedPath: String? = null
            assertTrue(
                first.tryAcquire(
                    onOpenFile = { path ->
                        receivedPath = path
                        opened.countDown()
                    },
                ),
            )
            val sample = "D:\\Comics\\Volume 01.cbz"
            assertFalse(second.tryAcquire(initialOpenPath = sample))
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            assertEquals(sample, receivedPath)
        } finally {
            second.release()
            first.release()
            lockDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `cold start ipc messages are queued and replayed once handlers attach`() {
        val lockDir = Files.createTempDirectory("gamanga-single-instance-queue-test")
        val first = SingleInstanceGuard(lockDir)
        val second = SingleInstanceGuard(lockDir)
        try {
            assertTrue(first.tryAcquire())
            val sample = "D:\\Comics\\Queued.cbz"
            assertFalse(second.tryAcquire(initialOpenPath = sample))
            assertFalse(second.tryAcquire())

            val opened = mutableListOf<String>()
            var activatedCount = 0
            first.setOpenFileHandler { opened += it }
            first.setActivateHandler { activatedCount++ }

            assertEquals(listOf(sample), opened)
            assertEquals(1, activatedCount)
        } finally {
            second.release()
            first.release()
            lockDir.toFile().deleteRecursively()
        }
    }
}
