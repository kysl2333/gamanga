package app.gamanga.desktop.plugin

import app.gamanga.desktop.source.SourceCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI

/**
 * 插件账号认证、网页登录目标校验、白名单 Cookie 回灌与登录态回滚桥接器。
 *
 * 将账号体系职责从 [JsPluginSourceAdapter] 拆出，保持宿主的登录态权威性与隔离 Cookie 边界清晰独立。
 */
internal class PluginAccountBridge(
    private val manifest: PluginManifest,
    private val executor: PluginHostExecutor,
    private val kvStore: PluginKvStore,
    private val limits: PluginSandboxLimits,
    private val effectiveBaseUrlProvider: () -> String,
    private val capabilitiesProvider: () -> SourceCapabilities,
) {
    /** 宿主权威维护的登录态：优先读取 `__gamanga_is_logged`，未显式写入时兼容旧版 `data:*` 凭据键推断。 */
    fun isLogged(): Boolean {
        val explicit = kvStore.get(PluginHostExecutor.HOST_IS_LOGGED_KEY)?.asBooleanOrNull()
        if (explicit != null) return explicit
        return listOf(
            "data:token",
            "data:cookie",
            "data:cookies",
            "data:account",
        ).any { k ->
            val v = kvStore.get(k)
            when (v) {
                null, JsonNull -> false
                is JsonPrimitive -> when {
                    v.isString -> v.content.isNotBlank()
                    v.asBooleanOrNull() != null -> v.asBooleanOrNull() == true
                    v.asLongOrNull() != null -> v.asLongOrNull() != 0L
                    else -> {
                        val d = v.content.toDoubleOrNull()
                        d != null && d != 0.0 && !d.isNaN()
                    }
                }
                else -> true
            }
        }
    }

    /** 读取当前登录账号的脱敏展示标签（仅用于设置页展示，不含密码/令牌）。 */
    fun accountDisplayLabel(): String? =
        kvStore.get(PluginHostExecutor.HOST_ACCOUNT_LABEL_KEY).asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }

    /** 解析当前生效的网页登录入口地址（优先自定义主站解析相对路径）。 */
    fun effectiveWebviewLoginUrl(): String? {
        val raw = manifest.accountSchema?.loginWithWebview?.url?.takeIf { it.isNotBlank() } ?: return null
        val resolved = PluginManifestParser.resolvePluginWebUrl(effectiveBaseUrlProvider(), raw) ?: return null
        return resolved.takeIf {
            PluginSandboxPolicy.isSafeExternalUrlSyntax(it, limits.allowLoopbackForTest) &&
                !PluginManifestParser.isPluginScriptUrl(it)
        }
    }

    /** 解析并执行异步 SSRF 校验，返回可安全导航的网页登录 `(url, host)`。 */
    suspend fun validateWebviewLoginTarget(): Pair<String, String> {
        val candidate = effectiveWebviewLoginUrl()
            ?: throw SecurityException("插件未配置安全有效的网页登录地址")
        val validated = PluginSandboxPolicy.validateOutboundHttpUrlAsync(
            rawUrl = candidate,
            allowLoopbackForTest = limits.allowLoopbackForTest,
            skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, candidate, limits.allowLoopbackForTest),
        )
        val host = runCatching { URI(validated).host?.trim()?.lowercase()?.trimEnd('.') }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: throw SecurityException("网页登录地址缺少有效主机名")
        return validated to host
    }

    /** 校验并返回可安全打开的插件注册页面 URL。 */
    suspend fun validateRegisterWebsiteUrl(): String {
        val raw = manifest.accountSchema?.registerWebsite?.takeIf { it.isNotBlank() }
            ?: throw SecurityException("插件未配置有效的注册页面地址")
        val resolved = PluginManifestParser.resolvePluginWebUrl(effectiveBaseUrlProvider(), raw)
            ?.takeIf { !PluginManifestParser.isPluginScriptUrl(it) }
            ?: throw SecurityException("注册页面地址无效")
        return PluginSandboxPolicy.validateOutboundHttpUrlAsync(
            rawUrl = resolved,
            allowLoopbackForTest = limits.allowLoopbackForTest,
            skipDnsForProxy = PluginSandboxPolicy.isProxiedRoute(null, resolved, limits.allowLoopbackForTest),
        )
    }

    /**
     * 判断给定域名/URL 是否在当前插件网页登录允许导入 Cookie 的白名单内：
     * 仅允许与登录入口 host、插件生效主站 host 或显式 `browser.allowedDomains` 同域或合法子域匹配。
     */
    fun isAllowedLoginCookieHost(candidateHost: String): Boolean {
        val target = candidateHost.trim().lowercase().trimEnd('.').takeIf { it.isNotEmpty() } ?: return false
        val anchors = buildSet {
            effectiveWebviewLoginUrl()?.let { hostOfUrl(it)?.let(::add) }
            effectiveBaseUrlProvider().takeIf { it.isNotBlank() }?.let { hostOfUrl(it)?.let(::add) }
            capabilitiesProvider().browser.allowedDomains.forEach { d ->
                val norm = d.trim().lowercase().trimStart('.').trimEnd('.')
                if (norm.isNotEmpty()) add(norm)
            }
        }
        if (anchors.isEmpty()) return false
        return anchors.any { anchor ->
            if (target == anchor) return@any true
            if (target.endsWith(".$anchor") && !PluginSandboxPolicy.isPublicOrMultiTenantSuffix(anchor)) return@any true
            anchor.endsWith(".$target") && !PluginSandboxPolicy.isPublicOrMultiTenantSuffix(target)
        }
    }

    /** 账号密码登录（调用插件 `account.login(account, pwd)` 并由宿主原子标记登录态，失败时回滚 Cookie 快照）。 */
    suspend fun loginWithPassword(account: String, password: String) {
        val schema = manifest.accountSchema
        require(schema?.hasLogin == true) { "该插件未声明账号密码登录接口" }
        val trimmedAccount = account.trim()
        require(trimmedAccount.isNotEmpty() && password.isNotEmpty()) { "账号与密码不能为空" }
        withLoginRollback {
            executor.invoke(
                method = "accountLogin",
                args = buildJsonObject {
                    put("account", trimmedAccount)
                    put("pwd", password)
                },
                sensitiveValues = listOf(password),
            )
        }
        markLoggedIn(trimmedAccount.take(64))
    }

    /** Cookie 字段登录（调用插件 `account.loginWithCookies.validate(values)`，失败时回滚 Cookie 快照）。 */
    suspend fun loginWithCookies(values: List<String>) {
        val cookieCfg = manifest.accountSchema?.loginWithCookies
        require(cookieCfg != null && cookieCfg.fields.isNotEmpty() && cookieCfg.hasValidate) {
            "该插件未声明 Cookie 登录接口"
        }
        require(values.size == cookieCfg.fields.size && values.any { it.isNotBlank() }) {
            "请填写有效的 Cookie 字段"
        }
        val trimmedValues = values.map { it.trim() }
        val secrets = trimmedValues.filter { it.isNotEmpty() }
        withLoginRollback {
            val res = executor.invoke(
                method = "accountLoginWithCookies",
                args = buildJsonObject {
                    put(
                        "values",
                        buildJsonArray {
                            trimmedValues.forEach { v -> add(JsonPrimitive(v)) }
                        },
                    )
                },
                sensitiveValues = secrets,
            )
            if (res.asBooleanOrNull() != true) {
                throw PluginExecutionException("Cookie 校验未通过，请检查填写内容是否完整或已过期")
            }
        }
        markLoggedIn("Cookie 会话")
    }

    /** 网页登录状态轮询回调（调用插件 `account.loginWithWebview.checkStatus(url, title)`）。 */
    suspend fun checkWebviewLoginStatus(url: String, title: String): Boolean {
        val webviewCfg = manifest.accountSchema?.loginWithWebview ?: return false
        if (!webviewCfg.hasCheckStatus) return false
        val res = executor.invoke(
            method = "accountWebviewCheckStatus",
            args = buildJsonObject {
                put("url", url)
                put("title", title)
            },
            timeoutMs = 4_000L,
        )
        return res.asBooleanOrNull() == true
    }

    /** 完成网页登录：仅接收白名单域名 Cookie 隔离回灌至插件容器并触发 `onLoginSuccess`，失败时无损回滚。 */
    suspend fun completeWebviewLoginByHost(url: String, cookiesByHost: Map<String, Map<String, String>>) {
        val webviewCfg = manifest.accountSchema?.loginWithWebview
        require(webviewCfg != null && webviewCfg.url.isNotBlank()) { "该插件未声明网页登录接口" }
        val effectiveUrl = PluginManifestParser.resolvePluginWebUrl(effectiveBaseUrlProvider(), url)
            ?.takeIf {
                PluginSandboxPolicy.isSafeExternalUrlSyntax(it, limits.allowLoopbackForTest) &&
                    !PluginManifestParser.isPluginScriptUrl(it)
            }
            ?: effectiveWebviewLoginUrl()
            ?: throw PluginExecutionException("网页登录地址无效")
        // CONSTRAINT: Reject cookies from unrelated third-party hosts to prevent cross-site session exfiltration from the shared CEF store.
        val filteredByUrl = linkedMapOf<String, Map<String, String>>()
        for ((hostOrUrl, cookies) in cookiesByHost) {
            if (cookies.isEmpty()) continue
            val targetUrl = if (hostOrUrl.startsWith("http://", ignoreCase = true) ||
                hostOrUrl.startsWith("https://", ignoreCase = true)
            ) {
                hostOrUrl
            } else {
                val scheme = if (effectiveUrl.startsWith("http://", ignoreCase = true)) "http://" else "https://"
                "$scheme${hostOrUrl.trim().trimStart('.').trimEnd('.')}/"
            }
            val targetHost = hostOfUrl(targetUrl) ?: continue
            if (!isAllowedLoginCookieHost(targetHost)) continue
            filteredByUrl[targetUrl] = cookies
        }
        withLoginRollback {
            if (filteredByUrl.isNotEmpty()) {
                executor.importCookiesByHost(filteredByUrl)
            }
            if (webviewCfg.hasOnLoginSuccess) {
                executor.invoke(method = "accountWebviewOnSuccess")
            }
        }
        markLoggedIn("网页会话")
    }

    /** 退出登录：调用插件 `account.logout()`、清空隔离 Cookie 容器并显式复位宿主 `isLogged = false`。 */
    suspend fun logout() {
        if (manifest.accountSchema?.hasLogout == true) {
            try {
                executor.invoke(method = "accountLogout")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // 即使远端注销接口报错，宿主仍必须彻底清理本地登录态与 Cookie
            }
        }
        executor.clearAllCookies()
        kvStore.set(PluginHostExecutor.HOST_IS_LOGGED_KEY, JsonPrimitive(false))
        kvStore.delete(PluginHostExecutor.HOST_ACCOUNT_LABEL_KEY)
        (kvStore as? FilePluginKvStore)?.flush()
    }

    private fun markLoggedIn(displayLabel: String) {
        kvStore.set(PluginHostExecutor.HOST_IS_LOGGED_KEY, JsonPrimitive(true))
        kvStore.set(PluginHostExecutor.HOST_ACCOUNT_LABEL_KEY, JsonPrimitive(displayLabel))
        (kvStore as? FilePluginKvStore)?.flush()
    }

    private inline fun <T> withLoginRollback(block: () -> T): T {
        val prevCookies = executor.snapshotCookies()
        val wasLogged = isLogged()
        return try {
            block()
        } catch (t: Throwable) {
            executor.restoreCookiesSnapshot(prevCookies)
            if (!wasLogged) {
                kvStore.set(PluginHostExecutor.HOST_IS_LOGGED_KEY, JsonPrimitive(false))
                (kvStore as? FilePluginKvStore)?.flush()
            }
            throw t
        }
    }

    private fun hostOfUrl(rawUrl: String): String? = runCatching {
        URI(PluginSandboxPolicy.sanitizeUrlForUri(rawUrl.trim())).host?.trim()?.lowercase()?.trimEnd('.')
    }.getOrNull()?.takeIf { it.isNotEmpty() }
}
