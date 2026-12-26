package app.gamanga.desktop.source

import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.SourceId

/**
 * 源站漫画页地址（浏览器兜底 / 书架右键菜单「在浏览器中打开」）。
 * 本地源、未配置服务地址的自建源与未安装插件一律返回 `null`，绝不回退到无关站点。
 */
fun browserUrl(source: SourceId, sourceMangaId: String): String? {
    if (source.isLocal) return null
    SourceRegistry.adapterOf(source)?.mangaWebUrl(sourceMangaId)?.takeIf { it.isNotBlank() }?.let { return it }
    val base = SourceConfig.baseUrl(source)
    return when (source) {
        SourceId.KOMGA -> if (base.isNotBlank()) "$base/series/$sourceMangaId" else null
        SourceId.KAVITA -> if (base.isNotBlank()) "$base/library/0/series/$sourceMangaId" else null
        SourceId.OPDS -> when {
            isHttpOrHttpsUrl(sourceMangaId) -> sourceMangaId
            base.isNotBlank() -> base
            else -> null
        }
        else -> null
    }
}

/**
 * 源站搜索页地址（搜索失败/空结果时的「在浏览器里搜」兜底入口）。
 */
fun searchUrlOf(source: SourceId, keyword: String): String? {
    if (source.isLocal) return null
    return SourceRegistry.adapterOf(source)?.searchWebUrl(keyword)?.takeIf { it.isNotBlank() }
}

/**
 * 源站域名（cookie 持久化 key / 内嵌浏览器落地校验都按它走）。
 */
fun domainOf(source: SourceId): String =
    SourceConfig.domain(source).ifBlank {
        val adapter = SourceRegistry.adapterOf(source)
        val fromHint = adapter?.capabilities?.matchDomainHints?.firstOrNull()
        val fromLogin = adapter?.loginWebUrl()?.let { runCatching { java.net.URI(it).host }.getOrNull() }
        (fromHint ?: fromLogin).orEmpty().trim().lowercase().removePrefix("www.")
    }

/**
 * 源的人类可读名称（下载页任务行 / 书架卡片角标展示）。
 */
fun sourceNameOf(source: SourceId): String = SourceRegistry.displayNameOf(source)
