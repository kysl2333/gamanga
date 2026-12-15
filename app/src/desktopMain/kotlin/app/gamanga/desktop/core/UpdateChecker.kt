package app.gamanga.desktop.core

import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.HttpException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.awt.Desktop
import java.net.URI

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

private data class ParsedSemVer(
    val nums: List<Int>,
    val preRelease: String?,
)

private fun parseSemVer(raw: String): ParsedSemVer {
    val cleaned = raw.trim().removePrefix("v").removePrefix("V").trim()
    val noBuild = cleaned.substringBefore('+')
    val core = noBuild.substringBefore('-')
    val pre = if ('-' in noBuild) noBuild.substringAfter('-').trim().ifBlank { null } else null
    val nums = core.split('.')
        .map { seg -> seg.filter { it.isDigit() }.toIntOrNull() ?: 0 }
        .ifEmpty { listOf(0) }
    return ParsedSemVer(nums, pre)
}

/**
 * 语义化版本比较：`target > current` 返回正数，相等返回 0，`target < current` 返回负数。
 */
internal fun compareAppVersion(current: String, target: String): Int {
    val a = parseSemVer(current)
    val b = parseSemVer(target)
    val maxLen = maxOf(a.nums.size, b.nums.size)
    for (i in 0 until maxLen) {
        val av = a.nums.getOrElse(i) { 0 }
        val bv = b.nums.getOrElse(i) { 0 }
        if (av != bv) return bv.compareTo(av)
    }
    // 同主版本号下，正式版高于预发布版
    if (a.preRelease == b.preRelease) return 0
    if (a.preRelease != null && b.preRelease == null) return 1
    if (a.preRelease == null && b.preRelease != null) return -1
    return (b.preRelease ?: "").compareTo(a.preRelease ?: "")
}

internal fun sanitizeReleaseUrl(rawUrl: String?): String {
    val candidate = rawUrl?.trim().orEmpty()
    if (candidate.isEmpty()) return UpdateChecker.RELEASES_PAGE_URL
    val uri = runCatching { URI(candidate) }.getOrNull() ?: return UpdateChecker.RELEASES_PAGE_URL
    if (!uri.scheme.equals("https", ignoreCase = true)) return UpdateChecker.RELEASES_PAGE_URL
    if (!uri.host.equals("github.com", ignoreCase = true)) return UpdateChecker.RELEASES_PAGE_URL
    if (uri.userInfo != null) return UpdateChecker.RELEASES_PAGE_URL
    val rawPath = uri.rawPath.orEmpty()
    if (rawPath.contains("..") || rawPath.contains('\\')) return UpdateChecker.RELEASES_PAGE_URL
    val repoRoot = "/${UpdateChecker.GITHUB_OWNER}/${UpdateChecker.GITHUB_REPO}"
    val normalizedPath = uri.normalize().path.orEmpty()
    val matchesRepo = normalizedPath.equals(repoRoot, ignoreCase = true) ||
        normalizedPath.startsWith("$repoRoot/", ignoreCase = true)
    return if (matchesRepo) candidate else UpdateChecker.RELEASES_PAGE_URL
}

internal fun parseGitHubLatestRelease(
    jsonText: String,
    currentVersion: String = AppVersion.VERSION,
    nowMs: Long = System.currentTimeMillis(),
): UpdateCheckOutcome {
    val root = runCatching { Json.parseToJsonElement(jsonText).jsonObject }.getOrNull()
        ?: return UpdateCheckOutcome.Failed("发布信息解析失败，可直接打开 Release 页面查看")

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

    suspend fun checkLatestConditional(
        currentVersion: String = AppVersion.VERSION,
        cachedEtag: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        fetcher: suspend (url: String, etag: String?) -> Http.ConditionalTextResponse = { url, etag ->
            Http.getTextConditional(
                url = url,
                headers = mapOf(
                    "Accept" to "application/vnd.github+json",
                    "User-Agent" to AppVersion.UA_PRODUCT,
                ),
                etag = etag,
                sourceType = null,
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
        val hint = when (e.status) {
            403, 429 -> "GitHub API 访问受限或触发速率限制，请稍后重试或直接打开发布页"
            404 -> "暂未找到已公开发布的版本，可直接打开发布页查看"
            else -> "检查更新失败（HTTP ${e.status}）"
        }
        AppLog.w("Update", "check failed http=${e.status}", e)
        ConditionalUpdateResult(UpdateCheckOutcome.Failed(hint), cachedEtag)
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
                    "User-Agent" to AppVersion.UA_PRODUCT,
                ),
                sourceType = null,
            )
        },
    ): UpdateCheckOutcome = try {
        val body = fetcher(LATEST_RELEASE_API)
        parseGitHubLatestRelease(body, currentVersion = currentVersion)
    } catch (e: CancellationException) {
        throw e
    } catch (e: HttpException) {
        val hint = when (e.status) {
            403, 429 -> "GitHub API 访问受限或触发速率限制，请稍后重试或直接打开发布页"
            404 -> "暂未找到已公开发布的版本，可直接打开发布页查看"
            else -> "检查更新失败（HTTP ${e.status}）"
        }
        AppLog.w("Update", "check failed http=${e.status}", e)
        UpdateCheckOutcome.Failed(hint)
    } catch (e: Throwable) {
        AppLog.w("Update", "check failed", e)
        UpdateCheckOutcome.Failed("无法连接更新服务器（${e.message?.take(60) ?: "网络不可达"}）")
    }

    fun openReleasesPage(url: String = RELEASES_PAGE_URL): Result<Unit> = runCatching {
        val safeUrl = sanitizeReleaseUrl(url)
        check(Desktop.isDesktopSupported()) { "当前系统不支持默认浏览器跳转" }
        Desktop.getDesktop().browse(URI(safeUrl))
    }
}
