package app.gamanga.desktop.source

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.LocalDate

/** Komiic 当日图片配额预警等级。 */
enum class KomiicQuotaLevel {
    NORMAL,
    WARNING,
    EXHAUSTED,
}

/** Komiic 当日图片票据消耗快照。 */
data class KomiicQuotaSnapshot(
    val dayKey: String,
    val usedPages: Int,
    val usedChapters: Int,
    val dailyLimit: Int,
    val customLimit: Int?,
    val loggedIn: Boolean,
    val serverExhausted: Boolean,
    val lastUpdatedAt: Long = 0L,
    val serverLimit: Int? = null,
    val serverSynced: Boolean = false,
    val lastSyncedAt: Long = 0L,
) {
    val effectiveLimit: Int
        get() = (customLimit?.takeIf { it > 0 } ?: serverLimit?.takeIf { it > 0 } ?: dailyLimit).coerceAtLeast(1)

    val ratio: Float
        get() = (usedPages.toFloat() / effectiveLimit.toFloat()).coerceIn(0f, 1.5f)

    val percent: Int
        get() = ((usedPages.toLong() * 100L) / effectiveLimit.toLong()).toInt().coerceAtLeast(0)

    val level: KomiicQuotaLevel
        get() = computeQuotaLevel(usedPages, effectiveLimit, serverExhausted)
}

internal const val KOMIIC_DEFAULT_ANON_LIMIT = 300
internal const val KOMIIC_DEFAULT_LOGIN_LIMIT = 800
internal const val KOMIIC_WARNING_THRESHOLD_PERCENT = 80
internal const val KOMIIC_AUTO_SYNC_INTERVAL_MS = 4L * 60L * 60L * 1000L
internal const val KOMIIC_AUTO_SYNC_FAILURE_COOLDOWN_MS = 5L * 60L * 1000L

internal fun defaultKomiicDailyLimit(loggedIn: Boolean): Int =
    if (loggedIn) KOMIIC_DEFAULT_LOGIN_LIMIT else KOMIIC_DEFAULT_ANON_LIMIT

internal fun computeQuotaLevel(
    usedPages: Int,
    effectiveLimit: Int,
    serverExhausted: Boolean,
): KomiicQuotaLevel {
    val safeLimit = effectiveLimit.coerceAtLeast(1)
    if (serverExhausted || usedPages >= safeLimit) return KomiicQuotaLevel.EXHAUSTED
    if (usedPages.toLong() * 100L >= safeLimit.toLong() * KOMIIC_WARNING_THRESHOLD_PERCENT) {
        return KomiicQuotaLevel.WARNING
    }
    return KomiicQuotaLevel.NORMAL
}

internal fun rolloverQuotaSnapshot(
    snapshot: KomiicQuotaSnapshot,
    todayKey: String,
    loggedIn: Boolean,
): KomiicQuotaSnapshot {
    val defaultLimit = defaultKomiicDailyLimit(loggedIn)
    return if (snapshot.dayKey == todayKey) {
        if (snapshot.loggedIn != loggedIn) {
            // CONSTRAINT: 匿名与登录态切换后，站方额度完全不同，必须清除旧身份的 serverLimit/serverExhausted 并触发重同步。
            snapshot.copy(
                loggedIn = loggedIn,
                dailyLimit = defaultLimit,
                serverExhausted = false,
                serverLimit = null,
                serverSynced = false,
                lastSyncedAt = 0L,
            )
        } else {
            snapshot.copy(loggedIn = loggedIn, dailyLimit = defaultLimit)
        }
    } else {
        snapshot.copy(
            dayKey = todayKey,
            usedPages = 0,
            usedChapters = 0,
            dailyLimit = defaultLimit,
            loggedIn = loggedIn,
            serverExhausted = false,
            serverLimit = null,
            serverSynced = false,
            lastSyncedAt = 0L,
        )
    }
}

internal fun shouldAutoSyncKomiicQuota(
    snapshot: KomiicQuotaSnapshot,
    todayKey: String,
    nowMs: Long,
    sessionSynced: Boolean,
    lastAttemptAt: Long,
    syncIntervalMs: Long = KOMIIC_AUTO_SYNC_INTERVAL_MS,
    failureCooldownMs: Long = KOMIIC_AUTO_SYNC_FAILURE_COOLDOWN_MS,
): Boolean {
    if (snapshot.dayKey == todayKey && lastAttemptAt > 0L && (nowMs - lastAttemptAt) in 0L until failureCooldownMs) {
        return false
    }
    if (!sessionSynced) return true
    if (snapshot.dayKey != todayKey) return true
    if (!snapshot.serverSynced || snapshot.lastSyncedAt <= 0L) return true
    return (nowMs - snapshot.lastSyncedAt) >= syncIntervalMs
}

internal fun formatKomiicQuotaBanner(snapshot: KomiicQuotaSnapshot): String? = when (snapshot.level) {
    KomiicQuotaLevel.EXHAUSTED ->
        if (snapshot.loggedIn) {
            "Komiic 今日图片配额已达上限（${snapshot.usedPages} / ${snapshot.effectiveLimit} 页），请明日再试或切换其他源"
        } else {
            "Komiic 匿名今日图片配额已耗尽（${snapshot.usedPages} / ${snapshot.effectiveLimit} 页），建议在浏览页登录账号提升额度"
        }
    KomiicQuotaLevel.WARNING ->
        if (snapshot.loggedIn) {
            "Komiic 今日图片配额已用 ${snapshot.percent}%（${snapshot.usedPages} / ${snapshot.effectiveLimit} 页），请注意下载频率"
        } else {
            "Komiic 匿名今日配额已用 ${snapshot.percent}%（${snapshot.usedPages} / ${snapshot.effectiveLimit} 页），建议登录账号"
        }
    KomiicQuotaLevel.NORMAL -> null
}

internal fun serializeKomiicQuotaState(snapshot: KomiicQuotaSnapshot): String = buildJsonObject {
    put("dayKey", snapshot.dayKey)
    put("usedPages", snapshot.usedPages)
    put("usedChapters", snapshot.usedChapters)
    put("loggedIn", snapshot.loggedIn)
    put("serverExhausted", snapshot.serverExhausted)
    snapshot.customLimit?.takeIf { it > 0 }?.let { put("customLimit", it) }
    snapshot.serverLimit?.takeIf { it > 0 }?.let { put("serverLimit", it) }
    put("serverSynced", snapshot.serverSynced)
    put("lastSyncedAt", snapshot.lastSyncedAt)
    put("lastUpdatedAt", snapshot.lastUpdatedAt)
}.toString()

internal fun deserializeKomiicQuotaState(raw: String?, todayKey: String, loggedIn: Boolean): KomiicQuotaSnapshot {
    val fallback = KomiicQuotaSnapshot(
        dayKey = todayKey,
        usedPages = 0,
        usedChapters = 0,
        dailyLimit = defaultKomiicDailyLimit(loggedIn),
        customLimit = null,
        loggedIn = loggedIn,
        serverExhausted = false,
        lastUpdatedAt = 0L,
    )
    if (raw.isNullOrBlank()) return fallback
    val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return fallback
    val parsed = KomiicQuotaSnapshot(
        dayKey = (obj["dayKey"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: todayKey,
        usedPages = (obj["usedPages"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0,
        usedChapters = (obj["usedChapters"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 0,
        dailyLimit = defaultKomiicDailyLimit(loggedIn),
        customLimit = (obj["customLimit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull?.takeIf { it > 0 },
        loggedIn = (obj["loggedIn"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: loggedIn,
        serverExhausted = (obj["serverExhausted"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false,
        lastUpdatedAt = (obj["lastUpdatedAt"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0L,
        serverLimit = (obj["serverLimit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull?.takeIf { it > 0 },
        serverSynced = (obj["serverSynced"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false,
        lastSyncedAt = (obj["lastSyncedAt"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull ?: 0L,
    )
    return rolloverQuotaSnapshot(parsed, todayKey, loggedIn)
}

internal fun parseKomiicImageLimitPayload(data: JsonObject): Pair<Int, Int>? {
    val node = (data["getImageLimit"] as? JsonObject)
        ?: (data["imageLimit"] as? JsonObject)
        ?: return null
    val limit = (node["limit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
        ?: (node["dailyLimit"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
        ?: return null
    if (limit <= 0) return null
    val usage = (node["usage"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
        ?: (node["used"] as? kotlinx.serialization.json.JsonPrimitive)?.intOrNull
        ?: return null
    return usage.coerceAtLeast(0) to limit
}

internal fun isKomiicQuotaMessage(message: String?): Boolean {
    val text = message.orEmpty().lowercase()
    return text.contains("quota") ||
        text.contains("limit") ||
        text.contains("exceeded") ||
        text.contains("配额") ||
        text.contains("额度")
}

/**
 * Komiic 当日图片票据配额计数器与预警中心。
 *
 * `CachedPages` 命中时不会调用本计数器，仅在向 `imageTicketsByChapterId` 发起真实远端请求时累加，
 * 与站方扣费行为 1:1 对齐；支持按日自动归零与持久化恢复。
 */
object KomiicQuotaTracker {

    const val PREF_STATE = "komiic.quota.state"

    private val lock = Any()

    @Volatile
    private var dayProvider: () -> String = { LocalDate.now().toString() }

    @Volatile
    private var clockProvider: () -> Long = System::currentTimeMillis

    @Volatile
    private var saveHandler: ((String) -> Unit)? = null

    @Volatile
    private var sessionSynced: Boolean = false

    @Volatile
    private var lastSyncAttemptAt: Long = 0L

    private val syncInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val _state = MutableStateFlow(
        KomiicQuotaSnapshot(
            dayKey = LocalDate.now().toString(),
            usedPages = 0,
            usedChapters = 0,
            dailyLimit = KOMIIC_DEFAULT_ANON_LIMIT,
            customLimit = null,
            loggedIn = false,
            serverExhausted = false,
        )
    )
    val state: StateFlow<KomiicQuotaSnapshot> = _state.asStateFlow()

    fun installStorage(
        load: () -> String?,
        save: (String) -> Unit,
        loggedIn: Boolean,
        todayProvider: () -> String = { LocalDate.now().toString() },
        nowMsProvider: () -> Long = System::currentTimeMillis,
    ) {
        synchronized(lock) {
            dayProvider = todayProvider
            clockProvider = nowMsProvider
            saveHandler = save
            sessionSynced = false
            lastSyncAttemptAt = 0L
            syncInFlight.set(false)
            val restored = deserializeKomiicQuotaState(load(), dayProvider(), loggedIn)
            _state.value = restored
        }
    }

    /**
     * 判断当前打开 Komiic 详情页时是否应静默同步站方配额（本次启动首次 / 跨日 / 超过间隔），
     * 并原子占位防重入；未到同步时机时直接沿用本地计数。
     */
    fun tryBeginAutoSync(
        loggedIn: Boolean,
        syncIntervalMs: Long = KOMIIC_AUTO_SYNC_INTERVAL_MS,
    ): Boolean {
        val shouldSync = synchronized(lock) {
            val today = dayProvider()
            val now = clockProvider()
            val current = rolloverQuotaSnapshot(_state.value, today, loggedIn)
            if (current != _state.value) {
                _state.value = current
                persistLocked(current)
            }
            shouldAutoSyncKomiicQuota(
                snapshot = current,
                todayKey = today,
                nowMs = now,
                sessionSynced = sessionSynced,
                lastAttemptAt = lastSyncAttemptAt,
                syncIntervalMs = syncIntervalMs,
            )
        }
        if (!shouldSync) return false
        if (!syncInFlight.compareAndSet(false, true)) return false
        synchronized(lock) {
            lastSyncAttemptAt = clockProvider()
        }
        return true
    }

    fun finishAutoSync(succeeded: Boolean) {
        if (succeeded) {
            synchronized(lock) {
                sessionSynced = true
            }
        }
        syncInFlight.set(false)
    }

    fun refreshDayAndLogin(loggedIn: Boolean): KomiicQuotaSnapshot = synchronized(lock) {
        val next = rolloverQuotaSnapshot(_state.value, dayProvider(), loggedIn)
        if (next != _state.value) {
            _state.value = next
            persistLocked(next)
        }
        next
    }

    fun recordChapterTicketsFetched(pageCount: Int, loggedIn: Boolean): KomiicQuotaSnapshot = synchronized(lock) {
        val current = rolloverQuotaSnapshot(_state.value, dayProvider(), loggedIn)
        val deltaPages = pageCount.coerceAtLeast(1)
        val next = current.copy(
            usedPages = current.usedPages + deltaPages,
            usedChapters = current.usedChapters + 1,
            loggedIn = loggedIn,
            dailyLimit = defaultKomiicDailyLimit(loggedIn),
            lastUpdatedAt = clockProvider(),
        )
        _state.value = next
        persistLocked(next)
        next
    }

    // CONSTRAINT: Server quota sync is informational only; never block or throttle requests on exhaustion.
    fun applyServerQuota(usedPages: Int, dailyLimit: Int, loggedIn: Boolean): KomiicQuotaSnapshot = synchronized(lock) {
        val safeLimit = dailyLimit.coerceAtLeast(1)
        val safeUsed = usedPages.coerceAtLeast(0)
        val current = rolloverQuotaSnapshot(_state.value, dayProvider(), loggedIn)
        val now = clockProvider()
        val next = current.copy(
            usedPages = safeUsed,
            dailyLimit = defaultKomiicDailyLimit(loggedIn),
            serverLimit = safeLimit,
            serverSynced = true,
            lastSyncedAt = now,
            loggedIn = loggedIn,
            serverExhausted = safeUsed >= safeLimit,
            lastUpdatedAt = now,
        )
        sessionSynced = true
        _state.value = next
        persistLocked(next)
        next
    }

    fun markServerExhausted(loggedIn: Boolean): KomiicQuotaSnapshot = synchronized(lock) {
        val current = rolloverQuotaSnapshot(_state.value, dayProvider(), loggedIn)
        val next = current.copy(
            loggedIn = loggedIn,
            dailyLimit = defaultKomiicDailyLimit(loggedIn),
            serverExhausted = true,
            lastUpdatedAt = clockProvider(),
        )
        _state.value = next
        persistLocked(next)
        next
    }

    fun setCustomDailyLimit(limit: Int?): KomiicQuotaSnapshot = synchronized(lock) {
        val current = rolloverQuotaSnapshot(_state.value, dayProvider(), _state.value.loggedIn)
        val next = current.copy(
            customLimit = limit?.takeIf { it > 0 },
            lastUpdatedAt = clockProvider(),
        )
        _state.value = next
        persistLocked(next)
        next
    }

    fun resetToday(): KomiicQuotaSnapshot = synchronized(lock) {
        val current = _state.value
        val next = current.copy(
            dayKey = dayProvider(),
            usedPages = 0,
            usedChapters = 0,
            serverExhausted = false,
            serverSynced = false,
            lastSyncedAt = 0L,
            lastUpdatedAt = clockProvider(),
        )
        sessionSynced = false
        lastSyncAttemptAt = 0L
        _state.value = next
        persistLocked(next)
        next
    }

    private fun persistLocked(snapshot: KomiicQuotaSnapshot) {
        runCatching { saveHandler?.invoke(serializeKomiicQuotaState(snapshot)) }
    }
}
