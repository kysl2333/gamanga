package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.SourceHealth
import app.gamanga.desktop.data.SourceStatus
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.gamanga.desktop.source.KOMIIC_DEFAULT_ANON_LIMIT
import app.gamanga.desktop.source.KOMIIC_DEFAULT_LOGIN_LIMIT
import app.gamanga.desktop.source.KomiicQuotaLevel
import app.gamanga.desktop.source.KomiicQuotaTracker
import app.gamanga.desktop.source.KomiicSource
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.source.SourceProxyConfig
import app.gamanga.desktop.source.SourceProxyMode
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.defaultKomiicDailyLimit
import app.gamanga.desktop.source.formatKomiicQuotaBanner
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
internal fun SourceAndNetworkSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    var resetVersion by remember { mutableStateOf(0) }

    SettingsPageHeader(
        title = "源站与网络",
        help = "统一管理书架刷新时机、安全限速与 Komiic 配额、内置与自建源站线路，以及全局与分源代理。",
        action = {
            SettingsTextButton(
                onClick = {
                    app.gamanga.desktop.data.backup.SettingsSectionDefaults.resetSourceNetwork(repository)
                    resetVersion++
                    say("已恢复「源站与网络」默认刷新与限速设置（不影响已保存代理与自建书库）", false)
                },
            ) {
                MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
            }
        },
    )

    Spacer(Modifier.height(16.dp))
    ChapterRefreshCard(repository = repository, resetVersion = resetVersion, say = say)

    Spacer(Modifier.height(12.dp))
    RateLimitCard(repository = repository, resetVersion = resetVersion, say = say)

    Spacer(Modifier.height(12.dp))
    KomiicQuotaCard(repository = repository, say = say)

    Spacer(Modifier.height(12.dp))
    SourceEndpointsCard(onNotice = say)

    Spacer(Modifier.height(12.dp))
    ProxySettingsCard(repository = repository, say = say)
}

@Composable
private fun ChapterRefreshCard(
    repository: LibraryRepository,
    resetVersion: Int,
    say: (String, Boolean) -> Unit,
) {
    var mode by remember(resetVersion) { mutableStateOf(ChapterRefresh.mode(repository)) }
    var refreshing by remember { mutableStateOf(false) }
    var lastRun by remember { mutableStateOf(ChapterRefresh.lastRun(repository)) }
    var result by remember { mutableStateOf<String?>(null) }
    var allowCopymangaDownload by remember(resetVersion) { mutableStateOf(repository.isCopymangaDownloadAllowed()) }
    val scope = rememberCoroutineScope()
    val pending by ChapterRefresh.pending.collectAsState()
    val modeLabel = ChapterRefresh.MODE_LABELS.firstOrNull { it.first == mode }?.second ?: "手动"

    SettingsCollapsibleCard(
        title = "书架刷新与拷贝保护",
        cardKey = "source.refresh",
        summary = "$modeLabel · ${if (allowCopymangaDownload) "已允许拷贝下载" else "拷贝下载已关闭"}",
        help = "检查书架里每本漫画的章节数，有新章节就在封面右上角标一个绿点；默认自动跳过拷贝漫画防风控。",
        defaultExpanded = mode != ChapterRefresh.MODE_MANUAL || allowCopymangaDownload || pending.isNotEmpty(),
    ) {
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
                    title = label,
                    help = when (value) {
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
                            tint = Tokens.Color.AccentText,
                            modifier = Modifier.size(16.dp),
                        )
                    } else {
                        Box(Modifier.size(16.dp))
                    }
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "立即刷新整个书架",
            desc = result ?: if (lastRun > 0) "上次刷新：${formatTimestamp(lastRun)}" else "还没刷新过",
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
                if (refreshing) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
            }
        }
        if (pending.isNotEmpty()) {
            SettingsDivider()
            SettingsRow("待看的新章节", help = "进入对应漫画的详情页后绿点会消失。") {
                MixText("${pending.values.sum()} 话", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "允许拷贝漫画离线下载",
            help = "默认关闭；拷贝源对批量抓图风控极严。开启后将模拟正常阅读逐章、按页序单张慢速下载，触发限制会自动停下。",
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

@Composable
private fun RateLimitCard(
    repository: LibraryRepository,
    resetVersion: Int,
    say: (String, Boolean) -> Unit,
) {
    var rateLimitOn by remember(resetVersion) { mutableStateOf(repository.isRateLimitEnabled()) }

    SettingsCollapsibleCard(
        title = "安全请求限制",
        cardKey = "source.rate_limit",
        summary = if (rateLimitOn) "已开启（分源限速与随机 Jitter）" else "已关闭",
        help = "默认开启。对拷贝漫画、MangaBZ、Komiic 等启用分源令牌桶限速与随机 Jitter，防止并发突刺触发风控封禁。",
        statusColor = if (rateLimitOn) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = false,
        headerTrailing = {
            SettingsSwitch(
                checked = rateLimitOn,
                onCheckedChange = { checked ->
                    rateLimitOn = checked
                    repository.setRateLimitEnabled(checked)
                    RateLimiterRegistry.enabled = checked
                    say(
                        if (checked) "已开启安全请求限制"
                        else "已关闭安全请求限制",
                        false,
                    )
                },
            )
        },
    ) {
        SettingsRow(
            title = "分源护栏策略",
            help = "开启后按单源速率上限与随机抖动间隔发包，兼顾正常翻页速度与账号/IP 安全；仅在自建内网或排障时建议临时关闭。",
        ) {
            MixText(
                if (rateLimitOn) "运行中" else "已暂停",
                color = if (rateLimitOn) Tokens.Color.Success else Tokens.Color.TextTertiary,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun KomiicQuotaCard(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val quota by KomiicQuotaTracker.state.collectAsState()
    var limitDraft by remember(quota.customLimit) {
        mutableStateOf(quota.customLimit?.takeIf { it > 0 }?.toString().orEmpty())
    }
    LaunchedEffect(Unit) {
        val loggedIn = !repository.getPref(
            LibraryRepository.cookiePrefKey(SourceConfig.domain(SourceType.KOMIIC))
        ).isNullOrBlank()
        KomiicQuotaTracker.refreshDayAndLogin(loggedIn)
        withContext(Dispatchers.IO) {
            val adapter = Sources.of(SourceType.KOMIIC)
            val komiic = (adapter as? KomiicSource)
                ?: (adapter as? app.gamanga.desktop.source.CachedPages)?.let { null }
            if (komiic != null) {
                komiic.fetchDailyQuota()
            } else {
                KomiicSource(
                    siteBases = SourceConfig.bases(SourceType.KOMIIC),
                    cookies = { repository.getPref(LibraryRepository.cookiePrefKey(SourceConfig.domain(SourceType.KOMIIC))) },
                ).fetchDailyQuota()
            }
        }
    }

    val quotaBanner = formatKomiicQuotaBanner(quota)
    val statusColor = when (quota.level) {
        KomiicQuotaLevel.NORMAL -> Tokens.Color.Indicator
        KomiicQuotaLevel.WARNING -> Tokens.Color.Warning
        KomiicQuotaLevel.EXHAUSTED -> Tokens.Color.Danger
    }
    val statusLabel = when (quota.level) {
        KomiicQuotaLevel.NORMAL -> "充裕"
        KomiicQuotaLevel.WARNING -> "接近上限"
        KomiicQuotaLevel.EXHAUSTED -> "已触顶"
    }

    SettingsCollapsibleCard(
        title = "Komiic 配额",
        cardKey = "source.komiic_quota",
        summary = "今日 ${quota.usedPages}/${quota.effectiveLimit} 页 · $statusLabel",
        help = "追踪 Komiic 每日看图票据额度；首次进入 Komiic 漫画详情页时自动静默同步站方数据，随后本地累加并定期校准。",
        statusColor = statusColor,
        defaultExpanded = quota.level != KomiicQuotaLevel.NORMAL,
    ) {
        SettingsStackRow(
            title = "Komiic 今日票据消耗",
            desc = "已取 ${quota.usedPages} / ${quota.effectiveLimit} 页（${quota.usedChapters} 章）· " +
                (if (quota.loggedIn) "已登录账号" else "匿名模式") +
                if (quota.serverSynced) " · 已同步站方" else " · 本地估算",
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(7.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Tokens.Color.BgSunken),
                ) {
                    val barFraction = quota.ratio.coerceIn(0f, 1f)
                    if (barFraction > 0f) {
                        Box(
                            Modifier
                                .fillMaxWidth(barFraction)
                                .height(7.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(statusColor),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(7.dp).background(statusColor, CircleShape))
                    MixText(statusLabel, color = statusColor, fontSize = 12.sp)
                }
            }
            if (quotaBanner != null) {
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(Tokens.Color.BgSunken)
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    MixText(quotaBanner, color = statusColor, fontSize = 11.5.sp)
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "Komiic 每日预警上限（页）",
            help = "留空按默认（匿名 $KOMIIC_DEFAULT_ANON_LIMIT / 登录 $KOMIIC_DEFAULT_LOGIN_LIMIT 页），达 80% 触发预警。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsField(
                    value = limitDraft,
                    onValueChange = { limitDraft = it.filter { c -> c.isDigit() }.take(5) },
                    placeholder = defaultKomiicDailyLimit(quota.loggedIn).toString(),
                    modifier = Modifier.width(86.dp),
                )
                SettingsButton(
                    onClick = {
                        val parsed = limitDraft.trim().toIntOrNull()?.takeIf { it > 0 }
                        KomiicQuotaTracker.setCustomDailyLimit(parsed)
                        say(
                            if (parsed != null) "已设 Komiic 日预警上限为 $parsed 页"
                            else "已恢复默认日预警上限",
                            false,
                        )
                    },
                ) { MixText("应用", fontSize = 12.5.sp) }
                SettingsTextButton(
                    onClick = {
                        KomiicQuotaTracker.resetToday()
                        say("已清零 Komiic 今日配额计数", false)
                    },
                ) { MixText("清零今日", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
            }
        }
    }
}

@Composable
private fun SourceEndpointsCard(onNotice: (String, Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val healthReports by SourceHealth.reports.collectAsState()
    var editing by remember { mutableStateOf(SourceConfig.rawSnapshot()) }
    var saved by remember { mutableStateOf(SourceConfig.rawSnapshot()) }
    var expanded by remember { mutableStateOf<Set<SourceType>>(emptySet()) }
    var saving by remember { mutableStateOf(false) }
    var checkingAll by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf<SourceType?>(null) }
    var testResult by remember { mutableStateOf<Pair<SourceType, String>?>(null) }
    var saveResult by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    fun endpointOf(type: SourceType): SourceEndpoint = editing[type] ?: SourceEndpoint()
    fun update(type: SourceType, f: (SourceEndpoint) -> SourceEndpoint) {
        editing = editing + (type to f(endpointOf(type)))
        saveResult = null
    }

    val builtInTypes = listOf(
        SourceType.KOMIIC,
        SourceType.GODA,
        SourceType.MANGABZ,
        SourceType.COPYMANGA,
    )
    val builtInDirty = builtInTypes.any { t -> (editing[t] ?: SourceEndpoint()) != (saved[t] ?: SourceEndpoint()) }
    val selfHostedDirty = SourceConfig.SELF_HOSTED_TYPES.any { t -> (editing[t] ?: SourceEndpoint()) != (saved[t] ?: SourceEndpoint()) }
    val selfHostedActive = SourceConfig.SELF_HOSTED_TYPES.count { SourceConfig.baseUrl(it).isNotBlank() }

    fun saveAllEndpoints() {
        saving = true
        scope.launch {
            try {
                saveResult = try {
                    val normalized = withContext(Dispatchers.IO) { SourceConfig.save(editing) }
                    saved = normalized
                    editing = normalized
                    SourceHealth.clear()
                    "已保存并生效（可点击「健康自检」测试连通性）" to false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "保存失败 · ${e.message ?: "未知错误"}" to true
                }
            } finally {
                saving = false
            }
        }
    }

    SettingsCollapsibleCard(
        title = "线上源线路",
        cardKey = "source.endpoints",
        summary = "${builtInTypes.size} 个线上源",
        help = "修改线上内置源域名与备用线路，保存后立即生效。各源名称旁实时展示健康探针状态灯。",
        defaultExpanded = true,
        headerTrailing = {
            SettingsTextButton(
                enabled = !checkingAll,
                onClick = {
                    checkingAll = true
                    scope.launch {
                        try {
                            SourceHealth.checkAll(skip = setOf(SourceType.COPYMANGA))
                            onNotice("已完成线上源健康自检（拷贝漫画请点单源测试）", false)
                        } finally {
                            checkingAll = false
                        }
                    }
                },
            ) {
                MixText(if (checkingAll) "检测中…" else "健康自检", color = Tokens.Color.AccentText, fontSize = 12.sp)
            }
        },
    ) {
        builtInTypes.forEachIndexed { index, type ->
            val def = SourceConfig.DEFAULTS[type] ?: SourceEndpoint()
            val e = endpointOf(type)
            val more = type in expanded
            val report = healthReports[type]
            val dotColor = when (report?.status) {
                SourceStatus.OK -> Tokens.Color.Success
                SourceStatus.SUSPECT -> Tokens.Color.Warning
                SourceStatus.FAIL -> Tokens.Color.Danger
                null -> Tokens.Color.TextTertiary.copy(alpha = 0.45f)
            }
            val healthSummary = when {
                report == null -> "未检测"
                report.status == SourceStatus.OK -> "${report.latencyMs}ms · 正常"
                report.status == SourceStatus.SUSPECT -> "${report.latencyMs}ms · 异常（${report.detail}）"
                else -> "不可达 · ${report.detail}"
            }
            if (index > 0) SettingsDivider()
            SettingsStackRow(
                title = sourceNameOf(type),
                desc = "${SourceConfig.baseUrl(type)}  ·  $healthSummary",
                help = "留空则使用默认内置域名；点击「更多」可配置备用地址、接口域名与自定义 UA。",
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                    SettingsField(
                        value = e.baseUrl,
                        onValueChange = { v -> update(type) { it.copy(baseUrl = v) } },
                        placeholder = def.baseUrl,
                        modifier = Modifier.weight(1f),
                    )
                }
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
                                    testResult = type to probeBuiltInSourceDraft(type, endpointOf(type))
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
                    if (testing == type) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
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

        SettingsDivider()
        SettingsRow(
            title = "保存线上源配置",
            help = "保存后立即重建源并重新自检（拷贝漫画仅手动检测）。配置文件：${SourceConfig.defaultFile().absolutePath}",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (builtInDirty && !saving) MixText("有未保存更改", color = Tokens.Color.Warning, fontSize = 11.5.sp)
                SettingsButton(
                    primary = true,
                    enabled = !saving && builtInDirty,
                    onClick = ::saveAllEndpoints,
                ) { MixText("保存", fontSize = 12.5.sp) }
                if (saving) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "自建书库",
        cardKey = "source.self_hosted",
        summary = if (selfHostedActive > 0) "$selfHostedActive 个已启用" else "未配置",
        help = "接入 Komga / Kavita / OPDS 局域网或自建漫画书库；保存后即挂载到浏览与全局搜索。",
        statusColor = if (selfHostedActive > 0) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = selfHostedActive > 0,
    ) {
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
                title = sourceNameOf(type),
                desc = if (activeBase.isNotBlank()) "已启用：$activeBase" else "未配置",
                help = "填写局域网或自建服务地址并保存后，即挂载到浏览与全局搜索。",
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
                                    testResult = type to probeSelfHostedSourceDraft(type, endpointOf(type), probePath)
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
                    if (testing == type) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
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

        SettingsDivider()
        SettingsRow(
            title = "保存自建书库配置",
            help = "保存后立即挂载或更新自建书库。配置文件：${SourceConfig.defaultFile().absolutePath}",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selfHostedDirty && !saving) MixText("有未保存更改", color = Tokens.Color.Warning, fontSize = 11.5.sp)
                SettingsButton(
                    primary = true,
                    enabled = !saving && selfHostedDirty,
                    onClick = ::saveAllEndpoints,
                ) { MixText("保存", fontSize = 12.5.sp) }
                if (saving) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
            }
        }
    }
    LaunchedEffect(saveResult) { saveResult?.let { (msg, err) -> onNotice(msg, err) } }
}

@Composable
private fun ProxySettingsCard(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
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
    val proxyDirty = isProxyDirty(currentSnapshot, savedSnapshot)
    val hasCustomSourceProxy = initialOverrides.values.any { it.mode != SourceProxyMode.FOLLOW_GLOBAL }

    SettingsCollapsibleCard(
        title = "网络代理",
        cardKey = "source.proxy",
        summary = if (proxyDirty) "$effectiveText · 有未保存更改" else effectiveText,
        help = "默认关闭。配置全局与分源独立代理，可按源选择跟随全局、直连或自定义代理。修改后点击底部保存生效。",
        statusColor = if (effectiveProxy.enabled) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = proxyOn || hasCustomSourceProxy,
        headerTrailing = {
            SettingsSwitch(checked = proxyOn, onCheckedChange = { proxyOn = it })
        },
    ) {
        SettingsRow(
            title = "代理地址",
            help = "本机代理软件（如 Clash / v2rayN）一般填 127.0.0.1 及对应端口。",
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
            help = "协议不匹配时会出现「能连代理但全网不通」。",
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
            help = "通过探针验证全局代理是否可用；协议选错会直接提示。",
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

        Sources.all().forEach { adapter ->
            SettingsDivider()
            val key = adapter.type.name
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
                                                ?: "${sourceNameOf(adapter.type)} 独立代理连通正常",
                                            result != null,
                                        )
                                    } finally {
                                        if (customTestingSource == adapter.type) customTestingSource = null
                                    }
                                }
                            },
                        ) { MixText("测试", fontSize = 12.sp) }
                        if (customTestingSource == adapter.type) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                        }
                    }
                }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "保存代理配置",
            help = "保存后新请求立即生效；内置浏览器与取图探针需重启应用。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (proxyDirty) MixText("有未保存更改", color = Tokens.Color.Warning, fontSize = 11.5.sp)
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
                ) { MixText("保存", fontSize = 12.5.sp) }
            }
        }
    }
}

internal suspend fun probeBuiltInSourceDraft(
    type: SourceType,
    draft: SourceEndpoint,
): String {
    val base = if (draft.baseUrl.isNotBlank()) {
        val validated = SourceConfig.validateEndpointUrl(type, draft.baseUrl)
        if (validated.isFailure) {
            return "地址格式无效：${validated.exceptionOrNull()?.message ?: "请检查 URL"}"
        }
        validated.getOrThrow()
    } else {
        SourceConfig.baseUrl(type)
    }
    val ua = SourceConfig.previewUserAgent(type, draft.userAgent)
    val headers = if (ua != null) mapOf("User-Agent" to ua) else emptyMap()
    return try {
        val code = withContext(Dispatchers.IO) {
            Http.statusOf(
                url = base,
                headers = headers,
                sourceType = type,
                authPolicy = AuthHeaderPolicy.None,
            )
        }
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
}

internal suspend fun probeSelfHostedSourceDraft(
    type: SourceType,
    draft: SourceEndpoint,
    probePath: String,
): String {
    val validated = SourceConfig.validateEndpointUrl(type, draft.baseUrl)
    if (validated.isFailure) {
        return "地址格式无效：${validated.exceptionOrNull()?.message ?: "请检查 URL"}"
    }
    val base = validated.getOrThrow()
    val draftUa = SourceConfig.previewUserAgent(type, draft.userAgent)
    val headers = buildMap {
        putAll(SourceConfig.previewAuthHeaders(type, draft))
        draftUa?.let { put("User-Agent", it) }
    }
    val authPolicy = AuthHeaderPolicy.ExplicitOnly(setOf(base))
    val targetUrl = if (probePath.isNotEmpty()) "$base$probePath" else base
    return try {
        var code = withContext(Dispatchers.IO) {
            Http.statusOf(targetUrl, headers, type, authPolicy = authPolicy)
        }
        // CONSTRAINT: 旧版 Kavita 不支持直接用 x-api-key 访问业务接口，草稿测连 401 时仅用当前草稿凭据换取一次短期 JWT 再复测。
        if (code == 401 && type == SourceType.KAVITA && draft.apiKey.isNotBlank()) {
            val token = withTimeoutOrNull(15_000L) {
                suspendRunCatching {
                    withContext(Dispatchers.IO) {
                        val encKey = URLEncoder.encode(draft.apiKey.trim(), Charsets.UTF_8)
                        val authUrl = "$base/api/Plugin/authenticate?apiKey=$encKey&pluginName=Gamanga"
                        val authHeaders = buildMap {
                            put("Accept", "application/json")
                            draftUa?.let { put("User-Agent", it) }
                        }
                        val resp = Http.executeRaw(
                            method = "POST",
                            url = authUrl,
                            headers = authHeaders,
                            body = "",
                            sourceType = type,
                            timeoutMillis = 15_000L,
                            authPolicy = authPolicy,
                            followRedirects = false,
                        )
                        if (resp.status in 200..299) {
                            runCatching {
                                Json { ignoreUnknownKeys = true }
                                    .parseToJsonElement(resp.body.toString(Charsets.UTF_8))
                                    .jsonObject["token"]?.jsonPrimitive?.contentOrNull?.trim()
                            }.getOrNull()
                        } else {
                            null
                        }
                    }
                }.getOrNull()
            }
            if (!token.isNullOrBlank()) {
                code = withContext(Dispatchers.IO) {
                    Http.statusOf(
                        url = targetUrl,
                        headers = headers + ("Authorization" to "Bearer $token"),
                        sourceType = type,
                        authPolicy = authPolicy,
                    )
                }
            }
        }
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
}

private fun formatTimestamp(ms: Long): String = runCatching {
    java.time.Instant.ofEpochMilli(ms)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}.getOrDefault("-")
