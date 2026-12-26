package app.gamanga.desktop.data.backup

import java.time.format.DateTimeFormatter
import java.time.ZonedDateTime
import java.time.ZoneId
import java.time.Instant
import java.io.File
import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.serialization.json.longOrNull
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.BrowseHistoryStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.WebDavClient
import app.gamanga.desktop.data.WebDavDownloadResult
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.WebDavPutResult
import app.gamanga.desktop.data.WebDavPutStatus
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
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
    private val adapterResolver: (SourceId) -> SourceAdapter? = Sources::of,
    /** 生产数据库文件路径（非空时在恢复或破坏性同步前创建应急快照；测试默认 null）。 */
    private val dbFilePath: Path? = null,
    private val pluginEcosystemProvider: (() -> BackupPluginEcosystemRecord?)? = null,
    private val pluginEcosystemRestorer: ((BackupPluginEcosystemRecord) -> List<BackupPluginMetaRecord>)? = null,
    private val selfHostedProvider: (() -> List<BackupSelfHostedSourceRecord>)? = null,
    private val selfHostedRestorer: ((List<BackupSelfHostedSourceRecord>) -> Unit)? = null,
    private val webdavMountsProvider: (() -> List<BackupWebDavMountRecord>)? = null,
    private val webdavMountsRestorer: ((List<BackupWebDavMountRecord>) -> Unit)? = null,
    private val installedSourceCheck: ((String) -> Boolean)? = null,
) {

    private val queries get() = db.mangaQueries

    @Volatile
    private var lastSyncedGeneration: Long = 0L

    private val webDavSyncEngine: WebDavSyncEngine by lazy {
        WebDavSyncEngine(
            repository = repository,
            dbFilePath = dbFilePath,
            captureLocalSnapshot = { captureLocalSnapshot().withoutLocalDiskData() },
            applySnapshotToDatabase = ::applySnapshotToDatabase,
            resolveLocalModifiedAt = ::resolveLocalModifiedAt,
            encodeArchive = ::zipBackupArchive,
            readArchiveJson = ::readSingleJson,
            onSyncSucceeded = { gen -> lastSyncedGeneration = gen },
        )
    }

    private val mihonImporter: MihonImporter by lazy {
        MihonImporter(
            db = db,
            repository = repository,
            adapterResolver = adapterResolver,
        )
    }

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

        val progressMangaIds = allProgressRows.mapTo(HashSet(allProgressRows.size)) { it.mangaId }

        val mangaRows = allMangaRows.filter { m ->
            val upperSource = m.source.trim().uppercase()
            m.inLibrary != 0L ||
                m.isFavorite != 0L ||
                m.id in progressMangaIds ||
                upperSource == "LOCAL" ||
                upperSource == "WEBDAV" ||
                m.id in tagMangaIds ||
                m.id in catMangaIds ||
                m.id in overrideMangaIds ||
                m.id in aggregateMangaIds ||
                m.id in bookmarkMangaIds
        }
        val memberIds = mangaRows.mapTo(HashSet(mangaRows.size)) { it.id }

        val progressRows = allProgressRows.filter { it.mangaId in memberIds }
        val chapterRows = queries.selectChaptersForBackup().executeAsList().filter { it.mangaId in memberIds }
        val prefRowsWithTs = queries.selectAllPrefsWithUpdatedAt().executeAsList()
            .filterNot { isSensitiveOrDeviceLocalPref(it.key, it.value_) }
        val prefsUpdatedAt = linkedMapOf<String, Long>().apply {
            prefRowsWithTs.forEach { row ->
                if (row.updatedAt > 0L) put(row.key, row.updatedAt)
            }
        }
        val mangaReaderPrefRows = queries.selectAllMangaReaderPrefs().executeAsList()
            .filter { it.mangaId in memberIds }
        val readingTimeRows = queries.selectAllReadingTimes().executeAsList()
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

        val pluginEco = runCatching { pluginEcosystemProvider?.invoke() }.getOrNull()
        val selfHosted = runCatching { selfHostedProvider?.invoke().orEmpty() }.getOrDefault(emptyList())
        val webdavMounts = runCatching { webdavMountsProvider?.invoke().orEmpty() }.getOrDefault(emptyList())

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
                    coverUrl = m.coverUrl?.let(Http::sanitizeUrlForLog),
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
                    readAt = c.readAt,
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
            prefs = prefRowsWithTs.associate { it.key to sanitizeBackupPrefValue(it.key, it.value_) },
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
            mangaReaderPrefs = mangaReaderPrefRows.map { rp ->
                BackupMangaReaderPrefRecord(
                    mangaId = rp.mangaId,
                    mode = rp.mode,
                    direction = rp.direction,
                    zoom = rp.zoom,
                    coverOffset = rp.coverOffset,
                    updatedAt = rp.updatedAt,
                )
            },
            readingTimes = readingTimeRows.map { rt ->
                BackupReadingTimeRecord(day = rt.day, seconds = rt.seconds)
            },
            prefsUpdatedAt = prefsUpdatedAt,
            pluginEcosystem = pluginEco,
            selfHostedSources = selfHosted,
            webdavMounts = webdavMounts,
        )
    }

    suspend fun exportBackup(): ByteArray = withContext(Dispatchers.IO) {
        repository.flushAsyncWrites()
        val snapshot = captureLocalSnapshot()
        zipBackupArchive(snapshot)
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

    /** 从 WebDAV 云端快照单向恢复：排除本机硬盘漫画，保护本机已有本地书库/置顶/浏览历史。 */
    suspend fun restoreCloudBackup(zip: ByteArray, skipDeviceLocalPrefs: Boolean = true): RestoreReport = withContext(Dispatchers.IO) {
        val jsonText = readSingleJson(zip)
            ?: throw BackupFormatException("备份文件里找不到 $ENTRY_NAME（不是 Gaaa漫画 的备份？）")
        val snapshot = parseBackupSnapshotJson(jsonText).withoutLocalDiskData()
        applySnapshotToDatabase(
            snapshot = snapshot,
            skipDeviceLocalPrefs = skipDeviceLocalPrefs,
            applyDeletions = false,
            markDirty = true,
            preserveLocalDiskPrefs = true,
        )
    }

    internal fun applySnapshotToDatabase(
        snapshot: BackupSnapshot,
        skipDeviceLocalPrefs: Boolean,
        applyDeletions: Boolean = false,
        markDirty: Boolean = false,
        preserveLocalDiskPrefs: Boolean = false,
    ): RestoreReport {
        var mangaCount = 0
        var chapterCount = 0
        var progressCount = 0
        var prefsCount = 0
        val appliedPrefKeys = LinkedHashSet<String>()
        val restoreNow = System.currentTimeMillis()
        dbFilePath?.let { dbPath ->
            GamangaDatabaseFactory.preserveAutoBackupBeforeRestore(dbPath, keep = 5)
        }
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
                    val memTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_LIBRARY_MEMBERSHIP to m.id]
                    if (memTomb != null && memTomb.state == 0 && memTomb.updatedAt >= m.addedAt) {
                        continue
                    }
                }
                val cleanCoverUrl = m.coverUrl?.let(Http::sanitizeUrlForLog)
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
            val existingChaptersById = queries.selectChaptersForBackup().executeAsList().associateBy { it.id }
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
                val readTomb = if (applyDeletions) effectiveTombstones[LibraryRepository.SYNC_ENTITY_CHAPTER_READ to c.id] else null
                val localReadAt = existingChaptersById[c.id]?.readAt ?: 0L
                val maxReadAt = maxOf(localReadAt, c.readAt)
                if (readTomb != null && readTomb.updatedAt >= maxReadAt) {
                    queries.forceChapterReadState(
                        isRead = readTomb.state.toLong(),
                        readAt = readTomb.updatedAt,
                        lastOpenedAt = c.lastOpenedAt,
                        pageCount = c.pageCount,
                        id = c.id,
                    )
                } else if (c.isRead || c.lastOpenedAt > 0L || c.pageCount > 0L || c.readAt > 0L) {
                    queries.mergeChapterReadState(
                        isRead = if (c.isRead) 1L else 0L,
                        lastOpenedAt = c.lastOpenedAt,
                        readAt = c.readAt,
                        pageCount = c.pageCount,
                        id = c.id,
                    )
                }
                chapterCount++
            }
            val localDiskMangaIds: Set<String> = if (preserveLocalDiskPrefs) {
                queries.selectAllMangaRows().executeAsList().asSequence()
                    .filter { isLocalDiskManga(it.source, it.sourceMangaId) }
                    .map { it.id }
                    .toHashSet()
            } else {
                emptySet()
            }
            fun isLocalDiskIdInDb(id: String): Boolean = id in localDiskMangaIds || isLocalDiskMangaId(id)

            if (applyDeletions) {
                val globalProgressClearTs = effectiveTombstones[LibraryRepository.SYNC_ENTITY_PROGRESS to "*"]
                    ?.takeIf { it.state == 0 }?.updatedAt ?: 0L
                for (existingProg in queries.selectAllProgress().executeAsList()) {
                    if (preserveLocalDiskPrefs && isLocalDiskIdInDb(existingProg.mangaId)) continue
                    val progTombTs = effectiveTombstones[LibraryRepository.SYNC_ENTITY_PROGRESS to existingProg.mangaId]
                        ?.takeIf { it.state == 0 }?.updatedAt ?: 0L
                    val deleteTs = maxOf(globalProgressClearTs, progTombTs)
                    if (deleteTs > 0L && deleteTs >= existingProg.updatedAt) {
                        queries.deleteProgressByManga(existingProg.mangaId)
                    }
                }
                for (existingManga in queries.selectAllMangaRows().executeAsList()) {
                    if (preserveLocalDiskPrefs && existingManga.id in localDiskMangaIds) continue
                    val memTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_LIBRARY_MEMBERSHIP to existingManga.id]
                    if (memTomb != null && memTomb.state == 0 && memTomb.updatedAt >= existingManga.addedAt) {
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
            val activeMangaIds = queries.selectAllMangaIds().executeAsList().toHashSet()
            for (p in snapshot.progress) {
                if (p.mangaId !in activeMangaIds) continue
                if (applyDeletions) {
                    val globalProgressClearTs = effectiveTombstones[LibraryRepository.SYNC_ENTITY_PROGRESS to "*"]
                        ?.takeIf { it.state == 0 }?.updatedAt ?: 0L
                    val progTombTs = effectiveTombstones[LibraryRepository.SYNC_ENTITY_PROGRESS to p.mangaId]
                        ?.takeIf { it.state == 0 }?.updatedAt ?: 0L
                    val deleteTs = maxOf(globalProgressClearTs, progTombTs)
                    if (deleteTs > 0L && deleteTs >= p.updatedAt) continue
                }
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
                if (!applyDeletions) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_PROGRESS, p.mangaId)
                }
                progressCount++
            }
            val categoryIdRemap = hashMapOf<String, String>()
            for (cat in snapshot.categories) {
                val trimmedName = cat.name.trim()
                if (trimmedName.isEmpty()) continue
                if (applyDeletions) {
                    val catTombTs = listOfNotNull(
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_CATEGORY to cat.id]?.takeIf { it.state == 0 }?.updatedAt,
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_CATEGORY to "name:$trimmedName"]?.takeIf { it.state == 0 }?.updatedAt,
                    ).maxOrNull()
                    if (catTombTs != null && catTombTs >= cat.createdAt) continue
                }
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
                if (!applyDeletions) {
                    val resolved = categoryIdRemap[cat.id] ?: cat.id
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_CATEGORY, resolved)
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_CATEGORY, "name:$trimmedName")
                }
            }
            if (applyDeletions) {
                for (existingCat in queries.selectAllCategories().executeAsList()) {
                    val catTombTs = listOfNotNull(
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_CATEGORY to existingCat.id]?.takeIf { it.state == 0 }?.updatedAt,
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_CATEGORY to "name:${existingCat.name.trim()}"]?.takeIf { it.state == 0 }?.updatedAt,
                    ).maxOrNull()
                    val catActiveTs = listOfNotNull(
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_CATEGORY to existingCat.id]?.takeIf { it.state == 1 }?.updatedAt,
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_CATEGORY to "name:${existingCat.name.trim()}"]?.takeIf { it.state == 1 }?.updatedAt,
                    ).maxOrNull() ?: 0L
                    if (catTombTs != null && catTombTs >= existingCat.createdAt && catTombTs >= catActiveTs) {
                        queries.deleteMangaCategoryByCategory(existingCat.id)
                        queries.deleteCategory(existingCat.id)
                    }
                }
            }
            val currentCategories = queries.selectAllCategories().executeAsList()
            val validCategoryIds = currentCategories.mapTo(HashSet()) { it.id }
            val categoryNameById = currentCategories.associate { it.id to it.name.trim() }
            for (mc in snapshot.mangaCategories) {
                if (mc.mangaId !in activeMangaIds) continue
                val resolvedCategoryId = categoryIdRemap[mc.categoryId] ?: mc.categoryId
                // CONSTRAINT: 坏备份或空名分类被跳过时可能产生无效 categoryId，必须在 PRAGMA foreign_keys = ON 下提前过滤以免事务回滚。
                if (resolvedCategoryId !in validCategoryIds) continue
                val catName = categoryNameById[resolvedCategoryId]
                if (applyDeletions) {
                    val nameTomb = catName?.let {
                        effectiveTombstones[LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY to LibraryRepository.mangaCategoryTombstoneKey(mc.mangaId, it)]
                    }
                    val idTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY to "${mc.mangaId}|$resolvedCategoryId"]
                    val linkTomb = when {
                        nameTomb != null && idTomb != null -> if (nameTomb.updatedAt >= idTomb.updatedAt) nameTomb else idTomb
                        else -> nameTomb ?: idTomb
                    }
                    if (linkTomb != null && linkTomb.state == 0) continue
                }
                queries.insertMangaCategory(mc.mangaId, resolvedCategoryId)
                if (!applyDeletions && catName != null) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY, LibraryRepository.mangaCategoryTombstoneKey(mc.mangaId, catName))
                }
            }
            if (applyDeletions) {
                for (existingLink in queries.selectAllMangaCategories().executeAsList()) {
                    val catName = categoryNameById[existingLink.categoryId] ?: continue
                    val nameTomb = effectiveTombstones[
                        LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY to
                            LibraryRepository.mangaCategoryTombstoneKey(existingLink.mangaId, catName),
                    ]
                    val idTomb = effectiveTombstones[
                        LibraryRepository.SYNC_ENTITY_MANGA_CATEGORY to "${existingLink.mangaId}|${existingLink.categoryId}",
                    ]
                    val linkTomb = when {
                        nameTomb != null && idTomb != null -> if (nameTomb.updatedAt >= idTomb.updatedAt) nameTomb else idTomb
                        else -> nameTomb ?: idTomb
                    }
                    if (linkTomb != null && linkTomb.state == 0) {
                        queries.deleteMangaCategory(existingLink.mangaId, existingLink.categoryId)
                    }
                }
            }
            for (bm in snapshot.bookmarks) {
                if (bm.mangaId !in activeMangaIds) continue
                if (applyDeletions) {
                    val coordTomb = effectiveTombstones[
                        LibraryRepository.SYNC_ENTITY_BOOKMARK to
                            LibraryRepository.bookmarkTombstoneKey(bm.mangaId, bm.chapterId, bm.page),
                    ]
                    val idTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_BOOKMARK to bm.id]
                    val bmTomb = when {
                        coordTomb != null && idTomb != null -> if (coordTomb.updatedAt >= idTomb.updatedAt) coordTomb else idTomb
                        else -> coordTomb ?: idTomb
                    }
                    if (bmTomb != null && bmTomb.state == 0 && bmTomb.updatedAt >= bm.createdAt) continue
                }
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
                if (!applyDeletions) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_BOOKMARK, existing?.id ?: bm.id)
                    markRestoredActive(
                        LibraryRepository.SYNC_ENTITY_BOOKMARK,
                        LibraryRepository.bookmarkTombstoneKey(bm.mangaId, bm.chapterId, bm.page),
                    )
                }
            }
            if (applyDeletions) {
                for (existingBm in queries.selectAllBookmarks().executeAsList()) {
                    val coordTomb = effectiveTombstones[
                        LibraryRepository.SYNC_ENTITY_BOOKMARK to
                            LibraryRepository.bookmarkTombstoneKey(existingBm.mangaId, existingBm.chapterId, existingBm.page),
                    ]
                    val idTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_BOOKMARK to existingBm.id]
                    val bmTomb = when {
                        coordTomb != null && idTomb != null -> if (coordTomb.updatedAt >= idTomb.updatedAt) coordTomb else idTomb
                        else -> coordTomb ?: idTomb
                    }
                    if (bmTomb != null && bmTomb.state == 0 && bmTomb.updatedAt >= existingBm.createdAt) {
                        queries.deleteBookmarkById(existingBm.id)
                    }
                }
            }
            for (ov in snapshot.metaOverrides) {
                if (ov.mangaId !in activeMangaIds) continue
                if (applyDeletions) {
                    val ovTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_META_OVERRIDE to ov.mangaId]
                    if (ovTomb != null && ovTomb.state == 0 && ovTomb.updatedAt >= ov.updatedAt) continue
                }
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
                if (!applyDeletions) {
                    markRestoredActive(LibraryRepository.SYNC_ENTITY_META_OVERRIDE, ov.mangaId)
                }
            }
            if (applyDeletions) {
                for (existingOv in queries.selectAllMangaMetaOverrides().executeAsList()) {
                    val ovTomb = effectiveTombstones[LibraryRepository.SYNC_ENTITY_META_OVERRIDE to existingOv.mangaId]
                    if (ovTomb != null && ovTomb.state == 0 && ovTomb.updatedAt >= existingOv.updatedAt) {
                        queries.deleteMangaMetaOverride(existingOv.mangaId)
                    }
                }
            }
            for (agg in snapshot.localAggregateBooks) {
                if (agg.mangaId !in activeMangaIds) continue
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
            if (applyDeletions && !preserveLocalDiskPrefs) {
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
            if (applyDeletions) {
                val statsClearTs = effectiveTombstones[LibraryRepository.SYNC_ENTITY_READING_STATS_CLEAR to "global"]
                    ?.takeIf { it.state == 0 }?.updatedAt ?: 0L
                if (statsClearTs > 0L) {
                    val clearDay = java.time.Instant.ofEpochMilli(statsClearTs)
                        .atZone(java.time.ZoneId.systemDefault())
                        .toLocalDate()
                        .toString()
                    val staleLogs = queries.selectAllDailyReadingLogs().executeAsList()
                        .filter { maxOf(it.updatedAt, it.lastReadAt) in 1L..statsClearTs }
                    val hasStaleReadingTimes = queries.selectAllReadingTimes().executeAsList()
                        .any { it.day <= clearDay }
                    if (staleLogs.isNotEmpty() || hasStaleReadingTimes) {
                        queries.deleteAllDailyReadingLogs()
                        queries.deleteReadingDays()
                    }
                }
            }
            if (snapshot.dailyReadingLogs.isNotEmpty()) {
                val statsClearTs = if (applyDeletions) {
                    effectiveTombstones[LibraryRepository.SYNC_ENTITY_READING_STATS_CLEAR to "global"]
                        ?.takeIf { it.state == 0 }?.updatedAt ?: 0L
                } else {
                    0L
                }
                val touchedDays = linkedSetOf<String>()
                for (log in snapshot.dailyReadingLogs) {
                    if (log.day.isBlank() || log.mangaId.isBlank()) continue
                    if (statsClearTs > 0L && maxOf(log.updatedAt, log.lastReadAt) in 1L..statsClearTs) continue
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
            if (snapshot.readingTimes.isNotEmpty()) {
                for (rt in snapshot.readingTimes) {
                    if (rt.day.isBlank() || rt.seconds <= 0L) continue
                    queries.ensureReadingDay(rt.day)
                    queries.mergeReadingSecondsOfDay(rt.seconds, rt.day)
                }
            }
            val currentReaderPrefsById = queries.selectAllMangaReaderPrefs().executeAsList().associateBy { it.mangaId }
            val currentMangaIdsForReader = queries.selectAllMangaIds().executeAsList().toHashSet()
            for (rp in snapshot.mangaReaderPrefs) {
                if (rp.mangaId !in currentMangaIdsForReader) continue
                val existing = currentReaderPrefsById[rp.mangaId]
                if (existing != null && existing.updatedAt >= rp.updatedAt) continue
                queries.upsertMangaReaderPref(
                    mangaId = rp.mangaId,
                    mode = rp.mode,
                    direction = rp.direction,
                    zoom = rp.zoom,
                    coverOffset = rp.coverOffset,
                    updatedAt = rp.updatedAt,
                )
            }
            for ((key, value) in snapshot.prefs) {
                if (skipDeviceLocalPrefs && isSensitiveOrDeviceLocalPref(key, value)) continue
                val effectiveValue = when {
                    key == app.gamanga.desktop.data.PREF_TAG_ORDER ->
                        remapTagOrderPrefValue(value, tagIdRemap, validTagIds).joinToString(",")
                    preserveLocalDiskPrefs && key == LibraryRepository.PREF_PINNED -> {
                        val localPinned = splitCsvPref(queries.selectPref(key).executeAsOneOrNull())
                            .filter(::isLocalDiskIdInDb)
                        val remotePinned = splitCsvPref(value).filterNot(::isLocalDiskIdInDb)
                        (localPinned + remotePinned).distinct().joinToString(",")
                    }
                    preserveLocalDiskPrefs && key == LibraryRepository.PREF_BROWSE_HISTORY -> {
                        val localEntries = BrowseHistoryStore.decode(queries.selectPref(key).executeAsOneOrNull())
                            .filter { isLocalDiskManga(it.source.raw, it.sourceMangaId) }
                        val remoteEntries = BrowseHistoryStore.decode(value)
                            .filterNot { isLocalDiskManga(it.source.raw, it.sourceMangaId) }
                        BrowseHistoryStore.encode(BrowseHistoryStore.mergeEntries(localEntries, remoteEntries))
                    }
                    else -> sanitizeBackupPrefValue(key, value)
                }
                val ts = snapshot.prefsUpdatedAt[key]?.takeIf { it > 0L } ?: restoreNow
                queries.upsertPrefWithTimestamp(key, effectiveValue, ts)
                appliedPrefKeys += key
                prefsCount++
            }
        }
        val missingPlugins = snapshot.pluginEcosystem?.let { eco ->
            runCatching { pluginEcosystemRestorer?.invoke(eco).orEmpty() }.getOrDefault(emptyList())
        }.orEmpty()
        if (snapshot.selfHostedSources.isNotEmpty()) {
            runCatching { selfHostedRestorer?.invoke(snapshot.selfHostedSources) }
        }
        if (snapshot.webdavMounts.isNotEmpty()) {
            runCatching { webdavMountsRestorer?.invoke(snapshot.webdavMounts) }
        }
        val compatibility = BackupCompatibility.evaluateSnapshot(
            snapshot = snapshot,
            installedSourceCheck = installedSourceCheck,
        )
        if (markDirty) {
            repository.markSyncDataDirty()
        }
        repository.reloadAfterRestore(changedPrefKeys = appliedPrefKeys)
        return RestoreReport(mangaCount, chapterCount, progressCount, prefsCount, compatibility, missingPlugins)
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
    ): WebDavBackupReport = webDavSyncEngine.backupToWebDav(
        client = client,
        keep = keep,
        force = force,
        localModifiedAt = localModifiedAt,
    )

    suspend fun syncWithWebDav(client: WebDavClient): WebDavSyncReport =
        webDavSyncEngine.syncWithWebDav(client)

    internal suspend fun syncWithTransport(transport: WebDavSyncTransport): WebDavSyncReport =
        webDavSyncEngine.syncWithTransport(transport)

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

    // ---- Mihon / Tachiyomi 备份导入（委托 MihonImporter） ----

    suspend fun previewMihonImport(bytes: ByteArray): MihonImportPreview =
        mihonImporter.preview(bytes)

    suspend fun searchMihonCandidates(
        alias: String,
        originalTitle: String = alias,
        types: List<SourceId> = Sources.all().map { it.id },
        limit: Int = 12,
    ): List<MihonCandidate> =
        mihonImporter.searchCandidates(alias, originalTitle, types, limit)

    fun searchMihonCandidatesStreaming(
        alias: String,
        originalTitle: String = alias,
        types: List<SourceId> = Sources.all().map { it.id },
        perSourceTimeoutMs: Long = 15_000,
    ): Flow<MihonCandidate> =
        mihonImporter.searchCandidatesStreaming(alias, originalTitle, types, perSourceTimeoutMs)

    suspend fun importMihonSelection(
        preview: MihonImportPreview,
        choices: List<MihonImportChoice>,
        mode: MihonImportMode = MihonImportMode.SHELF_ONLY,
        progressPolicy: MihonProgressConflictPolicy = MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER,
        onProgress: (MihonImportProgress) -> Unit = {},
    ): MihonImportReport {
        val parsed = preview.parsed ?: throw BackupFormatException("预览缓存已失效，请重新选择备份文件")
        return mihonImporter.importSelection(parsed, choices, mode, progressPolicy, onProgress)
    }

    suspend fun importMihonSelection(
        bytes: ByteArray,
        choices: List<MihonImportChoice>,
        mode: MihonImportMode = MihonImportMode.SHELF_ONLY,
        progressPolicy: MihonProgressConflictPolicy = MihonProgressConflictPolicy.KEEP_EXISTING_OR_NEWER,
        onProgress: (MihonImportProgress) -> Unit = {},
    ): MihonImportReport = withContext(Dispatchers.IO) {
        val parsed = parseMihonBackup(bytes)
        mihonImporter.importSelection(parsed, choices, mode, progressPolicy, onProgress)
    }

    suspend fun importMihonBackup(bytes: ByteArray): MihonImportReport = withContext(Dispatchers.IO) {
        val parsed = parseMihonBackup(bytes)
        val choices = parsed.manga.mapNotNull { m ->
            val mapping = mihonUrlToSource(m.url) ?: return@mapNotNull null
            MihonImportChoice(m.url, defaultSearchAlias(m.title), mapping.first, mapping.second, entryKey = m.entryKey)
        }
        mihonImporter.importSelection(parsed, choices, MihonImportMode.SHELF_AND_HISTORY)
    }

    // ---- 内部工具 ----

    private fun zipBackupArchive(snapshot: BackupSnapshot): ByteArray {
        val backupBytes = encodeBackupSnapshotJson(snapshot)
        val sha256Hex = sha256Hex(backupBytes)
        val manifestObj = buildJsonObject {
            put("format", FORMAT_NAME)
            put("formatVersion", snapshot.version)
            put("dbSchemaVersion", DB_SCHEMA_VERSION)
            put("minCompatibleVersion", snapshot.minCompatibleVersion)
            put("appVersion", snapshot.sourceAppVersion ?: app.gamanga.desktop.core.AppVersion.VERSION)
            put("createdAt", snapshot.createdAt)
            put("backupSha256", sha256Hex)
            put("counts", buildJsonObject {
                put("manga", snapshot.manga.size)
                put("chapters", snapshot.chapters.size)
                put("progress", snapshot.progress.size)
                put("categories", snapshot.categories.size)
                put("bookmarks", snapshot.bookmarks.size)
                put("tags", snapshot.tags.size)
                put("prefs", snapshot.prefs.size)
                put("mangaReaderPrefs", snapshot.mangaReaderPrefs.size)
                put("readingTimes", snapshot.readingTimes.size)
                put("syncTombstones", snapshot.syncTombstones.size)
            })
            putJsonArray("capabilities") {
                snapshot.capabilities.distinct().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
        }
        val manifestBytes = Json.encodeToString(JsonElement.serializer(), manifestObj).toByteArray(Charsets.UTF_8)
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry(ENTRY_NAME))
            zip.write(backupBytes)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY_NAME))
            zip.write(manifestBytes)
            zip.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun isSafeZipEntryName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.startsWith('/') || name.startsWith('\\')) return false
        if (name.contains(':')) return false
        val segments = name.split('/', '\\')
        return segments.none { it == ".." }
    }

    /**
     * 读取备份 ZIP 中的 `backup.json` 与可选的 `manifest.json`，
     * 强制校验路径安全、体积/条目上限及 SHA-256 完整性（兼容不含 manifest 的历史备份）。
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
        var backupBytes: ByteArray? = null
        var manifestBytes: ByteArray? = null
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
                val entryName = entry.name
                if (!isSafeZipEntryName(entryName)) {
                    throw BackupFormatException("备份压缩包包含非法条目路径：$entryName")
                }
                if (!entry.isDirectory) {
                    val isManifest = entryName.equals(MANIFEST_ENTRY_NAME, ignoreCase = true)
                    val isTargetBackup = backupBytes == null && (
                        entryName.equals(ENTRY_NAME, ignoreCase = true) ||
                            (!isManifest && entryName.endsWith(".json", ignoreCase = true))
                        )
                    val capture = isManifest || isTargetBackup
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
                    if (isManifest && out != null) {
                        manifestBytes = out.toByteArray()
                    } else if (isTargetBackup && out != null) {
                        backupBytes = out.toByteArray()
                    }
                }
                entry = zis.nextEntry
            }
        }
        val payload = backupBytes ?: return null
        val rawManifest = manifestBytes?.toString(Charsets.UTF_8)
        if (!rawManifest.isNullOrBlank()) {
            val manifestObj = try {
                Json.parseToJsonElement(rawManifest).jsonObject
            } catch (e: Exception) {
                throw BackupFormatException("备份清单 manifest.json 损坏：${e.message?.take(60)}")
            }
            val expectedHash = manifestObj["backupSha256"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            if (!expectedHash.isNullOrEmpty()) {
                val actualHash = sha256Hex(payload).lowercase()
                if (actualHash != expectedHash) {
                    throw BackupFormatException("备份完整性校验失败（SHA-256 不匹配，文件可能已被篡改或损坏）")
                }
            }
            val minCompat = manifestObj["minCompatibleVersion"]?.jsonPrimitive?.longOrNull
            if (minCompat != null && minCompat > FORMAT_VERSION) {
                throw BackupFormatException("备份清单版本过新且不兼容（最低需要 v$minCompat），请先升级应用")
            }
        }
        return payload.toString(Charsets.UTF_8)
    }

    companion object {
        const val FORMAT_NAME = "gamanga-backup"
        const val FORMAT_VERSION = 1L

        /** ZIP 内的 JSON 条目名。 */
        const val ENTRY_NAME = "backup.json"

        /** ZIP 内的清单条目名。 */
        const val MANIFEST_ENTRY_NAME = "manifest.json"

        /** 当前对应的数据库 Schema 版本。 */
        const val DB_SCHEMA_VERSION = 19L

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
    val missingPlugins: List<BackupPluginMetaRecord> = emptyList(),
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
