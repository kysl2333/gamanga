package app.gamanga.desktop.data

import app.gamanga.desktop.source.ComicInfoMeta
import app.gamanga.desktop.source.isSupportedImageName
import app.gamanga.desktop.source.naturalCompare
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/** 批量导出单章输入项。 */
internal data class CbzExportChapterInput(
    val taskId: String,
    val sourceChapterId: String,
    val chapterName: String,
    val chapterDir: Path,
    val expectedPageCount: Int = 0,
    val taskUpdatedAt: Long = 0L,
)

/** 批量导出单章结果明细（用于精确映射进度与按章选择性清理原缓存）。 */
internal data class CbzExportChapterOutcome(
    val taskId: String,
    val sourceChapterId: String,
    val chapterName: String,
    val outputFile: Path?,
    val expectedPageCount: Int,
    val exportedPageCount: Int,
    val taskUpdatedAt: Long,
    val success: Boolean,
    val error: String? = null,
)

/** 批量导出整本漫画 .cbz 的结果统计。 */
internal data class CbzBatchExportResult(
    val exportedCount: Int,
    val skippedCount: Int,
    val outputDir: Path,
    val items: List<CbzExportChapterOutcome> = emptyList(),
)

private val WINDOWS_RESERVED_DEVICE_NAMES = setOf(
    "CON", "PRN", "AUX", "NUL",
    "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
    "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
)

private const val MAX_EXPORT_NAME_LENGTH = 120

/** 导出文件与目录名安全净化（过滤 Windows 非法字符、保留设备名、长度上限及首尾点/空白）。 */
internal fun sanitizeExportName(name: String, maxLength: Int = MAX_EXPORT_NAME_LENGTH): String {
    val cleaned = name
        .replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_")
        .trim()
        .trim('.', '_')
        .take(maxLength.coerceAtLeast(1))
        .trimEnd('.', ' ', '_')
    if (cleaned.isBlank()) return "untitled"
    val base = cleaned.substringBefore('.').trimEnd().uppercase()
    return if (base in WINDOWS_RESERVED_DEVICE_NAMES) "_$cleaned" else cleaned
}

/** 为超长标题预留后缀空间后再拼接，确保 `[源名]` / `(2)` / `_hash` 区分标识不被 120 字符上限截断。 */
private fun sanitizeExportNameWithSuffix(base: String, suffix: String): String {
    val cleanSuffix = suffix.replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_").trimEnd('.', ' ')
    val baseBudget = (MAX_EXPORT_NAME_LENGTH - cleanSuffix.length).coerceAtLeast(16)
    val truncatedBase = sanitizeExportName(base, maxLength = baseBudget)
    return sanitizeExportName("$truncatedBase$cleanSuffix")
}

private fun escapeXml(raw: String): String = buildString(raw.length) {
    raw.forEach { ch ->
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

/** 生成标准 ComicInfo.xml 字符串（UTF-8）。 */
internal fun buildComicInfoXml(meta: ComicInfoMeta, pageCount: Int): String = buildString {
    appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
    appendLine("<ComicInfo>")
    meta.title?.takeIf { it.isNotBlank() }?.let { appendLine("  <Title>${escapeXml(it)}</Title>") }
    meta.series?.takeIf { it.isNotBlank() }?.let { appendLine("  <Series>${escapeXml(it)}</Series>") }
    meta.writer?.takeIf { it.isNotBlank() }?.let { appendLine("  <Writer>${escapeXml(it)}</Writer>") }
    meta.summary?.takeIf { it.isNotBlank() }?.let { appendLine("  <Summary>${escapeXml(it)}</Summary>") }
    meta.year?.let { appendLine("  <Year>$it</Year>") }
    if (meta.tags.isNotEmpty()) {
        appendLine("  <Genre>${escapeXml(meta.tags.joinToString(", "))}</Genre>")
    }
    if (pageCount > 0) {
        appendLine("  <PageCount>$pageCount</PageCount>")
    }
    appendLine("</ComicInfo>")
}

/**
 * 将已下载章节目录无损导出为标准 `.cbz` 压缩包（图片条目走 STORED 零二次压缩，写临时文件再原子落盘）。
 */
internal object CbzExporter {

    fun exportChapterToCbz(
        chapterDir: Path,
        outputFile: Path,
        meta: ComicInfoMeta? = null,
        expectedPageCount: Int = 0,
    ): Result<Path> = runCatching {
        require(chapterDir.isDirectory()) { "章节缓存目录不存在" }
        val rawImages = Files.list(chapterDir).use { stream ->
            stream.filter { it.isRegularFile() && isSupportedImageName(it.name) && runCatching { Files.size(it) }.getOrDefault(0L) > 0L }.toList()
        }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        require(rawImages.isNotEmpty()) { "该话暂无可导出的本地图片" }
        val images = if (expectedPageCount > 0) {
            val byIndex = LinkedHashMap<Int, Path>()
            rawImages.forEach { p ->
                val idx = p.name.substringBeforeLast('.').toIntOrNull()
                if (idx != null && idx in 0 until expectedPageCount) {
                    val prev = byIndex[idx]
                    if (prev == null || Files.getLastModifiedTime(p) > Files.getLastModifiedTime(prev)) {
                        byIndex[idx] = p
                    }
                }
            }
            require(byIndex.size == expectedPageCount && (0 until expectedPageCount).all { it in byIndex }) {
                "该话本地页文件不完整（仅 ${byIndex.size}/$expectedPageCount 页）"
            }
            (0 until expectedPageCount).map { byIndex.getValue(it) }
        } else {
            rawImages
        }

        val target = if (outputFile.name.lowercase().endsWith(".cbz")) {
            outputFile
        } else {
            outputFile.resolveSibling("${outputFile.name}.cbz")
        }
        val parent = target.parent
        if (parent != null) Files.createDirectories(parent)

        val nativeEntries = buildList(images.size + if (meta != null) 1 else 0) {
            images.forEach { imgPath ->
                add(
                    app.gamanga.desktop.source.NativeCbzPackEntry(
                        name = imgPath.name,
                        sourcePath = imgPath,
                        deflate = false,
                    ),
                )
            }
            if (meta != null) {
                add(
                    app.gamanga.desktop.source.NativeCbzPackEntry(
                        name = "ComicInfo.xml",
                        inlineUtf8 = buildComicInfoXml(meta, images.size),
                        deflate = true,
                    ),
                )
            }
        }
        if (app.gamanga.desktop.source.NativeArchiveBridge.packCbz(target, nativeEntries)) {
            return@runCatching target
        }

        val tmpDir = parent ?: target.toAbsolutePath().parent
        val tmp = Files.createTempFile(tmpDir, "${target.name}.", ".tmp")
        val ioBuf = ByteArray(64 * 1024)
        try {
            ZipOutputStream(Files.newOutputStream(tmp), StandardCharsets.UTF_8).use { zos ->
                images.forEach { imgPath ->
                    val crc32 = CRC32()
                    var totalBytes = 0L
                    Files.newInputStream(imgPath).use { ins ->
                        while (true) {
                            val n = ins.read(ioBuf)
                            if (n <= 0) break
                            crc32.update(ioBuf, 0, n)
                            totalBytes += n
                        }
                    }
                    val entry = ZipEntry(imgPath.name).apply {
                        method = ZipEntry.STORED
                        size = totalBytes
                        compressedSize = totalBytes
                        crc = crc32.value
                    }
                    zos.putNextEntry(entry)
                    Files.newInputStream(imgPath).use { ins ->
                        while (true) {
                            val n = ins.read(ioBuf)
                            if (n <= 0) break
                            zos.write(ioBuf, 0, n)
                        }
                    }
                    zos.closeEntry()
                }
                if (meta != null) {
                    val xmlBytes = buildComicInfoXml(meta, images.size).toByteArray(StandardCharsets.UTF_8)
                    val entry = ZipEntry("ComicInfo.xml")
                    zos.putNextEntry(entry)
                    zos.write(xmlBytes)
                    zos.closeEntry()
                }
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            target
        } finally {
            runCatching { Files.deleteIfExists(tmp) }
        }
    }

    private const val ORIGIN_MARKER = ".gamanga-origin"

    private fun canReuseExportDir(dir: Path, originId: String): Boolean {
        if (!Files.exists(dir)) return true
        if (!Files.isDirectory(dir)) return false
        val marker = dir.resolve(ORIGIN_MARKER)
        if (Files.isRegularFile(marker)) {
            val recorded = runCatching { Files.readString(marker, StandardCharsets.UTF_8).trim() }.getOrNull()
            return recorded == originId
        }
        return runCatching { Files.list(dir).use { s -> s.findAny().isEmpty } }.getOrDefault(false)
    }

    /**
     * 解析整本导出目录：同源同本复用原目录；不同源或不同作品撞名时自动追加 `[源名]` 逻辑区分，
     * 避免同名不同源的章节混写覆盖。
     */
    internal fun resolveExportDirectory(
        targetParentDir: Path,
        mangaTitle: String,
        sourceLabel: String? = null,
        originId: String? = null,
    ): Path {
        val baseName = sanitizeExportName(mangaTitle)
        val baseDir = targetParentDir.resolve(baseName)
        if (originId.isNullOrBlank()) return baseDir
        if (canReuseExportDir(baseDir, originId)) return baseDir

        val cleanSource = sourceLabel?.trim()?.takeIf { it.isNotEmpty() }
        val labeledBase = if (cleanSource != null) {
            sanitizeExportNameWithSuffix(mangaTitle, " [$cleanSource]")
        } else {
            baseName
        }
        val labeledDir = targetParentDir.resolve(labeledBase)
        if (labeledBase != baseName && canReuseExportDir(labeledDir, originId)) return labeledDir

        for (index in 2..99) {
            val numbered = targetParentDir.resolve(sanitizeExportNameWithSuffix(labeledBase, " ($index)"))
            if (canReuseExportDir(numbered, originId)) return numbered
        }
        val hashSuffix = "_${originId.hashCode().toUInt().toString(16)}"
        return targetParentDir.resolve(sanitizeExportNameWithSuffix(labeledBase, hashSuffix))
    }

    fun exportMangaChaptersToCbzDirectory(
        mangaTitle: String,
        author: String?,
        chapters: List<CbzExportChapterInput>,
        targetParentDir: Path,
        sourceLabel: String? = null,
        originId: String? = null,
    ): Result<CbzBatchExportResult> = runCatching {
        val outDir = resolveExportDirectory(targetParentDir, mangaTitle, sourceLabel, originId)
        Files.createDirectories(outDir)
        if (!originId.isNullOrBlank()) {
            runCatching {
                Files.writeString(outDir.resolve(ORIGIN_MARKER), originId.trim(), StandardCharsets.UTF_8)
            }
        }
        var exported = 0
        var skipped = 0
        val outcomes = mutableListOf<CbzExportChapterOutcome>()
        chapters.forEachIndexed { idx, item ->
            val safeCh = sanitizeExportName(item.chapterName)
            val fileName = "%03d_%s.cbz".format(idx + 1, safeCh)
            val meta = ComicInfoMeta(
                title = item.chapterName,
                series = mangaTitle,
                writer = author,
            )
            val targetPath = outDir.resolve(fileName)
            val res = exportChapterToCbz(
                chapterDir = item.chapterDir,
                outputFile = targetPath,
                meta = meta,
                expectedPageCount = item.expectedPageCount,
            )
            val outPath = res.getOrNull()
            if (outPath != null &&
                Files.isRegularFile(outPath) &&
                runCatching { Files.size(outPath) }.getOrDefault(0L) > 0L
            ) {
                exported++
                outcomes += CbzExportChapterOutcome(
                    taskId = item.taskId,
                    sourceChapterId = item.sourceChapterId,
                    chapterName = item.chapterName,
                    outputFile = outPath,
                    expectedPageCount = item.expectedPageCount,
                    exportedPageCount = if (item.expectedPageCount > 0) item.expectedPageCount else 0,
                    taskUpdatedAt = item.taskUpdatedAt,
                    success = true,
                )
            } else {
                skipped++
                outcomes += CbzExportChapterOutcome(
                    taskId = item.taskId,
                    sourceChapterId = item.sourceChapterId,
                    chapterName = item.chapterName,
                    outputFile = null,
                    expectedPageCount = item.expectedPageCount,
                    exportedPageCount = 0,
                    taskUpdatedAt = item.taskUpdatedAt,
                    success = false,
                    error = res.exceptionOrNull()?.message ?: "导出产物校验失败",
                )
            }
        }
        require(exported > 0) { "没有找到可导出的已完成章节" }
        CbzBatchExportResult(
            exportedCount = exported,
            skippedCount = skipped,
            outputDir = outDir,
            items = outcomes,
        )
    }

    fun exportMangaToCbzDirectory(
        mangaTitle: String,
        author: String?,
        chapters: List<Pair<String, Path>>,
        targetParentDir: Path,
        sourceLabel: String? = null,
        originId: String? = null,
    ): Result<CbzBatchExportResult> = exportMangaChaptersToCbzDirectory(
        mangaTitle = mangaTitle,
        author = author,
        chapters = chapters.mapIndexed { idx, (name, dir) ->
            CbzExportChapterInput(
                taskId = "legacy-$idx",
                sourceChapterId = "legacy-$idx",
                chapterName = name,
                chapterDir = dir,
            )
        },
        targetParentDir = targetParentDir,
        sourceLabel = sourceLabel,
        originId = originId,
    )
}
