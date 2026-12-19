@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package app.gamanga.desktop.ui.recommend

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import app.gamanga.desktop.source.BangumiMirrors
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.detail.chooseCoverSaveFile
import app.gamanga.desktop.ui.detail.defaultCoverFileName
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.shell.MenuItemRow
import app.gamanga.desktop.ui.shell.WindowMenu
import app.gamanga.desktop.ui.theme.Tokens
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 封面与人物图的路由。
 *
 * 官方线路与镜像线路的图片路径完全一致（`/r/{宽}/pic/...`），只有域名不同，
 * 所以这里做两件事：统一按需请求 400px 缩略图；把域名换成当前线路的图片域名。
 * 账号快照 / 最近浏览里存的是历史域名，切换线路后靠 [resolve] 纠回来，不必重存。
 */
internal object RecommendImageRouting {
    /** 当前线路的图片域名；官方线路即 `lain.bgm.tv`。 */
    private val targetHost: String
        get() = BangumiMirrors.hostOf(BangumiMirrors.current.image) ?: "lain.bgm.tv"

    /**
     * 判据用**路径**而不是域名白名单。
     *
     * 镜像站会换域名，用户还能自己填一条，白名单永远追不上；但路径结构是全行业照抄官方的
     * （`/pic/cover/…`、`/pic/crt/…`、`/pic/user/…`，可带 `/r/{宽}/` 前缀）。
     * 推荐页渲染的所有图都来自 Bangumi 接口，按路径判定不会误伤其他站。
     */
    private val imagePath = Regex("^/r/\\d+/pic/(cover|crt|user)/.+|^/pic/(cover|crt|user)/.+")
    private fun isBangumiImage(uri: java.net.URI): Boolean = imagePath.matches(uri.rawPath.orEmpty())

    fun thumbnail(url: String): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        if (!isBangumiImage(uri)) return url
        val path = uri.rawPath.replace(Regex("^/r/\\d+/"), "/")
        // 只缩略封面与人物立绘；用户头像（/pic/user/）保持原样。
        if (!path.startsWith("/pic/cover/") && !path.startsWith("/pic/crt/")) return url
        return "${uri.scheme}://${uri.rawAuthority}/r/400$path" + (uri.rawQuery?.let { "?$it" } ?: "")
    }

    /** 把 Bangumi 图片域名统一指向当前线路；已经是目标域名就原样返回。 */
    fun resolve(url: String): String {
        val source = runCatching { java.net.URI(url) }.getOrNull() ?: return url
        if (!isBangumiImage(source)) return url
        val target = targetHost
        if (source.host.equals(target, ignoreCase = true)) return url
        return "https://$target" + source.rawPath + (source.rawQuery?.let { "?$it" } ?: "")
    }

    /** 剥离 `/r/{宽}/` 缩略图前缀以还原 Bangumi 原图路径。 */
    fun original(url: String): String {
        val resolved = resolve(url)
        val uri = runCatching { java.net.URI(resolved) }.getOrNull() ?: return resolved
        if (!isBangumiImage(uri)) return resolved
        val path = uri.rawPath.replace(Regex("^/r/\\d+/"), "/")
        return "${uri.scheme}://${uri.rawAuthority}$path" + (uri.rawQuery?.let { "?$it" } ?: "")
    }
}

/** Directory thumbnails have a separate budget; never evict or downsample reader pages. */
internal object RecommendImageCache {
    const val MAX_SIDE = 384
    const val BUDGET = 64L * 1024 * 1024
    private const val DISK_TTL_MS = 14L * 24 * 60 * 60 * 1000
    private const val DISK_MAX_FILES = 512
    private const val DISK_MAX_BYTES = 96L * 1024 * 1024
    private const val DISK_TRIM_INTERVAL = 16

    /** 仅单测注入隔离目录，生产环境恒为 null。 */
    @Volatile
    internal var overrideDiskDirForTest: File? = null

    private val defaultDiskDir: File by lazy {
        File(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "Gamanga/cache/recommend-thumbs",
        )
    }
    private val hexFormat = HexFormat.of()
    private val diskScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // CONSTRAINT: 单飞下载托管到独立 scope，调用方取消（如预取/离屏）仅退出自身 await，不污染同 URL 的其他等待者。
    private val loadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskWriteCount = AtomicInteger(0)
    private val diskTrimming = AtomicBoolean(false)

    /** 同一张图只发一次请求；不同图并发拉取不设人为上限。 */
    private val inFlight = HashMap<String, Deferred<ImageBitmap?>>()
    private val cache = LinkedHashMap<String, ImageBitmap>(64, .75f, true)
    private var bytes = 0L

    private fun diskDir(createIfMissing: Boolean = false): File =
        (overrideDiskDirForTest ?: defaultDiskDir).also { if (createIfMissing) runCatching { it.mkdirs() } }

    private fun diskFileFor(url: String, createDir: Boolean = false): File {
        val hash = hexFormat.formatHex(
            MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        )
        return File(diskDir(createIfMissing = createDir), "$hash.img")
    }

    private fun readDiskBytes(url: String): ByteArray? = runCatching {
        val file = diskFileFor(url, createDir = false)
        if (!file.isFile || file.length() <= 0L) return@runCatching null
        if (System.currentTimeMillis() - file.lastModified() > DISK_TTL_MS) {
            runCatching { file.delete() }
            return@runCatching null
        }
        file.readBytes().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun writeDiskBytesAsync(url: String, data: ByteArray) {
        if (data.isEmpty()) return
        diskScope.launch {
            runCatching {
                val target = diskFileFor(url, createDir = true)
                val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
                try {
                    tmp.writeBytes(data)
                    try {
                        Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
                if (diskWriteCount.incrementAndGet() % DISK_TRIM_INTERVAL == 0) {
                    trimDiskCache()
                }
            }
        }
    }

    private fun trimDiskCache() {
        if (!diskTrimming.compareAndSet(false, true)) return
        try {
            val dir = diskDir(createIfMissing = false)
            val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".tmp") } ?: return
            var totalSize = files.sumOf { it.length() }
            var remaining = files.size
            if (remaining <= DISK_MAX_FILES && totalSize <= DISK_MAX_BYTES) return
            files.sortBy { it.lastModified() }
            for (file in files) {
                if (remaining <= DISK_MAX_FILES && totalSize <= DISK_MAX_BYTES) break
                val len = file.length()
                if (file.delete()) {
                    remaining--
                    totalSize -= len
                }
            }
        } catch (_: Exception) {
            // 磁盘缓存淘汰异常静默降级，不阻塞图片主加载链路
        } finally {
            diskTrimming.set(false)
        }
    }

    fun peek(url: String): ImageBitmap? = synchronized(cache) { cache[url] }
    /** 切换线路后旧域名解出来的图一律作废。 */
    fun clear() = synchronized(cache) { cache.clear(); bytes = 0L }

    internal fun decode(data: ByteArray): ImageBitmap = decodeScaledBitmap(data, MAX_SIDE)

    internal fun thumbnailSize(width: Int, height: Int): Pair<Int, Int> {
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(width, height))
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    fun prefetch(urls: List<String>, scope: CoroutineScope) {
        for (raw in urls) {
            if (raw.isBlank()) continue
            val routed = RecommendImageRouting.resolve(RecommendImageRouting.thumbnail(raw))
            if (peek(routed) != null) continue
            scope.launch {
                try {
                    load(routed)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // 后台预热异常静默吞掉，可见时由主路径重试
                }
            }
        }
    }

    suspend fun load(url: String): ImageBitmap? {
        peek(url)?.let { return it }
        // 去重：同一 URL 只发一次请求，后来者等同一个结果；不同 URL 并发下载。
        val deferred = synchronized(inFlight) {
            inFlight[url] ?: loadScope.async {
                loadInternal(url)
            }.also { created ->
                inFlight[url] = created
                created.invokeOnCompletion {
                    synchronized(inFlight) {
                        if (inFlight[url] === created) inFlight.remove(url)
                    }
                }
            }
        }
        return deferred.await()
    }

    private suspend fun loadInternal(url: String): ImageBitmap? {
        peek(url)?.let { return it }
        val started = System.nanoTime()
        try {
            val diskBytes = withContext(Dispatchers.IO) { readDiskBytes(url) }
            val diskBitmap = if (diskBytes != null) {
                runCatching { withContext(Dispatchers.Default) { decode(diskBytes) } }.getOrNull().also { decoded ->
                    if (decoded == null) {
                        withContext(Dispatchers.IO) { runCatching { diskFileFor(url, createDir = false).delete() } }
                    }
                }
            } else {
                null
            }
            val bitmap = if (diskBitmap != null) {
                diskBitmap
            } else {
                val networkStarted = System.nanoTime()
                val data = Http.getThumbnailBytes(url)
                val networkMs = (System.nanoTime() - networkStarted) / 1_000_000
                val decodeStarted = System.nanoTime()
                val decoded = withContext(Dispatchers.Default) { decode(data) }
                app.gamanga.desktop.core.AppLog.i(
                    "RecommendImage",
                    "host=${java.net.URI(url).host} networkMs=$networkMs decodeMs=${(System.nanoTime() - decodeStarted) / 1_000_000} bytes=${data.size}",
                )
                writeDiskBytesAsync(url, data)
                decoded
            }
            currentCoroutineContext().ensureActive()
            synchronized(cache) {
                val incoming = bitmap.width.toLong() * bitmap.height * 4
                val target = (BUDGET - incoming).coerceAtLeast(0L)
                val iterator = cache.entries.iterator()
                while (bytes > target && iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.key == url) continue
                    bytes -= entry.value.width.toLong() * entry.value.height * 4
                    iterator.remove()
                }
                cache.put(url, bitmap)?.let { bytes -= it.width.toLong() * it.height * 4 }
                bytes += incoming
            }
            return bitmap
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        } finally {
            if ((System.nanoTime() - started) / 1_000_000 > 5_000) {
                app.gamanga.desktop.core.AppLog.w("RecommendImage", "slow image ${(System.nanoTime() - started) / 1_000_000}ms $url")
            }
        }
    }
}

internal val LocalRecommendImageMenu = staticCompositionLocalOf { false }

@Composable
internal fun RecommendImage(url: String?, description: String?, modifier: Modifier = Modifier, alignment: Alignment = Alignment.Center) {
    val routed = url?.let(RecommendImageRouting::thumbnail)?.let(RecommendImageRouting::resolve)
    var image by remember(routed) { mutableStateOf(routed?.let(RecommendImageCache::peek)) }
    LaunchedEffect(routed) { if (routed != null) image = RecommendImageCache.load(routed) ?: image }
    val menuEnabled = LocalRecommendImageMenu.current && url != null
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    var menu by remember { mutableStateOf<Offset?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(message) { if (message != null) { delay(3000); message = null } }
    Box(modifier.background(Tokens.Color.ImagePlaceholder)
        .onGloballyPositioned { origin = it.localToWindow(Offset.Zero) }
        .then(if (menuEnabled) Modifier.pointerInput(url) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                        menu = origin + event.changes.first().position
                        event.changes.forEach { it.consume() }
                    }
                }
            }
        } else Modifier)) {
        image?.let { Image(it, description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = alignment) }
        menu?.let { anchor -> WindowMenu(anchor, onDismiss = { menu = null }) {
            MenuItemRow("复制图片链接", DockIcons.Picture, false) {
                menu = null
                runCatching {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(url.orEmpty()), null)
                }
                message = "已复制图片链接"
            }
            MenuItemRow("保存图片", DockIcons.Picture, false) {
                menu = null
                val defaultName = defaultCoverFileName(description ?: "图片")
                fun saveTo(target: java.io.File) {
                    if (routed != null) scope.launch {
                        try {
                            val data = Http.getThumbnailBytes(RecommendImageRouting.resolve(url.orEmpty()))
                            withContext(Dispatchers.IO) { target.writeBytes(data) }
                            message = "图片已保存"
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { message = "保存失败，请重试" }
                    }
                }
                if (fileDialog != null) {
                    fileDialog.open(
                        AppFileDialogRequest(
                            mode = AppFileDialogMode.SAVE_FILE,
                            title = "保存推荐图片",
                            confirmText = "保存图片",
                            extensions = setOf("jpg", "jpeg", "png", "webp"),
                            defaultFileName = defaultName,
                            scopeKey = "save-cover",
                            onPickFiles = { files -> files.firstOrNull()?.let(::saveTo) },
                        )
                    )
                } else {
                    chooseCoverSaveFile(defaultName)?.let(::saveTo)
                }
            }
        } }
        message?.let { androidx.compose.material3.Text(it, color = Tokens.Color.TextPrimary,
            modifier = Modifier.align(Alignment.BottomCenter).background(androidx.compose.ui.graphics.Color.White)) }
    }
}

private fun decodeScaledBitmap(data: ByteArray, maxSide: Int): ImageBitmap =
    // CONSTRAINT: 直接由 Skia 一次解码并按需线性缩放，禁止经 ImageIO 二次 PNG 重编码。
    org.jetbrains.skia.Image.makeFromEncoded(data).use { image ->
        val maxDim = maxOf(image.width, image.height)
        if (maxDim <= maxSide) {
            image.toComposeImageBitmap()
        } else {
            val scale = maxSide.toFloat() / maxDim.toFloat()
            val targetW = (image.width * scale).toInt().coerceAtLeast(1)
            val targetH = (image.height * scale).toInt().coerceAtLeast(1)
            org.jetbrains.skia.Surface.makeRasterN32Premul(targetW, targetH).use { surface ->
                surface.canvas.drawImageRect(
                    image,
                    org.jetbrains.skia.Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                    org.jetbrains.skia.Rect.makeWH(targetW.toFloat(), targetH.toFloat()),
                    org.jetbrains.skia.SamplingMode.LINEAR,
                    null,
                    true,
                )
                surface.makeImageSnapshot().use { it.toComposeImageBitmap() }
            }
        }
    }

internal suspend fun loadRecommendPreviewImage(url: String, maxSide: Int = 1600): ImageBitmap? {
    val targetUrl = RecommendImageRouting.original(url)
    return try {
        val data = Http.getThumbnailBytes(targetUrl)
        withContext(Dispatchers.Default) { decodeScaledBitmap(data, maxSide) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Composable
internal fun RecommendImagePreview(url: String, title: String, onDismiss: () -> Unit) {
    val thumbUrl = remember(url) { RecommendImageRouting.resolve(RecommendImageRouting.thumbnail(url)) }
    val origUrl = remember(url) { RecommendImageRouting.original(url) }
    val initialImage = remember(url) { RecommendImageCache.peek(thumbUrl) }
    val request = remember(origUrl, title) {
        app.gamanga.desktop.ui.detail.CoverPreviewRequest(
            displayUrl = origUrl,
            rawCoverUrl = origUrl,
            sourceType = app.gamanga.desktop.model.SourceType.LOCAL,
            title = title,
        )
    }
    app.gamanga.desktop.ui.detail.DetailCoverPreview(
        request = request,
        onDismiss = onDismiss,
        modifier = Modifier.testTag("recommend-image-preview"),
        initialImage = initialImage,
        customLoader = { loadRecommendPreviewImage(url) },
        customSave = { target ->
            try {
                val data = Http.getThumbnailBytes(origUrl)
                withContext(Dispatchers.IO) { target.writeBytes(data) }
                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
        },
        saveDialogTitle = "保存推荐图片",
    )
}
