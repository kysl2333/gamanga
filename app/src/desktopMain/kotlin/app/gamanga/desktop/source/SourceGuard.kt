package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

/** 源站限制类型：短时限流冷却（秒级）与长时站点限制（小时级）。 */
enum class SourceRestrictionKind {
    SHORT,
    LONG,
}

/** 当前生效中的单源限制状态。 */
data class SourceRestriction(
    val sourceId: SourceId,
    val kind: SourceRestrictionKind,
    val until: Long,
)

/** 限制生效期间阻止继续发出自动请求；文案可直接展示给用户。 */
open class SourceRestrictedException(
    val restriction: SourceRestriction,
    message: String,
) : Exception(message)

/**
 * 按源隔离的限制熔断器。
 *
 * // CONSTRAINT: 状态锁 `lock` 与持久化锁 `persistLock` 分离，绝不在持有 `lock` 时执行落盘回调。
 */
class SourceGuard(
    val sourceId: SourceId,
    private val displayNameProvider: () -> String = { SourceRegistry.displayNameOf(sourceId) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val persistLock = Any()
    private val _state = MutableStateFlow<SourceRestriction?>(null)
    val state: StateFlow<SourceRestriction?> = _state.asStateFlow()
    private var persistSave: ((String?) -> Unit)? = null

    /** 安装轻量持久化钩子，启动时恢复未过期的冷却窗口。 */
    fun installStorage(
        load: () -> String?,
        save: (String?) -> Unit,
    ) {
        var clearStale = false
        synchronized(lock) {
            persistSave = save
            val restored = parsePersisted(load())
            val now = clock()
            if (restored != null && restored.until > now) {
                val cur = _state.value?.takeIf { now < it.until }
                val nextUntil = maxOf(cur?.until ?: 0L, restored.until)
                val nextKind = if (cur?.kind == SourceRestrictionKind.LONG || restored.kind == SourceRestrictionKind.LONG) {
                    SourceRestrictionKind.LONG
                } else {
                    restored.kind
                }
                _state.value = SourceRestriction(sourceId, nextKind, nextUntil)
            } else if (restored != null) {
                clearStale = true
            }
        }
        if (clearStale) persistLatestState()
    }

    /** 返回尚未过期的限制；已过期时自动清空。 */
    fun current(): SourceRestriction? {
        var expired = false
        val active = synchronized(lock) {
            val cur = _state.value ?: return@synchronized null
            if (clock() >= cur.until) {
                _state.value = null
                expired = true
                null
            } else {
                cur
            }
        }
        if (expired) persistLatestState()
        return active
    }

    /** 记录限制窗口；绝不缩短已有更晚的截止时间，且不向日志写入响应正文。 */
    fun report(kind: SourceRestrictionKind, waitSeconds: Long? = null) {
        val durationMs = when {
            waitSeconds != null && waitSeconds > 0L -> waitSeconds * 1000L
            kind == SourceRestrictionKind.LONG -> LONG_DEFAULT_MS
            else -> SHORT_DEFAULT_MS
        }
        var shouldLog = false
        var updated = false
        synchronized(lock) {
            val now = clock()
            val cur = _state.value?.takeIf { now < it.until }
            val candidateUntil = now + durationMs
            val nextUntil = maxOf(cur?.until ?: 0L, candidateUntil)
            val nextKind = if (cur?.kind == SourceRestrictionKind.LONG) SourceRestrictionKind.LONG else kind
            if (cur == null || nextUntil > cur.until || nextKind != cur.kind) {
                _state.value = SourceRestriction(sourceId, nextKind, nextUntil)
                updated = true
                shouldLog = true
            }
        }
        if (updated) {
            persistLatestState()
        }
        if (shouldLog) {
            AppLog.w("SourceGuard", "source=${sourceId.raw} restriction kind=${kind.name} pauseSec=${durationMs / 1000L}")
        }
    }

    /** 若处于限制窗口则立即抛出带剩余时间提示的异常。 */
    fun checkOrThrow() {
        val cur = current() ?: return
        throw SourceRestrictedException(cur, formatRestrictionMessage(displayNameProvider(), cur, clock()))
    }

    fun clear() {
        synchronized(lock) {
            _state.value = null
        }
        persistLatestState()
    }

    private fun persistLatestState() {
        synchronized(persistLock) {
            val (save, latest) = synchronized(lock) { persistSave to _state.value }
            if (save == null) return
            val encoded = latest?.let { "${it.kind.name}|${it.until}" }
            runCatching { save(encoded) }
        }
    }

    private fun parsePersisted(raw: String?): SourceRestriction? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sep = text.indexOf('|')
        if (sep <= 0) return null
        val kind = runCatching { SourceRestrictionKind.valueOf(text.substring(0, sep)) }.getOrNull() ?: return null
        val until = text.substring(sep + 1).toLongOrNull()?.takeIf { it > 0L } ?: return null
        return SourceRestriction(sourceId, kind, until)
    }

    companion object {
        const val SHORT_DEFAULT_MS = 60_000L
        const val LONG_DEFAULT_MS = 60 * 60_000L

        internal fun formatRestrictionMessage(
            sourceName: String,
            restriction: SourceRestriction,
            now: Long,
        ): String {
            val remMs = (restriction.until - now).coerceAtLeast(1L)
            return when (restriction.kind) {
                SourceRestrictionKind.SHORT -> {
                    val sec = ((remMs + 999L) / 1000L).coerceAtLeast(1L)
                    "${sourceName}请求过于频繁，已暂停约 $sec 秒，期间不会自动重试"
                }
                SourceRestrictionKind.LONG -> {
                    val min = ((remMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                    "${sourceName}触发站点限制，已暂停自动请求约 $min 分钟；期间请勿反复刷新或重试，可在内嵌浏览器中自行查看"
                }
            }
        }
    }
}

/** 通用 HTTP 限流响应分类（识别 429 与 Retry-After 秒数）。 */
internal fun classifyHttpRestriction(
    status: Int,
    retryAfterSeconds: Long? = null,
): Pair<SourceRestrictionKind, Long?>? = when (status) {
    429 -> SourceRestrictionKind.SHORT to retryAfterSeconds?.coerceIn(10L, 600L)
    else -> null
}

/** 全局按 [SourceId] 隔离的限制熔断器注册表。 */
object SourceGuardRegistry {
    const val PREF_STATE_PREFIX = "source.guard.state."

    private val guards = ConcurrentHashMap<SourceId, SourceGuard>()
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    @Volatile
    private var storageLoad: ((String) -> String?)? = null

    @Volatile
    private var storageSave: ((String, String?) -> Unit)? = null

    fun prefKeyFor(sourceId: SourceId): String = "$PREF_STATE_PREFIX${sourceId.raw}"

    fun installStorage(
        load: (String) -> String?,
        save: (String, String?) -> Unit,
    ) {
        storageLoad = load
        storageSave = save
        guards.values.forEach { attachStorage(it, load, save) }
    }

    fun existingGuardOrNull(sourceId: SourceId): SourceGuard? = guards[sourceId]

    fun guardFor(sourceId: SourceId): SourceGuard {
        var created = false
        val guard = guards.computeIfAbsent(sourceId) { id ->
            created = true
            SourceGuard(id).also { g ->
                val load = storageLoad
                val save = storageSave
                if (load != null && save != null) {
                    attachStorage(g, load, save)
                }
            }
        }
        if (created) {
            _revision.value += 1L
        }
        return guard
    }

    private fun attachStorage(
        guard: SourceGuard,
        load: (String) -> String?,
        save: (String, String?) -> Unit,
    ) {
        val key = prefKeyFor(guard.sourceId)
        guard.installStorage(
            load = { load(key)?.takeIf { it.isNotBlank() } },
            save = { raw -> save(key, raw) },
        )
    }

    fun current(sourceId: SourceId): SourceRestriction? = guards[sourceId]?.current()

    fun checkOrThrow(sourceId: SourceId) {
        guards[sourceId]?.checkOrThrow()
    }

    fun report(sourceId: SourceId, kind: SourceRestrictionKind, waitSeconds: Long? = null) {
        guardFor(sourceId).report(kind, waitSeconds)
    }

    fun clear(sourceId: SourceId) {
        guards[sourceId]?.clear()
    }

    fun clearAll() {
        guards.values.forEach { it.clear() }
        _revision.value += 1L
    }

    fun clearAllForTest() {
        guards.values.forEach { it.clear() }
        guards.clear()
        storageLoad = null
        storageSave = null
        _revision.value += 1L
    }
}
