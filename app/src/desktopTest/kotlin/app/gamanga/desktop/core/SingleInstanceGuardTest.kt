package app.gamanga.desktop.core

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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

    @Test
    fun `second guard resolves relative path against sender working directory across different directories`() {
        val rootDir = Files.createTempDirectory("gamanga-single-instance-cwd-test")
        val lockDir = rootDir.resolve("lock")
        val firstCwd = Files.createDirectories(rootDir.resolve("first-cwd"))
        val secondCwd = Files.createDirectories(rootDir.resolve("second-cwd"))
        val targetFile = Files.createDirectories(secondCwd.resolve("sub")).resolve("vol1.cbz")
        Files.write(targetFile, byteArrayOf(1, 2, 3))

        val first = SingleInstanceGuard(lockDir, workingDir = firstCwd)
        val second = SingleInstanceGuard(lockDir, workingDir = secondCwd)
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
            assertFalse(second.tryAcquire(initialOpenPath = "./sub/../sub/vol1.cbz"))
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            val expected = targetFile.toAbsolutePath().normalize()
            assertEquals(expected.toString(), receivedPath)
            assertEquals(expected, WindowsFileAssociation.validateExistingArchivePath(receivedPath))
        } finally {
            second.release()
            first.release()
            rootDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `second guard resolves chinese and spaced relative path with mixed case extension`() {
        val rootDir = Files.createTempDirectory("gamanga-single-instance-i18n-test")
        val lockDir = rootDir.resolve("lock")
        val senderCwd = Files.createDirectories(rootDir.resolve("本地 漫画库"))
        val targetFile = Files.createDirectories(senderCwd.resolve("海贼王 合集")).resolve("第 01 卷.CBZ")
        Files.write(targetFile, byteArrayOf(1, 2, 3))

        val first = SingleInstanceGuard(lockDir, workingDir = rootDir)
        val second = SingleInstanceGuard(lockDir, workingDir = senderCwd)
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
            assertFalse(second.tryAcquire(initialOpenPath = "海贼王 合集/第 01 卷.CBZ"))
            assertTrue(opened.await(3, TimeUnit.SECONDS))
            val expected = targetFile.toAbsolutePath().normalize()
            assertEquals(expected.toString(), receivedPath)
            assertEquals(expected, WindowsFileAssociation.validateExistingArchivePath(receivedPath))
        } finally {
            second.release()
            first.release()
            rootDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `sender resolves nonexistent and absolute paths while receiver rejects missing file and unsupported ext falls back to activate`() {
        val rootDir = Files.createTempDirectory("gamanga-single-instance-validate-test")
        val lockDir = rootDir.resolve("lock")
        val senderCwd = Files.createDirectories(rootDir.resolve("sender"))
        val existingAbs = rootDir.resolve("Absolute Comic.CbR")
        Files.write(existingAbs, byteArrayOf(4, 5, 6))

        val first = SingleInstanceGuard(lockDir, workingDir = rootDir)
        val second = SingleInstanceGuard(lockDir, workingDir = senderCwd)
        try {
            val received = mutableListOf<String>()
            val openedLatch = CountDownLatch(2)
            val activatedLatch = CountDownLatch(1)
            assertTrue(
                first.tryAcquire(
                    onOpenFile = { path ->
                        received += path
                        openedLatch.countDown()
                    },
                    onActivate = {
                        activatedLatch.countDown()
                    },
                ),
            )

            // 1. 不存在文件的相对路径：发送端仍解析为规范化绝对路径，接收端校验不存在时拒绝
            assertFalse(second.tryAcquire(initialOpenPath = "missing/ghost.cb7"))
            // 2. 绝对路径且混合大小写扩展名：直接保留规范化绝对路径并通过接收端校验
            assertFalse(second.tryAcquire(initialOpenPath = existingAbs.toAbsolutePath().toString()))
            // 3. 不支持的扩展名：发送端不转发 OPEN，降级为 ACTIVATE
            assertFalse(second.tryAcquire(initialOpenPath = "readme.txt"))

            assertTrue(openedLatch.await(3, TimeUnit.SECONDS))
            assertTrue(activatedLatch.await(3, TimeUnit.SECONDS))

            val expectedMissing = senderCwd.resolve("missing/ghost.cb7").toAbsolutePath().normalize()
            val expectedExisting = existingAbs.toAbsolutePath().normalize()
            assertEquals(listOf(expectedMissing.toString(), expectedExisting.toString()), received)
            assertNull(WindowsFileAssociation.validateExistingArchivePath(received[0]))
            assertEquals(expectedExisting, WindowsFileAssociation.validateExistingArchivePath(received[1]))
        } finally {
            second.release()
            first.release()
            rootDir.toFile().deleteRecursively()
        }
    }
}
