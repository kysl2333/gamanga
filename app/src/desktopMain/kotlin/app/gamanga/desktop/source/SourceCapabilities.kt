package app.gamanga.desktop.source

import app.gamanga.desktop.model.SourceId

/** 源站三桶（API / 封面 / 正文图）令牌桶限速声明。 */
data class SourceRateLimitSpec(
    val api: TokenBucketPolicy? = null,
    val cover: TokenBucketPolicy? = null,
    val image: TokenBucketPolicy? = null,
)

/** 源站下载并发、节流与不可重试策略。 */
data class SourceDownloadPolicy(
    val supported: Boolean = true,
    val requireOptInConfirm: Boolean = false,
    val maxParallelChapters: Int? = null,
    val maxParallelPages: Int? = null,
    val pageDelayRangeMs: LongRange? = null,
    val batchStaggerRangeMs: LongRange? = null,
    val nonRetryableStatuses: Set<Int> = emptySet(),
)

/** 源站详情冷却、批量刷新与健康探针策略。 */
data class SourceRefreshPolicy(
    val detailAutoRefreshCooldownMs: Long = 0L,
    val deferDetailRefreshAfterEnter: Boolean = false,
    val skipBatchChapterRefresh: Boolean = false,
    val serialFailFastChapterRefresh: Boolean = false,
    val skipBatchHealthCheck: Boolean = false,
    val healthProbeTimeoutMs: Long = 3_000L,
)

/** 阅读器预取与条漫衔接策略。 */
data class SourceReaderPolicy(
    val compactPrefetchOnly: Boolean = false,
    val quotaLimitedPrefetch: Boolean = false,
    val webtoonAppendThreshold: Int = 4,
    val webtoonAppendDebounceMs: Long = 150L,
    val webtoonAppendWarmCount: Int = 2,
)

/** 搜索退让与换源预拉策略。 */
data class SourceSearchPolicy(
    val maxFallbackRetries: Int? = null,
    val maxMigrationPreviewCandidates: Int? = null,
)

/** 可选隐藏浏览器能力声明。 */
data class SourceBrowserPolicy(
    val requiresBrowser: Boolean = false,
    val allowedDomains: Set<String> = emptySet(),
    val navPacerConfig: BrowserNavPacerConfig? = null,
)

/**
 * 声明式源能力与风控描述。
 *
 * 将下载节流、限速桶、冷却熔断、阅读器预取与浏览器能力全部收口为可组合数据，
 * 业务层按字段驱动行为而不再对具体源名写分支特判。
 */
data class SourceCapabilities(
    val isLocal: Boolean = false,
    val isSelfHosted: Boolean = false,
    val supportsOnlineSearch: Boolean = true,
    val supportsLogin: Boolean = false,
    val guardEnabled: Boolean = false,
    val coverRefererRequired: Boolean = false,
    val imageTicketHeader: String? = null,
    val matchDomainHints: Set<String> = emptySet(),
    val download: SourceDownloadPolicy = SourceDownloadPolicy(),
    val refresh: SourceRefreshPolicy = SourceRefreshPolicy(),
    val reader: SourceReaderPolicy = SourceReaderPolicy(),
    val search: SourceSearchPolicy = SourceSearchPolicy(),
    val browser: SourceBrowserPolicy = SourceBrowserPolicy(),
    val rateLimit: SourceRateLimitSpec = SourceRateLimitSpec(),
) {
    /** 叠加严格风控保护预设，仅收紧限速、并发与冷却参数，绝不放宽原有限制。 */
    fun withStrictGuard(): SourceCapabilities {
        val strict = STRICT_GUARD_PRESET
        fun stricterPolicy(current: TokenBucketPolicy?, preset: TokenBucketPolicy?): TokenBucketPolicy? = when {
            current == null -> preset
            preset == null -> current
            else -> TokenBucketPolicy(
                capacity = current.capacity.takeIf { it.isFinite() }?.let { minOf(it, preset.capacity) }
                    ?: preset.capacity,
                refillPerSec = current.refillPerSec.takeIf { it.isFinite() }?.let { minOf(it, preset.refillPerSec) }
                    ?: preset.refillPerSec,
                minJitterMs = maxOf(current.minJitterMs, preset.minJitterMs),
                maxJitterMs = maxOf(current.maxJitterMs, preset.maxJitterMs),
            )
        }
        return copy(
            guardEnabled = true,
            download = download.copy(
                maxParallelChapters = listOfNotNull(download.maxParallelChapters, strict.download.maxParallelChapters).minOrNull(),
                maxParallelPages = listOfNotNull(download.maxParallelPages, strict.download.maxParallelPages).minOrNull(),
                pageDelayRangeMs = mergeLongRange(download.pageDelayRangeMs, strict.download.pageDelayRangeMs),
                batchStaggerRangeMs = mergeLongRange(download.batchStaggerRangeMs, strict.download.batchStaggerRangeMs),
                nonRetryableStatuses = download.nonRetryableStatuses + strict.download.nonRetryableStatuses,
            ),
            refresh = refresh.copy(
                detailAutoRefreshCooldownMs = maxOf(refresh.detailAutoRefreshCooldownMs, strict.refresh.detailAutoRefreshCooldownMs),
                deferDetailRefreshAfterEnter = refresh.deferDetailRefreshAfterEnter || strict.refresh.deferDetailRefreshAfterEnter,
                skipBatchChapterRefresh = refresh.skipBatchChapterRefresh || strict.refresh.skipBatchChapterRefresh,
                serialFailFastChapterRefresh = refresh.serialFailFastChapterRefresh || strict.refresh.serialFailFastChapterRefresh,
                skipBatchHealthCheck = refresh.skipBatchHealthCheck || strict.refresh.skipBatchHealthCheck,
                healthProbeTimeoutMs = maxOf(refresh.healthProbeTimeoutMs, strict.refresh.healthProbeTimeoutMs),
            ),
            reader = reader.copy(
                compactPrefetchOnly = reader.compactPrefetchOnly || strict.reader.compactPrefetchOnly,
                webtoonAppendThreshold = minOf(reader.webtoonAppendThreshold, strict.reader.webtoonAppendThreshold),
                webtoonAppendDebounceMs = maxOf(reader.webtoonAppendDebounceMs, strict.reader.webtoonAppendDebounceMs),
                webtoonAppendWarmCount = minOf(reader.webtoonAppendWarmCount, strict.reader.webtoonAppendWarmCount),
            ),
            search = search.copy(
                maxFallbackRetries = listOfNotNull(search.maxFallbackRetries, strict.search.maxFallbackRetries).minOrNull(),
                maxMigrationPreviewCandidates = listOfNotNull(
                    search.maxMigrationPreviewCandidates,
                    strict.search.maxMigrationPreviewCandidates,
                ).minOrNull(),
            ),
            rateLimit = SourceRateLimitSpec(
                api = stricterPolicy(rateLimit.api, strict.rateLimit.api),
                cover = stricterPolicy(rateLimit.cover, strict.rateLimit.cover),
                image = stricterPolicy(rateLimit.image, strict.rateLimit.image),
            ),
        )
    }

    companion object {
        const val SIX_HOURS_MS = 6L * 60 * 60_000L

        val DEFAULT_ONLINE = SourceCapabilities()

        val LOCAL = SourceCapabilities(
            isLocal = true,
            supportsOnlineSearch = false,
            download = SourceDownloadPolicy(supported = false),
            refresh = SourceRefreshPolicy(
                skipBatchChapterRefresh = true,
                skipBatchHealthCheck = true,
            ),
        )

        val SELF_HOSTED = SourceCapabilities(
            isSelfHosted = true,
            supportsOnlineSearch = true,
            download = SourceDownloadPolicy(supported = true),
        )

        /** 未知或已卸载插件的只读兜底能力：不发网络请求、不入下载、跳过批量刷新与自检。 */
        val READ_ONLY_MISSING = SourceCapabilities(
            supportsOnlineSearch = false,
            download = SourceDownloadPolicy(supported = false),
            refresh = SourceRefreshPolicy(
                skipBatchChapterRefresh = true,
                skipBatchHealthCheck = true,
            ),
        )

        /** 插件源站默认限流策略：允许短时突发，同时限制持续请求速率以保护站方与避免 IP 封禁。 */
        val DEFAULT_PLUGIN_RATE_LIMIT = SourceRateLimitSpec(
            api = TokenBucketPolicy(capacity = 4.0, refillPerSec = 1.5, minJitterMs = 40L, maxJitterMs = 160L),
            cover = TokenBucketPolicy(capacity = 6.0, refillPerSec = 4.0, minJitterMs = 15L, maxJitterMs = 60L),
            image = TokenBucketPolicy(capacity = 8.0, refillPerSec = 5.0, minJitterMs = 15L, maxJitterMs = 60L),
        )

        val STRICT_GUARD_PRESET = SourceCapabilities(
            guardEnabled = true,
            download = SourceDownloadPolicy(
                supported = true,
                maxParallelChapters = 1,
                maxParallelPages = 2,
                pageDelayRangeMs = 230L..500L,
                batchStaggerRangeMs = 40L..90L,
                nonRetryableStatuses = setOf(210, 429),
            ),
            refresh = SourceRefreshPolicy(
                detailAutoRefreshCooldownMs = SIX_HOURS_MS,
                deferDetailRefreshAfterEnter = true,
                skipBatchChapterRefresh = true,
                serialFailFastChapterRefresh = true,
                skipBatchHealthCheck = true,
                healthProbeTimeoutMs = 20_000L,
            ),
            reader = SourceReaderPolicy(
                compactPrefetchOnly = true,
                webtoonAppendThreshold = 2,
                webtoonAppendDebounceMs = 350L,
                webtoonAppendWarmCount = 1,
            ),
            search = SourceSearchPolicy(
                maxFallbackRetries = 1,
                maxMigrationPreviewCandidates = 1,
            ),
            rateLimit = SourceRateLimitSpec(
                api = TokenBucketPolicy(capacity = 2.0, refillPerSec = 0.8, minJitterMs = 120L, maxJitterMs = 360L),
                cover = TokenBucketPolicy(capacity = 4.0, refillPerSec = 3.0, minJitterMs = 20L, maxJitterMs = 60L),
                image = TokenBucketPolicy(capacity = 5.0, refillPerSec = 3.3, minJitterMs = 15L, maxJitterMs = 60L),
            ),
        )

        fun defaultFor(id: SourceId): SourceCapabilities = when (id) {
            SourceId.LOCAL -> LOCAL
            SourceId.KOMGA, SourceId.KAVITA, SourceId.OPDS -> SELF_HOSTED
            else -> READ_ONLY_MISSING
        }

        private fun mergeLongRange(a: LongRange?, b: LongRange?): LongRange? = when {
            a == null -> b
            b == null -> a
            else -> maxOf(a.first, b.first)..maxOf(a.last, b.last)
        }
    }
}

/**
 * 识别源站返回的人机验证、常见 WAF 或浏览器质询错误，供详情页与阅读器统一展示「在浏览器中过盾」引导。
 */
fun isBrowserChallengeError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val lower = message.lowercase()
    return lower.contains("人机验证") ||
        lower.contains("安全验证") ||
        lower.contains("验证码") ||
        lower.contains("过盾") ||
        lower.contains("cloudflare") ||
        lower.contains("turnstile") ||
        lower.contains("recaptcha") ||
        lower.contains("hcaptcha") ||
        lower.contains("captcha") ||
        lower.contains("just a moment") ||
        lower.contains("attention required") ||
        lower.contains("checking your browser") ||
        lower.contains("verify you are human") ||
        lower.contains("ddos-guard") ||
        lower.contains("cf-ray") ||
        lower.contains("cf_chl")
}
