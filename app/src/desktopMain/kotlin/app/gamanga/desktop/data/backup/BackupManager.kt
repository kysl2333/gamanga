package app.gamanga.desktop.data.backup

import java.time.format.DateTimeFormatter
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.Instant
import java.io.File
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.core.suspendRunCatchingAllowTimeout
import app.gamanga.desktop.data.CustomCoverStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SearchAll
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavDownloadResult
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.WebDavPutResult
import app.gamanga.desktop.data.WebDavPutStatus
import app.gamanga.desktop.data.backupFilename
import app.gamanga.desktop.data.joinRelativePath
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 备份 / 恢复 / mihon 备份导入。
 *
 * 三种能力一张口：
 * 1. [exportBackup] / [restoreBackup]——我们自己的格式：一个 ZIP 里放一份 JSON
 *    （书架 + 章节已读 + 阅读进度 + appPrefs）。JSON 用 kotlinx 的 JsonElement 树
 *    API 手工构建（项目没配 serialization 编译器插件，不写 @Serializable）。
 * 2. [backupToWebDav]——导出并推到 WebDAV，只保留最近 [DEFAULT_KEEP] 份。
 * 3. [importMihonBackup]——解析 mihon 的 `.tachibk`（gzip+protobuf），把书收进
 *    书架并按「话数匹配」回填观看历史（已读/读到第几页）。
 *
 * 恢复是**合并语义**：备份里有的覆盖/按 updatedAt 较新者胜，本地多出来的不动
 * （不删库）。理由：备份可能是旧的，用户恢复后不想丢恢复点之后产生的新数据。
 */
class BackupManager(
    private val db: GamangaDatabase,
    private val repository: LibraryRepository,
    /** 源适配器解析器（测试注入 fake；线上走 [Sources]）。 */
    private val adapterResolver: (SourceType) -> SourceAdapter? = Sources::of
) {

    private val queries get() = db.mangaQueries

    @Volatile
    private var lastSyncedGeneration: Long = 0L

    fun hasPendingChangesForAutoSync(): Boolean =
        repository.currentSyncGeneration() != lastSyncedGeneration

    fun createConfiguredWebDavClient(
        requestTimeoutMs: Long = WebDavClient.DEFAULT_REQUEST_TIMEOUT_MS,
    ): WebDavClient? {
        val url = repository.getPref(WebDavClient.PREF_URL)?.trim().orEmpty()
        val user = repository.getPref(WebDavClient.PREF_USER)?.trim().orEmpty()
        val pass = app.gamanga.desktop.data.SourceConfig.unprotectSecret(
            repository.getPref(WebDavClient.PREF_PASS).orEmpty(),
        )
        val dir = WebDavClient.resolveConfiguredDir(repository.getPref(WebDavClient.PREF_DIR))
        if (url.isBlank() || user.isBlank() || pass.isBlank()) return null
        return WebDavClient(
            baseUrl = url,
            user = user,
            pass = pass,
            dir = dir,
            requestTimeoutMs = requestTimeoutMs,
        )
    }

    // ---- 我们自己的备份格式 ----

    internal fun captureLocalSnapshot(): BackupSnapshot = db.transactionWithResult {
        // CONSTRAINT: 在同一只读事务内计算统一成员闭包，避免书架外收藏/标签/覆写/书签产生悬空引用或漏导出。
        val allMangaRows = queries.selectAllMangaRows().executeAsList()
        val categoryRows = queries.selectAllCategories().executeAsList()
        val tagRows = queries.selectAllTags().executeAsList()
        val validCategoryIds = categoryRows.mapTo(HashSet(categoryRows.size)) { it.id }
        val validTagIds = tagRows.mapTo(HashSet(tagRows.size)) { it.id }

        val allMangaCategoryRows = queries.selectAllMangaCategories().executeAsList()
        val allBookmarkRows = queries.selectAllBookmarks().executeAsList()
        val allMetaOverrideRows = queries.selectAllMangaMetaOverrides().executeAsList()
        val allAggregateRows = queries.selectAllLocalAggregateBooks().executeAsList()
        val allMangaTagRows = queries.selectAllMangaTags().executeAsList()
        val allProgressRows = queries.selectAllProgress().executeAsList()

        val catMangaIds = allMangaCategoryRows.asSequence()
            .filter { it.categoryId in validCategoryIds }
            .map { it.mangaId }
            .toHashSet()
        val tagMangaIds = allMangaTagRows.asSequence()
            .filter { it.tagId in validTagIds }
            .map { it.mangaId }
            .toHashSet()
        val overrideMangaIds = allMetaOverrideRows.mapTo(HashSet(allMetaOverrideRows.size)) { it.mangaId }
        val aggregateMangaIds = HashSet<String>(allAggregateRows.size * 3)
        allAggregateRows.forEach { row ->
            aggregateMangaIds += row.mangaId
            app.gamanga.desktop.data.LocalAggregateStore.decodeVolumesJson(row.volumeSourcesJson)
                .forEach { ref -> aggregateMangaIds += ref.originalMangaId }
        }
        val bookmarkMangaIds = allBookmarkRows.mapTo(HashSet(allBookmarkRows.size)) { it.mangaId }

        val mangaRows = allMangaRows.filter { m ->
            m.inLibrary != 0L ||
                m.isFavorite != 0L ||
                m.id in tagMangaIds ||
                m.id in catMangaIds ||
                m.id in overrideMangaIds ||
                m.id in aggregateMangaIds ||
                m.id in bookmarkMangaIds
        }
        val memberIds = mangaRows.mapTo(HashSet(mangaRows.size)) { it.id }

        val progressRows = allProgressRows.filter { it.mangaId in memberIds }
        val chapterRows = queries.selectChaptersForBackup().executeAsList().filter { it.mangaId in memberIds }
        val prefRows = queries.selectAllPrefs().executeAsList()
            .filterNot { isSensitiveOrDeviceLocalPref(it.key, it.value_) }
        val mangaCategoryRows = allMangaCategoryRows.filter {
            it.mangaId in memberIds && it.categoryId in validCategoryIds
        }
        val bookmarkRows = allBookmarkRows.filter { it.mangaId in memberIds }
        val metaOverrideRows = allMetaOverrideRows.filter { it.mangaId in memberIds }
        val mangaTagRows = allMangaTagRows.filter {
            it.mangaId in memberIds && it.tagId in validTagIds
        }
        val smartCollectionRows = queries.selectAllSmartCollections().executeAsList()
        val now = System.currentTimeMillis()
        val tombstoneCutoff = if (now > SYNC_TOMBSTONE_TTL_MS) now - SYNC_TOMBSTONE_TTL_MS else 0L
        val tombstoneRows = queries.selectAllSyncTombstones().executeAsList()
            .filter { tombstoneCutoff <= 0L || it.updatedAt <= 0L || it.updatedAt >= tombstoneCutoff }
        val dailyReadingLogRows = queries.selectAllDailyReadingLogs().executeAsList()

        BackupSnapshot(
            format = FORMAT_NAME,
            version = FORMAT_VERSION,
            createdAt = now,
            manga = mangaRows.map { m ->
                BackupMangaRecord(
                    id = m.id,
                    title = m.title,
                    source = m.source,
                    sourceMangaId = m.sourceMangaId,
                    coverUrl = m.coverUrl?.let(Http::stripSensitiveQueryParams),
                    coverColorHex = m.coverColorHex,
                    author = m.author,
                    addedAt = m.addedAt,
                    inLibrary = m.inLibrary != 0L,
                    isFavorite = m.isFavorite != 0L,
                    bangumiSubjectId = m.bangumiSubjectId?.toInt(),
                )
            },
            chapters = chapterRows.map { c ->
                BackupChapterRecord(
                    id = c.id,
                    mangaId = c.mangaId,
                    name = c.name,
                    chapterIndex = c.chapterIndex,
                    isRead = c.isRead != 0L,
                    pageCount = c.pageCount,
                    lastOpenedAt = c.lastOpenedAt,
                )
            },
            progress = progressRows.map { p ->
                BackupProgressRecord(
                    mangaId = p.mangaId,
                    chapterId = p.chapterId,
                    page = p.page,
                    totalPages = p.totalPages,
                    updatedAt = p.updatedAt,
                )
            },
            prefs = prefRows.associate { it.key to sanitizeBackupPrefValue(it.key, it.value_) },
            categories = categoryRows.map { cat ->
                BackupCategoryRecord(cat.id, cat.name, cat.sortOrder, cat.createdAt)
            },
            mangaCategories = mangaCategoryRows.map { mc ->
                BackupMangaCategoryRecord(mc.mangaId, mc.categoryId)
            },
            bookmarks = bookmarkRows.map { bm ->
                BackupBookmarkRecord(bm.id, bm.mangaId, bm.chapterId, bm.chapterName, bm.page, bm.note, bm.createdAt)
            },
            metaOverrides = metaOverrideRows.map { ov ->
                BackupMangaMetaOverrideRecord(
                    mangaId = ov.mangaId,
                    customTitle = ov.customTitle,
                    customAuthor = ov.customAuthor,
                    customDescription = ov.customDescription,
                    customYear = ov.customYear?.toInt(),
                    updatedAt = ov.updatedAt,
                )
            },
            localAggregateBooks = allAggregateRows
                .filter { it.mangaId in memberIds }
                .map { agg ->
                    BackupLocalAggregateBookRecord(
                        mangaId = agg.mangaId,
                        title = agg.title,
                        volumeSourcesJson = agg.volumeSourcesJson,
                        updatedAt = agg.updatedAt,
                    )
                },
            tags = tagRows.map { t ->
                BackupTagRecord(t.id, t.name, t.normalizedName, t.createdAt)
            },
            mangaTags = mangaTagRows.map { mt ->
                BackupMangaTagRecord(mt.mangaId, mt.tagId)
            },
            smartCollections = smartCollectionRows.map { sc ->
                BackupSmartCollectionRecord(sc.id, sc.name, sc.ruleJson, sc.pinToBar != 0L, sc.sortOrder, sc.updatedAt)
            },
            syncTombstones = tombstoneRows.map { tb ->
                BackupSyncTombstoneRecord(tb.entityType, tb.entityKey, tb.state.toInt(), tb.updatedAt)
            },
            dailyReadingLogs = dailyReadingLogRows.map { log ->
                BackupDailyReadingLogRecord(
                    day = log.day,
                    mangaId = log.mangaId,
                    seconds = log.seconds,
                    pagesRead = log.pagesRead,
                    chaptersCompleted = log.chaptersCompleted,
                    lastReadAt = log.lastReadAt,
                    updatedAt = log.updatedAt,
                )
            },
        )
    }

    suspend fun exportBackup(): ByteArray = withContext(Dispatchers.IO) {
        val snapshot = captureLocalSnapshot()
        zipSingleEntry(ENTRY_NAME, encodeBackupSnapshotJson(snapshot))
    }

    /**
     * 从我们自己的备份恢复（合并语义，见类注释）。
     *
     * 文件不合法抛 [BackupFormatException]；单条记录坏了跳过该条，不影响整体。
     */
    suspend fun restoreBackup(zip: ByteArray, skipDeviceLocalPrefs: Boolean = false): RestoreReport = withContext(Dispatchers.IO) {
        val jsonText = readSingleJson(zip)
            ?: throw BackupFormatException("备份文件里找不到 $ENTRY_NAME（不是 Gaaa漫画 的备份？）")
        val snapshot = parseBackupSnapshotJson(jsonText)
        applySnapshotToDatabase(
            snapshot = snapshot,
            skipDeviceLocalPrefs = skipDeviceLocalPrefs,
            applyDeletions = false,
            markDirty = true,
        )
    }

    internal fun applySnapshotToDatabase(
        snapshot: BackupSnapshot,
        skipDeviceLocalPrefs: Boolean,
        applyDeletions: Boolean = false,
        markDirty: Boolean = false,
    ): RestoreReport {
        var mangaCount = 0
        var chapterCount = 0
        var progressCount = 0
        var prefsCount = 0
        val appliedPrefKeys = LinkedHashSet<String>()
        val restoreNow = System.currentTimeMillis()
        db.transaction {
            fun markRestoredActive(entityType: String, entityKey: String) {
                val existing = queries.selectSyncTombstone(entityType, entityKey).executeAsOneOrNull()
                val ts = if (existing != null && existing.updatedAt > restoreNow) existing.updatedAt else restoreNow
                queries.upsertSyncTombstone(entityType, entityKey, 1L, ts)
            }
            // 先落库同步变更/墓碑台账（按 updatedAt 较新者胜，同时间戳保留存在态），仅双向同步启用删除传播；
            // 显式历史恢复（applyDeletions = false）不导入备份中的删除墓碑，避免污染后续双向同步。
            for (tb in snapshot.syncTombstones) {
                if (!applyDeletions && tb.state == 0) continue
                val existing = queries.selectSyncTombstone(tb.entityType, tb.entityKey).executeAsOneOrNull()
                val shouldReplace = existing == null ||
                    tb.updatedAt > existing.updatedAt ||
                    (tb.updatedAt == existing.updatedAt && tb.state == 1 && existing.state == 0L)
                if (shouldReplace) {
                    queries.upsertSyncTombstone(tb.entityType, tb.entityKey, tb.state.toLong(), tb.updatedAt)
                }
            }
            val effectiveTombstones: Map<Pair<String, String>, BackupSyncTombstoneRecord> =
                if (applyDeletions) {
                    queries.selectAllSyncTombstones().executeAsList().associate { row ->
                        (row.entityType to row.entityKey) to BackupSyncTombstoneRecord(
                            entityType = row.entityType,
                            entityKey = row.entityKey,
                            state = row.state.toInt(),
                            updatedAt = row.updatedAt,
                        )
                    }
                } else {
                    emptyMap()
                }

            // 顺序即外键依赖：manga → chapter / progress / category / bookmark；prefs 无依赖放最后
            val snapshotAggregateUpdatedAt = snapshot.localAggregateBooks.associate { it.mangaId to it.updatedAt }
            for (m in snapshot.manga) {
                if (applyDeletions) {
                    val aggTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE to m.id]
                    val aggUpdatedAt = snapshotAggregateUpdatedAt[m.id] ?: m.addedAt
                    if (aggTomb != null && aggTomb.state == 0 && aggTomb.updatedAt >= aggUpdatedAt) {
                        continue
                    }
                }
                val cleanCoverUrl = m.coverUrl?.let(Http::stripSensitiveQueryParams)
                queries.insertLocalManga(
                    id = m.id,
                    title = m.title,
                    source = m.source,
                    sourceMangaId = m.sourceMangaId,
                    coverUrl = cleanCoverUrl,
                    coverColorHex = m.coverColorHex,
                    author = m.author,
                    addedAt = m.addedAt,
                    inLibrary = if (m.inLibrary) 1L else 0L,
                )
                if (m.inLibrary) {
                    queries.updateMangaMeta(
                        title = m.title,
                        source = m.source,
                        sourceMangaId = m.sourceMangaId,
                        coverUrl = cleanCoverUrl,
                        coverColorHex = m.coverColorHex,
                        author = m.author,
                        addedAt = m.addedAt,
                        id = m.id,
                    )
                } else {
                    queries.updateMangaMetaKeepLibrary(
                        title = m.title,
                        source = m.source,
                        sourceMangaId = m.sourceMangaId,
                        coverUrl = cleanCoverUrl,
                        coverColorHex = m.coverColorHex,
                        author = m.author,
                        id = m.id,
                    )
                }
                if (m.isFavorite) {
                    queries.setFavoriteFlag(1L, m.id)
                    if (!applyDeletions) {
                        markRestoredActive(LibraryRepository.SYNC_ENTITY_FAVORITE, m.id)
                    }
                } else if (applyDeletions) {
                    val favTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_FAVORITE to m.id]
                    if (favTomb != null && favTomb.state == 0) {
                        queries.setFavoriteFlag(0L, m.id)
                    }
                }
                m.bangumiSubjectId?.let { bgmId ->
                    queries.setBangumiSubjectId(bgmId.toLong(), m.id)
                }
                mangaCount++
            }
            val knownMangaIds = queries.selectAllMangaIds().executeAsList().toHashSet()
            for (c in snapshot.chapters) {
                if (c.mangaId !in knownMangaIds) continue
                // CONSTRAINT: 禁止使用 INSERT OR REPLACE 覆盖章节，否则会抹除本地已读标记与较新的 lastOpenedAt。
                queries.insertGhostChapter(
                    id = c.id,
                    mangaId = c.mangaId,
                    name = c.name,
                    chapterIndex = c.chapterIndex,
                )
                queries.updateChapterMeta(
                    name = c.name,
                    chapterIndex = c.chapterIndex,
                    pageCount = c.pageCount,
                    id = c.id,
                )
                if (c.isRead || c.lastOpenedAt > 0L || c.pageCount > 0L) {
                    queries.mergeChapterReadState(
                        isRead = if (c.isRead) 1L else 0L,
                        lastOpenedAt = c.lastOpenedAt,
                        pageCount = c.pageCount,
                        id = c.id,
                    )
                }
                chapterCount++
            }
            for (p in snapshot.progress) {
                if (p.mangaId !in knownMangaIds) continue
                val existing = queries.selectProgressByManga(p.mangaId).executeAsOneOrNull()
                if (existing != null && (
                        existing.updatedAt > p.updatedAt ||
                            (existing.updatedAt == p.updatedAt && (existing.chapterId != p.chapterId || existing.page >= p.page))
                        )
                ) continue
                queries.upsertProgress(
                    mangaId = p.mangaId,
                    chapterId = p.chapterId,
                    page = p.page,
                    totalPages = p.totalPages,
                    updatedAt = p.updatedAt,
                )
                progressCount++
            }
            val categoryIdRemap = hashMapOf<String, String>()
            for (cat in snapshot.categories) {
                val trimmedName = cat.name.trim()
                if (trimmedName.isEmpty()) continue
                val existingByName = queries.selectCategoryByName(trimmedName).executeAsOneOrNull()
                if (existingByName != null) {
                    categoryIdRemap[cat.id] = existingByName.id
                } else {
                    queries.insertCategoryOrIgnore(cat.id, trimmedName, cat.sortOrder, cat.createdAt)
                    val inserted = queries.selectCategoryByName(trimmedName).executeAsOneOrNull()
                    if (inserted != null) {
                        categoryIdRemap[cat.id] = inserted.id
                    } else {
                        // CONSTRAINT: 同 id 已被本地不同名分类占用时，分配新 UUID 插入并重映射，避免漫画错挂到其他分类。
                        val newId = java.util.UUID.randomUUID().toString()
                        queries.insertCategoryOrIgnore(newId, trimmedName, cat.sortOrder, cat.createdAt)
                        val fallback = queries.selectCategoryByName(trimmedName).executeAsOneOrNull()
                        categoryIdRemap[cat.id] = fallback?.id ?: newId
                    }
                }
            }
            val validCategoryIds = queries.selectAllCategories().executeAsList().mapTo(HashSet()) { it.id }
            for (mc in snapshot.mangaCategories) {
                if (mc.mangaId !in knownMangaIds) continue
                val resolvedCategoryId = categoryIdRemap[mc.categoryId] ?: mc.categoryId
                // CONSTRAINT: 坏备份或空名分类被跳过时可能产生无效 categoryId，必须在 PRAGMA foreign_keys = ON 下提前过滤以免事务回滚。
                if (resolvedCategoryId !in validCategoryIds) continue
                queries.insertMangaCategory(mc.mangaId, resolvedCategoryId)
            }
            for (bm in snapshot.bookmarks) {
                if (bm.mangaId !in knownMangaIds) continue
                val existing = queries.selectBookmarkAt(bm.mangaId, bm.chapterId, bm.page).executeAsOneOrNull()
                if (existing != null && existing.createdAt >= bm.createdAt) continue
                queries.upsertBookmark(
                    id = existing?.id ?: bm.id,
                    mangaId = bm.mangaId,
                    chapterId = bm.chapterId,
                    chapterName = bm.chapterName,
                    page = bm.page,
                    note = bm.note,
                    createdAt = bm.createdAt,
                )
            }
            for (ov in snapshot.metaOverrides) {
                if (ov.mangaId !in knownMangaIds) continue
                val existing = queries.selectMangaMetaOverrideByManga(ov.mangaId).executeAsOneOrNull()
                if (existing != null && existing.updatedAt >= ov.updatedAt) continue
                queries.upsertMangaMetaOverride(
                    mangaId = ov.mangaId,
                    customTitle = ov.customTitle,
                    customAuthor = ov.customAuthor,
                    customDescription = ov.customDescription,
                    customYear = ov.customYear?.toLong(),
                    updatedAt = ov.updatedAt,
                )
            }
            for (agg in snapshot.localAggregateBooks) {
                if (agg.mangaId !in knownMangaIds) continue
                if (applyDeletions) {
                    val aggTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE to agg.mangaId]
                    if (aggTomb != null && aggTomb.state == 0 && aggTomb.updatedAt >= agg.updatedAt) continue
                }
                val existing = queries.selectLocalAggregateBookByManga(agg.mangaId).executeAsOneOrNull()
                if (existing == null || existing.updatedAt < agg.updatedAt) {
                    queries.upsertLocalAggregateBook(
                        mangaId = agg.mangaId,
                        title = agg.title,
                        volumeSourcesJson = agg.volumeSourcesJson,
                        updatedAt = agg.updatedAt,
                    )
                }
                if (!applyDeletions) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE, agg.mangaId)
                }
            }
            if (applyDeletions) {
                // CONSTRAINT: 双向同步必须对本地残留的已删除聚合书执行真实删除，避免聚合书与僵尸 manga 行复生。
                for (existingAgg in queries.selectAllLocalAggregateBooks().executeAsList()) {
                    val aggTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE to existingAgg.mangaId]
                    if (aggTomb != null && aggTomb.state == 0 && aggTomb.updatedAt >= existingAgg.updatedAt) {
                        queries.deleteLocalAggregateBook(existingAgg.mangaId)
                        queries.deleteProgressByManga(existingAgg.mangaId)
                        queries.deleteChaptersByManga(existingAgg.mangaId)
                        queries.deleteMangaCategoryByManga(existingAgg.mangaId)
                        queries.deleteMangaTagByManga(existingAgg.mangaId)
                        queries.deleteMangaReaderPref(existingAgg.mangaId)
                        queries.deleteMangaMetaOverride(existingAgg.mangaId)
                        queries.deleteBookmarksByManga(existingAgg.mangaId)
                        queries.deletePref("chapterKinds.${existingAgg.mangaId}")
                        queries.deleteManga(existingAgg.mangaId)
                    }
                }
                for (existingManga in queries.selectAllMangaRows().executeAsList()) {
                    if (!app.gamanga.desktop.data.LocalAggregateStore.isAggregateSourceId(existingManga.sourceMangaId)) continue
                    val aggTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_LOCAL_AGGREGATE to existingManga.id]
                    if (aggTomb != null && aggTomb.state == 0 && aggTomb.updatedAt >= existingManga.addedAt) {
                        queries.deleteLocalAggregateBook(existingManga.id)
                        queries.deleteProgressByManga(existingManga.id)
                        queries.deleteChaptersByManga(existingManga.id)
                        queries.deleteMangaCategoryByManga(existingManga.id)
                        queries.deleteMangaTagByManga(existingManga.id)
                        queries.deleteMangaReaderPref(existingManga.id)
                        queries.deleteMangaMetaOverride(existingManga.id)
                        queries.deleteBookmarksByManga(existingManga.id)
                        queries.deletePref("chapterKinds.${existingManga.id}")
                        queries.deleteManga(existingManga.id)
                    }
                }
            }
            val tagIdRemap = hashMapOf<String, String>()
            for (tag in snapshot.tags) {
                val cleanName = tag.name.trim()
                if (cleanName.isEmpty()) continue
                val norm = tag.normalizedName.ifBlank { app.gamanga.desktop.data.normalizeTagKey(cleanName) }
                if (applyDeletions) {
                    val tagTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_TAG to norm]
                    if (tagTomb != null && tagTomb.state == 0 && tagTomb.updatedAt >= tag.createdAt) continue
                }
                val existing = queries.selectTagByNormalizedName(norm).executeAsOneOrNull()
                if (existing != null) {
                    tagIdRemap[tag.id] = existing.id
                } else {
                    queries.insertTagOrIgnore(tag.id, cleanName, norm, tag.createdAt)
                    val inserted = queries.selectTagByNormalizedName(norm).executeAsOneOrNull()
                    if (inserted != null) {
                        tagIdRemap[tag.id] = inserted.id
                    } else {
                        val newId = java.util.UUID.randomUUID().toString()
                        queries.insertTagOrIgnore(newId, cleanName, norm, tag.createdAt)
                        val fallback = queries.selectTagByNormalizedName(norm).executeAsOneOrNull()
                        tagIdRemap[tag.id] = fallback?.id ?: newId
                    }
                }
                if (!applyDeletions) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_TAG, norm)
                }
            }
            if (applyDeletions) {
                for (existingTag in queries.selectAllTags().executeAsList()) {
                    val tagTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_TAG to existingTag.normalizedName]
                    if (tagTomb != null && tagTomb.state == 0 && tagTomb.updatedAt >= existingTag.createdAt) {
                        queries.deleteMangaTagByTag(existingTag.id)
                        queries.deleteTag(existingTag.id)
                    }
                }
            }
            val currentTags = queries.selectAllTags().executeAsList()
            val validTagIds = currentTags.mapTo(HashSet(currentTags.size)) { it.id }
            val tagNormById = currentTags.associate { it.id to it.normalizedName }
            for (mt in snapshot.mangaTags) {
                if (mt.mangaId !in knownMangaIds) continue
                val resolvedTagId = tagIdRemap[mt.tagId] ?: mt.tagId
                if (resolvedTagId !in validTagIds) continue
                val norm = tagNormById[resolvedTagId]
                if (applyDeletions) {
                    if (norm != null) {
                        val linkTomb = effectiveTombstones[
                            LibraryRepository.SYNC_ENTITY_MANGA_TAG to
                                LibraryRepository.mangaTagTombstoneKey(mt.mangaId, norm),
                        ]
                        if (linkTomb != null && linkTomb.state == 0) continue
                    }
                }
                queries.insertMangaTag(mt.mangaId, resolvedTagId)
                if (!applyDeletions && norm != null) {
                    markRestoredActive(
                        LibraryRepository.SYNC_ENTITY_MANGA_TAG,
                        LibraryRepository.mangaTagTombstoneKey(mt.mangaId, norm),
                    )
                }
            }
            if (applyDeletions) {
                for (existingLink in queries.selectAllMangaTags().executeAsList()) {
                    val norm = tagNormById[existingLink.tagId] ?: continue
                    val linkTomb = effectiveTombstones[
                        LibraryRepository.SYNC_ENTITY_MANGA_TAG to
                            LibraryRepository.mangaTagTombstoneKey(existingLink.mangaId, norm),
                    ]
                    if (linkTomb != null && linkTomb.state == 0) {
                        queries.deleteMangaTag(existingLink.mangaId, existingLink.tagId)
                    }
                }
            }
            val existingScById = queries.selectAllSmartCollections().executeAsList().associateBy { it.id }.toMutableMap()
            val existingScByName = existingScById.values.associateBy { it.name }.toMutableMap()
            for (sc in snapshot.smartCollections) {
                val cleanName = sc.name.trim()
                if (cleanName.isEmpty()) continue
                if (applyDeletions) {
                    val scTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_SMART_COLLECTION to sc.id]
                    if (scTomb != null && scTomb.state == 0 && scTomb.updatedAt >= sc.updatedAt) continue
                }
                val remappedRuleJson = app.gamanga.desktop.data.SmartCollectionRule.remapRuleJson(
                    raw = sc.ruleJson,
                    categoryIdRemap = categoryIdRemap,
                    tagIdRemap = tagIdRemap,
                )
                val byId = existingScById[sc.id]
                val byName = existingScByName[cleanName]
                val target = byId ?: byName
                var restoredScId: String? = null
                if (target != null) {
                    restoredScId = target.id
                    if (sc.updatedAt > target.updatedAt) {
                        val nameOwner = existingScByName[cleanName]
                        if (nameOwner == null || nameOwner.id == target.id) {
                            queries.updateSmartCollection(
                                name = cleanName,
                                ruleJson = remappedRuleJson,
                                pinToBar = if (sc.pinToBar) 1L else 0L,
                                sortOrder = sc.sortOrder,
                                updatedAt = sc.updatedAt,
                                id = target.id,
                            )
                            existingScByName.remove(target.name)
                            val updated = target.copy(
                                name = cleanName,
                                ruleJson = remappedRuleJson,
                                pinToBar = if (sc.pinToBar) 1L else 0L,
                                sortOrder = sc.sortOrder,
                                updatedAt = sc.updatedAt,
                            )
                            existingScById[target.id] = updated
                            existingScByName[cleanName] = updated
                        }
                    }
                } else {
                    queries.insertSmartCollectionOrIgnore(
                        id = sc.id,
                        name = cleanName,
                        ruleJson = remappedRuleJson,
                        pinToBar = if (sc.pinToBar) 1L else 0L,
                        sortOrder = sc.sortOrder,
                        updatedAt = sc.updatedAt,
                    )
                    queries.selectSmartCollectionByName(cleanName).executeAsOneOrNull()?.let { inserted ->
                        existingScById[inserted.id] = inserted
                        existingScByName[inserted.name] = inserted
                        restoredScId = inserted.id
                    }
                }
                val activeScId = restoredScId
                if (!applyDeletions && activeScId != null) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_SMART_COLLECTION, activeScId)
                }
            }
            if (applyDeletions) {
                for (existingSc in queries.selectAllSmartCollections().executeAsList()) {
                    val scTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_SMART_COLLECTION to existingSc.id]
                    if (scTomb != null && scTomb.state == 0 && scTomb.updatedAt >= existingSc.updatedAt) {
                        queries.deleteSmartCollection(existingSc.id)
                    }
                }
            }
            if (snapshot.dailyReadingLogs.isNotEmpty()) {
                val touchedDays = linkedSetOf<String>()
                for (log in snapshot.dailyReadingLogs) {
                    if (log.day.isBlank() || log.mangaId.isBlank()) continue
                    queries.ensureDailyReadingLogRow(log.day, log.mangaId)
                    queries.mergeDailyReadingLogRow(
                        seconds = log.seconds.coerceAtLeast(0L),
                        pagesRead = log.pagesRead.coerceAtLeast(0L),
                        chaptersCompleted = log.chaptersCompleted.coerceAtLeast(0L),
                        lastReadAt = log.lastReadAt.coerceAtLeast(0L),
                        updatedAt = log.updatedAt.coerceAtLeast(0L),
                        day = log.day,
                        mangaId = log.mangaId,
                    )
                    touchedDays += log.day
                }
                if (touchedDays.isNotEmpty()) {
                    val minDay = touchedDays.min()
                    val maxDay = touchedDays.max()
                    val summedByDay = queries.selectDailyReadingLogsInRange(minDay, maxDay)
                        .executeAsList()
                        .groupBy { it.day }
                        .mapValues { (_, rows) -> rows.sumOf { it.seconds } }
                    for (day in touchedDays) {
                        val dayTotal = summedByDay[day] ?: 0L
                        if (dayTotal > 0L) {
                            queries.ensureReadingDay(day)
                            queries.mergeReadingSecondsOfDay(dayTotal, day)
                        }
                    }
                }
            }
            for ((key, value) in snapshot.prefs) {
                if (skipDeviceLocalPrefs && isSensitiveOrDeviceLocalPref(key, value)) continue
                val effectiveValue = if (key == app.gamanga.desktop.data.PREF_TAG_ORDER) {
                    remapTagOrderPrefValue(value, tagIdRemap, validTagIds).joinToString(",")
                } else {
                    sanitizeBackupPrefValue(key, value)
                }
                queries.upsertPref(key, effectiveValue)
                appliedPrefKeys += key
                prefsCount++
            }
        }
        val compatibility = BackupCompatibility.evaluateSnapshot(snapshot)
        if (markDirty) {
            repository.markSyncDataDirty()
        }
        repository.reloadAfterRestore(changedPrefKeys = appliedPrefKeys)
        return RestoreReport(mangaCount, chapterCount, progressCount, prefsCount, compatibility)
    }

    // ---- WebDAV ----

    /**
     * 导出 → 上传到**固定文件名** [LATEST_BACKUP_NAME]（覆盖式备份）。
     *
     * 与旧实现的区别：
     * 1. **不再每次新建时间戳文件**——单槽位覆盖，备份目录不会越堆越多；
     * 2. **防反向备份**：上传前比较「本地数据最后修改时间」与「云端文件时间」，
     *    云端更新就**拒绝上传**（抛 [BackupRemoteNewerException]），避免用旧数据盖掉新数据；
     * 3. **覆盖前留一份上一版**：先把 `latest` 改名成 `prev` 再上传（服务器不支持 MOVE 就跳过，
     *    不让整个备份失败）；
     * 4. 老版本留下的 `gamanga_<时间戳>.zip` 仍按 [keep] 份清理。
     *
     * @param force 用户确认「就要用本地覆盖云端」时传 true，跳过第 2 条判断
     * @param localModifiedAt 本地数据最后修改时间（毫秒）；默认取 DB 文件与 WAL 的较大者，
     *   测试可注入固定值
     */
    internal fun resolveLocalModifiedAt(fileModifiedAt: Long = defaultLocalModifiedAt()): Long {
        // CONSTRAINT: Windows NTFS 下 SQLite WAL 文件 mtime 可能滞后，需与库内最新业务时间戳取较大值。
        val maxProgress = queries.selectAllProgress().executeAsList().maxOfOrNull { it.updatedAt } ?: 0L
        val maxChapterOpened = queries.selectChaptersForBackup().executeAsList()
            .maxOfOrNull { it.lastOpenedAt } ?: 0L
        val maxMangaAdded = queries.selectAllMangaRows().executeAsList().maxOfOrNull { it.addedAt } ?: 0L
        val maxBookmarkCreated = queries.selectAllBookmarks().executeAsList().maxOfOrNull { it.createdAt } ?: 0L
        val maxOverrideUpdated = queries.selectAllMangaMetaOverrides().executeAsList().maxOfOrNull { it.updatedAt } ?: 0L
        val maxAggregateUpdated = queries.selectAllLocalAggregateBooks().executeAsList().maxOfOrNull { it.updatedAt } ?: 0L
        val maxTagCreated = queries.selectAllTags().executeAsList().maxOfOrNull { it.createdAt } ?: 0L
        val maxScUpdated = queries.selectAllSmartCollections().executeAsList().maxOfOrNull { it.updatedAt } ?: 0L
        val maxTombstoneUpdated = queries.selectAllSyncTombstones().executeAsList().maxOfOrNull { it.updatedAt } ?: 0L
        val maxDailyReadingLogUpdated = queries.selectAllDailyReadingLogs().executeAsList()
            .maxOfOrNull { maxOf(it.updatedAt, it.lastReadAt) } ?: 0L
        val dbLatest = maxOf(
            maxProgress,
            maxChapterOpened,
            maxMangaAdded,
            maxBookmarkCreated,
            maxOverrideUpdated,
            maxAggregateUpdated,
            maxTagCreated,
            maxScUpdated,
            maxTombstoneUpdated,
            maxDailyReadingLogUpdated,
        )
        return maxOf(fileModifiedAt, dbLatest)
    }

    suspend fun backupToWebDav(
        client: WebDavClient,
        keep: Int = DEFAULT_KEEP,
        force: Boolean = false,
        localModifiedAt: Long = resolveLocalModifiedAt(),
    ): WebDavBackupReport = client.withEndpointLock {
        val genBefore = repository.currentSyncGeneration()
        val bytes = exportBackup()
        client.ensureDir(client.dir)
        // CONSTRAINT: PROPFIND 异常绝不能静默降级为空目录，否则会绕过防反向备份并覆盖销毁云端最新快照。
        val entries = client.list()
        val remoteLatest = entries.firstOrNull { it.name == LATEST_BACKUP_NAME }
        val remoteAt = parseHttpDate(remoteLatest?.lastModified)

        if (backupDecision(localModifiedAt, remoteAt, force) == BackupDecision.RefuseRemoteNewer) {
            throw BackupRemoteNewerException(remoteAt ?: 0L, localModifiedAt)
        }

        // CONSTRAINT: 覆盖前仅用 COPY 保留 prev，禁止先 MOVE 清空主槽，确保上传失败或取消时主槽仍可读。
        if (remoteLatest != null) {
            val copiedToPrev = suspendRunCatching {
                client.copy(
                    joinRelativePath(client.dir, LATEST_BACKUP_NAME),
                    joinRelativePath(client.dir, PREV_BACKUP_NAME),
                )
            }.getOrDefault(false)
            if (!copiedToPrev) AppLog.w("WebDav", "服务器不支持 COPY，本次不保留 prev 版本")
        }

        val putResult = client.uploadConditional(
            path = joinRelativePath(client.dir, LATEST_BACKUP_NAME),
            bytes = bytes,
            ifMatch = if (!force && remoteLatest != null) remoteLatest.etag else null,
            ifNoneMatch = if (!force && remoteLatest == null) "*" else null,
        )
        when (putResult.status) {
            WebDavPutStatus.SUCCESS -> Unit
            WebDavPutStatus.PRECONDITION_FAILED ->
                throw BackupUploadException("云端备份在上传前已被其他设备更新（HTTP 412），请先执行双向同步或重试")
            WebDavPutStatus.REJECTED ->
                throw BackupUploadException(webDavPutErrorMessage(putResult.statusCode, "上传"))
        }

        // 老版本的时间戳文件：仍按 keep 份保留，其余删掉（不碰 latest/prev）
        val legacy = entries.map { it.name }
            .filter { it.startsWith("gamanga_") && it.endsWith(".zip") }
        val deleted = ArrayList<String>()
        if (legacy.size > keep) {
            legacy.sortedDescending().drop(keep).forEach { old ->
                val removed = suspendRunCatching { client.delete(joinRelativePath(client.dir, old)) }.getOrDefault(false)
                if (removed) deleted += old
            }
        }
        AppLog.i(
            "WebDav",
            "覆盖式备份完成：${bytes.size} 字节 · 本地 ${localModifiedAt} · 云端旧 ${remoteAt ?: "无"}" +
                if (deleted.isEmpty()) "" else " · 清理旧备份 ${deleted.size} 份",
        )
        if (repository.currentSyncGeneration() == genBefore) {
            lastSyncedGeneration = genBefore
        }
        WebDavBackupReport(LATEST_BACKUP_NAME, bytes.size.toLong(), deleted)
    }

    /**
     * 双向合并同步：
     * 1. 同进程按规范化端点串行化，拉取云端最新快照及 ETag（若云端尚无备份则以 `If-None-Match: *` 创建）；
     * 2. 纯函数合并（书架求并集、章节已读求并集、阅读进度按 updatedAt 较新胜、墓碑传播删除、屏蔽本机路径/代理）；
     * 3. 先将互补更新落入本机数据库，若需回推云端则通过 `COPY`（不支持时回退 `PUT prev`）保留 `prev`，
     *    再以 `If-Match` 条件上传；遇 HTTP 412 时在有限次数内重拉重合并。
     */
    suspend fun syncWithWebDav(client: WebDavClient): WebDavSyncReport = client.withEndpointLock {
        val genBefore = repository.currentSyncGeneration()
        val report = syncWithTransportUnlocked(client.asSyncTransport())
        if (repository.currentSyncGeneration() == genBefore) {
            lastSyncedGeneration = genBefore
        }
        report
    }

    internal suspend fun syncWithTransport(transport: WebDavSyncTransport): WebDavSyncReport =
        WebDavClient.endpointMutexFor(transport.endpointKey()).withLock {
            syncWithTransportUnlocked(transport)
        }

    private suspend fun syncWithTransportUnlocked(transport: WebDavSyncTransport): WebDavSyncReport = withContext(Dispatchers.IO) {
        for (attempt in 0..MAX_SYNC_CONFLICT_RETRIES) {
            currentCoroutineContext().ensureActive()
            if (attempt == 0) {
                transport.ensureBackupDir()
            }
            // CONSTRAINT: 列目录失败必须 fail-fast 中止同步，禁止误判云端为空而用本机数据覆盖云端。
            val entries = transport.listBackups()
            val remoteEntry = entries.firstOrNull { it.name == LATEST_BACKUP_NAME }
            val localSnapshot = captureLocalSnapshot()

            if (remoteEntry == null) {
                if (entries.any { it.name == PREV_BACKUP_NAME }) {
                    throw BackupFormatException("云端主备份缺失但存在上一版备份，已中止同步以防覆盖云端数据")
                }
                val zip = zipSingleEntry(ENTRY_NAME, encodeBackupSnapshotJson(localSnapshot))
                val putResult = transport.uploadBackupConditional(
                    fileName = LATEST_BACKUP_NAME,
                    bytes = zip,
                    ifNoneMatch = "*",
                )
                when (putResult.status) {
                    WebDavPutStatus.SUCCESS -> {
                        return@withContext WebDavSyncReport(
                            remoteExisted = false,
                            uploadedMerged = true,
                            totalMangaCount = localSnapshot.manga.size,
                            stats = BackupMergeStats(
                                addedLocalMangaCount = 0,
                                addedRemoteMangaCount = localSnapshot.manga.size,
                                updatedLocalProgressCount = 0,
                                updatedRemoteProgressCount = localSnapshot.progress.size,
                                newlyReadChaptersCount = 0,
                                mergedCategoryCount = localSnapshot.categories.size,
                                mergedBookmarkCount = localSnapshot.bookmarks.size,
                            ),
                        )
                    }
                    WebDavPutStatus.PRECONDITION_FAILED -> {
                        if (attempt < MAX_SYNC_CONFLICT_RETRIES) {
                            AppLog.w("WebDav", "首次同步命中 412 冲突，重拉重合并（第 ${attempt + 1} 次）")
                            continue
                        }
                        throw BackupUploadException("云端主备份并发写入冲突过多（HTTP 412），请稍后重试")
                    }
                    WebDavPutStatus.REJECTED ->
                        throw BackupUploadException(webDavPutErrorMessage(putResult.statusCode, "首次同步上传"))
                }
            }

            val remoteDownload = transport.downloadBackupWithMeta(LATEST_BACKUP_NAME)
            val expectedEtag = remoteDownload.etag ?: remoteEntry.etag
            val remoteJson = readSingleJson(remoteDownload.bytes)
                ?: throw BackupFormatException("云端备份损坏：缺少 $ENTRY_NAME")
            val remoteSnapshot = parseBackupSnapshotJson(remoteJson)
            val compatibility = BackupCompatibility.evaluateSnapshot(remoteSnapshot)
            val mergeResult = mergeBackupSnapshots(localSnapshot, remoteSnapshot)

            if (mergeResult.needsLocalApply) {
                applySnapshotToDatabase(
                    snapshot = mergeResult.merged,
                    skipDeviceLocalPrefs = true,
                    applyDeletions = true,
                    markDirty = false,
                )
            }

            if (mergeResult.needsRemotePush) {
                // CONSTRAINT: 优先 COPY 保留 prev；服务器不支持 COPY 时直接上传已下载的远端字节为 prev，绝不 MOVE 清空主槽。
                val copiedPrev = suspendRunCatching {
                    transport.backupPrev(LATEST_BACKUP_NAME, PREV_BACKUP_NAME)
                }.getOrDefault(false)
                if (!copiedPrev) {
                    suspendRunCatching {
                        transport.uploadBackup(PREV_BACKUP_NAME, remoteDownload.bytes)
                    }
                }
                val mergedZip = zipSingleEntry(ENTRY_NAME, encodeBackupSnapshotJson(mergeResult.merged))
                val putResult = transport.uploadBackupConditional(
                    fileName = LATEST_BACKUP_NAME,
                    bytes = mergedZip,
                    ifMatch = expectedEtag,
                )
                when (putResult.status) {
                    WebDavPutStatus.SUCCESS -> Unit
                    WebDavPutStatus.PRECONDITION_FAILED -> {
                        if (attempt < MAX_SYNC_CONFLICT_RETRIES) {
                            AppLog.w("WebDav", "同步回推命中 412 冲突，重拉重合并（第 ${attempt + 1} 次）")
                            continue
                        }
                        throw BackupUploadException("云端主备份并发写入冲突过多（HTTP 412），请稍后重试")
                    }
                    WebDavPutStatus.REJECTED ->
                        throw BackupUploadException(webDavPutErrorMessage(putResult.statusCode, "同步回推上传"))
                }
            }

            AppLog.i(
                "WebDav",
                "双向同步完成：本地+${mergeResult.stats.addedLocalMangaCount}本/" +
                    "更新进度${mergeResult.stats.updatedLocalProgressCount}本，云端+${mergeResult.stats.addedRemoteMangaCount}本/" +
                    "回推=${mergeResult.needsRemotePush}",
            )
            return@withContext WebDavSyncReport(
                remoteExisted = true,
                uploadedMerged = mergeResult.needsRemotePush,
                totalMangaCount = mergeResult.merged.manga.size,
                stats = mergeResult.stats,
                compatibility = compatibility,
            )
        }
        throw BackupUploadException("云端主备份并发写入冲突过多（HTTP 412），请稍后重试")
    }

    private fun webDavPutErrorMessage(statusCode: Int, action: String): String = when (statusCode) {
        405, 501 -> "$action 失败：服务器不支持所需的 WebDAV 写入能力（HTTP $statusCode）"
        401, 403 -> "$action 失败：账号鉴权或目录权限不足（HTTP $statusCode）"
        else -> "$action 被服务器拒绝（HTTP $statusCode）"
    }

    internal interface WebDavSyncTransport {
        fun endpointKey(): String = "default-transport"
        suspend fun ensureBackupDir(): Boolean
        suspend fun listBackups(): List<WebDavEntry>
        suspend fun downloadBackup(fileName: String): ByteArray
        suspend fun downloadBackupWithMeta(fileName: String): WebDavDownloadResult =
            WebDavDownloadResult(bytes = downloadBackup(fileName), etag = null)
        suspend fun backupPrev(latestName: String, prevName: String): Boolean
        suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean
        suspend fun uploadBackupConditional(
            fileName: String,
            bytes: ByteArray,
            ifMatch: String? = null,
            ifNoneMatch: String? = null,
        ): WebDavPutResult {
            val ok = uploadBackup(fileName, bytes)
            return WebDavPutResult(
                status = if (ok) WebDavPutStatus.SUCCESS else WebDavPutStatus.REJECTED,
                statusCode = if (ok) 200 else 500,
                etag = null,
            )
        }
    }

    private fun WebDavClient.asSyncTransport(): WebDavSyncTransport {
        val c = this
        return object : WebDavSyncTransport {
            override fun endpointKey(): String = c.normalizedEndpointKey()
            override suspend fun ensureBackupDir(): Boolean = c.ensureDir(c.dir)
            override suspend fun listBackups(): List<WebDavEntry> = c.list()
            override suspend fun downloadBackup(fileName: String): ByteArray =
                c.download(joinRelativePath(c.dir, fileName))
            override suspend fun downloadBackupWithMeta(fileName: String): WebDavDownloadResult =
                c.downloadWithMeta(joinRelativePath(c.dir, fileName))
            override suspend fun backupPrev(latestName: String, prevName: String): Boolean =
                c.copy(joinRelativePath(c.dir, latestName), joinRelativePath(c.dir, prevName))
            override suspend fun uploadBackup(fileName: String, bytes: ByteArray): Boolean =
                c.upload(joinRelativePath(c.dir, fileName), bytes)
            override suspend fun uploadBackupConditional(
                fileName: String,
                bytes: ByteArray,
                ifMatch: String?,
                ifNoneMatch: String?,
            ): WebDavPutResult =
                c.uploadConditional(
                    path = joinRelativePath(c.dir, fileName),
                    bytes = bytes,
                    ifMatch = ifMatch,
                    ifNoneMatch = ifNoneMatch,
                )
        }
    }

    // ---- mihon 备份导入（起步，改成「预览 → 用户选择 → 导入」）----

    /**
     * 第一步：**只解析、不联网**，把备份整理成给用户看的预览行。
     *
     * 「需要导入 mihon 备份后给用户选择还有改别称让用户自己修改的界面」。
     * 所以这里只回答三个问题：认不认得出源站、在不在书架、备份里有多少章 / 已读多少。
     */
    suspend fun previewMihonImport(bytes: ByteArray): MihonImportPreview = withContext(Dispatchers.IO) {
        val parsed = parseMihonBackup(bytes)
        val existingIds = queries.selectAllManga().executeAsList().map { it.id }.toSet()
        buildMihonPreview(parsed, existingIds)
    }

    /**
     * 按别称在可用源里搜候选（换源用）。
     *
     * 走 [SearchAll.searchWithFallback]：原词 0 条时按 `SearchKeywords` 退让（去装饰符 → 切段），
     * 正好覆盖的「完全搜索不到的、或者只能用几个字部分搜索才能搜索到的」。
     * 结果按 [titleMatchScore] 降序，标题完全一致的最前面。
     */
    suspend fun searchMihonCandidates(
        alias: String,
        originalTitle: String = alias,
        types: List<SourceType> = Sources.all().map { it.type },
        limit: Int = 12,
    ): List<MihonCandidate> = withContext(Dispatchers.IO) {
        val kw = alias.trim()
        if (kw.isEmpty()) return@withContext emptyList()
        val out = ArrayList<MihonCandidate>()
        for (type in types) {
            val adapter = adapterResolver(type) ?: continue
            val hits = suspendRunCatching { SearchAll.searchWithFallback(adapter, kw) }.getOrDefault(emptyList())
            for (h in hits) {
                out += MihonCandidate(
                    source = type,
                    sourceId = h.sourceId,
                    title = h.title,
                    coverUrl = h.coverUrl,
                    author = h.author,
                    // 用**原始标题**打分（别称可能被用户改短了，短词对长标题永远只是「包含」）
                    score = titleMatchScore(originalTitle, h.title),
                )
            }
        }
        // 按**位置加权**排序（开头命中 > 中间命中），同档再比原始标题分与长度
        out.sortedWith(
            compareByDescending<MihonCandidate> { titleMatchRank(kw, it.title) }
                .thenByDescending { it.score }
                .thenBy { it.title.length }
        ).take(limit)
    }

    /**
     * 流式换源搜索：并发请求各源并流式 emit 结果，避免慢源拖住整体响应。
     *
     * 与 [searchMihonCandidates] 的差别只有两点，但决定体感：
     * 1. **并发**：五个源同时打，谁先回来先发（原来是 for 循环串行，总耗时 = 最慢那个源）；
     * 2. **流式**：每搜到一条就 `emit`，界面边收边显示，不用等全部结束。
     *
     * 单源失败/超时只丢这个源（[withTimeoutOrNull] 15s 兜底：拷贝漫画 DOM 兜底能跑到 20s，
     * 不让它把整次搜索拖住）。
     */
    fun searchMihonCandidatesStreaming(
        alias: String,
        originalTitle: String = alias,
        types: List<SourceType> = Sources.all().map { it.type },
        perSourceTimeoutMs: Long = 15_000,
    ): Flow<MihonCandidate> = channelFlow {
        val kw = alias.trim()
        if (kw.isEmpty()) return@channelFlow
        val targets = types.mapNotNull { t -> adapterResolver(t)?.let { t to it } }
        coroutineScope {
            targets.forEach { (type, adapter) ->
                launch(Dispatchers.IO) {
                    val hits = suspendRunCatchingAllowTimeout {
                        withTimeoutOrNull(perSourceTimeoutMs) {
                            SearchAll.searchWithFallback(adapter, kw)
                        }
                    }.getOrNull() ?: emptyList()
                    for (h in hits) {
                        // 用**原始标题**打分（别称可能被改短，短词对长标题永远只是「包含」）
                        send(
                            MihonCandidate(
                                source = type,
                                sourceId = h.sourceId,
                                title = h.title,
                                coverUrl = h.coverUrl,
                                author = h.author,
                                score = titleMatchScore(originalTitle, h.title),
                            )
                        )
                    }
                }
            }
        }
    }

    /**
     * 第二步：按用户的选择导入。
     *
     * 每条选择：[MihonImportChoice.source] 有值就直接用那一本；为空则拿别称去搜，
     * 取打分最高的候选（用户在界面里没手动挑时才走这条）。
     *
     * 三条返工（/ / ）：
     * - **名字与封面以新源为准**（[MihonImportChoice.pickedTitle] / [pickedCover]）——
     *   用户报「换源后名字还是原来的名字，书架封面出不来」；
     * - **导入范围可选**（[mode]）：只恢复书架 / 书架 + 观看历史。范围只决定**列哪些书**，
     * 两档都回填已读与阅读进度（用户更正）；
     * - **逐步回报进度**（[onProgress]）：导入一部可能要拉一次章节列表，十几部就是十几秒，
     *   界面必须知道「正在导第几本」。
     */
    suspend fun importMihonSelection(
        bytes: ByteArray,
        choices: List<MihonImportChoice>,
        mode: MihonImportMode = MihonImportMode.SHELF_ONLY,
        progressPolicy: MihonProgressConflictPolicy = MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER,
        onProgress: (MihonImportProgress) -> Unit = {},
    ): MihonImportReport = withContext(Dispatchers.IO) {
        val parsed = parseMihonBackup(bytes)
        val byUrl = parsed.manga.associateBy { it.url }
        val existingIds = queries.selectAllManga().executeAsList().map { it.id }.toMutableSet()
        var mangaImported = 0
        var chaptersImported = 0
        var historyRestored = 0
        var coversRestored = 0
        var done = 0
        val skipped = ArrayList<SkippedManga>()

        for (choice in choices) {
            // 用户点「取消导入」时立刻停手：每部开头检查一次，已导入的保留。
            currentCoroutineContext().ensureActive()
            val m = byUrl[choice.url]
            done++
            // **进度回报绝不能打断导入**。
            // 原来这里直接调 `onProgress(...)`：界面侧用 `scope.launch(Dispatchers.Main)`
            // 切线程，而桌面端没有 Main dispatcher 时 `launch` **同步抛异常**——
            // 异常从回调冒到本循环，整批导入在第一本之前就中断（用户看到「恢复后书架
            // 还是空的、按钮点了没反应」）。进度只是 UI 附属品，出错就该静默跳过。
            if (m != null) {
                runCatching {
                    onProgress(MihonImportProgress(done = done, total = choices.size, title = m.title))
                }
            }
            if (m == null) {
                skipped += SkippedManga(choice.alias, "备份里找不到这一部（可能已被移除）")
                continue
            }

            var type = choice.source
            var sourceId = choice.sourceId
            if (type == null || sourceId == null) {
                mihonUrlToSource(m.url)?.let { mapping ->
                    type = mapping.first
                    sourceId = mapping.second
                }
            }
            var effective = choice
            if (type == null || sourceId == null) {
                val best = suspendRunCatching { searchMihonCandidates(choice.alias, m.title) }
                    .getOrDefault(emptyList())
                    .firstOrNull()
                if (best == null) {
                    skipped += SkippedManga(m.title, "按别称「${choice.alias}」没搜到可用的源")
                    continue
                }
                type = best.source
                sourceId = best.sourceId
                // 自动挑的那本也要用它的标题/封面（否则还是备份里的旧名字 + 失效封面）
                effective = choice.copy(
                    source = type,
                    sourceId = sourceId,
                    pickedTitle = choice.pickedTitle ?: best.title,
                    pickedCover = choice.pickedCover ?: best.coverUrl,
                )
            }
            val result = importOneMihon(m, type, sourceId, existingIds, effective, progressPolicy)
            when (result) {
                is OneResult.Ok -> {
                    if (result.newManga > 0) {
                        existingIds += mangaIdOf(type, sourceId)
                    }
                    mangaImported += result.newManga
                    chaptersImported += result.newChapters
                    historyRestored += result.history
                    if (result.coverRestored) coversRestored++
                }
                is OneResult.Skip -> skipped += SkippedManga(m.title, result.reason)
            }
        }
        if (mangaImported > 0 || historyRestored > 0) {
            repository.markSyncDataDirty()
            repository.reloadAfterRestore(changedPrefKeys = emptySet())
        }
        MihonImportReport(
            mangaImported = mangaImported,
            chaptersImported = chaptersImported,
            historyRestored = historyRestored,
            skipped = skipped,
            coversRestored = coversRestored,
            mode = mode,
        )
    }

    /**
     * 老入口（一次性全导，认得出源的全部导入）。保留给旧调用方与测试；
     * 新界面走 [previewMihonImport] + [importMihonSelection]。
     */
    suspend fun importMihonBackup(bytes: ByteArray): MihonImportReport = withContext(Dispatchers.IO) {
        val parsed = parseMihonBackup(bytes)
        val choices = parsed.manga.mapNotNull { m ->
            val mapping = mihonUrlToSource(m.url) ?: return@mapNotNull null
            MihonImportChoice(m.url, defaultSearchAlias(m.title), mapping.first, mapping.second)
        }
        importMihonSelection(bytes, choices, MihonImportMode.SHELF_AND_HISTORY)
    }

    private sealed interface OneResult {
        data class Ok(
            val newManga: Int,
            val newChapters: Int,
            val history: Int,
            val coverRestored: Boolean = false,
        ) : OneResult

        data class Skip(val reason: String) : OneResult
    }

    /**
     * 导入单部：书不在书架才入架（拉源站章节），然后按**章节名**回填已读 / 进度。
     *
     * 单部失败（网络/解析）只跳过这一部，不拖垮整批。
     *
     * 名字/封面取值顺序：**用户挑中的新源那本** → 备份里的标题/缩略图。
     * 备份里若自带封面图字节，入架后直接写成自定义封面，连源站封面都不用等。
     */
    private suspend fun importOneMihon(
        m: MihonManga,
        type: SourceType,
        sourceId: String,
        existingIds: Set<String>,
        choice: MihonImportChoice,
        progressPolicy: MihonProgressConflictPolicy = MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER,
    ): OneResult {
        val adapter = adapterResolver(type) ?: return OneResult.Skip("本地未接入该源")
        val mangaId = mangaIdOf(type, sourceId)
        return try {
            var newManga = 0
            var newChapters = 0
            var coverRestored = false
            val localChapters = if (existingIds.contains(mangaId)) repository.chaptersOf(mangaId) else emptyList()
            if (localChapters.isEmpty()) {
                val fetched = adapter.chapters(sourceId)
                if (fetched.isEmpty()) return OneResult.Skip("源站返回空章节列表")
                repository.importFromSource(
                    type = type,
                    manga = SourceManga(
                        sourceId = sourceId,
                        // 名字用**新源**的（用户：导入后的名字应该为替换源的名字）
                        title = choice.pickedTitle ?: m.title,
                        // 封面同理：优先新源封面，其次备份缩略图
                        coverUrl = choice.pickedCover ?: m.thumbnailUrl,
                        author = m.author,
                    ),
                    chapters = fetched,
                    addedAt = if (m.dateAdded > 0) m.dateAdded else System.currentTimeMillis(),
                )
                newManga = 1
                newChapters = fetched.size
            }
            // 备份自带封面图 → 原封不动用这张（覆盖源站封面）
            m.coverBytes?.let { bytes ->
                if (CustomCoverStore.setFromBytes(mangaId, bytes)) coverRestored = true
            }

            val chapters = repository.chaptersOf(mangaId)
            val names = chapters.map { it.name }
            var history = 0
            var bestChapterId: String? = null
            var bestChapterIndex = Int.MIN_VALUE
            var bestLastPageRead = 0L
            var bestLastReadAt = 0L
            var bestIsUnread = false
            var bestAlreadyCounted = false
            val now = System.currentTimeMillis()
            val chaptersToMarkRead = ArrayList<String>()
            for (mc in m.chapters) {
                val idx = matchMihonChapterIndex(mc.chapterNumber, mc.name, names)
                if (idx < 0) continue
                val ch = chapters[idx]
                var markedReadNow = false
                if (mc.read && !ch.read) {
                    chaptersToMarkRead += ch.id
                    history++
                    markedReadNow = true
                }
                if (mc.lastPageRead > 0L) {
                    val candidateUnread = !mc.read
                    val isBetter = bestChapterId == null ||
                        (candidateUnread && !bestIsUnread) ||
                        (
                            candidateUnread == bestIsUnread && (
                                mc.lastReadAt > bestLastReadAt ||
                                    (mc.lastReadAt == bestLastReadAt && ch.index > bestChapterIndex)
                                )
                            )
                    if (isBetter) {
                        bestChapterId = ch.id
                        bestChapterIndex = ch.index
                        bestLastPageRead = mc.lastPageRead
                        bestLastReadAt = mc.lastReadAt
                        bestIsUnread = candidateUnread
                        bestAlreadyCounted = markedReadNow
                    }
                }
            }
            var wroteProgress = false
            if (chaptersToMarkRead.isNotEmpty() || bestChapterId != null) {
                db.transaction {
                    chaptersToMarkRead.forEach { chId ->
                        queries.markChapterReadAt(now, chId)
                    }
                    if (bestChapterId != null) {
                        // CONSTRAINT: 默认不得用当前时间无条件覆盖本机已有阅读进度，仅补齐缺失或在源时间戳严格更新时更新。
                        val existingProgress = queries.selectProgressByManga(mangaId).executeAsOneOrNull()
                        val shouldWrite = when {
                            existingProgress == null -> true
                            progressPolicy == MihonProgressConflictPolicy.OVERWRITE_EXISTING -> true
                            else -> bestLastReadAt > 0L && bestLastReadAt > existingProgress.updatedAt
                        }
                        if (shouldWrite) {
                            val targetUpdatedAt = if (bestLastReadAt > 0L) bestLastReadAt else now
                            queries.upsertProgress(mangaId, bestChapterId, bestLastPageRead, 0L, targetUpdatedAt)
                            wroteProgress = true
                        }
                    }
                }
                if (wroteProgress && !bestAlreadyCounted) history++
            }
            OneResult.Ok(newManga, newChapters, history, coverRestored)
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 用户点「取消导入」→ 必须原样往上抛，不能被下面的通用 catch 吞成
            // 「章节获取失败：StandaloneCoroutine was cancelled」
            throw e
        } catch (e: Exception) {
            OneResult.Skip("章节获取失败：${e.message?.take(60) ?: e::class.simpleName}")
        }
    }

    // ---- 内部工具 ----

    private fun zipSingleEntry(name: String, content: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        }
        return baos.toByteArray()
    }

    /**
     * 取 ZIP 里第一个 `.json` 条目，并对整包压缩体积、条目总数、单条目与跨所有条目（含跳过条目）累计解压体积施加上限。
     */
    internal fun readSingleJson(
        zip: ByteArray,
        maxCompressedBytes: Long = MAX_COMPRESSED_BACKUP_BYTES,
        maxTotalUncompressedBytes: Long = MAX_BACKUP_UNCOMPRESSED_BYTES,
        maxEntryUncompressedBytes: Long = MAX_BACKUP_ENTRY_UNCOMPRESSED_BYTES,
        maxEntries: Int = MAX_BACKUP_ZIP_ENTRIES,
    ): String? {
        if (zip.size.toLong() > maxCompressedBytes) {
            throw BackupFormatException("备份压缩包体积超过安全上限（${(maxCompressedBytes / (1024 * 1024)).coerceAtLeast(1)} MB）")
        }
        var jsonBytes: ByteArray? = null
        var entryCount = 0
        var totalUncompressed = 0L
        val buf = ByteArray(16 * 1024)
        ZipInputStream(zip.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > maxEntries) {
                    throw BackupFormatException("备份压缩包条目数超过安全上限（$maxEntries）")
                }
                if (!entry.isDirectory) {
                    val capture = jsonBytes == null && entry.name.endsWith(".json")
                    val out = if (capture) ByteArrayOutputStream() else null
                    var entryBytes = 0L
                    while (true) {
                        val n = zis.read(buf)
                        if (n < 0) break
                        entryBytes += n
                        totalUncompressed += n
                        if (entryBytes > maxEntryUncompressedBytes) {
                            throw BackupFormatException(
                                "备份条目解压体积超过安全上限（${(maxEntryUncompressedBytes / (1024 * 1024)).coerceAtLeast(1)} MB）",
                            )
                        }
                        if (totalUncompressed > maxTotalUncompressedBytes) {
                            throw BackupFormatException(
                                "备份文件总解压体积超过安全上限（${(maxTotalUncompressedBytes / (1024 * 1024)).coerceAtLeast(1)} MB）",
                            )
                        }
                        out?.write(buf, 0, n)
                    }
                    if (capture && out != null) {
                        jsonBytes = out.toByteArray()
                    }
                }
                entry = zis.nextEntry
            }
        }
        return jsonBytes?.toString(Charsets.UTF_8)
    }

    companion object {
        const val FORMAT_NAME = "gamanga-backup"
        const val FORMAT_VERSION = 1L

        /** ZIP 内的 JSON 条目名。 */
        const val ENTRY_NAME = "backup.json"

        /** 云端最多保留几份（对齐 mihon 的 4 份自动备份）。 */
        const val DEFAULT_KEEP = 4

        /** 覆盖式备份的固定文件名。 */
        const val LATEST_BACKUP_NAME = "gamanga-latest.zip"

        /** 覆盖前保留的上一版。 */
        const val PREV_BACKUP_NAME = "gamanga-prev.zip"

        /** 压缩备份文件读取上限（防大文件 OOM）。 */
        const val MAX_COMPRESSED_BACKUP_BYTES = 32L * 1024L * 1024L

        /** 纯配置 JSON 文件读取上限。 */
        const val MAX_SETTINGS_JSON_BYTES = 4L * 1024L * 1024L

        /** 单备份 ZIP 总解压上限（防 Zip Bomb OOM）。 */
        const val MAX_BACKUP_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L

        /** 单条目解压上限。 */
        const val MAX_BACKUP_ENTRY_UNCOMPRESSED_BYTES = 64L * 1024L * 1024L

        /** 单备份 ZIP 允许的最大条目数。 */
        const val MAX_BACKUP_ZIP_ENTRIES = 64

        /** 双向同步命中 HTTP 412 冲突时的最大重拉重合并次数。 */
        const val MAX_SYNC_CONFLICT_RETRIES = 3

        /** 退出时自动 WebDAV 同步开关（采用 backup. 前缀以允许纯配置 JSON 迁移开关本身）。 */
        const val PREF_AUTO_SYNC_ON_EXIT = "backup.autoSyncWebDavOnExit"

        /** 读取本地备份/配置文件前的有界流校验，避免将超大或恶意文件一次性读入堆内存。 */
        fun readFileBounded(file: File, maxBytes: Long, label: String = "文件"): ByteArray {
            if (!file.isFile) {
                throw BackupFormatException("${label}不存在或不是普通文件")
            }
            val limitMb = (maxBytes / (1024L * 1024L)).coerceAtLeast(1L)
            if (file.length() > maxBytes) {
                throw BackupFormatException("${label}体积超过安全上限（${limitMb} MB）")
            }
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) {
                        throw BackupFormatException("${label}体积超过安全上限（${limitMb} MB）")
                    }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }
}

data class RestoreReport(
    val mangaCount: Int,
    val chapterCount: Int,
    val progressCount: Int,
    val prefsCount: Int,
    val compatibility: BackupCompatibilityInfo = BackupCompatibility.exact(),
)

data class WebDavBackupReport(
    val fileName: String,
    val sizeBytes: Long,
    /** 因超出保留份数被删掉的旧备份名。 */
    val deleted: List<String>
)

data class MihonImportReport(
    val mangaImported: Int,
    val chaptersImported: Int,
    /** 回填了观看历史的章节数（已读/进度）。 */
    val historyRestored: Int,
    val skipped: List<SkippedManga>,
    /** 用备份里自带图片还原的自定义封面数。 */
    val coversRestored: Int = 0,
    /** 本次的导入范围（报告里要写清「只导了书架」还是「书架 + 历史」）。 */
    val mode: MihonImportMode = MihonImportMode.SHELF_ONLY,
)

data class SkippedManga(val title: String, val reason: String)

class BackupFormatException(message: String) : RuntimeException(message)

class BackupUploadException(message: String) : RuntimeException(message)

/** 覆盖式备份的判定结果。 */
enum class BackupDecision {
    /** 可以上传（覆盖云端）。 */
    Overwrite,

    /** 云端比本地新：拒绝上传，避免「反向备份」。 */
    RefuseRemoteNewer,
}

/**
 * 该不该用本地覆盖云端（纯函数，方便单测）。
 *
 * 规则：
 * - `force` → 一律覆盖（用户已确认）；
 * - 云端没有备份 → 直接上传；
 * - 云端时间 **晚于** 本地最后修改时间 + [toleranceMs] → 拒绝（云端更新）。
 *
 * 为什么要容差：WebDAV 的 Last-Modified 只有秒级精度，且本机与服务器时钟有偏差；
 * 不留容差会在「刚备份完马上再备份」时误判成「云端更新」。
 */
internal fun backupDecision(
    localModifiedAt: Long,
    remoteModifiedAt: Long?,
    force: Boolean,
    toleranceMs: Long = 60_000L,
): BackupDecision = when {
    force -> BackupDecision.Overwrite
    remoteModifiedAt == null -> BackupDecision.Overwrite
    remoteModifiedAt > localModifiedAt + toleranceMs -> BackupDecision.RefuseRemoteNewer
    else -> BackupDecision.Overwrite
}

/**
 * 解析 WebDAV 返回的时间。标准是 RFC 1123（`Wed, 21 Oct 2015 07:28:00 GMT`），
 * 少数服务器给 ISO-8601；两种都试，解析不了返回 null（当作「没有云端时间」，不阻断备份）。
 */
internal fun parseHttpDate(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    }.recoverCatching {
        Instant.parse(raw.trim()).toEpochMilli()
    }.getOrNull()
}

/**
 * 本地数据「最后修改时间」：取数据库文件与 `-wal` 的较大者。
 *
 * 为什么看 WAL：SQLDelight 走 WAL 模式，写操作先进 `gamanga.db-wal`，主库文件的 mtime
 * 可能滞后很久——只看主库会把「刚读完一章」判成「本地很旧」，从而误拒上传。
 */
internal fun defaultLocalModifiedAt(): Long {
    val dir = File(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "Gamanga")
    val db = File(dir, "gamanga.db")
    val wal = File(dir, "gamanga.db-wal")
    return maxOf(db.lastModified(), wal.lastModified())
}

/** 云端比本地新，拒绝覆盖（「反向备份」防护）。 */
class BackupRemoteNewerException(
    val remoteModifiedAt: Long,
    val localModifiedAt: Long,
) : RuntimeException(
    "云端备份比本地新（云端 ${fmtBackupTime(remoteModifiedAt)} · 本地 ${fmtBackupTime(localModifiedAt)}），" +
        "已跳过上传以免覆盖更新的数据；确需覆盖请点「强制覆盖」"
)

private fun fmtBackupTime(millis: Long): String =
    DateTimeFormatter.ofPattern("MM-dd HH:mm")
        .format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
