package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 拷贝漫画限制类型：短时限流冷却（秒级）与长时站点限制（小时级）。 */
enum class CopyRestrictionKind {
    SHORT,
    LONG,
}

/** 当前生效中的客户端限制状态。 */
data class CopyRestriction(
    val kind: CopyRestrictionKind,
    val until: Long,
)

/** 限制生效期间阻止继续发出自动请求；文案可直接展示给用户。 */
class CopyRestrictedException(
    val restriction: CopyRestriction,
    message: String,
) : Exception(message)

/**
 * 拷贝漫画统一限制熔断器。
 *
 * 任一入口（网页内容、图片请求或开发期原生接口）观测到限制响应后，
 * 暂停该源的后续自动请求直至冷却截止；已命中的内存缓存仍可读取，内嵌浏览器不受影响。
 */
class CopyGuard(
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val lock = Any()
    private val persistLock = Any()
    private val _state = MutableStateFlow<CopyRestriction?>(null)
    val state: StateFlow<CopyRestriction?> = _state.asStateFlow()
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
                val nextKind = if (cur?.kind == CopyRestrictionKind.LONG || restored.kind == CopyRestrictionKind.LONG) {
                    CopyRestrictionKind.LONG
                } else {
                    restored.kind
                }
                _state.value = CopyRestriction(nextKind, nextUntil)
            } else if (restored != null) {
                clearStale = true
            }
        }
        if (clearStale) persistLatestState()
    }

    /** 返回尚未过期的限制；已过期时自动清空。 */
    fun current(): CopyRestriction? {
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
    fun report(kind: CopyRestrictionKind, waitSeconds: Long? = null) {
        val durationMs = when {
            waitSeconds != null && waitSeconds > 0L -> waitSeconds * 1000L
            kind == CopyRestrictionKind.LONG -> LONG_DEFAULT_MS
            else -> SHORT_DEFAULT_MS
        }
        var shouldLog = false
        var updated = false
        synchronized(lock) {
            val now = clock()
            val cur = _state.value?.takeIf { now < it.until }
            val candidateUntil = now + durationMs
            val nextUntil = maxOf(cur?.until ?: 0L, candidateUntil)
            val nextKind = if (cur?.kind == CopyRestrictionKind.LONG) CopyRestrictionKind.LONG else kind
            if (cur == null || nextUntil > cur.until || nextKind != cur.kind) {
                val next = CopyRestriction(nextKind, nextUntil)
                _state.value = next
                updated = true
                shouldLog = true
            }
        }
        if (updated) {
            persistLatestState()
        }
        if (shouldLog) {
            AppLog.w("Copy", "restriction kind=${kind.name} pauseSec=${durationMs / 1000L}")
        }
    }

    /** 若处于限制窗口则立即抛出带剩余时间提示的异常。 */
    fun checkOrThrow() {
        val cur = current() ?: return
        throw CopyRestrictedException(cur, restrictionMessage(cur, clock()))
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

    private fun parsePersisted(raw: String?): CopyRestriction? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val sep = text.indexOf('|')
        if (sep <= 0) return null
        val kind = runCatching { CopyRestrictionKind.valueOf(text.substring(0, sep)) }.getOrNull() ?: return null
        val until = text.substring(sep + 1).toLongOrNull()?.takeIf { it > 0L } ?: return null
        return CopyRestriction(kind, until)
    }

    companion object {
        val shared = CopyGuard()
        const val PREF_STATE = "copy.guard.state"
        const val SHORT_DEFAULT_MS = 60_000L
        const val LONG_DEFAULT_MS = 60 * 60_000L
    }
}

private fun restrictionMessage(restriction: CopyRestriction, now: Long): String {
    val remMs = (restriction.until - now).coerceAtLeast(1L)
    return when (restriction.kind) {
        CopyRestrictionKind.SHORT -> {
            val sec = ((remMs + 999L) / 1000L).coerceAtLeast(1L)
            "拷贝漫画请求过于频繁，已暂停约 $sec 秒，期间不会自动重试"
        }
        CopyRestrictionKind.LONG -> {
            val min = ((remMs + 59_999L) / 60_000L).coerceAtLeast(1L)
            "拷贝漫画触发站点限制，已暂停自动请求约 $min 分钟；期间请勿反复刷新或重试，可在内嵌浏览器中自行查看"
        }
    }
}

private val EXPECTED_AVAILABLE_RX = Regex("""Expected available in\s+(\d+)""", RegexOption.IGNORE_CASE)

private val LONG_MARKERS = listOf(
    "破解版",
    "破解版本",
    "限制會自動解除",
    "限制会自动解除",
    "等待1小時",
    "等待1小时",
)

/**
 * 将响应文本与状态码分类为短时限流或长时站点限制。
 *
 * 评论配额限制与阅读/抓图无关，返回 null 避免误熔断。
 */
internal fun classifyCopyRestriction(
    text: String?,
    status: Int?,
): Pair<CopyRestrictionKind, Long?>? {
    val body = text.orEmpty()
    // CONSTRAINT: 显式限制文案优先于评论词豁免，避免正文含导航“评论/評論”时漏判站点限制。
    if (LONG_MARKERS.any { body.contains(it) }) {
        return CopyRestrictionKind.LONG to null
    }
    EXPECTED_AVAILABLE_RX.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { rawSec ->
        return CopyRestrictionKind.SHORT to rawSec.coerceIn(10L, 600L)
    }
    if (body.contains("評論") || body.contains("评论")) return null
    if (status == 210 || status == 429) {
        return CopyRestrictionKind.SHORT to null
    }
    return null
}
