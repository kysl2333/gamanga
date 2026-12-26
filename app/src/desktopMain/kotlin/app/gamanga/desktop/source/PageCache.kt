package app.gamanga.desktop.source

import app.gamanga.desktop.model.SourceId
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest

/** 计算不含凭据原值的缓存域摘要（16 位十六进制 SHA-256），供页表与媒体缓存隔离不同账号/端点。 */
internal fun computeScopeFingerprint(vararg parts: String?): String {
    val payload = parts.joinToString("\u0000") { it.orEmpty() }
    val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString("") { "%02x".format(it) }
}

/**
 * 章节图片列表的进程内缓存（LRU）。
 *
 * **为什么必须缓存**：部分限额源的票据接口每调用一次就**消耗一份每日图片配额**，
 * 而票据本身 10 分钟内都有效。来回切话、退出再进同一话、翻回上一话，都会白烧一次配额——
 * 配额耗尽后整章取不到图，用户看到的就是「点下一话报错」「从书架进去图加载失败」。
 * 依赖浏览器探针的站点代价更高：每次取图都要拉起隐藏浏览器跑站点自己的解码器。
 *
 * 只缓存**非空**结果：空列表意味着"这次没取到"，缓存它会把一次失败固化成永久失败。
 * 缓存键绑定配置代际与认证域摘要，并在失效/清空时递增版本号，阻止在途旧请求晚到回填。
 */
object PageCache {

    private const val CAPACITY = 24
    internal const val DEFAULT_TICKET_TTL_MS = 9L * 60_000L

    @Volatile
    internal var clockMillis: () -> Long = { System.nanoTime() / 1_000_000L }

    internal data class CacheKey(
        val type: SourceId,
        val chapterId: String,
        val generation: Long = 0L,
        val scopeKey: String = "",
    )

    internal data class WriteToken(
        val globalVersion: Long,
        val chapterVersion: Long,
    )

    private data class CacheEntry(
        val pages: List<PageImage>,
        val expiresAtMs: Long?,
    )

    private var globalVersion: Long = 0L
    private val chapterVersions = HashMap<String, Long>()

    private val cache = object : LinkedHashMap<CacheKey, CacheEntry>(CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, CacheEntry>) =
            size > CAPACITY
    }

    internal fun captureToken(type: SourceId, chapterId: String): WriteToken = synchronized(cache) {
        WriteToken(
            globalVersion = globalVersion,
            chapterVersion = chapterVersions[chapterTag(type, chapterId)] ?: 0L,
        )
    }

    fun get(
        type: SourceId,
        chapterId: String,
        generation: Long = 0L,
        scopeKey: String = "",
    ): List<PageImage>? = synchronized(cache) {
        val k = CacheKey(type, chapterId, generation, scopeKey)
        val entry = cache[k] ?: return@synchronized null
        val exp = entry.expiresAtMs
        if (exp != null && clockMillis() >= exp) {
            cache.remove(k)
            return@synchronized null
        }
        entry.pages
    }

    fun put(
        type: SourceId,
        chapterId: String,
        pages: List<PageImage>,
        generation: Long = 0L,
        scopeKey: String = "",
        ttlMs: Long? = null,
    ) {
        if (pages.isEmpty()) return
        val token = captureToken(type, chapterId)
        putIfFresh(type, chapterId, pages, token, generation, scopeKey, ttlMs)
    }

    /** 仅当 [token] 尚未被 [invalidate] 或 [clear] 作废时才写入缓存，防止在途旧请求晚到回填。 */
    internal fun putIfFresh(
        type: SourceId,
        chapterId: String,
        pages: List<PageImage>,
        token: WriteToken,
        generation: Long = 0L,
        scopeKey: String = "",
        ttlMs: Long? = null,
    ): Boolean {
        if (pages.isEmpty()) return false
        val effectiveTtl = ttlMs ?: if (pages.any { !it.ticket.isNullOrBlank() }) DEFAULT_TICKET_TTL_MS else null
        if (effectiveTtl != null && effectiveTtl <= 0L) return false
        synchronized(cache) {
            val tag = chapterTag(type, chapterId)
            val currentChapterVersion = chapterVersions[tag] ?: 0L
            if (token.globalVersion != globalVersion || token.chapterVersion != currentChapterVersion) {
                return false
            }
            val expiresAt = effectiveTtl?.let { clockMillis() + it }
            cache[CacheKey(type, chapterId, generation, scopeKey)] = CacheEntry(pages, expiresAt)
            return true
        }
    }

    fun invalidate(type: SourceId, chapterId: String) {
        synchronized(cache) {
            val tag = chapterTag(type, chapterId)
            chapterVersions[tag] = (chapterVersions[tag] ?: 0L) + 1L
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val k = it.next().key
                if (k.type == type && k.chapterId == chapterId) it.remove()
            }
        }
    }

    fun clear() = synchronized(cache) {
        globalVersion++
        chapterVersions.clear()
        cache.clear()
    }

    private fun chapterTag(type: SourceId, chapterId: String) = "${type.raw}:$chapterId"
}

/**
 * 给任意源套上「图片列表缓存 + 瞬时失败重试」。
 *
 * 用 Kotlin 的接口委托（`by delegate`）只覆写 [pages]，其余能力原样透传——
 * 新增源不用改任何代码就自动获得这两个能力。
 */
internal class CachedPages(
    private val delegate: SourceAdapter,
    private val generation: Long = 0L,
    private val scopeKeyProvider: () -> String = { "" },
    private val ticketTtlMs: Long? = null,
) : SourceAdapter by delegate {

    private class ChapterGate(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val gates = mutableMapOf<String, ChapterGate>()

    override suspend fun pages(chapterId: String): List<PageImage> {
        currentCoroutineContext().ensureActive()
        val scopeKey = scopeKeyProvider()
        PageCache.get(delegate.id, chapterId, generation, scopeKey)?.let { return it }
        val gateKey = "$generation:$scopeKey:$chapterId"
        val gate = synchronized(gates) {
            gates.getOrPut(gateKey) { ChapterGate() }.also { it.users++ }
        }
        try {
            return gate.mutex.withLock {
                currentCoroutineContext().ensureActive()
                PageCache.get(delegate.id, chapterId, generation, scopeKey)?.let { return@withLock it }
                // CONSTRAINT: 必须在发起网络请求前捕获写入令牌，确保请求期间若发生 invalidate/clear，旧结果不会回填污染缓存。
                val token = PageCache.captureToken(delegate.id, chapterId)
                retryOnce(delegate.id) { delegate.pages(chapterId) }.also { fetched ->
                    PageCache.putIfFresh(
                        type = delegate.id,
                        chapterId = chapterId,
                        pages = fetched,
                        token = token,
                        generation = generation,
                        scopeKey = scopeKey,
                        ttlMs = ticketTtlMs,
                    )
                }
            }
        } finally {
            synchronized(gates) {
                if (--gate.users == 0) gates.remove(gateKey)
            }
        }
    }
}

/**
 * 源站条目失效（404）。
 *
 * 部分站点会**按标题重新生成 slug**——源站改了拼音/补了字，旧地址就直接 404，
 * 而我们书架里存的是当时那个旧地址。症状就是「网页打不开」「该话没有图片」全来了。
 */
val Throwable.isGoneError: Boolean
    get() = message.orEmpty().contains("HTTP 404")

/** 配额类错误：重试没有意义（还白烧一次请求），直接抛给 UI 提示用户登录/换源。 */
val Throwable.isQuotaError: Boolean
    get() {
        val msg = message.orEmpty()
        return msg.contains("quota", ignoreCase = true) ||
            msg.contains("配额") ||
            msg.contains("额度")
    }

/** 明确的业务拒绝不自动重试；HTTP 408和5xx仍保留原有瞬时重试。 */
internal fun isNonRetryableSourceError(error: Throwable, sourceId: SourceId? = null): Boolean {
    if (error is SourceRestrictedException || error.isQuotaError) return true
    if (error is HttpException) {
        if (error.status == 210 || (error.status in 400..499 && error.status != 408)) return true
        if (sourceId != null && error.status in SourceRegistry.capabilitiesOf(sourceId).download.nonRetryableStatuses) {
            return true
        }
    }
    return false
}

internal val Throwable.isNonRetryableSourceError: Boolean
    get() = isNonRetryableSourceError(this, sourceId = null)

/**
 * 瞬时失败重试一次（网络抖动、源站 5xx）。
 *
 * 只重试一次：这是给「偶发失败」用的，不是给持续故障用的——重试太多次只会让用户等更久，
 * 而且配额类错误每次重试都在真实消耗额度。
 */
internal suspend fun <T> retryOnce(block: suspend () -> T): T = retryOnce(sourceId = null, block = block)

internal suspend fun <T> retryOnce(sourceId: SourceId?, block: suspend () -> T): T = try {
    block()
} catch (e: Exception) {
    if (e is kotlinx.coroutines.CancellationException || isNonRetryableSourceError(e, sourceId)) throw e
    delay(400)
    block()
}
