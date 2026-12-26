package app.gamanga.desktop.plugin

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.core.webview.ExportedCefCookie
import app.gamanga.desktop.core.webview.exportCefCookiesDetailed
import app.gamanga.desktop.core.webview.exportCefCookiesReadOnly
import app.gamanga.desktop.core.webview.observedCefUserAgent
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.BrowserNavPacerConfig
import app.gamanga.desktop.source.BrowserNavPacerRegistry
import app.gamanga.desktop.source.BrowserProbe
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceBrowserPolicy
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.extractProbeHost
import app.gamanga.desktop.source.matchesProbeHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** 插件向宿主浏览器探针发起的单次受控求值请求。 */
data class PluginBrowserEvalRequest(
    val url: String,
    val expression: String,
    val timeoutMs: Long = 25_000L,
    val evaluateOnce: Boolean = false,
    val expectHost: String? = null,
    val settleMs: Long = 2_500L,
    val stableRoundsRequired: Int = 1,
    val lane: Int = 0,
    val reusePage: Boolean = false,
    val allowedHostAliases: Set<String> = emptySet(),
    val beforeNavigate: (suspend () -> Unit)? = null,
)

/** 通用 WAF/质询页在真实浏览器内核中过盾后的结果（Cookie + 匹配 UA）。 */
data class PluginChallengeSolveResult(
    val cookies: Map<String, String> = emptyMap(),
    val userAgent: String? = null,
    val solved: Boolean = false,
)

/** 在真实浏览器内核（BoringSSL TLS + Cookie Store）中直接代发同源请求的结果。 */
data class PluginBrowserHttpResult(
    val status: Int,
    val body: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val cookies: Map<String, String> = emptyMap(),
    val userAgent: String? = null,
)

/**
 * 可选隐藏浏览器宿主后端抽象。
 *
 * 生产环境默认使用 [JcefPluginBrowserBackend]（复用 `BrowserProbe` + `CefRuntime` 按需懒启动）；
 * 单元测试可注入轻量 Stub 实现，零 JCEF 依赖验证域名白名单、限速、熔断与 Cookie 隔离。
 */
interface PluginBrowserBackend {
    fun isRuntimeAvailable(): Boolean = false
    suspend fun evalJson(request: PluginBrowserEvalRequest): String?
    suspend fun exportCookies(domain: String, timeoutMs: Long = 3_000L): Map<String, String>
    suspend fun exportDetailedCookies(
        domain: String,
        timeoutMs: Long = 3_000L,
    ): List<ExportedCefCookie> = exportCookies(domain, timeoutMs).map { (k, v) ->
        ExportedCefCookie(
            name = k,
            value = v,
            domain = domain,
            path = "/",
            secure = null,
            httpOnly = true,
        )
    }

    fun browserUserAgent(): String? = null

    suspend fun solveChallenge(
        url: String,
        expectHost: String,
        timeoutMs: Long = 12_000L,
    ): PluginChallengeSolveResult = PluginChallengeSolveResult()

    suspend fun fetchThroughBrowser(
        request: PluginHttpRequest,
        challengeUrl: String,
        expectHost: String,
        timeoutMs: Long = 18_000L,
        allowLoopbackForTest: Boolean = false,
    ): PluginBrowserHttpResult? = null

    suspend fun fetchImageBytesThroughBrowser(
        url: String,
        headers: Map<String, String>,
        expectHost: String,
        timeoutMs: Long = 16_000L,
        allowLoopbackForTest: Boolean = false,
    ): ByteArray? = null
}

/** 基于 JCEF 隐藏探针与全局 Cookie Store 的生产级浏览器后端。 */
object JcefPluginBrowserBackend : PluginBrowserBackend {
    private val json = Json { ignoreUnknownKeys = true }
    // CONSTRAINT: Keep body cap well below ProbeReceiptProtocol.MAX_PAYLOAD_CHARS (2 MiB)
    // so JSON escaping of quotes/newlines/control chars cannot overflow the probe receipt.
    private const val MAX_BROWSER_FETCH_BODY_CHARS = 1_000_000

    private val FORBIDDEN_BROWSER_FETCH_HEADERS = setOf(
        "host",
        "origin",
        "referer",
        "user-agent",
        "cookie",
        "accept-encoding",
        "content-length",
        "connection",
        "upgrade",
        "te",
        "trailer",
        "keep-alive",
    )

    // CONSTRAINT: Poll until common WAF/JS challenge interstitials finish redirecting or
    // rendering real content, then capture both the landed href and exact Chromium UA.
    private const val CHALLENGE_SOLVE_EXPRESSION =
        "(function(){" +
            "var href=String(location.href||'');" +
            "var lowerHref=href.toLowerCase();" +
            "var title=String(document.title||'').toLowerCase();" +
            "if(document.readyState==='loading')return null;" +
            "if(lowerHref.indexOf('/__gatekeeper_challenge')>=0||lowerHref.indexOf('/cdn-cgi/challenge-platform')>=0)return null;" +
            "if(title.indexOf('just a moment')>=0||title.indexOf('attention required')>=0||" +
            "title.indexOf('ddos-guard')>=0||title.indexOf('checking your browser')>=0)return null;" +
            "if(document.querySelector('#challenge-running,#cf-challenge-running,input[name=\"cf-turnstile-response\"]'))return null;" +
            "var bodyText=document.body?String(document.body.innerText||'').slice(0,512).toLowerCase():'';" +
            "if(bodyText.indexOf('challenge_required')>=0||bodyText.indexOf('enable javascript and cookies to continue')>=0)return null;" +
            "return {done:true,ua:String(navigator.userAgent||''),href:href};" +
            "})()"

    override fun isRuntimeAvailable(): Boolean = CefRuntime.isRuntimeInstalled()

    override suspend fun evalJson(request: PluginBrowserEvalRequest): String? {
        if (!CefRuntime.isRuntimeInstalled()) {
            throw PluginExecutionException(
                "未安装内嵌浏览器内核（JCEF），请前往「设置 → AI 与扩展 → 内嵌浏览器内核」下载后再使用此源",
            )
        }
        return BrowserProbe.evalJson(
            url = request.url,
            expression = request.expression,
            timeoutMs = request.timeoutMs,
            evaluateOnce = request.evaluateOnce,
            expectHost = request.expectHost,
            settleMs = request.settleMs,
            stableRoundsRequired = request.stableRoundsRequired,
            lane = request.lane,
            reusePage = request.reusePage,
            beforeNavigate = request.beforeNavigate,
            allowedHostAliases = request.allowedHostAliases,
        )
    }

    override suspend fun exportCookies(domain: String, timeoutMs: Long): Map<String, String> =
        exportCefCookiesReadOnly(domain, timeoutMs)

    override suspend fun exportDetailedCookies(domain: String, timeoutMs: Long): List<ExportedCefCookie> =
        exportCefCookiesDetailed(domain, timeoutMs)

    override fun browserUserAgent(): String? = observedCefUserAgent()

    override suspend fun solveChallenge(
        url: String,
        expectHost: String,
        timeoutMs: Long,
    ): PluginChallengeSolveResult {
        if (!CefRuntime.isRuntimeInstalled()) return PluginChallengeSolveResult()
        val rawJson = BrowserProbe.evalJson(
            url = url,
            expression = CHALLENGE_SOLVE_EXPRESSION,
            timeoutMs = timeoutMs.coerceIn(4_000L, 25_000L),
            evaluateOnce = false,
            expectHost = expectHost,
            settleMs = 1_500L,
            stableRoundsRequired = 1,
            lane = 1,
            reusePage = false,
        )
        val parsed = rawJson?.let { raw ->
            runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        }
        val ua = parsed?.get("ua")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val cookies = exportCefCookiesReadOnly(expectHost, 2_500L)
        return PluginChallengeSolveResult(
            cookies = cookies,
            userAgent = ua,
            solved = parsed != null || cookies.isNotEmpty(),
        )
    }

    private fun exactOriginOf(url: String): String? = Http.canonicalOriginOf(url)

    // CONSTRAINT: Modern WAFs (Cloudflare, nginx Gatekeeper, DDoS-Guard) bind clearance cookies
    // to Chromium's BoringSSL TLS JA3/JA4 & HTTP/2 fingerprint, and some CDNs/proxies terminate
    // JDK HttpClient TLS handshakes. Executing the actual same-origin fetch() inside JCEF after
    // clearing any interstitial solves both universally without per-plugin patches.
    override suspend fun fetchThroughBrowser(
        request: PluginHttpRequest,
        challengeUrl: String,
        expectHost: String,
        timeoutMs: Long,
        allowLoopbackForTest: Boolean,
    ): PluginBrowserHttpResult? {
        if (!CefRuntime.isRuntimeInstalled()) return null
        val validatedReqUrl = try {
            PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                rawUrl = request.url,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, request.url, allowLoopbackForTest),
            )
        } catch (e: Exception) {
            AppLog.w("PluginBrowser", "浏览器直连请求 URL 校验失败（$expectHost）：${e.message}")
            return null
        }
        val validatedChallengeUrl = try {
            PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                rawUrl = challengeUrl,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, challengeUrl, allowLoopbackForTest),
            )
        } catch (e: Exception) {
            AppLog.w("PluginBrowser", "浏览器直连质询 URL 校验失败（$expectHost）：${e.message}")
            return null
        }

        val totalBudgetMs = timeoutMs.coerceIn(5_000L, 25_000L)
        val deadlineMs = System.nanoTime() / 1_000_000L + totalBudgetMs
        fun remainingMs(): Long = (deadlineMs - System.nanoTime() / 1_000_000L).coerceAtLeast(0L)

        val upperMethod = request.method.uppercase()
        val reqOrigin = exactOriginOf(validatedReqUrl)
        // CONSTRAINT: For non-GET/HEAD requests without a distinct challenge URL, navigate Step A
        // to the origin root so GET navigation never hits a mutating API endpoint.
        val effectiveChallengeUrl = if (upperMethod != "GET" &&
            upperMethod != "HEAD" &&
            validatedChallengeUrl == validatedReqUrl &&
            reqOrigin != null
        ) {
            "$reqOrigin/"
        } else {
            validatedChallengeUrl
        }

        val stepARaw = BrowserProbe.evalJson(
            url = effectiveChallengeUrl,
            expression = CHALLENGE_SOLVE_EXPRESSION,
            timeoutMs = remainingMs().coerceIn(4_000L, totalBudgetMs),
            evaluateOnce = false,
            expectHost = expectHost,
            settleMs = 1_500L,
            stableRoundsRequired = 1,
            lane = 1,
            reusePage = true,
            allowCrossHostRedirect = true,
        ) ?: return null
        val stepAObj = runCatching { json.parseToJsonElement(stepARaw) as? JsonObject }.getOrNull()
            ?: return null
        val ua = stepAObj["ua"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        val landedHref = stepAObj["href"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        // CONSTRAINT: Step A allows cross-domain site redirects (e.g. mirror/regional hops).
        // Re-validate landedHref against SSRF policy before reusing it; only idempotent GET/HEAD
        // requests may follow a cross-origin redirect in Step B to avoid replaying mutations.
        val validatedLandedHref = landedHref?.let { href ->
            try {
                PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                    rawUrl = href,
                    allowLoopbackForTest = allowLoopbackForTest,
                    skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, href, allowLoopbackForTest),
                )
            } catch (e: Exception) {
                AppLog.w("PluginBrowser", "浏览器过盾落地重定向目标命中安全限制（$expectHost）：${e.message}")
                return null
            }
        }
        val landedOrigin = validatedLandedHref?.let(::exactOriginOf)
        val landedHost = validatedLandedHref?.let { href ->
            runCatching { java.net.URI(href).host?.trim()?.lowercase()?.trimEnd('.') }.getOrNull()
        }?.takeIf { it.isNotBlank() }
        val isIdempotent = upperMethod == "GET" || upperMethod == "HEAD"
        val followedCrossOrigin = isIdempotent &&
            validatedLandedHref != null &&
            landedOrigin != null &&
            landedHost != null &&
            reqOrigin != null &&
            landedOrigin != reqOrigin
        val stepBUrl = when {
            followedCrossOrigin -> validatedLandedHref
            validatedLandedHref != null && reqOrigin != null && landedOrigin == reqOrigin -> validatedLandedHref
            else -> validatedReqUrl
        }
        val stepBFetchUrl = if (followedCrossOrigin) validatedLandedHref else validatedReqUrl
        val stepBExpectHost = if (followedCrossOrigin) landedHost else expectHost

        val stepBBudget = remainingMs()
        if (stepBBudget < 1_000L) {
            AppLog.w("PluginBrowser", "浏览器直连总超时预算已耗尽（$stepBExpectHost）")
            return null
        }

        val safeHeaders = buildJsonObject {
            for ((k, v) in request.headers) {
                val lk = k.lowercase()
                if (lk in FORBIDDEN_BROWSER_FETCH_HEADERS || lk.startsWith("sec-") || lk.startsWith("proxy-")) {
                    continue
                }
                put(k, v)
            }
        }
        val fetchConfig = buildJsonObject {
            put("url", stepBFetchUrl)
            put("method", upperMethod)
            put("headers", safeHeaders)
            if (request.body != null && upperMethod != "GET" && upperMethod != "HEAD") {
                put("body", request.body)
            }
        }
        val fetchExpr =
            "(async function(cfg){" +
                "var ctrl=typeof AbortController==='function'?new AbortController():null;" +
                "try{" +
                "var opts={method:cfg.method,headers:cfg.headers,credentials:'include',redirect:'follow'};" +
                "if(ctrl)opts.signal=ctrl.signal;" +
                "if(cfg.body!==undefined)opts.body=cfg.body;" +
                "var r=await fetch(cfg.url,opts);" +
                "var cl=parseInt(r.headers.get('content-length')||'',10);" +
                "if(cl>$MAX_BROWSER_FETCH_BODY_CHARS*4){if(ctrl)ctrl.abort();return {status:r.status,url:String(r.url||cfg.url),truncated:true};}" +
                "var text='';var truncated=false;" +
                "if(r.body&&typeof r.body.getReader==='function'){" +
                "var reader=r.body.getReader();var dec=new TextDecoder('utf-8',{fatal:false});" +
                "while(true){var step=await reader.read();if(step.done)break;" +
                "if(step.value&&step.value.byteLength){text+=dec.decode(step.value,{stream:true});" +
                "if(text.length>$MAX_BROWSER_FETCH_BODY_CHARS){truncated=true;try{await reader.cancel();}catch(_){}if(ctrl)ctrl.abort();break;}}}" +
                "if(!truncated)text+=dec.decode();" +
                "}else{text=await r.text();if(text.length>$MAX_BROWSER_FETCH_BODY_CHARS){truncated=true;text=text.slice(0,$MAX_BROWSER_FETCH_BODY_CHARS);}}" +
                "var hdrs={};" +
                "r.headers.forEach(function(v,k){hdrs[k]=v;});" +
                "return {status:r.status,url:String(r.url||cfg.url),body:truncated?'':text,headers:hdrs,truncated:truncated};" +
                "}catch(e){return {error:String(e&&e.message||e)};}" +
                "})($fetchConfig)"

        val stepBRaw = BrowserProbe.evalJson(
            url = stepBUrl,
            expression = fetchExpr,
            timeoutMs = stepBBudget.coerceIn(1_000L, 15_000L),
            evaluateOnce = true,
            expectHost = stepBExpectHost,
            settleMs = 200L,
            stableRoundsRequired = 1,
            lane = 1,
            reusePage = true,
        ) ?: return null
        val stepBObj = runCatching { json.parseToJsonElement(stepBRaw) as? JsonObject }.getOrNull()
            ?: return null
        val fetchError = stepBObj["error"]?.jsonPrimitive?.contentOrNull?.trim()
        if (!fetchError.isNullOrEmpty()) {
            AppLog.w("PluginBrowser", "浏览器直连 fetch 失败（$expectHost）：$fetchError")
            return null
        }
        if (stepBObj["truncated"]?.jsonPrimitive?.booleanOrNull == true) {
            AppLog.w("PluginBrowser", "浏览器直连响应超过上限已中止（$expectHost）")
            return null
        }
        val status = stepBObj["status"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return null
        val body = stepBObj["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rawFinalUrl = stepBObj["url"]?.jsonPrimitive?.contentOrNull?.ifBlank { validatedReqUrl } ?: validatedReqUrl
        // CONSTRAINT: Chromium's fetch(redirect:'follow') follows 3xx transparently; re-validate
        // the final landed URL against SSRF policy before returning any body to the plugin.
        val finalUrl = try {
            PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                rawUrl = rawFinalUrl,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, rawFinalUrl, allowLoopbackForTest),
            )
        } catch (e: Exception) {
            AppLog.w("PluginBrowser", "浏览器直连重定向目标命中安全限制（$expectHost）：${e.message}")
            return null
        }
        val respHeaders = (stepBObj["headers"] as? JsonObject)
            ?.mapNotNull { (k, v) -> v.jsonPrimitive.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()
        val cookieBudget = remainingMs().coerceIn(0L, 2_000L)
        val cookies = if (cookieBudget >= 300L) {
            exportCefCookiesReadOnly(stepBExpectHost, cookieBudget)
        } else {
            emptyMap()
        }
        return PluginBrowserHttpResult(
            status = status,
            body = body,
            url = finalUrl,
            headers = respHeaders,
            cookies = cookies,
            userAgent = ua,
        )
    }

    // CONSTRAINT: Base64 expands bytes by 4/3; cap raw bytes at 1.4 MiB so the JSON receipt
    // stays safely below ProbeReceiptProtocol.MAX_PAYLOAD_CHARS (2 MiB).
    private const val MAX_BROWSER_IMAGE_RAW_BYTES = 1_400_000

    override suspend fun fetchImageBytesThroughBrowser(
        url: String,
        headers: Map<String, String>,
        expectHost: String,
        timeoutMs: Long,
        allowLoopbackForTest: Boolean,
    ): ByteArray? {
        if (!CefRuntime.isRuntimeInstalled()) return null
        val validatedUrl = try {
            PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                rawUrl = url,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, url, allowLoopbackForTest),
            )
        } catch (_: Exception) {
            return null
        }
        val origin = exactOriginOf(validatedUrl) ?: return null
        val totalBudgetMs = timeoutMs.coerceIn(5_000L, 20_000L)
        val deadlineMs = System.nanoTime() / 1_000_000L + totalBudgetMs
        fun remainingMs(): Long = (deadlineMs - System.nanoTime() / 1_000_000L).coerceAtLeast(0L)

        val stepARaw = BrowserProbe.evalJson(
            url = "$origin/",
            expression = CHALLENGE_SOLVE_EXPRESSION,
            timeoutMs = remainingMs().coerceIn(4_000L, totalBudgetMs),
            evaluateOnce = false,
            expectHost = expectHost,
            settleMs = 1_000L,
            stableRoundsRequired = 1,
            lane = 1,
            reusePage = true,
            allowCrossHostRedirect = false,
        ) ?: return null
        if (runCatching { json.parseToJsonElement(stepARaw) as? JsonObject }.getOrNull() == null) {
            return null
        }
        val stepBBudget = remainingMs()
        if (stepBBudget < 1_000L) return null

        val safeHeaders = buildJsonObject {
            for ((k, v) in headers) {
                val lk = k.lowercase()
                if (lk in FORBIDDEN_BROWSER_FETCH_HEADERS || lk.startsWith("sec-") || lk.startsWith("proxy-")) {
                    continue
                }
                put(k, v)
            }
        }
        val fetchConfig = buildJsonObject {
            put("url", validatedUrl)
            put("headers", safeHeaders)
        }
        val fetchExpr =
            "(async function(cfg){" +
                "var ctrl=typeof AbortController==='function'?new AbortController():null;" +
                "try{" +
                "var opts={method:'GET',headers:cfg.headers,credentials:'include',redirect:'follow'};" +
                "if(ctrl)opts.signal=ctrl.signal;" +
                "var r=await fetch(cfg.url,opts);" +
                "var ct=String(r.headers.get('content-type')||'');" +
                "if(!r.ok)return {status:r.status,url:String(r.url||cfg.url),ct:ct};" +
                "var cl=parseInt(r.headers.get('content-length')||'',10);" +
                "if(cl>$MAX_BROWSER_IMAGE_RAW_BYTES){if(ctrl)ctrl.abort();return {status:r.status,tooLarge:true};}" +
                "var u8;" +
                "if(r.body&&typeof r.body.getReader==='function'){" +
                "var reader=r.body.getReader();var chunks=[];var total=0;" +
                "while(true){var step=await reader.read();if(step.done)break;" +
                "if(step.value&&step.value.byteLength){total+=step.value.byteLength;" +
                "if(total>$MAX_BROWSER_IMAGE_RAW_BYTES){try{await reader.cancel();}catch(_){}if(ctrl)ctrl.abort();return {status:r.status,tooLarge:true};}" +
                "chunks.push(step.value);}}" +
                "if(total===0)return {status:r.status,tooLarge:true};" +
                "u8=new Uint8Array(total);var off=0;" +
                "for(var ci=0;ci<chunks.length;ci++){u8.set(chunks[ci],off);off+=chunks[ci].byteLength;}" +
                "}else{var buf=await r.arrayBuffer();if(buf.byteLength===0||buf.byteLength>$MAX_BROWSER_IMAGE_RAW_BYTES)return {status:r.status,tooLarge:true};u8=new Uint8Array(buf);}" +
                "var parts=[];var chunk=0x8000;" +
                "for(var i=0;i<u8.length;i+=chunk){parts.push(String.fromCharCode.apply(null,u8.subarray(i,i+chunk)));}" +
                "return {status:r.status,url:String(r.url||cfg.url),ct:ct,b64:btoa(parts.join(''))};" +
                "}catch(e){return {error:String(e&&e.message||e)};}" +
                "})($fetchConfig)"

        val stepBRaw = BrowserProbe.evalJson(
            url = "$origin/",
            expression = fetchExpr,
            timeoutMs = stepBBudget.coerceIn(1_000L, 12_000L),
            evaluateOnce = true,
            expectHost = expectHost,
            settleMs = 200L,
            stableRoundsRequired = 1,
            lane = 1,
            reusePage = true,
        ) ?: return null
        val stepBObj = runCatching { json.parseToJsonElement(stepBRaw) as? JsonObject }.getOrNull()
            ?: return null
        if (stepBObj["tooLarge"]?.jsonPrimitive?.booleanOrNull == true) return null
        val status = stepBObj["status"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return null
        if (status !in 200..299) return null
        val rawFinalUrl = stepBObj["url"]?.jsonPrimitive?.contentOrNull?.ifBlank { validatedUrl } ?: validatedUrl
        try {
            PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                rawUrl = rawFinalUrl,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, rawFinalUrl, allowLoopbackForTest),
            )
        } catch (_: Exception) {
            return null
        }
        val b64 = stepBObj["b64"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() } ?: return null
        val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
        val contentType = stepBObj["ct"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
        if (contentType.startsWith("text/html") && !Http.looksLikeImageMagic(decoded)) {
            return null
        }
        return decoded
    }
}

/**
 * 面向全插件图床/封面的通用浏览器过盾会话回退器（零 JCEF 冷启动 + 严格 SSRF 守卫）。
 *
 * - 未安装 JCEF 时零成本直接返回 null；
 * - Stage 1：只读导出既有 JCEF Cookie + 匹配 UA 走带逐跳 SSRF 校验的原生 HTTP（零浏览器导航、无体积上限）；
 * - Stage 2a：按 host 分片互斥 + 30s~300s 指数退避冷却，过盾后以新 Cookie + UA 走原生 HTTP（支持任意高清大图）；
 * - Stage 2b：若图床仍因 TLS 指纹拒绝，则回退 Chromium 同源二进制 fetch（受 1.4 MiB Receipt 上限保护）。
 */
internal class PluginImageBrowserFallback(
    private val backend: PluginBrowserBackend = JcefPluginBrowserBackend,
    private val allowLoopbackForTest: Boolean = false,
    private val nanoTimeProvider: () -> Long = System::nanoTime,
) : Http.ImageFetchFallback {

    private companion object {
        private const val INITIAL_FAILURE_COOLDOWN_MS = 30_000L
        private const val MAX_FAILURE_COOLDOWN_MS = 300_000L
        private const val MAX_FAILURE_SHIFT = 5
        private const val COVER_SOLVE_TIMEOUT_MS = 8_000L
        private const val IMAGE_SOLVE_TIMEOUT_MS = 12_000L
        private const val COVER_FETCH_TIMEOUT_MS = 8_000L
        private const val IMAGE_FETCH_TIMEOUT_MS = 14_000L
        private const val STAGE2A_FAST_RETURN_THRESHOLD_MS = 2_000L
        private const val MAX_TRACKED_HOSTS = 256
        private const val HOST_LOCK_STRIPES = 64
        private const val MAX_FALLBACK_IMAGE_BYTES = 32L * 1024 * 1024
    }

    private data class FailureState(
        val streak: Int,
        val cooldownUntilNanos: Long,
    )

    // CONSTRAINT: Fixed-size striped locks prevent clear()-induced dual-mutex races under high host churn.
    private val hostLocks = Array(HOST_LOCK_STRIPES) { Mutex() }
    private val hostUaCache = ConcurrentHashMap<String, String>()
    private val hostFailures = ConcurrentHashMap<String, FailureState>()

    private fun hostMutex(host: String): Mutex =
        hostLocks[(host.hashCode() and 0x7FFFFFFF) % HOST_LOCK_STRIPES]

    private fun isInCooldown(host: String): Boolean {
        val state = hostFailures[host] ?: return false
        return (state.cooldownUntilNanos - nanoTimeProvider()) > 0L
    }

    private fun evictHostFailuresIfFull(nowNanos: Long, keepHost: String) {
        if (hostFailures.size < MAX_TRACKED_HOSTS || hostFailures.containsKey(keepHost)) return
        hostFailures.entries.removeIf { (k, st) -> k != keepHost && (st.cooldownUntilNanos - nowNanos) <= 0L }
        if (hostFailures.size >= MAX_TRACKED_HOSTS) {
            hostFailures.keys.firstOrNull { it != keepHost }?.let { hostFailures.remove(it) }
        }
    }

    private fun markFailed(host: String) {
        val nowNanos = nanoTimeProvider()
        evictHostFailuresIfFull(nowNanos, host)
        hostFailures.compute(host) { _, prev ->
            val streak = ((prev?.streak ?: 0) + 1).coerceAtMost(MAX_FAILURE_SHIFT + 1)
            val shift = (streak - 1).coerceIn(0, MAX_FAILURE_SHIFT)
            val cooldownMs = minOf(INITIAL_FAILURE_COOLDOWN_MS shl shift, MAX_FAILURE_COOLDOWN_MS)
            FailureState(streak = streak, cooldownUntilNanos = nowNanos + cooldownMs * 1_000_000L)
        }
    }

    private fun clearFailure(host: String) {
        hostFailures.remove(host)
    }

    private fun putHostUa(host: String, ua: String) {
        if (hostUaCache.size >= MAX_TRACKED_HOSTS && !hostUaCache.containsKey(host)) {
            hostUaCache.keys.firstOrNull { it != host }?.let { hostUaCache.remove(it) }
        }
        hostUaCache[host] = ua
    }

    private fun hasNoControlChars(s: String): Boolean = !Http.hasHeaderControlChars(s)

    private suspend fun safeExportCookies(host: String): Map<String, String> = try {
        backend.exportCookies(host, 2_000L)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyMap()
    }

    private suspend fun tryNativeWithSession(
        url: String,
        headers: Map<String, String>,
        sourceType: SourceId?,
        cookies: Map<String, String>,
        ua: String?,
    ): ByteArray? {
        val safeUa = ua?.trim()?.takeIf { it.isNotEmpty() && hasNoControlChars(it) }
        val safeCookies = cookies.entries.filter { (k, v) ->
            k.isNotBlank() && hasNoControlChars(k) && hasNoControlChars(v) &&
                ';' !in k && '=' !in k && ';' !in v
        }
        if (safeCookies.isEmpty() && safeUa == null) return null
        val sanitizedBase = Http.sanitizeAcceptEncoding(headers, stripAll = true)
        val merged = buildMap<String, String> {
            putAll(sanitizedBase)
            if (safeUa != null) {
                keys.firstOrNull { it.equals("User-Agent", ignoreCase = true) }?.let { remove(it) }
                put("User-Agent", safeUa)
            }
            if (safeCookies.isNotEmpty()) {
                val cookieHeader = safeCookies.joinToString("; ") { (k, v) -> "$k=$v" }
                keys.firstOrNull { it.equals("Cookie", ignoreCase = true) }?.let { remove(it) }
                put("Cookie", cookieHeader)
            }
        }
        val (_, raw) = try {
            PluginHostExecutor.executeWithValidatedRedirects(
                method = "GET",
                initialUrl = url,
                headers = merged,
                body = null,
                sourceId = sourceType ?: SourceId.UNKNOWN,
                limits = PluginSandboxLimits(
                    httpTimeoutMs = 20_000L,
                    maxResponseBytes = MAX_FALLBACK_IMAGE_BYTES,
                    allowLoopbackForTest = allowLoopbackForTest,
                ),
                maxBodyBytes = MAX_FALLBACK_IMAGE_BYTES,
                allowExplicitOriginAuth = true,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        if (raw.status !in 200..299 || raw.body.isEmpty()) return null
        val body = try {
            Http.decompressBodyIfNeeded(raw.body, raw.firstHeader("Content-Encoding"))
        } catch (_: Throwable) {
            return null
        }
        if (body.isEmpty()) return null
        val contentType = raw.contentType.lowercase()
        if (contentType.startsWith("text/html") && !Http.looksLikeImageMagic(body)) {
            return null
        }
        return body
    }

    override suspend fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        sourceType: SourceId?,
        isCover: Boolean,
    ): ByteArray? {
        if (sourceType != null && (
                sourceType.isLocal ||
                    sourceType == SourceId.KOMGA ||
                    sourceType == SourceId.KAVITA ||
                    sourceType == SourceId.OPDS
                )
        ) {
            return null
        }
        if (!backend.isRuntimeAvailable()) return null
        val validatedUrl = try {
            PluginSandboxPolicy.validateOutboundHttpUrlAsync(
                rawUrl = url,
                allowLoopbackForTest = allowLoopbackForTest,
                skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, url, allowLoopbackForTest),
            )
        } catch (_: Exception) {
            return null
        }
        val host = runCatching { URI(validatedUrl).host?.trim()?.lowercase()?.trimEnd('.') }
            .getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        val origin = runCatching {
            val u = URI(validatedUrl)
            val scheme = u.scheme?.lowercase() ?: return@runCatching null
            val p = if (u.port > 0) ":${u.port}" else ""
            "$scheme://$host$p"
        }.getOrNull() ?: return null

        // Stage 1: 零冷启动复用既有 JCEF Cookie 与缓存 UA
        val existingCookies = safeExportCookies(host)
        val cachedUa = hostUaCache[host]
        tryNativeWithSession(validatedUrl, headers, sourceType, existingCookies, cachedUa)?.let {
            clearFailure(host)
            return it
        }

        // Stage 2: 按 host 串行过盾，避免封面墙并发风暴
        if (isInCooldown(host)) return null
        return hostMutex(host).withLock {
            // 锁内再试一次，可能前一个并发请求刚完成过盾并写入了 Cookie/UA
            val refreshedCookies = safeExportCookies(host)
            val refreshedUa = hostUaCache[host]
            if (refreshedCookies != existingCookies || refreshedUa != cachedUa) {
                tryNativeWithSession(validatedUrl, headers, sourceType, refreshedCookies, refreshedUa)?.let {
                    clearFailure(host)
                    return@withLock it
                }
            }
            if (isInCooldown(host)) return@withLock null

            // Stage 2a: 过盾同步新 Cookie + UA 后走原生 HTTP（支持任意高清大图）
            val solveTimeoutMs = if (isCover) COVER_SOLVE_TIMEOUT_MS else IMAGE_SOLVE_TIMEOUT_MS
            val solveStartNanos = nanoTimeProvider()
            val solved = try {
                backend.solveChallenge(
                    url = "$origin/",
                    expectHost = host,
                    timeoutMs = solveTimeoutMs,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                PluginChallengeSolveResult()
            }
            val solveElapsedMs = ((nanoTimeProvider() - solveStartNanos) / 1_000_000L).coerceAtLeast(0L)
            if (solved.solved) {
                solved.userAgent?.takeIf { it.isNotBlank() && hasNoControlChars(it) }?.let { ua ->
                    putHostUa(host, ua)
                }
                val mergedCookies = refreshedCookies + solved.cookies
                tryNativeWithSession(validatedUrl, headers, sourceType, mergedCookies, solved.userAgent ?: hostUaCache[host])
                    ?.let {
                        clearFailure(host)
                        return@withLock it
                    }
            }

            // CONSTRAINT: Skip Stage 2b when Stage 2a timed out/failed slowly with no cookies so
            // unreachable image hosts do not double-occupy the shared probe lane.
            if (!solved.solved && solved.cookies.isEmpty() && solveElapsedMs >= STAGE2A_FAST_RETURN_THRESHOLD_MS) {
                markFailed(host)
                return@withLock null
            }

            // Stage 2b: 图床绑定 TLS 指纹时回退 Chromium 同源二进制 fetch
            val fetchTimeoutMs = if (isCover) COVER_FETCH_TIMEOUT_MS else IMAGE_FETCH_TIMEOUT_MS
            val browserBytes = try {
                backend.fetchImageBytesThroughBrowser(
                    url = validatedUrl,
                    headers = headers,
                    expectHost = host,
                    timeoutMs = fetchTimeoutMs,
                    allowLoopbackForTest = allowLoopbackForTest,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (browserBytes != null && browserBytes.isNotEmpty()) {
                clearFailure(host)
                browserBytes
            } else {
                markFailed(host)
                null
            }
        }
    }
}

/**
 * 插件 `Browser` Host-Effect 安全桥接层（`open` / `eval` / `getCookies`）。
 *
 * CONSTRAINT:
 * - 强制要求插件清单声明 `capabilities.requiresBrowser = true` 且 `allowedDomains` 非空，
 *   禁止未授权插件唤醒 JCEF 或越权访问任意域名/Cookie。
 * - 所有目标 URL 均串联 SSRF 校验 + 点边界域名白名单校验；每次真实导航前经
 *   `SourceGuardRegistry` 熔断检查与 `BrowserNavPacerRegistry` 按源限速。
 */
object PluginBrowserBridge {
    internal const val MAX_BROWSER_SCRIPT_CHARS = 128 * 1024
    internal const val MAX_OPEN_HTML_CHARS = 1_000_000
    internal const val MIN_TIMEOUT_MS = 1_000L
    internal const val MAX_TIMEOUT_MS = 60_000L
    internal const val DEFAULT_TIMEOUT_MS = 25_000L
    internal const val MAX_SETTLE_MS = 10_000L
    internal const val DEFAULT_SETTLE_MS = 2_500L
    internal const val MAX_STABLE_ROUNDS = 10
    internal const val MIN_COOKIE_TIMEOUT_MS = 200L
    internal const val MAX_COOKIE_TIMEOUT_MS = 10_000L
    internal const val DEFAULT_COOKIE_TIMEOUT_MS = 3_000L

    private val json = Json { ignoreUnknownKeys = true }

    private val OPEN_SNAPSHOT_EXPRESSION =
        "({url:String(location.href||''),title:String(document.title||'')," +
            "html:String(document.documentElement?document.documentElement.outerHTML:'').slice(0,$MAX_OPEN_HTML_CHARS)})"

    private val IPV4_LITERAL_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val HOSTNAME_REGEX = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$""")
    private const val ALLOWED_DOMAINS_CACHE_MAX = 128
    private val allowedDomainsCache = ConcurrentHashMap<Pair<Set<String>, Boolean>, Set<String>>()

    suspend fun dispatch(
        sourceId: SourceId,
        browserPolicy: SourceBrowserPolicy,
        limits: PluginSandboxLimits,
        payload: JsonObject,
        backend: PluginBrowserBackend = JcefPluginBrowserBackend,
    ): JsonElement {
        if (!browserPolicy.requiresBrowser) {
            throw SecurityException("插件未声明 capabilities.requiresBrowser = true，禁止调用 Browser 宿主能力")
        }
        val allowedDomains = normalizeAllowedDomains(
            domains = browserPolicy.allowedDomains,
            allowLoopbackForTest = limits.allowLoopbackForTest,
        )
        if (allowedDomains.isEmpty()) {
            throw SecurityException("插件声明了 requiresBrowser，但未配置有效的允许域名白名单（allowedDomains）")
        }

        val action = payload["action"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return when (action) {
            "open" -> handleOpen(sourceId, browserPolicy, allowedDomains, limits, payload, backend)
            "eval" -> handleEval(sourceId, browserPolicy, allowedDomains, limits, payload, backend)
            "getCookies" -> handleGetCookies(allowedDomains, limits, payload, backend)
            else -> throw PluginExecutionException("不支持的 Browser 操作：$action")
        }
    }

    private suspend fun handleOpen(
        sourceId: SourceId,
        browserPolicy: SourceBrowserPolicy,
        allowedDomains: Set<String>,
        limits: PluginSandboxLimits,
        payload: JsonObject,
        backend: PluginBrowserBackend,
    ): JsonElement {
        val rawUrl = payload["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val options = payload["options"] as? JsonObject
        val request = buildValidatedEvalRequest(
            sourceId = sourceId,
            browserPolicy = browserPolicy,
            allowedDomains = allowedDomains,
            limits = limits,
            rawUrl = rawUrl,
            expression = OPEN_SNAPSHOT_EXPRESSION,
            options = options,
            defaultEvaluateOnce = false,
        )
        // CONSTRAINT: 在进入后端执行（包括 reusePage 同页复用路径）前先执行源级熔断检查，防止冷却期绕过。
        SourceGuardRegistry.checkOrThrow(sourceId)
        val rawJson = backend.evalJson(request)
            ?: throw PluginExecutionException("浏览器打开页面超时或未能读取页面内容")
        val parsed = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
            ?: throw PluginExecutionException("浏览器页面快照返回格式异常")
        val landedUrl = parsed["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (landedUrl.isEmpty()) {
            throw SecurityException("浏览器页面落地 URL 缺失，已拒绝返回快照")
        }
        validateBrowserUrl(
            rawUrl = landedUrl,
            allowedDomains = allowedDomains,
            allowLoopbackForTest = limits.allowLoopbackForTest,
        )
        return parsed
    }

    private suspend fun handleEval(
        sourceId: SourceId,
        browserPolicy: SourceBrowserPolicy,
        allowedDomains: Set<String>,
        limits: PluginSandboxLimits,
        payload: JsonObject,
        backend: PluginBrowserBackend,
    ): JsonElement {
        val rawUrl = payload["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val script = payload["script"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (script.isBlank()) {
            throw PluginExecutionException("Browser.eval 缺少脚本表达式")
        }
        if (script.length > MAX_BROWSER_SCRIPT_CHARS) {
            throw SecurityException("Browser.eval 脚本长度超过上限（$MAX_BROWSER_SCRIPT_CHARS 字符）")
        }
        val options = payload["options"] as? JsonObject
        val request = buildValidatedEvalRequest(
            sourceId = sourceId,
            browserPolicy = browserPolicy,
            allowedDomains = allowedDomains,
            limits = limits,
            rawUrl = rawUrl,
            expression = script,
            options = options,
            defaultEvaluateOnce = false,
        )
        // CONSTRAINT: 同页复用（reusePage=true）不会触发 beforeNavigate，必须在执行前统一核验源级熔断状态。
        SourceGuardRegistry.checkOrThrow(sourceId)
        val rawJson = backend.evalJson(request)
            ?: throw PluginExecutionException("浏览器页面求值超时或未返回有效结果")
        return runCatching { json.parseToJsonElement(rawJson) }.getOrElse { JsonPrimitive(rawJson) }
    }

    private suspend fun handleGetCookies(
        allowedDomains: Set<String>,
        limits: PluginSandboxLimits,
        payload: JsonObject,
        backend: PluginBrowserBackend,
    ): JsonElement {
        val rawDomain = payload["domain"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val normalizedDomain = validateCookieDomain(
            rawDomain = rawDomain,
            allowedDomains = allowedDomains,
            allowLoopbackForTest = limits.allowLoopbackForTest,
        )
        val options = payload["options"] as? JsonObject
        val timeoutMs = (options?.get("timeoutMs")?.jsonPrimitive?.longOrNull ?: DEFAULT_COOKIE_TIMEOUT_MS)
            .coerceIn(MIN_COOKIE_TIMEOUT_MS, MAX_COOKIE_TIMEOUT_MS)
        val cookies = backend.exportCookies(normalizedDomain, timeoutMs)
        return buildJsonObject {
            cookies.forEach { (k, v) -> put(k, v) }
        }
    }

    private suspend fun buildValidatedEvalRequest(
        sourceId: SourceId,
        browserPolicy: SourceBrowserPolicy,
        allowedDomains: Set<String>,
        limits: PluginSandboxLimits,
        rawUrl: String,
        expression: String,
        options: JsonObject?,
        defaultEvaluateOnce: Boolean,
    ): PluginBrowserEvalRequest {
        val validatedUrl = validateBrowserUrl(
            rawUrl = rawUrl,
            allowedDomains = allowedDomains,
            allowLoopbackForTest = limits.allowLoopbackForTest,
        )
        val rawExpectHost = options?.get("expectHost")?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
        val validatedExpectHost = rawExpectHost?.let { hostCandidate ->
            val extracted = extractProbeHost(hostCandidate)
                ?: throw SecurityException("Browser expectHost 格式非法：$hostCandidate")
            if (!matchesProbeHost(extracted, null, allowedDomains)) {
                throw SecurityException("Browser expectHost 不在插件允许域名白名单内：$extracted")
            }
            extracted
        }

        val timeoutMs = (options?.get("timeoutMs")?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_MS)
            .coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val settleMs = (options?.get("settleMs")?.jsonPrimitive?.longOrNull ?: DEFAULT_SETTLE_MS)
            .coerceIn(0L, MAX_SETTLE_MS)
        val stableRounds = (options?.get("stableRoundsRequired")?.jsonPrimitive?.intOrNull ?: 1)
            .coerceIn(1, MAX_STABLE_ROUNDS)
        val evaluateOnce = options?.get("evaluateOnce")?.jsonPrimitive?.booleanOrNull ?: defaultEvaluateOnce
        val lane = (options?.get("lane")?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 1)
        val reusePage = options?.get("reusePage")?.jsonPrimitive?.booleanOrNull ?: false
        val pacerConfig = sanitizePacerConfig(browserPolicy.navPacerConfig)

        val effectiveHostAliases = if (validatedExpectHost != null) emptySet() else allowedDomains

        return PluginBrowserEvalRequest(
            url = validatedUrl,
            expression = expression,
            timeoutMs = timeoutMs,
            evaluateOnce = evaluateOnce,
            expectHost = validatedExpectHost,
            settleMs = settleMs,
            stableRoundsRequired = stableRounds,
            lane = lane,
            reusePage = reusePage,
            allowedHostAliases = effectiveHostAliases,
            beforeNavigate = {
                SourceGuardRegistry.checkOrThrow(sourceId)
                BrowserNavPacerRegistry.pacerFor(sourceId, pacerConfig).acquire()
            },
        )
    }

    /** 校验浏览器目标 URL：同时满足出站 SSRF 防护（IO 线程 + 短 TTL DNS 缓存）与插件域名白名单（点边界匹配）。 */
    internal suspend fun validateBrowserUrl(
        rawUrl: String,
        allowedDomains: Set<String>,
        allowLoopbackForTest: Boolean = false,
    ): String {
        val normalizedAllowed = normalizeAllowedDomains(allowedDomains, allowLoopbackForTest)
        if (normalizedAllowed.isEmpty()) {
            throw SecurityException("插件浏览器域名白名单为空")
        }
        val validatedUrl = PluginSandboxPolicy.validateOutboundHttpUrlAsync(
            rawUrl = rawUrl,
            allowLoopbackForTest = allowLoopbackForTest,
            skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, rawUrl, allowLoopbackForTest),
        )
        val host = runCatching { URI(validatedUrl).host?.lowercase()?.trim()?.trimEnd('.') }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: throw SecurityException("浏览器目标 URL 缺少有效主机名")
        if (!matchesProbeHost(host, null, normalizedAllowed)) {
            throw SecurityException("浏览器目标域名不在插件白名单内：$host")
        }
        return validatedUrl
    }

    /** 校验 Cookie 导出域名：仅允许规范主机名（禁止协议/路径/端口/IP/过宽顶级域），且必须命中插件域名白名单。 */
    internal fun validateCookieDomain(
        rawDomain: String,
        allowedDomains: Set<String>,
        allowLoopbackForTest: Boolean = false,
    ): String {
        val normalizedAllowed = normalizeAllowedDomains(allowedDomains, allowLoopbackForTest)
        if (normalizedAllowed.isEmpty()) {
            throw SecurityException("插件浏览器域名白名单为空")
        }
        val trimmed = rawDomain.trim().lowercase().trimEnd('.')
        if (trimmed.isEmpty() ||
            "://" in trimmed ||
            '/' in trimmed ||
            '@' in trimmed ||
            ':' in trimmed ||
            '[' in trimmed ||
            ']' in trimmed ||
            '*' in trimmed ||
            trimmed.any { it.isWhitespace() }
        ) {
            throw SecurityException("Browser.getCookies 域名格式非法：$rawDomain")
        }
        if (!isValidAllowedHost(trimmed, allowLoopbackForTest)) {
            throw SecurityException("Browser.getCookies 仅允许合法域名，已拒绝：$rawDomain")
        }
        if (!matchesProbeHost(trimmed, null, normalizedAllowed)) {
            throw SecurityException("Browser.getCookies 域名不在插件白名单内：$trimmed")
        }
        return trimmed
    }

    /** 规范化并过滤插件白名单域名：拒绝通配符、IP 字面量与单标签顶级域（如 com/org）。 */
    internal fun normalizeAllowedDomains(
        domains: Set<String>,
        allowLoopbackForTest: Boolean = false,
    ): Set<String> {
        if (domains.isEmpty()) return emptySet()
        val cacheKey = domains.toSet() to allowLoopbackForTest
        allowedDomainsCache[cacheKey]?.let { return it }
        val normalized = buildSet {
            domains.forEach { raw ->
                val host = extractProbeHost(raw) ?: return@forEach
                if (isValidAllowedHost(host, allowLoopbackForTest)) {
                    add(host)
                }
            }
        }
        if (allowedDomainsCache.size >= ALLOWED_DOMAINS_CACHE_MAX) {
            allowedDomainsCache.clear()
        }
        allowedDomainsCache[cacheKey] = normalized
        return normalized
    }

    internal fun isValidAllowedHost(host: String, allowLoopbackForTest: Boolean): Boolean {
        if (host.isEmpty() || IPV4_LITERAL_REGEX.matches(host) || !HOSTNAME_REGEX.matches(host)) {
            return false
        }
        if (host == "localhost") return allowLoopbackForTest
        return '.' in host
    }

    /** 钳制插件自声明的导航限速配置，防止恶意插件把间隔置零绕过频控。 */
    internal fun sanitizePacerConfig(config: BrowserNavPacerConfig?): BrowserNavPacerConfig {
        val base = config ?: BrowserNavPacerConfig()
        return BrowserNavPacerConfig(
            minIntervalMs = base.minIntervalMs.coerceIn(500L, 60_000L),
            jitterMaxMs = base.jitterMaxMs.coerceIn(0L, 10_000L),
            windowMs = base.windowMs.coerceIn(10_000L, 600_000L),
            maxPerWindow = base.maxPerWindow.coerceIn(1, 60),
        )
    }
}
