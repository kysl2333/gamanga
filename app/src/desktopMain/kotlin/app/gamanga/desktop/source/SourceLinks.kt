package app.gamanga.desktop.source

import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.SourceType

/**
 * 源站漫画页地址（浏览器兜底 / 书架右键菜单「在浏览器中打开」）。
 */
fun browserUrl(type: SourceType, sourceMangaId: String): String {
    val base = SourceConfig.baseUrl(type)
    return when (type) {
        SourceType.KOMIIC -> "$base/comic/$sourceMangaId"
        SourceType.GODA -> "$base/manga/$sourceMangaId"
        SourceType.KOMGA -> if (base.isNotBlank()) "$base/series/$sourceMangaId" else SourceConfig.baseUrl(SourceType.KOMIIC)
        SourceType.KAVITA -> if (base.isNotBlank()) "$base/library/0/series/$sourceMangaId" else SourceConfig.baseUrl(SourceType.KOMIIC)
        SourceType.OPDS -> when {
            sourceMangaId.startsWith("http://", ignoreCase = true) ||
                sourceMangaId.startsWith("https://", ignoreCase = true) -> sourceMangaId
            base.isNotBlank() -> base
            else -> SourceConfig.baseUrl(SourceType.KOMIIC)
        }
        SourceType.MANGABZ -> "$base/${sourceMangaId}bz/"
        SourceType.COPYMANGA -> "$base/comic/$sourceMangaId"
        SourceType.LOCAL -> SourceConfig.baseUrl(SourceType.KOMIIC)
    }
}

/**
 * 源站搜索页地址（搜索失败/空结果时的「在浏览器里搜」兜底入口）。
 */
fun searchUrlOf(type: SourceType, keyword: String): String? {
    val base = SourceConfig.baseUrl(type)
    return when (type) {
        SourceType.MANGABZ -> "$base/search?title=${pathEncode(keyword)}"
        SourceType.COPYMANGA -> "$base/search?q=${pathEncode(keyword)}"
        SourceType.GODA -> "$base/s/${pathEncode(keyword)}"
        else -> null
    }
}

/**
 * 源站域名（cookie 持久化 key / 内嵌浏览器落地校验都按它走）。
 */
fun domainOf(type: SourceType): String = SourceConfig.domain(type)

/**
 * 源的人类可读名称（下载页任务行 / 书架卡片角标展示）。
 */
fun sourceNameOf(type: SourceType): String = when (type) {
    SourceType.KOMIIC -> "Komiic"
    SourceType.GODA -> "包子漫画"
    SourceType.KOMGA -> "Komga"
    SourceType.KAVITA -> "Kavita"
    SourceType.OPDS -> "OPDS"
    SourceType.MANGABZ -> "Mangabz"
    SourceType.COPYMANGA -> "拷贝漫画"
    SourceType.LOCAL -> "本地漫画"
}
