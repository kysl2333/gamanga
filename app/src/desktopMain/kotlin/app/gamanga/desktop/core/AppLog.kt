package app.gamanga.desktop.core

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 应用日志：加锁串行落盘保证多线程异常堆栈连续完整。
 *
 * **落点**：`%LOCALAPPDATA%\Gamanga\logs\gamanga.log`。
 * **隐私**：落盘前经 [sanitizeText] 脱敏，不记 cookie、令牌与请求体。
 */
object AppLog {

    private const val TAG = "AppLog"
    private const val MAX_BYTES = 5L * 1024 * 1024 // 超过 5MB 轮换成 .1
    private const val ROTATE_RETRY_COOLDOWN_MS = 10_000L

    private val ts = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var writerPath: Path? = null
    private var nextRotateRetryAtMs: Long = 0L

    /** 测试可注入目录；null = 用默认位置。 */
    @Volatile
    internal var dirOverride: Path? = null

    private val dir: Path
        get() = dirOverride ?: AppPaths.defaultLogDir()

    private val file: File
        get() = dir.resolve("gamanga.log").toFile()

    /** 当前日志文件路径（设置页「打开日志位置」可展示）。 */
    fun logPath(): String = file.absolutePath

    fun i(tag: String, msg: String) = write("I", tag, msg, null)

    fun w(tag: String, msg: String, t: Throwable? = null) = write("W", tag, msg, t)

    fun e(tag: String, msg: String, t: Throwable? = null) = write("E", tag, msg, t)

    /** 未捕获异常统一入口。 */
    fun uncaught(thread: String, t: Throwable) {
        write("E", "Uncaught", "thread=$thread ${t::class.simpleName}: ${t.message}", t)
    }

    private fun ensureWriterLocked(target: Path): BufferedWriter {
        val current = writer
        if (current != null && writerPath == target && Files.exists(target)) {
            return current
        }
        runCatching { current?.close() }
        Files.createDirectories(target.parent)
        val created = BufferedWriter(
            OutputStreamWriter(FileOutputStream(target.toFile(), true), StandardCharsets.UTF_8),
        )
        writer = created
        writerPath = target
        return created
    }

    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        val line = buildString {
            append(LocalDateTime.now().format(ts))
            append(" [").append(Thread.currentThread().name).append("] ")
            append(level).append('/').append(tag).append(": ").append(msg)
            if (t != null) {
                append('\n')
                val sw = StringWriter()
                t.printStackTrace(PrintWriter(sw))
                append(sw)
            }
        }
        val sanitized = sanitizeText(line)
        synchronized(lock) {
            runCatching {
                val target = file.toPath()
                Files.createDirectories(dir)
                rotateIfBig(target)
                val bw = ensureWriterLocked(target)
                bw.write(sanitized)
                bw.newLine()
                bw.flush()
            }.onFailure {
                runCatching { writer?.close() }
                writer = null
                writerPath = null
                // 日志写不出去（磁盘满/权限）不能把应用搞崩——静默降级到 stderr
                System.err.println("$TAG: write failed: ${it.message}")
            }
        }
    }

    /** 超过 5MB 就把当前日志让位给 gamanga.1.log（只留一代，避免无限增长）。 */
    private fun rotateIfBig(target: Path) {
        val now = System.currentTimeMillis()
        if (now < nextRotateRetryAtMs) return
        val size = runCatching { Files.size(target) }.getOrDefault(0L)
        if (size <= MAX_BYTES) return
        runCatching {
            runCatching { writer?.close() }
            writer = null
            writerPath = null
            val old = dir.resolve("gamanga.1.log")
            Files.deleteIfExists(old)
            Files.move(target, old, StandardCopyOption.REPLACE_EXISTING)
            nextRotateRetryAtMs = 0L
        }.onFailure {
            nextRotateRetryAtMs = now + ROTATE_RETRY_COOLDOWN_MS
        }
    }
}
