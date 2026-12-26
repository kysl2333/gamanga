package app.gamanga.desktop.source

import app.gamanga.desktop.data.ScanIgnoreRules
import app.gamanga.desktop.model.SourceId
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isHidden
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

internal fun formatLocalChapterDisplayName(rawName: String): String =
    formatLocalNumberFirst(rawName, allowTrailingNumber = true)

internal fun formatLocalTitleDisplayName(rawTitle: String): String {
    val trimmed = rawTitle.trim()
    if (trimmed.isEmpty()) return rawTitle
    if (MULTI_VOLUME_RANGE_REGEX.containsMatchIn(trimmed)) return trimmed
    return formatLocalNumberFirst(trimmed, allowTrailingNumber = false)
}

private fun formatLocalNumberFirst(raw: String, allowTrailingNumber: Boolean): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return raw
    if (ALREADY_NUMBER_FIRST_REGEX.containsMatchIn(trimmed)) return trimmed

    val match = findBestVolumeOrChapterMatch(trimmed, allowTrailingNumber) ?: return trimmed
    val rawToken = match.value.trim()
    val token = normalizeChapterToken(rawToken)
    val left = trimmed.substring(0, match.range.first)
    val right = trimmed.substring(match.range.last + 1)
    val rest = cleanResidualTitle(left, right)
    return if (rest.isEmpty()) token else "$token · $rest"
}

private fun findBestVolumeOrChapterMatch(text: String, allowTrailingNumber: Boolean): MatchResult? {
    val explicitMatches = listOf(EXPLICIT_ZH_REGEX, EXPLICIT_EN_REGEX, EXPLICIT_EXTRA_REGEX)
        .flatMap { regex -> regex.findAll(text).toList() }
        .filterNot { m -> isPartOfRangeOrTechToken(text, m) }
    if (explicitMatches.isNotEmpty()) {
        return explicitMatches.last()
    }
    if (!allowTrailingNumber) return null
    val trailing = TRAILING_NUMBER_REGEX.find(text) ?: return null
    val numGroup = trailing.groups[1] ?: return null
    val numVal = numGroup.value
    if (isDisallowedTrailingNumber(text, numGroup.range.first, numVal)) return null
    return trailing
}

private fun isPartOfRangeOrTechToken(text: String, match: MatchResult): Boolean {
    val after = text.substring(match.range.last + 1)
    if (after.startsWith("-") || after.startsWith("~") || after.startsWith("～") || after.startsWith("—")) {
        val afterOp = after.drop(1).trimStart()
        if (afterOp.isNotEmpty() && (afterOp[0].isDigit() || afterOp.startsWith("vol", ignoreCase = true) || afterOp.startsWith("ch", ignoreCase = true) || afterOp.startsWith("第"))) {
            return true
        }
    }
    val before = text.substring(0, match.range.first)
    if (before.endsWith("-") || before.endsWith("~") || before.endsWith("～") || before.endsWith("—")) {
        val beforeOp = before.dropLast(1).trimEnd()
        if (EXPLICIT_TAIL_NUM_REGEX.containsMatchIn(beforeOp)) {
            return true
        }
    }
    val tailChars = after.trimStart()
    if (tailChars.isNotEmpty() && tailChars[0] in DISALLOWED_UNIT_CHARS) return true
    if (match.value.trimStart().startsWith("v", ignoreCase = true) && after.startsWith(".")) {
        val postDot = after.drop(1)
        if (postDot.isNotEmpty() && postDot[0].isDigit()) return true
    }
    return false
}

private fun isDisallowedTrailingNumber(text: String, numStart: Int, numStr: String): Boolean {
    val intPart = numStr.substringBefore('.').toIntOrNull() ?: return true
    if (numStr.substringBefore('.').length == 4 && intPart in 1900..2099) return true
    if (numStart > 0) {
        val chBefore = text[numStart - 1]
        if (chBefore == '(' || chBefore == '（' || chBefore == 'x' || chBefore == 'X' || chBefore == '×' || chBefore == '.') {
            return true
        }
        val tail = text.substring(numStart)
        if (TECH_NUMBER_SUFFIX_REGEX.containsMatchIn(tail)) return true
    }
    return false
}

private fun normalizeChapterToken(token: String): String =
    token.replace(Regex("""\s+"""), " ")
        .replace(Regex("""^(Vol|Ch|Ep|Part|No)\s*\.?\s*""", RegexOption.IGNORE_CASE)) { m ->
            val head = m.groupValues[1].lowercase().replaceFirstChar { it.uppercase() }
            if (head == "Part") "Part " else "$head."
        }
        .trim()

private fun cleanResidualTitle(left: String, right: String): String {
    val cleanLeft = left.trimEnd { it.isWhitespace() || it in charArrayOf('-', '_', '—', '·', '・', '|') }
    val cleanRight = right.trimStart { it.isWhitespace() || it in charArrayOf('-', '_', '—', '·', '・', '|') }
    val merged = buildString {
        append(cleanLeft)
        if (cleanLeft.isNotEmpty() && cleanRight.isNotEmpty()) append(' ')
        append(cleanRight)
    }
    return merged
        .replace(Regex("""\[\s*]|\(\s*\)|【\s*】|（\s*）"""), " ")
        .replace(Regex("""\s{2,}"""), " ")
        .trim { it.isWhitespace() || it in charArrayOf('-', '_', '—', '·', '・', '|') }
}

private val ALREADY_NUMBER_FIRST_REGEX = Regex(
    """^(?:第\s*\d+|(?:Vol(?:ume)?|Ch(?:ap(?:ter)?)?|Ep(?:isode)?|Part|No\.?)\s*[.#]?\s*\d+|\d+(?:\.\d+)?(?:\s*[卷巻话話章节集回册冊])?$)""",
    RegexOption.IGNORE_CASE,
)
private val MULTI_VOLUME_RANGE_REGEX = Regex(
    """(?:Vol(?:ume)?\.?\s*\d+[-~～—](?:Vol(?:ume)?\.?\s*)?\d+|第\s*\d+\s*[-~～—]\s*\d+\s*[卷巻话話章节集回册冊])""",
    RegexOption.IGNORE_CASE,
)
private val EXPLICIT_ZH_REGEX = Regex(
    """(?:第\s*\d+(?:\.\d+)?\s*[卷巻话話章节集回册冊部篇幕期]|(?<=[\s\[【(（_-])\d+(?:\.\d+)?\s*[卷巻话話章节集回册冊])"""
)
private val EXPLICIT_EN_REGEX = Regex(
    """(?<![A-Za-z0-9])(?:(?:Vol(?:ume)?|Ch(?:ap(?:ter)?)?|Ep(?:isode)?|Part|No\.?)\s*[.#]?\s*\d+(?:\.\d+)?|v\d{1,3}(?:\.\d+)?)(?![A-Za-z0-9])""",
    RegexOption.IGNORE_CASE,
)
private val EXPLICIT_EXTRA_REGEX = Regex(
    """(?<![A-Za-z0-9])(?:番外|特典|SP|EX|Omake)\s*\.?\s*\d+(?:\.\d+)?(?![A-Za-z0-9])""",
    RegexOption.IGNORE_CASE,
)
private val EXPLICIT_TAIL_NUM_REGEX = Regex("""\d+(?:\.\d+)?\s*(?:[卷巻话話章节集回册冊])?$""")
private val TRAILING_NUMBER_REGEX = Regex("""(?<=[\s_-])(\d{1,4}(?:\.\d)?)$""")
private val TECH_NUMBER_SUFFIX_REGEX = Regex("""^\d+(?:p|fps|bit)\b""", RegexOption.IGNORE_CASE)
private val DISALLOWED_UNIT_CHARS = setOf('月', '年', '日', '天', '世', '秒', '分', '时', '人', '个', '次', '万', '亿', '%', '岁', '级')

enum class FolderImportMode {
    SINGLE_MANGA,
    BATCH_COLLECTION,
    AUTO_SMART,
}

/** ComicInfo.xml 结构化元数据。 */
internal data class ComicInfoMeta(
    val title: String? = null,
    val series: String? = null,
    val writer: String? = null,
    val summary: String? = null,
    val year: Int? = null,
    val tags: List<String> = emptyList(),
)

private val SUPPORTED_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "jxl", "avif")
internal val SUPPORTED_ARCHIVE_EXTS = setOf("cbz", "zip", "cbr", "rar", "cb7", "7z", "pdf", "epub")

/** 判断文件名是否为本地源支持的图片（排除 macOS 资源叉与隐藏文件）。 */
internal fun isSupportedImageName(name: String): Boolean {
    val norm = name.replace('\\', '/')
    if (norm.startsWith("__MACOSX/", ignoreCase = true)) return false
    val leaf = norm.substringAfterLast('/')
    if (leaf.isEmpty() || leaf.startsWith('.') || leaf.startsWith("._")) return false
    val ext = leaf.substringAfterLast('.', "").lowercase()
    return ext in SUPPORTED_IMAGE_EXTS
}

internal fun isSupportedArchivePath(path: Path): Boolean =
    path.isRegularFile() && path.extension.lowercase() in SUPPORTED_ARCHIVE_EXTS

/**
 * 自然排序比较：ASCII 数字段按真实数值比较（第2话 < 第10话），文字段按忽略大小写比较。
 *
 * CONSTRAINT: 仅识别 ASCII `'0'..'9'`，避免 Unicode 全角数字与普通字符混用破坏严格弱序触发 TimSort 崩溃。
 */
internal fun naturalCompare(a: String, b: String): Int {
    var i = 0
    var j = 0
    val na = a.length
    val nb = b.length
    while (i < na && j < nb) {
        val ca = a[i]
        val cb = b[j]
        if (ca in '0'..'9' && cb in '0'..'9') {
            var ei = i
            while (ei < na && a[ei] in '0'..'9') ei++
            var ej = j
            while (ej < nb && b[ej] in '0'..'9') ej++
            val sa = a.substring(i, ei).trimStart('0')
            val sb = b.substring(j, ej).trimStart('0')
            if (sa.length != sb.length) return sa.length.compareTo(sb.length)
            val cmp = sa.compareTo(sb)
            if (cmp != 0) return cmp
            val lenCmp = (ei - i).compareTo(ej - j)
            if (lenCmp != 0) return lenCmp
            i = ei
            j = ej
        } else {
            val lc = ca.lowercaseChar().compareTo(cb.lowercaseChar())
            if (lc != 0) return lc
            i++
            j++
        }
    }
    return na.compareTo(nb)
}

/** 安全解析 ComicInfo.xml 字节，禁用外部实体，损坏或缺失字段时降级返回 null。 */
internal fun parseComicInfoXml(bytes: ByteArray): ComicInfoMeta? = runCatching {
    val doc = LocalArchiveContainer.secureXmlFactory().newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    val root = doc.documentElement ?: return@runCatching null

    fun textOf(tag: String): String? {
        val nodes = root.getElementsByTagName(tag)
        if (nodes.length == 0) return null
        return nodes.item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }
    }

    val rawTags = listOfNotNull(textOf("Genre"), textOf("Tags"))
        .flatMap { it.split(',', '，', ';', '；') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

    ComicInfoMeta(
        title = textOf("Title"),
        series = textOf("Series"),
        writer = textOf("Writer") ?: textOf("Penciller") ?: textOf("Author"),
        summary = textOf("Summary"),
        year = textOf("Year")?.toIntOrNull(),
        tags = rawTags,
    )
}.getOrNull()

/**
 * CBZ/ZIP 条目按需流式读取器，严禁在磁盘生成临时解压目录。
 * 协议格式：`cbz://read?zip=<b64>&entry=<b64>`
 */
internal object LocalArchiveImageReader {

    private const val PREFIX = "cbz://read?"
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun isLocalArchiveUri(url: String?): Boolean =
        url != null && url.startsWith(PREFIX)

    fun buildUri(zipPath: Path, entryName: String): String {
        val z = encoder.encodeToString(zipPath.toAbsolutePath().normalize().toString().toByteArray(StandardCharsets.UTF_8))
        val e = encoder.encodeToString(entryName.toByteArray(StandardCharsets.UTF_8))
        return "${PREFIX}zip=$z&entry=$e"
    }

    fun parseUri(url: String): Pair<Path, String>? {
        if (!isLocalArchiveUri(url)) return null
        val query = url.removePrefix(PREFIX)
        var zipB64: String? = null
        var entryB64: String? = null
        query.split('&').forEach { part ->
            val k = part.substringBefore('=')
            val v = part.substringAfter('=', "")
            when (k) {
                "zip" -> zipB64 = v
                "entry" -> entryB64 = v
            }
        }
        val z = zipB64 ?: return null
        val e = entryB64 ?: return null
        return runCatching {
            val zipStr = String(decoder.decode(z), StandardCharsets.UTF_8)
            val entryStr = String(decoder.decode(e), StandardCharsets.UTF_8)
            Paths.get(zipStr) to entryStr
        }.getOrNull()
    }

    fun readBytes(url: String): ByteArray {
        val (archivePath, entryName) = parseUri(url) ?: error("无效的本地压缩包图片地址")
        if (!Files.isRegularFile(archivePath)) error("找不到本地文件：$archivePath")
        return LocalArchiveContainer.readEntryBytes(archivePath, entryName)
    }

    fun readBytesForThumbnail(url: String, maxSidePx: Int): ByteArray? {
        val (archivePath, entryName) = parseUri(url) ?: return null
        if (!Files.isRegularFile(archivePath)) return null
        return LocalArchiveContainer.readEntryBytesForThumbnail(archivePath, entryName, maxSidePx)
    }

    internal fun readZipEntryBytes(zipPath: Path, entryName: String): ByteArray =
        LocalArchiveContainer.readZipEntryBytesCached(zipPath, entryName)

    internal fun <T> openZipReadingEntry(zipPath: Path, block: (ZipFile) -> T): T =
        LocalArchiveContainer.openZipFile(zipPath).use(block)

    internal fun listZipEntries(zipPath: Path): List<String> {
        NativeArchiveBridge.listZipEntries(zipPath)?.let { return it }
        return openZipReadingEntry(zipPath) { zip ->
            val result = ArrayList<String>()
            val entries = zip.entries()
            var count = 0
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                count++
                if (count > LocalArchiveContainer.MAX_ARCHIVE_ENTRIES) {
                    throw IllegalStateException("压缩包条目数超过安全上限（>${LocalArchiveContainer.MAX_ARCHIVE_ENTRIES}）")
                }
                if (!entry.isDirectory) {
                    result += entry.name
                }
            }
            result
        }
    }

    internal fun readOptionalZipEntry(zipPath: Path, exactOrSuffix: String): ByteArray? {
        when (val native = NativeArchiveBridge.readOptionalZipEntry(zipPath, exactOrSuffix)) {
            is NativeOptionalReadResult.Found -> return native.bytes
            is NativeOptionalReadResult.NotFound,
            is NativeOptionalReadResult.RejectedLimit,
            -> return null
            is NativeOptionalReadResult.Unavailable -> Unit
        }
        return runCatching {
            openZipReadingEntry(zipPath) { zip ->
                val entry: ZipEntry? = zip.getEntry(exactOrSuffix)
                    ?: zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.equals(exactOrSuffix, ignoreCase = true) }
                    ?: zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.substringAfterLast('/').equals(exactOrSuffix, ignoreCase = true) }
                entry?.let { zip.getInputStream(it).use { s -> LocalArchiveContainer.readBoundedBytes(s) } }
            }
        }.getOrNull()
    }
}

/**
 * 本地漫画源适配器（文件夹、`.cbz` / `.zip` 及 `ComicInfo.xml` 元数据）。
 *
 * CONSTRAINT: 本地 `sourceMangaId` / `chapterId` 使用 URL-safe Base64（无 `:` 和 `#`），
 * 与 `local:<mangaId>` 及 `<localMangaId>#<chapterId>` 命名规范完全兼容。
 */
object LocalMangaSource : SourceAdapter {

    override val id: SourceId = SourceId.LOCAL
    override val capabilities: SourceCapabilities = SourceCapabilities.LOCAL
    override val displayName: String = "本地漫画"

    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encodePathId(path: Path): String =
        encoder.encodeToString(path.toAbsolutePath().normalize().toString().toByteArray(StandardCharsets.UTF_8))

    fun decodePathId(id: String): Path? {
        if (WebDavLibrarySource.isWebDavMangaId(id) ||
            app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(id)
        ) {
            return null
        }
        return runCatching {
            Paths.get(String(decoder.decode(id), StandardCharsets.UTF_8))
        }.getOrNull()
    }

    private fun encodeDirChapterId(dir: Path): String = "d_" + encodePathId(dir)

    internal fun encodeArchiveChapterId(zip: Path, subDirPrefix: String = ""): String {
        val z = encodePathId(zip)
        if (subDirPrefix.isEmpty()) return "z_$z"
        val sub = encoder.encodeToString(subDirPrefix.toByteArray(StandardCharsets.UTF_8))
        return "s_${z}.$sub"
    }

    internal fun encodeArchiveRootChapterId(zip: Path): String = "r_" + encodePathId(zip)

    private fun archiveEntryDir(entryName: String): String {
        val sep = LocalArchiveContainer.NESTED_ARCHIVE_SEP
        if (sep in entryName) {
            val outer = entryName.substringBefore(sep).replace('\\', '/')
            val inner = entryName.substringAfter(sep).replace('\\', '/')
            return if ('/' in inner) "$outer$sep${inner.substringBeforeLast('/')}" else outer
        }
        val norm = entryName.replace('\\', '/')
        return if ('/' in norm) norm.substringBeforeLast('/') else ""
    }

    private fun archiveChapterLabel(subDir: String, fallback: String): String {
        val sep = LocalArchiveContainer.NESTED_ARCHIVE_SEP
        if (sep in subDir) {
            val outerName = subDir.substringBefore(sep).substringAfterLast('/').substringBeforeLast('.')
            val innerDir = subDir.substringAfter(sep).substringAfterLast('/')
            return when {
                outerName.isNotBlank() && innerDir.isNotBlank() -> "$outerName · $innerDir"
                innerDir.isNotBlank() -> innerDir
                outerName.isNotBlank() -> outerName
                else -> fallback
            }
        }
        val tail = subDir.substringAfterLast('/')
        if (LocalArchiveContainer.isNestedArchiveEntryPath(tail, maxFolderDepth = 0)) {
            return tail.substringBeforeLast('.').ifBlank { fallback }
        }
        return tail.ifBlank { fallback }
    }

    private fun shouldSplitArchiveGroups(grouped: Map<String, List<String>>): Boolean =
        grouped.size > 1 && grouped.keys.count { it.isNotEmpty() } > 1

    /** 探测并构建本地路径（文件夹或 `.cbz` / `.zip`）对应的详情与章节目录。 */
    fun inspectPath(
        path: Path,
        forceRefresh: Boolean = false,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled(),
        scanRoot: Path? = null,
    ): Pair<SourceManga, List<SourceChapter>>? {
        val norm = path.toAbsolutePath().normalize()
        if (norm.isDirectory()) return inspectDirectory(norm, forceRefresh, ignoreRules, scanRoot)
        if (isSupportedArchivePath(norm)) return inspectArchive(norm, forceRefresh)
        return null
    }

    /**
     * 轻量变化检测：仅做单次顶层 `Files.list` / 文件存在性检查，不打开目录内任何压缩包或 PDF。
     * 用于详情页已有完整数据库章节时跳过 5 秒以上的全量归档重扫；若新增/删除章节文件则返回 true 触发自动刷新。
     */
    internal fun hasLocalDetailsChanged(
        mangaId: String,
        knownChapters: List<SourceChapter>,
        hasCover: Boolean,
    ): Boolean {
        if (app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(mangaId)) return false
        if (WebDavLibrarySource.isWebDavMangaId(mangaId)) return knownChapters.isEmpty()
        if (knownChapters.isEmpty() || !hasCover) return true
        val path = decodePathId(mangaId)?.toAbsolutePath()?.normalize() ?: return true
        if (!Files.exists(path)) return true
        if (isSupportedArchivePath(path)) {
            val size = runCatching { Files.size(path) }.getOrDefault(0L)
            return size <= 0L || LocalArchiveContainer.isArchiveStaleInCache(path)
        }
        if (!path.isDirectory()) return true

        val entries = runCatching { Files.list(path).use { it.toList() } }.getOrNull() ?: return true
        val knownIds = knownChapters.mapTo(HashSet(knownChapters.size)) { it.id }

        val archiveChildren = mutableListOf<Path>()
        val dirChildren = mutableListOf<Path>()
        for (child in entries) {
            if (child.name.startsWith('.')) continue
            when {
                isSupportedArchivePath(child) -> archiveChildren.add(child)
                child.isDirectory() -> dirChildren.add(child)
            }
        }

        if (archiveChildren.isEmpty() && dirChildren.isEmpty()) {
            // 扁平单话图片目录：只核对单章 ID 与图片数量
            val selfId = encodeDirChapterId(path)
            if (knownChapters.size != 1 || knownChapters[0].id != selfId) return true
            val imgCount = entries.count { it.isRegularFile() && isSupportedImageName(it.name) }
            return imgCount == 0 || imgCount != knownChapters[0].pageCount
        }

        val currentCandidateIds = HashSet<String>(archiveChildren.size + dirChildren.size)
        for (archive in archiveChildren) {
            val cid = encodeArchiveChapterId(archive)
            currentCandidateIds += cid
            if (cid !in knownIds) return true
        }
        for (subDir in dirChildren) {
            val cid = encodeDirChapterId(subDir)
            currentCandidateIds += cid
            val directImages = listDirImages(subDir)
            if (directImages.isNotEmpty()) {
                if (cid !in knownIds) return true
            } else {
                // 覆盖最多 2 层包装目录穿透（如 漫画/外层目录/章节目录或归档）
                val subEntries = runCatching {
                    Files.list(subDir).use { s -> s.toList() }
                }.getOrDefault(emptyList())
                for (grand in subEntries) {
                    if (grand.name.startsWith('.')) continue
                    when {
                        isSupportedArchivePath(grand) -> {
                            val gcid = encodeArchiveChapterId(grand)
                            currentCandidateIds += gcid
                            if (gcid !in knownIds) return true
                        }
                        grand.isDirectory() -> {
                            val gcid = encodeDirChapterId(grand)
                            currentCandidateIds += gcid
                            if (gcid !in knownIds && listDirImages(grand).isNotEmpty()) return true
                        }
                    }
                }
            }
        }
        // 只要已知章节中有一项已从目录中消失或重命名，即触发刷新
        return knownIds.any { it !in currentCandidateIds }
    }

    /** 仅读取目录根下的 `ComicInfo.xml`（< 1ms，不碰任何压缩包），用于详情页快速补全作者/简介。 */
    internal fun readFastRootComicInfo(mangaId: String): ComicInfoMeta? {
        val path = decodePathId(mangaId)?.toAbsolutePath()?.normalize() ?: return null
        if (!path.isDirectory()) return null
        val xml = path.resolve("ComicInfo.xml")
        if (!xml.isRegularFile()) return null
        return runCatching { Files.readAllBytes(xml) }.getOrNull()?.let(::parseComicInfoXml)
    }

    /**
     * 按导入模式将目标路径解析为一部或多部待收录的独立漫画路径。
     */
    fun discoverMangaTargets(
        path: Path,
        mode: FolderImportMode = FolderImportMode.AUTO_SMART,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled(),
        scanRoot: Path? = null,
    ): List<Path> {
        val norm = path.toAbsolutePath().normalize()
        val effectiveRoot = scanRoot?.toAbsolutePath()?.normalize() ?: norm
        if (!Files.exists(norm)) return emptyList()
        if (isSupportedArchivePath(norm)) return listOf(norm)
        if (!norm.isDirectory()) return emptyList()
        if (mode == FolderImportMode.SINGLE_MANGA) return listOf(norm)

        val entries = runCatching { Files.list(norm).use { it.toList() } }.getOrDefault(emptyList())
            .map { it.toAbsolutePath().normalize() }
            .filterNot {
                it.name.startsWith('.') ||
                    runCatching { it.isHidden() }.getOrDefault(false) ||
                    ignoreRules.isIgnored(effectiveRoot, it)
            }

        val validChildren = entries.filter { child ->
            (child.isDirectory() || isSupportedArchivePath(child)) &&
                runCatching {
                    inspectPath(child, ignoreRules = ignoreRules, scanRoot = effectiveRoot)?.second?.isNotEmpty() == true
                }.getOrDefault(false)
        }

        if (mode == FolderImportMode.BATCH_COLLECTION) {
            return if (validChildren.isNotEmpty()) validChildren else listOf(norm)
        }

        // AUTO_SMART：有 ComicInfo.xml 或根下直接含正文图片（非 cover.*），优先按单部处理
        val hasRootComicInfo = entries.any { it.isRegularFile() && it.name.equals("ComicInfo.xml", ignoreCase = true) }
        val hasRootContentImages = entries.any {
            it.isRegularFile() &&
                isSupportedImageName(it.name) &&
                !it.nameWithoutExtension.equals("cover", ignoreCase = true)
        }
        if (hasRootComicInfo || hasRootContentImages) {
            return listOf(norm)
        }

        if (validChildren.size < 2) return listOf(norm)

        // 若存在嵌套章节（子目录内还有章节子目录或子压缩包），则父目录明确是合集容器
        val hasNestedContainer = validChildren.any { child ->
            child.isDirectory() && directoryHasNestedChapterContainer(child)
        }
        if (hasNestedContainer) return validChildren

        // 若全为归档或存在归档与目录混排：先判断是否为「同一部漫画的多卷/多话压缩包」
        val allArchiveChildren = validChildren.all { isSupportedArchivePath(it) }
        if (allArchiveChildren) {
            val archiveNames = validChildren.map { it.nameWithoutExtension }
            val volumeLikeCount = archiveNames.count { looksLikeChapterDirName(it) || VOLUME_OR_CH_IN_ARCHIVE_REGEX.containsMatchIn(it) }
            if (volumeLikeCount * 2 >= validChildren.size) {
                return listOf(norm)
            }
        }
        val allDirChildren = validChildren.filter { it.isDirectory() }
        val chapterLikeCount = allDirChildren.count { looksLikeChapterDirName(it.name) }
        return if (chapterLikeCount == 0 && validChildren.size >= 2) {
            validChildren
        } else {
            listOf(norm)
        }
    }

    private fun directoryHasNestedChapterContainer(dir: Path): Boolean = runCatching {
        Files.list(dir).use { stream ->
            stream.anyMatch { sub ->
                !sub.name.startsWith('.') &&
                    ((sub.isDirectory() && listDirImages(sub).isNotEmpty()) || isSupportedArchivePath(sub))
            }
        }
    }.getOrDefault(false)

    private fun looksLikeChapterDirName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        return CHAPTER_DIR_REGEX.containsMatchIn(trimmed) || NUMERIC_DIR_REGEX.matches(trimmed)
    }

    private val CHAPTER_DIR_REGEX = Regex(
        """(第\s*\d+|^\s*(ch|chap|chapter|ep|episode|vol|volume|part)\b|\d+\s*[话話卷集回章节]|番外|序章|序幕|终章|尾声|特典|单行本)""",
        RegexOption.IGNORE_CASE,
    )
    private val VOLUME_OR_CH_IN_ARCHIVE_REGEX = Regex(
        """(?<![A-Za-z0-9])(?:Vol(?:ume)?|Ch(?:ap(?:ter)?)?|Ep(?:isode)?|Part)\s*[.#]?\s*\d+""",
        RegexOption.IGNORE_CASE,
    )
    private val NUMERIC_DIR_REGEX = Regex("""^(?:v?\d{1,4}(?:[._-]\d{1,2})?)$""", RegexOption.IGNORE_CASE)

    private fun inspectDirectory(
        dir: Path,
        forceRefresh: Boolean = false,
        ignoreRules: ScanIgnoreRules.CompiledRules = ScanIgnoreRules.defaultCompiled(),
        scanRoot: Path? = null,
    ): Pair<SourceManga, List<SourceChapter>>? {
        val effectiveRoot = scanRoot?.toAbsolutePath()?.normalize() ?: dir
        val comicInfo = dir.resolve("ComicInfo.xml").takeIf { it.isRegularFile() }
            ?.let { runCatching { Files.readAllBytes(it) }.getOrNull()?.let(::parseComicInfoXml) }

        val entries = Files.list(dir).use { stream -> stream.toList() }
        val coverFile = entries.firstOrNull {
            it.isRegularFile() && it.nameWithoutExtension.equals("cover", ignoreCase = true) && isSupportedImageName(it.name)
        }

        val chapterSources = mutableListOf<Triple<String, SourceChapter, String?>>()
        entries.forEach { child ->
            if (child.name.startsWith('.') || ignoreRules.isIgnored(effectiveRoot, child)) return@forEach
            when {
                child.isDirectory() -> {
                    val imgs = listDirImages(child)
                    if (imgs.isNotEmpty()) {
                        chapterSources += Triple(
                            child.name,
                            SourceChapter(
                                id = encodeDirChapterId(child),
                                name = child.name,
                                index = 0,
                                pageCount = imgs.size,
                                kind = chapterKindOf(child.name),
                            ),
                            imgs.first().toUri().toString(),
                        )
                    } else {
                        val grandChildren = runCatching { Files.list(child).use { it.toList() } }.getOrDefault(emptyList())
                            .filter { !it.name.startsWith('.') && !ignoreRules.isIgnored(effectiveRoot, it) }
                        val onlyGrand = grandChildren.singleOrNull()?.takeIf { it.isDirectory() }
                        val deepChildImgs = if (onlyGrand != null && listDirImages(onlyGrand).isEmpty()) {
                            resolveDirImages(child, maxPenetrateDepth = 2)
                        } else {
                            emptyList()
                        }
                        if (deepChildImgs.isNotEmpty()) {
                            chapterSources += Triple(
                                child.name,
                                SourceChapter(
                                    id = encodeDirChapterId(child),
                                    name = child.name,
                                    index = 0,
                                    pageCount = deepChildImgs.size,
                                    kind = chapterKindOf(child.name),
                                ),
                                deepChildImgs.first().toUri().toString(),
                            )
                        } else {
                            // 自动穿透一层包装文件夹，发现第二层中的章节目录或归档
                            grandChildren.forEach { grand ->
                                when {
                                    grand.isDirectory() -> {
                                        val gImgs = resolveDirImages(grand, maxPenetrateDepth = 2)
                                        if (gImgs.isNotEmpty()) {
                                            val sortKey = "${child.name}/${grand.name}"
                                            chapterSources += Triple(
                                                sortKey,
                                                SourceChapter(
                                                    id = encodeDirChapterId(grand),
                                                    name = grand.name,
                                                    index = 0,
                                                    pageCount = gImgs.size,
                                                    kind = chapterKindOf(grand.name),
                                                ),
                                                gImgs.first().toUri().toString(),
                                            )
                                        }
                                    }
                                    isSupportedArchivePath(grand) -> {
                                        val inspected = runCatching { LocalArchiveContainer.inspect(grand, forceRefresh) }.getOrNull()
                                        val gImgs = inspected?.orderedImageEntries.orEmpty()
                                        if (gImgs.isNotEmpty()) {
                                            val displayName = inspected?.meta?.title?.takeIf { it.isNotBlank() }
                                                ?: grand.nameWithoutExtension
                                            val firstCover = (inspected?.coverEntry ?: gImgs.firstOrNull())?.let {
                                                LocalArchiveImageReader.buildUri(grand, it)
                                            }
                                            val sortKey = "${child.name}/${grand.nameWithoutExtension}"
                                            chapterSources += Triple(
                                                sortKey,
                                                SourceChapter(
                                                    id = encodeArchiveChapterId(grand),
                                                    name = displayName,
                                                    index = 0,
                                                    pageCount = gImgs.size,
                                                    kind = chapterKindOf(displayName),
                                                ),
                                                firstCover,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                isSupportedArchivePath(child) -> {
                    val inspected = runCatching { LocalArchiveContainer.inspect(child, forceRefresh) }.getOrNull()
                    val imgs = inspected?.orderedImageEntries.orEmpty()
                    if (imgs.isNotEmpty()) {
                        val childMeta = inspected?.meta
                        val displayName = childMeta?.title?.takeIf { it.isNotBlank() }
                            ?: child.nameWithoutExtension
                        val firstCover = (inspected?.coverEntry ?: imgs.firstOrNull())?.let {
                            LocalArchiveImageReader.buildUri(child, it)
                        }
                        chapterSources += Triple(
                            child.nameWithoutExtension,
                            SourceChapter(
                                id = encodeArchiveChapterId(child),
                                name = displayName,
                                index = 0,
                                pageCount = imgs.size,
                                kind = chapterKindOf(displayName),
                            ),
                            firstCover,
                        )
                    }
                }
            }
        }

        val (chapters, firstChapterCover) = if (chapterSources.isNotEmpty()) {
            val sorted = chapterSources.sortedWith { a, b -> naturalCompare(a.first, b.first) }
            sorted.mapIndexed { idx, (_, ch, _) -> ch.copy(index = idx) } to sorted.first().third
        } else {
            val rootImages = resolveDirImages(dir, maxPenetrateDepth = 2)
            if (rootImages.isEmpty()) return null
            listOf(
                SourceChapter(
                    id = encodeDirChapterId(dir),
                    name = dir.name.ifBlank { "第 1 话" },
                    index = 0,
                    pageCount = rootImages.size,
                    kind = chapterKindOf(dir.name.ifBlank { "第 1 话" }),
                )
            ) to rootImages.first().toUri().toString()
        }

        val fallbackCover = coverFile?.toUri()?.toString() ?: firstChapterCover

        val manga = SourceManga(
            sourceId = encodePathId(dir),
            title = comicInfo?.series ?: comicInfo?.title ?: dir.name.ifBlank { "本地漫画" },
            coverUrl = fallbackCover,
            author = comicInfo?.writer,
            year = comicInfo?.year,
            description = comicInfo?.summary,
            tags = comicInfo?.tags.orEmpty(),
        )
        return manga to chapters
    }

    private fun inspectArchive(archive: Path, forceRefresh: Boolean = false): Pair<SourceManga, List<SourceChapter>>? {
        val inspected = runCatching { LocalArchiveContainer.inspect(archive, forceRefresh) }.getOrNull() ?: return null
        val imageEntries = inspected.orderedImageEntries
        if (imageEntries.isEmpty()) return null

        val comicInfo = inspected.meta
        val chapters = if (!inspected.preserveOrder) {
            val grouped = imageEntries.groupBy(::archiveEntryDir)
            if (shouldSplitArchiveGroups(grouped)) {
                grouped.entries
                    .sortedWith { a, b -> naturalCompare(a.key, b.key) }
                    .mapIndexed { idx, (subDir, imgs) ->
                        val label = archiveChapterLabel(subDir, archive.nameWithoutExtension)
                        val chapterId = if (subDir.isEmpty()) {
                            encodeArchiveRootChapterId(archive)
                        } else {
                            encodeArchiveChapterId(archive, subDir)
                        }
                        SourceChapter(
                            id = chapterId,
                            name = label,
                            index = idx,
                            pageCount = imgs.size,
                            kind = chapterKindOf(label),
                        )
                    }
            } else {
                listOf(
                    SourceChapter(
                        id = encodeArchiveChapterId(archive),
                        name = comicInfo?.title ?: archive.nameWithoutExtension,
                        index = 0,
                        pageCount = imageEntries.size,
                        kind = chapterKindOf(comicInfo?.title ?: archive.nameWithoutExtension),
                    )
                )
            }
        } else {
            listOf(
                SourceChapter(
                    id = encodeArchiveChapterId(archive),
                    name = comicInfo?.title ?: archive.nameWithoutExtension,
                    index = 0,
                    pageCount = imageEntries.size,
                    kind = chapterKindOf(comicInfo?.title ?: archive.nameWithoutExtension),
                )
            )
        }

        val coverUrl = (inspected.coverEntry ?: imageEntries.firstOrNull())?.let {
            LocalArchiveImageReader.buildUri(archive, it)
        }
        val manga = SourceManga(
            sourceId = encodePathId(archive),
            title = comicInfo?.series ?: comicInfo?.title ?: archive.nameWithoutExtension,
            coverUrl = coverUrl,
            author = comicInfo?.writer,
            year = comicInfo?.year,
            description = comicInfo?.summary,
            tags = comicInfo?.tags.orEmpty(),
        )
        return manga to chapters
    }

    private fun listDirImages(dir: Path): List<Path> {
        if (!dir.isDirectory()) return emptyList()
        return Files.list(dir).use { stream ->
            stream.filter { it.isRegularFile() && isSupportedImageName(it.name) }.toList()
        }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
    }

    private fun resolveDirImages(dir: Path, maxPenetrateDepth: Int = 2): List<Path> {
        var current = dir
        for (depth in 0..maxPenetrateDepth) {
            val direct = listDirImages(current)
            if (direct.isNotEmpty() || depth == maxPenetrateDepth) return direct
            val entries = runCatching { Files.list(current).use { it.toList() } }.getOrDefault(emptyList())
                .filterNot { it.name.startsWith('.') }
            val subDirs = entries.filter { it.isDirectory() }
            val hasArchives = entries.any { isSupportedArchivePath(it) }
            if (subDirs.size != 1 || hasArchives) return emptyList()
            current = subDirs.first()
        }
        return emptyList()
    }

    override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> = emptyList()

    override suspend fun detail(mangaId: String): SourceManga? {
        if (app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(mangaId)) return null
        if (WebDavLibrarySource.isWebDavMangaId(mangaId)) {
            return WebDavLibrarySource.detail(mangaId)
        }
        val path = decodePathId(mangaId) ?: return null
        return inspectPath(path)?.first
    }

    override suspend fun chapters(mangaId: String): List<SourceChapter> {
        if (app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(mangaId)) return emptyList()
        if (WebDavLibrarySource.isWebDavMangaId(mangaId)) {
            return WebDavLibrarySource.chapters(mangaId)
        }
        val path = decodePathId(mangaId) ?: return emptyList()
        return inspectPath(path)?.second.orEmpty()
    }

    override suspend fun loadDetails(mangaId: String, forceRefresh: Boolean): SourceDetails {
        if (app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(mangaId)) {
            return SourceDetails(null, emptyList())
        }
        if (WebDavLibrarySource.isWebDavMangaId(mangaId)) {
            return WebDavLibrarySource.loadDetails(mangaId)
        }
        val path = decodePathId(mangaId) ?: return SourceDetails(null, emptyList())
        val pair = inspectPath(path, forceRefresh) ?: return SourceDetails(null, emptyList())
        return SourceDetails(pair.first, pair.second, chaptersComplete = pair.second.isNotEmpty())
    }

    override suspend fun pages(chapterId: String): List<PageImage> {
        if (WebDavLibrarySource.isWebDavChapterId(chapterId)) {
            return WebDavLibrarySource.pages(chapterId)
        }
        return pagesSync(chapterId)
    }

    private fun pagesSync(chapterId: String): List<PageImage> {
        return when {
            chapterId.startsWith("d_") -> {
                val dir = decodePathId(chapterId.removePrefix("d_")) ?: return emptyList()
                resolveDirImages(dir, maxPenetrateDepth = 2).map { file ->
                    PageImage(url = file.toUri().toString(), mediaAccess = MediaAccess.TRUSTED_LOCAL)
                }
            }
            chapterId.startsWith("r_") -> {
                val archive = decodePathId(chapterId.removePrefix("r_")) ?: return emptyList()
                if (!archive.isRegularFile()) return emptyList()
                val inspected = LocalArchiveContainer.inspect(archive) ?: return emptyList()
                inspected.orderedImageEntries
                    .filter { archiveEntryDir(it).isEmpty() }
                    .map { entryName -> PageImage(url = LocalArchiveImageReader.buildUri(archive, entryName), mediaAccess = MediaAccess.TRUSTED_LOCAL) }
            }
            chapterId.startsWith("z_") -> {
                val archive = decodePathId(chapterId.removePrefix("z_")) ?: return emptyList()
                if (!archive.isRegularFile()) return emptyList()
                val inspected = LocalArchiveContainer.inspect(archive) ?: return emptyList()
                val entries = if (!inspected.preserveOrder) {
                    val grouped = inspected.orderedImageEntries.groupBy(::archiveEntryDir)
                    // CONSTRAINT: 兼容历史数据库中混合归档根分组复用 z_ 前缀的章节 ID，仅返回根层图片避免重复读出子目录章节。
                    if ("" in grouped && shouldSplitArchiveGroups(grouped)) {
                        grouped.getValue("")
                    } else {
                        inspected.orderedImageEntries
                    }
                } else {
                    inspected.orderedImageEntries
                }
                entries.map { entryName -> PageImage(url = LocalArchiveImageReader.buildUri(archive, entryName), mediaAccess = MediaAccess.TRUSTED_LOCAL) }
            }
            chapterId.startsWith("s_") -> {
                val body = chapterId.removePrefix("s_")
                val zB64 = body.substringBefore('.')
                val subB64 = body.substringAfter('.', "")
                val archive = decodePathId(zB64) ?: return emptyList()
                val subPrefix = runCatching { String(decoder.decode(subB64), StandardCharsets.UTF_8) }.getOrNull().orEmpty()
                if (!archive.isRegularFile()) return emptyList()
                LocalArchiveContainer.listImageEntries(archive)
                    .filter { name -> archiveEntryDir(name) == subPrefix }
                    .sortedWith(::naturalCompare)
                    .map { entryName -> PageImage(url = LocalArchiveImageReader.buildUri(archive, entryName), mediaAccess = MediaAccess.TRUSTED_LOCAL) }
            }
            else -> emptyList()
        }
    }

    override suspend fun probe(): Int = 0
}
