package app.gamanga.desktop.core

import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.DownloadTask
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.HistoryEntry
import app.gamanga.desktop.model.SourceType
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
) {
    companion object {
        const val KEY_PURE_LOCAL_MODE = "ui.pureLocalMode"
        const val KEY_SHOW_RECOMMEND = "ui.showRecommend"
        const val KEY_SHOW_SHELF_CATEGORIES = "ui.showShelfCategories"
        const val KEY_SHOW_FAVORITES = "ui.showFavorites"
        const val KEY_SEARCH_AS_SECONDARY_PAGE = "ui.searchAsSecondaryPage"
    }
}

/** 判断漫画源是否属于本地书库或局域网自建书库（纯本地模式下始终保留）。 */
internal fun isLocalOrSelfHostedSource(type: SourceType): Boolean =
    type == SourceType.LOCAL || type in SourceConfig.SELF_HOSTED_TYPES

/**
 * 按当前模式计算底部胶囊 Dock 内展示的一级导航项。
 *
 * CONSTRAINT: 底部 Dock 瘦身仅针对纯本地看书模式；正常模式默认 6 项（含收藏，关闭收藏开关时为 5 项），
 * 纯本地模式默认 5 项（含收藏，关闭收藏开关时为 4 项）。
 */
internal fun visibleDockItemsFor(settings: AppModeSettings): List<NavItem> = buildList {
    add(NavItem.LIBRARY)
    if (settings.showFavorites) add(NavItem.FAVORITES)
    if (settings.pureLocalMode) {
        add(NavItem.LOCAL_LIBRARY)
        add(NavItem.DOWNLOADS)
        add(NavItem.SETTINGS)
    } else {
        add(NavItem.BROWSE)
        add(NavItem.HISTORY)
        add(NavItem.DOWNLOADS)
        add(NavItem.SETTINGS)
    }
}

/** 当模式或模块开关变化时，将不可用的当前导航页平滑回退到书架页。 */
internal fun sanitizeNavForMode(current: NavItem, settings: AppModeSettings): NavItem = when {
    current == NavItem.RECOMMEND && !settings.showRecommend -> NavItem.LIBRARY
    current == NavItem.FAVORITES && !settings.showFavorites -> NavItem.LIBRARY
    settings.pureLocalMode && (current == NavItem.BROWSE || current == NavItem.HISTORY) -> NavItem.LIBRARY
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

/** 是否允许在启动时预热内嵌隐藏浏览器内核（JCEF）。纯本地模式下关闭以降低启动耗时与内存占用。 */
internal fun shouldWarmUpBrowserOnStartup(settings: AppModeSettings): Boolean =
    !settings.pureLocalMode

/** 运行期模式配置存储，供壳层、书架、详情与设置页共同订阅。 */
object AppModeStore {
    private val _settings = MutableStateFlow(AppModeSettings())
    val settings: StateFlow<AppModeSettings> = _settings.asStateFlow()

    fun current(): AppModeSettings = _settings.value

    fun isPureLocalMode(): Boolean = _settings.value.pureLocalMode

    fun loadFrom(repository: LibraryRepository) {
        _settings.value = AppModeSettings(
            pureLocalMode = repository.getPref(AppModeSettings.KEY_PURE_LOCAL_MODE) == "1",
            showRecommend = repository.getPref(AppModeSettings.KEY_SHOW_RECOMMEND) != "0",
            showShelfCategories = repository.getPref(AppModeSettings.KEY_SHOW_SHELF_CATEGORIES) != "0",
            showFavorites = repository.getPref(AppModeSettings.KEY_SHOW_FAVORITES) != "0",
            searchAsSecondaryPage = repository.getPref(AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE) == "1",
        )
    }

    fun update(
        repository: LibraryRepository,
        transform: (AppModeSettings) -> AppModeSettings,
    ): AppModeSettings {
        val next = transform(_settings.value)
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
        return next
    }

    fun resetToDefaults(repository: LibraryRepository): AppModeSettings =
        update(repository) { AppModeSettings() }
}
