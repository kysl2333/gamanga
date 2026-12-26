package app.gamanga.desktop.data.backup

import app.gamanga.desktop.core.AppVersion

/** 备份与配置的跨版本兼容性状态。 */
enum class BackupCompatibilityMode {
    /** 同版本完整兼容。 */
    EXACT,

    /** 旧版备份向后兼容恢复（缺失的新模块采用默认值）。 */
    BACKWARD_COMPATIBLE,

    /** 新版备份按通用基线向前降级恢复基础模块，忽略未知扩展模块。 */
    FORWARD_COMPATIBLE_PARTIAL,

    /** 破坏性不兼容版本，拒绝恢复。 */
    INCOMPATIBLE,
}

/** 备份或配置解析后的版本兼容性诊断信息。 */
data class BackupCompatibilityInfo(
    val mode: BackupCompatibilityMode,
    val sourceAppVersion: String? = null,
    val compatBaseline: String = BackupCompatibility.COMPAT_BASELINE,
    val schemaVersion: Long = BackupManager.FORMAT_VERSION,
    val minCompatibleVersion: Long = BackupCompatibility.MIN_COMPATIBLE_FORMAT_VERSION,
    val supportedCapabilities: List<String> = emptyList(),
    val skippedCapabilities: List<String> = emptyList(),
    val missingCapabilities: List<String> = emptyList(),
    val orphanMangaCount: Int = 0,
    val orphanSources: List<String> = emptyList(),
) {
    /** 返回面向用户的简洁兼容状态说明；同版本完整兼容且无孤儿源时返回 null。 */
    fun summaryText(): String? {
        val base = when (mode) {
            BackupCompatibilityMode.EXACT -> null
            BackupCompatibilityMode.BACKWARD_COMPATIBLE -> {
                val ver = sourceAppVersion?.takeIf { it.isNotBlank() }?.let { " v$it" } ?: ""
                "旧版${ver}备份，已按 $compatBaseline 兼容基线恢复基础数据"
            }

            BackupCompatibilityMode.FORWARD_COMPATIBLE_PARTIAL -> {
                val ver = sourceAppVersion?.takeIf { it.isNotBlank() }?.let { " v$it" } ?: ""
                val skippedSuffix = if (skippedCapabilities.isNotEmpty()) {
                    val preview = skippedCapabilities.take(3).joinToString("、")
                    val ellipsis = if (skippedCapabilities.size > 3) " 等" else ""
                    "（已忽略 ${skippedCapabilities.size} 项新版扩展模块：${preview}${ellipsis}）"
                } else {
                    ""
                }
                "来自新版${ver}备份，已按 $compatBaseline 兼容基线恢复基础数据$skippedSuffix"
            }

            BackupCompatibilityMode.INCOMPATIBLE -> "备份版本不兼容，请先升级应用"
        }
        val orphanHint = if (orphanMangaCount > 0) {
            val preview = orphanSources.take(3).joinToString("、")
            val srcSuffix = if (preview.isNotEmpty()) "（$preview）" else ""
            "发现 $orphanMangaCount 部来自未安装插件源或旧版内置源的作品$srcSuffix，已保留书架与进度，可前往「扩展 → 插件源」安装对应插件或使用换源迁移"
        } else {
            null
        }
        return listOfNotNull(base, orphanHint).joinToString("；").ifEmpty { null }
    }
}

/**
 * 通用备份版本兼容性判定（以 1.5 基线为共同基础契约）。
 *
 * CONSTRAINT: 仅当 `minCompatibleVersion > currentVersion` 时硬拒绝；
 * 声明兼容基线的新版备份应允许降级恢复核心模块，避免跨版本同步或回滚直接失败。
 */
object BackupCompatibility {
    const val COMPAT_BASELINE = "1.5"
    const val MIN_COMPATIBLE_FORMAT_VERSION = 1L

    val CORE_CAPABILITIES: List<String> = listOf(
        "manga",
        "chapters",
        "progress",
        "categories",
        "bookmarks",
        "prefs",
    )

    val SUPPORTED_CAPABILITIES: List<String> = CORE_CAPABILITIES + listOf(
        "metaOverrides",
        "tags",
        "mangaTags",
        "smartCollections",
        "syncTombstones",
        "dailyReadingLogs",
        "localAggregateBooks",
        "mangaReaderPrefs",
        "readingTimes",
        "pluginEcosystem",
        "selfHostedSources",
        "webdavMounts",
    )

    /** 早期单体内置线上源 ID（V2 已剥离，导入时提示用户安装对应插件或换源）。 */
    private val LEGACY_BUILTIN_ONLINE_SOURCES: Set<String> = setOf(
        "KOMIIC",
        "GODA",
        "MANGABZ",
        "COPYMANGA",
        "MANGA_READ",
        "JM",
    )

    fun detectOrphanSources(
        snapshot: BackupSnapshot,
        installedSourceCheck: ((String) -> Boolean)? = null,
    ): Pair<Int, List<String>> {
        if (snapshot.manga.isEmpty()) return 0 to emptyList()
        val orphanIds = LinkedHashSet<String>()
        var count = 0
        for (m in snapshot.manga) {
            val raw = m.source.trim()
            if (raw.isEmpty()) continue
            val upper = raw.uppercase()
            val isBuiltinSafe = upper == "LOCAL" || upper == "KOMGA" || upper == "KAVITA" || upper == "OPDS" || upper == "WEBDAV"
            if (isBuiltinSafe) continue
            val isOrphan = when {
                installedSourceCheck != null -> !installedSourceCheck(raw)
                upper in LEGACY_BUILTIN_ONLINE_SOURCES -> true
                else -> false
            }
            if (isOrphan) {
                count += 1
                orphanIds += raw
            }
        }
        return count to orphanIds.toList()
    }

    fun exact(
        appVersion: String = AppVersion.VERSION,
        schemaVersion: Long = BackupManager.FORMAT_VERSION,
    ): BackupCompatibilityInfo = BackupCompatibilityInfo(
        mode = BackupCompatibilityMode.EXACT,
        sourceAppVersion = appVersion,
        compatBaseline = COMPAT_BASELINE,
        schemaVersion = schemaVersion,
        minCompatibleVersion = MIN_COMPATIBLE_FORMAT_VERSION,
        supportedCapabilities = CORE_CAPABILITIES,
    )

    fun evaluateSnapshot(
        snapshot: BackupSnapshot,
        currentFormatVersion: Long = BackupManager.FORMAT_VERSION,
        currentAppVersion: String = AppVersion.VERSION,
        installedSourceCheck: ((String) -> Boolean)? = null,
    ): BackupCompatibilityInfo {
        val (orphanCount, orphanSources) = detectOrphanSources(snapshot, installedSourceCheck)
        val baseline = snapshot.compatBaseline?.takeIf { it.isNotBlank() } ?: COMPAT_BASELINE
        if (snapshot.minCompatibleVersion > currentFormatVersion) {
            return BackupCompatibilityInfo(
                mode = BackupCompatibilityMode.INCOMPATIBLE,
                sourceAppVersion = snapshot.sourceAppVersion,
                compatBaseline = baseline,
                schemaVersion = snapshot.version,
                minCompatibleVersion = snapshot.minCompatibleVersion,
                orphanMangaCount = orphanCount,
                orphanSources = orphanSources,
            )
        }

        val unknownCaps = (
            snapshot.capabilities.filter { it !in SUPPORTED_CAPABILITIES } +
                snapshot.unknownExtensions.keys
            ).distinct()

        if (snapshot.version > currentFormatVersion || unknownCaps.isNotEmpty()) {
            return BackupCompatibilityInfo(
                mode = BackupCompatibilityMode.FORWARD_COMPATIBLE_PARTIAL,
                sourceAppVersion = snapshot.sourceAppVersion,
                compatBaseline = baseline,
                schemaVersion = snapshot.version,
                minCompatibleVersion = snapshot.minCompatibleVersion,
                supportedCapabilities = SUPPORTED_CAPABILITIES,
                skippedCapabilities = unknownCaps,
                orphanMangaCount = orphanCount,
                orphanSources = orphanSources,
            )
        }

        val isLegacyBaseline = snapshot.compatBaseline == null && snapshot.sourceAppVersion == null
        if (snapshot.version < currentFormatVersion || isLegacyBaseline) {
            val missing = if (snapshot.presentSections.isNotEmpty()) {
                CORE_CAPABILITIES.filter { it !in snapshot.presentSections }
            } else {
                CORE_CAPABILITIES.filter { cap ->
                    cap !in snapshot.capabilities && when (cap) {
                        "categories" -> snapshot.categories.isEmpty()
                        "bookmarks" -> snapshot.bookmarks.isEmpty()
                        else -> false
                    }
                }
            }
            val supported = CORE_CAPABILITIES.filter { it !in missing }
            return BackupCompatibilityInfo(
                mode = BackupCompatibilityMode.BACKWARD_COMPATIBLE,
                sourceAppVersion = snapshot.sourceAppVersion,
                compatBaseline = baseline,
                schemaVersion = snapshot.version,
                minCompatibleVersion = snapshot.minCompatibleVersion,
                supportedCapabilities = supported,
                missingCapabilities = missing,
                orphanMangaCount = orphanCount,
                orphanSources = orphanSources,
            )
        }

        return BackupCompatibilityInfo(
            mode = BackupCompatibilityMode.EXACT,
            sourceAppVersion = snapshot.sourceAppVersion ?: currentAppVersion,
            compatBaseline = baseline,
            schemaVersion = snapshot.version,
            minCompatibleVersion = snapshot.minCompatibleVersion,
            supportedCapabilities = SUPPORTED_CAPABILITIES,
            orphanMangaCount = orphanCount,
            orphanSources = orphanSources,
        )
    }

    fun evaluateSettings(
        schemaVersion: Long,
        minCompatibleVersion: Long,
        sourceAppVersion: String?,
        compatBaseline: String?,
        skippedKeys: List<String>,
        currentSchemaVersion: Long = SettingsConfigCodec.SCHEMA_VERSION.toLong(),
    ): BackupCompatibilityInfo {
        val baseline = compatBaseline?.takeIf { it.isNotBlank() } ?: COMPAT_BASELINE
        if (minCompatibleVersion > currentSchemaVersion) {
            return BackupCompatibilityInfo(
                mode = BackupCompatibilityMode.INCOMPATIBLE,
                sourceAppVersion = sourceAppVersion,
                compatBaseline = baseline,
                schemaVersion = schemaVersion,
                minCompatibleVersion = minCompatibleVersion,
                skippedCapabilities = skippedKeys,
            )
        }
        if (schemaVersion > currentSchemaVersion) {
            return BackupCompatibilityInfo(
                mode = BackupCompatibilityMode.FORWARD_COMPATIBLE_PARTIAL,
                sourceAppVersion = sourceAppVersion,
                compatBaseline = baseline,
                schemaVersion = schemaVersion,
                minCompatibleVersion = minCompatibleVersion,
                supportedCapabilities = listOf("prefs"),
                skippedCapabilities = skippedKeys,
            )
        }
        if (schemaVersion < currentSchemaVersion || (compatBaseline == null && sourceAppVersion == null)) {
            return BackupCompatibilityInfo(
                mode = BackupCompatibilityMode.BACKWARD_COMPATIBLE,
                sourceAppVersion = sourceAppVersion,
                compatBaseline = baseline,
                schemaVersion = schemaVersion,
                minCompatibleVersion = minCompatibleVersion,
                supportedCapabilities = listOf("prefs"),
                skippedCapabilities = skippedKeys,
            )
        }
        return BackupCompatibilityInfo(
            mode = BackupCompatibilityMode.EXACT,
            sourceAppVersion = sourceAppVersion,
            compatBaseline = baseline,
            schemaVersion = schemaVersion,
            minCompatibleVersion = minCompatibleVersion,
            supportedCapabilities = listOf("prefs"),
            skippedCapabilities = skippedKeys,
        )
    }
}
