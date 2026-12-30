package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.core.UpdateChecker
import app.gamanga.desktop.plugin.PluginManagerEngine
import app.gamanga.desktop.plugin.PluginRepositoryEntry
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.net.URI

/**
 * 从剪贴板提取合法的插件仓库索引 `.json` 地址（纯协议中立校验，拒绝控制字符、凭据与本机回环地址）。
 */
internal fun extractClipboardRepoIndexUrl(rawClipboard: String?): String? {
    val trimmed = rawClipboard?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.length > 2048 || trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
        return null
    }
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (uri.rawUserInfo != null) return null
    if (!app.gamanga.desktop.plugin.PluginSandboxPolicy.isSafeExternalUrlSyntax(trimmed)) return null
    val path = uri.rawPath?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
    if (!path.endsWith(".json")) return null
    return trimmed
}

private suspend fun readSystemClipboardText(): String? = withContext(Dispatchers.IO) {
    runCatching {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        if (!clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) return@runCatching null
        clipboard.getData(DataFlavor.stringFlavor) as? String
    }.getOrNull()
}

private fun openExternalDiscussionsUrl(url: String) {
    if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
        throw IllegalStateException("当前环境不支持打开系统浏览器")
    }
    Desktop.getDesktop().browse(URI(url))
}

private enum class RepoFilterTab(val id: String, val label: String) {
    ALL("all", "全部"),
    DEDICATED("dedicated", "专用插件"),
    MANGA("manga", "漫画"),
    GALLERY("gallery", "图库"),
    NSFW("nsfw", "NSFW"),
}

private val RepoTabChipShape = RoundedCornerShape(8.dp)
private val FormTagBoxShape = RoundedCornerShape(6.dp)

@Composable
private fun PluginFormTagBox(
    label: String,
    borderColor: Color = Tokens.Color.BorderHairline,
    textColor: Color = Tokens.Color.TextSecondary,
    bgColor: Color = Color.Transparent,
) {
    Box(
        Modifier
            .clip(FormTagBoxShape)
            .background(bgColor)
            .border(1.dp, borderColor, FormTagBoxShape)
            .padding(horizontal = 6.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            text = label,
            color = textColor,
            fontSize = 10.5.sp,
            style = Tokens.Type.Micro.copy(weight = FontWeight.Medium).toTextStyle(),
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginRepositoryDialog(
    installedVersions: Map<String, String>,
    savedRepositories: List<String> = emptyList(),
    onRemoveRepository: ((String) -> Unit)? = null,
    onFetchIndex: suspend (String) -> List<PluginRepositoryEntry>,
    onInstallEntry: suspend (PluginRepositoryEntry) -> Unit,
    readClipboardText: suspend () -> String? = ::readSystemClipboardText,
    onOpenCommunityDiscussions: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var indexUrl by remember { mutableStateOf(savedRepositories.firstOrNull().orEmpty()) }
    var clipboardCandidate by remember { mutableStateOf<String?>(null) }
    val latestIndexUrl = androidx.compose.runtime.rememberUpdatedState(indexUrl)
    LaunchedEffect(savedRepositories) {
        if (indexUrl.isBlank() && savedRepositories.isNotEmpty()) {
            indexUrl = savedRepositories.first()
        }
    }
    LaunchedEffect(Unit) {
        val candidate = extractClipboardRepoIndexUrl(readClipboardText())
        if (candidate != null && candidate != latestIndexUrl.value.trim()) {
            clipboardCandidate = candidate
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

            val clipUrl = clipboardCandidate
            if (clipUrl != null && clipUrl != indexUrl.trim()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .testTag("plugin-repo-clipboard-banner")
                        .clip(RoundedCornerShape(10.dp))
                        .background(Tokens.Color.AccentSoft)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MixText(
                        text = "检测到剪贴板索引：$clipUrl",
                        color = Tokens.Color.AccentText,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    SettingsTextButton(
                        enabled = !dialogBusy,
                        onClick = {
                            clipboardCandidate = null
                            triggerFetch(clipUrl)
                        },
                        modifier = Modifier.testTag("plugin-repo-clipboard-apply"),
                    ) {
                        MixText("填入并拉取", color = Tokens.Color.AccentText, fontSize = 11.5.sp)
                    }
                    SettingsTextButton(
                        enabled = !dialogBusy,
                        onClick = { clipboardCandidate = null },
                        modifier = Modifier.testTag("plugin-repo-clipboard-dismiss"),
                    ) {
                        MixText("忽略", color = Tokens.Color.TextTertiary, fontSize = 11.sp)
                    }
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

            var selectedTab by remember(entries) { mutableStateOf(RepoFilterTab.ALL) }
            val visibleTabs = remember(entries) {
                var dedicatedCount = 0
                var mangaCount = 0
                var galleryCount = 0
                var nsfwCount = 0
                for (entry in entries) {
                    if (entry.isDedicated) dedicatedCount++
                    when (entry.category) {
                        "漫画" -> mangaCount++
                        "图库" -> galleryCount++
                    }
                    if (entry.nsfw) nsfwCount++
                }
                buildList {
                    add(RepoFilterTab.ALL to entries.size)
                    add(RepoFilterTab.DEDICATED to dedicatedCount)
                    if (mangaCount > 0) add(RepoFilterTab.MANGA to mangaCount)
                    if (galleryCount > 0) add(RepoFilterTab.GALLERY to galleryCount)
                    if (nsfwCount > 0) add(RepoFilterTab.NSFW to nsfwCount)
                }
            }
            val filteredEntries = remember(entries, selectedTab) {
                when (selectedTab) {
                    RepoFilterTab.ALL -> entries
                    RepoFilterTab.DEDICATED -> entries.filter { it.isDedicated }
                    RepoFilterTab.MANGA -> entries.filter { it.category == "漫画" }
                    RepoFilterTab.GALLERY -> entries.filter { it.category == "图库" }
                    RepoFilterTab.NSFW -> entries.filter { it.nsfw }
                }
            }

            if (entries.isNotEmpty()) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    visibleTabs.forEach { (tab, count) ->
                        val active = selectedTab == tab
                        val chipBg = if (active) Tokens.Color.Accent else Tokens.Color.PanelCard
                        val chipFg = if (active) Tokens.Color.OnAccent else Tokens.Color.TextSecondary
                        val chipBorder = if (active && Tokens.Color.IsDark) Color(0x2EFFFFFF) else Tokens.Color.BorderHairline
                        Box(
                            Modifier
                                .testTag("plugin-repo-tab-${tab.id}")
                                .clip(RepoTabChipShape)
                                .background(chipBg)
                                .border(1.dp, chipBorder, RepoTabChipShape)
                                .primaryPress { selectedTab = tab }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            MixText(
                                text = "${tab.label} ($count)",
                                color = chipFg,
                                fontSize = 11.5.sp,
                                style = Tokens.Type.Micro.copy(
                                    weight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                ).toTextStyle(),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (loading && entries.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp)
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
                        .heightIn(min = 120.dp)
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
            } else if (filteredEntries.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp)
                        .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                        .background(Tokens.Color.PanelCard)
                        .padding(horizontal = 16.dp, vertical = 20.dp),
                ) {
                    MixText(
                        text = "当前标签「${selectedTab.label}」下暂无插件条目。",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 12.sp,
                    )
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filteredEntries, key = { it.key }) { entry ->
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
                                val formBadges = remember(entry) {
                                    val seen = LinkedHashSet<String>()
                                    buildList {
                                        if (entry.isDedicated && seen.add("专用")) add("专用" to "dedicated")
                                        if (entry.category.isNotBlank() && seen.add(entry.category)) add(entry.category to "normal")
                                        entry.languages.forEach { lang ->
                                            if (seen.add(lang)) add(lang to "lang")
                                        }
                                        if (entry.requiresBrowser && seen.add("需浏览器")) add("需浏览器" to "warn")
                                        if (entry.requiresLogin && seen.add("需登录")) add("需登录" to "warn")
                                        if (entry.nsfw && seen.add("NSFW")) add("NSFW" to "danger")
                                        entry.tags.forEach { rawTag ->
                                            if (seen.add(rawTag)) add(rawTag to "normal")
                                        }
                                    }
                                }
                                if (formBadges.isNotEmpty()) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier.padding(top = 2.dp),
                                    ) {
                                        formBadges.forEach { (label, style) ->
                                            when (style) {
                                                "dedicated" -> PluginFormTagBox(
                                                    label = label,
                                                    borderColor = Tokens.Color.AccentText.copy(alpha = 0.45f),
                                                    textColor = Tokens.Color.AccentText,
                                                    bgColor = Tokens.Color.AccentSoft,
                                                )
                                                "danger" -> PluginFormTagBox(
                                                    label = label,
                                                    borderColor = Tokens.Color.Danger.copy(alpha = 0.55f),
                                                    textColor = Tokens.Color.Danger,
                                                    bgColor = Tokens.Color.DangerSoft,
                                                )
                                                "warn" -> PluginFormTagBox(
                                                    label = label,
                                                    borderColor = Tokens.Color.Warning.copy(alpha = 0.50f),
                                                    textColor = Tokens.Color.Warning,
                                                )
                                                else -> PluginFormTagBox(label = label)
                                            }
                                        }
                                    }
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

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MixText(
                    text = "兼容 Venera 规范 index.json 索引，主程序不内置任何第三方源。",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SettingsTextButton(
                    enabled = !dialogBusy,
                    onClick = {
                        if (onOpenCommunityDiscussions != null) {
                            onOpenCommunityDiscussions()
                        } else {
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        openExternalDiscussionsUrl(UpdateChecker.DISCUSSIONS_PAGE_URL)
                                    }
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    errorMsg = "无法打开系统浏览器：${t.message ?: "未知错误"}"
                                }
                            }
                        }
                    },
                    modifier = Modifier.testTag("plugin-repo-discussions"),
                ) {
                    MixText("社区讨论 ↗", color = Tokens.Color.AccentText, fontSize = 11.5.sp)
                }
            }
        }
    }
}

