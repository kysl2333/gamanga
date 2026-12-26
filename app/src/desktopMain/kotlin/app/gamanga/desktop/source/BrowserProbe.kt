package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.webview.BrowserUiState
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.core.webview.JcefWebViewHost
import app.gamanga.desktop.core.webview.OsrRenderMode
import app.gamanga.desktop.core.webview.createAndHandOffHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/** 结构化解析后的探针页面来源与规范路径。 */
internal data class ParsedProbeUrl(
    val scheme: String,
    val host: String,
    val effectivePort: Int,
    val canonicalPath: String,
    val rawQuery: String,
)

/** 解析 http/https URL 为结构化来源；拒绝空串、非 http(s) 协议（如 about:blank / chrome-error / data:）及无主机名地址。 */
internal fun parseProbeUrl(rawUrl: String?): ParsedProbeUrl? {
    val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val effectivePort = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
    val rawPath = uri.path.orEmpty()
    val normalizedPath = rawPath.replace(Regex("/{2,}"), "/").trimEnd('/')
    val rawQuery = uri.rawQuery.orEmpty()
    return ParsedProbeUrl(
        scheme = scheme,
        host = host,
        effectivePort = effectivePort,
        canonicalPath = normalizedPath,
        rawQuery = rawQuery,
    )
}

/** 从域名或完整 URL 中提取规范化主机名（小写、去掉末尾点与首部 www.，拒绝非法字符与 IPv6 字面量）。 */
internal fun extractProbeHost(hostOrUrl: String?): String? {
    val raw = hostOrUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (raw.any { it.isWhitespace() } || '@' in raw || '*' in raw || '[' in raw || ']' in raw) {
        return null
    }
    val parsedHost = if ("://" in raw) {
        runCatching { URI(raw).host }.getOrNull()
    } else {
        raw.substringBefore('/').substringBefore(':').substringBefore('?').substringBefore('#')
    }
    return parsedHost?.lowercase()?.trim()?.trimEnd('.')?.removePrefix("www.")?.takeIf { it.isNotEmpty() }
}

/**
 * 校验实际主机名是否属于期望主机或显式允许的别名域名（仅允许精确匹配、www. 等价或子域点边界匹配，禁止整串子串匹配）。
 */
internal fun matchesProbeHost(
    actualHost: String,
    expectedHost: String?,
    allowedHostAliases: Set<String> = emptySet(),
): Boolean {
    val normalizedActual = actualHost.lowercase().trim().removePrefix("www.")
    if (normalizedActual.isEmpty()) return false
    val allowed = buildSet {
        extractProbeHost(expectedHost)?.let(::add)
        allowedHostAliases.forEach { alias -> extractProbeHost(alias)?.let(::add) }
    }
    if (allowed.isEmpty()) return true
    return allowed.any { candidate ->
        normalizedActual == candidate || normalizedActual.endsWith(".$candidate")
    }
}

/**
 * 结构化比对两个页面 URL 是否指向同一目标页，用于安全复用已打开页面。
 *
 * CONSTRAINT: 必须同时核对 scheme、有效端口、规范主机（含显式允许别名）、规范路径与查询串，
 * 避免跨协议/跨端口误复用。
 */
internal fun isSamePageUrl(
    currentUrl: String?,
    targetUrl: String,
    allowedHostAliases: Set<String> = emptySet(),
): Boolean {
    val cur = parseProbeUrl(currentUrl) ?: return false
    val tgt = parseProbeUrl(targetUrl) ?: return false
    if (cur.scheme != tgt.scheme || cur.effectivePort != tgt.effectivePort) return false
    if (!matchesProbeHost(cur.host, tgt.host, allowedHostAliases)) return false
    return cur.canonicalPath == tgt.canonicalPath && cur.rawQuery == tgt.rawQuery
}

/**
 * 结构化校验浏览器探针是否已真正落地到目标来源与规范路径。
 *
 * CONSTRAINT: 禁止使用整 URL 子串 `contains` 或裸 `startsWith` 前缀匹配，
 * 防止错误来源、不同端口或同前缀不同路径被误判为已落地。
 */
internal fun isProbeLanded(
    actualUrl: String?,
    targetUrl: String,
    expectHost: String? = null,
    allowedHostAliases: Set<String> = emptySet(),
    requireTargetPathMatch: Boolean = false,
    allowCrossHostRedirect: Boolean = false,
    excludeUrl: String? = null,
): Boolean {
    val actual = parseProbeUrl(actualUrl) ?: return false
    if (excludeUrl != null && isSamePageUrl(actualUrl, excludeUrl)) {
        return false
    }
    if (allowCrossHostRedirect) {
        if (actual.scheme != "http" && actual.scheme != "https") return false
        return actual.host.isNotBlank()
    }
    val target = parseProbeUrl(targetUrl)
    if (target != null) {
        if (actual.scheme != target.scheme || actual.effectivePort != target.effectivePort) {
            return false
        }
    }
    val primaryHost = expectHost?.takeIf { it.isNotBlank() } ?: target?.host
    if (!matchesProbeHost(actual.host, primaryHost, allowedHostAliases)) {
        return false
    }
    if (requireTargetPathMatch && target != null) {
        if (actual.canonicalPath != target.canonicalPath) return false
        if (target.rawQuery.isNotEmpty() && actual.rawQuery != target.rawQuery) return false
    }
    return true
}

/** 判断隐藏探针是否已明确落入本轮主帧加载失败终态（排除仍在加载中、旧错误序号或非本轮目标错误）。 */
internal fun isProbeFastFailState(
    state: BrowserUiState,
    baselineErrorSeq: Long,
    targetUrl: String? = null,
): Boolean {
    if (state.loadErrorSeq <= baselineErrorSeq) return false
    if (state.mainFrameLoadError.isNullOrBlank() || state.isLoading) return false
    val errUrl = state.mainFrameErrorUrl
    if (!targetUrl.isNullOrBlank() && !errUrl.isNullOrBlank()) {
        val targetHost = extractProbeHost(targetUrl)
        val errHost = extractProbeHost(errUrl)
        if (targetHost != null && errHost != null && targetHost != errHost) {
            return false
        }
    }
    return parseProbeUrl(state.url) == null
}

/**
 * 浏览器探针的本轮回执与分块协议。
 *
 * CONSTRAINT: 每轮求值分配唯一 roundId（nonce），长度阶段与分块阶段均校验 roundId、阶段标记与最大长度上限，
 * 在分配缓冲前拦截超长标题或超限声明长度，丢弃迟到或非本轮的异步回调。
 */
internal object ProbeReceiptProtocol {
    const val PREFIX = "GAJS:"
    const val CHUNK_SIZE = 2_000
    const val MAX_TITLE_CHARS = 4_096
    const val MAX_PAYLOAD_CHARS = 2 * 1024 * 1024

    private val seqGen = AtomicLong(0L)
    private val rng = SecureRandom()

    fun nextRoundId(): String {
        val seq = seqGen.incrementAndGet()
        val rand = rng.nextInt(0x100000).toString(16).padStart(5, '0')
        return "r${seq}_$rand"
    }

    sealed interface LengthReceipt {
        data class Ready(val length: Int) : LengthReceipt
        data class Error(val message: String) : LengthReceipt
        data object Pending : LengthReceipt
        data object Ignored : LengthReceipt
    }

    fun parseLengthReceipt(
        title: String?,
        expectedRoundId: String,
        maxTitleChars: Int = MAX_TITLE_CHARS,
        maxPayloadChars: Int = MAX_PAYLOAD_CHARS,
    ): LengthReceipt {
        if (title == null || title.length > maxTitleChars) return LengthReceipt.Ignored
        val roundPrefix = "$PREFIX$expectedRoundId:"
        if (!title.startsWith(roundPrefix)) return LengthReceipt.Ignored
        val body = title.substring(roundPrefix.length)
        if (body.startsWith("ERR:")) {
            return LengthReceipt.Error(body.removePrefix("ERR:"))
        }
        if (body.startsWith("L:") && body.endsWith(":E")) {
            val rawLen = body.substring(2, body.length - 2)
            val parsed = rawLen.toIntOrNull() ?: return LengthReceipt.Ignored
            return when {
                parsed > maxPayloadChars -> LengthReceipt.Error("probe payload length exceeds limit: $parsed")
                parsed <= 0 -> LengthReceipt.Pending
                else -> LengthReceipt.Ready(parsed)
            }
        }
        return LengthReceipt.Ignored
    }

    fun parseChunkReceipt(
        title: String?,
        expectedRoundId: String,
        expectedSeq: Int,
        maxChunkChars: Int = CHUNK_SIZE,
        maxTitleChars: Int = MAX_TITLE_CHARS,
    ): String? {
        if (title == null || title.length > maxTitleChars) return null
        val header = "$PREFIX$expectedRoundId:C:$expectedSeq:"
        if (!title.startsWith(header)) return null
        val data = title.substring(header.length)
        if (data.length > maxChunkChars) return null
        return data
    }

    fun buildStoreScript(roundId: String, expression: String): String = """
        (function(rid){
          var kP = '__gaP_' + rid;
          var kE = '__gaE_' + rid;
          var kW = '__gaW_' + rid;
          if (window[kW] === true) return;
          window[kP] = null;
          window[kE] = null;
          window[kW] = false;
          try {
            var v = ($expression);
            if (v && typeof v.then === 'function') {
              window[kW] = true;
              v.then(function(x){
                window[kP] = JSON.stringify(x);
              }).catch(function(e){
                window[kE] = String(e && e.message || e);
              });
              return;
            }
            window[kP] = JSON.stringify(v === undefined ? null : v);
          } catch (e) {
            window[kE] = String(e && e.message || e);
          }
        })('$roundId');
    """.trimIndent()

    fun buildLengthQueryScript(roundId: String): String = """
        (function(rid){
          var kP = '__gaP_' + rid;
          var kE = '__gaE_' + rid;
          if (window[kE]) {
            var err = String(window[kE]).slice(0, 512);
            try { delete window[kP]; delete window[kE]; delete window['__gaW_' + rid]; } catch (_) {}
            document.title = '${PREFIX}' + rid + ':ERR:' + err;
            return;
          }
          var p = window[kP];
          var len = (p === null || p === 'null' || p === undefined || typeof p !== 'string') ? -1 : p.length;
          document.title = '${PREFIX}' + rid + ':L:' + len + ':E';
        })('$roundId');
    """.trimIndent()

    fun buildChunkQueryScript(
        roundId: String,
        seq: Int,
        offset: Int,
        chunkSize: Int = CHUNK_SIZE,
    ): String = """
        (function(rid){
          var kP = '__gaP_' + rid;
          var p = typeof window[kP] === 'string' ? window[kP] : '';
          var slice = p.substr($offset, $chunkSize);
          if ($offset + $chunkSize >= p.length) {
            try { delete window[kP]; delete window['__gaE_' + rid]; delete window['__gaW_' + rid]; } catch (_) {}
          }
          document.title = '${PREFIX}' + rid + ':C:$seq:' + slice;
        })('$roundId');
    """.trimIndent()
}

/** 判断隐藏浏览器探针本次是否需要执行真实页面导航（无复用会话、禁止同页复用或当前页 URL 不匹配时为 true）。 */
internal fun shouldNavigateProbe(
    hasReusedHost: Boolean,
    reusePage: Boolean,
    currentUrl: String?,
    targetUrl: String,
    allowedHostAliases: Set<String> = emptySet(),
): Boolean = !hasReusedHost || !(reusePage && isSamePageUrl(currentUrl, targetUrl, allowedHostAliases))

/** 在确认需要导航时才调用准入钩子（如限流许可与熔断复核）；同页复用直接放行且不消耗许可。 */
internal suspend fun runProbeNavigationGate(
    hasReusedHost: Boolean,
    reusePage: Boolean,
    currentUrl: String?,
    targetUrl: String,
    beforeNavigate: (suspend () -> Unit)?,
    allowedHostAliases: Set<String> = emptySet(),
): Boolean {
    val needsNavigation = shouldNavigateProbe(
        hasReusedHost = hasReusedHost,
        reusePage = reusePage,
        currentUrl = currentUrl,
        targetUrl = targetUrl,
        allowedHostAliases = allowedHostAliases,
    )
    if (needsNavigation) {
        beforeNavigate?.invoke()
    }
    return needsNavigation
}

object BrowserProbe {

    private const val OK = "GAJS:"

    /** 页面加载完先静置一段时间，等懒加载把图片插进 DOM。 */
    private const val SETTLE_MS = 2_500L

    /** 轮询间隔。太密会给渲染进程添无谓的 eval 负担。 */
    /**
     * 反复求值的间隔（从 600 降到 400）：搜索结果在 400~800ms 内就渲染完，
     * 600ms 的粒度会白等半拍。降太快会给渲染进程添无谓的 eval 负担，400 是折中。
     */
    private const val POLL_MS = 400L

    /** 隐藏浏览器复用窗口（秒级）。太短没收益，太长白占 CEF 进程。 */
    private const val SESSION_TTL_MS = 45_000L

    /** 标题传数据的分块大小。document.title 约 4KB 会截断，2000 留足余量。 */
    private const val CHUNK = ProbeReceiptProtocol.CHUNK_SIZE

    /**
     * 探针通道数：**0 = 交互（搜索/详情）**，**1 = 后台（取图/下载）**。
     *
     * 加：原来只有一把锁，下载 4 章（每章 ~8 秒）时用户去搜索要排队 30 秒，
     * 体感就是「程序卡了」。分两条通道后，交互请求不再被后台任务堵住。
     * 每条通道各自持有一个隐藏浏览器（CEF 的 browser 实例很轻，共享同一进程）。
     */
    private val LANES = 2

    /** 每通道一把锁：同一通道内串行（并发风暴防护），通道之间并行。 */
    private val laneLocks = Array(LANES) { Mutex() }

    /**
     * **隐藏浏览器复用**。
     *
     * 每次新建 `JcefWebViewHost` 要 3~4 秒（CEF browser 创建 + 首屏），而一次搜索
     * 全程只有 7 秒左右——一半时间花在建浏览器上。这里把上一个 host 留着，
     * [SESSION_TTL_MS] 内直接复用它导航到新地址，省掉重建开销。
     *
     * 过期后由下一次调用负责关闭（不另起定时器）。
     */
    private val sessionLock = Any()
    private val sessionHosts = arrayOfNulls<JcefWebViewHost>(LANES)
    private val sessionAt = LongArray(LANES)
    private val idleReaper: java.util.concurrent.ScheduledExecutorService =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "probe-session-reaper").apply { isDaemon = true }
        }.also { exec ->
            exec.scheduleAtFixedRate(
                { runCatching { evictExpiredSessions() } },
                60L,
                60L,
                java.util.concurrent.TimeUnit.SECONDS,
            )
        }

    private fun evictExpiredSessions() {
        val now = System.currentTimeMillis()
        val expired = mutableListOf<JcefWebViewHost>()
        synchronized(sessionLock) {
            for (lane in 0 until LANES) {
                val h = sessionHosts[lane] ?: continue
                if (now - sessionAt[lane] > SESSION_TTL_MS) {
                    sessionHosts[lane] = null
                    sessionAt[lane] = 0L
                    expired += h
                }
            }
        }
        expired.forEach { runCatching { it.close() } }
    }

    /** 主动销毁所有缓存的隐藏探针宿主（供 CefRuntime.dispose() 退出前调用）。 */
    internal fun closeAllSessions() {
        val toClose = mutableListOf<JcefWebViewHost>()
        synchronized(sessionLock) {
            for (lane in 0 until LANES) {
                sessionHosts[lane]?.let { toClose += it }
                sessionHosts[lane] = null
                sessionAt[lane] = 0L
            }
        }
        toClose.forEach { runCatching { it.close() } }
        runCatching { idleReaper.shutdownNow() }
    }

    private fun takeSession(lane: Int): JcefWebViewHost? {
        val expired: JcefWebViewHost?
        val active: JcefWebViewHost?
        synchronized(sessionLock) {
            val h = sessionHosts[lane]
            if (h == null) {
                expired = null
                active = null
            } else if (System.currentTimeMillis() - sessionAt[lane] > SESSION_TTL_MS) {
                sessionHosts[lane] = null
                sessionAt[lane] = 0L
                expired = h
                active = null
            } else {
                sessionHosts[lane] = null
                expired = null
                active = h
            }
        }
        expired?.let { runCatching { it.close() } }
        active?.let { runCatching { it.resumeFramePump() } }
        return active
    }

    /** 回收 host：留着复用（带时间戳），不立即关闭。 */
    private fun keepSession(lane: Int, host: JcefWebViewHost) {
        val displaced: JcefWebViewHost?
        synchronized(sessionLock) {
            displaced = sessionHosts[lane]?.takeIf { it !== host }
            sessionHosts[lane] = host
            sessionAt[lane] = System.currentTimeMillis()
        }
        displaced?.let { runCatching { it.close() } }
        // 空闲期停掉帧泵：否则每 33ms 还在渲染一帧，白占 CPU
        runCatching { host.pauseFramePump() }
    }

    /**
     * 打开 [url]，等页面就绪后反复执行 [expression]（JS 表达式，返回可 JSON 序列化的值），
     * 直到拿到非 null 结果或超时。返回 JSON 字符串，失败返回 null。
     *
     * **串行化**：每次求值都会建一个隐藏浏览器（GLCanvas + CEF browser + 整页加载）。
     * 用户快速切话时会并发起多个求值，隐藏浏览器互相抢 EDT / 显存 / CPU，
     * 表现为「切话过快就取图失败，过一会儿重试就好」。用一把互斥锁保证一次只有一个探针，
     * 且等待全部是可取消的（`delay` 而非 `Thread.sleep`）——被取消的探针立刻收工，
     * 不会占着资源跑满超时。后启动的求值拿到锁后先检查取消，已被替代的直接退出。
     */
    suspend fun evalJson(
        url: String,
        expression: String,
        timeoutMs: Long = 25_000,
        /**
         * true = 表达式只求值一次，之后只轮询结果长度。
         *
         * 给 **Promise 表达式**（`fetch(...).then(r=>r.json())`）用：每轮重新求值会
         * 重新发一次请求、并把 `__gaP` 重置回 null，永远等不到结果。
         * 同步表达式保持「反复求值直到长度稳定」——那是等懒加载把 DOM 插完的机制。
         */
        evaluateOnce: Boolean = false,
        /**
         * 期望落地的域名（如目标站点主域）。
         *
         * **必须校验**（实测索失败，浏览器显示网页加载失败
         * 然后过几秒恢复」）：CEF 首次加载失败时 `isLoading` 会先变 false、url 变成
         * `chrome-error://...` 或空——旧的 `awaitLoaded` 只看 isLoading，于是在**错误页**
         * 上下文里执行 fetch，必然失败。给了 [expectHost] 就一直等到真正落在目标站点上。
         */
        expectHost: String? = null,
        /**
         * 页面就绪后的静置时长（默认 [SETTLE_MS]）。
         *
         * 给「只需 JS 渲染一屏」的页面（搜索页/详情页）调小能省 1~1.5 秒；
         * 依赖懒加载逐批插入的页面（章节图片）保持默认。
         */
        settleMs: Long = SETTLE_MS,
        /**
         * 结果长度要连续多少轮不变才算「稳定」。
         *
         * 默认 1（两次求值一样就收工）——对「一屏渲染完就不变」的页面够用。
         * 但**懒加载/逐张解密的页面**（图片由前端脚本逐张解密后插入）
         * 需要更大值，否则抓到前 3 张就提前返回（实测加载
         * 3 张漫画页」）。
         */
        stableRoundsRequired: Int = 1,
        /** 通道：0 = 交互（默认），1 = 后台（取图/下载）。见 [laneLocks]。 */
        lane: Int = 0,
        /** 同一章节的解密→DOM回落可复用当前页面，避免再次发整页请求。 */
        reusePage: Boolean = false,
        /** 仅在确认需要真实新建或导航页面时触发的准入钩子（如限流许可与熔断复核）；同页复用时不触发。 */
        beforeNavigate: (suspend () -> Unit)? = null,
        /** 显式允许的合法迁移/镜像域名别名（如同一站点的备用域名）。 */
        allowedHostAliases: Set<String> = emptySet(),
        /** 允许站点 3xx/JS 跨域名跳转落地（调用方须在取回结果后对落地 URL 二次做 SSRF 校验）。 */
        allowCrossHostRedirect: Boolean = false,
    ): String? =
        withContext(Dispatchers.IO) {
            val safeLane = lane.coerceIn(0, LANES - 1)
            laneLocks[safeLane].withLock {
                // 排队期间调用方可能已被取消（用户又切话了）——别为废弃请求建浏览器
                currentCoroutineContext().ensureActive()
                CefRuntime.ensureStarted()
                val reused = takeSession(safeLane)
                val needsNavigation = try {
                    // CONSTRAINT: 仅在确认需要真实导航时消耗限流许可并复核熔断；同页复用若因并发交错或会话过期回落为导航，会在此重新准入。
                    runProbeNavigationGate(
                        hasReusedHost = reused != null,
                        reusePage = reusePage,
                        currentUrl = reused?.uiState?.value?.url,
                        targetUrl = url,
                        beforeNavigate = beforeNavigate,
                        allowedHostAliases = allowedHostAliases,
                    )
                } catch (e: Throwable) {
                    if (reused != null) keepSession(safeLane, reused)
                    throw e
                }
                currentCoroutineContext().ensureActive()
                var ownedHost: JcefWebViewHost? = reused
                val host = reused ?: try {
                    createAndHandOffHost(
                        createDispatcher = Dispatchers.IO,
                        create = {
                            JcefWebViewHost(
                                initialUrl = url,
                                forceFrames = true,
                                renderMode = OsrRenderMode.HIDDEN_PROBE,
                            )
                        },
                        handOff = { created -> ownedHost = created },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    AppLog.w("Probe", "failed to create hidden browser host: $url", t)
                    return@withLock null
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val roundId = ProbeReceiptProtocol.nextRoundId()
                // CONSTRAINT: Fresh hosts start initialUrl navigation asynchronously before this line;
                // use baseline 0 so an immediate onLoadError is never masked.
                val baselineErrorSeq = if (reused == null) 0L else host.uiState.value.loadErrorSeq
                var reusable = true
                val previousUrl = if (reused != null && needsNavigation) reused.uiState.value.url else null
                val excludePreviousUrl = if (allowCrossHostRedirect &&
                    !previousUrl.isNullOrBlank() &&
                    !isSamePageUrl(previousUrl, url, allowedHostAliases)
                ) {
                    previousUrl
                } else {
                    null
                }
                try {
                    if (reused != null && needsNavigation) {
                        host.open(url)
                    }
                    if (!host.awaitLoaded(
                            deadline = deadline,
                            targetUrl = url,
                            expectHost = expectHost,
                            allowedHostAliases = allowedHostAliases,
                            requireTargetPathMatch = reused != null && !allowCrossHostRedirect,
                            allowCrossHostRedirect = allowCrossHostRedirect,
                            excludeUrl = excludePreviousUrl,
                            baselineErrorSeq = baselineErrorSeq,
                        )
                    ) {
                        AppLog.w("Probe", "page not loaded in time: $url (last=${host.uiState.value.url})")
                        // finally 统一关闭，避免关闭后又被放回复用池。
                        reusable = false
                        return@withLock null
                    }
                    val landedHostAfterLoad = if (allowCrossHostRedirect) {
                        parseProbeUrl(host.uiState.value.url)?.host
                    } else {
                        null
                    }
                    val effectiveExpectHost = landedHostAfterLoad ?: expectHost
                    val effectiveTargetUrl = if (allowCrossHostRedirect) {
                        host.uiState.value.url.takeIf { it.isNotBlank() } ?: url
                    } else {
                        url
                    }
                    // 绑定本轮回执标识并清空上一轮缓存，避免复用 host 时读到旧 JSON 或迟到回调
                    host.executeJavaScript(
                        "window.__gaRound='$roundId';window.__gaP=null;window.__gaErr=null;window.__gaWasPromise=false;window.__gaEmptyPoll=0;document.title='';"
                    )

                    // 装一条自维持 rAF 循环：离屏浏览器只在持续请求帧时才稳定触发 rAF 懒加载。
                    host.executeJavaScript(
                        """
                        (function(){
                          if (window.__gaKeepAlive) return;
                          window.__gaKeepAlive = { n: 0 };
                          (function loop(){ window.__gaKeepAlive.n++; requestAnimationFrame(loop); })();
                        })()
                        """.trimIndent()
                    )
                    val settleBudget = (deadline - System.currentTimeMillis()).coerceAtLeast(0L)
                    if (settleMs > 0L && settleBudget > 0L) {
                        delay(minOf(settleMs, settleBudget))
                    }
                    // CONSTRAINT: settle 期间页面可能发生 JS/Meta 跳转；初载完成后锁定落地域名，防止漂移到白名单外上下文。
                    val postSettleUrl = host.uiState.value.url
                    if (!isProbeLanded(
                            actualUrl = postSettleUrl,
                            targetUrl = effectiveTargetUrl,
                            expectHost = effectiveExpectHost,
                            allowedHostAliases = allowedHostAliases,
                            requireTargetPathMatch = reused != null && !allowCrossHostRedirect,
                            allowCrossHostRedirect = false,
                        )
                    ) {
                        AppLog.w("Probe", "page drifted off allowed origin during settle: $url (now=$postSettleUrl)")
                        reusable = false
                        return@withLock null
                    }

                    val store = ProbeReceiptProtocol.buildStoreScript(roundId, expression)
                    val lengthQuery = ProbeReceiptProtocol.buildLengthQueryScript(roundId)

                    var length = -1
                    var stableRounds = 0
                    var evaluated = false
                    while (System.currentTimeMillis() < deadline) {
                        currentCoroutineContext().ensureActive()
                        if (!isProbeLanded(
                                actualUrl = host.uiState.value.url,
                                targetUrl = effectiveTargetUrl,
                                expectHost = effectiveExpectHost,
                                allowedHostAliases = allowedHostAliases,
                                requireTargetPathMatch = reused != null && !allowCrossHostRedirect,
                                allowCrossHostRedirect = false,
                            )
                        ) {
                            AppLog.w("Probe", "page drifted off allowed origin during poll: $url")
                            reusable = false
                            return@withLock null
                        }
                        if (!evaluateOnce || !evaluated) {
                            host.executeJavaScript(store)
                            evaluated = true
                        }
                        host.executeJavaScript(lengthQuery)
                        val receipt = host.awaitLengthReceipt(roundId, deadline) ?: run {
                            reusable = false
                            return@withLock null
                        }
                        when (receipt) {
                            is ProbeReceiptProtocol.LengthReceipt.Error -> {
                                AppLog.w("Probe", "probe script error ($roundId): ${receipt.message.take(200)}")
                                reusable = false
                                return@withLock null
                            }
                            ProbeReceiptProtocol.LengthReceipt.Pending -> {
                                length = -1
                                stableRounds = 0
                            }
                            is ProbeReceiptProtocol.LengthReceipt.Ready -> {
                                val newLen = receipt.length
                                if (newLen == length) {
                                    if (++stableRounds >= stableRoundsRequired) break
                                } else {
                                    length = newLen
                                    stableRounds = 0
                                }
                            }
                            ProbeReceiptProtocol.LengthReceipt.Ignored -> Unit
                        }
                        delay(POLL_MS)
                    }
                    if (length !in 1..ProbeReceiptProtocol.MAX_PAYLOAD_CHARS) {
                        AppLog.w("Probe", "eval timed out or empty payload: $url (length=$length, evaluateOnce=$evaluateOnce)")
                        reusable = false
                        return@withLock null
                    }

                    // 分块取回：绑定本轮 roundId 与分块序号，并在追加前校验总长度上限。
                    val sb = StringBuilder(length)
                    var offset = 0
                    var seq = 0
                    while (offset < length) {
                        currentCoroutineContext().ensureActive()
                        host.executeJavaScript(
                            ProbeReceiptProtocol.buildChunkQueryScript(roundId, seq, offset, CHUNK)
                        )
                        val chunk = host.awaitChunkReceipt(roundId, seq, deadline)
                        if (chunk == null || sb.length + chunk.length > ProbeReceiptProtocol.MAX_PAYLOAD_CHARS) {
                            reusable = false
                            return@withLock null
                        }
                        sb.append(chunk)
                        offset += CHUNK
                        seq++
                    }
                    val json = sb.toString()
                    if (json.startsWith("GAJS_ERR:")) return@withLock null
                    json
                } finally {
                    val activeHost = ownedHost ?: host
                    if (!reusable || !currentCoroutineContext().isActive) {
                        runCatching { activeHost.close() }
                        synchronized(sessionLock) {
                            if (sessionHosts[safeLane] === activeHost) sessionHosts[safeLane] = null
                        }
                    } else {
                        keepSession(safeLane, activeHost)
                    }
                }
            }
        }

    private suspend fun JcefWebViewHost.awaitLoaded(
        deadline: Long,
        targetUrl: String,
        expectHost: String? = null,
        allowedHostAliases: Set<String> = emptySet(),
        requireTargetPathMatch: Boolean = false,
        allowCrossHostRedirect: Boolean = false,
        excludeUrl: String? = null,
        baselineErrorSeq: Long = 0L,
    ): Boolean {
        var fastFailStreak = 0
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val s = uiState.value
            val landed = isProbeLanded(
                actualUrl = s.url,
                targetUrl = targetUrl,
                expectHost = expectHost,
                allowedHostAliases = allowedHostAliases,
                requireTargetPathMatch = requireTargetPathMatch,
                allowCrossHostRedirect = allowCrossHostRedirect,
                excludeUrl = excludeUrl,
            )
            if (!s.isLoading && landed) return true
            if (isProbeFastFailState(s, baselineErrorSeq, targetUrl)) {
                if (++fastFailStreak >= 2) {
                    AppLog.w("Probe", "page load failed fast: $targetUrl (${s.mainFrameLoadError})")
                    return false
                }
            } else {
                fastFailStreak = 0
            }
            delay(50)
        }
        return false
    }

    /** 等到本轮 [roundId] 的长度阶段回执或错误回执，丢弃非本轮与非本阶段的标题。 */
    private suspend fun JcefWebViewHost.awaitLengthReceipt(
        roundId: String,
        deadline: Long,
    ): ProbeReceiptProtocol.LengthReceipt? {
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val parsed = ProbeReceiptProtocol.parseLengthReceipt(uiState.value.title, roundId)
            if (parsed != ProbeReceiptProtocol.LengthReceipt.Ignored) return parsed
            delay(50)
        }
        return null
    }

    /** 等到本轮 [roundId] 对应序号 [seq] 的分块回执，丢弃非本轮或乱序分块。 */
    private suspend fun JcefWebViewHost.awaitChunkReceipt(
        roundId: String,
        seq: Int,
        deadline: Long,
    ): String? {
        while (System.currentTimeMillis() < deadline) {
            currentCoroutineContext().ensureActive()
            val chunk = ProbeReceiptProtocol.parseChunkReceipt(uiState.value.title, roundId, seq)
            if (chunk != null) return chunk
            delay(30)
        }
        return null
    }
}
