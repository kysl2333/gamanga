package app.gamanga.desktop.ui.shell

/** 主界面一级导航项。 */
internal enum class NavItem(val label: String) {
    RECOMMEND("推荐"),
    LIBRARY("书架"),
    FAVORITES("收藏"),
    LOCAL_LIBRARY("本地书库"),
    BROWSE("浏览"),
    DISCOVER("发现"),
    HISTORY("历史"),
    DOWNLOADS("下载"),
    STATS("统计"),
    SETTINGS("设置"),
}
