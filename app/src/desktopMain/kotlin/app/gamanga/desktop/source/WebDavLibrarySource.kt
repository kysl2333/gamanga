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
 * WebDAV 媒体 URI 解析与受限读取器（`webdav-media://<mountId>/<encoded-relative-path>`）。
 *
 * CONSTRAINT: 仅在 [MediaAccess.TRUSTED_LOCAL] 下允许路由，严禁远端网络漫画源注入此协议。
 */
object WebDavMediaReader {
    const val SCHEME_PREFIX = "webdav-media://"
    private const val MAX_IMAGE_BYTES = 48L * 1024L * 1024L
    private val VALID_MOUNT_ID = Regex("^[A-Za-z0-9_-]{4,64}$")

    fun isWebDavMediaUri(raw: String?): Boolean =
        raw?.trim()?.startsWith(SCHEME_PREFIX, ignoreCase = true) == true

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
        val (mountId, relPath) = parseUri(uri)
            ?: throw IllegalArgumentException("无效的 WebDAV 媒体地址")
        val mount = WebDavLibraryStore.findById(mountId)
            ?: throw IllegalStateException("找不到对应的 WebDAV 挂载配置（可能已移除）")
        val normalizedRel = requireWithinMountRoot(mount, relPath)
        return mount.client().download(normalizedRel, maxBytes = MAX_IMAGE_BYTES)
    }
}

/**
 * WebDAV 远端归档文件（CBZ/ZIP/CBR/RAR/7Z/PDF）本地有界 LRU 缓存。
 * 下载后直接交由 [LocalArchiveContainer] 无缝阅读，避免整包驻留内存。
 */
object WebDavArchiveCache {
    private const val MAX_CACHE_BYTES = 1536L * 1024L * 1024L // 1.5 GiB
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
 * WebDAV 挂载书库解析器：将远端目录与归档映射为 `SourceType.LOCAL` 兼容的 ID，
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
            val cachedCoverUrl = WebDavArchiveCache.findCached(mount, relPath)?.let { cached ->
                val inspected = runCatching { LocalArchiveContainer.inspect(cached.toPath()) }.getOrNull()
                inspected?.coverEntry?.let { entry -> LocalArchiveImageReader.buildUri(cached.toPath(), entry) }
            }
            val chapter = SourceChapter(
                id = encodeArchiveChapterId(mountId, relPath),
                name = title,
                index = 0,
                pageCount = 0,
            )
            val manga = SourceManga(
                sourceId = sourceMangaId,
                title = title,
                coverUrl = cachedCoverUrl,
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
                    val inspected = runCatching { LocalArchiveContainer.inspect(cached.toPath()) }.getOrNull()
                    inspected?.coverEntry?.let { entry -> LocalArchiveImageReader.buildUri(cached.toPath(), entry) }
                }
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
            if (nestedArchives.isNotEmpty() && (directImages.isEmpty() || directImages.size <= 2)) {
                val archivePages = ArrayList<PageImage>()
                for (arch in nestedArchives) {
                    val archRel = joinRelativePath(effectiveRel, arch.name)
                    val cached = WebDavArchiveCache.ensureCached(mount, archRel)
                    val inspected = LocalArchiveContainer.inspect(cached.toPath()) ?: continue
                    inspected.orderedImageEntries.forEach { entry ->
                        archivePages += PageImage(
                            url = LocalArchiveImageReader.buildUri(cached.toPath(), entry),
                            mediaAccess = MediaAccess.TRUSTED_LOCAL,
                        )
                    }
                }
                if (archivePages.isNotEmpty()) return archivePages
            }
            return directImages.map { img ->
                PageImage(
                    url = WebDavMediaReader.buildUri(mountId, joinRelativePath(effectiveRel, img.name)),
                    mediaAccess = MediaAccess.TRUSTED_LOCAL,
                )
            }
        }
        val cachedFile = WebDavArchiveCache.ensureCached(mount, relPath)
        val inspected = LocalArchiveContainer.inspect(cachedFile.toPath()) ?: return emptyList()
        return inspected.orderedImageEntries.map { entry ->
            PageImage(
                url = LocalArchiveImageReader.buildUri(cachedFile.toPath(), entry),
                mediaAccess = MediaAccess.TRUSTED_LOCAL,
            )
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
}
