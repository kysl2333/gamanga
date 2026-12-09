package app.gamanga.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceHealth
import app.gamanga.desktop.data.SourceStatus
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.CopyGuard
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.ui.settings.AboutSettingsSection
import app.gamanga.desktop.ui.settings.BackupRestoreSection
import app.gamanga.desktop.ui.settings.CacheSettingsSection
import app.gamanga.desktop.ui.settings.ChapterRefreshSection
import app.gamanga.desktop.ui.settings.GeneralSettingsSection
import app.gamanga.desktop.ui.settings.ProxySettingsSection
import app.gamanga.desktop.ui.settings.SettingsConfirm
import app.gamanga.desktop.ui.settings.SettingsContentFrame
import app.gamanga.desktop.ui.settings.SettingsToast
import app.gamanga.desktop.ui.settings.ShortcutSettingsSection
import app.gamanga.desktop.ui.settings.SourceConfigSection
import app.gamanga.desktop.ui.settings.primaryPress
import app.gamanga.desktop.ui.settings.warmUpCacheStats
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 设置页外壳：左侧导航与源状态浮卡 + 右侧 6 分类路由 + 底部提示与二次确认弹窗。 */
@Composable
fun SettingsScreen(
    repository: LibraryRepository,
    backupManager: BackupManager,
    downloadManager: DownloadManager = AppGraph.downloadManager,
) {
    var category by remember { mutableStateOf("通用") }
    var query by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var noticeError by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    fun say(msg: String, error: Boolean = false) {
        notice = msg
        noticeError = error
    }

    fun confirm(text: String, action: () -> Unit) {
        confirmation = text to action
    }

    LaunchedEffect(downloadManager) {
        warmUpCacheStats(downloadManager)
    }

    LaunchedEffect(notice) {
        if (notice.isNotEmpty()) {
            delay(3600)
            notice = ""
        }
    }

    Box(Modifier.fillMaxSize().background(Tokens.Color.BgBase)) {
        Row(Modifier.fillMaxSize()) {
            SettingsSidebar(
                category = category,
                query = query,
                onQuery = { query = it },
                onSelect = { category = it },
            )

            Box(Modifier.weight(1f).fillMaxHeight()) {
                val scroll = rememberScrollState()
                SettingsContentFrame(scroll) {
                    when (category) {
                        "通用" -> GeneralSettingsSection(repository = repository, say = ::say)
                        "备份与恢复" -> BackupRestoreSection(
                            repository = repository,
                            backupManager = backupManager,
                            say = ::say,
                        )
                        "源站更换" -> SourceConfigSection(onNotice = ::say)
                        "书架刷新" -> ChapterRefreshSection(repository = repository, say = ::say)
                        "缓存与清理" -> CacheSettingsSection(
                            repository = repository,
                            downloadManager = downloadManager,
                            confirm = ::confirm,
                            say = ::say,
                        )
                        "网络代理" -> ProxySettingsSection(repository = repository, say = ::say)
                        "快捷键" -> ShortcutSettingsSection(repository = repository, say = ::say)
                        else -> AboutSettingsSection(repository = repository, onNotice = ::say)
                    }
                    Spacer(Modifier.height(28.dp))
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        .width(10.dp).padding(vertical = 12.dp),
                )
            }
        }

        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)) {
            AnimatedVisibility(
                visible = notice.isNotEmpty(),
                enter = fadeIn(tween(180)) + slideInVertically(tween(220)) { it / 2 },
                exit = fadeOut(tween(160)) + slideOutVertically(tween(180)) { it / 3 },
            ) {
                SettingsToast(text = notice, error = noticeError)
            }
        }

        confirmation?.let { pending ->
            SettingsConfirm(
                title = "确认清理？",
                message = pending.first,
                confirmLabel = "确认清理",
                onConfirm = { confirmation = null; pending.second() },
                onDismiss = { confirmation = null },
            )
        }
    }
}

private val SettingsGroups = listOf(
    "设置" to listOf("通用", "备份与恢复"),
    "功能" to listOf("源站更换", "书架刷新", "网络代理", "快捷键"),
    "数据与安全" to listOf("缓存与清理", "应用信息"),
)

private val SettingsIcons = mapOf(
    "通用" to DockIcons.Settings,
    "备份与恢复" to DockIcons.Shelf,
    "源站更换" to DockIcons.Globe,
    "书架刷新" to DockIcons.Refresh,
    "网络代理" to DockIcons.External,
    "快捷键" to DockIcons.Keyboard,
    "缓存与清理" to DockIcons.Trash,
    "应用信息" to DockIcons.Settings,
)

private val SettingsSearchAliases = mapOf(
    "通用" to listOf("限速", "护栏", "安全请求限制", "访问与限额", "jitter", "配额", "komiic"),
    "网络代理" to listOf("独立代理", "全局代理", "socks5"),
    "备份与恢复" to listOf("webdav", "同步", "合并", "mihon"),
    "应用信息" to listOf("更新", "release", "诊断", "版本"),
)

@Composable
internal fun SettingsSidebar(
    category: String,
    query: String,
    onQuery: (String) -> Unit,
    onSelect: (String) -> Unit,
    showHealth: Boolean = true,
) {
    Column(
        Modifier.width(238.dp).fillMaxHeight()
            .padding(start = 22.dp, end = 12.dp, top = 26.dp, bottom = 18.dp)
    ) {
        MixText(
            "设置",
            style = Tokens.Type.Title.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.padding(start = 4.dp, bottom = 16.dp),
        )
        SettingsSearchField(query, onQuery)
        Spacer(Modifier.height(6.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SettingsGroups.forEach { (group, items) ->
                val visible = items.filter { item ->
                    query.isBlank() ||
                        item.contains(query, ignoreCase = true) ||
                        (SettingsSearchAliases[item]?.any { alias -> alias.contains(query, ignoreCase = true) } == true)
                }
                if (visible.isNotEmpty()) {
                    MixText(
                        group,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 10.dp, top = 14.dp, bottom = 5.dp),
                    )
                    visible.forEach { item ->
                        SettingsNavRow(
                            label = item,
                            icon = SettingsIcons[item] ?: DockIcons.Settings,
                            selected = category == item,
                            onClick = { onSelect(item) },
                        )
                    }
                }
            }
        }
        if (showHealth) SettingsSourceHealth()
    }
}

@Composable
private fun SettingsSearchField(value: String, onValueChange: (String) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(9.dp)
    Row(
        Modifier.fillMaxWidth().height(34.dp)
            .clip(shape)
            .background(Tokens.Color.BgSunken)
            .border(1.dp, if (focused) Tokens.Color.Accent.copy(alpha = .45f) else Color.Transparent, shape)
            .padding(horizontal = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(DockIcons.Search, null, Modifier.size(13.dp), tint = Tokens.Color.TextTertiary)
        Spacer(Modifier.width(7.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                MixText("搜索设置项", color = Tokens.Color.TextTertiary, fontSize = 12.sp)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 12.sp, color = Tokens.Color.TextPrimary, fontFamily = AppFont.Ui),
                cursorBrush = SolidColor(Tokens.Color.Accent),
                interactionSource = interaction,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            Box(
                Modifier.size(16.dp).clip(CircleShape).background(Color(0x14000000))
                    .primaryPress { onValueChange("") },
                contentAlignment = Alignment.Center,
            ) { MixText("×", color = Tokens.Color.TextSecondary, fontSize = 11.sp) }
        }
    }
}

@Composable
internal fun SettingsNavRow(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    // CONSTRAINT: 左侧导航切换不加过渡动画，点击即刻切换右侧内容。
    Row(
        Modifier.fillMaxWidth().height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    selected -> Tokens.Color.Accent
                    hovered -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
                }
            )
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon, null, Modifier.size(15.dp),
            tint = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
        )
        Spacer(Modifier.width(9.dp))
        MixText(
            label,
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = 13.sp,
            style = Tokens.Type.Body.toTextStyle().copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
            ),
        )
    }
}

@Composable
private fun SettingsSourceHealth() {
    val reports by SourceHealth.reports.collectAsState()
    val copyRestriction by CopyGuard.shared.state.collectAsState()
    val activeCopyRestriction = copyRestriction?.takeIf { System.currentTimeMillis() < it.until }
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp)
            .shadow(3.dp, RoundedCornerShape(12.dp), clip = false, ambientColor = Color(0x0A000000), spotColor = Color(0x12000000))
            .clip(RoundedCornerShape(12.dp))
            .background(Tokens.Color.BgElevatedSolid)
            .padding(horizontal = 11.dp, vertical = 9.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MixText("源状态", Modifier.weight(1f), color = Tokens.Color.TextSecondary, fontSize = 11.sp)
            IconButton(
                enabled = !checking,
                onClick = {
                    checking = true
                    scope.launch { try { SourceHealth.checkAll() } finally { checking = false } }
                },
                modifier = Modifier.size(22.dp),
            ) {
                if (checking) {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp, color = Tokens.Color.Accent)
                } else {
                    MixText(
                        "↻",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 13.sp,
                        modifier = Modifier.semantics { contentDescription = "检测全部源" },
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Sources.all().forEach { source ->
            val pausedUntil = if (source.type == SourceType.COPYMANGA) activeCopyRestriction?.until else null
            Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(6.dp).background(
                        when {
                            pausedUntil != null -> Tokens.Color.Warning
                            else -> when (reports[source.type]?.status) {
                                SourceStatus.OK -> Tokens.Color.Success
                                SourceStatus.SUSPECT -> Tokens.Color.Warning
                                SourceStatus.FAIL -> Tokens.Color.Danger
                                null -> Tokens.Color.TextTertiary
                            }
                        },
                        CircleShape,
                    )
                )
                Spacer(Modifier.width(7.dp))
                MixText(source.displayName, color = Tokens.Color.TextPrimary, fontSize = 11.5.sp)
                if (pausedUntil != null) {
                    Spacer(Modifier.width(6.dp))
                    val untilText = remember(pausedUntil) {
                        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                            .format(java.util.Date(pausedUntil))
                    }
                    MixText(
                        "已暂停至 $untilText",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 10.sp,
                    )
                }
            }
        }
    }
}
