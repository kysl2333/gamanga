package app.gamanga.desktop.plugin

import app.gamanga.desktop.source.SourceCapabilities
import app.gamanga.desktop.source.SourceDiscoverSchema
import app.gamanga.desktop.source.SourceSearchOption

/** 兼容 Venera `ComicSource.settings` 的配置项输入类型。 */
enum class PluginSettingType {
    INPUT,
    SELECT,
    MULTI_SELECT,
    SWITCH,
    CALLBACK,
}

/** 插件单选配置项的候选值。 */
data class PluginSettingOption(
    val value: String,
    val label: String,
)

/** 插件声明的单个可编辑配置项元数据。 */
data class PluginSettingField(
    val key: String,
    val title: String,
    val type: PluginSettingType,
    val defaultValue: String = "",
    val options: List<PluginSettingOption> = emptyList(),
    val description: String = "",
    val buttonText: String = "",
    val validator: String? = null,
)

/** 插件声明的网页登录配置（对应 Venera `account.loginWithWebview`）。 */
data class PluginWebviewLoginConfig(
    val url: String,
    val hasCheckStatus: Boolean = false,
    val hasOnLoginSuccess: Boolean = false,
)

/** 插件声明的 Cookie 字段登录配置（对应 Venera `account.loginWithCookies`）。 */
data class PluginCookieLoginConfig(
    val fields: List<String> = emptyList(),
    val hasValidate: Boolean = false,
)

/** 插件声明的账号登录能力元数据（对应 Venera `ComicSource.account`）。 */
data class PluginAccountSchema(
    val hasLogin: Boolean = false,
    val loginWithWebview: PluginWebviewLoginConfig? = null,
    val loginWithCookies: PluginCookieLoginConfig? = null,
    val hasLogout: Boolean = false,
    val registerWebsite: String? = null,
) {
    val supportsAnyLogin: Boolean
        get() = hasLogin ||
            (loginWithWebview != null && loginWithWebview.url.isNotBlank()) ||
            (loginWithCookies != null && loginWithCookies.fields.isNotEmpty() && loginWithCookies.hasValidate)
}

/** 从 Venera 超集 JS 脚本 `ComicSource` 实例中提取的静态清单。 */
data class PluginManifest(
    val key: String,
    val name: String,
    val version: String,
    val minAppVersion: String,
    val url: String,
    val siteUrl: String = "",
    val hasSearch: Boolean,
    val hasSearchLoadNext: Boolean = false,
    val hasComic: Boolean,
    val hasEp: Boolean,
    val hasImageLoad: Boolean,
    val hasExplore: Boolean,
    val hasAccount: Boolean,
    val hasThumbnailLoad: Boolean = false,
    val capabilities: SourceCapabilities,
    val mangaUrlTemplate: String? = null,
    val searchUrlTemplate: String? = null,
    val loginUrl: String? = null,
    val settingsSchema: List<PluginSettingField> = emptyList(),
    val searchOptions: List<SourceSearchOption> = emptyList(),
    val accountSchema: PluginAccountSchema? = null,
    val discoverSchema: SourceDiscoverSchema = SourceDiscoverSchema(),
)
