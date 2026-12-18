package app.gamanga.desktop.ui.detail

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.CoverCache
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.DownloadStatus
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.MangaEntry
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.CopyRestrictedException
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.ReaderTarget
import app.gamanga.desktop.ui.migrate.SourceMigrateDialog
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 详情二级页的**宿主**。
 *
 * 将状态机与渲染收口于单一组件，由书架、阅览、历史等一级页面各自挂载 `DetailHost(state = ...)`，
 * 避免多处复制导致交互分叉。
 *
 * ## 打开时序
 *
 * ```
 * open(manga) ──① 同步：selected = manga、loading = true ──→ 面板开始上滑（骨架态）
 *             ──② 同步：本地库已有章节就直接填上（毫秒级，离线也有内容）
 *             ──③ 后台：detail + chapters，成功才覆盖，最后 loading = false
 * ```
 *
 * ①② 均为同步执行，确保点击封面后面板立即响应并展示骨架/本地章节，不等待慢源站网络返回。
 */

/** 详情页内换源完成后的全局导航回调（切回主书架并弹出新换源作品详情页）。 */
val LocalOnMangaMigrated = androidx.compose.runtime.staticCompositionLocalOf<((newLocalId: String) -> Unit)?> { null }

/** 面板宽度占可用宽度的比例。 */
private const val PanelWidthFraction = 0.62f

/** 面板顶部留的缝：看得见一级内容，面板才像「浮起来」而不是「整页被换掉」。 */
private val PanelTopGap = 24.dp

/**
 * 详情面板的动画时长与曲线。
 *
 * 时长沿用「进入 380 × 1.35 ≈ 513ms、退出 300 × 1.35 ≈ 405ms」的既有口径；
 * 曲线与淡入淡出改为和推荐页详情完全一致（见 [DetailEnterMs] 等共享常量），
 * 用户不再感觉源详情「比推荐页笨」。
 */

/**
 * 详情宿主状态。
 *
 * 生命周期跟页面一致（[rememberDetailHostState]），页面切走时状态自然销毁；
 * 面板里的多选下载、正倒序这些**纯局部**状态也放这里——它们必须随「换一本书」复位，
 * 复位点就在 [open]。
 */
@Stable
class DetailHostState internal constructor(
    private val repository: LibraryRepository,
    private val downloadManager: DownloadManager,
    private val scope: CoroutineScope,
) {
    /** 当前详情目标（null = 面板收起）。 */
    var selected by mutableStateOf<SourceManga?>(null)
        private set

    /** 未叠加用户元数据覆写的原始快照（用于清空/恢复默认时无损回退）。 */
    private var rawSelected: SourceManga? = null

    /** 当前目标所属源（与 [selected] 同时设置，不会出现「有书没源」的中间态）。 */
    var sourceType by mutableStateOf<SourceType?>(null)
        private set

    var chapters by mutableStateOf<List<SourceChapter>>(emptyList())
        private set

    var cachedPageCounts by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    /** 章节/详情还在拉取中。面板已经弹出、内容还没到 → 章节区显示骨架。 */
    var loading by mutableStateOf(false)
        private set

    /** 封面强制重载信号：点击详情页「刷新」时递增，联动封面清除失败缓存并重试。 */
    var coverReloadKey by mutableIntStateOf(0)
        private set

    var chapterNotice by mutableStateOf<String?>(null)
        private set

    var chapterDesc by mutableStateOf(false)
        private set

    var downloadMode by mutableStateOf(false)
        private set

    var downloadSelected by mutableStateOf<Set<String>>(emptySet())
        private set

    /** 面板内的内联提示（入队 / 已加入书架 / 换源完成），4 秒自动清。 */
    var hint by mutableStateOf<String?>(null)
        private set

    /** 换源弹窗的目标（null = 关着）。 */
    var migrateTarget by mutableStateOf<MangaEntry?>(null)
        private set

    /** 拷贝漫画下载风险二次确认回调（非 null 时弹风险警告弹窗）。 */
    var copymangaDownloadPrompt by mutableStateOf<(() -> Unit)?>(null)
        internal set

    /** 面板是否展开（调用方用它判断要不要吃掉「点一级菜单收回」这类手势）。 */
    val isOpen: Boolean get() = selected != null

    /** 当前目标的本地 id（`<源>#<源站 id>`）；面板关着时为 null。 */
    val localId: String?
        get() = selected?.let { "${sourceType?.name?.lowercase()}:${it.sourceId}" }

    private var openJob: Job? = null
    private var hintJob: Job? = null

    /**
     * 打开一本漫画的详情。
     *
     * **同步完成**「上屏 + 本地章节填充」，网络部分丢到后台——这是「点击即弹」的关键。
     */
    fun open(manga: SourceManga, type: SourceType) {
        val adapter = Sources.of(type)
        if (adapter == null) {
            AppLog.w("Detail", "no adapter for ${type.name}, ignore open", null)
            return
        }
        openJob?.cancel()
        // 换书 = 复位所有局部状态（上一本的多选态不能带到这一本）
        downloadMode = false
        downloadSelected = emptySet()
        chapterDesc = false
        hint = null
        chapterNotice = null
        hintJob?.cancel()
        sourceType = type

        val id = "${type.name.lowercase()}:${manga.sourceId}"
        val cachedMeta = DetailMetaCache.get(id)
        // 封面用库里那份兜底：从书架进来时 manga.coverUrl 常是 null，
        // 只有 detail 成功才拿得到 og:image，而离线 detail 必然失败 → 封面永远空白。
        val dbCover = repository.libraryItems.value
            .firstOrNull { it.entry.id == id }?.entry?.coverUrl
        val merged = mergeCachedDetail(manga, cachedMeta)
        val initialRaw = if (merged.coverUrl == null && dbCover != null) merged.copy(coverUrl = dbCover) else merged
        val overridden = repository.applyMetaOverride(id, initialRaw)
        val initialCover = overridden.coverUrl ?: dbCover
        coverReloadKey = 0
        if (type == SourceType.LOCAL) {
            ImageCache.clearFailedLocal()
        } else {
            ImageCache.clearFailedUrl(initialCover)
        }
        rawSelected = initialRaw
        selected = if (initialCover != null && initialCover != overridden.coverUrl) {
            overridden.copy(coverUrl = initialCover)
        } else {
            overridden
        }

        // ---- ① 本地优先：同步读库，先让界面有东西 ----
        val local = localChaptersOf(id)
        chapters = local
        cachedPageCounts = repository.cachedPageCounts(id)
        // 本地一话都没有 → 面板会停在骨架态；有的话骨架一闪而过（比白屏好）
        loading = true

        // 封面缓存不能等 detail（拷贝漫画离线时 detail 要 16 秒且必然失败）
        scope.launch { withContext(Dispatchers.IO) { CoverCache.resolve(initialCover, type) } }

        // Komiic 今日首次（或重启后/跨间隔）进入详情页时，不打开浏览器直接后台静默同步一次当日票据配额
        if (type == SourceType.KOMIIC && !app.gamanga.desktop.core.AppModeStore.isPureLocalMode()) {
            scope.launch(Dispatchers.IO) {
                val loggedIn = !repository.getPref(
                    LibraryRepository.cookiePrefKey(app.gamanga.desktop.data.SourceConfig.domain(SourceType.KOMIIC))
                ).isNullOrBlank()
                if (!app.gamanga.desktop.source.KomiicQuotaTracker.tryBeginAutoSync(loggedIn)) {
                    return@launch
                }
                var synced = false
                try {
                    val komiic = (adapter as? app.gamanga.desktop.source.KomiicSource)
                        ?: app.gamanga.desktop.source.KomiicSource(
                            siteBases = app.gamanga.desktop.data.SourceConfig.bases(SourceType.KOMIIC),
                            cookies = {
                                repository.getPref(
                                    LibraryRepository.cookiePrefKey(
                                        app.gamanga.desktop.data.SourceConfig.domain(SourceType.KOMIIC)
                                    )
                                )
                            },
                        )
                    synced = komiic.fetchDailyQuota() != null
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLog.w("Detail", "Komiic 自动同步配额失败（将沿用本地计数）: ${t.message}")
                } finally {
                    app.gamanga.desktop.source.KomiicQuotaTracker.finishAutoSync(synced)
                }
            }
        }

        val hasCompleteLocal = local.isNotEmpty() && local.none { it.navigationOnly }
        val hasFreshMeta = cachedMeta != null

        // ---- ② 后台刷新：网络成功才覆盖 ----
        openJob = scope.launch {
            try {
                if (type == SourceType.LOCAL && hasCompleteLocal) {
                    val changed = withContext(Dispatchers.IO) {
                        app.gamanga.desktop.source.LocalMangaSource.hasLocalDetailsChanged(
                            manga.sourceId,
                            local,
                            hasCover = !initialCover.isNullOrBlank(),
                        )
                    }
                    if (!changed) {
                        if (!hasFreshMeta) {
                            val fastMeta = withContext(Dispatchers.IO) {
                                app.gamanga.desktop.source.LocalMangaSource.readFastRootComicInfo(manga.sourceId)
                            }
                            if (fastMeta != null && selected?.sourceId == manga.sourceId && sourceType == type) {
                                val baseRaw = rawSelected ?: merged
                                val rawEnriched = baseRaw.copy(
                                    title = fastMeta.series ?: fastMeta.title ?: baseRaw.title,
                                    author = fastMeta.writer ?: baseRaw.author,
                                    year = fastMeta.year ?: baseRaw.year,
                                    description = fastMeta.summary ?: baseRaw.description,
                                    tags = fastMeta.tags.ifEmpty { baseRaw.tags },
                                )
                                DetailMetaCache.put(id, rawEnriched)
                                rawSelected = rawEnriched
                                selected = repository.applyMetaOverride(id, rawEnriched)
                            }
                        }
                        return@launch
                    }
                }
                val lastRefreshedAt = if (type == SourceType.COPYMANGA) {
                    withContext(Dispatchers.IO) {
                        repository.getPref(PREF_COPY_DETAIL_LAST_REFRESH_PREFIX + id)?.toLongOrNull()
                    }
                } else {
                    null
                }
                if (!shouldAutoRefreshDetail(type, hasCompleteLocal, lastRefreshedAt, System.currentTimeMillis(), hasFreshMeta = hasFreshMeta)) {
                    return@launch
                }
                // 拷贝漫画首次打开会按需创建离屏 JCEF/JOGL 宿主（invokeAndWait 占 EDT），
                // 等详情面板入场动画走完再发网络请求，避免点卡瞬间卡顿。
                if (type == SourceType.COPYMANGA) {
                    delay(DetailEnterMs.toLong())
                }
                refresh(manga, type, adapter, id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                chapterNotice = if (e is CopyRestrictedException) {
                    e.message ?: "刷新未完成，请重试或在浏览器查看"
                } else {
                    "刷新未完成，请重试或在浏览器查看"
                }
                AppLog.w("Detail", "refresh failed sid=${manga.sourceId}", e)
            } finally {
                // 只有「还是这本书」时才收骨架——否则会把用户刚打开的另一本一起收掉
                if (currentCoroutineContext().isActive && selected?.sourceId == manga.sourceId && sourceType == type) loading = false
            }
        }
    }

    /** 显式刷新绕过缓存，保留已有目录直到完整结果返回。 */
    fun reload() {
        if (loading) return
        val manga = selected ?: return
        val type = sourceType ?: return
        val adapter = Sources.of(type) ?: return
        val id = localId ?: return
        if (type == SourceType.LOCAL) {
            ImageCache.clearFailedLocal()
        } else {
            ImageCache.clearFailedUrl(manga.coverUrl)
        }
        loading = true
        chapterNotice = null
        openJob = scope.launch {
            try {
                withContext(Dispatchers.IO) { CoverCache.invalidate(manga.coverUrl) }
                coverReloadKey++
                refresh(manga, type, adapter, id, forceRefresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chapterNotice = if (e is CopyRestrictedException) {
                    e.message ?: "刷新未完成，请重试或在浏览器查看"
                } else {
                    "刷新未完成，请重试或在浏览器查看"
                }
                AppLog.w("Detail", "manual refresh failed sid=${manga.sourceId}", e)
            } finally {
                if (currentCoroutineContext().isActive && selected?.sourceId == manga.sourceId && sourceType == type) loading = false
            }
        }
    }

    /** 收起面板（点返回 / 点遮罩 / 点一级菜单 / 迁移完成）。 */
    fun close() {
        openJob?.cancel()
        openJob = null
        rawSelected = null
        selected = null
        sourceType = null
        loading = false
        downloadMode = false
        downloadSelected = emptySet()
        chapters = emptyList()
        cachedPageCounts = emptyMap()
        migrateTarget = null
        copymangaDownloadPrompt = null
    }

    /** 点 dock 上同一个一级菜单项时由页面转发进来（等价于「点一级菜单收回二级页」）。 */
    fun closeIfOpen() {
        if (isOpen) close()
    }

    /** 元数据覆写变更后同步刷新当前已打开的详情面板与缓存。 */
    fun reapplyMetaOverride(mangaId: String) {
        val base = rawSelected
        if (localId != mangaId || base == null) {
            DetailMetaCache.invalidate(mangaId)
            return
        }
        DetailMetaCache.put(mangaId, base)
        selected = repository.applyMetaOverride(mangaId, base)
    }

    // ---- 以下都是面板内部的局部操作，页面不再关心 ----

    fun toggleOrder() {
        chapterDesc = !chapterDesc
    }

    private fun guardCopymangaDownload(proceed: () -> Unit) {
        if (sourceType == SourceType.COPYMANGA && !repository.isCopymangaDownloadAllowed()) {
            copymangaDownloadPrompt = {
                repository.setCopymangaDownloadAllowed(true)
                copymangaDownloadPrompt = null
                proceed()
            }
            return
        }
        proceed()
    }

    internal fun seedStateForTest(
        manga: SourceManga,
        type: SourceType,
        chapterList: List<SourceChapter>,
    ) {
        openJob?.cancel()
        openJob = null
        rawSelected = manga
        selected = manga
        sourceType = type
        chapters = chapterList
        loading = false
        downloadMode = false
        downloadSelected = emptySet()
        hint = null
    }

    fun enterDownloadMode() {
        if (sourceType == SourceType.LOCAL) {
            showHint("本地漫画无需下载")
            return
        }
        guardCopymangaDownload {
            if (localId == null || selected == null || sourceType == null) return@guardCopymangaDownload
            // CONSTRAINT: 进入多选下载时不预先入架，避免用户勾选后取消污染书架；延迟到实际点击下载时按需落库。
            downloadMode = true
            downloadSelected = emptySet()
            showHint("已进入多选下载：点章节格勾选，『取消』退出")
        }
    }

    /**
     * 从章节右键菜单进入**多选模式**。
     *
     * 复用下载勾选界面，工具条额外提供「标记已读 / 标记未读」批量动作；
     * [seedChapterId] 为右键点中的章节，进入即默认勾选。
     */
    fun enterMultiSelect(seedChapterId: String? = null) {
        if (localId == null) return
        val type = sourceType ?: return
        // CONSTRAINT: 进入多选模式仅记录选中状态，不预先入架；未入架作品进入多选后取消不会污染书架。
        downloadMode = true
        downloadSelected = seedChapterId?.let { setOf(it) } ?: emptySet()
        showHint(
            if (type == SourceType.LOCAL) {
                "已进入多选：勾选章节后可标记已读/未读，『取消』退出"
            } else {
                "已进入多选：勾选章节后可下载或标记已读/未读，『取消』退出"
            }
        )
    }

    fun exitDownloadMode() {
        downloadMode = false
        downloadSelected = emptySet()
    }

    fun toggleSelected(chapterId: String) {
        downloadSelected = if (chapterId in downloadSelected) {
            downloadSelected - chapterId
        } else {
            downloadSelected + chapterId
        }
    }

    /** 全选**未缓存**的章节（已缓存再下一次是纯浪费，enqueue 也会跳过）。 */
    fun selectAllUncached() {
        val id = localId ?: return
        val tasks = downloadManager.tasks.value
        downloadSelected = chapters
            .filter { tasks["$id#${it.id}"]?.status != DownloadStatus.COMPLETED }
            .map { it.id }
            .toSet()
    }

    /** 全选**全部**章节。 */
    fun selectAll() {
        downloadSelected = chapters.map { it.id }.toSet()
    }

    /** 取消全选：清空勾选。 */
    fun clearSelection() {
        downloadSelected = emptySet()
    }

    /**
     * 批量标记已读 / 未读。
     *
     * 逐章调 [LibraryRepository.setChapterRead]：自动补全缺失章节行并推进 `progressVersion`，
     * 详情页章节状态随之重读，不需要额外刷新。
     */
    fun markSelectedRead(read: Boolean) {
        val id = localId ?: return
        val manga = selected ?: return
        val type = sourceType ?: return
        if (downloadSelected.isEmpty()) return
        val chosen = chapters.filter { it.id in downloadSelected }
        downloadSelected = emptySet()
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                // CONSTRAINT: 实际执行标记持久化时按需确保幽灵 manga 行存在（保持 inLibrary = 0 不污染书架）。
                repository.ensureGhostMangaRow(type, manga)
                var count = 0
                chosen.forEach { ch ->
                    if (repository.setChapterRead("$id#${ch.id}", read, ch.name, ch.index)) count++
                }
                count
            }
            showHint(
                if (read) "已标记已读：$ok 话" else "已标记未读：$ok 话"
            )
        }
    }

    fun startDownload() {
        if (sourceType == SourceType.LOCAL) {
            downloadMode = false
            downloadSelected = emptySet()
            showHint("本地漫画无需下载")
            return
        }
        guardCopymangaDownload {
            val id = localId ?: return@guardCopymangaDownload
            val manga = selected ?: return@guardCopymangaDownload
            val type = sourceType ?: return@guardCopymangaDownload
            if (downloadSelected.isEmpty()) return@guardCopymangaDownload
            val chosen = chapters.filter { it.id in downloadSelected }
            val allChapters = chapters
            downloadMode = false
            downloadSelected = emptySet()
            scope.launch {
                // 下载表带 manga 外键：实际执行下载时才按需入架落库，再入队下载
                if (repository.libraryItems.value.none { it.entry.id == id }) {
                    try {
                        withContext(Dispatchers.IO) {
                            repository.importFromSource(type, manga, allChapters)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
                downloadManager.enqueue(id, chosen, manga.title)
                showHint("已加入下载队列（${chosen.size} 话）——底部「下载」页查看进度")
            }
        }
    }

    fun enqueueChapter(chapter: SourceChapter) {
        if (sourceType == SourceType.LOCAL) {
            showHint("本地漫画无需下载")
            return
        }
        guardCopymangaDownload {
            val id = localId ?: return@guardCopymangaDownload
            val manga = selected ?: return@guardCopymangaDownload
            val type = sourceType ?: return@guardCopymangaDownload
            val allChapters = chapters
            scope.launch {
                if (repository.libraryItems.value.none { it.entry.id == id }) {
                    try {
                        withContext(Dispatchers.IO) {
                            repository.importFromSource(type, manga, allChapters)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
                downloadManager.enqueue(id, listOf(chapter), manga.title)
            }
        }
    }

    fun retryDownload(chapterLocalId: String) {
        downloadManager.retry(chapterLocalId)
    }

    fun addToShelf() {
        val manga = selected ?: return
        val type = sourceType ?: return
        val currentChapters = chapters
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    repository.importFromSource(type, manga, currentChapters)
                }
                showHint("已加入书架：${manga.title}")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                showHint("加入书架失败：${t.message ?: "未知原因"}")
            }
        }
    }

    /**
     * 移出书架采用软移出（仅将 `inLibrary` 置 0，与书架页多选删除共用 `hideFromLibrary` 语义），
     * 保留 `manga` / `chapter` / `readingProgress` 记录，重新加入书架后可完整恢复阅读进度。
     */
    fun removeFromShelf() {
        val id = localId ?: return
        val title = selected?.title.orEmpty()
        repository.hideFromLibrary(listOf(id))
        showHint("已移出书架：$title（阅读记录已保留）")
    }

    /** 打开换源弹窗。 */
    fun requestMigrate() {
        val id = localId ?: return
        val manga = selected ?: return
        val type = sourceType ?: return
        migrateTarget = MangaEntry(
            id = id,
            title = manga.title,
            source = type,
            sourceMangaId = manga.sourceId,
            coverUrl = manga.coverUrl,
            author = manga.author,
        )
    }

    fun dismissMigrate() {
        migrateTarget = null
    }

    /**
     * 迁移完成：本地 id 变了，当前面板还挂在旧源上——直接收回，
     * 否则用户会对着一份已经被删掉的旧条目操作。
     */
    fun onMigrated(newLocalId: String) {
        migrateTarget = null
        close()
        showHint("已迁移到 ${newLocalId.substringBefore(':')}")
    }

    private fun showHint(text: String) {
        hintJob?.cancel()
        hint = text
        hintJob = scope.launch {
            delay(4_000)
            hint = null
        }
    }

    private fun localChaptersOf(localId: String): List<SourceChapter> =
        repository.sourceChaptersOf(localId)

    /** 后台刷新：详情 + 章节，成功才覆盖本地那份。 */
    private suspend fun refresh(
        manga: SourceManga,
        type: SourceType,
        adapter: SourceAdapter,
        localId: String,
        forceRefresh: Boolean = false,
    ) {
        val snapshot = withContext(Dispatchers.IO) { adapter.loadDetails(manga.sourceId, forceRefresh) }
        currentCoroutineContext().ensureActive()
        val detail = snapshot.manga
        detail?.let { d ->
            // 封面选「能落盘的那张」：列表项 URL 可能已 404，详情页 og:image 往往才是活的。
            // 不能盲选某一方，按「谁先能缓存成功」定。
            val candidates = listOfNotNull(manga.coverUrl, d.coverUrl).distinct()
            var chosen: String? = candidates.firstOrNull { CoverCache.localUri(it) != null }
            if (chosen == null) {
                for (u in candidates) {
                    withContext(Dispatchers.IO) { CoverCache.resolve(u, type) }
                    if (CoverCache.localUri(u) != null) {
                        chosen = u
                        break
                    }
                }
            }
            val rawDetail = d.copy(coverUrl = chosen ?: manga.coverUrl ?: d.coverUrl)
            DetailMetaCache.put(localId, rawDetail)
            if (selected?.sourceId == manga.sourceId && sourceType == type) {
                rawSelected = rawDetail
                selected = repository.applyMetaOverride(localId, rawDetail)
            }
            chosen?.let { c ->
                withContext(Dispatchers.IO) { repository.backfillCover(type, manga.sourceId, c) }
            }
        }
        currentCoroutineContext().ensureActive()
        val remote = snapshot.chapters
        val current = selected?.sourceId == manga.sourceId && sourceType == type
        if (snapshot.chaptersComplete) {
            if (current) chapters = remote
            withContext(Dispatchers.IO) {
                repository.syncChapters(localId, remote)
                currentCoroutineContext().ensureActive()
                ChapterRefresh.markLoaded(repository, localId)
            }
            if (type == SourceType.COPYMANGA) {
                repository.setPrefAsync(
                    PREF_COPY_DETAIL_LAST_REFRESH_PREFIX + localId,
                    System.currentTimeMillis().toString(),
                )
            }
        } else {
            if (current) {
                chapterNotice = if (chapters.isNotEmpty()) "刷新未完成，保留已有章节" else "章节列表未取全"
                if (chapters.isEmpty()) chapters = remote
            }
            // 网络拿不到（离线 / 源站改版 / 返回空）——保留本地那份，不要清空
            AppLog.w(
                "Detail",
                "chapters empty, keep local (${chapters.size}) sid=${manga.sourceId}",
                null,
            )
        }
    }
}

internal const val COPYMANGA_DETAIL_AUTO_REFRESH_COOLDOWN_MS = 6L * 60 * 60_000L
internal const val DETAIL_META_CACHE_TTL_MS = 6L * 60 * 60_000L
internal const val PREF_COPY_DETAIL_LAST_REFRESH_PREFIX = "copy.detail.lastRefresh."

internal fun shouldAutoRefreshDetail(
    type: SourceType,
    hasLocalCompleteChapters: Boolean,
    lastRefreshedAt: Long?,
    now: Long,
    cooldownMs: Long = COPYMANGA_DETAIL_AUTO_REFRESH_COOLDOWN_MS,
    hasFreshMeta: Boolean = true,
): Boolean {
    if (type != SourceType.COPYMANGA) return true
    if (!hasLocalCompleteChapters) return true
    if (!hasFreshMeta) return true
    if (lastRefreshedAt == null) return true
    return now - lastRefreshedAt >= cooldownMs
}

/**
 * 详情元信息会话级内存缓存（简介、连载/完结状态、作者、标签等）。
 *
 * 仅驻留内存：按 [DETAIL_META_CACHE_TTL_MS] 过期，退出程序自然失效；
 * 避免从书架或历史重复点开详情时简介与状态先空白再闪出。
 */
internal object DetailMetaCache {
    private const val MAX_ENTRIES = 200
    private data class Entry(val manga: SourceManga, val cachedAt: Long)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    @Synchronized
    fun get(
        localId: String,
        now: Long = System.currentTimeMillis(),
        ttlMs: Long = DETAIL_META_CACHE_TTL_MS,
    ): SourceManga? {
        val entry = entries[localId] ?: return null
        if (now - entry.cachedAt >= ttlMs) {
            entries.remove(localId)
            return null
        }
        return entry.manga
    }

    @Synchronized
    fun put(localId: String, manga: SourceManga, now: Long = System.currentTimeMillis()) {
        entries[localId] = Entry(manga, now)
    }

    @Synchronized
    fun invalidate(localId: String) {
        entries.remove(localId)
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}

internal fun mergeCachedDetail(incoming: SourceManga, cached: SourceManga?): SourceManga {
    if (cached == null) return incoming
    return incoming.copy(
        coverUrl = incoming.coverUrl ?: cached.coverUrl,
        author = incoming.author?.takeIf { it.isNotBlank() } ?: cached.author,
        status = incoming.status?.takeIf { it.isNotBlank() } ?: cached.status,
        year = incoming.year ?: cached.year,
        description = incoming.description?.takeIf { it.isNotBlank() } ?: cached.description,
        tags = incoming.tags.ifEmpty { cached.tags },
    )
}

/** 在页面里创建一份详情宿主状态（随组合生命周期）。 */
@Composable
fun rememberDetailHostState(
    repository: LibraryRepository,
    downloadManager: DownloadManager,
): DetailHostState {
    val scope = rememberCoroutineScope()
    return remember(scope, repository, downloadManager) {
        DetailHostState(repository, downloadManager, scope)
    }
}

/**
 * 详情二级页宿主：遮罩 + 底部上滑面板 + 换源弹窗。
 *
 * 调用方只要把它放在**铺满一级内容的容器**里（`Box { 一级内容; DetailHost(...) }`），
 * 面板就会盖在一级内容之上、左右两侧露出一级内容。
 */
@Composable
fun DetailHost(
    state: DetailHostState,
    repository: LibraryRepository,
    downloadManager: DownloadManager,
    modifier: Modifier = Modifier,
    onRead: (ReaderTarget) -> Unit,
    onOpenBrowser: (url: String, domain: String) -> Unit,
) {
    val visible = state.selected != null
    // 退出动画期间 selected 已是 null，直接读它会让面板滑到一半变成空白——
    // 留一份「最后一次打开的目标」，退出过程仍然画着原来的内容。
    var lastManga by remember { mutableStateOf<SourceManga?>(null) }
    var lastType by remember { mutableStateOf<SourceType?>(null) }
    LaunchedEffect(state.selected, state.sourceType) {
        if (state.selected != null) {
            lastManga = state.selected
            lastType = state.sourceType
        }
    }

    val externalCoverPreview = LocalCoverPreview.current
    var fallbackCoverPreview by remember { mutableStateOf<CoverPreviewRequest?>(null) }
    LaunchedEffect(visible) {
        if (!visible) fallbackCoverPreview = null
    }
    val openCoverPreview: (CoverPreviewRequest) -> Unit = remember(externalCoverPreview) {
        externalCoverPreview ?: { fallbackCoverPreview = it }
    }

    CompositionLocalProvider(LocalCoverPreview provides openCoverPreview) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        // 宽度 62%，再夹到 [1/2, 2/3]
        val panelWidth = (maxWidth * PanelWidthFraction)
            .coerceIn(maxWidth / 2f, maxWidth * 2f / 3f)
        val panelHeight = maxHeight - PanelTopGap

        // 遮罩压在面板**下面**：把一级内容暗 8%，点它 = 关详情
        // CONSTRAINT: 忽略阅读器独立窗口刚关闭 300ms 内的残余指针事件，防止关闭阅读器时误关下方详情页。
        DetailScrim(
            visible = visible,
            onClick = {
                if (!app.gamanga.desktop.ui.reader.ReaderWindows.closedWithinMs(300L)) {
                    state.close()
                }
            },
        )

        DetailPanelSlide(
            visible = visible,
            modifier = Modifier.align(Alignment.BottomCenter),
            width = panelWidth,
            height = panelHeight,
        ) {
            val manga = state.selected ?: lastManga
            val type = state.sourceType ?: lastType
            if (manga != null && type != null) {
                DetailPanel(
                    state = state,
                    manga = manga,
                    sourceType = type,
                    repository = repository,
                    downloadTasks = downloadManager.tasks.collectAsState().value,
                    panelWidth = panelWidth,
                    onRead = onRead,
                    onOpenBrowser = onOpenBrowser,
                )
            }
        }

        // 换源弹窗：整页最前（盖住详情面板）
        val onGlobalMigrated = LocalOnMangaMigrated.current
        state.migrateTarget?.let { target ->
            SourceMigrateDialog(
                entry = target,
                repository = repository,
                onDismiss = { state.dismissMigrate() },
                onMigrated = { newLocalId ->
                    state.onMigrated(newLocalId)
                    onGlobalMigrated?.invoke(newLocalId)
                },
            )
        }

        state.copymangaDownloadPrompt?.let { confirmDownload ->
            AlertDialog(
                onDismissRequest = { state.copymangaDownloadPrompt = null },
                containerColor = Tokens.Color.BgElevatedSolid,
                titleContentColor = Tokens.Color.TextPrimary,
                textContentColor = Tokens.Color.TextSecondary,
                title = { Text("拷贝漫画下载风控提示") },
                text = {
                    Text(
                        "拷贝漫画对批量抓图与下载有严格风控，下载整本或连续章节极易触发账号封禁或同 IP 1 小时限制，建议仅在线阅读。\n\n" +
                            "确认要开启拷贝漫画离线下载吗？（可在设置页「书架与风控」中随时关闭）"
                    )
                },
                confirmButton = {
                    Button(onClick = { state.copymangaDownloadPrompt = null }) {
                        Text("保持禁用（推荐）")
                    }
                },
                dismissButton = {
                    TextButton(onClick = confirmDownload) {
                        Text("仍要开启下载", color = Tokens.Color.Danger)
                    }
                },
            )
        }

        fallbackCoverPreview?.let { req ->
            DetailCoverPreview(
                request = req,
                onDismiss = { fallbackCoverPreview = null },
            )
        }
    }
    }
}

/**
 * 面板圆角：**只圆顶部两角**。底部贴窗口底边，底部若也圆就会露出底下一级页的一小块白，
 * 看起来像面板「浮在半空」，所以底部必须是直角。
 */
private val DetailPanelShape = RoundedCornerShape(
    topStart = Tokens.Radius.Drawer,
    topEnd = Tokens.Radius.Drawer,
)

/**
 * 二级页从**底部中间**上滑展开。
 *
 * - **进入** 513ms（原 380ms + 35%）ease-out-quint + 淡入；
 * - **退出** 405ms（原 300ms + 35%）同一曲线，比进入略快 —— 退出比进入「急」一点，
 *   手感才不会拖；
 * - 叠一层淡入淡出：纯位移在白底上会有一条硬边，淡一层就融了。
 *
 * ## 为什么包成独立函数而不是直接写 `AnimatedVisibility`
 *
 * 调用点在 `BoxScope` 里，`AnimatedVisibility` 会匹配到 `BoxScope.AnimatedVisibility`；
 * 拆到不带 `LayoutScope` 接收者的函数里，顶层重载才能正常解析。
 */
@Composable
private fun DetailPanelSlide(
    visible: Boolean,
    modifier: Modifier = Modifier,
    width: androidx.compose.ui.unit.Dp,
    height: androidx.compose.ui.unit.Dp,
    content: @Composable () -> Unit,
) {
    val reduced = LocalReduceMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = modifier.width(width).height(height),
        enter = if (reduced) {
            fadeIn(tween(80))
        } else {
            slideInVertically(
                animationSpec = tween(DetailEnterMs, easing = DetailEasing),
                initialOffsetY = { it },
            ) + fadeIn(tween(DetailFadeInMs, delayMillis = DetailFadeInDelayMs))
        },
        exit = if (reduced) {
            fadeOut(tween(60))
        } else {
            slideOutVertically(
                animationSpec = tween(DetailExitMs, easing = DetailEasing),
                targetOffsetY = { it },
            ) + fadeOut(tween(DetailFadeOutMs))
        },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .shadow(
                    elevation = 28.dp,
                    shape = DetailPanelShape,
                    clip = false,
                    // 中性黑：彩色阴影会让白面板发脏（同 ShelfCard 的口径）
                    ambientColor = Color(0x14000000),
                    spotColor = Color(0x26000000),
                )
                .clip(DetailPanelShape)
                .background(Tokens.Color.BgElevatedSolid),
        ) { content() }
    }
}

/**
 * 详情面板外面的**透明点击层**（无底色遮罩）。
 *
 * 面板自身已有 28dp 阴影区分层级，透明点击层仅保留点击面板外部收起详情的交互语义，
 * 避免对一级菜单与封面墙叠加灰暗遮罩；淡入淡出用于与面板动画同步。
 */
@Composable
private fun DetailScrim(visible: Boolean, onClick: () -> Unit) {
    val reduced = LocalReduceMotion.current
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(tween(if (reduced) 60 else 200)),
        exit = fadeOut(tween(if (reduced) 60 else 200)),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                )
        )
    }
}
