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

    private val _items = MutableStateFlow(decode(repo.getPref(LibraryRepository.PREF_SEARCH_HISTORY)))

    val items: StateFlow<List<String>> = _items.asStateFlow()

    fun record(keyword: String) {
        val next = recordSearchKeyword(_items.value, keyword)
        if (next != _items.value) commit(next)
    }

    fun remove(keyword: String) {
        val next = removeSearchKeyword(_items.value, keyword)
        if (next != _items.value) commit(next)
    }

    fun clear() {
        if (_items.value.isNotEmpty()) commit(emptyList())
    }

    fun restore(keywords: List<String>) {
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
