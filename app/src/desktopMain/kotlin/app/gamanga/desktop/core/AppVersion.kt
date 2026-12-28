package app.gamanga.desktop.core

/**
 * 应用名称与版本号。
 *
 * 版本号由根目录 `gradle.properties` 中的 `gamanga.version` 在编译期生成 [BuildInfo.VERSION]，
 * 窗口标题、关于页、HTTP User-Agent 与打包脚本统一复用同一来源。
 */
object AppVersion {
    const val NAME_ZH = "Gaaa漫画"
    const val NAME_EN = "Gamanga"
    const val VERSION = BuildInfo.VERSION

    /** HTTP User-Agent 的产品标识（RFC 9110 ASCII product-version token）。 */
    val UA_PRODUCT: String = formatUaProduct(VERSION)

    internal fun formatUaProduct(version: String): String {
        // CONSTRAINT: RFC 9110 §10.1.5 要求 product-version 为纯 ASCII token；
        // Rust http::HeaderValue::from_str 与 JDK HttpRequest 均会丢弃或拒绝非 ASCII 头值，
        // 导致 GitHub / Bangumi 等校验 User-Agent 的接口返回 403。
        val sanitized = version
            .filter { ch ->
                ch in '0'..'9' || ch in 'a'..'z' || ch in 'A'..'Z' ||
                    ch == '.' || ch == '-' || ch == '_' || ch == '+'
            }
            .trim('-', '.', '_', '+')
        return if (sanitized.isNotEmpty()) "$NAME_EN/$sanitized" else NAME_EN
    }
}
