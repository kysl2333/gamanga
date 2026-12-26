package app.gamanga.desktop.core

import java.util.concurrent.ConcurrentHashMap

/**
 * 统一敏感文本脱敏器（供日志、脱敏诊断包与插件运行时共用）。
 *
 * 覆盖：用户目录（含空格与非 ASCII 用户名）、SMB UNC 主机/共享路径、
 * JSON 转义凭据字段、HTTP 认证/Cookie/CSRF 头、URL 内联凭据（含单令牌）、
 * Basic/Bearer/JWT/主流平台 Token 前缀、单引号与复合键名查询参数以及 DPAPI 密文。
 */
internal object SensitiveTextRedactor {

    private val userNameRegexCache = ConcurrentHashMap<String, Regex>()

    private val SANITIZE_WIN_USERS_REGEX =
        Regex("""([A-Za-z]:)?[\\/]{1,2}Users[\\/]{1,2}(?:[^\\/"'\r\n]+?(?=[\\/]|["'\r\n]|$)|[^\\/\s"']+)""", RegexOption.IGNORE_CASE)
    private val SANITIZE_HOME_REGEX = Regex("""/home/[^/\s"']+""")
    private val SANITIZE_SMB_UNC_REGEX = Regex("""\\\\[A-Za-z0-9._-]+\\[^\\/\s"'<>|:*?]+""")
    // CONSTRAINT: JSON 脱敏必须优先于 Header 与查询参数执行，且支持转义引号 \"，避免值内部含引号时提前截断泄露后缀。
    private val SANITIZE_JSON_SECRET_REGEX = Regex(
        """(?im)("(?:[a-z0-9_.-]*(?:cookie|set-cookie|authorization|token|password|passwd|secret|api[_-]?key|auth[_-]?key|session(?:[_-]?id)?|credential|username|__gamanga_host_[a-z0-9_]+)|pass|pwd|user)"\s*:\s*")((?:\\.|[^"\\])*)(")""",
    )
    private val SANITIZE_HEADER_SECRET_REGEX = Regex(
        """(?im)\b(Cookie|Set-Cookie|Authorization|Proxy-Authorization|X-API-Key|X-Auth-Token|X-Access-Token|X-Session-Id|X-CSRF-Token|X-Image-Ticket|Api-Key|Private-Token|Session)\b(\s*[:=]\s*)([^\r\n]+)""",
    )
    private val SANITIZE_QUOTED_KV_REGEX = Regex(
        """(?i)\b([a-z0-9_.-]*(?:token|password|passwd|secret|api[_-]?key|auth[_-]?key|session[_-]?id|cookie))(\s*[:=]\s*)(['"])((?:\\.|(?!\3).)*)\3""",
    )
    private val SANITIZE_QUERY_SECRET_REGEX = Regex(
        """(?i)\b([a-z0-9_.-]*(?:token|password|passwd|secret|api[_-]?key|auth[_-]?key|session[_-]?id))(=|%3[dD])([^&\s"';]+)""",
    )
    private val SANITIZE_URL_AUTH_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\s@]+@)""")
    private val SANITIZE_AUTH_SCHEME_REGEX = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
    private val SANITIZE_JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
    private val SANITIZE_TOKEN_PREFIX_REGEX = Regex(
        """\b(?:sk-[A-Za-z0-9_-]{12,}|ttp-[A-Za-z0-9_-]{12,}|tp-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|glpat-[A-Za-z0-9_-]{20,})\b""",
    )
    private val SANITIZE_DPAPI_REGEX = Regex("""(?i)dpapi:v\d+:[A-Za-z0-9+/=%-]+""")

    private fun userNameRegex(userName: String): Regex =
        userNameRegexCache.computeIfAbsent(userName) { raw ->
            val escaped = Regex.escape(raw)
            // 同时兼容含中文或空格的 Windows 用户名，避免 ASCII \b 失效。
            if (raw.all { it.code < 128 && (it.isLetterOrDigit() || it == '_') }) {
                Regex("""\b$escaped\b""", RegexOption.IGNORE_CASE)
            } else {
                Regex("""(?<![\p{L}\p{N}_])$escaped(?![\p{L}\p{N}_])""", RegexOption.IGNORE_CASE)
            }
        }

    fun redact(
        text: String,
        userName: String? = System.getProperty("user.name"),
        homeDir: String? = System.getProperty("user.home"),
    ): String {
        if (text.isEmpty()) return text
        var out = text
        if (!homeDir.isNullOrBlank()) {
            val slash = homeDir.replace('\\', '/')
            val backslash = homeDir.replace('/', '\\')
            val escaped = backslash.replace("\\", "\\\\")
            listOf(escaped, backslash, slash).distinct().forEach { variant ->
                out = out.replace(variant, "%USERPROFILE%", ignoreCase = true)
            }
        }
        out = out.replace(SANITIZE_WIN_USERS_REGEX) { "%USERPROFILE%" }
        out = out.replace(SANITIZE_HOME_REGEX) { "%USERPROFILE%" }
        out = out.replace(SANITIZE_SMB_UNC_REGEX) { "\\\\<smb-host>\\<share>" }
        if (!userName.isNullOrBlank() && userName.length >= 2) {
            out = out.replace(userNameRegex(userName), "<user>")
        }
        out = out.replace(SANITIZE_JSON_SECRET_REGEX, "$1***$3")
        out = out.replace(SANITIZE_QUOTED_KV_REGEX, "$1$2$3***$3")
        out = out.replace(SANITIZE_HEADER_SECRET_REGEX, "$1$2***")
        out = out.replace(SANITIZE_QUERY_SECRET_REGEX, "$1$2***")
        out = out.replace(SANITIZE_URL_AUTH_REGEX, "$1***@")
        out = out.replace(SANITIZE_AUTH_SCHEME_REGEX, "$1 ***")
        out = out.replace(SANITIZE_JWT_REGEX, "***")
        out = out.replace(SANITIZE_TOKEN_PREFIX_REGEX, "***")
        out = out.replace(SANITIZE_DPAPI_REGEX, "dpapi:***")
        return out
    }
}
