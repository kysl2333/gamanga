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

    /** 窗口标题。 */
    const val TITLE = "$NAME_ZH $VERSION"

    /** HTTP User-Agent 的产品标识。 */
    const val UA_PRODUCT = "$NAME_EN/$VERSION"
}
