package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.plugin.PluginManagerEngine
import app.gamanga.desktop.plugin.PluginRepositoryEntry
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PluginRepositoryDialog(
    installedVersions: Map<String, String>,
    savedRepositories: List<String> = emptyList(),
    onRemoveRepository: ((String) -> Unit)? = null,
    onFetchIndex: suspend (String) -> List<PluginRepositoryEntry>,
    onInstallEntry: suspend (PluginRepositoryEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var indexUrl by remember { mutableStateOf(savedRepositories.firstOrNull().orEmpty()) }
    LaunchedEffect(savedRepositories) {
        if (indexUrl.isBlank() && savedRepositories.isNotEmpty()) {
            indexUrl = savedRepositories.first()
        }
    }
    var loading by remember { mutableStateOf(false) }
    var installingKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var successMsg by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<PluginRepositoryEntry>>(emptyList()) }
    var hasFetched by remember { mutableStateOf(false) }

    val dialogBusy = loading || installingKeys.isNotEmpty()

    fun triggerFetch(targetUrl: String) {
        val trimmed = targetUrl.trim()
        if (dialogBusy || trimmed.isEmpty()) return
        if (trimmed != indexUrl) {
            entries = emptyList()
            hasFetched = false
        }
        indexUrl = trimmed
        loading = true
        errorMsg = null
        successMsg = null
        scope.launch {
            try {
                entries = onFetchIndex(trimmed)
                hasFetched = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMsg = t.message ?: "拉取仓库索引失败"
            } finally {
                loading = false
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!dialogBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .width(600.dp)
                .testTag("plugin-repo-dialog")
                .clip(RoundedCornerShape(Tokens.Radius.Dialog))
                .background(Tokens.Color.PanelCanvas)
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MixText(
                        text = "从插件仓库安装",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 16.sp,
                        style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    )
                    MixText(
                        text = "输入插件仓库索引地址（仅支持公网 http/https，HTTPS 索引禁止降级到明文脚本）。",
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                    )
                }
                SettingsTextButton(
                    enabled = !dialogBusy,
                    onClick = { if (!dialogBusy) onDismiss() },
                ) {
                    MixText(
                        text = if (installingKeys.isNotEmpty()) "安装中（${installingKeys.size}）" else "关闭",
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.5.sp,
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    SettingsField(
                        value = indexUrl,
                        onValueChange = {
                            if (!dialogBusy) {
                                indexUrl = it
                                errorMsg = null
                                successMsg = null
                            }
                        },
                        placeholder = "https://example.org/plugins/index.json",
                    )
                }
                SettingsButton(
                    enabled = !dialogBusy && indexUrl.isNotBlank(),
                    onClick = { triggerFetch(indexUrl) },
                    modifier = Modifier.testTag("plugin-repo-fetch"),
                ) {
                    MixText(if (loading) "拉取中..." else "拉取列表", fontSize = 12.5.sp)
                }
            }

            if (savedRepositories.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MixText(
                        text = "已保存仓库（拉取成功后自动记住，点击可快速切换）",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                    )
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        savedRepositories.forEachIndexed { idx, repoUrl ->
                            val selected = indexUrl.trim() == repoUrl
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("plugin-saved-repo-$idx")
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) Tokens.Color.AccentSoft else Tokens.Color.PanelCard)
                                    .primaryPress(enabled = !dialogBusy) { triggerFetch(repoUrl) }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                MixText(
                                    text = repoUrl,
                                    color = if (selected) Tokens.Color.AccentText else Tokens.Color.TextSecondary,
                                    fontSize = 11.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (onRemoveRepository != null) {
                                    SettingsTextButton(
                                        enabled = !dialogBusy,
                                        onClick = {
                                            if (indexUrl.trim() == repoUrl) {
                                                indexUrl = savedRepositories.firstOrNull { it != repoUrl }.orEmpty()
                                            }
                                            onRemoveRepository(repoUrl)
                                        },
                                        modifier = Modifier.testTag("plugin-saved-repo-remove-$idx"),
                                    ) {
                                        MixText("移除", color = Tokens.Color.TextTertiary, fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // CONSTRAINT: Keep a reserved status slot so error/success notices never shift dialog height.
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 20.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                when {
                    !errorMsg.isNullOrBlank() -> MixText(
                        text = errorMsg!!,
                        color = Tokens.Color.Danger,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("plugin-repo-error"),
                    )
                    !successMsg.isNullOrBlank() -> MixText(
                        text = successMsg!!,
                        color = Tokens.Color.Success,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("plugin-repo-success"),
                    )
                    installingKeys.isNotEmpty() -> MixText(
                        text = "正在并行安装 ${installingKeys.size} 个插件…",
                        color = Tokens.Color.TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (loading && entries.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(horizontal = 16.dp, vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        SmoothLoadingArc(
                            size = 20.dp,
                            strokeWidth = 2.dp,
                            color = Tokens.Color.Indicator,
                        )
                    }
                } else if (entries.isEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(horizontal = 16.dp, vertical = 20.dp),
                    ) {
                        MixText(
                            text = if (hasFetched) "该索引未包含可安装的合法插件条目。" else "输入仓库索引地址并点击「拉取列表」查看可用插件。",
                            color = Tokens.Color.TextTertiary,
                            fontSize = 12.sp,
                        )
                    }
                } else {
                    entries.forEach { entry ->
                        key(entry.key) {
                        val installedVer = installedVersions[entry.key]
                        val isBusy = entry.key in installingKeys
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .testTag("plugin-repo-item-${entry.key}")
                                .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                                .background(Tokens.Color.PanelCard)
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    MixText(
                                        text = entry.name,
                                        color = Tokens.Color.TextPrimary,
                                        fontSize = 13.sp,
                                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    PluginPillBadge(
                                        label = "v${entry.version}",
                                        bg = Tokens.Color.BgSunken,
                                        fg = Tokens.Color.TextSecondary,
                                    )
                                }
                                if (entry.description.isNotBlank()) {
                                    MixText(
                                        text = entry.description,
                                        color = Tokens.Color.TextSecondary,
                                        fontSize = 11.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                val repoMeta = buildString {
                                    append("标识：${entry.key}")
                                    if (!entry.updatedAt.isNullOrBlank()) {
                                        append(" · 更新：${entry.updatedAt}")
                                    }
                                }
                                MixText(
                                    text = repoMeta,
                                    color = Tokens.Color.TextTertiary,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            SettingsButton(
                                enabled = !loading && !isBusy,
                                onClick = {
                                    if (entry.key in installingKeys) return@SettingsButton
                                    installingKeys = installingKeys + entry.key
                                    errorMsg = null
                                    successMsg = null
                                    scope.launch {
                                        try {
                                            onInstallEntry(entry)
                                            successMsg = "已安装插件「${entry.name}」（v${entry.version}）"
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            errorMsg = "安装「${entry.name}」失败：${t.message ?: "未知错误"}"
                                        } finally {
                                            installingKeys = installingKeys - entry.key
                                        }
                                    }
                                },
                                modifier = Modifier
                                    .widthIn(min = 84.dp)
                                    .testTag("plugin-repo-install-${entry.key}"),
                            ) {
                                MixText(
                                    text = when {
                                        isBusy -> "安装中..."
                                        installedVer == null -> "安装"
                                        PluginManagerEngine.comparePluginVersions(entry.version, installedVer) > 0 -> "更新"
                                        else -> "重装"
                                    },
                                    fontSize = 12.sp,
                                )
                            }
                        }
                        }
                    }
                }
            }
        }
    }
}

