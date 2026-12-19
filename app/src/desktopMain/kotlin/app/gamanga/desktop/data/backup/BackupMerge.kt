package app.gamanga.desktop.data.backup

import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.decodeUpdateFeedJson
import app.gamanga.desktop.data.encodeUpdateFeedJson
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.KomiicQuotaTracker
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
    val minCompatibleVersion: Long = BackupCompatibility.MIN_COMPATIBLE_FORMAT_VERSION,
    val compatBaseline: String? = BackupCompatibility.COMPAT_BASELINE,
    val sourceAppVersion: String? = AppVersion.VERSION,
    val capabilities: List<String> = BackupCompatibility.CORE_CAPABILITIES,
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
    KomiicQuotaTracker.PREF_STATE,
    "webdav.url",
    "webdav.user",
    "webdav.pass",
    "webdav.dir",
    "plugin.aiTranslate.credential",
    "custom.covers",
    "plugins.rootDir",
    "copy.guard.state",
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

internal fun isDeviceLocalPrefKey(key: String): Boolean {
    if (key in DEVICE_LOCAL_PREF_KEYS) return true
    val lower = key.lowercase()
    if (lower.startsWith("proxy.")) return true
    if (lower.startsWith("cookies.")) return true
    if (lower.startsWith("webdav.")) return true
    if (lower.startsWith("source.config.")) return true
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

internal fun isSensitiveOrDeviceLocalPref(key: String, value: String): Boolean {
    if (isDeviceLocalPrefKey(key)) return true
    val trimmed = value.trim()
    if (trimmed.startsWith("dpapi:v1:", ignoreCase = true)) return true
    if (SENSITIVE_VALUE_PREFIXES.any { trimmed.startsWith(it, ignoreCase = false) }) return true
    return false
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
    for (t in mergedTombMap.values) {
        when (t.entityType) {
            LibraryRepository.SYNC_ENTITY_FAVORITE -> favoriteTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_TAG -> tagTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_MANGA_TAG -> mangaTagTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_SMART_COLLECTION -> scTombs[t.entityKey] = t
            LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE -> aggregateTombs[t.entityKey] = t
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

    val mergedManga = ArrayList<BackupMangaRecord>(allMangaIds.size)
    var addedLocalManga = 0
    var addedRemoteManga = 0
    var updatedLocalMeta = false
    var updatedRemoteMeta = false

    for (id in allMangaIds) {
        val l = localMangaMap[id]
        val r = remoteMangaMap[id]
        if (id in deletedAggregateMangaIds) {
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
        if (ownerMangaId != null && ownerMangaId in deletedAggregateMangaIds) continue
        when {
            l != null && r == null -> {
                mergedChapters += l
                if (l.isRead) newlyReadForRemote++
            }
            l == null && r != null -> {
                mergedChapters += r
                if (r.isRead) newlyReadForLocal++
            }
            l != null && r != null -> {
                if (!l.isRead && r.isRead) newlyReadForLocal++
                if (l.isRead && !r.isRead) newlyReadForRemote++
                val mergedPageCount = maxOf(l.pageCount, r.pageCount)
                val mergedLastOpenedAt = maxOf(l.lastOpenedAt, r.lastOpenedAt)
                if (mergedLastOpenedAt > l.lastOpenedAt || mergedPageCount > l.pageCount) {
                    updatedLocalMeta = true
                }
                if (mergedLastOpenedAt > r.lastOpenedAt || mergedPageCount > r.pageCount) {
                    updatedRemoteMeta = true
                }
                mergedChapters += BackupChapterRecord(
                    id = l.id,
                    mangaId = l.mangaId,
                    name = l.name.ifBlank { r.name },
                    chapterIndex = minOf(l.chapterIndex, r.chapterIndex).takeIf { it >= 0 } ?: l.chapterIndex,
                    isRead = l.isRead || r.isRead,
                    pageCount = mergedPageCount,
                    lastOpenedAt = mergedLastOpenedAt,
                )
            }
        }
    }

    // 3. 阅读进度按 updatedAt 较新者胜
    val localProgressMap = local.progress.associateBy { it.mangaId }
    val remoteProgressMap = remote.progress.associateBy { it.mangaId }
    val allProgressMangaIds = (localProgressMap.keys + remoteProgressMap.keys)

    val mergedProgress = ArrayList<BackupProgressRecord>(allProgressMangaIds.size)
    var updatedLocalProgress = 0
    var updatedRemoteProgress = 0

    for (mid in allProgressMangaIds) {
        if (mid in deletedAggregateMangaIds) continue
        val l = localProgressMap[mid]
        val r = remoteProgressMap[mid]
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
                val pickRemote = r.updatedAt > l.updatedAt ||
                    (r.updatedAt == l.updatedAt && r.chapterId == l.chapterId && r.page > l.page)
                if (pickRemote) {
                    mergedProgress += r
                    updatedLocalProgress++
                } else {
                    mergedProgress += l
                    if (l.updatedAt > r.updatedAt ||
                        (l.updatedAt == r.updatedAt && (l.chapterId != r.chapterId || l.page > r.page))
                    ) {
                        updatedRemoteProgress++
                    }
                }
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

    val mergedCategoryList = canonicalByName.values
        .sortedWith(compareBy<BackupCategoryRecord> { it.sortOrder }.thenBy { it.createdAt })

    val localCatLinks = local.mangaCategories
        .filterNot { it.mangaId in deletedAggregateMangaIds }
        .map { BackupMangaCategoryRecord(it.mangaId, localCatIdRemap[it.categoryId] ?: it.categoryId) }
        .toSet()
    val remoteCatLinks = remote.mangaCategories
        .filterNot { it.mangaId in deletedAggregateMangaIds }
        .map { BackupMangaCategoryRecord(it.mangaId, remoteCatIdRemap[it.categoryId] ?: it.categoryId) }
        .toSet()
    val mergedCatLinks = (localCatLinks + remoteCatLinks).toList()

    // 5. 书签按 (mangaId, chapterId, page) O(N) 哈希去重保留较新时间戳
    data class BookmarkKey(val mangaId: String, val chapterId: String, val page: Long)
    val bookmarkMap = linkedMapOf<BookmarkKey, BackupBookmarkRecord>()
    val localBookmarkKeys = HashSet<BookmarkKey>(local.bookmarks.size)
    for (bm in local.bookmarks) {
        if (bm.mangaId in deletedAggregateMangaIds) continue
        val k = BookmarkKey(bm.mangaId, bm.chapterId, bm.page)
        localBookmarkKeys += k
        bookmarkMap[k] = bm
    }
    var addedLocalBookmarks = 0
    var addedRemoteBookmarks = 0
    val remoteBookmarkKeys = HashSet<BookmarkKey>(remote.bookmarks.size)
    for (bm in remote.bookmarks) {
        if (bm.mangaId in deletedAggregateMangaIds) continue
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
    val mergedBookmarks = bookmarkMap.values.sortedByDescending { it.createdAt }

    // 5.5 用户自定义元数据覆写按 updatedAt 较新者胜
    val localOverrideMap = local.metaOverrides.associateBy { it.mangaId }
    val remoteOverrideMap = remote.metaOverrides.associateBy { it.mangaId }
    val allOverrideIds = (localOverrideMap.keys + remoteOverrideMap.keys)
    val mergedOverrides = ArrayList<BackupMangaMetaOverrideRecord>(allOverrideIds.size)
    var updatedLocalOverrides = 0
    var updatedRemoteOverrides = 0
    for (mid in allOverrideIds) {
        if (mid in deletedAggregateMangaIds) continue
        val l = localOverrideMap[mid]
        val r = remoteOverrideMap[mid]
        when {
            l != null && r == null -> {
                mergedOverrides += l
                updatedRemoteOverrides++
            }
            l == null && r != null -> {
                mergedOverrides += r
                updatedLocalOverrides++
            }
            l != null && r != null -> {
                if (r.updatedAt > l.updatedAt) {
                    mergedOverrides += r
                    updatedLocalOverrides++
                } else {
                    mergedOverrides += l
                    if (l.updatedAt > r.updatedAt) {
                        updatedRemoteOverrides++
                    }
                }
            }
        }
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

    // 6. 跨设备安全偏好合并（本地已有优先于空白，云端补充本地缺失的安全项；标签排序经分端 ID 重映射）
    val mergedPrefs = linkedMapOf<String, String>()
    remote.prefs.forEach { (k, v) ->
        if (!isSensitiveOrDeviceLocalPref(k, v)) mergedPrefs[k] = v
    }
    local.prefs.forEach { (k, v) ->
        if (!isSensitiveOrDeviceLocalPref(k, v)) mergedPrefs[k] = v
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

    // 7. 每日作品级阅读日志合并（按 (day, mangaId) 逐字段取 MAX，幂等不翻倍）
    val localDailyByKey = local.dailyReadingLogs.associateBy { it.day to it.mangaId }
    val remoteDailyByKey = remote.dailyReadingLogs.associateBy { it.day to it.mangaId }
    val allDailyKeys = linkedSetOf<Pair<String, String>>().apply {
        addAll(localDailyByKey.keys)
        addAll(remoteDailyByKey.keys)
    }
    var dailyLogsChangedForLocal = false
    var dailyLogsChangedForRemote = false
    val mergedDailyReadingLogs = allDailyKeys.map { key ->
        val l = localDailyByKey[key]
        val r = remoteDailyByKey[key]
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

    val needsLocalApply = addedLocalManga > 0 ||
        updatedLocalProgress > 0 ||
        newlyReadForLocal > 0 ||
        updatedLocalMeta ||
        addedLocalCategories > 0 ||
        (remoteCatLinks - localCatLinks).isNotEmpty() ||
        addedLocalBookmarks > 0 ||
        updatedLocalOverrides > 0 ||
        addedLocalTags > 0 ||
        deletedLocalTags > 0 ||
        tagLinksChangedForLocal ||
        updatedLocalSc > 0 ||
        tombstonesChangedForLocal ||
        prefsChangedForLocal ||
        dailyLogsChangedForLocal ||
        updatedLocalAggregates > 0

    val needsRemotePush = addedRemoteManga > 0 ||
        updatedRemoteProgress > 0 ||
        newlyReadForRemote > 0 ||
        updatedRemoteMeta ||
        addedRemoteCategories > 0 ||
        (localCatLinks - remoteCatLinks).isNotEmpty() ||
        addedRemoteBookmarks > 0 ||
        updatedRemoteOverrides > 0 ||
        addedRemoteTags > 0 ||
        deletedRemoteTags > 0 ||
        tagLinksChangedForRemote ||
        updatedRemoteSc > 0 ||
        tombstonesChangedForRemote ||
        prefsChangedForRemote ||
        dailyLogsChangedForRemote ||
        updatedRemoteAggregates > 0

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
    for ((k, v) in root) {
        if (k !in RESERVED_SNAPSHOT_KEYS) {
            unknownExtensions[k] = v
        }
    }
    val manga = root.arr("manga").mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        BackupMangaRecord(
            id = id,
            title = o.str("title") ?: "(无标题)",
            source = o.str("source") ?: "KOMIIC",
            sourceMangaId = o.str("sourceMangaId") ?: id,
            coverUrl = o.str("coverUrl")?.let(Http::stripSensitiveQueryParams),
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
