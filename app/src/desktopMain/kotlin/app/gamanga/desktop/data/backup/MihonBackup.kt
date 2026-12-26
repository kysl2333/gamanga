package app.gamanga.desktop.data.backup

import app.gamanga.desktop.model.SourceId
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.zip.GZIPInputStream

/**
 * Mihon / Tachiyomi（含 SY / Komikku）备份模型与解析器。
 *
 * 字段号依据官方源码 `mihonapp/mihon` 与 `komikku-app/komikku` 的 `@ProtoNumber` 定义：
 * - `Backup`: 1=backupManga, 2=backupCategories, 100=backupBrokenSources, 101=backupSources
 * - `BackupCategory`: 1=name, 2=order, 3=id, 100=flags
 * - `BackupSource`: 1=name, 2=sourceId, 3=language
 * - `BackupHistory`: 1=url, 2=lastRead, 3=readDuration
 * - `BackupManga`: 1=source, 2=url, 3=title, 4=artist, 5=author, 6=description, 7=genre,
 *   8=status, 9=thumbnailUrl, 13=dateAdded, 16=chapters, 17=categories, 100=favorite,
 *   102=brokenHistory, 104=history, 107=favoriteModifiedAt, 110=notes, 114=altTitles,
 *   603=customThumbnailUrl, 800=customTitle, 801=customArtist, 802=customAuthor,
 *   804=customDescription, 805=customGenre
 * - `BackupChapter`: 1=url, 2=name, 3=scanlator, 4=read, 5=bookmark, 6=lastPageRead,
 *   9=chapterNumber, 14=volume, 15=number, 16=scanlators, 19=note
 */
data class MihonCategory(
    val name: String,
    val order: Long = 0L,
    val id: Long = 0L,
    val flags: Long = 0L,
)

data class MihonSourceInfo(
    val sourceId: Long,
    val name: String,
    val language: String = "",
)

data class MihonManga(
    val url: String,
    val title: String,
    val author: String?,
    val thumbnailUrl: String?,
    val dateAdded: Long,
    val chapters: List<MihonChapter>,
    val coverBytes: ByteArray? = null,
    val inLibrary: Boolean = true,
    val hasHistory: Boolean = false,
    val sourceId: Long = 0L,
    val entryKey: String = url,
    val artist: String? = null,
    val description: String? = null,
    val genres: List<String> = emptyList(),
    val status: Int = 0,
    val categoryNames: List<String> = emptyList(),
    val favoriteModifiedAt: Long? = null,
    val notes: String = "",
    val altTitles: List<String> = emptyList(),
    val customTitle: String? = null,
    val customAuthor: String? = null,
    val customArtist: String? = null,
    val customDescription: String? = null,
    val customThumbnailUrl: String? = null,
    val customGenres: List<String> = emptyList(),
)

data class MihonChapter(
    val url: String,
    val name: String,
    val read: Boolean,
    val lastPageRead: Long,
    val chapterNumber: Float,
    val lastReadAt: Long = 0L,
    val bookmark: Boolean = false,
    val scanlator: String? = null,
    val scanlators: List<String> = emptyList(),
    val volume: String? = null,
    val number: String? = null,
    val readDurationMs: Long = 0L,
    val note: String? = null,
)

data class MihonBackupResult(
    val manga: List<MihonManga>,
    val skipped: List<String>,
    val categories: List<MihonCategory> = emptyList(),
    val sources: List<MihonSourceInfo> = emptyList(),
)

const val MAX_MIHON_COMPRESSED_BYTES: Long = 32L * 1024L * 1024L
const val MAX_MIHON_UNCOMPRESSED_BYTES: Long = 64L * 1024L * 1024L
const val MAX_MIHON_COVER_BYTES: Int = 5 * 1024 * 1024

/**
 * 解析 Mihon / Tachiyomi 备份（支持 gzip `.tachibk`/`.gz` 与未压缩 `.proto`）。
 */
fun parseMihonBackup(
    input: ByteArray,
    maxCompressedBytes: Long = MAX_MIHON_COMPRESSED_BYTES,
    maxUncompressedBytes: Long = MAX_MIHON_UNCOMPRESSED_BYTES,
): MihonBackupResult {
    if (input.size.toLong() > maxCompressedBytes) {
        throw IllegalArgumentException(
            "Mihon 备份体积超过安全上限（${(maxCompressedBytes / (1024 * 1024)).coerceAtLeast(1)} MB）",
        )
    }
    val raw = maybeGunzip(input, maxUncompressedBytes)
    val top = parseProtobuf(raw)

    val categories = ArrayList<MihonCategory>()
    val sources = ArrayList<MihonSourceInfo>()
    for (field in top) {
        val rawBytes = (field.value as? ProtoValue.Bytes)?.value ?: continue
        when (field.number) {
            2 -> runCatching { parseProtobuf(rawBytes, depth = 1) }.getOrNull()?.let { c ->
                val name = c.string(1)?.trim().orEmpty()
                if (name.isNotEmpty()) {
                    categories += MihonCategory(
                        name = name,
                        order = c.long(2) ?: 0L,
                        id = c.long(3) ?: 0L,
                        flags = c.long(100) ?: 0L,
                    )
                }
            }
            101, 100 -> runCatching { parseProtobuf(rawBytes, depth = 1) }.getOrNull()?.let { s ->
                val name = s.string(1)?.trim().orEmpty()
                val sid = s.long(2) ?: return@let
                if (name.isNotEmpty()) {
                    sources += MihonSourceInfo(
                        sourceId = sid,
                        name = name,
                        language = s.string(3)?.trim().orEmpty(),
                    )
                }
            }
        }
    }
    val categoryByOrder = categories.associateBy { it.order }
    val categoryById = categories.filter { it.id != 0L }.associateBy { it.id }

    val mangas = ArrayList<MihonManga>()
    val skipped = ArrayList<String>()
    val seenEntryBaseCounts = HashMap<String, Int>()
    var entryIndex = 0

    for (field in top) {
        if (field.number != 1) continue
        entryIndex++
        val rawBytes = (field.value as? ProtoValue.Bytes)?.value
        if (rawBytes == null) {
            skipped += "条目 #$entryIndex"
            continue
        }
        // CONSTRAINT: 单条 BackupManga 损坏时仅跳过该条目并记入 skipped，不能中断整份备份解析。
        val m = runCatching { parseProtobuf(rawBytes, depth = 1) }.getOrElse {
            skipped += "条目 #$entryIndex"
            continue
        }
        val sourceId = m.long(1) ?: 0L
        val url = m.string(2)?.takeIf { it.isNotBlank() }
        if (url == null) {
            skipped += m.string(3)?.takeIf { it.isNotBlank() } ?: "条目 #$entryIndex"
            continue
        }
        val baseKey = "$sourceId:$url"
        val occ = seenEntryBaseCounts.getOrDefault(baseKey, 0)
        seenEntryBaseCounts[baseKey] = occ + 1
        val entryKey = if (occ == 0) baseKey else "$baseKey#$occ"

        val title = m.string(3)?.takeIf { it.isNotBlank() } ?: url
        val historyByUrl = HashMap<String, Pair<Long, Long>>()
        runCatching {
            // CONSTRAINT: 官方 BackupHistory 为 field 104（旧版兼容 102），严禁误读 field 17（categories）。
            for (h in m.messagesAny(104, 102, depth = 2)) {
                val hUrl = h.string(1) ?: continue
                val lastRead = (h.long(2) ?: 0L).coerceAtLeast(0L)
                val duration = (h.long(3) ?: 0L).coerceAtLeast(0L)
                val prev = historyByUrl[hUrl]
                if (prev == null || lastRead > prev.first || (lastRead == prev.first && duration > prev.second)) {
                    historyByUrl[hUrl] = lastRead to duration
                }
            }
        }

        val chapters = runCatching {
            // 优先官方 BackupManga.chapters (field 16)，兼容早期位移版本 (field 12)
            m.messagesAny(16, 12, depth = 2).mapNotNull { c ->
                val cUrl = c.string(1)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val hist = historyByUrl[cUrl]
                val rawName = c.string(2)?.takeIf { it.isNotBlank() } ?: cUrl
                val scanlator = c.string(3)?.takeIf { it.isNotBlank() }
                val scanlators = c.strings(16).map { it.trim() }.filter { it.isNotEmpty() }
                val volume = c.string(14)?.takeIf { it.isNotBlank() }
                val number = c.string(15)?.takeIf { it.isNotBlank() }
                MihonChapter(
                    url = cUrl,
                    name = rawName,
                    read = c.bool(4) ?: false,
                    bookmark = c.bool(5) ?: false,
                    lastPageRead = (c.long(6) ?: 0L).coerceAtLeast(0L),
                    chapterNumber = c.float(9) ?: 0f,
                    lastReadAt = hist?.first ?: 0L,
                    readDurationMs = hist?.second ?: 0L,
                    scanlator = scanlator,
                    scanlators = scanlators,
                    volume = volume,
                    number = number,
                    note = c.string(19)?.takeIf { it.isNotBlank() },
                )
            }
        }.getOrElse {
            skipped += title.ifBlank { "条目 #$entryIndex" }
            continue
        }

        val catOrders = m.longs(17)
        val catNames = catOrders.mapNotNull { ref ->
            categoryByOrder[ref]?.name ?: categoryById[ref]?.name
        }.distinct()

        val safeThumb = sanitizeHttpUrl(m.string(9))
        val safeCustomThumb = sanitizeHttpUrl(m.string(603))
        val coverBytes = m.byteBlobs()
            .firstOrNull { it.size <= MAX_MIHON_COVER_BYTES && looksLikeImage(it) }

        mangas += MihonManga(
            url = url,
            title = title,
            author = m.string(5)?.takeIf { it.isNotBlank() },
            artist = m.string(4)?.takeIf { it.isNotBlank() },
            description = m.string(6)?.takeIf { it.isNotBlank() },
            genres = m.strings(7).map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            status = (m.long(8) ?: 0L).toInt(),
            thumbnailUrl = safeCustomThumb ?: safeThumb,
            dateAdded = (m.long(13) ?: 0L).coerceAtLeast(0L),
            chapters = chapters,
            coverBytes = coverBytes,
            inLibrary = m.bool(100) ?: true,
            hasHistory = chapters.any { it.read || it.lastPageRead > 0L || it.lastReadAt > 0L },
            sourceId = sourceId,
            entryKey = entryKey,
            categoryNames = catNames,
            favoriteModifiedAt = m.long(107)?.takeIf { it > 0L },
            notes = m.string(110)?.trim().orEmpty(),
            altTitles = m.strings(114).map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            customTitle = m.string(800)?.trim()?.takeIf { it.isNotEmpty() },
            customArtist = m.string(801)?.trim()?.takeIf { it.isNotEmpty() },
            customAuthor = m.string(802)?.trim()?.takeIf { it.isNotEmpty() },
            customDescription = m.string(804)?.trim()?.takeIf { it.isNotEmpty() },
            customThumbnailUrl = safeCustomThumb,
            customGenres = m.strings(805).map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )
    }
    return MihonBackupResult(
        manga = mangas,
        skipped = skipped,
        categories = categories,
        sources = sources.distinctBy { it.sourceId },
    )
}

private fun sanitizeHttpUrl(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    return trimmed
}

private fun maybeGunzip(bytes: ByteArray, maxUncompressedBytes: Long): ByteArray {
    if (bytes.size.toLong() > maxUncompressedBytes) {
        throw IllegalArgumentException(
            "Mihon 备份体积超过安全上限（${(maxUncompressedBytes / (1024 * 1024)).coerceAtLeast(1)} MB）",
        )
    }
    val isGzip = bytes.size >= 2 &&
        (bytes[0].toInt() and 0xFF) == 0x1F &&
        (bytes[1].toInt() and 0xFF) == 0x8B
    if (!isGzip) return bytes
    return GZIPInputStream(bytes.inputStream()).use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxUncompressedBytes) {
                throw IllegalArgumentException(
                    "Mihon 备份解压体积超过安全上限（${(maxUncompressedBytes / (1024 * 1024)).coerceAtLeast(1)} MB）",
                )
            }
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }
}

/**
 * 保留旧扩展点；动态插件匹配统一在 [buildMihonPreview] 中基于 sourceId/sourceName 提示完成。
 */
fun mihonUrlToSource(url: String): Pair<SourceId, String>? = null

/**
 * 章节名匹配（优先名称归一化，其次卷/话键匹配，最后按有效整数话数兜底）。
 */
fun matchMihonChapterIndex(
    chapterNumber: Float,
    name: String,
    chapterNames: List<String>,
): Int {
    if (chapterNames.isEmpty()) return -1
    matchChapterByName(name, chapterNames).let { if (it >= 0) return it }
    if (chapterNumber > 0f && chapterNumber.isFinite()) {
        val isVolumeTarget = isVolumeChapterName(name)
        val n = chapterNumber.toInt()
        if (n in 1..chapterNames.size) {
            val candidate = chapterNames[n - 1]
            if (isVolumeChapterName(candidate) == isVolumeTarget) return n - 1
        }
    }
    return -1
}

/**
 * 共享纯函数：按章节名匹配（供 Mihon 导入与 [app.gamanga.desktop.data.SourceMigration] 共用）。
 */
fun matchChapterByName(name: String, chapterNames: List<String>): Int {
    val target = normalizeChapterName(name)
    if (target.isNotBlank()) {
        chapterNames.indexOfFirst { normalizeChapterName(it) == target }.let { if (it >= 0) return it }
    }
    val key = chapterKey(name)
    if (key.isNotEmpty()) {
        val hits = chapterNames.indices.filter { chapterKey(chapterNames[it]) == key }
        if (hits.isNotEmpty()) return hits.first()
        // 当目标名未指定上下/前后篇分部词时，允许回退匹配同卷/同话的第一个分部章（如 第1话 → 第1话 上）。
        val parts = key.split(':')
        if (parts.size == 2 && (parts[0] == "n" || parts[0] == "v")) {
            val basePrefix = "$key:"
            val splitHits = chapterNames.indices.filter { chapterKey(chapterNames[it]).startsWith(basePrefix) }
            if (splitHits.isNotEmpty()) return splitHits.first()
        }
    }
    return -1
}

internal fun isVolumeChapterName(raw: String): Boolean {
    val half = toHalfWidthLower(raw)
    return MIHON_VOLUME_MARKER_REGEX.containsMatchIn(half) &&
        !MIHON_CHAPTER_MARKER_REGEX.containsMatchIn(half)
}

/**
 * 章节名归一化：保留分部词（如 `(上)`/`(下)`/`(前篇)`/`(后篇)`/`(part 1)`），
 * 剥离无关修图/汉化/状态注释与前导零。
 */
fun normalizeChapterName(raw: String): String {
    var s = toHalfWidthLower(raw)
    s = s.replace(MIHON_PAREN_NOTE_REGEX) { match ->
        val inner = match.value.substring(1, match.value.length - 1).trim()
        if (MIHON_PART_WORD_REGEX.containsMatchIn(inner)) " $inner " else " "
    }
    s = s.replace(MIHON_CN_BRACKETS_REGEX, "")
    s = s.replace("第", " ")
    s = s.replace(MIHON_VOLUME_PREFIX_REGEX, " v")
    s = s.replace(MIHON_CH_PREFIX_REGEX, " ")
    s = s.replace(MIHON_VOLUME_UNIT_AFTER_NUM_REGEX) { "v${it.groupValues[1]}" }
    s = s.replace(MIHON_UNIT_AFTER_NUM_REGEX, "")
    s = s.replace(MIHON_NUMBER_LEADING_ZERO_REGEX) { normalizeDecimalNumber(it.value) }
    return s.replace(MIHON_WHITESPACE_REGEX, "")
}

/**
 * 章节结构化键：
 * - 卷：`v:1`（严格与话隔离，避免第1卷误配第1话）
 * - 话：`n:1`、`n:1.5`、`n:1:上`（保留上下/前后篇分部标记，去前导零与末尾零）
 * - 特殊章：`s:序章`
 */
fun chapterKey(raw: String): String {
    val half = toHalfWidthLower(raw)
    val isVol = isVolumeChapterName(half)
    val s = normalizeChapterName(raw)
    val part = MIHON_PART_SUFFIX_REGEX.find(s)?.groupValues?.getOrNull(1).orEmpty()
    val volMatch = MIHON_NORMALIZED_VOL_NUM_REGEX.find(s)
    if (isVol || volMatch != null) {
        val rawNum = volMatch?.groupValues?.getOrNull(1) ?: MIHON_CHAPTER_NUM_REGEX.find(s)?.value
        if (rawNum != null) {
            val num = normalizeDecimalNumber(rawNum)
            return if (part.isNotEmpty()) "v:$num:$part" else "v:$num"
        }
    }
    val num = MIHON_CHAPTER_NUM_REGEX.find(s)?.value
    if (num != null) {
        val norm = normalizeDecimalNumber(num)
        return if (part.isNotEmpty()) "n:$norm:$part" else "n:$norm"
    }
    return if (s.isBlank()) "" else "s:$s"
}

private fun toHalfWidthLower(raw: String): String = buildString(raw.length) {
    for (c in raw) {
        append(
            when {
                c.code in 0xFF01..0xFF5E -> (c.code - 0xFEE0).toChar()
                c == '\u3000' -> ' '
                else -> c
            },
        )
    }
}.lowercase()

private fun normalizeDecimalNumber(raw: String): String {
    val dotIdx = raw.indexOf('.')
    val intPartRaw = if (dotIdx >= 0) raw.substring(0, dotIdx) else raw
    val intPart = intPartRaw.trimStart('0').ifEmpty { "0" }
    if (dotIdx < 0) return intPart
    val fracPart = raw.substring(dotIdx + 1).trimEnd('0')
    return if (fracPart.isEmpty()) intPart else "$intPart.$fracPart"
}

private val MIHON_PAREN_NOTE_REGEX = Regex("""\([^)]*\)|\[[^]]*]""")
private val MIHON_PART_WORD_REGEX = Regex("""^(上|中|下|前篇|后篇|前編|後編|part\s*\d+|pt\.?\s*\d+|[ab])$""")
private val MIHON_PART_SUFFIX_REGEX = Regex("""(前篇|后篇|前編|後編|part\d+|pt\d+|[上中下])$""")
private val MIHON_CN_BRACKETS_REGEX = Regex("""[【】『』《》「」〔〕〈〉]""")
private val MIHON_VOLUME_MARKER_REGEX = Regex("""(volume|vol\.?\s*\d|\d\s*[卷册冊])""")
private val MIHON_CHAPTER_MARKER_REGEX = Regex("""(chapter|chap|ch\.?\s*\d|episode|ep\.?\s*\d|\d\s*[话話章集回])""")
private val MIHON_VOLUME_PREFIX_REGEX = Regex("""(volume|vol)\.?\s*""")
private val MIHON_VOLUME_UNIT_AFTER_NUM_REGEX = Regex("""(\d+(?:\.\d+)?)\s*[卷册冊]""")
private val MIHON_CH_PREFIX_REGEX = Regex("""(chapter|chap|ch|episode|ep)\.?\s*""")
private val MIHON_UNIT_AFTER_NUM_REGEX = Regex("""(?<=\d)\s*[话話章集回]""")
private val MIHON_NORMALIZED_VOL_NUM_REGEX = Regex("""v(\d+(?:\.\d+)?)""")
private val MIHON_NUMBER_LEADING_ZERO_REGEX = Regex("""\d+(?:\.\d+)?""")
private val MIHON_WHITESPACE_REGEX = Regex("""\s+""")
private val MIHON_CHAPTER_NUM_REGEX = Regex("""\d+(?:\.\d+)?""")

fun defaultSearchAlias(title: String): String {
    val cleaned = app.gamanga.desktop.data.SearchKeywords.cleaned(title).trim()
    return cleaned.ifBlank { title.trim() }
}
