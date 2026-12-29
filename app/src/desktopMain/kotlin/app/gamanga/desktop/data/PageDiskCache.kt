package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class DiskCacheEntry(
    val name: String,
    val size: Long,
    val lastModifiedMillis: Long,
)

/**
 * 纯函数 LRU 淘汰决策：总占用超过 [maxBytes] 时按最久未访问排序挑选待删文件名，直达 [targetBytes] 水位。
 */
internal fun selectEvictions(
    entries: List<DiskCacheEntry>,
    maxBytes: Long,
    targetBytes: Long = (maxBytes * 9L) / 10L,
): List<String> {
    if (maxBytes <= 0L) return entries.map { it.name }
    val total = entries.sumOf { it.size.coerceAtLeast(0L) }
    if (total <= maxBytes) return emptyList()
    val safeTarget = targetBytes.coerceIn(0L, maxBytes)
    val sorted = entries.sortedWith(compareBy<DiskCacheEntry> { it.lastModifiedMillis }.thenBy { it.name })
    var remaining = total
    val victims = mutableListOf<String>()
    for (entry in sorted) {
        if (remaining <= safeTarget) break
        victims += entry.name
        remaining -= entry.size.coerceAtLeast(0L)
    }
    return victims
}

/**
 * 在线漫画原图 L2 磁盘 LRU 临时缓存，降低重开章节与往返翻页时的重复网络请求。
 */
object PageDiskCache {

    const val PREF_MAX_MB = "cache.pageDiskMaxMb"
    const val DEFAULT_MAX_MB = 500
    val MAX_MB_OPTIONS: List<Int> = listOf(0, 200, 500, 1024, 2048)

    private const val MARKER_NAME = ".gamanga-page-cache"
    private const val IMAGE_EXT = ".img"

    private val AUTH_HEADER_NAMES = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "x-api-key",
        "api-key",
        "x-auth-token",
        "x-access-token",
        "x-session-token",
        "x-token",
        "x-image-ticket",
    )

    private val AUTH_HEADER_KEYWORDS = listOf(
        "auth",
        "token",
        "cookie",
        "api-key",
        "apikey",
        "secret",
        "ticket",
    )

    private val AUTH_QUERY_PARAM_NAMES = setOf(
        "apikey",
        "api_key",
        "token",
        "access_token",
        "auth",
        "sig",
        "signature",
        "ticket",
        "session",
        "key",
    )

    private fun isAuthHeaderName(normalizedName: String): Boolean =
        normalizedName in AUTH_HEADER_NAMES || AUTH_HEADER_KEYWORDS.any { normalizedName.contains(it) }

    private fun hasAuthQueryParam(url: String): Boolean {
        val rawQuery = runCatching { java.net.URI(url).rawQuery }.getOrNull()
            ?: url.substringAfter('?', "").substringBefore('#').takeIf { url.contains('?') }
            ?: return false
        if (rawQuery.isBlank()) return false
        return rawQuery.split('&').any { pair ->
            val rawKey = pair.substringBefore('=').trim()
            if (rawKey.isEmpty()) return@any false
            val decodedKey = runCatching {
                java.net.URLDecoder.decode(rawKey, Charsets.UTF_8)
            }.getOrDefault(rawKey).trim().lowercase()
            decodedKey in AUTH_QUERY_PARAM_NAMES
        }
    }

    internal data class MediaCacheIdentity(
        val scopeDigest: String,
        val hasAuthContext: Boolean,
        val diskCacheable: Boolean,
        val diskKey: String,
    )

    /**
     * 派生不含凭据原值的媒体缓存身份（供内存池、L2 盘缓存与超分缓存共享）。
     * 携带认证/票据头或查询凭据时禁用跨会话 L2 盘缓存，避免换号或切源后跨会话回显私有图像。
     */
    internal fun deriveMediaCacheIdentity(
        url: String,
        headers: Map<String, String> = emptyMap(),
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
        configFingerprint: String = app.gamanga.desktop.source.Sources.currentConfigFingerprint(),
    ): MediaCacheIdentity {
        val normalized = headers.entries.mapNotNull { (k, v) ->
            val nk = k.trim().lowercase()
            if (nk.isEmpty() || v.isEmpty()) null else nk to v
        }.sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
        val hasAuth = normalized.any { isAuthHeaderName(it.first) } || hasAuthQueryParam(url)
        val effectiveGen = if (isCacheableUrl(url)) generation else 0L
        val effectiveConfigFp = if (isCacheableUrl(url)) configFingerprint else ""
        val scopeDigest = if (normalized.isEmpty()) {
            val cached = emptyHeaderScopeCache
            if (cached != null && cached.gen == effectiveGen && cached.configFp == effectiveConfigFp) {
                cached.digest
            } else {
                val computed = computeScopeDigest(effectiveGen, effectiveConfigFp, normalized)
                emptyHeaderScopeCache = EmptyHeaderScopeEntry(effectiveGen, effectiveConfigFp, computed)
                computed
            }
        } else {
            computeScopeDigest(effectiveGen, effectiveConfigFp, normalized)
        }
        val diskCacheable = !hasAuth && isCacheableUrl(url)
        val diskKey = "v3|c=$effectiveConfigFp|g=$effectiveGen|s=$scopeDigest|$url"
        return MediaCacheIdentity(
            scopeDigest = scopeDigest,
            hasAuthContext = hasAuth,
            diskCacheable = diskCacheable,
            diskKey = diskKey,
        )
    }

    private class EmptyHeaderScopeEntry(
        val gen: Long,
        val configFp: String,
        val digest: String,
    )

    @Volatile
    private var emptyHeaderScopeCache: EmptyHeaderScopeEntry? = null

    private fun computeScopeDigest(
        effectiveGen: Long,
        effectiveConfigFp: String,
        normalized: List<Pair<String, String>>,
    ): String {
        val scopeInput = buildString {
            append("g=").append(effectiveGen)
            if (effectiveConfigFp.isNotEmpty()) {
                append('\n').append("c=").append(effectiveConfigFp)
            }
            normalized.forEach { (k, v) ->
                append('\n').append(k).append('=').append(v)
            }
        }
        return sha256Hex(scopeInput).take(24)
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    private val lock = ReentrantLock()
    private val evictionCondition = lock.newCondition()
    private var trackedDir: Path? = null
    private var estimatedBytes: Long = -1L
    private var indexLoaded: Boolean = false
    private val lruIndex = LinkedHashMap<String, Long>(256, 0.75f, true)
    private val evictingKeys = HashSet<String>()

    @Volatile
    internal var dirOverride: Path? = null

    @Volatile
    internal var deleteFileForTest: ((Path) -> Boolean)? = null

    internal val dirScanCountForTest = java.util.concurrent.atomic.AtomicInteger(0)

    internal fun estimatedBytesForTest(): Long = lock.withLock { estimatedBytes }

    internal fun resetIndexForTest() {
        lock.withLock {
            trackedDir = null
            estimatedBytes = -1L
            indexLoaded = false
            lruIndex.clear()
            evictingKeys.clear()
        }
        dirScanCountForTest.set(0)
    }

    private fun deleteFile(path: Path): Boolean {
        val hook = deleteFileForTest
        return if (hook != null) hook(path) else Files.deleteIfExists(path)
    }

    private fun waitWhileLocked(predicate: () -> Boolean) {
        while (predicate()) {
            try {
                evictionCondition.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
        }
    }

    private fun ensureIndexLoadedLocked(dir: Path) {
        if (trackedDir == dir && indexLoaded && estimatedBytes >= 0L) return
        recalculateBytesLocked(dir)
    }

    private fun recalculateBytesLocked(dir: Path) {
        lruIndex.clear()
        if (!Files.isDirectory(dir)) {
            trackedDir = dir
            estimatedBytes = 0L
            indexLoaded = true
            return
        }
        val scanned = runCatching { scanLocked(dir) }.getOrNull()
        if (scanned != null) {
            val sorted = scanned.sortedWith(compareBy<DiskCacheEntry> { it.lastModifiedMillis }.thenBy { it.name })
            var total = 0L
            for (entry in sorted) {
                val safeSize = entry.size.coerceAtLeast(0L)
                lruIndex[entry.name] = safeSize
                total += safeSize
            }
            trackedDir = dir
            estimatedBytes = total
            indexLoaded = true
        } else {
            trackedDir = null
            estimatedBytes = -1L
            indexLoaded = false
        }
    }

    @Volatile
    private var maxBytes: Long = DEFAULT_MAX_MB * 1024L * 1024L

    fun maxBytes(): Long = maxBytes

    fun setMaxBytes(bytes: Long) {
        maxBytes = bytes.coerceAtLeast(0L)
    }

    fun setMaxMb(mb: Int) {
        maxBytes = mb.coerceAtLeast(0).toLong() * 1024L * 1024L
    }

    private fun rootDir(): Path = dirOverride ?: Paths.get(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Gamanga",
        "page-cache",
    )

    private fun ensureOwnedDir(dir: Path) {
        Files.createDirectories(dir)
        val marker = dir.resolve(MARKER_NAME)
        if (Files.notExists(marker)) {
            Files.writeString(marker, "gamanga-page-cache\n", Charsets.UTF_8)
        }
    }

    private fun isCacheableUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    internal fun keyFileName(cacheKey: String): String = sha256Hex(cacheKey) + IMAGE_EXT

    fun get(url: String): ByteArray? = getByCacheKey(url, url)

    fun get(
        url: String,
        headers: Map<String, String>,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): ByteArray? {
        val id = deriveMediaCacheIdentity(url, headers, generation)
        if (!id.diskCacheable) return null
        return getByCacheKey(url, id.diskKey)
    }

    private const val MAX_ENTRY_BYTES = 64L * 1024L * 1024L
    private const val MTIME_TOUCH_INTERVAL_MS = 5L * 60_000L

    private fun getByCacheKey(url: String, cacheKey: String): ByteArray? {
        val limit = maxBytes
        if (limit <= 0L || !isCacheableUrl(url)) return null
        val dir = rootDir()
        val fileName = keyFileName(cacheKey)
        val target = dir.resolve(fileName)
        if (!Files.isRegularFile(target)) return null
        val fileSize = runCatching { Files.size(target) }.getOrDefault(-1L)
        if (fileSize <= 0L || fileSize > minOf(limit, MAX_ENTRY_BYTES)) {
            if (fileSize == 0L) removeByCacheKey(url, cacheKey)
            return null
        }
        val bytes = runCatching { Files.readAllBytes(target) }.getOrNull() ?: return null
        if (bytes.isEmpty()) {
            removeByCacheKey(url, cacheKey)
            return null
        }
        lock.withLock {
            if (trackedDir == dir && indexLoaded && lruIndex.containsKey(fileName)) {
                lruIndex[fileName]
            }
        }
        // CONSTRAINT: Throttle lastModifiedTime updates so hot page reads do not amplify SSD metadata writes.
        val now = System.currentTimeMillis()
        val mtime = runCatching { Files.getLastModifiedTime(target).toMillis() }.getOrDefault(0L)
        if (now - mtime >= MTIME_TOUCH_INTERVAL_MS) {
            runCatching { Files.setLastModifiedTime(target, FileTime.fromMillis(now)) }
        }
        return bytes
    }

    fun put(url: String, bytes: ByteArray) = putByCacheKey(url, url, bytes)

    fun put(
        url: String,
        headers: Map<String, String>,
        bytes: ByteArray,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ) {
        val id = deriveMediaCacheIdentity(url, headers, generation)
        if (!id.diskCacheable) return
        putByCacheKey(url, id.diskKey, bytes)
    }

    private fun putByCacheKey(url: String, cacheKey: String, bytes: ByteArray) {
        val limit = maxBytes
        if (limit <= 0L || bytes.isEmpty() || bytes.size.toLong() > minOf(limit, MAX_ENTRY_BYTES) || !isCacheableUrl(url)) return
        val dir = rootDir()
        val fileName = keyFileName(cacheKey)
        val target = dir.resolve(fileName)
        val temp = dir.resolve("$fileName.${Thread.currentThread().threadId()}.${System.nanoTime()}.part")
        // CONSTRAINT: Write temp payload outside global lock so disk I/O does not block concurrent cache hits/writes.
        val writeOk = runCatching {
            ensureOwnedDir(dir)
            Files.write(temp, bytes)
            true
        }.onFailure {
            runCatching { Files.deleteIfExists(temp) }
            AppLog.w("PageDiskCache", "write failed: ${it.message}")
        }.getOrDefault(false)
        if (!writeOk) return

        val victimsToDelete: List<Pair<String, Long>> = lock.withLock {
            // Wait outside runCatching so InterruptedException propagates instead of dropping the write silently.
            waitWhileLocked { fileName in evictingKeys }
            runCatching {
                ensureIndexLoadedLocked(dir)
                val indexReady = trackedDir == dir && indexLoaded && estimatedBytes >= 0L
                val prevSize = if (indexReady) lruIndex[fileName] ?: 0L else 0L
                // CONSTRAINT: 原子替换落地，避免并发读取或中断留下半截文件。
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                if (indexReady) {
                    lruIndex[fileName] = bytes.size.toLong()
                    estimatedBytes = (estimatedBytes - prevSize + bytes.size.toLong()).coerceAtLeast(0L)
                    if (estimatedBytes > limit) {
                        planEvictionsLocked(dir, limit)
                    } else {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            }.onFailure {
                runCatching { Files.deleteIfExists(temp) }
                AppLog.w("PageDiskCache", "commit failed: ${it.message}")
            }.getOrDefault(emptyList())
        }
        if (victimsToDelete.isNotEmpty()) {
            deletePlannedVictimsOutsideLock(dir, victimsToDelete)
        }
    }

    fun remove(url: String) = removeByCacheKey(url, url)

    fun remove(
        url: String,
        headers: Map<String, String>,
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ) {
        val id = deriveMediaCacheIdentity(url, headers, generation)
        if (!id.diskCacheable) return
        removeByCacheKey(url, id.diskKey)
    }

    private fun removeByCacheKey(url: String, cacheKey: String) {
        if (!isCacheableUrl(url)) return
        val dir = rootDir()
        val fileName = keyFileName(cacheKey)
        val target = dir.resolve(fileName)
        lock.withLock {
            waitWhileLocked { fileName in evictingKeys }
            val deleted = runCatching { deleteFile(target) }.getOrElse {
                recalculateBytesLocked(dir)
                return@withLock
            }
            if (deleted) {
                if (trackedDir == dir && indexLoaded) {
                    val removedSize = lruIndex.remove(fileName) ?: 0L
                    estimatedBytes = (estimatedBytes - removedSize).coerceAtLeast(0L)
                }
            } else if (Files.exists(target)) {
                recalculateBytesLocked(dir)
            }
        }
    }

    fun usage(): Pair<Int, Long> {
        val dir = rootDir()
        if (!Files.isDirectory(dir)) return 0 to 0L
        return lock.withLock {
            ensureIndexLoadedLocked(dir)
            lruIndex.size to estimatedBytes.coerceAtLeast(0L)
        }
    }

    fun trimToLimit(): Long {
        val dir = rootDir()
        if (!Files.isDirectory(dir)) return 0L
        val victims = lock.withLock {
            ensureIndexLoadedLocked(dir)
            planEvictionsLocked(dir, maxBytes)
        }
        return if (victims.isEmpty()) 0L else deletePlannedVictimsOutsideLock(dir, victims)
    }

    fun clearAll(): Pair<Int, Long> {
        val dir = rootDir()
        return lock.withLock {
            waitWhileLocked { evictingKeys.isNotEmpty() }
            if (!Files.isDirectory(dir)) {
                lruIndex.clear()
                trackedDir = dir
                estimatedBytes = 0L
                indexLoaded = true
                return@withLock 0 to 0L
            }
            if (Files.notExists(dir.resolve(MARKER_NAME))) {
                AppLog.w("PageDiskCache", "skip clearAll: missing ownership marker in $dir")
                return@withLock 0 to 0L
            }
            var count = 0
            var freed = 0L
            var hadDeleteFailure = false
            val listResult = runCatching {
                Files.list(dir).use { stream ->
                    stream.forEach { p ->
                        val name = p.fileName?.toString().orEmpty()
                        if (Files.isRegularFile(p) && (name.endsWith(IMAGE_EXT) || name.endsWith(".part"))) {
                            val size = runCatching { Files.size(p) }.getOrDefault(0L)
                            val deleted = runCatching { deleteFile(p) }.getOrElse {
                                hadDeleteFailure = true
                                false
                            }
                            if (deleted) {
                                if (name.endsWith(IMAGE_EXT)) count++
                                freed += size
                            } else if (Files.exists(p)) {
                                hadDeleteFailure = true
                            }
                        }
                    }
                }
            }
            // CONSTRAINT: 部分删除失败或目录遍历异常时不得将账本归零，必须在同锁下按磁盘实际剩余文件重算或置脏。
            if (listResult.isFailure || hadDeleteFailure) {
                recalculateBytesLocked(dir)
            } else {
                lruIndex.clear()
                trackedDir = dir
                estimatedBytes = 0L
                indexLoaded = true
            }
            count to freed
        }
    }

    private fun scanLocked(dir: Path): List<DiskCacheEntry> {
        dirScanCountForTest.incrementAndGet()
        if (!Files.isDirectory(dir)) return emptyList()
        val list = mutableListOf<DiskCacheEntry>()
        Files.list(dir).use { stream ->
            stream.forEach { p ->
                val name = p.fileName?.toString().orEmpty()
                if (Files.isRegularFile(p) && name.endsWith(IMAGE_EXT)) {
                    val size = runCatching { Files.size(p) }.getOrDefault(0L)
                    val mtime = runCatching { Files.getLastModifiedTime(p).toMillis() }.getOrDefault(0L)
                    list += DiskCacheEntry(name, size, mtime)
                }
            }
        }
        return list
    }

    private fun planEvictionsLocked(dir: Path, limit: Long): List<Pair<String, Long>> {
        if (Files.notExists(dir.resolve(MARKER_NAME))) return emptyList()
        if (limit <= 0L) {
            val all = lruIndex.entries.map { it.key to it.value }
            lruIndex.clear()
            estimatedBytes = 0L
            for ((name, _) in all) evictingKeys.add(name)
            return all
        }
        if (estimatedBytes <= limit) return emptyList()
        val target = ((limit * 9L) / 10L).coerceIn(0L, limit)
        var remaining = estimatedBytes
        val victims = mutableListOf<Pair<String, Long>>()
        val it = lruIndex.entries.iterator()
        while (it.hasNext() && remaining > target) {
            val entry = it.next()
            val name = entry.key
            val size = entry.value.coerceAtLeast(0L)
            it.remove()
            evictingKeys.add(name)
            victims += name to size
            remaining -= size
        }
        estimatedBytes = remaining.coerceAtLeast(0L)
        return victims
    }

    private fun deletePlannedVictimsOutsideLock(dir: Path, victims: List<Pair<String, Long>>): Long {
        var freed = 0L
        var hadDeleteFailure = false
        try {
            // CONSTRAINT: Unlink evicted files outside the global lock so cache hits/writes do not stall on SSD deletes.
            for ((name, size) in victims) {
                val target = dir.resolve(name)
                val deleted = runCatching { deleteFile(target) }.getOrElse {
                    hadDeleteFailure = true
                    false
                }
                if (deleted) {
                    freed += size
                } else if (Files.exists(target)) {
                    hadDeleteFailure = true
                }
            }
        } finally {
            lock.withLock {
                for ((name, _) in victims) {
                    evictingKeys.remove(name)
                }
                if (hadDeleteFailure) {
                    recalculateBytesLocked(dir)
                }
                evictionCondition.signalAll()
            }
        }
        return freed
    }
}
