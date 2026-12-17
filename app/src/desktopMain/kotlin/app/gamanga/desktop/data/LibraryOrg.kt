package app.gamanga.desktop.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import app.gamanga.desktop.model.SmartCollection
import app.gamanga.desktop.model.SourceType

/** 书架多选标签筛选逻辑。 */
enum class TagFilterMode {
    AND,
    OR,
}

/** 智能合集收藏状态维度。 */
enum class FavoriteFilter {
    ALL,
    ONLY_FAVORITE,
    NOT_FAVORITE,
}

/** 智能合集阅读状态维度（基于章节数、未读数与最近阅读时间）。 */
enum class ReadStatusFilter {
    ALL,
    UNREAD,
    READING,
    COMPLETED,
}

/**
 * 智能合集规则模型（自描述 JSON，`"v": 1`）。
 *
 * CONSTRAINT: 仅保存筛选条件，不保存书本 ID；包含与排除冲突时固定「排除优先于包含」。
 */
data class SmartCollectionRule(
    val v: Int = CURRENT_VERSION,
    val favorite: FavoriteFilter = FavoriteFilter.ALL,
    val readStatus: ReadStatusFilter = ReadStatusFilter.ALL,
    val includeAnyCategoryIds: Set<String> = emptySet(),
    val includeAllCategoryIds: Set<String> = emptySet(),
    val excludeCategoryIds: Set<String> = emptySet(),
    val includeAnyTagIds: Set<String> = emptySet(),
    val includeAllTagIds: Set<String> = emptySet(),
    val excludeTagIds: Set<String> = emptySet(),
    val localOnly: Boolean = false,
) {
    companion object {
        const val CURRENT_VERSION = 1

        private val json = Json { ignoreUnknownKeys = true }

        fun encode(rule: SmartCollectionRule): String {
            val obj = buildJsonObject {
                put("v", rule.v)
                put("favorite", rule.favorite.name)
                put("readStatus", rule.readStatus.name)
                put("localOnly", rule.localOnly)
                if (rule.includeAnyCategoryIds.isNotEmpty()) {
                    putJsonArray("includeAnyCategoryIds") {
                        rule.includeAnyCategoryIds.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
                if (rule.includeAllCategoryIds.isNotEmpty()) {
                    putJsonArray("includeAllCategoryIds") {
                        rule.includeAllCategoryIds.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
                if (rule.excludeCategoryIds.isNotEmpty()) {
                    putJsonArray("excludeCategoryIds") {
                        rule.excludeCategoryIds.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
                if (rule.includeAnyTagIds.isNotEmpty()) {
                    putJsonArray("includeAnyTagIds") {
                        rule.includeAnyTagIds.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
                if (rule.includeAllTagIds.isNotEmpty()) {
                    putJsonArray("includeAllTagIds") {
                        rule.includeAllTagIds.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
                if (rule.excludeTagIds.isNotEmpty()) {
                    putJsonArray("excludeTagIds") {
                        rule.excludeTagIds.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
            }
            return json.encodeToString(JsonObject.serializer(), obj)
        }

        fun decode(raw: String): SmartCollectionRule {
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: return SmartCollectionRule()
            fun stringSet(key: String): Set<String> =
                runCatching {
                    root[key]?.jsonArray
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                        ?.toSet()
                }.getOrNull().orEmpty()

            val version = root["v"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: CURRENT_VERSION
            val favorite = root["favorite"]?.jsonPrimitive?.contentOrNull
                ?.let { runCatching { FavoriteFilter.valueOf(it) }.getOrNull() }
                ?: FavoriteFilter.ALL
            val readStatus = root["readStatus"]?.jsonPrimitive?.contentOrNull
                ?.let { runCatching { ReadStatusFilter.valueOf(it) }.getOrNull() }
                ?: ReadStatusFilter.ALL
            val localOnly = root["localOnly"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            return SmartCollectionRule(
                v = version,
                favorite = favorite,
                readStatus = readStatus,
                includeAnyCategoryIds = stringSet("includeAnyCategoryIds"),
                includeAllCategoryIds = stringSet("includeAllCategoryIds"),
                excludeCategoryIds = stringSet("excludeCategoryIds"),
                includeAnyTagIds = stringSet("includeAnyTagIds"),
                includeAllTagIds = stringSet("includeAllTagIds"),
                excludeTagIds = stringSet("excludeTagIds"),
                localOnly = localOnly,
            )
        }

        /** 按分类与标签 ID 重映射表更新规则 JSON（无变化时原样返回）。 */
        fun remapRuleJson(
            raw: String,
            categoryIdRemap: Map<String, String> = emptyMap(),
            tagIdRemap: Map<String, String> = emptyMap(),
        ): String {
            if (categoryIdRemap.isEmpty() && tagIdRemap.isEmpty()) return raw
            val rule = decode(raw)
            fun Set<String>.remap(table: Map<String, String>): Set<String> =
                if (isEmpty() || table.isEmpty()) this else mapTo(LinkedHashSet(size)) { table[it] ?: it }
            val remapped = rule.copy(
                includeAnyCategoryIds = rule.includeAnyCategoryIds.remap(categoryIdRemap),
                includeAllCategoryIds = rule.includeAllCategoryIds.remap(categoryIdRemap),
                excludeCategoryIds = rule.excludeCategoryIds.remap(categoryIdRemap),
                includeAnyTagIds = rule.includeAnyTagIds.remap(tagIdRemap),
                includeAllTagIds = rule.includeAllTagIds.remap(tagIdRemap),
                excludeTagIds = rule.excludeTagIds.remap(tagIdRemap),
            )
            return if (remapped == rule) raw else encode(remapped)
        }
    }
}

/** 规范化标签展示名（去除首尾空白）。 */
fun cleanTagName(raw: String): String? =
    raw.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotBlank() }

/** 计算标签去重键（简繁归一化 + 小写 + 去首尾空白）。 */
fun normalizeTagKey(raw: String): String =
    ZhSearch.normalize(cleanTagName(raw).orEmpty()).lowercase()

/** 计算作品的阅读状态分类（贴合现有 `chapterCount`、`unreadCount` 与 `lastReadAt` 字段）。 */
fun classifyReadStatus(item: LibraryRepository.ShelfItem): ReadStatusFilter {
    val total = item.chapterCount
    val unread = item.unreadCount
    return when {
        total > 0 && unread == 0L -> ReadStatusFilter.COMPLETED
        item.lastReadAt > 0L && (total == 0 || unread > 0L) -> ReadStatusFilter.READING
        else -> ReadStatusFilter.UNREAD
    }
}

/** 判断单个书架条目是否满足智能合集规则（排除规则优先于包含规则）。 */
fun matchesSmartCollectionRule(
    item: LibraryRepository.ShelfItem,
    mangaCategoryIds: Set<String>,
    mangaTagIds: Set<String>,
    rule: SmartCollectionRule,
): Boolean {
    when (rule.favorite) {
        FavoriteFilter.ALL -> Unit
        FavoriteFilter.ONLY_FAVORITE -> if (!item.isFavorite) return false
        FavoriteFilter.NOT_FAVORITE -> if (item.isFavorite) return false
    }
    if (rule.readStatus != ReadStatusFilter.ALL && classifyReadStatus(item) != rule.readStatus) {
        return false
    }
    if (rule.localOnly && item.entry.source != SourceType.LOCAL && item.entry.source !in SourceConfig.SELF_HOSTED_TYPES) {
        return false
    }

    // 排除优先于包含
    if (rule.excludeCategoryIds.isNotEmpty() && mangaCategoryIds.any { it in rule.excludeCategoryIds }) {
        return false
    }
    if (rule.excludeTagIds.isNotEmpty() && mangaTagIds.any { it in rule.excludeTagIds }) {
        return false
    }

    if (rule.includeAllCategoryIds.isNotEmpty() && !mangaCategoryIds.containsAll(rule.includeAllCategoryIds)) {
        return false
    }
    if (rule.includeAnyCategoryIds.isNotEmpty() && mangaCategoryIds.none { it in rule.includeAnyCategoryIds }) {
        return false
    }

    if (rule.includeAllTagIds.isNotEmpty() && !mangaTagIds.containsAll(rule.includeAllTagIds)) {
        return false
    }
    if (rule.includeAnyTagIds.isNotEmpty() && mangaTagIds.none { it in rule.includeAnyTagIds }) {
        return false
    }
    return true
}

/** 按多选标签与 AND/OR 模式过滤书架列表。 */
fun filterShelfByTags(
    items: List<LibraryRepository.ShelfItem>,
    mangaTagMap: Map<String, Set<String>>,
    selectedTagIds: Set<String>,
    mode: TagFilterMode,
): List<LibraryRepository.ShelfItem> {
    if (selectedTagIds.isEmpty()) return items
    return items.filter { item ->
        val tags = mangaTagMap[item.entry.id].orEmpty()
        when (mode) {
            TagFilterMode.AND -> tags.containsAll(selectedTagIds)
            TagFilterMode.OR -> selectedTagIds.any { it in tags }
        }
    }
}

/**
 * 默认预设智能合集（首次初始化空表时写入，允许用户自由取消置顶或删除）。
 *
 * CONSTRAINT: 默认 `updatedAt = 0L`（内置初始态），既不会污染新库的 `resolveLocalModifiedAt`，
 * 也能确保跨设备 LWW 合并时用户编辑过的同名预设始终胜出。
 */
fun defaultSmartCollectionPresets(nowMs: Long = 0L): List<SmartCollection> = listOf(
    SmartCollection(
        id = "preset-unread",
        name = "未读",
        ruleJson = SmartCollectionRule.encode(SmartCollectionRule(readStatus = ReadStatusFilter.UNREAD)),
        pinToBar = true,
        sortOrder = 0,
        updatedAt = nowMs,
    ),
    SmartCollection(
        id = "preset-reading",
        name = "在读",
        ruleJson = SmartCollectionRule.encode(SmartCollectionRule(readStatus = ReadStatusFilter.READING)),
        pinToBar = true,
        sortOrder = 1,
        updatedAt = nowMs,
    ),
    SmartCollection(
        id = "preset-completed",
        name = "已读完",
        ruleJson = SmartCollectionRule.encode(SmartCollectionRule(readStatus = ReadStatusFilter.COMPLETED)),
        pinToBar = true,
        sortOrder = 2,
        updatedAt = nowMs,
    ),
)

const val PREF_SMART_COLLECTIONS_SEEDED = "library.smartCollectionsSeeded"
const val PREF_TAG_ORDER = "library.tagOrder"
