package app.gamanga.desktop.core.webview

/**
 * 半网页架构的浏览器宿主接口。
 *
 * 基于 JCEF 内嵌 Chromium，负责源站登录、OAuth 回调、挑战页与浏览器兜底阅读；
 * 原生 HTTP 层经 [exportCookies] 借会话取数（含 HttpOnly Cookie）。
 */
interface WebViewHost {
    /** 在内嵌浏览器中打开 [url]（登录 / OAuth / 盾页面 / 兜底阅读）。 */
    fun open(url: String)

    /** 导出 [domain] 下的 cookie 给原生层。 */
    fun exportCookies(domain: String, timeoutMs: Long = 3_000): Map<String, String>

    /** 关闭内嵌浏览器。 */
    fun close()
}
