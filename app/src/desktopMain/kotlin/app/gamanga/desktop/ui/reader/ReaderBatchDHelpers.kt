package app.gamanga.desktop.ui.reader

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.source.MediaRoute
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.requestHeaders
import app.gamanga.desktop.source.routeMediaRef
import app.gamanga.desktop.ui.ImageCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** 将进度条归一化比例安全映射到页码索引。 */
internal fun seekPageForFraction(fraction: Float, pageCount: Int): Int {
    if (pageCount <= 1) return 0
    val clamped = fraction.coerceIn(0f, 1f)
    return (clamped * (pageCount - 1) + 0.5f).toInt().coerceIn(0, pageCount - 1)
}

/** 构造安全的 Windows 截图文件名，过滤非法路径字符。 */
internal fun buildScreenshotFileName(
    title: String,
    chapterName: String,
    pageLabel: String,
    ext: String = "png",
): String {
    val clean: (String) -> String = { raw ->
        raw.replace(Regex("""[\\/:*?"<>|,\r\n]+"""), "_").trim().trim('.')
    }
    val safeTitle = clean(title).ifBlank { "Manga" }.take(36)
    val safeChapter = clean(chapterName).ifBlank { "Chapter" }.take(28)
    val safePage = clean(pageLabel).ifBlank { "page" }.take(16)
    val safeExt = ext.lowercase().trimStart('.').ifBlank { "png" }
    return "${safeTitle}_${safeChapter}_P${safePage}.$safeExt"
}

internal fun defaultScreenshotDir(): Path =
    Paths.get(System.getProperty("user.home"), "Pictures", "Gaaa漫画")

internal fun resolveScreenshotDir(repository: app.gamanga.desktop.data.LibraryRepository?): Path {
    val saved = repository?.getPref(app.gamanga.desktop.data.LibraryRepository.PREF_SCREENSHOT_DIR)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { raw -> runCatching { Paths.get(raw).toAbsolutePath().normalize() }.getOrNull() }
    return saved ?: defaultScreenshotDir()
}

/** 将条漫纵向分片无损合成为单张 PNG 字节流。 */
internal fun composeTilesVertically(tiles: List<ImageBitmap>): ByteArray {
    require(tiles.isNotEmpty()) { "tiles must not be empty" }
    val width = tiles.maxOf { it.width }.coerceAtLeast(1)
    val totalHeight = tiles.sumOf { it.height }.coerceAtLeast(1)
    return org.jetbrains.skia.Surface.makeRasterN32Premul(width, totalHeight).use { surface ->
        var y = 0f
        tiles.forEach { tile ->
            val skBmp = tile.asSkiaBitmap()
            org.jetbrains.skia.Image.makeFromBitmap(skBmp).use { img ->
                surface.canvas.drawImage(img, 0f, y)
            }
            y += tile.height.toFloat()
        }
        encodeSurfacePng(surface)
    }
}

/** 将双页跨页图片按视觉左右顺序无损拼接为单张 PNG 字节流。 */
internal fun composeSpreadHorizontally(left: ImageBitmap, right: ImageBitmap): ByteArray {
    val totalWidth = (left.width + right.width).coerceAtLeast(1)
    val maxHeight = maxOf(left.height, right.height).coerceAtLeast(1)
    return org.jetbrains.skia.Surface.makeRasterN32Premul(totalWidth, maxHeight).use { surface ->
        val leftY = (maxHeight - left.height) / 2f
        val rightY = (maxHeight - right.height) / 2f
        org.jetbrains.skia.Image.makeFromBitmap(left.asSkiaBitmap()).use { img ->
            surface.canvas.drawImage(img, 0f, leftY)
        }
        org.jetbrains.skia.Image.makeFromBitmap(right.asSkiaBitmap()).use { img ->
            surface.canvas.drawImage(img, left.width.toFloat(), rightY)
        }
        encodeSurfacePng(surface)
    }
}

private fun encodeSurfacePng(surface: org.jetbrains.skia.Surface): ByteArray =
    surface.makeImageSnapshot().use { snap ->
        snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
            ?: error("PNG encode returned null")
    }

private fun detectImageExtension(bytes: ByteArray): String {
    if (bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
        return "png"
    }
    if (bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() && bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte()) {
        return "webp"
    }
    if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
        return "jpg"
    }
    return "png"
}

private fun uniqueTargetFile(dir: Path, fileName: String): Path {
    val base = fileName.substringBeforeLast('.')
    val ext = fileName.substringAfterLast('.', "png")
    var candidate = dir.resolve(fileName)
    var seq = 1
    while (Files.exists(candidate)) {
        candidate = dir.resolve("${base}_$seq.$ext")
        seq++
    }
    return candidate
}

/**
 * 保存当前阅读页截图：单页优先复用本地原图或 L2 盘缓存字节，双页或分片图无损合成 PNG 落盘。
 */
internal suspend fun saveReaderScreenshot(
    title: String,
    chapterName: String,
    pageLabel: String,
    pages: List<PageImage>,
    rtl: Boolean,
    allowVerticalTiling: Boolean,
    outputDir: Path = defaultScreenshotDir(),
): Result<Path> = try {
    if (pages.isEmpty()) error("当前没有可截图的页面")
    val (bytes, ext) = withContext(Dispatchers.IO) {
        if (pages.size == 1) {
            val page = pages.first()
            val rawBytes = when (val route = routeMediaRef(page.url, page.mediaAccess)) {
                is MediaRoute.LocalFile -> runCatching { Files.readAllBytes(Paths.get(URI(route.uri))) }.getOrNull()
                is MediaRoute.LocalArchive ->
                    runCatching { app.gamanga.desktop.source.LocalArchiveImageReader.readBytes(route.uri) }.getOrNull()
                is MediaRoute.WebDavMedia ->
                    runCatching { app.gamanga.desktop.source.WebDavMediaReader.readBytes(route.uri) }.getOrNull()
                is MediaRoute.HttpUrl -> PageDiskCache.get(route.url, page.requestHeaders())
                is MediaRoute.Rejected -> error("当前页地址不受支持")
            }
            if (rawBytes != null && rawBytes.isNotEmpty()) {
                val isGrgb = rawBytes.size >= 4 &&
                    rawBytes[0] == 'G'.code.toByte() &&
                    rawBytes[1] == 'R'.code.toByte() &&
                    rawBytes[2] == 'G'.code.toByte() &&
                    rawBytes[3] == 'B'.code.toByte()
                if (isGrgb) {
                    val pngBytes = ImageCache.decodeSkiaImage(rawBytes).use { img ->
                        img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                            ?: error("PNG encode returned null")
                    }
                    pngBytes to "png"
                } else {
                    rawBytes to detectImageExtension(rawBytes)
                }
            } else {
                val headers = page.requestHeaders()
                val payload = ImageCache.peekTiles(
                    page.url,
                    headers,
                    maxSide = ImageCache.readerDisplayMaxSideFor(allowVerticalTiling),
                    maxPixels = ImageCache.readerDisplayMaxPixelsFor(allowVerticalTiling),
                    allowVerticalTiling = allowVerticalTiling,
                    mediaAccess = page.mediaAccess,
                ) ?: ImageCache.loadTiles(
                    page.url,
                    headers,
                    foreground = true,
                    maxSide = ImageCache.readerDisplayMaxSideFor(allowVerticalTiling),
                    maxPixels = ImageCache.readerDisplayMaxPixelsFor(allowVerticalTiling),
                    allowVerticalTiling = allowVerticalTiling,
                    mediaAccess = page.mediaAccess,
                ) ?: error("无法获取当前页图像")
                composeTilesVertically(payload.tiles) to "png"
            }
        } else {
            val visualOrder = if (rtl) listOf(pages[1], pages[0]) else listOf(pages[0], pages[1])
            val leftTiles = ImageCache.peekTiles(
                visualOrder[0].url,
                visualOrder[0].requestHeaders(),
                maxSide = ImageCache.readerDisplayMaxSide,
                maxPixels = ImageCache.readerDisplayMaxPixels,
                allowVerticalTiling = false,
                mediaAccess = visualOrder[0].mediaAccess,
            ) ?: ImageCache.loadTiles(
                visualOrder[0].url,
                visualOrder[0].requestHeaders(),
                foreground = true,
                maxSide = ImageCache.readerDisplayMaxSide,
                maxPixels = ImageCache.readerDisplayMaxPixels,
                allowVerticalTiling = false,
                mediaAccess = visualOrder[0].mediaAccess,
            ) ?: error("无法获取左页图像")
            val rightTiles = ImageCache.peekTiles(
                visualOrder[1].url,
                visualOrder[1].requestHeaders(),
                maxSide = ImageCache.readerDisplayMaxSide,
                maxPixels = ImageCache.readerDisplayMaxPixels,
                allowVerticalTiling = false,
                mediaAccess = visualOrder[1].mediaAccess,
            ) ?: ImageCache.loadTiles(
                visualOrder[1].url,
                visualOrder[1].requestHeaders(),
                foreground = true,
                maxSide = ImageCache.readerDisplayMaxSide,
                maxPixels = ImageCache.readerDisplayMaxPixels,
                allowVerticalTiling = false,
                mediaAccess = visualOrder[1].mediaAccess,
            ) ?: error("无法获取右页图像")
            composeSpreadHorizontally(leftTiles.primary, rightTiles.primary) to "png"
        }
    }
    val saved = withContext(Dispatchers.IO) {
        Files.createDirectories(outputDir)
        val fileName = buildScreenshotFileName(title, chapterName, pageLabel, ext)
        val target = uniqueTargetFile(outputDir, fileName)
        Files.write(target, bytes)
        target
    }
    Result.success(saved)
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    Result.failure(t)
}
