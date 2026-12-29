package app.gamanga.desktop.data

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import app.cash.sqldelight.coroutines.mapToOneOrNull
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.db.GamangaDatabaseFactory
import app.gamanga.desktop.core.stats.MangaReadingDetail
import app.gamanga.desktop.core.stats.PeriodReadingReport
import app.gamanga.desktop.core.stats.StatsChartBucket
import app.gamanga.desktop.core.stats.StatsSourceScope
import app.gamanga.desktop.core.stats.StatsTimeRange
import app.gamanga.desktop.core.stats.computeStreakDays
import app.gamanga.desktop.core.stats.daysBetweenInclusive
import app.gamanga.desktop.core.stats.formatDayChineseWeekday
import app.gamanga.desktop.core.stats.formatDayShort
import app.gamanga.desktop.data.backup.refreshRuntimeStores
import app.gamanga.desktop.db.MangaQueries
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.model.AntiMoireMode
import app.gamanga.desktop.model.Chapter
import app.gamanga.desktop.model.HistoryEntry
import app.gamanga.desktop.model.MangaCategory
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.MangaTag
import app.gamanga.desktop.model.SmartCollection
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderDirection
import app.gamanga.desktop.model.ReaderMode
import app.gamanga.desktop.model.ReaderRotation
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ReadingProgress
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.model.UpdateFeedEntry
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * M1 本地数据层：书架持久化 Repository。
 *
 * 读路径 = SQLDelight Flow → StateFlow（UI collectAsState）；
 * 写路径 = 同步 query（在调用方自己的 IO 调度里跑）。
 *
 * 种子数据：[seedDemoData] 能造 6 本示例漫画 + 章节 + 1 条阅读进度，
 * **只给测试当夹具用**，生产启动不调用（首启/清空后书架必须是真空的）。
 */
/** 仓库偏好批量变更或恢复后的运行期重载订阅接口。 */
fun interface PrefsReloadListener {
    fun onPrefsChanged(repository: LibraryRepository, changedKeys: Set<String>?)
}

class LibraryRepository(private val db: GamangaDatabase) {

    private val queries: MangaQueries = db.mangaQueries
    // CONSTRAINT: 兜底异步写库/流订阅异常，避免退出竞态或测试关闭内存库时将未捕获异常泄漏到全局 Handler。
    private val asyncErrorHandler = CoroutineExceptionHandler { _, t ->
        AppLog.w("LibraryRepository", "异步库操作失败: ${t.message}")
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + asyncErrorHandler)

    /**
     * 写库专用单线程作用域（prefs/progress 的异步写）。
     * 单线程 = 提交顺序即执行顺序；daemon 线程不阻退出。
     */
    private val writeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "db-write").apply { isDaemon = true }
    }
    private val writeScope = CoroutineScope(
        writeExecutor.asCoroutineDispatcher() + SupervisorJob() + asyncErrorHandler
    )

    private val syncDataGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val prefsReloadListenersLock = Any()
    private val prefsReloadListeners = ArrayList<java.lang.ref.WeakReference<PrefsReloadListener>>()

    fun currentSyncGeneration(): Long = syncDataGeneration.get()

    fun markSyncDataDirty() {
        syncDataGeneration.incrementAndGet()
    }

    /**
     * 以弱引用注册运行期偏好重载监听；调用方自身持有 listener 强引用以保证生命周期对齐，
     * 实例被回收后自动清理，避免单测或局部实例泄漏。
     */
    fun registerPrefsReloadListener(listener: PrefsReloadListener) {
        synchronized(prefsReloadListenersLock) {
            prefsReloadListeners.removeIf { it.get() == null || it.get() === listener }
            prefsReloadListeners += java.lang.ref.WeakReference(listener)
        }
    }

    fun unregisterPrefsReloadListener(listener: PrefsReloadListener) {
        synchronized(prefsReloadListenersLock) {
            prefsReloadListeners.removeIf { it.get() == null || it.get() === listener }
        }
    }

    /** 通知绑定到本仓库的运行期服务按变更键集合刷新内存态（null 表示全量重载）。 */
    fun notifyPrefsReloaded(changedKeys: Set<String>? = null) {
        if (changedKeys != null && changedKeys.isEmpty()) return
        val active = synchronized(prefsReloadListenersLock) {
            val live = ArrayList<PrefsReloadListener>(prefsReloadListeners.size)
            val iter = prefsReloadListeners.iterator()
            while (iter.hasNext()) {
                val ref = iter.next().get()
                if (ref == null) {
                    iter.remove()
                } else {
                    live += ref
                }
            }
            live
        }
        active.forEach { listener ->
            runCatching { listener.onPrefsChanged(this, changedKeys) }
                .onFailure { err ->
                    AppLog.w("LibraryRepository", "运行期偏好重载回调失败: ${err.message}")
                }
        }
    }

    /** 书架条目（封面占位色随行返回，M3 有真实封面后改用 coverUrl）。 */
    data class LibraryItem(
        val entry: MangaEntry,
        val unreadCount: Long,
        val coverColorArgb: Long,
        /** 置顶条目排网格最前，封面左上角有角标。 */
        val pinned: Boolean = false
    )

    /** 最近阅读（书架底部条）。 */
    data class RecentReading(
        val mangaTitle: String,
        val chapterName: String,
        val percent: Int
    )

    /**
     * 置顶 id 列表（按置顶先后排序）。
     *
     * 走 appPrefs 而不是给 manga 加列：历史原因是 schema 迁移窗口期
     * [app.gamanga.desktop.core.db] 的完整性校验会把「缺表/缺列」的库判成残缺库
     * 直接清空重建——书架会被吃掉（该风险已由 GamangaDatabaseFactory 的迁移
     * 梯子消除，见 STEPS 的规矩；置顶仍留在 prefs，只是展示顺序，没必要搬）。
     */
    /** 置顶 id 列表（按置顶先后排序）。 */
    private val pinnedIds = MutableStateFlow(readPinnedIds())

    /** 用户自定义元数据覆写（独立于扫描与 ComicInfo.xml，重扫不覆盖）。 */
    data class MangaMetaOverride(
        val mangaId: String,
        val customTitle: String?,
        val customAuthor: String?,
        val customDescription: String?,
        val customYear: Int?,
        val updatedAt: Long,
    )

    val metaOverrides: StateFlow<Map<String, MangaMetaOverride>> =
        queries.selectAllMangaMetaOverrides()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                rows.associate { row ->
                    row.mangaId to MangaMetaOverride(
                        mangaId = row.mangaId,
                        customTitle = row.customTitle,
                        customAuthor = row.customAuthor,
                        customDescription = row.customDescription,
                        customYear = row.customYear?.toInt(),
                        updatedAt = row.updatedAt,
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * **库里所有 manga 行**的主键集合（不区分 `inLibrary`）。
     *
     * 专门给「下载缓存的孤儿清理」用：
     * 下载行有 `FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE`，
     * 所以「下载该不该留」的判据应该是**这一行 manga 还在不在库里**，
     * 而**不是**「它在不在书架上」。
     *
     * 上一版用的是 [libraryItems]（`inLibrary = 1`）→ 用户「移出书架」（软移出，只翻标志位）
     * 之后，这本书立刻被判成孤儿，下载行 + 磁盘目录 + 内存镜像被一起清掉，
     * 用户看到的就是「移除书架后下载页这本漫画完全消失了」。
     *
     * **初始值是 `null` 而不是 `emptySet()`**：第一次查库回来之前 `emptySet()` 会被下游
     * 当成「库里一本书都没有」，把全部下载缓存当孤儿清掉。`null` = 还没读到，别动手。
     */
    val allMangaIds: StateFlow<Set<String>?> =
        queries.selectAllMangaIds()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows -> rows.toSet() }
            .stateIn(scope, SharingStarted.Eagerly, null)

    /** 同步读取库内全量漫画元数据快照，供封面回收等需要避免异步流滞后的路径使用。 */
    fun mangaMetadataSnapshot(): Map<String, MangaEntry> =
        queries.selectMangaMetadata().executeAsList().associate { row ->
            val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
            row.id to MangaEntry(row.id, row.title, src, row.sourceMangaId, row.coverUrl, row.author)
        }

    /** 下载封面与详情元数据，包括已移出书架但仍保留下载的漫画。 */
    val mangaMetadata: StateFlow<Map<String, MangaEntry>> = queries.selectMangaMetadata()
        .asFlow().mapToList(Dispatchers.IO)
        .map { rows ->
            rows.associate { row ->
                val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
                row.id to MangaEntry(row.id, row.title, src, row.sourceMangaId, row.coverUrl, row.author)
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** 书架条目（置顶在前，其次按加入时间倒序——来自 SQL 的原序）。 */
    val libraryItems: StateFlow<List<LibraryItem>> =
        combine(
            queries.selectLibraryWithUnread()
                .asFlow()
                .mapToList(Dispatchers.IO),
            pinnedIds
        ) { rows, pinned -> rows to pinned }
            .map { (rows, pinned) ->
                sortByPinned(rows, pinned) { it.id }.map { row ->
                    val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
                    LibraryItem(
                        entry = MangaEntry(
                            id = row.id,
                            title = row.title,
                            source = src,
                            sourceMangaId = row.sourceMangaId,
                            coverUrl = row.coverUrl,
                            author = row.author
                        ),
                        unreadCount = row.unreadCount,
                        coverColorArgb = row.coverColorHex?.toLongOrNull(16)
                            ?: DEFAULT_COVER_COLOR,
                        pinned = pinned.contains(row.id)
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val recentReading: StateFlow<RecentReading?> =
        queries.selectRecentProgress()
            .asFlow()
            .mapToOneOrNull(Dispatchers.IO)
            .map { row ->
                row?.let {
                    val percent = if (it.totalPages > 0L) {
                        ((it.page + 1) * 100 / it.totalPages).toInt()
                    } else 0
                    RecentReading(it.mangaTitle, it.chapterName, percent)
                }
            }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), null)

    /** 书架条目：在 [LibraryItem] 基础上附加阅读进度。 */
    data class ShelfItem(
        val entry: MangaEntry,
        val unreadCount: Long,
        val coverColorArgb: Long,
        val pinned: Boolean,
        /** 读到的章节序号（0-based）；null = 没读过。 */
        val chapterIndex: Int?,
        /** 读到的章节名（源站原始名，可能很长）。 */
        val chapterName: String?,
        /** 整本进度百分比 0~100；0 = 没读过。 */
        val percent: Int,
        /** 最近阅读时间戳；0 = 没读过。「继续阅读」按它倒序取前 4。 */
        val lastReadAt: Long,
        /** 是否已收藏（❤，与 inLibrary 双向解耦）。 */
        val isFavorite: Boolean = false,
        /** 关联的 Bangumi 条目 ID（供后续评论/进度同步复用）。 */
        val bangumiSubjectId: Int? = null,
        /** 章节总数（供智能合集准确判定「已读完」）。 */
        val chapterCount: Int = 0,
    ) {
        /** 卡片第二行左侧文案：「第 12 话」，没读过给「未读」。 */
        val chapterLabel: String
            get() = chapterIndex?.let { "第 ${it + 1} 话" } ?: "未读"
    }

    /** 书架（置顶在前，其次按加入时间倒序），带阅读进度。 */
    val shelfItems: StateFlow<List<ShelfItem>> =
        combine(
            queries.selectShelfWithProgress()
                .asFlow()
                .mapToList(Dispatchers.IO),
            pinnedIds
        ) { rows, pinned -> rows to pinned }
            .map { (rows, pinned) ->
                sortByPinned(rows, pinned) { it.id }.map { row ->
                    val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
                    val total = row.progressTotalPages ?: 0L
                    val page = row.progressPage ?: 0L
                    ShelfItem(
                        entry = MangaEntry(
                            id = row.id,
                            title = row.title,
                            source = src,
                            sourceMangaId = row.sourceMangaId,
                            coverUrl = row.coverUrl,
                            author = row.author,
                        ),
                        unreadCount = row.unreadCount,
                        coverColorArgb = row.coverColorHex?.toLongOrNull(16) ?: DEFAULT_COVER_COLOR,
                        pinned = pinned.contains(row.id),
                        chapterIndex = row.progressChapterIndex?.toInt(),
                        chapterName = row.progressChapterName,
                        // totalPages = 0 说明进度行存在但页数未知（老数据），按 0% 显示而不是除零
                        percent = if (total > 0L) ((page + 1) * 100 / total).toInt().coerceIn(0, 100) else 0,
                        lastReadAt = row.progressUpdatedAt ?: 0L,
                        isFavorite = row.isFavorite != 0L,
                        bangumiSubjectId = row.bangumiSubjectId?.toInt(),
                        chapterCount = row.chapterCount.toInt(),
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** 独立「收藏」视图列表（严格按 isFavorite = 1 过滤，与 inLibrary 双向解耦）。 */
    val favoriteItems: StateFlow<List<ShelfItem>> =
        combine(
            queries.selectFavoritesWithProgress()
                .asFlow()
                .mapToList(Dispatchers.IO),
            pinnedIds
        ) { rows, pinned -> rows to pinned }
            .map { (rows, pinned) ->
                sortByPinned(rows, pinned) { it.id }.map { row ->
                    val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
                    val total = row.progressTotalPages ?: 0L
                    val page = row.progressPage ?: 0L
                    ShelfItem(
                        entry = MangaEntry(
                            id = row.id,
                            title = row.title,
                            source = src,
                            sourceMangaId = row.sourceMangaId,
                            coverUrl = row.coverUrl,
                            author = row.author,
                        ),
                        unreadCount = row.unreadCount,
                        coverColorArgb = row.coverColorHex?.toLongOrNull(16) ?: DEFAULT_COVER_COLOR,
                        pinned = pinned.contains(row.id),
                        chapterIndex = row.progressChapterIndex?.toInt(),
                        chapterName = row.progressChapterName,
                        percent = if (total > 0L) ((page + 1) * 100 / total).toInt().coerceIn(0, 100) else 0,
                        lastReadAt = row.progressUpdatedAt ?: 0L,
                        isFavorite = true,
                        bangumiSubjectId = row.bangumiSubjectId?.toInt(),
                        chapterCount = row.chapterCount.toInt(),
                    )
                }
            }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    /** 本地书库条目：全部 `source = LOCAL` 的作品，独立于主页面书架 `inLibrary` 标记。 */
    data class LocalLibraryItem(
        val shelfItem: ShelfItem,
        val inShelf: Boolean,
        val chapterCount: Int,
        val addedAt: Long,
    )

    val localLibraryItems: StateFlow<List<LocalLibraryItem>> =
        combine(
            queries.selectLocalLibraryWithProgress()
                .asFlow()
                .mapToList(Dispatchers.IO),
            pinnedIds
        ) { rows, pinned -> rows to pinned }
            .map { (rows, pinned) ->
                rows.map { row ->
                    val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
                    val total = row.progressTotalPages ?: 0L
                    val page = row.progressPage ?: 0L
                    val item = ShelfItem(
                        entry = MangaEntry(
                            id = row.id,
                            title = row.title,
                            source = src,
                            sourceMangaId = row.sourceMangaId,
                            coverUrl = row.coverUrl,
                            author = row.author,
                        ),
                        unreadCount = row.unreadCount,
                        coverColorArgb = row.coverColorHex?.toLongOrNull(16) ?: DEFAULT_COVER_COLOR,
                        pinned = pinned.contains(row.id),
                        chapterIndex = row.progressChapterIndex?.toInt(),
                        chapterName = row.progressChapterName,
                        percent = if (total > 0L) ((page + 1) * 100 / total).toInt().coerceIn(0, 100) else 0,
                        lastReadAt = row.progressUpdatedAt ?: 0L,
                    )
                    LocalLibraryItem(
                        shelfItem = item,
                        inShelf = row.inLibrary == 1L,
                        chapterCount = row.chapterCount.toInt(),
                        addedAt = row.addedAt,
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    // CONSTRAINT: 本地扫描与根迁移需要同步一致快照，避免刚删除/导入后读取异步 StateFlow 滞后视图。
    fun localLibraryItemsSnapshot(): List<LocalLibraryItem> {
        val pinned = pinnedIds.value
        return queries.selectLocalLibraryWithProgress().executeAsList().map { row ->
            val src = SourceId.parse(row.source) ?: SourceId.UNKNOWN
            val total = row.progressTotalPages ?: 0L
            val page = row.progressPage ?: 0L
            val item = ShelfItem(
                entry = MangaEntry(
                    id = row.id,
                    title = row.title,
                    source = src,
                    sourceMangaId = row.sourceMangaId,
                    coverUrl = row.coverUrl,
                    author = row.author,
                ),
                unreadCount = row.unreadCount,
                coverColorArgb = row.coverColorHex?.toLongOrNull(16) ?: DEFAULT_COVER_COLOR,
                pinned = pinned.contains(row.id),
                chapterIndex = row.progressChapterIndex?.toInt(),
                chapterName = row.progressChapterName,
                percent = if (total > 0L) ((page + 1) * 100 / total).toInt().coerceIn(0, 100) else 0,
                lastReadAt = row.progressUpdatedAt ?: 0L,
            )
            LocalLibraryItem(
                shelfItem = item,
                inShelf = row.inLibrary == 1L,
                chapterCount = row.chapterCount.toInt(),
                addedAt = row.addedAt,
            )
        }
    }

    /** 书架自定义分类列表（按 sortOrder 与创建时间升序）。 */
    val categories: StateFlow<List<MangaCategory>> =
        queries.selectAllCategories()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                rows.map { row ->
                    MangaCategory(
                        id = row.id,
                        name = row.name,
                        sortOrder = row.sortOrder.toInt(),
                        createdAt = row.createdAt,
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** 漫画与分类的多对多映射（mangaId -> 分类 id 集合）。 */
    val mangaCategoryMap: StateFlow<Map<String, Set<String>>> =
        queries.selectAllMangaCategories()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                val map = LinkedHashMap<String, MutableSet<String>>()
                rows.forEach { row ->
                    map.getOrPut(row.mangaId) { linkedSetOf() }.add(row.categoryId)
                }
                map.mapValues { it.value.toSet() }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** 统一纯粹标签列表（v15），按用户自定义拖拽顺序排列。 */
    val tags: StateFlow<List<MangaTag>> =
        combine(
            queries.selectAllTags().asFlow().mapToList(Dispatchers.IO),
            queries.selectPref(PREF_TAG_ORDER).asFlow().mapToOneOrNull(Dispatchers.IO),
        ) { rows, orderRaw ->
            val mapped = rows.map { row ->
                MangaTag(
                    id = row.id,
                    name = row.name,
                    normalizedName = row.normalizedName,
                    createdAt = row.createdAt,
                )
            }
            val orderIndex = orderRaw.orEmpty()
                .split(',')
                .filter { it.isNotBlank() }
                .withIndex()
                .associate { (idx, id) -> id to idx }
            if (orderIndex.isEmpty()) {
                mapped
            } else {
                mapped.sortedWith(
                    compareBy<MangaTag> { orderIndex[it.id] ?: Int.MAX_VALUE }
                        .thenBy { it.createdAt },
                )
            }
        }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** 漫画与标签的多对多映射（mangaId -> 标签 id 集合）。 */
    val mangaTagMap: StateFlow<Map<String, Set<String>>> =
        queries.selectAllMangaTags()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                val map = LinkedHashMap<String, MutableSet<String>>()
                rows.forEach { row ->
                    map.getOrPut(row.mangaId) { linkedSetOf() }.add(row.tagId)
                }
                map.mapValues { it.value.toSet() }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** 动态智能合集列表（仅存规则 JSON，不存书本 ID）。 */
    val smartCollections: StateFlow<List<SmartCollection>> =
        queries.selectAllSmartCollections()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                rows.map { row ->
                    SmartCollection(
                        id = row.id,
                        name = row.name,
                        ruleJson = row.ruleJson,
                        pinToBar = row.pinToBar != 0L,
                        sortOrder = row.sortOrder.toInt(),
                        updatedAt = row.updatedAt,
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val webDavMountsReloadListener = PrefsReloadListener { repo, changedKeys ->
        if (changedKeys == null || app.gamanga.desktop.source.WebDavLibraryStore.PREF_MOUNTS in changedKeys) {
            runCatching { app.gamanga.desktop.source.WebDavLibraryStore.load(repo) }
        }
    }

    init {
        ensureDefaultSmartCollectionsSeeded()
        sanitizeLegacyPersistedCoverUrls()
        sanitizeLegacyUpdateFeedPref()
        runCatching { app.gamanga.desktop.source.WebDavLibraryStore.load(this) }
        registerPrefsReloadListener(webDavMountsReloadListener)
    }

    /**
     * 清理历史持久化在 manga.coverUrl 中的敏感查询参数（如 apiKey/token），
     * 仅在检测到变更时更新对应行并保留原 inLibrary 标志。
     */
    internal fun sanitizeLegacyPersistedCoverUrls(): Int {
        val dirty = queries.selectAllManga().executeAsList().mapNotNull { row ->
            val raw = row.coverUrl ?: return@mapNotNull null
            val clean = Http.stripSensitiveQueryParams(raw)
            if (clean == raw) null else row to clean
        }
        if (dirty.isEmpty()) return 0
        db.transaction {
            dirty.forEach { (row, clean) ->
                queries.updateMangaMetaKeepLibrary(
                    title = row.title,
                    source = row.source,
                    sourceMangaId = row.sourceMangaId,
                    coverUrl = clean,
                    coverColorHex = row.coverColorHex,
                    author = row.author,
                    id = row.id,
                )
            }
        }
        return dirty.size
    }

    /**
     * 清理历史持久化在更新流偏好中的敏感查询参数，仅在清理前后内容发生变化时写回。
     */
    internal fun sanitizeLegacyUpdateFeedPref(): Boolean {
        val raw = getPref(PREF_UPDATE_FEED) ?: return false
        if (raw.isBlank()) return false
        val decoded = decodeUpdateFeedJson(raw)
        if (decoded.isEmpty()) return false
        val cleaned = encodeUpdateFeedJson(decoded)
        if (cleaned == raw) return false
        setPref(PREF_UPDATE_FEED, cleaned)
        return true
    }

    private val _updateFeed = MutableStateFlow(decodeUpdateFeedJson(getPref(PREF_UPDATE_FEED)))
    val updateFeed: StateFlow<List<UpdateFeedEntry>> = _updateFeed

    /**
     * 历史页（排期第 4 项）：按最近阅读时间倒序的全量记录。
     *
     * 起**书架外试读也会进历史**：阅读器打开章节时会先调
     * [ensureReadingRows] 补一行 `inLibrary = 0` 的幽灵 manga + 幽灵 chapter，
     * 所以 `selectHistory` 的 INNER JOIN 不再把进度丢掉。
     * 章节名仍可能为 null（chapter 行被级联删），UI 用「第 N 页」兜底。
     */
    val history: StateFlow<List<HistoryEntry>> =
        queries.selectHistory()
            .asFlow()
            .mapToList(Dispatchers.IO)
            .map { rows ->
                rows.map { row ->
                    val type = SourceId.parse(row.source) ?: SourceId.UNKNOWN
                    HistoryEntry(
                        mangaId = row.mangaId,
                        title = row.mangaTitle,
                        coverUrl = row.coverUrl,
                        source = type,
                        sourceMangaId = row.sourceMangaId,
                        chapterId = row.chapterId,
                        chapterName = row.chapterName,
                        page = row.page.toInt(),
                        totalPages = row.totalPages.toInt(),
                        updatedAt = row.updatedAt,
                    )
                }
            }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    fun historyCoverUrlsSnapshot(): List<String> =
        queries.selectHistory().executeAsList().mapNotNull { row ->
            row.coverUrl?.trim()?.takeIf { it.isNotEmpty() }
        }

    // ---- 书架 ----

    fun addToLibrary(entry: MangaEntry, coverColorArgb: Long = DEFAULT_COVER_COLOR) {
        upsertManga(
            id = entry.id,
            title = entry.title,
            source = entry.source.name,
            sourceMangaId = entry.sourceMangaId,
            coverUrl = entry.coverUrl,
            coverColorHex = String.format("FF%06X", coverColorArgb and 0xFFFFFFL),
            author = entry.author,
            addedAt = System.currentTimeMillis()
        )
    }

    /**
     * 入架 / 重新入架的**唯一写法**：`insertManga`（INSERT OR IGNORE）+ `updateMangaMeta`（UPDATE）。
     *
     * 为什么不是一条 UPSERT：SQLDelight 方言是 `sqlite_3_18`，`ON CONFLICT(id) DO UPDATE`
     * 要 SQLite 3.24+，生成阶段会直接报语法错。两条语句的组合语义完全等价，而且都不产生
     * DELETE —— 这是关键：`INSERT OR REPLACE` 的 DELETE 会顺着 `ON DELETE CASCADE` 把
     * 阅读进度 / 已读标记 / 下载记录一起删掉（根因）。
     *
     * 两条都在**同一个事务**里：中途失败不会留下「有 manga 没元信息」的半行。
     */
    fun upsertManga(
        id: String,
        title: String,
        source: String,
        sourceMangaId: String,
        coverUrl: String?,
        coverColorHex: String?,
        author: String?,
        addedAt: Long,
    ) {
        val cleanCoverUrl = coverUrl?.let(Http::stripSensitiveQueryParams)
        db.transaction {
            queries.insertManga(
                id = id,
                title = title,
                source = source,
                sourceMangaId = sourceMangaId,
                coverUrl = cleanCoverUrl,
                coverColorHex = coverColorHex,
                author = author,
                addedAt = addedAt
            )
            queries.updateMangaMeta(
                title = title,
                source = source,
                sourceMangaId = sourceMangaId,
                coverUrl = cleanCoverUrl,
                coverColorHex = coverColorHex,
                author = author,
                addedAt = addedAt,
                id = id
            )
            queries.upsertSyncTombstone(SYNC_ENTITY_LIBRARY_MEMBERSHIP, id, 1L, System.currentTimeMillis())
        }
        markSyncDataDirty()
    }

    private fun deleteSingleMangaCascadeLocked(mangaId: String, now: Long) {
        // 显式按顺序删，不依赖 PRAGMA foreign_keys（连接级开关可能未生效）。
        queries.deleteProgressByManga(mangaId)
        queries.deleteChaptersByManga(mangaId)
        queries.deleteMangaCategoryByManga(mangaId)
        queries.deleteMangaTagByManga(mangaId)
        queries.deleteMangaReaderPref(mangaId)
        queries.deleteMangaMetaOverride(mangaId)
        queries.deleteLocalAggregateBook(mangaId)
        queries.deleteBookmarksByManga(mangaId)
        queries.deletePref("chapterKinds.$mangaId")
        queries.upsertSyncTombstone(SYNC_ENTITY_LIBRARY_MEMBERSHIP, mangaId, 0L, now)
        queries.deleteManga(mangaId)
    }

    fun removeFromLibrary(mangaId: String) {
        val now = System.currentTimeMillis()
        db.transaction {
            snapshotMangaForStatsLocked(listOf(mangaId))
            deleteSingleMangaCascadeLocked(mangaId, now)
        }
        // 置顶列表里清掉这条：否则以后有同 id 的书入架会被顶到最前。
        if (pinnedIds.value.contains(mangaId)) {
            val next = pinnedIds.value - mangaId
            setPref(PREF_PINNED, next.joinToString(","))
            pinnedIds.value = next
        }
        markSyncDataDirty()
    }

    internal fun migrateAtomically(block: () -> String): String {
        val pinnedBefore = pinnedIds.value
        return try {
            db.transactionWithResult { block() }
        } catch (e: Throwable) {
            pinnedIds.value = pinnedBefore
            throw e
        }
    }

    /**
     * 批量移出书架（新书架页多选删除）。
     *
     * 与逐条调 [removeFromLibrary] 的区别：**一个事务删完**。
     * 多选 20 本时逐条调用会开 20 个事务、并且每本都写一次 prefs；
     * 中途失败还会留下「删了一半」的中间态。
     */
    fun removeMany(mangaIds: List<String>) {
        if (mangaIds.isEmpty()) return
        val now = System.currentTimeMillis()
        db.transaction {
            snapshotMangaForStatsLocked(mangaIds)
            mangaIds.forEach { id ->
                deleteSingleMangaCascadeLocked(id, now)
            }
        }
        val next = pinnedIds.value - mangaIds.toSet()
        if (next.size != pinnedIds.value.size) {
            setPref(PREF_PINNED, next.joinToString(","))
            pinnedIds.value = next
        }
        markSyncDataDirty()
    }

    /**
     * 整本标记已读（书架右键菜单「标记已读」）。
     *
     * 只改 `isRead`，**不清 `lastOpenedAt`**——读过必然点过，清了章节会重新变黑
     * （与 「灰 ≠ 已读」的口径一致：变灰看 lastOpenedAt，打勾看 isRead）。
     */
    fun markAllRead(mangaId: String) {
        queries.markAllChaptersReadAt(System.currentTimeMillis(), mangaId)
        markSyncDataDirty()
        // 推进版本号：详情页拿它当 key 重读章节状态，否则标记完颜色不变（/）
        _progressVersion.value += 1
    }

    /**
     * 整本标记未读（实测整本已读时切换成「标记未读」）。
     *
     * 连 `lastOpenedAt` 一起清——与单章「标记未读」同一口径：
     * 只清 isRead 的话章节还是灰的，用户会以为点了没反应。
     */
    fun markAllUnread(mangaId: String) {
        queries.markAllChaptersUnread(mangaId)
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    /**
     * 移出书架但**保留数据**（新书架页删除用）。
     *
     * 与 [removeFromLibrary] 的区别：那个是**硬删**（manga + chapter + progress 全没），
     * 这个是置 `inLibrary = 0`。新书架页的删除带 6 秒撤销条，硬删之后无法恢复进度，
     * 所以必须走这个。撤销就是 [restoreToLibrary]。
     *
     * 副作用（刻意接受）：书会留在历史页里。的口径本来就是「看过就进历史」，
     * 书架外试读同样会留痕，语义一致。
     */
    fun hideFromLibrary(mangaIds: List<String>) {
        if (mangaIds.isEmpty()) return
        db.transaction {
            mangaIds.forEach { queries.setLibraryFlag(0L, it) }
        }
        val next = pinnedIds.value - mangaIds.toSet()
        if (next.size != pinnedIds.value.size) {
            setPref(PREF_PINNED, next.joinToString(","))
            pinnedIds.value = next
        }
        markSyncDataDirty()
    }

    /** 撤销移出书架（[hideFromLibrary] 的逆操作）。 */
    fun restoreToLibrary(mangaIds: List<String>) {
        if (mangaIds.isEmpty()) return
        db.transaction {
            mangaIds.forEach { queries.setLibraryFlag(1L, it) }
        }
        markSyncDataDirty()
    }

    // ---- 置顶----

    /** 置顶 / 取消置顶。 */
    fun togglePin(mangaId: String) {
        val next = togglePinnedId(pinnedIds.value, mangaId)
        setPref(PREF_PINNED, next.joinToString(","))
        pinnedIds.value = next
        markSyncDataDirty()
    }

    /** 备份恢复或同步落库后刷新内存镜像（置顶顺序、更新流、进度版本号与运行期配置 Store）。 */
    fun reloadAfterRestore(changedPrefKeys: Set<String>? = null) {
        pinnedIds.value = readPinnedIds()
        synchronized(_updateFeed) {
            _updateFeed.value = decodeUpdateFeedJson(getPref(PREF_UPDATE_FEED))
        }
        _progressVersion.value += 1
        synchronized(statsReportCacheLock) {
            statsReportCache.clear()
        }
        _statsVersion.update { it + 1 }
        refreshRuntimeStores(this, changedPrefKeys)
    }

    private fun readPinnedIds(): List<String> =
        getPref(PREF_PINNED)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    /**
     * 补空封面：书架条目的 `coverUrl` 为空时用详情页拿到的地址补上。
     *
     * 为什么需要：导入书架时可能拿不到封面（搜索结果没封面、手工补的数据、源站改版），
     * 之后书架就一直显示纯色占位块。详情页本来就会取一次 `detail()`，顺手回填即可自愈。
     * 只填空值，不覆盖已有封面——避免某次详情解析异常把好封面冲掉。
     */
    fun backfillCover(type: SourceId, sourceMangaId: String, coverUrl: String?) {
        if (coverUrl.isNullOrBlank()) return
        val cleanCoverUrl = Http.stripSensitiveQueryParams(coverUrl)
        queries.backfillCover(cleanCoverUrl, type.mangaIdOf(sourceMangaId))
    }

    /**
     * 把源站漫画连同章节一起收进书架。
     *
     * 本地主键约定：漫画 `"<source>:<sourceMangaId>"`，章节 `"<mangaId>#<sourceChapterId>"`，
     * 都能反解回源站 id（见 [sourceChapterIdOf]），阅读器据此回源取图。
     *
     * [addedAt] 可显式传入（导入 mihon 备份时用备份里的收藏时间，保持原有排序）；
     * 默认当前时间。
     */
    fun importFromSource(
        type: SourceId,
        manga: app.gamanga.desktop.source.SourceManga,
        chapters: List<app.gamanga.desktop.source.SourceChapter>,
        addedAt: Long = System.currentTimeMillis(),
        inLibrary: Boolean = true,
    ): String {
        val mangaId = type.mangaIdOf(manga.sourceId)
        val cleanCoverUrl = manga.coverUrl?.let(Http::stripSensitiveQueryParams)
        val colorHex = String.format("FF%06X", (manga.title.hashCode() and 0x5F5F5F) or 0x909090)
        db.transaction {
            // CONSTRAINT: 禁止使用 INSERT OR REPLACE，否则 DELETE 会级联抹除进度/已读/下载记录。
            if (inLibrary) {
                queries.insertManga(
                    id = mangaId,
                    title = manga.title,
                    source = type.name,
                    sourceMangaId = manga.sourceId,
                    coverUrl = cleanCoverUrl,
                    coverColorHex = colorHex,
                    author = manga.author,
                    addedAt = addedAt,
                )
                queries.updateMangaMeta(
                    title = manga.title,
                    source = type.name,
                    sourceMangaId = manga.sourceId,
                    coverUrl = cleanCoverUrl,
                    coverColorHex = colorHex,
                    author = manga.author,
                    addedAt = addedAt,
                    id = mangaId,
                )
            } else {
                queries.insertLocalManga(
                    id = mangaId,
                    title = manga.title,
                    source = type.name,
                    sourceMangaId = manga.sourceId,
                    coverUrl = cleanCoverUrl,
                    coverColorHex = colorHex,
                    author = manga.author,
                    addedAt = addedAt,
                    inLibrary = 0L,
                )
                queries.updateMangaMetaKeepLibrary(
                    title = manga.title,
                    source = type.name,
                    sourceMangaId = manga.sourceId,
                    coverUrl = cleanCoverUrl,
                    coverColorHex = colorHex,
                    author = manga.author,
                    id = mangaId,
                )
            }
            val realChapters = chapters.filterNot { it.navigationOnly }
            realChapters.forEach { ch ->
                val chapterId = "$mangaId#${ch.id}"
                queries.insertGhostChapter(chapterId, mangaId, ch.name, ch.index.toLong())
                queries.updateChapterMeta(
                    name = ch.name,
                    chapterIndex = ch.index.toLong(),
                    pageCount = ch.pageCount.toLong(),
                    id = chapterId,
                )
            }
            persistChapterKindsInTx(mangaId, realChapters)
            if (inLibrary) {
                queries.upsertSyncTombstone(SYNC_ENTITY_LIBRARY_MEMBERSHIP, mangaId, 1L, System.currentTimeMillis())
            }
        }
        markSyncDataDirty()
        return mangaId
    }

    /**
     * 导入到本地书库（默认不自动放入主页面书架，已存在的条目保持原 `inLibrary` 状态不变）。
     */
    fun importToLocalLibrary(
        manga: app.gamanga.desktop.source.SourceManga,
        chapters: List<app.gamanga.desktop.source.SourceChapter>,
        addToShelf: Boolean = false,
        addedAt: Long = System.currentTimeMillis(),
    ): String {
        val mangaId = SourceId.LOCAL.mangaIdOf(manga.sourceId)
        val colorHex = String.format("FF%06X", (manga.title.hashCode() and 0x5F5F5F) or 0x909090)
        db.transaction {
            queries.insertLocalManga(
                id = mangaId,
                title = manga.title,
                source = SourceId.LOCAL.name,
                sourceMangaId = manga.sourceId,
                coverUrl = manga.coverUrl,
                coverColorHex = colorHex,
                author = manga.author,
                addedAt = addedAt,
                inLibrary = if (addToShelf) 1L else 0L,
            )
            queries.updateMangaMetaKeepLibrary(
                title = manga.title,
                source = SourceId.LOCAL.name,
                sourceMangaId = manga.sourceId,
                coverUrl = manga.coverUrl,
                coverColorHex = colorHex,
                author = manga.author,
                id = mangaId,
            )
            chapters.filterNot { it.navigationOnly }.forEach { ch ->
                val chapterId = "$mangaId#${ch.id}"
                queries.insertGhostChapter(chapterId, mangaId, ch.name, ch.index.toLong())
                queries.updateChapterMeta(
                    name = ch.name,
                    chapterIndex = ch.index.toLong(),
                    pageCount = ch.pageCount.toLong(),
                    id = chapterId,
                )
            }
            persistChapterKindsInTx(mangaId, chapters.filterNot { it.navigationOnly })
        }
        app.gamanga.desktop.source.LocalMangaSource.decodePathId(manga.sourceId)?.let {
            removeIgnoredLocalPath(it)
        }
        markSyncDataDirty()
        return mangaId
    }

    /**
     * 清理本地漫画在应用内生成的全部记录（阅读进度、章节状态、单本设置、书签、自定义封面副本）。
     * 仅对位于托管根目录或刷新目录中且磁盘上仍存在的路径记录忽略名单（避免刷新重新收录）；
     * 已失效/不存在的路径与外部独立路径绝不污染忽略名单。
     */
    fun removeLocalMangaData(
        mangaIds: List<String>,
        recordIgnored: Boolean = true,
        managedRoots: Collection<java.nio.file.Path>? = null,
    ) {
        if (mangaIds.isEmpty()) return
        val ignoredTargets = if (recordIgnored) {
            val roots = managedRoots ?: LocalLibraryTransfer.managedScanRoots(this)
            mangaIds.mapNotNull { id ->
                queries.selectMangaById(id).executeAsOneOrNull()?.sourceMangaId
                    ?.let { app.gamanga.desktop.source.LocalMangaSource.decodePathId(it) }
                    ?.takeIf { path ->
                        isManagedWatchPath(path, roots) && java.nio.file.Files.exists(path)
                    }
            }
        } else {
            emptyList()
        }
        val now = System.currentTimeMillis()
        val removedSet = mangaIds.toHashSet()
        val cleanedAggregateIds = ArrayList<String>()
        db.transaction {
            val deletedSrcChapterIds = HashSet<String>()
            mangaIds.forEach { id ->
                queries.selectChaptersByManga(id).executeAsList().forEach { ch ->
                    deletedSrcChapterIds += sourceChapterIdOf(ch.id)
                }
            }
            snapshotMangaForStatsLocked(mangaIds)
            mangaIds.forEach { id ->
                val isAggregate = queries.selectLocalAggregateBookByManga(id).executeAsOneOrNull() != null
                queries.deleteLocalAggregateBook(id)
                if (isAggregate) {
                    queries.upsertSyncTombstone(SYNC_ENTITY_LOCAL_AGGREGATE, id, 0L, now)
                }
                queries.deleteProgressByManga(id)
                queries.deleteChaptersByManga(id)
                queries.deleteMangaCategoryByManga(id)
                queries.deleteMangaTagByManga(id)
                queries.deleteMangaReaderPref(id)
                queries.deleteMangaMetaOverride(id)
                queries.deleteBookmarksByManga(id)
                queries.deletePref("chapterKinds.$id")
                queries.deleteManga(id)
            }
            // CONSTRAINT: 删除单行本时同步裁剪或清理引用它的本地聚合书，避免聚合书残留失效章节与悬空卷引用。
            queries.selectAllLocalAggregateBooks().executeAsList().forEach { aggRow ->
                if (aggRow.mangaId in removedSet) return@forEach
                val volumes = LocalAggregateStore.decodeVolumesJson(aggRow.volumeSourcesJson)
                if (volumes.none { it.originalMangaId in removedSet }) return@forEach
                val remainingVolumes = volumes.filterNot { it.originalMangaId in removedSet }
                if (remainingVolumes.isEmpty()) {
                    snapshotMangaForStatsLocked(listOf(aggRow.mangaId))
                    queries.deleteLocalAggregateBook(aggRow.mangaId)
                    queries.upsertSyncTombstone(SYNC_ENTITY_LOCAL_AGGREGATE, aggRow.mangaId, 0L, now)
                    queries.deleteProgressByManga(aggRow.mangaId)
                    queries.deleteChaptersByManga(aggRow.mangaId)
                    queries.deleteMangaCategoryByManga(aggRow.mangaId)
                    queries.deleteMangaTagByManga(aggRow.mangaId)
                    queries.deleteMangaReaderPref(aggRow.mangaId)
                    queries.deleteMangaMetaOverride(aggRow.mangaId)
                    queries.deleteBookmarksByManga(aggRow.mangaId)
                    queries.deletePref("chapterKinds.${aggRow.mangaId}")
                    queries.deleteManga(aggRow.mangaId)
                    cleanedAggregateIds += aggRow.mangaId
                } else {
                    queries.upsertLocalAggregateBook(
                        mangaId = aggRow.mangaId,
                        title = aggRow.title,
                        volumeSourcesJson = LocalAggregateStore.encodeVolumesJson(remainingVolumes),
                        updatedAt = now,
                    )
                    if (deletedSrcChapterIds.isNotEmpty()) {
                        val aggChapters = queries.selectChaptersByManga(aggRow.mangaId).executeAsList()
                        val survivingChapters = aggChapters.filterNot { sourceChapterIdOf(it.id) in deletedSrcChapterIds }
                        if (survivingChapters.size != aggChapters.size) {
                            queries.deleteChaptersByManga(aggRow.mangaId)
                            survivingChapters.forEachIndexed { idx, ch ->
                                queries.insertChapter(
                                    id = ch.id,
                                    mangaId = aggRow.mangaId,
                                    name = ch.name,
                                    chapterIndex = idx.toLong(),
                                    isRead = ch.isRead,
                                    pageCount = ch.pageCount,
                                    lastOpenedAt = ch.lastOpenedAt,
                                )
                                if (ch.isRead == 1L && ch.readAt > 0L) {
                                    queries.markChapterReadAt(readAt = ch.readAt, id = ch.id)
                                }
                            }
                            val aggProgress = queries.selectProgressByManga(aggRow.mangaId).executeAsOneOrNull()
                            if (aggProgress != null && survivingChapters.none { it.id == aggProgress.chapterId }) {
                                queries.deleteProgressByManga(aggRow.mangaId)
                            }
                        }
                    }
                }
            }
        }
        val allRemovedIds = removedSet + cleanedAggregateIds
        if (ignoredTargets.isNotEmpty()) {
            addIgnoredLocalPaths(ignoredTargets)
        }
        val nextPinned = pinnedIds.value - allRemovedIds
        if (nextPinned.size != pinnedIds.value.size) {
            setPref(PREF_PINNED, nextPinned.joinToString(","))
            pinnedIds.value = nextPinned
        }
        allRemovedIds.forEach { id -> CustomCoverStore.purgeForManga(id) }
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    internal fun isManagedWatchPath(
        path: java.nio.file.Path,
        managedRoots: Collection<java.nio.file.Path>,
    ): Boolean {
        val norm = path.toAbsolutePath().normalize()
        return managedRoots.any { root ->
            val r = root.toAbsolutePath().normalize()
            norm == r || norm.startsWith(r)
        }
    }

    private fun normalizeIgnoredKey(path: java.nio.file.Path): String =
        path.toAbsolutePath().normalize().toString()

    fun ignoredLocalPaths(): List<String> = getPref(PREF_LOCAL_IGNORED_PATHS)
        ?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        ?.toList()
        .orEmpty()

    fun isLocalPathIgnored(path: java.nio.file.Path): Boolean {
        val norm = normalizeIgnoredKey(path)
        return ignoredLocalPaths().any { it.equals(norm, ignoreCase = true) }
    }

    fun addIgnoredLocalPaths(paths: Collection<java.nio.file.Path>) {
        if (paths.isEmpty()) return
        val current = ignoredLocalPaths().toMutableList()
        paths.forEach { raw ->
            val norm = normalizeIgnoredKey(raw)
            if (current.none { it.equals(norm, ignoreCase = true) }) {
                current += norm
            }
        }
        setPref(PREF_LOCAL_IGNORED_PATHS, current.joinToString("\n"))
    }

    fun removeIgnoredLocalPath(path: java.nio.file.Path) {
        val norm = normalizeIgnoredKey(path)
        val current = ignoredLocalPaths()
        val next = current.filterNot { it.equals(norm, ignoreCase = true) }
        if (next.size != current.size) {
            setPref(PREF_LOCAL_IGNORED_PATHS, next.joinToString("\n"))
        }
    }

    fun removeIgnoredLocalPaths(rawPaths: Collection<String>) {
        if (rawPaths.isEmpty()) return
        val removeKeys = rawPaths.map { it.trim() }.filter { it.isNotEmpty() }
        if (removeKeys.isEmpty()) return
        val current = ignoredLocalPaths()
        val next = current.filterNot { item -> removeKeys.any { item.equals(it, ignoreCase = true) } }
        if (next.size != current.size) {
            setPref(PREF_LOCAL_IGNORED_PATHS, next.joinToString("\n"))
        }
    }

    fun clearIgnoredLocalPaths() {
        setPref(PREF_LOCAL_IGNORED_PATHS, "")
    }

    /**
     * 已连接的 SMB 共享根列表（仅用于文件选择器快捷入口与会话租约键，不参与自动扫描或自动导入）。
     */
    fun smbWatchRoots(): List<String> = getPref(PREF_SMB_WATCH_ROOTS)
        ?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        ?.toList()
        .orEmpty()

    /**
     * 记录已连接的 SMB 共享根（仅用于文件选择器快捷入口与会话租约键，不参与自动扫描或自动导入）。
     */
    fun addSmbWatchRoot(uncPath: String) {
        val clean = uncPath.trim()
        if (clean.isEmpty()) return
        val current = smbWatchRoots().toMutableList()
        if (current.none { it.equals(clean, ignoreCase = true) }) {
            current += clean
            setPref(PREF_SMB_WATCH_ROOTS, current.joinToString("\n"))
        }
    }

    fun removeSmbWatchRoot(uncPath: String) {
        val clean = uncPath.trim()
        val current = smbWatchRoots()
        val next = current.filterNot { it.equals(clean, ignoreCase = true) }
        if (next.size != current.size) {
            setPref(PREF_SMB_WATCH_ROOTS, next.joinToString("\n"))
        }
        if (clean.isNotEmpty()) {
            app.gamanga.desktop.source.SmbLibraryConnector.releaseWatchRootLease(clean)
        }
    }

    /** 本地重定位目标已存在时的冲突处理策略。 */
    enum class RelocateConflictPolicy {
        /** 目标路径记录已存在时拒绝隐式覆盖并报错。 */
        FAIL_IF_EXISTS,
        /** 显式覆盖已有目标记录的关联状态。 */
        REPLACE_TARGET,
    }

    /** 历史撤销恢复结果。 */
    enum class RestoreHistoryResult {
        /** 原子写回成功，保留原始时间戳。 */
        RESTORED,
        /** 该作品在撤销前已产生新阅读进度，保留最新进度不覆写。 */
        SKIPPED_NEWER_PROGRESS,
        /** 该作品已不存在，无法恢复历史。 */
        SKIPPED_MANGA_MISSING,
    }

    /**
     * 为本地漫画重新指定磁盘源路径，无损迁移在库状态、收藏星标、Bangumi 关联、标签、分类、
     * 已读章节、阅读进度、单本设置、书签与自定义封面。
     */
    fun relocateLocalManga(
        oldLocalId: String,
        newPath: java.nio.file.Path,
        conflictPolicy: RelocateConflictPolicy = RelocateConflictPolicy.FAIL_IF_EXISTS,
    ): Result<String> = runCatching {
        val inspected = app.gamanga.desktop.source.LocalMangaSource.inspectPath(newPath)
            ?: error("所选路径内没有可识别的本地漫画图片")
        val (newManga, newChapters) = inspected
        val realNewChapters = newChapters.filterNot { it.navigationOnly }
        require(realNewChapters.isNotEmpty()) { "所选漫画内暂无可用章节" }

        val newLocalId = SourceId.LOCAL.mangaIdOf(newManga.sourceId)
        if (newLocalId == oldLocalId) {
            val oldRow = queries.selectMangaById(oldLocalId).executeAsOneOrNull()
            importToLocalLibrary(
                manga = newManga,
                chapters = realNewChapters,
                addToShelf = oldRow?.inLibrary == 1L,
                addedAt = oldRow?.addedAt ?: System.currentTimeMillis(),
            )
            _progressVersion.value += 1
            return@runCatching newLocalId
        }

        val oldManga = queries.selectMangaById(oldLocalId).executeAsOneOrNull()
            ?: error("书库浏览器中找不到原漫画记录")
        val oldChapterRows = queries.selectChaptersByManga(oldLocalId).executeAsList()
        val oldProgressRow = queries.selectProgressByManga(oldLocalId).executeAsOneOrNull()
        val oldReaderPref = readerPrefOf(oldLocalId)
        val oldDoublePageGapPref = getPref(ReaderSettings.KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX + oldLocalId)
        val oldAntiMoirePref = getPref(ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX + oldLocalId)
        val oldGuidedViewPref = getPref(ReaderSettings.KEY_MANGA_GUIDED_VIEW_PREFIX + oldLocalId)
        val oldRotationPref = getPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + oldLocalId)
        val oldCropPref = getPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + oldLocalId)
        val oldMetaOverride = metaOverrideOf(oldLocalId)
        val oldBookmarks = bookmarksOf(oldLocalId)
        val oldCategoryIds = queries.selectAllMangaCategories().executeAsList()
            .filter { it.mangaId == oldLocalId }
            .map { it.categoryId }
            .distinct()
        val oldTagIds = queries.selectAllMangaTags().executeAsList()
            .filter { it.mangaId == oldLocalId }
            .map { it.tagId }
            .distinct()
        val oldColorHex = oldManga.coverColorHex ?: String.format(
            "FF%06X",
            (newManga.title.hashCode() and 0x5F5F5F) or 0x909090,
        )

        // 为旧章节到新章节建立一对一稳定对应，避免同名话卷串章
        val remainingNew = realNewChapters.toMutableList()
        val oldToNewChapter = linkedMapOf<String, SourceChapter>()
        fun claimMatch(oldRow: app.gamanga.desktop.db.Chapter, predicate: (SourceChapter) -> Boolean): Boolean {
            val idx = remainingNew.indexOfFirst(predicate)
            if (idx < 0) return false
            oldToNewChapter[oldRow.id] = remainingNew.removeAt(idx)
            return true
        }
        oldChapterRows.forEach { oldRow ->
            val oldSrcId = sourceChapterIdOf(oldRow.id)
            claimMatch(oldRow) { it.name == oldRow.name && it.index.toLong() == oldRow.chapterIndex } ||
                claimMatch(oldRow) { it.id == oldSrcId } ||
                claimMatch(oldRow) { it.name == oldRow.name } ||
                claimMatch(oldRow) { it.index.toLong() == oldRow.chapterIndex }
        }
        val newToOldChapter = oldToNewChapter.entries.associate { (oldId, newCh) ->
            newCh.id to oldChapterRows.first { it.id == oldId }
        }

        db.transaction {
            val existingTarget = queries.selectMangaById(newLocalId).executeAsOneOrNull()
            if (existingTarget != null) {
                when (conflictPolicy) {
                    RelocateConflictPolicy.FAIL_IF_EXISTS ->
                        error("目标路径已存在于本地书库中，请先处理目标记录后再重定位")
                    RelocateConflictPolicy.REPLACE_TARGET -> {
                        queries.deleteProgressByManga(newLocalId)
                        queries.deleteChaptersByManga(newLocalId)
                        queries.deleteMangaCategoryByManga(newLocalId)
                        queries.deleteMangaTagByManga(newLocalId)
                        queries.deleteMangaReaderPref(newLocalId)
                        queries.deleteMangaMetaOverride(newLocalId)
                        queries.deleteBookmarksByManga(newLocalId)
                        queries.deleteManga(newLocalId)
                    }
                }
            }

            queries.insertLocalManga(
                id = newLocalId,
                title = newManga.title,
                source = SourceId.LOCAL.name,
                sourceMangaId = newManga.sourceId,
                coverUrl = newManga.coverUrl,
                coverColorHex = oldColorHex,
                author = newManga.author,
                addedAt = oldManga.addedAt,
                inLibrary = oldManga.inLibrary,
            )
            queries.updateMangaMetaKeepLibrary(
                title = newManga.title,
                source = SourceId.LOCAL.name,
                sourceMangaId = newManga.sourceId,
                coverUrl = newManga.coverUrl,
                coverColorHex = oldColorHex,
                author = newManga.author,
                id = newLocalId,
            )
            queries.setFavoriteFlag(oldManga.isFavorite, newLocalId)
            queries.setBangumiSubjectId(oldManga.bangumiSubjectId, newLocalId)

            val alignedChapters = mutableListOf<Pair<SourceChapter, String>>()
            realNewChapters.forEach { ch ->
                val newChId = "$newLocalId#${ch.id}"
                alignedChapters += ch to newChId
                queries.insertGhostChapter(newChId, newLocalId, ch.name, ch.index.toLong())
                queries.updateChapterMeta(
                    name = ch.name,
                    chapterIndex = ch.index.toLong(),
                    pageCount = ch.pageCount.toLong(),
                    id = newChId,
                )
                val matchedOld = newToOldChapter[ch.id]
                if (matchedOld != null && matchedOld.isRead != 0L) {
                    val readAt = if (matchedOld.readAt > 0L) matchedOld.readAt else System.currentTimeMillis()
                    queries.markChapterReadAt(readAt, newChId)
                }
                val openedAt = matchedOld?.lastOpenedAt ?: 0L
                if (openedAt > 0L) {
                    queries.markChapterOpened(openedAt, newChId)
                }
            }
            persistChapterKindsInTx(newLocalId, realNewChapters)

            if (oldProgressRow != null) {
                val matchedNew = oldToNewChapter[oldProgressRow.chapterId]
                val targetChId = matchedNew?.let { "$newLocalId#${it.id}" }
                    ?: alignedChapters.firstOrNull()?.second
                if (targetChId != null) {
                    val preservedUpdatedAt = if (oldProgressRow.updatedAt > 0L) {
                        oldProgressRow.updatedAt
                    } else {
                        System.currentTimeMillis()
                    }
                    queries.upsertProgress(
                        mangaId = newLocalId,
                        chapterId = targetChId,
                        page = oldProgressRow.page,
                        totalPages = oldProgressRow.totalPages,
                        updatedAt = preservedUpdatedAt,
                    )
                }
            }

            if (oldReaderPref != null) {
                queries.upsertMangaReaderPref(
                    mangaId = newLocalId,
                    mode = oldReaderPref.mode.name,
                    direction = oldReaderPref.direction.name,
                    zoom = oldReaderPref.zoom.toDouble(),
                    coverOffset = if (oldReaderPref.coverOffset) 1L else 0L,
                    updatedAt = System.currentTimeMillis(),
                )
            }

            if (oldMetaOverride != null) {
                queries.upsertMangaMetaOverride(
                    mangaId = newLocalId,
                    customTitle = oldMetaOverride.customTitle,
                    customAuthor = oldMetaOverride.customAuthor,
                    customDescription = oldMetaOverride.customDescription,
                    customYear = oldMetaOverride.customYear?.toLong(),
                    updatedAt = oldMetaOverride.updatedAt,
                )
            }

            oldBookmarks.forEach { bm ->
                // CONSTRAINT: 书签表的 chapterId 必须存源章节 ID（不含 mangaId# 前缀），与阅读器 toggleBookmark / 跳转查找一致。
                val normalizedOldSrcChId = normalizeBookmarkChapterId(oldLocalId, bm.chapterId)
                val oldChapterRow = oldChapterRows.firstOrNull { sourceChapterIdOf(it.id) == normalizedOldSrcChId }
                    ?: oldChapterRows.firstOrNull { it.name == bm.chapterName }
                val matchedNewCh = oldChapterRow?.let { oldToNewChapter[it.id] }
                    ?: realNewChapters.firstOrNull { it.id == normalizedOldSrcChId }
                    ?: realNewChapters.singleOrNull { it.name == bm.chapterName }
                val targetSourceChId = matchedNewCh?.id ?: normalizedOldSrcChId
                val newBmId = "$newLocalId|$targetSourceChId|${bm.page}"
                queries.upsertBookmark(
                    id = newBmId,
                    mangaId = newLocalId,
                    chapterId = targetSourceChId,
                    chapterName = matchedNewCh?.name ?: bm.chapterName,
                    page = bm.page.toLong(),
                    note = bm.note,
                    createdAt = bm.createdAt,
                )
            }

            oldCategoryIds.forEach { catId ->
                queries.insertMangaCategory(mangaId = newLocalId, categoryId = catId)
            }
            oldTagIds.forEach { tagId ->
                queries.insertMangaTag(mangaId = newLocalId, tagId = tagId)
            }

            // 迁移每日作品级阅读日志，目标已存在同日记录时按增量累加合并
            val oldDailyLogs = queries.selectDailyReadingLogsByManga(oldLocalId).executeAsList()
            oldDailyLogs.forEach { log ->
                queries.ensureDailyReadingLogRow(log.day, newLocalId)
                queries.addDailyReadingActivity(
                    addSeconds = log.seconds,
                    addPages = log.pagesRead,
                    addChapters = log.chaptersCompleted,
                    readAt = log.lastReadAt,
                    updatedAt = log.updatedAt,
                    day = log.day,
                    mangaId = newLocalId,
                )
            }
            if (oldDailyLogs.isNotEmpty()) {
                queries.deleteDailyReadingLogsByManga(oldLocalId)
            }
            removeRemovedStatsMangaMetaLocked(oldLocalId)

            // CONSTRAINT: 重定位本地单行本时必须同步更新引用它的本地聚合书（卷列表、章节 ID、进度、书签与封面），
            // 否则聚合书章节路径和可逆拆分引用都会随旧 ID 删除而失效。
            val oldSrcToNewCh = oldToNewChapter.entries.associate { (oldChId, newCh) ->
                sourceChapterIdOf(oldChId) to newCh
            }
            val relocateNow = System.currentTimeMillis()
            queries.selectAllLocalAggregateBooks().executeAsList().forEach { aggRow ->
                val volumes = LocalAggregateStore.decodeVolumesJson(aggRow.volumeSourcesJson)
                if (volumes.none { it.originalMangaId == oldLocalId }) return@forEach
                val updatedVolumes = volumes.map { ref ->
                    if (ref.originalMangaId == oldLocalId) {
                        ref.copy(
                            originalMangaId = newLocalId,
                            sourceMangaId = newManga.sourceId,
                            title = newManga.title,
                        )
                    } else {
                        ref
                    }
                }
                queries.upsertLocalAggregateBook(
                    mangaId = aggRow.mangaId,
                    title = aggRow.title,
                    volumeSourcesJson = LocalAggregateStore.encodeVolumesJson(updatedVolumes),
                    updatedAt = relocateNow,
                )
                val aggChapters = queries.selectChaptersByManga(aggRow.mangaId).executeAsList()
                val aggChIdRemap = hashMapOf<String, String>()
                val srcChIdRemap = hashMapOf<String, String>()
                aggChapters.forEach { aggCh ->
                    val oldSrc = sourceChapterIdOf(aggCh.id)
                    val matchedNew = oldSrcToNewCh[oldSrc] ?: return@forEach
                    if (matchedNew.id != oldSrc) {
                        aggChIdRemap[aggCh.id] = "${aggRow.mangaId}#${matchedNew.id}"
                        srcChIdRemap[oldSrc] = matchedNew.id
                    }
                }
                if (aggChIdRemap.isNotEmpty()) {
                    queries.deleteChaptersByManga(aggRow.mangaId)
                    val seenNewIds = HashSet<String>(aggChapters.size)
                    aggChapters.forEach { aggCh ->
                        val nextId = aggChIdRemap[aggCh.id] ?: aggCh.id
                        if (!seenNewIds.add(nextId)) return@forEach
                        queries.insertChapter(
                            id = nextId,
                            mangaId = aggRow.mangaId,
                            name = aggCh.name,
                            chapterIndex = aggCh.chapterIndex,
                            isRead = aggCh.isRead,
                            pageCount = aggCh.pageCount,
                            lastOpenedAt = aggCh.lastOpenedAt,
                        )
                        if (aggCh.isRead == 1L && aggCh.readAt > 0L) {
                            queries.markChapterReadAt(readAt = aggCh.readAt, id = nextId)
                        }
                    }
                    val aggProgress = queries.selectProgressByManga(aggRow.mangaId).executeAsOneOrNull()
                    val nextProgChId = aggProgress?.let { aggChIdRemap[it.chapterId] }
                    if (aggProgress != null && nextProgChId != null) {
                        queries.upsertProgress(
                            mangaId = aggRow.mangaId,
                            chapterId = nextProgChId,
                            page = aggProgress.page,
                            totalPages = aggProgress.totalPages,
                            updatedAt = aggProgress.updatedAt,
                        )
                    }
                    val aggBookmarks = queries.selectBookmarksByManga(aggRow.mangaId).executeAsList()
                    if (aggBookmarks.any { normalizeBookmarkChapterId(aggRow.mangaId, it.chapterId) in srcChIdRemap }) {
                        queries.deleteBookmarksByManga(aggRow.mangaId)
                        aggBookmarks.forEach { bm ->
                            val normOld = normalizeBookmarkChapterId(aggRow.mangaId, bm.chapterId)
                            val nextSrc = srcChIdRemap[normOld] ?: normOld
                            queries.upsertBookmark(
                                id = "${aggRow.mangaId}|$nextSrc|${bm.page}",
                                mangaId = aggRow.mangaId,
                                chapterId = nextSrc,
                                chapterName = bm.chapterName,
                                page = bm.page,
                                note = bm.note,
                                createdAt = bm.createdAt,
                            )
                        }
                    }
                }
                val aggMangaRow = queries.selectMangaById(aggRow.mangaId).executeAsOneOrNull()
                if (aggMangaRow != null &&
                    !oldManga.coverUrl.isNullOrBlank() &&
                    aggMangaRow.coverUrl == oldManga.coverUrl &&
                    !newManga.coverUrl.isNullOrBlank()
                ) {
                    queries.updateMangaMetaKeepLibrary(
                        title = aggMangaRow.title,
                        source = aggMangaRow.source,
                        sourceMangaId = aggMangaRow.sourceMangaId,
                        coverUrl = newManga.coverUrl,
                        coverColorHex = aggMangaRow.coverColorHex,
                        author = aggMangaRow.author,
                        id = aggMangaRow.id,
                    )
                }
            }

            queries.deleteProgressByManga(oldLocalId)
            queries.deleteChaptersByManga(oldLocalId)
            queries.deleteMangaCategoryByManga(oldLocalId)
            queries.deleteMangaTagByManga(oldLocalId)
            queries.deleteMangaReaderPref(oldLocalId)
            queries.deleteMangaMetaOverride(oldLocalId)
            queries.deleteBookmarksByManga(oldLocalId)
            queries.deletePref("chapterKinds.$oldLocalId")
            queries.deleteManga(oldLocalId)
        }

        if (!oldDoublePageGapPref.isNullOrEmpty()) {
            setPref(ReaderSettings.KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX + newLocalId, oldDoublePageGapPref)
            setPref(ReaderSettings.KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX + oldLocalId, "")
        }
        if (!oldAntiMoirePref.isNullOrEmpty()) {
            setPref(ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX + newLocalId, oldAntiMoirePref)
            setPref(ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX + oldLocalId, "")
        }
        if (!oldGuidedViewPref.isNullOrEmpty()) {
            setPref(ReaderSettings.KEY_MANGA_GUIDED_VIEW_PREFIX + newLocalId, oldGuidedViewPref)
            setPref(ReaderSettings.KEY_MANGA_GUIDED_VIEW_PREFIX + oldLocalId, "")
        }
        if (!oldRotationPref.isNullOrEmpty()) {
            setPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + newLocalId, oldRotationPref)
            setPref(ReaderRotation.KEY_MANGA_ROTATION_PREFIX + oldLocalId, "")
        }
        if (!oldCropPref.isNullOrEmpty()) {
            setPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + newLocalId, oldCropPref)
            setPref(ReaderCropSettings.KEY_MANGA_CROP_PREFIX + oldLocalId, "")
        }
        if (pinnedIds.value.contains(oldLocalId)) {
            val next = pinnedIds.value.map { if (it == oldLocalId) newLocalId else it }.distinct()
            setPref(PREF_PINNED, next.joinToString(","))
            pinnedIds.value = next
        }
        CustomCoverStore.moveKey(oldLocalId, newLocalId)
        markSyncDataDirty()
        _progressVersion.value += 1
        newLocalId
    }

    /**
     * 把**详情页刚拉到的章节列表**同步进库（实测网看过 206 话，
     * 断网后只剩 1 条——因为章节只在「加入书架」那一刻落库，之后列表更新不会回写）。
     *
     * 只在**已在书架**的书上写（没入架不落库，避免脏数据）。
     *
     * **不再「读快照 → INSERT OR REPLACE 写回」**。
     * 旧写法在详情页打开时的后台刷新里跑，与用户点「标记已读」撞车时会把刚标好的
     * 已读冲成未读（用户看到的就是「一开始标记不生效，过一会儿再标又好了」）。
     * 现在：不存在的行用 `insertGhostChapter` 补，存在的行用 `updateChapterMeta`
     * 只刷名字/序号/页数 —— 状态列（isRead / lastOpenedAt）完全不出现在写语句里。
     */
    fun syncChapters(localMangaId: String, chapters: List<SourceChapter>) {
        if (chapters.isEmpty()) return
        val existing = queries.selectChaptersByManga(localMangaId).executeAsList()
        // 不在书架：不落库。
        //
        // **（缓存体检）改判据**原来只看「章节表空不空」——
        // 章节表空但书**在书架**时（导入中途失败 / 手动清过章节），章节就永远进不了库，
        // 于是每次打开详情都得重新联网拉一遍，断网时章节区永远是空的（本地缓存等于没有）。
        // 现在按 manga 行的 `inLibrary` 判断，书架里的书一定会被缓存下来。
        if (existing.isEmpty() && queries.selectMangaById(localMangaId).executeAsOneOrNull()?.inLibrary != 1L) {
            return
        }
        val realChapters = chapters.filterNot { it.navigationOnly }
        val existingById = existing.associateBy { it.id }
        val changedChapters = realChapters.filter { ch ->
            val cur = existingById["$localMangaId#${ch.id}"]
            cur == null ||
                cur.name != ch.name ||
                cur.chapterIndex != ch.index.toLong() ||
                (ch.pageCount > 0 && cur.pageCount != ch.pageCount.toLong())
        }
        val nextKindLinesToSave = if (realChapters.isEmpty()) {
            null
        } else {
            buildChapterKindLines(realChapters).takeIf {
                queries.selectPref("chapterKinds.$localMangaId").executeAsOneOrNull() != it
            }
        }
        if (changedChapters.isEmpty() && nextKindLinesToSave == null) return
        db.transaction {
            changedChapters.forEach { ch ->
                val chapterId = "$localMangaId#${ch.id}"
                queries.insertGhostChapter(chapterId, localMangaId, ch.name, ch.index.toLong())
                queries.updateChapterMeta(
                    name = ch.name,
                    chapterIndex = ch.index.toLong(),
                    pageCount = ch.pageCount.toLong(),
                    id = chapterId,
                )
            }
            if (nextKindLinesToSave != null) {
                queries.upsertPref("chapterKinds.$localMangaId", nextKindLinesToSave)
            }
        }
    }

    private fun buildChapterKindLines(
        realChapters: List<app.gamanga.desktop.source.SourceChapter>,
    ): String {
        val resolved = app.gamanga.desktop.source.resolveChapterKinds(realChapters)
        return resolved
            .filter { it.kind != app.gamanga.desktop.source.ChapterKind.UNKNOWN }
            .joinToString("\n") { ch ->
                val safeId = ch.id.replace("\t", " ").replace("\r", "").replace("\n", "")
                val persistedSource = if (ch.kindSource == app.gamanga.desktop.source.ChapterKindSource.UNKNOWN) {
                    app.gamanga.desktop.source.ChapterKindSource.EXPLICIT
                } else {
                    ch.kindSource
                }
                "$safeId\t${ch.kind.name}\t${persistedSource.name}"
            }
    }

    private fun persistChapterKindsInTx(
        mangaId: String,
        realChapters: List<app.gamanga.desktop.source.SourceChapter>,
    ) {
        if (realChapters.isEmpty()) return
        queries.upsertPref("chapterKinds.$mangaId", buildChapterKindLines(realChapters))
    }

    /** 读取已缓存的章节类型与来源映射（兼容历史两列 `id\tkind` 与新版三列 `id\tkind\tkindSource`）。 */
    fun chapterKindEntriesOf(
        mangaId: String,
    ): Map<String, app.gamanga.desktop.source.ChapterKindClassification> {
        val raw = runCatching { queries.selectPref("chapterKinds.$mangaId").executeAsOneOrNull() }
            .getOrNull()
            .orEmpty()
        if (raw.isBlank()) return emptyMap()
        return buildMap {
            raw.lineSequence().forEach { line ->
                val parts = line.split('\t')
                if (parts.size < 2) return@forEach
                val chId = parts[0]
                if (chId.isEmpty()) return@forEach
                val kind = runCatching {
                    app.gamanga.desktop.source.ChapterKind.valueOf(parts[1].trim())
                }.getOrNull() ?: return@forEach
                val source = if (parts.size >= 3) {
                    runCatching {
                        app.gamanga.desktop.source.ChapterKindSource.valueOf(parts[2].trim())
                    }.getOrNull() ?: app.gamanga.desktop.source.ChapterKindSource.EXPLICIT
                } else {
                    // CONSTRAINT: 历史两列格式已于写入前经过 resolveChapterKinds，迁移读取时默认按 EXPLICIT 保留以防二次改写。
                    app.gamanga.desktop.source.ChapterKindSource.EXPLICIT
                }
                put(chId, app.gamanga.desktop.source.ChapterKindClassification(kind, source))
            }
        }
    }

    /** 读取已缓存的章节类型映射（sourceChapterId -> ChapterKind），供详情页本地首帧还原「话 / 卷 / 番外」。 */
    fun chapterKindsOf(mangaId: String): Map<String, app.gamanga.desktop.source.ChapterKind> =
        chapterKindEntriesOf(mangaId).mapValues { it.value.kind }

    /** 统一读取本地缓存章节并恢复已保存与推断后的「话 / 卷 / 番外」类型。 */
    fun sourceChaptersOf(mangaId: String): List<app.gamanga.desktop.source.SourceChapter> {
        val savedEntries = chapterKindEntriesOf(mangaId)
        val raw = chaptersOf(mangaId).map { c ->
            val srcId = c.id.removePrefix("$mangaId#")
            val saved = savedEntries[srcId]
            app.gamanga.desktop.source.SourceChapter(
                id = srcId,
                name = c.name,
                index = c.index,
                pageCount = c.pageCount,
                kind = saved?.kind ?: app.gamanga.desktop.source.ChapterKind.UNKNOWN,
                kindSource = saved?.source ?: app.gamanga.desktop.source.ChapterKindSource.UNKNOWN,
            )
        }
        return app.gamanga.desktop.source.resolveChapterKinds(raw)
    }

    /** 读取详情页上次选中的「话 / 卷」页签（null 表示尚未保存，首次按进度自动定位）。 */
    fun detailChapterShowVolumes(mangaId: String): Boolean? =
        when (getPref(PREF_DETAIL_CHAPTER_TAB_PREFIX + mangaId)?.trim()) {
            "volume" -> true
            "chapter" -> false
            else -> null
        }

    /** 保存详情页当前「话 / 卷」页签偏好，避免刷新或重开详情丢失切换位置。 */
    fun setDetailChapterShowVolumesAsync(mangaId: String, showVolumes: Boolean) {
        setPrefAsync(PREF_DETAIL_CHAPTER_TAB_PREFIX + mangaId, if (showVolumes) "volume" else "chapter")
    }

    /**
     * 一次性清掉历史版本遗留的示例数据（[seedDemoData] 造的 6 本）。
     *
     * 背景：老版本在 `main()` 里首启自动回填示例数据，已经装过/跑过老版本的机器上，
     * 这 6 本还留在库里。「打包应该把这些假的漫画封面直接移除」，
     * 光删掉回填调用不够——已有数据得主动清一次，否则他还得手动右键移出 6 次。
     *
     * **判据刻意保守**：id 必须是种子 id，且 `coverUrl` 仍为 null（种子数据从不写封面）。
     * 用户如果给这几本补过自定义封面/真封面，`coverUrl` 非空就跳过，当作用户数据不动。
     *
     * @return 实际删掉的本数（0 表示本来就没有，可以据此不写日志噪音）
     */
    fun purgeDemoData(): Int {
        val targets = queries.selectMangaMetadata().executeAsList()
            .filter { it.id in DEMO_MANGA_IDS && it.coverUrl == null }
            .map { it.id }
        if (targets.isEmpty()) return 0
        db.transaction {
            targets.forEach { id ->
                queries.deleteProgressByManga(id)
                queries.deleteChaptersByManga(id)
                queries.deleteMangaCategoryByManga(id)
                queries.deleteMangaReaderPref(id)
                queries.deleteMangaMetaOverride(id)
                queries.deleteBookmarksByManga(id)
                queries.deleteManga(id)
            }
        }
        return targets.size
    }

    /**
     * 造一批示例数据（6 本漫画 + 章节 + 1 条阅读进度）。
     *
     * **只给测试用，生产启动路径不调用。** 要求：
     * 「清空所有数据或者新安装的页面是我测试时的界面，打包应该把这些假的漫画封面直接移除」。
     * 之前是 `main()` 里首启空库自动回填，结果「清空所有数据」重启后又长出 6 本假漫画，
     * 看上去像没清干净。
     *
     * 为什么保留这个函数而不是删掉：`LibraryRepositoryTest` 有 10 个用例拿它当夹具，
     * 删了要重写一堆造数代码，收益不大。名字改成 `seedDemoData` 是为了让调用方一眼看出
     * 这不是生产逻辑。
     */
    fun seedDemoData() {
        if (seedManga.isEmpty()) return
        db.transaction {
            if (queries.selectLibraryWithUnread().executeAsList().isNotEmpty()) return@transaction
        }
    }

    // ---- 章节 ----

    fun chaptersOf(mangaId: String): List<Chapter> =
        queries.selectChaptersByManga(mangaId).executeAsList().map { row ->
            Chapter(
                id = row.id,
                mangaId = row.mangaId,
                name = row.name,
                index = row.chapterIndex.toInt(),
                read = row.isRead == 1L,
                pageCount = row.pageCount.toInt(),
                lastOpenedAt = row.lastOpenedAt
            )
        }

    /** 某本已落库的章节数（章节刷新用它判断「比看过的那一版多了几话」）。 */
    fun chapterCountOf(mangaId: String): Int =
        queries.selectChapterCountByManga(mangaId).executeAsOne().toInt()

    /**
     * 批量读取书架内全部作品的已落库章节数快照（单次 SQL），避免按书逐条 COUNT 造成 N+1 查询。
     */
    fun shelfChapterCountsSnapshot(): Map<String, Int> =
        queries.selectShelfWithProgress().executeAsList().associate { row ->
            row.id to row.chapterCount.toInt()
        }

    /**
     * 标记已读 / 未读。
     *
     * **标记未读要连「点过」一起清**否则章节还是灰的，
     * 用户会以为「点了没反应」。已读只改 isRead，不动 lastOpenedAt（读过必然点过）。
     *
     * **行不存在时补一行**。旧实现是纯 UPDATE，碰上「书架里有这本、
     * 但该章的行还没落库」（换源迁移 / 备份导入 / 源站重建了章节 id）就静默无事发生，
     * 用户看到的就是「右键标记已读完全没反应」。现在先查一次，缺行就补幽灵行再写状态。
     *
     * @param name 章节名（补行时要用；调用方有就传）
     * @param chapterIndex 章节序号（补行时要用，默认 0）
     * @return true = 真的写进去了（false = 章节所属的漫画行不存在，试读场景，无法补行）
     */
    fun setChapterRead(
        chapterId: String,
        read: Boolean,
        name: String? = null,
        chapterIndex: Int = 0,
    ): Boolean {
        val row = queries.selectChapterById(chapterId).executeAsOneOrNull()
        if (row == null) {
            // CONSTRAINT: chapterId 格式为 "<mangaId>#<sourceChapterId>"，部分源的 sourceChapterId
            // 自身包含 '#'，因此必须按第一个 '#' 提取 mangaId，不可用 substringBeforeLast('#')。
            val mangaId = chapterId.substringBefore('#', chapterId)
            if (name == null || mangaId == chapterId) return false
            if (queries.selectMangaById(mangaId).executeAsOneOrNull() == null) return false
            queries.insertGhostChapter(chapterId, mangaId, name, chapterIndex.toLong())
            AppLog.i("Library", "标记已读补行 $chapterId（$name）")
        }
        val now = System.currentTimeMillis()
        db.transaction {
            if (read) queries.markChapterReadAt(now, chapterId)
            else queries.markChapterUnread(chapterId)
            queries.upsertSyncTombstone(SYNC_ENTITY_CHAPTER_READ, chapterId, if (read) 1L else 0L, now)
        }
        markSyncDataDirty()
        // 推进版本号：详情页拿它当 key 重读章节状态。
        _progressVersion.value += 1
        return true
    }

    private val _statsVersion = MutableStateFlow(0)
    val statsVersion: StateFlow<Int> = _statsVersion

    private data class StatsReportCacheKey(
        val range: StatsTimeRange,
        val anchorDate: java.time.LocalDate,
        val today: java.time.LocalDate,
        val scope: StatsSourceScope,
    )

    private data class CachedStatsReport(
        val version: Int,
        val report: PeriodReadingReport,
    )

    private val statsReportCacheLock = Any()
    private val statsReportCache = object : LinkedHashMap<StatsReportCacheKey, CachedStatsReport>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<StatsReportCacheKey, CachedStatsReport>?): Boolean =
            size > 32
    }

    @Volatile
    var lastStatsRange: StatsTimeRange = StatsTimeRange.TODAY

    @Volatile
    var lastStatsScope: StatsSourceScope = StatsSourceScope.ALL

    /** 读取精确匹配当前版本号的缓存统计报告（0ms 命中，避免切页空白闪屏）。 */
    fun peekCachedReadingStatsReport(
        range: StatsTimeRange,
        anchorDate: java.time.LocalDate = java.time.LocalDate.now(),
        scope: StatsSourceScope = StatsSourceScope.ALL,
        today: java.time.LocalDate = java.time.LocalDate.now(),
    ): PeriodReadingReport? {
        val currentVersion = _statsVersion.value
        val key = StatsReportCacheKey(range, anchorDate, today, scope)
        return synchronized(statsReportCacheLock) {
            statsReportCache[key]?.takeIf { it.version == currentVersion }?.report
        }
    }

    /** 读取最近一次同维度缓存（忽略版本号），供首帧即时渲染后再由后台刷新覆盖。 */
    fun peekLatestCachedReadingStatsReport(
        range: StatsTimeRange,
        anchorDate: java.time.LocalDate = java.time.LocalDate.now(),
        scope: StatsSourceScope = StatsSourceScope.ALL,
        today: java.time.LocalDate = java.time.LocalDate.now(),
    ): PeriodReadingReport? {
        val key = StatsReportCacheKey(range, anchorDate, today, scope)
        return synchronized(statsReportCacheLock) {
            statsReportCache[key]?.report
        }
    }

    /** 后台预热默认统计报告，确保首次切入统计中心也无空白加载过程。 */
    fun prewarmReadingStatsAsync(today: java.time.LocalDate = java.time.LocalDate.now()) {
        scope.launch {
            queryReadingStatsReport(
                range = lastStatsRange,
                anchorDate = today,
                today = today,
                scope = lastStatsScope,
            )
        }
    }

    /**
     * 累加观看时长。[day] 用本地日期 `yyyy-MM-dd`，默认今天。
     */
    fun addReadingSeconds(seconds: Int, day: String = java.time.LocalDate.now().toString()) {
        if (seconds <= 0) return
        queries.ensureReadingDay(day)
        queries.addReadingSecondsOfDay(seconds.toLong(), day)
        _statsVersion.update { it + 1 }
        markSyncDataDirty()
    }

    fun addReadingSecondsAsync(seconds: Int, day: String = java.time.LocalDate.now().toString()) {
        if (seconds <= 0) return
        writeScope.launch { addReadingSeconds(seconds, day) }
    }

    /**
     * 写入单次作品级阅读活动增量，并同步累加 `readingTime` 兼容旧统计读路径。
     */
    fun recordReadingActivity(
        mangaId: String,
        seconds: Int,
        pagesRead: Int = 0,
        chaptersCompleted: Int = 0,
        day: String = java.time.LocalDate.now().toString(),
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val safeSec = seconds.coerceAtLeast(0)
        val safePages = pagesRead.coerceAtLeast(0)
        val safeChapters = chaptersCompleted.coerceAtLeast(0)
        if (mangaId.isBlank() || (safeSec == 0 && safePages == 0 && safeChapters == 0)) return
        db.transaction {
            queries.ensureDailyReadingLogRow(day, mangaId)
            queries.addDailyReadingActivity(
                addSeconds = safeSec.toLong(),
                addPages = safePages.toLong(),
                addChapters = safeChapters.toLong(),
                readAt = nowMs,
                updatedAt = nowMs,
                day = day,
                mangaId = mangaId,
            )
            if (safeSec > 0) {
                queries.ensureReadingDay(day)
                queries.addReadingSecondsOfDay(safeSec.toLong(), day)
            }
        }
        _statsVersion.update { it + 1 }
        markSyncDataDirty()
    }

    fun recordReadingActivityAsync(
        mangaId: String,
        seconds: Int,
        pagesRead: Int = 0,
        chaptersCompleted: Int = 0,
        day: String = java.time.LocalDate.now().toString(),
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (mangaId.isBlank() || (seconds <= 0 && pagesRead <= 0 && chaptersCompleted <= 0)) return
        writeScope.launch {
            recordReadingActivity(
                mangaId = mangaId,
                seconds = seconds,
                pagesRead = pagesRead,
                chaptersCompleted = chaptersCompleted,
                day = day,
                nowMs = nowMs,
            )
        }
    }

    private data class RemovedStatsMangaMeta(
        val title: String,
        val source: String,
        val coverUrl: String? = null,
        val coverColorHex: String? = null,
    )

    private fun loadRemovedStatsMangaMetaOrNull(): Map<String, RemovedStatsMangaMeta>? {
        val raw = queries.selectPref(PREF_STATS_REMOVED_MANGA_META).executeAsOneOrNull()
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching<Map<String, RemovedStatsMangaMeta>?> {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(raw)
                as? kotlinx.serialization.json.JsonObject ?: return@runCatching null
            buildMap<String, RemovedStatsMangaMeta> {
                for ((id, el) in obj) {
                    val m = el as? kotlinx.serialization.json.JsonObject ?: continue
                    val title = (m["title"] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: continue
                    val source = (m["source"] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.takeIf { it.isString }?.content
                        ?: SourceId.fromMangaId(id)?.raw
                        ?: SourceId.UNKNOWN.raw
                    val coverUrl = (m["coverUrl"] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.takeIf { it.isString }?.content
                    val coverColorHex = (m["coverColorHex"] as? kotlinx.serialization.json.JsonPrimitive)
                        ?.takeIf { it.isString }?.content
                    put(id, RemovedStatsMangaMeta(title, source, coverUrl, coverColorHex))
                }
            }
        }.onFailure { t ->
            AppLog.w("Library", "failed to parse removed stats manga metadata snapshot", t)
        }.getOrNull()
    }

    private fun loadRemovedStatsMangaMeta(): Map<String, RemovedStatsMangaMeta> =
        loadRemovedStatsMangaMetaOrNull() ?: emptyMap()

    private fun writeRemovedStatsMangaMetaLocked(map: Map<String, RemovedStatsMangaMeta>) {
        val trimmed = if (map.size > MAX_REMOVED_STATS_SNAPSHOTS) {
            map.entries.toList().takeLast(MAX_REMOVED_STATS_SNAPSHOTS).associate { it.key to it.value }
        } else {
            map
        }
        val encoded = kotlinx.serialization.json.buildJsonObject {
            for ((id, meta) in trimmed) {
                put(id, kotlinx.serialization.json.buildJsonObject {
                    put("title", kotlinx.serialization.json.JsonPrimitive(meta.title))
                    put("source", kotlinx.serialization.json.JsonPrimitive(meta.source))
                    meta.coverUrl?.let { put("coverUrl", kotlinx.serialization.json.JsonPrimitive(it)) }
                    meta.coverColorHex?.let { put("coverColorHex", kotlinx.serialization.json.JsonPrimitive(it)) }
                })
            }
        }.toString()
        queries.upsertPref(PREF_STATS_REMOVED_MANGA_META, encoded)
    }

    private fun removeRemovedStatsMangaMetaLocked(mangaId: String) {
        val existing = loadRemovedStatsMangaMetaOrNull()?.toMutableMap() ?: return
        if (existing.remove(mangaId) != null) {
            writeRemovedStatsMangaMetaLocked(existing)
        }
    }

    private fun snapshotMangaForStatsLocked(mangaIds: Collection<String>) {
        if (mangaIds.isEmpty()) return
        val existing = loadRemovedStatsMangaMetaOrNull()?.toMutableMap() ?: return
        val activeLogMangaIds = queries.selectAllDailyReadingLogs().executeAsList()
            .mapTo(HashSet()) { it.mangaId }
        val overrides = metaOverrides.value
        var changed = existing.keys.retainAll(activeLogMangaIds)
        for (id in mangaIds) {
            if (id !in activeLogMangaIds) continue
            val row = queries.selectMangaById(id).executeAsOneOrNull() ?: continue
            val title = overrides[id]?.customTitle?.takeIf { it.isNotBlank() } ?: row.title
            existing.remove(id)
            existing[id] = RemovedStatsMangaMeta(
                title = title,
                source = row.source,
                coverUrl = row.coverUrl,
                coverColorHex = row.coverColorHex,
            )
            changed = true
        }
        if (!changed) return
        writeRemovedStatsMangaMetaLocked(existing)
    }

    /**
     * 查询阅读统计中心报告，支持全局 / 本地与局域网 / 线上源三种模式，并在全局模式下无缝兼容升级前 `readingTime` 历史时长。
     */
    fun queryReadingStatsReport(
        range: StatsTimeRange,
        anchorDate: java.time.LocalDate = java.time.LocalDate.now(),
        today: java.time.LocalDate = java.time.LocalDate.now(),
        scope: StatsSourceScope = StatsSourceScope.ALL,
    ): PeriodReadingReport {
        val snapshotVersion = _statsVersion.value
        val cacheKey = StatsReportCacheKey(range, anchorDate, today, scope)
        synchronized(statsReportCacheLock) {
            statsReportCache[cacheKey]?.takeIf { it.version == snapshotVersion }?.let { return it.report }
        }

        val rawLogs = queries.selectAllDailyReadingLogs().executeAsList()
        val allLegacyTimes = if (scope == StatsSourceScope.ALL) {
            queries.selectAllReadingTimes().executeAsList()
        } else {
            emptyList()
        }

        val overridesMap = metaOverrides.value
        val removedSnapshots = loadRemovedStatsMangaMeta()
        val mangaCache = HashMap<String, app.gamanga.desktop.db.Manga?>()
        fun mangaRowOf(mangaId: String): app.gamanga.desktop.db.Manga? =
            mangaCache.getOrPut(mangaId) { queries.selectMangaById(mangaId).executeAsOneOrNull() }

        fun inferredSourceIdOf(mangaId: String): SourceId {
            val row = mangaRowOf(mangaId)
            val snap = if (row == null) removedSnapshots[mangaId] else null
            val raw = row?.source ?: snap?.source ?: SourceId.fromMangaId(mangaId)?.raw
            return SourceId.parse(raw) ?: SourceId.UNKNOWN
        }

        fun matchesScope(sourceId: SourceId): Boolean = when (scope) {
            StatsSourceScope.ALL -> true
            StatsSourceScope.LOCAL_AND_LAN -> sourceId.isLocal || sourceId.isSelfHosted
            StatsSourceScope.ONLINE -> !sourceId.isLocal && !sourceId.isSelfHosted && sourceId != SourceId.UNKNOWN
        }

        val allLogs = if (scope == StatsSourceScope.ALL) {
            rawLogs
        } else {
            rawLogs.filter { matchesScope(inferredSourceIdOf(it.mangaId)) }
        }

        val logsByDay = allLogs.groupBy { it.day }
        val legacyByDay = allLegacyTimes.associate { it.day to it.seconds.coerceAtLeast(0L) }

        val activeDates = HashSet<java.time.LocalDate>()
        for ((dayStr, rows) in logsByDay) {
            if (rows.any { it.seconds > 0L || it.pagesRead > 0L || it.chaptersCompleted > 0L }) {
                runCatching { java.time.LocalDate.parse(dayStr) }.getOrNull()?.let { activeDates += it }
            }
        }
        for ((dayStr, sec) in legacyByDay) {
            if (sec > 0L) {
                runCatching { java.time.LocalDate.parse(dayStr) }.getOrNull()?.let { activeDates += it }
            }
        }
        val streakDays = computeStreakDays(activeDates, today)

        fun dayEffectiveSeconds(dayStr: String): Long {
            val fromLog = logsByDay[dayStr]?.sumOf { it.seconds.coerceAtLeast(0L) } ?: 0L
            val fromLegacy = legacyByDay[dayStr] ?: 0L
            return maxOf(fromLog, fromLegacy)
        }

        fun sumEffectiveSeconds(start: java.time.LocalDate, end: java.time.LocalDate): Long {
            var sum = 0L
            var cursor = start
            while (!cursor.isAfter(end)) {
                sum += dayEffectiveSeconds(cursor.toString())
                cursor = cursor.plusDays(1)
            }
            return sum
        }

        fun buildMangaDetails(rows: List<app.gamanga.desktop.db.DailyReadingLog>): List<MangaReadingDetail> {
            if (rows.isEmpty()) return emptyList()
            val grouped = rows.groupBy { it.mangaId }
            return grouped.map { (mangaId, group) ->
                val row = mangaRowOf(mangaId)
                val snap = if (row == null) removedSnapshots[mangaId] else null
                val customTitle = overridesMap[mangaId]?.customTitle?.takeIf { it.isNotBlank() }
                val inferredSource = row?.source ?: snap?.source
                    ?: SourceId.fromMangaId(mangaId)?.raw
                    ?: SourceId.UNKNOWN.raw
                MangaReadingDetail(
                    mangaId = mangaId,
                    title = customTitle ?: row?.title ?: snap?.title ?: "已移除作品",
                    coverUrl = row?.coverUrl ?: snap?.coverUrl,
                    coverColorHex = row?.coverColorHex ?: snap?.coverColorHex,
                    source = inferredSource,
                    inLibrary = row != null && row.inLibrary != 0L,
                    existsInDb = row != null,
                    seconds = group.sumOf { it.seconds.coerceAtLeast(0L) },
                    pagesRead = group.sumOf { it.pagesRead.coerceAtLeast(0L) },
                    chaptersCompleted = group.sumOf { it.chaptersCompleted.coerceAtLeast(0L) },
                    lastReadAt = group.maxOfOrNull { it.lastReadAt } ?: 0L,
                )
            }.sortedWith(
                compareByDescending<MangaReadingDetail> { it.seconds }
                    .thenByDescending { it.pagesRead }
                    .thenByDescending { it.lastReadAt }
            )
        }

        class PeriodBounds(
            val start: java.time.LocalDate,
            val end: java.time.LocalDate,
            val prevStart: java.time.LocalDate,
            val prevEnd: java.time.LocalDate,
            val title: String,
        )
        val bounds = when (range) {
            StatsTimeRange.TODAY -> {
                val prev = anchorDate.minusDays(1)
                val title = if (anchorDate == today) "今日阅读" else "${formatDayShort(anchorDate)} 阅读"
                PeriodBounds(anchorDate, anchorDate, prev, prev, title)
            }
            StatsTimeRange.WEEK -> {
                val start = anchorDate.minusDays(6)
                val pStart = start.minusDays(7)
                val pEnd = start.minusDays(1)
                val title = if (anchorDate == today) "近 7 天" else "${formatDayShort(start)} – ${formatDayShort(anchorDate)}"
                PeriodBounds(start, anchorDate, pStart, pEnd, title)
            }
            StatsTimeRange.MONTH -> {
                val start = anchorDate.withDayOfMonth(1)
                val end = anchorDate.withDayOfMonth(anchorDate.lengthOfMonth())
                val prevMonth = start.minusMonths(1)
                val pStart = prevMonth.withDayOfMonth(1)
                val pEnd = prevMonth.withDayOfMonth(prevMonth.lengthOfMonth())
                val title = "${anchorDate.year} 年 ${anchorDate.monthValue} 月"
                PeriodBounds(start, end, pStart, pEnd, title)
            }
            StatsTimeRange.YEAR -> {
                val start = java.time.LocalDate.of(anchorDate.year, 1, 1)
                val end = java.time.LocalDate.of(anchorDate.year, 12, 31)
                val pStart = java.time.LocalDate.of(anchorDate.year - 1, 1, 1)
                val pEnd = java.time.LocalDate.of(anchorDate.year - 1, 12, 31)
                val title = "${anchorDate.year} 年"
                PeriodBounds(start, end, pStart, pEnd, title)
            }
        }
        val pStartDate = bounds.start
        val pEndDate = bounds.end
        val prevStartDate = bounds.prevStart
        val prevEndDate = bounds.prevEnd
        val titleStr = bounds.title

        val startKey = pStartDate.toString()
        val endKey = pEndDate.toString()
        val periodLogs = allLogs.filter { it.day >= startKey && it.day <= endKey }
        val totalSeconds = sumEffectiveSeconds(pStartDate, pEndDate)
        val previousPeriodSeconds = sumEffectiveSeconds(prevStartDate, prevEndDate)
        val totalPages = periodLogs.sumOf { it.pagesRead.coerceAtLeast(0L) }
        val totalChapters = periodLogs.sumOf { it.chaptersCompleted.coerceAtLeast(0L) }

        var activeDays = 0
        run {
            var cursor = pStartDate
            while (!cursor.isAfter(pEndDate)) {
                val dStr = cursor.toString()
                val hasActivity = dayEffectiveSeconds(dStr) > 0L ||
                    (logsByDay[dStr]?.any { it.pagesRead > 0L || it.chaptersCompleted > 0L } == true)
                if (hasActivity) activeDays++
                cursor = cursor.plusDays(1)
            }
        }

        val buckets = ArrayList<StatsChartBucket>()
        val detailByBucket = linkedMapOf<String, List<MangaReadingDetail>>()

        when (range) {
            StatsTimeRange.TODAY, StatsTimeRange.WEEK -> {
                val chartStart = anchorDate.minusDays(6)
                var cursor = chartStart
                while (!cursor.isAfter(anchorDate)) {
                    val key = cursor.toString()
                    val dayRows = logsByDay[key].orEmpty()
                    buckets += StatsChartBucket(
                        key = key,
                        label = "${formatDayShort(cursor)} ${formatDayChineseWeekday(cursor)}",
                        shortLabel = if (cursor == today) "今天" else formatDayChineseWeekday(cursor),
                        startDay = key,
                        endDay = key,
                        seconds = dayEffectiveSeconds(key),
                        pagesRead = dayRows.sumOf { it.pagesRead.coerceAtLeast(0L) },
                        chaptersCompleted = dayRows.sumOf { it.chaptersCompleted.coerceAtLeast(0L) },
                        isToday = cursor == today,
                        isCurrentPeriod = cursor == anchorDate,
                    )
                    detailByBucket[key] = buildMangaDetails(dayRows)
                    cursor = cursor.plusDays(1)
                }
            }
            StatsTimeRange.MONTH -> {
                var cursor = pStartDate
                while (!cursor.isAfter(pEndDate)) {
                    val key = cursor.toString()
                    val dayRows = logsByDay[key].orEmpty()
                    buckets += StatsChartBucket(
                        key = key,
                        label = "${cursor.monthValue} 月 ${cursor.dayOfMonth} 日",
                        shortLabel = cursor.dayOfMonth.toString(),
                        startDay = key,
                        endDay = key,
                        seconds = dayEffectiveSeconds(key),
                        pagesRead = dayRows.sumOf { it.pagesRead.coerceAtLeast(0L) },
                        chaptersCompleted = dayRows.sumOf { it.chaptersCompleted.coerceAtLeast(0L) },
                        isToday = cursor == today,
                        isCurrentPeriod = cursor == today,
                    )
                    detailByBucket[key] = buildMangaDetails(dayRows)
                    cursor = cursor.plusDays(1)
                }
            }
            StatsTimeRange.YEAR -> {
                for (month in 1..12) {
                    val mStart = java.time.LocalDate.of(anchorDate.year, month, 1)
                    val mEnd = mStart.withDayOfMonth(mStart.lengthOfMonth())
                    val key = String.format(java.util.Locale.US, "%04d-%02d", anchorDate.year, month)
                    val mStartKey = mStart.toString()
                    val mEndKey = mEnd.toString()
                    val monthRows = periodLogs.filter { it.day >= mStartKey && it.day <= mEndKey }
                    buckets += StatsChartBucket(
                        key = key,
                        label = "${anchorDate.year} 年 $month 月",
                        shortLabel = "${month}月",
                        startDay = mStartKey,
                        endDay = mEndKey,
                        seconds = sumEffectiveSeconds(mStart, mEnd),
                        pagesRead = monthRows.sumOf { it.pagesRead.coerceAtLeast(0L) },
                        chaptersCompleted = monthRows.sumOf { it.chaptersCompleted.coerceAtLeast(0L) },
                        isToday = anchorDate.year == today.year && month == today.monthValue,
                        isCurrentPeriod = anchorDate.year == today.year && month == today.monthValue,
                    )
                    detailByBucket[key] = buildMangaDetails(monthRows)
                }
            }
        }

        val defaultSelectedKey = when (range) {
            StatsTimeRange.TODAY -> anchorDate.toString()
            StatsTimeRange.WEEK -> buckets.lastOrNull { it.seconds > 0L || it.pagesRead > 0L }?.key
                ?: anchorDate.toString()
            StatsTimeRange.MONTH -> {
                val todayKey = today.toString()
                if (buckets.any { it.key == todayKey }) todayKey
                else buckets.lastOrNull { it.seconds > 0L || it.pagesRead > 0L }?.key ?: buckets.firstOrNull()?.key
            }
            StatsTimeRange.YEAR -> {
                val currentMonthKey = String.format(java.util.Locale.US, "%04d-%02d", today.year, today.monthValue)
                if (buckets.any { it.key == currentMonthKey }) currentMonthKey
                else buckets.lastOrNull { it.seconds > 0L || it.pagesRead > 0L }?.key ?: buckets.firstOrNull()?.key
            }
        }

        val report = PeriodReadingReport(
            range = range,
            anchorDate = anchorDate,
            periodTitle = titleStr,
            totalSeconds = totalSeconds,
            previousPeriodSeconds = previousPeriodSeconds,
            totalPages = totalPages,
            totalChapters = totalChapters,
            activeDays = activeDays,
            totalDaysInPeriod = daysBetweenInclusive(pStartDate, pEndDate),
            streakDays = streakDays,
            buckets = buckets,
            defaultSelectedBucketKey = defaultSelectedKey,
            detailByBucket = detailByBucket,
            periodRanking = buildMangaDetails(periodLogs),
            scope = scope,
        )
        synchronized(statsReportCacheLock) {
            if (_statsVersion.value == snapshotVersion) {
                statsReportCache[cacheKey] = CachedStatsReport(snapshotVersion, report)
            }
        }
        return report
    }

    /** 查询已完成下载章节的清理候选元数据。 */
    fun completedDownloadsForAutoClean(): List<CompletedDownloadAutoCleanRow> =
        queries.selectCompletedDownloadsForAutoClean().executeAsList().map { row ->
            CompletedDownloadAutoCleanRow(
                id = row.id,
                mangaId = row.mangaId,
                chapterId = row.chapterId,
                source = row.source,
                totalBytes = row.totalBytes,
                downloadUpdatedAt = row.downloadUpdatedAt,
                isRead = row.isRead != 0L,
                readAt = row.readAt,
                lastOpenedAt = row.lastOpenedAt,
                hasBookmark = row.hasBookmark != 0L,
            )
        }

    /** 阅读统计快照。 */
    fun readingStats(today: String = java.time.LocalDate.now().toString()): ReadingStats =
        ReadingStats(
            libraryCount = queries.selectLibraryCount().executeAsOne(),
            readChapterCount = queries.selectReadChapterCount().executeAsOne(),
            downloadedChapterCount = queries.selectDownloadedChapterCount().executeAsOne(),
            downloadedMangaCount = queries.selectDownloadedMangaCount().executeAsOne(),
            todaySeconds = queries.selectReadingSecondsOfDay(today).executeAsOneOrNull() ?: 0L,
            totalSeconds = queries.selectTotalReadingSeconds().executeAsOne(),
        )

    /**
     * 清空观看时长记录（统计清理入口，设置页调用）。
     *
     * **只删 `readingTime` 一张表的行**：书架、章节、阅读进度是另外的表，天然不受影响——
     * 用户点「清空统计数据」的预期是「把计时归零」，不是「把收藏和读到的位置也抹掉」。
     * 清空后 [readingStats] 的 `todaySeconds` / `totalSeconds` 自然回到 0。
     */
    fun clearReadingTime() {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.deleteReadingDays()
            queries.deleteAllDailyReadingLogs()
            queries.upsertSyncTombstone(SYNC_ENTITY_READING_STATS_CLEAR, "global", 0L, now)
        }
        synchronized(statsReportCacheLock) {
            statsReportCache.clear()
        }
        _statsVersion.update { it + 1 }
        markSyncDataDirty()
    }

    /**
     * **清除所有数据**（设置页「恢复初始安装状态」）。
     *
     * 规则：清除除下载缓存以外的全部数据，恢复到刚安装的状态；
     * 只动本应用自己的目录，不碰其他软件的数据。
     *
     * ## 清什么
     *
     * | 类别 | 具体 |
     * |---|---|
     * | 阅读进度 | `readingProgress` 全部行（历史页的数据源） |
     * | 阅读统计 | `readingTime` 全部行 |
     * | 书架 | `manga` 里**没有下载记录**的全部行（含 幽灵行） |
     * | 章节 | 同上那些书的 `chapter` 行（已读标记在这里） |
     * | 配置 | `appPrefs` 除 `download.root` 外**全部**（窗口尺寸 / 代理 / WebDAV / 阅读设置 / cookie / 置顶 / 浏览历史 / 自定义封面映射） |
     *
     * ## 保留下载缓存（关键）
     *
     * 「下载缓存」= `downloadChapter` 行 + 磁盘上的图片 + **能读到它们的书与章节**。
     * 三者缺一，下载页就是一堆点不开的孤儿：
     * - `downloadChapter` 有 `FOREIGN KEY (mangaId) REFERENCES manga(id) ON DELETE CASCADE`，
     *   直接 `DELETE FROM manga` 会把下载记录一起级联删掉；
     * - 下载页 `selectDownloadsWithTitle` 要 `JOIN manga` 拿书名；
     * - 「阅读」要走 `repository.chaptersOf(mangaId)` 重建章节数组。
     *
     * 所以：**有下载记录的书一行都不删**，只把 `inLibrary` 置 0（退回幽灵行）——
     * 书架因此是空的（初始状态），下载页照常能看能读。
     *
     * ## 为什么不删磁盘文件
     *
     * ①那些是用户看得见的文件，误删几十 GB 不可恢复；
     * ②**数据安全**：只允许在 `%LOCALAPPDATA%\\Gamanga` 自己的目录里动手，
     * 绝不按「路径前缀 / 通配符」去删别的目录。
     * 自定义封面的图片文件由 `CustomCoverStore.purgeFiles()` 在**它自己的目录内**逐文件删。
     *
     * ## 为什么一个事务
     *
     * 中途失败会留下「书架空了但历史还在」的中间态，用户看到的是一半清干净一半没清。
     */
    fun clearAllUserData(): ClearResult {
        flushAsyncWrites()
        // 有下载记录的书 = 要保留的书（见上面「保留下载缓存」）
        val keepIds = db.downloadQueries.selectAllDownloads()
            .executeAsList()
            .map { it.mangaId }
            .toSet()
        var removed = 0
        db.transaction {
            queries.deleteReadingDays()
            queries.deleteAllDailyReadingLogs()
            queries.clearAllProgress()
            queries.clearAllLocalAggregateBooks()
            // 不能 clearAllChapters / clearAllManga：会把要保留的书一起删掉
            queries.selectAllMangaIds().executeAsList()
                .filterNot { it in keepIds }
                .forEach { id ->
                    queries.deleteChaptersByManga(id)
                    queries.deleteManga(id)
                    removed++
                }
            // 保留下来的书退回幽灵行：书架清空，下载页仍能 join 到书名
            queries.clearLibraryFlags()
            queries.clearAllMangaCategories()
            queries.clearAllCategories()
            queries.clearAllMangaTags()
            queries.clearAllTags()
            queries.clearAllSmartCollections()
            queries.clearAllSyncTombstones()
            queries.clearContentPrefs()
            queries.clearAllMangaReaderPrefs()
            queries.clearAllMangaMetaOverrides()
            queries.clearAllBookmarks()
        }
        // 内存里的派生状态也要跟着归零，否则界面要等重启才干净
        app.gamanga.desktop.source.SmbLibraryConnector.releaseAllWatchRootLeases()
        pinnedIds.value = emptyList()
        _updateFeed.value = emptyList()
        _progressVersion.value += 1
        synchronized(statsReportCacheLock) {
            statsReportCache.clear()
        }
        _statsVersion.update { it + 1 }
        ensureDefaultSmartCollectionsSeeded()
        markSyncDataDirty()
        return ClearResult(keptForDownloads = keepIds.size, removedBooks = removed)
    }

    fun createCategory(rawName: String): Result<MangaCategory> = runCatching {
        val name = normalizeCategoryName(rawName) ?: error("分类名称不能为空")
        val existing = queries.selectAllCategories().executeAsList()
        require(existing.none { it.name.equals(name, ignoreCase = true) }) { "分类「$name」已存在" }
        val nextOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1L) + 1L
        val now = System.currentTimeMillis()
        val id = java.util.UUID.randomUUID().toString()
        db.transaction {
            queries.insertCategory(id = id, name = name, sortOrder = nextOrder, createdAt = now)
            queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, id, 1L, now)
            queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, "name:$name", 1L, now)
        }
        markSyncDataDirty()
        MangaCategory(id = id, name = name, sortOrder = nextOrder.toInt(), createdAt = now)
    }

    fun renameCategory(id: String, rawNewName: String): Result<Unit> = runCatching {
        val name = normalizeCategoryName(rawNewName) ?: error("分类名称不能为空")
        val existing = queries.selectAllCategories().executeAsList()
        require(existing.none { it.id != id && it.name.equals(name, ignoreCase = true) }) { "分类「$name」已存在" }
        val prevName = existing.firstOrNull { it.id == id }?.name
        val now = System.currentTimeMillis()
        db.transaction {
            queries.renameCategory(name = name, id = id)
            if (prevName != null && prevName != name) {
                queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, "name:$prevName", 0L, now)
            }
            queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, id, 1L, now)
            queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, "name:$name", 1L, now)
        }
        markSyncDataDirty()
    }

    fun reorderCategories(orderedIds: List<String>) {
        val ids = orderedIds.distinct()
        if (ids.isEmpty()) return
        db.transaction {
            ids.forEachIndexed { index, id ->
                queries.updateCategorySortOrder(sortOrder = index.toLong(), id = id)
            }
        }
        markSyncDataDirty()
    }

    fun deleteCategory(id: String) {
        val now = System.currentTimeMillis()
        db.transaction {
            val catRow = queries.selectAllCategories().executeAsList().firstOrNull { it.id == id }
            queries.deleteMangaCategoryByCategory(id)
            queries.deleteCategory(id)
            queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, id, 0L, now)
            catRow?.let {
                queries.upsertSyncTombstone(SYNC_ENTITY_CATEGORY, "name:${it.name}", 0L, now)
            }
        }
        markSyncDataDirty()
    }

    fun setMangaCategories(mangaId: String, categoryIds: Collection<String>) {
        val nextIds = categoryIds.distinct().toSet()
        val now = System.currentTimeMillis()
        db.transaction {
            val catNamesById = queries.selectAllCategories().executeAsList().associate { it.id to it.name }
            val existing = queries.selectAllMangaCategories().executeAsList()
                .filter { it.mangaId == mangaId }
                .map { it.categoryId }
                .toSet()
            queries.deleteMangaCategoryByManga(mangaId)
            nextIds.forEach { catId ->
                queries.insertMangaCategory(mangaId = mangaId, categoryId = catId)
                queries.upsertSyncTombstone(SYNC_ENTITY_MANGA_CATEGORY, "$mangaId|$catId", 1L, now)
                catNamesById[catId]?.let { name ->
                    queries.upsertSyncTombstone(SYNC_ENTITY_MANGA_CATEGORY, mangaCategoryTombstoneKey(mangaId, name), 1L, now)
                }
            }
            (existing - nextIds).forEach { removedCatId ->
                queries.upsertSyncTombstone(SYNC_ENTITY_MANGA_CATEGORY, "$mangaId|$removedCatId", 0L, now)
                catNamesById[removedCatId]?.let { name ->
                    queries.upsertSyncTombstone(SYNC_ENTITY_MANGA_CATEGORY, mangaCategoryTombstoneKey(mangaId, name), 0L, now)
                }
            }
        }
        markSyncDataDirty()
    }

    fun assignCategoryToManga(mangaIds: Collection<String>, categoryId: String) {
        if (mangaIds.isEmpty()) return
        val now = System.currentTimeMillis()
        db.transaction {
            val catName = queries.selectAllCategories().executeAsList().firstOrNull { it.id == categoryId }?.name
            mangaIds.distinct().forEach { mangaId ->
                queries.insertMangaCategory(mangaId = mangaId, categoryId = categoryId)
                queries.upsertSyncTombstone(SYNC_ENTITY_MANGA_CATEGORY, "$mangaId|$categoryId", 1L, now)
                catName?.let { name ->
                    queries.upsertSyncTombstone(SYNC_ENTITY_MANGA_CATEGORY, mangaCategoryTombstoneKey(mangaId, name), 1L, now)
                }
            }
        }
        markSyncDataDirty()
    }

    // ---- 收藏、统一纯粹标签与智能合集（Schema v15） ----

    fun isFavorite(mangaId: String): Boolean =
        queries.selectMangaById(mangaId).executeAsOneOrNull()?.isFavorite == 1L

    fun setFavorite(mangaId: String, favorite: Boolean) {
        val now = System.currentTimeMillis()
        val flag = if (favorite) 1L else 0L
        db.transaction {
            queries.setFavoriteFlag(flag, mangaId)
            queries.upsertSyncTombstone(SYNC_ENTITY_FAVORITE, mangaId, flag, now)
        }
        markSyncDataDirty()
    }

    /** 单事务批量更新收藏状态，避免多选大列表逐条落盘卡顿。 */
    fun setFavoriteMany(mangaIds: Collection<String>, favorite: Boolean) {
        if (mangaIds.isEmpty()) return
        val now = System.currentTimeMillis()
        val flag = if (favorite) 1L else 0L
        db.transaction {
            mangaIds.distinct().forEach { id ->
                queries.setFavoriteFlag(flag, id)
                queries.upsertSyncTombstone(SYNC_ENTITY_FAVORITE, id, flag, now)
            }
        }
        markSyncDataDirty()
    }

    fun toggleFavorite(mangaId: String): Boolean {
        val next = !isFavorite(mangaId)
        setFavorite(mangaId, next)
        return next
    }

    /** 确保作品存在至少一行 manga 记录（未入书架时写幽灵行 `inLibrary = 0`），用于挂载标签或 Bangumi ID。 */
    fun ensureGhostMangaRow(
        type: SourceId,
        manga: app.gamanga.desktop.source.SourceManga,
    ): String {
        val mangaId = type.mangaIdOf(manga.sourceId)
        queries.insertGhostManga(
            id = mangaId,
            title = manga.title,
            source = type.name,
            sourceMangaId = manga.sourceId,
            coverUrl = manga.coverUrl,
            coverColorHex = String.format("FF%06X", (manga.title.hashCode() and 0x5F5F5F) or 0x909090),
            author = manga.author,
        )
        return mangaId
    }

    /** 为未入书架的作品写入幽灵行（`inLibrary = 0`）并切换收藏星标。 */
    fun setFavoriteForSourceManga(
        type: SourceId,
        manga: app.gamanga.desktop.source.SourceManga,
        favorite: Boolean,
    ): Boolean {
        val mangaId = type.mangaIdOf(manga.sourceId)
        val now = System.currentTimeMillis()
        val flag = if (favorite) 1L else 0L
        db.transaction {
            if (favorite) ensureGhostMangaRow(type, manga)
            queries.setFavoriteFlag(flag, mangaId)
            queries.upsertSyncTombstone(SYNC_ENTITY_FAVORITE, mangaId, flag, now)
        }
        markSyncDataDirty()
        return favorite
    }

    fun bangumiSubjectIdOf(mangaId: String): Int? =
        queries.selectMangaById(mangaId).executeAsOneOrNull()?.bangumiSubjectId?.toInt()

    fun setBangumiSubjectId(mangaId: String, subjectId: Int?) {
        queries.setBangumiSubjectId(subjectId?.toLong(), mangaId)
        markSyncDataDirty()
    }

    fun createOrGetTag(rawName: String): Result<MangaTag> = runCatching {
        val name = cleanTagName(rawName) ?: error("标签名称不能为空")
        val normalized = normalizeTagKey(name)
        val existing = queries.selectTagByNormalizedName(normalized).executeAsOneOrNull()
        if (existing != null) {
            return@runCatching MangaTag(existing.id, existing.name, existing.normalizedName, existing.createdAt)
        }
        val id = java.util.UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        db.transaction {
            queries.insertTagOrIgnore(id, name, normalized, now)
            queries.upsertSyncTombstone(SYNC_ENTITY_TAG, normalized, 1L, now)
        }
        val persisted = queries.selectTagByNormalizedName(normalized).executeAsOneOrNull()
        markSyncDataDirty()
        if (persisted != null) {
            MangaTag(persisted.id, persisted.name, persisted.normalizedName, persisted.createdAt)
        } else {
            MangaTag(id, name, normalized, now)
        }
    }

    fun reorderTags(orderedIds: List<String>) {
        queries.upsertPref(PREF_TAG_ORDER, orderedIds.distinct().joinToString(","))
        markSyncDataDirty()
    }

    fun deleteTag(id: String): TagDeleteResult {
        val now = System.currentTimeMillis()
        var cleanedCount = 0
        val skippedNames = mutableListOf<String>()
        db.transaction {
            val tagRow = queries.selectTagById(id).executeAsOneOrNull()
            queries.deleteMangaTagByTag(id)
            queries.deleteTag(id)
            if (tagRow != null) {
                queries.upsertSyncTombstone(SYNC_ENTITY_TAG, tagRow.normalizedName, 0L, now)
            }
            val existingOrder = queries.selectPref(PREF_TAG_ORDER).executeAsOneOrNull()
            if (!existingOrder.isNullOrBlank()) {
                val updatedOrder = existingOrder
                    .split(',')
                    .filter { it.isNotBlank() && it != id }
                    .joinToString(",")
                queries.upsertPref(PREF_TAG_ORDER, updatedOrder)
            }
            queries.selectAllSmartCollections().executeAsList().forEach { sc ->
                when (val decoded = SmartCollectionRule.decodeResult(sc.ruleJson)) {
                    is SmartCollectionRuleDecodeResult.Valid -> {
                        val rule = decoded.rule
                        if (id in rule.includeAllTagIds || id in rule.includeAnyTagIds || id in rule.excludeTagIds) {
                            val cleaned = rule.copy(
                                includeAllTagIds = rule.includeAllTagIds - id,
                                includeAnyTagIds = rule.includeAnyTagIds - id,
                                excludeTagIds = rule.excludeTagIds - id,
                            )
                            queries.updateSmartCollection(
                                name = sc.name,
                                ruleJson = SmartCollectionRule.encode(cleaned),
                                pinToBar = sc.pinToBar,
                                sortOrder = sc.sortOrder,
                                updatedAt = now,
                                id = sc.id,
                            )
                            cleanedCount++
                        }
                    }
                    is SmartCollectionRuleDecodeResult.UnsupportedVersion,
                    is SmartCollectionRuleDecodeResult.Invalid -> {
                        // CONSTRAINT: 保留高版本或损坏合集的原始 ruleJson，不阻断删标签事务。
                        skippedNames += sc.name
                    }
                }
            }
        }
        markSyncDataDirty()
        return TagDeleteResult(
            cleanedSmartCollectionCount = cleanedCount,
            skippedSmartCollectionNames = skippedNames,
        )
    }

    fun setMangaTags(mangaId: String, tagIds: Collection<String>) {
        val now = System.currentTimeMillis()
        db.transaction {
            val prevNorms = queries.selectMangaTagsWithNormByManga(mangaId).executeAsList()
                .mapTo(HashSet()) { it.normalizedName }
            val targetIds = tagIds.distinct()
            val nextNorms = HashSet<String>(targetIds.size)
            queries.deleteMangaTagByManga(mangaId)
            targetIds.forEach { tagId ->
                queries.insertMangaTag(mangaId = mangaId, tagId = tagId)
                queries.selectTagById(tagId).executeAsOneOrNull()?.let { tagRow ->
                    nextNorms += tagRow.normalizedName
                    queries.upsertSyncTombstone(
                        SYNC_ENTITY_MANGA_TAG,
                        mangaTagTombstoneKey(mangaId, tagRow.normalizedName),
                        1L,
                        now,
                    )
                }
            }
            for (removedNorm in prevNorms) {
                if (removedNorm !in nextNorms) {
                    queries.upsertSyncTombstone(
                        SYNC_ENTITY_MANGA_TAG,
                        mangaTagTombstoneKey(mangaId, removedNorm),
                        0L,
                        now,
                    )
                }
            }
        }
        markSyncDataDirty()
    }

    fun addMangaTagsByNames(mangaId: String, rawNames: Collection<String>): List<MangaTag> {
        if (rawNames.isEmpty()) return emptyList()
        val added = ArrayList<MangaTag>(rawNames.size)
        val now = System.currentTimeMillis()
        db.transaction {
            for (raw in rawNames) {
                val name = cleanTagName(raw) ?: continue
                val normalized = normalizeTagKey(name)
                val existing = queries.selectTagByNormalizedName(normalized).executeAsOneOrNull()
                val tag = if (existing != null) {
                    MangaTag(existing.id, existing.name, existing.normalizedName, existing.createdAt)
                } else {
                    val id = java.util.UUID.randomUUID().toString()
                    queries.insertTagOrIgnore(id, name, normalized, now)
                    queries.upsertSyncTombstone(SYNC_ENTITY_TAG, normalized, 1L, now)
                    val inserted = queries.selectTagByNormalizedName(normalized).executeAsOneOrNull()
                    if (inserted != null) {
                        MangaTag(inserted.id, inserted.name, inserted.normalizedName, inserted.createdAt)
                    } else {
                        MangaTag(id, name, normalized, now)
                    }
                }
                queries.insertMangaTag(mangaId = mangaId, tagId = tag.id)
                queries.upsertSyncTombstone(
                    SYNC_ENTITY_MANGA_TAG,
                    mangaTagTombstoneKey(mangaId, tag.normalizedName),
                    1L,
                    now,
                )
                added += tag
            }
        }
        if (added.isNotEmpty()) markSyncDataDirty()
        return added
    }

    fun ensureDefaultSmartCollectionsSeeded() {
        if (getPref(PREF_SMART_COLLECTIONS_SEEDED) == "1") return
        val existing = queries.selectAllSmartCollections().executeAsList()
        db.transaction {
            if (existing.isEmpty()) {
                defaultSmartCollectionPresets().forEach { preset ->
                    queries.insertSmartCollectionOrIgnore(
                        id = preset.id,
                        name = preset.name,
                        ruleJson = preset.ruleJson,
                        pinToBar = if (preset.pinToBar) 1L else 0L,
                        sortOrder = preset.sortOrder.toLong(),
                        updatedAt = preset.updatedAt,
                    )
                }
            }
            queries.upsertPref(PREF_SMART_COLLECTIONS_SEEDED, "1")
        }
    }

    fun saveSmartCollection(
        rawName: String,
        rule: SmartCollectionRule,
        pinToBar: Boolean = true,
        existingId: String? = null,
    ): Result<SmartCollection> = runCatching {
        val name = cleanTagName(rawName) ?: error("合集名称不能为空")
        val all = queries.selectAllSmartCollections().executeAsList()
        require(all.none { it.id != existingId && it.name.equals(name, ignoreCase = true) }) {
            "智能合集「$name」已存在"
        }
        val ruleJson = SmartCollectionRule.encode(rule)
        val now = System.currentTimeMillis()
        if (existingId != null) {
            val prev = all.firstOrNull { it.id == existingId }
            val sortOrder = prev?.sortOrder ?: ((all.maxOfOrNull { it.sortOrder } ?: -1L) + 1L)
            db.transaction {
                queries.updateSmartCollection(
                    name = name,
                    ruleJson = ruleJson,
                    pinToBar = if (pinToBar) 1L else 0L,
                    sortOrder = sortOrder,
                    updatedAt = now,
                    id = existingId,
                )
                queries.upsertSyncTombstone(SYNC_ENTITY_SMART_COLLECTION, existingId, 1L, now)
            }
            markSyncDataDirty()
            SmartCollection(existingId, name, ruleJson, pinToBar, sortOrder.toInt(), now)
        } else {
            val id = java.util.UUID.randomUUID().toString()
            val sortOrder = (all.maxOfOrNull { it.sortOrder } ?: -1L) + 1L
            db.transaction {
                queries.insertSmartCollectionOrIgnore(
                    id = id,
                    name = name,
                    ruleJson = ruleJson,
                    pinToBar = if (pinToBar) 1L else 0L,
                    sortOrder = sortOrder,
                    updatedAt = now,
                )
                queries.upsertSyncTombstone(SYNC_ENTITY_SMART_COLLECTION, id, 1L, now)
            }
            markSyncDataDirty()
            SmartCollection(id, name, ruleJson, pinToBar, sortOrder.toInt(), now)
        }
    }

    fun toggleSmartCollectionPin(id: String) {
        val existing = queries.selectSmartCollectionById(id).executeAsOneOrNull() ?: return
        val now = System.currentTimeMillis()
        db.transaction {
            queries.updateSmartCollection(
                name = existing.name,
                ruleJson = existing.ruleJson,
                pinToBar = if (existing.pinToBar == 0L) 1L else 0L,
                sortOrder = existing.sortOrder,
                updatedAt = now,
                id = existing.id,
            )
            queries.upsertSyncTombstone(SYNC_ENTITY_SMART_COLLECTION, existing.id, 1L, now)
        }
        markSyncDataDirty()
    }

    fun deleteSmartCollection(id: String) {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.deleteSmartCollection(id)
            queries.upsertSyncTombstone(SYNC_ENTITY_SMART_COLLECTION, id, 0L, now)
        }
        markSyncDataDirty()
    }

    fun recordUpdateFeedEntries(entries: List<UpdateFeedEntry>) {
        if (entries.isEmpty()) return
        synchronized(_updateFeed) {
            val merged = mergeUpdateFeed(_updateFeed.value, entries)
            _updateFeed.value = merged
            setPref(PREF_UPDATE_FEED, encodeUpdateFeedJson(merged))
        }
    }

    fun clearUpdateFeed() {
        synchronized(_updateFeed) {
            _updateFeed.value = emptyList()
            setPref(PREF_UPDATE_FEED, "")
        }
    }

    /** [clearAllUserData] 的结果（设置页用它给用户一句准确的提示）。 */
    data class ClearResult(
        /** 因为有下载记录而被保留的书数。 */
        val keptForDownloads: Int,
        /** 被真正删掉的书数。 */
        val removedBooks: Int,
    )

    /** 记「点过」：点开章节时调，只影响详情页灰显，与已读无关。 */
    fun setChapterOpened(chapterId: String) {
        queries.markChapterOpened(System.currentTimeMillis(), chapterId)
        markSyncDataDirty()
    }

    /**
     * 异步版（阅读器打开章节时调，别堵主线程）。
     *
     * 写完推进 [progressVersion]：详情页拿它当 key 重读章节状态。
     */
    fun setChapterOpenedAsync(chapterId: String) {
        val now = System.currentTimeMillis()
        writeScope.launch {
            queries.markChapterOpened(now, chapterId)
            markSyncDataDirty()
            _progressVersion.value += 1
        }
    }

    /**
     * 回填某章页数。阅读器取到整章图片后调用，供章节接口不直接返回页数的源使用。
     *
     * 行不存在时静默跳过：没入书架就试读的漫画没有 chapter 行，而 chapter 表
     * 有 mangaId 外键，那种场景插不进去（所以是 UPDATE 而不是 upsert）。
     */
    fun updateChapterPageCount(chapterId: String, pageCount: Int) {
        if (pageCount <= 0) return
        queries.updateChapterPageCount(pageCount.toLong(), chapterId)
    }

    /** 异步版（阅读器取页完成时调，理由同 [setPrefAsync]）。 */
    fun updateChapterPageCountAsync(chapterId: String, pageCount: Int) {
        if (pageCount <= 0) return
        writeScope.launch { queries.updateChapterPageCount(pageCount.toLong(), chapterId) }
    }

    /** 若漫画当前未记录封面地址，则异步回填首张可用页面地址（不覆盖已有封面）。 */
    fun backfillMangaCoverIfBlankAsync(mangaId: String, candidateCoverUrl: String) {
        if (mangaId.isBlank() || candidateCoverUrl.isBlank()) return
        writeScope.launch {
            try {
                val row = queries.selectMangaById(mangaId).executeAsOneOrNull() ?: return@launch
                if (!row.coverUrl.isNullOrBlank()) return@launch
                db.transaction {
                    val fresh = queries.selectMangaById(mangaId).executeAsOneOrNull() ?: return@transaction
                    if (!fresh.coverUrl.isNullOrBlank()) return@transaction
                    queries.updateMangaMetaKeepLibrary(
                        title = fresh.title,
                        source = fresh.source,
                        sourceMangaId = fresh.sourceMangaId,
                        coverUrl = candidateCoverUrl,
                        coverColorHex = fresh.coverColorHex,
                        author = fresh.author,
                        id = mangaId,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.w("Library", "backfill manga cover failed id=$mangaId", t)
            }
        }
    }

    /**
     * 本地已缓存的章节页数：源站章节 id → 页数（#30）。
     *
     * 详情页章节列表的兜底数据源：源站不给页数时，读过的章在这里有数。
     * 章节本地 id 是 `"<mangaId>#<sourceChapterId>"`，反解出源站 id 才能和
     * 详情页的 [app.gamanga.desktop.source.SourceChapter] 对上；反解不了的
     * （种子数据的 `local-1-c11` 形态）丢弃。
     */
    fun cachedPageCounts(mangaId: String): Map<String, Int> =
        chaptersOf(mangaId).mapNotNull { ch ->
            if (ch.pageCount <= 0) return@mapNotNull null
            val sourceChapterId = ch.id.substringAfter('#', "")
            if (sourceChapterId.isEmpty()) null else sourceChapterId to ch.pageCount
        }.toMap()

    /**
     * 补齐「这本书 + 这一话」的行，让书架外试读也能进历史。
     *
     * **用户实测**：「我刚刚看了个书架里没有的动漫，但是历史上并没有记录下来」。
     * 根因不在写入端（阅读器一直在写 `readingProgress`），而在读取端：
     * 历史页的 `selectHistory` 是 `readingProgress JOIN manga`，
     * 书架外的书根本没有 `manga` 行 → 进度行被 JOIN 丢掉 → 历史里什么都不显示。
     *
     * 做法：写一行 `inLibrary = 0` 的**幽灵 manga** + 一行**幽灵 chapter**。
     * - 两条都是 `INSERT OR IGNORE`：书架里已有的书原样不动（不会被降级成幽灵）；
     * - 幽灵行只服务历史/进度，所有书架语义查询都带 `inLibrary = 1` 把它们过滤掉；
     * - 幽灵章节的 `isRead` 恒为 0 且不影响统计——`selectTotalUnread` /
     *   `selectReadChapterCount` 也都带了 `inLibrary = 1`。
     *
     * 同步执行（调用方在阅读器里一话只调一次）：必须保证它先于任何进度写入落库。
     */
    fun ensureReadingRows(
        mangaId: String,
        title: String,
        source: SourceId,
        sourceMangaId: String,
        coverUrl: String?,
        chapterId: String,
        chapterName: String,
        chapterIndex: Int,
    ) {
        queries.insertGhostManga(
            id = mangaId,
            title = title,
            source = source.name,
            sourceMangaId = sourceMangaId,
            coverUrl = coverUrl?.let(Http::stripSensitiveQueryParams),
            coverColorHex = String.format("FF%06X", DEFAULT_COVER_COLOR and 0xFFFFFFL),
            author = null,
        )
        queries.insertGhostChapter(
            id = chapterId,
            mangaId = mangaId,
            name = chapterName,
            chapterIndex = chapterIndex.toLong(),
        )
    }

    fun ensureReadingRowsAsync(
        mangaId: String,
        title: String,
        source: SourceId,
        sourceMangaId: String,
        coverUrl: String?,
        chapterId: String,
        chapterName: String,
        chapterIndex: Int,
    ) {
        writeScope.launch {
            ensureReadingRows(
                mangaId = mangaId,
                title = title,
                source = source,
                sourceMangaId = sourceMangaId,
                coverUrl = coverUrl,
                chapterId = chapterId,
                chapterName = chapterName,
                chapterIndex = chapterIndex,
            )
        }
    }

    fun saveProgress(progress: ReadingProgress) {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.upsertProgress(
                mangaId = progress.mangaId,
                chapterId = progress.chapterId,
                page = progress.page.toLong(),
                totalPages = progress.totalPages.toLong(),
                updatedAt = now,
            )
            queries.upsertSyncTombstone(SYNC_ENTITY_PROGRESS, progress.mangaId, 1L, now)
        }
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    /**
     * 阅读进度变更计数（实测回详情页没有实时同步记录」）。
     *
     * 详情页的「继续阅读 · 第 N 话」是 `remember(...) { progressOf(localId) }` 算出来的，
     * 只在 key 变化时重读——从阅读器返回时 key 没变，于是永远显示进阅读器之前的旧进度。
     * 把这个计数放进 remember 的 key 里，阅读器每写一次进度详情页就重读一次。
     */
    private val _progressVersion = MutableStateFlow(0)
    val progressVersion: StateFlow<Int> = _progressVersion

    /**
     * 单本漫画的封面地址（阅读器顶栏那张 26×36 的小封面要用）。
     *
     * 阅读器的入口有多种（详情页 / 历史 / 下载页 / 书架），不是每条都带着封面地址；
     * 有 `localMangaId` 时回库查一次是最省事、也最不会漏的做法——DB 里的 `coverUrl`
     * 是入架/试读时写下的原值，拿到后 `CoverCache.localUri()` 再换成本地 `file:`。
     *
     * 同步读一行（主键查询，微秒级），只在阅读器打开时调用一次，不会卡界面。
     */
    fun coverUrlOf(mangaId: String): String? =
        runCatching { queries.selectMangaById(mangaId).executeAsOneOrNull()?.coverUrl }.getOrNull()

    /** 按本地 id 查单本漫画元数据（含已退回幽灵行的下载/历史作品，已叠加用户元数据覆写）。 */
    fun entryById(mangaId: String): MangaEntry? = runCatching {
        queries.selectMangaById(mangaId).executeAsOneOrNull()?.let { row ->
            val ov = metaOverrideOf(mangaId)
            MangaEntry(
                id = row.id,
                title = ov?.customTitle?.takeIf { it.isNotBlank() } ?: row.title,
                source = SourceId.parse(row.source) ?: SourceId.UNKNOWN,
                sourceMangaId = row.sourceMangaId,
                coverUrl = row.coverUrl,
                author = ov?.customAuthor?.takeIf { it.isNotBlank() } ?: row.author,
            )
        }
    }.getOrNull()

    fun metaOverrideOf(mangaId: String): MangaMetaOverride? = runCatching {
        queries.selectMangaMetaOverrideByManga(mangaId).executeAsOneOrNull()?.let { row ->
            MangaMetaOverride(
                mangaId = row.mangaId,
                customTitle = row.customTitle,
                customAuthor = row.customAuthor,
                customDescription = row.customDescription,
                customYear = row.customYear?.toInt(),
                updatedAt = row.updatedAt,
            )
        }
    }.getOrNull()

    fun applyMetaOverride(
        mangaId: String,
        manga: app.gamanga.desktop.source.SourceManga,
    ): app.gamanga.desktop.source.SourceManga {
        val ov = metaOverrideOf(mangaId) ?: return manga
        return manga.copy(
            title = ov.customTitle?.takeIf { it.isNotBlank() } ?: manga.title,
            author = ov.customAuthor?.takeIf { it.isNotBlank() } ?: manga.author,
            description = ov.customDescription?.takeIf { it.isNotBlank() } ?: manga.description,
            year = ov.customYear ?: manga.year,
        )
    }

    fun saveMangaMetaOverride(
        mangaId: String,
        customTitle: String?,
        customAuthor: String?,
        customDescription: String?,
        customYear: Int?,
        fallbackManga: app.gamanga.desktop.source.SourceManga? = null,
        sourceType: SourceId? = null,
    ) {
        val cleanTitle = customTitle?.trim()?.takeIf { it.isNotEmpty() }
        val cleanAuthor = customAuthor?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDesc = customDescription?.trim()?.takeIf { it.isNotEmpty() }
        val cleanYear = customYear?.takeIf { it in 1900..2100 }
        if (cleanTitle == null && cleanAuthor == null && cleanDesc == null && cleanYear == null) {
            clearMangaMetaOverride(mangaId)
            return
        }
        val now = System.currentTimeMillis()
        db.transaction {
            if (queries.selectMangaById(mangaId).executeAsOneOrNull() == null) {
                val inferredType = sourceType ?: SourceId.fromMangaId(mangaId) ?: SourceId.UNKNOWN
                val sourceId = fallbackManga?.sourceId ?: sourceMangaIdOf(mangaId)
                val baseTitle = fallbackManga?.title ?: cleanTitle ?: sourceId
                queries.insertGhostManga(
                    id = mangaId,
                    title = baseTitle,
                    source = inferredType.name,
                    sourceMangaId = sourceId,
                    coverUrl = fallbackManga?.coverUrl,
                    coverColorHex = String.format("FF%06X", DEFAULT_COVER_COLOR and 0xFFFFFFL),
                    author = fallbackManga?.author,
                )
            }
            queries.upsertMangaMetaOverride(
                mangaId = mangaId,
                customTitle = cleanTitle,
                customAuthor = cleanAuthor,
                customDescription = cleanDesc,
                customYear = cleanYear?.toLong(),
                updatedAt = now,
            )
            queries.upsertSyncTombstone(SYNC_ENTITY_META_OVERRIDE, mangaId, 1L, now)
        }
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    fun clearMangaMetaOverride(mangaId: String) {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.deleteMangaMetaOverride(mangaId)
            queries.upsertSyncTombstone(SYNC_ENTITY_META_OVERRIDE, mangaId, 0L, now)
        }
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    /** 检查该漫画是否仍有任意离线下载记录（换源时用于决定是否保留旧源下载目录）。 */
    fun hasDownloads(mangaId: String): Boolean =
        db.downloadQueries.hasDownloadsForManga(mangaId).executeAsOneOrNull() != null

    /** 某本书的阅读进度（打开阅读器时定位到上次那一话）。 */
    fun progressOf(mangaId: String): ReadingProgress? =
        queries.selectProgressByManga(mangaId).executeAsOneOrNull()?.let {
            ReadingProgress(it.mangaId, it.chapterId, it.page.toInt(), it.totalPages.toInt())
        }

    /**
     * 删掉一本书的阅读进度 = 从「历史」里移除这条记录（实测）。
     *
     * 只删 progress 行，不动书架/章节/已下载文件——用户要的是「别再出现在历史里」，
     * 不是把书移出书架。
     */
    fun deleteProgress(mangaId: String) {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.deleteProgressByManga(mangaId)
            queries.upsertSyncTombstone(SYNC_ENTITY_PROGRESS, mangaId, 0L, now)
        }
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    /** 清空全部阅读历史记录（仅删 readingProgress 表，不动书架收藏与已下载章节）。 */
    fun clearAllProgress() {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.deleteAllProgress()
            queries.upsertSyncTombstone(SYNC_ENTITY_PROGRESS, "*", 0L, now)
        }
        markSyncDataDirty()
        _progressVersion.value += 1
    }

    /**
     * 把一条被删掉的历史记录原子条件写回（历史页「从历史移除」的 6 秒回撤）。
     *
     * CONSTRAINT: 仅在作品仍存在且进度行仍缺失时写入并保留原始 `updatedAt`，
     * 绝不覆写撤销期间另一窗口或操作产生的最新阅读进度。
     */
    fun restoreHistory(entry: HistoryEntry): RestoreHistoryResult {
        val outcome = db.transactionWithResult {
            if (queries.selectMangaById(entry.mangaId).executeAsOneOrNull() == null) {
                return@transactionWithResult RestoreHistoryResult.SKIPPED_MANGA_MISSING
            }
            if (queries.selectProgressByManga(entry.mangaId).executeAsOneOrNull() != null) {
                return@transactionWithResult RestoreHistoryResult.SKIPPED_NEWER_PROGRESS
            }
            queries.insertProgressIfAbsentAndMangaExists(
                mangaId = entry.mangaId,
                chapterId = entry.chapterId,
                page = entry.page.toLong(),
                totalPages = entry.totalPages.toLong(),
                updatedAt = entry.updatedAt,
            )
            RestoreHistoryResult.RESTORED
        }
        if (outcome == RestoreHistoryResult.RESTORED) {
            markSyncDataDirty()
            _progressVersion.value += 1
        }
        return outcome
    }

    // ---- 键值 ----

    fun getPref(key: String): String? = queries.selectPref(key).executeAsOneOrNull()

    fun allPrefs(): Map<String, String> =
        queries.selectAllPrefs().executeAsList().associate { it.key to it.value_ }

    fun allPrefsWithUpdatedAt(): Map<String, Pair<String, Long>> =
        queries.selectAllPrefsWithUpdatedAt().executeAsList()
            .associate { it.key to (it.value_ to it.updatedAt) }

    fun setPref(key: String, value: String) {
        queries.upsertPrefWithTimestamp(key, value, System.currentTimeMillis())
        if (!app.gamanga.desktop.data.backup.isDeviceLocalPrefKey(key)) {
            markSyncDataDirty()
        }
    }

    /**
     * 事务内批量持久化偏好键值对，返回实际写入的键集合。
     * 仅负责值持久化，不触发运行期服务副作用（由调用方按需派发）。
     */
    fun setPrefsBatch(entries: Map<String, String>): Set<String> {
        if (entries.isEmpty()) return emptySet()
        val now = System.currentTimeMillis()
        db.transaction {
            entries.forEach { (key, value) ->
                queries.upsertPrefWithTimestamp(key, value, now)
            }
        }
        if (entries.keys.any { !app.gamanga.desktop.data.backup.isDeviceLocalPrefKey(it) }) {
            markSyncDataDirty()
        }
        return entries.keys.toSet()
    }

    /**
     * 异步写 prefs（fire-and-forget）。
     * 单线程调度器保证同一个 key 的写入按提交顺序生效。
     */
    fun setPrefAsync(key: String, value: String) {
        val now = System.currentTimeMillis()
        writeScope.launch {
            queries.upsertPrefWithTimestamp(key, value, now)
            if (!app.gamanga.desktop.data.backup.isDeviceLocalPrefKey(key)) {
                markSyncDataDirty()
            }
        }
    }

    /** 阻塞等待单线程异步写队列中的前置任务全部落盘（用于配置导出或测试一致性）。 */
    fun flushAsyncWrites() {
        runCatching { writeExecutor.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS) }
    }

    fun isSourceDownloadOptInAllowed(sourceId: SourceId): Boolean =
        getPref(downloadOptInPrefKey(sourceId)) == "1"

    fun setSourceDownloadOptInAllowed(sourceId: SourceId, allow: Boolean) {
        setPref(downloadOptInPrefKey(sourceId), if (allow) "1" else "0")
    }

    fun readerPrefOf(mangaId: String): ReaderSettings? =
        queries.selectMangaReaderPref(mangaId).executeAsOneOrNull()?.let { row ->
            val gapDp = getPref(ReaderSettings.KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX + mangaId)
                ?.toIntOrNull()
                ?.let(ReaderSettings::normalizeDoublePageGap)
                ?: getPref(ReaderSettings.KEY_DOUBLE_PAGE_GAP)
                    ?.toIntOrNull()
                    ?.let(ReaderSettings::normalizeDoublePageGap)
                ?: ReaderSettings.DEFAULT_DOUBLE_PAGE_GAP_DP
            val antiMoireMode = AntiMoireMode.of(
                getPref(ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX + mangaId)
                    ?.takeIf { it.isNotEmpty() }
                    ?: getPref(ReaderSettings.KEY_ANTI_MOIRE),
            )
            val guidedView = (getPref(ReaderSettings.KEY_MANGA_GUIDED_VIEW_PREFIX + mangaId)
                ?.takeIf { it.isNotEmpty() }
                ?: getPref(ReaderSettings.KEY_GUIDED_VIEW)) == "1"
            ReaderSettings(
                mode = ReaderMode.of(row.mode),
                zoom = row.zoom.toFloat().coerceIn(ReaderSettings.ZOOM_MIN, ReaderSettings.ZOOM_MAX),
                direction = ReaderDirection.of(row.direction),
                coverOffset = row.coverOffset != 0L,
                doublePageGapDp = gapDp,
                antiMoireMode = antiMoireMode,
                guidedView = guidedView,
            )
        }

    fun saveMangaReaderPref(mangaId: String, settings: ReaderSettings) {
        queries.upsertMangaReaderPref(
            mangaId = mangaId,
            mode = settings.mode.name,
            direction = settings.direction.name,
            zoom = settings.zoom.toDouble(),
            coverOffset = if (settings.coverOffset) 1L else 0L,
            updatedAt = System.currentTimeMillis(),
        )
        setPref(
            ReaderSettings.KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX + mangaId,
            ReaderSettings.normalizeDoublePageGap(settings.doublePageGapDp).toString(),
        )
        setPref(
            ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX + mangaId,
            settings.antiMoireMode.prefValue,
        )
        setPref(
            ReaderSettings.KEY_MANGA_GUIDED_VIEW_PREFIX + mangaId,
            if (settings.guidedView) "1" else "0",
        )
        markSyncDataDirty()
    }

    fun saveMangaReaderPrefAsync(mangaId: String, settings: ReaderSettings) {
        writeScope.launch { saveMangaReaderPref(mangaId, settings) }
    }

    fun deleteMangaReaderPrefAsync(mangaId: String) {
        writeScope.launch {
            queries.deleteMangaReaderPref(mangaId)
            setPref(ReaderSettings.KEY_MANGA_DOUBLE_PAGE_GAP_PREFIX + mangaId, "")
            setPref(ReaderSettings.KEY_MANGA_ANTI_MOIRE_PREFIX + mangaId, "")
            setPref(ReaderSettings.KEY_MANGA_GUIDED_VIEW_PREFIX + mangaId, "")
        }
    }

    data class BookmarkEntry(
        val id: String,
        val mangaId: String,
        val chapterId: String,
        val chapterName: String,
        val page: Int,
        val note: String,
        val createdAt: Long,
    )

    fun bookmarksOf(mangaId: String): List<BookmarkEntry> =
        queries.selectBookmarksByManga(mangaId).executeAsList().map { row ->
            BookmarkEntry(
                id = row.id,
                mangaId = row.mangaId,
                chapterId = row.chapterId,
                chapterName = row.chapterName,
                page = row.page.toInt(),
                note = row.note,
                createdAt = row.createdAt,
            )
        }

    fun toggleBookmark(
        mangaId: String,
        chapterId: String,
        chapterName: String,
        page: Int,
        note: String = "",
    ): Boolean {
        val normalizedChId = normalizeBookmarkChapterId(mangaId, chapterId)
        val matching = queries.selectBookmarksByManga(mangaId).executeAsList().filter { row ->
            row.page.toInt() == page && normalizeBookmarkChapterId(mangaId, row.chapterId) == normalizedChId
        }
        val now = System.currentTimeMillis()
        if (matching.isNotEmpty()) {
            db.transaction {
                matching.forEach { row ->
                    queries.deleteBookmarkById(row.id)
                    queries.upsertSyncTombstone(SYNC_ENTITY_BOOKMARK, row.id, 0L, now)
                    queries.upsertSyncTombstone(
                        SYNC_ENTITY_BOOKMARK,
                        bookmarkTombstoneKey(row.mangaId, row.chapterId, row.page),
                        0L,
                        now,
                    )
                }
            }
            markSyncDataDirty()
            return false
        }
        val id = "$mangaId|$normalizedChId|$page"
        db.transaction {
            queries.upsertBookmark(
                id = id,
                mangaId = mangaId,
                chapterId = normalizedChId,
                chapterName = chapterName,
                page = page.toLong(),
                note = note,
                createdAt = now,
            )
            queries.upsertSyncTombstone(SYNC_ENTITY_BOOKMARK, id, 1L, now)
            queries.upsertSyncTombstone(
                SYNC_ENTITY_BOOKMARK,
                bookmarkTombstoneKey(mangaId, normalizedChId, page.toLong()),
                1L,
                now,
            )
        }
        markSyncDataDirty()
        return true
    }

    fun deleteBookmark(id: String) {
        val now = System.currentTimeMillis()
        db.transaction {
            val row = queries.selectAllBookmarks().executeAsList().firstOrNull { it.id == id }
            queries.deleteBookmarkById(id)
            queries.upsertSyncTombstone(SYNC_ENTITY_BOOKMARK, id, 0L, now)
            row?.let {
                queries.upsertSyncTombstone(
                    SYNC_ENTITY_BOOKMARK,
                    bookmarkTombstoneKey(it.mangaId, it.chapterId, it.page),
                    0L,
                    now,
                )
            }
        }
        markSyncDataDirty()
    }

    /** 恢复被删除的书签（阅读器书签面板撤回用）。 */
    fun restoreBookmark(bookmark: BookmarkEntry) {
        val now = System.currentTimeMillis()
        db.transaction {
            queries.upsertBookmark(
                id = bookmark.id,
                mangaId = bookmark.mangaId,
                chapterId = bookmark.chapterId,
                chapterName = bookmark.chapterName,
                page = bookmark.page.toLong(),
                note = bookmark.note,
                createdAt = bookmark.createdAt,
            )
            queries.upsertSyncTombstone(SYNC_ENTITY_BOOKMARK, bookmark.id, 1L, now)
            queries.upsertSyncTombstone(
                SYNC_ENTITY_BOOKMARK,
                bookmarkTombstoneKey(bookmark.mangaId, bookmark.chapterId, bookmark.page.toLong()),
                1L,
                now,
            )
        }
        markSyncDataDirty()
    }

    /**
     * 异步落阅读进度（阅读器滚动停稳时每页都调，理由同 [setPrefAsync]）。
     * [markChapterRead] 顺带把该话标记已读——和进度写同一个写线程，不会半套。
     */
    fun saveProgressAsync(progress: ReadingProgress, markChapterRead: Boolean = false) {
        writeScope.launch {
            val now = System.currentTimeMillis()
            db.transaction {
                queries.upsertProgress(
                    mangaId = progress.mangaId,
                    chapterId = progress.chapterId,
                    page = progress.page.toLong(),
                    totalPages = progress.totalPages.toLong(),
                    updatedAt = now,
                )
                queries.upsertSyncTombstone(SYNC_ENTITY_PROGRESS, progress.mangaId, 1L, now)
                if (markChapterRead) {
                    queries.markChapterReadAt(now, progress.chapterId)
                    queries.upsertSyncTombstone(SYNC_ENTITY_CHAPTER_READ, progress.chapterId, 1L, now)
                }
            }
            markSyncDataDirty()
            // 在写线程里自增：详情页 collect 到这个值就重读进度（见 progressVersion 注释）
            _progressVersion.value += 1
        }
    }

    /** 是否开启请求护栏（分源令牌桶限速 + 随机抖动），默认开启。 */
    fun isRateLimitEnabled(): Boolean = getPref(PREF_RATE_LIMIT_ENABLED) != "0"

    fun setRateLimitEnabled(enabled: Boolean) {
        setPref(PREF_RATE_LIMIT_ENABLED, if (enabled) "1" else "0")
    }

    /** 读取各在线源的独立代理策略配置（兼容旧 "0"/"1" 开关与动态插件源持久化键）。 */
    fun loadSourceProxyOverrides(): Map<SourceId, app.gamanga.desktop.source.SourceProxyConfig> {
        val result = linkedMapOf<SourceId, app.gamanga.desktop.source.SourceProxyConfig>()
        val candidateIds = buildSet<SourceId> {
            SourceId.ALL_KNOWN_BUILTINS.filterNot { it.isLocal }.forEach { add(it) }
            allPrefs().keys
                .filter { it.startsWith("proxy.source.") }
                .forEach { key ->
                    val rest = key.removePrefix("proxy.source.")
                    val rawId = when {
                        rest.endsWith(".host") -> rest.removeSuffix(".host")
                        rest.endsWith(".port") -> rest.removeSuffix(".port")
                        rest.endsWith(".protocol") -> rest.removeSuffix(".protocol")
                        else -> rest
                    }
                    SourceId.parse(rawId)?.takeUnless { it.isLocal }?.let { add(it) }
                }
        }
        candidateIds.forEach { type ->
            val rawMode = getPref(proxySourcePrefKey(type))?.trim()
            val mode = when (rawMode?.uppercase()) {
                "0", "DIRECT" -> app.gamanga.desktop.source.SourceProxyMode.DIRECT
                "CUSTOM" -> app.gamanga.desktop.source.SourceProxyMode.CUSTOM
                else -> app.gamanga.desktop.source.SourceProxyMode.FOLLOW_GLOBAL
            }
            val host = getPref(proxySourceHostKey(type))?.trim()?.ifBlank { null }
            val port = getPref(proxySourcePortKey(type))?.trim()?.toIntOrNull() ?: 0
            val protocol = getPref(proxySourceProtocolKey(type))?.trim()?.uppercase()
                ?.takeIf { it == "HTTP" || it == "SOCKS5" } ?: "HTTP"
            result[type] = app.gamanga.desktop.source.SourceProxyConfig(
                mode = mode,
                host = host,
                port = port,
                protocol = protocol,
            )
        }
        return result
    }

    /** 保存各在线源的独立代理配置。 */
    fun saveSourceProxyOverrides(overrides: Map<SourceId, app.gamanga.desktop.source.SourceProxyConfig>) {
        overrides.forEach { (type, cfg) ->
            if (type.isLocal) return@forEach
            val serializedMode = when (cfg.mode) {
                app.gamanga.desktop.source.SourceProxyMode.FOLLOW_GLOBAL -> "1"
                app.gamanga.desktop.source.SourceProxyMode.DIRECT -> "0"
                app.gamanga.desktop.source.SourceProxyMode.CUSTOM -> "CUSTOM"
            }
            setPref(proxySourcePrefKey(type), serializedMode)
            setPref(proxySourceHostKey(type), cfg.host?.trim().orEmpty())
            setPref(proxySourcePortKey(type), if (cfg.port in 1..65535) cfg.port.toString() else "")
            setPref(proxySourceProtocolKey(type), cfg.protocol)
        }
    }

    companion object {
        const val PREF_WINDOW_SIZE = "window.size"

        /** 关闭主窗口时是否隐藏到系统托盘而非退出（"1" 隐藏，其余退出）。 */
        const val PREF_CLOSE_TO_TRAY = "window.closeToTray"

        /** 置顶 id 列表（逗号分隔，按置顶先后）。。 */
        const val PREF_PINNED = "library.pinned"

        /**
         * 浏览历史（JSON 数组，见 [BrowseHistoryStore]）。。
         *
         * 与阅读进度历史**完全独立**：这里只记「在浏览页点开过」，没读过也算。
         */
        const val PREF_BROWSE_HISTORY = "browse.history"

        const val PREF_SEARCH_HISTORY = "search.history"

        private const val PREF_STATS_REMOVED_MANGA_META = "stats.removedMangaMeta"
        private const val MAX_REMOVED_STATS_SNAPSHOTS = 500

        // ---- HTTP 代理----

        /** 全局代理开关（"1" 开 / 其他关）。 */
        const val PREF_PROXY_ENABLED = "proxy.enabled"

        /** 代理地址（host，可空）。 */
        const val PREF_PROXY_HOST = "proxy.host"

        /** 代理端口（1~65535）。 */
        const val PREF_PROXY_PORT = "proxy.port"

        /** 代理协议：HTTP / SOCKS5（缺省 HTTP）。 */
        const val PREF_PROXY_PROTOCOL = "proxy.protocol"

        /** 单源代理模式（"0" = 直连，"1"/缺失 = 跟随全局，"CUSTOM" = 独立代理）。 */
        fun proxySourcePrefKey(type: SourceId) = "proxy.source.${type.raw}"

        fun proxySourceHostKey(type: SourceId) = "proxy.source.${type.raw}.host"

        fun proxySourcePortKey(type: SourceId) = "proxy.source.${type.raw}.port"

        fun proxySourceProtocolKey(type: SourceId) = "proxy.source.${type.raw}.protocol"

        /** 分源请求限速与随机 Jitter 护栏开关（缺省/"1" = 开启，"0" = 关闭）。 */
        const val PREF_RATE_LIMIT_ENABLED = "network.rateLimit.enabled"

        /** 下载缓存根目录（空 = 默认 `%LOCALAPPDATA%\Gamanga\downloads`）。。 */
        const val PREF_DOWNLOAD_ROOT = "download.root"

        /** 本地书库根目录（空 = 默认 `%LOCALAPPDATA%\Gamanga\local-library`）。 */
        const val PREF_LOCAL_LIBRARY_ROOT = "local.library.root"

        /** 本地书库主动移出后忽略刷新重扫的路径列表。 */
        const val PREF_LOCAL_IGNORED_PATHS = "local_ignored_paths"

        /** 加入增量刷新列表的 SMB 共享扫描目录。 */
        const val PREF_SMB_WATCH_ROOTS = "local_smb_watch_roots"

        /** 截图自定义保存目录（空 = 默认用户图片/Gaaa漫画）。 */
        const val PREF_SCREENSHOT_DIR = "reader_screenshot_dir"

        /** 书架更新流记录（JSON 数组）。 */
        const val PREF_UPDATE_FEED = "library.updateFeed.v1"

        /** 下载章节间并发数（1~8，默认 2）。。 */
        const val PREF_DOWNLOAD_CONCURRENCY = "download.concurrency"

        /** 通用单源下载确认开关偏好键。 */
        fun downloadOptInPrefKey(sourceId: SourceId) = "source.download.optIn.${sourceId.raw}"

        /** 详情页章节「话 / 卷」默认视图记忆前缀。 */
        const val PREF_DETAIL_CHAPTER_TAB_PREFIX = "detail.chapterTab."

        /** 源站导出的 cookie 持久化 key（M3/M4 原生适配器读取）。 */
        fun cookiePrefKey(domain: String) = "cookies.$domain"

        /** 本地漫画 id → 源站 id（`plugin:demo:123` → `123`）。 */
        fun sourceMangaIdOf(localId: String): String {
            val trimmed = localId.trim()
            if (trimmed.startsWith(SourceId.PLUGIN_PREFIX, ignoreCase = true)) {
                val secondColon = trimmed.indexOf(':', startIndex = SourceId.PLUGIN_PREFIX.length)
                if (secondColon > SourceId.PLUGIN_PREFIX.length) {
                    return trimmed.substring(secondColon + 1)
                }
            }
            return localId.substringAfter(':', localId)
        }

        /**
         * 本地章节 id → 源站章节 id（`plugin:demo:228#3276` → `3276`）。
         *
         * **必须按第一个 `#` 切**：部分源的**源站章节 id 自己就带 `#`**
         * （`series#<uuid>`），本地 id 于是长这样：
         * `plugin:demo:series#series#<uuid>`。
         * 用 `substringAfterLast('#')` 会把 `series#` 前缀一起切掉，
         * 还原出的源站 id 就是错的 → 下载键对不上 → 断网时「该话无图片」。
         * 而 `localMangaId`（`<source>:<sourceMangaId>`）本身不含 `#`，所以第一个 `#` 之后就是源站 id。
         */
        fun sourceChapterIdOf(localChapterId: String) =
            localChapterId.substringAfter('#', localChapterId)

        /**
         * 规范化书签表中的章节 ID，兼容历史重定位误写入的 `<mangaId>#<sourceChapterId>` 前缀。
         */
        fun normalizeBookmarkChapterId(mangaId: String, rawChapterId: String): String {
            val exactPrefix = "$mangaId#"
            if (rawChapterId.startsWith(exactPrefix)) {
                return rawChapterId.removePrefix(exactPrefix)
            }
            if (rawChapterId.startsWith("${SourceId.LOCAL.idPrefix}:") && '#' in rawChapterId) {
                return rawChapterId.substringAfter('#')
            }
            return rawChapterId
        }

        /** 无封面占位色（mihon 风格淡色 ARGB）。 */
        const val DEFAULT_COVER_COLOR: Long = 0xFFB5D4F4L

        const val SYNC_ENTITY_FAVORITE = "FAVORITE"
        const val SYNC_ENTITY_TAG = "TAG"
        const val SYNC_ENTITY_MANGA_TAG = "MANGA_TAG"
        const val SYNC_ENTITY_SMART_COLLECTION = "SMART_COLLECTION"
        const val SYNC_ENTITY_LOCAL_AGGREGATE = "LOCAL_AGGREGATE"
        const val SYNC_ENTITY_LIBRARY_MEMBERSHIP = "LIBRARY_MEMBERSHIP"
        const val SYNC_ENTITY_CATEGORY = "CATEGORY"
        const val SYNC_ENTITY_MANGA_CATEGORY = "MANGA_CATEGORY"
        const val SYNC_ENTITY_BOOKMARK = "BOOKMARK"
        const val SYNC_ENTITY_CHAPTER_READ = "CHAPTER_READ"
        const val SYNC_ENTITY_PROGRESS = "PROGRESS"
        const val SYNC_ENTITY_META_OVERRIDE = "META_OVERRIDE"
        const val SYNC_ENTITY_READING_STATS_CLEAR = "READING_STATS_CLEAR"

        /** 构造漫画-标签墓碑复合键（使用规范化标签名隔离跨设备 UUID 差异）。 */
        fun mangaTagTombstoneKey(mangaId: String, normalizedTagName: String): String =
            "$mangaId|$normalizedTagName"

        /** 构造漫画-分类墓碑复合键（使用分类名隔离跨设备 UUID 差异）。 */
        fun mangaCategoryTombstoneKey(mangaId: String, categoryName: String): String =
            "$mangaId|name:${categoryName.trim()}"

        /** 构造书签墓碑稳定坐标键。 */
        fun bookmarkTombstoneKey(mangaId: String, chapterId: String, page: Long): String =
            "$mangaId|$chapterId|$page"

        /**
         * 示例数据的固定 id。真实漫画的 id 由源站数据生成，不会长这样；
         * [purgeDemoData] 用它做「这条是不是示例数据」的第一道判据。
         */
        private val DEMO_MANGA_IDS = setOf("local-1", "local-2", "local-3", "local-4", "local-5", "local-6")

        private val seedManga: List<Unit> = emptyList()
    }

    fun isLocalAggregateBook(mangaId: String): Boolean =
        queries.selectLocalAggregateBookByManga(mangaId).executeAsOneOrNull() != null

    fun aggregateVolumesOf(mangaId: String): List<AggregateVolumeRef> {
        val row = queries.selectLocalAggregateBookByManga(mangaId).executeAsOneOrNull() ?: return emptyList()
        return LocalAggregateStore.decodeVolumesJson(row.volumeSourcesJson)
    }

    /**
     * 将多部本地单行本在应用库层聚合为一部漫画（按给定卷顺序编排章节），
     * 不移动、不重命名磁盘或远端原始文件，并保留原单行本行以便随时可逆拆分。
     */
    fun aggregateLocalBooks(
        title: String,
        orderedMangaIds: List<String>,
        addToShelf: Boolean? = null,
    ): String? {
        val distinctIds = orderedMangaIds.distinct()
        if (distinctIds.size < 2) return null

        val alreadyAggregatedIds = queries.selectAllLocalAggregateBooks().executeAsList()
            .flatMapTo(HashSet()) { row ->
                LocalAggregateStore.decodeVolumesJson(row.volumeSourcesJson).map { it.originalMangaId }
            }
        val sourceRows = distinctIds.mapNotNull { id ->
            if (id in alreadyAggregatedIds) return@mapNotNull null
            val row = queries.selectMangaById(id).executeAsOneOrNull() ?: return@mapNotNull null
            if (row.source != SourceId.LOCAL.name) return@mapNotNull null
            if (LocalAggregateStore.isAggregateSourceId(row.sourceMangaId)) return@mapNotNull null
            if (app.gamanga.desktop.source.WebDavLibrarySource.isWebDavMangaId(row.sourceMangaId)) return@mapNotNull null
            row
        }
        if (sourceRows.size < 2) return null

        val finalTitle = title.trim().ifBlank {
            LocalAggregateStore.suggestAggregateTitle(sourceRows.map { it.title })
        }
        val aggSourceId = LocalAggregateStore.newAggregateSourceId()
        val aggMangaId = "local:$aggSourceId"
        val now = System.currentTimeMillis()
        val putInShelf = addToShelf ?: sourceRows.any { it.inLibrary == 1L }

        val firstCover = sourceRows.firstNotNullOfOrNull { it.coverUrl?.takeIf(String::isNotBlank) }
        val firstColor = sourceRows.firstNotNullOfOrNull { it.coverColorHex?.takeIf(String::isNotBlank) }
        val firstAuthor = sourceRows.firstNotNullOfOrNull { it.author?.takeIf(String::isNotBlank) }

        val volumeRefs = sourceRows.mapIndexed { idx, row ->
            AggregateVolumeRef(
                originalMangaId = row.id,
                sourceMangaId = row.sourceMangaId,
                title = row.title,
                volumeLabel = LocalAggregateStore.extractVolumeLabel(row.title, idx),
                wasInShelf = row.inLibrary == 1L,
            )
        }

        val allMangaCats = queries.selectAllMangaCategories().executeAsList()
        val allMangaTags = queries.selectAllMangaTags().executeAsList()
        val sourceIdSet = sourceRows.mapTo(HashSet()) { it.id }
        val mergedCategoryIds = allMangaCats.filter { it.mangaId in sourceIdSet }.mapTo(LinkedHashSet()) { it.categoryId }
        val mergedTagIds = allMangaTags.filter { it.mangaId in sourceIdSet }.mapTo(LinkedHashSet()) { it.tagId }

        db.transaction {
            queries.insertLocalManga(
                id = aggMangaId,
                title = finalTitle,
                source = SourceId.LOCAL.name,
                sourceMangaId = aggSourceId,
                coverUrl = firstCover,
                coverColorHex = firstColor,
                author = firstAuthor,
                addedAt = now,
                inLibrary = if (putInShelf) 1L else 0L,
            )
            queries.upsertLocalAggregateBook(
                mangaId = aggMangaId,
                title = finalTitle,
                volumeSourcesJson = LocalAggregateStore.encodeVolumesJson(volumeRefs),
                updatedAt = now,
            )

            val seenSourceChapterIds = HashSet<String>()
            val oldToNewChapterId = HashMap<String, String>()
            var chapterOrder = 0L

            sourceRows.forEachIndexed { volIdx, volRow ->
                val volLabel = volumeRefs[volIdx].volumeLabel
                val chapters = queries.selectChaptersByManga(volRow.id).executeAsList()
                chapters.forEach { ch ->
                    val srcChapterId = ch.id.substringAfter('#', ch.id)
                    if (!seenSourceChapterIds.add(srcChapterId)) return@forEach
                    val newChapterId = "$aggMangaId#$srcChapterId"
                    val displayName = when {
                        chapters.size == 1 && ch.name.equals(volRow.title, ignoreCase = true) -> volLabel
                        ch.name.startsWith(volLabel, ignoreCase = true) -> ch.name
                        else -> "$volLabel · ${ch.name}"
                    }
                    queries.insertChapter(
                        id = newChapterId,
                        mangaId = aggMangaId,
                        name = displayName,
                        chapterIndex = chapterOrder++,
                        isRead = ch.isRead,
                        pageCount = ch.pageCount,
                        lastOpenedAt = ch.lastOpenedAt,
                    )
                    if (ch.isRead == 1L && ch.readAt > 0L) {
                        queries.markChapterReadAt(readAt = ch.readAt, id = newChapterId)
                    }
                    oldToNewChapterId[ch.id] = newChapterId
                }
            }

            val latestProgress = sourceRows
                .mapNotNull { queries.selectProgressByManga(it.id).executeAsOneOrNull() }
                .maxByOrNull { it.updatedAt }
            if (latestProgress != null) {
                val mappedChapterId = oldToNewChapterId[latestProgress.chapterId]
                if (mappedChapterId != null) {
                    queries.upsertProgress(
                        mangaId = aggMangaId,
                        chapterId = mappedChapterId,
                        page = latestProgress.page,
                        totalPages = latestProgress.totalPages,
                        updatedAt = latestProgress.updatedAt,
                    )
                }
            }

            mergedCategoryIds.forEach { catId ->
                queries.insertMangaCategory(mangaId = aggMangaId, categoryId = catId)
            }
            mergedTagIds.forEach { tagId ->
                queries.insertMangaTag(mangaId = aggMangaId, tagId = tagId)
            }

            // 聚合后原独立单行本退出主书架，避免书架重复展示；仍留在本地库表中以支持随时可逆拆分。
            sourceRows.forEach { volRow ->
                if (volRow.inLibrary == 1L) {
                    queries.setLibraryFlag(inLibrary = 0L, id = volRow.id)
                }
            }
            queries.upsertSyncTombstone(SYNC_ENTITY_LOCAL_AGGREGATE, aggMangaId, 1L, now)
        }

        markSyncDataDirty()
        return aggMangaId
    }

    /**
     * 将聚合漫画可逆拆分为原独立单行本，并将聚合期间新增的已读状态与阅读进度写回原单行本。
     */
    fun unaggregateLocalBook(aggregateMangaId: String): List<String> {
        val aggRow = queries.selectLocalAggregateBookByManga(aggregateMangaId).executeAsOneOrNull() ?: return emptyList()
        val aggManga = queries.selectMangaById(aggregateMangaId).executeAsOneOrNull()
        val volumes = LocalAggregateStore.decodeVolumesJson(aggRow.volumeSourcesJson)
        val existingPairs = volumes.mapNotNull { ref ->
            queries.selectMangaById(ref.originalMangaId).executeAsOneOrNull()?.let { ref to it }
        }
        val aggChaptersBySrcId = queries.selectChaptersByManga(aggregateMangaId)
            .executeAsList()
            .associateBy { it.id.substringAfter('#', it.id) }
        val aggProgress = queries.selectProgressByManga(aggregateMangaId).executeAsOneOrNull()
        val aggProgressSrcChapterId = aggProgress?.chapterId?.substringAfter('#', aggProgress.chapterId)
        val aggBookmarks = bookmarksOf(aggregateMangaId)
        val restoredIds = ArrayList<String>(existingPairs.size)
        val now = System.currentTimeMillis()

        db.transaction {
            existingPairs.forEach { (ref, origManga) ->
                restoredIds += origManga.id
                if (ref.wasInShelf || aggManga?.inLibrary == 1L) {
                    queries.setLibraryFlag(inLibrary = 1L, id = origManga.id)
                    queries.upsertSyncTombstone(SYNC_ENTITY_LIBRARY_MEMBERSHIP, origManga.id, 1L, now)
                }
                val origChapters = queries.selectChaptersByManga(origManga.id).executeAsList()
                val origChaptersBySrcId = origChapters.associateBy { it.id.substringAfter('#', it.id) }
                origChapters.forEach { origCh ->
                    val srcId = origCh.id.substringAfter('#', origCh.id)
                    val aggCh = aggChaptersBySrcId[srcId] ?: return@forEach
                    if (aggCh.isRead == 1L && origCh.isRead == 0L) {
                        val readAt = if (aggCh.readAt > 0L) aggCh.readAt else now
                        queries.markChapterReadAt(readAt = readAt, id = origCh.id)
                    }
                    if (aggCh.lastOpenedAt > origCh.lastOpenedAt) {
                        queries.markChapterOpened(lastOpenedAt = aggCh.lastOpenedAt, id = origCh.id)
                    }
                    if (aggProgress != null && aggProgressSrcChapterId == srcId) {
                        val existingProg = queries.selectProgressByManga(origManga.id).executeAsOneOrNull()
                        if (existingProg == null || aggProgress.updatedAt >= existingProg.updatedAt) {
                            queries.upsertProgress(
                                mangaId = origManga.id,
                                chapterId = origCh.id,
                                page = aggProgress.page,
                                totalPages = aggProgress.totalPages,
                                updatedAt = aggProgress.updatedAt,
                            )
                        }
                    }
                }
                aggBookmarks.forEach { bm ->
                    val bmSrcId = normalizeBookmarkChapterId(aggregateMangaId, bm.chapterId)
                    val targetCh = origChaptersBySrcId[bmSrcId] ?: return@forEach
                    val existingBm = queries.selectBookmarkAt(origManga.id, bmSrcId, bm.page.toLong()).executeAsOneOrNull()
                    if (existingBm == null || bm.createdAt > existingBm.createdAt) {
                        queries.upsertBookmark(
                            id = existingBm?.id ?: "${origManga.id}|$bmSrcId|${bm.page}",
                            mangaId = origManga.id,
                            chapterId = bmSrcId,
                            chapterName = targetCh.name,
                            page = bm.page.toLong(),
                            note = bm.note,
                            createdAt = bm.createdAt,
                        )
                    }
                }
            }

            // CONSTRAINT: 即便原单行本已全部缺失，拆分时也必须彻底清除僵尸聚合记录及关联偏好/书签/封面。
            queries.deleteLocalAggregateBook(aggregateMangaId)
            queries.upsertSyncTombstone(SYNC_ENTITY_LOCAL_AGGREGATE, aggregateMangaId, 0L, now)
            queries.deleteChaptersByManga(aggregateMangaId)
            queries.deleteProgressByManga(aggregateMangaId)
            queries.deleteMangaCategoryByManga(aggregateMangaId)
            queries.deleteMangaTagByManga(aggregateMangaId)
            queries.deleteMangaReaderPref(aggregateMangaId)
            queries.deleteMangaMetaOverride(aggregateMangaId)
            queries.deleteBookmarksByManga(aggregateMangaId)
            queries.deletePref("chapterKinds.$aggregateMangaId")
            queries.deleteManga(aggregateMangaId)
        }

        if (pinnedIds.value.contains(aggregateMangaId)) {
            val nextPinned = pinnedIds.value - aggregateMangaId
            setPref(PREF_PINNED, nextPinned.joinToString(","))
            pinnedIds.value = nextPinned
        }
        CustomCoverStore.purgeForManga(aggregateMangaId)
        markSyncDataDirty()
        _progressVersion.value += 1
        return restoredIds
    }
}

/**
 * 书架排序：置顶的排最前（按置顶先后），其余保持原序（SQL 的 addedAt DESC）。
 *
 * 稳定排序——同一档位内相对顺序不变，否则每次重排书架都会"洗牌"。
 * 纯函数，由 desktopTest 的 [LibraryOrderTest] 锁住。
 */
internal fun <T> sortByPinned(items: List<T>, pinnedIds: List<String>, idOf: (T) -> String): List<T> {
    if (pinnedIds.isEmpty() || items.size <= 1) return items
    val rank = HashMap<String, Int>(pinnedIds.size * 2)
    pinnedIds.forEachIndexed { idx, id -> rank.putIfAbsent(id, idx) }
    return items.sortedBy { item -> rank[idOf(item)] ?: Int.MAX_VALUE }
}

/** 置顶切换：没有则追加到末尾，已有则移除（纯函数，便于测试）。 */
internal fun togglePinnedId(ids: List<String>, id: String): List<String> =
    if (ids.contains(id)) ids - id else ids + id

/** 全局服务定位器（自用规模，不引 DI 框架）。 */
object AppGraph {
    private val ioErrorHandler = CoroutineExceptionHandler { _, t ->
        AppLog.w("AppGraph", "后台 IO 协程未捕获异常: ${t.message}")
    }
    val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + ioErrorHandler)
    val database: GamangaDatabase by lazy { GamangaDatabaseFactory.create() }
    val libraryRepository: LibraryRepository by lazy { LibraryRepository(database) }

    /** 下载管理器：落盘根目录默认 `%LOCALAPPDATA%\Gamanga\downloads`，
     * 可在设置页改（pref 记住位置，[DownloadManager.relocate] 负责搬文件）。 */
    val downloadManager: DownloadManager by lazy {
        val repo = libraryRepository
        val defaultRoot = java.nio.file.Paths.get(
            System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
            "Gamanga",
            "downloads"
        )
        val savedRoot = repo.getPref(LibraryRepository.PREF_DOWNLOAD_ROOT)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { java.nio.file.Paths.get(it) }.getOrNull() }
        val manager = DownloadManager(
            db = database,
            rootDir = savedRoot ?: defaultRoot,
            libraryRepository = repo,
        )
        // 并发数也走 pref：默认 2（部分在线源取图有配额限制或需启动浏览器，
        // 章节级并发再高只是让取图阶段互相排队）
        val savedConcurrency = repo.getPref(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY)
            ?.toIntOrNull()
        if (savedConcurrency != null) manager.setMaxParallelChapters(savedConcurrency)
        manager
    }
    val backupManager: app.gamanga.desktop.data.backup.BackupManager by lazy {
        val sensitivePluginSettingTokens = listOf(
            "token", "secret", "password", "passwd", "cookie", "apikey", "api_key", "auth", "session",
        )
        fun isSafePluginSettingKey(k: String): Boolean {
            if (k.startsWith("__gamanga_host_")) return false
            val lower = k.lowercase()
            return sensitivePluginSettingTokens.none { lower.contains(it) }
        }
        val dbFile = app.gamanga.desktop.core.AppPaths.defaultDataDir().resolve("gamanga.db")
        app.gamanga.desktop.data.backup.BackupManager(
            db = database,
            repository = libraryRepository,
            dbFilePath = dbFile,
            pluginEcosystemProvider = {
                val repos = app.gamanga.desktop.plugin.PluginManager.savedRepositories.value
                val plugins = app.gamanga.desktop.plugin.PluginManager.plugins.value
                val settingsMap = linkedMapOf<String, Map<String, String>>()
                for (p in plugins) {
                    val snap = app.gamanga.desktop.plugin.PluginManager.getPluginSettings(p.key) ?: continue
                    val safeValues = snap.values.filterKeys(::isSafePluginSettingKey)
                    if (safeValues.isNotEmpty()) {
                        settingsMap[p.key] = safeValues
                    }
                }
                val metaList = plugins.map { p ->
                    app.gamanga.desktop.data.backup.BackupPluginMetaRecord(
                        key = p.key,
                        name = p.name,
                        version = p.version,
                        enabled = p.enabled,
                        sourceUrl = p.sourceUrl?.let(app.gamanga.desktop.source.Http::stripSensitiveQueryParams),
                        sha256 = p.sha256,
                    )
                }
                if (repos.isEmpty() && metaList.isEmpty() && settingsMap.isEmpty()) {
                    null
                } else {
                    app.gamanga.desktop.data.backup.BackupPluginEcosystemRecord(
                        repositories = repos,
                        installedPlugins = metaList,
                        pluginSettings = settingsMap,
                    )
                }
            },
            pluginEcosystemRestorer = { eco ->
                val existingRepos = app.gamanga.desktop.plugin.PluginManager.savedRepositories.value.toSet()
                eco.repositories.forEach { repoUrl ->
                    if (repoUrl !in existingRepos) {
                        kotlinx.coroutines.runBlocking {
                            runCatching { app.gamanga.desktop.plugin.PluginManager.saveRepositoryUrl(repoUrl) }
                        }
                    }
                }
                val installedByKey = app.gamanga.desktop.plugin.PluginManager.plugins.value.associateBy { it.key }
                val missing = ArrayList<app.gamanga.desktop.data.backup.BackupPluginMetaRecord>()
                eco.installedPlugins.forEach { meta ->
                    val cur = installedByKey[meta.key]
                    if (cur == null) {
                        missing += meta
                    } else {
                        val incomingSettings = eco.pluginSettings[meta.key]
                            ?.filterKeys(::isSafePluginSettingKey)
                            .orEmpty()
                        if (incomingSettings.isNotEmpty()) {
                            val snap = app.gamanga.desktop.plugin.PluginManager.getPluginSettings(meta.key)
                            if (snap != null) {
                                val merged = snap.values + incomingSettings
                                kotlinx.coroutines.runBlocking {
                                    runCatching {
                                        app.gamanga.desktop.plugin.PluginManager.updatePluginSettings(
                                            key = meta.key,
                                            customBaseUrl = snap.customBaseUrl,
                                            values = merged,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                missing
            },
            selfHostedProvider = {
                val allowed = setOf(SourceId.KOMGA, SourceId.KAVITA, SourceId.OPDS)
                app.gamanga.desktop.data.SourceConfig.rawSnapshot()
                    .filter { (id, ep) -> id in allowed && ep.baseUrl.isNotBlank() }
                    .map { (id, ep) ->
                        app.gamanga.desktop.data.backup.BackupSelfHostedSourceRecord(
                            id = id.name,
                            baseUrl = ep.baseUrl,
                            backupBaseUrls = ep.backupBaseUrls,
                            apiBaseUrls = ep.apiBaseUrls,
                            userAgent = ep.userAgent,
                            paths = ep.paths,
                        )
                    }
            },
            selfHostedRestorer = { records ->
                val allowed = mapOf(
                    SourceId.KOMGA.name to SourceId.KOMGA,
                    SourceId.KAVITA.name to SourceId.KAVITA,
                    SourceId.OPDS.name to SourceId.OPDS,
                )
                val current = app.gamanga.desktop.data.SourceConfig.rawSnapshot().toMutableMap()
                var changed = false
                for (r in records) {
                    val sid = allowed[r.id.uppercase()] ?: continue
                    val existing = current[sid]
                    if (existing != null && existing.baseUrl.isNotBlank()) continue
                    current[sid] = app.gamanga.desktop.data.SourceEndpoint(
                        baseUrl = r.baseUrl,
                        backupBaseUrls = r.backupBaseUrls,
                        apiBaseUrls = r.apiBaseUrls,
                        userAgent = r.userAgent,
                        paths = r.paths,
                        apiKey = existing?.apiKey.orEmpty(),
                        username = existing?.username.orEmpty(),
                        password = existing?.password.orEmpty(),
                    )
                    changed = true
                }
                if (changed) {
                    app.gamanga.desktop.data.SourceConfig.save(current)
                }
            },
            webdavMountsProvider = {
                app.gamanga.desktop.source.WebDavLibraryStore.mountsFlow.value.map { m ->
                    app.gamanga.desktop.data.backup.BackupWebDavMountRecord(
                        id = m.id,
                        name = m.name,
                        baseUrl = app.gamanga.desktop.source.Http.sanitizeUrlForLog(m.baseUrl),
                        rootPath = m.remotePath,
                        mode = m.libraryMode.name,
                    )
                }
            },
            webdavMountsRestorer = { records ->
                if (records.isNotEmpty()) {
                    val existing = app.gamanga.desktop.source.WebDavLibraryStore.load(libraryRepository)
                    val existingIds = existing.map { it.id }.toSet()
                    val added = records.filter { it.id !in existingIds }.map { r ->
                        val mode = runCatching {
                            app.gamanga.desktop.source.WebDavLibraryMode.valueOf(r.mode)
                        }.getOrDefault(app.gamanga.desktop.source.WebDavLibraryMode.NONE)
                        app.gamanga.desktop.source.WebDavMount(
                            id = r.id,
                            name = r.name,
                            baseUrl = r.baseUrl,
                            remotePath = r.rootPath,
                            libraryMode = mode,
                        )
                    }
                    if (added.isNotEmpty()) {
                        app.gamanga.desktop.source.WebDavLibraryStore.save(libraryRepository, existing + added)
                    }
                }
            },
            installedSourceCheck = { rawId ->
                val sid = SourceId.parse(rawId) ?: return@BackupManager false
                if (sid.isLocal) return@BackupManager true
                val upper = rawId.trim().uppercase()
                if (upper == "KOMGA" || upper == "KAVITA" || upper == "OPDS" || upper == "WEBDAV") {
                    return@BackupManager true
                }
                app.gamanga.desktop.source.SourceRegistry.allRemoteAdapters().any { it.id == sid } ||
                    app.gamanga.desktop.plugin.PluginManager.plugins.value.any { p ->
                        p.enabled && (p.key.equals(rawId, ignoreCase = true) || "plugin:${p.key}".equals(rawId, ignoreCase = true))
                    }
            },
        )
    }

    /** 浏览页的「浏览历史」（与阅读进度历史独立，存 appPrefs）。 */
    val browseHistory: BrowseHistoryStore by lazy {
        BrowseHistoryStore(libraryRepository)
    }

    val searchHistory: SearchHistoryStore by lazy {
        SearchHistoryStore(libraryRepository)
    }
}

/**
 * 统计页要的全部数字。
 *
 * 「下载漫画数」按**漫画**计数：同一本下了 3 话也只算 1 本。
 */
data class ReadingStats(
    val libraryCount: Long,
    val readChapterCount: Long,
    val downloadedChapterCount: Long,
    val downloadedMangaCount: Long,
    /** 今天的观看秒数。 */
    val todaySeconds: Long,
    val totalSeconds: Long,
)
