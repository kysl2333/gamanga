package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.SafeFileOps
import app.gamanga.desktop.core.isLocalOrSelfHostedSource
import app.gamanga.desktop.core.sanitizeText
import app.gamanga.desktop.db.DownloadChapter
import app.gamanga.desktop.db.GamangaDatabase
import app.gamanga.desktop.db.SelectDownloadsWithTitle
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.HttpException
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.PageCache
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.SourceRestrictedException
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.isGoneError
import app.gamanga.desktop.source.isQuotaError
import app.gamanga.desktop.source.requestHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.math.absoluteValue

/**
 * 下载任务状态。
 *
 * QUEUED 排队中 · DOWNLOADING 下载中 · COMPLETED 已完成（图片字节齐了）
 * FAILED 失败（可重试）。取消 = 直接删行（[DownloadManager.delete]），不设 CANCELLED。
 */
enum class DownloadStatus { QUEUED, DOWNLOADING, COMPLETED, FAILED }

/**
 * 下载失败的上下文化异常：消息里带阶段/页码，下载管理页直接展示。
 *
 * 旧实现把裸异常消息写进 error 列——「下载接近完成时却提示失败」的用户只看到
 * 一句 `HTTP 502`，既不知道是哪一页也不知道还能不能重试。现在失败信息形如
 * 「第 12/30 页下载失败（重试 3 次仍失败）：HTTP 502」。
 */
class DownloadException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 单页下载失败后的重试次数（配额类错误不重试，见 [isQuotaError]）。 */
private const val PAGE_FETCH_ATTEMPTS = 3

/** 单页重试的退避基数（ms）：第 n 次重试前等 BASE*n——网络抖动大概率秒恢复。 */
private const val PAGE_RETRY_BACKOFF_MS = 400L

/** 下载速率采样窗（ms）：[DownloadManager.speedBps] 按这个窗口平均。 */
private const val SPEED_WINDOW_MS = 3_000L

/** 未完成章节的页面列表磁盘缓存（避免重启/暂停续传重复打开章节页）。 */
private const val PAGES_CACHE_FILE = ".pages-cache.json"
private const val PAGES_CACHE_TTL_MS = 6L * 60 * 60_000L

private class StalePageCacheException(cause: Throwable) : Exception(cause)

/**
 * 下载缓存目录的「归属标记」文件名。
 *
 * 批量清理（[DownloadManager.clearAllCache] / 孤儿清理）动手前先查这个文件：
 * 有 = 这个目录确实是 Gamanga 的下载缓存；没有 = 用户 pref 指错了地方，
 * 拒绝删除。杜绝「把系统或其他不相关文件删掉」的最坏情况。
 */
private const val MARKER_NAME = ".gamanga-downloads"

/** 已登记归属的漫画缓存子目录清单文件名（仅清单内对象允许自动孤儿清理）。 */
private const val OWNED_DIRS_FILE = ".gamanga-owned-dirs.json"

/**
 * 一个章节的下载任务（UI 直接消费）。
 *
 * [mangaTitle] 不进库（join manga 拿），重启后由 [selectDownloadsWithTitle] 补回。
 * [createdAt] 入队时间，永不变——下载列表按它稳定排序（[updatedAt] 每页进度
 * 都改，按它排任务会在列表里来回跳）。
 */
data class DownloadTask(
    val id: String,
    val mangaId: String,
    val chapterId: String,
    val chapterName: String,
    val mangaTitle: String = "",
    val pageCount: Int = 0,
    val downloadedPages: Int = 0,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val error: String? = null,
    val totalBytes: Long = 0,
    val updatedAt: Long = 0,
    val createdAt: Long = 0,
) {
    /** 0f~1f；总页数未知（取图列表还没回来）时返回 0f。 */
    val progress: Float
        get() = if (pageCount > 0) (downloadedPages.toFloat() / pageCount).coerceIn(0f, 1f) else 0f
}

/** 一本漫画的下载缓存占用（设置页缓存管理用）。 */
data class CacheUsage(val mangaId: String, val mangaTitle: String, val bytes: Long)

/**
 * 下载管理器。
 *
 * **落盘布局**：`<rootDir>/<sanitize(mangaId)>/<sanitize(chapterId)>/<页序>.<ext>`，
 * 页序四位零填充（`0000.jpg`）——按文件名排序即阅读顺序，扩展名不影响解码
 * （Skia 按文件头魔术数字识别格式）。
 *
 * **并发模型**：章节间最多 [maxParallelChapters] 个并行（运行时可调，
 * 见 [setMaxParallelChapters]），章节内每页最多 [maxParallelPages] 个并行。
 * 取图片列表（`adapter.pages`）通常无法并行加速（部分源有配额限制或需拉起浏览器），
 * 能并发的只有图片字节下载。
 *
 * **DB 是真相**：状态/进度/字节数都写库；内存 [tasks] 只是 UI 镜像。
 * 进程被杀时进行中的任务停在 DOWNLOADING，下次启动 [resumeInterrupted]
 * 把它们退回队列重跑（章节目录会先清空再下，不混入上一次的残页）。
 *
 * **取消语义**：所有 suspend 调用必须让 CancellationException 穿透——
 * 吞掉它会重演 「僵尸协程把 error 写回已不属于它的任务」。
 */
class DownloadManager(
    private val db: GamangaDatabase,
    @Volatile
    private var rootDir: Path,
    private val libraryRepository: LibraryRepository? = null,
    private var maxParallelChapters: Int = 2,
    private val maxParallelPages: Int = 4,
    private val pagesOf: suspend (SourceId, String) -> List<PageImage> = DEFAULT_PAGES_OF,
    private val fetchPage: suspend (PageImage, SourceId?) -> ByteArray = DEFAULT_FETCH_PAGE,
    private val copyDirectory: (Path, Path) -> Unit = { source, target ->
        check(SafeFileOps.copyTreeSafelyNoFollow(source, target)) { "复制失败：$source" }
    },
    private val throttledPageDelayMs: (() -> Long)? = null,
    private val persistRootPath: ((Path) -> Unit)? = null,
) {

    private val queries get() = db.downloadQueries
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * 库访问锁。
     *
     * 章节内是 [maxParallelPages] 个协程并发下载，每下完一页都会 `update()` 一次；
     * 而 `JdbcSqliteDriver` **复用同一个 JDBC 连接**。多线程同时往一个 SQLite
     * 连接写/读，轻则 `SQLITE_BUSY`，重则互相等待卡住——用户侧表现是「下载进度
     * 卡住不动」，测试侧就是偶发干等 20s 超时（`progress is monotonic` 那条）。
     * 单次读写只有几十微秒，串行化代价远小于风险。
     */
    private val dbLock = Any()

    /** 受控漫画目录登记表：仅经本应用创建或数据库登记的目录名才允许进入自动孤儿清理。 */
    private val ownedDirsLock = Any()
    private val ownedMangaDirs = LinkedHashSet<String>()

    private inline fun <T> withDb(block: () -> T): T = synchronized(dbLock, block)

    /** 任务镜像：chapterLocalId → task。UI collectAsState 它。 */
    private val _tasks = MutableStateFlow<Map<String, DownloadTask>>(emptyMap())
    val tasks: StateFlow<Map<String, DownloadTask>> = _tasks.asStateFlow()

    /** 单话暂停集合：位于集合内的 chapterLocalId 不会被 [pump] 启动，UI 据此展示单话暂停/开始状态。 */
    private val _pausedTasks = MutableStateFlow<Set<String>>(emptySet())
    val pausedTasks: StateFlow<Set<String>> = _pausedTasks.asStateFlow()

    /** 每次下载运行的唯一实例身份（compare-and-remove 防止旧协程收尾移除新启动或重入队的任务）。 */
    private data class ActiveRun(val runId: Long, val job: Job)

    private val runSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /** 在飞的章节运行实例（按 chapterLocalId 索引，仅允许所属 runId 在 finally 中 compare-and-remove）。 */
    private val activeRuns = ConcurrentHashMap<String, ActiveRun>()

    /** 待下载章节 id 队列（[pump] 消费）。 */
    private val queue = ArrayDeque<String>()

    /**
     * 全局暂停标志（「全部暂停」）。
     *
     * 只停「启动新章节」：在飞任务照常跑完（取消在飞任务会丢半章进度，
     * 与暂停语义不符——暂停是为了限流/让网速，不是放弃进度）。
     * [pump] 见此标志直接返回；[resumeAll] 清零并补位。
     */
    private val _paused = MutableStateFlow(false)
    val pausedState: StateFlow<Boolean> = _paused.asStateFlow()

    private var paused: Boolean
        get() = _paused.value
        set(value) {
            _paused.value = value
        }

    /** 缓存根目录迁移期间的调度隔离标志，防止 resumeAll/resumeTask/retry 并发启动下载写入旧目录。 */
    @Volatile
    private var relocating: Boolean = false

    /** 启动冻结协调标志：后台执行未完成下载冻结扫描期间阻止 pump 意外启动遗留任务。 */
    @Volatile
    private var startupFreezing: Boolean = false
    private val startupFreezeScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val startupFreezeDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    /**
     * 下载速率采样窗（「每秒下载速度」）。
     * 每写完一页记一条 (时间戳 ms, 字节)；speedBps 按最近 3 秒平均。
     */
    private val rateWindow = ArrayDeque<Pair<Long, Long>>()

    /** 最近 [SPEED_WINDOW_MS] 的平均下载速度（字节/秒）；0 = 没有活跃下载。 */
    fun speedBps(): Long = synchronized(rateWindow) {
        val now = System.currentTimeMillis()
        rateWindow.removeAll { now - it.first > SPEED_WINDOW_MS }
        if (rateWindow.isEmpty()) 0L
        else rateWindow.sumOf { it.second } * 1000L / SPEED_WINDOW_MS
    }

    private fun recordRate(bytes: Long) = synchronized(rateWindow) {
        rateWindow.addLast(System.currentTimeMillis() to bytes)
        val cutoff = System.currentTimeMillis() - SPEED_WINDOW_MS
        while (rateWindow.isNotEmpty() && rateWindow.first().first < cutoff) {
            rateWindow.removeFirst()
        }
    }

    private val prefsListener = PrefsReloadListener { _, changedKeys ->
        reconfigureFromPrefs(changedKeys)
    }

    init {
        recoverPendingRelocation()
        reloadFromDb()
        ensureMarker()
        loadAndSeedOwnedMangaDirs()
        // 孤儿清理的判据是「**库里还有没有这一行 manga**」，不是「它在不在书架上」。
        // 仅清理已登记归属的漫画缓存目录，绝不用目录差集误删用户旁路子目录。
        libraryRepository?.let { repo ->
            repo.registerPrefsReloadListener(prefsListener)
            scope.launch {
                // null = 还没读到库，别动手（否则第一次 collect 的空集合会把缓存全清）
                repo.allMangaIds.collect { ids -> if (ids != null) cleanupOrphans(ids) }
            }
        }
    }

    private fun dirKey(name: String): String = SafeFileOps.normalizeRelativeKey(name)

    private fun hasValidMarker(dir: Path = rootDir): Boolean =
        !SafeFileOps.isLinkOrJunction(dir) &&
            Files.isRegularFile(dir.resolve(MARKER_NAME), LinkOption.NOFOLLOW_LINKS)

    /**
     * 确保受控缓存根目录有归属标记。
     *
     * CONSTRAINT: 若已存在的非空目录无标记且含数据库未登记的条目（用户配置误指含旁路文件的目录），
     * 绝不自动盖章接管，防止后续清理误认为受控目录。
     */
    private fun ensureMarker() {
        runCatching {
            if (SafeFileOps.isLinkOrJunction(rootDir)) {
                AppLog.w("Download", "ensureMarker skipped symlink/junction root: $rootDir")
                return
            }
            val marker = rootDir.resolve(MARKER_NAME)
            if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return
            if (Files.exists(rootDir, LinkOption.NOFOLLOW_LINKS)) {
                val dbKnownKeys = withDb { queries.selectAllDownloads().executeAsList() }
                    .mapTo(HashSet()) { dirKey(sanitizePathSegment(it.mangaId)) }
                val allowedMetaKeys = setOf(MARKER_NAME, OWNED_DIRS_FILE, "$OWNED_DIRS_FILE.tmp")
                    .mapTo(HashSet(), ::dirKey)
                val hasForeign = Files.newDirectoryStream(rootDir).use { stream ->
                    stream.any { child ->
                        val key = dirKey(child.fileName?.toString().orEmpty())
                        key !in allowedMetaKeys && key !in dbKnownKeys
                    }
                }
                if (hasForeign) {
                    AppLog.w("Download", "ensureMarker skipped unmanaged non-empty root: $rootDir")
                    return
                }
            } else {
                Files.createDirectories(rootDir)
            }
            Files.writeString(marker, "Gamanga downloads cache root\n")
        }.onFailure { AppLog.w("Download", "ensureMarker failed at $rootDir: ${it.message}") }
    }

    private fun loadAndSeedOwnedMangaDirs() {
        val dbKnownDirs = withDb { queries.selectAllDownloads().executeAsList() }
            .mapTo(LinkedHashSet()) { sanitizePathSegment(it.mangaId) }
            .filter { it.isNotEmpty() }
        val loaded = readOwnedMangaDirsFile(rootDir)
        synchronized(ownedDirsLock) {
            ownedMangaDirs.clear()
            ownedMangaDirs.addAll(loaded)
            val changed = ownedMangaDirs.addAll(dbKnownDirs)
            if ((changed || !Files.exists(rootDir.resolve(OWNED_DIRS_FILE), LinkOption.NOFOLLOW_LINKS)) &&
                hasValidMarker(rootDir) && ownedMangaDirs.isNotEmpty()
            ) {
                writeOwnedMangaDirsFile(rootDir, ownedMangaDirs)
            }
        }
    }

    private fun registerOwnedMangaDir(mangaId: String) {
        val seg = sanitizePathSegment(mangaId)
        if (seg.isEmpty()) return
        synchronized(ownedDirsLock) {
            if (ownedMangaDirs.add(seg) && hasValidMarker(rootDir)) {
                writeOwnedMangaDirsFile(rootDir, ownedMangaDirs)
            }
        }
    }

    private fun unregisterOwnedMangaDirs(dirNames: Collection<String>) {
        if (dirNames.isEmpty()) return
        val dropKeys = dirNames.mapTo(HashSet(), ::dirKey)
        synchronized(ownedDirsLock) {
            if (ownedMangaDirs.removeAll { dirKey(it) in dropKeys } && hasValidMarker(rootDir)) {
                writeOwnedMangaDirsFile(rootDir, ownedMangaDirs)
            }
        }
    }

    private fun snapshotOwnedMangaDirs(): Set<String> = synchronized(ownedDirsLock) {
        ownedMangaDirs.toSet()
    }

    private fun readOwnedMangaDirsFile(dir: Path): Set<String> = runCatching {
        val file = dir.resolve(OWNED_DIRS_FILE)
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return emptySet()
        Json.parseToJsonElement(Files.readString(file)).jsonArray
            .mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
            .filter { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && it != "." && it != ".." }
            .toSet()
    }.getOrDefault(emptySet())

    private fun writeOwnedMangaDirsFile(dir: Path, names: Set<String>) {
        if (SafeFileOps.isLinkOrJunction(dir)) return
        runCatching {
            val payload = buildJsonArray { names.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } }
            val tmp = dir.resolve("$OWNED_DIRS_FILE.tmp")
            val target = dir.resolve(OWNED_DIRS_FILE)
            Files.writeString(tmp, payload.toString())
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { AppLog.w("Download", "writeOwnedMangaDirsFile failed at $dir: ${it.message}") }
    }

    // ---- 对外 API ----

    /** 某章是否已完整落盘（阅读器据此跳过 adapter.pages，不烧配额/不拉浏览器）。 */
    fun isCompleted(chapterLocalId: String): Boolean = localPages(chapterLocalId).isNotEmpty()

    /**
     * 已下载章节的本地页面列表（阅读器用）。
     *
     * 未完成、缺页或空文件返回空列表，阅读器沿既有分支回源，避免压缩页序。
     */
    fun localPages(chapterLocalId: String): List<PageImage> {
        val row = withDb { queries.selectDownloadById(chapterLocalId).executeAsOneOrNull() } ?: return emptyList()
        if (row.status != DownloadStatus.COMPLETED.name) return emptyList()
        if (row.pageCount <= 0 || row.pageCount > Int.MAX_VALUE) return emptyList()
        val files = dedupIndexedPageFiles(chapterDir(row.mangaId, row.chapterId), maxPages = row.pageCount.toInt())
        if (files.size != row.pageCount.toInt() || files.withIndex().any { (index, file) ->
                file.nameWithoutExtension.toInt() != index
            }) return emptyList()
        // 必须走 Path.toUri()：File.toURI() 在 Windows 上产出 `file:/D:/...`
        // （单斜杠），ImageCache 的 file:// 前缀匹配会漏。
        return files.map { PageImage(url = it.toPath().toUri().toString(), mediaAccess = MediaAccess.TRUSTED_LOCAL) }
    }

    /**
     * 在 IO 调度器上读取已下载章节的本地页面列表（含 SQLite 查询、目录枚举与完整页序校验），
     * 避免阻塞 UI 线程，并在挂起点前后正确响应协程取消。
     */
    suspend fun localPagesOnIo(
        chapterLocalId: String,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): List<PageImage> = withContext(dispatcher) {
        currentCoroutineContext().ensureActive()
        localPages(chapterLocalId).also {
            currentCoroutineContext().ensureActive()
        }
    }

    /**
     * 加入下载队列（幂等）。
     *
     * 已完成 / 在队列中 / 正在下载的章节跳过；FAILED 的重新入队（重试语义）。
     * 调用方需保证 manga 已在书架（FK）——详情页「下载」对未入架漫画会先导入。
     */
    fun enqueue(mangaId: String, chapters: List<SourceChapter>, mangaTitle: String = "") {
        // CONSTRAINT: 按源能力声明校验下载支持与显式确认开关，拦截本地源与未安装插件源。
        val sourceId = sourceIdOf(mangaId)
        val caps = sourceId?.let(SourceRegistry::capabilitiesOf)
        if (sourceId == null || caps?.download?.supported != true) {
            AppLog.w("Download", "blocked unsupported source enqueue: $mangaId")
            return
        }
        if (caps.download.requireOptInConfirm && !isSourceDownloadOptInAllowed(sourceId)) {
            AppLog.w("Download", "blocked enqueue without opt-in for source=${sourceId.raw}: $mangaId")
            return
        }
        // 入队序号：取「当前时间」与「库里最大值」的较大者再递增——保证严格
        // 递增。同一次 enqueue 的多章若共用同一毫秒时间戳，ORDER BY createdAt
        // 会并列，并列行顺序不定，列表又会抖（要的是"永不稳定"）。
        var seq = maxOf(
            System.currentTimeMillis(),
            withDb { queries.selectAllDownloads().executeAsList().maxOfOrNull { it.createdAt } } ?: 0L
        )
        val added = mutableListOf<String>()
        val resolvedTitle = resolveMangaTitle(mangaId, preferred = mangaTitle)
        chapters.forEach { ch ->
            val id = chapterLocalId(mangaId, ch.id)
            val existing = withDb { queries.selectDownloadById(id).executeAsOneOrNull() }
            if (existing != null && existing.status != DownloadStatus.FAILED.name) return@forEach
            if (existing != null) {
                sourceTypeOf(mangaId)?.let { PageCache.invalidate(it, ch.id) }
                deleteCachedPageList(chapterDir(mangaId, ch.id))
            }
            val task = DownloadTask(
                id = id,
                mangaId = mangaId,
                chapterId = ch.id,
                chapterName = ch.name,
                mangaTitle = resolvedTitle,
                pageCount = existing?.pageCount?.toInt() ?: ch.pageCount,
                downloadedPages = 0,
                status = DownloadStatus.QUEUED,
                error = null,
                // 入队时间：新任务取递增序号；FAILED 重试保留原值——任务在列表里
                // 停在原地，不因为重试就跳到队尾。
                createdAt = existing?.createdAt?.takeIf { it > 0 } ?: (++seq),
            )
            val now = System.currentTimeMillis()
            persist(task, now)
            registerOwnedMangaDir(mangaId)
            _tasks.update { it + (id to task.copy(updatedAt = now)) }
            added += id
        }
        if (added.isEmpty()) return
        _pausedTasks.update { it - added.toSet() }
        persistPauseState()
        synchronized(queue) { added.forEach { queue.addLast(it) } }
        AppLog.i("Download", "enqueue ${added.size} chapter(s) for $mangaId (${mangaTitle.ifBlank { "?" }})")
        pump()
    }

    /**
     * 取消并删除一个下载（含磁盘文件与 DB 行）。
     *
     * **顺序有讲究**：先删行再取消协程。协程每写一页、每次落进度前都查行——
     * 行没了就停手自清（见 [downloadChapter]），不会把状态/文件写回一个
     * 用户刚删掉的任务（僵尸复活）。
     */
    fun delete(chapterLocalId: String) {
        val row = withDb { queries.selectDownloadById(chapterLocalId).executeAsOneOrNull() }
        synchronized(queue) {
            queue.remove(chapterLocalId)
            activeRuns[chapterLocalId]?.job?.cancel()
        }
        withDb { queries.deleteDownload(chapterLocalId) }
        row?.let {
            sourceTypeOf(it.mangaId)?.let { type -> PageCache.invalidate(type, it.chapterId) }
            SafeFileOps.deleteTreeSafelyNoFollow(chapterDir(it.mangaId, it.chapterId), boundaryRoot = rootDir)
        }
        _tasks.update { it - chapterLocalId }
        _pausedTasks.update { it - chapterLocalId }
        if (_tasks.value.values.none { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING }) {
            paused = false
        }
        persistPauseState()
        AppLog.i("Download", "delete $chapterLocalId")
    }

    /**
     * 按任务 ID 与版本号（updatedAt）选择性删除已完成且未变更的下载任务。
     * 用于本地转存部分成功时只清理经核验已安全入库的章节，绝不误删失败/未完成/在飞或新版本任务。
     */
    fun deleteVerifiedCompletedTasks(targets: Collection<Pair<String, Long>>): Int {
        if (targets.isEmpty()) return 0
        val removedRows = mutableListOf<DownloadChapter>()
        // CONSTRAINT: 在 queue -> dbLock 锁序内原子核验状态/版本号并删除 DB 记录，消除核验与删除之间的 TOCTOU 窗口。
        synchronized(queue) {
            synchronized(dbLock) {
                targets.forEach { (taskId, expectedUpdatedAt) ->
                    val current = queries.selectDownloadById(taskId).executeAsOneOrNull() ?: return@forEach
                    val stillSameCompleted = current.status == DownloadStatus.COMPLETED.name &&
                        current.updatedAt == expectedUpdatedAt &&
                        !activeRuns.containsKey(taskId)
                    if (!stillSameCompleted) return@forEach
                    queue.remove(taskId)
                    queries.deleteDownload(taskId)
                    removedRows += current
                }
                if (removedRows.isNotEmpty()) {
                    val removedIds = removedRows.mapTo(HashSet()) { it.id }
                    _tasks.update { it - removedIds }
                    _pausedTasks.update { it - removedIds }
                    if (_tasks.value.values.none { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING }) {
                        paused = false
                    }
                }
            }
        }
        if (removedRows.isEmpty()) return 0
        removedRows.forEach { row ->
            sourceTypeOf(row.mangaId)?.let { type -> PageCache.invalidate(type, row.chapterId) }
            SafeFileOps.deleteTreeSafelyNoFollow(chapterDir(row.mangaId, row.chapterId), boundaryRoot = rootDir)
            AppLog.i("Download", "deleteVerifiedCompletedTasks removed ${row.id}")
        }
        persistPauseState()
        return removedRows.size
    }

    /** 失败任务重试：清错误与进度，并作废该章页面列表缓存后重新入队。 */
    fun retry(chapterLocalId: String) {
        val row = withDb { queries.selectDownloadById(chapterLocalId).executeAsOneOrNull() } ?: return
        if (paused) {
            val otherUnfinished = withDb { queries.selectUnfinishedDownloads().executeAsList() }
                .map { it.id }
                .filter { it != chapterLocalId }
            _pausedTasks.update { it + otherUnfinished }
            paused = false
        }
        _pausedTasks.update { it - chapterLocalId }
        persistPauseState()
        sourceTypeOf(row.mangaId)?.let { PageCache.invalidate(it, row.chapterId) }
        deleteCachedPageList(chapterDir(row.mangaId, row.chapterId))
        val task = row.toTask(resolveMangaTitle(row.mangaId, row.id)).copy(
            status = DownloadStatus.QUEUED,
            downloadedPages = 0,
            error = null,
        )
        update(task)
        synchronized(queue) { if (chapterLocalId !in queue) queue.addLast(chapterLocalId) }
        AppLog.i("Download", "retry $chapterLocalId ('${task.chapterName}')")
        pump()
    }

    /** 整本书的下载一起删（移出书架时由孤儿清理间接走到，也可直接调）。 */
    fun deleteMangaDownloads(mangaId: String) {
        val ids = withDb {
            queries.selectAllDownloads().executeAsList()
                .filter { it.mangaId == mangaId }
                .map { it.id }
        }
        ids.forEach { delete(it) }
    }

    /**
     * 启动恢复：上次进程被杀时停在 DOWNLOADING 的任务退回队列重跑。
     *
     * 必须在 `Sources.installCookieProvider` 之后调（取图要借登录态）。
     * 只恢复未完成的任务；已完成的图片字节本来就在磁盘上，无需处理。
     */
    fun resumeInterrupted(onlyLocalOrSelfHosted: Boolean = false) {
        val pausedSet = _pausedTasks.value
        val unfinished = withDb { queries.selectUnfinishedDownloads().executeAsList() }.filter { row ->
            !onlyLocalOrSelfHosted ||
                sourceTypeOf(row.mangaId)?.let(::isLocalOrSelfHostedSource) == true
        }
        unfinished.forEach { row ->
            if (row.status == DownloadStatus.DOWNLOADING.name) {
                val keepPausedProgress = paused || row.id in pausedSet
                val keptPages = if (keepPausedProgress) {
                    countValidDownloadedPages(chapterDir(row.mangaId, row.chapterId))
                } else {
                    0
                }
                update(
                    row.toTask(resolveMangaTitle(row.mangaId, row.id))
                        .copy(status = DownloadStatus.QUEUED, downloadedPages = keptPages, error = null)
                )
            }
        }
        if (paused) return
        val runnable = unfinished.filter { it.id !in pausedSet }
        if (runnable.isEmpty()) return
        synchronized(queue) { runnable.forEach { if (it.id !in queue) queue.addLast(it.id) } }
        pump()
    }

    /**
     * 启动时冻结未完成任务：打开程序绝不自动开始下载。
     * 无条件覆盖全部未完成任务（不区分纯本地/联网模式，防止切回联网后自动开跑），
     * 先置暂停态再将遗留的 DOWNLOADING 行退回 QUEUED（保留磁盘已落盘页数且排除临时文件），
     * 等待用户手动点击「开始 / 全部开始」。
     */
    fun pauseUnfinishedOnStartup() {
        try {
            val unfinished = withDb { queries.selectUnfinishedDownloads().executeAsList() }
            if (unfinished.isEmpty()) return
            // 仅将全部未完成遗留任务写入 _pausedTasks 冻结（不锁死全局 paused），
            // 既保证启动绝不自动下载，也允许用户后续直接点新章节下载或单话开始。
            _pausedTasks.update { it + unfinished.map { row -> row.id } }
            persistPauseState()
            unfinished.forEach { row ->
                if (row.status == DownloadStatus.DOWNLOADING.name) {
                    val keptPages = countValidDownloadedPages(chapterDir(row.mangaId, row.chapterId))
                    update(
                        row.toTask(resolveMangaTitle(row.mangaId, row.id))
                            .copy(status = DownloadStatus.QUEUED, downloadedPages = keptPages, error = null)
                    )
                }
            }
            AppLog.i("Download", "pauseUnfinishedOnStartup: kept ${unfinished.size} unfinished task(s) paused")
        } finally {
            startupFreezing = false
            startupFreezeDone.complete(Unit)
        }
    }

    /**
     * 后台启动冻结：避免在首窗创建前同步扫描未完成下载磁盘页数，
     * 同时通过 [startupFreezing] 门控与 [startupFreezeDone] 协调保证启动期间绝不自动开始下载。
     */
    fun pauseUnfinishedOnStartupAsync(dispatcher: CoroutineDispatcher = Dispatchers.IO): Job {
        if (!startupFreezeScheduled.compareAndSet(false, true)) {
            return scope.launch(dispatcher) { startupFreezeDone.await() }
        }
        startupFreezing = true
        return scope.launch(dispatcher) {
            pauseUnfinishedOnStartup()
        }
    }

    /** 等待已调度的后台启动冻结完成（未调度异步冻结时立即返回）。 */
    suspend fun awaitStartupFreeze() {
        if (startupFreezeScheduled.get()) {
            startupFreezeDone.await()
        }
    }

    // ---- 并发数设置（下载管理页）----

    /**
     * 调整章节间并发数（1~8）。其余章节继续排队，不打断在飞任务。
     *
     * 推荐值 2：部分在线源每章取图受配额限制或需拉起浏览器，
     * 章节级并发再高也只是让取图阶段互相排队；真正能并行的只有章内图片字节
     * 下载（固定 4 路）。调大只在「多本书同时下、源站不限流」时有意义。
     */
    fun setMaxParallelChapters(value: Int) {
        val next = value.coerceIn(1, 8)
        synchronized(queue) { maxParallelChapters = next }
        if (next > 0) pump() // 调大立刻补位启动排队中的章节
    }

    fun maxParallelChapters(): Int = synchronized(queue) { maxParallelChapters }

    /**
     * 按变更偏好键有界重配置下载调度参数（当前支持章节并发数）。
     *
     * CONSTRAINT: 仅调整并发上限并触发排队补位，绝不中断或取消已在飞的下载任务。
     */
    fun reconfigureFromPrefs(changedKeys: Set<String>? = null) {
        if (changedKeys != null && LibraryRepository.PREF_DOWNLOAD_CONCURRENCY !in changedKeys) return
        val raw = libraryRepository?.getPref(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY)
            ?: withDb { db.mangaQueries.selectPref(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY).executeAsOneOrNull() }
        val parsed = raw?.trim()?.toIntOrNull()
        if (parsed != null) {
            setMaxParallelChapters(parsed)
        } else if (changedKeys != null) {
            setMaxParallelChapters(2)
        }
    }

    // ---- 下载缓存管理（设置页）----

    /**
     * 每本漫画占用的缓存字节（按磁盘实际大小算，不等 DB 的 totalBytes——
     * 失败/中断留下的残页也在盘上，清理要以实际占用为准）。
     */
    fun cacheUsage(): List<CacheUsage> =
        withDb { queries.selectDownloadsWithTitle().executeAsList() }
            .groupBy { it.mangaId }
            .map { (mangaId, list) ->
                val bytes = list.sumOf { row -> dirSize(chapterDir(row.mangaId, row.chapterId)) }
                CacheUsage(mangaId = mangaId, mangaTitle = list.first().mangaTitle, bytes = bytes)
            }
            .sortedByDescending { it.bytes }

    /** 全部下载缓存的总字节。 */
    fun totalCacheBytes(): Long = cacheUsage().sumOf { it.bytes }

    /**
     * 清空全部下载缓存（行 + 磁盘文件 + 在飞任务）。
     *
     * **安全边界** * 旧实现 `rootDir.listFiles().forEach { deleteRecursively() }` 会删掉缓存根目录下的
     * **一切**——用户把缓存位置指到自己的某个目录（里面还有文档/照片）时就遭殃。
     * 现在双保险：①根目录必须带归属标记（[MARKER_NAME]），否则拒绝执行；
     * ②只删「DB 里登记过的漫画目录」白名单，根目录下的其他文件/目录一律不碰。
     *
     * @return false = 该目录没有归属标记（不是 Gamanga 缓存目录），未删任何东西。
     */
    suspend fun clearAllCache(): Boolean = coroutineScope {
        if (!hasValidMarker(rootDir)) {
            AppLog.w("Download", "clearAllCache rejected: no valid marker in ${rootDir.toAbsolutePath()}")
            return@coroutineScope false
        }
        // 先停并等待在飞任务排空，避免旧协程在删目录后继续落盘或写回状态
        val activeJobs = synchronized(queue) {
            queue.clear()
            activeRuns.values.map { it.job }.also { list -> list.forEach { it.cancel() } }
        }
        activeJobs.forEach { it.join() }
        val rows = withDb {
            db.transactionWithResult {
                queries.selectAllDownloads().executeAsList().also {
                    queries.clearAllDownloads()
                }
            }
        }
        // 白名单删除：只删 DB 登记过的漫画目录（sanitize 规则与建目录时一致），绝不跟随重解析点。
        val names = rows.map { sanitizePathSegment(it.mangaId) }.filter { it.isNotEmpty() }.toSet()
        val deletedNames = names.map { name ->
            async(Dispatchers.IO) {
                val target = rootDir.resolve(name)
                val ok = SafeFileOps.deleteTreeSafelyNoFollow(target, boundaryRoot = rootDir)
                if (!ok) {
                    AppLog.w("Download", "clearAllCache: skipped or locked entries under $target")
                }
                if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) name else null
            }
        }.awaitAll().filterNotNull()
        unregisterOwnedMangaDirs(deletedNames)
        _tasks.value = emptyMap()
        _pausedTasks.value = emptySet()
        paused = false
        persistPauseState()
        AppLog.i("Download", "clearAllCache: ${rows.size} row(s), dirs=${rows.map { it.mangaId }.distinct()}")
        return@coroutineScope true
    }

    /**
     * 更换下载缓存位置：把现有文件搬到新目录再切换 [rootDir]。
     *
     * **安全边界**     * 1. 拒绝危险目标（系统盘根 / Windows / Program Files / 用户主目录及其
     *    Desktop·Documents·Downloads 等 shell 文件夹 / Gamanga 数据根本身）——
     *    选这些位置等于让下载缓存和系统/个人文件混住，拒绝并提示。
     * 2. 只复制 DB 登记过的漫画目录（白名单），不把目标目录里的其他文件卷进来；
     *    旧目录同样只删白名单目录。
     * 3. 搬运期间在飞任务可能往旧目录写文件——先取消等它们停（协程自清旧目录），
     *    搬完再重新入队未完成任务（[resumeInterrupted]）。
     *
     * @return null = 成功；非 null = 失败原因（调用方直接展示，位置不变）。
     */
    private val relocateInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    // CONSTRAINT: Never hold synchronized(this) across job.join() to prevent deadlock when child download coroutines callback into DownloadManager.
    suspend fun relocate(newRoot: Path): String? {
        if (!relocateInProgress.compareAndSet(false, true)) {
            return "正在更改缓存目录，请稍候"
        }
        try {
            val (oldPath, newPath) = synchronized(this) {
                rootDir.toFile().canonicalFile.toPath() to newRoot.toFile().canonicalFile.toPath()
            }
            if (newPath == oldPath) return null
            if (newPath.startsWith(oldPath) || oldPath.startsWith(newPath)) {
                return "更改失败：新旧缓存目录不能互相包含"
            }
            if (SafeFileOps.isLinkOrJunction(newRoot)) {
                return "更改失败：目标目录是符号链接或目录联结，不能作为下载缓存位置"
            }
            if (newRoot.isDangerousUserOrSystemRoot()) {
                val msg = "已拒绝：${newRoot.toAbsolutePath()} 是系统/个人目录，不能作为下载缓存位置"
                AppLog.w("Download", "relocate rejected: ${newRoot.toAbsolutePath()}")
                return msg
            }
            val whitelist = withDb { queries.selectAllDownloads().executeAsList() }
                .map { sanitizePathSegment(it.mangaId) }.filter { it.isNotEmpty() }.toSet()
            if (whitelist.any { Files.exists(newRoot.resolve(it), LinkOption.NOFOLLOW_LINKS) }) {
                return "更改失败：目标存在同名文件或漫画目录，请选择空目录"
            }
            if (Files.exists(newRoot, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(newRoot, LinkOption.NOFOLLOW_LINKS)) {
                    return "更改失败：目标路径已存在同名文件，请选择空目录或专用缓存子目录"
                }
                val allowedMetaKeys = setOf(MARKER_NAME, OWNED_DIRS_FILE, "$OWNED_DIRS_FILE.tmp")
                    .mapTo(HashSet(), ::dirKey)
                val hasForeign = runCatching {
                    Files.newDirectoryStream(newRoot).use { stream ->
                        stream.any { child -> dirKey(child.fileName?.toString().orEmpty()) !in allowedMetaKeys }
                    }
                }.getOrDefault(true)
                if (hasForeign) {
                    return "更改失败：目标目录非空且包含其他文件，请选择空目录或专用缓存子目录"
                }
            }
            val (wasPaused, activeJobs, oldRoot) = synchronized(this) {
                val prevPaused = paused
                relocating = true
                paused = true
                val jobs = synchronized(queue) {
                    queue.clear()
                    activeRuns.values.map { it.job }.also { list -> list.forEach { it.cancel() } }
                }
                Triple(prevPaused, jobs, rootDir)
            }
            try {
                if (activeJobs.isNotEmpty()) {
                    activeJobs.forEach { runCatching { it.join() } }
                }
                var staging: Path? = null
                val published = mutableListOf<Path>()
                val copiedNames = mutableListOf<String>()
                var createdMarker = false
                var createdOwnedDirsFile = false
                var readyToPersist = false
                writeRelocateState("COPYING", oldRoot, newRoot, whitelist)
                try {
                    Files.createDirectories(newRoot)
                    val marker = newRoot.resolve(MARKER_NAME)
                    val hadMarkerBefore = Files.exists(marker, LinkOption.NOFOLLOW_LINKS)
                    val ownedFile = newRoot.resolve(OWNED_DIRS_FILE)
                    val hadOwnedFileBefore = Files.exists(ownedFile, LinkOption.NOFOLLOW_LINKS)
                    val stage = Files.createTempDirectory(newRoot, ".gamanga-move-")
                    staging = stage
                    whitelist.forEach { name ->
                        val src = oldRoot.resolve(name)
                        if (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
                            copyDirectory(src, stage.resolve(name))
                            copiedNames += name
                        }
                    }
                    copiedNames.forEach { name ->
                        val source = stage.resolve(name)
                        if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
                            val target = newRoot.resolve(name)
                            Files.move(source, target)
                            published.add(target)
                        }
                    }
                    // 校验所有已复制的漫画目录均已发布到新根
                    check(copiedNames.all { Files.isDirectory(newRoot.resolve(it), LinkOption.NOFOLLOW_LINKS) }) {
                        "新目录发布校验未通过"
                    }
                    if (!hadMarkerBefore) {
                        Files.writeString(marker, "Gamanga downloads cache root\n")
                        createdMarker = true
                    }
                    writeOwnedMangaDirsFile(newRoot, whitelist)
                    if (!hadOwnedFileBefore && Files.exists(ownedFile, LinkOption.NOFOLLOW_LINKS)) {
                        createdOwnedDirsFile = true
                    }
                    // CONSTRAINT: 必须先持久化 PREF_DOWNLOAD_ROOT 与 CLEANING_OLD 状态再切运行态并清理旧根，
                    // 防止持久化失败、页面协程取消或进程退出后旧数据已删而重启仍指向旧根。
                    readyToPersist = true
                    commitRelocateRootAndState(oldRoot, newRoot, whitelist)
                    synchronized(this) {
                        rootDir = newRoot
                    }
                    synchronized(ownedDirsLock) {
                        ownedMangaDirs.clear()
                        ownedMangaDirs.addAll(whitelist)
                        writeOwnedMangaDirsFile(newRoot, ownedMangaDirs)
                    }
                } catch (e: Exception) {
                    published.forEach { SafeFileOps.deleteTreeSafelyNoFollow(it, boundaryRoot = newRoot) }
                    if (createdMarker) {
                        runCatching { Files.deleteIfExists(newRoot.resolve(MARKER_NAME)) }
                    }
                    if (createdOwnedDirsFile) {
                        runCatching { Files.deleteIfExists(newRoot.resolve(OWNED_DIRS_FILE)) }
                        runCatching { Files.deleteIfExists(newRoot.resolve("$OWNED_DIRS_FILE.tmp")) }
                    }
                    clearRelocateState()
                    AppLog.e("Download", "relocate failed to ${newRoot.toAbsolutePath()}", e)
                    return if (readyToPersist) {
                        "更改失败：无法保存新的缓存路径配置（原下载数据已完整保留）"
                    } else {
                        "更改失败：目标磁盘空间不足或没有写入权限"
                    }
                } finally {
                    staging?.let { SafeFileOps.deleteTreeSafelyNoFollow(it, boundaryRoot = newRoot) }
                }
                // 新路径已持久化并生效：此时再安全清理旧目录白名单部分
                var allOldRemoved = true
                whitelist.forEach { name ->
                    val target = oldRoot.resolve(name)
                    SafeFileOps.deleteTreeSafelyNoFollow(target, boundaryRoot = oldRoot)
                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                        allOldRemoved = false
                    }
                }
                if (allOldRemoved) {
                    clearRelocateState()
                }
                ensureMarker()
                AppLog.i("Download", "relocated root to ${newRoot.toAbsolutePath()} (${whitelist.size} manga dir(s))")
                return null
            } finally {
                synchronized(this) {
                    relocating = false
                    paused = wasPaused
                }
                if (!wasPaused) {
                    resumeInterrupted()
                    pump()
                }
            }
        } finally {
            relocateInProgress.set(false)
        }
    }

    private fun relocateStatePayload(phase: String, oldRoot: Path, newRoot: Path, whitelist: Set<String>): String =
        buildJsonObject {
            put("phase", phase)
            put("oldRoot", oldRoot.toAbsolutePath().normalize().toString())
            put("newRoot", newRoot.toAbsolutePath().normalize().toString())
            put(
                "whitelist",
                buildJsonArray { whitelist.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } },
            )
        }.toString()

    private fun commitRelocateRootAndState(oldRoot: Path, newRoot: Path, whitelist: Set<String>) {
        val custom = persistRootPath
        val payload = relocateStatePayload("CLEANING_OLD", oldRoot, newRoot, whitelist)
        if (custom != null) {
            custom(newRoot)
            withDb { db.mangaQueries.upsertPref(PREF_DOWNLOAD_RELOCATE_STATE, payload) }
            return
        }
        val normalized = newRoot.toAbsolutePath().normalize().toString()
        withDb {
            db.transaction {
                db.mangaQueries.upsertPref(LibraryRepository.PREF_DOWNLOAD_ROOT, normalized)
                db.mangaQueries.upsertPref(PREF_DOWNLOAD_RELOCATE_STATE, payload)
            }
        }
    }

    private fun writeRelocateState(phase: String, oldRoot: Path, newRoot: Path, whitelist: Set<String>) {
        runCatching {
            val payload = relocateStatePayload(phase, oldRoot, newRoot, whitelist)
            withDb { db.mangaQueries.upsertPref(PREF_DOWNLOAD_RELOCATE_STATE, payload) }
        }
    }

    private fun clearRelocateState() {
        runCatching {
            withDb { db.mangaQueries.upsertPref(PREF_DOWNLOAD_RELOCATE_STATE, "") }
        }
    }

    private fun cleanupOldRootAfterCommit(
        oldRootStr: String,
        newRootNorm: Path,
        currentNorm: Path,
        names: List<String>,
    ) {
        if (oldRootStr.isBlank()) {
            clearRelocateState()
            return
        }
        val or = Paths.get(oldRootStr).toAbsolutePath().normalize()
        if (currentNorm == newRootNorm && or != currentNorm && hasValidMarker(or)) {
            var allRemoved = true
            names.forEach { name ->
                val target = or.resolve(name)
                SafeFileOps.deleteTreeSafelyNoFollow(target, boundaryRoot = or)
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) allRemoved = false
            }
            if (allRemoved) clearRelocateState()
        } else {
            clearRelocateState()
        }
    }

    /**
     * 启动恢复未完成的目录迁移：
     * - 提交前中断（COPYING 且当前根 != 新根）：清理新根残留临时目录、已发布的白名单目录及无其余归属时的标记文件；
     * - 提交后中断（COPYING 且当前根 == 新根，或 CLEANING_OLD）：清理新根临时目录并补完旧根白名单清理。
     */
    private fun recoverPendingRelocation() {
        val raw = runCatching {
            withDb { db.mangaQueries.selectPref(PREF_DOWNLOAD_RELOCATE_STATE).executeAsOneOrNull() }
        }.getOrNull()?.trim().orEmpty()
        if (raw.isEmpty()) return
        runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            val phase = obj["phase"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val oldRootStr = obj["oldRoot"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val newRootStr = obj["newRoot"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val names = obj["whitelist"]?.jsonArray.orEmpty()
                .mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotEmpty() && !it.contains('/') && !it.contains('\\') && it != "." && it != ".." }
            val currentNorm = rootDir.toAbsolutePath().normalize()
            when (phase) {
                "COPYING" -> {
                    if (newRootStr.isNotBlank()) {
                        val nr = Paths.get(newRootStr).toAbsolutePath().normalize()
                        if (Files.isDirectory(nr, LinkOption.NOFOLLOW_LINKS) && !SafeFileOps.isLinkOrJunction(nr)) {
                            Files.newDirectoryStream(nr, ".gamanga-move-*").use { stream ->
                                stream.forEach { SafeFileOps.deleteTreeSafelyNoFollow(it, boundaryRoot = nr) }
                            }
                        }
                        if (currentNorm == nr) {
                            cleanupOldRootAfterCommit(oldRootStr, nr, currentNorm, names)
                        } else {
                            if (Files.isDirectory(nr, LinkOption.NOFOLLOW_LINKS) && !SafeFileOps.isLinkOrJunction(nr)) {
                                names.forEach { name ->
                                    SafeFileOps.deleteTreeSafelyNoFollow(nr.resolve(name), boundaryRoot = nr)
                                }
                                val nameKeys = names.mapTo(HashSet(), ::dirKey)
                                val remainingOwned = readOwnedMangaDirsFile(nr)
                                    .filter { dirKey(it) !in nameKeys && Files.exists(nr.resolve(it), LinkOption.NOFOLLOW_LINKS) }
                                if (remainingOwned.isEmpty()) {
                                    runCatching { Files.deleteIfExists(nr.resolve(MARKER_NAME)) }
                                    runCatching { Files.deleteIfExists(nr.resolve(OWNED_DIRS_FILE)) }
                                    runCatching { Files.deleteIfExists(nr.resolve("$OWNED_DIRS_FILE.tmp")) }
                                }
                            }
                            clearRelocateState()
                        }
                    } else {
                        clearRelocateState()
                    }
                }
                "CLEANING_OLD" -> {
                    if (newRootStr.isNotBlank()) {
                        val nr = Paths.get(newRootStr).toAbsolutePath().normalize()
                        cleanupOldRootAfterCommit(oldRootStr, nr, currentNorm, names)
                    } else {
                        clearRelocateState()
                    }
                }
                else -> clearRelocateState()
            }
        }.onFailure {
            AppLog.w("Download", "recoverPendingRelocation failed: ${it.message}")
            clearRelocateState()
        }
    }

    /** 当前下载缓存根目录。 */
    fun rootDir(): Path = rootDir

    /** 目录占用字节（不存在/读不了返回 0，绝不跟随符号链接或目录联结）。 */
    private fun dirSize(dir: Path): Long = SafeFileOps.directoryBytesNoFollow(dir)

    // ---- 队列泵 ----

    /**
     * 补位启动章节下载协程。空槽位数 = maxParallelChapters - 在飞任务数。
     * 整个「取队首 + 占 job 槽」在同一把锁里完成，防止两个 pump 重复启动同一章。
     */
    private fun isSourceDownloadOptInAllowed(sourceId: SourceId): Boolean = withDb {
        db.mangaQueries.selectPref(LibraryRepository.downloadOptInPrefKey(sourceId)).executeAsOneOrNull() == "1"
    }

    private fun taskSourceId(id: String): SourceId? = sourceIdOf(id.substringBefore('#'))

    private fun isLocalOrSelfHostedTask(id: String): Boolean =
        taskSourceId(id)?.let(::isLocalOrSelfHostedSource) == true

    private fun pump() {
        if (paused || relocating || startupFreezing) return // 全部暂停、目录迁移或启动冻结期间：不启动新章节，排队任务原地等待
        val pureLocal = AppModeStore.isPureLocalMode()
        val toStart = mutableListOf<Job>()
        synchronized(queue) {
            val pausedSet = _pausedTasks.value
            // CONSTRAINT: 统计全部尚未离开 activeRuns 的运行实例（含取消收尾中），保证实际并发不越界
            // 且同一 chapterLocalId 必须等待旧实例退出后才能启动新实例。
            while (activeRuns.size < maxParallelChapters) {
                val idx = queue.indexOfFirst { cand ->
                    val modeOk = !pureLocal || isLocalOrSelfHostedTask(cand)
                    val srcId = taskSourceId(cand)
                    val guardOk = srcId == null || SourceGuardRegistry.current(srcId) == null
                    val maxSourceParallel = srcId?.let { SourceRegistry.capabilitiesOf(it).download.maxParallelChapters }
                    val sourceParallelOk = maxSourceParallel == null ||
                        activeRuns.keys.count { taskSourceId(it) == srcId } < maxSourceParallel
                    cand !in pausedSet &&
                        modeOk &&
                        !activeRuns.containsKey(cand) &&
                        guardOk &&
                        sourceParallelOk
                }
                if (idx < 0) break
                val next = queue.removeAt(idx)
                val runId = runSeq.incrementAndGet()
                val job = scope.launch(start = CoroutineStart.LAZY) { downloadChapter(next, runId) }
                val run = ActiveRun(runId = runId, job = job)
                activeRuns[next] = run
                // CONSTRAINT: CoroutineStart.LAZY 在 start() 前被取消时不会进入 downloadChapter 的 finally，
                // 必须经由 invokeOnCompletion 兜底清理 activeRuns 槽位，避免章节永久死锁与并发槽泄漏。
                job.invokeOnCompletion {
                    val removed = synchronized(queue) { activeRuns.remove(next, run) }
                    if (removed) pump()
                }
                toStart += job
            }
        }
        toStart.forEach { it.start() }
    }

    /**
     * 暂停单个章节下载：保留已落盘半章页，若正在下载则取消协程并写回磁盘页数，
     * 随后触发 [pump] 让出并发槽给其他未暂停章节。
     */
    fun pauseTask(chapterLocalId: String) {
        val row = withDb { queries.selectDownloadById(chapterLocalId).executeAsOneOrNull() } ?: return
        if (row.status == DownloadStatus.COMPLETED.name) return
        _pausedTasks.update { it + chapterLocalId }
        persistPauseState()
        synchronized(queue) {
            queue.remove(chapterLocalId)
            activeRuns[chapterLocalId]?.job?.cancel()
        }
        if (row.status == DownloadStatus.DOWNLOADING.name) {
            val onDisk = countValidDownloadedPages(chapterDir(row.mangaId, row.chapterId))
            update(
                row.toTask(resolveMangaTitle(row.mangaId, row.id)).copy(
                    status = DownloadStatus.QUEUED,
                    downloadedPages = onDisk,
                    error = null,
                )
            )
        }
        AppLog.i("Download", "pauseTask $chapterLocalId")
        pump()
    }

    /**
     * 开始/继续单个章节下载。
     * 若当前处于全局「全部暂停」状态，仅解除该话暂停并保留其余未完成任务的暂停状态。
     */
    fun resumeTask(chapterLocalId: String) {
        val row = withDb { queries.selectDownloadById(chapterLocalId).executeAsOneOrNull() } ?: return
        if (row.status == DownloadStatus.COMPLETED.name) return
        if (row.status == DownloadStatus.FAILED.name) {
            retry(chapterLocalId)
            return
        }
        if (paused) {
            val otherUnfinished = withDb { queries.selectUnfinishedDownloads().executeAsList() }
                .map { it.id }
                .filter { it != chapterLocalId }
            _pausedTasks.update { it + otherUnfinished }
            paused = false
        }
        _pausedTasks.update { it - chapterLocalId }
        persistPauseState()
        synchronized(queue) {
            if (chapterLocalId !in queue) queue.addLast(chapterLocalId)
        }
        AppLog.i("Download", "resumeTask $chapterLocalId")
        pump()
    }

    /**
     * 全部暂停：取消在飞协程（保留已落盘半章文件供下次续跑），
     * 并将 DOWNLOADING 任务置回 QUEUED（写回磁盘已下页数）同时清空排队队列。
     */
    fun pauseAll() {
        paused = true
        synchronized(queue) {
            queue.clear()
            activeRuns.values.forEach { it.job.cancel() }
        }
        val unfinished = withDb { queries.selectUnfinishedDownloads().executeAsList() }
        _pausedTasks.update { it + unfinished.map { row -> row.id } }
        persistPauseState()
        unfinished.forEach { row ->
            if (row.status == DownloadStatus.DOWNLOADING.name) {
                // 保留已下载进度：磁盘页数写回 DB——下载页显示
                // 「已暂停 N/M 页」+ 停住的进度条，而不是归零显示「等待中」。
                val onDisk = countValidDownloadedPages(chapterDir(row.mangaId, row.chapterId))
                update(
                    row.toTask(resolveMangaTitle(row.mangaId, row.id)).copy(
                        status = DownloadStatus.QUEUED,
                        downloadedPages = onDisk,
                        error = null,
                    )
                )
            }
        }
        AppLog.i("Download", "pauseAll: in-flight cancelled, unfinished reverted to QUEUED (disk pages kept)")
    }

    /**
     * 仅暂停在飞的在线源下载（保留局域网自建书库任务与全局暂停状态）。
     * 供切入纯本地看书模式时调用：取消在飞在线协程、将其移出内存队列并写回磁盘已下页数，
     * 不删除数据库记录，切回正常模式后可无缝续跑。
     */
    fun pauseOnlineInFlight() {
        val onlineJobIds = synchronized(queue) {
            queue.removeAll { !isLocalOrSelfHostedTask(it) }
            activeRuns.entries
                .filter { (id, _) -> !isLocalOrSelfHostedTask(id) }
                .map { (id, run) ->
                    run.job.cancel()
                    id
                }
        }
        withDb { queries.selectUnfinishedDownloads().executeAsList() }.forEach { row ->
            val isLocalOrLan = sourceTypeOf(row.mangaId)?.let(::isLocalOrSelfHostedSource) == true
            if (!isLocalOrLan && row.status == DownloadStatus.DOWNLOADING.name) {
                val onDisk = countValidDownloadedPages(chapterDir(row.mangaId, row.chapterId))
                update(
                    row.toTask(resolveMangaTitle(row.mangaId, row.id)).copy(
                        status = DownloadStatus.QUEUED,
                        downloadedPages = onDisk,
                        error = null,
                    )
                )
            }
        }
        if (onlineJobIds.isNotEmpty()) {
            AppLog.i("Download", "pauseOnlineInFlight: ${onlineJobIds.size} online task(s) reverted to QUEUED")
        }
    }

    /** 全部开始：解除全局与单话暂停，所有未完成任务重新排队并补位启动。 */
    fun resumeAll(onlyLocalOrSelfHosted: Boolean = false) {
        paused = false
        val unfinished = withDb { queries.selectUnfinishedDownloads().executeAsList() }
            .filter { row ->
                !onlyLocalOrSelfHosted ||
                    sourceTypeOf(row.mangaId)?.let(::isLocalOrSelfHostedSource) == true
            }
            .map { it.id }
        _pausedTasks.update { it - unfinished.toSet() }
        persistPauseState()
        synchronized(queue) {
            unfinished.forEach { id -> if (id !in queue) queue.addLast(id) }
        }
        AppLog.i("Download", "resumeAll: ${unfinished.size} unfinished task(s) re-queued")
        pump()
    }

    fun isPaused(): Boolean = paused

    private fun isCurrentRun(id: String, runId: Long): Boolean =
        activeRuns[id]?.runId == runId && !paused && id !in _pausedTasks.value && taskExists(id)

    private fun updateIfCurrentRun(id: String, runId: Long, transform: (DownloadTask) -> DownloadTask): Boolean =
        synchronized(dbLock) {
            if (!isCurrentRun(id, runId)) return@synchronized false
            val cur = _tasks.value[id] ?: taskOf(id) ?: return@synchronized false
            update(transform(cur))
            true
        }

    private suspend fun downloadChapter(id: String, runId: Long) {
        val task = taskOf(id) ?: return
        try {
            if (!updateIfCurrentRun(id, runId) { it.copy(status = DownloadStatus.DOWNLOADING, error = null) }) return
            val type = sourceTypeOf(task.mangaId)
                ?: throw IllegalStateException("无法识别来源：${task.mangaId}")
            val dir = chapterDir(task.mangaId, task.chapterId)
            var retriedFromStaleCache = false
            while (true) {
                if (!isCurrentRun(id, runId)) return
                val diskValidFileCount = countValidDownloadedPages(dir)
                val knownPageCount = maxOf(task.pageCount, diskValidFileCount)
                val cachedPages = if (!retriedFromStaleCache) {
                    readCachedPageList(dir)?.takeIf { cached ->
                        cached.size >= diskValidFileCount &&
                            !isSuspiciouslyTruncatedPageList(fetchedCount = cached.size, knownPageCount = knownPageCount)
                    }
                } else {
                    null
                }
                val usedDiskPageCache = cachedPages != null
                // 1) 取图片列表：优先命中未完成章节的磁盘页面清单，避免重启/暂停续传再次打开源站章节页。
                val pages = if (cachedPages != null) {
                    cachedPages
                } else {
                    val fetched = try {
                        if (pagesOf === DEFAULT_PAGES_OF && SourceRegistry.adapterOf(type) == null) {
                            throw DownloadException("源插件未安装，无法下载：${task.mangaId}")
                        }
                        withContext(Dispatchers.IO) { pagesOf(type, task.chapterId) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: DownloadException) {
                        throw e
                    } catch (e: Throwable) {
                        throw DownloadException("取图片列表失败：${e.message ?: e::class.simpleName}", e)
                    }
                    if (!isCurrentRun(id, runId)) return
                    if (fetched.isEmpty()) throw DownloadException("该话没有图片（源站返回空列表）")
                    if (isSuspiciouslyTruncatedPageList(fetchedCount = fetched.size, knownPageCount = knownPageCount)) {
                        PageCache.invalidate(type, task.chapterId)
                        throw DownloadException(
                            "获取到的页数不完整（仅 ${fetched.size}/$knownPageCount 页），疑似网络中断导致加载不完整，请重试",
                        )
                    }
                    writeCachedPageList(dir, fetched)
                    fetched
                }
                if (!updateIfCurrentRun(id, runId) { it.copy(status = DownloadStatus.DOWNLOADING, pageCount = pages.size) }) return
                // 2) 断点续传：清理上次异常中断残留的 .tmp 临时文件（保留 .part 供原生 Range 断点续传），再按页序索引匹配并去重已落盘有效页。
                Files.createDirectories(dir)
                dir.toFile().listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".tmp") && it.name.startsWith(".") }
                    ?.forEach { runCatching { it.delete() } }
                val existingFiles = dedupIndexedPageFiles(dir, maxPages = pages.size)
                val existingIndices = existingFiles.mapNotNullTo(HashSet(existingFiles.size)) {
                    it.nameWithoutExtension.toIntOrNull()
                }
                // 3) 下载正文图片：
                // CONSTRAINT: 声明了严格节流策略的源须按配置并发度与页间间隔顺序下载，降低触发风控的概率。
                val done = java.util.concurrent.atomic.AtomicInteger(existingFiles.size)
                val bytes = java.util.concurrent.atomic.AtomicLong(existingFiles.sumOf { it.length() })
                suspend fun downloadOnePage(i: Int, page: PageImage): Boolean {
                    if (!isCurrentRun(id, runId)) return false
                    if (i in existingIndices) return false
                    val fileName = pageFileName(i, page.url)
                    val targetFile = dir.resolve(fileName)
                    val useNativeStream = fetchPage === DEFAULT_FETCH_PAGE &&
                        !app.gamanga.desktop.source.ImageByteTransforms.has(page.url) &&
                        app.gamanga.desktop.plugin.NativePluginBridge.isNativeHttpAvailable()
                    val writtenBytes: Long = if (useNativeStream) {
                        val partFile = dir.resolve(".$fileName.part")
                        val streamBytes = try {
                            downloadPageStreamWithRetry(page, i + 1, pages.size, type, targetFile, partFile)
                        } catch (e: DownloadException) {
                            val rootCause = e.cause
                            val authOrGone = rootCause != null && (
                                rootCause.isGoneError ||
                                    (rootCause is HttpException && rootCause.status in setOf(403, 404, 410))
                                )
                            if (usedDiskPageCache && !retriedFromStaleCache && authOrGone) {
                                throw StalePageCacheException(e)
                            }
                            throw e
                        }
                        val stillActiveAfterStream = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false
                        if (!stillActiveAfterStream || !isCurrentRun(id, runId)) {
                            runCatching { Files.deleteIfExists(targetFile) }
                            return false
                        }
                        streamBytes
                    } else {
                        val data = try {
                            fetchPageWithRetry(page, i + 1, pages.size, type)
                        } catch (e: DownloadException) {
                            val rootCause = e.cause
                            val authOrGone = rootCause != null && (
                                rootCause.isGoneError ||
                                    (rootCause is HttpException && rootCause.status in setOf(403, 404, 410))
                                )
                            if (usedDiskPageCache && !retriedFromStaleCache && authOrGone) {
                                throw StalePageCacheException(e)
                            }
                            throw e
                        }
                        val stillActiveBeforeWrite = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false
                        if (!stillActiveBeforeWrite || !isCurrentRun(id, runId)) return false
                        // CONSTRAINT: 页文件先写同目录临时文件再原子重命名，防止中途断电或强杀留下非空截断文件被续传误判为已完成。
                        val tmpFile = dir.resolve(".$fileName.$runId.tmp")
                        try {
                            Files.write(
                                tmpFile,
                                data,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING,
                            )
                            try {
                                Files.move(
                                    tmpFile,
                                    targetFile,
                                    StandardCopyOption.ATOMIC_MOVE,
                                    StandardCopyOption.REPLACE_EXISTING,
                                )
                            } catch (_: AtomicMoveNotSupportedException) {
                                Files.move(tmpFile, targetFile, StandardCopyOption.REPLACE_EXISTING)
                            }
                        } catch (writeErr: Throwable) {
                            runCatching { Files.deleteIfExists(tmpFile) }
                            throw writeErr
                        }
                        data.size.toLong()
                    }
                    if (!isCurrentRun(id, runId)) return false
                    bytes.addAndGet(writtenBytes)
                    recordRate(writtenBytes)
                    val n = done.incrementAndGet()
                    val stillActive = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false
                    synchronized(dbLock) {
                        if (stillActive && isCurrentRun(id, runId)) {
                            val cur = _tasks.value[id]
                            if (cur != null && n > cur.downloadedPages) {
                                update(
                                    cur.copy(
                                        status = DownloadStatus.DOWNLOADING,
                                        pageCount = pages.size,
                                        downloadedPages = n,
                                        totalBytes = bytes.get(),
                                    )
                                )
                            }
                        }
                    }
                    return true
                }
                try {
                    val downloadPolicy = SourceRegistry.capabilitiesOf(type).download
                    val delayRange = downloadPolicy.pageDelayRangeMs
                    val staggerRange = downloadPolicy.batchStaggerRangeMs
                    if (downloadPolicy.maxParallelPages != null || delayRange != null) {
                        val batchSize = (downloadPolicy.maxParallelPages ?: maxParallelPages).coerceAtLeast(1)
                        val pending = pages.withIndex().filter { (i, _) -> i !in existingIndices }
                        var delayBeforeNextBatch = !usedDiskPageCache && existingIndices.isNotEmpty()
                        for (batch in pending.chunked(batchSize)) {
                            if (!isCurrentRun(id, runId)) break
                            if (delayBeforeNextBatch) {
                                val paceMs = when {
                                    delayRange != null -> throttledPageDelayMs?.invoke()?.coerceAtLeast(0L)
                                        ?: sampleDelayMs(delayRange)
                                    else -> 0L
                                }
                                if (paceMs > 0L) delay(paceMs)
                            }
                            coroutineScope {
                                batch.mapIndexed { batchIdx, (pageIdx, page) ->
                                    async {
                                        if (batchIdx > 0 && staggerRange != null) {
                                            val staggerMs = sampleDelayMs(staggerRange)
                                            if (staggerMs > 0L) delay(staggerMs)
                                        }
                                        downloadOnePage(pageIdx, page)
                                    }
                                }.awaitAll()
                            }
                            delayBeforeNextBatch = true
                        }
                    } else {
                        val gate = Semaphore(maxParallelPages)
                        coroutineScope {
                            pages.mapIndexed { i, page ->
                                async {
                                    gate.withPermit {
                                        downloadOnePage(i, page)
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                } catch (e: StalePageCacheException) {
                    if (!retriedFromStaleCache) {
                        retriedFromStaleCache = true
                        deleteCachedPageList(dir)
                        PageCache.invalidate(type, task.chapterId)
                        AppLog.i("Download", "stale page cache invalidated, refreshing list for ${task.id}")
                        continue
                    } else {
                        throw (e.cause ?: e)
                    }
                }
                // 4) 完成前最后确认仍属当前运行实例且页序 0 until pages.size 全部完整落盘
                val stillActiveAtEnd = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive != false
                if (!stillActiveAtEnd || !isCurrentRun(id, runId)) return
                val finalFiles = dedupIndexedPageFiles(dir, maxPages = pages.size)
                val contiguousComplete = finalFiles.size == pages.size &&
                    finalFiles.withIndex().all { (idx, file) -> file.nameWithoutExtension.toIntOrNull() == idx }
                if (!contiguousComplete) {
                    throw DownloadException("章节页面不完整（已落盘 ${finalFiles.size}/${pages.size} 页），请重试")
                }
                // 清理页序超界或同页序多扩展名的冗余文件及页面列表缓存
                val keeperPaths = finalFiles.mapTo(HashSet()) { it.absolutePath }
                dir.toFile().listFiles()?.forEach { f ->
                    if (f.isFile && f.nameWithoutExtension.toIntOrNull() != null && f.absolutePath !in keeperPaths) {
                        f.delete()
                    }
                }
                deleteCachedPageList(dir)
                // 顺带回填章节页数（供未在章节列表提供页数的源补齐信息）
                withDb {
                    if (!isCurrentRun(id, runId)) return
                    db.mangaQueries.updateChapterPageCount(pages.size.toLong(), id)
                }
                val finalBytes = finalFiles.sumOf { it.length() }
                if (!updateIfCurrentRun(id, runId) { cur ->
                        cur.copy(
                            status = DownloadStatus.COMPLETED,
                            pageCount = pages.size,
                            downloadedPages = pages.size,
                            totalBytes = finalBytes,
                            error = null,
                        )
                    }
                ) return
                AppLog.i(
                    "Download",
                    "completed ${task.mangaId}#${task.chapterId} '${task.chapterName}' " +
                        "${pages.size} pages / $finalBytes bytes"
                )
                break
            }
        } catch (e: CancellationException) {
            // 取消（删除任务 / 暂停 / 应用退出）不是失败：原样抛出，不写任何状态。
            throw e
        } catch (e: Throwable) {
            // 删除/暂停竞态：仅当仍属当前有效运行实例时才写回 FAILED。
            if (!isCurrentRun(id, runId)) return
            updateIfCurrentRun(id, runId) { cur ->
                cur.copy(
                    status = DownloadStatus.FAILED,
                    error = e.displayMessage(task.chapterName),
                )
            }
            AppLog.e("Download", "failed ${task.mangaId}#${task.chapterId} '${task.chapterName}'", e)
        } finally {
            var shouldCleanDir = false
            synchronized(queue) {
                // CONSTRAINT: 仅 compare-and-remove 属于本 runId 的运行槽位，且不从 queue 移除 id，
                // 避免旧协程取消收尾时误删刚通过 resumeTask/retry 重新排队的同章任务。
                val current = activeRuns[id]
                if (current != null && current.runId == runId) {
                    activeRuns.remove(id, current)
                }
                if (!taskExists(id) && !activeRuns.containsKey(id) && id !in queue) {
                    shouldCleanDir = true
                }
            }
            if (shouldCleanDir) {
                SafeFileOps.deleteTreeSafelyNoFollow(chapterDir(task.mangaId, task.chapterId), boundaryRoot = rootDir)
            }
            pump() // 这一章让出槽位，队列里等待的新运行或下一章立即补上
        }
    }

    /**
     * 单页下载 + 有限重试。配额/条目失效类错误不重试（重试没意义还白烧请求），
     * 其余（网络抖动、5xx）退避重试 [PAGE_FETCH_ATTEMPTS] 次。
     *
     * 为什么值得重试：旧实现任一页 fetch 抛错就取消全章——用户下了 90% 也
     * 整体失败、进度全废。实测「下载接近完成时却提示失败」的真因：
     * 单页瞬时失败被放大成整章失败，且错误信息是裸异常消息，不带页码/阶段。
     */
    private fun sampleDelayMs(range: LongRange): Long {
        val lo = range.first.coerceAtLeast(0L)
        val hi = range.last.coerceAtLeast(lo)
        return if (hi <= lo) lo else kotlin.random.Random.nextLong(lo, hi)
    }

    private suspend fun downloadPageStreamWithRetry(
        page: PageImage,
        pageNo: Int,
        total: Int,
        type: SourceId?,
        targetFile: Path,
        partFile: Path,
    ): Long {
        val nonRetryableStatuses = setOf(210, 429) +
            (type?.let { SourceRegistry.capabilitiesOf(it).download.nonRetryableStatuses }.orEmpty())
        var last: Throwable? = null
        repeat(PAGE_FETCH_ATTEMPTS) { attempt ->
            try {
                return Http.downloadImageToFile(
                    url = page.url,
                    headers = page.requestHeaders(),
                    targetFile = targetFile,
                    partFile = partFile,
                    sourceType = type,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is SourceRestrictedException) {
                    val label = type?.let(SourceRegistry::displayNameOf) ?: "该源"
                    throw DownloadException(e.message ?: "${label}已暂停自动请求", e)
                }
                if ((e is HttpException && e.status in nonRetryableStatuses) || e.isQuotaError || e.isGoneError) {
                    runCatching { Files.deleteIfExists(partFile) }
                    throw DownloadException(
                        sanitizeText("第 $pageNo/$total 页下载失败：${e.message ?: "图片获取失败"}"), e
                    )
                }
                last = e
                if (attempt < PAGE_FETCH_ATTEMPTS - 1) delay(PAGE_RETRY_BACKOFF_MS * (attempt + 1))
            }
        }
        val reason = last?.message ?: last?.let { it::class.simpleName } ?: "未知错误"
        throw DownloadException(sanitizeText("第 $pageNo/$total 页下载失败（重试 ${PAGE_FETCH_ATTEMPTS} 次仍失败）：$reason"), last)
    }

    private suspend fun fetchPageWithRetry(
        page: PageImage,
        pageNo: Int,
        total: Int,
        type: SourceId?,
    ): ByteArray {
        val nonRetryableStatuses = setOf(210, 429) +
            (type?.let { SourceRegistry.capabilitiesOf(it).download.nonRetryableStatuses }.orEmpty())
        var last: Throwable? = null
        repeat(PAGE_FETCH_ATTEMPTS) { attempt ->
            try {
                return fetchPage(page, type)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is SourceRestrictedException) {
                    val label = type?.let(SourceRegistry::displayNameOf) ?: "该源"
                    throw DownloadException(e.message ?: "${label}已暂停自动请求", e)
                }
                if ((e is HttpException && e.status in nonRetryableStatuses) || e.isQuotaError || e.isGoneError) {
                    throw DownloadException(
                        sanitizeText("第 $pageNo/$total 页下载失败：${e.message ?: "图片获取失败"}"), e
                    )
                }
                last = e
                if (attempt < PAGE_FETCH_ATTEMPTS - 1) delay(PAGE_RETRY_BACKOFF_MS * (attempt + 1))
            }
        }
        val reason = last?.message ?: last?.let { it::class.simpleName } ?: "未知错误"
        throw DownloadException(sanitizeText("第 $pageNo/$total 页下载失败（重试 ${PAGE_FETCH_ATTEMPTS} 次仍失败）：$reason"), last)
    }

    /** 失败展示信息：已带上下文的（[DownloadException]）原样用，裸异常补上章节名。 */
    private fun Throwable.displayMessage(chapterName: String): String =
        sanitizeText(
            if (this is DownloadException) message ?: "下载失败"
            else "《$chapterName》下载失败：${message ?: this::class.simpleName ?: "未知错误"}"
        )

    // ---- 孤儿清理（移出书架后的磁盘文件 + DB 行）----

    /**
     * 收尾「库里已经没有这本书」的下载缓存。
     *
     * [liveMangaIds] 传的是**库里所有 manga 行**（[LibraryRepository.allMangaIds]），
     * **不是**书架条目 —— 移出书架是软移出（只翻 `inLibrary`），下载缓存必须留着。
     */
    private suspend fun cleanupOrphans(liveMangaIds: Set<String>) {
        // CONSTRAINT: 先在互斥锁内检测 relocate 状态并取消在途孤儿下载协程，锁外等待协程退出后再删盘，
        // 避免在途 downloadOnePage 重建已删目录或与 relocate 并发操作同一目录。
        val orphanJobs = synchronized(this) {
            if (relocating) return
            val staleTaskIds = _tasks.value.values
                .filter { it.mangaId !in liveMangaIds }
                .mapTo(HashSet()) { it.id }
            synchronized(queue) {
                if (staleTaskIds.isNotEmpty()) {
                    queue.removeAll(staleTaskIds)
                }
                val jobs = mutableListOf<Job>()
                activeRuns.entries.forEach { (taskId, active) ->
                    val isOrphan = taskId in staleTaskIds ||
                        _tasks.value[taskId]?.mangaId?.let { it !in liveMangaIds } == true
                    if (isOrphan) {
                        activeRuns.remove(taskId, active)
                        active.job.cancel()
                        jobs += active.job
                    }
                }
                jobs
            }
        }
        if (orphanJobs.isNotEmpty()) {
            orphanJobs.forEach { runCatching { it.join() } }
        }
        synchronized(this) {
            if (relocating) return
            // 目录名是 sanitize 过的，比对时用同一套规则且在 Windows 下大小写不敏感
            val liveDirKeys = liveMangaIds.mapTo(HashSet()) { dirKey(sanitizePathSegment(it)) }
            val dbOrphanRows = withDb {
                queries.selectAllDownloads().executeAsList().filter { it.mangaId !in liveMangaIds }
            }
            val staleMirrorTasks = _tasks.value.values.filter { it.mangaId !in liveMangaIds }

            // CONSTRAINT: 绝不通过遍历 rootDir 差集授权删除；仅允许清理在登记表、DB 或任务镜像中
            // 确有应用归属记录的孤儿漫画目录，旧目录中无可靠归属的旁路内容一律原样保留。
            val ownedCandidates = buildSet {
                addAll(snapshotOwnedMangaDirs())
                dbOrphanRows.forEach { add(sanitizePathSegment(it.mangaId)) }
                staleMirrorTasks.forEach { add(sanitizePathSegment(it.mangaId)) }
            }.filter { it.isNotEmpty() && dirKey(it) !in liveDirKeys }

            if (hasValidMarker(rootDir)) {
                val removed = mutableListOf<String>()
                ownedCandidates.forEach { dirName ->
                    val child = rootDir.resolve(dirName)
                    if (Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
                        SafeFileOps.deleteTreeSafelyNoFollow(child, boundaryRoot = rootDir)
                    }
                    if (!Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
                        removed += dirName
                    }
                }
                unregisterOwnedMangaDirs(removed)
            } else {
                AppLog.w("Download", "cleanupOrphans skipped disk sweep: no valid marker in $rootDir")
            }

            withDb {
                dbOrphanRows.forEach { queries.deleteDownload(it.id) }
            }
            val staleMirrorIds = staleMirrorTasks.map { it.id }
            if (staleMirrorIds.isNotEmpty()) {
                _tasks.update { map -> map - staleMirrorIds.toSet() }
                _pausedTasks.update { set -> set - staleMirrorIds.toSet() }
                if (_tasks.value.values.none { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING }) {
                    paused = false
                }
                persistPauseState()
            }
        }
    }

    // ---- 状态读写 ----

    private fun taskOf(id: String): DownloadTask? =
        withDb { queries.selectDownloadById(id).executeAsOneOrNull() }?.let { row ->
            row.toTask(resolveMangaTitle(row.mangaId, row.id))
        }

    private fun resolveMangaTitle(mangaId: String, taskId: String? = null, preferred: String = ""): String {
        preferred.takeIf { it.isNotBlank() }?.let { return it }
        taskId?.let { _tasks.value[it]?.mangaTitle }?.takeIf { it.isNotBlank() }?.let { return it }
        _tasks.value.values.firstOrNull { it.mangaId == mangaId && it.mangaTitle.isNotBlank() }?.mangaTitle?.let { return it }
        return synchronized(dbLock) {
            runCatching { db.mangaQueries.selectMangaById(mangaId).executeAsOneOrNull()?.title }.getOrNull().orEmpty()
        }
    }

    private fun update(task: DownloadTask) {
        // 内存镜像与库行用同一个时间戳：下载管理页组内按 createdAt（入队序）
        // 排序，updatedAt 只反映"最近一次进度变化"，不参与排序——两边不一致
        // 会出现「刚操作完的任务不动」。
        val now = System.currentTimeMillis()
        val safeTitle = if (task.mangaTitle.isNotBlank()) task.mangaTitle else resolveMangaTitle(task.mangaId, task.id)
        val stamped = task.copy(mangaTitle = safeTitle, updatedAt = now)
        persist(stamped, now)
        _tasks.update { it + (stamped.id to stamped) }
    }

    private fun persist(task: DownloadTask, now: Long) {
        // 章节内是 maxParallelPages 个协程并发下载，每下完一页都会走到这里；
        // 而 JdbcSqliteDriver **复用同一个 JDBC 连接**。多线程同时往一个 SQLite
        // 连接写，轻则 SQLITE_BUSY，重则互相等待——表现是「进度卡住不动」，
        // 测试里就是偶发干等超时（追到的现象）。写只有几十微秒，串行化很划算。
        synchronized(dbLock) {
            queries.upsertDownload(
                id = task.id,
                mangaId = task.mangaId,
                chapterId = task.chapterId,
                name = task.chapterName,
                pageCount = task.pageCount.toLong(),
                downloadedPages = task.downloadedPages.toLong(),
                status = task.status.name,
                error = task.error,
                totalBytes = task.totalBytes,
                updatedAt = now,
                createdAt = task.createdAt,
            )
        }
    }

    /** 任务行是否还在（被 delete() 删掉时页协程要停手）。读也走同一把锁，理由见 [persist]。 */
    private fun taskExists(id: String): Boolean = synchronized(dbLock) {
        queries.selectDownloadById(id).executeAsOneOrNull() != null
    }

    private fun persistPauseState() {
        runCatching {
            withDb {
                val isPaused = paused
                val pausedIds = _pausedTasks.value
                db.mangaQueries.upsertPref(PREF_DOWNLOAD_PAUSED, if (isPaused) "1" else "0")
                db.mangaQueries.upsertPref(PREF_DOWNLOAD_PAUSED_TASKS, pausedIds.joinToString("\n"))
            }
        }
    }

    private fun reloadFromDb() {
        val loaded = withDb {
            queries.selectDownloadsWithTitle().executeAsList()
        }.associate { it.id to it.toTask() }
        _tasks.value = loaded
        val unfinishedIds = loaded.values
            .filter { it.status == DownloadStatus.QUEUED || it.status == DownloadStatus.DOWNLOADING }
            .mapTo(HashSet()) { it.id }
        val savedPaused = runCatching {
            withDb { db.mangaQueries.selectPref(PREF_DOWNLOAD_PAUSED).executeAsOneOrNull() }
        }.getOrNull() == "1"
        val savedPausedTasks = runCatching {
            withDb { db.mangaQueries.selectPref(PREF_DOWNLOAD_PAUSED_TASKS).executeAsOneOrNull() }
        }.getOrNull()
            ?.lineSequence()
            ?.map(String::trim)
            ?.filter { it.isNotEmpty() && it in unfinishedIds }
            ?.toSet()
            ?: emptySet()
        _paused.value = savedPaused && unfinishedIds.isNotEmpty()
        _pausedTasks.value = savedPausedTasks
    }

    // ---- 路径与命名 ----

    /** 仅当章节任务已完成且磁盘目录含图片文件时返回章节本地目录。 */
    fun completedChapterDir(chapterLocalId: String): Path? {
        val task = _tasks.value[chapterLocalId] ?: taskOf(chapterLocalId) ?: return null
        if (task.status != DownloadStatus.COMPLETED) return null
        val dir = chapterDir(task.mangaId, task.chapterId)
        if (!Files.isDirectory(dir)) return null
        val hasImage = Files.list(dir).use { s -> s.anyMatch { Files.isRegularFile(it) } }
        return if (hasImage) dir else null
    }

    private fun chapterDir(mangaId: String, chapterId: String): Path {
        val base = rootDir.toAbsolutePath().normalize()
        val safeManga = sanitizePathSegment(mangaId).ifEmpty { hashSegmentFallback(mangaId) }
        val safeChapter = sanitizePathSegment(chapterId).ifEmpty { hashSegmentFallback(chapterId) }
        val resolved = base
            .resolve(safeManga)
            .resolve(safeChapter)
            .normalize()
        // CONSTRAINT: 防止恶意/异常源站 ID 触发路径穿越，删除或写入绝不能越出下载根目录。
        require(resolved != base && resolved.startsWith(base)) {
            "下载目录越界：$resolved (root=$base)"
        }
        return resolved
    }

    private fun pageFileName(index: Int, url: String): String =
        "%04d.%s".format(index, extensionOf(url))

    internal fun countValidDownloadedPages(dir: Path): Int =
        dedupIndexedPageFiles(dir).size

    /** 按页序整数去重（同索引多扩展名混存时优先保留最新非空文件），并可选限定 `0 until maxPages`。 */
    private fun dedupIndexedPageFiles(dir: Path, maxPages: Int? = null): List<java.io.File> {
        val raw = dir.toFile().listFiles()
            ?.mapNotNull { f ->
                val idx = f.nameWithoutExtension.toIntOrNull()
                if (!f.isFile || f.length() <= 0 || idx == null || idx < 0) null
                else if (maxPages != null && idx >= maxPages) null
                else idx to f
            } ?: return emptyList()
        if (raw.isEmpty()) return emptyList()
        val byIndex = LinkedHashMap<Int, java.io.File>(raw.size)
        for ((idx, file) in raw) {
            val prev = byIndex[idx]
            if (prev == null || file.lastModified() > prev.lastModified()) {
                byIndex[idx] = file
            }
        }
        return byIndex.entries.sortedBy { it.key }.map { it.value }
    }

    internal fun readCachedPageList(
        dir: Path,
        now: Long = System.currentTimeMillis(),
    ): List<PageImage>? = Companion.readCachedPageList(dir, now)

    internal fun writeCachedPageList(
        dir: Path,
        pages: List<PageImage>,
        now: Long = System.currentTimeMillis(),
    ) = Companion.writeCachedPageList(dir, pages, now)

    internal fun deleteCachedPageList(dir: Path) = Companion.deleteCachedPageList(dir)

    companion object {
        private const val PREF_DOWNLOAD_PAUSED = "download.paused"
        private const val PREF_DOWNLOAD_PAUSED_TASKS = "download.pausedTasks"
        private const val PREF_DOWNLOAD_RELOCATE_STATE = "download.relocateState"

        internal fun readCachedPageList(
            dir: Path,
            now: Long = System.currentTimeMillis(),
        ): List<PageImage>? = try {
            val file = dir.resolve(PAGES_CACHE_FILE)
            if (!Files.isRegularFile(file)) {
                null
            } else {
                val root = Json.parseToJsonElement(Files.readString(file)).jsonObject
                val savedAt = root["savedAt"]?.jsonPrimitive?.longOrNull ?: 0L
                if (savedAt <= 0L || now - savedAt > PAGES_CACHE_TTL_MS) {
                    null
                } else {
                    val rawPages = root["pages"]?.jsonArray.orEmpty()
                    if (rawPages.isEmpty()) {
                        null
                    } else {
                        val parsed = rawPages.map { el ->
                            val obj = el.jsonObject
                            val url = obj["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                                return null
                            }
                            // CONSTRAINT: 旧版断点缓存若残留敏感查询参数（如 apiKey），立即作废删除并重新拉取无凭据列表。
                            if (Http.stripSensitiveQueryParams(url) != url) {
                                deleteCachedPageList(dir)
                                return null
                            }
                            PageImage(
                                url = url,
                                referer = obj["referer"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
                                width = obj["width"]?.jsonPrimitive?.intOrNull ?: 0,
                                height = obj["height"]?.jsonPrimitive?.intOrNull ?: 0,
                            )
                        }
                        parsed
                    }
                }
            }
        } catch (_: Throwable) {
            null
        }

        internal fun writeCachedPageList(
            dir: Path,
            pages: List<PageImage>,
            now: Long = System.currentTimeMillis(),
        ) {
            if (pages.isEmpty()) return
            runCatching {
                Files.createDirectories(dir)
                val tmp = dir.resolve("$PAGES_CACHE_FILE.tmp")
                val target = dir.resolve(PAGES_CACHE_FILE)
                val root = buildJsonObject {
                    put("savedAt", now)
                    put(
                        "pages",
                        buildJsonArray {
                            pages.forEach { p ->
                                add(
                                    buildJsonObject {
                                        put("url", Http.stripSensitiveQueryParams(p.url))
                                        p.referer?.let { put("referer", it) }
                                        if (p.width > 0) put("width", p.width)
                                        if (p.height > 0) put("height", p.height)
                                    }
                                )
                            }
                        },
                    )
                }
                Files.writeString(tmp, root.toString())
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        internal fun deleteCachedPageList(dir: Path) {
            runCatching {
                Files.deleteIfExists(dir.resolve(PAGES_CACHE_FILE))
                Files.deleteIfExists(dir.resolve("$PAGES_CACHE_FILE.tmp"))
            }
        }

        /** 用户在设置中自选目录时自动建立的专用下载缓存子目录名。 */
        const val DEDICATED_CACHE_SUBDIR = "gamanga-downloads"

        /**
         * 将用户在设置中选择的目录解析为专用下载缓存根目录：
         * - 危险系统/个人目录或符号链接/联结原样返回，交由 [relocate] 明确拒绝；
         * - 已是专用子目录名或已带缓存标记的目录直接使用；
         * - 其他目录一律落到 `<selected>/gamanga-downloads`，与用户其他文件严格隔离。
         */
        fun resolveUserSelectedRoot(selected: Path): Path {
            val norm = selected.toAbsolutePath().normalize()
            if (norm.isDangerousUserOrSystemRoot() || SafeFileOps.isLinkOrJunction(norm)) return norm
            val leaf = norm.fileName?.toString().orEmpty()
            if (leaf.equals(DEDICATED_CACHE_SUBDIR, ignoreCase = true) ||
                Files.isRegularFile(norm.resolve(MARKER_NAME), LinkOption.NOFOLLOW_LINKS)
            ) {
                return norm
            }
            return norm.resolve(DEDICATED_CACHE_SUBDIR)
        }

        /** 本地章节 id：与 chapter 表同构（"<mangaId>#<sourceChapterId>"）。 */
        fun chapterLocalId(mangaId: String, sourceChapterId: String) = "$mangaId#$sourceChapterId"

        private val WINDOWS_RESERVED_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )

        private fun hashSegmentFallback(raw: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
            val hex = digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            return "_seg_$hex"
        }

        /**
         * 路径段净化：只保留 ASCII 字母数字与 `._-`，其余折叠成 `_`。
         * 强制拦截 `.`、`..`、纯点号及 Windows 保留设备名，防止路径穿越或设备句柄异常；空串保持为空，由 chapterDir 兜底。
         */
        internal fun sanitizePathSegment(segment: String): String {
            if (segment.isEmpty()) return ""
            val cleaned = segment.map { c ->
                val ok = c.code in 48..57 || c.code in 65..90 || c.code in 97..122 || c in "._-"
                if (ok) c else '_'
            }.joinToString("").trim { it == '.' || it == ' ' }
            val stem = cleaned.substringBefore('.').uppercase()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." || stem in WINDOWS_RESERVED_NAMES) {
                return hashSegmentFallback(segment)
            }
            return cleaned
        }

        /** 从 URL 猜图片扩展名（Skia 按魔术数字解码，猜错也只是文件名难看）。 */
        internal fun extensionOf(url: String): String {
            val path = runCatching { URI(url).path }.getOrNull() ?: url.substringBefore('?')
            val ext = path.substringAfterLast('.', "").lowercase()
            return if (ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")) ext else "jpg"
        }

        private val DEFAULT_PAGES_OF: suspend (SourceId, String) -> List<PageImage> = { id, chapterId ->
            Sources.of(id)?.pages(chapterId) ?: emptyList()
        }

        private val DEFAULT_FETCH_PAGE: suspend (PageImage, SourceId?) -> ByteArray = { page, type ->
            // CONSTRAINT: 下载层由 fetchPageWithRetry 统一控制页级重试预算，底层仅走图床桶单次发送，避免双重重试放大请求次数。
            Http.getImageBytes(
                url = page.url,
                headers = page.requestHeaders(),
                sourceType = type,
                retryTransient = false,
            )
        }

        /** mangaId → SourceId（"plugin:demo:123" → plugin:demo）。解析不了返回 null。 */
        internal fun sourceIdOf(mangaId: String): SourceId? = SourceId.fromMangaId(mangaId)

        /** 兼容旧调用名的别名。 */
        internal fun sourceTypeOf(mangaId: String): SourceId? = sourceIdOf(mangaId)

        /** 人类可读的体积（下载管理页总占用）。 */
        internal fun formatBytes(bytes: Long): String {
            val abs = bytes.absoluteValue
            return when {
                abs < 1024 -> "$bytes B"
                abs < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
                abs < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
                else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
            }
        }

        private fun DownloadChapter.toTask(mangaTitle: String = "") = DownloadTask(
            id = id,
            mangaId = mangaId,
            chapterId = chapterId,
            chapterName = name,
            mangaTitle = mangaTitle,
            pageCount = pageCount.toInt(),
            downloadedPages = downloadedPages.toInt(),
            status = runCatching { DownloadStatus.valueOf(status) }.getOrDefault(DownloadStatus.FAILED),
            error = error,
            totalBytes = totalBytes,
            updatedAt = updatedAt,
            createdAt = createdAt,
        )

        private fun SelectDownloadsWithTitle.toTask() = DownloadTask(
            id = id,
            mangaId = mangaId,
            chapterId = chapterId,
            chapterName = name,
            mangaTitle = mangaTitle,
            pageCount = pageCount.toInt(),
            downloadedPages = downloadedPages.toInt(),
            status = runCatching { DownloadStatus.valueOf(status) }.getOrDefault(DownloadStatus.FAILED),
            error = error,
            totalBytes = totalBytes,
            updatedAt = updatedAt,
            createdAt = createdAt,
        )
    }
}

/**
 * 判断本轮拉取到的页数相对已知章节页数是否不完整，
 * 防止将少页或残缺列表覆盖写为 COMPLETED 并误删已有断点页。
 */
internal fun isSuspiciouslyTruncatedPageList(fetchedCount: Int, knownPageCount: Int): Boolean {
    if (knownPageCount <= 0 || fetchedCount <= 0) return false
    return fetchedCount < knownPageCount
}
