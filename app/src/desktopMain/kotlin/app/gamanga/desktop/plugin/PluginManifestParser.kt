package app.gamanga.desktop.plugin

import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.BrowserNavPacerConfig
import app.gamanga.desktop.source.ChapterKind
import app.gamanga.desktop.source.ChapterKindSource
import app.gamanga.desktop.source.SourceBrowserPolicy
import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceCategoryOptionGroup
import app.gamanga.desktop.source.SourceCategoryPart
import app.gamanga.desktop.source.SourceDiscoverCategorySchema
import app.gamanga.desktop.source.SourceDiscoverFilter
import app.gamanga.desktop.source.SourceDiscoverFilterOption
import app.gamanga.desktop.source.SourceDiscoverSchema
import app.gamanga.desktop.source.SourceDiscoverTab
import app.gamanga.desktop.source.SourceDownloadPolicy
import app.gamanga.desktop.source.SourceRateLimitSpec
import app.gamanga.desktop.source.SourceReaderPolicy
import app.gamanga.desktop.source.SourceRefreshPolicy
import app.gamanga.desktop.source.SourceSearchChoice
import app.gamanga.desktop.source.SourceSearchOption
import app.gamanga.desktop.source.SourceSearchOptionType
import app.gamanga.desktop.source.TokenBucketPolicy
import app.gamanga.desktop.source.chapterKindWithSourceOf
import app.gamanga.desktop.source.isHttpOrHttpsUrl
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI

/**
 * 纯函数式的插件清单、能力声明、限流配置、URL 归一化与章节类型解析器。
 */
internal object PluginManifestParser {
    private const val SETTING_KEY_PREFIX = "setting:"

    private val SECOND_LEVEL_PUBLIC_SUFFIXES = setOf(
        "co", "com", "org", "net", "edu", "gov", "ac", "ne", "or", "go", "idv", "mil",
    )

    fun parseManifest(
        obj: JsonObject,
        allowLoopbackForTest: Boolean = false,
    ): PluginManifest {
        val key = obj["key"].asStringOrNull()?.trim().orEmpty()
        require(SourceId.isValidPluginKey(key)) { "插件 key 非法或为空：$key" }
        val name = obj["name"].asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: key
        val version = obj["version"].asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "1.0.0"
        val minAppVersion = obj["minAppVersion"].asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "1.0.0"
        val url = obj["url"].asStringOrNull()?.trim().orEmpty()
        val siteUrl = obj["siteUrl"].asStringOrNull()?.trim()?.trimEnd('/')
            ?.takeIf {
                PluginSandboxPolicy.isSafeExternalUrlSyntax(it, allowLoopbackForTest) &&
                    !isPluginScriptUrl(it)
            }
            ?: url.trimEnd('/').takeIf {
                PluginSandboxPolicy.isSafeExternalUrlSyntax(it, allowLoopbackForTest) &&
                    !isPluginScriptUrl(it)
            }
            ?: ""
        val hasSearch = obj["hasSearch"].asBooleanOrNull() == true
        val hasSearchLoadNext = obj["hasSearchLoadNext"].asBooleanOrNull() == true
        val hasComic = obj["hasComic"].asBooleanOrNull() == true
        val hasEp = obj["hasEp"].asBooleanOrNull() == true
        val hasImageLoad = obj["hasImageLoad"].asBooleanOrNull() == true
        val hasThumbnailLoad = obj["hasThumbnailLoad"].asBooleanOrNull() == true
        val hasExplore = obj["hasExplore"].asBooleanOrNull() == true
        val hasAccount = obj["hasAccount"].asBooleanOrNull() == true

        val capsObj = obj["capabilities"].asObjectOrNull()
        val caps = parseCapabilities(
            capsObj = capsObj,
            hasSearch = hasSearch,
            hasAccount = hasAccount,
            pluginUrl = siteUrl,
        )
        val mangaUrlTemplate = capsObj?.get("mangaUrlTemplate").asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val searchUrlTemplate = capsObj?.get("searchUrlTemplate").asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val loginUrl = capsObj?.get("loginUrl").asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val settingsSchema = parseSettingsSchema(obj["settings"].asObjectOrNull())
        val searchOptions = parseSearchOptionList(obj["searchOptionList"].asArrayOrNull())
        val accountSchema = parseAccountSchema(
            obj = obj["accountSchema"].asObjectOrNull(),
            siteUrl = siteUrl,
            allowLoopbackForTest = allowLoopbackForTest,
        )
        val discoverSchema = parseDiscoverSchema(obj["discoverSchema"].asObjectOrNull())
        return PluginManifest(
            key = key.lowercase(),
            name = name,
            version = version,
            minAppVersion = minAppVersion,
            url = url,
            siteUrl = siteUrl,
            hasSearch = hasSearch,
            hasSearchLoadNext = hasSearchLoadNext,
            hasComic = hasComic,
            hasEp = hasEp,
            hasImageLoad = hasImageLoad,
            hasExplore = hasExplore || discoverSchema.isAvailable,
            hasAccount = hasAccount,
            hasThumbnailLoad = hasThumbnailLoad,
            capabilities = caps,
            mangaUrlTemplate = mangaUrlTemplate,
            searchUrlTemplate = searchUrlTemplate,
            loginUrl = loginUrl,
            settingsSchema = settingsSchema,
            searchOptions = searchOptions,
            accountSchema = accountSchema,
            discoverSchema = discoverSchema,
        )
    }

    private fun parseDiscoverFilterOptions(arr: JsonArray?): List<SourceDiscoverFilterOption> =
        arr.orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val value = obj["value"].asStringOrNull()?.trim().orEmpty()
            val label = obj["label"].asStringOrNull()?.trim().orEmpty().ifEmpty { value }
            if (value.isEmpty() && label.isEmpty()) null
            else SourceDiscoverFilterOption(value = value, label = label)
        }

    private fun parseDiscoverFilters(arr: JsonArray?): List<SourceDiscoverFilter> =
        arr.orEmpty().mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val options = parseDiscoverFilterOptions(obj["options"].asArrayOrNull())
            if (options.isEmpty()) return@mapIndexedNotNull null
            val key = obj["key"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "filter_$idx"
            val label = obj["label"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: key
            val defaultValue = obj["defaultValue"].asStringOrNull()?.trim() ?: options.first().value
            SourceDiscoverFilter(
                key = key,
                label = label,
                options = options,
                defaultValue = defaultValue,
            )
        }

    private fun parseDiscoverSchema(obj: JsonObject?): SourceDiscoverSchema {
        if (obj == null) return SourceDiscoverSchema()
        val tabs = obj["tabs"].asArrayOrNull().orEmpty().mapNotNull { el ->
            val t = el as? JsonObject ?: return@mapNotNull null
            val id = t["id"].asStringOrNull()?.trim().orEmpty()
            if (id.isEmpty()) return@mapNotNull null
            val title = t["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "发现"
            val subtitle = t["subtitle"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            val kind = t["kind"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "venera_explore"
            val supportsPagination = t["supportsPagination"].asBooleanOrNull() == true
            val usesCursor = t["usesCursor"].asBooleanOrNull() == true
            val filters = parseDiscoverFilters(t["filters"].asArrayOrNull())
            SourceDiscoverTab(
                id = id,
                title = title,
                subtitle = subtitle,
                kind = kind,
                supportsPagination = supportsPagination,
                usesCursor = usesCursor,
                filters = filters,
            )
        }
        val catObj = obj["category"].asObjectOrNull()
        val category = catObj?.let { c ->
            val title = c["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "分类"
            val parts = c["parts"].asArrayOrNull().orEmpty().mapIndexedNotNull { idx, el ->
                val p = el as? JsonObject ?: return@mapIndexedNotNull null
                val cats = p["categories"].asArrayOrNull().orEmpty()
                    .mapNotNull { it.asStringOrNull()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                if (cats.isEmpty()) return@mapIndexedNotNull null
                val params = p["categoryParams"].asArrayOrNull().orEmpty()
                    .map { it.asStringOrNull()?.trim().orEmpty() }
                SourceCategoryPart(
                    name = p["name"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "分类 ${idx + 1}",
                    itemType = p["itemType"].asStringOrNull()?.trim()?.lowercase() ?: "category",
                    categories = cats,
                    categoryParams = params,
                )
            }
            val optionGroups = c["optionGroups"].asArrayOrNull().orEmpty().mapIndexedNotNull { idx, el ->
                val g = el as? JsonObject ?: return@mapIndexedNotNull null
                val opts = parseDiscoverFilterOptions(g["options"].asArrayOrNull())
                if (opts.isEmpty()) return@mapIndexedNotNull null
                SourceCategoryOptionGroup(
                    label = g["label"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "筛选 ${idx + 1}",
                    options = opts,
                    showWhen = g["showWhen"].asArrayOrNull().orEmpty().mapNotNull { it.asStringOrNull() },
                    notShowWhen = g["notShowWhen"].asArrayOrNull().orEmpty().mapNotNull { it.asStringOrNull() },
                )
            }
            val rankingOptions = parseDiscoverFilterOptions(c["rankingOptions"].asArrayOrNull())
            if (parts.isEmpty() && rankingOptions.isEmpty()) {
                null
            } else {
                SourceDiscoverCategorySchema(
                    title = title,
                    parts = parts,
                    optionGroups = optionGroups,
                    rankingOptions = rankingOptions,
                )
            }
        }
        return SourceDiscoverSchema(tabs = tabs, category = category)
    }

    private fun parseAccountSchema(
        obj: JsonObject?,
        siteUrl: String,
        allowLoopbackForTest: Boolean,
    ): PluginAccountSchema? {
        if (obj == null) return null
        val hasLogin = obj["hasLogin"].asBooleanOrNull() == true
        val hasLogout = obj["hasLogout"].asBooleanOrNull() == true
        val webviewObj = obj["loginWithWebview"].asObjectOrNull()
        val webviewCfg = webviewObj?.let { w ->
            val rawUrl = w["url"].asStringOrNull()?.trim().orEmpty()
            val lowerPath = rawUrl.lowercase().substringBefore('?').substringBefore('#')
            val isSafeRelative = rawUrl.startsWith("/") &&
                !rawUrl.startsWith("//") &&
                !rawUrl.contains('\\') &&
                rawUrl.none { it.code < 0x20 || it.code == 0x7F } &&
                !(lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") || lowerPath.endsWith(".cjs") || lowerPath.endsWith(".ts"))
            // CONSTRAINT: Keep relative login paths unresolved so effectiveWebviewLoginUrl tracks customBaseUrl changes.
            val safeUrl = when {
                isSafeRelative -> rawUrl
                PluginSandboxPolicy.isSafeExternalUrlSyntax(rawUrl, allowLoopbackForTest) &&
                    !isPluginScriptUrl(rawUrl) -> rawUrl
                else -> null
            }
            if (safeUrl != null) {
                PluginWebviewLoginConfig(
                    url = safeUrl,
                    hasCheckStatus = w["hasCheckStatus"].asBooleanOrNull() == true,
                    hasOnLoginSuccess = w["hasOnLoginSuccess"].asBooleanOrNull() == true,
                )
            } else {
                null
            }
        }
        val cookiesObj = obj["loginWithCookies"].asObjectOrNull()
        val cookiesCfg = cookiesObj?.let { c ->
            val fields = c["fields"].asArrayOrNull().orEmpty()
                .mapNotNull { it.asStringOrNull()?.trim()?.takeIf { f -> f.isNotEmpty() } }
                .take(16)
            val hasValidate = c["hasValidate"].asBooleanOrNull() == true
            if (fields.isNotEmpty() && hasValidate) {
                PluginCookieLoginConfig(fields = fields, hasValidate = true)
            } else {
                null
            }
        }
        val registerWebsite = obj["registerWebsite"].asStringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { resolvePluginWebUrl(siteUrl, it) }
            ?.takeIf {
                PluginSandboxPolicy.isSafeExternalUrlSyntax(it, allowLoopbackForTest) &&
                    !isPluginScriptUrl(it)
            }
        val schema = PluginAccountSchema(
            hasLogin = hasLogin,
            loginWithWebview = webviewCfg,
            loginWithCookies = cookiesCfg,
            hasLogout = hasLogout,
            registerWebsite = registerWebsite,
        )
        return schema.takeIf { it.supportsAnyLogin || it.hasLogout || it.registerWebsite != null }
    }

    private fun parseSearchOptionList(arr: JsonArray?): List<SourceSearchOption> {
        if (arr == null || arr.isEmpty()) return emptyList()
        val out = mutableListOf<SourceSearchOption>()
        for (el in arr) {
            val item = el as? JsonObject ?: continue
            val typeStr = item["type"].asStringOrNull()?.trim()?.lowercase().orEmpty()
            val type = when (typeStr) {
                "multi-select" -> SourceSearchOptionType.MULTI_SELECT
                "dropdown" -> SourceSearchOptionType.DROPDOWN
                else -> SourceSearchOptionType.SELECT
            }
            val choices = item["options"].asArrayOrNull().orEmpty().mapNotNull { optEl ->
                val raw = optEl.asStringOrNull()?.trim() ?: return@mapNotNull null
                if (raw.isEmpty()) return@mapNotNull null
                val dash = raw.lastIndexOf('-')
                if (dash >= 0) {
                    val value = raw.substring(0, dash).trim()
                    val label = raw.substring(dash + 1).trim().ifEmpty { value }
                    SourceSearchChoice(value = value, label = label)
                } else {
                    SourceSearchChoice(value = raw, label = raw)
                }
            }
            if (choices.isEmpty()) continue
            val label = item["label"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: "筛选 ${out.size + 1}"
            val defaultEl = item["default"]
            val defaults = when {
                defaultEl is JsonArray -> defaultEl.mapNotNull { it.asStringOrNull() }
                defaultEl != null -> listOfNotNull(defaultEl.asStringOrNull())
                type == SourceSearchOptionType.MULTI_SELECT -> emptyList()
                else -> listOf(choices.first().value)
            }
            out.add(
                SourceSearchOption(
                    label = label,
                    type = type,
                    choices = choices,
                    defaultValues = defaults,
                ),
            )
        }
        return out
    }

    fun readValidBaseUrlOverride(kvStore: PluginKvStore): String? {
        val raw = kvStore.get("$SETTING_KEY_PREFIX${JsPluginSourceAdapter.BASE_URL_SETTING_KEY}")
            .asStringOrNull()?.trim()?.trimEnd('/')
            ?: return null
        return raw.takeIf { isHttpOrHttpsUrl(it) }
    }

    fun effectiveCapabilities(manifest: PluginManifest, kvStore: PluginKvStore): SourceCapabilities {
        val overrideUrl = readValidBaseUrlOverride(kvStore) ?: return manifest.capabilities
        val overrideHost = runCatching { URI(overrideUrl).host?.trim()?.lowercase() }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return manifest.capabilities
        val baseCaps = manifest.capabilities
        val baseDomains = baseCaps.browser.allowedDomains
        val baseHints = baseCaps.matchDomainHints
        if (overrideHost in baseDomains && overrideHost in baseHints) return baseCaps
        return baseCaps.copy(
            matchDomainHints = baseHints + overrideHost,
            browser = baseCaps.browser.copy(
                allowedDomains = baseDomains + overrideHost,
            ),
        )
    }

    private fun parseSettingsSchema(obj: JsonObject?): List<PluginSettingField> {
        if (obj == null) return emptyList()
        val out = mutableListOf<PluginSettingField>()
        for ((rawKey, el) in obj.entries) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            val def = el as? JsonObject ?: continue
            val title = def["title"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: key
            val typeRaw = def["type"].asStringOrNull()?.trim()?.lowercase().orEmpty()
            val type = when (typeRaw) {
                "switch", "boolean", "bool" -> PluginSettingType.SWITCH
                "multi-select", "multiselect" -> PluginSettingType.MULTI_SELECT
                "select", "radio", "dropdown" -> PluginSettingType.SELECT
                "callback", "action", "button" -> PluginSettingType.CALLBACK
                else -> PluginSettingType.INPUT
            }
            val defaultValue = when (val defEl = def["default"]) {
                is JsonPrimitive -> defEl.content
                is JsonArray -> defEl.mapNotNull { (it as? JsonPrimitive)?.content }.joinToString(",")
                else -> ""
            }
            val validator = def["validator"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            val description = def["description"].asStringOrNull()?.trim()
                ?: def["help"].asStringOrNull()?.trim()
                ?: ""
            val buttonText = def["buttonText"].asStringOrNull()?.trim().orEmpty()
            val options = (def["options"] as? JsonArray)?.mapNotNull { optEl ->
                when (optEl) {
                    is JsonObject -> {
                        val value = optEl["value"].asStringOrNull()?.trim() ?: return@mapNotNull null
                        val label = optEl["text"].asStringOrNull()?.trim()
                            ?: optEl["label"].asStringOrNull()?.trim()
                            ?: value
                        PluginSettingOption(value = value, label = label)
                    }
                    is JsonPrimitive -> {
                        val s = optEl.content.trim()
                        if (s.isEmpty()) {
                            null
                        } else {
                            val dash = s.lastIndexOf('-')
                            if (dash > 0) {
                                val value = s.substring(0, dash).trim()
                                val label = s.substring(dash + 1).trim().ifEmpty { value }
                                PluginSettingOption(value = value, label = label)
                            } else {
                                PluginSettingOption(value = s, label = s)
                            }
                        }
                    }
                    else -> null
                }
            }.orEmpty()
            out.add(
                PluginSettingField(
                    key = key,
                    title = title,
                    type = type,
                    defaultValue = defaultValue,
                    options = options,
                    description = description,
                    buttonText = buttonText,
                    validator = validator,
                ),
            )
        }
        return out
    }

    fun isPluginScriptUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!isHttpOrHttpsUrl(trimmed)) return false
        val sanitized = PluginSandboxPolicy.sanitizeUrlForUri(trimmed)
        val path = runCatching { URI(sanitized).path.orEmpty() }.getOrElse { return true }
        val lower = path.lowercase()
        return lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs") || lower.endsWith(".ts")
    }

    fun resolvePluginWebUrl(baseUrl: String, candidate: String): String? {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return null
        val sanitizedCandidate = PluginSandboxPolicy.sanitizeUrlForUri(trimmed)
        if (isHttpOrHttpsUrl(sanitizedCandidate)) return sanitizedCandidate
        val base = baseUrl.trim().takeIf { isHttpOrHttpsUrl(it) } ?: return null
        val sanitizedBase = PluginSandboxPolicy.sanitizeUrlForUri(base)
        val resolved = runCatching { URI(sanitizedBase).resolve(sanitizedCandidate).toString() }.getOrNull() ?: return null
        return resolved.takeIf { isHttpOrHttpsUrl(it) }
    }

    fun resolveDetailWebUrl(
        baseUrl: String,
        explicitUrl: String,
        mangaId: String,
        visitedHtmlUrls: List<String>,
    ): String? {
        if (explicitUrl.isNotEmpty()) {
            resolvePluginWebUrl(baseUrl, explicitUrl)
                ?.takeIf { !isPluginScriptUrl(it) }
                ?.let { return it }
        }
        if (isHttpOrHttpsUrl(mangaId) && !isPluginScriptUrl(mangaId)) {
            val sanitized = PluginSandboxPolicy.sanitizeUrlForUri(mangaId)
            if (isHttpOrHttpsUrl(sanitized)) return sanitized
        }
        val candidates = visitedHtmlUrls.mapNotNull { raw ->
            val sanitized = PluginSandboxPolicy.sanitizeUrlForUri(raw.trim())
            if (!isHttpOrHttpsUrl(sanitized) || isPluginScriptUrl(sanitized) || isLikelyApiOrAjaxUrl(sanitized)) {
                null
            } else {
                sanitized
            }
        }
        if (candidates.isEmpty()) return null
        val baseDomain = registrableDomainOf(baseUrl)
        fun hasDeepPath(url: String): Boolean {
            val path = runCatching { URI(url).path.orEmpty() }.getOrNull().orEmpty()
            return path.length > 1
        }
        // CONSTRAINT: When a site baseUrl is known, restrict inferred detail URLs to the same
        // registrable domain so third-party login/ad/tracker HTML pages are never cached as the
        // manga's detail page.
        val scoped = if (baseDomain != null) {
            candidates.filter { registrableDomainOf(it) == baseDomain }
        } else {
            candidates
        }
        return scoped.firstOrNull { hasDeepPath(it) } ?: scoped.firstOrNull()
    }

    private fun isLikelyApiOrAjaxUrl(url: String): Boolean {
        val path = runCatching { URI(url).path.orEmpty().lowercase() }.getOrNull() ?: return true
        if (path.contains("/wp-json/") ||
            path.contains("/wp-admin/") ||
            path.contains("/api/") ||
            path.contains("/ajax") ||
            path.endsWith("/api")
        ) {
            return true
        }
        return path.endsWith(".json") ||
            path.endsWith(".xml") ||
            path.endsWith(".css") ||
            path.endsWith(".png") ||
            path.endsWith(".jpg") ||
            path.endsWith(".jpeg") ||
            path.endsWith(".webp") ||
            path.endsWith(".gif") ||
            path.endsWith(".svg") ||
            path.endsWith(".ico")
    }

    private fun registrableDomainOf(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (!isHttpOrHttpsUrl(trimmed)) return null
        val host = runCatching {
            URI(PluginSandboxPolicy.sanitizeUrlForUri(trimmed)).host?.trim()?.lowercase()?.trimEnd('.')
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size < 2) return host
        val tld = parts.last()
        val sld = parts[parts.size - 2]
        return if (parts.size >= 3 && tld.length == 2 && sld in SECOND_LEVEL_PUBLIC_SUFFIXES) {
            "${parts[parts.size - 3]}.$sld.$tld"
        } else {
            "$sld.$tld"
        }
    }

    fun isDefaultGroupName(name: String): Boolean {
        val n = name.trim().lowercase()
        return n.isEmpty() || n == "default" || n == "默认" || n == "默認" || n == "全部"
    }

    // CONSTRAINT: Only treat pure kind-only group labels (e.g. "单行本", "番外", "连载") as
    // ChapterKind partitions; compound labels such as "Volume 1 - EN" or "No Volume - PT-BR"
    // must remain UNKNOWN here so their distinct group tabs are preserved in DetailChapterGrid.
    fun inferPluginGroupKind(groupHint: String?): ChapterKind {
        val raw = groupHint?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return ChapterKind.UNKNOWN
        return when (raw) {
            "extra", "extras", "番外", "番外篇", "特別篇", "特别篇", "特典" -> ChapterKind.EXTRA
            "volume", "volumes", "tankobon", "单行本", "單行本", "book", "books", "卷" -> ChapterKind.VOLUME
            "chapter", "chapters", "话", "話", "连载", "連載", "正篇", "正文" -> ChapterKind.CHAPTER
            else -> ChapterKind.UNKNOWN
        }
    }

    fun resolvePluginChapterKind(
        title: String,
        groupKind: ChapterKind,
    ): Pair<ChapterKind, ChapterKindSource> {
        val byTitle = chapterKindWithSourceOf(title)
        if (groupKind == ChapterKind.UNKNOWN) return byTitle.kind to byTitle.source
        if (byTitle.kind == ChapterKind.UNKNOWN) return groupKind to ChapterKindSource.EXPLICIT
        if (byTitle.source == ChapterKindSource.INFERRED) return groupKind to ChapterKindSource.EXPLICIT
        return byTitle.kind to byTitle.source
    }

    fun parseCapabilities(
        capsObj: JsonObject?,
        hasSearch: Boolean,
        hasAccount: Boolean,
        pluginUrl: String,
    ): SourceCapabilities {
        val domainHints = buildSet {
            runCatching { URI(pluginUrl).host?.lowercase() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { add(it) }
            (capsObj?.get("matchDomainHints") as? JsonArray)?.forEach { el ->
                el.asStringOrNull()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }
        val explicitBrowserDomains = capsObj?.get("browserAllowedDomains") as? JsonArray
        val browserAllowedDomains = if (explicitBrowserDomains != null) {
            buildSet {
                explicitBrowserDomains.forEach { el ->
                    el.asStringOrNull()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
        } else {
            domainHints
        }
        val navPacerObj = capsObj?.get("navPacer") as? JsonObject
        val navPacerConfig = navPacerObj?.let { obj ->
            PluginBrowserBridge.sanitizePacerConfig(
                BrowserNavPacerConfig(
                    minIntervalMs = obj["minIntervalMs"].asLongOrNull() ?: 1_600L,
                    jitterMaxMs = obj["jitterMaxMs"].asLongOrNull() ?: 800L,
                    windowMs = obj["windowMs"].asLongOrNull() ?: 60_000L,
                    maxPerWindow = obj["maxPerWindow"].asIntOrNull() ?: 17,
                ),
            )
        }
        val strictGuard = capsObj?.get("strictGuard").asBooleanOrNull() == true
        val requiresBrowser = capsObj?.get("requiresBrowser").asBooleanOrNull() == true
        val coverRefererRequired = capsObj?.get("coverRefererRequired").asBooleanOrNull() == true
        val downloadSupported = capsObj?.get("downloadSupported").asBooleanOrNull() ?: true
        val maxParallelChapters = capsObj?.get("maxParallelChapters").asIntOrNull()
        val maxParallelPages = capsObj?.get("maxParallelPages").asIntOrNull()
        val detailCooldownMs = capsObj?.get("detailAutoRefreshCooldownMs").asLongOrNull() ?: 0L
        val compactPrefetchOnly = capsObj?.get("compactPrefetchOnly").asBooleanOrNull() == true

        val baseRateLimit = parseRateLimitSpec(capsObj?.get("rateLimit") as? JsonObject)
        val base = SourceCapabilities(
            isLocal = false,
            isSelfHosted = false,
            supportsOnlineSearch = hasSearch,
            supportsLogin = hasAccount,
            guardEnabled = strictGuard,
            coverRefererRequired = coverRefererRequired,
            matchDomainHints = domainHints,
            download = SourceDownloadPolicy(
                supported = downloadSupported,
                maxParallelChapters = maxParallelChapters,
                maxParallelPages = maxParallelPages,
            ),
            refresh = SourceRefreshPolicy(
                detailAutoRefreshCooldownMs = detailCooldownMs.coerceAtLeast(0L),
            ),
            reader = SourceReaderPolicy(
                compactPrefetchOnly = compactPrefetchOnly,
            ),
            browser = SourceBrowserPolicy(
                requiresBrowser = requiresBrowser,
                allowedDomains = browserAllowedDomains,
                navPacerConfig = navPacerConfig,
            ),
            rateLimit = baseRateLimit,
        )
        return if (strictGuard) base.withStrictGuard() else base
    }

    fun parseRateLimitSpec(obj: JsonObject?): SourceRateLimitSpec {
        val defaults = SourceCapabilities.DEFAULT_PLUGIN_RATE_LIMIT
        if (obj == null) return defaults
        fun parseBucket(el: JsonElement?, fallback: TokenBucketPolicy?): TokenBucketPolicy? {
            val b = el as? JsonObject ?: return fallback
            val cap = (b["capacity"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }?.coerceIn(1.0, 20.0)
                ?: fallback?.capacity ?: return fallback
            val refill = (b["refillPerSec"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }?.coerceIn(0.2, 10.0)
                ?: fallback?.refillPerSec ?: return fallback
            val minJ = (b["minJitterMs"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }?.toLong()?.coerceIn(0L, 2_000L)
                ?: fallback?.minJitterMs ?: 0L
            val maxJ = (b["maxJitterMs"] as? JsonPrimitive)?.content?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }?.toLong()?.coerceIn(minJ, 3_000L)
                ?: maxOf(minJ, fallback?.maxJitterMs ?: minJ)
            return TokenBucketPolicy(
                capacity = cap,
                refillPerSec = refill,
                minJitterMs = minJ,
                maxJitterMs = maxJ,
            )
        }
        return SourceRateLimitSpec(
            api = parseBucket(obj["api"], defaults.api),
            cover = parseBucket(obj["cover"], defaults.cover),
            image = parseBucket(obj["image"], defaults.image),
        )
    }

    fun extractOrderedEntries(el: JsonElement?): List<Pair<String, JsonElement>>? {
        val obj = el as? JsonObject ?: return null
        val mapArr = obj["__gamanga_map__"] as? JsonArray
        if (mapArr != null) {
            return mapArr.mapNotNull { item ->
                val pair = item as? JsonArray ?: return@mapNotNull null
                if (pair.size < 2) return@mapNotNull null
                val key = pair[0].asStringOrNull() ?: return@mapNotNull null
                key to pair[1]
            }
        }
        return obj.entries.map { it.key to it.value }
    }

    fun extractStringMap(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        return obj.entries.mapNotNull { (k, v) ->
            val value = v.asStringOrNull()
            if (k.isBlank() || value == null) null else k to value
        }.toMap()
    }
}
