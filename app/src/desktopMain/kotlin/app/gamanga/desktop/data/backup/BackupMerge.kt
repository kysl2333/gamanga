package app.gamanga.desktop.data.backup

import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.core.SemVer
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.decodeUpdateFeedJson
import app.gamanga.desktop.data.encodeUpdateFeedJson
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class BackupMangaRecord(
    val id: String,
    val title: String,
    val source: String,
    val sourceMangaId: String,
    val coverUrl: String?,
    val coverColorHex: String?,
    val author: String?,
    val addedAt: Long,
    val inLibrary: Boolean = true,
    val isFavorite: Boolean = false,
    val bangumiSubjectId: Int? = null,
)

data class BackupTagRecord(
    val id: String,
    val name: String,
    val normalizedName: String,
    val createdAt: Long,
)

data class BackupMangaTagRecord(
    val mangaId: String,
    val tagId: String,
)

data class BackupSmartCollectionRecord(
    val id: String,
    val name: String,
    val ruleJson: String,
    val pinToBar: Boolean,
    val sortOrder: Long,
    val updatedAt: Long,
)

data class BackupSyncTombstoneRecord(
    val entityType: String,
    val entityKey: String,
    val state: Int,
    val updatedAt: Long,
)

data class BackupDailyReadingLogRecord(
    val day: String,
    val mangaId: String,
    val seconds: Long,
    val pagesRead: Long,
    val chaptersCompleted: Long,
    val lastReadAt: Long,
    val updatedAt: Long,
)

data class BackupChapterRecord(
    val id: String,
    val mangaId: String,
    val name: String,
    val chapterIndex: Long,
    val isRead: Boolean,
    val pageCount: Long,
    val lastOpenedAt: Long = 0L,
    val readAt: Long = 0L,
)

data class BackupMangaReaderPrefRecord(
    val mangaId: String,
    val mode: String,
    val direction: String,
    val zoom: Double,
    val coverOffset: Long,
    val updatedAt: Long,
)

data class BackupReadingTimeRecord(
    val day: String,
    val seconds: Long,
)

/** V2 脱敏插件生态快照（严禁包含 __gamanga_host_* 私有凭据或 data:* 运行期秘密）。 */
data class BackupPluginMetaRecord(
    val key: String,
    val name: String,
    val version: String,
    val enabled: Boolean,
    val sourceUrl: String? = null,
    val sha256: String? = null,
)

data class BackupPluginEcosystemRecord(
    val repositories: List<String> = emptyList(),
    val installedPlugins: List<BackupPluginMetaRecord> = emptyList(),
    val pluginSettings: Map<String, Map<String, String>> = emptyMap(),
)

/** V2 脱敏自建书库端点（严禁包含 apiKey/password/username）。 */
data class BackupSelfHostedSourceRecord(
    val id: String,
    val baseUrl: String,
    val backupBaseUrls: List<String> = emptyList(),
    val apiBaseUrls: List<String> = emptyList(),
    val userAgent: String = "",
    val paths: Map<String, String> = emptyMap(),
)

/** V2 脱敏 WebDAV 挂载元数据（严禁包含密码/DPAPI 密文）。 */
data class BackupWebDavMountRecord(
    val id: String,
    val name: String,
    val baseUrl: String,
    val rootPath: String,
    val mode: String,
    val manualPaths: List<String> = emptyList(),
)

data class BackupProgressRecord(
    val mangaId: String,
    val chapterId: String,
    val page: Long,
    val totalPages: Long,
    val updatedAt: Long,
)

data class BackupCategoryRecord(
    val id: String,
    val name: String,
    val sortOrder: Long,
    val createdAt: Long,
)

data class BackupMangaCategoryRecord(
    val mangaId: String,
    val categoryId: String,
)

data class BackupBookmarkRecord(
    val id: String,
    val mangaId: String,
    val chapterId: String,
    val chapterName: String,
    val page: Long,
    val note: String,
    val createdAt: Long,
)

data class BackupMangaMetaOverrideRecord(
    val mangaId: String,
    val customTitle: String?,
    val customAuthor: String?,
    val customDescription: String?,
    val customYear: Int?,
    val updatedAt: Long,
)

data class BackupLocalAggregateBookRecord(
    val mangaId: String,
    val title: String,
    val volumeSourcesJson: String,
    val updatedAt: Long,
)

data class BackupSnapshot(
    val format: String = BackupManager.FORMAT_NAME,
    val version: Long = BackupManager.FORMAT_VERSION,
    val createdAt: Long = 0L,
    val manga: List<BackupMangaRecord> = emptyList(),
    val chapters: List<BackupChapterRecord> = emptyList(),
    val progress: List<BackupProgressRecord> = emptyList(),
    val prefs: Map<String, String> = emptyMap(),
    val categories: List<BackupCategoryRecord> = emptyList(),
    val mangaCategories: List<BackupMangaCategoryRecord> = emptyList(),
    val bookmarks: List<BackupBookmarkRecord> = emptyList(),
    val metaOverrides: List<BackupMangaMetaOverrideRecord> = emptyList(),
    val tags: List<BackupTagRecord> = emptyList(),
    val mangaTags: List<BackupMangaTagRecord> = emptyList(),
    val smartCollections: List<BackupSmartCollectionRecord> = emptyList(),
    val syncTombstones: List<BackupSyncTombstoneRecord> = emptyList(),
    val dailyReadingLogs: List<BackupDailyReadingLogRecord> = emptyList(),
    val localAggregateBooks: List<BackupLocalAggregateBookRecord> = emptyList(),
    val mangaReaderPrefs: List<BackupMangaReaderPrefRecord> = emptyList(),
    val readingTimes: List<BackupReadingTimeRecord> = emptyList(),
    val prefsUpdatedAt: Map<String, Long> = emptyMap(),
    val pluginEcosystem: BackupPluginEcosystemRecord? = null,
    val selfHostedSources: List<BackupSelfHostedSourceRecord> = emptyList(),
    val webdavMounts: List<BackupWebDavMountRecord> = emptyList(),
    val minCompatibleVersion: Long = BackupCompatibility.MIN_COMPATIBLE_FORMAT_VERSION,
    val compatBaseline: String? = BackupCompatibility.COMPAT_BASELINE,
    val sourceAppVersion: String? = AppVersion.VERSION,
    val capabilities: List<String> = BackupCompatibility.SUPPORTED_CAPABILITIES,
    val unknownExtensions: Map<String, JsonElement> = emptyMap(),
    val presentSections: Set<String> = emptySet(),
)

data class BackupMergeStats(
    val addedLocalMangaCount: Int,
    val addedRemoteMangaCount: Int,
    val updatedLocalProgressCount: Int,
    val updatedRemoteProgressCount: Int,
    val newlyReadChaptersCount: Int,
    val mergedCategoryCount: Int,
    val mergedBookmarkCount: Int,
)

data class BackupMergeResult(
    val merged: BackupSnapshot,
    val stats: BackupMergeStats,
    val needsLocalApply: Boolean,
    val needsRemotePush: Boolean,
)

data class WebDavSyncReport(
    val remoteExisted: Boolean,
    val uploadedMerged: Boolean,
    val totalMangaCount: Int,
    val stats: BackupMergeStats,
    val compatibility: BackupCompatibilityInfo = BackupCompatibility.exact(),
)

private val DEVICE_LOCAL_PREF_KEYS = setOf(
    LibraryRepository.PREF_WINDOW_SIZE,
    LibraryRepository.PREF_CLOSE_TO_TRAY,
    LibraryRepository.PREF_LOCAL_LIBRARY_ROOT,
    LibraryRepository.PREF_DOWNLOAD_ROOT,
    LibraryRepository.PREF_SCREENSHOT_DIR,
    LibraryRepository.PREF_LOCAL_IGNORED_PATHS,
    LibraryRepository.PREF_SMB_WATCH_ROOTS,
    LibraryRepository.PREF_PROXY_ENABLED,
    LibraryRepository.PREF_PROXY_HOST,
    LibraryRepository.PREF_PROXY_PORT,
    LibraryRepository.PREF_PROXY_PROTOCOL,
    "webdav.url",
    "webdav.user",
    "webdav.pass",
    "webdav.dir",
    "plugin.aiTranslate.credential",
    "custom.covers",
    "plugins.rootDir",
    "komiic.quota.state",
    "copy.guard.state",
    "download.allowCopymanga",
    "download.paused",
    "download.pausedTasks",
    "download.relocateState",
    "local.library.pathFingerprints",
)

private val SENSITIVE_PREF_KEYWORDS = listOf(
    "password",
    "passwd",
    "secret",
    "credential",
    "apikey",
    "api_key",
    "token",
    "cookie",
    "auth",
)

private val SENSITIVE_VALUE_PREFIXES = listOf(
    "sk-",
    "ttp-",
    "tp-",
    "AIza",
    "Bearer ",
)

private val NESTED_DPAPI_REGEX = Regex("""(?i)dpapi:v\d+:""")
private val NESTED_URL_AUTH_REGEX = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://[^/\s@]+@""")

internal const val MAX_JSON_NESTING_DEPTH = 64
internal const val MAX_UNKNOWN_EXTENSIONS_KEYS = 32
internal const val MAX_UNKNOWN_EXTENSIONS_BYTES = 1024 * 1024

/**
 * 线性 O(N) 预扫描 JSON 括号嵌套深度，防止深层恶意嵌套触发 `StackOverflowError` 击穿异常捕获。
 */
internal fun validateJsonNestingDepth(rawJson: String, maxDepth: Int = MAX_JSON_NESTING_DEPTH) {
    var depth = 0
    var inString = false
    var escaped = false
    for (ch in rawJson) {
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{', '[' -> {
                depth += 1
                if (depth > maxDepth) {
                    throw BackupFormatException("JSON 嵌套层级超过安全上限（>$maxDepth）")
                }
            }
            '}', ']' -> depth = (depth - 1).coerceAtLeast(0)
        }
    }
}

internal fun splitCsvPref(raw: String?): List<String> =
    raw?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()

internal fun isLocalDiskManga(source: String, sourceMangaId: String): Boolean =
    source.trim().equals(SourceId.LOCAL.raw, ignoreCase = true) &&
        !app.gamanga.desktop.source.WebDavLibrarySource.isWebDavMangaId(sourceMangaId.trim())

internal fun isLocalDiskMangaId(mangaId: String): Boolean {
    val trimmed = mangaId.trim()
    return trimmed.startsWith("local:", ignoreCase = true) &&
        !app.gamanga.desktop.source.WebDavLibrarySource.isWebDavMangaId(trimmed.substring(6).trim())
}

/**
 * 剔除绑定本机磁盘路径的 `SourceId.LOCAL` 漫画及其关联数据（保留 WebDAV 远端挂载书 `local:wdv_*`）。
 * 若快照未包含任何本机硬盘数据则原样返回 `this`，便于调用方以引用相等判断云端旧快照是否需回推净化。
 */
internal fun BackupSnapshot.withoutLocalDiskData(): BackupSnapshot {
    val mayHaveLocalDisk = localAggregateBooks.isNotEmpty() ||
        manga.any { isLocalDiskManga(it.source, it.sourceMangaId) } ||
        chapters.any { isLocalDiskMangaId(it.mangaId) } ||
        progress.any { isLocalDiskMangaId(it.mangaId) } ||
        mangaCategories.any { isLocalDiskMangaId(it.mangaId) } ||
        bookmarks.any { isLocalDiskMangaId(it.mangaId) } ||
        metaOverrides.any { isLocalDiskMangaId(it.mangaId) } ||
        mangaTags.any { isLocalDiskMangaId(it.mangaId) } ||
        mangaReaderPrefs.any { isLocalDiskMangaId(it.mangaId) } ||
        dailyReadingLogs.any { isLocalDiskMangaId(it.mangaId) } ||
        syncTombstones.any {
            it.entityType == LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE ||
                isLocalDiskMangaId(it.entityKey.substringBefore('|').substringBefore('#'))
        } ||
        prefs.any { (k, v) ->
            k == "stats.removedMangaMeta" ||
                (k.startsWith("chapterKinds.") && isLocalDiskMangaId(k.removePrefix("chapterKinds."))) ||
                (k == LibraryRepository.PREF_PINNED && splitCsvPref(v).any(::isLocalDiskMangaId)) ||
                (k == LibraryRepository.PREF_BROWSE_HISTORY && v.contains("\"LOCAL\"", ignoreCase = true))
        }
    if (!mayHaveLocalDisk) return this

    val localDiskMangaIds = manga.asSequence()
        .filter { isLocalDiskManga(it.source, it.sourceMangaId) }
        .map { it.id }
        .toHashSet()
    val localDiskChapterIds = chapters.asSequence()
        .filter { it.mangaId in localDiskMangaIds || isLocalDiskMangaId(it.mangaId) }
        .map { it.id }
        .toHashSet()
    fun isLocalId(id: String): Boolean = id in localDiskMangaIds || isLocalDiskMangaId(id)

    fun isLocalTombstone(t: BackupSyncTombstoneRecord): Boolean = when (t.entityType) {
        LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE -> true
        LibraryRepository.SYNC_ENTITY_FAVORITE,
        LibraryRepository.SYNC_ENTITY_LIBRARY_MEMBERSHIP,
        LibraryRepository.SYNC_ENTITY_PROGRESS,
        LibraryRepository.SYNC_ENTITY_META_OVERRIDE,
        -> isLocalId(t.entityKey)
        LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY,
        LibraryRepository.SYNC_ENTITY_MANGA_TAG,
        LibraryRepository.SYNC_ENTITY_BOOKMARK,
        -> isLocalId(t.entityKey.substringBefore('|'))
        LibraryRepository.SYNC_ENTITY_CHAPTER_READ ->
            t.entityKey in localDiskChapterIds || isLocalId(t.entityKey.substringBefore('#'))
        else -> false
    }

    val nextManga = manga.filterNot { it.id in localDiskMangaIds }
    val nextChapters = chapters.filterNot { isLocalId(it.mangaId) }
    val nextProgress = progress.filterNot { isLocalId(it.mangaId) }
    val nextMangaCats = mangaCategories.filterNot { isLocalId(it.mangaId) }
    val nextBookmarks = bookmarks.filterNot { isLocalId(it.mangaId) }
    val nextOverrides = metaOverrides.filterNot { isLocalId(it.mangaId) }
    val nextMangaTags = mangaTags.filterNot { isLocalId(it.mangaId) }
    val nextReaderPrefs = mangaReaderPrefs.filterNot { isLocalId(it.mangaId) }
    val nextDailyLogs = dailyReadingLogs.filterNot { isLocalId(it.mangaId) }
    val nextTombstones = syncTombstones.filterNot(::isLocalTombstone)

    var prefsChanged = false
    val removedPrefKeys = HashSet<String>()
    val nextPrefs = LinkedHashMap<String, String>(prefs.size)
    for ((k, v) in prefs) {
        when {
            k == "stats.removedMangaMeta" ||
                (k.startsWith("chapterKinds.") && isLocalId(k.removePrefix("chapterKinds."))) -> {
                prefsChanged = true
                removedPrefKeys += k
            }
            k == LibraryRepository.PREF_PINNED && v.isNotBlank() -> {
                val orig = splitCsvPref(v)
                val kept = orig.filterNot(::isLocalId)
                if (kept.size != orig.size) prefsChanged = true
                nextPrefs[k] = kept.joinToString(",")
            }
            k == LibraryRepository.PREF_BROWSE_HISTORY && v.contains("\"LOCAL\"", ignoreCase = true) -> {
                val decoded = BrowseHistoryStore.decode(v)
                val kept = decoded.filterNot { isLocalDiskManga(it.source.raw, it.sourceMangaId) }
                if (kept.size != decoded.size) {
                    prefsChanged = true
                    nextPrefs[k] = BrowseHistoryStore.encode(kept)
                } else {
                    nextPrefs[k] = v
                }
            }
            else -> nextPrefs[k] = v
        }
    }

    val changed = nextManga.size != manga.size ||
        nextChapters.size != chapters.size ||
        nextProgress.size != progress.size ||
        nextMangaCats.size != mangaCategories.size ||
        nextBookmarks.size != bookmarks.size ||
        nextOverrides.size != metaOverrides.size ||
        nextMangaTags.size != mangaTags.size ||
        nextReaderPrefs.size != mangaReaderPrefs.size ||
        nextDailyLogs.size != dailyReadingLogs.size ||
        nextTombstones.size != syncTombstones.size ||
        localAggregateBooks.isNotEmpty() ||
        prefsChanged
    if (!changed) return this

    val nextPrefsUpdatedAt = if (removedPrefKeys.isEmpty()) prefsUpdatedAt else prefsUpdatedAt.filterKeys { it !in removedPrefKeys }
    return copy(
        manga = nextManga,
        chapters = nextChapters,
        progress = nextProgress,
        mangaCategories = nextMangaCats,
        bookmarks = nextBookmarks,
        metaOverrides = nextOverrides,
        mangaTags = nextMangaTags,
        mangaReaderPrefs = nextReaderPrefs,
        dailyReadingLogs = nextDailyLogs,
        syncTombstones = nextTombstones,
        localAggregateBooks = emptyList(),
        prefs = nextPrefs,
        prefsUpdatedAt = nextPrefsUpdatedAt,
    )
}

internal fun isDeviceLocalPrefKey(key: String): Boolean {
    if (key in DEVICE_LOCAL_PREF_KEYS) return true
    val lower = key.lowercase()
    if (lower.startsWith("proxy.")) return true
    if (lower.startsWith("cookies.")) return true
    if (lower.startsWith("webdav.")) return true
    if (lower.startsWith("source.config.")) return true
    if (lower.startsWith("source.guard.state.")) return true
    if (lower.startsWith("source.detail.lastrefresh.")) return true
    if (lower.startsWith("update.")) return true
    if (lower.startsWith("library.refresh.")) return true
    if (lower.startsWith("plugins.lastupdatecheckat")) return true
    if (SENSITIVE_PREF_KEYWORDS.any { lower.contains(it) }) return true
    return false
}

internal fun sanitizeBackupPrefValue(key: String, value: String): String {
    if (key == LibraryRepository.PREF_BROWSE_HISTORY && value.isNotBlank()) {
        val decoded = BrowseHistoryStore.decode(value)
        if (decoded.isNotEmpty()) {
            return BrowseHistoryStore.encode(decoded)
        }
    }
    if (key == LibraryRepository.PREF_UPDATE_FEED && value.isNotBlank()) {
        val decoded = decodeUpdateFeedJson(value)
        if (decoded.isNotEmpty()) {
            return encodeUpdateFeedJson(decoded)
        }
    }
    return value
}

internal fun isSensitivePrefValue(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.startsWith("dpapi:v1:", ignoreCase = true)) return true
    if (NESTED_DPAPI_REGEX.containsMatchIn(trimmed)) return true
    if (NESTED_URL_AUTH_REGEX.containsMatchIn(trimmed)) return true
    if (SENSITIVE_VALUE_PREFIXES.any { trimmed.startsWith(it, ignoreCase = false) }) return true
    return false
}

internal fun isSensitiveOrDeviceLocalPref(key: String, value: String): Boolean {
    if (isDeviceLocalPrefKey(key)) return true
    return isSensitivePrefValue(value)
}

internal const val SYNC_TOMBSTONE_TTL_MS: Long = 90L * 24L * 60L * 60L * 1000L

private fun resolveUniqueCanonicalId(
    preferredId: String,
    seed: String,
    usedIds: MutableSet<String>,
): String {
    if (usedIds.add(preferredId)) return preferredId
    var attempt = 0
    while (true) {
        val candidate = java.util.UUID.nameUUIDFromBytes("$seed#$attempt".toByteArray(Charsets.UTF_8)).toString()
        if (usedIds.add(candidate)) return candidate
        attempt++
    }
}

internal fun remapTagOrderPrefValue(
    raw: String?,
    tagIdRemap: Map<String, String>,
    validTagIds: Set<String>,
): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(',')
        .asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { tagIdRemap[it] ?: it }
        .filter { it in validTagIds }
        .distinct()
        .toList()
}

/**
 * 双向合并两份书库快照（纯函数，不碰数据库与网络）：
 * - 书架漫画：按 `id` 求并集，缺失封面/作者字段自动互补；收藏标记优先按同步墓碑时间戳裁决；
 * - 章节状态：已读取并集（任意一端已读则保持已读），`lastOpenedAt` 与 `pageCount` 取较大值；
 * - 阅读进度：每本漫画按 `updatedAt` 较新者胜（同毫秒时取页码更大者）；
 * - 分类/标签与映射：分端建立旧 ID 到规范 ID 的独立映射，避免同 ID 异名串挂，并重映射规则与标签次序；
 * - 书签：按 `(mangaId, chapterId, page)` 哈希去重合并，保留较新时间戳；
 * - 偏好设置：仅同步跨设备偏好，屏蔽本机路径、窗口、代理与登录态。
 */
internal fun mergeBackupSnapshots(
    local: BackupSnapshot,
    remote: BackupSnapshot,
    nowMs: Long = System.currentTimeMillis(),
): BackupMergeResult {
    // 0. 合并双向同步变更与墓碑台账（按 (entityType, entityKey) 取较新时间戳；同毫秒时活跃态优先）
    data class TombstoneKey(val entityType: String, val entityKey: String)
    val cutoffMs = if (nowMs > SYNC_TOMBSTONE_TTL_MS) nowMs - SYNC_TOMBSTONE_TTL_MS else 0L
    fun List<BackupSyncTombstoneRecord>.toActiveMap(): Map<TombstoneKey, BackupSyncTombstoneRecord> {
        val out = linkedMapOf<TombstoneKey, BackupSyncTombstoneRecord>()
        for (t in this) {
            if (cutoffMs > 0L && t.updatedAt in 1L until cutoffMs) continue
            val k = TombstoneKey(t.entityType, t.entityKey)
            val prev = out[k]
            if (prev == null || t.updatedAt > prev.updatedAt || (t.updatedAt == prev.updatedAt && t.state > prev.state)) {
                out[k] = t
            }
        }
        return out
    }
    val localTombMap = local.syncTombstones.toActiveMap()
    val remoteTombMap = remote.syncTombstones.toActiveMap()
    val mergedTombMap = linkedMapOf<TombstoneKey, BackupSyncTombstoneRecord>()
    for (k in localTombMap.keys + remoteTombMap.keys) {
        val l = localTombMap[k]
        val r = remoteTombMap[k]
        mergedTombMap[k] = when {
            l != null && r == null -> l
            l == null && r != null -> r
            l != null && r != null -> {
                if (r.updatedAt > l.updatedAt || (r.updatedAt == l.updatedAt && r.state > l.state)) r else l
            }
            else -> continue
        }
    }
    val tombstonesChangedForLocal = mergedTombMap.any { (k, v) -> localTombMap[k] != v }
    val tombstonesChangedForRemote = mergedTombMap.any { (k, v) -> remoteTombMap[k] != v }
    val favoriteTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val tagTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val mangaTagTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val scTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val aggregateTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val membershipTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val categoryTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val mangaCategoryTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val bookmarkTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val chapterReadTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val progressTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    val metaOverrideTombs = hashMapOf<String, BackupSyncTombstoneRecord>()
    var statsClearTomb: BackupSyncTombstoneRecord? = null
    for (t in mergedTombMap.values) {
        when (t.entityType) {
            LibraryRepository.SYNC_ENTITY_FAVORITE -> favoriteTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_TAG -> tagTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_MANGA_TAG -> mangaTagTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_SMART_COLLECTION -> scTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE -> aggregateTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_LIBRARY_MEMBERSHIP -> membershipTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_CATEGORY -> categoryTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY -> mangaCategoryTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_BOOKMARK -> bookmarkTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_CHAPTER_READ -> chapterReadTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_PROGRESS -> progressTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_META_OVERRIDE -> metaOverrideTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_READING_STATS_CLEAR -> {
                if (t.entityKey == "global") statsClearTomb = t
            }
        }
    }

    // 1. 书架按 id 求并集（先过滤已被有效墓碑删除的本地聚合书，避免聚合书在双端合并后复生）
    val localAggregateMap = local.localAggregateBooks.associateBy { it.mangaId }
    val remoteAggregateMap = remote.localAggregateBooks.associateBy { it.mangaId }
    val deletedAggregateMangaIds = hashSetOf<String>()
    for ((mid, aggTomb) in aggregateTombs) {
        if (aggTomb.state != 0) continue
        val latestAggUpdatedAt = maxOf(
            localAggregateMap[mid]?.updatedAt ?: 0L,
            remoteAggregateMap[mid]?.updatedAt ?: 0L,
        )
        if (aggTomb.updatedAt >= latestAggUpdatedAt) {
            deletedAggregateMangaIds += mid
        }
    }

    val localMangaMap = local.manga.associateBy { it.id }
    val remoteMangaMap = remote.manga.associateBy { it.id }
    val allMangaIds = (localMangaMap.keys + remoteMangaMap.keys)

    val deletedMemberIds = hashSetOf<String>()
    for ((mid, memTomb) in membershipTombs) {
        if (memTomb.state != 0) continue
        val latestAddedAt = maxOf(localMangaMap[mid]?.addedAt ?: 0L, remoteMangaMap[mid]?.addedAt ?: 0L)
        if (memTomb.updatedAt >= latestAddedAt) {
            deletedMemberIds += mid
        }
    }

    val mergedManga = ArrayList<BackupMangaRecord>(allMangaIds.size)
    var addedLocalManga = 0
    var addedRemoteManga = 0
    var updatedLocalMeta = false
    var updatedRemoteMeta = false

    for (id in allMangaIds) {
        val l = localMangaMap[id]
        val r = remoteMangaMap[id]
        if (id in deletedAggregateMangaIds || id in deletedMemberIds) {
            if (l != null) updatedLocalMeta = true
            if (r != null) updatedRemoteMeta = true
            continue
        }
        val favTomb = favoriteTombs[id]
        when {
            l != null && r == null -> {
                val resolvedFav = favTomb?.takeIf { it.updatedAt > 0L }?.let { it.state == 1 } ?: l.isFavorite
                if (resolvedFav != l.isFavorite) updatedLocalMeta = true
                mergedManga += if (resolvedFav == l.isFavorite) l else l.copy(isFavorite = resolvedFav)
                addedRemoteManga++
            }
            l == null && r != null -> {
                val resolvedFav = favTomb?.takeIf { it.updatedAt > 0L }?.let { it.state == 1 } ?: r.isFavorite
                if (resolvedFav != r.isFavorite) updatedRemoteMeta = true
                mergedManga += if (resolvedFav == r.isFavorite) r else r.copy(isFavorite = resolvedFav)
                addedLocalManga++
            }
            l != null && r != null -> {
                val mergedCoverUrl = l.coverUrl?.takeIf { it.isNotBlank() } ?: r.coverUrl?.takeIf { it.isNotBlank() }
                val mergedCoverColorHex = l.coverColorHex?.takeIf { it.isNotBlank() } ?: r.coverColorHex?.takeIf { it.isNotBlank() }
                val mergedAuthor = l.author?.takeIf { it.isNotBlank() } ?: r.author?.takeIf { it.isNotBlank() }
                val mergedAddedAt = when {
                    l.addedAt > 0L && r.addedAt > 0L -> minOf(l.addedAt, r.addedAt)
                    l.addedAt > 0L -> l.addedAt
                    else -> r.addedAt
                }
                val mergedInLibrary = l.inLibrary || r.inLibrary
                val mergedIsFavorite = favTomb?.takeIf { it.updatedAt > 0L }?.let { it.state == 1 }
                    ?: (l.isFavorite || r.isFavorite)
                val mergedBangumiId = l.bangumiSubjectId ?: r.bangumiSubjectId
                if ((l.coverUrl.isNullOrBlank() && !mergedCoverUrl.isNullOrBlank()) ||
                    (l.coverColorHex.isNullOrBlank() && !mergedCoverColorHex.isNullOrBlank()) ||
                    (l.author.isNullOrBlank() && !mergedAuthor.isNullOrBlank()) ||
                    mergedAddedAt != l.addedAt ||
                    mergedInLibrary != l.inLibrary ||
                    mergedIsFavorite != l.isFavorite ||
                    mergedBangumiId != l.bangumiSubjectId
                ) {
                    updatedLocalMeta = true
                }
                if ((r.coverUrl.isNullOrBlank() && !mergedCoverUrl.isNullOrBlank()) ||
                    (r.coverColorHex.isNullOrBlank() && !mergedCoverColorHex.isNullOrBlank()) ||
                    (r.author.isNullOrBlank() && !mergedAuthor.isNullOrBlank()) ||
                    mergedAddedAt != r.addedAt ||
                    mergedInLibrary != r.inLibrary ||
                    mergedIsFavorite != r.isFavorite ||
                    mergedBangumiId != r.bangumiSubjectId
                ) {
                    updatedRemoteMeta = true
                }
                mergedManga += BackupMangaRecord(
                    id = l.id,
                    title = l.title.ifBlank { r.title },
                    source = l.source.ifBlank { r.source },
                    sourceMangaId = l.sourceMangaId.ifBlank { r.sourceMangaId },
                    coverUrl = mergedCoverUrl,
                    coverColorHex = mergedCoverColorHex,
                    author = mergedAuthor,
                    addedAt = mergedAddedAt,
                    inLibrary = mergedInLibrary,
                    isFavorite = mergedIsFavorite,
                    bangumiSubjectId = mergedBangumiId,
                )
            }
        }
    }

    // 2. 章节按 id 求并集（已读布尔取 OR，打开时间取 max）
    val localChapterMap = local.chapters.associateBy { it.id }
    val remoteChapterMap = remote.chapters.associateBy { it.id }
    val allChapterIds = (localChapterMap.keys + remoteChapterMap.keys)

    val mergedChapters = ArrayList<BackupChapterRecord>(allChapterIds.size)
    var newlyReadForLocal = 0
    var newlyReadForRemote = 0

    for (cid in allChapterIds) {
        val l = localChapterMap[cid]
        val r = remoteChapterMap[cid]
        val ownerMangaId = l?.mangaId ?: r?.mangaId
        if (ownerMangaId != null && (ownerMangaId in deletedAggregateMangaIds || ownerMangaId in deletedMemberIds)) continue
        val readTomb = chapterReadTombs[cid]
        when {
            l != null && r == null -> {
                val tombRead = if (readTomb != null && readTomb.updatedAt >= l.readAt) readTomb.state == 1 else l.isRead
                if (tombRead != l.isRead) {
                    updatedLocalMeta = true
                    if (tombRead) newlyReadForLocal++
                }
                mergedChapters += l.copy(isRead = tombRead)
                if (tombRead) newlyReadForRemote++
            }
            l == null && r != null -> {
                val tombRead = if (readTomb != null && readTomb.updatedAt >= r.readAt) readTomb.state == 1 else r.isRead
                if (tombRead != r.isRead) {
                    updatedRemoteMeta = true
                    if (tombRead) newlyReadForRemote++
                }
                mergedChapters += r.copy(isRead = tombRead)
                if (tombRead) newlyReadForLocal++
            }
            l != null && r != null -> {
                val mergedReadAt = maxOf(l.readAt, r.readAt, readTomb?.updatedAt ?: 0L)
                val mergedIsRead = if (readTomb != null && readTomb.updatedAt >= maxOf(l.readAt, r.readAt)) {
                    readTomb.state == 1
                } else {
                    l.isRead || r.isRead
                }
                if (l.isRead != mergedIsRead) newlyReadForLocal++
                if (r.isRead != mergedIsRead) newlyReadForRemote++
                val mergedPageCount = maxOf(l.pageCount, r.pageCount)
                val mergedLastOpenedAt = maxOf(l.lastOpenedAt, r.lastOpenedAt)
                if (mergedLastOpenedAt > l.lastOpenedAt || mergedPageCount > l.pageCount || mergedReadAt > l.readAt) {
                    updatedLocalMeta = true
                }
                if (mergedLastOpenedAt > r.lastOpenedAt || mergedPageCount > r.pageCount || mergedReadAt > r.readAt) {
                    updatedRemoteMeta = true
                }
                mergedChapters += BackupChapterRecord(
                    id = l.id,
                    mangaId = l.mangaId,
                    name = l.name.ifBlank { r.name },
                    chapterIndex = minOf(l.chapterIndex, r.chapterIndex).takeIf { it >= 0 } ?: l.chapterIndex,
                    isRead = mergedIsRead,
                    pageCount = mergedPageCount,
                    lastOpenedAt = mergedLastOpenedAt,
                    readAt = mergedReadAt,
                )
            }
        }
    }

    // 3. 阅读进度按 updatedAt 较新者胜（结合 PROGRESS 墓碑与同毫秒字典序确定性破平局防震荡）
    val globalProgressClearTs = progressTombs["*"]?.takeIf { it.state == 0 }?.updatedAt ?: 0L
    val localProgressMap = local.progress.associateBy { it.mangaId }
    val remoteProgressMap = remote.progress.associateBy { it.mangaId }
    val allProgressMangaIds = (localProgressMap.keys + remoteProgressMap.keys)

    val mergedProgress = ArrayList<BackupProgressRecord>(allProgressMangaIds.size)
    var updatedLocalProgress = 0
    var updatedRemoteProgress = 0

    for (mid in allProgressMangaIds) {
        if (mid in deletedAggregateMangaIds || mid in deletedMemberIds) continue
        val l = localProgressMap[mid]
        val r = remoteProgressMap[mid]
        val progTomb = progressTombs[mid]
        val deletedTs = maxOf(globalProgressClearTs, progTomb?.takeIf { it.state == 0 }?.updatedAt ?: 0L)
        val latestUpdated = maxOf(l?.updatedAt ?: 0L, r?.updatedAt ?: 0L)
        if (deletedTs > 0L && deletedTs >= latestUpdated) {
            if (l != null) updatedLocalProgress++
            if (r != null) updatedRemoteProgress++
            continue
        }
        when {
            l != null && r == null -> {
                mergedProgress += l
                updatedRemoteProgress++
            }
            l == null && r != null -> {
                mergedProgress += r
                updatedLocalProgress++
            }
            l != null && r != null -> {
                val pickRemote = when {
                    r.updatedAt != l.updatedAt -> r.updatedAt > l.updatedAt
                    r.chapterId != l.chapterId -> r.chapterId > l.chapterId
                    else -> r.page > l.page
                }
                val winner = if (pickRemote) r else l
                if (winner != l) updatedLocalProgress++
                if (winner != r) updatedRemoteProgress++
                mergedProgress += winner
            }
        }
    }

    // 4. 分类按 name 去重合并，分端建立旧 id -> 规范 id 映射避免同 id 异名串挂（O(N) 哈希查重）
    val canonicalByName = linkedMapOf<String, BackupCategoryRecord>()
    val localCatIdRemap = hashMapOf<String, String>()
    val remoteCatIdRemap = hashMapOf<String, String>()
    val usedCatIds = hashSetOf<String>()
    val localCatNames = HashSet<String>(local.categories.size)
    for (cat in local.categories) {
        val key = cat.name.trim()
        if (key.isEmpty()) continue
        localCatNames += key
        val existing = canonicalByName[key]
        if (existing == null) {
            val resolvedId = resolveUniqueCanonicalId(cat.id, "cat:$key", usedCatIds)
            val canonical = if (resolvedId == cat.id) cat else cat.copy(id = resolvedId)
            canonicalByName[key] = canonical
            localCatIdRemap[cat.id] = resolvedId
        } else {
            localCatIdRemap[cat.id] = existing.id
        }
    }
    var addedLocalCategories = 0
    var addedRemoteCategories = 0
    val remoteCatNames = HashSet<String>(remote.categories.size)
    for (cat in remote.categories) {
        val key = cat.name.trim()
        if (key.isEmpty()) continue
        remoteCatNames += key
        val existing = canonicalByName[key]
        if (existing == null) {
            val resolvedId = resolveUniqueCanonicalId(cat.id, "cat:$key", usedCatIds)
            val canonical = if (resolvedId == cat.id) cat else cat.copy(id = resolvedId)
            canonicalByName[key] = canonical
            remoteCatIdRemap[cat.id] = resolvedId
            addedLocalCategories++
            if (resolvedId != cat.id) addedRemoteCategories++
        } else {
            remoteCatIdRemap[cat.id] = existing.id
            if (cat.id != existing.id) {
                addedRemoteCategories++
            }
        }
    }
    for (key in localCatNames) {
        if (key !in remoteCatNames) {
            addedRemoteCategories++
        }
    }

    var deletedLocalCategories = 0
    var deletedRemoteCategories = 0
    val localCatIdByName = local.categories.associate { it.name.trim() to it.id }
    val remoteCatIdByName = remote.categories.associate { it.name.trim() to it.id }
    val survivingCatByName = linkedMapOf<String, BackupCategoryRecord>()
    for ((key, cat) in canonicalByName) {
        val origLocalId = localCatIdByName[key]
        val origRemoteId = remoteCatIdByName[key]
        val latestTombTs = listOfNotNull(
            categoryTombs[cat.id]?.takeIf { it.state == 0 }?.updatedAt,
            origLocalId?.let { categoryTombs[it]?.takeIf { t -> t.state == 0 }?.updatedAt },
            origRemoteId?.let { categoryTombs[it]?.takeIf { t -> t.state == 0 }?.updatedAt },
            categoryTombs["name:$key"]?.takeIf { it.state == 0 }?.updatedAt,
        ).maxOrNull()
        val latestActiveTs = listOfNotNull(
            categoryTombs[cat.id]?.takeIf { it.state == 1 }?.updatedAt,
            origLocalId?.let { categoryTombs[it]?.takeIf { t -> t.state == 1 }?.updatedAt },
            origRemoteId?.let { categoryTombs[it]?.takeIf { t -> t.state == 1 }?.updatedAt },
            categoryTombs["name:$key"]?.takeIf { t -> t.state == 1 }?.updatedAt,
        ).maxOrNull() ?: 0L
        if (latestTombTs != null && latestTombTs >= cat.createdAt && latestTombTs >= latestActiveTs) {
            if (key in localCatNames) deletedLocalCategories++
            if (key in remoteCatNames) deletedRemoteCategories++
            continue
        }
        survivingCatByName[key] = cat
    }

    val mergedCategoryList = survivingCatByName.values
        .sortedWith(compareBy<BackupCategoryRecord> { it.sortOrder }.thenBy { it.createdAt })
    val catNameByCanonicalId = mergedCategoryList.associate { it.id to it.name.trim() }

    val localCatLinks = local.mangaCategories
        .filterNot { it.mangaId in deletedAggregateMangaIds || it.mangaId in deletedMemberIds }
        .map { BackupMangaCategoryRecord(it.mangaId, localCatIdRemap[it.categoryId] ?: it.categoryId) }
        .toSet()
    val remoteCatLinks = remote.mangaCategories
        .filterNot { it.mangaId in deletedAggregateMangaIds || it.mangaId in deletedMemberIds }
        .map { BackupMangaCategoryRecord(it.mangaId, remoteCatIdRemap[it.categoryId] ?: it.categoryId) }
        .toSet()
    val mergedCatLinkSet = (localCatLinks + remoteCatLinks).filterTo(linkedSetOf()) { link ->
        val catName = catNameByCanonicalId[link.categoryId] ?: return@filterTo false
        val nameTomb = mangaCategoryTombs[LibraryRepository.mangaCategoryTombstoneKey(link.mangaId, catName)]
        val idTomb = mangaCategoryTombs["${link.mangaId}|${link.categoryId}"]
        val tomb = when {
            nameTomb != null && idTomb != null -> if (nameTomb.updatedAt >= idTomb.updatedAt) nameTomb else idTomb
            else -> nameTomb ?: idTomb
        }
        !(tomb != null && tomb.state == 0)
    }
    val mergedCatLinks = mergedCatLinkSet.toList()
    val catLinksChangedForLocal = mergedCatLinkSet != localCatLinks
    val catLinksChangedForRemote = mergedCatLinkSet != remoteCatLinks

    // 5. 书签按 (mangaId, chapterId, page) O(N) 哈希去重保留较新时间戳并应用删除墓碑
    data class BookmarkKey(val mangaId: String, val chapterId: String, val page: Long)
    val bookmarkMap = linkedMapOf<BookmarkKey, BackupBookmarkRecord>()
    val localBookmarkKeys = HashSet<BookmarkKey>(local.bookmarks.size)
    for (bm in local.bookmarks) {
        if (bm.mangaId in deletedAggregateMangaIds || bm.mangaId in deletedMemberIds) continue
        val k = BookmarkKey(bm.mangaId, bm.chapterId, bm.page)
        localBookmarkKeys += k
        bookmarkMap[k] = bm
    }
    var addedLocalBookmarks = 0
    var addedRemoteBookmarks = 0
    var deletedLocalBookmarks = 0
    var deletedRemoteBookmarks = 0
    val remoteBookmarkKeys = HashSet<BookmarkKey>(remote.bookmarks.size)
    for (bm in remote.bookmarks) {
        if (bm.mangaId in deletedAggregateMangaIds || bm.mangaId in deletedMemberIds) continue
        val k = BookmarkKey(bm.mangaId, bm.chapterId, bm.page)
        remoteBookmarkKeys += k
        val existing = bookmarkMap[k]
        if (existing == null) {
            bookmarkMap[k] = bm
            addedLocalBookmarks++
        } else if (bm.createdAt > existing.createdAt) {
            bookmarkMap[k] = bm
            addedLocalBookmarks++
        } else if (existing.createdAt > bm.createdAt) {
            addedRemoteBookmarks++
        }
    }
    for (k in localBookmarkKeys) {
        if (k !in remoteBookmarkKeys) {
            addedRemoteBookmarks++
        }
    }
    val mergedBookmarks = bookmarkMap.entries.mapNotNull { (k, bm) ->
        val coordTomb = bookmarkTombs[LibraryRepository.bookmarkTombstoneKey(bm.mangaId, bm.chapterId, bm.page)]
        val idTomb = bookmarkTombs[bm.id]
        val tomb = when {
            coordTomb != null && idTomb != null -> if (coordTomb.updatedAt >= idTomb.updatedAt) coordTomb else idTomb
            else -> coordTomb ?: idTomb
        }
        if (tomb != null && tomb.state == 0 && tomb.updatedAt >= bm.createdAt) {
            if (k in localBookmarkKeys) deletedLocalBookmarks++
            if (k in remoteBookmarkKeys) deletedRemoteBookmarks++
            null
        } else {
            bm
        }
    }.sortedByDescending { it.createdAt }

    // 5.5 用户自定义元数据覆写按 updatedAt 较新者胜并应用删除墓碑
    val localOverrideMap = local.metaOverrides.associateBy { it.mangaId }
    val remoteOverrideMap = remote.metaOverrides.associateBy { it.mangaId }
    val allOverrideIds = (localOverrideMap.keys + remoteOverrideMap.keys)
    val mergedOverrides = ArrayList<BackupMangaMetaOverrideRecord>(allOverrideIds.size)
    var updatedLocalOverrides = 0
    var updatedRemoteOverrides = 0
    for (mid in allOverrideIds) {
        if (mid in deletedAggregateMangaIds || mid in deletedMemberIds) continue
        val l = localOverrideMap[mid]
        val r = remoteOverrideMap[mid]
        val winner = when {
            l != null && r == null -> {
                updatedRemoteOverrides++
                l
            }
            l == null && r != null -> {
                updatedLocalOverrides++
                r
            }
            l != null && r != null -> {
                if (r.updatedAt > l.updatedAt) {
                    updatedLocalOverrides++
                    r
                } else {
                    if (l.updatedAt > r.updatedAt) updatedRemoteOverrides++
                    l
                }
            }
            else -> continue
        }
        val ovTomb = metaOverrideTombs[mid]
        if (ovTomb != null && ovTomb.state == 0 && ovTomb.updatedAt >= winner.updatedAt) {
            if (l != null) updatedLocalOverrides++
            if (r != null) updatedRemoteOverrides++
            continue
        }
        mergedOverrides += winner
    }

    // 5.5b 本地多单行本聚合配置按 updatedAt 较新者胜，并应用删除墓碑
    val survivingMangaIds = mergedManga.mapTo(HashSet(mergedManga.size)) { it.id }
    val allAggregateIds = (localAggregateMap.keys + remoteAggregateMap.keys)
    val mergedAggregates = ArrayList<BackupLocalAggregateBookRecord>(allAggregateIds.size)
    var updatedLocalAggregates = 0
    var updatedRemoteAggregates = 0
    for (mid in allAggregateIds) {
        val l = localAggregateMap[mid]
        val r = remoteAggregateMap[mid]
        val winner = when {
            l != null && r == null -> {
                updatedRemoteAggregates++
                l
            }
            l == null && r != null -> {
                updatedLocalAggregates++
                r
            }
            l != null && r != null -> {
                if (r.updatedAt > l.updatedAt) {
                    updatedLocalAggregates++
                    r
                } else {
                    if (l.updatedAt > r.updatedAt) updatedRemoteAggregates++
                    l
                }
            }
            else -> continue
        }
        val aggTomb = aggregateTombs[mid]
        if (aggTomb != null && aggTomb.state == 0 && aggTomb.updatedAt >= winner.updatedAt) {
            if (l != null) updatedLocalAggregates++
            if (r != null) updatedRemoteAggregates++
            continue
        }
        if (mid !in survivingMangaIds) continue
        mergedAggregates += winner
    }

    // 5.6 统一纯粹标签按 normalizedName 去重合并，分端独立重映射并应用同步墓碑（O(N) 哈希查重）
    val canonicalTagByNorm = linkedMapOf<String, BackupTagRecord>()
    val localTagIdRemap = hashMapOf<String, String>()
    val remoteTagIdRemap = hashMapOf<String, String>()
    val usedTagIds = hashSetOf<String>()
    val localTagNorms = HashSet<String>(local.tags.size)
    for (tag in local.tags) {
        val cleanName = tag.name.trim()
        if (cleanName.isEmpty()) continue
        val norm = tag.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(cleanName) }
        localTagNorms += norm
        val existing = canonicalTagByNorm[norm]
        if (existing == null) {
            val resolvedId = resolveUniqueCanonicalId(tag.id, "tag:$norm", usedTagIds)
            canonicalTagByNorm[norm] = tag.copy(id = resolvedId, name = cleanName, normalizedName = norm)
            localTagIdRemap[tag.id] = resolvedId
        } else {
            localTagIdRemap[tag.id] = existing.id
        }
    }
    var addedLocalTags = 0
    var addedRemoteTags = 0
    val remoteTagNorms = HashSet<String>(remote.tags.size)
    for (tag in remote.tags) {
        val cleanName = tag.name.trim()
        if (cleanName.isEmpty()) continue
        val norm = tag.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(cleanName) }
        remoteTagNorms += norm
        val existing = canonicalTagByNorm[norm]
        if (existing == null) {
            val resolvedId = resolveUniqueCanonicalId(tag.id, "tag:$norm", usedTagIds)
            canonicalTagByNorm[norm] = tag.copy(id = resolvedId, name = cleanName, normalizedName = norm)
            remoteTagIdRemap[tag.id] = resolvedId
            addedLocalTags++
            if (resolvedId != tag.id) addedRemoteTags++
        } else {
            remoteTagIdRemap[tag.id] = existing.id
            if (tag.id != existing.id) addedRemoteTags++
        }
    }
    for (norm in localTagNorms) {
        if (norm !in remoteTagNorms) {
            addedRemoteTags++
        }
    }

    var deletedLocalTags = 0
    var deletedRemoteTags = 0
    val survivingTagsByNorm = linkedMapOf<String, BackupTagRecord>()
    for ((norm, tag) in canonicalTagByNorm) {
        val tomb = tagTombs[norm]
        if (tomb != null && tomb.state == 0 && tomb.updatedAt >= tag.createdAt) {
            if (norm in localTagNorms) deletedLocalTags++
            if (norm in remoteTagNorms) deletedRemoteTags++
            continue
        }
        survivingTagsByNorm[norm] = tag
    }
    val mergedTags = survivingTagsByNorm.values
        .sortedWith(compareBy<BackupTagRecord> { it.createdAt }.thenBy { it.name })
    val survivingTagNormById = survivingTagsByNorm.values.associate { it.id to it.normalizedName }
    val survivingTagIds = survivingTagNormById.keys

    val localTagLinks = local.mangaTags
        .map { BackupMangaTagRecord(it.mangaId, localTagIdRemap[it.tagId] ?: it.tagId) }
        .toSet()
    val remoteTagLinks = remote.mangaTags
        .map { BackupMangaTagRecord(it.mangaId, remoteTagIdRemap[it.tagId] ?: it.tagId) }
        .toSet()
    val mergedTagLinkSet = (localTagLinks + remoteTagLinks).filterTo(linkedSetOf()) { link ->
        val norm = survivingTagNormById[link.tagId] ?: return@filterTo false
        val linkTomb = mangaTagTombs[LibraryRepository.mangaTagTombstoneKey(link.mangaId, norm)]
        !(linkTomb != null && linkTomb.state == 0)
    }
    val mergedTagLinks = mergedTagLinkSet.toList()
    val tagLinksChangedForLocal = mergedTagLinkSet != localTagLinks
    val tagLinksChangedForRemote = mergedTagLinkSet != remoteTagLinks

    // 5.7 智能合集按 id 做 LWW（updatedAt 较新者胜），分端重映射规则中的分类/标签 ID 并应用删除墓碑
    fun remapSc(
        sc: BackupSmartCollectionRecord,
        catRemap: Map<String, String>,
        tRemap: Map<String, String>,
    ): BackupSmartCollectionRecord {
        val remappedRule = app.gamanga.desktop.data.SmartCollectionRule.remapRuleJson(
            raw = sc.ruleJson,
            categoryIdRemap = catRemap,
            tagIdRemap = tRemap,
        )
        return if (remappedRule == sc.ruleJson) sc else sc.copy(ruleJson = remappedRule)
    }
    val localScMap = local.smartCollections.associateBy { it.id }
    val remoteScMap = remote.smartCollections.associateBy { it.id }
    val allScIds = (localScMap.keys + remoteScMap.keys)
    val mergedByName = linkedMapOf<String, BackupSmartCollectionRecord>()
    var updatedLocalSc = 0
    var updatedRemoteSc = 0
    for (scId in allScIds) {
        val l = localScMap[scId]?.let { remapSc(it, localCatIdRemap, localTagIdRemap) }
        val r = remoteScMap[scId]?.let { remapSc(it, remoteCatIdRemap, remoteTagIdRemap) }
        val winner = when {
            l != null && r == null -> {
                updatedRemoteSc++
                l
            }
            l == null && r != null -> {
                updatedLocalSc++
                r
            }
            l != null && r != null -> {
                if (r.updatedAt > l.updatedAt) {
                    updatedLocalSc++
                    r
                } else {
                    if (l.updatedAt > r.updatedAt) updatedRemoteSc++
                    l
                }
            }
            else -> continue
        }
        val scTomb = scTombs[winner.id]
        if (scTomb != null && scTomb.state == 0 && scTomb.updatedAt >= winner.updatedAt) {
            if (l != null) updatedLocalSc++
            if (r != null) updatedRemoteSc++
            continue
        }
        val normName = winner.name.trim()
        if (normName.isEmpty()) continue
        val prev = mergedByName[normName]
        if (prev == null || winner.updatedAt > prev.updatedAt) {
            if (prev != null) {
                updatedLocalSc++
                updatedRemoteSc++
            }
            mergedByName[normName] = winner.copy(name = normName)
        }
    }
    val mergedSmartCollections = mergedByName.values.toList()

    // 6. 跨设备安全偏好合并（按 prefsUpdatedAt LWW + 结构化语义合并，避免旧设备反杀新设置）
    val mergedPrefs = linkedMapOf<String, String>()
    val mergedPrefsUpdatedAt = linkedMapOf<String, Long>()
    val allSafePrefKeys = LinkedHashSet<String>().apply {
        remote.prefs.forEach { (k, v) -> if (!isSensitiveOrDeviceLocalPref(k, v)) add(k) }
        local.prefs.forEach { (k, v) -> if (!isSensitiveOrDeviceLocalPref(k, v)) add(k) }
    }
    for (k in allSafePrefKeys) {
        val lv = local.prefs[k]?.takeIf { !isSensitiveOrDeviceLocalPref(k, it) }
        val rv = remote.prefs[k]?.takeIf { !isSensitiveOrDeviceLocalPref(k, it) }
        val lt = local.prefsUpdatedAt[k] ?: 0L
        val rt = remote.prefsUpdatedAt[k] ?: 0L
        val (value, ts) = when {
            k == LibraryRepository.PREF_BROWSE_HISTORY && lv != null && rv != null -> {
                val merged = BrowseHistoryStore.mergeEntries(
                    BrowseHistoryStore.decode(lv),
                    BrowseHistoryStore.decode(rv),
                )
                BrowseHistoryStore.encode(merged) to maxOf(lt, rt)
            }
            k == LibraryRepository.PREF_UPDATE_FEED && lv != null && rv != null -> {
                val merged = app.gamanga.desktop.data.mergeUpdateFeed(
                    decodeUpdateFeedJson(lv),
                    decodeUpdateFeedJson(rv),
                )
                encodeUpdateFeedJson(merged) to maxOf(lt, rt)
            }
            k == LibraryRepository.PREF_PINNED && lv != null && rv != null -> {
                val mergedIds = (splitCsvPref(lv) + splitCsvPref(rv)).distinct()
                mergedIds.joinToString(",") to maxOf(lt, rt)
            }
            k == "search.history" && lv != null && rv != null -> {
                val mergedItems = (lv.split('\n') + rv.split('\n')).map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(50)
                mergedItems.joinToString("\n") to maxOf(lt, rt)
            }
            lv != null && rv == null -> lv to lt
            lv == null && rv != null -> rv to rt
            lv != null && rv != null -> {
                when {
                    rt > lt -> rv to rt
                    lt > rt -> lv to lt
                    else -> if (rv > lv) rv to rt else lv to lt
                }
            }
            else -> continue
        }
        mergedPrefs[k] = value
        if (ts > 0L) mergedPrefsUpdatedAt[k] = ts
    }
    val tagOrderKey = app.gamanga.desktop.data.PREF_TAG_ORDER
    val hasLocalTagOrder = local.prefs.containsKey(tagOrderKey)
    val hasRemoteTagOrder = remote.prefs.containsKey(tagOrderKey)
    if (hasLocalTagOrder || hasRemoteTagOrder) {
        val localOrder = remapTagOrderPrefValue(local.prefs[tagOrderKey], localTagIdRemap, survivingTagIds)
        val remoteOrder = remapTagOrderPrefValue(remote.prefs[tagOrderKey], remoteTagIdRemap, survivingTagIds)
        val mergedOrderValue = (localOrder + remoteOrder).distinct().joinToString(",")
        mergedPrefs[tagOrderKey] = mergedOrderValue
    }

    val prefsChangedForLocal = mergedPrefs.any { (k, v) ->
        !isSensitiveOrDeviceLocalPref(k, v) && local.prefs[k] != v
    }
    val prefsChangedForRemote = mergedPrefs.any { (k, v) ->
        !isSensitiveOrDeviceLocalPref(k, v) && remote.prefs[k] != v
    }

    // 7. 每日作品级阅读日志与总时长合并（受 READING_STATS_CLEAR 墓碑约束，幂等不翻倍）
    val clearStatsTs = statsClearTomb?.takeIf { it.state == 0 }?.updatedAt ?: 0L
    val localDailyByKey = local.dailyReadingLogs.associateBy { it.day to it.mangaId }
    val remoteDailyByKey = remote.dailyReadingLogs.associateBy { it.day to it.mangaId }
    val allDailyKeys = linkedSetOf<Pair<String, String>>().apply {
        addAll(localDailyByKey.keys)
        addAll(remoteDailyByKey.keys)
    }
    var dailyLogsChangedForLocal = false
    var dailyLogsChangedForRemote = false
    val mergedDailyReadingLogs = allDailyKeys.mapNotNull { key ->
        val l = localDailyByKey[key]
        val r = remoteDailyByKey[key]
        val latestTs = maxOf(l?.updatedAt ?: 0L, r?.updatedAt ?: 0L, l?.lastReadAt ?: 0L, r?.lastReadAt ?: 0L)
        if (clearStatsTs > 0L && latestTs in 1L..clearStatsTs) {
            if (l != null) dailyLogsChangedForLocal = true
            if (r != null) dailyLogsChangedForRemote = true
            return@mapNotNull null
        }
        val merged = when {
            l == null -> r!!
            r == null -> l
            else -> BackupDailyReadingLogRecord(
                day = key.first,
                mangaId = key.second,
                seconds = maxOf(l.seconds, r.seconds),
                pagesRead = maxOf(l.pagesRead, r.pagesRead),
                chaptersCompleted = maxOf(l.chaptersCompleted, r.chaptersCompleted),
                lastReadAt = maxOf(l.lastReadAt, r.lastReadAt),
                updatedAt = maxOf(l.updatedAt, r.updatedAt),
            )
        }
        if (l != merged) dailyLogsChangedForLocal = true
        if (r != merged) dailyLogsChangedForRemote = true
        merged
    }.sortedWith(compareByDescending<BackupDailyReadingLogRecord> { it.day }.thenByDescending { it.seconds }.thenBy { it.mangaId })

    val localReaderPrefsById = local.mangaReaderPrefs.associateBy { it.mangaId }
    val remoteReaderPrefsById = remote.mangaReaderPrefs.associateBy { it.mangaId }
    val mergedReaderPrefs = (localReaderPrefsById.keys + remoteReaderPrefsById.keys).mapNotNull { mid ->
        val l = localReaderPrefsById[mid]
        val r = remoteReaderPrefsById[mid]
        when {
            l != null && r == null -> l
            l == null && r != null -> r
            l != null && r != null -> if (r.updatedAt > l.updatedAt) r else l
            else -> null
        }
    }
    val localReadingTimesByDay = local.readingTimes.associateBy { it.day }
    val remoteReadingTimesByDay = remote.readingTimes.associateBy { it.day }
    val clearStatsDay = if (clearStatsTs > 0L) {
        java.time.Instant.ofEpochMilli(clearStatsTs).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
    } else {
        null
    }
    val postClearDailySecondsByDay = if (clearStatsDay != null) {
        mergedDailyReadingLogs.groupBy { it.day }.mapValues { (_, rows) -> rows.sumOf { it.seconds } }
    } else {
        emptyMap()
    }
    val mergedReadingTimes = (localReadingTimesByDay.keys + remoteReadingTimesByDay.keys + postClearDailySecondsByDay.keys)
        .mapNotNull { day ->
            val seconds = if (clearStatsDay != null && day <= clearStatsDay) {
                postClearDailySecondsByDay[day] ?: 0L
            } else {
                maxOf(localReadingTimesByDay[day]?.seconds ?: 0L, remoteReadingTimesByDay[day]?.seconds ?: 0L)
            }
            if (seconds > 0L) BackupReadingTimeRecord(day, seconds) else null
        }
        .sortedBy { it.day }
    fun normalizePluginEco(eco: BackupPluginEcosystemRecord): BackupPluginEcosystemRecord =
        BackupPluginEcosystemRecord(
            repositories = eco.repositories.distinct().sorted(),
            installedPlugins = eco.installedPlugins.sortedBy { it.key },
            pluginSettings = eco.pluginSettings.toSortedMap().mapValuesTo(linkedMapOf()) { (_, v) ->
                v.toSortedMap().toMap(linkedMapOf())
            },
        )
    fun mergePluginMeta(l: BackupPluginMetaRecord, r: BackupPluginMetaRecord): BackupPluginMetaRecord {
        val cmp = SemVer.compare(current = l.version, target = r.version)
        val primary = if (cmp > 0) r else l
        val secondary = if (cmp > 0) l else r
        return primary.copy(
            name = primary.name.ifBlank { secondary.name },
            sourceUrl = primary.sourceUrl?.takeIf { it.isNotBlank() } ?: secondary.sourceUrl,
            sha256 = primary.sha256?.takeIf { it.isNotBlank() } ?: secondary.sha256,
        )
    }
    val localEco = local.pluginEcosystem
    val remoteEco = remote.pluginEcosystem
    val mergedPluginEco = when {
        localEco == null && remoteEco == null -> null
        localEco == null -> normalizePluginEco(remoteEco!!)
        remoteEco == null -> normalizePluginEco(localEco)
        else -> {
            val l = localEco
            val r = remoteEco
            val mergedRepos = (l.repositories + r.repositories).distinct().sorted()
            val pluginMap = linkedMapOf<String, BackupPluginMetaRecord>()
            val localPluginMap = l.installedPlugins.associateBy { it.key }
            val remotePluginMap = r.installedPlugins.associateBy { it.key }
            (localPluginMap.keys + remotePluginMap.keys).sorted().forEach { pk ->
                val lp = localPluginMap[pk]
                val rp = remotePluginMap[pk]
                pluginMap[pk] = when {
                    lp != null && rp != null -> mergePluginMeta(lp, rp)
                    lp != null -> lp
                    else -> rp!!
                }
            }
            val mergedSettings = linkedMapOf<String, Map<String, String>>()
            (l.pluginSettings.keys + r.pluginSettings.keys).sorted().forEach { pk ->
                val combined = linkedMapOf<String, String>()
                val rs = r.pluginSettings[pk].orEmpty()
                val ls = l.pluginSettings[pk].orEmpty()
                (rs.keys + ls.keys).sorted().forEach { sk ->
                    val valStr = ls[sk] ?: rs[sk]
                    if (valStr != null) combined[sk] = valStr
                }
                if (combined.isNotEmpty()) mergedSettings[pk] = combined
            }
            BackupPluginEcosystemRecord(mergedRepos, pluginMap.values.toList(), mergedSettings)
        }
    }
    val mergedSelfHosted = (local.selfHostedSources + remote.selfHostedSources).distinctBy { it.id }.sortedBy { it.id }
    val mergedWebDavMounts = (local.webdavMounts + remote.webdavMounts).distinctBy { it.id }.sortedBy { it.id }

    val readerPrefsChangedForLocal = mergedReaderPrefs.any { localReaderPrefsById[it.mangaId] != it }
    val readerPrefsChangedForRemote = mergedReaderPrefs.any { remoteReaderPrefsById[it.mangaId] != it }
    val readingTimesChangedForLocal = mergedReadingTimes.size != local.readingTimes.size ||
        mergedReadingTimes.any { localReadingTimesByDay[it.day]?.seconds != it.seconds }
    val readingTimesChangedForRemote = mergedReadingTimes.size != remote.readingTimes.size ||
        mergedReadingTimes.any { remoteReadingTimesByDay[it.day]?.seconds != it.seconds }
    val pluginEcoChangedForLocal = mergedPluginEco != local.pluginEcosystem?.let(::normalizePluginEco)
    val pluginEcoChangedForRemote = mergedPluginEco != remote.pluginEcosystem?.let(::normalizePluginEco)
    val selfHostedChangedForLocal = mergedSelfHosted != local.selfHostedSources.distinctBy { it.id }.sortedBy { it.id }
    val selfHostedChangedForRemote = mergedSelfHosted != remote.selfHostedSources.distinctBy { it.id }.sortedBy { it.id }
    val webdavMountsChangedForLocal = mergedWebDavMounts != local.webdavMounts.distinctBy { it.id }.sortedBy { it.id }
    val webdavMountsChangedForRemote = mergedWebDavMounts != remote.webdavMounts.distinctBy { it.id }.sortedBy { it.id }

    val needsLocalApply = addedLocalManga > 0 ||
        updatedLocalProgress > 0 ||
        newlyReadForLocal > 0 ||
        updatedLocalMeta ||
        addedLocalCategories > 0 ||
        deletedLocalCategories > 0 ||
        catLinksChangedForLocal ||
        addedLocalBookmarks > 0 ||
        deletedLocalBookmarks > 0 ||
        updatedLocalOverrides > 0 ||
        addedLocalTags > 0 ||
        deletedLocalTags > 0 ||
        tagLinksChangedForLocal ||
        updatedLocalSc > 0 ||
        tombstonesChangedForLocal ||
        prefsChangedForLocal ||
        dailyLogsChangedForLocal ||
        updatedLocalAggregates > 0 ||
        readerPrefsChangedForLocal ||
        readingTimesChangedForLocal ||
        pluginEcoChangedForLocal ||
        selfHostedChangedForLocal ||
        webdavMountsChangedForLocal

    val needsRemotePush = addedRemoteManga > 0 ||
        updatedRemoteProgress > 0 ||
        newlyReadForRemote > 0 ||
        updatedRemoteMeta ||
        addedRemoteCategories > 0 ||
        deletedRemoteCategories > 0 ||
        catLinksChangedForRemote ||
        addedRemoteBookmarks > 0 ||
        deletedRemoteBookmarks > 0 ||
        updatedRemoteOverrides > 0 ||
        addedRemoteTags > 0 ||
        deletedRemoteTags > 0 ||
        tagLinksChangedForRemote ||
        updatedRemoteSc > 0 ||
        tombstonesChangedForRemote ||
        prefsChangedForRemote ||
        dailyLogsChangedForRemote ||
        updatedRemoteAggregates > 0 ||
        readerPrefsChangedForRemote ||
        readingTimesChangedForRemote ||
        pluginEcoChangedForRemote ||
        selfHostedChangedForRemote ||
        webdavMountsChangedForRemote

    val mergedVersion = maxOf(local.version, remote.version)
    val mergedMinCompat = maxOf(
        BackupCompatibility.MIN_COMPATIBLE_FORMAT_VERSION,
        minOf(local.minCompatibleVersion, remote.minCompatibleVersion),
    )
    val mergedCompatBaseline = local.compatBaseline ?: remote.compatBaseline ?: BackupCompatibility.COMPAT_BASELINE
    val mergedSourceAppVersion = local.sourceAppVersion ?: remote.sourceAppVersion ?: AppVersion.VERSION
    val mergedCapabilities = (local.capabilities + remote.capabilities).distinct()
    // CONSTRAINT: 双向合并必须无损透传云端未知顶层扩展块，防止旧版客户端回推时洗掉新版数据。
    val mergedUnknownExtensions = linkedMapOf<String, JsonElement>().apply {
        putAll(remote.unknownExtensions)
        putAll(local.unknownExtensions)
    }
    val mergedPresentSections = local.presentSections + remote.presentSections
    val mergedTombstones = mergedTombMap.values
        .sortedWith(compareBy<BackupSyncTombstoneRecord> { it.entityType }.thenBy { it.entityKey })

    return BackupMergeResult(
        merged = BackupSnapshot(
            format = BackupManager.FORMAT_NAME,
            version = mergedVersion,
            createdAt = nowMs,
            manga = mergedManga.sortedByDescending { it.addedAt },
            chapters = mergedChapters,
            progress = mergedProgress,
            prefs = mergedPrefs,
            categories = mergedCategoryList,
            mangaCategories = mergedCatLinks,
            bookmarks = mergedBookmarks,
            metaOverrides = mergedOverrides,
            tags = mergedTags,
            mangaTags = mergedTagLinks,
            smartCollections = mergedSmartCollections.sortedWith(compareBy<BackupSmartCollectionRecord> { it.sortOrder }.thenByDescending { it.updatedAt }),
            syncTombstones = mergedTombstones,
            dailyReadingLogs = mergedDailyReadingLogs,
            localAggregateBooks = mergedAggregates,
            mangaReaderPrefs = mergedReaderPrefs,
            readingTimes = mergedReadingTimes,
            prefsUpdatedAt = mergedPrefsUpdatedAt,
            pluginEcosystem = mergedPluginEco,
            selfHostedSources = mergedSelfHosted,
            webdavMounts = mergedWebDavMounts,
            minCompatibleVersion = mergedMinCompat,
            compatBaseline = mergedCompatBaseline,
            sourceAppVersion = mergedSourceAppVersion,
            capabilities = mergedCapabilities,
            unknownExtensions = mergedUnknownExtensions,
            presentSections = mergedPresentSections,
        ),
        stats = BackupMergeStats(
            addedLocalMangaCount = addedLocalManga,
            addedRemoteMangaCount = addedRemoteManga,
            updatedLocalProgressCount = updatedLocalProgress,
            updatedRemoteProgressCount = updatedRemoteProgress,
            newlyReadChaptersCount = newlyReadForLocal,
            mergedCategoryCount = mergedCategoryList.size,
            mergedBookmarkCount = mergedBookmarks.size,
        ),
        needsLocalApply = needsLocalApply,
        needsRemotePush = needsRemotePush,
    )
}

private val RESERVED_SNAPSHOT_KEYS = setOf(
    "format",
    "version",
    "minCompatibleVersion",
    "compatBaseline",
    "appVersion",
    "capabilities",
    "createdAt",
    "manga",
    "chapters",
    "progress",
    "prefs",
    "categories",
    "mangaCategories",
    "bookmarks",
    "metaOverrides",
    "tags",
    "mangaTags",
    "smartCollections",
    "syncTombstones",
    "dailyReadingLogs",
    "localAggregateBooks",
    "mangaReaderPrefs",
    "readingTimes",
    "pluginEcosystem",
    "selfHostedSources",
    "webdavMounts",
)

private val KNOWN_SECTION_KEYS = setOf(
    "manga",
    "chapters",
    "progress",
    "prefs",
    "categories",
    "mangaCategories",
    "bookmarks",
    "metaOverrides",
    "tags",
    "mangaTags",
    "smartCollections",
    "syncTombstones",
    "dailyReadingLogs",
    "localAggregateBooks",
    "mangaReaderPrefs",
    "readingTimes",
    "pluginEcosystem",
    "selfHostedSources",
    "webdavMounts",
)

internal fun encodeBackupSnapshotJson(snapshot: BackupSnapshot): ByteArray {
    val root = buildJsonObject {
        put("format", snapshot.format)
        put("version", snapshot.version)
        put("minCompatibleVersion", snapshot.minCompatibleVersion)
        snapshot.compatBaseline?.takeIf { it.isNotBlank() }?.let { put("compatBaseline", it) }
        snapshot.sourceAppVersion?.takeIf { it.isNotBlank() }?.let { put("appVersion", it) }
        if (snapshot.capabilities.isNotEmpty()) {
            putJsonArray("capabilities") {
                for (cap in snapshot.capabilities.distinct()) add(JsonPrimitive(cap))
            }
        }
        put("createdAt", snapshot.createdAt)
        putJsonArray("manga") {
            for (m in snapshot.manga) add(buildJsonObject {
                put("id", m.id)
                put("title", m.title)
                put("source", m.source)
                put("sourceMangaId", m.sourceMangaId)
                put("coverUrl", m.coverUrl?.let(Http::stripSensitiveQueryParams))
                put("coverColorHex", m.coverColorHex)
                put("author", m.author)
                put("addedAt", m.addedAt)
                if (!m.inLibrary) put("inLibrary", false)
                if (m.isFavorite) put("isFavorite", true)
                m.bangumiSubjectId?.let { put("bangumiSubjectId", it) }
            })
        }
        putJsonArray("chapters") {
            for (c in snapshot.chapters) add(buildJsonObject {
                put("id", c.id)
                put("mangaId", c.mangaId)
                put("name", c.name)
                put("chapterIndex", c.chapterIndex)
                put("isRead", c.isRead)
                put("pageCount", c.pageCount)
                if (c.lastOpenedAt > 0L) put("lastOpenedAt", c.lastOpenedAt)
                if (c.readAt > 0L) put("readAt", c.readAt)
            })
        }
        putJsonArray("progress") {
            for (p in snapshot.progress) add(buildJsonObject {
                put("mangaId", p.mangaId)
                put("chapterId", p.chapterId)
                put("page", p.page)
                put("totalPages", p.totalPages)
                put("updatedAt", p.updatedAt)
            })
        }
        putJsonArray("prefs") {
            for ((k, v) in snapshot.prefs) add(buildJsonObject {
                put("key", k)
                put("value", sanitizeBackupPrefValue(k, v))
                snapshot.prefsUpdatedAt[k]?.takeIf { it > 0L }?.let { put("updatedAt", it) }
            })
        }
        if (snapshot.categories.isNotEmpty()) {
            putJsonArray("categories") {
                for (cat in snapshot.categories) add(buildJsonObject {
                    put("id", cat.id)
                    put("name", cat.name)
                    put("sortOrder", cat.sortOrder)
                    put("createdAt", cat.createdAt)
                })
            }
        }
        if (snapshot.mangaCategories.isNotEmpty()) {
            putJsonArray("mangaCategories") {
                for (mc in snapshot.mangaCategories) add(buildJsonObject {
                    put("mangaId", mc.mangaId)
                    put("categoryId", mc.categoryId)
                })
            }
        }
        if (snapshot.bookmarks.isNotEmpty()) {
            putJsonArray("bookmarks") {
                for (bm in snapshot.bookmarks) add(buildJsonObject {
                    put("id", bm.id)
                    put("mangaId", bm.mangaId)
                    put("chapterId", bm.chapterId)
                    put("chapterName", bm.chapterName)
                    put("page", bm.page)
                    put("note", bm.note)
                    put("createdAt", bm.createdAt)
                })
            }
        }
        if (snapshot.metaOverrides.isNotEmpty()) {
            putJsonArray("metaOverrides") {
                for (ov in snapshot.metaOverrides) add(buildJsonObject {
                    put("mangaId", ov.mangaId)
                    ov.customTitle?.let { put("customTitle", it) }
                    ov.customAuthor?.let { put("customAuthor", it) }
                    ov.customDescription?.let { put("customDescription", it) }
                    ov.customYear?.let { put("customYear", it) }
                    put("updatedAt", ov.updatedAt)
                })
            }
        }
        if (snapshot.tags.isNotEmpty()) {
            putJsonArray("tags") {
                for (t in snapshot.tags) add(buildJsonObject {
                    put("id", t.id)
                    put("name", t.name)
                    put("normalizedName", t.normalizedName)
                    put("createdAt", t.createdAt)
                })
            }
        }
        if (snapshot.mangaTags.isNotEmpty()) {
            putJsonArray("mangaTags") {
                for (mt in snapshot.mangaTags) add(buildJsonObject {
                    put("mangaId", mt.mangaId)
                    put("tagId", mt.tagId)
                })
            }
        }
        if (snapshot.smartCollections.isNotEmpty()) {
            putJsonArray("smartCollections") {
                for (sc in snapshot.smartCollections) add(buildJsonObject {
                    put("id", sc.id)
                    put("name", sc.name)
                    put("ruleJson", sc.ruleJson)
                    put("pinToBar", sc.pinToBar)
                    put("sortOrder", sc.sortOrder)
                    put("updatedAt", sc.updatedAt)
                })
            }
        }
        if (snapshot.syncTombstones.isNotEmpty()) {
            putJsonArray("syncTombstones") {
                for (t in snapshot.syncTombstones) add(buildJsonObject {
                    put("entityType", t.entityType)
                    put("entityKey", t.entityKey)
                    put("state", t.state)
                    put("updatedAt", t.updatedAt)
                })
            }
        }
        if (snapshot.dailyReadingLogs.isNotEmpty()) {
            putJsonArray("dailyReadingLogs") {
                for (log in snapshot.dailyReadingLogs) add(buildJsonObject {
                    put("day", log.day)
                    put("mangaId", log.mangaId)
                    put("seconds", log.seconds)
                    put("pagesRead", log.pagesRead)
                    put("chaptersCompleted", log.chaptersCompleted)
                    put("lastReadAt", log.lastReadAt)
                    put("updatedAt", log.updatedAt)
                })
            }
        }
        if (snapshot.localAggregateBooks.isNotEmpty()) {
            putJsonArray("localAggregateBooks") {
                for (agg in snapshot.localAggregateBooks) add(buildJsonObject {
                    put("mangaId", agg.mangaId)
                    put("title", agg.title)
                    put("volumeSourcesJson", agg.volumeSourcesJson)
                    put("updatedAt", agg.updatedAt)
                })
            }
        }
        if (snapshot.mangaReaderPrefs.isNotEmpty()) {
            putJsonArray("mangaReaderPrefs") {
                for (rp in snapshot.mangaReaderPrefs) add(buildJsonObject {
                    put("mangaId", rp.mangaId)
                    put("mode", rp.mode)
                    put("direction", rp.direction)
                    put("zoom", rp.zoom)
                    put("coverOffset", rp.coverOffset)
                    put("updatedAt", rp.updatedAt)
                })
            }
        }
        if (snapshot.readingTimes.isNotEmpty()) {
            putJsonArray("readingTimes") {
                for (rt in snapshot.readingTimes) add(buildJsonObject {
                    put("day", rt.day)
                    put("seconds", rt.seconds)
                })
            }
        }
        snapshot.pluginEcosystem?.let { eco ->
            put(
                "pluginEcosystem",
                buildJsonObject {
                    putJsonArray("repositories") {
                        eco.repositories.forEach { add(JsonPrimitive(Http.stripSensitiveQueryParams(it))) }
                    }
                    putJsonArray("installedPlugins") {
                        eco.installedPlugins.forEach { p ->
                            add(
                                buildJsonObject {
                                    put("key", p.key)
                                    put("name", p.name)
                                    put("version", p.version)
                                    put("enabled", p.enabled)
                                    p.sourceUrl?.let { put("sourceUrl", Http.stripSensitiveQueryParams(it)) }
                                    p.sha256?.let { put("sha256", it) }
                                },
                            )
                        }
                    }
                    if (eco.pluginSettings.isNotEmpty()) {
                        put(
                            "pluginSettings",
                            buildJsonObject {
                                eco.pluginSettings.forEach { (pk, kv) ->
                                    val safeKv = kv.filterKeys { it.startsWith("setting:") }
                                    if (safeKv.isNotEmpty()) {
                                        put(pk, buildJsonObject { safeKv.forEach { (sk, sv) -> put(sk, sv) } })
                                    }
                                }
                            },
                        )
                    }
                },
            )
        }
        if (snapshot.selfHostedSources.isNotEmpty()) {
            putJsonArray("selfHostedSources") {
                snapshot.selfHostedSources.forEach { s ->
                    add(
                        buildJsonObject {
                            put("id", s.id)
                            put("baseUrl", Http.sanitizeUrlForLog(s.baseUrl))
                            if (s.backupBaseUrls.isNotEmpty()) {
                                putJsonArray("backupBaseUrls") { s.backupBaseUrls.forEach { add(JsonPrimitive(Http.sanitizeUrlForLog(it))) } }
                            }
                            if (s.apiBaseUrls.isNotEmpty()) {
                                putJsonArray("apiBaseUrls") { s.apiBaseUrls.forEach { add(JsonPrimitive(Http.sanitizeUrlForLog(it))) } }
                            }
                            if (s.userAgent.isNotBlank()) put("userAgent", s.userAgent)
                            if (s.paths.isNotEmpty()) {
                                put("paths", buildJsonObject { s.paths.forEach { (k, v) -> put(k, v) } })
                            }
                        },
                    )
                }
            }
        }
        if (snapshot.webdavMounts.isNotEmpty()) {
            putJsonArray("webdavMounts") {
                snapshot.webdavMounts.forEach { m ->
                    add(
                        buildJsonObject {
                            put("id", m.id)
                            put("name", m.name)
                            put("baseUrl", Http.sanitizeUrlForLog(m.baseUrl))
                            put("rootPath", m.rootPath)
                            put("mode", m.mode)
                            if (m.manualPaths.isNotEmpty()) {
                                putJsonArray("manualPaths") { m.manualPaths.forEach { add(JsonPrimitive(it)) } }
                            }
                        },
                    )
                }
            }
        }
        // CONSTRAINT: 仅透传非保留的未知顶层扩展块，防止污染核心字段。
        for ((k, v) in snapshot.unknownExtensions) {
            if (k !in RESERVED_SNAPSHOT_KEYS) {
                put(k, v)
            }
        }
    }
    return Json.encodeToString(JsonElement.serializer(), root).toByteArray(Charsets.UTF_8)
}

internal fun parseBackupSnapshotJson(jsonText: String): BackupSnapshot {
    validateJsonNestingDepth(jsonText, maxDepth = MAX_JSON_NESTING_DEPTH)
    val root = try {
        Json.parseToJsonElement(jsonText).jsonObject
    } catch (e: Exception) {
        throw BackupFormatException("备份内容不是合法 JSON：${e.message?.take(80)}")
    }
    if (root.str("format") != BackupManager.FORMAT_NAME) {
        throw BackupFormatException("备份格式不是 ${BackupManager.FORMAT_NAME}")
    }
    val version = root.long("version") ?: 0L
    val rawMinCompat = root.long("minCompatibleVersion")
    val minCompatibleVersion = rawMinCompat ?: if (version > BackupManager.FORMAT_VERSION) {
        version
    } else {
        BackupCompatibility.MIN_COMPATIBLE_FORMAT_VERSION
    }
    if (minCompatibleVersion > BackupManager.FORMAT_VERSION) {
        throw BackupFormatException(
            "备份版本过新且不兼容（v$version，最低需要 v$minCompatibleVersion），请先升级应用"
        )
    }
    val compatBaseline = root.str("compatBaseline")
    val sourceAppVersion = root.str("appVersion")
    val capabilities = root.arr("capabilities").mapNotNull { el ->
        (el as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }.distinct()
    val presentSections = KNOWN_SECTION_KEYS.filterTo(linkedSetOf()) { root.containsKey(it) }
    val unknownExtensions = linkedMapOf<String, JsonElement>()
    var unknownBytes = 0
    for ((k, v) in root) {
        if (k !in RESERVED_SNAPSHOT_KEYS && unknownExtensions.size < MAX_UNKNOWN_EXTENSIONS_KEYS) {
            val encodedSize = v.toString().length
            if (unknownBytes + encodedSize <= MAX_UNKNOWN_EXTENSIONS_BYTES) {
                unknownExtensions[k] = v
                unknownBytes += encodedSize
            }
        }
    }
    val manga = root.arr("manga").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        BackupMangaRecord(
            id = id,
            title = o.str("title") ?: "(无标题)",
            source = (o.str("source") ?: SourceId.fromMangaId(id)?.raw ?: SourceId.UNKNOWN.raw)
                .let { rawSrc -> if (rawSrc.startsWith("plugin:", ignoreCase = true)) rawSrc.lowercase() else rawSrc.uppercase() },
            sourceMangaId = o.str("sourceMangaId") ?: id,
            coverUrl = o.str("coverUrl")?.let(Http::sanitizeUrlForLog),
            coverColorHex = o.str("coverColorHex"),
            author = o.str("author"),
            addedAt = o.long("addedAt") ?: 0L,
            inLibrary = o.bool("inLibrary") ?: true,
            isFavorite = o.bool("isFavorite") == true,
            bangumiSubjectId = o.long("bangumiSubjectId")?.toInt(),
        )
    }
    val chapters = root.arr("chapters").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        BackupChapterRecord(
            id = id,
            mangaId = mangaId,
            name = o.str("name") ?: "(未命名章节)",
            chapterIndex = o.long("chapterIndex") ?: 0L,
            isRead = o.bool("isRead") == true,
            pageCount = o.long("pageCount") ?: 0L,
            lastOpenedAt = o.long("lastOpenedAt") ?: 0L,
            readAt = o.long("readAt") ?: 0L,
        )
    }
    val progress = root.arr("progress").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        val chapterId = o.str("chapterId") ?: return@mapNotNull null
        BackupProgressRecord(
            mangaId = mangaId,
            chapterId = chapterId,
            page = o.long("page") ?: 0L,
            totalPages = o.long("totalPages") ?: 0L,
            updatedAt = o.long("updatedAt") ?: 0L,
        )
    }
    val prefs = linkedMapOf<String, String>()
    for (el in root.arr("prefs")) {
        val o = el as? JsonObject ?: continue
        val k = o.str("key") ?: continue
        prefs[k] = sanitizeBackupPrefValue(k, o.str("value") ?: "")
    }
    val categories = root.arr("categories").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val name = o.str("name") ?: return@mapNotNull null
        BackupCategoryRecord(
            id = id,
            name = name,
            sortOrder = o.long("sortOrder") ?: 0L,
            createdAt = o.long("createdAt") ?: 0L,
        )
    }
    val mangaCategories = root.arr("mangaCategories").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        val categoryId = o.str("categoryId") ?: return@mapNotNull null
        BackupMangaCategoryRecord(mangaId, categoryId)
    }
    val bookmarks = root.arr("bookmarks").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        val chapterId = o.str("chapterId") ?: return@mapNotNull null
        BackupBookmarkRecord(
            id = id,
            mangaId = mangaId,
            chapterId = chapterId,
            chapterName = o.str("chapterName") ?: "",
            page = o.long("page") ?: 0L,
            note = o.str("note") ?: "",
            createdAt = o.long("createdAt") ?: 0L,
        )
    }
    val metaOverrides = root.arr("metaOverrides").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        BackupMangaMetaOverrideRecord(
            mangaId = mangaId,
            customTitle = o.str("customTitle"),
            customAuthor = o.str("customAuthor"),
            customDescription = o.str("customDescription"),
            customYear = o.long("customYear")?.toInt(),
            updatedAt = o.long("updatedAt") ?: 0L,
        )
    }
    val tags = root.arr("tags").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val name = o.str("name") ?: return@mapNotNull null
        val norm = o.str("normalizedName") ?: app.gamanga.desktop.data.normalizeTagKey(name)
        BackupTagRecord(id, name, norm, o.long("createdAt") ?: 0L)
    }
    val mangaTags = root.arr("mangaTags").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        val tagId = o.str("tagId") ?: return@mapNotNull null
        BackupMangaTagRecord(mangaId, tagId)
    }
    val smartCollections = root.arr("smartCollections").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val name = o.str("name") ?: return@mapNotNull null
        val ruleJson = o.str("ruleJson") ?: return@mapNotNull null
        BackupSmartCollectionRecord(
            id = id,
            name = name,
            ruleJson = ruleJson,
            pinToBar = o.bool("pinToBar") ?: true,
            sortOrder = o.long("sortOrder") ?: 0L,
            updatedAt = o.long("updatedAt") ?: 0L,
        )
    }
    val syncTombstones = root.arr("syncTombstones").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val entityType = o.str("entityType") ?: return@mapNotNull null
        val entityKey = o.str("entityKey") ?: return@mapNotNull null
        val state = o.long("state")?.toInt() ?: 0
        val updatedAt = o.long("updatedAt") ?: 0L
        BackupSyncTombstoneRecord(
            entityType = entityType,
            entityKey = entityKey,
            state = state,
            updatedAt = updatedAt,
        )
    }
    val dailyReadingLogs = root.arr("dailyReadingLogs").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val day = o.str("day") ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        BackupDailyReadingLogRecord(
            day = day,
            mangaId = mangaId,
            seconds = (o.long("seconds") ?: 0L).coerceAtLeast(0L),
            pagesRead = (o.long("pagesRead") ?: 0L).coerceAtLeast(0L),
            chaptersCompleted = (o.long("chaptersCompleted") ?: 0L).coerceAtLeast(0L),
            lastReadAt = (o.long("lastReadAt") ?: 0L).coerceAtLeast(0L),
            updatedAt = (o.long("updatedAt") ?: 0L).coerceAtLeast(0L),
        )
    }
    val localAggregateBooks = root.arr("localAggregateBooks").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        val title = o.str("title") ?: return@mapNotNull null
        val volumeSourcesJson = o.str("volumeSourcesJson") ?: return@mapNotNull null
        BackupLocalAggregateBookRecord(
            mangaId = mangaId,
            title = title,
            volumeSourcesJson = volumeSourcesJson,
            updatedAt = o.long("updatedAt") ?: 0L,
        )
    }
    val mangaReaderPrefs = root.arr("mangaReaderPrefs").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val mangaId = o.str("mangaId") ?: return@mapNotNull null
        val mode = o.str("mode") ?: return@mapNotNull null
        val direction = o.str("direction") ?: return@mapNotNull null
        val zoom = (o["zoom"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 1.0
        BackupMangaReaderPrefRecord(
            mangaId = mangaId,
            mode = mode,
            direction = direction,
            zoom = zoom,
            coverOffset = o.long("coverOffset") ?: 0L,
            updatedAt = o.long("updatedAt") ?: 0L,
        )
    }
    val readingTimes = root.arr("readingTimes").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val day = o.str("day") ?: return@mapNotNull null
        BackupReadingTimeRecord(day = day, seconds = (o.long("seconds") ?: 0L).coerceAtLeast(0L))
    }
    val prefsUpdatedAt = linkedMapOf<String, Long>()
    root.arr("prefs").forEach { el ->
        val o = el as? JsonObject ?: return@forEach
        val k = o.str("key") ?: return@forEach
        val ts = o.long("updatedAt") ?: 0L
        if (ts > 0L) prefsUpdatedAt[k] = ts
    }
    val pluginEcosystem = (root["pluginEcosystem"] as? JsonObject)?.let { eco ->
        val repos = eco.arr("repositories").mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }.distinct()
        val plugins = eco.arr("installedPlugins").mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val key = o.str("key") ?: return@mapNotNull null
            val name = o.str("name") ?: key
            val ver = o.str("version") ?: "0.0.0"
            BackupPluginMetaRecord(
                key = key,
                name = name,
                version = ver,
                enabled = o.bool("enabled") ?: true,
                sourceUrl = o.str("sourceUrl")?.let(Http::stripSensitiveQueryParams),
                sha256 = o.str("sha256"),
            )
        }
        val settings = linkedMapOf<String, Map<String, String>>()
        (eco["pluginSettings"] as? JsonObject)?.forEach { (pk, pel) ->
            val pObj = pel as? JsonObject ?: return@forEach
            val safe = linkedMapOf<String, String>()
            pObj.forEach { (sk, sv) ->
                if (sk.startsWith("setting:")) {
                    val str = (sv as? JsonPrimitive)?.contentOrNull
                    if (str != null && !NESTED_DPAPI_REGEX.containsMatchIn(str)) safe[sk] = str
                }
            }
            if (safe.isNotEmpty()) settings[pk] = safe
        }
        BackupPluginEcosystemRecord(repos, plugins, settings)
    }
    val selfHostedSources = root.arr("selfHostedSources").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val baseUrl = o.str("baseUrl") ?: return@mapNotNull null
        BackupSelfHostedSourceRecord(
            id = id,
            baseUrl = Http.sanitizeUrlForLog(baseUrl),
            backupBaseUrls = o.arr("backupBaseUrls").mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Http::sanitizeUrlForLog) },
            apiBaseUrls = o.arr("apiBaseUrls").mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Http::sanitizeUrlForLog) },
            userAgent = o.str("userAgent").orEmpty(),
            paths = (o["paths"] as? JsonObject)?.mapNotNull { (pk, pv) ->
                (pv as? JsonPrimitive)?.contentOrNull?.let { pk to it }
            }?.toMap().orEmpty(),
        )
    }
    val webdavMounts = root.arr("webdavMounts").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val name = o.str("name") ?: id
        val baseUrl = o.str("baseUrl") ?: return@mapNotNull null
        BackupWebDavMountRecord(
            id = id,
            name = name,
            baseUrl = Http.sanitizeUrlForLog(baseUrl),
            rootPath = o.str("rootPath") ?: "/",
            mode = o.str("mode") ?: "PARTIAL",
            manualPaths = o.arr("manualPaths").mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
        )
    }
    return BackupSnapshot(
        format = BackupManager.FORMAT_NAME,
        version = version,
        createdAt = root.long("createdAt") ?: 0L,
        manga = manga,
        chapters = chapters,
        progress = progress,
        prefs = prefs,
        categories = categories,
        mangaCategories = mangaCategories,
        bookmarks = bookmarks,
        metaOverrides = metaOverrides,
        tags = tags,
        mangaTags = mangaTags,
        smartCollections = smartCollections,
        syncTombstones = syncTombstones,
        dailyReadingLogs = dailyReadingLogs,
        localAggregateBooks = localAggregateBooks,
        mangaReaderPrefs = mangaReaderPrefs,
        readingTimes = readingTimes,
        prefsUpdatedAt = prefsUpdatedAt,
        pluginEcosystem = pluginEcosystem,
        selfHostedSources = selfHostedSources,
        webdavMounts = webdavMounts,
        minCompatibleVersion = minCompatibleVersion,
        compatBaseline = compatBaseline,
        sourceAppVersion = sourceAppVersion,
        capabilities = capabilities,
        unknownExtensions = unknownExtensions,
        presentSections = presentSections,
    )
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

private fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

private fun JsonObject.arr(key: String): List<JsonElement> =
    (this[key] as? JsonArray) ?: emptyList()
