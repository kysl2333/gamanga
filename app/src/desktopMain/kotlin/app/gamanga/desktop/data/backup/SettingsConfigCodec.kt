package app.gamanga.desktop.data.backup

import app.gamanga.desktop.core.AppModeSettings
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.AppMotionStore
import app.gamanga.desktop.core.AppVersion
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.core.MotionMode
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.RenderBackend
import app.gamanga.desktop.core.UpdateChecker
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.LocalOcrSettings
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.core.upscale.MangaUpscaleStore
import app.gamanga.desktop.data.AutoCleanReadDownloads
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryWatcher
import app.gamanga.desktop.data.PageDiskCache
import app.gamanga.desktop.data.ScanIgnoreRules
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.model.ReaderCropSettings
import app.gamanga.desktop.model.ReaderHudSettings
import app.gamanga.desktop.model.ReaderHudStore
import app.gamanga.desktop.model.ReaderSettings
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.ui.theme.AppAccentPalette
import app.gamanga.desktop.ui.theme.AppThemeMode
import app.gamanga.desktop.ui.theme.AppThemeStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 纯配置 JSON 导入预览/计划：区分白名单接受项与被安全策略忽略项。 */
data class SettingsImportPlan(
    val accepted: Map<String, String>,
    val skippedKeys: List<String>,
    val compatibility: BackupCompatibilityInfo = BackupCompatibility.exact(schemaVersion = SettingsConfigCodec.SCHEMA_VERSION.toLong()),
)

/** 纯配置 JSON 导入执行报告。 */
data class SettingsImportReport(
    val appliedCount: Int,
    val skippedCount: Int,
    val compatibility: BackupCompatibilityInfo = BackupCompatibility.exact(schemaVersion = SettingsConfigCodec.SCHEMA_VERSION.toLong()),
)

/** 设置页分节「恢复默认」的纯默认值映射表。 */
object SettingsSectionDefaults {
    val generalDefaults: Map<String, String> = linkedMapOf(
        LibraryRepository.PREF_CLOSE_TO_TRAY to "0",
        AppModeSettings.KEY_PURE_LOCAL_MODE to "0",
        AppModeSettings.KEY_SHOW_RECOMMEND to "1",
        AppModeSettings.KEY_SHOW_SHELF_CATEGORIES to "1",
        AppModeSettings.KEY_SHOW_FAVORITES to "1",
        AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE to "0",
        AppModeSettings.KEY_DOCK_HIDDEN_ITEMS to "",
        AppModeSettings.KEY_DOCK_ORDER to "",
        AppModeSettings.KEY_PURE_LOCAL_SHOW_HISTORY to "0",
        AppMotionStore.PREF_MOTION_MODE to MotionMode.OFF.key,
        AppThemeStore.PREF_THEME_MODE to AppThemeMode.SYSTEM.key,
        AppThemeStore.PREF_ACCENT_PALETTE to AppAccentPalette.SKY_BLUE.key,
    )

    val libraryDefaults: Map<String, String> = linkedMapOf(
        ScanIgnoreRules.PREF_SCAN_IGNORE_RULES to "",
        ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED to "1",
        LocalLibraryWatcher.PREF_ENABLED to "1",
    )

    val storageDefaults: Map<String, String> = linkedMapOf(
        PageDiskCache.PREF_MAX_MB to PageDiskCache.DEFAULT_MAX_MB.toString(),
        LibraryRepository.PREF_DOWNLOAD_CONCURRENCY to "3",
        AutoCleanReadDownloads.PREF_ENABLED to "0",
        AutoCleanReadDownloads.PREF_DAYS to AutoCleanReadDownloads.DEFAULT_DAYS.toString(),
        AutoCleanReadDownloads.PREF_INCLUDE_BOOKMARKED to "0",
    )

    val sourceNetworkDefaults: Map<String, String> = linkedMapOf(
        ChapterRefresh.PREF_MODE to ChapterRefresh.MODE_MANUAL,
        LibraryRepository.PREF_RATE_LIMIT_ENABLED to "1",
        app.gamanga.desktop.plugin.PluginManager.PREF_AUTO_CHECK_UPDATES to "1",
    )

    fun resetGeneral(repository: LibraryRepository) {
        val changedKeys = repository.setPrefsBatch(generalDefaults)
        runCatching { app.gamanga.desktop.core.MotionPrefs.setReduced(false) }
        refreshRuntimeStores(repository, changedKeys)
    }

    fun resetLibrary(repository: LibraryRepository) {
        val changedKeys = repository.setPrefsBatch(libraryDefaults)
        refreshRuntimeStores(repository, changedKeys)
    }

    fun resetStorage(repository: LibraryRepository) {
        val changedKeys = repository.setPrefsBatch(storageDefaults)
        refreshRuntimeStores(repository, changedKeys)
    }

    fun resetSourceNetwork(repository: LibraryRepository) {
        val changedKeys = repository.setPrefsBatch(sourceNetworkDefaults)
        refreshRuntimeStores(repository, changedKeys)
    }
}

/**
 * 纯配置 JSON 编解码器（仅导出/导入可跨机迁移的轻量应用偏好）。
 *
 * CONSTRAINT: 采用严格白名单 + 敏感凭据黑名单双重校验，绝不导出或导入任何
 * DPAPI 密文、API Key、WebDAV 密码、自建书库凭据、Cookie、代理地址或本机绝对路径。
 */
object SettingsConfigCodec {

    const val SCHEMA_VERSION = 1
    const val TYPE_TAG = "gamanga-settings"

    private val prettyJson = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    /** 允许跨设备迁移的纯配置键白名单。 */
    val ALLOWLIST_KEYS: Set<String> = buildSet {
        // 通用与界面
        add(LibraryRepository.PREF_CLOSE_TO_TRAY)
        add(RenderBackend.PREF_HW_ACCEL)
        add("reduceMotion")
        add(AppMotionStore.PREF_MOTION_MODE)
        add(AppThemeStore.PREF_THEME_MODE)
        add(AppThemeStore.PREF_ACCENT_PALETTE)
        add(AppModeSettings.KEY_PURE_LOCAL_MODE)
        add(AppModeSettings.KEY_SHOW_RECOMMEND)
        add(AppModeSettings.KEY_SHOW_SHELF_CATEGORIES)
        add(AppModeSettings.KEY_SHOW_FAVORITES)
        add(AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE)
        add(AppModeSettings.KEY_DOCK_HIDDEN_ITEMS)
        add(AppModeSettings.KEY_DOCK_ORDER)
        add(AppModeSettings.KEY_PURE_LOCAL_SHOW_HISTORY)
        add(UpdateChecker.PREF_AUTO_CHECK)
        // 书库与缓存参数（不含本机路径）
        add(PageDiskCache.PREF_MAX_MB)
        add(LibraryRepository.PREF_DOWNLOAD_CONCURRENCY)
        add(AutoCleanReadDownloads.PREF_ENABLED)
        add(AutoCleanReadDownloads.PREF_DAYS)
        add(AutoCleanReadDownloads.PREF_INCLUDE_BOOKMARKED)
        add(ScanIgnoreRules.PREF_SCAN_IGNORE_RULES)
        add(ScanIgnoreRules.PREF_SCAN_IGNORE_DEFAULT_ENABLED)
        add(LocalLibraryWatcher.PREF_ENABLED)
        add("browse.pinnedSources")
        add("discover.frequentChannels")
        // 源站刷新与安全限速（不含代理与 Cookie）
        add(app.gamanga.desktop.plugin.PluginManager.PREF_AUTO_CHECK_UPDATES)
        add(ChapterRefresh.PREF_MODE)
        add(LibraryRepository.PREF_RATE_LIMIT_ENABLED)
        add(BackupManager.PREF_AUTO_SYNC_ON_EXIT)
        // 阅读器全局偏好
        add(ReaderSettings.KEY_MODE)
        add(ReaderSettings.KEY_ZOOM)
        add(ReaderSettings.KEY_DIRECTION)
        add(ReaderSettings.KEY_COVER_OFFSET)
        add(ReaderSettings.KEY_DOUBLE_PAGE_GAP)
        add(ReaderSettings.KEY_ANTI_MOIRE)
        add(ReaderSettings.KEY_GUIDED_VIEW)
        add(ReaderSettings.KEY_GUIDED_DIRECTION)
        add(ReaderSettings.KEY_GUIDED_WHEEL_MODE)
        add(ReaderSettings.KEY_GUIDED_DIM_MASK)
        add(ReaderSettings.KEY_GUIDED_FULL_PAGE_FIRST)
        add(ReaderSettings.KEY_RIGHT_CLICK_ACTION)
        add(app.gamanga.desktop.model.ReaderVisualSettings.KEY_BG_PRESET)
        add(app.gamanga.desktop.model.ReaderVisualSettings.KEY_FILTER_PRESET)
        add(app.gamanga.desktop.model.ReaderVisualSettings.KEY_BRIGHTNESS)
        add(app.gamanga.desktop.model.ReaderVisualSettings.KEY_CONTRAST)
        add(app.gamanga.desktop.model.ReaderVisualSettings.KEY_AUTO_NEXT)
        add(app.gamanga.desktop.model.ReaderVisualSettings.KEY_AUTO_SCROLL_SPEED)
        add(ReaderCropSettings.KEY_CROP_MODE)
        add(ReaderCropSettings.KEY_CROP_MANUAL_H)
        add(ReaderCropSettings.KEY_CROP_MANUAL_V)
        add(ReaderCropSettings.KEY_CROP_LOCK_SIDES)
        add(ReaderCropSettings.KEY_CROP_MANUAL_TOP)
        add(ReaderCropSettings.KEY_CROP_MANUAL_BOTTOM)
        add(ReaderCropSettings.KEY_CROP_MANUAL_LEFT)
        add(ReaderCropSettings.KEY_CROP_MANUAL_RIGHT)
        add(ReaderCropSettings.KEY_CROP_LOCK_V)
        add(ReaderCropSettings.KEY_CROP_LOCK_H)
        add(ReaderCropSettings.KEY_AUTO_WEBTOON)
        add(ReaderHudSettings.KEY_SEEK_BAR)
        add(ReaderHudSettings.KEY_SEEK_THUMBNAIL)
        add(ReaderHudSettings.KEY_TOOLBAR_ORDER)
        add(ReaderHudSettings.KEY_TOOLBAR_HIDDEN)
        // AI 翻译非敏感参数（严格排除 PREF_CREDENTIAL）
        add(AiTranslateSettings.KEY_ENABLED)
        add(AiTranslateSettings.KEY_PROVIDER)
        add(AiTranslateSettings.KEY_BASE_URL)
        add(AiTranslateSettings.KEY_MODEL)
        add(AiTranslateSettings.KEY_TARGET_LANG)
        add(AiTranslateSettings.KEY_TEXT_DIRECTION)
        add(AiTranslateSettings.KEY_THINKING_ENABLED)
        add(AiTranslateSettings.KEY_REASONING_EFFORT)
        add(AiTranslateSettings.KEY_CONTINUOUS_TRANSLATE)
        add(AiTranslateSettings.KEY_TRANSLATE_TWO_PAGES)
        add(AiTranslateSettings.KEY_CUSTOM_RULES)
        add(AiTranslateSettings.KEY_GLOSSARY_IN_VISION)
        add(AiTranslateSettings.KEY_SAVED_API_PROVIDER)
        add(AiTranslateSettings.KEY_SAVED_API_BASE_URL)
        add(AiTranslateSettings.KEY_SAVED_API_MODEL)
        add(AiTranslateSettings.KEY_CUSTOM_BASE_URL)
        add(AiTranslateSettings.KEY_CUSTOM_MODEL)
        // 本地 OCR 参数
        add(LocalOcrSettings.KEY_ENABLED)
        add(LocalOcrSettings.KEY_DETECTOR_TIER)
        add(LocalOcrSettings.KEY_RECOGNIZER_TIER)
        add(LocalOcrSettings.KEY_INPAINT_ENABLED)
        add(LocalOcrSettings.KEY_DETECT_PRIORITY)
        add(LocalOcrSettings.KEY_GPU_ACCEL)
        add(LocalOcrSettings.KEY_RESIDENT)
        add(LocalOcrSettings.KEY_WARMUP)
        add(LocalOcrSettings.KEY_IDLE_MINUTES)
        add(LocalOcrSettings.KEY_MIRROR)
        // 超分辨率参数
        add(MangaUpscaleStore.PREF_PLUGIN_ENABLED)
        add(MangaUpscaleStore.PREF_ENABLED)
        add(MangaUpscaleStore.PREF_MODEL)
        add(MangaUpscaleStore.PREF_GPU)
        add(MangaUpscaleStore.PREF_MIRROR)
        // 快捷键绑定
        ShortcutAction.entries.forEach { add(it.prefKey) }
    }

    private val sensitiveKeyPrefixes = listOf(
        "cookies.",
        "webdav.",
        "proxy.",
        "source.config.",
        "local_ignored",
        "local_smb",
    )

    private val sensitiveKeyTokens = listOf(
        "credential",
        "password",
        "passwd",
        "secret",
        "token",
        "apikey",
        "api_key",
        "cookie",
        "auth",
    )

    private val sensitiveValuePrefixes = listOf(
        "dpapi:v1:",
        "sk-",
        "ttp-",
        "tp-",
        "AIza",
        "Bearer ",
    )

    private val ALLOWLIST_PREFIXES: List<String> = listOf(
        "source.download.optIn.",
    )

    /** 校验单个偏好项是否允许导出或导入（共享敏感值过滤基线，不误拦白名单内的桌面偏好）。 */
    fun isExportablePref(key: String, value: String): Boolean {
        val allowed = key in ALLOWLIST_KEYS || ALLOWLIST_PREFIXES.any { key.startsWith(it) }
        if (!allowed) return false
        if (isSensitivePrefValue(value)) return false
        val keyLower = key.lowercase()
        if (sensitiveKeyPrefixes.any { keyLower.startsWith(it) }) return false
        if (sensitiveKeyTokens.any { keyLower.contains(it) }) return false
        val trimmed = value.trim()
        if (sensitiveValuePrefixes.any { trimmed.startsWith(it, ignoreCase = false) }) return false
        return true
    }

    /** 将 prefs 映射编码为脱敏后的纯配置 JSON 字符串。 */
    fun encodeSettingsJson(
        allPrefs: Map<String, String>,
        exportedAt: Long = System.currentTimeMillis(),
    ): String {
        val safeEntries = allPrefs.entries
            .filter { (k, v) -> isExportablePref(k, v) }
            .sortedBy { it.key }
        val root = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            put("minCompatibleSchemaVersion", 1)
            put("compatBaseline", BackupCompatibility.COMPAT_BASELINE)
            put("appVersion", AppVersion.VERSION)
            put("type", TYPE_TAG)
            put("exportedAt", exportedAt)
            put("prefs", buildJsonObject {
                safeEntries.forEach { (k, v) -> put(k, v) }
            })
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    /** 解析并校验纯配置 JSON，返回可安全应用的偏好集合与忽略键列表。 */
    fun decodeSettingsJson(rawJson: String): SettingsImportPlan {
        validateJsonNestingDepth(rawJson, maxDepth = MAX_JSON_NESTING_DEPTH)
        val element = runCatching { prettyJson.parseToJsonElement(rawJson) }
            .getOrElse { throw IllegalArgumentException("配置文件不是合法的 JSON 格式") }
        val obj = element as? JsonObject
            ?: throw IllegalArgumentException("配置文件根节点必须为 JSON 对象")
        val type = obj["type"]?.jsonPrimitive?.contentOrNull
        if (type != TYPE_TAG) {
            throw IllegalArgumentException("不是有效的 Gamanga 纯配置文件（缺少 type=$TYPE_TAG）")
        }
        val schemaVersionElem = obj["schemaVersion"]
        val schemaVersion = if (schemaVersionElem != null) {
            (schemaVersionElem as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: throw IllegalArgumentException("配置文件 schemaVersion 格式无效")
        } else {
            SCHEMA_VERSION
        }
        val minCompatElem = obj["minCompatibleSchemaVersion"]
        val minCompatibleVersion = if (minCompatElem != null) {
            (minCompatElem as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: throw IllegalArgumentException("配置文件 minCompatibleSchemaVersion 格式无效")
        } else if (schemaVersion > SCHEMA_VERSION) {
            schemaVersion
        } else {
            1
        }
        if (minCompatibleVersion > SCHEMA_VERSION) {
            throw IllegalArgumentException("配置文件版本过新（v$schemaVersion），请先升级应用")
        }
        val compatBaseline = (obj["compatBaseline"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val sourceAppVersion = (obj["appVersion"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val prefsObj = obj["prefs"]?.jsonObject
            ?: throw IllegalArgumentException("配置文件缺少 prefs 字段")

        val accepted = linkedMapOf<String, String>()
        val skipped = mutableListOf<String>()
        for ((k, v) in prefsObj) {
            val str = (v as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            val tooLong = k == AiTranslateSettings.KEY_CUSTOM_RULES && (str?.length ?: 0) > 32_768
            if (str == null || tooLong || !isExportablePref(k, str)) {
                skipped += k
            } else {
                accepted[k] = str
            }
        }
        val compatibility = BackupCompatibility.evaluateSettings(
            schemaVersion = schemaVersion.toLong(),
            minCompatibleVersion = minCompatibleVersion.toLong(),
            sourceAppVersion = sourceAppVersion,
            compatBaseline = compatBaseline,
            skippedKeys = skipped,
            currentSchemaVersion = SCHEMA_VERSION.toLong(),
        )
        return SettingsImportPlan(
            accepted = accepted,
            skippedKeys = skipped,
            compatibility = compatibility,
        )
    }

    /** 从仓库导出纯配置 JSON。 */
    fun exportFromRepository(repository: LibraryRepository): String {
        repository.flushAsyncWrites()
        return encodeSettingsJson(repository.allPrefs())
    }

    /** 将纯配置 JSON 事务落库并按变更键派发运行期服务热刷新。 */
    fun importToRepository(repository: LibraryRepository, rawJson: String): SettingsImportReport {
        val plan = decodeSettingsJson(rawJson)
        val changedKeys = repository.setPrefsBatch(plan.accepted)
        if (changedKeys.isNotEmpty()) {
            repository.markSyncDataDirty()
        }
        refreshRuntimeStores(repository, changedKeys)
        return SettingsImportReport(
            appliedCount = plan.accepted.size,
            skippedCount = plan.skippedKeys.size,
            compatibility = plan.compatibility,
        )
    }
}

/**
 * 运行期配置副作用订阅项：将「偏好键匹配」与「有界重配置/重载动作」解耦，
 * 便于按变更键集合精确派发并支持单测独立校验。
 */
internal data class RuntimeConfigBinding(
    val name: String,
    val matches: (Set<String>?) -> Boolean,
    val apply: (LibraryRepository, Set<String>?) -> Unit,
)

private val APP_MODE_KEYS = setOf(
    AppModeSettings.KEY_PURE_LOCAL_MODE,
    AppModeSettings.KEY_SHOW_RECOMMEND,
    AppModeSettings.KEY_SHOW_SHELF_CATEGORIES,
    AppModeSettings.KEY_SHOW_FAVORITES,
    AppModeSettings.KEY_SEARCH_AS_SECONDARY_PAGE,
    AppModeSettings.KEY_DOCK_HIDDEN_ITEMS,
    AppModeSettings.KEY_DOCK_ORDER,
    AppModeSettings.KEY_PURE_LOCAL_SHOW_HISTORY,
)

private val APP_MOTION_KEYS = setOf(
    AppMotionStore.PREF_MOTION_MODE,
    "reduceMotion",
)

private val APP_THEME_KEYS = setOf(
    AppThemeStore.PREF_THEME_MODE,
    AppThemeStore.PREF_ACCENT_PALETTE,
)

private val READER_HUD_KEYS = setOf(
    ReaderHudSettings.KEY_SEEK_BAR,
    ReaderHudSettings.KEY_SEEK_THUMBNAIL,
    ReaderHudSettings.KEY_TOOLBAR_ORDER,
    ReaderHudSettings.KEY_TOOLBAR_HIDDEN,
)

private val SHORTCUT_KEYS: Set<String> = ShortcutAction.entries.mapTo(LinkedHashSet()) { it.prefKey }

private fun matchesAnyKey(changedKeys: Set<String>?, keys: Set<String>): Boolean =
    changedKeys == null || changedKeys.any { it in keys }

private fun matchesAnyPrefix(changedKeys: Set<String>?, prefix: String): Boolean =
    changedKeys == null || changedKeys.any { it.startsWith(prefix) }

internal val defaultRuntimeConfigBindings: List<RuntimeConfigBinding> = listOf(
    RuntimeConfigBinding(
        name = "appMode",
        matches = { matchesAnyKey(it, APP_MODE_KEYS) },
        apply = { repo, _ -> AppModeStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "appMotion",
        matches = { matchesAnyKey(it, APP_MOTION_KEYS) },
        apply = { repo, _ -> AppMotionStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "appTheme",
        matches = { matchesAnyKey(it, APP_THEME_KEYS) },
        apply = { repo, _ -> AppThemeStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "readerHud",
        matches = { matchesAnyKey(it, READER_HUD_KEYS) },
        apply = { repo, _ -> ReaderHudStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "shortcuts",
        matches = { matchesAnyKey(it, SHORTCUT_KEYS) },
        apply = { repo, _ -> ShortcutStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "aiTranslate",
        matches = { matchesAnyPrefix(it, "plugin.aiTranslate.") },
        apply = { repo, _ -> AiTranslateStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "localOcr",
        matches = { matchesAnyPrefix(it, "plugin.localOcr.") },
        apply = { repo, _ -> LocalOcrStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "mangaUpscale",
        matches = { matchesAnyPrefix(it, "upscale.") },
        apply = { repo, _ -> MangaUpscaleStore.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "pluginPaths",
        matches = { matchesAnyKey(it, setOf(PluginPaths.PREF_PLUGIN_ROOT)) },
        apply = { repo, _ -> PluginPaths.loadFrom(repo) },
    ),
    RuntimeConfigBinding(
        name = "bossKeyTray",
        matches = { matchesAnyKey(it, setOf(LibraryRepository.PREF_CLOSE_TO_TRAY)) },
        apply = { repo, _ ->
            // CONSTRAINT: 托盘初始化依赖 AWT 桌面环境，需隔离无头单测环境下可能抛出的异常。
            runCatching {
                BossKeyTray.setTrayEnabled(repo.getPref(LibraryRepository.PREF_CLOSE_TO_TRAY) == "1")
            }
        },
    ),
    RuntimeConfigBinding(
        name = "rateLimiter",
        matches = { matchesAnyKey(it, setOf(LibraryRepository.PREF_RATE_LIMIT_ENABLED)) },
        apply = { repo, _ -> RateLimiterRegistry.enabled = repo.isRateLimitEnabled() },
    ),
    RuntimeConfigBinding(
        name = "pageDiskCache",
        matches = { matchesAnyKey(it, setOf(PageDiskCache.PREF_MAX_MB)) },
        apply = { repo, _ ->
            PageDiskCache.setMaxMb(
                repo.getPref(PageDiskCache.PREF_MAX_MB)?.toIntOrNull()
                    ?: PageDiskCache.DEFAULT_MAX_MB
            )
        },
    ),
    RuntimeConfigBinding(
        name = "httpProxy",
        matches = { matchesAnyPrefix(it, "proxy.") },
        apply = { repo, _ ->
            Http.configureProxy(
                enabled = repo.getPref(LibraryRepository.PREF_PROXY_ENABLED) == "1",
                host = repo.getPref(LibraryRepository.PREF_PROXY_HOST),
                port = repo.getPref(LibraryRepository.PREF_PROXY_PORT)?.toIntOrNull() ?: 0,
                protocol = repo.getPref(LibraryRepository.PREF_PROXY_PROTOCOL) ?: "HTTP",
            )
            Http.configureSourceProxies(repo.loadSourceProxyOverrides())
        },
    ),
    RuntimeConfigBinding(
        name = "localLibraryWatcher",
        matches = { matchesAnyKey(it, LocalLibraryWatcher.WATCHED_PREF_KEYS) },
        apply = { repo, changedKeys -> LocalLibraryWatcher.reconfigureFromPrefs(repo, changedKeys) },
    ),
)

/**
 * 按变更偏好键集合派发运行期服务热刷新（changedKeys 为 null 表示全量刷新，空集合直接跳过）。
 * 返回本次实际触发的全局绑定名称列表，便于单测校验键路由与副作用解耦。
 */
internal fun applyRuntimeConfigChanges(
    repository: LibraryRepository,
    changedKeys: Set<String>? = null,
    bindings: List<RuntimeConfigBinding> = defaultRuntimeConfigBindings,
): List<String> {
    if (changedKeys != null && changedKeys.isEmpty()) return emptyList()
    val applied = ArrayList<String>(bindings.size)
    for (binding in bindings) {
        if (binding.matches(changedKeys)) {
            binding.apply(repository, changedKeys)
            applied += binding.name
        }
    }
    repository.notifyPrefsReloaded(changedKeys)
    return applied
}

/** 同步刷新运行期内存态 Store 与服务，使恢复或导入后的偏好无需重启即可生效。 */
internal fun refreshRuntimeStores(
    repository: LibraryRepository,
    changedKeys: Set<String>? = null,
) {
    applyRuntimeConfigChanges(repository, changedKeys)
}
