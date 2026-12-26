package app.gamanga.desktop.data.backup

import app.gamanga.desktop.model.SourceId

/** 一行备份在导入前的状态。 */
enum class MihonRowStatus {
    IN_LIBRARY,
    READY,
    UNKNOWN_SOURCE,
}

data class MihonImportRow(
    val url: String,
    val title: String,
    val alias: String,
    val source: SourceId?,
    val sourceId: String?,
    val chapterCount: Int,
    val readCount: Int,
    val status: MihonRowStatus,
    val hasCoverImage: Boolean = false,
    val inLibrary: Boolean = true,
    val inHistory: Boolean = false,
    val entryKey: String = url,
    val sourceName: String? = null,
    val categoryNames: List<String> = emptyList(),
    val bookmarkCount: Int = 0,
    val isLocalSource: Boolean = false,
) {
    val statusText: String
        get() = when (status) {
            MihonRowStatus.IN_LIBRARY -> "已在书架 · 只回填进度"
            MihonRowStatus.READY -> if (isLocalSource) "本地源 · 可直接导入" else "可直接导入"
            MihonRowStatus.UNKNOWN_SOURCE -> "需要换源"
        }
}

data class MihonImportPreview(
    val rows: List<MihonImportRow>,
    val broken: List<String>,
    val parsed: MihonBackupResult? = null,
    val sourceNames: Map<Long, String> = emptyMap(),
    val availableOnlineSourceCount: Int = 0,
) {
    val total: Int get() = rows.size
    val readyCount: Int get() = rows.count { it.status == MihonRowStatus.READY }
    val inLibraryCount: Int get() = rows.count { it.status == MihonRowStatus.IN_LIBRARY }
    val needSourceCount: Int get() = rows.count { it.status == MihonRowStatus.UNKNOWN_SOURCE }
    val totalChapters: Int get() = rows.sumOf { it.chapterCount }
    val readChapters: Int get() = rows.sumOf { it.readCount }
}

/**
 * 将解析后的 Mihon 备份整理为预览行（纯函数，支持动态插件源匹配与本地书架查重）。
 */
fun buildMihonPreview(
    parsed: MihonBackupResult,
    existingIds: Set<String>,
    availableSources: List<Pair<SourceId, String>> = emptyList(),
    existingTitleToId: Map<String, Pair<SourceId, String>> = emptyMap(),
): MihonImportPreview {
    val sourceNameById = parsed.sources.associate { it.sourceId to it.name }
    val normalizedPlugins = availableSources.map { (id, name) ->
        Triple(id, name, normalizeSourceMatchToken(name))
    }

    val rows = parsed.manga.map { m ->
        val rawSourceName = sourceNameById[m.sourceId]
        val isLocal = m.sourceId == 0L &&
            !m.url.startsWith("http://", ignoreCase = true) &&
            !m.url.startsWith("https://", ignoreCase = true)
        val directMapping = mihonUrlToSource(m.url)
        val matchedPlugin = if (directMapping == null && !isLocal && !rawSourceName.isNullOrBlank()) {
            matchPluginBySourceName(rawSourceName, normalizedPlugins)
        } else {
            null
        }
        val titleHit = if (directMapping == null) {
            existingTitleToId[normalizeTitle(m.customTitle ?: m.title)]
        } else {
            null
        }

        val type: SourceId?
        val sourceId: String?
        val status: MihonRowStatus
        when {
            directMapping != null -> {
                type = directMapping.first
                sourceId = directMapping.second
                val mid = mangaIdOf(type, sourceId)
                status = if (mid in existingIds) MihonRowStatus.IN_LIBRARY else MihonRowStatus.READY
            }
            titleHit != null -> {
                type = titleHit.first
                sourceId = titleHit.second
                status = MihonRowStatus.IN_LIBRARY
            }
            isLocal -> {
                type = SourceId.LOCAL
                sourceId = null
                status = MihonRowStatus.UNKNOWN_SOURCE
            }
            else -> {
                type = matchedPlugin
                sourceId = null
                status = MihonRowStatus.UNKNOWN_SOURCE
            }
        }
        MihonImportRow(
            url = m.url,
            title = m.customTitle ?: m.title,
            alias = defaultSearchAlias(m.customTitle ?: m.title),
            source = type,
            sourceId = sourceId,
            chapterCount = m.chapters.size,
            readCount = m.chapters.count { it.read || it.lastPageRead > 0L },
            status = status,
            hasCoverImage = m.coverBytes != null,
            inLibrary = m.inLibrary,
            inHistory = m.hasHistory,
            entryKey = m.entryKey,
            sourceName = rawSourceName ?: if (isLocal) "本地源" else null,
            categoryNames = m.categoryNames,
            bookmarkCount = m.chapters.count { it.bookmark },
            isLocalSource = isLocal,
        )
    }
    return MihonImportPreview(
        rows = rows,
        broken = parsed.skipped,
        parsed = parsed,
        sourceNames = sourceNameById,
        availableOnlineSourceCount = availableSources.size,
    )
}

private fun normalizeSourceMatchToken(raw: String): String =
    raw.lowercase()
        .replace(Regex("""https?://"""), "")
        .replace(Regex("""[^a-z0-9\u4e00-\u9fa5]+"""), "")

private fun matchPluginBySourceName(
    mihonSourceName: String,
    plugins: List<Triple<SourceId, String, String>>,
): SourceId? {
    val token = normalizeSourceMatchToken(mihonSourceName)
    if (token.length < 2) return null
    plugins.firstOrNull { (_, _, pToken) -> pToken.isNotEmpty() && pToken == token }?.let { return it.first }
    return plugins.firstOrNull { (_, _, pToken) ->
        pToken.length >= 2 && (pToken.contains(token) || token.contains(pToken))
    }?.first
}

fun mangaIdOf(type: SourceId, sourceId: String): String = type.mangaIdOf(sourceId)

data class MihonImportChoice(
    val url: String,
    val alias: String,
    val source: SourceId? = null,
    val sourceId: String? = null,
    val pickedTitle: String? = null,
    val pickedCover: String? = null,
    val entryKey: String = url,
)

enum class MihonImportMode {
    SHELF_ONLY,
    SHELF_AND_HISTORY,
}

enum class MihonProgressConflictPolicy {
    KEEP_EXISTING_OR_NEWER,
    OVERWRITE_EXISTING,
}

fun MihonImportMode.includes(row: MihonImportRow): Boolean = when (this) {
    MihonImportMode.SHELF_ONLY -> row.inLibrary
    MihonImportMode.SHELF_AND_HISTORY -> row.inLibrary || row.inHistory
}

data class MihonImportProgress(
    val done: Int,
    val total: Int,
    val title: String,
)

data class MihonCandidate(
    val source: SourceId,
    val sourceId: String,
    val title: String,
    val coverUrl: String?,
    val author: String?,
    val score: Int,
) {
    fun label(sourceName: String): String = "$sourceName · $title"
}

fun titleMatchScore(a: String, b: String): Int {
    val x = normalizeTitle(a)
    val y = normalizeTitle(b)
    if (x.isBlank() || y.isBlank()) return 1
    if (x == y) return 3
    if (x.contains(y) || y.contains(x)) return 2
    return 1
}

fun normalizeTitle(raw: String): String =
    app.gamanga.desktop.data.SearchKeywords.cleaned(raw)
        .replace(Regex("""\s+"""), "")
        .lowercase()

fun titleMatchRank(query: String, candidate: String): Int {
    val q = normalizeTitle(query)
    val c = normalizeTitle(candidate)
    if (q.isBlank() || c.isBlank()) return 0
    if (q == c) return 1000
    if (c.startsWith(q)) return 900
    val at = c.indexOf(q)
    if (at >= 0) return 800 - at.coerceAtMost(60)
    if (q.startsWith(c)) return 500
    val at2 = q.indexOf(c)
    if (at2 >= 0) return 400 - at2.coerceAtMost(60)
    return 0
}
