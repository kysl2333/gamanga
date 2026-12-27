package app.gamanga.desktop.core

import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.DownloadTask
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.HistoryEntry
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.ui.shell.NavItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 界面模式与模块化开关配置。
 *
 * - [pureLocalMode]：纯本地看书模式；启用时底部 Dock 瘦身为「书架 / 收藏（可关闭）/ 本地书库 / 下载 / 设置」，
 *   右上角提供快速历史下拉（点击进入详情页），主页与收藏页隔离在线源漫画且主页隐藏更新流，下载页仅展示局域网书库下载，
 *   不启动隐藏浏览器并跳过线上源后台探测与自动刷新，同时始终保留本地书库与局域网自建书库（Komga / Kavita / OPDS）；
 *   切回正常模式后所有本地与局域网数据无缝融合展示。
 * - [showRecommend]：是否显示 Bangumi 推荐页入口（底部左侧推荐圆钮及详情面板 Bangumi 检索按钮）。
 * - [showShelfCategories]：是否在书架顶部显示快捷分类与状态筛选胶囊栏。
 * - [showFavorites]：是否在底部 Dock 显示独立的「收藏」一级导航入口（默认开启）。
 * - [searchAsSecondaryPage]：是否将搜索页视为二级页——底部 Dock 仍保留一级入口，但在搜索页点击右上角关闭 `X`
 *   直接返回主页并保留主页此前状态，不关闭程序也不缩入托盘（默认关闭，维持现有窗口关闭行为）。
 */
data class AppModeSettings(
    val pureLocalMode: Boolean = false,
    val showRecommend: Boolean = true,
    val showShelfCategories: Boolean = true,
    val showFavorites: Boolean = true,
    val searchAsSecondaryPage: Boolean = false,
    val dockHiddenItems: Set<String> = emptySet(),
    val dockOrder: List<String> = emptyList(),
    val pureLocalShowHistory: Boolean = false,
) {
    companion object {
        const val KEY_PURE_LOCAL_MODE = "ui.pureLocalMode"
        const val KEY_SHOW_RECOMMEND = "ui.showRecommend"
        const val KEY_SHOW_SHELF_CATEGORIES = "ui.showShelfCategories"
        const val KEY_SHOW_FAVORITES = "ui.showFavorites"
        const val KEY_SEARCH_AS_SECONDARY_PAGE = "ui.searchAsSecondaryPage"
        const val KEY_DOCK_HIDDEN_ITEMS = "ui.dockHiddenItems"
        const val KEY_DOCK_ORDER = "ui.dockOrder"
        const val KEY_PURE_LOCAL_SHOW_HISTORY = "ui.pureLocalShowHistory"
    }
}

/** 底部 Dock 永久常驻项（不可隐藏）：仅「书架」与「设置」。 */
internal val LOCKED_DOCK_ITEMS: Set<NavItem> = setOf(NavItem.LIBRARY, NavItem.SETTINGS)

internal fun defaultDockItemsFor(pureLocalMode: Boolean): List<NavItem> = if (pureLocalMode) {
    listOf(
        NavItem.LIBRARY,
        NavItem.FAVORITES,
        NavItem.LOCAL_LIBRARY,
        NavItem.HISTORY,
        NavItem.DOWNLOADS,
        NavItem.STATS,
        NavItem.SETTINGS,
    )
} else {
    listOf(
        NavItem.LIBRARY,
        NavItem.FAVORITES,
        NavItem.BROWSE,
        NavItem.HISTORY,
        NavItem.DOWNLOADS,
        NavItem.STATS,
        NavItem.SETTINGS,
    )
}

internal fun orderedDockCandidatesFor(settings: AppModeSettings): List<NavItem> {
    val defaults = defaultDockItemsFor(settings.pureLocalMode)
    if (settings.dockOrder.isEmpty()) return defaults
    val allowed = defaults.toSet()
    val result = ArrayList<NavItem>(defaults.size)
    for (name in settings.dockOrder) {
        val item = runCatching { NavItem.valueOf(name) }.getOrNull() ?: continue
        if (item in allowed && item !in result) {
            result += item
        }
    }
    for (item in defaults) {
        if (item !in result) result += item
    }
    return result
}

internal fun isDockItemHidden(item: NavItem, settings: AppModeSettings): Boolean {
    if (item in LOCKED_DOCK_ITEMS) return false
    if (item == NavItem.HISTORY && settings.pureLocalMode) return !settings.pureLocalShowHistory
    if (item == NavItem.FAVORITES && !settings.showFavorites) return true
    return item.name in settings.dockHiddenItems
}

/** 正常模式下右侧独立「本地书库」圆钮是否显示（受可开关隐藏控制）。 */
internal fun isLocalLibraryDockButtonVisible(settings: AppModeSettings): Boolean =
    !settings.pureLocalMode && NavItem.LOCAL_LIBRARY.name !in settings.dockHiddenItems

/** 判断漫画源是否属于本地书库或局域网自建书库（纯本地模式下始终保留）。 */
internal fun isLocalOrSelfHostedSource(type: SourceId): Boolean =
    type.isLocal || type.isSelfHosted

/**
 * 按当前模式与菜单栏定制配置计算底部胶囊 Dock 内展示的一级导航项。
 *
 * CONSTRAINT: 仅 [NavItem.LIBRARY] 与 [NavItem.SETTINGS] 永久常驻，其余项（含纯本地模式下的
 * [NavItem.LOCAL_LIBRARY] 与 [NavItem.STATS]）均可隐藏与自定义排序。
 */
internal fun visibleDockItemsFor(settings: AppModeSettings): List<NavItem> =
    orderedDockCandidatesFor(settings).filterNot { isDockItemHidden(it, settings) }

/** 当模式或模块开关变化时，将不可用的当前导航页平滑回退到书架页。 */
internal fun sanitizeNavForMode(current: NavItem, settings: AppModeSettings): NavItem = when {
    current == NavItem.RECOMMEND && !settings.showRecommend -> NavItem.LIBRARY
    current == NavItem.FAVORITES && isDockItemHidden(NavItem.FAVORITES, settings) -> NavItem.LIBRARY
    settings.pureLocalMode && (current == NavItem.BROWSE || current == NavItem.DISCOVER) -> NavItem.LIBRARY
    settings.pureLocalMode && current == NavItem.HISTORY && isDockItemHidden(NavItem.HISTORY, settings) -> NavItem.LIBRARY
    !settings.pureLocalMode && current == NavItem.LOCAL_LIBRARY -> NavItem.LIBRARY
    else -> current
}

/**
 * 按当前模式过滤书架条目（仅 UI 层过滤，不删除数据库中的线上源书架与进度）。
 */
internal fun filterShelfForMode(
    items: List<LibraryRepository.ShelfItem>,
    pureLocalMode: Boolean,
): List<LibraryRepository.ShelfItem> = if (!pureLocalMode) {
    items
} else {
    items.filter { isLocalOrSelfHostedSource(it.entry.source) }
}

/**
 * 按当前模式过滤收藏页条目（复用书架纯本地过滤规则，仅 UI 层隔离线上源，不删除数据库中的收藏记录）。
 */
internal fun filterFavoritesForMode(
    items: List<LibraryRepository.ShelfItem>,
    pureLocalMode: Boolean,
): List<LibraryRepository.ShelfItem> = filterShelfForMode(items, pureLocalMode)

/**
 * 按当前模式过滤阅读历史列表（仅 UI 层过滤，不删除数据库中的线上源阅读记录）。
 */
internal fun filterHistoryForMode(
    entries: List<HistoryEntry>,
    pureLocalMode: Boolean,
): List<HistoryEntry> = if (!pureLocalMode) {
    entries
} else {
    entries.filter { isLocalOrSelfHostedSource(it.source) }
}

/**
 * 按当前模式过滤下载页任务（纯本地模式下仅显示局域网自建书库的下载任务，不删除线上源下载记录）。
 */
internal fun filterDownloadTasksForMode(
    tasks: Map<String, DownloadTask>,
    pureLocalMode: Boolean,
): Map<String, DownloadTask> = if (!pureLocalMode) {
    tasks
} else {
    tasks.filterValues { task ->
        DownloadManager.sourceTypeOf(task.mangaId)?.let(::isLocalOrSelfHostedSource) == true
    }
}

/** 是否允许在启动与运行期执行线上源后台探测、章节自动刷新及配额自动同步。 */
internal fun shouldRunOnlineBackgroundTasks(settings: AppModeSettings): Boolean =
    !settings.pureLocalMode

/** 是否允许在启动或运行期预热内嵌浏览器内核（JCEF）。仅在非纯本地模式且存在需要浏览器的源时启用。 */
internal fun shouldWarmUpBrowserOnStartup(
    settings: AppModeSettings,
    hasBrowserRequiredSource: Boolean = false,
): Boolean = !settings.pureLocalMode && hasBrowserRequiredSource

/** 运行期模式配置存储，供壳层、书架、详情与设置页共同订阅。 */
object AppModeStore {
    private val _settings = MutableStateFlow(AppModeSettings())
    val settings: StateFlow<AppModeSettings> = _settings.asStateFlow()

    fun current(): AppModeSettings = _settings.value

    fun isPureLocalMode(): Boolean = _settings.value.pureLocalMode

    fun loadFrom(repository: LibraryRepository) {
        val legacyHideFavorites = repository.getPref(AppModeSettings.KEY_SHOW_FAVORITES) == "0"
        val rawHidden = buildSet {
            repository.getPref(AppModeSettings.KEY_DOCK_HIDDEN_ITEMS)
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != NavItem.LIBRARY.name && it != NavItem.SETTINGS.name }
                .forEach { add(it) }
            // CONSTRAINT: 兼容旧版独立开关 ui.showFavorites=0，一次性并入 dockHiddenItems 作为唯一事实源。
            if (legacyHideFavorites) add(NavItem.FAVORITES.name)
        }
        val rawOrder = repository.getPref(AppModeSettings.KEY_DOCK_ORDER)
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        _settings.value = AppModeSettings(
            pureLocalMode = repository.getPref(AppModeSettings.KEY_PURE_LOCAL_MODE) == "1",
            showRecommend = repository.getPref(AppModeSettings.KEY_SHOW_RECOMMEND) != "0",
            showShelfCategories = repository.getPref(AppModeSettings.KEY_SHOW_SHELF_CATEGORIES) != "0",
            showFavorites = NavItem.FAVORITES.name !in rawHidden,
            searchAsSecondaryPage = repository.getPref(AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE) == "1",
            dockHiddenItems = rawHidden,
            dockOrder = rawOrder,
            pureLocalShowHistory = repository.getPref(AppModeSettings.KEY_PURE_LOCAL_SHOW_HISTORY) == "1",
        )
    }

    fun update(
        repository: LibraryRepository,
        transform: (AppModeSettings) -> AppModeSettings,
    ): AppModeSettings {
        val rawNext = transform(_settings.value)
        val sanitizedHidden = rawNext.dockHiddenItems
            .filterNot { it == NavItem.LIBRARY.name || it == NavItem.SETTINGS.name }
            .toSet()
        val sanitizedOrder = rawNext.dockOrder.filter { it.isNotBlank() }.distinct()
        val favoritesVisible = NavItem.FAVORITES.name !in sanitizedHidden
        val next = rawNext.copy(
            showFavorites = favoritesVisible,
            dockHiddenItems = sanitizedHidden,
            dockOrder = sanitizedOrder,
        )
        _settings.value = next
        repository.setPrefAsync(
            AppModeSettings.KEY_PURE_LOCAL_MODE,
            if (next.pureLocalMode) "1" else "0",
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_SHOW_RECOMMEND,
            if (next.showRecommend) "1" else "0",
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_SHOW_SHELF_CATEGORIES,
            if (next.showShelfCategories) "1" else "0",
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_SHOW_FAVORITES,
            if (next.showFavorites) "1" else "0",
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE,
            if (next.searchAsSecondaryPage) "1" else "0",
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_DOCK_HIDDEN_ITEMS,
            next.dockHiddenItems.sorted().joinToString(","),
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_DOCK_ORDER,
            next.dockOrder.joinToString(","),
        )
        repository.setPrefAsync(
            AppModeSettings.KEY_PURE_LOCAL_SHOW_HISTORY,
            if (next.pureLocalShowHistory) "1" else "0",
        )
        return next
    }

    fun resetToDefaults(repository: LibraryRepository): AppModeSettings =
        update(repository) { AppModeSettings() }
}
