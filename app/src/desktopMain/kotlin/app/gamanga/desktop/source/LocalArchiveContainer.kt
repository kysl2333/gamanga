package app.gamanga.desktop.source

import app.gamanga.desktop.model.READER_DISPLAY_MAX_SIDE
import com.github.junrar.Archive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.RandomAccessReadBufferedFile
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.w3c.dom.Element
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.nameWithoutExtension

internal enum class LocalContainerFormat {
    ZIP,
    RAR,
    SEVEN_Z,
    PDF,
    EPUB,
}

internal data class LocalContainerInspection(
    val format: LocalContainerFormat,
    val orderedImageEntries: List<String>,
    val meta: ComicInfoMeta? = null,
    val coverEntry: String? = null,
    val preserveOrder: Boolean = false,
)

internal fun containerFormatOf(path: Path): LocalContainerFormat? {
    if (!path.isRegularFile()) return null
    return when (path.extension.lowercase()) {
        "cbz", "zip" -> LocalContainerFormat.ZIP
        "cbr", "rar" -> LocalContainerFormat.RAR
        "cb7", "7z" -> LocalContainerFormat.SEVEN_Z
        "pdf" -> LocalContainerFormat.PDF
        "epub" -> LocalContainerFormat.EPUB
        else -> null
    }
}

/**
 * 统一本地归档/电子书流式读取后端（ZIP/CBZ、RAR/CBR(含RAR5)、7Z/CB7、PDF、EPUB）。
 *
 * CONSTRAINT: 严禁在磁盘生成临时解压目录；所有容器均按需流式读取，并及时关闭文件句柄，
 * 避免 Windows 锁住源文件导致重命名、迁移或移入回收站失败。
 */
internal object LocalArchiveContainer {

    private const val PDF_ENTRY_PREFIX = "page:"
    private const val PDF_HANDLE_LRU_MAX = 2
    private const val ZIP_HANDLE_LRU_MAX = 3
    private const val ZIP_IDLE_TTL_MS = 15_000L
    private const val SOLID_CACHE_BUDGET_BYTES = 48L * 1024 * 1024
    private const val SOLID_LOOKAHEAD_COUNT = 6
    private const val SOLID_SINGLE_ENTRY_CAP_BYTES = 16L * 1024 * 1024
    private const val INSPECTION_CACHE_MAX = 512

    private data class CacheKey(val path: String, val mtime: Long, val entry: String)
    private data class InspectionKey(val path: String, val mtime: Long, val size: Long)
    private data class PdfDocKey(val path: String, val mtime: Long)
    private data class ZipDocKey(val path: String, val mtime: Long)
    private class CachedPdfDoc(val doc: PDDocument, val renderer: PDFRenderer) {
        val renderLock = Any()
        @Volatile var closed: Boolean = false
    }
    private class CachedZipDoc(
        val zip: ZipFile,
        val entriesByName: Map<String, ZipEntry>,
    ) {
        val ioLock = Any()
        @Volatile var lastUsedMs: Long = System.currentTimeMillis()
        @Volatile var closed: Boolean = false
    }
    private class ArchiveStreamGate {
        val lock = ReentrantLock()
        val generation = AtomicLong(0L)
    }

    private val solidCacheLock = Any()
    private val solidCache = object : LinkedHashMap<CacheKey, ByteArray>(32, 0.75f, true) {}
    private var solidCacheBytes = 0L

    private val inspectionCacheLock = Any()
    private val inspectionCache = object : LinkedHashMap<InspectionKey, LocalContainerInspection>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<InspectionKey, LocalContainerInspection>?): Boolean =
            size > INSPECTION_CACHE_MAX
    }

    private val pdfCacheLock = Any()
    private val pdfDocCache = object : LinkedHashMap<PdfDocKey, CachedPdfDoc>(4, 0.75f, true) {}

    private val zipCacheLock = Any()
    private val zipDocCache = object : LinkedHashMap<ZipDocKey, CachedZipDoc>(6, 0.75f, true) {}
    private var zipEvictGeneration: Long = 0L
    private var zipIdleReaperJob: Job? = null

    private val archiveGates = ConcurrentHashMap<String, ArchiveStreamGate>()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            closeAllPdfDocs()
            closeAllZipDocs()
        })
    }

    private fun gateFor(path: Path): ArchiveStreamGate =
        archiveGates.computeIfAbsent(path.toAbsolutePath().normalize().toString()) { ArchiveStreamGate() }

    private fun closePdfDoc(entry: CachedPdfDoc) {
        synchronized(entry.renderLock) {
            if (!entry.closed) {
                entry.closed = true
                runCatching { entry.doc.close() }
            }
        }
    }

    private fun closeZipDoc(entry: CachedZipDoc) {
        synchronized(entry.ioLock) {
            if (!entry.closed) {
                entry.closed = true
                runCatching { entry.zip.close() }
            }
        }
    }

    private fun closeAllZipDocs() {
        NativeArchiveBridge.clearAllArchives()
        val toClose = synchronized(zipCacheLock) {
            zipEvictGeneration++
            zipIdleReaperJob?.cancel()
            zipIdleReaperJob = null
            val vals = zipDocCache.values.toList()
            zipDocCache.clear()
            vals
        }
        toClose.forEach(::closeZipDoc)
    }

    private fun scheduleZipIdleReaperLocked() {
        if (zipIdleReaperJob?.isActive == true) return
        zipIdleReaperJob = cleanupScope.launch {
            while (true) {
                delay(ZIP_IDLE_TTL_MS)
                val now = System.currentTimeMillis()
                val (expired, isEmpty) = synchronized(zipCacheLock) {
                    val list = mutableListOf<CachedZipDoc>()
                    val it = zipDocCache.entries.iterator()
                    while (it.hasNext()) {
                        val e = it.next()
                        if (now - e.value.lastUsedMs >= ZIP_IDLE_TTL_MS) {
                            list += e.value
                            it.remove()
                        }
                    }
                    val empty = zipDocCache.isEmpty()
                    if (empty) {
                        zipIdleReaperJob = null
                    }
                    list to empty
                }
                expired.forEach(::closeZipDoc)
                if (isEmpty) break
            }
        }
    }

    internal fun openZipFile(zipPath: Path): ZipFile {
        val file = zipPath.toFile()
        fun isEncodingError(err: Throwable): Boolean =
            err is IllegalArgumentException ||
                err is java.nio.charset.CharacterCodingException ||
                err.cause is java.nio.charset.CharacterCodingException ||
                (err is java.util.zip.ZipException &&
                    (err.message?.contains("bad entry name", ignoreCase = true) == true ||
                        err.message?.contains("MALFORMED", ignoreCase = true) == true))
        return try {
            ZipFile(file, StandardCharsets.UTF_8)
        } catch (utf8Err: Throwable) {
            if (!isEncodingError(utf8Err) || !Files.isRegularFile(zipPath)) throw utf8Err
            try {
                ZipFile(file, Charset.forName("GBK"))
            } catch (gbkErr: Throwable) {
                if (!isEncodingError(gbkErr)) {
                    gbkErr.addSuppressed(utf8Err)
                    throw gbkErr
                }
                try {
                    ZipFile(file, Charset.forName("MS932"))
                } catch (ms932Err: Throwable) {
                    ms932Err.addSuppressed(utf8Err)
                    ms932Err.addSuppressed(gbkErr)
                    throw ms932Err
                }
            }
        }
    }

    private fun acquireZipDoc(path: Path, mtime: Long): Pair<CachedZipDoc, Boolean> {
        val norm = path.toAbsolutePath().normalize().toString()
        val key = ZipDocKey(norm, mtime)
        val startGen = synchronized(zipCacheLock) {
            zipDocCache[key]?.takeIf { !it.closed }?.let { hit ->
                hit.lastUsedMs = System.currentTimeMillis()
                return hit to false
            }
            zipEvictGeneration
        }
        val opened = openZipFile(path)
        val entryMap = try {
            val map = HashMap<String, ZipEntry>()
            val entries = opened.entries()
            var count = 0
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                count++
                if (count > MAX_ARCHIVE_ENTRIES) {
                    throw IllegalStateException("压缩包条目数超过安全上限（>$MAX_ARCHIVE_ENTRIES）")
                }
                if (!e.isDirectory) map[e.name] = e
            }
            map
        } catch (t: Throwable) {
            runCatching { opened.close() }
            throw t
        }
        val created = CachedZipDoc(opened, entryMap)
        val evicted = mutableListOf<CachedZipDoc>()
        val result = synchronized(zipCacheLock) {
            if (zipEvictGeneration != startGen) {
                // CONSTRAINT: Never repopulate zipDocCache if eviction ran while opening;
                // caller uses this ephemeral handle for the current read and closes it immediately.
                return@synchronized created to true
            }
            zipDocCache[key]?.takeIf { !it.closed }?.let { existing ->
                existing.lastUsedMs = System.currentTimeMillis()
                evicted += created
                return@synchronized existing to false
            }
            zipDocCache[key] = created
            while (zipDocCache.size > ZIP_HANDLE_LRU_MAX) {
                val oldestKey = zipDocCache.entries.first().key
                zipDocCache.remove(oldestKey)?.let { evicted += it }
            }
            scheduleZipIdleReaperLocked()
            created to false
        }
        evicted.forEach(::closeZipDoc)
        return result
    }

    internal const val NESTED_ARCHIVE_SEP = "::/"
    private val NESTED_ARCHIVE_EXTS = setOf("cbz", "zip", "cbr", "rar", "cb7", "7z")
    private const val MAX_ARCHIVE_ENTRY_BYTES = 128 * 1024 * 1024
    private const val MAX_NESTED_ARCHIVES = 200
    private const val MAX_NESTED_CACHE_BYTES = 1024L * 1024L * 1024L
    private val nestedCacheLock = Any()
    private val nestedExtractLocks = ConcurrentHashMap<String, Any>()
    private val outerToNestedCachePaths = ConcurrentHashMap<String, MutableSet<String>>()

    @Volatile
    internal var nestedCacheDirOverrideForTest: Path? = null

    private fun nestedCacheDir(): Path = nestedCacheDirOverrideForTest ?: Path.of(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Gamanga",
        "cache",
        "nested-archives",
    )

    internal fun isNestedArchiveEntryPath(rawPath: String, maxFolderDepth: Int = 2): Boolean {
        val norm = normalizeEntryPath(rawPath)
        if (norm.isEmpty()) return false
        val segments = norm.split('/').filter { it.isNotBlank() }
        if (segments.isEmpty()) return false
        if (segments.any { it.equals("__MACOSX", ignoreCase = true) || it.startsWith('.') }) return false
        val folderDepth = segments.size - 1
        if (folderDepth > maxFolderDepth) return false
        val ext = segments.last().substringAfterLast('.', "").lowercase()
        return ext in NESTED_ARCHIVE_EXTS
    }

    private fun nestedCacheTarget(outerPath: Path, nestedEntry: String): Pair<String, Path> {
        val normOuter = outerPath.toAbsolutePath().normalize().toString()
        val mtime = mtimeOf(outerPath)
        val size = runCatching { Files.size(outerPath) }.getOrDefault(0L)
        val normEntry = normalizeEntryPath(nestedEntry)
        val ext = normEntry.substringAfterLast('.', "cbz").lowercase()
            .takeIf { it in NESTED_ARCHIVE_EXTS } ?: "cbz"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$normOuter|$mtime|$size|$normEntry".toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        val dir = nestedCacheDir()
        return digest to dir.resolve("$digest.$ext")
    }

    private fun findCachedNestedArchive(outerPath: Path, nestedEntry: String): Path? {
        val (_, target) = nestedCacheTarget(outerPath, nestedEntry)
        return if (Files.isRegularFile(target) && runCatching { Files.size(target) }.getOrDefault(0L) > 0L) {
            target
        } else {
            null
        }
    }

    private class BoundedFileOutputStream(
        target: Path,
        private val maxBytes: Long = MAX_ARCHIVE_ENTRY_BYTES.toLong(),
    ) : java.io.OutputStream() {
        private val delegate = java.io.BufferedOutputStream(Files.newOutputStream(target))
        private var written: Long = 0L

        override fun write(b: Int) {
            if (written + 1L > maxBytes) {
                throw IllegalStateException("压缩包条目超过安全大小上限（>$maxBytes 字节）")
            }
            written += 1L
            delegate.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len < 0) throw IndexOutOfBoundsException("negative length: $len")
            if (written + len.toLong() > maxBytes) {
                throw IllegalStateException("压缩包条目超过安全大小上限（>$maxBytes 字节）")
            }
            written += len.toLong()
            delegate.write(b, off, len)
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }

    private fun copyStreamBoundedToFile(
        input: java.io.InputStream,
        target: Path,
        maxBytes: Long = MAX_ARCHIVE_ENTRY_BYTES.toLong(),
    ) {
        BoundedFileOutputStream(target, maxBytes).use { out ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) out.write(buf, 0, n)
            }
        }
    }

    private fun extractNestedArchiveToFile(
        outerPath: Path,
        outerFormat: LocalContainerFormat,
        nestedEntry: String,
        tmp: Path,
    ) {
        val targetNorm = normalizeEntryPath(nestedEntry)
        when (outerFormat) {
            LocalContainerFormat.ZIP -> {
                openZipFile(outerPath).use { zf ->
                    var matched: java.util.zip.ZipEntry? = zf.getEntry(nestedEntry)
                    if (matched == null) {
                        val entries = zf.entries()
                        while (entries.hasMoreElements()) {
                            val candidate = entries.nextElement()
                            if (!candidate.isDirectory && normalizeEntryPath(candidate.name) == targetNorm) {
                                matched = candidate
                                break
                            }
                        }
                    }
                    val entry = matched ?: throw IllegalStateException("ZIP 归档缺少嵌套条目：$nestedEntry")
                    zf.getInputStream(entry).use { input -> copyStreamBoundedToFile(input, tmp) }
                }
            }
            LocalContainerFormat.RAR -> {
                Archive(outerPath.toFile()).use { archive ->
                    val header = archive.fileHeaders.firstOrNull { fh ->
                        !fh.isDirectory && normalizeEntryPath(fh.fileName) == targetNorm
                    } ?: throw IllegalStateException("RAR 归档缺少嵌套条目：$nestedEntry")
                    BoundedFileOutputStream(tmp).use { out -> archive.extractFile(header, out) }
                }
            }
            LocalContainerFormat.SEVEN_Z -> {
                SevenZFile.builder()
                    .setPath(outerPath)
                    .setMaxMemoryLimitKiB(MAX_SEVENZ_MEMORY_LIMIT_KIB)
                    .get()
                    .use { sevenZ ->
                        var count = 0
                        var entry = sevenZ.nextEntry
                        var extracted = false
                        while (entry != null) {
                            count++
                            if (count > MAX_ARCHIVE_ENTRIES) {
                                throw IllegalStateException("7z 压缩包条目数超过安全上限（>$MAX_ARCHIVE_ENTRIES）")
                            }
                            if (!entry.isDirectory && normalizeEntryPath(entry.name) == targetNorm) {
                                sevenZ.getInputStream(entry).use { input -> copyStreamBoundedToFile(input, tmp) }
                                extracted = true
                                break
                            }
                            entry = sevenZ.nextEntry
                        }
                        if (!extracted) {
                            throw IllegalStateException("7z 归档缺少嵌套条目：$nestedEntry")
                        }
                    }
            }
            else -> error("不支持嵌套归档提取的容器格式：$outerFormat")
        }
    }

    private fun ensureNestedArchiveExtracted(
        outerPath: Path,
        outerFormat: LocalContainerFormat,
        nestedEntry: String,
        deferEviction: Boolean = false,
    ): Path {
        val (digest, target) = nestedCacheTarget(outerPath, nestedEntry)
        val dir = target.parent
        Files.createDirectories(dir)
        val normOuter = outerPath.toAbsolutePath().normalize().toString()
        val normTarget = target.toAbsolutePath().normalize().toString()
        outerToNestedCachePaths.computeIfAbsent(normOuter) { ConcurrentHashMap.newKeySet() }.add(normTarget)
        val entryLock = nestedExtractLocks.computeIfAbsent(digest) { Any() }
        synchronized(entryLock) {
            if (Files.isRegularFile(target) && runCatching { Files.size(target) }.getOrDefault(0L) > 0L) {
                runCatching { target.toFile().setLastModified(System.currentTimeMillis()) }
                return target
            }
            val tmp = dir.resolve("${target.fileName}.part")
            try {
                extractNestedArchiveToFile(outerPath, outerFormat, nestedEntry, tmp)
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(tmp) }
                throw t
            }
            runCatching { target.toFile().setLastModified(System.currentTimeMillis()) }
            if (!deferEviction) {
                synchronized(nestedCacheLock) {
                    evictNestedCacheLocked(dir, keepPaths = setOf(normTarget))
                }
            }
            return target
        }
    }

    private fun evictNestedCacheLocked(dir: Path, keepPaths: Set<String>) {
        val files = dir.toFile().listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_NESTED_CACHE_BYTES) return
        for (f in files) {
            if (total <= MAX_NESTED_CACHE_BYTES) break
            val abs = f.toPath().toAbsolutePath().normalize().toString()
            if (abs in keepPaths) continue
            val len = f.length()
            // CONSTRAINT: Windows 下删除嵌套归档缓存前必须先关闭内层已打开的 ZIP/PDF/原生归档句柄。
            runCatching { clearSolidCacheForPath(f.toPath()) }
            if (runCatching { f.delete() }.getOrDefault(false)) {
                total -= len
            }
        }
    }

    private fun inspectNestedArchiveEntries(
        outerPath: Path,
        outerFormat: LocalContainerFormat,
        rawEntries: List<String>,
    ): List<String> {
        val nestedEntries = rawEntries
            .filter { isNestedArchiveEntryPath(it, maxFolderDepth = 2) }
            .sortedWith(::naturalCompare)
            .take(MAX_NESTED_ARCHIVES)
        if (nestedEntries.isEmpty()) return emptyList()
        val combined = ArrayList<String>()
        val extractedKeep = HashSet<String>(nestedEntries.size)
        for (nested in nestedEntries) {
            val extracted = runCatching {
                ensureNestedArchiveExtracted(outerPath, outerFormat, nested, deferEviction = true)
            }.getOrNull() ?: continue
            extractedKeep += extracted.toAbsolutePath().normalize().toString()
            val inner = runCatching { inspectInternal(extracted, forceRefresh = false, allowNested = false) }.getOrNull()
                ?: continue
            for (innerImg in inner.orderedImageEntries) {
                combined += "$nested$NESTED_ARCHIVE_SEP$innerImg"
            }
        }
        if (extractedKeep.isNotEmpty()) {
            synchronized(nestedCacheLock) {
                evictNestedCacheLocked(nestedCacheDir(), keepPaths = extractedKeep)
            }
        }
        return combined
    }
    internal const val MAX_ARCHIVE_ENTRIES = 200_000
    // CONSTRAINT: Apache Commons Compress `SevenZFile.Builder.setMaxMemoryLimitKb` internally divides by 1024;
    // always pass KiB to `setMaxMemoryLimitKiB` so the LZMA2 decoder cap stays 128 MiB instead of 128 KiB.
    private const val MAX_SEVENZ_MEMORY_LIMIT_KIB = 128 * 1024
    private const val PDF_MAX_DIM_PX = 8192
    private const val PDF_MAX_PIXELS = 32_000_000L
    private const val PDF_THUMBNAIL_HARD_CAP_THRESHOLD = 512

    private class BoundedByteArrayOutputStream(
        private val maxBytes: Int = MAX_ARCHIVE_ENTRY_BYTES,
    ) : ByteArrayOutputStream() {
        private var written: Long = 0L

        override fun write(b: Int) {
            if (written + 1 > maxBytes) {
                throw IllegalStateException("压缩包条目超过安全大小上限（>$maxBytes 字节）")
            }
            written += 1
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len < 0) throw IndexOutOfBoundsException("negative length: $len")
            if (written + len > maxBytes) {
                throw IllegalStateException("压缩包条目超过安全大小上限（>$maxBytes 字节）")
            }
            written += len
            super.write(b, off, len)
        }
    }

    internal fun readBoundedBytes(
        stream: java.io.InputStream,
        maxBytes: Int = MAX_ARCHIVE_ENTRY_BYTES,
        sizeHint: Long = -1L,
    ): ByteArray {
        val initialCap = if (sizeHint > 0L) {
            sizeHint.coerceIn(16L * 1024L, minOf(maxBytes.toLong(), 16L * 1024L * 1024L)).toInt()
        } else {
            16 * 1024
        }
        val out = java.io.ByteArrayOutputStream(initialCap)
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("压缩包条目超过安全大小上限（>$maxBytes 字节）")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * 复用短期 LRU [ZipFile] 句柄按需读取图片，消除 SMB/本地翻页每页重开句柄与重读中央目录的开销。
     * 空闲 15 秒或全部阅读器关闭后自动释放句柄，避免 Windows 长期锁文件。
     */
    internal fun readZipEntryBytesCached(zipPath: Path, entryName: String): ByteArray {
        if (!Files.isRegularFile(zipPath)) error("找不到本地压缩包：$zipPath")
        NativeArchiveBridge.readZipEntryBytes(zipPath, entryName)?.let { return it }
        val mtime = mtimeOf(zipPath)
        repeat(2) { attempt ->
            val (cached, ephemeral) = acquireZipDoc(zipPath, mtime)
            try {
                return synchronized(cached.ioLock) {
                    if (cached.closed) throw IllegalStateException("zip handle closed")
                    cached.lastUsedMs = System.currentTimeMillis()
                    val entry = cached.entriesByName[entryName]
                        ?: cached.zip.getEntry(entryName)
                        ?: error("压缩包内缺少图片：$entryName")
                    cached.zip.getInputStream(entry).use { readBoundedBytes(it, sizeHint = entry.size) }
                }
            } catch (e: IllegalStateException) {
                if (attempt == 1 || e.message != "zip handle closed") throw e
            } finally {
                if (ephemeral) closeZipDoc(cached)
            }
        }
        error("压缩包读取失败：$entryName")
    }

    private fun closeAllPdfDocs() {
        NativeArchiveBridge.clearAllPdfs()
        val toClose = synchronized(pdfCacheLock) {
            val vals = pdfDocCache.values.toList()
            pdfDocCache.clear()
            vals
        }
        toClose.forEach(::closePdfDoc)
    }

    internal fun isArchiveStaleInCache(path: Path): Boolean {
        val norm = path.toAbsolutePath().normalize().toString()
        val mtime = mtimeOf(path)
        val size = runCatching { Files.size(path) }.getOrDefault(-1L)
        synchronized(inspectionCacheLock) {
            var sawPath = false
            for (key in inspectionCache.keys) {
                if (key.path == norm) {
                    sawPath = true
                    if (key.mtime == mtime && key.size == size) return false
                }
            }
            return sawPath
        }
    }

    internal fun clearSolidCacheForPath(path: Path) {
        val norm = path.toAbsolutePath().normalize().toString()
        val ignoreCase = java.io.File.separatorChar == '\\'
        val evictedNatively = evictNormalizedPaths { it.equals(norm, ignoreCase = ignoreCase) }
        if (!evictedNatively) {
            runCatching { NativeArchiveBridge.evictArchive(path) }
        }
    }

    internal fun clearSolidCacheUnderDir(dir: Path) {
        val prefix = dir.toAbsolutePath().normalize().toString().trimEnd('\\', '/')
        val ignoreCase = java.io.File.separatorChar == '\\'
        evictNormalizedPaths { cand ->
            cand.equals(prefix, ignoreCase = ignoreCase) ||
                cand.startsWith("$prefix\\", ignoreCase = ignoreCase) ||
                cand.startsWith("$prefix/", ignoreCase = ignoreCase)
        }
    }

    private fun evictNormalizedPaths(predicate: (String) -> Boolean): Boolean {
        val evictedArchives = LinkedHashSet<String>()
        val matchedKeys = archiveGates.keys.filter(predicate)
        matchedKeys.forEach { key ->
            evictedArchives += key
            archiveGates[key]?.generation?.incrementAndGet()
        }
        synchronized(solidCacheLock) {
            val it = solidCache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (predicate(e.key.path)) {
                    evictedArchives += e.key.path
                    solidCacheBytes -= e.value.size
                    it.remove()
                }
            }
        }
        synchronized(inspectionCacheLock) {
            val it = inspectionCache.keys.iterator()
            while (it.hasNext()) {
                val key = it.next()
                if (predicate(key.path)) {
                    evictedArchives += key.path
                    it.remove()
                }
            }
        }
        val toClosePdf = synchronized(pdfCacheLock) {
            val removed = mutableListOf<CachedPdfDoc>()
            val it = pdfDocCache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (predicate(e.key.path)) {
                    evictedArchives += e.key.path
                    removed += e.value
                    it.remove()
                }
            }
            removed
        }
        toClosePdf.forEach(::closePdfDoc)
        val toCloseZip = synchronized(zipCacheLock) {
            zipEvictGeneration++
            val removed = mutableListOf<CachedZipDoc>()
            val it = zipDocCache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (predicate(e.key.path)) {
                    evictedArchives += e.key.path
                    removed += e.value
                    it.remove()
                }
            }
            removed
        }
        toCloseZip.forEach(::closeZipDoc)
        evictedArchives.forEach { raw ->
            runCatching { NativeArchiveBridge.evictArchive(Path.of(raw)) }
        }
        val nestedToEvict = LinkedHashSet<String>()
        val outerKeys = outerToNestedCachePaths.keys.filter(predicate)
        for (outerKey in outerKeys) {
            outerToNestedCachePaths.remove(outerKey)?.let { nestedToEvict.addAll(it) }
        }
        if (nestedToEvict.isNotEmpty()) {
            val ignoreCase = java.io.File.separatorChar == '\\'
            evictNormalizedPaths { cand -> nestedToEvict.any { it.equals(cand, ignoreCase = ignoreCase) } }
            synchronized(nestedCacheLock) {
                nestedToEvict.forEach { innerRaw ->
                    runCatching { Files.deleteIfExists(Path.of(innerRaw)) }
                }
            }
        }
        return evictedArchives.isNotEmpty() || nestedToEvict.isNotEmpty()
    }

    /** 所有阅读器窗口关闭后释放 RAR/7z 固实缓存并异步关闭 PDF/ZIP 句柄，回收内存与文件锁。 */
    internal fun trimForIdleAsync() {
        for ((key, gate) in archiveGates.entries.toList()) {
            gate.generation.incrementAndGet()
            if (gate.lock.tryLock()) {
                try {
                    archiveGates.remove(key, gate)
                } finally {
                    gate.lock.unlock()
                }
            }
        }
        synchronized(solidCacheLock) {
            solidCache.clear()
            solidCacheBytes = 0L
        }
        val toClosePdf = synchronized(pdfCacheLock) {
            val vals = pdfDocCache.values.toList()
            pdfDocCache.clear()
            vals
        }
        val toCloseZip = synchronized(zipCacheLock) {
            zipEvictGeneration++
            zipIdleReaperJob?.cancel()
            zipIdleReaperJob = null
            val vals = zipDocCache.values.toList()
            zipDocCache.clear()
            vals
        }
        cleanupScope.launch {
            NativeArchiveBridge.clearAllArchives()
            toClosePdf.forEach(::closePdfDoc)
            toCloseZip.forEach(::closeZipDoc)
        }
    }

    /** 同步释放所有打开的原生/JVM 归档与 PDF 文件句柄（供迁库或删除目录前解除 Windows 文件锁）。 */
    internal fun clearAllHandles() {
        val toClosePdf = synchronized(pdfCacheLock) {
            val vals = pdfDocCache.values.toList()
            pdfDocCache.clear()
            vals
        }
        val toCloseZip = synchronized(zipCacheLock) {
            zipEvictGeneration++
            zipIdleReaperJob?.cancel()
            zipIdleReaperJob = null
            val vals = zipDocCache.values.toList()
            zipDocCache.clear()
            vals
        }
        NativeArchiveBridge.clearAllArchives()
        toClosePdf.forEach(::closePdfDoc)
        toCloseZip.forEach(::closeZipDoc)
    }

    internal fun clearSolidCacheForTest() {
        archiveGates.values.forEach { it.generation.incrementAndGet() }
        synchronized(solidCacheLock) {
            solidCache.clear()
            solidCacheBytes = 0L
        }
        synchronized(inspectionCacheLock) {
            inspectionCache.clear()
        }
        closeAllPdfDocs()
        closeAllZipDocs()
    }

    private fun getCachedBytes(path: Path, mtime: Long, entry: String): ByteArray? {
        val key = CacheKey(path.toAbsolutePath().normalize().toString(), mtime, entry)
        return synchronized(solidCacheLock) { solidCache[key] }
    }

    private fun putCachedBytes(path: Path, mtime: Long, entry: String, bytes: ByteArray) {
        if (bytes.size > SOLID_SINGLE_ENTRY_CAP_BYTES) return
        val key = CacheKey(path.toAbsolutePath().normalize().toString(), mtime, entry)
        synchronized(solidCacheLock) {
            val target = (SOLID_CACHE_BUDGET_BYTES - bytes.size).coerceAtLeast(0L)
            val it = solidCache.entries.iterator()
            while (solidCacheBytes > target && it.hasNext()) {
                val removed = it.next()
                if (removed.key == key) continue
                solidCacheBytes -= removed.value.size
                it.remove()
            }
            solidCache.put(key, bytes)?.let { old -> solidCacheBytes -= old.size }
            solidCacheBytes += bytes.size
        }
    }

    private fun hasComicInfoEntry(entries: List<String>): Boolean =
        entries.any { raw ->
            val norm = normalizeEntryPath(raw)
            norm.equals("ComicInfo.xml", ignoreCase = true) ||
                norm.substringAfterLast('/').equals("ComicInfo.xml", ignoreCase = true)
        }

    fun inspect(path: Path, forceRefresh: Boolean = false): LocalContainerInspection? =
        inspectInternal(path, forceRefresh = forceRefresh, allowNested = true)

    /** 轻量读取归档封面条目：无显式 cover.* 且直接图片 <= 2 张时仅解压首个嵌套归档，避免全量解压。 */
    fun inspectCoverEntry(path: Path): String? {
        val format = containerFormatOf(path) ?: return null
        val norm = path.toAbsolutePath().normalize().toString()
        val mtime = mtimeOf(path)
        val size = runCatching { Files.size(path) }.getOrDefault(-1L)
        synchronized(inspectionCacheLock) {
            inspectionCache[InspectionKey(norm, mtime, size)]?.coverEntry?.let { return it }
        }
        if (format == LocalContainerFormat.PDF || format == LocalContainerFormat.EPUB) {
            return inspect(path)?.coverEntry
        }
        val entries = when (format) {
            LocalContainerFormat.ZIP -> LocalArchiveImageReader.listZipEntries(path)
            LocalContainerFormat.RAR -> listRarEntries(path)
            LocalContainerFormat.SEVEN_Z -> listSevenZEntries(path)
        }
        val directImages = entries.filter(::isSupportedImageName).sortedWith(::naturalCompare)
        val explicitCover = directImages.firstOrNull {
            normalizeEntryPath(it).substringAfterLast('/').substringBeforeLast('.').equals("cover", ignoreCase = true)
        }
        if (explicitCover != null) return explicitCover
        if (directImages.size > 2) return directImages.first()
        val firstNested = entries
            .filter { isNestedArchiveEntryPath(it, maxFolderDepth = 2) }
            .minWithOrNull(::naturalCompare)
        if (firstNested != null) {
            val extracted = runCatching { ensureNestedArchiveExtracted(path, format, firstNested) }.getOrNull()
            val innerFirst = extracted?.let {
                runCatching { inspectInternal(it, forceRefresh = false, allowNested = false) }.getOrNull()
            }?.orderedImageEntries?.firstOrNull()
            if (innerFirst != null) return "$firstNested$NESTED_ARCHIVE_SEP$innerFirst"
        }
        return directImages.firstOrNull()
    }

    private fun resolveArchiveImages(
        path: Path,
        format: LocalContainerFormat,
        entries: List<String>,
        allowNested: Boolean,
    ): Pair<List<String>, String?> {
        val directImages = entries.filter(::isSupportedImageName).sortedWith(::naturalCompare)
        val shouldTryNested = allowNested && (
            directImages.isEmpty() ||
                (directImages.size <= 2 && entries.any { isNestedArchiveEntryPath(it, maxFolderDepth = 2) })
            )
        if (shouldTryNested) {
            val nestedImages = inspectNestedArchiveEntries(path, format, entries)
            if (nestedImages.isNotEmpty()) {
                val explicitCover = directImages.firstOrNull {
                    normalizeEntryPath(it).substringAfterLast('/').substringBeforeLast('.').equals("cover", ignoreCase = true)
                }
                return nestedImages to (explicitCover ?: nestedImages.firstOrNull())
            }
        }
        return directImages to directImages.firstOrNull()
    }

    private fun inspectInternal(
        path: Path,
        forceRefresh: Boolean,
        allowNested: Boolean,
    ): LocalContainerInspection? {
        val format = containerFormatOf(path) ?: return null
        val norm = path.toAbsolutePath().normalize().toString()
        val mtime = mtimeOf(path)
        val size = runCatching { Files.size(path) }.getOrDefault(-1L)
        val cacheKey = InspectionKey(norm, mtime, size)
        if (!forceRefresh) {
            synchronized(inspectionCacheLock) {
                inspectionCache[cacheKey]?.let { return it }
            }
        }
        val result = when (format) {
            LocalContainerFormat.ZIP -> {
                val entries = LocalArchiveImageReader.listZipEntries(path)
                val (images, coverEntry) = resolveArchiveImages(path, format, entries, allowNested)
                val meta = if (hasComicInfoEntry(entries)) {
                    LocalArchiveImageReader.readOptionalZipEntry(path, "ComicInfo.xml")
                        ?.let(::parseComicInfoXml)
                } else {
                    null
                }
                LocalContainerInspection(
                    format = format,
                    orderedImageEntries = images,
                    meta = meta,
                    coverEntry = coverEntry,
                )
            }
            LocalContainerFormat.RAR -> {
                val entries = listRarEntries(path)
                val (images, coverEntry) = resolveArchiveImages(path, format, entries, allowNested)
                val meta = if (hasComicInfoEntry(entries)) {
                    readOptionalRarEntry(path, "ComicInfo.xml")?.let(::parseComicInfoXml)
                } else {
                    null
                }
                LocalContainerInspection(
                    format = format,
                    orderedImageEntries = images,
                    meta = meta,
                    coverEntry = coverEntry,
                )
            }
            LocalContainerFormat.SEVEN_Z -> {
                val entries = listSevenZEntries(path)
                val (images, coverEntry) = resolveArchiveImages(path, format, entries, allowNested)
                val meta = if (hasComicInfoEntry(entries)) {
                    readOptionalSevenZEntry(path, "ComicInfo.xml")?.let(::parseComicInfoXml)
                } else {
                    null
                }
                LocalContainerInspection(
                    format = format,
                    orderedImageEntries = images,
                    meta = meta,
                    coverEntry = coverEntry,
                )
            }
            LocalContainerFormat.PDF -> inspectPdf(path)
            LocalContainerFormat.EPUB -> inspectEpub(path)
        }
        if (result != null) {
            synchronized(inspectionCacheLock) {
                inspectionCache[cacheKey] = result
            }
        }
        return result
    }

    fun listImageEntries(path: Path): List<String> =
        inspect(path)?.orderedImageEntries.orEmpty()

    fun readEntryBytes(path: Path, entryName: String): ByteArray =
        readEntryBytesInternal(path, entryName, allowNested = true)

    private fun readEntryBytesInternal(path: Path, entryName: String, allowNested: Boolean): ByteArray {
        val format = containerFormatOf(path) ?: error("不支持的本地容器格式：${path.fileName}")
        if (allowNested && NESTED_ARCHIVE_SEP in entryName) {
            val outerEntry = entryName.substringBefore(NESTED_ARCHIVE_SEP)
            val innerEntry = entryName.substringAfter(NESTED_ARCHIVE_SEP)
            val extracted = ensureNestedArchiveExtracted(path, format, outerEntry)
            return readEntryBytesInternal(extracted, innerEntry, allowNested = false)
        }
        return when (format) {
            LocalContainerFormat.ZIP, LocalContainerFormat.EPUB ->
                LocalArchiveImageReader.readZipEntryBytes(path, entryName)
            LocalContainerFormat.RAR -> readRarEntryBytes(path, entryName)
            LocalContainerFormat.SEVEN_Z -> readSevenZEntryBytes(path, entryName)
            LocalContainerFormat.PDF -> readPdfPageBytes(path, entryName)
        }
    }

    /**
     * 专供进度条缩略图按需读取本地归档条目字节：
     * - ZIP/EPUB 支持 O(1) 随机读；
     * - PDF 直接按 [maxSidePx] 低分辨率渲染，避免全尺寸光栅化；
     * - RAR/7z 仅命中已有内存缓冲时返回，避免悬停拖动触发固实归档 O(N) 顺序解压卡顿。
     */
    fun readEntryBytesForThumbnail(path: Path, entryName: String, maxSidePx: Int): ByteArray? =
        readEntryBytesForThumbnailInternal(path, entryName, maxSidePx, allowNested = true)

    private fun readEntryBytesForThumbnailInternal(
        path: Path,
        entryName: String,
        maxSidePx: Int,
        allowNested: Boolean,
    ): ByteArray? {
        val format = containerFormatOf(path) ?: return null
        if (allowNested && NESTED_ARCHIVE_SEP in entryName) {
            val outerEntry = entryName.substringBefore(NESTED_ARCHIVE_SEP)
            val innerEntry = entryName.substringAfter(NESTED_ARCHIVE_SEP)
            val extracted = when (format) {
                LocalContainerFormat.RAR, LocalContainerFormat.SEVEN_Z ->
                    findCachedNestedArchive(path, outerEntry)
                else ->
                    runCatching { ensureNestedArchiveExtracted(path, format, outerEntry) }.getOrNull()
            } ?: return null
            return readEntryBytesForThumbnailInternal(extracted, innerEntry, maxSidePx, allowNested = false)
        }
        return when (format) {
            LocalContainerFormat.ZIP, LocalContainerFormat.EPUB ->
                runCatching { LocalArchiveImageReader.readZipEntryBytes(path, entryName) }.getOrNull()
            LocalContainerFormat.PDF ->
                runCatching { readPdfPageBytes(path, entryName, maxSidePx = maxSidePx, allowSolidCache = false) }.getOrNull()
            LocalContainerFormat.RAR, LocalContainerFormat.SEVEN_Z ->
                getCachedBytes(path, mtimeOf(path), entryName)
        }
    }

    private fun mtimeOf(path: Path): Long =
        runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L)

    // ─────────────────────────── RAR / CBR (RAR4 & RAR5 via junrar 8.x) ───────────────────────────

    private fun listRarEntries(path: Path): List<String> {
        Archive(path.toFile()).use { archive ->
            val headers = archive.fileHeaders
            if (headers.size > MAX_ARCHIVE_ENTRIES) {
                throw IllegalStateException("RAR 压缩包条目数超过安全上限（>$MAX_ARCHIVE_ENTRIES）")
            }
            return headers
                .filterNot { it.isDirectory }
                .map { normalizeEntryPath(it.fileName) }
                .filter { it.isNotEmpty() }
        }
    }

    private fun readOptionalRarEntry(path: Path, exactOrSuffix: String): ByteArray? = runCatching {
        Archive(path.toFile()).use { archive ->
            val header = archive.fileHeaders.firstOrNull { fh ->
                if (fh.isDirectory) return@firstOrNull false
                val norm = normalizeEntryPath(fh.fileName)
                norm.equals(exactOrSuffix, ignoreCase = true) ||
                    norm.substringAfterLast('/').equals(exactOrSuffix, ignoreCase = true)
            } ?: return@runCatching null
            BoundedByteArrayOutputStream(MAX_ARCHIVE_ENTRY_BYTES).use { out ->
                archive.extractFile(header, out)
                out.toByteArray()
            }
        }
    }.getOrNull()

    private fun readRarEntryBytes(path: Path, entryName: String): ByteArray {
        val mtime = mtimeOf(path)
        getCachedBytes(path, mtime, entryName)?.let { return it }
        val targetNorm = normalizeEntryPath(entryName)
        val gate = gateFor(path)
        val myGen = gate.generation.incrementAndGet()
        val future = CompletableFuture<ByteArray>()
        // 同归档单飞串行化防止 SMB 并发重开打架；目标页解出即刻返回，固实前瞻在后台顺手缓冲且可被新跳页立即打断。
        cleanupScope.launch {
            try {
                gate.lock.withLock {
                    getCachedBytes(path, mtime, entryName)?.let {
                        future.complete(it)
                        return@launch
                    }
                    Archive(path.toFile()).use { archive ->
                        val imageHeaders = archive.fileHeaders
                            .filterNot { it.isDirectory }
                            .filter { isSupportedImageName(normalizeEntryPath(it.fileName)) }
                            .sortedWith { a, b -> naturalCompare(normalizeEntryPath(a.fileName), normalizeEntryPath(b.fileName)) }
                        val targetIdx = imageHeaders.indexOfFirst { normalizeEntryPath(it.fileName) == targetNorm }
                        val exactHeader = if (targetIdx >= 0) imageHeaders[targetIdx] else {
                            archive.fileHeaders.firstOrNull { !it.isDirectory && normalizeEntryPath(it.fileName) == targetNorm }
                        } ?: error("RAR 压缩包内缺少图片：$entryName")

                        val result = BoundedByteArrayOutputStream(MAX_ARCHIVE_ENTRY_BYTES).use { out ->
                            archive.extractFile(exactHeader, out)
                            out.toByteArray()
                        }
                        putCachedBytes(path, mtime, entryName, result)
                        future.complete(result)

                        if (archive.mainHeader?.isSolid == true && targetIdx >= 0) {
                            val endIdx = (targetIdx + SOLID_LOOKAHEAD_COUNT).coerceAtMost(imageHeaders.lastIndex)
                            for (i in (targetIdx + 1)..endIdx) {
                                if (gate.generation.get() != myGen) break
                                val nextHeader = imageHeaders[i]
                                val nextName = normalizeEntryPath(nextHeader.fileName)
                                if (getCachedBytes(path, mtime, nextName) != null) continue
                                val nextBytes = runCatching {
                                    BoundedByteArrayOutputStream(MAX_ARCHIVE_ENTRY_BYTES).use { out ->
                                        archive.extractFile(nextHeader, out)
                                        out.toByteArray()
                                    }
                                }.getOrNull() ?: break
                                putCachedBytes(path, mtime, nextName, nextBytes)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!future.isDone) future.completeExceptionally(t)
            }
        }
        return try {
            future.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    // ─────────────────────────── 7Z / CB7 (commons-compress + xz) ───────────────────────────

    private fun listSevenZEntries(path: Path): List<String> {
        NativeArchiveBridge.listSevenZEntries(path)?.let { return it }
        SevenZFile.builder()
            .setPath(path)
            .setMaxMemoryLimitKiB(MAX_SEVENZ_MEMORY_LIMIT_KIB)
            .get()
            .use { sevenZ ->
                val list = ArrayList<String>()
                var count = 0
                for (entry in sevenZ.entries) {
                    count++
                    if (count > MAX_ARCHIVE_ENTRIES) {
                        throw IllegalStateException("7z 压缩包条目数超过安全上限（>$MAX_ARCHIVE_ENTRIES）")
                    }
                    if (!entry.isDirectory) {
                        val norm = normalizeEntryPath(entry.name)
                        if (norm.isNotEmpty()) list.add(norm)
                    }
                }
                return list
            }
    }

    private fun readOptionalSevenZEntry(path: Path, exactOrSuffix: String): ByteArray? {
        when (val native = NativeArchiveBridge.readOptionalSevenZEntry(path, exactOrSuffix)) {
            is NativeOptionalReadResult.Found -> return native.bytes
            is NativeOptionalReadResult.NotFound,
            is NativeOptionalReadResult.RejectedLimit,
            -> return null
            is NativeOptionalReadResult.Unavailable -> Unit
        }
        return runCatching {
            SevenZFile.builder()
                .setPath(path)
                .setMaxMemoryLimitKiB(MAX_SEVENZ_MEMORY_LIMIT_KIB)
                .get()
                .use { sevenZ ->
                    var count = 0
                    var entry = sevenZ.nextEntry
                    while (entry != null) {
                        count++
                        if (count > MAX_ARCHIVE_ENTRIES) return@runCatching null
                        if (!entry.isDirectory) {
                            val norm = normalizeEntryPath(entry.name)
                            if (norm.equals(exactOrSuffix, ignoreCase = true) ||
                                norm.substringAfterLast('/').equals(exactOrSuffix, ignoreCase = true)
                            ) {
                                return@runCatching sevenZ.getInputStream(entry).use { readBoundedBytes(it) }
                            }
                        }
                        entry = sevenZ.nextEntry
                    }
                    null
                }
        }.getOrNull()
    }

    private fun readSevenZEntryBytes(path: Path, entryName: String): ByteArray {
        when (val native = NativeArchiveBridge.readSevenZEntry(path, entryName)) {
            is NativeOptionalReadResult.Found -> return native.bytes
            NativeOptionalReadResult.NotFound -> throw IllegalStateException("7z 压缩包内缺少图片：$entryName")
            NativeOptionalReadResult.RejectedLimit -> throw IllegalStateException("单张图片超过安全大小上限")
            NativeOptionalReadResult.Unavailable -> Unit
        }
        val mtime = mtimeOf(path)
        getCachedBytes(path, mtime, entryName)?.let { return it }
        val targetNorm = normalizeEntryPath(entryName)
        val gate = gateFor(path)
        val myGen = gate.generation.incrementAndGet()
        val future = CompletableFuture<ByteArray>()
        // CONSTRAINT: 7z 固实流必须在同归档单飞锁内执行连续前瞻，避免每页从头解压退化为 O(N^2)。
        cleanupScope.launch {
            try {
                gate.lock.withLock {
                    getCachedBytes(path, mtime, entryName)?.let {
                        future.complete(it)
                        return@launch
                    }
                    SevenZFile.builder()
                        .setPath(path)
                        .setMaxMemoryLimitKiB(MAX_SEVENZ_MEMORY_LIMIT_KIB)
                        .get()
                        .use { sevenZ ->
                            var found: ByteArray? = null
                            var lookaheadLeft = SOLID_LOOKAHEAD_COUNT
                            var count = 0
                            var entry = sevenZ.nextEntry
                            while (entry != null) {
                                count++
                                if (count > MAX_ARCHIVE_ENTRIES) {
                                    throw IllegalStateException("7z 压缩包条目数超过安全上限（>$MAX_ARCHIVE_ENTRIES）")
                                }
                            if (!entry.isDirectory) {
                                val norm = normalizeEntryPath(entry.name)
                                if (found == null && norm == targetNorm) {
                                    val bytes = sevenZ.getInputStream(entry).use { readBoundedBytes(it) }
                                    putCachedBytes(path, mtime, entryName, bytes)
                                    found = bytes
                                    future.complete(bytes)
                                } else if (found != null && lookaheadLeft > 0 && isSupportedImageName(norm)) {
                                    if (gate.generation.get() != myGen) break
                                    if (getCachedBytes(path, mtime, norm) == null && entry.size in 1..SOLID_SINGLE_ENTRY_CAP_BYTES) {
                                        val nextBytes = runCatching {
                                            sevenZ.getInputStream(entry).use { readBoundedBytes(it) }
                                        }.getOrNull()
                                        if (nextBytes != null) {
                                            putCachedBytes(path, mtime, norm, nextBytes)
                                            lookaheadLeft--
                                        } else {
                                            break
                                        }
                                    }
                                } else if (found != null && lookaheadLeft <= 0) {
                                    break
                                }
                            }
                            entry = sevenZ.nextEntry
                        }
                        if (found == null) {
                            future.completeExceptionally(IllegalStateException("7z 压缩包内缺少图片：$entryName"))
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!future.isDone) future.completeExceptionally(t)
            }
        }
        return try {
            future.get()
        } catch (e: ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    // ─────────────────────────── PDF (Native PDFium preferred, Apache PDFBox 3.x fallback) ───────────────────────────

    private fun inspectPdf(path: Path): LocalContainerInspection? {
        NativeArchiveBridge.inspectPdf(path)?.let { native ->
            val entries = (0 until native.pageCount).map { idx -> "$PDF_ENTRY_PREFIX$idx" }
            val meta = ComicInfoMeta(
                title = native.title,
                writer = native.author,
                summary = native.subject,
            )
            return LocalContainerInspection(
                format = LocalContainerFormat.PDF,
                orderedImageEntries = entries,
                meta = meta,
                coverEntry = entries.firstOrNull(),
                preserveOrder = true,
            )
        }
        return runCatching {
            Loader.loadPDF(path.toFile()).use { doc ->
                val count = doc.numberOfPages
                if (count <= 0) return@runCatching null
                val entries = (0 until count).map { idx -> "$PDF_ENTRY_PREFIX$idx" }
                val info = doc.documentInformation
                val meta = ComicInfoMeta(
                    title = info?.title?.trim()?.takeIf { it.isNotEmpty() },
                    writer = info?.author?.trim()?.takeIf { it.isNotEmpty() },
                    summary = info?.subject?.trim()?.takeIf { it.isNotEmpty() },
                )
                LocalContainerInspection(
                    format = LocalContainerFormat.PDF,
                    orderedImageEntries = entries,
                    meta = meta,
                    coverEntry = entries.firstOrNull(),
                    preserveOrder = true,
                )
            }
        }.getOrNull()
    }

    private fun acquirePdfDoc(path: Path, mtime: Long): CachedPdfDoc {
        val norm = path.toAbsolutePath().normalize().toString()
        val key = PdfDocKey(norm, mtime)
        synchronized(pdfCacheLock) {
            pdfDocCache[key]?.takeIf { !it.closed }?.let { return it }
        }
        val openedDoc = Loader.loadPDF(path.toFile())
        val created = CachedPdfDoc(openedDoc, PDFRenderer(openedDoc))
        val evicted = mutableListOf<CachedPdfDoc>()
        val winner = synchronized(pdfCacheLock) {
            pdfDocCache[key]?.takeIf { !it.closed }?.let { existing ->
                evicted += created
                return@synchronized existing
            }
            pdfDocCache[key] = created
            while (pdfDocCache.size > PDF_HANDLE_LRU_MAX) {
                val oldestKey = pdfDocCache.entries.first().key
                pdfDocCache.remove(oldestKey)?.let { evicted += it }
            }
            created
        }
        evicted.forEach(::closePdfDoc)
        return winner
    }

    internal data class PdfBoxRenderPlan(
        val dpi: Float,
        val widthPx: Int,
        val heightPx: Int,
    )

    /**
     * Unified PDF render sizing matching native PDFium:
     * - Thumbnail/preview requests (`maxSidePx <= 512`) enforce `maxSidePx` as a hard ceiling.
     * - Body pages use 72..200 DPI capped proportionally at 8192px / 32M pixels.
     */
    internal fun computePdfBoxRenderPlan(
        pageWidthPt: Float,
        pageHeightPt: Float,
        rotationDeg: Int,
        maxSidePx: Int,
    ): PdfBoxRenderPlan {
        val rotated = ((rotationDeg % 360) + 360) % 360 in setOf(90, 270)
        val rawW = if (rotated) pageHeightPt else pageWidthPt
        val rawH = if (rotated) pageWidthPt else pageHeightPt
        val wPt = if (rawW.isFinite() && rawW > 1f) rawW else 1f
        val hPt = if (rawH.isFinite() && rawH > 1f) rawH else 1f
        val maxPt = maxOf(wPt, hPt)
        val isThumbnail = maxSidePx <= PDF_THUMBNAIL_HARD_CAP_THRESHOLD
        val targetMaxPx = if (isThumbnail) {
            maxSidePx.coerceIn(32, PDF_THUMBNAIL_HARD_CAP_THRESHOLD).toFloat()
        } else {
            maxSidePx.coerceIn(64, 4096).toFloat()
        }
        val baseDpi = if (isThumbnail) {
            (targetMaxPx * 72f / maxPt).coerceAtMost(200f)
        } else {
            (targetMaxPx * 72f / maxPt).coerceIn(72f, 200f)
        }
        var fw = wPt * baseDpi / 72f
        var fh = hPt * baseDpi / 72f
        val maxAllowedDim = if (isThumbnail) targetMaxPx else PDF_MAX_DIM_PX.toFloat()
        val maxAllowedPixels = if (isThumbnail) {
            targetMaxPx.toDouble() * targetMaxPx.toDouble()
        } else {
            PDF_MAX_PIXELS.toDouble()
        }
        val sideMax = maxOf(fw, fh)
        if (sideMax > maxAllowedDim) {
            val scale = maxAllowedDim / sideMax
            fw *= scale
            fh *= scale
        }
        val pixels = fw.toDouble() * fh.toDouble()
        if (pixels > maxAllowedPixels) {
            val scale = kotlin.math.sqrt(maxAllowedPixels / pixels).toFloat()
            fw *= scale
            fh *= scale
        }
        val dimCap = kotlin.math.round(maxAllowedDim).toInt()
        val tw = kotlin.math.round(fw).toInt().coerceIn(1, dimCap)
        val th = kotlin.math.round(fh).toInt().coerceIn(1, dimCap)
        val effectiveDpi = (maxOf(tw, th).toFloat() * 72f / maxPt).coerceIn(1f, 200f)
        return PdfBoxRenderPlan(dpi = effectiveDpi, widthPx = tw, heightPx = th)
    }

    private fun readPdfPageBytes(
        path: Path,
        entryName: String,
        maxSidePx: Int = minOf(READER_DISPLAY_MAX_SIDE, 1720),
        allowSolidCache: Boolean = true,
    ): ByteArray {
        val pageIndex = entryName.removePrefix(PDF_ENTRY_PREFIX).toIntOrNull()
            ?: error("无效的 PDF 页码标识：$entryName")
        val mtime = runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L)
        if (allowSolidCache) {
            getCachedBytes(path, mtime, entryName)?.let { return it }
        }

        val targetMaxPx = maxSidePx.coerceIn(32, minOf(READER_DISPLAY_MAX_SIDE, 1720))
        // CONSTRAINT: Uncompressed GRGB frames are ~12-16 MB; ImageCache already caches decoded bitmaps,
        // so return directly without evicting compressed RAR/7z entries from solidCache.
        NativeArchiveBridge.renderPdfPageGrgb(path, pageIndex, targetMaxPx)?.let { grgbBytes ->
            return grgbBytes
        }

        repeat(2) { attempt ->
            val cached = acquirePdfDoc(path, mtime)
            try {
                val bytes = synchronized(cached.renderLock) {
                    if (cached.closed) throw IllegalStateException("pdf handle closed")
                    val doc = cached.doc
                    if (pageIndex !in 0 until doc.numberOfPages) {
                        error("PDF 页码越界：$pageIndex / ${doc.numberOfPages}")
                    }
                    val page = doc.getPage(pageIndex)
                    val box = page.cropBox ?: page.mediaBox
                    val plan = computePdfBoxRenderPlan(
                        pageWidthPt = box.width,
                        pageHeightPt = box.height,
                        rotationDeg = page.rotation,
                        maxSidePx = targetMaxPx,
                    )
                    val rendered = cached.renderer.renderImageWithDPI(pageIndex, plan.dpi, ImageType.ARGB)
                    encodeBufferedImageGrgb(rendered)
                }
                return bytes
            } catch (e: IllegalStateException) {
                if (attempt == 1 || e.message != "pdf handle closed") throw e
            }
        }
        error("PDF 渲染失败：$entryName")
    }

    private fun encodeBufferedImageGrgb(image: BufferedImage): ByteArray {
        val w = image.width
        val h = image.height
        val argb = IntArray(Math.multiplyExact(w, h))
        image.getRGB(0, 0, w, h, argb, 0, w)
        val rgba = ByteArray(Math.multiplyExact(argb.size, 4))
        var dst = 0
        for (px in argb) {
            rgba[dst++] = ((px ushr 16) and 0xFF).toByte()
            rgba[dst++] = ((px ushr 8) and 0xFF).toByte()
            rgba[dst++] = (px and 0xFF).toByte()
            rgba[dst++] = ((px ushr 24) and 0xFF).toByte()
        }
        return NativeArchiveBridge.encodeGrgbRawRgba(rgba, w, h)
    }

    // ─────────────────────────── EPUB (ZIP + container.xml + OPF spine) ───────────────────────────

    private fun inspectEpub(path: Path): LocalContainerInspection? = runCatching {
        val allEntries = LocalArchiveImageReader.listZipEntries(path)
        val entryMap = HashMap<String, String>(allEntries.size * 2)
        allEntries.forEach { raw ->
            val norm = normalizeEntryPath(raw)
            entryMap[norm] = raw
            entryMap[norm.lowercase()] = raw
        }

        val containerBytes = LocalArchiveImageReader.readOptionalZipEntry(path, "META-INF/container.xml")
        val opfPath = containerBytes?.let(::parseEpubOpfPath)
            ?: allEntries.firstOrNull { it.endsWith(".opf", ignoreCase = true) }

        var meta: ComicInfoMeta? = null
        var coverEntry: String? = null
        val spineImages = LinkedHashSet<String>()

        if (opfPath != null) {
            val resolvedOpf = entryMap[normalizeEntryPath(opfPath)]
                ?: entryMap[normalizeEntryPath(opfPath).lowercase()]
                ?: opfPath
            val opfBytes = runCatching { LocalArchiveImageReader.readZipEntryBytes(path, resolvedOpf) }.getOrNull()
            if (opfBytes != null) {
                val parsed = parseEpubOpf(opfBytes, resolvedOpf)
                meta = parsed.meta
                parsed.coverPath?.let { cp ->
                    coverEntry = entryMap[cp] ?: entryMap[cp.lowercase()]
                }
                parsed.spineDocPaths.forEach { docPath ->
                    val actualDoc = entryMap[docPath] ?: entryMap[docPath.lowercase()] ?: return@forEach
                    val htmlBytes = runCatching {
                        LocalArchiveImageReader.readZipEntryBytes(path, actualDoc)
                    }.getOrNull() ?: return@forEach
                    val htmlText = String(htmlBytes, StandardCharsets.UTF_8)
                    extractImageRefsFromHtml(htmlText).forEach { ref ->
                        val resolved = resolveRelativeZipPath(actualDoc, ref)
                        val matched = entryMap[resolved] ?: entryMap[resolved.lowercase()]
                        if (matched != null && isSupportedImageName(matched)) {
                            spineImages.add(matched)
                        }
                    }
                }
            }
        }

        val ordered = if (spineImages.isNotEmpty()) {
            spineImages.toList()
        } else {
            allEntries.filter(::isSupportedImageName).sortedWith(::naturalCompare)
        }
        if (ordered.isEmpty()) return@runCatching null

        LocalContainerInspection(
            format = LocalContainerFormat.EPUB,
            orderedImageEntries = ordered,
            meta = meta ?: ComicInfoMeta(title = path.nameWithoutExtension),
            coverEntry = coverEntry?.takeIf(::isSupportedImageName) ?: ordered.firstOrNull(),
            preserveOrder = spineImages.isNotEmpty(),
        )
    }.getOrNull()

    private data class ParsedOpf(
        val meta: ComicInfoMeta?,
        val coverPath: String?,
        val spineDocPaths: List<String>,
    )

    internal fun secureXmlFactory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        isXIncludeAware = false
        isExpandEntityReferences = false
    }

    internal fun parseEpubOpfPath(containerXmlBytes: ByteArray): String? = runCatching {
        val doc = secureXmlFactory().newDocumentBuilder().parse(ByteArrayInputStream(containerXmlBytes))
        val nodes = doc.getElementsByTagName("rootfile")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val fullPath = el.getAttribute("full-path").trim()
            if (fullPath.isNotEmpty()) return@runCatching normalizeEntryPath(fullPath)
        }
        null
    }.getOrNull()

    private fun parseEpubOpf(opfBytes: ByteArray, opfEntryPath: String): ParsedOpf {
        val doc = runCatching {
            secureXmlFactory().newDocumentBuilder().parse(ByteArrayInputStream(opfBytes))
        }.getOrNull() ?: return ParsedOpf(null, null, emptyList())

        fun firstTextByLocalName(vararg names: String): String? {
            for (name in names) {
                val nodes = doc.getElementsByTagName(name)
                if (nodes.length > 0) {
                    val v = nodes.item(0)?.textContent?.trim()
                    if (!v.isNullOrEmpty()) return v
                }
            }
            return null
        }

        val subjects = buildList {
            for (tag in listOf("dc:subject", "subject")) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val t = nodes.item(i)?.textContent?.trim()
                    if (!t.isNullOrEmpty()) add(t)
                }
            }
        }.distinct()

        val meta = ComicInfoMeta(
            title = firstTextByLocalName("dc:title", "title"),
            writer = firstTextByLocalName("dc:creator", "creator"),
            summary = firstTextByLocalName("dc:description", "description"),
            tags = subjects,
        )

        var coverMetaId: String? = null
        val metaNodes = doc.getElementsByTagName("meta")
        for (i in 0 until metaNodes.length) {
            val el = metaNodes.item(i) as? Element ?: continue
            if (el.getAttribute("name").equals("cover", ignoreCase = true)) {
                coverMetaId = el.getAttribute("content").trim().takeIf { it.isNotEmpty() }
                break
            }
        }

        val manifestById = HashMap<String, String>()
        var coverPath: String? = null
        val items = doc.getElementsByTagName("item")
        for (i in 0 until items.length) {
            val el = items.item(i) as? Element ?: continue
            val id = el.getAttribute("id").trim()
            val href = el.getAttribute("href").trim()
            if (id.isEmpty() || href.isEmpty()) continue
            val resolved = resolveRelativeZipPath(opfEntryPath, href)
            manifestById[id] = resolved
            val props = el.getAttribute("properties")
            if (coverPath == null && (id == coverMetaId || props.split(' ').any { it.equals("cover-image", ignoreCase = true) })) {
                coverPath = resolved
            }
        }

        val spineDocs = mutableListOf<String>()
        val itemRefs = doc.getElementsByTagName("itemref")
        for (i in 0 until itemRefs.length) {
            val el = itemRefs.item(i) as? Element ?: continue
            val idRef = el.getAttribute("idref").trim()
            manifestById[idRef]?.let(spineDocs::add)
        }

        return ParsedOpf(meta = meta, coverPath = coverPath, spineDocPaths = spineDocs)
    }

    internal fun extractImageRefsFromHtml(html: String): List<String> {
        val refs = mutableListOf<String>()
        HTML_IMAGE_REF_REGEX.findAll(html).forEach { match ->
            val raw = match.groupValues[1].ifEmpty { match.groupValues[2] }.trim()
            if (raw.isNotEmpty() && !raw.startsWith("data:", ignoreCase = true) && !raw.startsWith("http", ignoreCase = true)) {
                refs += raw.substringBefore('#').substringBefore('?')
            }
        }
        return refs
    }

    internal fun resolveRelativeZipPath(baseEntry: String, relativeRef: String): String {
        val decoded = runCatching {
            URLDecoder.decode(relativeRef, StandardCharsets.UTF_8.name())
        }.getOrDefault(relativeRef)
        val normBase = normalizeEntryPath(baseEntry)
        val baseDir = if ('/' in normBase) normBase.substringBeforeLast('/') else ""
        val combined = if (decoded.startsWith('/')) decoded.trimStart('/') else {
            if (baseDir.isEmpty()) decoded else "$baseDir/$decoded"
        }
        val stack = ArrayDeque<String>()
        combined.replace('\\', '/').split('/').forEach { seg ->
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return stack.joinToString("/")
    }

    private fun normalizeEntryPath(raw: String): String =
        raw.replace('\\', '/').trimStart('/')

    private val HTML_IMAGE_REF_REGEX = Regex(
        """<(?:img|image)\b[^>]*?(?:src|(?:xlink:)?href)\s*=\s*(?:"([^"]+)"|'([^']+)')""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
}
