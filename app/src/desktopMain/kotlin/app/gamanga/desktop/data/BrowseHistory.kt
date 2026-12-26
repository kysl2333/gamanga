package app.gamanga.desktop.data

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 浏览历史的一条：**在浏览页点开过的一本漫画**。
 *
 * ## 为什么单独建一个模型，不复用 `HistoryEntry`
 *
 * 「浏览页历史只记录在浏览页点过的漫画封面，仅用于浏览页封面展示，
 * 与记录阅读进度的历史页相互独立」。
 *
 * 两者的数据源根本不同：
 * - `HistoryEntry` 来自 `readingProgress`（读过、有页码、有章节），是**阅读进度**；
 * - 本模型来自「在浏览页点了一下封面」，**没读过也算**（点开看完简介就退出的书也该留痕）。
 *
 * 硬塞进 `readingProgress` 会污染历史页和「继续阅读」——那是另一套语义。
 */
data class BrowseHistoryEntry(
    val source: SourceId,
    val sourceMangaId: String,
    val title: String,
    val coverUrl: String? = null,
    val author: String? = null,
    /** 最近一次点开的时间戳（毫秒）。列表按它倒序。 */
    val visitedAt: Long = 0L,
) {
    /**
     * 去重键：同一本（同源 + 同源站 id）只留最近一次。
     *
     * 不用本地 id（`<source>:<sourceMangaId>`）而自己拼，是为了**不依赖库里的 manga 行**——
     * 书架外的书在库里可能还没有行，但浏览历史照样要能记。
     */
    val key: String get() = source.mangaIdOf(sourceMangaId)
}

/**
 * 浏览历史仓库（持久化在 `appPrefs` 的 `browse.history` 键里，JSON 数组）。
 *
 * ## 为什么不建表
 *
 * 只是一串「封面 + 标题」，没有外键、没有查询、没有联表，建表要动 schema +
 * 迁移梯子（见 [app.gamanga.desktop.core.db.GamangaDatabaseFactory.STEPS] 的规矩），
 * 收益为零。`appPrefs` 本来就是干这个的（置顶列表也在这儿）。
 *
 * ## 读写策略
 *
 * 写用**同步** `setPref`：一次点击只写一次（不是每帧），同步能保证「点完就落库」，
 * 与 [LibraryRepository.togglePin] 同一口径。上限 [MAX_ENTRIES] 条，超出丢最旧的——
 * 这只是个「最近浏览」的展示区，无限增长没意义。
 */
class BrowseHistoryStore(private val repo: LibraryRepository) {

    private val stateLock = Any()
    private val _items = MutableStateFlow(loadAndSanitizeInitial())

    // CONSTRAINT: 强引用保存在 Store 实例上，避免弱引用监听器被提前回收，
    // 确保恢复或导入 prefs 后内存副本立即重载，后续写入不会用旧快照回盖。
    private val prefsListener = PrefsReloadListener { _, changedKeys ->
        if (changedKeys == null || LibraryRepository.PREF_BROWSE_HISTORY in changedKeys) {
            reloadFromRepository()
        }
    }

    init {
        repo.registerPrefsReloadListener(prefsListener)
    }

    private fun loadAndSanitizeInitial(): List<BrowseHistoryEntry> {
        val raw = repo.getPref(LibraryRepository.PREF_BROWSE_HISTORY)
        val decoded = decode(raw)
        if (!raw.isNullOrBlank() && containsSensitiveUrlInRawJson(raw)) {
            repo.setPref(LibraryRepository.PREF_BROWSE_HISTORY, encode(decoded))
        }
        return decoded
    }

    /** 浏览历史（最近点开的在前）。 */
    val items: StateFlow<List<BrowseHistoryEntry>> = _items.asStateFlow()

    /** 从仓库重新加载并替换内存态（用于备份恢复或外部偏好批量更新后同步）。 */
    fun reloadFromRepository(): List<BrowseHistoryEntry> = synchronized(stateLock) {
        val reloaded = loadAndSanitizeInitial()
        _items.value = reloaded
        reloaded
    }

    /** 以规范化后的条目列表整体替换当前浏览历史。 */
    fun replaceAll(entries: List<BrowseHistoryEntry>, persist: Boolean = true): List<BrowseHistoryEntry> =
        synchronized(stateLock) {
            val normalized = normalizeEntries(entries)
            _items.value = normalized
            if (persist) {
                repo.setPref(LibraryRepository.PREF_BROWSE_HISTORY, encode(normalized))
            }
            normalized
        }

    /** 将外部条目与当前浏览历史合并（同 key 取较新的 visitedAt）。 */
    fun mergeWith(entries: List<BrowseHistoryEntry>, persist: Boolean = true): List<BrowseHistoryEntry> =
        synchronized(stateLock) {
            if (entries.isEmpty()) return@synchronized _items.value
            val normalized = normalizeEntries(_items.value + entries)
            _items.value = normalized
            if (persist) {
                repo.setPref(LibraryRepository.PREF_BROWSE_HISTORY, encode(normalized))
            }
            normalized
        }

    /**
     * 记一条：同一本已存在时**只更新时间并提到最前**（不产生重复封面）。
     *
     * @param entry 只需要 `source` / `sourceMangaId` / `title` / `coverUrl` / `author`，
     *              `visitedAt` 由这里盖当前时间。
     */
    fun record(entry: BrowseHistoryEntry) = synchronized(stateLock) {
        val now = System.currentTimeMillis()
        val sanitized = entry.copy(
            coverUrl = entry.coverUrl?.let(Http::stripSensitiveQueryParams),
            visitedAt = now,
        )
        val next = (listOf(sanitized) + _items.value.filterNot { it.key == entry.key })
            .take(MAX_ENTRIES)
        commit(next)
    }

    /** 删一条（右键「删除记录」）。 */
    fun remove(key: String) {
        removeAll(listOf(key))
    }

    /** 批量删（浏览历史多选删除）。一次写盘，不做 N 次 pref 写。 */
    fun removeAll(keys: Collection<String>) {
        synchronized(stateLock) {
            if (keys.isEmpty()) return
            val drop = keys.toSet()
            val next = _items.value.filterNot { it.key in drop }
            if (next.size != _items.value.size) commit(next)
        }
    }

    /** 清空。 */
    fun clear() = synchronized(stateLock) {
        if (_items.value.isNotEmpty()) commit(emptyList())
    }

    /**
     * 回撤：把刚删掉的条目放回去（`删除记录` / 多选删除 / `清除全部` 共用）。
     *
     * ## 为什么按 `visitedAt` 重排，而不是插回原来的下标
     *
     * 这份列表本来就**只有一条排序规则**——`visitedAt` 倒序（[record] 靠它把刚点的提到最前，
     * UI 直接按仓库给的顺序渲染，不看别的字段）。所以「插回原位置」与「重新排一遍」
     * 得到的是同一个列表；而重排不用记原下标，也不用担心删除到回撤这几秒里
     * 又点开了别的书导致下标失效。等价且简单，就选简单的。
     *
     * ## 为什么超出 [MAX_ENTRIES] 丢的是最旧的
     *
     * 回撤的对象是「刚刚被删掉的」，它们的 `visitedAt` 比现存的大多数都新，
     * 重排后自然落在前面；被 `.take` 挤出去的只会是更早的条目——
     * 与 [record] 的「超出丢最旧」同一口径，不会出现「回撤反而把新记录挤掉」。
     *
     * ## 幂等
     *
     * 已经在列表里的 key 直接跳过：回撤前用户可能又点开了同一本（[record] 已把它记回来），
     * 这时再补一条就是重复封面。所以重复点「撤销」不会让列表变长。
     */
    fun restore(entries: List<BrowseHistoryEntry>) {
        synchronized(stateLock) {
            if (entries.isEmpty()) return
            val existing = _items.value
            val back = entries.filterNot { e -> existing.any { it.key == e.key } }
            if (back.isEmpty()) return
            commit((existing + back).sortedByDescending { it.visitedAt }.take(MAX_ENTRIES))
        }
    }

    private fun normalizeEntries(entries: List<BrowseHistoryEntry>): List<BrowseHistoryEntry> {
        val byKey = LinkedHashMap<String, BrowseHistoryEntry>()
        entries.forEach { raw ->
            val sanitized = raw.copy(coverUrl = raw.coverUrl?.let(Http::stripSensitiveQueryParams))
            val prev = byKey[sanitized.key]
            if (prev == null || sanitized.visitedAt >= prev.visitedAt) {
                byKey[sanitized.key] = sanitized
            }
        }
        return byKey.values
            .sortedByDescending { it.visitedAt }
            .take(MAX_ENTRIES)
    }

    private fun commit(next: List<BrowseHistoryEntry>) {
        _items.value = next
        repo.setPref(LibraryRepository.PREF_BROWSE_HISTORY, encode(next))
    }

    companion object {
        /** 最多留多少条。60 条 ≈ 4K 屏 8 列的 8 排，够翻的了。 */
        const val MAX_ENTRIES = 60

        /**
         * 序列化成 JSON 数组。
         *
         * 手写而不是 `@Serializable`：项目只引了 kotlinx-serialization-json 的树 API
         * （见 `gradle/libs.versions.toml` 的注释，没上编译器插件），和
         * [app.gamanga.desktop.data.backup.BackupManager] 保持同一种写法。
         */
        fun encode(items: List<BrowseHistoryEntry>): String = buildJsonArray {
            items.forEach { e ->
                add(
                    buildJsonObject {
                        put("source", e.source.name)
                        put("sourceMangaId", e.sourceMangaId)
                        put("title", e.title)
                        put("coverUrl", e.coverUrl?.let(Http::stripSensitiveQueryParams))
                        put("author", e.author)
                        put("visitedAt", e.visitedAt)
                    }
                )
            }
        }.toString()

        /**
         * 反序列化。**任何异常都退化成空列表**——这条 pref 坏掉不能影响启动，
         * 更不能像 schema 校验那样把整个库判成损坏。
         */
        fun decode(json: String?): List<BrowseHistoryEntry> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                Json.parseToJsonElement(json).jsonArray.mapNotNull { el ->
                    val o = el.jsonObject
                    val type = o["source"]?.jsonPrimitive?.contentOrNull
                        ?.let(SourceId::parse)
                        ?: return@mapNotNull null
                    val sid = o["sourceMangaId"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val title = o["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    BrowseHistoryEntry(
                        source = type,
                        sourceMangaId = sid,
                        title = title,
                        coverUrl = o["coverUrl"]?.jsonPrimitive?.contentOrNull?.let(Http::stripSensitiveQueryParams),
                        author = o["author"]?.jsonPrimitive?.contentOrNull,
                        visitedAt = o["visitedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                    )
                }
            }.getOrElse { emptyList() }
        }

        /** 合并两份浏览历史条目（同 key 取较新的 visitedAt，按 visitedAt 倒序截断上限）。 */
        fun mergeEntries(
            a: List<BrowseHistoryEntry>,
            b: List<BrowseHistoryEntry>,
        ): List<BrowseHistoryEntry> {
            if (a.isEmpty() && b.isEmpty()) return emptyList()
            val byKey = linkedMapOf<String, BrowseHistoryEntry>()
            for (raw in a + b) {
                val entry = raw.copy(coverUrl = raw.coverUrl?.let(Http::stripSensitiveQueryParams))
                val prev = byKey[entry.key]
                if (prev == null || entry.visitedAt > prev.visitedAt) {
                    byKey[entry.key] = entry
                }
            }
            return byKey.values
                .sortedByDescending { it.visitedAt }
                .take(MAX_ENTRIES)
        }

        private fun containsSensitiveUrlInRawJson(json: String): Boolean = runCatching {
            Json.parseToJsonElement(json).jsonArray.any { el ->
                val rawUrl = el.jsonObject["coverUrl"]?.jsonPrimitive?.contentOrNull ?: return@any false
                Http.stripSensitiveQueryParams(rawUrl) != rawUrl
            }
        }.getOrDefault(false)
    }
}
