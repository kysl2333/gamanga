package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.hostOf
import app.gamanga.desktop.model.SourceType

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
     * 源站能给出确定答案时（Komiic 的 `type`、拷贝漫画的 `groups`）直接填；
     * 给不出时留 [ChapterKind.UNKNOWN]，由 [resolveChapterKinds] 用名字与页数证据补全。
     * **默认 UNKNOWN 而不是 CHAPTER**：不确定时不要假装确定。
     */
    val kind: ChapterKind = ChapterKind.UNKNOWN,
    /** [kind] 的判定来源，用于保护源明确声明与标题显式单位不被页数启发式改写。 */
    val kindSource: ChapterKindSource = ChapterKindSource.UNKNOWN,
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
 * [ticket] 是部分源站的防盗链票据（Komiic 走 `X-Image-Ticket` 请求头），
 * 下载时必须带上，否则 401/403。票据有时效，过期重新调 [SourceAdapter.pages]。
 *
 * [referer] 是**图片域自己的防盗链**（实测 MangaBZ）：
 * `image.mangabz.com` 不带 `Referer: https://www.mangabz.com/m<cid>/` 直接 **403**，
 * 浏览器里能看图是因为浏览器自动带了 Referer。加载/下载图片一律用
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

/** 自建书库直览分页结果。 */
data class RemoteBrowsePage(
    val items: List<SourceManga>,
    val hasMore: Boolean = false,
    val totalCount: Int? = null,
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

    val type: SourceType

    /** 展示名（浏览页卡片 / 阅读器顶栏）。 */
    val displayName: String

    /** 搜索。[page] 从 0 开始。 */
    suspend fun search(keyword: String, page: Int = 0, pageSize: Int = 20): List<SourceManga>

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
     * 自检探针用的搜索词（/）。
     *
     * **必须选一个「当前站点确实有结果」的词**：自检把「返回 0 条」判成黄灯
     * （路径/选择器配错的唯一信号），拿一个本来就没结果的词去探，会把好源误判成黄灯。
     * 实测：Komiic 搜「测试」= 0 条、搜「漫画」= 2 条；G社搜「测试」= 30 条；
     * MangaBZ 搜「的」= 12 条。站点内容变化后这个词可能要跟着换。
     */
    val probeKeyword: String get() = "测试"

    /**
     * 「搜索返回 0 条」是否算可疑（黄灯）。
     *
     * - `true`（默认）：0 条 = 黄灯。用于**搜索一定该有结果**的源（G社/MangaBZ/拷贝漫画），
     *   这样路径模板或选择器配错时能立刻看出来（那种错不抛异常，只是列表空）。
     * - `false`：站点可达就算绿灯，0 条只是信息。Komiic 用这个——实测     *   「只要能进登录页或者网站能通就算绿灯」，且它的搜索是按标题精确匹配，空结果很正常。
     *
     * 注意：不管哪种，**抛异常永远是红灯**（连不上/4xx/接口报错）。
     */
    val probeEmptyIsSuspicious: Boolean get() = true

    /**
     * **健康自检探针**：跑一次最小搜索。
     *
     * 返回条数交给 `SourceHealth` 判定：>0 = OK，0 = 黄灯（可疑），抛异常 = 红灯。
     * 搜索不烧图片配额，是最便宜的可观测动作。
     *
     * 各源可覆盖：拷贝漫画的搜索要走隐藏浏览器（约 10s），调用方给它更长的超时。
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
 * 已接入的源（新增源只改这里）。
 *
 * [installCookieProvider] 由启动时注入：源适配器靠它拿到内嵌浏览器导出的登录态。
 * 有登录态和没有，差别很大——例如 Komiic 的图片票据有**每日配额**，匿名额度极小，
 * 登录后额度按账号走。所以这里不能把 cookie 写死成 null。
 *
 * **地址来自 `sources.json`**：这里只做「取生效值 → 传进构造器」，
 * 适配器内部不再硬编码域名。设置页保存配置后调 [rebuild] 重建全部适配器，
 * **改地址不需要重启应用**（实测）。
 */
object Sources {

    /** 域名 → cookie 串（`a=1; b=2`）；未登录返回 null。 */
    @Volatile
    private var cookieProvider: (String) -> String? = { null }

    fun installCookieProvider(provider: (String) -> String?) {
        cookieProvider = provider
    }

    private val lock = Any()

    private data class RegistrySnapshot(
        val generation: Long,
        val adapters: List<SourceAdapter>,
    )

    private val generationSeq = java.util.concurrent.atomic.AtomicLong(1L)
    private val _generation = kotlinx.coroutines.flow.MutableStateFlow(1L)

    /** 每次 [rebuild] 原子递增，供阅读器与媒体缓存绑定当前源配置代际。 */
    val generation: kotlinx.coroutines.flow.StateFlow<Long> get() = _generation

    fun currentGeneration(): Long = snapshot?.generation ?: _generation.value

    @Volatile
    private var configRevision: Int = SourceConfig.revision.value

    @Volatile
    private var configFingerprint: String = computeCurrentConfigFingerprint()

    /** 跨重启稳定的源配置摘要（不含明文凭据），用于隔离磁盘缓存键。 */
    fun currentConfigFingerprint(): String {
        val rev = SourceConfig.revision.value
        if (rev != configRevision) {
            synchronized(lock) {
                val curRev = SourceConfig.revision.value
                if (curRev != configRevision) {
                    configFingerprint = computeCurrentConfigFingerprint()
                    configRevision = curRev
                }
            }
        }
        return configFingerprint
    }

    private fun computeCurrentConfigFingerprint(): String {
        val parts = SourceType.entries.flatMap { type ->
            val ep = SourceConfig.effective(type)
            listOf(
                type.name,
                ep.baseUrl,
                ep.backupBaseUrls.joinToString(","),
                ep.apiBaseUrls.joinToString(","),
                ep.userAgent,
                ep.paths.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" },
                computeScopeFingerprint(ep.username, ep.apiKey, ep.password),
            )
        }
        return computeScopeFingerprint(*parts.toTypedArray())
    }

    /**
     * 当前适配器快照（惰性创建 + 原子代际发布）。
     *
     * 惰性：必须在 [installCookieProvider] 之后才取到登录态（cookie 闭包在请求时才求值，
     * 所以顺序其实不敏感，但保持惰性可以避免启动时白建 4 个对象）。
     */
    @Volatile
    private var snapshot: RegistrySnapshot? = null

    fun all(): List<SourceAdapter> = (snapshot ?: synchronized(lock) {
        snapshot ?: RegistrySnapshot(generationSeq.get(), build(generationSeq.get())).also { snapshot = it }
    }).adapters

    fun of(type: SourceType): SourceAdapter? = when (type) {
        SourceType.LOCAL -> LocalMangaSource
        else -> all().firstOrNull { it.type == type }
    }

    /**
     * 重建全部适配器（保存 `sources.json` 后调）。
     *
     * **为什么必须重建而不是「改字段」**：适配器在构造时就把 baseUrl / api 地址 /
     * 站点候选列表读进了 `val`，改配置只有重建才能生效。
     *
     * 同时递增配置代际并清 [PageCache] 与超分缓存：旧代际在途请求回填会被版本校验拦截。
     */
    fun rebuild() {
        val fresh = synchronized(lock) {
            val nextGen = generationSeq.incrementAndGet()
            PageCache.clear()
            configFingerprint = computeCurrentConfigFingerprint()
            configRevision = SourceConfig.revision.value
            val built = build(nextGen)
            snapshot = RegistrySnapshot(nextGen, built)
            _generation.value = nextGen
            built
        }
        // CONSTRAINT: 在锁外清理图片与超分缓存，避免与缓存锁形成交叉锁序。
        app.gamanga.desktop.ui.ImageCache.clearOnSourceRebuild()
        app.gamanga.desktop.core.upscale.MangaUpscaleService.clearCache()
        AppLog.i(
            "Sources",
            "已按新配置重建(gen=${currentGeneration()})：" + fresh.joinToString { "${it.type.name}=${SourceConfig.baseUrl(it.type)}" },
        )
    }

    internal data class AssembledAdapter(
        val delegate: SourceAdapter,
        val scopeKeyProvider: () -> String,
    )

    private fun endpointBases(ep: SourceEndpoint): List<String> =
        (listOf(ep.baseUrl) + ep.backupBaseUrls).filter { it.isNotBlank() }.distinct()

    private fun endpointApiBases(ep: SourceEndpoint): List<String> =
        ep.apiBaseUrls.ifEmpty { listOf(ep.baseUrl) }.filter { it.isNotBlank() }

    private fun pathsScopeKey(paths: Map<String, String>): String =
        paths.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }

    // CONSTRAINT: 每个源从同一 SourceConfig.effective 快照装配 base/api/domain/paths，确保配置代际与路径模板一致生效。
    internal fun assembleConfiguredAdapters(): List<AssembledAdapter> = buildList {
        val komiicEp = SourceConfig.effective(SourceType.KOMIIC)
        val komiicBases = endpointBases(komiicEp)
        val komiicDomain = hostOf(komiicEp.baseUrl)
        val komiicPaths = komiicEp.paths
        val komiicPathsKey = pathsScopeKey(komiicPaths)
        add(
            AssembledAdapter(
                delegate = KomiicSource(
                    siteBases = komiicBases,
                    cookies = { cookieProvider(komiicDomain) },
                    paths = komiicPaths,
                ),
                scopeKeyProvider = {
                    computeScopeFingerprint(
                        komiicBases.joinToString(","),
                        komiicPathsKey,
                        cookieProvider(komiicDomain),
                    )
                },
            )
        )
        val godaEp = SourceConfig.effective(SourceType.GODA)
        val godaBases = endpointBases(godaEp)
        val godaApis = endpointApiBases(godaEp)
        val godaDomain = hostOf(godaEp.baseUrl)
        val godaPaths = godaEp.paths
        val godaPathsKey = pathsScopeKey(godaPaths)
        add(
            AssembledAdapter(
                delegate = GodaSource(
                    siteBases = godaBases,
                    apiBases = godaApis,
                    cookies = { cookieProvider(godaDomain) },
                    paths = godaPaths,
                ),
                scopeKeyProvider = {
                    computeScopeFingerprint(
                        godaBases.joinToString(","),
                        godaApis.joinToString(","),
                        godaPathsKey,
                        cookieProvider(godaDomain),
                    )
                },
            )
        )
        val mangabzEp = SourceConfig.effective(SourceType.MANGABZ)
        val mangabzBases = endpointBases(mangabzEp)
        val mangabzPaths = mangabzEp.paths
        val mangabzPathsKey = pathsScopeKey(mangabzPaths)
        add(
            AssembledAdapter(
                delegate = MangabzSource(
                    siteBases = mangabzBases,
                    paths = mangabzPaths,
                ),
                scopeKeyProvider = {
                    computeScopeFingerprint(mangabzBases.joinToString(","), mangabzPathsKey)
                },
            )
        )
        val copyEp = SourceConfig.effective(SourceType.COPYMANGA)
        val copyBase = copyEp.baseUrl
        val copyApis = endpointApiBases(copyEp)
        val copyPaths = copyEp.paths
        val copyPathsKey = pathsScopeKey(copyPaths)
        add(
            AssembledAdapter(
                delegate = CopymangaSource(
                    webBase = copyBase,
                    apiBases = copyApis,
                    paths = copyPaths,
                    nativeApiEnabled = { System.getProperty("gamanga.copy.nativeApi") == "1" },
                    guard = CopyGuard.shared,
                    pacer = CopyPacer.shared,
                ),
                scopeKeyProvider = {
                    computeScopeFingerprint(copyBase, copyApis.joinToString(","), copyPathsKey)
                },
            )
        )
        // 自建书库协议（Komga / Kavita / OPDS）：仅在用户填写服务地址后挂载，未配置时不干扰主界面。
        val komgaEp = SourceConfig.effective(SourceType.KOMGA)
        val komgaBase = komgaEp.baseUrl
        if (komgaBase.isNotBlank()) {
            val komgaScope = computeScopeFingerprint(komgaBase, komgaEp.username, komgaEp.apiKey, komgaEp.password)
            add(
                AssembledAdapter(
                    delegate = KomgaSource(
                        baseUrl = komgaBase,
                        authHeaders = { SourceConfig.authHeaders(SourceType.KOMGA) },
                    ),
                    scopeKeyProvider = { komgaScope },
                )
            )
        }
        val kavitaEp = SourceConfig.effective(SourceType.KAVITA)
        val kavitaBase = kavitaEp.baseUrl
        if (kavitaBase.isNotBlank()) {
            val kavitaScope = computeScopeFingerprint(kavitaBase, kavitaEp.username, kavitaEp.apiKey, kavitaEp.password)
            add(
                AssembledAdapter(
                    delegate = KavitaSource(
                        baseUrl = kavitaBase,
                        apiKey = kavitaEp.apiKey,
                    ),
                    scopeKeyProvider = { kavitaScope },
                )
            )
        }
        val opdsEp = SourceConfig.effective(SourceType.OPDS)
        val opdsBase = opdsEp.baseUrl
        if (opdsBase.isNotBlank()) {
            val opdsScope = computeScopeFingerprint(opdsBase, opdsEp.username, opdsEp.apiKey, opdsEp.password)
            add(
                AssembledAdapter(
                    delegate = OpdsSource(
                        baseUrl = opdsBase,
                        authHeaders = { SourceConfig.authHeaders(SourceType.OPDS) },
                    ),
                    scopeKeyProvider = { opdsScope },
                )
            )
        }
    }

    // 统一套一层 CachedPages：取图是整条链路里最贵、最容易触发配额的一步。
    private fun build(generation: Long): List<SourceAdapter> =
        assembleConfiguredAdapters().map { assembled ->
            CachedPages(
                delegate = assembled.delegate,
                generation = generation,
                scopeKeyProvider = assembled.scopeKeyProvider,
            )
        }
}
