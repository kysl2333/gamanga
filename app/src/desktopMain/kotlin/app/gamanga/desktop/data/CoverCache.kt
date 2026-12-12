package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.fetchKomgaFallbackCoverBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage
import java.io.File
import java.security.MessageDigest

/**
 * 书架封面的**磁盘缓存**（/ 用户需求「书架封面缓存到本地」）。
 *
 * 为什么不能只靠 [app.gamanga.desktop.ui.ImageCache]：那是**进程内** LRU，重启即空；
 * 而封面的价值恰恰是「断网时书架别变成一片灰块」。所以落盘到
 * `%LOCALAPPDATA%\Gamanga\covers\<sha1(url)>.img`。
 *
 * 扩展名统一 `.img`：Skia 按魔术数字识别真实格式，扩展名不影响解码
 * （和 下载页面的做法一致）。
 */
object CoverCache {

    private val dir: File by lazy {
        File(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "Gamanga/covers"
        ).apply { mkdirs() }
    }

    private fun fileFor(url: String): File {
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$sha1.img")
    }

    /** **同步**查本地缓存（校验文件存在且魔术字节为有效图片，避免历史损坏缓存锁死重试）。 */
    fun localUri(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (url.startsWith("file:") || url.startsWith("cbz:")) return url
        val f = fileFor(url)
        return if (f.isFile && f.length() > 0 && hasValidImageHeader(f)) f.toPath().toUri().toString() else null
    }

    /**
     * 取封面地址：本地有就直接给本地；没有就下载落盘再给本地；失败退回远端地址。
     *
     * 返回 `file:` URI 时 [app.gamanga.desktop.ui.RemoteImage] 会走本地读取，**不再联网**——
     * 这就是断网时书架仍有图的机制。
     */
    suspend fun resolve(url: String?, sourceType: SourceType? = null): String? = withContext(Dispatchers.IO) {
        if (url.isNullOrBlank()) return@withContext url
        if (url.startsWith("file:") || url.startsWith("cbz:")) return@withContext url
        val existing = fileFor(url)
        if (existing.isFile && existing.length() > 0) {
            val valid = hasValidImageHeader(existing) &&
                runCatching { isDecodableImage(existing.readBytes()) }.getOrDefault(false)
            if (valid) {
                return@withContext existing.toPath().toUri().toString()
            }
            // 旧版本可能把非图片错误响应落盘成了 .img，删掉后重新拉取或走 Komga 封面回退
            runCatching { existing.delete() }
        }
        runCatching {
            val headers = if (sourceType == SourceType.COPYMANGA) {
                mapOf("Referer" to "${SourceConfig.baseUrl(SourceType.COPYMANGA).trimEnd('/')}/")
            } else {
                emptyMap()
            }
            val primaryBytes = runCatching { Http.getBytes(url, headers, sourceType = sourceType) }.getOrNull()
            val bytes = when {
                primaryBytes != null && primaryBytes.isNotEmpty() && isDecodableImage(primaryBytes) -> primaryBytes
                sourceType == SourceType.KOMGA || url.contains("/api/v1/series/") ->
                    fetchKomgaFallbackCoverBytes(url, headers)
                else -> null
            }
            if (bytes == null || bytes.isEmpty()) return@runCatching null
            val f = fileFor(url)
            // 先写临时文件再原子改名：避免半截文件被下次当成"已缓存"
            val tmp = File(f.parentFile, f.name + ".part")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(f)) {
                tmp.delete()
                return@runCatching null
            }
            f.toPath().toUri().toString()
        }.onFailure {
            AppLog.w("Cover", "cache failed url=${url.take(80)}", it)
        }.getOrNull() ?: url
    }

    private fun hasValidImageHeader(file: File): Boolean = runCatching {
        val header = ByteArray(12)
        val n = file.inputStream().use { it.read(header) }
        if (n < 4) return@runCatching false
        val b0 = header[0].toInt() and 0xFF
        val b1 = header[1].toInt() and 0xFF
        val b2 = header[2].toInt() and 0xFF
        val b3 = header[3].toInt() and 0xFF
        val isJpeg = b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF
        val isPng = b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
        val isGif = b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38
        val isBmp = b0 == 0x42 && b1 == 0x4D
        val isWebp = n >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            header[8].toInt() == 0x57 && header[9].toInt() == 0x45 &&
            header[10].toInt() == 0x42 && header[11].toInt() == 0x50
        val isIsoBmff = n >= 8 &&
            header[4].toInt() == 0x66 && header[5].toInt() == 0x74 &&
            header[6].toInt() == 0x79 && header[7].toInt() == 0x70
        isJpeg || isPng || isGif || isBmp || isWebp || isIsoBmff
    }.getOrDefault(false)

    private fun isDecodableImage(bytes: ByteArray): Boolean = runCatching {
        SkiaImage.makeFromEncoded(bytes).use { it.width > 0 && it.height > 0 }
    }.getOrDefault(false)

    /**
     * 按引用集合清理不再使用的本地封面缓存文件。
     * 仅删除不在 [activeUrls] 里的远端封面缓存，不影响 `file:` / `cbz:` 本地源与书架/历史仍在引用的封面。
     */
    fun evictIfUnreferenced(candidateUrls: Collection<String?>, activeUrls: Set<String>): Int {
        var removed = 0
        candidateUrls.asSequence()
            .filterNotNull()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("file:") && !it.startsWith("cbz:") }
            .distinct()
            .filterNot { it in activeUrls }
            .forEach { url ->
                val f = fileFor(url)
                if (f.isFile && f.delete()) removed++
            }
        return removed
    }

    /** 汇总当前书架、阅读历史与浏览历史仍在引用的封面 URL，供删除历史时安全回收缓存。 */
    fun collectActiveCoverUrls(
        repository: LibraryRepository,
        browseHistory: BrowseHistoryStore = AppGraph.browseHistory,
    ): Set<String> = buildSet {
        repository.libraryItems.value.forEach { item ->
            item.entry.coverUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        repository.history.value.forEach { entry ->
            entry.coverUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        browseHistory.items.value.forEach { entry ->
            entry.coverUrl?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }

    /** 当前占用：张数 + 总字节（设置页展示用）。 */
    fun usage(): Pair<Int, Long> {
        val files = dir.listFiles() ?: return 0 to 0L
        var n = 0
        var bytes = 0L
        files.forEach { if (it.isFile) { n++; bytes += it.length() } }
        return n to bytes
    }

    /** 清掉本地封面（设置页「清理封面缓存」）。返回删掉的张数。 */
    fun clearAll(): Int {
        val files = dir.listFiles() ?: return 0
        var n = 0
        files.forEach { if (it.delete()) n++ }
        return n
    }
}
