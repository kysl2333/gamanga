package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.SourceHealth
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceProxyConfig
import app.gamanga.desktop.source.SourceProxyMode
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ChapterRefreshSection(repository: LibraryRepository, say: (String, Boolean) -> Unit) {
    var mode by remember { mutableStateOf(ChapterRefresh.mode(repository)) }
    var refreshing by remember { mutableStateOf(false) }
    var lastRun by remember { mutableStateOf(ChapterRefresh.lastRun(repository)) }
    var result by remember { mutableStateOf<String?>(null) }
    var allowCopymangaDownload by remember { mutableStateOf(repository.isCopymangaDownloadAllowed()) }
    val scope = rememberCoroutineScope()
    val pending by ChapterRefresh.pending.collectAsState()

    SettingsPageHeader("书架刷新", "检查书架里每本漫画的章节数，有新章节就在封面右上角标一个绿点；默认自动跳过拷贝漫画防风控。")

    SettingsGroup("刷新时机") {
        SettingsCard {
            ChapterRefresh.MODE_LABELS.forEachIndexed { index, (value, label) ->
                if (index > 0) SettingsDivider()
                Box(
                    Modifier.fillMaxWidth().primaryPress {
                        mode = value
                        ChapterRefresh.setMode(repository, value)
                        say("刷新时机：$label", false)
                    }
                ) {
                    SettingsRow(
                        label,
                        when (value) {
                            ChapterRefresh.MODE_MANUAL -> "只在点书架「全部漫画」旁的刷新图标时检查。"
                            ChapterRefresh.MODE_LAUNCH -> "每次启动后台检查一遍，最及时但最费流量。"
                            ChapterRefresh.MODE_DAILY -> "距上次成功刷新满 24 小时才检查一次。"
                            else -> "距上次成功刷新满 7 天才检查一次。"
                        },
                    ) {
                        if (mode == value) {
                            Icon(
                                imageVector = DockIcons.Check,
                                contentDescription = "当前选择",
                                tint = Tokens.Color.Accent,
                                modifier = Modifier.size(16.dp),
                            )
                        } else {
                            Box(Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
    }

    SettingsGroup("立即刷新") {
        SettingsCard {
            SettingsRow(
                "刷新整个书架",
                result ?: if (lastRun > 0) "上次刷新：${formatTimestamp(lastRun)}" else "还没刷新过。",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsButton(
                        enabled = !refreshing,
                        onClick = {
                            refreshing = true
                            result = null
                            scope.launch {
                                try {
                                    val found = ChapterRefresh.run(repository, "设置页手动刷新")
                                    lastRun = ChapterRefresh.lastRun(repository)
                                    result = found.message
                                } finally {
                                    refreshing = false
                                }
                            }
                        },
                    ) { MixText("立即刷新", fontSize = 12.5.sp) }
                    if (refreshing) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                }
            }
            if (pending.isNotEmpty()) {
                SettingsDivider()
                SettingsRow("待看的新章节", "进入对应漫画的详情页后绿点会消失。") {
                    MixText("${pending.values.sum()} 话", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
                }
            }
        }
    }

    SettingsGroup("风控保护") {
        SettingsCard {
            SettingsRow(
                "允许拷贝漫画离线下载",
                "默认关闭；拷贝源对批量抓图风控极严。开启后同一时间只下载一个拷贝章节，触发限制会自动停下。",
            ) {
                SettingsSwitch(
                    checked = allowCopymangaDownload,
                    onCheckedChange = { checked ->
                        allowCopymangaDownload = checked
                        repository.setCopymangaDownloadAllowed(checked)
                        say(
                            if (checked) "已允许拷贝漫画离线下载（注意风控）"
                            else "已关闭拷贝漫画离线下载",
                            false,
                        )
                    },
                )
            }
        }
    }
}

private fun formatTimestamp(ms: Long): String = runCatching {
    java.time.Instant.ofEpochMilli(ms)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}.getOrDefault("-")

/** 代理设置草稿快照（使用普通 Map 规避 SnapshotStateMap 未重写 equals 的引用比较陷阱）。 */
internal data class ProxySnapshot(
    val on: Boolean,
    val host: String,
    val port: String,
    val protocol: String,
    val perSource: Map<String, Boolean>,
    val customSources: Map<String, SourceProxyConfig> = emptyMap(),
)

// CONSTRAINT: 必须逐项比较 perSource 与 customSources，切勿直接对 SnapshotStateMap 做 != 比较（退化为引用相等永远判定脏）。
internal fun isProxyDirty(current: ProxySnapshot, saved: ProxySnapshot): Boolean {
    if (current.on != saved.on || current.host != saved.host ||
        current.port != saved.port || current.protocol != saved.protocol
    ) return true
    val keys = current.perSource.keys + saved.perSource.keys
    if (keys.any { key -> (current.perSource[key] ?: true) != (saved.perSource[key] ?: true) }) {
        return true
    }
    val customKeys = current.customSources.keys + saved.customSources.keys
    return customKeys.any { key ->
        val c = current.customSources[key] ?: SourceProxyConfig()
        val s = saved.customSources[key] ?: SourceProxyConfig()
        c != s
    }
}

@Composable
internal fun ProxySettingsSection(repository: LibraryRepository, say: (String, Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var proxyOn by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_ENABLED) == "1") }
    var proxyHost by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_HOST) ?: "") }
    var proxyPort by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_PORT) ?: "") }
    var proxyProtocol by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_PROTOCOL) ?: "HTTP") }
    var proxyTesting by remember { mutableStateOf(false) }
    var customTestingSource by remember { mutableStateOf<SourceType?>(null) }

    val initialOverrides = remember { repository.loadSourceProxyOverrides() }
    val sourceModes = remember {
        mutableStateMapOf<String, SourceProxyMode>().apply {
            Sources.all().forEach { adapter ->
                this[adapter.type.name] = initialOverrides[adapter.type]?.mode ?: SourceProxyMode.FOLLOW_GLOBAL
            }
        }
    }
    val sourceHosts = remember {
        mutableStateMapOf<String, String>().apply {
            Sources.all().forEach { adapter ->
                this[adapter.type.name] = initialOverrides[adapter.type]?.host.orEmpty()
            }
        }
    }
    val sourcePorts = remember {
        mutableStateMapOf<String, String>().apply {
            Sources.all().forEach { adapter ->
                val p = initialOverrides[adapter.type]?.port ?: 0
                this[adapter.type.name] = if (p > 0) p.toString() else ""
            }
        }
    }
    val sourceProtocols = remember {
        mutableStateMapOf<String, String>().apply {
            Sources.all().forEach { adapter ->
                this[adapter.type.name] = initialOverrides[adapter.type]?.protocol ?: "HTTP"
            }
        }
    }

    fun buildSourceOverrides(): Map<SourceType, SourceProxyConfig> = buildMap {
        Sources.all().forEach { adapter ->
            val key = adapter.type.name
            put(
                adapter.type,
                SourceProxyConfig(
                    mode = sourceModes[key] ?: SourceProxyMode.FOLLOW_GLOBAL,
                    host = sourceHosts[key]?.trim()?.ifBlank { null },
                    port = sourcePorts[key]?.trim()?.toIntOrNull() ?: 0,
                    protocol = sourceProtocols[key] ?: "HTTP",
                ),
            )
        }
    }

    val currentSnapshot = ProxySnapshot(
        on = proxyOn,
        host = proxyHost.trim(),
        port = proxyPort.trim(),
        protocol = proxyProtocol,
        perSource = sourceModes.mapValues { (_, m) -> m != SourceProxyMode.DIRECT },
        customSources = buildSourceOverrides().mapKeys { it.key.name },
    )
    var savedSnapshot by remember { mutableStateOf(currentSnapshot) }
    var effectiveProxy by remember { mutableStateOf(Http.currentProxy()) }
    val editingText = "${proxyProtocol}://${proxyHost.trim()}:${proxyPort.trim()}"
    val effectiveText = if (effectiveProxy.enabled) {
        "${effectiveProxy.protocol}://${effectiveProxy.host}:${effectiveProxy.port}"
    } else {
        "未启用（全局直连）"
    }
    val editingDiffers = proxyOn != effectiveProxy.enabled || (proxyOn && editingText != effectiveText)
    val proxyDirty = isProxyDirty(currentSnapshot, savedSnapshot)

    SettingsPageHeader("网络代理", "配置全局与分源独立代理，按源选择跟随全局、直连或自定义代理。")

    SettingsGroup("全局代理") {
        SettingsCard {
            SettingsRow(
                "当前生效",
                if (editingDiffers) "编辑中：${if (proxyOn) editingText else "不启用"}，尚未保存" else effectiveText,
            ) {
                if (proxyDirty) {
                    MixText("有未保存更改", color = Tokens.Color.Warning, fontSize = 12.sp)
                } else {
                    Box(
                        Modifier.size(7.dp).background(
                            if (effectiveProxy.enabled) Tokens.Color.Success else Tokens.Color.TextTertiary,
                            CircleShape,
                        )
                    )
                }
            }
            SettingsDivider()
            SettingsRow("启用全局代理", "仅影响设为「跟随全局」的源与推荐/更新请求。") {
                SettingsSwitch(checked = proxyOn, onCheckedChange = { proxyOn = it })
            }
            SettingsDivider()
            SettingsRow("代理地址", "本机代理软件一般填 127.0.0.1。") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsField(proxyHost, { proxyHost = it }, "127.0.0.1", Modifier.width(150.dp))
                    SettingsField(
                        proxyPort,
                        { proxyPort = it.filter { c -> c.isDigit() }.take(5) },
                        "7890",
                        Modifier.width(84.dp),
                    )
                }
            }
            SettingsDivider()
            SettingsRow("协议", "协议不匹配时会出现「能连代理但全网不通」。") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("HTTP", "SOCKS5").forEach { proto ->
                        SettingsSegmented(
                            label = proto,
                            selected = proxyProtocol == proto,
                            onClick = { proxyProtocol = proto },
                        )
                    }
                }
            }
            SettingsDivider()
            SettingsRow("测试连接", "两个探针验证全局代理是否可用；协议选错会直接提示。") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsButton(
                        enabled = !proxyTesting && proxyHost.isNotBlank() && proxyPort.isNotBlank(),
                        onClick = {
                            proxyTesting = true
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        Http.testProxyConnection(
                                            proxyHost,
                                            proxyPort.trim().toIntOrNull() ?: 0,
                                            proxyProtocol,
                                        )
                                    }
                                    say(
                                        result?.let { "测试失败：$it" }
                                            ?: "连通正常（谷歌 204 探针通过）—— 仅测试，尚未保存",
                                        result != null,
                                    )
                                } finally {
                                    proxyTesting = false
                                }
                            }
                        },
                    ) { MixText("测试", fontSize = 12.5.sp) }
                    if (proxyTesting) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                }
            }
        }
    }

    SettingsGroup("按源独立代理") {
        SettingsCard {
            Sources.all().forEachIndexed { index, adapter ->
                if (index > 0) SettingsDivider()
                val key = adapter.type.name
                val mode = sourceModes[key] ?: SourceProxyMode.FOLLOW_GLOBAL
                val subtitle = when (mode) {
                    SourceProxyMode.FOLLOW_GLOBAL -> "跟随全局代理设置"
                    SourceProxyMode.DIRECT -> "强制直连，不走代理"
                    SourceProxyMode.CUSTOM -> {
                        val h = sourceHosts[key]?.trim().orEmpty()
                        val p = sourcePorts[key]?.trim().orEmpty()
                        val proto = sourceProtocols[key] ?: "HTTP"
                        if (h.isNotEmpty() && p.isNotEmpty()) "独立代理：$proto://$h:$p" else "请填写独立代理地址与端口"
                    }
                }
                SettingsStackRow(sourceNameOf(adapter.type), subtitle) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf(
                            SourceProxyMode.FOLLOW_GLOBAL to "跟随全局",
                            SourceProxyMode.DIRECT to "直连",
                            SourceProxyMode.CUSTOM to "自定义",
                        ).forEach { (targetMode, label) ->
                            SettingsSegmented(
                                label = label,
                                selected = mode == targetMode,
                                onClick = { sourceModes[key] = targetMode },
                            )
                        }
                    }
                    if (mode == SourceProxyMode.CUSTOM) {
                        Spacer(Modifier.height(10.dp))
                        val sHost = sourceHosts[key].orEmpty()
                        val sPort = sourcePorts[key].orEmpty()
                        val sProto = sourceProtocols[key] ?: "HTTP"
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            listOf("HTTP", "SOCKS5").forEach { proto ->
                                SettingsSegmented(
                                    label = proto,
                                    selected = sProto == proto,
                                    onClick = { sourceProtocols[key] = proto },
                                )
                            }
                            SettingsField(
                                value = sHost,
                                onValueChange = { sourceHosts[key] = it },
                                placeholder = "127.0.0.1",
                                modifier = Modifier.width(142.dp),
                            )
                            SettingsField(
                                value = sPort,
                                onValueChange = { v -> sourcePorts[key] = v.filter { c -> c.isDigit() }.take(5) },
                                placeholder = "7890",
                                modifier = Modifier.width(76.dp),
                            )
                            SettingsButton(
                                enabled = customTestingSource != adapter.type && sHost.isNotBlank() && sPort.isNotBlank(),
                                onClick = {
                                    customTestingSource = adapter.type
                                    scope.launch {
                                        try {
                                            val result = withContext(Dispatchers.IO) {
                                                Http.testProxyConnection(
                                                    sHost,
                                                    sPort.trim().toIntOrNull() ?: 0,
                                                    sProto,
                                                )
                                            }
                                            say(
                                                result?.let { "${sourceNameOf(adapter.type)} 独立代理失败：$it" }
                                                    ?: "${sourceNameOf(adapter.type)} 独立代理连通正常（尚未保存）",
                                                result != null,
                                            )
                                        } finally {
                                            if (customTestingSource == adapter.type) customTestingSource = null
                                        }
                                    }
                                },
                            ) { MixText("测试", fontSize = 12.sp) }
                            if (customTestingSource == adapter.type) {
                                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                            }
                        }
                    }
                }
            }
        }
    }

    SettingsGroup("保存") {
        SettingsCard {
            SettingsRow("保存代理配置", "保存后新请求立即生效；内置浏览器与取图探针需重启应用。") {
                SettingsButton(
                    primary = true,
                    enabled = !proxyOn || (proxyHost.isNotBlank() && proxyPort.isNotBlank()),
                    onClick = {
                        val overrides = buildSourceOverrides()
                        repository.setPref(LibraryRepository.PREF_PROXY_ENABLED, if (proxyOn) "1" else "0")
                        repository.setPref(LibraryRepository.PREF_PROXY_HOST, proxyHost.trim())
                        repository.setPref(LibraryRepository.PREF_PROXY_PORT, proxyPort.trim())
                        repository.setPref(LibraryRepository.PREF_PROXY_PROTOCOL, proxyProtocol)
                        repository.saveSourceProxyOverrides(overrides)

                        Http.configureProxy(
                            enabled = proxyOn,
                            host = proxyHost.trim(),
                            port = proxyPort.trim().toIntOrNull() ?: 0,
                            protocol = proxyProtocol,
                        )
                        Http.configureSourceProxies(overrides)
                        effectiveProxy = Http.currentProxy()
                        savedSnapshot = ProxySnapshot(
                            on = proxyOn,
                            host = proxyHost.trim(),
                            port = proxyPort.trim(),
                            protocol = proxyProtocol,
                            perSource = sourceModes.mapValues { (_, m) -> m != SourceProxyMode.DIRECT },
                            customSources = overrides.mapKeys { it.key.name },
                        )
                        val customCount = overrides.values.count { it.isCustomValid }
                        val customNote = if (customCount > 0) " · 含 $customCount 个分源独立代理" else ""
                        say(
                            if (proxyOn) "全局代理已启用：$editingText$customNote（内置浏览器重启生效）"
                            else "全局代理已关闭$customNote",
                            false,
                        )
                    },
                ) { MixText("保存", color = Color.White, fontSize = 12.5.sp) }
            }
        }
    }
}

@Composable
internal fun SourceConfigSection(onNotice: (String, Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(SourceConfig.rawSnapshot()) }
    var saved by remember { mutableStateOf(SourceConfig.rawSnapshot()) }
    var expanded by remember { mutableStateOf<Set<SourceType>>(emptySet()) }
    var saving by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf<SourceType?>(null) }
    var testResult by remember { mutableStateOf<Pair<SourceType, String>?>(null) }
    var saveResult by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun endpointOf(type: SourceType): SourceEndpoint = editing[type] ?: SourceEndpoint()
    fun update(type: SourceType, f: (SourceEndpoint) -> SourceEndpoint) {
        editing = editing + (type to f(endpointOf(type)))
        saveResult = null
    }

    val dirty = editing.filterValues { !it.isEmpty } != saved.filterValues { !it.isEmpty }

    SettingsPageHeader("源站更换", "修改内置源域名，或接入 Komga / Kavita / OPDS 自建漫画书库；保存后立即生效。")

    val builtInTypes = listOf(
        SourceType.KOMIIC,
        SourceType.GODA,
        SourceType.MANGABZ,
        SourceType.COPYMANGA,
    )

    SettingsGroup("内置源站地址") {
        SettingsCard {
            builtInTypes.forEachIndexed { index, type ->
                val def = SourceConfig.DEFAULTS[type] ?: SourceEndpoint()
                val e = endpointOf(type)
                val more = type in expanded
                if (index > 0) SettingsDivider()
                SettingsStackRow(sourceNameOf(type), "生效地址：${SourceConfig.baseUrl(type)}") {
                    SettingsField(e.baseUrl, { v -> update(type) { it.copy(baseUrl = v) } }, def.baseUrl)
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SettingsButton(
                            enabled = testing != type,
                            onClick = {
                                testing = type
                                testResult = null
                                scope.launch {
                                    try {
                                        val base = SourceConfig.previewBase(type, endpointOf(type).baseUrl)
                                        val ua = SourceConfig.previewUserAgent(type, endpointOf(type).userAgent)
                                        val headers = if (ua != null) mapOf("User-Agent" to ua) else emptyMap()
                                        val msg = try {
                                            val code = withContext(Dispatchers.IO) { Http.statusOf(base, headers, type) }
                                            when (code) {
                                                in 200..399 -> "连通 · HTTP $code · $base"
                                                in 400..499 -> "地址可达，HTTP $code 拒绝了请求 · $base"
                                                else -> "站点异常 · HTTP $code · $base"
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            "连不上 · ${e.message ?: e::class.simpleName ?: "未知错误"} · $base"
                                        }
                                        testResult = type to "$msg · 仅测试，未保存"
                                    } finally {
                                        if (testing == type) testing = null
                                    }
                                }
                            },
                        ) { MixText("测试连接", fontSize = 12.5.sp) }
                        SettingsTextButton(
                            enabled = !e.isEmpty,
                            onClick = { update(type) { SourceEndpoint() }; testResult = null },
                        ) { MixText("清空", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                        SettingsTextButton(
                            onClick = { expanded = if (more) expanded - type else expanded + type },
                        ) { MixText(if (more) "收起" else "更多", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                        if (testing == type) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                    }
                    if (more) {
                        Spacer(Modifier.height(10.dp))
                        SettingsField(
                            e.backupBaseUrls.joinToString(", "),
                            { v -> update(type) { it.copy(backupBaseUrls = v.split(',').map(String::trim).filter(String::isNotBlank)) } },
                            "备用地址，多个用英文逗号分隔（留空 = 无）",
                        )
                        Spacer(Modifier.height(8.dp))
                        SettingsField(
                            e.apiBaseUrls.joinToString(", "),
                            { v -> update(type) { it.copy(apiBaseUrls = v.split(',').map(String::trim).filter(String::isNotBlank)) } },
                            def.apiBaseUrls.joinToString(", ").ifBlank { "接口域名（留空 = 与主站同域）" },
                        )
                        Spacer(Modifier.height(8.dp))
                        SettingsField(
                            e.userAgent,
                            { v -> update(type) { it.copy(userAgent = v) } },
                            "浏览器标识 UA（留空 = 内置桌面 Chrome）",
                        )
                    }
                    testResult?.takeIf { it.first == type }?.let { (_, msg) ->
                        Spacer(Modifier.height(8.dp))
                        MixText(
                            msg,
                            color = if (msg.startsWith("连通")) Tokens.Color.Success else Tokens.Color.Danger,
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }
        }
    }

    SettingsGroup("自建书库协议（Komga / Kavita / OPDS）") {
        SettingsCard {
            SourceConfig.SELF_HOSTED_TYPES.forEachIndexed { index, type ->
                val e = endpointOf(type)
                val more = type in expanded
                val activeBase = SourceConfig.baseUrl(type)
                val placeholder = when (type) {
                    SourceType.KOMGA -> "http://192.168.1.10:25600"
                    SourceType.KAVITA -> "http://192.168.1.10:5000"
                    SourceType.OPDS -> "http://192.168.1.10:8080/opds/v1.2/catalog"
                    else -> "http://localhost:8080"
                }
                val keyPlaceholder = when (type) {
                    SourceType.KOMGA -> "X-API-Key（可选，优先于账号密码）"
                    SourceType.KAVITA -> "Kavita Auth Key（用户设置 → Manage Auth Keys）"
                    SourceType.OPDS -> "Bearer Token（可选）"
                    else -> "API Key"
                }
                val probePath = when (type) {
                    SourceType.KOMGA -> "/api/v1/series?size=1"
                    SourceType.KAVITA -> "/api/Search/search?queryString=a"
                    else -> ""
                }
                if (index > 0) SettingsDivider()
                SettingsStackRow(
                    sourceNameOf(type),
                    if (activeBase.isNotBlank()) "已启用：$activeBase" else "未配置（填写地址并保存后即挂载到浏览与全局搜索）",
                ) {
                    SettingsField(e.baseUrl, { v -> update(type) { it.copy(baseUrl = v) } }, placeholder)
                    Spacer(Modifier.height(8.dp))
                    SettingsField(
                        e.apiKey,
                        { v -> update(type) { it.copy(apiKey = v) } },
                        keyPlaceholder,
                        password = true,
                        passwordToggle = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SettingsButton(
                            enabled = testing != type && e.baseUrl.isNotBlank(),
                            onClick = {
                                testing = type
                                testResult = null
                                scope.launch {
                                    try {
                                        val draft = endpointOf(type)
                                        val base = SourceConfig.previewBase(type, draft.baseUrl)
                                        val headers = buildMap {
                                            putAll(SourceConfig.previewAuthHeaders(type, draft))
                                            SourceConfig.previewUserAgent(type, draft.userAgent)?.let { put("User-Agent", it) }
                                        }
                                        val targetUrl = if (probePath.isNotEmpty()) "$base$probePath" else base
                                        val msg = try {
                                            val code = withContext(Dispatchers.IO) { Http.statusOf(targetUrl, headers, type) }
                                            when (code) {
                                                in 200..399 -> "连通 · HTTP $code · $base"
                                                401, 403 -> "地址可达但鉴权失败（HTTP $code），请检查 API Key 或账号密码"
                                                in 400..499 -> "地址可达，HTTP $code · $targetUrl"
                                                else -> "服务异常 · HTTP $code · $targetUrl"
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            "连不上 · ${e.message ?: e::class.simpleName ?: "未知错误"} · $base"
                                        }
                                        testResult = type to "$msg · 仅测试，未保存"
                                    } finally {
                                        if (testing == type) testing = null
                                    }
                                }
                            },
                        ) { MixText("测试连接", fontSize = 12.5.sp) }
                        SettingsTextButton(
                            enabled = !e.isEmpty,
                            onClick = { update(type) { SourceEndpoint() }; testResult = null },
                        ) { MixText("清空", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                        if (type != SourceType.KAVITA) {
                            SettingsTextButton(
                                onClick = { expanded = if (more) expanded - type else expanded + type },
                            ) { MixText(if (more) "收起账号密码" else "账号密码", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                        }
                        if (testing == type) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                    }
                    if (more && type != SourceType.KAVITA) {
                        Spacer(Modifier.height(10.dp))
                        SettingsField(
                            e.username,
                            { v -> update(type) { it.copy(username = v) } },
                            "HTTP Basic 用户名（可选）",
                        )
                        Spacer(Modifier.height(8.dp))
                        SettingsField(
                            e.password,
                            { v -> update(type) { it.copy(password = v) } },
                            "HTTP Basic 密码（可选）",
                            password = true,
                            passwordToggle = true,
                        )
                    }
                    testResult?.takeIf { it.first == type }?.let { (_, msg) ->
                        Spacer(Modifier.height(8.dp))
                        MixText(
                            msg,
                            color = if (msg.startsWith("连通")) Tokens.Color.Success else Tokens.Color.Danger,
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }
        }
    }

    SettingsGroup("保存") {
        SettingsCard {
            SettingsRow("保存配置", "保存后立即重建源并重新自检（拷贝漫画仅手动检测）。配置文件：${SourceConfig.defaultFile().absolutePath}") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsButton(
                        primary = true,
                        enabled = !saving && dirty,
                        onClick = {
                            saving = true
                            scope.launch {
                                try {
                                    saveResult = try {
                                        val normalized = withContext(Dispatchers.IO) { SourceConfig.save(editing) }
                                        saved = normalized
                                        editing = normalized
                                        SourceHealth.checkAllInBackground()
                                        "已保存并生效 · 正在重新自检" to false
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        "保存失败 · ${e.message ?: "未知错误"}" to true
                                    }
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    ) { MixText("保存", color = Color.White, fontSize = 12.5.sp) }
                    if (saving) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Accent)
                    if (dirty && !saving) MixText("有未保存的更改", color = Tokens.Color.Warning, fontSize = 11.5.sp)
                }
            }
        }
    }
    LaunchedEffect(saveResult) { saveResult?.let { (msg, err) -> onNotice(msg, err) } }
}
