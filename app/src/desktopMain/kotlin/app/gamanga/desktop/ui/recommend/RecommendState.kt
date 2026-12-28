package app.gamanga.desktop.ui.recommend

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.MotionPrefs
import app.gamanga.desktop.source.BangumiClient
import app.gamanga.desktop.source.BangumiMirror
import app.gamanga.desktop.source.BangumiMirrors
import app.gamanga.desktop.source.MirrorProbe
import app.gamanga.desktop.source.isUsable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.prefs.Preferences

class RecommendState(
    private val scope: CoroutineScope,
    private val prefs: Preferences = MotionPrefs.defaultNode(),
    private val searchPage: suspend (String, String, String, Int, Boolean) -> BangumiClient.Page = DEFAULT_SEARCH_PAGE,
    private val randomizer: kotlin.random.Random = kotlin.random.Random.Default,
    private val fetchComments: suspend (Int, Int, Int, String) -> BangumiClient.CommentPage = { id, limit, offset, tk ->
        BangumiClient.comments(id, limit, offset, tk)
    },
    private val fetchAccount: suspend (String) -> BangumiClient.Account = BangumiClient::account,
    private val fetchCollections: suspend (String, String, Int, Map<Int, BangumiClient.Item>, MutableSet<Int>) -> Pair<List<BangumiClient.Collection>, Int> = BangumiClient::collections,
    private val browseSeries: (suspend (Int, Int, Boolean) -> BangumiClient.Page)? = null,
) {
    data class Record(val type: Int = 0, val rate: Int = 0)
    enum class CommentSort(val label: String) {
        LATEST("最新"),
        HOT("最热"),
    }
    class Detail(val item: BangumiClient.Item) {
        var content by mutableStateOf(item)
        val scroll = ScrollState(0)
        var related by mutableStateOf<List<BangumiClient.Item>>(emptyList())
        var similar by mutableStateOf<List<BangumiClient.Item>>(emptyList())
        var people by mutableStateOf<List<BangumiClient.Person>>(emptyList())
        var loading by mutableStateOf(true)
        var error by mutableStateOf<String?>(null)
        var job: Job? = null
        var comments by mutableStateOf<List<BangumiClient.Comment>>(emptyList())
        var commentsTotal by mutableIntStateOf(0)
        var commentsLoading by mutableStateOf(false)
        var commentsLoadingMore by mutableStateOf(false)
        var commentsError by mutableStateOf<String?>(null)
        var commentsRequiresAuth by mutableStateOf(false)
        var commentsOffset by mutableIntStateOf(0)
        var commentSort by mutableStateOf(CommentSort.LATEST)
        var commentsJob: Job? = null
        var commentsGeneration = 0
    }
    private val grids = mutableMapOf<String, LazyGridState>()
    val grid: LazyGridState get() = grids.getOrPut(tab) { LazyGridState() }
    /** 搜索框草稿词（实时输入，未提交前不影响续页与重试请求）。 */
    var keyword by mutableStateOf("")
    /** 已提交查询快照：仅在显式提交搜索或切换分类/排序/标签时更新。 */
    var submittedKeyword by mutableStateOf("")
        private set
    var submittedCategory by mutableStateOf("全部")
        private set
    var submittedSort by mutableStateOf("rank")
        private set
    var category by mutableStateOf("全部")
    var collectionType by mutableIntStateOf(0)
    var sort by mutableStateOf("rank")
    var tab by mutableStateOf("发现")
    var random by mutableStateOf(prefs.getBoolean("randomMode", false))
        private set
    fun setRandomMode(value: Boolean) {
        random = value; prefs.putBoolean("randomMode", value)
        if (value) { keyword = ""; category = "全部" }
        search(newRandomBatch = value)
    }
    val randomBrowse get() = random && submittedKeyword.isBlank() && submittedCategory == "全部"
    fun nextRandomBatch() {
        if (loading && searchJob?.isActive == true) return
        keyword = ""; category = "全部"
        message = null
        search(newRandomBatch = true)
    }
    fun selectCategory(value: String) {
        if (value == category && value == submittedCategory && keyword == submittedKeyword && !randomBrowse) return
        category = value
        if (value != "全部" && random) {
            random = false
            prefs.putBoolean("randomMode", false)
        }
        search()
    }
    fun refresh() { search(forceRefresh = true, commitDraft = false) }
    fun browseTag(tag: String) {
        val value = tag.trim()
        if (value.isEmpty()) return
        clearDetails()
        tab = "发现"
        keyword = ""
        category = value
        random = false
        prefs.putBoolean("randomMode", false)
        search()
    }
    fun searchKeyword(title: String) {
        val value = title.trim()
        if (value.isEmpty()) return
        clearDetails()
        tab = "发现"
        category = "全部"
        keyword = value
        random = false
        prefs.putBoolean("randomMode", false)
        search()
    }
    fun consumeSyncNotice(version: Int) { if (syncNoticeVersion == version) syncNotice = null }
    var items by mutableStateOf<List<BangumiClient.Item>>(emptyList())
    var loading by mutableStateOf(false)
    var loadingMore by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var message by mutableStateOf<String?>(null)
    var offset by mutableIntStateOf(0)
    var total by mutableIntStateOf(0)
    var username by mutableStateOf("")
    var avatar by mutableStateOf<String?>(null)
    var token by mutableStateOf("")
    var syncing by mutableStateOf(false)
    var silentSync by mutableStateOf(false)
        private set
    val showSyncProgress get() = syncing && !silentSync
    var syncProgress by mutableIntStateOf(0)
    var saving by mutableStateOf(false)
    var savingId by mutableStateOf<Int?>(null)
    var syncNotice by mutableStateOf<String?>(null)
    var syncNoticeVersion by mutableIntStateOf(0)
    fun notifySynced(text: String) { syncNotice = text; syncNoticeVersion++ }
    val stack = mutableStateListOf<Detail>()
    val records = mutableStateMapOf<Int, Record>() // Persistent remote account snapshot; no reading progress.
    private val excludedSubjects = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    private val accountPersistGate = Mutex()
    private val accountSnapshotGeneration = java.util.concurrent.atomic.AtomicInteger()
    var mirror by mutableStateOf(BangumiMirrors.Official)
        private set
    /** 换源窗口展示的线路清单：内置兜底 + 上次从镜像目录拉到的（打开窗口时再刷新一次）。 */
    var mirrors by mutableStateOf(BangumiMirrors.loadCatalog(prefs))
        private set
    /** 官方线路已确认不可达。只有不通时才在界面上露出换源入口。 */
    var officialUnreachable by mutableStateOf(false)
        private set
    /** 官方不通时探到的可用镜像。**不直接生效**，等用户二次确认（实测）。 */
    var suggestedMirror by mutableStateOf<BangumiMirror?>(null)
        private set
    var probing by mutableStateOf(false)
        private set
    var probes by mutableStateOf<Map<String, MirrorProbe>>(emptyMap())
        private set
    /** 切换线路：写偏好、作废旧线路的图与响应缓存，然后重拉一页确认真的通了。 */
    fun selectMirror(value: BangumiMirror) {
        autoFallbackJob?.cancel()
        BangumiMirrors.applyAndSave(value, prefs)
        mirror = value
        suggestedMirror = null
        autoFallbackTried = false
        seriesPoolAvailable = true
        randomTotal = 0
        randomEffectivePages = Int.MAX_VALUE
        RecommendImageCache.clear()
        message = null
        if (value.id != BangumiMirrors.OFFICIAL_ID) officialUnreachable = true
        search(commitDraft = false)
    }
    /** 用户否掉推荐镜像：不再自动重试，把换源入口留给用户自己点。 */
    fun dismissSuggestedMirror() {
        autoFallbackJob?.cancel()
        suggestedMirror = null
        message = null
        error = "官方线路不可达，可用右上角换源选择镜像线路"
    }
    fun confirmSuggestedMirror() {
        val target = suggestedMirror ?: return
        suggestedMirror = null
        selectMirror(target)
    }
    /** 并发探测整份候选清单。打开窗口时顺手从镜像目录刷一次线路清单。 */
    fun probeMirrors(refreshDirectory: Boolean = true) {
        if (probing) return
        probing = true
        scope.launch {
            try {
                if (refreshDirectory) mirrors = BangumiMirrors.discover(prefs, mirrors)
                probes = BangumiMirrors.probeAll(mirrors).associate { (m, result) -> m.id to result }
                if (mirror.id !in probes) probes = probes + (mirror.id to MirrorProbe.Down)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "镜像检测失败，请稍后重试" }
            finally { probing = false }
        }
    }
    val accountItems = mutableStateMapOf<Int, BangumiClient.Item>()
    val known = mutableStateMapOf<Int, BangumiClient.Item>() // At most 50 history entries.
    val history = mutableStateListOf<Int>()
    private var searchJob: Job? = null
    private var autoFallbackJob: Job? = null
    private var accountJob: Job? = null
    private val persistGate = Mutex()
    private val snapshotGeneration = java.util.concurrent.atomic.AtomicInteger()
    private val saveGate = Mutex()
    private var initialized = false
    private var searchGeneration = 0
    private val credentialGate = Mutex()
    private val accountGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var randomTotal = 0
    private var randomEffectivePages = Int.MAX_VALUE
    private val randomOffsets = linkedSetOf<Int>()
    private var currentBatchOffsets = emptyList<Int>()
    private var currentRandomItems = emptyList<BangumiClient.Item>()
    private var retryRandomBatch = false
    private val recentRandomIds = linkedSetOf<Int>()
    private var seriesPoolAvailable = true
    private var autoFallbackTried = false
    private val useSeriesPool: Boolean
        get() = seriesPoolAvailable && (browseSeries != null || searchPage === DEFAULT_SEARCH_PAGE)

    private fun restoreRecentRandomIds() {
        val raw = prefs.get(PREF_RECENT_RANDOM_IDS, "").trim()
        if (raw.isEmpty()) return
        recentRandomIds.clear()
        raw.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .takeLast(RANDOM_RECENT_LIMIT)
            .forEach { recentRandomIds.add(it) }
    }

    private fun persistRecentRandomIds() {
        prefs.put(PREF_RECENT_RANDOM_IDS, recentRandomIds.joinToString(","))
    }

    private suspend fun fetchRandomPage(offset: Int, refresh: Boolean): BangumiClient.Page {
        if (useSeriesPool) {
            val fetcher = browseSeries ?: BangumiClient::browseSeriesSubjects
            try {
                val page = fetcher(offset, RANDOM_BATCH_SIZE, refresh)
                if (page.total > 0 || page.items.isNotEmpty() || offset > 0) {
                    return page
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (browseSeries == null) {
                    seriesPoolAvailable = false
                }
            }
        }
        return searchPage("", "全部", sort, offset, refresh)
    }

    fun initialize() {
        if (initialized) return
        initialized = true
        restoreSnapshot(); restoreAccountSnapshot(); restoreRecentRandomIds()
        BangumiMirrors.restore(prefs); mirror = BangumiMirrors.current
        if (mirror.id != BangumiMirrors.OFFICIAL_ID && mirrors.none { it.id == mirror.id }) mirrors = mirrors + mirror
        search()
        val generation = accountGeneration.get()
        scope.launch {
            try {
                val value = withContext(Dispatchers.IO) { credentialGate.withLock { BangumiCredential.read(prefs) } }
                if (generation == accountGeneration.get() && !value.isNullOrBlank()) connect(value, persistCredential = false, silent = true)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (generation == accountGeneration.get()) message = "已保存的账号无法解锁，请重新连接"
            }
        }
    }
    private fun persist() {
        val data = buildJsonObject {
            putJsonArray("history") { history.take(50).forEach { add(it) } }
            putJsonArray("items") { history.mapNotNull { known[it] }.forEach { item ->
                add(buildJsonObject { put("id", item.id); put("name_cn", item.title); put("name", item.original); putJsonObject("images") { put("large", item.coverUrl.orEmpty()) } })
            } }
        }.toString()
        val generation = snapshotGeneration.incrementAndGet()
        scope.launch(Dispatchers.IO) {
            persistGate.withLock {
                if (generation != snapshotGeneration.get()) return@withLock
                try {
                    val chunks = data.chunked(6000)
                    val old = prefs.getInt("snapshot.count", 0)
                    chunks.forEachIndexed { i, s -> prefs.put("snapshot.$i", s) }
                    for (i in chunks.size until old) prefs.remove("snapshot.$i")
                    prefs.putInt("snapshot.count", chunks.size); prefs.remove("local"); prefs.flush()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { withContext(Dispatchers.Main) { message = "最近浏览保存失败" } }
            }
        }
    }
    fun restoreSnapshot() {
        runCatching {
            val n = prefs.getInt("snapshot.count", 0)
            if (n <= 0) return
            val o = Json.parseToJsonElement((0 until n).joinToString("") { prefs.get("snapshot.$it", "") }).jsonObject
            val loaded = (o["items"] as? JsonArray).orEmpty().mapNotNull { BangumiClient.parseItem(it.jsonObject) }.associateBy { it.id }
            history.clear(); history.addAll((o["history"] as? JsonArray).orEmpty().map { it.jsonPrimitive.int }.distinct().take(50))
            known.clear(); history.forEach { id -> loaded[id]?.let { known[id] = it } }
            persist() // Migrate old snapshots: deliberately discard all local collection/progress fields.
        }
    }
    internal fun restoreAccountSnapshot() {
        runCatching {
            val count = prefs.getInt("account.count", 0)
            if (count <= 0) return
            val root = Json.parseToJsonElement((0 until count).joinToString("") { prefs.get("account.$it", "") }).jsonObject
            username = root["username"]?.jsonPrimitive?.content.orEmpty()
            avatar = root["avatar"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
            (root["items"] as? JsonArray).orEmpty().forEach { value ->
                val o = value.jsonObject
                val item = BangumiClient.parseItem(o) ?: return@forEach
                accountItems[item.id] = item
                records[item.id] = Record(o["status"]?.jsonPrimitive?.intOrNull ?: 0, o["rate"]?.jsonPrimitive?.intOrNull ?: 0)
            }
            excludedSubjects.addAll((root["excluded"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.intOrNull })
        }.onFailure { message = "账号缓存无法读取，将重新同步" }
    }
    internal fun persistAccountSnapshot() {
        val data = buildJsonObject {
            put("username", username); put("avatar", avatar.orEmpty())
            putJsonArray("excluded") {
                synchronized(excludedSubjects) { excludedSubjects.toList() }.forEach { add(it) }
            }
            putJsonArray("items") { accountItems.values.forEach { item -> add(buildJsonObject {
                put("id", item.id); put("name_cn", item.title); put("name", item.original); put("platform", item.platform)
                putJsonObject("images") { put("large", item.coverUrl.orEmpty()) }
                putJsonObject("rating") { put("score", item.score ?: 0.0); put("rank", item.rank ?: 0) }
                put("status", records[item.id]?.type ?: 0); put("rate", records[item.id]?.rate ?: 0)
            }) } }
        }.toString()
        val generation = accountSnapshotGeneration.incrementAndGet()
        scope.launch(Dispatchers.IO) { accountPersistGate.withLock {
            if (generation != accountSnapshotGeneration.get()) return@withLock
            try {
                val chunks = data.chunked(6000); val old = prefs.getInt("account.count", 0)
                chunks.forEachIndexed { i, chunk -> prefs.put("account.$i", chunk) }
                for (i in chunks.size until old) prefs.remove("account.$i")
                prefs.putInt("account.count", chunks.size); prefs.flush()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { withContext(Dispatchers.Main) { message = "账号缓存保存失败" } }
        } }
    }
    fun removeHistory(id: Int) { history.remove(id); known.remove(id); persist() }
    fun clearHistory() { history.clear(); known.clear(); persist() }
    fun switchTab(value: String) { tab = value }
    fun search(
        more: Boolean = false,
        forceRefresh: Boolean = false,
        newRandomBatch: Boolean = false,
        commitDraft: Boolean = !more,
    ) {
        // CONSTRAINT: 续页与重试必须使用已提交查询快照，禁止读取搜索框未提交草稿词导致分页混入异源结果。
        if (!more && commitDraft) {
            submittedKeyword = keyword
            submittedCategory = category
            submittedSort = sort
        }
        if (more && randomBrowse) return
        if (more && (loading || offset >= total || error != null || items.size >= MAX_DISCOVERY_ITEMS)) return
        searchJob?.cancel()
        val requestKeyword = submittedKeyword
        val requestCategory = submittedCategory
        val requestSort = submittedSort
        val randomBatch = randomBrowse
        val generation = ++searchGeneration
        val requestGrid = grids.getOrPut("发现") { LazyGridState() }
        loading = true; loadingMore = more; error = null
        searchJob = scope.launch {
            try {
                if (randomBatch) {
                    retryRandomBatch = newRandomBatch || currentBatchOffsets.isEmpty()
                    loadRandomBatch(newRandomBatch || currentBatchOffsets.isEmpty(), forceRefresh, generation, requestGrid)
                    return@launch
                }
                if (!more) { offset = 0; requestGrid.requestScrollToItem(0); items = emptyList() }
                var page = searchPage(requestKeyword, requestCategory, requestSort, offset, forceRefresh)
                var emptyHops = 0
                // A filtered API page may contain only novels. Keep advancing until comics or the end.
                while (page.items.isEmpty() && offset + 30 < page.total && emptyHops < 3) {
                    offset += 30
                    emptyHops++
                    page = searchPage(requestKeyword, requestCategory, requestSort, offset, forceRefresh)
                }
                ensureActive()
                if (generation != searchGeneration) return@launch
                if (mirror.id == BangumiMirrors.OFFICIAL_ID) officialUnreachable = false
                val incoming = page.items
                // Only slim list metadata is retained; images remain in the shared budgeted LRU.
                val slim = incoming.map { it.copy(summary = "", info = emptyList(), votes = emptyMap(), collections = emptyMap(), tags = it.tags.take(8)) }
                val prevSize = items.size
                val merged = (if (more) items + slim else slim).distinctBy { it.id }
                items = merged
                total = page.total
                offset = if (more && merged.size <= prevSize) page.total else offset + 30
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // 官方线路在部分网络下整条不可达（本机实测全部超时）。首次失败时自动探一遍候选，
                // 但**不直接切过去**：换线路会让账号令牌经过第三方服务器，必须用户二次确认。
                if (generation != searchGeneration) return@launch
                AppLog.w("Recommend", "search failed (mirror=${mirror.id}): ${e.message ?: e::class.simpleName}")
                if (randomBatch && items.isNotEmpty()) error = "加载失败，当前随机漫画已保留，请重试"
                else if (!more && mirror.id == BangumiMirrors.OFFICIAL_ID && !autoFallbackTried) {
                    autoFallbackTried = true
                    autoFallback()
                } else error = "加载失败，请检查网络后重试"
            }
            finally { if (generation == searchGeneration) { loading = false; loadingMore = false } }
        }
    }

    private suspend fun loadRandomBatch(newBatch: Boolean, refresh: Boolean, generation: Int, grid: LazyGridState) {
        val incoming = linkedMapOf<Int, BangumiClient.Item>()
        val fallbackIncoming = linkedMapOf<Int, BangumiClient.Item>()
        val requested = mutableListOf<Int>()
        if (!newBatch) {
            for (start in currentBatchOffsets) {
                val page = fetchRandomPage(start, refresh)
                currentCoroutineContext().ensureActive()
                page.items.forEach { incoming[it.id] = it }
            }
            if (generation != searchGeneration) return
            items = currentRandomItems.mapNotNull { incoming[it.id] }
            currentRandomItems = items
            return
        }
        var first: BangumiClient.Page? = null
        val count = if (randomTotal > 0) randomTotal else {
            val initial = fetchRandomPage(0, refresh)
            first = initial
            currentCoroutineContext().ensureActive()
            initial.total
        }
        val rawPageCount = ((count + RANDOM_BATCH_SIZE - 1) / RANDOM_BATCH_SIZE).coerceAtLeast(1)
        val pageCount = minOf(rawPageCount, RANDOM_MAX_POOL_PAGES, randomEffectivePages).coerceAtLeast(1)
        val starts = pickStratifiedOffsets(pageCount, RANDOM_MAX_PAGES)
        fun bucketItems(itemsToBucket: List<BangumiClient.Item>) {
            for (it in itemsToBucket) {
                if (it.id in recentRandomIds) continue
                if (BangumiClient.isSequelOrSpinoff(it)) {
                    fallbackIncoming.putIfAbsent(it.id, it)
                } else {
                    incoming.putIfAbsent(it.id, it)
                }
            }
        }
        var sawEmptyPage = false
        for (start in starts) {
            val page = if (start == 0 && first != null) first else fetchRandomPage(start, refresh)
            currentCoroutineContext().ensureActive()
            requested += start
            if (page.items.isEmpty() && start > 0) {
                sawEmptyPage = true
                val upperPages = (start / RANDOM_BATCH_SIZE).coerceAtLeast(1)
                if (upperPages < randomEffectivePages) randomEffectivePages = upperPages
            }
            bucketItems(page.items)
            if (incoming.size >= RANDOM_BATCH_SIZE) break
        }
        if (incoming.isEmpty() && fallbackIncoming.isEmpty() && sawEmptyPage && pageCount > 1) {
            val fallbackStarts = (0 until minOf(pageCount, RANDOM_MAX_PAGES))
                .map { it * RANDOM_BATCH_SIZE }
                .filter { it !in requested }
            for (start in fallbackStarts) {
                val page = if (start == 0 && first != null) first else fetchRandomPage(start, refresh)
                currentCoroutineContext().ensureActive()
                requested += start
                bucketItems(page.items)
                if (incoming.size >= RANDOM_BATCH_SIZE) break
            }
        }
        if (generation != searchGeneration) return
        randomTotal = count
        randomOffsets.addAll(requested)
        if (randomOffsets.size >= pageCount) randomOffsets.clear()
        if (incoming.isEmpty() && fallbackIncoming.isEmpty()) {
            message = "这一轮暂时没有新的漫画，请稍后再试"
            return
        }
        val preferred = incoming.values.shuffled(randomizer)
        val supplement = fallbackIncoming.values.shuffled(randomizer)
        items = (preferred + supplement).take(RANDOM_BATCH_SIZE).map {
            it.copy(summary = "", info = emptyList(), votes = emptyMap(), collections = emptyMap(), tags = it.tags.take(8))
        }
        currentBatchOffsets = requested
        currentRandomItems = items
        recentRandomIds.addAll(items.map { it.id })
        while (recentRandomIds.size > RANDOM_RECENT_LIMIT) recentRandomIds.remove(recentRandomIds.first())
        persistRecentRandomIds()
        message = null
        grid.requestScrollToItem(0)
        total = count
        offset = count // 随机批次只由明确的底部动作推进，不参与无限续页。
    }

    /** 从全池不同区间分层抽样随机偏移，避免多次刷新集中在头部热门页。 */
    internal fun pickStratifiedOffsets(pageCount: Int, targetCount: Int): List<Int> {
        if (pageCount <= 1) return listOf(0)
        val buckets = minOf(targetCount, pageCount)
        val result = linkedSetOf<Int>()
        for (b in 0 until buckets) {
            val lo = (b * pageCount) / buckets
            val hi = (((b + 1) * pageCount) / buckets).coerceAtLeast(lo + 1)
            val bucketPages = (lo until hi).map { it * RANDOM_BATCH_SIZE }
            val fresh = bucketPages.filter { it !in randomOffsets }
            val pool = if (fresh.isNotEmpty()) fresh else bucketPages
            result += pool[randomizer.nextInt(pool.size)]
        }
        return result.toList().shuffled(randomizer)
    }

    private companion object {
        val DEFAULT_SEARCH_PAGE: suspend (String, String, String, Int, Boolean) -> BangumiClient.Page =
            { keyword, category, sort, offset, refresh ->
                BangumiClient.search(keyword, category, sort, offset, refresh)
            }
        const val PREF_RECENT_RANDOM_IDS = "recentRandomIds"
        const val RANDOM_BATCH_SIZE = 30
        const val RANDOM_MAX_PAGES = 4
        const val RANDOM_MAX_POOL_PAGES = 800
        const val RANDOM_RECENT_LIMIT = 400
        const val MAX_DISCOVERY_ITEMS = 600
        const val COMMENTS_PAGE_SIZE = 20
        const val HOT_COMMENTS_SAMPLE_TARGET = 60
        const val HOT_COMMENTS_EXTRA_PAGES = 2
        val YEAR_TAG_RX = Regex("""\d{4}(年)?""")
    }

    /**
     * 官方线路失败后的自愈：从镜像目录拉清单 → 并发探测 → 把最快可用线路**推荐**给用户。
     *
     * 只推荐不生效（实测）：界面弹二次确认，用户点「使用该线路」才真正
     * 换源；拒绝则保持官方，把换源入口留给用户自己点。
     */
    private fun autoFallback() {
        officialUnreachable = true
        message = "官方线路不可达，正在寻找可用镜像…"
        autoFallbackJob?.cancel()
        autoFallbackJob = scope.launch {
            try {
                mirrors = BangumiMirrors.discover(prefs, mirrors)
                val results = BangumiMirrors.probeAll(mirrors)
                probes = results.associate { (m, result) -> m.id to result }
                val best = results
                    .filter { it.first.id != BangumiMirrors.OFFICIAL_ID && it.second.isUsable }
                    .minByOrNull { (it.second as MirrorProbe.Ok).latencyMs }?.first
                message = null
                if (best == null) { error = "官方线路不可达，镜像目录里也没有可用线路"; return@launch }
                suggestedMirror = best
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "线路检测失败，请检查网络后重试"; message = null }
        }
    }
    internal fun similarTag(tags: List<String>): String? = tags.firstOrNull {
        val tag = it.trim()
        tag.isNotBlank() && tag !in setOf("漫画", "漫畫", "漫画系列", "漫畫系列", "日本", "中国", "欧美", "书籍", "書籍", "单行本", "コミック", "コミックス", "连载", "连载中", "已完结", "全部", "小说改", "轻小说", "日本漫画") && !tag.matches(YEAR_TAG_RX)
    }
    fun retry() {
        error = null
        if (randomBrowse) search(forceRefresh = true, newRandomBatch = retryRandomBatch, commitDraft = false)
        else search(more = items.isNotEmpty(), commitDraft = false)
    }
    fun closeDetail() {
        stack.removeLastOrNull()?.let {
            it.job?.cancel()
            it.commentsJob?.cancel()
        }
        if (token.isNotBlank()) {
            stack.lastOrNull()?.takeIf { it.commentsRequiresAuth && !it.commentsLoading }?.let {
                loadComments(it, reset = true)
            }
        }
    }
    fun clearDetails() {
        stack.forEach {
            it.job?.cancel()
            it.commentsJob?.cancel()
        }
        stack.clear()
    }
    fun open(item: BangumiClient.Item) {
        known[item.id] = item.copy(summary = "", info = emptyList(), votes = emptyMap(), collections = emptyMap())
        history.remove(item.id); history.add(0, item.id)
        while (history.size > 50) known.remove(history.removeAt(history.lastIndex))
        persist()
        if (stack.size >= 6) stack.removeAt(0).let { it.job?.cancel(); it.commentsJob?.cancel() }
        val entry = Detail(item); stack.add(entry); load(entry)
    }
    fun load(entry: Detail) {
        entry.job?.cancel()
        entry.job = scope.launch {
            entry.loading = true; entry.error = null; entry.people = emptyList()
            try {
                entry.content = BangumiClient.detail(entry.item.id); entry.loading = false
                loadComments(entry, reset = true)
                suspend fun optional(block: suspend () -> Unit) { try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { entry.error = "部分关联资料未加载，点击重试" } }
                optional { entry.related = BangumiClient.related(entry.item.id) }
                optional { entry.similar = similarTag(entry.content.tags)?.let { tag -> BangumiClient.search(category = tag).items.filter { it.id != entry.item.id } }.orEmpty() }
                for (characters in listOf(false, true)) optional { entry.people = entry.people + BangumiClient.people(entry.item.id, characters) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { entry.error = "详情加载失败，请重试" }
            finally { entry.loading = false }
        }
    }
    fun setCommentSort(entry: Detail, sort: CommentSort) {
        if (entry.commentSort == sort) return
        entry.commentSort = sort
        if (sort == CommentSort.HOT &&
            !entry.commentsLoading &&
            !entry.commentsLoadingMore &&
            !entry.commentsRequiresAuth &&
            entry.comments.size < HOT_COMMENTS_SAMPLE_TARGET &&
            entry.commentsTotal > entry.comments.size
        ) {
            prefetchCommentsForHot(entry)
        }
    }
    private fun prefetchCommentsForHot(entry: Detail) {
        val gen = entry.commentsGeneration
        val credential = token
        entry.commentsLoadingMore = true
        entry.commentsJob = scope.launch {
            try {
                var pagesFetched = 0
                while (
                    gen == entry.commentsGeneration &&
                    pagesFetched < HOT_COMMENTS_EXTRA_PAGES &&
                    entry.comments.size < HOT_COMMENTS_SAMPLE_TARGET &&
                    entry.comments.size < entry.commentsTotal
                ) {
                    val requestOffset = entry.commentsOffset
                    val page = fetchComments(entry.item.id, COMMENTS_PAGE_SIZE, requestOffset, credential)
                    ensureActive()
                    if (gen != entry.commentsGeneration) return@launch
                    val merged = (entry.comments + page.items).distinctBy { it.id }
                    entry.comments = merged
                    entry.commentsTotal = if (page.items.isEmpty() && requestOffset + COMMENTS_PAGE_SIZE >= page.total) {
                        merged.size
                    } else {
                        page.total
                    }
                    entry.commentsOffset = requestOffset + COMMENTS_PAGE_SIZE
                    pagesFetched++
                    if (page.items.isEmpty()) break
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 预取最热样本失败时保留已加载评论，不覆盖已有列表
            } finally {
                if (gen == entry.commentsGeneration) {
                    entry.commentsLoadingMore = false
                }
            }
        }
    }
    fun loadComments(entry: Detail, reset: Boolean = false) {
        if (!reset && (entry.commentsLoading || entry.commentsLoadingMore)) return
        if (!reset && entry.commentsTotal > 0 && entry.comments.size >= entry.commentsTotal) return
        if (reset) entry.commentsJob?.cancel()
        val gen = ++entry.commentsGeneration
        val requestOffset = if (reset) 0 else entry.commentsOffset
        if (reset) {
            entry.commentsLoading = true
            entry.commentsLoadingMore = false
        } else {
            entry.commentsLoadingMore = true
        }
        entry.commentsError = null
        entry.commentsRequiresAuth = false
        val credential = token
        entry.commentsJob = scope.launch {
            try {
                val page = fetchComments(entry.item.id, COMMENTS_PAGE_SIZE, requestOffset, credential)
                ensureActive()
                if (gen != entry.commentsGeneration) return@launch
                val merged = if (reset) {
                    page.items.distinctBy { it.id }
                } else {
                    (entry.comments + page.items).distinctBy { it.id }
                }
                entry.comments = merged
                entry.commentsTotal = if (!reset && page.items.isEmpty() && requestOffset + COMMENTS_PAGE_SIZE >= page.total) {
                    merged.size
                } else {
                    page.total
                }
                entry.commentsOffset = requestOffset + COMMENTS_PAGE_SIZE
            } catch (e: CancellationException) {
                throw e
            } catch (_: BangumiClient.AuthException) {
                if (gen == entry.commentsGeneration) {
                    entry.commentsRequiresAuth = true
                    entry.commentsError = "查看 Bangumi 条目评论需要登录账号"
                }
            } catch (e: BangumiClient.CommentsUnsupportedException) {
                if (gen == entry.commentsGeneration) {
                    entry.commentsError = e.message ?: "当前线路暂不支持获取评论"
                }
            } catch (_: Exception) {
                if (gen == entry.commentsGeneration) {
                    entry.commentsError = "评论加载失败，请重试"
                }
            } finally {
                if (gen == entry.commentsGeneration) {
                    entry.commentsLoading = false
                    entry.commentsLoadingMore = false
                }
            }
        }
    }
    fun record(item: BangumiClient.Item, record: Record) {
        if (token.isBlank()) { message = "请先连接 Bangumi 账号"; return }
        if (syncing || saving) return
        val credential = token
        saving = true; savingId = item.id; syncNotice = null
        scope.launch {
            saveGate.withLock {
                try {
                    BangumiClient.saveStatus(item.id, record.type.takeIf { it > 0 } ?: 3, record.rate, credential)
                    if (token == credential) { records[item.id] = record; accountItems[item.id] = item.copy(summary = "", info = emptyList(), votes = emptyMap(), collections = emptyMap()); persistAccountSnapshot(); notifySynced("已同步到 Bangumi") }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = "同步失败，账号状态未更改，请重试" }
                finally { saving = false; savingId = null }
            }
        }
    }
    fun disconnect() {
        accountGeneration.incrementAndGet()
        accountJob?.cancel(); token = ""; username = ""; avatar = null; records.clear(); accountItems.clear()
        syncing = false; silentSync = false; syncProgress = 0
        excludedSubjects.clear(); persistAccountSnapshot()
        scope.launch(Dispatchers.IO) {
            credentialGate.withLock {
                try { BangumiCredential.clear(prefs) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { withContext(Dispatchers.Main) { message = "凭据清除失败，请重试断开连接" } }
            }
        }
    }
    fun connect(value: String, persistCredential: Boolean = true, silent: Boolean = false) {
        if (syncing || saving) return
        silentSync = silent
        syncing = true; syncProgress = 0; syncNotice = null; message = null
        val generation = accountGeneration.incrementAndGet()
        accountJob = scope.launch {
            try {
                val credential = value.trim()
                val me = fetchAccount(credential)
                if (persistCredential) {
                    withContext(Dispatchers.IO) {
                        credentialGate.withLock {
                            // CONSTRAINT: 锁内二次校验世代号与协程存活态，防止 disconnect() 清除凭据后旧连接协程将令牌写回复活。
                            if (generation != accountGeneration.get()) return@withLock
                            coroutineContext.ensureActive()
                            BangumiCredential.save(credential, prefs)
                        }
                    }
                }
                ensureActive()
                if (generation != accountGeneration.get()) return@launch
                if (username != me.username) { records.clear(); accountItems.clear(); excludedSubjects.clear() }
                token = credential; username = me.username; avatar = me.avatar
                persistAccountSnapshot()
                stack.lastOrNull()?.takeIf { it.commentsRequiresAuth }?.let { loadComments(it, reset = true) }
                val incoming = mutableListOf<BangumiClient.Collection>()
                var start = 0
                do {
                    val excludedSnapshot = synchronized(excludedSubjects) { excludedSubjects.toMutableSet() }
                    val (list, count) = fetchCollections(me.username, credential, start, accountItems.toMap(), excludedSnapshot)
                    ensureActive()
                    if (generation != accountGeneration.get()) return@launch
                    excludedSubjects.addAll(excludedSnapshot)
                    list.forEach { accountItems[it.item.id] = it.item.copy(summary = "", info = emptyList(), votes = emptyMap(), collections = emptyMap()); records[it.item.id] = Record(it.type, it.rate) }
                    incoming.addAll(list); syncProgress = incoming.size; start += 50
                    persistAccountSnapshot()
                } while (start < count)
                records.clear(); accountItems.clear()
                incoming.forEach { accountItems[it.item.id] = it.item.copy(summary = "", info = emptyList(), votes = emptyMap(), collections = emptyMap()); records[it.item.id] = Record(it.type, it.rate) }
                persistAccountSnapshot()
                if (!silent) notifySynced("同步完成，共 ${incoming.size} 本漫画")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (!silent && generation == accountGeneration.get()) message = "账号同步失败，请检查令牌与网络后重试" }
            finally { if (generation == accountGeneration.get()) syncing = false }
        }
    }
}

/** 条目评论排序：最新按更新时间倒序；最热优先按贴贴/互动数，次按评论正文长度与更新时间。 */
internal fun sortRecommendComments(
    comments: List<BangumiClient.Comment>,
    sort: RecommendState.CommentSort,
): List<BangumiClient.Comment> = when (sort) {
    RecommendState.CommentSort.LATEST -> comments.sortedWith(
        compareByDescending<BangumiClient.Comment> { it.updatedAt }.thenByDescending { it.id },
    )
    RecommendState.CommentSort.HOT -> comments.sortedWith(
        compareByDescending<BangumiClient.Comment> { it.reactionsCount }
            .thenByDescending { it.comment.length }
            .thenByDescending { it.updatedAt }
            .thenByDescending { it.id },
    )
}
