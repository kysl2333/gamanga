package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.SafeFileOps
import app.gamanga.desktop.core.Win32FfmInterop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** 插件私有键落盘加解密策略（默认在 Windows 走 DPAPI，单测可注入假实现）。 */
internal data class KvSecretCipher(
    val enabled: () -> Boolean,
    val protect: (ByteArray) -> ByteArray,
    val unprotect: (ByteArray) -> ByteArray,
)

/**
 * 持久化、单插件隔离的键值存储实现。
 *
 * CONSTRAINT: 严格校验文件路径位于 [boundaryRoot] 内且不跟随符号链接/NTFS 联结；
 * 写盘采用内存脏标记 + 防抖异步原子落盘，并在 [flush] / [close] 时同步刷盘，避免高频写入阻塞脚本执行。
 */
class FilePluginKvStore internal constructor(
    private val storeFile: Path,
    private val boundaryRoot: Path,
    private val maxKeys: Int = 512,
    private val maxValueBytes: Int = 64 * 1024,
    private val maxTotalBytes: Int = 4 * 1024 * 1024,
    private val flushDebounceMs: Long = DEFAULT_FLUSH_DEBOUNCE_MS,
    private val secretCipher: KvSecretCipher = WINDOWS_DPAPI_CIPHER,
) : PluginKvStore, AutoCloseable {

    constructor(
        storeFile: Path,
        boundaryRoot: Path,
        maxKeys: Int = 512,
        maxValueBytes: Int = 64 * 1024,
        maxTotalBytes: Int = 4 * 1024 * 1024,
        flushDebounceMs: Long = DEFAULT_FLUSH_DEBOUNCE_MS,
    ) : this(
        storeFile = storeFile,
        boundaryRoot = boundaryRoot,
        maxKeys = maxKeys,
        maxValueBytes = maxValueBytes,
        maxTotalBytes = maxTotalBytes,
        flushDebounceMs = flushDebounceMs,
        secretCipher = WINDOWS_DPAPI_CIPHER,
    )

    private val lock = Any()
    private val ioLock = Any()
    private val map = linkedMapOf<String, JsonElement>()
    private val byteSizes = linkedMapOf<String, Int>()
    // CONSTRAINT: Preserve unreadable encrypted private keys on disk across unrelated writes until overwritten/deleted.
    private val preservedRawPrivateKeys = linkedMapOf<String, JsonElement>()
    private var totalBytes = 0
    private var dirty = false
    private var dirtyGeneration = 0L
    private var pendingFlush: ScheduledFuture<*>? = null

    private var closed = false

    init {
        val normFile = storeFile.toAbsolutePath().normalize()
        val normRoot = boundaryRoot.toAbsolutePath().normalize()
        require(SafeFileOps.isStrictlyWithinBoundary(normFile, normRoot)) {
            "插件 KV 文件越界：$normFile"
        }
        val needsMigration = loadFromDiskLocked(normFile)
        if (needsMigration) {
            if (flushDebounceMs <= 0L) {
                runCatching {
                    synchronized(ioLock) {
                        val snap = synchronized(lock) { map.toMap() to preservedRawPrivateKeys.toMap() }
                        writeSnapshot(snap.first, snap.second)
                    }
                }.onFailure { err ->
                    AppLog.w("PluginKv", "旧明文私有键迁移加密失败，保留原文件等待下次重试（${normFile.fileName}）：${err.message}")
                    synchronized(lock) {
                        dirty = true
                        dirtyGeneration++
                    }
                }
            } else {
                synchronized(lock) {
                    if (!closed) markDirtyAndScheduleLocked()
                }
            }
        }
    }

    override fun get(key: String): JsonElement? {
        val k = normalizeKey(key)
        synchronized(lock) {
            return map[k]
        }
    }

    override fun snapshot(): Map<String, JsonElement> = synchronized(lock) {
        map.toMap()
    }

    private inline fun runSyncWriteWithRollback(
        crossinline mutateLocked: () -> (() -> Unit)?,
    ) {
        // CONSTRAINT: Hold ioLock across memory update, disk write, and rollback (ioLock -> lock order)
        // so concurrent sync writes never overwrite newer snapshots or corrupt rollback state.
        synchronized(ioLock) {
            val rollback: (() -> Unit)
            val snap: Map<String, JsonElement>
            val preservedSnap: Map<String, JsonElement>
            synchronized(lock) {
                if (closed) return
                rollback = mutateLocked() ?: return
                dirty = false
                dirtyGeneration++
                pendingFlush?.cancel(false)
                pendingFlush = null
                snap = map.toMap()
                preservedSnap = preservedRawPrivateKeys.toMap()
            }
            try {
                writeSnapshot(snap, preservedSnap)
            } catch (t: Throwable) {
                synchronized(lock) {
                    if (!closed) {
                        rollback()
                    }
                }
                throw t
            }
        }
    }

    override fun set(key: String, value: JsonElement) {
        val k = normalizeKey(key)
        val valueBytes = value.toString().toByteArray(StandardCharsets.UTF_8).size
        require(valueBytes <= maxValueBytes) { "插件存储单值超过上限（$maxValueBytes 字节）" }
        val entryBytes = k.toByteArray(StandardCharsets.UTF_8).size + valueBytes
        if (flushDebounceMs <= 0L) {
            runSyncWriteWithRollback {
                val prevValue = map[k]
                val prevBytes = byteSizes[k] ?: 0
                if (prevValue == null && map.size >= maxKeys) {
                    throw IllegalStateException("插件存储键数量超过上限（$maxKeys）")
                }
                val nextTotal = totalBytes - prevBytes + entryBytes
                if (nextTotal > maxTotalBytes) {
                    throw IllegalStateException("插件存储总容量超过上限（$maxTotalBytes 字节）")
                }
                val oldTotal = totalBytes
                val wasDirty = dirty
                val prevPreserved = preservedRawPrivateKeys.remove(k)
                map[k] = value
                byteSizes[k] = entryBytes
                totalBytes = nextTotal
                return@runSyncWriteWithRollback {
                    if (prevValue == null) {
                        map.remove(k)
                        byteSizes.remove(k)
                    } else {
                        map[k] = prevValue
                        byteSizes[k] = prevBytes
                    }
                    prevPreserved?.let { preservedRawPrivateKeys[k] = it }
                    totalBytes = oldTotal
                    dirty = wasDirty
                }
            }
            return
        }
        synchronized(lock) {
            if (closed) return
            val prevValue = map[k]
            val prevBytes = byteSizes[k] ?: 0
            if (prevValue == null && map.size >= maxKeys) {
                throw IllegalStateException("插件存储键数量超过上限（$maxKeys）")
            }
            val nextTotal = totalBytes - prevBytes + entryBytes
            if (nextTotal > maxTotalBytes) {
                throw IllegalStateException("插件存储总容量超过上限（$maxTotalBytes 字节）")
            }
            preservedRawPrivateKeys.remove(k)
            map[k] = value
            byteSizes[k] = entryBytes
            totalBytes = nextTotal
            markDirtyAndScheduleLocked()
        }
    }

    override fun delete(key: String) {
        val k = normalizeKey(key)
        if (flushDebounceMs <= 0L) {
            runSyncWriteWithRollback {
                val existing = map.remove(k)
                val preserved = preservedRawPrivateKeys.remove(k)
                if (existing == null && preserved == null) return@runSyncWriteWithRollback null
                val prevBytes = byteSizes.remove(k) ?: 0
                val oldTotal = totalBytes
                val wasDirty = dirty
                totalBytes = (totalBytes - prevBytes).coerceAtLeast(0)
                return@runSyncWriteWithRollback {
                    existing?.let { map[k] = it }
                    if (prevBytes > 0) byteSizes[k] = prevBytes
                    preserved?.let { preservedRawPrivateKeys[k] = it }
                    totalBytes = oldTotal
                    dirty = wasDirty
                }
            }
            return
        }
        synchronized(lock) {
            if (closed) return
            val existing = map.remove(k)
            val preserved = preservedRawPrivateKeys.remove(k)
            if (existing == null && preserved == null) return
            val prevBytes = byteSizes.remove(k) ?: 0
            totalBytes = (totalBytes - prevBytes).coerceAtLeast(0)
            markDirtyAndScheduleLocked()
        }
    }

    /** 立即将内存中的脏数据同步落盘。 */
    fun flush() {
        synchronized(ioLock) {
            val snapshot: Map<String, JsonElement>
            val preservedSnap: Map<String, JsonElement>
            val gen: Long
            synchronized(lock) {
                if (closed) return
                pendingFlush?.cancel(false)
                pendingFlush = null
                if (!dirty) return
                snapshot = map.toMap()
                preservedSnap = preservedRawPrivateKeys.toMap()
                gen = dirtyGeneration
            }
            writeSnapshot(snapshot, preservedSnap)
            synchronized(lock) {
                if (dirtyGeneration == gen) {
                    dirty = false
                }
            }
        }
    }

    override fun close() {
        flush()
        synchronized(lock) {
            closed = true
            pendingFlush?.cancel(false)
            pendingFlush = null
        }
    }

    /** 清空内存并安全删除落盘文件，并标记已关闭以防卸载后迟到回调复活磁盘文件。 */
    fun clear() {
        synchronized(ioLock) {
            synchronized(lock) {
                closed = true
                pendingFlush?.cancel(false)
                pendingFlush = null
                map.clear()
                byteSizes.clear()
                preservedRawPrivateKeys.clear()
                totalBytes = 0
                dirty = false
                dirtyGeneration++
            }
            val normFile = storeFile.toAbsolutePath().normalize()
            val normRoot = boundaryRoot.toAbsolutePath().normalize()
            if (!SafeFileOps.isStrictlyWithinBoundary(normFile, normRoot)) return
            if (SafeFileOps.isLinkOrJunction(normFile)) return
            runCatching { Files.deleteIfExists(normFile) }.onFailure { err ->
                AppLog.w("PluginKv", "删除插件存储文件失败（${normFile.fileName}）：${err.message}")
            }
        }
    }

    private fun markDirtyAndScheduleLocked() {
        dirty = true
        dirtyGeneration++
        pendingFlush?.cancel(false)
        pendingFlush = flushScheduler.schedule(
            {
                runCatching { flush() }.onFailure { err ->
                    AppLog.w("PluginKv", "插件存储异步落盘失败（${storeFile.fileName}）：${err.message}")
                }
            },
            flushDebounceMs,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun loadFromDiskLocked(normFile: Path): Boolean {
        if (!Files.exists(normFile, LinkOption.NOFOLLOW_LINKS)) return false
        if (SafeFileOps.isLinkOrJunction(normFile) || !Files.isRegularFile(normFile, LinkOption.NOFOLLOW_LINKS)) {
            AppLog.w("PluginKv", "跳过非常规或链接类型的插件存储文件：${normFile.fileName}")
            return false
        }
        val size = runCatching { Files.size(normFile) }.getOrDefault(0L)
        val maxDiskBytes = maxTotalBytes.toLong() * 4L
        if (size <= 0L || size > maxDiskBytes) {
            if (size > maxDiskBytes) {
                AppLog.w("PluginKv", "插件存储文件超过读取上限，忽略加载：${normFile.fileName}")
            }
            return false
        }
        var needsMigrationFlush = false
        runCatching {
            val raw = Files.readString(normFile, StandardCharsets.UTF_8)
            val obj = json.parseToJsonElement(raw).jsonObject
            val maxCipherChars = maxOf(maxValueBytes.toLong() * 3L, 1024L)
            for ((k, v) in obj) {
                val trimmed = k.trim()
                val keyBytes = trimmed.toByteArray(StandardCharsets.UTF_8).size
                if (trimmed.isEmpty() || keyBytes > 256) continue
                val decodedValue = if (isPrivateKey(trimmed)) {
                    val prim = v as? JsonPrimitive
                    val text = if (prim != null && prim.isString) prim.content else null
                    if (text != null && text.startsWith(DPAPI_PREFIX)) {
                        if (text.length.toLong() > maxCipherChars) {
                            AppLog.w("PluginKv", "跳过超长加密私有键（${normFile.fileName}）")
                            continue
                        }
                        val decoded = runCatching {
                            val cipher = Base64.getDecoder().decode(text.removePrefix(DPAPI_PREFIX))
                            val plainBytes = secretCipher.unprotect(cipher)
                            json.parseToJsonElement(String(plainBytes, StandardCharsets.UTF_8))
                        }.getOrElse { err ->
                            AppLog.w("PluginKv", "解密插件私有键失败，保留磁盘密文不加载（${normFile.fileName}）：${err.message}")
                            if (preservedRawPrivateKeys.size < maxKeys) {
                                preservedRawPrivateKeys[trimmed] = v
                            }
                            continue
                        }
                        decoded
                    } else {
                        if (secretCipher.enabled()) needsMigrationFlush = true
                        v
                    }
                } else {
                    v
                }
                val valueBytes = decodedValue.toString().toByteArray(StandardCharsets.UTF_8).size
                if (valueBytes > maxValueBytes) continue
                val entryBytes = keyBytes + valueBytes
                val prevBytes = byteSizes[trimmed] ?: 0
                if (!map.containsKey(trimmed) && map.size >= maxKeys) break
                val nextTotal = totalBytes - prevBytes + entryBytes
                if (nextTotal > maxTotalBytes) break
                map[trimmed] = decodedValue
                byteSizes[trimmed] = entryBytes
                totalBytes = nextTotal
            }
        }.onFailure { err ->
            AppLog.w("PluginKv", "解析插件存储文件失败，已按空存储恢复（${normFile.fileName}）：${err.message}")
            map.clear()
            byteSizes.clear()
            preservedRawPrivateKeys.clear()
            totalBytes = 0
            needsMigrationFlush = false
        }
        return needsMigrationFlush
    }

    private fun isPrivateKey(key: String): Boolean =
        key.startsWith(PluginHostExecutor.HOST_PRIVATE_KEY_PREFIX)

    private fun writeSnapshot(
        snapshot: Map<String, JsonElement>,
        preserved: Map<String, JsonElement> = emptyMap(),
    ) {
        val persisted = buildMap(snapshot.size + preserved.size) {
            for ((k, v) in preserved) {
                if (k !in snapshot) put(k, v)
            }
            for ((k, v) in snapshot) {
                if (secretCipher.enabled() && isPrivateKey(k)) {
                    // CONSTRAINT: Fail closed if DPAPI encryption fails; never fall back to plaintext on disk.
                    val cipher = secretCipher.protect(v.toString().toByteArray(StandardCharsets.UTF_8))
                    put(k, JsonPrimitive(DPAPI_PREFIX + Base64.getEncoder().encodeToString(cipher)))
                } else {
                    put(k, v)
                }
            }
        }
        SafeFileOps.writeStringAtomically(storeFile, JsonObject(persisted).toString(), boundaryRoot)
    }

    private fun normalizeKey(key: String): String {
        val k = key.trim()
        val keyBytes = k.toByteArray(StandardCharsets.UTF_8).size
        require(k.isNotEmpty() && keyBytes <= 256) { "插件存储键长度非法" }
        return k
    }

    companion object {
        const val DEFAULT_FLUSH_DEBOUNCE_MS: Long = 250L
        private const val DPAPI_PREFIX = "dpapi:v1:"
        internal val WINDOWS_DPAPI_CIPHER = KvSecretCipher(
            enabled = { Win32FfmInterop.isWindows() },
            protect = Win32FfmInterop::dpapiProtectWithFallback,
            unprotect = Win32FfmInterop::dpapiUnprotectWithFallback,
        )
        private val json = Json { ignoreUnknownKeys = true }
        private val flushScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "gamanga-plugin-kv-flush").apply { isDaemon = true }
        }
    }
}
