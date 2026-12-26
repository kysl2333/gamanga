package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.ChapterRefresh
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.launch

@Composable
internal fun PluginSourcesSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
    onOpenPluginWebviewLogin: ((
        url: String,
        domain: String,
        allowedCookieHosts: Set<String>,
        checkStatus: (suspend (url: String, title: String) -> Boolean)?,
        onComplete: suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit,
    ) -> Unit)? = null,
) {
    var resetVersion by remember { mutableStateOf(0) }

    SettingsPageHeader(
        title = "插件源",
        action = {
            SettingsTextButton(
                onClick = {
                    app.gamanga.desktop.data.backup.SettingsSectionDefaults.resetSourceNetwork(repository)
                    resetVersion++
                    say("已恢复「插件源」默认刷新与限速设置", false)
                },
            ) {
                MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
            }
        },
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))
    SourcePluginsCard(
        repository = repository,
        resetVersion = resetVersion,
        say = say,
        onOpenWebviewLogin = onOpenPluginWebviewLogin,
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    ChapterRefreshCard(repository = repository, resetVersion = resetVersion, say = say)

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    RateLimitCard(repository = repository, resetVersion = resetVersion, say = say)
}

@Composable
internal fun NetworkSettingsSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    SettingsPageHeader(
        title = "网络",
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))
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
    val scope = rememberCoroutineScope()
    val pending by ChapterRefresh.pending.collectAsState()
    val modeLabel = ChapterRefresh.MODE_LABELS.firstOrNull { it.first == mode }?.second ?: "手动"

    SettingsCollapsibleCard(
        title = "书架刷新",
        cardKey = "source.refresh",
        summary = if (pending.isNotEmpty()) "$modeLabel · 待看 ${pending.values.sum()} 话" else modeLabel,
        help = "检查书架漫画是否有新章节，有更新会在封面右上角标绿点；防风控源会自动跳过。",
        defaultExpanded = mode != ChapterRefresh.MODE_MANUAL || pending.isNotEmpty(),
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
            SettingsRow("待看的新章节") {
                MixText("${pending.values.sum()} 话", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
            }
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
        help = "对在线源做限速与随机间隔发包，降低被封禁风险；仅内网或排障时建议临时关闭。",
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
        ) {
            MixText(
                if (rateLimitOn) "运行中" else "已暂停",
                color = if (rateLimitOn) Tokens.Color.Success else Tokens.Color.TextTertiary,
                fontSize = 12.sp,
            )
        }
    }
}

private fun formatTimestamp(ms: Long): String = runCatching {
    java.time.Instant.ofEpochMilli(ms)
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}.getOrDefault("-")
