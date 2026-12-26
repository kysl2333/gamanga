package app.gamanga.desktop.data

import app.gamanga.desktop.source.naturalCompare
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * 聚合单行本中的单卷引用记录（持久化于 `localAggregateBook.volumeSourcesJson`）。
 * 仅记录应用库内原单行本标识与显示元数据，不修改磁盘或远端原始文件。
 */
data class AggregateVolumeRef(
    val originalMangaId: String,
    val sourceMangaId: String,
    val title: String,
    val volumeLabel: String = "",
    val wasInShelf: Boolean = true,
)

/**
 * 本地多单行本聚合纯逻辑与编解码工具。
 */
object LocalAggregateStore {

    const val SOURCE_ID_PREFIX: String = "agg_"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val TRAILING_VOLUME_REGEX = Regex(
        """[\s\-_·・|()（）\[\]【】]*(?:第\s*\d+(?:\.\d+)?\s*[卷巻册冊集话話部]|(?:Vol(?:ume)?|Book|Part|No\.?|v)\s*[.#]?\s*\d+(?:\.\d+)?|\d+(?:\.\d+)?\s*[卷巻册冊集]|(?:[\[(（【]\s*\d+(?:\.\d+)?\s*[\])）】])|(?:[\s\-_]+\d{1,4}))\s*$""",
        RegexOption.IGNORE_CASE,
    )

    private val EXPLICIT_VOLUME_TOKEN_REGEX = Regex(
        """(第\s*\d+(?:\.\d+)?\s*[卷巻册冊集部]|(?:Vol(?:ume)?|Book|Part|v)\s*[.#]?\s*\d+(?:\.\d+)?|\d+(?:\.\d+)?\s*[卷巻册冊集])""",
        RegexOption.IGNORE_CASE,
    )

    fun isAggregateSourceId(sourceMangaId: String?): Boolean =
        !sourceMangaId.isNullOrBlank() && sourceMangaId.startsWith(SOURCE_ID_PREFIX)

    fun newAggregateSourceId(): String =
        SOURCE_ID_PREFIX + UUID.randomUUID().toString().replace("-", "").take(12)

    fun encodeVolumesJson(volumes: List<AggregateVolumeRef>): String =
        buildJsonArray {
            volumes.forEach { vol ->
                add(
                    buildJsonObject {
                        put("originalMangaId", vol.originalMangaId)
                        put("sourceMangaId", vol.sourceMangaId)
                        put("title", vol.title)
                        put("volumeLabel", vol.volumeLabel)
                        put("wasInShelf", vol.wasInShelf)
                    },
                )
            }
        }.toString()

    fun decodeVolumesJson(raw: String): List<AggregateVolumeRef> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            json.parseToJsonElement(raw).jsonArray.mapNotNull { el ->
                val obj = el.jsonObject
                val origId = obj["originalMangaId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val srcId = obj["sourceMangaId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (origId.isEmpty()) return@mapNotNull null
                AggregateVolumeRef(
                    originalMangaId = origId,
                    sourceMangaId = srcId,
                    title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    volumeLabel = obj["volumeLabel"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    wasInShelf = obj["wasInShelf"]?.jsonPrimitive?.booleanOrNull ?: true,
                )
            }
        }.getOrDefault(emptyList())
    }

    fun sortVolumeRefsNaturally(volumes: List<AggregateVolumeRef>): List<AggregateVolumeRef> =
        volumes.sortedWith { a, b ->
            val cmp = naturalCompare(a.title, b.title)
            if (cmp != 0) cmp else naturalCompare(a.originalMangaId, b.originalMangaId)
        }

    /**
     * 从多卷单行本标题中推测聚合后的统一书名：
     * 先剥离末尾卷号标记，若多卷剥离后一致或共享有效公共前缀则直接采用。
     */
    fun suggestAggregateTitle(titles: List<String>): String {
        val cleaned = titles.mapNotNull { raw ->
            val stripped = stripTrailingVolumeMarker(raw)
            stripped.takeIf { it.isNotBlank() } ?: raw.trim().takeIf { it.isNotBlank() }
        }
        if (cleaned.isEmpty()) return "未命名合订本"
        if (cleaned.size == 1) return cleaned.first()

        val grouped = cleaned.groupingBy { it }.eachCount()
        val mostFrequent = grouped.maxByOrNull { it.value }
        if (mostFrequent != null && mostFrequent.value >= 2) {
            return mostFrequent.key
        }

        var prefix = cleaned.first()
        for (i in 1 until cleaned.size) {
            prefix = commonPrefix(prefix, cleaned[i])
            if (prefix.length < 2) break
        }
        val trimmedPrefix = prefix.trimEnd { it.isWhitespace() || it in charArrayOf('-', '_', '·', '・', ':', '：', '(', '（', '[', '【', '第') }
        return if (trimmedPrefix.length >= 2) trimmedPrefix else cleaned.first()
    }

    fun extractVolumeLabel(title: String, index: Int): String {
        val match = EXPLICIT_VOLUME_TOKEN_REGEX.findAll(title).lastOrNull()?.value?.trim()
        if (!match.isNullOrBlank()) return match
        return "第 ${index + 1} 卷"
    }

    private fun stripTrailingVolumeMarker(raw: String): String {
        var cur = raw.trim()
        repeat(2) {
            val next = TRAILING_VOLUME_REGEX.replace(cur, "").trim()
            if (next.isEmpty() || next == cur) return cur
            cur = next
        }
        return cur
    }

    private fun commonPrefix(a: String, b: String): String {
        val len = minOf(a.length, b.length)
        var i = 0
        while (i < len && a[i] == b[i]) i++
        return a.substring(0, i)
    }
}
