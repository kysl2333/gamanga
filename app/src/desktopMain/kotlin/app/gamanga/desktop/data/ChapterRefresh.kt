package app.gamanga.desktop.data

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.model.UpdateFeedEntry
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceRegistry
import app.gamanga.desktop.source.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull

data class ChapterRefreshResult(
    val updated: Int,
    val failed: Int = 0,
    val total: Int = 0,
    val alreadyRunning: Boolean = false,
    val skipped: Int = 0,
    val skippedSourceNames: List<String> = emptyList(),
    val noRemoteTargets: Boolean = false,
) {
    private val skippedLabel: String
        get() = if (skippedSourceNames.isNotEmpty()) skippedSourceNames.joinToString("/") else "受保护的源"

    val message: String get() {
        val base = when {
            alreadyRunning -> "正在刷新书架"
            noRemoteTargets -> "当前书架暂无可刷新的在线或自建漫画"
            total == 0 -> "书架暂无漫画"
            skipped >= total -> "已跳过 $skipped 部$skippedLabel（防风控）"
            failed > 0 && updated > 0 -> "有 $updated 部漫画更新，$failed 部未完成刷新"
            failed > 0 -> "$failed 部漫画未完成刷新，请稍后重试"
            updated > 0 -> "有 $updated 部漫画更新了章节"
            else -> "已是最新"
        }
        return if (!alreadyRunning && skipped > 0 && skipped < total) {
            "$base（已跳过 $skipped 部$skippedLabel）"
        } else {
            base
        }
    }
}

/**
 * 书架章节刷新。
 *
 * ## *
 * 「设置页增加刷新书架详情页章节的选项：手动刷新 / 每次开启应用刷新 / 每七天刷新 / 每一天刷新；
 *   默认手动；如果有更新章节，就在书架页『全部漫画 N 部』旁边加个刷新小图标按钮，
 *   刷新到新章节时封面框右上角加一个绿色提示点，进入该漫画详情页后消失。」
 *
 * ## 怎么判断「有新章节」
 *
 * 不用「本次刷新发现多了几话」——那样第二次刷新就归零，绿点会在用户没看过之前自己消失。
 * 改成记 **看过的那一版话数**（`seen[id]`）：
 *
 * - 刷新时只把源站章节列表同步进库（[LibraryRepository.syncChapters]），
 *   顺便对比 `库里的章数 > seen[id]` → 这就是「新章节数」；
 * - 用户**点进详情页**才算看过 → `seen[id] = 当前章数`（[clear]），绿点消失。
 *
 * 于是绿点会一直挂着，直到用户真的去看，符合「进入该漫画详情页后消失」。
 *
 * ## 为什么要节流
 *
 * 每本书都要拉一次源站章节列表（部分受保护源需走内嵌浏览器，耗时较长）。
 * 所以：① 只对书架内的书；② 并发 3；③ 「每七天 / 每一天」按上次成功刷新的时间判断是否到期；
 * ④ 同一时刻只允许一轮（[running] 为真时直接返回）；⑤ 启动尝试间隔10分钟，失败也计；
 * ⑥ 声明串行早停能力的源目录异常后停止本轮同源队列。
 */
object ChapterRefresh {

    const val MODE_MANUAL = "manual"
    const val MODE_LAUNCH = "launch"
    const val MODE_DAILY = "daily"
    const val MODE_WEEKLY = "weekly"

    const val PREF_MODE = "library.refresh.mode"
    const val PREF_LAST_RUN = "library.refresh.lastRun"
    const val PREF_LAST_ATTEMPT = "library.refresh.lastAttempt"
    private const val AUTO_ATTEMPT_GAP_MS = 10 * 60_000L
    const val PREF_SEEN = "library.refresh.seen"
    const val PREF_FEED_REPORTED = "library.refresh.feedReported"

    @Volatile
    internal var nowMillisForTest: (() -> Long)? = null

    private fun currentTimeMillis(): Long = nowMillisForTest?.invoke() ?: System.currentTimeMillis()

    /** 各档的展示文案（设置页与文档共用一份，别在两处各写一遍）。 */
    val MODE_LABELS: List<Pair<String, String>> = listOf(
        MODE_MANUAL to "手动刷新",
        MODE_LAUNCH to "每次开启应用刷新",
        MODE_DAILY to "每一天刷新",
        MODE_WEEKLY to "每七天刷新",
    )

    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val CONCURRENCY = 3
    private val stateLock = Any()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** 每本书的新章节数（key = 本地漫画 id）。空 = 没有更新。 */
    private val _pending = MutableStateFlow<Map<String, Int>>(emptyMap())
    val pending: StateFlow<Map<String, Int>> = _pending.asStateFlow()

    fun mode(repository: LibraryRepository): String =
        repository.getPref(PREF_MODE)?.takeIf { it in MODE_LABELS.map { l -> l.first } } ?: MODE_MANUAL

    fun setMode(repository: LibraryRepository, mode: String) {
        repository.setPref(PREF_MODE, mode)
    }

    fun labelOf(mode: String): String =
        MODE_LABELS.firstOrNull { it.first == mode }?.second ?: "手动刷新"

    /** 上次成功刷新的时间戳（0 = 从没刷过）。 */
    fun lastRun(repository: LibraryRepository): Long =
        repository.getPref(PREF_LAST_RUN)?.toLongOrNull() ?: 0L

    /** 启动时该不该自动刷一次。 */
    fun dueOnLaunch(repository: LibraryRepository, now: Long = System.currentTimeMillis()): Boolean {
        val lastAttempt = repository.getPref(PREF_LAST_ATTEMPT)?.toLongOrNull()
        if (lastAttempt != null && now - lastAttempt < AUTO_ATTEMPT_GAP_MS) return false
        return when (mode(repository)) {
            MODE_LAUNCH -> true
            MODE_DAILY -> now - lastRun(repository) >= DAY_MS
            MODE_WEEKLY -> now - lastRun(repository) >= 7 * DAY_MS
            else -> false
        }
    }

    /** 启动时调用：把已存的「看过的话数」读进内存，并算一次绿点。 */
    fun initialize(repository: LibraryRepository) {
        readSeen(repository)
        recompute(repository)
    }

    /** 按当前注册源能力动态计算批量刷新默认跳过的源集合（含本地与未知只读源）。 */
    fun defaultSkippedSources(candidates: Collection<SourceId>): Set<SourceId> =
        candidates.filterTo(LinkedHashSet()) { id ->
            id.isLocal || SourceRegistry.capabilitiesOf(id).refresh.skipBatchChapterRefresh
        }

    /**
     * 刷新整个书架。
     *
     * @return 更新数及未完成数；失败不能显示为「已是最新」。
     */
    suspend fun run(
        repository: LibraryRepository,
        reason: String,
        skipSources: Set<SourceId>? = null,
        onlySources: Set<SourceId>? = null,
        adapterOf: (SourceId) -> SourceAdapter? = Sources::of,
    ): ChapterRefreshResult {
        if (!_running.compareAndSet(false, true)) return ChapterRefreshResult(_pending.value.size, alreadyRunning = true)
        val started = currentTimeMillis()
        try {
            val allShelf = repository.shelfItems.value
            if (allShelf.isEmpty()) return ChapterRefreshResult(0)
            val scoped = if (onlySources == null) allShelf else allShelf.filter { it.entry.source in onlySources }
            val items = scoped.filterNot { it.entry.source.isLocal }
            if (items.isEmpty()) return ChapterRefreshResult(0, noRemoteTargets = true)
            val effectiveSkip = skipSources ?: defaultSkippedSources(items.map { it.entry.source })
            val skippedItems = items.filter { it.entry.source in effectiveSkip }
            val targets = items.filter { it.entry.source !in effectiveSkip }
            val skipped = skippedItems.size
            val skippedNames = skippedItems
                .map { it.entry.source }
                .distinct()
                .filterNot { it.isLocal }
                .map { SourceRegistry.displayNameOf(it) }
            if (targets.isEmpty()) {
                return ChapterRefreshResult(
                    updated = _pending.value.size,
                    failed = 0,
                    total = items.size,
                    skipped = skipped,
                    skippedSourceNames = skippedNames,
                )
            }
            // 在网络前落库：失败或中途退出后重启也不立即重刷整库；不冒充成功时间。
            repository.setPref(PREF_LAST_ATTEMPT, started.toString())
            val semaphore = Semaphore(CONCURRENCY)
            val detectedFeedEntries = mutableListOf<UpdateFeedEntry>()
            val pendingFeedReported = mutableMapOf<String, Int>()
            val pendingSeen = mutableMapOf<String, Int>()
            val initialSeen = synchronized(stateLock) { readSeen(repository) }
            val initialReported = synchronized(stateLock) { readFeedReported(repository) }
            suspend fun refresh(item: app.gamanga.desktop.model.MangaEntry): Boolean {
                val adapter = adapterOf(item.source) ?: return false
                return try {
                    val remote = adapter.refreshChapters(item.sourceMangaId)
                    if (remote.isEmpty() || remote.any { it.navigationOnly }) return false
                    // CONSTRAINT: Perform DB chapter sync outside stateLock and coalesce seen/reported prefs in memory for a single batch flush.
                    val local = repository.chapterCountOf(item.id)
                    repository.syncChapters(item.id, remote)
                    synchronized(stateLock) {
                        val currentSeen = pendingSeen[item.id] ?: initialSeen[item.id]
                        val currentReported = pendingFeedReported[item.id] ?: initialReported[item.id]
                        val baseline = seenAfterRefresh(currentSeen, local, remote.size)
                        // CONSTRAINT: 更新流上报基线与未查看绿点基线分离，避免未打开详情时连续刷新重复累加更新流。
                        val feedBaseline = feedBaselineBeforeRefresh(currentReported, baseline)
                        pendingSeen[item.id] = baseline
                        if (remote.size > feedBaseline) {
                            detectedFeedEntries += UpdateFeedEntry(
                                mangaId = item.id,
                                title = item.title,
                                source = item.source,
                                sourceMangaId = item.sourceMangaId,
                                coverUrl = item.coverUrl,
                                author = item.author,
                                addedCount = remote.size - feedBaseline,
                                latestChapterName = remote.lastOrNull()?.name,
                                totalChapters = remote.size,
                                detectedAt = currentTimeMillis(),
                            )
                            pendingFeedReported[item.id] = maxOf(pendingFeedReported[item.id] ?: 0, remote.size)
                        } else if (currentReported == null) {
                            pendingFeedReported[item.id] = maxOf(pendingFeedReported[item.id] ?: 0, feedBaseline)
                        }
                    }
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w("Refresh", "chapters failed source=${item.source} category=${e.javaClass.simpleName}")
                    false
                }
            }
            val results = coroutineScope {
                // 声明串行早停能力的源按同源单队列执行：首个不完整/失败后停止同源剩余项，其他源照常。
                targets.groupBy { it.entry.source }.map { (source, group) ->
                    async(Dispatchers.IO) {
                        if (SourceRegistry.capabilitiesOf(source).refresh.serialFailFastChapterRefresh) {
                            var stopped = false
                            group.mapIndexed { index, item ->
                                if (stopped) false else semaphore.withPermit { refresh(item.entry) }.also { ok ->
                                    if (!ok) {
                                        stopped = true
                                        AppLog.w("Refresh", "source batch stopped source=$source category=directory-unavailable remaining=${group.size - index - 1}")
                                    }
                                }
                            }
                        } else coroutineScope {
                            group.map { item -> async { semaphore.withPermit { refresh(item.entry) } } }.awaitAll()
                        }
                    }
                }.awaitAll().flatten()
            }
            if (pendingSeen.isNotEmpty()) {
                synchronized(stateLock) {
                    val seen = readSeen(repository)
                    var changed = false
                    pendingSeen.forEach { (id, count) ->
                        val existing = seen[id]
                        val next = if (existing != null) maxOf(existing, count) else count
                        if (existing != next) {
                            seen[id] = next
                            changed = true
                        }
                    }
                    if (changed) writeSeen(repository, seen)
                }
            }
            // 失败时保留库内已知更新，不用本次成功子集覆盖绿点。
            recompute(repository)
            if (detectedFeedEntries.isNotEmpty()) {
                repository.recordUpdateFeedEntries(detectedFeedEntries)
            }
            if (pendingFeedReported.isNotEmpty()) {
                synchronized(stateLock) {
                    val reported = readFeedReported(repository)
                    var changed = false
                    pendingFeedReported.forEach { (id, count) ->
                        val next = maxOf(reported[id] ?: 0, count)
                        if (reported[id] != next) {
                            reported[id] = next
                            changed = true
                        }
                    }
                    if (changed) writeFeedReported(repository, reported)
                }
            }
            if (results.all { it }) repository.setPref(PREF_LAST_RUN, currentTimeMillis().toString())
            val found = _pending.value
            AppLog.i(
                "Refresh",
                "$reason 完成：${items.size} 本，有更新 ${found.size} 本，失败 ${results.count { !it }} 本，" +
                    "${currentTimeMillis() - started}ms",
            )
            return ChapterRefreshResult(
                updated = found.size,
                failed = results.count { !it },
                total = items.size,
                skipped = skipped,
                skippedSourceNames = skippedNames,
            )
        } finally {
            _running.value = false
        }
    }

    /**
     * 用户看过了（点进详情页）→ 绿点消失。
     *
     * ⚠️ **（用户）**：「详情页还没加载完全好像就识别以为有新漫画」。
     * 点开时本地章数可能还是 **0**（章节从来没落过库）或旧值：详情页是「先上本地那份、
     * 后台再拉源站并 `syncChapters` 落库」，落库之后章数就涨了。
     * 旧实现无条件把当前章数记成基线 → 记成 0（或旧值）→ 下一轮刷新把整本书都算成新章节，
     * 绿点又冒出来。
     *
     * 现在：**本地 0 章时不写基线**（宁可不记，也不记 0），详情页加载完成后再由
     * [markLoaded] 把基线推到真实章数。
     */
    fun clear(repository: LibraryRepository, mangaId: String) = synchronized(stateLock) {
        val seen = readSeen(repository)
        val next = seenAfterView(seen[mangaId], repository.chapterCountOf(mangaId))
        if (next != null && next != seen[mangaId]) {
            seen[mangaId] = next
            writeSeen(repository, seen)
        }
        _pending.value = _pending.value - mangaId
    }

    /**
     * 详情页的章节**已经加载并落库**。
     *
     * [clear] 发生在「点开的那一刻」，那时章数还是旧的；网络回来后 `syncChapters`
     * 会把新章节写进库，章数变大。如果基线停在旧值，下一轮刷新就会把用户刚刚看过的
     * 那几话报成「新章节」。所以在详情页刷新结束时再推一次基线。
     *
     * 只对**已经有基线**的书生效（= 在书架里且刷过）——没基线的书交给 [clear]，
     * 免得给书架外的书往 prefs 里塞垃圾。
     */
    fun markLoaded(repository: LibraryRepository, mangaId: String) = synchronized(stateLock) {
        val seen = readSeen(repository)
        if (!seen.containsKey(mangaId)) {
            _pending.value = _pending.value - mangaId
            return@synchronized
        }
        val next = seenAfterView(seen[mangaId], repository.chapterCountOf(mangaId))
        if (next != null && next != seen[mangaId]) {
            seen[mangaId] = next
            writeSeen(repository, seen)
        }
        _pending.value = _pending.value - mangaId
    }

    /** 重新算一遍绿点（刷新后 / 看过之后 / 启动时）。 */
    fun recompute(repository: LibraryRepository) = synchronized(stateLock) {
        val seen = readSeen(repository)
        if (seen.isEmpty()) {
            _pending.value = emptyMap()
            return@synchronized
        }
        // CONSTRAINT: 单次批量查询书架作品章节计数快照，避免按书逐条 chapterCountOf 产生 N+1 查库。
        val counts = repository.shelfChapterCountsSnapshot()
        _pending.value = counts.mapNotNull { (id, now) ->
            val baseline = seen[id] ?: return@mapNotNull null
            if (now > baseline) id to (now - baseline) else null
        }.toMap()
    }

    // ---- seen / feedReported 的存取（JSON 存在 appPrefs 里，不动 schema）----

    private fun readIntMapPref(repository: LibraryRepository, key: String): MutableMap<String, Int> {
        val raw = repository.getPref(key) ?: return mutableMapOf()
        return runCatching {
            val obj = Json.parseToJsonElement(raw) as JsonObject
            obj.mapNotNull { (k, v) ->
                (v as? JsonPrimitive)?.intOrNull?.let { k to it }
            }.toMap().toMutableMap()
        }.getOrDefault(mutableMapOf())
    }

    private fun writeIntMapPref(repository: LibraryRepository, key: String, map: Map<String, Int>) {
        val json = buildJsonObject {
            map.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        }.toString()
        repository.setPref(key, json)
    }

    private fun readSeen(repository: LibraryRepository): MutableMap<String, Int> =
        readIntMapPref(repository, PREF_SEEN)

    private fun writeSeen(repository: LibraryRepository, seen: Map<String, Int>) =
        writeIntMapPref(repository, PREF_SEEN, seen)

    private fun readFeedReported(repository: LibraryRepository): MutableMap<String, Int> =
        readIntMapPref(repository, PREF_FEED_REPORTED)

    private fun writeFeedReported(repository: LibraryRepository, reported: Map<String, Int>) =
        writeIntMapPref(repository, PREF_FEED_REPORTED, reported)

    /** 测试用：清掉内存态与测试时钟。 */
    internal fun resetForTest() {
        _pending.value = emptyMap()
        _running.value = false
        nowMillisForTest = null
    }
}

/**
 * 「看过之后」的基线（纯函数，`ChapterRefreshPolicyTest` 覆盖）。
 *
 * [loaded] 是**当前库里**的章数：
 * - `> 0` → 就记它（用户看到的就是这些章节）；
 * - `== 0` → **保留原基线**（章节还没加载出来，记 0 会让下一轮刷新把整本书算成新章节）。
 *
 * 返回 null 表示「本来就没有基线、这次也定不出来」→ 调用方不写 prefs。
 */
internal fun seenAfterView(current: Int?, loaded: Int): Int? =
    if (loaded > 0) loaded else current

/**
 * 刷新时给「第一次见到的书」定基线（纯函数）。
 *
 * 优先用本地章数；本地一话都没有（章节从没落过库）时用**远端章数**——
 * 旧实现记的是 `local`，也就是 0，于是下一轮刷新把全部章节都当成新增。
 */
internal fun seenAfterRefresh(current: Int?, local: Int, remoteSize: Int): Int =
    current ?: if (local > 0) local else remoteSize

/**
 * 计算本次刷新写入更新流前的已上报基线（纯函数）。
 *
 * 与绿点未查看基线 [seenBaseline] 分离：始终不低于已查看基线，避免已看过的章节再次写入更新流，
 * 同时在未打开详情时保持已上报水位，避免同一批章节在连续刷新中重复累加。
 */
internal fun feedBaselineBeforeRefresh(reported: Int?, seenBaseline: Int): Int =
    maxOf(reported ?: seenBaseline, seenBaseline)
