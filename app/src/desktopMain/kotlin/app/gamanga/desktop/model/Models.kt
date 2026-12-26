package app.gamanga.desktop.model

/**
 * 开放式漫画源标识：内置系统源（LOCAL / KOMGA / KAVITA / OPDS）与动态插件源（`plugin:<key>`）。
 */
@JvmInline
value class SourceId(val raw: String) {
    val name: String get() = raw

    val isLocal: Boolean get() = raw == LOCAL.raw

    val isSelfHosted: Boolean get() = raw == KOMGA.raw || raw == KAVITA.raw || raw == OPDS.raw

    val isSystemBuiltIn: Boolean get() = SYSTEM_BUILT_INS.any { it.raw == raw }

    val isPlugin: Boolean get() = raw.startsWith(PLUGIN_PREFIX)

    val pluginKey: String? get() = if (isPlugin) raw.removePrefix(PLUGIN_PREFIX) else null

    val idPrefix: String get() = if (isPlugin) raw else raw.lowercase()

    fun mangaIdOf(sourceMangaId: String): String = "$idPrefix:$sourceMangaId"

    override fun toString(): String = raw

    companion object {
        const val PLUGIN_PREFIX = "plugin:"
        private val PLUGIN_KEY_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

        val LOCAL = SourceId("LOCAL")
        val KOMGA = SourceId("KOMGA")
        val KAVITA = SourceId("KAVITA")
        val OPDS = SourceId("OPDS")

        val UNKNOWN = SourceId("UNKNOWN")

        val SELF_HOSTED_IDS: List<SourceId> = listOf(KOMGA, KAVITA, OPDS)
        val SYSTEM_BUILT_INS: List<SourceId> = listOf(LOCAL, KOMGA, KAVITA, OPDS)
        val ALL_KNOWN_BUILTINS: List<SourceId> = SYSTEM_BUILT_INS

        private val BUILTIN_LOOKUP: Map<String, SourceId> =
            (ALL_KNOWN_BUILTINS + UNKNOWN).associateBy { it.raw.uppercase() }

        fun isValidPluginKey(key: String): Boolean = PLUGIN_KEY_REGEX.matches(key.trim().lowercase())

        fun plugin(key: String): SourceId {
            val normalized = key.trim().lowercase()
            require(PLUGIN_KEY_REGEX.matches(normalized)) { "Invalid plugin source key: $key" }
            return SourceId("$PLUGIN_PREFIX$normalized")
        }

        /**
         * 将持久化或外部传入的源标识字符串归一化为 [SourceId]。
         * 未知非空标识会原样保留，绝不抛异常也不回退到 [LOCAL]；畸形 `plugin:` 前缀返回 `null`。
         */
        fun parse(raw: String?): SourceId? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            BUILTIN_LOOKUP[trimmed.uppercase()]?.let { return it }
            if (trimmed.startsWith(PLUGIN_PREFIX, ignoreCase = true)) {
                val key = trimmed.substring(PLUGIN_PREFIX.length).lowercase()
                if (!PLUGIN_KEY_REGEX.matches(key)) return null
                return SourceId("$PLUGIN_PREFIX$key")
            }
            return SourceId(trimmed)
        }

        /**
         * 从 `mangaId` 提取源标识。
         * // CONSTRAINT: 插件源自身含冒号前缀 `plugin:<key>`，必须取第二个冒号前作为完整 SourceId。
         */
        fun fromMangaId(mangaId: String?): SourceId? {
            val trimmed = mangaId?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith(PLUGIN_PREFIX, ignoreCase = true)) {
                val secondColon = trimmed.indexOf(':', startIndex = PLUGIN_PREFIX.length)
                if (secondColon <= PLUGIN_PREFIX.length || secondColon >= trimmed.lastIndex) return null
                return parse(trimmed.substring(0, secondColon))
            }
            val firstColon = trimmed.indexOf(':')
            if (firstColon <= 0) return null
            return parse(trimmed.substring(0, firstColon))
        }
    }
}

/** 书架条目：一本被收藏的漫画（与源站的对应关系由 [source] + [sourceMangaId] 决定）。 */
data class MangaEntry(
    val id: String,
    val title: String,
    val source: SourceId,
    val sourceMangaId: String,
    val coverUrl: String? = null,
    val author: String? = null
)

/**
 * 章节（阅读进度的最小单位）。
 *
 * [pageCount] 每章页数：0 = 未知。源端导入时若给出则直接写入，否则在阅读器
 * 取到整章图片后回填。详情页章节列表据此显示「N 页」。
 */
data class Chapter(
    val id: String,
    val mangaId: String,
    val name: String,
    val index: Int,
    val read: Boolean = false,
    val pageCount: Int = 0,
    /**
     * 「点过」的时间戳（0 = 没点过）。。
     *
     * **与 [read] 是两件事**：点过 = 打开过这一话（详情页文字变灰），已读 = 翻到了结尾。
     * 「标记未读」会把两者一起清掉。
     */
    val lastOpenedAt: Long = 0
)

/** 阅读进度。 */
data class ReadingProgress(
    val mangaId: String,
    val chapterId: String,
    val page: Int,
    val totalPages: Int
)

/**
 * 历史页的一行：一次阅读记录及展示所需的书名/封面/源信息。
 *
 * [page] 是 0-based 页下标，UI 展示时 +1；[percent] 是阅读进度百分比（无页数时为 0）。
 */
data class HistoryEntry(
    val mangaId: String,
    val title: String,
    val coverUrl: String?,
    val source: SourceId,
    val sourceMangaId: String,
    val chapterId: String,
    val chapterName: String?,
    val page: Int,
    val totalPages: Int,
    val updatedAt: Long,
) {
    val percent: Int
        get() = if (totalPages <= 0) 0
        else ((page + 1) * 100 / totalPages).coerceIn(0, 100)
}

/** 书架自定义分类（v11 category 表）。 */
data class MangaCategory(
    val id: String,
    val name: String,
    val sortOrder: Int = 0,
    val createdAt: Long = 0L,
)

/** 统一纯粹标签（v15 tag 表，手动 / Bangumi 导入 / AI 补全共用）。 */
data class MangaTag(
    val id: String,
    val name: String,
    val normalizedName: String,
    val createdAt: Long = 0L,
)

/** 动态智能合集（v15 smartCollection 表，只存规则 JSON，不存书本 ID）。 */
data class SmartCollection(
    val id: String,
    val name: String,
    val ruleJson: String,
    val pinToBar: Boolean = true,
    val sortOrder: Int = 0,
    val updatedAt: Long = 0L,
)

/** 独立「更新流」时间线条目。 */
data class UpdateFeedEntry(
    val mangaId: String,
    val title: String,
    val source: SourceId,
    val sourceMangaId: String,
    val coverUrl: String? = null,
    val author: String? = null,
    val addedCount: Int,
    val latestChapterName: String? = null,
    val totalChapters: Int = 0,
    val detectedAt: Long,
)
