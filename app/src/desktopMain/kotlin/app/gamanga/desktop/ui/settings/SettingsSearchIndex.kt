package app.gamanga.desktop.ui.settings

import androidx.compose.runtime.staticCompositionLocalOf

/** 设置页左侧导航分类（9 项 4 组）。 */
internal enum class SettingsCategory(
    val label: String,
    val group: String,
) {
    GENERAL("通用与界面", "偏好"),
    READING("快捷键", "偏好"),
    LIBRARY("书库浏览器", "书库与联网"),
    STORAGE("本地存储", "书库与联网"),
    NETWORK("网络", "书库与联网"),
    PLUGIN_SOURCES("插件源", "扩展"),
    AI_PLUGINS("AI 与扩展", "扩展"),
    BACKUP_SYNC("备份与同步", "数据与系统"),
    ABOUT("关于与诊断", "数据与系统"),
}

internal data class SettingsSearchItem(
    val id: String,
    val category: SettingsCategory,
    val cardKey: String,
    val title: String,
    val keywords: List<String> = emptyList(),
)

/** 行级搜索跳转目标；递增 [nonce] 确保重复点击同一搜索结果也能再次展开并高亮。 */
internal data class SettingsFocusTarget(
    val category: SettingsCategory,
    val cardKey: String,
    val itemId: String,
    val nonce: Int,
)

internal val LocalSettingsFocus = staticCompositionLocalOf<SettingsFocusTarget?> { null }

/** 会话期内记住上次停留的设置分类，切页返回时不强制跳回首项。 */
internal object SettingsNavMemory {
    @Volatile
    var lastCategory: SettingsCategory = SettingsCategory.GENERAL
}

internal object SettingsSearchIndex {

    val groups: List<Pair<String, List<SettingsCategory>>> = listOf(
        "偏好" to listOf(SettingsCategory.GENERAL, SettingsCategory.READING),
        "书库与联网" to listOf(
            SettingsCategory.LIBRARY,
            SettingsCategory.STORAGE,
            SettingsCategory.NETWORK,
        ),
        "扩展" to listOf(
            SettingsCategory.PLUGIN_SOURCES,
            SettingsCategory.AI_PLUGINS,
        ),
        "数据与系统" to listOf(SettingsCategory.BACKUP_SYNC, SettingsCategory.ABOUT),
    )

    val items: List<SettingsSearchItem> = listOf(
        // 通用与界面
        SettingsSearchItem(
            id = "general.theme_mode",
            category = SettingsCategory.GENERAL,
            cardKey = "general.appearance",
            title = "主题模式",
            keywords = listOf("主题", "外观", "深色", "暗黑", "夜间", "亮色", "跟随系统", "dark", "theme"),
        ),
        SettingsSearchItem(
            id = "general.accent_palette",
            category = SettingsCategory.GENERAL,
            cardKey = "general.appearance",
            title = "亮色主题色",
            keywords = listOf("主题色", "配色", "晴空蓝", "樱花粉", "薄荷绿", "纯白", "黑白灰", "皮肤", "accent"),
        ),
        SettingsSearchItem(
            id = "general.pure_local",
            category = SettingsCategory.GENERAL,
            cardKey = "general.modules",
            title = "纯本地看书模式",
            keywords = listOf("纯本地", "本地模式", "离线", "极简", "dock", "局域网", "komga", "kavita", "opds"),
        ),
        SettingsSearchItem(
            id = "general.recommend",
            category = SettingsCategory.GENERAL,
            cardKey = "general.dock",
            title = "显示 Bangumi 推荐页",
            keywords = listOf("推荐", "bangumi", "番剧", "隐藏", "模块", "菜单栏", "dock"),
        ),
        SettingsSearchItem(
            id = "general.shelf_categories",
            category = SettingsCategory.GENERAL,
            cardKey = "general.modules",
            title = "显示书架顶部快捷分类胶囊",
            keywords = listOf("分类", "胶囊", "书架", "筛选", "隐藏"),
        ),
        SettingsSearchItem(
            id = "general.search_secondary",
            category = SettingsCategory.GENERAL,
            cardKey = "general.modules",
            title = "搜索和发现作为二级页返回上一页",
            keywords = listOf("搜索", "发现", "插件发现", "二级页", "返回上一页", "返回主页", "关闭", "清除", "x", "浏览"),
        ),
        SettingsSearchItem(
            id = "general.tray",
            category = SettingsCategory.GENERAL,
            cardKey = "general.window",
            title = "常驻系统托盘",
            keywords = listOf("托盘", "关闭", "隐藏", "后台", "窗口", "tray"),
        ),
        SettingsSearchItem(
            id = "general.reduce_motion",
            category = SettingsCategory.GENERAL,
            cardKey = "general.window",
            title = "减弱动效",
            keywords = listOf("动效", "动画", "减弱", "无障碍", "跟随系统", "motion", "reduce"),
        ),
        SettingsSearchItem(
            id = "general.file_assoc",
            category = SettingsCategory.GENERAL,
            cardKey = "general.window",
            title = "漫画压缩包文件关联",
            keywords = listOf("关联", "默认程序", "cbz", "cbr", "cb7", "双击", "打开", "快速预览"),
        ),
        // 快捷键
        SettingsSearchItem(
            id = "reading.shortcuts",
            category = SettingsCategory.READING,
            cardKey = "reading.shortcuts",
            title = "快捷键绑定",
            keywords = listOf("快捷键", "键盘", "老板键", "翻页", "旋转", "截图", "翻译", "shortcut"),
        ),
        SettingsSearchItem(
            id = "reading.toolbar",
            category = SettingsCategory.GENERAL,
            cardKey = "reading.toolbar",
            title = "阅读器工具栏与进度条缩略图",
            keywords = listOf("工具栏", "菜单栏", "图标", "排序", "拖拽", "隐藏", "缩略图", "进度条", "书签", "截图"),
        ),
        // 书库
        SettingsSearchItem(
            id = "storage.local_root",
            category = SettingsCategory.LIBRARY,
            cardKey = "storage.library",
            title = "书库文件夹",
            keywords = listOf("本地书库", "文件夹", "迁移", "cbz", "pdf", "epub", "rar", "7z", "忽略"),
        ),
        SettingsSearchItem(
            id = "storage.local_watch",
            category = SettingsCategory.LIBRARY,
            cardKey = "storage.library",
            title = "实时监听本地书库目录",
            keywords = listOf("监听", "实时", "自动扫描", "本地书库", "watch", "增量", "新漫画"),
        ),
        SettingsSearchItem(
            id = "source.self_hosted",
            category = SettingsCategory.LIBRARY,
            cardKey = "source.self_hosted",
            title = "自建书库",
            keywords = listOf("自建", "书库", "komga", "kavita", "opds", "局域网", "nas", "docker"),
        ),
        // 存储
        SettingsSearchItem(
            id = "storage.screenshot",
            category = SettingsCategory.STORAGE,
            cardKey = "storage.screenshot",
            title = "截图保存位置",
            keywords = listOf("截图", "原图", "目录", "screenshot"),
        ),
        SettingsSearchItem(
            id = "storage.download_dir",
            category = SettingsCategory.STORAGE,
            cardKey = "storage.cache",
            title = "离线下载目录与缓存",
            keywords = listOf("下载", "离线", "缓存", "清理", "封面", "页面缓存", "jcef"),
        ),
        SettingsSearchItem(
            id = "storage.auto_clean_read",
            category = SettingsCategory.STORAGE,
            cardKey = "storage.cache",
            title = "自动清理已读离线缓存",
            keywords = listOf("自动清理", "已读", "过期", "天数", "书签", "离线缓存", "释放空间"),
        ),
        SettingsSearchItem(
            id = "storage.page_cache",
            category = SettingsCategory.STORAGE,
            cardKey = "storage.cache",
            title = "在线阅读临时缓存上限",
            keywords = listOf("磁盘缓存", "lru", "省流量", "500mb", "缓存上限"),
        ),
        // 网络
        SettingsSearchItem(
            id = "source.proxy",
            category = SettingsCategory.NETWORK,
            cardKey = "source.proxy",
            title = "全局代理与分源独立代理",
            keywords = listOf("代理", "proxy", "http", "socks5", "梯子", "直连", "独立代理", "网络测试"),
        ),
        // 插件源
        SettingsSearchItem(
            id = "source.plugins",
            category = SettingsCategory.PLUGIN_SOURCES,
            cardKey = "source.plugins",
            title = "漫画源插件",
            keywords = listOf("插件", "js", "脚本", "漫画源", "venera", "导入", "仓库", "index.json", "自动检查", "脚本更新", "更新提示"),
        ),
        SettingsSearchItem(
            id = "source.refresh",
            category = SettingsCategory.PLUGIN_SOURCES,
            cardKey = "source.refresh",
            title = "书架刷新时机",
            keywords = listOf("刷新", "更新", "绿点", "每日", "每周"),
        ),
        SettingsSearchItem(
            id = "source.rate_limit",
            category = SettingsCategory.PLUGIN_SOURCES,
            cardKey = "source.rate_limit",
            title = "安全请求限制",
            keywords = listOf("限速", "护栏", "jitter", "风控", "安全请求"),
        ),
        // AI 与扩展
        SettingsSearchItem(
            id = "plugin.ai_translate",
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "plugin.ai_translate",
            title = "AI 漫画翻译",
            keywords = listOf("ai", "翻译", "免费", "b站", "openai", "mimo", "小米", "gemini", "deepseek", "千问", "硅基流动", "api", "key", "思考", "预译"),
        ),
        SettingsSearchItem(
            id = "plugin.local_ocr",
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "plugin.local_ocr",
            title = "本地 OCR",
            keywords = listOf("ocr", "lama", "擦除", "去字", "onnx", "directml", "gpu", "气泡", "hayai", "ppocr"),
        ),
        SettingsSearchItem(
            id = "plugin.upscale",
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "plugin.upscale",
            title = "超分辨率",
            keywords = listOf("超分", "超分辨率", "画质", "轻量", "高精度", "artcnn", "real-cugan", "cugan", "vulkan", "2x", "upscale", "gpu", "directml"),
        ),
        SettingsSearchItem(
            id = "plugin.panel_detector",
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "plugin.panel_detector",
            title = "AI 分镜导览",
            keywords = listOf("分镜", "分格", "导览", "rf-detr", "panel", "ai"),
        ),
        SettingsSearchItem(
            id = "plugin.browser",
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "plugin.browser",
            title = "内嵌浏览器内核",
            keywords = listOf("浏览器", "jcef", "cef", "cloudflare", "登录", "内核"),
        ),
        SettingsSearchItem(
            id = "plugin.root",
            category = SettingsCategory.AI_PLUGINS,
            cardKey = "plugin.root",
            title = "扩展组件与存储",
            keywords = listOf("插件目录", "纯英文", "ascii", "plugins", "路径", "根目录", "组件", "存储", "下载线路", "镜像", "底座", "vulkan"),
        ),
        // 备份与同步
        SettingsSearchItem(
            id = "backup.local",
            category = SettingsCategory.BACKUP_SYNC,
            cardKey = "backup.local",
            title = "本地备份与恢复",
            keywords = listOf("备份", "恢复", "导入", "导出", "zip"),
        ),
        SettingsSearchItem(
            id = "backup.settings_json",
            category = SettingsCategory.BACKUP_SYNC,
            cardKey = "backup.settings_json",
            title = "纯配置导出与导入",
            keywords = listOf("配置", "json", "导出", "导入", "脱敏", "恢复默认", "偏好"),
        ),
        SettingsSearchItem(
            id = "backup.webdav",
            category = SettingsCategory.BACKUP_SYNC,
            cardKey = "backup.webdav",
            title = "WebDAV 云端同步与退出自动同步",
            keywords = listOf("webdav", "云端", "同步", "退出自动同步", "坚果云", "合并"),
        ),
        SettingsSearchItem(
            id = "backup.mihon",
            category = SettingsCategory.BACKUP_SYNC,
            cardKey = "backup.mihon",
            title = "导入 Mihon / Tachiyomi 备份",
            keywords = listOf("mihon", "tachiyomi", "tachibk", "迁移", "换源"),
        ),
        // 关于与诊断
        SettingsSearchItem(
            id = "about.update",
            category = SettingsCategory.ABOUT,
            cardKey = "about.update",
            title = "检查版本更新与启动自动检查",
            keywords = listOf("更新", "自动检查", "版本", "release", "github", "update"),
        ),
        SettingsSearchItem(
            id = "about.diagnostics",
            category = SettingsCategory.ABOUT,
            cardKey = "about.diagnostics",
            title = "导出脱敏诊断包与运行环境",
            keywords = listOf("诊断", "日志", "log", "gpu", "directml", "安全模式", "dll", "许可", "license"),
        ),
    )

    private data class IndexedEntry(
        val item: SettingsSearchItem,
        val titleLower: String,
        val catLower: String,
        val kwLower: List<String>,
    )

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val indexedItems: List<IndexedEntry> by lazy {
        items.map { item ->
            IndexedEntry(
                item = item,
                titleLower = item.title.lowercase(),
                catLower = item.category.label.lowercase(),
                kwLower = item.keywords.map { it.lowercase() },
            )
        }
    }

    /**
     * 纯函数：按空白分词执行不区分大小写的行级检索。
     * 排序优先级：标题前缀匹配 > 标题包含 > 分类名或关键词包含。
     */
    fun search(query: String): List<SettingsSearchItem> {
        val tokens = query.trim().lowercase().split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        return indexedItems.mapNotNull { entry ->
            val allMatched = tokens.all { t ->
                entry.titleLower.contains(t) ||
                    entry.catLower.contains(t) ||
                    entry.kwLower.any { it.contains(t) }
            }
            if (!allMatched) return@mapNotNull null
            val score = when {
                tokens.all { entry.titleLower.startsWith(it) } -> 3
                tokens.all { entry.titleLower.contains(it) } -> 2
                else -> 1
            }
            entry.item to score
        }.sortedByDescending { it.second }.map { it.first }
    }
}
