package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.BrowserNavPacerRegistry
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.ChapterKindSource
import app.gamanga.desktop.source.DiscoverSectionLayout
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.source.PageImage
import app.gamanga.desktop.source.SourceAdapter
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceChapter
import app.gamanga.desktop.source.SourceDetails
import app.gamanga.desktop.source.SourceDiscoverPage
import app.gamanga.desktop.source.SourceDiscoverSchema
import app.gamanga.desktop.source.SourceDiscoverSection
import app.gamanga.desktop.source.SourceManga
import app.gamanga.desktop.source.SourceSearchOption
import app.gamanga.desktop.source.SourceSearchOptionType
import app.gamanga.desktop.source.SourceSearchPage
import app.gamanga.desktop.source.chapterKindWithSourceOf
import app.gamanga.desktop.source.isHttpOrHttpsUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * 基于 `gamanga_plugin_core.dll`（QuickJS-NG）运行的 Venera 超集 JS 插件源适配器。
 *
 * CONSTRAINT: 所有插件返回的封面与正文图 URL 均通过 [PluginSandboxPolicy.sanitizeMediaUrl]
 * 强制收敛为 [MediaAccess.REMOTE_HTTP_ONLY]，绝不允许插件构造本地文件或归档 URI。
 */
class JsPluginSourceAdapter private constructor(
    val manifest: PluginManifest,
    override val id: SourceId,
    handle: NativePluginHandle,
    private val executor: PluginHostExecutor,
    internal val kvStore: PluginKvStore,
    limits: PluginSandboxLimits,
) : SourceAdapter, AutoCloseable {

    private val accountBridge = PluginAccountBridge(
        manifest = manifest,
        executor = executor,
        kvStore = kvStore,
        limits = limits,
        effectiveBaseUrlProvider = ::effectiveBaseUrl,
        capabilitiesProvider = ::capabilities,
    )

    private val imagePipeline = PluginImagePipeline(
        ownerId = id.raw,
        handle = handle,
        executor = executor,
        limits = limits,
        json = json,
    )

    override val displayName: String = manifest.name

    override val capabilities: SourceCapabilities
        get() = effectiveCapabilities(manifest, kvStore)

    override val searchOptions: List<SourceSearchOption>
        get() = manifest.searchOptions

    override val discoverSchema: SourceDiscoverSchema
        get() = manifest.discoverSchema

    private val detailWebUrlsLock = Any()
    private val detailWebUrlsPersistLock = Any()
    private val detailWebUrls = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHED_DETAIL_WEB_URLS
    }

    init {
        loadPersistedDetailWebUrls()
    }

    private fun loadPersistedDetailWebUrls() {
        val stored = (kvStore.get(HOST_DETAIL_WEB_URLS_KEY) as? JsonObject)
            ?: (kvStore.get(LEGACY_DETAIL_WEB_URLS_KEY) as? JsonObject)
            ?: return
        synchronized(detailWebUrlsLock) {
            for ((k, v) in stored) {
                val idKey = k.trim()
                val url = v.asStringOrNull()?.trim().orEmpty()
                if (idKey.isNotEmpty() && isHttpOrHttpsUrl(url) && !isPluginScriptUrl(url)) {
                    detailWebUrls[idKey] = url
                }
            }
        }
    }

    private fun recordDetailWebUrl(idKey: String, url: String, overwrite: Boolean) {
        val cleanId = idKey.trim()
        val cleanUrl = url.trim()
        if (cleanId.isEmpty() || !isHttpOrHttpsUrl(cleanUrl) || isPluginScriptUrl(cleanUrl)) return
        // CONSTRAINT: 固定锁序 detailWebUrlsPersistLock -> detailWebUrlsLock 避免并发写盘导致旧快照覆盖新快照；
        // 持久化 I/O 与体积超限异常必须吞并告警，绝不可在 loadDetails/pages 的 finally 中掩盖原始网络/过盾异常。
        synchronized(detailWebUrlsPersistLock) {
            val snapshot: MutableList<Pair<String, String>>? = synchronized(detailWebUrlsLock) {
                val existing = detailWebUrls[cleanId]
                if (!overwrite && existing != null) {
                    null
                } else if (existing == cleanUrl) {
                    null
                } else {
                    detailWebUrls[cleanId] = cleanUrl
                    val entries = detailWebUrls.entries.toList()
                    val start = (entries.size - MAX_PERSISTED_DETAIL_WEB_URLS).coerceAtLeast(0)
                    entries.subList(start, entries.size).mapTo(mutableListOf()) { it.key to it.value }
                }
            }
            if (snapshot != null) {
                runCatching {
                    var obj = buildJsonObject {
                        for ((k, v) in snapshot) {
                            put(k, v)
                        }
                    }
                    while (snapshot.size > 1 &&
                        obj.toString().toByteArray(StandardCharsets.UTF_8).size > MAX_PERSISTED_DETAIL_WEB_URLS_BYTES
                    ) {
                        snapshot.removeAt(0)
                        obj = buildJsonObject {
                            for ((k, v) in snapshot) {
                                put(k, v)
                            }
                        }
                    }
                    kvStore.set(HOST_DETAIL_WEB_URLS_KEY, obj)
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    AppLog.w("Plugin", "[$id] persist detail web urls failed: ${err.message}")
                }
            }
        }
    }

    /** 返回当前生效的主站地址：优先用户在设置中自定义的 `setting:baseUrl`，否则回退插件真实站点地址 `manifest.siteUrl`（绝不回退到 `.js` 脚本更新地址）。 */
    fun effectiveBaseUrl(): String =
        customBaseUrl().takeIf { it.isNotEmpty() }
            ?: manifest.siteUrl.trim().trimEnd('/').takeIf { it.isNotEmpty() && !isPluginScriptUrl(it) }
            ?: manifest.url.trim().trimEnd('/').takeIf { it.isNotEmpty() && !isPluginScriptUrl(it) }
            ?: ""

    /** 返回用户自定义的 `setting:baseUrl`（未设置或非法时为空字符串）。 */
    fun customBaseUrl(): String = readValidBaseUrlOverride(kvStore).orEmpty()

    /** 读取当前所有声明配置项的生效值（KV 优先，其次 schema 默认值）。 */
    fun readSettingsValues(): Map<String, String> = buildMap {
        for (field in manifest.settingsSchema) {
            if (field.key == BASE_URL_SETTING_KEY || field.type == PluginSettingType.CALLBACK) continue
            val stored = kvStore.get("$SETTING_KEY_PREFIX${field.key}")
            val value = when {
                stored == null -> field.defaultValue
                field.type == PluginSettingType.SWITCH -> (stored.asBooleanOrNull() ?: (stored.asStringOrNull() == "true")).toString()
                field.type == PluginSettingType.MULTI_SELECT -> when (stored) {
                    is JsonArray -> stored.mapNotNull { it.asStringOrNull()?.trim()?.takeIf(String::isNotEmpty) }.joinToString(",")
                    else -> stored.asStringOrNull() ?: field.defaultValue
                }
                else -> stored.asStringOrNull() ?: field.defaultValue
            }
            put(field.key, value)
        }
    }

    /**
     * 更新插件主站地址与通用配置项，立即写入隔离 KV 并刷盘生效，无需重启。
     */
    fun updateSettings(customBaseUrl: String, values: Map<String, String>) {
        val trimmedUrl = customBaseUrl.trim().trimEnd('/')
        if (trimmedUrl.isEmpty()) {
            kvStore.delete("$SETTING_KEY_PREFIX$BASE_URL_SETTING_KEY")
        } else {
            require(isHttpOrHttpsUrl(trimmedUrl)) { "主站地址必须以 http:// 或 https:// 开头" }
            val host = runCatching { URI(trimmedUrl).host?.trim()?.lowercase() }.getOrNull()
            require(!host.isNullOrEmpty()) { "主站地址缺少有效域名：$trimmedUrl" }
            kvStore.set("$SETTING_KEY_PREFIX$BASE_URL_SETTING_KEY", JsonPrimitive(trimmedUrl))
        }
        val schemaByKey = manifest.settingsSchema.associateBy { it.key }
        for ((k, rawVal) in values) {
            if (k == BASE_URL_SETTING_KEY) continue
            val field = schemaByKey[k] ?: continue
            val storageKey = "$SETTING_KEY_PREFIX$k"
            when (field.type) {
                PluginSettingType.SWITCH -> {
                    val flag = rawVal.trim().equals("true", ignoreCase = true)
                    kvStore.set(storageKey, JsonPrimitive(flag))
                }
                PluginSettingType.INPUT, PluginSettingType.SELECT -> {
                    val trimmed = rawVal.trim()
                    if (trimmed.isEmpty()) {
                        kvStore.delete(storageKey)
                    } else {
                        kvStore.set(storageKey, JsonPrimitive(trimmed))
                    }
                }
                PluginSettingType.MULTI_SELECT -> {
                    val items = rawVal.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    if (items.isEmpty()) {
                        kvStore.delete(storageKey)
                    } else {
                        kvStore.set(
                            storageKey,
                            buildJsonArray { items.forEach { add(JsonPrimitive(it)) } },
                        )
                    }
                }
                PluginSettingType.CALLBACK -> Unit
            }
        }
        (kvStore as? FilePluginKvStore)?.flush()
    }

    /** 触发插件声明的 `settings.<key>.callback` 操作按钮。 */
    suspend fun invokeSettingCallback(settingKey: String): String? {
        val key = settingKey.trim()
        val field = manifest.settingsSchema.firstOrNull {
            it.key == key && it.type == PluginSettingType.CALLBACK
        } ?: throw IllegalArgumentException("未找到可执行配置项：$key")
        val res = executor.invoke(
            method = "invokeSettingCallback",
            args = buildJsonObject { put("key", field.key) },
        )
        (kvStore as? FilePluginKvStore)?.flush()
        return res.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** 宿主权威维护的登录态：优先读取 `__gamanga_is_logged`，未显式写入时兼容旧版 `data:*` 凭据键推断。 */
    fun isLogged(): Boolean = accountBridge.isLogged()

    /** 读取当前登录账号的脱敏展示标签（仅用于设置页展示，不含密码/令牌）。 */
    fun accountDisplayLabel(): String? = accountBridge.accountDisplayLabel()

    /** 解析当前生效的网页登录入口地址（优先自定义主站解析相对路径）。 */
    fun effectiveWebviewLoginUrl(): String? = accountBridge.effectiveWebviewLoginUrl()

    /** 解析并执行异步 SSRF 校验，返回可安全导航的网页登录 `(url, host)`。 */
    suspend fun validateWebviewLoginTarget(): Pair<String, String> = accountBridge.validateWebviewLoginTarget()

    /** 校验并返回可安全打开的插件注册页面 URL。 */
    suspend fun validateRegisterWebsiteUrl(): String = accountBridge.validateRegisterWebsiteUrl()

    internal fun isAllowedLoginCookieHost(candidateHost: String): Boolean =
        accountBridge.isAllowedLoginCookieHost(candidateHost)

    /** 账号密码登录（调用插件 `account.login(account, pwd)` 并由宿主原子标记登录态，失败时回滚 Cookie 快照）。 */
    suspend fun loginWithPassword(account: String, password: String) =
        accountBridge.loginWithPassword(account, password)

    /** Cookie 字段登录（调用插件 `account.loginWithCookies.validate(values)`，失败时回滚 Cookie 快照）。 */
    suspend fun loginWithCookies(values: List<String>) =
        accountBridge.loginWithCookies(values)

    /** 网页登录状态轮询回调（调用插件 `account.loginWithWebview.checkStatus(url, title)`）。 */
    suspend fun checkWebviewLoginStatus(url: String, title: String): Boolean =
        accountBridge.checkWebviewLoginStatus(url, title)

    /** 完成网页登录：仅接收白名单域名 Cookie 隔离回灌至插件容器并触发 `onLoginSuccess`，失败时无损回滚。 */
    suspend fun completeWebviewLoginByHost(url: String, cookiesByHost: Map<String, Map<String, String>>) =
        accountBridge.completeWebviewLoginByHost(url, cookiesByHost)

    /** 将用户在内嵌浏览器完成过盾/登录后的详细 Cookie、UA 与路由偏好同步并固化至插件隔离容器。 */
    internal suspend fun syncSessionFromBrowser(
        visitedUrls: List<String>,
        cookiesByUrl: Map<String, List<app.gamanga.desktop.core.webview.ExportedCefCookie>>,
        userAgent: String?,
        preferBrowser: Boolean = true,
    ): Boolean = executor.syncSessionFromBrowser(visitedUrls, cookiesByUrl, userAgent, preferBrowser)

    /** 若该插件声明了网页登录成功回调且刚从普通浏览器同步了有效 Cookie，则尝试刷新登录态。 */
    internal suspend fun tryCompleteLoginAfterBrowserSync() {
        val webviewCfg = manifest.accountSchema?.loginWithWebview ?: return
        if (!webviewCfg.hasOnLoginSuccess) return
        runCatching {
            executor.invoke(method = "accountWebviewOnSuccess")
            val token = kvStore.get("data:token").asStringOrNull()?.takeIf { it.isNotBlank() }
                ?: kvStore.get("data:cookie").asStringOrNull()?.takeIf { it.isNotBlank() }
                ?: kvStore.get("data:cookies").asStringOrNull()?.takeIf { it.isNotBlank() }
            if (token != null) {
                kvStore.set(PluginHostExecutor.HOST_IS_LOGGED_KEY, JsonPrimitive(true))
                kvStore.set(PluginHostExecutor.HOST_ACCOUNT_LABEL_KEY, JsonPrimitive("网页会话"))
                (kvStore as? FilePluginKvStore)?.flush()
            }
        }
    }

    /** 退出登录：调用插件 `account.logout()`、清空隔离 Cookie 容器并显式复位宿主 `isLogged = false`。 */
    suspend fun logout() = accountBridge.logout()

    override fun mangaWebUrl(sourceMangaId: String): String? {
        val base = effectiveBaseUrl()
        val idTrimmed = sourceMangaId.trim()
        if (idTrimmed.isNotEmpty()) {
            val cached = synchronized(detailWebUrlsLock) { detailWebUrls[idTrimmed] }
            cached?.takeIf { isHttpOrHttpsUrl(it) && !isPluginScriptUrl(it) }?.let { return it }
        }
        val template = manifest.mangaUrlTemplate?.takeIf { it.isNotBlank() }
        if (template != null && idTrimmed.isNotEmpty()) {
            val encoded = URLEncoder.encode(idTrimmed, StandardCharsets.UTF_8).replace("+", "%20")
            val expanded = template.replace("{id}", encoded)
            resolvePluginWebUrl(base, expanded)?.let { return it }
        }
        if (isHttpOrHttpsUrl(idTrimmed) && !isPluginScriptUrl(idTrimmed)) {
            val sanitized = PluginSandboxPolicy.sanitizeUrlForUri(idTrimmed)
            if (isHttpOrHttpsUrl(sanitized)) return sanitized
        }
        return base.takeIf { isHttpOrHttpsUrl(it) }
    }

    override fun searchWebUrl(keyword: String): String? {
        val base = effectiveBaseUrl()
        val kw = keyword.trim()
        val template = manifest.searchUrlTemplate?.takeIf { it.isNotBlank() }
        if (template != null && kw.isNotEmpty()) {
            val encoded = URLEncoder.encode(kw, StandardCharsets.UTF_8).replace("+", "%20")
            val expanded = template.replace("{keyword}", encoded)
            resolvePluginWebUrl(base, expanded)?.let { return it }
        }
        return base.takeIf { isHttpOrHttpsUrl(it) }
    }

    override fun loginWebUrl(): String? {
        val base = effectiveBaseUrl()
        val explicit = manifest.loginUrl?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            resolvePluginWebUrl(base, explicit)?.let { return it }
        }
        effectiveWebviewLoginUrl()?.let { return it }
        if (manifest.hasAccount) {
            return base.takeIf { isHttpOrHttpsUrl(it) }
        }
        return null
    }

    override suspend fun thumbnailHeaders(coverUrl: String): Map<String, String> =
        thumbnailConfig(coverUrl).headers

    override suspend fun thumbnailConfig(coverUrl: String): app.gamanga.desktop.source.ThumbnailLoadConfig {
        if (!manifest.hasThumbnailLoad || !isHttpOrHttpsUrl(coverUrl)) {
            return app.gamanga.desktop.source.ThumbnailLoadConfig()
        }
        return try {
            val raw = executor.invoke(
                method = "onThumbnailLoad",
                args = buildJsonObject {
                    put("url", coverUrl)
                },
                timeoutMs = THUMBNAIL_LOAD_TIMEOUT_MS,
            ) as? JsonObject ?: return app.gamanga.desktop.source.ThumbnailLoadConfig()
            val overrideUrl = raw["url"].asStringOrNull()
                ?.let { PluginSandboxPolicy.resolveAndSanitizeMediaUrl(it, effectiveBaseUrl()) }
            val effectiveUrl = overrideUrl ?: coverUrl
            // CONSTRAINT: Venera spec ignores modifyImage on onThumbnailLoad; only onResponse applies to thumbnails.
            imagePipeline.registerImageTransformIfNeeded(
                finalUrl = effectiveUrl,
                cfg = raw,
                baseUrl = effectiveBaseUrl(),
                allowModifyImage = false,
            )
            val headers = PluginImagePipeline.sanitizePluginHeaders(extractStringMap(raw["headers"].asObjectOrNull()))
            app.gamanga.desktop.source.ThumbnailLoadConfig(
                url = overrideUrl,
                headers = headers,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            app.gamanga.desktop.source.ThumbnailLoadConfig()
        }
    }

    override suspend fun search(keyword: String, page: Int, pageSize: Int): List<SourceManga> =
        searchPage(keyword, page = page, pageSize = pageSize).items

    override suspend fun searchPage(
        keyword: String,
        page: Int,
        pageSize: Int,
        options: List<List<String>>,
        nextCursor: String?,
    ): SourceSearchPage {
        if (!manifest.hasSearch) return SourceSearchPage(emptyList())
        val currentPage = (page + 1).coerceAtLeast(1)
        val raw = executor.invoke(
            method = "search",
            args = buildJsonObject {
                put("keyword", keyword)
                put("page", currentPage)
                put("pageSize", pageSize.coerceAtLeast(1))
                if (options.isNotEmpty()) {
                    val schema = manifest.searchOptions
                    val count = maxOf(options.size, schema.size)
                    put(
                        "options",
                        buildJsonArray {
                            for (idx in 0 until count) {
                                val schemaItem = schema.getOrNull(idx)
                                val values = options.getOrNull(idx) ?: schemaItem?.defaultValues.orEmpty()
                                if (schemaItem?.type == SourceSearchOptionType.MULTI_SELECT) {
                                    add(
                                        buildJsonArray {
                                            values.forEach { v -> add(JsonPrimitive(v)) }
                                        },
                                    )
                                } else {
                                    add(JsonPrimitive(values.firstOrNull().orEmpty()))
                                }
                            }
                        },
                    )
                }
                if (!nextCursor.isNullOrBlank()) {
                    put("next", nextCursor)
                }
            },
        )
        val comicsArray = when (raw) {
            is JsonArray -> raw
            is JsonObject -> raw["comics"].asArrayOrNull() ?: raw["data"].asArrayOrNull() ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        val items = comicsArray.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            parseSourceManga(obj)
        }
        val rawObj = raw as? JsonObject
        val nextToken = rawObj?.get("next").asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val maxPage = rawObj?.get("maxPage").asIntOrNull()
        val hasMore = when {
            nextToken != null -> true
            manifest.hasSearchLoadNext -> false
            maxPage != null -> currentPage < maxPage
            else -> false
        }
        return SourceSearchPage(
            items = items,
            hasMore = hasMore,
            nextCursor = nextToken,
        )
    }

    override suspend fun loadDiscoverTab(
        tabId: String,
        page: Int,
        nextCursor: String?,
        filters: Map<String, String>,
    ): SourceDiscoverPage {
        if (!manifest.discoverSchema.isAvailable) return SourceDiscoverPage()
        val currentPage = page.coerceAtLeast(1)
        val raw = executor.invoke(
            method = "discoverLoad",
            args = buildJsonObject {
                put("tabId", tabId)
                put("page", currentPage)
                if (!nextCursor.isNullOrBlank()) {
                    put("next", nextCursor)
                }
                if (filters.isNotEmpty()) {
                    put(
                        "filters",
                        buildJsonObject {
                            filters.forEach { (k, v) -> put(k, v) }
                        },
                    )
                }
            },
        ) as? JsonObject ?: return SourceDiscoverPage()

        val seenSectionIds = HashSet<String>()
        val sections = raw["sections"].asArrayOrNull().orEmpty().mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val comics = obj["comics"].asArrayOrNull().orEmpty().mapNotNull { c ->
                (c as? JsonObject)?.let(::parseSourceManga)
            }
            if (comics.isEmpty()) return@mapIndexedNotNull null
            val layoutStr = obj["layout"].asStringOrNull()?.trim()?.lowercase().orEmpty()
            val layout = when (layoutStr) {
                "featured" -> DiscoverSectionLayout.FEATURED
                "grid" -> DiscoverSectionLayout.GRID
                else -> DiscoverSectionLayout.ROW
            }
            val rawSectionId = obj["id"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "sec_p${currentPage}_$idx"
            val sectionId = if (seenSectionIds.add(rawSectionId)) rawSectionId else "${rawSectionId}_$idx"
            SourceDiscoverSection(
                id = sectionId,
                title = obj["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "精选",
                subtitle = obj["subtitle"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                layout = layout,
                comics = comics,
                moreCategory = obj["moreCategory"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                moreCategoryParam = obj["moreCategoryParam"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                moreSearchKeyword = obj["moreSearchKeyword"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        val comics = raw["comics"].asArrayOrNull().orEmpty().mapNotNull { c ->
            (c as? JsonObject)?.let(::parseSourceManga)
        }
        val nextToken = raw["next"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val maxPage = raw["maxPage"].asIntOrNull()
        val hasMore = raw["hasMore"].asBooleanOrNull()
            ?: (nextToken != null || (maxPage != null && currentPage < maxPage))
        return SourceDiscoverPage(
            sections = sections,
            comics = comics,
            hasMore = hasMore,
            nextCursor = nextToken,
            maxPage = maxPage,
        )
    }

    override suspend fun loadCategoryComics(
        category: String,
        param: String?,
        options: List<String>,
        page: Int,
    ): SourceSearchPage {
        val catSchema = manifest.discoverSchema.category ?: return SourceSearchPage(emptyList())
        if (catSchema.parts.isEmpty()) return SourceSearchPage(emptyList())
        val currentPage = page.coerceAtLeast(1)
        val raw = executor.invoke(
            method = "categoryLoad",
            args = buildJsonObject {
                put("category", category)
                if (param != null) put("param", param)
                put(
                    "options",
                    buildJsonArray {
                        options.forEach { add(JsonPrimitive(it)) }
                    },
                )
                put("page", currentPage)
            },
        ) as? JsonObject ?: return SourceSearchPage(emptyList())
        val items = raw["comics"].asArrayOrNull().orEmpty().mapNotNull { c ->
            (c as? JsonObject)?.let(::parseSourceManga)
        }
        val nextToken = raw["next"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val maxPage = raw["maxPage"].asIntOrNull()
        val hasMore = raw["hasMore"].asBooleanOrNull()
            ?: (nextToken != null || (maxPage != null && currentPage < maxPage))
        return SourceSearchPage(items = items, hasMore = hasMore, nextCursor = nextToken)
    }

    override suspend fun loadRankingComics(
        option: String,
        page: Int,
    ): SourceSearchPage {
        val catSchema = manifest.discoverSchema.category ?: return SourceSearchPage(emptyList())
        if (catSchema.rankingOptions.isEmpty()) return SourceSearchPage(emptyList())
        val currentPage = page.coerceAtLeast(1)
        val raw = executor.invoke(
            method = "rankingLoad",
            args = buildJsonObject {
                put("option", option)
                put("page", currentPage)
            },
        ) as? JsonObject ?: return SourceSearchPage(emptyList())
        val items = raw["comics"].asArrayOrNull().orEmpty().mapNotNull { c ->
            (c as? JsonObject)?.let(::parseSourceManga)
        }
        val nextToken = raw["next"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val maxPage = raw["maxPage"].asIntOrNull()
        val hasMore = raw["hasMore"].asBooleanOrNull()
            ?: (nextToken != null || (maxPage != null && currentPage < maxPage))
        return SourceSearchPage(items = items, hasMore = hasMore, nextCursor = nextToken)
    }

    override suspend fun detail(mangaId: String): SourceManga? = loadDetails(mangaId).manga

    override suspend fun chapters(mangaId: String): List<SourceChapter> = loadDetails(mangaId).chapters

    override suspend fun loadDetails(mangaId: String, forceRefresh: Boolean): SourceDetails {
        if (!manifest.hasComic) return SourceDetails(manga = null, chapters = emptyList())
        val visitedHtmlUrls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val idKey = mangaId.trim()
        val raw = try {
            executor.invoke(
                method = "loadInfo",
                args = buildJsonObject {
                    put("id", mangaId)
                    put("forceRefresh", forceRefresh)
                },
                onHttpPageVisited = { visitedUrl, _ ->
                    synchronized(visitedHtmlUrls) {
                        if (visitedHtmlUrls.size < 8) {
                            visitedHtmlUrls.add(visitedUrl)
                        }
                    }
                },
            )
        } finally {
            // CONSTRAINT: 即使 loadInfo 因站点白屏/风控/解析失败抛异常，也必须保留本次已访问的详情页 URL，
            // 确保详情页点击内置浏览器图标能直达真实漫画详情页而非回退到首页。
            if (idKey.isNotEmpty()) {
                val visitedSnapshot = synchronized(visitedHtmlUrls) { visitedHtmlUrls.toList() }
                val fallbackDetailUrl = resolveDetailWebUrl(
                    baseUrl = effectiveBaseUrl(),
                    explicitUrl = "",
                    mangaId = idKey,
                    visitedHtmlUrls = visitedSnapshot,
                )
                if (fallbackDetailUrl != null) {
                    recordDetailWebUrl(idKey, fallbackDetailUrl, overwrite = false)
                }
            }
        }
        val obj = raw as? JsonObject ?: return SourceDetails(manga = null, chapters = emptyList())
        val rawDetailUrl = obj["url"].asStringOrNull()?.trim().orEmpty()
        if (idKey.isNotEmpty()) {
            val visitedSnapshot = synchronized(visitedHtmlUrls) { visitedHtmlUrls.toList() }
            val resolvedDetailUrl = resolveDetailWebUrl(
                baseUrl = effectiveBaseUrl(),
                explicitUrl = rawDetailUrl,
                mangaId = idKey,
                visitedHtmlUrls = visitedSnapshot,
            )
            if (resolvedDetailUrl != null) {
                recordDetailWebUrl(idKey, resolvedDetailUrl, overwrite = true)
            }
        }
        val manga = parseSourceManga(obj, fallbackId = mangaId)
        val chapters = parseChapters(mangaId, obj["chapters"])
        return SourceDetails(
            manga = manga,
            chapters = chapters,
            chaptersComplete = chapters.isNotEmpty(),
        )
    }

    override suspend fun pages(chapterId: String): List<PageImage> {
        if (!manifest.hasEp) return emptyList()
        val (comicId, epId) = splitChapterId(chapterId)
        val visitedHtmlUrls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val raw = try {
            executor.invoke(
                method = "loadEp",
                args = buildJsonObject {
                    put("comicId", comicId)
                    if (epId == SINGLE_CHAPTER_EP_ID) {
                        put("epId", kotlinx.serialization.json.JsonNull)
                    } else {
                        put("epId", epId)
                    }
                },
                onHttpPageVisited = { visitedUrl, _ ->
                    synchronized(visitedHtmlUrls) {
                        if (visitedHtmlUrls.size < 8) {
                            visitedHtmlUrls.add(visitedUrl)
                        }
                    }
                },
            )
        } finally {
            // CONSTRAINT: 若从书架/历史直达阅读器且尚未缓存详情页 URL，则保留章节拉取时访问的非首页地址作为兜底，
            // 但使用 overwrite=false 避免覆盖已有真实详情页 URL。
            val comicKey = comicId.trim()
            if (comicKey.isNotEmpty()) {
                val visitedSnapshot = synchronized(visitedHtmlUrls) { visitedHtmlUrls.toList() }
                val fallbackUrl = resolveDetailWebUrl(
                    baseUrl = effectiveBaseUrl(),
                    explicitUrl = "",
                    mangaId = comicKey,
                    visitedHtmlUrls = visitedSnapshot,
                )
                if (fallbackUrl != null) {
                    recordDetailWebUrl(comicKey, fallbackUrl, overwrite = false)
                }
            }
        }
        val imagesArray = when (raw) {
            is JsonArray -> raw
            is JsonObject -> raw["images"].asArrayOrNull() ?: raw["data"].asArrayOrNull() ?: JsonArray(emptyList())
            else -> JsonArray(emptyList())
        }
        data class ParsedImageEntry(
            val safeUrl: String,
            val headers: Map<String, String>,
            val referer: String?,
            val width: Int = 0,
            val height: Int = 0,
        )
        val baseUrl = effectiveBaseUrl()
        val parsed = mutableListOf<ParsedImageEntry>()
        for (el in imagesArray) {
            val rawUrl = when (el) {
                is JsonObject -> el["url"].asStringOrNull()
                else -> el.asStringOrNull()
            }
            val safeUrl = PluginSandboxPolicy.resolveAndSanitizeMediaUrl(rawUrl, baseUrl) ?: continue
            val headers = if (el is JsonObject) {
                extractStringMap(el["headers"].asObjectOrNull())
            } else {
                emptyMap()
            }
            val referer = if (el is JsonObject) {
                el["referer"].asStringOrNull()
            } else {
                null
            }
            val rawW = if (el is JsonObject) el["width"].asIntOrNull() else null
            val rawH = if (el is JsonObject) el["height"].asIntOrNull() else null
            val validDims = rawW != null && rawH != null && rawW in 1..65536 && rawH in 1..65536
            parsed.add(
                ParsedImageEntry(
                    safeUrl = safeUrl,
                    headers = headers,
                    referer = referer,
                    width = if (validDims) rawW else 0,
                    height = if (validDims) rawH else 0,
                ),
            )
        }
        if (parsed.isEmpty()) {
            val externalUrl = (raw as? JsonObject)?.let { obj ->
                obj["externalUrl"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: obj["url"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            }
            if (externalUrl != null) {
                throw PluginExecutionException("该章节为外链章节，请使用浏览器打开查看")
            }
            if (imagesArray.isEmpty()) {
                throw PluginExecutionException("该章节暂无可读取的图片页面")
            }
            return emptyList()
        }

        val configsByIndex: List<JsonObject?> = if (manifest.hasImageLoad) {
            val allConfigs = ArrayList<JsonObject?>(parsed.size)
            for (chunk in parsed.chunked(IMAGE_LOAD_BATCH_SIZE)) {
                val batchRes = runCatching {
                    executor.invoke(
                        method = "onImageLoadBatch",
                        args = buildJsonObject {
                            put(
                                "urls",
                                buildJsonArray {
                                    for (item in chunk) {
                                        add(kotlinx.serialization.json.JsonPrimitive(item.safeUrl))
                                    }
                                },
                            )
                            put("comicId", comicId)
                            if (epId == SINGLE_CHAPTER_EP_ID) {
                                put("epId", kotlinx.serialization.json.JsonNull)
                            } else {
                                put("epId", epId)
                            }
                        },
                    ) as? JsonArray
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    AppLog.w("Plugin", "[$id] onImageLoadBatch 失败，已降级为原图地址：${err.message}")
                }.getOrNull()
                for (i in chunk.indices) {
                    allConfigs.add(batchRes?.getOrNull(i) as? JsonObject)
                }
            }
            allConfigs
        } else {
            emptyList()
        }

        val result = ArrayList<PageImage>(parsed.size)
        for (i in parsed.indices) {
            val item = parsed[i]
            var finalUrl = item.safeUrl
            var headers = item.headers
            var referer = item.referer

            val cfg = configsByIndex.getOrNull(i)
            if (cfg != null) {
                val overrideUrl = cfg["url"].asStringOrNull()
                if (!overrideUrl.isNullOrBlank()) {
                    val sanitizedOverride = PluginSandboxPolicy.resolveAndSanitizeMediaUrl(overrideUrl, baseUrl)
                    if (sanitizedOverride != null) {
                        finalUrl = sanitizedOverride
                    } else {
                        AppLog.w("Plugin", "[$id] onImageLoad returned invalid override url, falling back to original image url")
                    }
                }
                val extraHeaders = extractStringMap(cfg["headers"].asObjectOrNull())
                if (extraHeaders.isNotEmpty()) {
                    headers = headers + extraHeaders
                }
                if (referer == null) {
                    referer = headers.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
                }
                imagePipeline.registerImageTransformIfNeeded(
                    finalUrl = finalUrl,
                    cfg = cfg,
                    baseUrl = baseUrl,
                )
            }

            result.add(
                PageImage(
                    url = finalUrl,
                    referer = referer,
                    headers = headers,
                    width = item.width,
                    height = item.height,
                    mediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
                ),
            )
        }
        return result
    }

    override fun close() {
        imagePipeline.clearOwner()
        BrowserNavPacerRegistry.remove(id)
        runCatching { (kvStore as? FilePluginKvStore)?.flush() }
        executor.close()
    }

    private fun parseSourceManga(obj: JsonObject, fallbackId: String? = null): SourceManga? {
        val idVal = obj["id"].asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: fallbackId?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val title = obj["title"].asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val coverUrl = PluginSandboxPolicy.resolveAndSanitizeMediaUrl(
            obj["cover"].asStringOrNull(),
            effectiveBaseUrl(),
        )
        val author = obj["author"].asStringOrNull()?.takeIf { it.isNotBlank() }
            ?: obj["subTitle"].asStringOrNull()?.takeIf { it.isNotBlank() }
            ?: obj["subtitle"].asStringOrNull()?.takeIf { it.isNotBlank() }
            ?: extractAuthorFromTags(obj["tags"])
        val description = obj["description"].asStringOrNull()
        val status = obj["status"].asStringOrNull()
        val tags = parseTags(obj["tags"])
        return SourceManga(
            sourceId = idVal,
            title = title,
            coverUrl = coverUrl,
            author = author?.takeIf { it.isNotBlank() },
            status = status?.takeIf { it.isNotBlank() },
            description = description?.takeIf { it.isNotBlank() },
            tags = tags,
        )
    }

    private fun extractAuthorFromTags(el: JsonElement?): String? {
        val obj = el as? JsonObject ?: return null
        val entry = obj.entries.firstOrNull { (k, _) ->
            val lower = k.trim().lowercase()
            lower == "作者" || lower == "author" || lower == "authors" || lower == "artist"
        } ?: return null
        return (entry.value as? JsonArray)
            ?.mapNotNull { it.asStringOrNull()?.trim()?.takeIf(String::isNotEmpty) }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(" / ")
    }

    private fun parseTags(el: JsonElement?): List<String> = when (el) {
        is JsonArray -> el.mapNotNull { it.asStringOrNull()?.trim()?.takeIf(String::isNotEmpty) }
        is JsonObject -> {
            val entries = extractOrderedEntries(el).orEmpty()
            entries.flatMap { (_, group) ->
                (group as? JsonArray)?.mapNotNull {
                    it.asStringOrNull()?.trim()?.takeIf(String::isNotEmpty)
                }.orEmpty()
            }
        }
        else -> emptyList()
    }.distinct()

    private fun parseChapters(mangaId: String, el: JsonElement?): List<SourceChapter> {
        // CONSTRAINT: Per Venera spec, chapters == null (or absent) denotes a single-chapter
        // / unchaptered comic whose loadEp(comicId, null) expects a null epId.
        if (el == null || el is kotlinx.serialization.json.JsonNull) {
            val cls = chapterKindWithSourceOf("全一话")
            return listOf(
                SourceChapter(
                    id = encodeChapterId(mangaId, SINGLE_CHAPTER_EP_ID),
                    name = "全一话",
                    index = 0,
                    kind = cls.kind,
                    kindSource = cls.source,
                ),
            )
        }
        val out = mutableListOf<SourceChapter>()
        var idx = 0
        when (el) {
            is JsonObject -> {
                val outerEntries = extractOrderedEntries(el).orEmpty()
                for ((k, v) in outerEntries) {
                    val innerEntries = extractOrderedEntries(v)
                    if (innerEntries != null) {
                        val groupKind = inferPluginGroupKind(k)
                        val groupLabel = k.trim().takeIf { it.isNotEmpty() && groupKind == ChapterKind.UNKNOWN && !isDefaultGroupName(it) }
                        // Venera 多卷/分组格式（普通对象或序列化后的 Map）：{ "单行本": { "ep1": "第1卷" } }
                        for ((epId, epTitleEl) in innerEntries) {
                            val title = epTitleEl.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: epId
                            val (kind, kindSource) = resolvePluginChapterKind(title, groupKind)
                            out.add(
                                SourceChapter(
                                    id = encodeChapterId(mangaId, epId),
                                    name = title,
                                    index = idx++,
                                    kind = kind,
                                    kindSource = kindSource,
                                    group = groupLabel,
                                ),
                            )
                        }
                    } else {
                        val title = v.asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: k
                        val cls = chapterKindWithSourceOf(title)
                        out.add(
                            SourceChapter(
                                id = encodeChapterId(mangaId, k),
                                name = title,
                                index = idx++,
                                kind = cls.kind,
                                kindSource = cls.source,
                            ),
                        )
                    }
                }
            }
            is JsonArray -> {
                for (item in el) {
                    val obj = item as? JsonObject ?: continue
                    val nested = obj["chapters"].asArrayOrNull()
                    if (nested != null) {
                        val groupName = obj["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                            ?: obj["name"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                            ?: ""
                        val groupKind = inferPluginGroupKind(groupName)
                        val groupLabel = groupName.takeIf { it.isNotEmpty() && groupKind == ChapterKind.UNKNOWN && !isDefaultGroupName(it) }
                        for (child in nested) {
                            val cObj = child as? JsonObject ?: continue
                            val epId = cObj["id"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                            val title = cObj["name"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                                ?: cObj["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                                ?: epId
                            val (kind, kindSource) = resolvePluginChapterKind(title, groupKind)
                            out.add(
                                SourceChapter(
                                    id = encodeChapterId(mangaId, epId),
                                    name = title,
                                    index = idx++,
                                    kind = kind,
                                    kindSource = kindSource,
                                    group = groupLabel,
                                ),
                            )
                        }
                        continue
                    }
                    val epId = obj["id"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val title = obj["name"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: obj["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        ?: epId
                    val rawGroup = obj["group"].asStringOrNull()?.trim().orEmpty()
                    val groupKind = inferPluginGroupKind(rawGroup)
                    val groupLabel = rawGroup.takeIf { it.isNotEmpty() && groupKind == ChapterKind.UNKNOWN && !isDefaultGroupName(it) }
                    val (kind, kindSource) = resolvePluginChapterKind(title, groupKind)
                    out.add(
                        SourceChapter(
                            id = encodeChapterId(mangaId, epId),
                            name = title,
                            index = idx++,
                            kind = kind,
                            kindSource = kindSource,
                            group = groupLabel,
                        ),
                    )
                }
            }
            else -> Unit
        }
        return out
    }

    companion object {
        private const val CHAPTER_ID_SEP = "::"
        internal const val SINGLE_CHAPTER_EP_ID = "__gamanga_single_ep__"
        private const val IMAGE_LOAD_BATCH_SIZE = 128
        private const val THUMBNAIL_LOAD_TIMEOUT_MS = 2_500L
        private const val MAX_CACHED_DETAIL_WEB_URLS = 512
        private const val MAX_PERSISTED_DETAIL_WEB_URLS = 256
        private const val MAX_PERSISTED_DETAIL_WEB_URLS_BYTES = 48 * 1024
        private const val HOST_DETAIL_WEB_URLS_KEY = "__gamanga_host_detail_web_urls"
        private const val LEGACY_DETAIL_WEB_URLS_KEY = "__gamanga_detail_web_urls"
        const val BASE_URL_SETTING_KEY = "baseUrl"
        private const val SETTING_KEY_PREFIX = "setting:"
        private val json = Json { ignoreUnknownKeys = true }

        /** 调用原生 Rust 像素块重排实现图片反混淆（如漫画分片拼图还原）。 */
        fun applyImageDescramble(rgba: ByteArray, width: Int, height: Int, opsJson: String): ByteArray =
            NativePluginBridge.rearrangeRgba(rgba, width, height, opsJson)

        private fun escapeChapterPart(part: String): String =
            part.replace("%", "%25").replace(":", "%3A")

        private fun unescapeChapterPart(part: String): String =
            part.replace("%3A", ":").replace("%25", "%")

        fun encodeChapterId(comicId: String, epId: String): String {
            val v2Prefix = "v2$CHAPTER_ID_SEP"
            if (comicId.isEmpty() && epId.startsWith(v2Prefix) && epId.indexOf(CHAPTER_ID_SEP, v2Prefix.length) >= 0) {
                return epId
            }
            return if (
                comicId.contains(CHAPTER_ID_SEP) ||
                comicId.contains('%') ||
                epId.contains(CHAPTER_ID_SEP) ||
                epId.contains('%') ||
                comicId == "v2"
            ) {
                "v2$CHAPTER_ID_SEP${escapeChapterPart(comicId)}$CHAPTER_ID_SEP${escapeChapterPart(epId)}"
            } else {
                "$comicId$CHAPTER_ID_SEP$epId"
            }
        }

        internal fun splitChapterId(chapterId: String): Pair<String, String> {
            val v2Prefix = "v2$CHAPTER_ID_SEP"
            if (chapterId.startsWith(v2Prefix)) {
                val rest = chapterId.substring(v2Prefix.length)
                val sep = rest.indexOf(CHAPTER_ID_SEP)
                if (sep >= 0) {
                    return unescapeChapterPart(rest.substring(0, sep)) to
                        unescapeChapterPart(rest.substring(sep + CHAPTER_ID_SEP.length))
                }
            }
            val sep = chapterId.indexOf(CHAPTER_ID_SEP)
            return if (sep > 0) {
                chapterId.substring(0, sep) to chapterId.substring(sep + CHAPTER_ID_SEP.length)
            } else {
                "" to chapterId
            }
        }

        /**
         * 加载并初始化一个 Venera 超集 JS 插件脚本。
         * 支持通过 [kvStoreProvider] 在解析出 Manifest 后延迟绑定持久化 KV，避免安装/热更新时重复加载与二次 `init()`。
         * 若脚本解析、Manifest 校验或 `init()` 失败，自动关闭底层原生句柄避免资源泄漏。
         */
        suspend fun load(
            scriptSource: String,
            filename: String = "plugin.js",
            limits: PluginSandboxLimits = PluginSandboxLimits(),
            kvStore: PluginKvStore = InMemoryPluginKvStore(),
            kvStoreProvider: ((PluginManifest) -> PluginKvStore)? = null,
            httpExecutor: (suspend (PluginHttpRequest) -> PluginHttpResponse)? = null,
            browserBackend: PluginBrowserBackend = JcefPluginBrowserBackend,
            handleFactory: () -> NativePluginHandle = { NativePluginBridge.createHandle() },
        ): JsPluginSourceAdapter {
            val handle = handleFactory()
            try {
                val evalRaw = handle.loadScript(scriptSource, filename)
                val evalObj = json.parseToJsonElement(evalRaw).asObjectOrNull()
                    ?: throw PluginExecutionException("Plugin eval returned non-object JSON")
                if (evalObj["ok"].asBooleanOrNull() != true) {
                    val err = evalObj["error"].asStringOrNull() ?: "Plugin eval failed"
                    throw PluginExecutionException(err)
                }
                val manifestObj = evalObj["manifest"].asObjectOrNull()
                    ?: throw PluginExecutionException("Plugin script did not register a ComicSource manifest")
                val manifest = parseManifest(manifestObj, allowLoopbackForTest = limits.allowLoopbackForTest)
                val sourceId = SourceId.plugin(manifest.key)
                val effectiveKvStore = kvStoreProvider?.invoke(manifest) ?: kvStore
                val executor = PluginHostExecutor(
                    sourceId = sourceId,
                    handle = handle,
                    limits = limits,
                    kvStore = effectiveKvStore,
                    httpExecutor = httpExecutor ?: { req ->
                        PluginHostExecutor.executeHostHttp(sourceId, req, limits)
                    },
                    useDefaultHttpExecutor = httpExecutor == null,
                    browserPolicy = manifest.capabilities.browser,
                    browserBackend = browserBackend,
                    browserPolicyProvider = { effectiveCapabilities(manifest, effectiveKvStore).browser },
                )
                executor.invoke("init")
                return JsPluginSourceAdapter(
                    manifest = manifest,
                    id = sourceId,
                    handle = handle,
                    executor = executor,
                    kvStore = effectiveKvStore,
                    limits = limits,
                )
            } catch (t: Throwable) {
                runCatching { handle.close() }
                throw t
            }
        }

        internal fun parseManifest(
            obj: JsonObject,
            allowLoopbackForTest: Boolean = false,
        ): PluginManifest = PluginManifestParser.parseManifest(obj, allowLoopbackForTest)

        private fun readValidBaseUrlOverride(kvStore: PluginKvStore): String? =
            PluginManifestParser.readValidBaseUrlOverride(kvStore)

        private fun effectiveCapabilities(manifest: PluginManifest, kvStore: PluginKvStore): SourceCapabilities =
            PluginManifestParser.effectiveCapabilities(manifest, kvStore)

        internal fun isPluginScriptUrl(rawUrl: String): Boolean =
            PluginManifestParser.isPluginScriptUrl(rawUrl)

        private fun resolvePluginWebUrl(baseUrl: String, candidate: String): String? =
            PluginManifestParser.resolvePluginWebUrl(baseUrl, candidate)

        internal fun resolveDetailWebUrl(
            baseUrl: String,
            explicitUrl: String,
            mangaId: String,
            visitedHtmlUrls: List<String>,
        ): String? = PluginManifestParser.resolveDetailWebUrl(baseUrl, explicitUrl, mangaId, visitedHtmlUrls)

        private fun isDefaultGroupName(name: String): Boolean =
            PluginManifestParser.isDefaultGroupName(name)

        private fun inferPluginGroupKind(groupHint: String?): ChapterKind =
            PluginManifestParser.inferPluginGroupKind(groupHint)

        private fun resolvePluginChapterKind(
            title: String,
            groupKind: ChapterKind,
        ): Pair<ChapterKind, ChapterKindSource> =
            PluginManifestParser.resolvePluginChapterKind(title, groupKind)

        private fun extractOrderedEntries(el: JsonElement?): List<Pair<String, JsonElement>>? =
            PluginManifestParser.extractOrderedEntries(el)

        private fun extractStringMap(obj: JsonObject?): Map<String, String> =
            PluginManifestParser.extractStringMap(obj)
    }
}
