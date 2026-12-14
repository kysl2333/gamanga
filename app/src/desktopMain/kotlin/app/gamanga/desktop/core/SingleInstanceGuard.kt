package app.gamanga.desktop.core

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * 桌面应用单实例守护：通过独占文件锁防止多次启动产生多个进程，
 * 并在检测到已有实例时通过本地回环端口发送激活指令，将托盘隐藏或后台窗口拉回前台。
 */
internal class SingleInstanceGuard(
    private val lockDir: Path = defaultLockDir(),
) {
    private val lockFile: Path = lockDir.resolve("instance.lock")
    private val ipcFile: Path = lockDir.resolve("instance.ipc")

    private var channel: FileChannel? = null
    private var fileLock: FileLock? = null
    private var server: ServerSocket? = null
    private var listenerThread: Thread? = null

    @Volatile
    private var released = false

    @Volatile
    private var activateHandler: () -> Unit = {}

    fun setActivateHandler(handler: () -> Unit) {
        activateHandler = handler
    }

    /**
     * 尝试抢占主实例锁。
     * @return true = 当前进程为唯一主实例并已开启唤醒监听；false = 已有实例运行且已通知其置前激活。
     */
    fun tryAcquire(onActivate: () -> Unit = {}): Boolean {
        activateHandler = onActivate
        released = false
        runCatching { Files.createDirectories(lockDir) }
        val ch = runCatching {
            FileChannel.open(
                lockFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.READ,
            )
        }.getOrNull() ?: return true

        val lock = try {
            ch.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (_: Throwable) {
            null
        }

        if (lock == null) {
            runCatching { ch.close() }
            notifyExistingInstance()
            return false
        }

        channel = ch
        fileLock = lock
        startIpcServer()
        return true
    }

    private fun startIpcServer() {
        val ss = runCatching {
            ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        }.getOrNull() ?: return
        val token = randomHexToken()
        server = ss
        writeIpcEndpoint(ss.localPort, token)

        listenerThread = thread(
            start = true,
            isDaemon = true,
            name = "gamanga-single-instance",
        ) {
            while (!released && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                handleClient(client, token)
            }
        }
    }

    private fun handleClient(client: Socket, expectedToken: String) {
        runCatching {
            client.use { sock ->
                sock.soTimeout = 1500
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                val line = reader.readLine()?.trim()
                if (line == "ACTIVATE $expectedToken") {
                    val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
                    writer.write("OK\n")
                    writer.flush()
                    runCatching { activateHandler.invoke() }
                }
            }
        }
    }

    private fun writeIpcEndpoint(port: Int, token: String) {
        runCatching {
            Files.createDirectories(lockDir)
            val tmp = lockDir.resolve("instance.ipc.tmp")
            Files.writeString(tmp, "$port:$token", StandardCharsets.UTF_8)
            Files.move(tmp, ipcFile, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun notifyExistingInstance(): Boolean {
        repeat(2) { attempt ->
            val sent = trySendActivateOnce()
            if (sent) return true
            if (attempt == 0) runCatching { Thread.sleep(150) }
        }
        return false
    }

    private fun trySendActivateOnce(): Boolean = runCatching {
        if (!Files.isRegularFile(ipcFile)) return false
        val raw = Files.readString(ipcFile, StandardCharsets.UTF_8).trim()
        val port = raw.substringBefore(':').toIntOrNull() ?: return false
        val token = raw.substringAfter(':', "")
        if (port !in 1..65535 || token.isBlank()) return false

        Socket().use { sock ->
            sock.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1200)
            sock.soTimeout = 1200
            val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
            writer.write("ACTIVATE $token\n")
            writer.flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            reader.readLine()?.trim() == "OK"
        }
    }.getOrDefault(false)

    fun release() {
        if (released) return
        released = true
        val hadLock = fileLock != null
        runCatching { server?.close() }
        server = null
        listenerThread = null
        // CONSTRAINT: 必须在释放 fileLock 之前删除 instance.ipc，避免快速重启时新实例抢先获锁并写出新端点后被旧实例误删。
        if (hadLock) {
            runCatching { Files.deleteIfExists(ipcFile) }
        }
        runCatching { fileLock?.release() }
        fileLock = null
        runCatching { channel?.close() }
        channel = null
    }

    companion object {
        fun defaultLockDir(): Path = Paths.get(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "Gamanga",
        )

        private fun randomHexToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
