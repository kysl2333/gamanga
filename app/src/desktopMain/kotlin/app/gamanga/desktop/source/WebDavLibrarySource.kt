package app.gamanga.desktop.source

import app.gamanga.desktop.core.Win32FfmInterop
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavResource
import app.gamanga.desktop.data.joinRelativePath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** WebDAV 挂载目录在统一 WebDAV 书库中的并入状态。 */
enum class WebDavLibraryMode {
    NONE,
    PARTIAL,
    FULL,
}

internal fun nextWebDavLibraryMode(
    current: WebDavLibraryMode,
    hasImportedItems: Boolean,
): WebDavLibraryMode = when (current) {
    WebDavLibraryMode.NONE -> if (hasImportedItems) WebDavLibraryMode.PARTIAL else WebDavLibraryMode.FULL
    WebDavLibraryMode.PARTIAL -> WebDavLibraryMode.FULL
    WebDavLibraryMode.FULL -> WebDavLibraryMode.NONE
}

/** 已挂载的 WebDAV 书库文件夹配置。密码持久化时使用 DPAPI 加密。 */
data class WebDavMount(
    val id: String = UUID.randomUUID().toString().replace("-", "").take(12),
    val name: String,
    val baseUrl: String,
    val remotePath: String = "",
    val username: String = "",
    val password: String = "",
    val libraryMode: WebDavLibraryMode = WebDavLibraryMode.NONE,
    val createdAt: Long = System.currentTimeMillis(),
) {
    val isVisibleInLibrary: Boolean get() = libraryMode != WebDavLibraryMode.NONE
    val isFullSyncEnabled: Boolean get() = libraryMode == WebDavLibraryMode.FULL

    fun client(): WebDavClient = WebDavClient(
        baseUrl = baseUrl.trim().trimEnd('/'),
        user = username.trim(),
        pass = password,
        dir = joinRelativePath(remotePath),
    )

    fun displayAddress(): String {
        val base = stripUrlUserInfo(baseUrl.trim().trimEnd('/'))
        val rel = joinRelativePath(remotePath)
        return if (rel.isEmpty()) base else "$base/$rel"
    }
}

private fun stripUrlUserInfo(rawUrl: String): String {
    val schemeIdx = rawUrl.indexOf("://")
    if (schemeIdx <= 0) return rawUrl
    val afterScheme = rawUrl.substring(schemeIdx + 3)
    val slashIdx = afterScheme.indexOf('/')
    val authority = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
    val atIdx = authority.lastIndexOf('@')
    if (atIdx < 0) return rawUrl
    val cleanAuthority = authority.substring(atIdx + 1)
    val pathPart = if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
    return "${rawUrl.substring(0, schemeIdx + 3)}$cleanAuthority$pathPart"
}

private data class StoredWebDavMount(
    val id: String,
    val name: String,
    val baseUrl: String,
    val remotePath: String = "",
    val username: String = "",
    val encryptedPassword: String = "",
    val libraryMode: WebDavLibraryMode = WebDavLibraryMode.NONE,
    val createdAt: Long = 0L,
)

/**
 * WebDAV 文件夹挂载配置存储。
 *
 * CONSTRAINT: 键名以 `webdav.` 开头并由 DPAPI 加密密码，确保纯配置 JSON 导出与日志均不泄漏凭据。
 */
object WebDavLibraryStore {
    const val PREF_MOUNTS = "webdav.library.mounts"
    private const val DPAPI_PREFIX = "dpapi:v1:"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val storeLock = Any()

    @Volatile
    private var mountsById: Map<String, WebDavMount> = emptyMap()

    @Volatile
    private var orderedCache: List<WebDavMount> = emptyList()

    private val _mountsFlow = MutableStateFlow<List<WebDavMount>>(emptyList())
    val mountsFlow: StateFlow<List<WebDavMount>> = _mountsFlow.asStateFlow()

    fun load(repository: LibraryRepository): List<WebDavMount> = synchronized(storeLock) {
        val raw = repository.getPref(PREF_MOUNTS)?.trim().orEmpty()
        if (raw.isEmpty()) {
            replaceSnapshotLocked(emptyList())
            return@synchronized emptyList()
        }
        val stored = runCatching {
            val arr = json.parseToJsonElement(raw).jsonArray
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val baseUrl = obj["baseUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (id.isEmpty() || baseUrl.isEmpty()) return@mapNotNull null
                val modeStr = obj["libraryMode"]?.jsonPrimitive?.contentOrNull?.trim()
                val mode = when {
                    !modeStr.isNullOrEmpty() -> runCatching { WebDavLibraryMode.valueOf(modeStr) }
                        .getOrDefault(WebDavLibraryMode.NONE)
                    obj["enabledInLibrary"]?.jsonPrimitive?.booleanOrNull == true -> WebDavLibraryMode.FULL
                    else -> WebDavLibraryMode.NONE
                }
                StoredWebDavMount(
                    id = id,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    baseUrl = baseUrl,
                    remotePath = obj["remotePath"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    username = obj["username"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    encryptedPassword = obj["encryptedPassword"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    libraryMode = mode,
                    createdAt = obj["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                )
            }
        }.getOrElse { emptyList() }
        val mounts = stored.mapNotNull { item ->
            if (item.id.isBlank() || item.baseUrl.isBlank()) return@mapNotNull null
            WebDavMount(
                id = item.id,
                name = item.name.ifBlank { item.baseUrl },
                baseUrl = item.baseUrl.trim().trimEnd('/'),
                remotePath = joinRelativePath(item.remotePath),
                username = item.username.trim(),
                password = decryptPassword(item.encryptedPassword),
                libraryMode = item.libraryMode,
                createdAt = item.createdAt,
            )
        }
        replaceSnapshotLocked(mounts)
        mounts
    }

    fun save(repository: LibraryRepository, mounts: List<WebDavMount>) = synchronized(storeLock) {
        val stored = mounts.map { m ->
            StoredWebDavMount(
                id = m.id,
                name = m.name.trim().ifBlank { m.baseUrl.trim() },
                baseUrl = m.baseUrl.trim().trimEnd('/'),
                remotePath = joinRelativePath(m.remotePath),
                username = m.username.trim(),
                encryptedPassword = encryptPassword(m.password),
                libraryMode = m.libraryMode,
                createdAt = m.createdAt,
            )
        }
        val payload = buildJsonArray {
            stored.forEach { item ->
                add(
                    buildJsonObject {
                        put("id", item.id)
                        put("name", item.name)
                        put("baseUrl", item.baseUrl)
                        put("remotePath", item.remotePath)
                        put("username", item.username)
                        put("encryptedPassword", item.encryptedPassword)
                        put("libraryMode", item.libraryMode.name)
                        put("enabledInLibrary", item.libraryMode == WebDavLibraryMode.FULL)
                        put("createdAt", item.createdAt)
                    },
                )
            }
        }.toString()
        repository.setPref(PREF_MOUNTS, payload)
        replaceSnapshotLocked(mounts)
    }

    fun setLibraryMode(repository: LibraryRepository, mountId: String, mode: WebDavLibraryMode): List<WebDavMount> =
        synchronized(storeLock) {
            val next = load(repository).map { m ->
                if (m.id == mountId) m.copy(libraryMode = mode) else m
            }
            save(repository, next)
            next
        }

    fun markPartialIfNone(repository: LibraryRepository, mountId: String): List<WebDavMount> =
        synchronized(storeLock) {
            val current = load(repository)
            val target = current.firstOrNull { it.id == mountId } ?: return@synchronized current
            if (target.libraryMode != WebDavLibraryMode.NONE) return@synchronized current
            val next = current.map { m ->
                if (m.id == mountId) m.copy(libraryMode = WebDavLibraryMode.PARTIAL) else m
            }
            save(repository, next)
            next
        }

    fun upsert(repository: LibraryRepository, mount: WebDavMount): List<WebDavMount> = synchronized(storeLock) {
        val current = load(repository).toMutableList()
        val idx = current.indexOfFirst { it.id == mount.id }
        if (idx >= 0) current[idx] = mount else current.add(0, mount)
        save(repository, current)
        current
    }

    fun remove(repository: LibraryRepository, mountId: String): List<WebDavMount> = synchronized(storeLock) {
        val next = load(repository).filterNot { it.id == mountId }
        save(repository, next)
        WebDavRemoteArchiveReader.evictMount(mountId)
        next
    }

    fun findById(mountId: String): WebDavMount? = mountsById[mountId]

    fun snapshot(): List<WebDavMount> = orderedCache

    internal fun registerForTest(mount: WebDavMount) = synchronized(storeLock) {
        val next = orderedCache.filterNot { it.id == mount.id } + mount
        replaceSnapshotLocked(next)
    }

    internal fun clearForTest() = synchronized(storeLock) {
        replaceSnapshotLocked(emptyList())
    }

    private fun replaceSnapshotLocked(mounts: List<WebDavMount>) {
        val copy = mounts.toList()
        mountsById = copy.associateBy { it.id }
        orderedCache = copy
        _mountsFlow.value = copy
    }

    private fun encryptPassword(plain: String): String {
        if (plain.isEmpty()) return ""
        val plainBytes = plain.toByteArray(StandardCharsets.UTF_8)
        val protectedBytes = try {
            Win32FfmInterop.dpapiProtectWithFallback(plainBytes)
        } finally {
            plainBytes.fill(0)
        }
        return try {
            DPAPI_PREFIX + Base64.getEncoder().encodeToString(protectedBytes)
        } finally {
            protectedBytes.fill(0)
        }
    }

    private fun decryptPassword(encoded: String): String {
        if (encoded.isBlank()) return ""
        if (!encoded.startsWith(DPAPI_PREFIX)) return ""
        val cipher = runCatching {
            Base64.getDecoder().decode(encoded.removePrefix(DPAPI_PREFIX))
        }.getOrNull() ?: return ""
        val plain = runCatching {
            Win32FfmInterop.dpapiUnprotectWithFallback(cipher)
        }.getOrNull() ?: return ""
        return try {
            String(plain, StandardCharsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    suspend fun testMount(mount: WebDavMount): Result<Int> = app.gamanga.desktop.core.suspendRunCatching {
        val items = mount.client().listResources(mount.remotePath)
        items.size
    }
}

internal fun requireWithinMountRoot(mount: WebDavMount, relativePath: String): String {
    val normalizedRel = joinRelativePath(relativePath)
    val mountRoot = joinRelativePath(mount.remotePath)
    if (mountRoot.isNotEmpty() && normalizedRel != mountRoot && !normalizedRel.startsWith("$mountRoot/")) {
        throw SecurityException("WebDAV 路径越界")
    }
    return normalizedRel
}

/**
 * WebDAV 媒体 URI 解析与受限读取器（`webdav-media://`、`webdav-zip://`、`webdav-pdf://`）。
 *
 * CONSTRAINT: 仅在 [MediaAccess.TRUSTED_LOCAL] 下允许路由，严禁远端网络漫画源注入此协议。
 */
object WebDavMediaReader {
    const val SCHEME_PREFIX = "webdav-media://"
    private const val MAX_IMAGE_BYTES = 48L * 1024L * 1024L
    private val VALID_MOUNT_ID = Regex("^[A-Za-z0-9_-]{4,64}$")

    fun isWebDavMediaUri(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return false
        return trimmed.startsWith(SCHEME_PREFIX, ignoreCase = true) ||
            WebDavRemoteArchiveReader.isRemoteArchiveUri(trimmed)
    }

    fun buildUri(mountId: String, relativePath: String): String {
        val cleanPath = joinRelativePath(relativePath)
        val encoded = cleanPath.split('/')
            .filter { it.isNotBlank() }
            .joinToString("/") { seg ->
                URLEncoder.encode(seg, StandardCharsets.UTF_8).replace("+", "%20")
            }
        return "$SCHEME_PREFIX$mountId/$encoded"
    }

    fun parseUri(uri: String): Pair<String, String>? {
        val trimmed = uri.trim()
        if (!trimmed.startsWith(SCHEME_PREFIX, ignoreCase = true)) return null
        val rest = trimmed.substring(SCHEME_PREFIX.length)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash >= rest.lastIndex) return null
        val mountId = rest.substring(0, slash)
        if (!VALID_MOUNT_ID.matches(mountId)) return null
        val rawPath = rest.substring(slash + 1)
        val decodedSegments = rawPath.split('/')
            .filter { it.isNotBlank() }
            .map { seg ->
                val decoded = runCatching { URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8") }.getOrDefault(seg)
                if (decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) {
                    return null
                }
                decoded
            }
        if (decodedSegments.isEmpty()) return null
        return mountId to decodedSegments.joinToString("/")
    }

    suspend fun readBytes(uri: String): ByteArray {
        if (WebDavRemoteArchiveReader.isRemoteArchiveUri(uri)) {
            return WebDavRemoteArchiveReader.readBytes(uri)
        }
        val (mountId, relPath) = parseUri(uri)
            ?: throw IllegalArgumentException("无效的 WebDAV 媒体地址")
        val mount = WebDavLibraryStore.findById(mountId)
            ?: throw IllegalStateException("找不到对应的 WebDAV 挂载配置（可能已移除）")
        val normalizedRel = requireWithinMountRoot(mount, relPath)
        return mount.client().download(normalizedRel, maxBytes = MAX_IMAGE_BYTES)
    }
}

/**
 * WebDAV 远端归档 HTTP Range 随机直读器（`webdav-zip://` / `webdav-pdf://`）。
 *
 * 经 `gamanga_archive_core.dll` ABI v6 在远端 CBZ/ZIP/PDF 上直接按块随机读取，避免数百 MB 整包预下载。
 * 所有 URI 强制校验 `mountId` 与 [requireWithinMountRoot]，仅在 [MediaAccess.TRUSTED_LOCAL] 下路由。
 */
object WebDavRemoteArchiveReader {
    const val ZIP_SCHEME_PREFIX = "webdav-zip://"
    const val PDF_SCHEME_PREFIX = "webdav-pdf://"
    private const val COVER_MAX_SIDE_PX = 512
    private const val PAGE_MAX_SIDE_PX = 2560
    private const val META_CACHE_TTL_MS = 60_000L
    private const val META_CACHE_MAX_ENTRIES = 128
    private const val RAR_COVER_INITIAL_PREFIX_BYTES = 512L * 1024L
    private const val RAR_COVER_MAX_SCAN_BYTES = 12L * 1024L * 1024L
    private val RAR4_SIGNATURE: ByteArray
        get() = app.gamanga.desktop.data.LocalDirectoryWatcherSession.RAR4_SIGNATURE
    private val RAR4_ENDARC_BYTES = byteArrayOf(0xC4.toByte(), 0x3D, 0x7B, 0x00, 0x40, 0x07, 0x00)
    const val RAR_COVER_SCHEME_PREFIX = "webdav-rar-cover://"
    private val VALID_MOUNT_ID = Regex("^[A-Za-z0-9_-]{4,64}$")

    private enum class RemoteKind { ZIP, PDF, RAR_COVER }

    private data class CachedMeta(
        val meta: app.gamanga.desktop.data.WebDavArchiveMeta?,
        val fetchedAtMs: Long,
    )

    private data class ParsedRemoteRef(
        val kind: RemoteKind,
        val mountId: String,
        val totalLen: Long,
        val etag: String,
        val relPath: String,
        val entryName: String?,
        val pageIndex: Int,
        val maxSidePx: Int,
    )

    private val metaCacheLock = Any()
    private val metaCache = object : LinkedHashMap<String, CachedMeta>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMeta>?): Boolean =
            size > META_CACHE_MAX_ENTRIES
    }
    private val activeSessionKeys = ConcurrentHashMap<String, MutableSet<String>>()

    fun isRemoteArchiveUri(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return false
        return trimmed.startsWith(ZIP_SCHEME_PREFIX, ignoreCase = true) ||
            trimmed.startsWith(PDF_SCHEME_PREFIX, ignoreCase = true) ||
            trimmed.startsWith(RAR_COVER_SCHEME_PREFIX, ignoreCase = true)
    }

    internal fun buildZipUri(
        mountId: String,
        totalLen: Long,
        etag: String?,
        relativePath: String,
        entryName: String,
    ): String {
        val base = buildBaseUri(ZIP_SCHEME_PREFIX, mountId, totalLen, etag, relativePath)
        val encodedEntry = URLEncoder.encode(entryName, StandardCharsets.UTF_8).replace("+", "%20")
        return "$base?entry=$encodedEntry"
    }

    internal fun buildPdfUri(
        mountId: String,
        totalLen: Long,
        etag: String?,
        relativePath: String,
        pageIndex: Int,
        maxSidePx: Int = PAGE_MAX_SIDE_PX,
    ): String {
        val base = buildBaseUri(PDF_SCHEME_PREFIX, mountId, totalLen, etag, relativePath)
        return "$base?page=$pageIndex&max=${maxSidePx.coerceIn(64, 8192)}"
    }

    internal fun buildRarCoverUri(
        mountId: String,
        totalLen: Long,
        etag: String?,
        relativePath: String,
    ): String = "${buildBaseUri(RAR_COVER_SCHEME_PREFIX, mountId, totalLen, etag, relativePath)}?cover=1"

    private fun buildBaseUri(
        schemePrefix: String,
        mountId: String,
        totalLen: Long,
        etag: String?,
        relativePath: String,
    ): String {
        val cleanPath = joinRelativePath(relativePath)
        val encodedEtag = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(etag.orEmpty().toByteArray(StandardCharsets.UTF_8))
            .ifEmpty { "_" }
        val encodedPath = cleanPath.split('/')
            .filter { it.isNotBlank() }
            .joinToString("/") { seg ->
                URLEncoder.encode(seg, StandardCharsets.UTF_8).replace("+", "%20")
            }
        return "$schemePrefix$mountId/$totalLen/$encodedEtag/$encodedPath"
    }

    private fun parseUri(uri: String): ParsedRemoteRef? {
        val trimmed = uri.trim()
        val (kind, prefixLen) = when {
            trimmed.startsWith(ZIP_SCHEME_PREFIX, ignoreCase = true) -> RemoteKind.ZIP to ZIP_SCHEME_PREFIX.length
            trimmed.startsWith(PDF_SCHEME_PREFIX, ignoreCase = true) -> RemoteKind.PDF to PDF_SCHEME_PREFIX.length
            trimmed.startsWith(RAR_COVER_SCHEME_PREFIX, ignoreCase = true) -> RemoteKind.RAR_COVER to RAR_COVER_SCHEME_PREFIX.length
            else -> return null
        }
        val withoutScheme = trimmed.substring(prefixLen)
        val qIdx = withoutScheme.indexOf('?')
        if (qIdx <= 0) return null
        val pathPart = withoutScheme.substring(0, qIdx)
        val queryPart = withoutScheme.substring(qIdx + 1)

        val parts = pathPart.split('/', limit = 4)
        if (parts.size < 4) return null
        val mountId = parts[0]
        if (!VALID_MOUNT_ID.matches(mountId)) return null
        val totalLen = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        val etag = if (parts[2] == "_") {
            ""
        } else {
            runCatching { String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8) }.getOrNull()
                ?: return null
        }
        val relSegments = parts[3].split('/')
            .filter { it.isNotBlank() }
            .map { seg ->
                val decoded = runCatching { URLDecoder.decode(seg.replace("+", "%2B"), "UTF-8") }.getOrNull()
                    ?: return null
                if (decoded == "." || decoded == ".." || decoded.contains('/') || decoded.contains('\\')) {
                    return null
                }
                decoded
            }
        if (relSegments.isEmpty()) return null
        val relPath = relSegments.joinToString("/")

        val params = LinkedHashMap<String, String>()
        queryPart.split('&').forEach { kv ->
            val eq = kv.indexOf('=')
            if (eq > 0 && eq < kv.length) {
                val k = kv.substring(0, eq)
                val v = runCatching {
                    URLDecoder.decode(kv.substring(eq + 1).replace("+", "%2B"), "UTF-8")
                }.getOrNull() ?: return null
                params[k] = v
            }
        }

        return when (kind) {
            RemoteKind.PDF -> {
                val page = params["page"]?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
                val maxSide = params["max"]?.toIntOrNull()?.coerceIn(64, 8192) ?: PAGE_MAX_SIDE_PX
                ParsedRemoteRef(kind, mountId, totalLen, etag, relPath, null, page, maxSide)
            }
            RemoteKind.RAR_COVER -> {
                ParsedRemoteRef(kind, mountId, totalLen, etag, relPath, null, 0, COVER_MAX_SIDE_PX)
            }
            RemoteKind.ZIP -> {
                val entry = params["entry"]?.takeIf { it.isNotBlank() } ?: return null
                if (entry.startsWith('/') || entry.startsWith('\\') ||
                    (entry.length >= 2 && entry[1] == ':' && entry[0].isLetter()) ||
                    entry.split('/', '\\').any { it == ".." }
                ) {
                    return null
                }
                ParsedRemoteRef(kind, mountId, totalLen, etag, relPath, entry, 0, 0)
            }
        }
    }

    private fun sessionKeyFor(mountId: String, relPath: String, etag: String?, totalLen: Long): String {
        val key = "$mountId|$relPath|${etag.orEmpty()}|$totalLen"
        activeSessionKeys.computeIfAbsent(mountId) { ConcurrentHashMap.newKeySet() }.add(key)
        return key
    }

    internal fun evictMount(mountId: String) {
        val keys = activeSessionKeys.remove(mountId).orEmpty()
        keys.forEach { NativeArchiveBridge.remoteArchiveEvict(it) }
        synchronized(metaCacheLock) {
            val prefix = "$mountId|"
            val iter = metaCache.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key.startsWith(prefix)) iter.remove()
            }
        }
    }

    internal fun evictAll() {
        val allKeys = ArrayList<String>()
        activeSessionKeys.keys.forEach { mId ->
            allKeys += activeSessionKeys.remove(mId).orEmpty()
        }
        allKeys.forEach { NativeArchiveBridge.remoteArchiveEvict(it) }
        synchronized(metaCacheLock) { metaCache.clear() }
    }

    private suspend fun getOrProbeMeta(mount: WebDavMount, safeRelPath: String): app.gamanga.desktop.data.WebDavArchiveMeta? {
        val cacheKey = "${mount.id}|$safeRelPath"
        val now = System.currentTimeMillis()
        synchronized(metaCacheLock) {
            val hit = metaCache[cacheKey]
            if (hit != null && now - hit.fetchedAtMs <= META_CACHE_TTL_MS) {
                return hit.meta
            }
        }
        val probed = runCatching { mount.client().probeRangeSupport(safeRelPath) }.getOrNull()
        synchronized(metaCacheLock) {
            metaCache[cacheKey] = CachedMeta(probed, now)
        }
        return probed
    }

    private fun makeFetcher(mount: WebDavMount, safeRelPath: String, expectedEtag: String?): NativeRangeFetcher {
        val client = mount.client()
        return NativeRangeFetcher { offset, length ->
            client.fetchRangeBlocking(safeRelPath, offset, length, expectedEtag)
        }
    }

    suspend fun tryListArchive(
        mount: WebDavMount,
        relativePath: String,
    ): Pair<String?, List<PageImage>>? = withContext(Dispatchers.IO) {
        if (!NativeArchiveBridge.hasRemoteArchiveSymbols()) return@withContext null
        val safeRelPath = runCatching { requireWithinMountRoot(mount, relativePath) }.getOrNull()
            ?: return@withContext null
        val ext = safeRelPath.substringAfterLast('.', "").lowercase()
        val isZipLike = ext == "cbz" || ext == "zip"
        val isPdf = ext == "pdf" && NativeArchiveBridge.isPdfiumReady()
        if (!isZipLike && !isPdf) return@withContext null

        val meta = getOrProbeMeta(mount, safeRelPath) ?: return@withContext null
        if (!meta.acceptRanges || meta.contentLength <= 0L) return@withContext null
        val sKey = sessionKeyFor(mount.id, safeRelPath, meta.etag, meta.contentLength)
        val fetcher = makeFetcher(mount, safeRelPath, meta.etag)

        if (isZipLike) {
            val entries = NativeArchiveBridge.remoteZipList(sKey, meta.contentLength, fetcher)
                ?: return@withContext null
            val imageEntries = entries
                .filter { WebDavLibrarySource.isSupportedImageName(it) }
                .sortedWith { a, b -> naturalCompareWebDav(a, b) }
            if (imageEntries.isEmpty()) return@withContext null
            val pages = imageEntries.map { entry ->
                PageImage(
                    url = buildZipUri(mount.id, meta.contentLength, meta.etag, safeRelPath, entry),
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
            pages.first().url to pages
        } else {
            val inspected = NativeArchiveBridge.remotePdfInspect(sKey, meta.contentLength, fetcher)
                ?: return@withContext null
            if (inspected.pageCount <= 0) return@withContext null
            val coverUrl = buildPdfUri(mount.id, meta.contentLength, meta.etag, safeRelPath, 0, COVER_MAX_SIDE_PX)
            val pages = (0 until inspected.pageCount).map { idx ->
                PageImage(
                    url = buildPdfUri(mount.id, meta.contentLength, meta.etag, safeRelPath, idx, PAGE_MAX_SIDE_PX),
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
            coverUrl to pages
        }
    }

    suspend fun tryBuildRarCoverUri(
        mount: WebDavMount,
        relativePath: String,
    ): String? = withContext(Dispatchers.IO) {
        val safeRelPath = runCatching { requireWithinMountRoot(mount, relativePath) }.getOrNull()
            ?: return@withContext null
        val ext = safeRelPath.substringAfterLast('.', "").lowercase()
        if (ext != "rar" && ext != "cbr") return@withContext null
        val meta = getOrProbeMeta(mount, safeRelPath) ?: return@withContext null
        if (!meta.acceptRanges || meta.contentLength <= RAR4_SIGNATURE.size.toLong()) return@withContext null
        val sig = runCatching {
            mount.client().fetchRangeBlocking(safeRelPath, 0L, RAR4_SIGNATURE.size.toLong(), meta.etag)
        }.getOrNull() ?: return@withContext null
        if (!isRar4Signature(sig)) return@withContext null
        buildRarCoverUri(mount.id, meta.contentLength, meta.etag, safeRelPath)
    }

    suspend fun readBytes(uri: String): ByteArray = withContext(Dispatchers.IO) {
        val ref = parseUri(uri) ?: throw IllegalArgumentException("无效的 WebDAV 远端归档 URI")
        val mount = WebDavLibraryStore.findById(ref.mountId)
            ?: throw IllegalStateException("找不到对应的 WebDAV 挂载配置（可能已移除）")
        val safeRelPath = requireWithinMountRoot(mount, ref.relPath)
        when (ref.kind) {
            RemoteKind.ZIP -> {
                val entry = ref.entryName ?: throw IllegalArgumentException("缺少远端 ZIP 条目名")
                val sKey = sessionKeyFor(mount.id, safeRelPath, ref.etag, ref.totalLen)
                val fetcher = makeFetcher(mount, safeRelPath, ref.etag.ifBlank { null })
                NativeArchiveBridge.remoteZipRead(sKey, ref.totalLen, entry, fetcher)
                    ?: throw IllegalStateException("远端 ZIP 条目 Range 读取失败：$entry")
            }
            RemoteKind.PDF -> {
                val sKey = sessionKeyFor(mount.id, safeRelPath, ref.etag, ref.totalLen)
                val fetcher = makeFetcher(mount, safeRelPath, ref.etag.ifBlank { null })
                val rendered = NativeArchiveBridge.remotePdfRenderRgba(sKey, ref.totalLen, ref.pageIndex, ref.maxSidePx, fetcher)
                    ?: throw IllegalStateException("远端 PDF 第 ${ref.pageIndex + 1} 页 Range 渲染失败")
                NativeArchiveBridge.encodeGrgbRawRgba(rendered.rgbaBytes, rendered.width, rendered.height)
            }
            RemoteKind.RAR_COVER -> {
                val client = mount.client()
                val expectedEtag = ref.etag.ifBlank { null }
                val coverBytes = extractFirstRar4ImageWithRange(ref.totalLen) { offset, len ->
                    client.fetchRangeBlocking(safeRelPath, offset, len, expectedEtag)
                }
                coverBytes ?: throw IllegalStateException("远端 RAR 封面前缀提取失败")
            }
        }
    }

    private fun isRar4Signature(bytes: ByteArray): Boolean =
        app.gamanga.desktop.data.LocalDirectoryWatcherSession.isRar4Signature(bytes)

    private fun readLe16(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readLe32(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)

    /**
     * 通过顺序解析 RAR4 块头穿透任意嵌套文件夹定位首个图片块，仅按需拉取到目标块结束（上限 12 MiB），
     * 并拼接标准 `ENDARC_HEAD` 交由 `junrar` 流式解出完整封面字节。
     */
    internal fun extractFirstRar4ImageWithRange(
        totalLen: Long,
        fetchRange: (offset: Long, length: Long) -> ByteArray,
    ): ByteArray? {
        val scanCap = minOf(totalLen, RAR_COVER_MAX_SCAN_BYTES)
        if (scanCap <= RAR4_SIGNATURE.size.toLong()) return null
        val firstLen = minOf(scanCap, RAR_COVER_INITIAL_PREFIX_BYTES)
        val initial = fetchRange(0L, firstLen)
        if (!isRar4Signature(initial)) return null
        var prefix = initial
        var prefixLen = initial.size

        fun ensureLoaded(neededEnd: Long): Boolean {
            if (neededEnd > scanCap) return false
            val target = neededEnd.toInt()
            if (prefixLen >= target) return true
            val more = fetchRange(prefixLen.toLong(), neededEnd - prefixLen.toLong())
            if (more.isEmpty()) return false
            val newLen = prefixLen + more.size
            if (newLen > prefix.size) {
                val grown = maxOf(prefix.size * 2, newLen)
                prefix = prefix.copyOf(minOf(grown, scanCap.toInt()))
            }
            val copyLen = minOf(more.size, prefix.size - prefixLen)
            System.arraycopy(more, 0, prefix, prefixLen, copyLen)
            prefixLen += copyLen
            return prefixLen >= target
        }

        var pos = RAR4_SIGNATURE.size.toLong()
        while (pos + 7L <= scanCap) {
            if (!ensureLoaded(pos + 7L)) return null
            val off = pos.toInt()
            val headType = prefix[off + 2].toInt() and 0xFF
            val headFlags = readLe16(prefix, off + 3)
            val headSize = readLe16(prefix, off + 5)
            if (headSize < 7) return null
            if (headType == 0x7B) return null // ENDARC_HEAD
            if (headType == 0x73 && (headFlags and 0x0080) != 0) return null // 加密归档头

            val hasAddSize = (headFlags and 0x8000) != 0
            val headerEnd = pos + headSize.toLong()
            if (headerEnd > scanCap) return null
            var addSize = 0L
            if (hasAddSize) {
                if (!ensureLoaded(pos + 11L)) return null
                addSize = readLe32(prefix, off + 7)
            }

            if (headType == 0x74) { // FILE_HEAD
                if (!ensureLoaded(headerEnd)) return null
                val isEncrypted = (headFlags and 0x0004) != 0
                val isDir = (headFlags and 0x00E0) == 0x00E0
                val isLarge = (headFlags and 0x0100) != 0
                val isSplit = (headFlags and 0x0003) != 0
                val nameLen = readLe16(prefix, off + 26)
                val nameOffset = off + if (isLarge) 40 else 32
                val highPack = if (isLarge && off + 36 <= headerEnd.toInt()) readLe32(prefix, off + 32) else 0L
                val packSize = (highPack shl 32) or readLe32(prefix, off + 7)
                if (packSize < 0L) return null
                val blockEnd = headerEnd + packSize
                if (!isDir && !isEncrypted && !isSplit && nameLen > 0 && nameOffset + nameLen <= headerEnd.toInt()) {
                    val rawName = prefix.copyOfRange(nameOffset, nameOffset + nameLen)
                    val nulIdx = rawName.indexOf(0)
                    val stdNameBytes = if (nulIdx >= 0) rawName.copyOfRange(0, nulIdx) else rawName
                    val entryName = String(stdNameBytes, StandardCharsets.ISO_8859_1)
                    if (WebDavLibrarySource.isSupportedImageName(entryName)) {
                        if (blockEnd > scanCap) return null
                        if (!ensureLoaded(blockEnd)) return null
                        return extractFirstRar4ImageFromPrefix(prefix.copyOfRange(0, blockEnd.toInt()))
                    }
                }
                if (blockEnd <= pos || blockEnd > scanCap) return null
                pos = blockEnd
            } else {
                val blockEnd = headerEnd + addSize
                if (blockEnd <= pos || blockEnd > scanCap) return null
                pos = blockEnd
            }
        }
        return null
    }

    internal fun extractFirstRar4ImageFromPrefix(prefixBytes: ByteArray): ByteArray? {
        if (!isRar4Signature(prefixBytes)) return null
        val streamBytes = ByteArray(prefixBytes.size + RAR4_ENDARC_BYTES.size)
        System.arraycopy(prefixBytes, 0, streamBytes, 0, prefixBytes.size)
        System.arraycopy(RAR4_ENDARC_BYTES, 0, streamBytes, prefixBytes.size, RAR4_ENDARC_BYTES.size)
        return runCatching {
            com.github.junrar.Archive(java.io.ByteArrayInputStream(streamBytes)).use { archive ->
                val headers = archive.fileHeaders
                val targetIndex = headers.indexOfFirst { h ->
                    !h.isDirectory && !h.isEncrypted && WebDavLibrarySource.isSupportedImageName(h.fileName)
                }
                if (targetIndex < 0) return@use null
                val targetHeader = headers[targetIndex]
                // CONSTRAINT: 固实 RAR4 的非首文件依赖前序字典；仅在前置未加密文件总解压量 <= 4 MiB 时预热字典。
                if (targetHeader.isSolid && targetIndex > 0) {
                    var warmupBytes = 0L
                    val maxWarmupBytes = 4L * 1024L * 1024L
                    val nullOut = java.io.OutputStream.nullOutputStream()
                    for (i in 0 until targetIndex) {
                        val prev = headers[i]
                        if (prev.isDirectory) continue
                        if (prev.isEncrypted) return@use null
                        val unp = prev.fullUnpackSize
                        if (unp < 0L || warmupBytes + unp > maxWarmupBytes) return@use null
                        warmupBytes += unp
                        archive.extractFile(prev, nullOut)
                    }
                }
                val out = java.io.ByteArrayOutputStream()
                archive.extractFile(targetHeader, out)
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
        }.getOrNull()
    }
}

private fun naturalCompareWebDav(a: String, b: String): Int {
    var ia = 0
    var ib = 0
    while (ia < a.length && ib < b.length) {
        val ca = a[ia]
        val cb = b[ib]
        if (ca.isDigit() && cb.isDigit()) {
            var ea = ia
            while (ea < a.length && a[ea].isDigit()) ea++
            var eb = ib
            while (eb < b.length && b[eb].isDigit()) eb++
            val na = a.substring(ia, ea).trimStart('0')
            val nb = b.substring(ib, eb).trimStart('0')
            val lenCmp = na.length.compareTo(nb.length)
            if (lenCmp != 0) return lenCmp
            val valCmp = na.compareTo(nb)
            if (valCmp != 0) return valCmp
            ia = ea
            ib = eb
        } else {
            val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (cmp != 0) return cmp
            ia++
            ib++
        }
    }
    return a.length.compareTo(b.length)
}

/**
 * WebDAV 远端归档文件（CBZ/ZIP/CBR/RAR/7Z/PDF）本地有界 LRU 缓存。
 * 下载后直接交由 [LocalArchiveContainer] 无缝阅读，避免整包驻留内存。
 */
object WebDavArchiveCache {
    private const val MAX_CACHE_BYTES = 4L * 1024L * 1024L * 1024L // 4 GiB
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val evictionLock = Any()

    @Volatile
    internal var cacheDirOverrideForTest: File? = null

    private fun cacheDir(): File = cacheDirOverrideForTest ?: File(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Gamanga/cache/webdav-archives",
    )

    fun findCached(
        mount: WebDavMount,
        relativePath: String,
        etag: String? = null,
    ): File? {
        val safeRelPath = runCatching { requireWithinMountRoot(mount, relativePath) }.getOrNull() ?: return null
        val key = "${mount.id}|$safeRelPath"
        val dir = cacheDir()
        if (!dir.isDirectory) return null
        val ext = safeRelPath.substringAfterLast('.', "").lowercase()
            .takeIf { it.length in 1..6 && it.all(Char::isLetterOrDigit) }
            ?: "cbz"
        val hash = sha256Hex("$key|${etag.orEmpty()}").take(24)
        val target = File(dir, "$hash.$ext")
        return target.takeIf { it.isFile && it.length() > 0L }
    }

    suspend fun ensureCached(
        mount: WebDavMount,
        relativePath: String,
        etag: String? = null,
    ): File = withContext(Dispatchers.IO) {
        val safeRelPath = requireWithinMountRoot(mount, relativePath)
        val key = "${mount.id}|$safeRelPath"
        val mutex = locks.computeIfAbsent(key) { Mutex() }
        mutex.withLock {
            val dir = cacheDir().apply { mkdirs() }
            val ext = safeRelPath.substringAfterLast('.', "").lowercase()
                .takeIf { it.length in 1..6 && it.all(Char::isLetterOrDigit) }
                ?: "cbz"
            val hash = sha256Hex("$key|${etag.orEmpty()}").take(24)
            val target = File(dir, "$hash.$ext")
            if (target.isFile && target.length() > 0L) {
                target.setLastModified(System.currentTimeMillis())
                return@withLock target
            }
            mount.client().downloadToFile(safeRelPath, target)
            target.setLastModified(System.currentTimeMillis())
            evictIfNeeded(dir, keep = target)
            target
        }
    }

    fun clearAll() {
        WebDavRemoteArchiveReader.evictAll()
        synchronized(evictionLock) {
            val dir = cacheDir()
            if (!dir.isDirectory) return
            val targets = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }.orEmpty()
            for (f in targets) {
                runCatching { LocalArchiveContainer.clearSolidCacheForPath(f.toPath()) }
                runCatching { f.delete() }
            }
        }
    }

    private fun evictIfNeeded(dir: File, keep: File) {
        synchronized(evictionLock) {
            val files = dir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") }
                ?.sortedBy { it.lastModified() }
                ?: return
            var total = files.sumOf { it.length() }
            if (total <= MAX_CACHE_BYTES) return
            for (f in files) {
                if (total <= MAX_CACHE_BYTES) break
                if (f.absolutePath == keep.absolutePath) continue
                val len = f.length()
                // CONSTRAINT: Windows 下淘汰归档前必须先驱逐已打开的 ZIP/PDF/原生归档句柄，否则删除会静默失败。
                runCatching { LocalArchiveContainer.clearSolidCacheForPath(f.toPath()) }
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    total -= len
                }
            }
        }
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/** 远端 WebDAV 文件夹浏览条目（用于本地书库浏览与导入选择）。 */
data class WebDavBrowseEntry(
    val mountId: String,
    val relativePath: String,
    val name: String,
    val isDirectory: Boolean,
    val isArchive: Boolean,
    val isImage: Boolean,
    val sizeBytes: Long,
    val etag: String?,
) {
    val isImportable: Boolean get() = isDirectory || isArchive
    fun toSourceMangaId(): String = WebDavLibrarySource.encodeMangaId(mountId, relativePath)
}

/**
 * WebDAV 挂载书库解析器：将远端目录与归档映射为 `SourceId.LOCAL` 兼容的 ID，
 * 让书架导入、封面加载、章节目录与阅读器无缝复用本地书库管线。
 */
object WebDavLibrarySource {
    private const val PREFIX_MANGA = "wdv_"
    private const val PREFIX_DIR_CHAPTER = "wd_"
    private const val PREFIX_ARCHIVE_CHAPTER = "wz_"

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "avif", "jxl")
    private val ARCHIVE_EXTS = setOf("cbz", "zip", "cbr", "rar", "cb7", "7z", "pdf")

    fun isWebDavMangaId(sourceMangaId: String?): Boolean =
        sourceMangaId?.startsWith(PREFIX_MANGA) == true

    fun isWebDavChapterId(chapterId: String?): Boolean =
        chapterId != null && (chapterId.startsWith(PREFIX_DIR_CHAPTER) || chapterId.startsWith(PREFIX_ARCHIVE_CHAPTER))

    fun encodeMangaId(mountId: String, relativePath: String): String =
        PREFIX_MANGA + encodePayload(mountId, relativePath)

    fun encodeDirChapterId(mountId: String, relativePath: String): String =
        PREFIX_DIR_CHAPTER + encodePayload(mountId, relativePath)

    fun encodeArchiveChapterId(mountId: String, relativePath: String): String =
        PREFIX_ARCHIVE_CHAPTER + encodePayload(mountId, relativePath)

    fun decodeMangaId(sourceMangaId: String): Pair<String, String>? {
        if (!sourceMangaId.startsWith(PREFIX_MANGA)) return null
        return decodePayload(sourceMangaId.removePrefix(PREFIX_MANGA))
    }

    fun decodeChapterId(chapterId: String): Triple<Boolean, String, String>? {
        return when {
            chapterId.startsWith(PREFIX_DIR_CHAPTER) -> {
                val (m, p) = decodePayload(chapterId.removePrefix(PREFIX_DIR_CHAPTER)) ?: return null
                Triple(false, m, p)
            }
            chapterId.startsWith(PREFIX_ARCHIVE_CHAPTER) -> {
                val (m, p) = decodePayload(chapterId.removePrefix(PREFIX_ARCHIVE_CHAPTER)) ?: return null
                Triple(true, m, p)
            }
            else -> null
        }
    }

    private fun encodePayload(mountId: String, relativePath: String): String {
        val norm = joinRelativePath(relativePath)
        return encoder.encodeToString("$mountId\n$norm".toByteArray(StandardCharsets.UTF_8))
    }

    private fun decodePayload(b64: String): Pair<String, String>? {
        val raw = runCatching { String(decoder.decode(b64), StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val nl = raw.indexOf('\n')
        if (nl <= 0) return null
        val mountId = raw.substring(0, nl)
        val relPath = joinRelativePath(raw.substring(nl + 1))
        if (mountId.isBlank()) return null
        return mountId to relPath
    }

    fun isSupportedImageName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS

    fun isSupportedArchiveName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in ARCHIVE_EXTS

    /** 列出挂载点指定子目录的直接条目（目录优先，自然序排列）。 */
    suspend fun browseFolder(mount: WebDavMount, subPath: String = ""): List<WebDavBrowseEntry> {
        val targetPath = joinRelativePath(mount.remotePath, subPath)
        val resources = mount.client().listResources(targetPath)
        return resources
            .filter { res -> res.isDirectory || isSupportedArchiveName(res.name) || isSupportedImageName(res.name) }
            .map { res ->
                WebDavBrowseEntry(
                    mountId = mount.id,
                    relativePath = joinRelativePath(targetPath, res.name),
                    name = res.name,
                    isDirectory = res.isDirectory,
                    isArchive = !res.isDirectory && isSupportedArchiveName(res.name),
                    isImage = !res.isDirectory && isSupportedImageName(res.name),
                    sizeBytes = res.sizeBytes,
                    etag = res.etag,
                )
            }
            .sortedWith(
                compareByDescending<WebDavBrowseEntry> { it.isDirectory }
                    .thenComparator { a, b -> naturalCompareWebDav(a.name, b.name) }
            )
    }

    /** 将选中的远端条目构建为可直接入库的 [SourceManga]。 */
    suspend fun inspectEntryAsManga(mount: WebDavMount, entry: WebDavBrowseEntry): Pair<SourceManga, List<SourceChapter>> {
        val details = loadDetails(entry.toSourceMangaId(), throwOnError = true)
        val fallbackTitle = if (entry.isArchive) entry.name.substringBeforeLast('.') else entry.name
        val manga = details.manga ?: SourceManga(
            sourceId = entry.toSourceMangaId(),
            title = fallbackTitle.ifBlank { entry.name },
            coverUrl = null,
            description = "WebDAV · ${mount.name}",
        )
        return manga to details.chapters
    }

    suspend fun detail(sourceMangaId: String): SourceManga? = loadDetails(sourceMangaId).manga

    suspend fun chapters(sourceMangaId: String): List<SourceChapter> = loadDetails(sourceMangaId).chapters

    suspend fun loadDetails(sourceMangaId: String, throwOnError: Boolean = false): SourceDetails {
        val (mountId, rawRelPath) = decodeMangaId(sourceMangaId) ?: return SourceDetails(null, emptyList())
        val mount = WebDavLibraryStore.findById(mountId) ?: return SourceDetails(null, emptyList())
        val relPath = requireWithinMountRoot(mount, rawRelPath)
        val rawName = relPath.substringAfterLast('/').ifBlank { mount.name }
        val isArchiveTarget = isSupportedArchiveName(rawName)

        if (isArchiveTarget) {
            val title = rawName.substringBeforeLast('.').ifBlank { rawName }
            val localCachedCover = WebDavArchiveCache.findCached(mount, relPath)?.let { cached ->
                val coverEntry = runCatching { LocalArchiveContainer.inspectCoverEntry(cached.toPath()) }.getOrNull()
                coverEntry?.let { entry -> LocalArchiveImageReader.buildUri(cached.toPath(), entry) }
            }
            val remoteListed = if (localCachedCover == null) {
                app.gamanga.desktop.core.suspendRunCatching {
                    WebDavRemoteArchiveReader.tryListArchive(mount, relPath)
                }.getOrNull()
            } else {
                null
            }
            val coverUrl = localCachedCover ?: remoteListed?.first ?: app.gamanga.desktop.core.suspendRunCatching {
                WebDavRemoteArchiveReader.tryBuildRarCoverUri(mount, relPath)
            }.getOrNull()
            val pageCount = remoteListed?.second?.size ?: 0
            val chapter = SourceChapter(
                id = encodeArchiveChapterId(mountId, relPath),
                name = title,
                index = 0,
                pageCount = pageCount,
            )
            val manga = SourceManga(
                sourceId = sourceMangaId,
                title = title,
                coverUrl = coverUrl,
                description = "WebDAV · ${mount.name}",
            )
            return SourceDetails(manga, listOf(chapter), chaptersComplete = true)
        }

        val penetrated = penetrateSingleSubdir(mount, relPath, maxDepth = 2, throwOnError = throwOnError)
            ?: return SourceDetails(null, emptyList())
        val effectiveRelPath = penetrated.first
        val resources = penetrated.second
        val subDirs = resources.filter { it.isDirectory }.sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
        val archives = resources.filter { !it.isDirectory && isSupportedArchiveName(it.name) }
            .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
        val images = resources.filter { !it.isDirectory && isSupportedImageName(it.name) }
            .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }

        val coverImage = images.firstOrNull { it.name.substringBeforeLast('.').equals("cover", ignoreCase = true) }
            ?: images.firstOrNull()
        var coverUrl = coverImage?.let { WebDavMediaReader.buildUri(mountId, joinRelativePath(effectiveRelPath, it.name)) }

        val chapters = mutableListOf<SourceChapter>()
        if (subDirs.isNotEmpty() || archives.isNotEmpty()) {
            val combined = mutableListOf<Pair<String, SourceChapter>>()
            subDirs.forEach { d ->
                val subRel = joinRelativePath(effectiveRelPath, d.name)
                combined += d.name to SourceChapter(
                    id = encodeDirChapterId(mountId, subRel),
                    name = d.name,
                    index = 0,
                    pageCount = 0,
                )
            }
            archives.forEach { a ->
                val subRel = joinRelativePath(effectiveRelPath, a.name)
                val label = a.name.substringBeforeLast('.').ifBlank { a.name }
                combined += a.name to SourceChapter(
                    id = encodeArchiveChapterId(mountId, subRel),
                    name = label,
                    index = 0,
                    pageCount = 0,
                )
            }
            combined.sortWith { a, b -> naturalCompareWebDav(a.first, b.first) }
            combined.forEachIndexed { idx, (_, ch) -> chapters += ch.copy(index = idx) }
            if (coverUrl == null && subDirs.isNotEmpty()) {
                val firstSubRel = joinRelativePath(effectiveRelPath, subDirs.first().name)
                val firstSubPenetrated = penetrateSingleSubdir(mount, firstSubRel, maxDepth = 2, throwOnError = false)
                if (firstSubPenetrated != null) {
                    val (coverDirRel, coverDirResources) = firstSubPenetrated
                    val firstSubImg = coverDirResources
                        .filter { !it.isDirectory && isSupportedImageName(it.name) }
                        .minWithOrNull { a, b -> naturalCompareWebDav(a.name, b.name) }
                    if (firstSubImg != null) {
                        coverUrl = WebDavMediaReader.buildUri(mountId, joinRelativePath(coverDirRel, firstSubImg.name))
                    }
                }
            }
            if (coverUrl == null && archives.isNotEmpty()) {
                val firstArchiveRel = joinRelativePath(effectiveRelPath, archives.first().name)
                coverUrl = WebDavArchiveCache.findCached(mount, firstArchiveRel)?.let { cached ->
                    val coverEntry = runCatching { LocalArchiveContainer.inspectCoverEntry(cached.toPath()) }.getOrNull()
                    coverEntry?.let { entry -> LocalArchiveImageReader.buildUri(cached.toPath(), entry) }
                } ?: app.gamanga.desktop.core.suspendRunCatching {
                    WebDavRemoteArchiveReader.tryListArchive(mount, firstArchiveRel)?.first
                }.getOrNull() ?: app.gamanga.desktop.core.suspendRunCatching {
                    WebDavRemoteArchiveReader.tryBuildRarCoverUri(mount, firstArchiveRel)
                }.getOrNull()
            }
        } else if (images.isNotEmpty()) {
            chapters += SourceChapter(
                id = encodeDirChapterId(mountId, effectiveRelPath),
                name = rawName.ifBlank { "第 1 话" },
                index = 0,
                pageCount = images.size,
            )
        }

        val manga = SourceManga(
            sourceId = sourceMangaId,
            title = rawName,
            coverUrl = coverUrl,
            description = "WebDAV · ${mount.name}",
        )
        return SourceDetails(manga, chapters, chaptersComplete = chapters.isNotEmpty())
    }

    fun mountIdOf(sourceMangaId: String?): String? = sourceMangaId?.let { decodeMangaId(it)?.first }

    fun displayAddressForManga(sourceMangaId: String?): String? {
        val (mountId, relPath) = sourceMangaId?.let(::decodeMangaId) ?: return null
        val mount = WebDavLibraryStore.findById(mountId) ?: return null
        val base = stripUrlUserInfo(mount.baseUrl.trim().trimEnd('/'))
        val clean = joinRelativePath(relPath)
        return if (clean.isEmpty()) base else "$base/$clean"
    }

    data class WebDavSyncReport(
        val syncedMounts: Int,
        val importedCount: Int,
        val failedMounts: List<Pair<String, String>>,
    )

    suspend fun syncEnabledMounts(
        repository: LibraryRepository,
        mounts: List<WebDavMount> = WebDavLibraryStore.load(repository),
    ): WebDavSyncReport = withContext(Dispatchers.IO) {
        val fullMounts = mounts.filter { it.libraryMode == WebDavLibraryMode.FULL }
        if (fullMounts.isEmpty()) return@withContext WebDavSyncReport(0, 0, emptyList())
        val existingBySourceId = repository.localLibraryItems.value.associateBy { it.shelfItem.entry.sourceMangaId }
        val semaphore = Semaphore(4)
        var synced = 0
        var imported = 0
        val failed = ArrayList<Pair<String, String>>()
        for (mount in fullMounts) {
            try {
                val entries = browseFolder(mount, "").filter { it.isImportable }
                val inspected = coroutineScope {
                    entries.map { entry ->
                        async {
                            semaphore.withPermit {
                                entry.name to app.gamanga.desktop.core.suspendRunCatching {
                                    inspectEntryAsManga(mount, entry)
                                }
                            }
                        }
                    }.awaitAll()
                }
                for ((entryName, outcome) in inspected) {
                    val pair = outcome.getOrElse { err ->
                        failed += "${mount.name}/$entryName" to (err.message ?: "读取失败")
                        continue
                    }
                    val (manga, chapters) = pair
                    if (chapters.isEmpty()) continue
                    val existing = existingBySourceId[manga.sourceId]
                    repository.importToLocalLibrary(
                        manga = manga,
                        chapters = chapters,
                        addToShelf = existing?.inShelf ?: false,
                        addedAt = existing?.addedAt ?: System.currentTimeMillis(),
                    )
                    imported++
                }
                synced++
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                failed += mount.name to (err.message ?: "同步失败")
            }
        }
        WebDavSyncReport(syncedMounts = synced, importedCount = imported, failedMounts = failed)
    }

    private suspend fun penetrateSingleSubdir(
        mount: WebDavMount,
        startRelPath: String,
        maxDepth: Int = 2,
        throwOnError: Boolean = false,
    ): Pair<String, List<WebDavResource>>? {
        var effectiveRelPath = startRelPath
        var resources = if (throwOnError) {
            mount.client().listResources(effectiveRelPath)
        } else {
            app.gamanga.desktop.core.suspendRunCatching { mount.client().listResources(effectiveRelPath) }.getOrNull()
                ?: return null
        }
        for (depth in 0 until maxDepth) {
            val dirs = resources.filter { it.isDirectory }
            val hasArchives = resources.any { !it.isDirectory && isSupportedArchiveName(it.name) }
            val imageCount = resources.count { !it.isDirectory && isSupportedImageName(it.name) }
            if (dirs.size != 1 || hasArchives || imageCount > 2) break
            val nextRel = joinRelativePath(effectiveRelPath, dirs.first().name)
            val nested = if (throwOnError) {
                mount.client().listResources(nextRel)
            } else {
                app.gamanga.desktop.core.suspendRunCatching { mount.client().listResources(nextRel) }.getOrNull()
            }
            if (nested.isNullOrEmpty()) break
            effectiveRelPath = nextRel
            resources = nested
        }
        return effectiveRelPath to resources
    }

    suspend fun pages(chapterId: String): List<PageImage> {
        val (isArchive, mountId, rawRelPath) = decodeChapterId(chapterId) ?: return emptyList()
        val mount = WebDavLibraryStore.findById(mountId) ?: return emptyList()
        val relPath = requireWithinMountRoot(mount, rawRelPath)
        if (!isArchive) {
            val (effectiveRel, resources) = penetrateSingleSubdir(mount, relPath, maxDepth = 2, throwOnError = false)
                ?: return emptyList()
            val directImages = resources
                .filter { !it.isDirectory && isSupportedImageName(it.name) }
                .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
            val nestedArchives = resources
                .filter { !it.isDirectory && isSupportedArchiveName(it.name) }
                .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
            val subDirs = resources
                .filter { it.isDirectory }
                .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
            if (nestedArchives.isNotEmpty() && directImages.size <= 2) {
                val archiveRels = nestedArchives.map { joinRelativePath(effectiveRel, it.name) }
                val archivePages = loadWebDavArchivePagesParallel(mount, archiveRels)
                if (archivePages.isNotEmpty()) return archivePages
            }
            if (directImages.size <= 2 && subDirs.isNotEmpty()) {
                val deepPages = collectWebDavPagesUpToDepth(mount, effectiveRel, subDirs, remainingDepth = 2)
                if (deepPages.isNotEmpty()) return deepPages
            }
            return directImages.map { img ->
                PageImage(
                    url = WebDavMediaReader.buildUri(mountId, joinRelativePath(effectiveRel, img.name)),
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
        }
        val cachedExisting = WebDavArchiveCache.findCached(mount, relPath)
        if (cachedExisting != null) {
            val inspected = LocalArchiveContainer.inspect(cachedExisting.toPath()) ?: return emptyList()
            return inspected.orderedImageEntries.map { entry ->
                PageImage(
                    url = LocalArchiveImageReader.buildUri(cachedExisting.toPath(), entry),
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
        }
        val remotePages = app.gamanga.desktop.core.suspendRunCatching {
            WebDavRemoteArchiveReader.tryListArchive(mount, relPath)?.second
        }.getOrNull()
        if (!remotePages.isNullOrEmpty()) return remotePages
        val cachedFile = WebDavArchiveCache.ensureCached(mount, relPath)
        val inspected = LocalArchiveContainer.inspect(cachedFile.toPath()) ?: return emptyList()
        return inspected.orderedImageEntries.map { entry ->
            PageImage(
                url = LocalArchiveImageReader.buildUri(cachedFile.toPath(), entry),
                mediaAccess = MediaAccess.TRUSTED_LOCAL,
            )
        }
    }

    private data class ListedWebDavSubdir(
        val childRel: String,
        val imgs: List<WebDavResource>,
        val archs: List<WebDavResource>,
        val nestedDirs: List<WebDavResource>,
    )

    private suspend fun collectWebDavPagesUpToDepth(
        mount: WebDavMount,
        baseRel: String,
        dirs: List<WebDavResource>,
        remainingDepth: Int,
    ): List<PageImage> {
        if (remainingDepth <= 0 || dirs.isEmpty()) return emptyList()
        val listedDirs = ArrayList<ListedWebDavSubdir>(dirs.size)
        val archiveRels = ArrayList<String>()
        for (dir in dirs) {
            val childRel = joinRelativePath(baseRel, dir.name)
            val childRes = app.gamanga.desktop.core.suspendRunCatching { mount.client().listResources(childRel) }
                .getOrNull() ?: continue
            val imgs = childRes
                .filter { !it.isDirectory && isSupportedImageName(it.name) }
                .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
            val archs = childRes
                .filter { !it.isDirectory && isSupportedArchiveName(it.name) }
                .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
            val nestedDirs = childRes
                .filter { it.isDirectory }
                .sortedWith { a, b -> naturalCompareWebDav(a.name, b.name) }
            archs.forEach { arch ->
                archiveRels += joinRelativePath(childRel, arch.name)
            }
            listedDirs += ListedWebDavSubdir(childRel, imgs, archs, nestedDirs)
        }
        val archivePagesByRel = if (archiveRels.isNotEmpty()) {
            loadWebDavArchivePagesMap(mount, archiveRels)
        } else {
            emptyMap()
        }
        val collected = ArrayList<PageImage>()
        for (entry in listedDirs) {
            if (entry.archs.isNotEmpty()) {
                val archPages = entry.archs.flatMap { arch ->
                    archivePagesByRel[joinRelativePath(entry.childRel, arch.name)].orEmpty()
                }
                if (archPages.isNotEmpty()) {
                    collected += archPages
                    continue
                }
            }
            entry.imgs.forEach { img ->
                collected += PageImage(
                    url = WebDavMediaReader.buildUri(mount.id, joinRelativePath(entry.childRel, img.name)),
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
            if (remainingDepth > 1 && entry.imgs.size <= 2 && entry.archs.isEmpty() && entry.nestedDirs.isNotEmpty()) {
                collected += collectWebDavPagesUpToDepth(mount, entry.childRel, entry.nestedDirs, remainingDepth - 1)
            }
        }
        return collected
    }

    private suspend fun loadWebDavArchivePagesParallel(
        mount: WebDavMount,
        archiveRels: List<String>,
    ): List<PageImage> {
        val byRel = loadWebDavArchivePagesMap(mount, archiveRels)
        return archiveRels.flatMap { byRel[it].orEmpty() }
    }

    private suspend fun loadWebDavArchivePagesMap(
        mount: WebDavMount,
        archiveRels: List<String>,
    ): Map<String, List<PageImage>> {
        val semaphore = Semaphore(3)
        return coroutineScope {
            archiveRels.distinct().map { archRel ->
                async {
                    archRel to semaphore.withPermit {
                        try {
                            val existing = WebDavArchiveCache.findCached(mount, archRel)
                            if (existing == null) {
                                val remotePages = app.gamanga.desktop.core.suspendRunCatching {
                                    WebDavRemoteArchiveReader.tryListArchive(mount, archRel)?.second
                                }.getOrNull()
                                if (!remotePages.isNullOrEmpty()) return@withPermit remotePages
                            }
                            val cached = existing ?: WebDavArchiveCache.ensureCached(mount, archRel)
                            val inspected = LocalArchiveContainer.inspect(cached.toPath()) ?: return@withPermit emptyList()
                            inspected.orderedImageEntries.map { entry ->
                                PageImage(
                                    url = LocalArchiveImageReader.buildUri(cached.toPath(), entry),
                                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                                )
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            app.gamanga.desktop.core.AppLog.w("WebDav", "archive page load failed rel=$archRel", t)
                            emptyList()
                        }
                    }
                }
            }.awaitAll().toMap()
        }
    }
}
