package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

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
        val scopeInput = buildString {
            append("g=").append(effectiveGen)
            if (effectiveConfigFp.isNotEmpty()) {
                append('\n').append("c=").append(effectiveConfigFp)
            }
            normalized.forEach { (k, v) ->
                append('\n').append(k).append('=').append(v)
            }
        }
        val scopeDigest = sha256Hex(scopeInput).take(24)
        val diskCacheable = !hasAuth && isCacheableUrl(url)
        val diskKey = "v3|c=$effectiveConfigFp|g=$effectiveGen|s=$scopeDigest|$url"
        return MediaCacheIdentity(
            scopeDigest = scopeDigest,
            hasAuthContext = hasAuth,
            diskCacheable = diskCacheable,
            diskKey = diskKey,
        )
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private val lock = Any()
    private var trackedDir: Path? = null
    private var estimatedBytes: Long = -1L

    @Volatile
    internal var dirOverride: Path? = null

    @Volatile
    internal var deleteFileForTest: ((Path) -> Boolean)? = null

    internal fun estimatedBytesForTest(): Long = synchronized(lock) { estimatedBytes }

    private fun deleteFile(path: Path): Boolean {
        val hook = deleteFileForTest
        return if (hook != null) hook(path) else Files.deleteIfExists(path)
    }

    private fun recalculateBytesLocked(dir: Path) {
        if (!Files.isDirectory(dir)) {
            trackedDir = dir
            estimatedBytes = 0L
            return
        }
        val scanned = runCatching { scanLocked(dir).sumOf { it.size } }.getOrNull()
        if (scanned != null) {
            trackedDir = dir
            estimatedBytes = scanned
        } else {
            trackedDir = null
            estimatedBytes = -1L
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

    private fun getByCacheKey(url: String, cacheKey: String): ByteArray? {
        if (maxBytes <= 0L || !isCacheableUrl(url)) return null
        val target = rootDir().resolve(keyFileName(cacheKey))
        if (!Files.isRegularFile(target)) return null
        val bytes = runCatching { Files.readAllBytes(target) }.getOrNull() ?: return null
        if (bytes.isEmpty()) {
            runCatching { deleteFile(target) }
            return null
        }
        runCatching {
            Files.setLastModifiedTime(target, FileTime.fromMillis(System.currentTimeMillis()))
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
        if (limit <= 0L || bytes.isEmpty() || bytes.size.toLong() > limit || !isCacheableUrl(url)) return
        val dir = rootDir()
        val fileName = keyFileName(cacheKey)
        val target = dir.resolve(fileName)
        val temp = dir.resolve("$fileName.part")
        synchronized(lock) {
            runCatching {
                ensureOwnedDir(dir)
                if (trackedDir != dir || estimatedBytes < 0L) {
                    trackedDir = dir
                    estimatedBytes = scanLocked(dir).sumOf { it.size }
                }
                val prevSize = if (Files.isRegularFile(target)) {
                    runCatching { Files.size(target) }.getOrDefault(0L)
                } else {
                    0L
                }
                Files.write(temp, bytes)
                // CONSTRAINT: 原子替换落地，避免并发读取或中断留下半截文件。
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
                estimatedBytes = (estimatedBytes - prevSize + bytes.size.toLong()).coerceAtLeast(0L)
                if (estimatedBytes > limit) {
                    trimLocked(dir, limit)
                }
            }.onFailure {
                runCatching { Files.deleteIfExists(temp) }
                AppLog.w("PageDiskCache", "write failed: ${it.message}")
            }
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
        val target = dir.resolve(keyFileName(cacheKey))
        synchronized(lock) {
            val prevSize = if (Files.isRegularFile(target)) {
                runCatching { Files.size(target) }.getOrDefault(0L)
            } else {
                0L
            }
            val deleted = runCatching { deleteFile(target) }.getOrElse {
                recalculateBytesLocked(dir)
                return@synchronized
            }
            if (deleted) {
                if (trackedDir == dir && estimatedBytes >= 0L) {
                    estimatedBytes = (estimatedBytes - prevSize).coerceAtLeast(0L)
                }
            } else if (Files.exists(target)) {
                recalculateBytesLocked(dir)
            }
        }
    }

    fun usage(): Pair<Int, Long> {
        val dir = rootDir()
        if (!Files.isDirectory(dir)) return 0 to 0L
        return synchronized(lock) {
            val entries = scanLocked(dir)
            entries.size to entries.sumOf { it.size }
        }
    }

    fun trimToLimit(): Long {
        val dir = rootDir()
        if (!Files.isDirectory(dir)) return 0L
        return synchronized(lock) { trimLocked(dir, maxBytes) }
    }

    fun clearAll(): Pair<Int, Long> {
        val dir = rootDir()
        return synchronized(lock) {
            if (!Files.isDirectory(dir)) {
                trackedDir = dir
                estimatedBytes = 0L
                return@synchronized 0 to 0L
            }
            if (Files.notExists(dir.resolve(MARKER_NAME))) {
                AppLog.w("PageDiskCache", "skip clearAll: missing ownership marker in $dir")
                return@synchronized 0 to 0L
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
                trackedDir = dir
                estimatedBytes = 0L
            }
            count to freed
        }
    }

    private fun scanLocked(dir: Path): List<DiskCacheEntry> {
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

    private fun trimLocked(dir: Path, limit: Long): Long {
        if (Files.notExists(dir.resolve(MARKER_NAME))) return 0L
        val entries = scanLocked(dir)
        val totalBefore = entries.sumOf { it.size }
        val victims = selectEvictions(entries, limit)
        var freed = 0L
        var hadDeleteFailure = false
        if (victims.isNotEmpty()) {
            val sizeMap = entries.associate { it.name to it.size }
            victims.forEach { name ->
                val target = dir.resolve(name)
                val deleted = runCatching { deleteFile(target) }.getOrElse {
                    hadDeleteFailure = true
                    false
                }
                if (deleted) {
                    freed += sizeMap[name] ?: 0L
                } else if (Files.exists(target)) {
                    hadDeleteFailure = true
                }
            }
        }
        // CONSTRAINT: 每次驱逐后以实扫总量校准内存账本，删除失败时按磁盘实际剩余文件重算，避免 estimatedBytes 永久漂移。
        if (hadDeleteFailure) {
            recalculateBytesLocked(dir)
        } else {
            trackedDir = dir
            estimatedBytes = (totalBefore - freed).coerceAtLeast(0L)
        }
        return freed
    }
}
