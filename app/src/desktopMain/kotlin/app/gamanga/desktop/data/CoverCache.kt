package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.DECODE_MAX_PIXELS
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.model.decodeTargetSize
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.LocalArchiveImageReader
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.MediaRoute
import app.gamanga.desktop.source.NativeArchiveBridge
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.fetchKomgaFallbackCoverBytes
import app.gamanga.desktop.source.routeMediaRef
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 书架封面的**磁盘缓存**。
 *
 * 与进程内 LRU [app.gamanga.desktop.ui.ImageCache] 互补：进程重启或离线时仍可直接读取落盘缩略图
 * `%LOCALAPPDATA%\Gamanga\covers\<sha1(url)>.img`。
 *
 * 扩展名统一 `.img`：Skia 按魔术数字识别真实格式，扩展名不影响解码。
 */
object CoverCache {

    /** 单张封面已足够小且尺寸不超限时直接原样落盘，免去重编码开销。 */
    private const val PASS_THROUGH_MAX_BYTES = 96 * 1024

    /** 本地 `file:` 封面单文件读取上限，防止异常超大文件触发 OOM。 */
    private const val MAX_LOCAL_COVER_BYTES = 32L * 1024 * 1024
    private const val MARKER_NAME = ".gamanga-covers-cache"
    private const val MAX_VERIFIED_URI_CACHE = 4_096

    /** 缓存失效代际号：防止在途 resolve 落盘后将已被 invalidate/clearAll 删除的 URI 回写进内存缓存。 */
    private val cacheGeneration = AtomicLong(0L)

    /** 仅单测注入隔离目录，生产环境恒为 null。 */
    @Volatile
    internal var overrideDirForTest: File? = null

    /** 单测统计 Skia 封面解码次数，用于断言单次解码不重复全解。 */
    internal val decodeAttemptCountForTest = AtomicLong(0L)

    private val defaultDir: File by lazy {
        File(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "Gamanga/covers"
        ).apply {
            mkdirs()
            ensureMarkerFile(this)
        }
    }

    private val hexFormat = java.util.HexFormat.of()

    private fun ensureMarkerFile(dir: File) {
        runCatching {
            val marker = File(dir, MARKER_NAME)
            if (!marker.exists()) {
                marker.writeText("Gamanga covers cache\n")
            }
        }
    }

    private fun activeDir(createIfMissing: Boolean = false): File =
        (overrideDirForTest ?: defaultDir).also { dir ->
            if (createIfMissing) {
                dir.mkdirs()
                ensureMarkerFile(dir)
            }
        }

    private fun isInsideCacheDir(url: String): Boolean {
        if (!url.startsWith("file:", ignoreCase = true)) return false
        return runCatching {
            val target = Paths.get(URI(url)).toAbsolutePath().normalize()
            val cacheRoot = activeDir().toPath().toAbsolutePath().normalize()
            target.startsWith(cacheRoot)
        }.getOrDefault(false)
    }

    /** 判断封面 URI 是否属于应用受信任的本地封面缓存或自定义封面目录。 */
    internal fun isTrustedLocalCoverUri(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return isInsideCacheDir(url) || CustomCoverStore.isInsideCustomCoverDir(url)
    }

    /**
     * 按来源与路径归属显式推导封面媒体访问级别：
     * 仅 `SourceId.LOCAL` 或位于应用受管封面目录内的 URI 授予 `TRUSTED_LOCAL`，
     * 其余一律限制为 `REMOTE_HTTP_ONLY`。
     */
    fun mediaAccessFor(url: String?, sourceType: SourceId? = null): MediaAccess =
        if (sourceType?.isLocal == true || isTrustedLocalCoverUri(url)) {
            MediaAccess.TRUSTED_LOCAL
        } else {
            MediaAccess.REMOTE_HTTP_ONLY
        }

    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // CONSTRAINT: 限制在线封面并发 HTTP 拉取，本地/缓存压缩按可用逻辑核半数自适应（4~8 路）避免占满前台 UI 核。
    private val httpCoverPermits = Semaphore(8)
    private val coverCompactPermits = Semaphore((Runtime.getRuntime().availableProcessors() / 2).coerceIn(4, 8))
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val verifiedUriLock = Any()
    private val verifiedLocalUriCache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_VERIFIED_URI_CACHE
    }

    private fun getVerifiedUri(key: String): String? = synchronized(verifiedUriLock) { verifiedLocalUriCache[key] }
    private fun putVerifiedUri(key: String, uri: String) { synchronized(verifiedUriLock) { verifiedLocalUriCache[key] = uri } }
    private fun removeVerifiedUri(key: String) { synchronized(verifiedUriLock) { verifiedLocalUriCache.remove(key) } }
    private fun clearVerifiedUris() { synchronized(verifiedUriLock) { verifiedLocalUriCache.clear() } }

    private fun memoryKey(url: String): String = "${activeDir().absolutePath}|$url"

    private fun fileFor(url: String, createDir: Boolean = false): File {
        val sha1 = hexFormat.formatHex(
            MessageDigest.getInstance("SHA-1").digest(url.toByteArray(Charsets.UTF_8))
        )
        return File(activeDir(createIfMissing = createDir), "$sha1.img")
    }

    /**
     * 零磁盘 I/O 内存查询已校验的本地封面 URI（供 UI 组合首帧同步读取，不阻塞 EDT）。
     */
    fun peekLocalUri(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (isInsideCacheDir(url)) return url
        return getVerifiedUri(memoryKey(url))
    }

    /**
     * **同步**查本地 SSD 缩略图缓存（仅做本地单次 stat + 12 字节头校验，不碰 SMB/归档/网络）。
     *
     * 对 `file:` 与 `cbz:` 本地/局域网封面同样命中 SSD 缩略图缓存，重启后历史页与书架秒出图不转圈。
     */
    fun localUri(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (isInsideCacheDir(url)) return url
        val f = fileFor(url)
        val uri = if (f.isFile && f.length() > 0 && hasValidImageHeader(f)) f.toPath().toUri().toString() else null
        val key = memoryKey(url)
        if (uri != null) {
            putVerifiedUri(key, uri)
        } else {
            removeVerifiedUri(key)
        }
        return uri
    }

    /**
     * 取封面地址：本地 SSD 缓存有就直接返回；没有则按来源（HTTP / 本地文件 / 归档与 PDF）
     * 拉取并生成紧凑缩略图原子落盘；失败退回原始地址。
     *
     * 同一 URL 并发调用走单飞去重，且挂在独立 IO 作用域上，单个调用方取消不会连带取消其他等待者。
     */
    suspend fun resolve(
        url: String?,
        sourceType: SourceId? = null,
        forceRefresh: Boolean = false,
        fallbackToRawHttpOnFailure: Boolean = true,
    ): String? = withContext(Dispatchers.IO) {
        if (url.isNullOrBlank()) return@withContext url
        if (isInsideCacheDir(url)) return@withContext url
        val access = mediaAccessFor(url, sourceType)
        val route = routeMediaRef(url, access)
        // CONSTRAINT: 非法或未授权的本地协议（如远端源返回的 file:/cbz:）必须直接拦截返回 null，绝不回落原始地址。
        if (route is MediaRoute.Rejected) return@withContext null
        val existing = fileFor(url, createDir = true)
        if (forceRefresh) {
            removeVerifiedUri(memoryKey(url))
            if (existing.isFile) runCatching { existing.delete() }
        } else if (existing.isFile && existing.length() > 0) {
            if (hasValidImageHeader(existing)) {
                val uri = existing.toPath().toUri().toString()
                putVerifiedUri(memoryKey(url), uri)
                return@withContext uri
            }
            // 旧版本可能把非图片错误响应落盘成了 .img，删掉后重新拉取或走 Komga 封面回退
            removeVerifiedUri(memoryKey(url))
            runCatching { existing.delete() }
        }

        val flightKey = "${memoryKey(url)}|${access.name}"
        if (forceRefresh) {
            // 强制刷新时脱离任何在途失败/陈旧单飞任务，确保发起全新拉取
            inFlight.remove(flightKey)
        }
        var created: Deferred<String?>? = null
        val active = inFlight.computeIfAbsent(flightKey) {
            cacheScope.async(start = CoroutineStart.LAZY) {
                try {
                    resolveAndCacheUncached(url, sourceType, access)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLog.w("Cover", "cache failed url=${Http.sanitizeUrlForLog(url).take(80)}", t)
                    null
                }
            }.also { job ->
                created = job
                job.invokeOnCompletion { inFlight.remove(flightKey, job) }
            }
        }
        if (created === active) {
            active.start()
        }
        // CONSTRAINT: WebDAV/本地归档及关闭回退的在线封面失败时不得回落原始 URI，避免调用方重复发起请求放大 429 限流并拉长转圈。
        active.await() ?: if (!fallbackToRawHttpOnFailure || route is MediaRoute.WebDavMedia || route is MediaRoute.LocalArchive) null else url
    }

    /** 判断封面缓存失败后是否允许回落到原始 URI（排除 WebDAV 与本地归档，避免二次失败读取）。 */
    fun canFallbackToRawUri(url: String?, sourceType: SourceId?): Boolean {
        if (url.isNullOrBlank()) return false
        if (app.gamanga.desktop.source.isHttpOrHttpsUrl(url)) return true
        if (sourceType?.isLocal != true) return false
        val route = routeMediaRef(url, mediaAccessFor(url, sourceType))
        return route !is MediaRoute.WebDavMedia && route !is MediaRoute.LocalArchive
    }

    private suspend fun resolveAndCacheUncached(
        url: String,
        sourceType: SourceId?,
        access: MediaAccess,
    ): String? {
        val gen = cacheGeneration.get()
        val rawBytes: ByteArray? = when (val route = routeMediaRef(url, access)) {
            is MediaRoute.LocalFile -> runCatching {
                val path = Paths.get(URI(route.uri))
                if (Files.isRegularFile(path) && Files.size(path) in 1..MAX_LOCAL_COVER_BYTES) {
                    Files.readAllBytes(path)
                } else {
                    null
                }
            }.getOrNull()

            is MediaRoute.LocalArchive -> runCatching {
                LocalArchiveImageReader.readBytes(route.uri)
            }.getOrNull()

            is MediaRoute.WebDavMedia -> runCatching {
                app.gamanga.desktop.source.WebDavMediaReader.readBytes(route.uri)
            }.getOrNull()

            is MediaRoute.HttpUrl -> {
                val adapter = sourceType?.let { SourceRegistry.adapterOf(it) }
                val baseHeaders = if (sourceType != null && SourceRegistry.capabilitiesOf(sourceType).coverRefererRequired) {
                    val referer = normalizeRefererOrigin(
                        SourceConfig.baseUrl(sourceType).ifBlank { adapter?.mangaWebUrl("").orEmpty() },
                    )
                    if (referer != null) mapOf("Referer" to referer) else emptyMap()
                } else {
                    emptyMap()
                }
                val thumbCfg = if (adapter != null) {
                    try {
                        adapter.thumbnailConfig(route.url)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
                val effectiveUrl = thumbCfg?.url
                    ?.takeIf { it.isNotBlank() }
                    ?.let { (routeMediaRef(it, MediaAccess.REMOTE_HTTP_ONLY) as? MediaRoute.HttpUrl)?.url }
                    ?: route.url
                val pluginHeaders = thumbCfg?.headers.orEmpty()
                val headers = if (pluginHeaders.isEmpty()) baseHeaders else baseHeaders + pluginHeaders
                val primaryBytes = fetchCoverBytes(effectiveUrl, headers, sourceType)
                // CONSTRAINT: 先退出网络信号量再进入压缩信号量，避免 CPU 压缩阻塞并发封面拉取；
                // 先做 O(1) 头嗅探再单次解码压缩，杜绝整图校验 + 压缩的双倍 Skia 解码。
                compactIfValidCover(primaryBytes)?.let { return@resolveAndCacheUncached storeCompactedCover(url, it, gen) }

                val shouldTryRefererFallback = sourceType != null &&
                    sourceType != SourceId.KOMGA &&
                    headers.keys.none { it.equals("Referer", ignoreCase = true) }
                val fallbackBytes = if (shouldTryRefererFallback) {
                    val fallbackReferer = normalizeRefererOrigin(
                        SourceConfig.baseUrl(sourceType).ifBlank { adapter?.mangaWebUrl("").orEmpty() },
                    ) ?: normalizeRefererOrigin(effectiveUrl)
                    fallbackReferer?.let { fetchCoverBytes(effectiveUrl, headers + ("Referer" to it), sourceType) }
                } else {
                    null
                }
                compactIfValidCover(fallbackBytes)?.let { return@resolveAndCacheUncached storeCompactedCover(url, it, gen) }

                val komgaFallbackBytes = if (sourceType == SourceId.KOMGA) {
                    httpCoverPermits.withPermit {
                        fetchKomgaFallbackCoverBytes(effectiveUrl, headers)
                    }
                } else {
                    null
                }
                compactIfValidCover(komgaFallbackBytes)?.let { return@resolveAndCacheUncached storeCompactedCover(url, it, gen) }
                return null
            }

            is MediaRoute.Rejected -> return null
        }
        val bytesToStore = compactIfValidCover(rawBytes) ?: return null
        return storeCompactedCover(url, bytesToStore, gen)
    }

    private suspend fun fetchCoverBytes(
        url: String,
        headers: Map<String, String>,
        sourceType: SourceId?,
    ): ByteArray? = httpCoverPermits.withPermit {
        try {
            Http.getImageBytes(
                url,
                headers,
                sourceType = sourceType,
                isCover = true,
                preferRawRgba = true,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun compactIfValidCover(rawBytes: ByteArray?): ByteArray? {
        if (rawBytes == null || rawBytes.isEmpty() || !looksLikeDecodableImageHeader(rawBytes)) return null
        return coverCompactPermits.withPermit { compactCoverBytes(rawBytes) }
    }

    private fun storeCompactedCover(url: String, bytesToStore: ByteArray, gen: Long): String? {
        if (cacheGeneration.get() != gen) return null
        val f = fileFor(url)
        val tmp = File(f.parentFile, f.name + ".${Thread.currentThread().threadId()}.part")
        return try {
            tmp.writeBytes(bytesToStore)
            if (cacheGeneration.get() != gen) {
                runCatching { tmp.delete() }
                return null
            }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            if (cacheGeneration.get() != gen) {
                runCatching { f.delete() }
                return null
            }
            val uri = f.toPath().toUri().toString()
            if (f.isFile) {
                putVerifiedUri(memoryKey(url), uri)
            }
            uri
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            AppLog.w("Cover", "cache write failed url=${url.take(80)}", t)
            null
        }
    }

    private fun isGrgbRawBytes(bytes: ByteArray): Boolean =
        bytes.size >= 16 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'R'.code.toByte() &&
            bytes[2] == 'G'.code.toByte() &&
            bytes[3] == 'B'.code.toByte()

    private val IMAGE_ISOBMFF_BRANDS = setOf("avif", "avis", "heic", "heix", "hevc", "hevx", "mif1", "msf1")

    private fun isImageIsoBmffHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (bytes[4].toInt() != 0x66 || bytes[5].toInt() != 0x74 ||
            bytes[6].toInt() != 0x79 || bytes[7].toInt() != 0x70
        ) {
            return false
        }
        val brand = String(bytes, 8, 4, Charsets.US_ASCII).lowercase()
        return brand in IMAGE_ISOBMFF_BRANDS
    }

    private fun looksLikeDecodableImageHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 2) return false
        if (isGrgbRawBytes(bytes)) return true
        if (NativeArchiveBridge.isNativeDecodedImageBytes(bytes)) return true
        if (Http.looksLikeImageMagic(bytes)) return true
        return isImageIsoBmffHeader(bytes)
    }

    /**
     * 将超大原图、PDF 渲染出的原始 GRGB 帧或 JXL/AVIF 封面压成紧凑 JPEG 缩略图（长边 <= 512px），
     * 优先走原生单次缩解管线（`fast_image_resize` + 单次编码），不支持时无缝回退至 Skia。
     */
    private fun compactCoverBytes(rawBytes: ByteArray): ByteArray? = runCatching {
        when (
            val native = NativeArchiveBridge.compactCoverImage(
                bytes = rawBytes,
                maxSide = ImageCache.COVER_MAX_SIDE,
                quality = 85,
                passThroughMaxBytes = PASS_THROUGH_MAX_BYTES,
            )
        ) {
            is app.gamanga.desktop.source.NativeCoverCompactResult.Passthrough -> return@runCatching rawBytes
            is app.gamanga.desktop.source.NativeCoverCompactResult.Encoded -> {
                decodeAttemptCountForTest.incrementAndGet()
                return@runCatching native.jpegBytes
            }
            null -> Unit
        }
        decodeAttemptCountForTest.incrementAndGet()
        val isRawGrgb = isGrgbRawBytes(rawBytes)
        val isNativeFormat = NativeArchiveBridge.isNativeDecodedImageBytes(rawBytes)
        ImageCache.decodeSkiaImage(rawBytes).use { img ->
            if (img.width <= 0 || img.height <= 0) return@runCatching null
            val target = decodeTargetSize(
                img.width,
                img.height,
                maxSide = ImageCache.COVER_MAX_SIDE,
                maxPixels = DECODE_MAX_PIXELS,
            )
            if (!isRawGrgb && !isNativeFormat &&
                rawBytes.size <= PASS_THROUGH_MAX_BYTES &&
                target.width == img.width && target.height == img.height
            ) {
                return@runCatching rawBytes
            }
            val encoded: ByteArray? = if (target.width == img.width && target.height == img.height) {
                img.encodeToData(org.jetbrains.skia.EncodedImageFormat.JPEG, 85)?.use { it.bytes }
            } else {
                val sampling = org.jetbrains.skia.FilterMipmap(
                    org.jetbrains.skia.FilterMode.LINEAR,
                    org.jetbrains.skia.MipmapMode.LINEAR,
                )
                org.jetbrains.skia.Surface.makeRasterN32Premul(target.width, target.height).use { surface ->
                    surface.canvas.drawImageRect(
                        img,
                        org.jetbrains.skia.Rect.makeWH(img.width.toFloat(), img.height.toFloat()),
                        org.jetbrains.skia.Rect.makeWH(target.width.toFloat(), target.height.toFloat()),
                        sampling,
                        null,
                        true,
                    )
                    surface.makeImageSnapshot().use { snap ->
                        snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.JPEG, 85)?.use { it.bytes }
                    }
                }
            }
            encoded?.takeIf { it.isNotEmpty() } ?: rawBytes.takeIf { !isRawGrgb }
        }
    }.getOrNull()

    /** 手动刷新详情时使该封面的磁盘缩略图缓存失效（绝不删除任何原始本地文件）。 */
    fun invalidate(url: String?) {
        if (url.isNullOrBlank() || isInsideCacheDir(url)) return
        cacheGeneration.incrementAndGet()
        removeVerifiedUri(memoryKey(url))
        runCatching { fileFor(url).delete() }
    }

    private fun hasValidImageHeader(file: File): Boolean = runCatching {
        val header = ByteArray(16)
        val n = file.inputStream().use { it.read(header) }
        if (n < 2) return@runCatching false
        val slice = if (n == header.size) header else header.copyOf(n)
        Http.looksLikeImageMagic(slice) || isImageIsoBmffHeader(slice)
    }.getOrDefault(false)

    /**
     * 按引用集合清理不再使用的封面缩略图缓存文件。
     * 仅删除 `CoverCache` 目录内不在 [activeUrls] 中的派生 `.img` 文件，绝不触碰任何原始本地漫画文件。
     */
    fun evictIfUnreferenced(candidateUrls: Collection<String?>, activeUrls: Set<String>): Int {
        var removed = 0
        candidateUrls.asSequence()
            .filterNotNull()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isInsideCacheDir(it) }
            .distinct()
            .filterNot { it in activeUrls }
            .forEach { url ->
                cacheGeneration.incrementAndGet()
                removeVerifiedUri(memoryKey(url))
                val f = fileFor(url)
                if (f.isFile && f.delete()) removed++
            }
        return removed
    }

    /**
     * 汇总当前所有仍在消费封面的书目来源所引用的封面 URL：
     * 书架、独立收藏、阅读历史、浏览历史、下载任务/已下载条目与本地书库，
     * 供删除历史时安全回收无引用派生封面缓存。
     */
    fun collectActiveCoverUrls(
        repository: LibraryRepository,
        browseHistory: BrowseHistoryStore? = AppGraph.browseHistory,
        downloadManager: DownloadManager? = null,
    ): Set<String> = buildSet {
        fun addUrl(raw: String?) {
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }

        repository.libraryItems.value.forEach { addUrl(it.entry.coverUrl) }
        repository.shelfItems.value.forEach { addUrl(it.entry.coverUrl) }
        repository.favoriteItems.value.forEach { addUrl(it.entry.coverUrl) }
        val historyCovers = runCatching { repository.historyCoverUrlsSnapshot() }
            .getOrElse { repository.history.value.mapNotNull { it.coverUrl } }
        historyCovers.forEach(::addUrl)
        browseHistory?.items?.value?.forEach { addUrl(it.coverUrl) }

        val localItems = runCatching { repository.localLibraryItemsSnapshot() }
            .getOrElse { repository.localLibraryItems.value }
        localItems.forEach { addUrl(it.shelfItem.entry.coverUrl) }

        val metadata = runCatching { repository.mangaMetadataSnapshot() }
            .getOrElse { repository.mangaMetadata.value }
        downloadManager?.tasks?.value?.values
            ?.asSequence()
            ?.map { it.mangaId }
            ?.distinct()
            ?.forEach { mangaId ->
                addUrl(metadata[mangaId]?.coverUrl ?: repository.coverUrlOf(mangaId))
            }

        // CONSTRAINT: 结合库内全量元数据同步复核收藏与下载标记，防止未入架作品在异步流滞后或未传入 downloadManager 时被误回收。
        metadata.forEach { (mangaId, entry) ->
            val url = entry.coverUrl?.trim()
            if (!url.isNullOrEmpty() && url !in this) {
                if (repository.isFavorite(mangaId) || repository.hasDownloads(mangaId)) {
                    add(url)
                }
            }
        }
    }

    /** 当前占用：张数 + 总字节（设置页展示用）。 */
    fun usage(): Pair<Int, Long> {
        val files = activeDir().listFiles() ?: return 0 to 0L
        var n = 0
        var bytes = 0L
        files.forEach { if (it.isFile) { n++; bytes += it.length() } }
        return n to bytes
    }

    /** 从任意站点 URL 归一提取安全的 `scheme://host[:port]/` 来源头，过滤路径、查询与控制字符。 */
    private fun normalizeRefererOrigin(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() && !Http.hasHeaderControlChars(it) } ?: return null
        return Http.canonicalOriginOf(trimmed)?.let { "$it/" }
    }

    /** 清掉本地封面（设置页「清理封面缓存」）。返回删掉的张数。 */
    fun clearAll(): Int {
        cacheGeneration.incrementAndGet()
        clearVerifiedUris()
        val dir = activeDir()
        val marker = File(dir, MARKER_NAME)
        // CONSTRAINT: Require ownership marker (or default covers dir) and delete only derived `.img` files.
        if (!marker.isFile && dir.toPath().toAbsolutePath().normalize() != defaultDir.toPath().toAbsolutePath().normalize()) {
            AppLog.w("Cover", "clearAll rejected: missing ownership marker in ${dir.absolutePath}")
            return 0
        }
        val files = dir.listFiles() ?: return 0
        var n = 0
        files.forEach { f ->
            if (f.isFile && f.name.endsWith(".img") && f.delete()) n++
        }
        return n
    }
}
