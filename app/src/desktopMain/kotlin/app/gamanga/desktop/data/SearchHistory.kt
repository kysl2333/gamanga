package app.gamanga.desktop.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

internal fun recordSearchKeyword(
    current: List<String>,
    rawKeyword: String,
    maxEntries: Int = SearchHistoryStore.MAX_ENTRIES,
): List<String> {
    val trimmed = rawKeyword.trim()
    if (trimmed.isEmpty()) return current
    val rest = current.filterNot { it.equals(trimmed, ignoreCase = true) }
    return (listOf(trimmed) + rest).take(maxEntries.coerceAtLeast(1))
}

internal fun removeSearchKeyword(current: List<String>, keyword: String): List<String> {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return current
    return current.filterNot { it.equals(trimmed, ignoreCase = true) }
}

internal fun restoreSearchKeywords(
    current: List<String>,
    restored: List<String>,
    maxEntries: Int = SearchHistoryStore.MAX_ENTRIES,
): List<String> {
    if (restored.isEmpty()) return current
    val merged = ArrayList<String>(current.size + restored.size)
    fun addUnique(item: String) {
        val trimmed = item.trim()
        if (trimmed.isEmpty()) return
        if (merged.none { it.equals(trimmed, ignoreCase = true) }) {
            merged += trimmed
        }
    }
    restored.forEach(::addUnique)
    current.forEach(::addUnique)
    return merged.take(maxEntries.coerceAtLeast(1))
}

class SearchHistoryStore(private val repo: LibraryRepository) {

    private val stateLock = Any()
    private val _items = MutableStateFlow(decode(repo.getPref(LibraryRepository.PREF_SEARCH_HISTORY)))

    // CONSTRAINT: 强引用保存在 Store 实例上，避免弱引用监听器被提前回收，
    // 确保恢复或导入 prefs 后内存副本立即重载，后续写入不会用旧快照回盖。
    private val prefsListener = PrefsReloadListener { _, changedKeys ->
        if (changedKeys == null || LibraryRepository.PREF_SEARCH_HISTORY in changedKeys) {
            reloadFromRepository()
        }
    }

    init {
        repo.registerPrefsReloadListener(prefsListener)
    }

    val items: StateFlow<List<String>> = _items.asStateFlow()

    /** 从仓库重新加载并替换内存态（用于备份恢复或外部偏好批量更新后同步）。 */
    fun reloadFromRepository(): List<String> = synchronized(stateLock) {
        val reloaded = decode(repo.getPref(LibraryRepository.PREF_SEARCH_HISTORY))
        _items.value = reloaded
        reloaded
    }

    /** 以规范化去重后的关键词列表整体替换当前搜索历史。 */
    fun replaceAll(keywords: List<String>, persist: Boolean = true): List<String> = synchronized(stateLock) {
        val normalized = restoreSearchKeywords(emptyList(), keywords)
        _items.value = normalized
        if (persist) {
            repo.setPref(LibraryRepository.PREF_SEARCH_HISTORY, encode(normalized))
        }
        normalized
    }

    /** 将外部关键词合并入当前搜索历史（大小写不敏感去重并截断至上限）。 */
    fun mergeWith(keywords: List<String>, persist: Boolean = true): List<String> = synchronized(stateLock) {
        val merged = restoreSearchKeywords(_items.value, keywords)
        _items.value = merged
        if (persist) {
            repo.setPref(LibraryRepository.PREF_SEARCH_HISTORY, encode(merged))
        }
        merged
    }

    fun record(keyword: String) = synchronized(stateLock) {
        val next = recordSearchKeyword(_items.value, keyword)
        if (next != _items.value) commit(next)
    }

    fun remove(keyword: String) = synchronized(stateLock) {
        val next = removeSearchKeyword(_items.value, keyword)
        if (next != _items.value) commit(next)
    }

    fun clear() = synchronized(stateLock) {
        if (_items.value.isNotEmpty()) commit(emptyList())
    }

    fun restore(keywords: List<String>) = synchronized(stateLock) {
        val next = restoreSearchKeywords(_items.value, keywords)
        if (next != _items.value) commit(next)
    }

    private fun commit(next: List<String>) {
        _items.value = next
        repo.setPref(LibraryRepository.PREF_SEARCH_HISTORY, encode(next))
    }

    companion object {
        const val MAX_ENTRIES = 20

        fun encode(items: List<String>): String = buildJsonArray {
            items.forEach { keyword ->
                val trimmed = keyword.trim()
                if (trimmed.isNotEmpty()) add(JsonPrimitive(trimmed))
            }
        }.toString()

        // CONSTRAINT: Corrupt pref JSON must degrade to empty list so app startup is never blocked.
        fun decode(json: String?): List<String> {
            if (json.isNullOrBlank()) return emptyList()
            return runCatching {
                val seen = ArrayList<String>()
                Json.parseToJsonElement(json).jsonArray.forEach { el ->
                    val kw = el.jsonPrimitive.contentOrNull?.trim().orEmpty()
                    if (kw.isNotEmpty() && seen.none { it.equals(kw, ignoreCase = true) }) {
                        seen += kw
                    }
                }
                seen.take(MAX_ENTRIES)
            }.getOrDefault(emptyList())
        }
    }
}
