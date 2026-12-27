package app.gamanga.desktop.core

import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.HttpException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.awt.Desktop
import java.io.File
import java.net.URI
import java.util.Locale

sealed interface UpdateCheckOutcome {
    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
        val releaseUrl: String,
        val checkedAt: Long,
    ) : UpdateCheckOutcome

    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releaseTitle: String,
        val summary: String,
        val releaseUrl: String,
        val publishedAt: String?,
        val checkedAt: Long,
    ) : UpdateCheckOutcome

    data class NotModified(
        val checkedAt: Long,
        val etag: String?,
    ) : UpdateCheckOutcome

    data class Failed(
        val message: String,
        val releasesUrl: String = UpdateChecker.RELEASES_PAGE_URL,
    ) : UpdateCheckOutcome
}

data class ConditionalUpdateResult(
    val outcome: UpdateCheckOutcome,
    val etag: String? = null,
)

data class BundleCompat(
    val jcefCompat: Int,
    val ortCompat: Int,
    val modelCompat: Int,
)

data class UpdatePackageEntry(
    val filename: String,
    val size: Long,
    val sha256: String,
)

data class ReleaseUpdateManifest(
    val version: String,
    val compat: BundleCompat,
    val packages: Map<String, UpdatePackageEntry>,
    val silentInstallArgs: List<String>,
)

enum class UpdatePackageTier {
    SLIM_SETUP,
    FULL_SETUP,
}

data class UpdatePackageSelection(
    val tier: UpdatePackageTier,
    val entry: UpdatePackageEntry,
    val reason: String,
)

private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")
private val INVALID_WIN_FILENAME_CHARS = Regex("[<>:\"|?*\\u0000-\\u001F]")
private val WIN_RESERVED_DEVICE_NAMES = setOf(
    "CON", "PRN", "AUX", "NUL",
    "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
    "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
)
private val ALLOWED_SILENT_INSTALL_ARGS = setOf(
    "/VERYSILENT",
    "/SUPPRESSMSGBOXES",
    "/NORESTART",
    "/CLOSEAPPLICATIONS",
    "/SP-",
    "/LAUNCHAFTERUPDATE=1",
    "/LAUNCHAFTERUPDATE=0",
)

private fun JsonObject.strictInt(key: String): Int? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim.isString) return null
    return prim.intOrNull
}

private fun JsonObject.strictLong(key: String): Long? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim.isString) return null
    return prim.longOrNull
}

private fun isSafePackageFilename(filename: String): Boolean {
    if (filename.isBlank()) return false
    if (filename.contains('/') || filename.contains('\\') || filename.contains("..")) return false
    if (INVALID_WIN_FILENAME_CHARS.containsMatchIn(filename)) return false
    if (filename.endsWith('.') || filename.endsWith(' ')) return false
    val baseName = filename.substringBefore('.').trimEnd(' ').uppercase(Locale.ROOT)
    if (baseName in WIN_RESERVED_DEVICE_NAMES) return false
    return true
}

internal fun parseBundleCompat(jsonText: String): BundleCompat? {
    val clean = jsonText.removePrefix("\uFEFF")
    val root = runCatching { Json.parseToJsonElement(clean).jsonObject }.getOrNull() ?: return null
    val jcef = root.strictInt("jcef_compat") ?: return null
    val ort = root.strictInt("ort_compat") ?: return null
    val model = root.strictInt("model_compat") ?: return null
    if (jcef <= 0 || ort <= 0 || model <= 0) return null
    return BundleCompat(jcefCompat = jcef, ortCompat = ort, modelCompat = model)
}

internal fun parseReleaseUpdateManifest(jsonText: String): ReleaseUpdateManifest? {
    val clean = jsonText.removePrefix("\uFEFF")
    val root = runCatching { Json.parseToJsonElement(clean).jsonObject }.getOrNull() ?: return null
    if (root.strictInt("schema_version") != 1) return null
    val version = root.str("version") ?: return null
    val compatObj = root["compat"] as? JsonObject ?: return null
    val jcef = compatObj.strictInt("jcef_compat") ?: return null
    val ort = compatObj.strictInt("ort_compat") ?: return null
    val model = compatObj.strictInt("model_compat") ?: return null
    if (jcef <= 0 || ort <= 0 || model <= 0) return null

    val pkgsObj = root["packages"] as? JsonObject ?: return null
    val parsedPackages = buildMap {
        for ((key, el) in pkgsObj) {
            val obj = el as? JsonObject ?: continue
            val filename = obj.str("filename") ?: continue
            if (!isSafePackageFilename(filename)) continue
            val size = obj.strictLong("size") ?: continue
            val sha256 = obj.str("sha256")?.lowercase() ?: continue
            if (size <= 0L || !SHA256_HEX_REGEX.matches(sha256)) continue
            put(key, UpdatePackageEntry(filename = filename, size = size, sha256 = sha256))
        }
    }
    if (parsedPackages.isEmpty()) return null

    // CONSTRAINT: 远端 silent_install_args 必须逐项命中本地白名单，严禁透传未知 Inno Setup 指令（如 /DIR= 或 /LOADINF=）。
    val silentArgsEl = root["silent_install_args"]
    val silentArgs = if (silentArgsEl == null || silentArgsEl is JsonNull) {
        emptyList()
    } else {
        val arr = silentArgsEl as? JsonArray ?: return null
        val validated = ArrayList<String>(arr.size)
        for (item in arr) {
            val prim = item as? JsonPrimitive ?: return null
            if (!prim.isString) return null
            val arg = prim.contentOrNull?.trim().orEmpty()
            if (arg !in ALLOWED_SILENT_INSTALL_ARGS) return null
            validated.add(arg)
        }
        validated
    }

    return ReleaseUpdateManifest(
        version = version,
        compat = BundleCompat(jcefCompat = jcef, ortCompat = ort, modelCompat = model),
        packages = parsedPackages,
        silentInstallArgs = silentArgs,
    )
}

/**
 * 为精简版与完整版统一选择最小安全安装包：
 * - 精简版安装优先使用 `slim-setup`；
 * - 完整版安装当本地 `bundle-compat.json` 与远端 `compat` 完全一致时，直接用 `slim-setup` 原地覆盖；
 * - 完整版底座版本缺失或任一兼容号升级时，自动回退 `full-setup` 防止 ABI/模型漂移。
 */
internal fun selectUpdatePackage(
    installedHasFullBundles: Boolean,
    installedCompat: BundleCompat?,
    manifest: ReleaseUpdateManifest,
): UpdatePackageSelection? {
    val slim = manifest.packages["slim-setup"]
    val full = manifest.packages["full-setup"]
    if (!installedHasFullBundles) {
        if (slim != null) {
            return UpdatePackageSelection(UpdatePackageTier.SLIM_SETUP, slim, "slim_in_place")
        }
        return full?.let { UpdatePackageSelection(UpdatePackageTier.FULL_SETUP, it, "slim_missing_fallback_full") }
    }
    if (installedCompat != null && installedCompat == manifest.compat) {
        if (slim != null) {
            return UpdatePackageSelection(UpdatePackageTier.SLIM_SETUP, slim, "full_compat_slim_overlay")
        }
        return full?.let { UpdatePackageSelection(UpdatePackageTier.FULL_SETUP, it, "slim_missing_fallback_full") }
    }
    return full?.let { UpdatePackageSelection(UpdatePackageTier.FULL_SETUP, it, "full_compat_changed_or_unknown") }
}

internal fun detectInstalledFullBundles(appDir: File): Boolean =
    File(appDir, "jcef-bundle/libcef.dll").isFile ||
        File(appDir, "plugins/translate/bin/onnxruntime.dll").isFile

internal fun readInstalledBundleCompat(appDir: File): BundleCompat? {
    val file = File(appDir, "bundle-compat.json")
    if (!file.isFile) return null
    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
    return parseBundleCompat(text)
}

/**
 * 语义化版本比较：`target > current` 返回正数，相等返回 0，`target < current` 返回负数。
 */
internal fun compareAppVersion(current: String, target: String): Int =
    SemVer.compare(current, target)

internal fun sanitizeReleaseUrl(rawUrl: String?): String {
    val candidate = rawUrl?.trim().orEmpty()
    if (candidate.isEmpty()) return UpdateChecker.RELEASES_PAGE_URL
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return UpdateChecker.RELEASES_PAGE_URL
    if (!uri.scheme.equals("https", ignoreCase = true)) return UpdateChecker.RELEASES_PAGE_URL
    if (!uri.host.equals("github.com", ignoreCase = true)) return UpdateChecker.RELEASES_PAGE_URL
    if (uri.port != -1 && uri.port != 443) return UpdateChecker.RELEASES_PAGE_URL
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
        return UpdateChecker.RELEASES_PAGE_URL
    }
    // CONSTRAINT: Java URI.normalize() 不会识别编码后的 %2e%2e，必须在 rawPath 与解码后逐段双校验防止同域路径穿越。
    val rawPath = uri.rawPath.orEmpty()
    val rawLower = rawPath.lowercase()
    if (rawPath.contains("..") || rawPath.contains('\\') ||
        rawLower.contains("%2e") || rawLower.contains("%2f") || rawLower.contains("%5c")
    ) {
        return UpdateChecker.RELEASES_PAGE_URL
    }
    val decodedPath = uri.path.orEmpty()
    if (decodedPath.split('/').any { it == "." || it == ".." }) {
        return UpdateChecker.RELEASES_PAGE_URL
    }
    val releasesRoot = "/${UpdateChecker.GITHUB_OWNER}/${UpdateChecker.GITHUB_REPO}/releases"
    val matchesReleases = decodedPath.equals(releasesRoot, ignoreCase = true) ||
        decodedPath.startsWith("$releasesRoot/", ignoreCase = true)
    return if (matchesReleases) candidate else UpdateChecker.RELEASES_PAGE_URL
}

internal fun parseGitHubLatestRelease(
    jsonText: String,
    currentVersion: String = AppVersion.VERSION,
    nowMs: Long = System.currentTimeMillis(),
): UpdateCheckOutcome {
    val root = runCatching { Json.parseToJsonElement(jsonText).jsonObject }.getOrNull()
        ?: return UpdateCheckOutcome.Failed("发布信息解析失败，可直接打开 Release 页面查看")

    val isDraft = (root["draft"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
    if (isDraft) {
        return UpdateCheckOutcome.Failed("当前发布信息为草稿状态，可直接打开发布页确认")
    }
    val isPreRelease = (root["prerelease"] as? JsonPrimitive)?.contentOrNull.equals("true", ignoreCase = true)
    if (isPreRelease && !SemVer.isPreRelease(currentVersion)) {
        return UpdateCheckOutcome.UpToDate(
            currentVersion = currentVersion,
            latestVersion = currentVersion,
            releaseUrl = UpdateChecker.RELEASES_PAGE_URL,
            checkedAt = nowMs,
        )
    }

    val tagName = root.str("tag_name")
        ?: return UpdateCheckOutcome.Failed("未检测到有效版本号，可直接打开发布页确认")
    val latestNormalized = tagName.trim().removePrefix("v").removePrefix("V")
    val releaseUrl = sanitizeReleaseUrl(root.str("html_url"))
    val releaseTitle = root.str("name") ?: tagName
    val publishedAt = root.str("published_at")?.take(10)
    val summary = root.str("body")
        .orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(5)
        .joinToString("\n")
        .take(260)

    return if (compareAppVersion(currentVersion, latestNormalized) > 0) {
        UpdateCheckOutcome.UpdateAvailable(
            currentVersion = currentVersion,
            latestVersion = latestNormalized,
            releaseTitle = releaseTitle,
            summary = summary,
            releaseUrl = releaseUrl,
            publishedAt = publishedAt,
            checkedAt = nowMs,
        )
    } else {
        UpdateCheckOutcome.UpToDate(
            currentVersion = currentVersion,
            latestVersion = latestNormalized,
            releaseUrl = releaseUrl,
            checkedAt = nowMs,
        )
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/**
 * 应用内更新检查（仅拉取公开 Release 元数据并由用户手动跳转浏览器下载，零凭据落地）。
 */
object UpdateChecker {
    const val GITHUB_OWNER = "kysl2333"
    const val GITHUB_REPO = "gamanga"
    const val RELEASES_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
    const val DISCUSSIONS_PAGE_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/discussions"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"

    const val PREF_LAST_CHECK_AT = "update.lastCheckAt"
    const val PREF_LAST_LATEST_VERSION = "update.lastLatestVersion"
    const val PREF_AUTO_CHECK = "update.autoCheck"
    const val PREF_LAST_ETAG = "update.lastEtag"
    const val PREF_IGNORED_VERSION = "update.ignoredVersion"
    const val AUTO_CHECK_INTERVAL_MS = 24L * 3_600_000L

    fun shouldAutoCheck(
        autoCheckEnabled: Boolean,
        pureLocalMode: Boolean,
        lastCheckAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!autoCheckEnabled || pureLocalMode) return false
        if (lastCheckAtMs <= 0L) return true
        return (nowMs - lastCheckAtMs) >= AUTO_CHECK_INTERVAL_MS
    }

    fun shouldNotifyUpdate(
        outcome: UpdateCheckOutcome?,
        ignoredVersion: String?,
    ): UpdateCheckOutcome.UpdateAvailable? {
        val avail = outcome as? UpdateCheckOutcome.UpdateAvailable ?: return null
        val ignored = ignoredVersion?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        val latest = avail.latestVersion.trim().removePrefix("v").removePrefix("V")
        if (ignored.isNotEmpty() && ignored.equals(latest, ignoreCase = true)) return null
        return avail
    }

    /**
     * 结合本地缓存的最新版本号还原 304 NotModified 语义：
     * 若缓存版本仍高于当前运行版本，继续向用户呈现更新提醒（受忽略版本过滤）。
     */
    fun resolveConditionalOutcome(
        outcome: UpdateCheckOutcome,
        currentVersion: String = AppVersion.VERSION,
        cachedLatestVersion: String? = null,
    ): UpdateCheckOutcome {
        if (outcome !is UpdateCheckOutcome.NotModified) return outcome
        val cached = cachedLatestVersion?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        if (cached.isEmpty()) return outcome
        return if (compareAppVersion(currentVersion, cached) > 0) {
            UpdateCheckOutcome.UpdateAvailable(
                currentVersion = currentVersion,
                latestVersion = cached,
                releaseTitle = "v$cached",
                summary = "",
                releaseUrl = RELEASES_PAGE_URL,
                publishedAt = null,
                checkedAt = outcome.checkedAt,
            )
        } else {
            UpdateCheckOutcome.UpToDate(
                currentVersion = currentVersion,
                latestVersion = cached,
                releaseUrl = RELEASES_PAGE_URL,
                checkedAt = outcome.checkedAt,
            )
        }
    }

    /** 若当前版本已大于或等于此前忽略的版本，说明忽略状态已过期可清理。 */
    fun isIgnoredVersionStale(currentVersion: String, ignoredVersion: String?): Boolean {
        val ignored = ignoredVersion?.trim()?.removePrefix("v")?.removePrefix("V").orEmpty()
        if (ignored.isEmpty()) return false
        return compareAppVersion(currentVersion, ignored) <= 0
    }

    private fun buildHttpFailureHint(e: HttpException): String = when (e.status) {
        403, 429 -> {
            val waitHint = e.retryAfterMs?.takeIf { it > 0L }?.let { ms ->
                val sec = (ms / 1000L).coerceAtLeast(1L)
                if (sec >= 60L) "约 ${(sec + 59L) / 60L} 分钟后" else "约 $sec 秒后"
            }
            if (waitHint != null) {
                "GitHub API 触发速率限制，请于 $waitHint 重试或直接打开发布页"
            } else {
                "GitHub API 访问受限或触发速率限制，请稍后重试或直接打开发布页"
            }
        }
        404 -> "暂未找到已公开发布的版本，可直接打开发布页查看"
        else -> "检查更新失败（HTTP ${e.status}）"
    }

    suspend fun checkLatestConditional(
        currentVersion: String = AppVersion.VERSION,
        cachedEtag: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        fetcher: suspend (url: String, etag: String?) -> Http.ConditionalTextResponse = { url, etag ->
            Http.getTextConditional(
                url = url,
                headers = mapOf(
                    "Accept" to "application/vnd.github+json",
                    "X-GitHub-Api-Version" to "2022-11-28",
                    "User-Agent" to AppVersion.UA_PRODUCT,
                ),
                etag = etag,
                sourceType = null,
                bypassSourceInference = true,
            )
        },
    ): ConditionalUpdateResult = try {
        val res = fetcher(LATEST_RELEASE_API, cachedEtag)
        if (res.status == 304) {
            ConditionalUpdateResult(
                outcome = UpdateCheckOutcome.NotModified(checkedAt = nowMs, etag = res.etag ?: cachedEtag),
                etag = res.etag ?: cachedEtag,
            )
        } else {
            val outcome = parseGitHubLatestRelease(res.body, currentVersion = currentVersion, nowMs = nowMs)
            ConditionalUpdateResult(outcome = outcome, etag = res.etag ?: cachedEtag)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        AppLog.w("Update", "check failed http=${e.status}", e)
        ConditionalUpdateResult(UpdateCheckOutcome.Failed(buildHttpFailureHint(e)), cachedEtag)
    } catch (e: Throwable) {
        AppLog.w("Update", "check failed", e)
        ConditionalUpdateResult(
            UpdateCheckOutcome.Failed("无法连接更新服务器（${e.message?.take(60) ?: "网络不可达"}）"),
            cachedEtag,
        )
    }

    suspend fun checkLatest(
        currentVersion: String = AppVersion.VERSION,
        fetcher: suspend (String) -> String = { url ->
            Http.getText(
                url = url,
                headers = mapOf(
                    "Accept" to "application/vnd.github+json",
                    "X-GitHub-Api-Version" to "2022-11-28",
                    "User-Agent" to AppVersion.UA_PRODUCT,
                ),
                sourceType = null,
            )
        },
    ): UpdateCheckOutcome = checkLatestConditional(
        currentVersion = currentVersion,
        cachedEtag = null,
        fetcher = { url, _ -> Http.ConditionalTextResponse(status = 200, body = fetcher(url), etag = null) },
    ).outcome

    fun openReleasesPage(url: String = RELEASES_PAGE_URL): Result<Unit> = runCatching {
        val safeUrl = sanitizeReleaseUrl(url)
        check(Desktop.isDesktopSupported()) { "当前系统不支持默认浏览器跳转" }
        Desktop.getDesktop().browse(URI(safeUrl))
    }
}
