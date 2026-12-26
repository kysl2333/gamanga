package app.gamanga.desktop.source

import app.gamanga.desktop.model.SourceId

/**
 * 源站返回的漫画（尚未入书架，故不带本地 id / 封面占位色）。
 */
data class SourceManga(
    /** 源站内部 id（入书架时拼成 `"<source>-<id>"` 作为本地主键）。 */
    val sourceId: String,
    val title: String,
    val coverUrl: String? = null,
    val author: String? = null,
    val status: String? = null,
    val year: Int? = null,
    val description: String? = null,
    val tags: List<String> = emptyList()
)

/** 源站章节。[index] 用于排序（0 = 第一话）。 */
data class SourceChapter(
    val id: String,
    val name: String,
    val index: Int,
    val pageCount: Int = 0,
    /** 只有网页导航链接，尚未取得章节目录中的真实名称。 */
    val navigationOnly: Boolean = false,
    /**
     * 这一条是「话」「卷」还是「番外」（见 [ChapterKind]）。
     *
     * 源站能给出确定答案时直接填；
     * 给不出时留 [ChapterKind.UNKNOWN]，由 [resolveChapterKinds] 用名字与页数证据补全。
     * **默认 UNKNOWN 而不是 CHAPTER**：不确定时不要假装确定。
     */
    val kind: ChapterKind = ChapterKind.UNKNOWN,
    /** [kind] 的判定来源，用于保护源明确声明与标题显式单位不被页数启发式改写。 */
    val kindSource: ChapterKindSource = ChapterKindSource.UNKNOWN,
    /** 可选的章节分组标签（如多语言、多汉化组或分卷组）；留空表示未分组。 */
    val group: String? = null,
)

/** 一次详情加载的快照；目录不完整时不能用于更新提示或覆盖本地目录。 */
data class SourceDetails(
    val manga: SourceManga?,
    val chapters: List<SourceChapter>,
    val chaptersComplete: Boolean = chapters.isNotEmpty() && chapters.none { it.navigationOnly },
)

/**
 * 一页图片。
 *
 * [ticket] 是部分源站的防盗链票据（经 `X-Image-Ticket` 请求头透传），
 * 下载时必须带上，否则 401/403。票据有时效，过期重新调 [SourceAdapter.pages]。
 *
 * [referer] 是图片域自己的防盗链头。加载/下载图片一律用
 * [requestHeaders] 取头，不要各处自己拼。
 */
/**
 * 媒体引用访问权限：将“远端 HTTP(S) 媒体”与“受信本地入口构造的文件/归档媒体”在类型层隔离。
 */
enum class MediaAccess {
    /** 仅允许 HTTP/HTTPS 远端网络请求，严禁落入本地文件或归档读取。 */
    REMOTE_HTTP_ONLY,
    /** 由受信本地入口显式构造（本地书库、离线下载页、自定义封面或封面磁盘缓存），允许本地文件/归档读取。 */
    TRUSTED_LOCAL,
}

/** 媒体引用路由结果（纯函数输出，加载器与封面缓存严格按类型分派）。 */
sealed class MediaRoute {
    data class HttpUrl(val url: String) : MediaRoute()
    data class LocalFile(val uri: String) : MediaRoute()
    data class LocalArchive(val uri: String) : MediaRoute()
    data class WebDavMedia(val uri: String) : MediaRoute()
    data class Rejected(val reason: String) : MediaRoute()
}

/** 严格判定地址是否为显式 `http://` 或 `https://` URL（拒绝空白、非 HTTP 协议与缺失主机名）。 */
fun isHttpOrHttpsUrl(url: String?): Boolean {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return false
    val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    return (scheme == "http" || scheme == "https") && !uri.rawAuthority.isNullOrBlank()
}

/**
 * 按显式 [MediaAccess] 路由媒体引用：
 * - [MediaAccess.REMOTE_HTTP_ONLY] 仅放行 `http`/`https`，任何 `file:` 或本地归档 URI 一律拒绝；
 * - [MediaAccess.TRUSTED_LOCAL] 放行 `file:`、本地归档 URI 与 `http`/`https`。
 */
fun routeMediaRef(url: String?, access: MediaAccess): MediaRoute {
    val raw = url?.trim().orEmpty()
    if (raw.isEmpty()) return MediaRoute.Rejected("blank")
    if (access == MediaAccess.REMOTE_HTTP_ONLY) {
        return if (isHttpOrHttpsUrl(raw)) {
            MediaRoute.HttpUrl(raw)
        } else {
            MediaRoute.Rejected("non-http scheme for remote media")
        }
    }
    return when {
        raw.startsWith("file:", ignoreCase = true) -> MediaRoute.LocalFile(raw)
        LocalArchiveImageReader.isLocalArchiveUri(raw) -> MediaRoute.LocalArchive(raw)
        WebDavMediaReader.isWebDavMediaUri(raw) -> MediaRoute.WebDavMedia(raw)
        isHttpOrHttpsUrl(raw) -> MediaRoute.HttpUrl(raw)
        else -> MediaRoute.Rejected("unsupported scheme")
    }
}

data class PageImage(
    val url: String,
    val ticket: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val referer: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
)

/** 自建书库远端分区/子库描述（如 Komga / Kavita Library）。 */
data class RemoteLibrary(
    val id: String,
    val name: String,
)

/** 封面缩略图加载配置（支持插件通过 onThumbnailLoad 覆写 URL 与请求头）。 */
data class ThumbnailLoadConfig(
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

/** 自建书库直览分页结果。 */
data class RemoteBrowsePage(
    val items: List<SourceManga>,
    val hasMore: Boolean = false,
    val totalCount: Int? = null,
)

/** 通用搜索筛选维度类型（兼容单选、多选与下拉）。 */
enum class SourceSearchOptionType {
    SELECT,
    MULTI_SELECT,
    DROPDOWN,
}

/** 搜索筛选维度的单个候选值。 */
data class SourceSearchChoice(
    val value: String,
    val label: String,
)

/** 源站声明的单个搜索筛选维度元数据。 */
data class SourceSearchOption(
    val label: String,
    val type: SourceSearchOptionType = SourceSearchOptionType.SELECT,
    val choices: List<SourceSearchChoice> = emptyList(),
    val defaultValues: List<String> = emptyList(),
)

/** 带分页/游标信息的单页搜索结果。 */
data class SourceSearchPage(
    val items: List<SourceManga>,
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
)

/** 发现页通用筛选项候选值。 */
data class SourceDiscoverFilterOption(
    val value: String,
    val label: String,
)

/** 发现页筛选维度（原生 discover 与 Venera category 共用）。 */
data class SourceDiscoverFilter(
    val key: String,
    val label: String,
    val options: List<SourceDiscoverFilterOption>,
    val defaultValue: String = "",
)

/** 单个发现标签页描述（同时承载 Venera `explore` 与 Gamanga 原生 `discover`）。 */
data class SourceDiscoverTab(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val kind: String = "venera_explore",
    val supportsPagination: Boolean = false,
    val usesCursor: Boolean = false,
    val filters: List<SourceDiscoverFilter> = emptyList(),
)

/** 分类导航分组（对应 Venera `category.parts`）。 */
data class SourceCategoryPart(
    val name: String,
    val itemType: String = "category",
    val categories: List<String> = emptyList(),
    val categoryParams: List<String> = emptyList(),
)

/** 分类漫画二次筛选组（对应 Venera `categoryComics.optionList`）。 */
data class SourceCategoryOptionGroup(
    val label: String,
    val options: List<SourceDiscoverFilterOption>,
    val showWhen: List<String> = emptyList(),
    val notShowWhen: List<String> = emptyList(),
)

/** 插件分类与榜单元数据。 */
data class SourceDiscoverCategorySchema(
    val title: String = "分类",
    val parts: List<SourceCategoryPart> = emptyList(),
    val optionGroups: List<SourceCategoryOptionGroup> = emptyList(),
    val rankingOptions: List<SourceDiscoverFilterOption> = emptyList(),
)

/** 插件声明的完整发现页能力清单。 */
data class SourceDiscoverSchema(
    val tabs: List<SourceDiscoverTab> = emptyList(),
    val category: SourceDiscoverCategorySchema? = null,
) {
    val isAvailable: Boolean
        get() = tabs.isNotEmpty() ||
            (category != null && (category.parts.isNotEmpty() || category.rankingOptions.isNotEmpty()))
}

/** 发现页分区布局建议。 */
enum class DiscoverSectionLayout {
    FEATURED,
    ROW,
    GRID,
}

/** 发现页单个策展分区。 */
data class SourceDiscoverSection(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val layout: DiscoverSectionLayout = DiscoverSectionLayout.ROW,
    val comics: List<SourceManga> = emptyList(),
    val moreCategory: String? = null,
    val moreCategoryParam: String? = null,
    val moreSearchKeyword: String? = null,
)

/** 发现页单次加载结果（支持分区策展与平铺分页并存）。 */
data class SourceDiscoverPage(
    val sections: List<SourceDiscoverSection> = emptyList(),
    val comics: List<SourceManga> = emptyList(),
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
    val maxPage: Int? = null,
)

/** 加载/下载这一页要带的请求头（鉴权头 + 票据 + 防盗链 Referer）。 */
fun PageImage.requestHeaders(): Map<String, String> = buildMap {
    putAll(headers)
    ticket?.let { put("X-Image-Ticket", it) }
    referer?.let { put("Referer", it) }
}

/**
 * 源适配器（M3/M4）。
 *
 * 只做「取数 + 解析」，不碰 UI / 数据库；源站改版时只改实现类。
 * 所有方法都是 suspend：网络在 [kotlinx.coroutines.Dispatchers.IO] 上跑，
 * 调用方负责切回主线程。
 */
interface SourceAdapter {

    val id: SourceId

    /** 声明式源能力与风控参数。 */
    val capabilities: SourceCapabilities get() = SourceCapabilities.DEFAULT_ONLINE

    /** 展示名（浏览页卡片 / 阅读器顶栏）。 */
    val displayName: String

    /** 漫画详情网页地址（不支持或未配置时返回 null）。 */
    fun mangaWebUrl(sourceMangaId: String): String? = null

    /** 搜索结果网页地址（不支持或未配置时返回 null）。 */
    fun searchWebUrl(keyword: String): String? = null

    /** 源站登录页地址（不支持登录或未配置时返回 null）。 */
    fun loginWebUrl(): String? = null

    /** 封面缩略图自定义请求头（如防盗链 Referer / Origin / Cookie）。 */
    suspend fun thumbnailHeaders(coverUrl: String): Map<String, String> = emptyMap()

    /** 封面缩略图完整加载配置（URL 覆写 + 请求头）。默认兼容只覆写 [thumbnailHeaders] 的源。 */
    suspend fun thumbnailConfig(coverUrl: String): ThumbnailLoadConfig =
        ThumbnailLoadConfig(headers = thumbnailHeaders(coverUrl))

    /** 源站声明的可选搜索筛选维度（默认空）。 */
    val searchOptions: List<SourceSearchOption> get() = emptyList()

    /** 搜索。[page] 从 0 开始。 */
    suspend fun search(keyword: String, page: Int = 0, pageSize: Int = 20): List<SourceManga>

    /** 带筛选与游标/页码的分页搜索（默认退回 [search]）。 */
    suspend fun searchPage(
        keyword: String,
        page: Int = 0,
        pageSize: Int = 20,
        options: List<List<String>> = emptyList(),
        nextCursor: String? = null,
    ): SourceSearchPage = SourceSearchPage(items = search(keyword, page = page, pageSize = pageSize))

    /** 源站声明的发现页能力（Venera `explore`/`category` 与 Gamanga 原生 `discover` 超集）。 */
    val discoverSchema: SourceDiscoverSchema get() = SourceDiscoverSchema()

    /** 加载指定发现标签页内容（[page] 从 1 开始）。 */
    suspend fun loadDiscoverTab(
        tabId: String,
        page: Int = 1,
        nextCursor: String? = null,
        filters: Map<String, String> = emptyMap(),
    ): SourceDiscoverPage = SourceDiscoverPage()

    /** 加载指定分类下的漫画列表（[page] 从 1 开始）。 */
    suspend fun loadCategoryComics(
        category: String,
        param: String? = null,
        options: List<String> = emptyList(),
        page: Int = 1,
    ): SourceSearchPage = SourceSearchPage(emptyList())

    /** 加载指定榜单下的漫画列表（[page] 从 1 开始）。 */
    suspend fun loadRankingComics(
        option: String,
        page: Int = 1,
    ): SourceSearchPage = SourceSearchPage(emptyList())

    /** 详情（补齐搜索列表里没有的描述/标签）。 */
    suspend fun detail(mangaId: String): SourceManga?

    /** 章节列表，**按阅读顺序**（第 1 话在前）。 */
    suspend fun chapters(mangaId: String): List<SourceChapter>

    /** 详情与目录快照。强制刷新必须绕过详情缓存；网页源可合并成一次加载。 */
    suspend fun loadDetails(mangaId: String, forceRefresh: Boolean = false): SourceDetails {
        val manga = sourceOrNull { detail(mangaId) }
        val chapters = sourceOrNull {
            if (forceRefresh) refreshChapters(mangaId) else chapters(mangaId)
        }.orEmpty()
        return SourceDetails(manga, chapters)
    }

    /** 查询远端目录，供手动/自动更新检查；带缓存的实现须覆盖此方法。 */
    suspend fun refreshChapters(mangaId: String): List<SourceChapter> = chapters(mangaId)

    /** 某章的全部图片，按页序。 */
    suspend fun pages(chapterId: String): List<PageImage>

    /** 自建书库分区/子库列表（默认空）。 */
    suspend fun remoteLibraries(): List<RemoteLibrary> = emptyList()

    /** 自建书库直览分页（默认退回 search）。 */
    suspend fun browseLibrary(
        libraryId: String? = null,
        keyword: String = "",
        page: Int = 0,
        pageSize: Int = 24,
    ): RemoteBrowsePage {
        val list = search(keyword, page = page, pageSize = pageSize)
        return RemoteBrowsePage(items = list, hasMore = list.size >= pageSize)
    }

    /**
     * 自检探针用的搜索词。
     *
     * 应选一个当前站点确实有结果的词：自检默认把「返回 0 条」判成黄灯
     * （路径/选择器配错的信号），用无结果词探测会把正常源误判成黄灯。
     */
    val probeKeyword: String get() = "测试"

    /**
     * 「搜索返回 0 条」是否算可疑（黄灯）。
     *
     * - `true`（默认）：0 条 = 黄灯，用于搜索通常一定有结果的源。
     * - `false`：站点可达就算绿灯，0 条仅作信息提示。
     *
     * 不管哪种，抛异常永远是红灯（连不上/4xx/接口报错）。
     */
    val probeEmptyIsSuspicious: Boolean get() = true

    /**
     * 健康自检探针：跑一次最小搜索。
     *
     * 返回条数交给 `SourceHealth` 判定：>0 = OK，0 = 黄灯（可疑），抛异常 = 红灯。
     */
    suspend fun probe(): Int = search(probeKeyword, page = 0, pageSize = 1).size
}

/** 网络回落保留协程取消语义，避免关窗后继续请求。 */
internal suspend fun <T> sourceOrNull(block: suspend () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/**
 * 已接入的源兼容外观，所有注册、装配与代际管理统一委托给 [SourceRegistry]。
 */
object Sources {

    fun installCookieProvider(provider: (String) -> String?) =
        SourceRegistry.installCookieProvider(provider)

    val generation: kotlinx.coroutines.flow.StateFlow<Long>
        get() = SourceRegistry.generation

    fun currentGeneration(): Long = SourceRegistry.currentGeneration()

    fun currentConfigFingerprint(): String = SourceRegistry.currentConfigFingerprint()

    fun all(): List<SourceAdapter> = SourceRegistry.allRemoteAdapters()

    fun of(id: SourceId): SourceAdapter? = SourceRegistry.adapterOf(id)

    fun rebuild() = SourceRegistry.rebuild()

    internal fun assembleConfiguredAdapters(): List<SourceRegistry.AssembledAdapter> =
        SourceRegistry.assembleConfiguredAdapters()
}
