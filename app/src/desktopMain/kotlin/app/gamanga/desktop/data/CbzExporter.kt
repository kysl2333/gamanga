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

/** 批量导出整本漫画 .cbz 的结果统计。 */
internal data class CbzBatchExportResult(
    val exportedCount: Int,
    val skippedCount: Int,
    val outputDir: Path,
)

/** 导出文件与目录名安全净化（过滤 Windows 非法字符及首尾点/空白）。 */
internal fun sanitizeExportName(name: String): String {
    val cleaned = name
        .replace(Regex("""[\\/:*?"<>|\r\n]+"""), "_")
        .trim()
        .trim('.', '_')
    return cleaned.ifBlank { "untitled" }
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
    ): Result<Path> = runCatching {
        require(chapterDir.isDirectory()) { "章节缓存目录不存在" }
        val images = Files.list(chapterDir).use { stream ->
            stream.filter { it.isRegularFile() && isSupportedImageName(it.name) }.toList()
        }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        require(images.isNotEmpty()) { "该话暂无可导出的本地图片" }

        val target = if (outputFile.name.lowercase().endsWith(".cbz")) {
            outputFile
        } else {
            outputFile.resolveSibling("${outputFile.name}.cbz")
        }
        val parent = target.parent
        if (parent != null) Files.createDirectories(parent)

        val tmp = target.resolveSibling("${target.name}.tmp")
        try {
            ZipOutputStream(Files.newOutputStream(tmp), StandardCharsets.UTF_8).use { zos ->
                images.forEach { imgPath ->
                    val bytes = Files.readAllBytes(imgPath)
                    val crc = CRC32().apply { update(bytes) }.value
                    val entry = ZipEntry(imgPath.name).apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = bytes.size.toLong()
                        this.crc = crc
                    }
                    zos.putNextEntry(entry)
                    zos.write(bytes)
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

    fun exportMangaToCbzDirectory(
        mangaTitle: String,
        author: String?,
        chapters: List<Pair<String, Path>>,
        targetParentDir: Path,
    ): Result<CbzBatchExportResult> = runCatching {
        val dirName = sanitizeExportName(mangaTitle)
        val outDir = targetParentDir.resolve(dirName)
        Files.createDirectories(outDir)
        var exported = 0
        var skipped = 0
        chapters.forEachIndexed { idx, (chapterName, chapterDir) ->
            val safeCh = sanitizeExportName(chapterName)
            val fileName = "%03d_%s.cbz".format(idx + 1, safeCh)
            val meta = ComicInfoMeta(
                title = chapterName,
                series = mangaTitle,
                writer = author,
            )
            val res = exportChapterToCbz(chapterDir, outDir.resolve(fileName), meta)
            if (res.isSuccess) exported++ else skipped++
        }
        require(exported > 0) { "没有找到可导出的已完成章节" }
        CbzBatchExportResult(exportedCount = exported, skippedCount = skipped, outputDir = outDir)
    }
}
