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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 桌面应用单实例守护：通过独占文件锁防止多次启动产生多个进程，
 * 并在检测到已有实例时通过本地回环端口发送激活指令，将托盘隐藏或后台窗口拉回前台。
 */
internal class SingleInstanceGuard(
    private val lockDir: Path = defaultLockDir(),
    private val workingDir: Path = Paths.get("").toAbsolutePath().normalize(),
) {
    private val lockFile: Path = lockDir.resolve("instance.lock")
    private val ipcFile: Path = lockDir.resolve("instance.ipc")

    private var channel: FileChannel? = null
    private var fileLock: FileLock? = null
    private var server: ServerSocket? = null
    private var listenerThread: Thread? = null

    private val released = AtomicBoolean(false)
    private val lifecycleLock = Any()

    private val handlerLock = Any()
    private var activateHandler: (() -> Unit)? = null
    private var openFileHandler: ((String) -> Unit)? = null
    private var pendingActivate = false
    private val pendingOpenPaths = ArrayDeque<String>()

    fun setActivateHandler(handler: () -> Unit) {
        val shouldReplay: Boolean
        synchronized(handlerLock) {
            activateHandler = handler
            shouldReplay = pendingActivate
            pendingActivate = false
        }
        if (shouldReplay) {
            runCatching { handler.invoke() }
        }
    }

    fun setOpenFileHandler(handler: (String) -> Unit) {
        val queued: List<String>
        synchronized(handlerLock) {
            openFileHandler = handler
            queued = if (pendingOpenPaths.isEmpty()) emptyList() else pendingOpenPaths.toList().also { pendingOpenPaths.clear() }
        }
        for (path in queued) {
            runCatching { handler.invoke(path) }
        }
    }

    /**
     * 尝试抢占主实例锁。
     * @return true = 当前进程为唯一主实例并已开启唤醒监听；false = 已有实例运行且已通知其置前激活（或转发打开路径）。
     */
    fun tryAcquire(
        initialOpenPath: String? = null,
        onOpenFile: ((String) -> Unit)? = null,
        onActivate: (() -> Unit)? = null,
    ): Boolean {
        synchronized(handlerLock) {
            activateHandler = onActivate
            openFileHandler = onOpenFile
            pendingActivate = false
            pendingOpenPaths.clear()
        }
        val acquired = synchronized(lifecycleLock) {
            released.set(false)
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
                false
            } else {
                channel = ch
                fileLock = lock
                startIpcServer()
                true
            }
        }

        if (!acquired) {
            notifyExistingInstance(initialOpenPath)
            return false
        }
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
            while (!released.get() && !ss.isClosed) {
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
                val line = reader.readLine()?.trim() ?: return@use
                when {
                    line == "ACTIVATE $expectedToken" -> {
                        val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
                        writer.write("OK\n")
                        writer.flush()
                        val handler = synchronized(handlerLock) {
                            activateHandler ?: run {
                                pendingActivate = true
                                null
                            }
                        }
                        if (handler != null) {
                            runCatching { handler.invoke() }
                        }
                    }
                    line.startsWith("OPEN $expectedToken ") -> {
                        val path = line.removePrefix("OPEN $expectedToken ").trim()
                        val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
                        writer.write("OK\n")
                        writer.flush()
                        if (path.isNotEmpty()) {
                            val handler = synchronized(handlerLock) {
                                openFileHandler ?: run {
                                    if (pendingOpenPaths.size < 32) {
                                        pendingOpenPaths.addLast(path)
                                    }
                                    null
                                }
                            }
                            if (handler != null) {
                                runCatching { handler.invoke(path) }
                            }
                        }
                    }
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

    private fun notifyExistingInstance(initialOpenPath: String?): Boolean {
        repeat(2) { attempt ->
            val sent = trySendCommandOnce(initialOpenPath)
            if (sent) return true
            if (attempt == 0) runCatching { Thread.sleep(150) }
        }
        return false
    }

    private fun trySendCommandOnce(initialOpenPath: String?): Boolean = runCatching {
        if (!Files.isRegularFile(ipcFile)) return false
        val raw = Files.readString(ipcFile, StandardCharsets.UTF_8).trim()
        val port = raw.substringBefore(':').toIntOrNull() ?: return false
        val token = raw.substringAfter(':', "")
        if (port !in 1..65535 || token.isBlank()) return false

        // CONSTRAINT: 第二实例与主实例工作目录可能不同，必须在发送端按自身 workingDir 解析为规范化绝对路径并核验扩展名。
        val resolvedOpenPath = WindowsFileAssociation.resolveOpenArchivePath(initialOpenPath, workingDir)
            ?.toString()
            ?.takeIf {
                it.isNotEmpty() && !it.contains('\n') && !it.contains('\r') && !it.contains('\u0000')
            }
        val payload = if (resolvedOpenPath != null) {
            "OPEN $token $resolvedOpenPath\n"
        } else {
            "ACTIVATE $token\n"
        }

        Socket().use { sock ->
            sock.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1200)
            sock.soTimeout = 1200
            val writer = OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8)
            writer.write(payload)
            writer.flush()
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            reader.readLine()?.trim() == "OK"
        }
    }.getOrDefault(false)

    fun release() {
        if (!released.compareAndSet(false, true)) return
        synchronized(lifecycleLock) {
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
