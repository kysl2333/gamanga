package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.SourceProxyConfig
import app.gamanga.desktop.source.SourceProxyMode
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
internal fun ProxySettingsCard(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sourcesGeneration by Sources.generation.collectAsState()
    val allSources = remember(sourcesGeneration) { Sources.all() }

    var proxyOn by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_ENABLED) == "1") }
    var proxyHost by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_HOST) ?: "") }
    var proxyPort by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_PORT) ?: "") }
    var proxyProtocol by remember { mutableStateOf(repository.getPref(LibraryRepository.PREF_PROXY_PROTOCOL) ?: "HTTP") }
    var proxyTesting by remember { mutableStateOf(false) }
    var customTestingSource by remember { mutableStateOf<SourceId?>(null) }

    val initialOverrides = remember { repository.loadSourceProxyOverrides() }
    val sourceModes = remember {
        mutableStateMapOf<String, SourceProxyMode>().apply {
            allSources.forEach { adapter ->
                put(adapter.id.name, initialOverrides[adapter.id]?.mode ?: SourceProxyMode.FOLLOW_GLOBAL)
            }
        }
    }
    val sourceHosts = remember {
        mutableStateMapOf<String, String>().apply {
            allSources.forEach { adapter ->
                put(adapter.id.name, initialOverrides[adapter.id]?.host.orEmpty())
            }
        }
    }
    val sourcePorts = remember {
        mutableStateMapOf<String, String>().apply {
            allSources.forEach { adapter ->
                val p = initialOverrides[adapter.id]?.port ?: 0
                put(adapter.id.name, if (p > 0) p.toString() else "")
            }
        }
    }
    val sourceProtocols = remember {
        mutableStateMapOf<String, String>().apply {
            allSources.forEach { adapter ->
                put(adapter.id.name, initialOverrides[adapter.id]?.protocol ?: "HTTP")
            }
        }
    }

    fun buildSourceOverrides(): Map<SourceId, SourceProxyConfig> = buildMap {
        allSources.forEach { adapter ->
            val key = adapter.id.name
            put(
                adapter.id,
                SourceProxyConfig(
                    mode = sourceModes[key] ?: SourceProxyMode.FOLLOW_GLOBAL,
                    host = sourceHosts[key]?.trim()?.ifBlank { null },
                    port = sourcePorts[key]?.trim()?.toIntOrNull() ?: 0,
                    protocol = sourceProtocols[key] ?: "HTTP",
                ),
            )
        }
    }

    val currentSnapshot by remember(allSources) {
        derivedStateOf {
            ProxySnapshot(
                on = proxyOn,
                host = proxyHost.trim(),
                port = proxyPort.trim(),
                protocol = proxyProtocol,
                perSource = sourceModes.mapValues { (_, m) -> m != SourceProxyMode.DIRECT },
                customSources = buildSourceOverrides().mapKeys { it.key.name },
            )
        }
    }
    var savedSnapshot by remember { mutableStateOf(currentSnapshot) }

    LaunchedEffect(allSources) {
        val activeKeys = allSources.map { it.id.name }.toSet()
        val removedKeys = sourceModes.keys.filter { it !in activeKeys }
        val addedKeys = activeKeys.filter { it !in sourceModes }
        if (addedKeys.isEmpty() && removedKeys.isEmpty()) return@LaunchedEffect

        val newPerSource = savedSnapshot.perSource.toMutableMap()
        val newCustom = savedSnapshot.customSources.toMutableMap()
        for (key in removedKeys) {
            sourceModes.remove(key)
            sourceHosts.remove(key)
            sourcePorts.remove(key)
            sourceProtocols.remove(key)
            newPerSource.remove(key)
            newCustom.remove(key)
        }
        if (addedKeys.isNotEmpty()) {
            val currentOverrides = withContext(Dispatchers.IO) { repository.loadSourceProxyOverrides() }
            allSources.filter { it.id.name in addedKeys }.forEach { adapter ->
                val key = adapter.id.name
                val cfg = currentOverrides[adapter.id] ?: SourceProxyConfig()
                sourceModes[key] = cfg.mode
                sourceHosts[key] = cfg.host.orEmpty()
                sourcePorts[key] = if (cfg.port > 0) cfg.port.toString() else ""
                sourceProtocols[key] = cfg.protocol
                newPerSource[key] = cfg.mode != SourceProxyMode.DIRECT
                newCustom[key] = cfg
            }
        }
        savedSnapshot = savedSnapshot.copy(perSource = newPerSource, customSources = newCustom)
    }
    var proxySaving by remember { mutableStateOf(false) }
    var effectiveProxy by remember { mutableStateOf(Http.currentProxy()) }
    val effectiveText = if (effectiveProxy.enabled) {
        "${effectiveProxy.protocol}://${effectiveProxy.host}:${effectiveProxy.port}"
    } else {
        "未启用（全局直连）"
    }
    val proxyDirty by remember {
        derivedStateOf { isProxyDirty(currentSnapshot, savedSnapshot) }
    }
    val hasCustomSourceProxy = initialOverrides.values.any { it.mode != SourceProxyMode.FOLLOW_GLOBAL }

    SettingsCollapsibleCard(
        title = "网络代理",
        cardKey = "source.proxy",
        summary = if (proxyDirty) "$effectiveText · 有未保存更改" else effectiveText,
        statusColor = if (effectiveProxy.enabled) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = proxyOn || hasCustomSourceProxy,
        headerTrailing = {
            SettingsSwitch(checked = proxyOn, onCheckedChange = { proxyOn = it })
        },
    ) {
        SettingsRow(
            title = "代理地址",
            help = "本机代理软件（如 Clash / v2rayN）通常填 127.0.0.1 和对应端口。",
        ) {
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
        SettingsRow(
            title = "协议",
            help = "协议选错会导致能连上代理但网页打不开。",
        ) {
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
        SettingsRow(
            title = "测试全局代理",
        ) {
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
                                        ?: "连通正常（谷歌 204 探针通过）",
                                    result != null,
                                )
                            } finally {
                                proxyTesting = false
                            }
                        }
                    },
                ) { MixText("测试", fontSize = 12.5.sp) }
                if (proxyTesting) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
            }
        }

        allSources.forEach { adapter ->
            SettingsDivider()
            val key = adapter.id.name
            val mode = sourceModes[key] ?: SourceProxyMode.FOLLOW_GLOBAL
            val subtitle = when (mode) {
                SourceProxyMode.FOLLOW_GLOBAL -> "跟随全局"
                SourceProxyMode.DIRECT -> "强制直连"
                SourceProxyMode.CUSTOM -> {
                    val h = sourceHosts[key]?.trim().orEmpty()
                    val p = sourcePorts[key]?.trim().orEmpty()
                    val proto = sourceProtocols[key] ?: "HTTP"
                    if (h.isNotEmpty() && p.isNotEmpty()) "$proto://$h:$p" else "待填写地址与端口"
                }
            }
            SettingsStackRow(sourceNameOf(adapter.id), subtitle) {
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
                            enabled = customTestingSource != adapter.id && sHost.isNotBlank() && sPort.isNotBlank(),
                            onClick = {
                                customTestingSource = adapter.id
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
                                            result?.let { "${sourceNameOf(adapter.id)} 独立代理失败：$it" }
                                                ?: "${sourceNameOf(adapter.id)} 独立代理连通正常",
                                            result != null,
                                        )
                                    } finally {
                                        if (customTestingSource == adapter.id) customTestingSource = null
                                    }
                                }
                            },
                        ) { MixText("测试", fontSize = 12.sp) }
                        if (customTestingSource == adapter.id) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                        }
                    }
                }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "保存代理配置",
            help = "新请求立即生效；内嵌浏览器需重启应用后生效。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (proxyDirty) MixText("有未保存更改", color = Tokens.Color.Warning, fontSize = 11.5.sp)
                SettingsButton(
                    primary = true,
                    enabled = !proxySaving && (!proxyOn || (proxyHost.isNotBlank() && proxyPort.isNotBlank())),
                    onClick = {
                        val enabled = proxyOn
                        val host = proxyHost.trim()
                        val port = proxyPort.trim()
                        val proto = proxyProtocol
                        val overrides = buildSourceOverrides()
                        val modesSnapshot = sourceModes.toMap()
                        val savedText = "$proto://$host:$port"
                        proxySaving = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    repository.setPref(LibraryRepository.PREF_PROXY_ENABLED, if (enabled) "1" else "0")
                                    repository.setPref(LibraryRepository.PREF_PROXY_HOST, host)
                                    repository.setPref(LibraryRepository.PREF_PROXY_PORT, port)
                                    repository.setPref(LibraryRepository.PREF_PROXY_PROTOCOL, proto)
                                    repository.saveSourceProxyOverrides(overrides)

                                    Http.configureProxy(
                                        enabled = enabled,
                                        host = host,
                                        port = port.toIntOrNull() ?: 0,
                                        protocol = proto,
                                    )
                                    Http.configureSourceProxies(overrides)
                                }
                                effectiveProxy = Http.currentProxy()
                                savedSnapshot = ProxySnapshot(
                                    on = enabled,
                                    host = host,
                                    port = port,
                                    protocol = proto,
                                    perSource = modesSnapshot.mapValues { (_, m) -> m != SourceProxyMode.DIRECT },
                                    customSources = overrides.mapKeys { it.key.name },
                                )
                                val customCount = overrides.values.count { it.isCustomValid }
                                val customNote = if (customCount > 0) " · 含 $customCount 个分源独立代理" else ""
                                say(
                                    if (enabled) "全局代理已启用：$savedText$customNote（内置浏览器重启生效）"
                                    else "全局代理已关闭$customNote",
                                    false,
                                )
                            } finally {
                                proxySaving = false
                            }
                        }
                    },
                ) { MixText(if (proxySaving) "保存中…" else "保存", fontSize = 12.5.sp) }
            }
        }
    }
}
