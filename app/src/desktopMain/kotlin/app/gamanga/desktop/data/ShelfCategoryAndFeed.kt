package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.model.UpdateFeedEntry
import app.gamanga.desktop.source.Http
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 书架分类筛选条件。
 */
internal sealed interface ShelfCategoryFilter {
    data object All : ShelfCategoryFilter
    data object Uncategorized : ShelfCategoryFilter
    data class Category(val id: String) : ShelfCategoryFilter
}

/**
 * 更新流按天分档枚举。
 */
internal enum class UpdateDayBucket(val label: String) {
    TODAY("今天"),
    YESTERDAY("昨天"),
    EARLIER("更早"),
}

internal const val MAX_CATEGORY_NAME_LENGTH = 24
internal const val MAX_UPDATE_FEED_ENTRIES = 120

/**
 * 规范化分类名称：去除首尾空白、折叠连续空格，空串返回 null，超长按 24 字符截断。
 */
internal fun normalizeCategoryName(raw: String): String? {
    val cleaned = raw.trim().replace(Regex("""\s+"""), " ")
    if (cleaned.isEmpty()) return null
    return if (cleaned.length <= MAX_CATEGORY_NAME_LENGTH) {
        cleaned
    } else {
        cleaned.take(MAX_CATEGORY_NAME_LENGTH).trimEnd()
    }
}

/**
 * 按选中的分类条件过滤书架列表。
 */
internal fun filterShelfByCategory(
    items: List<LibraryRepository.ShelfItem>,
    categoryMap: Map<String, Set<String>>,
    filter: ShelfCategoryFilter,
): List<LibraryRepository.ShelfItem> = when (filter) {
    ShelfCategoryFilter.All -> items
    ShelfCategoryFilter.Uncategorized -> items.filter { categoryMap[it.entry.id].isNullOrEmpty() }
    is ShelfCategoryFilter.Category -> items.filter { filter.id in categoryMap[it.entry.id].orEmpty() }
}

/**
 * 合并新发现的章节更新条目：同一自然日内同一部漫画的多次刷新合并累加新增话数，按发现时间倒序保留最新上限条数。
 */
internal fun mergeUpdateFeed(
    existing: List<UpdateFeedEntry>,
    incoming: List<UpdateFeedEntry>,
    maxSize: Int = MAX_UPDATE_FEED_ENTRIES,
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<UpdateFeedEntry> {
    if (incoming.isEmpty()) return existing.sortedByDescending { it.detectedAt }.take(maxSize)
    val buckets = LinkedHashMap<Pair<String, LocalDate>, UpdateFeedEntry>()

    fun putOrMerge(entry: UpdateFeedEntry) {
        if (entry.addedCount <= 0) return
        val day = Instant.ofEpochMilli(entry.detectedAt).atZone(zoneId).toLocalDate()
        val key = entry.mangaId to day
        val prev = buckets[key]
        if (prev == null) {
            buckets[key] = entry
        } else {
            val newer = if (entry.detectedAt >= prev.detectedAt) entry else prev
            val older = if (newer === entry) prev else entry
            // CONSTRAINT: 同一自然日内双方均有总章数时，按总章数真实增量封顶，防止重复上报同一目录时累加膨胀。
            val effectiveAdded = if (older.totalChapters > 0 && newer.totalChapters > 0) {
                val chapterDelta = (newer.totalChapters - older.totalChapters).coerceAtLeast(0)
                older.addedCount + minOf(newer.addedCount, chapterDelta)
            } else {
                older.addedCount + newer.addedCount
            }
            buckets[key] = newer.copy(
                addedCount = effectiveAdded.coerceAtLeast(1),
                latestChapterName = newer.latestChapterName ?: older.latestChapterName,
                totalChapters = maxOf(prev.totalChapters, entry.totalChapters),
            )
        }
    }

    existing.forEach(::putOrMerge)
    incoming.forEach(::putOrMerge)
    return buckets.values
        .sortedByDescending { it.detectedAt }
        .take(maxSize.coerceAtLeast(1))
}

/**
 * 将更新流按「今天 / 昨天 / 更早」分组，各组保持时间倒序。
 */
internal fun groupUpdateFeedByDay(
    entries: List<UpdateFeedEntry>,
    nowMillis: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<Pair<UpdateDayBucket, List<UpdateFeedEntry>>> {
    if (entries.isEmpty()) return emptyList()
    val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
    val yesterday = today.minusDays(1)
    val grouped = linkedMapOf<UpdateDayBucket, MutableList<UpdateFeedEntry>>()
    entries.sortedByDescending { it.detectedAt }.forEach { entry ->
        val day = Instant.ofEpochMilli(entry.detectedAt).atZone(zoneId).toLocalDate()
        val bucket = when (day) {
            today -> UpdateDayBucket.TODAY
            yesterday -> UpdateDayBucket.YESTERDAY
            else -> UpdateDayBucket.EARLIER
        }
        grouped.getOrPut(bucket) { mutableListOf() }.add(entry)
    }
    return UpdateDayBucket.entries.mapNotNull { b ->
        grouped[b]?.takeIf { it.isNotEmpty() }?.let { b to it }
    }
}

private val TIME_FMT_SAME_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val TIME_FMT_OTHER_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm")

internal fun formatUpdateDetectedTime(
    detectedAt: Long,
    nowMillis: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val dt = Instant.ofEpochMilli(detectedAt).atZone(zoneId)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
    return if (dt.toLocalDate() == today) {
        dt.format(TIME_FMT_SAME_DAY)
    } else {
        dt.format(TIME_FMT_OTHER_DAY)
    }
}

private val feedJson = Json { ignoreUnknownKeys = true }

internal fun encodeUpdateFeedJson(entries: List<UpdateFeedEntry>): String =
    buildJsonArray {
        entries.forEach { entry ->
            add(
                buildJsonObject {
                    put("mangaId", JsonPrimitive(entry.mangaId))
                    put("title", JsonPrimitive(entry.title))
                    put("source", JsonPrimitive(entry.source.name))
                    put("sourceMangaId", JsonPrimitive(entry.sourceMangaId))
                    entry.coverUrl
                        ?.let(Http::stripSensitiveQueryParams)
                        ?.takeIf { it.isNotBlank() }
                        ?.let { put("coverUrl", JsonPrimitive(it)) }
                    entry.author?.let { put("author", JsonPrimitive(it)) }
                    put("addedCount", JsonPrimitive(entry.addedCount))
                    entry.latestChapterName?.let { put("latestChapterName", JsonPrimitive(it)) }
                    put("totalChapters", JsonPrimitive(entry.totalChapters))
                    put("detectedAt", JsonPrimitive(entry.detectedAt))
                }
            )
        }
    }.toString()

internal fun decodeUpdateFeedJson(raw: String?): List<UpdateFeedEntry> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = feedJson.parseToJsonElement(raw) as? JsonArray ?: return emptyList()
        arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val mangaId = obj["mangaId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val sourceStr = obj["source"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val source = runCatching { SourceType.valueOf(sourceStr) }.getOrNull() ?: return@mapNotNull null
            val sourceMangaId = obj["sourceMangaId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val addedCount = obj["addedCount"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val detectedAt = obj["detectedAt"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            UpdateFeedEntry(
                mangaId = mangaId,
                title = title,
                source = source,
                sourceMangaId = sourceMangaId,
                coverUrl = obj["coverUrl"]?.jsonPrimitive?.contentOrNull
                    ?.let(Http::stripSensitiveQueryParams)
                    ?.takeIf { it.isNotBlank() },
                author = obj["author"]?.jsonPrimitive?.contentOrNull,
                addedCount = addedCount,
                latestChapterName = obj["latestChapterName"]?.jsonPrimitive?.contentOrNull,
                totalChapters = obj["totalChapters"]?.jsonPrimitive?.intOrNull ?: 0,
                detectedAt = detectedAt,
            )
        }
    }.getOrDefault(emptyList())
}
