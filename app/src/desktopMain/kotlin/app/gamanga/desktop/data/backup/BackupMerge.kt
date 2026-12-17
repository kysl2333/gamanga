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

/**
 * 双向合并两份书库快照（纯函数，不碰数据库与网络）：
 * - 书架漫画：按 `id` 求并集，缺失封面/作者字段自动互补；
 * - 章节状态：已读取并集（任意一端已读则保持已读），`lastOpenedAt` 与 `pageCount` 取较大值；
 * - 阅读进度：每本漫画按 `updatedAt` 较新者胜（同毫秒时取页码更大者）；
 * - 分类与映射：按分类名去重合并并自动重映射 `mangaCategory` 外键；
 * - 书签：按 `(mangaId, chapterId, page)` 去重合并，保留较新时间戳；
 * - 偏好设置：仅同步跨设备偏好，屏蔽本机路径、窗口、代理与登录态。
 */
internal fun mergeBackupSnapshots(
    local: BackupSnapshot,
    remote: BackupSnapshot,
    nowMs: Long = System.currentTimeMillis(),
): BackupMergeResult {
    // 1. 书架按 id 求并集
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
        when {
            l != null && r == null -> {
                mergedManga += l
                addedRemoteManga++
            }
            l == null && r != null -> {
                mergedManga += r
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
                val mergedIsFavorite = l.isFavorite || r.isFavorite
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

    // 4. 分类按 name 去重合并，并将远端分类映射重绑到规范 categoryId
    val canonicalByName = linkedMapOf<String, BackupCategoryRecord>()
    val idRemap = hashMapOf<String, String>()
    for (cat in local.categories) {
        val key = cat.name.trim()
        val existing = canonicalByName[key]
        if (existing == null) {
            canonicalByName[key] = cat
            idRemap[cat.id] = cat.id
        } else {
            idRemap[cat.id] = existing.id
        }
    }
    var addedLocalCategories = 0
    var addedRemoteCategories = 0
    for (cat in remote.categories) {
        val key = cat.name.trim()
        val existing = canonicalByName[key]
        if (existing == null) {
            canonicalByName[key] = cat
            idRemap[cat.id] = cat.id
            addedLocalCategories++
        } else {
            idRemap[cat.id] = existing.id
            if (cat.id != existing.id) {
                addedRemoteCategories++
            }
        }
    }
    for (cat in local.categories) {
        if (remote.categories.none { it.name.trim() == cat.name.trim() }) {
            addedRemoteCategories++
        }
    }

    val mergedCategoryList = canonicalByName.values
        .sortedWith(compareBy<BackupCategoryRecord> { it.sortOrder }.thenBy { it.createdAt })

    val localCatLinks = local.mangaCategories
        .map { BackupMangaCategoryRecord(it.mangaId, idRemap[it.categoryId] ?: it.categoryId) }
        .toSet()
    val remoteCatLinks = remote.mangaCategories
        .map { BackupMangaCategoryRecord(it.mangaId, idRemap[it.categoryId] ?: it.categoryId) }
        .toSet()
    val mergedCatLinks = (localCatLinks + remoteCatLinks).toList()

    // 5. 书签按 (mangaId, chapterId, page) 去重保留较新时间戳
    data class BookmarkKey(val mangaId: String, val chapterId: String, val page: Long)
    val bookmarkMap = linkedMapOf<BookmarkKey, BackupBookmarkRecord>()
    for (bm in local.bookmarks) {
        bookmarkMap[BookmarkKey(bm.mangaId, bm.chapterId, bm.page)] = bm
    }
    var addedLocalBookmarks = 0
    var addedRemoteBookmarks = 0
    for (bm in remote.bookmarks) {
        val k = BookmarkKey(bm.mangaId, bm.chapterId, bm.page)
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
    for (bm in local.bookmarks) {
        val k = BookmarkKey(bm.mangaId, bm.chapterId, bm.page)
        if (remote.bookmarks.none { BookmarkKey(it.mangaId, it.chapterId, it.page) == k }) {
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

    // 5.6 统一纯粹标签按 normalizedName 去重合并，并重映射 mangaTag
    val canonicalTagByNorm = linkedMapOf<String, BackupTagRecord>()
    val tagIdRemap = hashMapOf<String, String>()
    for (tag in local.tags) {
        val norm = tag.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(tag.name) }
        val existing = canonicalTagByNorm[norm]
        if (existing == null) {
            canonicalTagByNorm[norm] = tag.copy(normalizedName = norm)
            tagIdRemap[tag.id] = tag.id
        } else {
            tagIdRemap[tag.id] = existing.id
        }
    }
    var addedLocalTags = 0
    var addedRemoteTags = 0
    for (tag in remote.tags) {
        val norm = tag.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(tag.name) }
        val existing = canonicalTagByNorm[norm]
        if (existing == null) {
            canonicalTagByNorm[norm] = tag.copy(normalizedName = norm)
            tagIdRemap[tag.id] = tag.id
            addedLocalTags++
        } else {
            tagIdRemap[tag.id] = existing.id
            if (tag.id != existing.id) addedRemoteTags++
        }
    }
    for (tag in local.tags) {
        val norm = tag.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(tag.name) }
        if (remote.tags.none { it.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(it.name) } == norm }) {
            addedRemoteTags++
        }
    }
    val mergedTags = canonicalTagByNorm.values.sortedWith(compareBy<BackupTagRecord> { it.createdAt }.thenBy { it.name })
    val localTagLinks = local.mangaTags.map { BackupMangaTagRecord(it.mangaId, tagIdRemap[it.tagId] ?: it.tagId) }.toSet()
    val remoteTagLinks = remote.mangaTags.map { BackupMangaTagRecord(it.mangaId, tagIdRemap[it.tagId] ?: it.tagId) }.toSet()
    val mergedTagLinks = (localTagLinks + remoteTagLinks).toList()

    // 5.7 智能合集按 id 做 LWW（updatedAt 较新者胜），重映射规则中的分类/标签 ID 并按规范名称去重防止 UNIQUE 冲突
    fun remapSc(sc: BackupSmartCollectionRecord): BackupSmartCollectionRecord {
        val remappedRule = app.gamanga.desktop.data.SmartCollectionRule.remapRuleJson(
            raw = sc.ruleJson,
            categoryIdRemap = idRemap,
            tagIdRemap = tagIdRemap,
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
        val l = localScMap[scId]?.let(::remapSc)
        val r = remoteScMap[scId]?.let(::remapSc)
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

    // 6. 跨设备安全偏好合并（本地已有优先于空白，云端补充本地缺失的安全项）
    val mergedPrefs = linkedMapOf<String, String>()
    remote.prefs.forEach { (k, v) ->
        if (!isSensitiveOrDeviceLocalPref(k, v)) mergedPrefs[k] = v
    }
    local.prefs.forEach { (k, v) ->
        if (!isSensitiveOrDeviceLocalPref(k, v)) mergedPrefs[k] = v
    }

    val needsLocalApply = addedLocalManga > 0 ||
        updatedLocalProgress > 0 ||
        newlyReadForLocal > 0 ||
        updatedLocalMeta ||
        addedLocalCategories > 0 ||
        (remoteCatLinks - localCatLinks).isNotEmpty() ||
        addedLocalBookmarks > 0 ||
        updatedLocalOverrides > 0 ||
        addedLocalTags > 0 ||
        (remoteTagLinks - localTagLinks).isNotEmpty() ||
        updatedLocalSc > 0 ||
        remote.prefs.any { (k, v) -> !isSensitiveOrDeviceLocalPref(k, v) && !local.prefs.containsKey(k) }

    val needsRemotePush = addedRemoteManga > 0 ||
        updatedRemoteProgress > 0 ||
        newlyReadForRemote > 0 ||
        updatedRemoteMeta ||
        addedRemoteCategories > 0 ||
        (localCatLinks - remoteCatLinks).isNotEmpty() ||
        addedRemoteBookmarks > 0 ||
        updatedRemoteOverrides > 0 ||
        addedRemoteTags > 0 ||
        (localTagLinks - remoteTagLinks).isNotEmpty() ||
        updatedRemoteSc > 0 ||
        local.prefs.any { (k, v) -> !isSensitiveOrDeviceLocalPref(k, v) && remote.prefs[k] != v }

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
