package app.gamanga.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollbarStyle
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
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.AppGraph
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.ui.settings.AboutSettingsSection
import app.gamanga.desktop.ui.settings.BackupRestoreSection
import app.gamanga.desktop.ui.settings.CacheSettingsSection
import app.gamanga.desktop.ui.settings.GeneralSettingsSection
import app.gamanga.desktop.ui.settings.LibrarySettingsSection
import app.gamanga.desktop.ui.settings.LocalSettingsFocus
import app.gamanga.desktop.ui.settings.NetworkSettingsSection
import app.gamanga.desktop.ui.settings.PluginSettingsSection
import app.gamanga.desktop.ui.settings.PluginSourcesSection
import app.gamanga.desktop.ui.settings.SettingsCategory
import app.gamanga.desktop.ui.settings.SettingsConfirm
import app.gamanga.desktop.ui.settings.SettingsContentFrame
import app.gamanga.desktop.ui.settings.SettingsFocusTarget
import app.gamanga.desktop.ui.settings.SettingsNavMemory
import app.gamanga.desktop.ui.settings.SettingsSearchIndex
import app.gamanga.desktop.ui.settings.SettingsSearchItem
import app.gamanga.desktop.ui.settings.SettingsToast
import app.gamanga.desktop.ui.settings.ShortcutSettingsSection
import app.gamanga.desktop.ui.settings.primaryPress
import app.gamanga.desktop.ui.settings.warmUpCacheStats
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.delay

/** 设置页外壳：9 项 4 组左侧导航 + 行级全文搜索跳转 + 右侧分类路由 + 底部提示与二次确认弹窗。 */
private data class PendingConfirm(
    val title: String,
    val message: String,
    val confirmLabel: String,
    val action: () -> Unit,
)

@Composable
fun SettingsScreen(
    repository: LibraryRepository,
    backupManager: BackupManager,
    downloadManager: DownloadManager = AppGraph.downloadManager,
    onOpenPluginWebviewLogin: ((
        url: String,
        domain: String,
        allowedCookieHosts: Set<String>,
        checkStatus: (suspend (url: String, title: String) -> Boolean)?,
        onComplete: suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit,
    ) -> Unit)? = null,
    externalCategoryNonce: Int = 0,
) {
    var category by remember { mutableStateOf(SettingsNavMemory.lastCategory) }
    var query by remember { mutableStateOf("") }
    var focusTarget by remember { mutableStateOf<SettingsFocusTarget?>(null) }
    var focusNonce by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf("") }
    var noticeError by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<PendingConfirm?>(null) }

    fun selectCategory(next: SettingsCategory) {
        category = next
        SettingsNavMemory.lastCategory = next
    }

    LaunchedEffect(externalCategoryNonce) {
        if (externalCategoryNonce > 0) {
            selectCategory(SettingsNavMemory.lastCategory)
        }
    }

    fun jumpToSearchItem(item: SettingsSearchItem) {
        selectCategory(item.category)
        focusNonce += 1
        focusTarget = SettingsFocusTarget(
            category = item.category,
            cardKey = item.cardKey,
            itemId = item.id,
            nonce = focusNonce,
        )
    }

    fun say(msg: String, error: Boolean = false) {
        notice = msg
        noticeError = error
    }

    fun confirm(
        text: String,
        title: String = "确认操作？",
        confirmLabel: String = "确认",
        action: () -> Unit,
    ) {
        confirmation = PendingConfirm(
            title = title,
            message = text,
            confirmLabel = confirmLabel,
            action = action,
        )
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
                onSelect = ::selectCategory,
                onSelectSearchItem = ::jumpToSearchItem,
            )

            Box(Modifier.weight(1f).fillMaxHeight()) {
                val scroll = rememberScrollState()
                LaunchedEffect(category) {
                    if (focusTarget == null || focusTarget?.category != category) {
                        scroll.scrollTo(0)
                    }
                }
                CompositionLocalProvider(LocalSettingsFocus provides focusTarget) {
                    SettingsContentFrame(scroll) {
                        when (category) {
                            SettingsCategory.GENERAL -> GeneralSettingsSection(
                                repository = repository,
                                say = ::say,
                            )
                            SettingsCategory.READING -> ShortcutSettingsSection(
                                repository = repository,
                                say = ::say,
                            )
                            SettingsCategory.LIBRARY -> LibrarySettingsSection(
                                repository = repository,
                                say = ::say,
                            )
                            SettingsCategory.STORAGE -> CacheSettingsSection(
                                repository = repository,
                                downloadManager = downloadManager,
                                confirm = { text, action ->
                                    confirm(text, title = "确认清理？", confirmLabel = "确认清理", action = action)
                                },
                                say = ::say,
                            )
                            SettingsCategory.NETWORK -> NetworkSettingsSection(
                                repository = repository,
                                say = ::say,
                            )
                            SettingsCategory.PLUGIN_SOURCES -> PluginSourcesSection(
                                repository = repository,
                                say = ::say,
                                onOpenPluginWebviewLogin = onOpenPluginWebviewLogin,
                            )
                            SettingsCategory.AI_PLUGINS -> PluginSettingsSection(
                                repository = repository,
                                confirm = { text, action ->
                                    confirm(text, title = "确认移除？", confirmLabel = "确认移除", action = action)
                                },
                                say = ::say,
                            )
                            SettingsCategory.BACKUP_SYNC -> BackupRestoreSection(
                                repository = repository,
                                backupManager = backupManager,
                                say = ::say,
                                onNavigateToPluginSources = { selectCategory(SettingsCategory.PLUGIN_SOURCES) },
                            )
                            SettingsCategory.ABOUT -> AboutSettingsSection(
                                repository = repository,
                                onNotice = ::say,
                            )
                        }
                        Spacer(Modifier.height(28.dp))
                    }
                }
                VerticalScrollbar(
                    adapter = rememberScrollbarAdapter(scroll),
                    style = ScrollbarStyle(
                        minimalHeight = 32.dp,
                        thickness = 4.dp,
                        shape = CircleShape,
                        hoverDurationMillis = 240,
                        unhoverColor = Tokens.Color.TextTertiary.copy(alpha = 0.14f),
                        hoverColor = Tokens.Color.TextTertiary.copy(alpha = 0.38f),
                    ),
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                        .padding(end = 3.dp, top = 12.dp, bottom = 12.dp),
                )
            }
        }

        val reduced = LocalReduceMotion.current
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)) {
            AnimatedVisibility(
                visible = notice.isNotEmpty(),
                enter = if (reduced) fadeIn(tween(80))
                else fadeIn(tween(180, easing = Tokens.Motion.EmphasizedDecelerate)) +
                    slideInVertically(tween(240, easing = Tokens.Motion.EmphasizedDecelerate)) { it / 2 },
                exit = if (reduced) fadeOut(tween(80))
                else fadeOut(tween(150, easing = Tokens.Motion.EmphasizedAccelerate)) +
                    slideOutVertically(tween(180, easing = Tokens.Motion.EmphasizedAccelerate)) { it / 3 },
            ) {
                SettingsToast(text = notice, error = noticeError)
            }
        }

        confirmation?.let { pending ->
            SettingsConfirm(
                title = pending.title,
                message = pending.message,
                confirmLabel = pending.confirmLabel,
                onConfirm = { confirmation = null; pending.action() },
                onDismiss = { confirmation = null },
            )
        }
    }
}

private fun iconForCategory(category: SettingsCategory): ImageVector = when (category) {
    SettingsCategory.GENERAL -> DockIcons.Settings
    SettingsCategory.READING -> DockIcons.Keyboard
    SettingsCategory.LIBRARY -> DockIcons.Shelf
    SettingsCategory.STORAGE -> DockIcons.Folder
    SettingsCategory.NETWORK -> DockIcons.Globe
    SettingsCategory.PLUGIN_SOURCES -> DockIcons.Discover
    SettingsCategory.AI_PLUGINS -> DockIcons.Plug
    SettingsCategory.BACKUP_SYNC -> DockIcons.Archive
    SettingsCategory.ABOUT -> DockIcons.Settings
}

@Composable
internal fun SettingsSidebar(
    category: SettingsCategory,
    query: String,
    onQuery: (String) -> Unit,
    onSelect: (SettingsCategory) -> Unit,
    onSelectSearchItem: (SettingsSearchItem) -> Unit = { onSelect(it.category) },
) {
    val searchHits = remember(query) { SettingsSearchIndex.search(query) }
    Column(
        Modifier.width(248.dp).fillMaxHeight()
            .padding(start = 32.dp, end = 12.dp, top = 36.dp, bottom = 18.dp)
    ) {
        MixText(
            "设置",
            style = Tokens.Type.Title.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.padding(start = 4.dp, bottom = 16.dp),
        )
        SettingsSearchField(query, onQuery)
        Spacer(Modifier.height(6.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (query.isNotBlank()) {
                MixText(
                    "匹配项 · ${searchHits.size}",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 10.dp, top = 12.dp, bottom = 6.dp),
                )
                if (searchHits.isEmpty()) {
                    MixText(
                        "没有匹配的设置项",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(start = 10.dp, top = 6.dp),
                    )
                } else {
                    searchHits.forEach { hit ->
                        SettingsSearchResultRow(
                            item = hit,
                            active = category == hit.category,
                            onClick = { onSelectSearchItem(hit) },
                        )
                    }
                }
            } else {
                SettingsSearchIndex.groups.forEach { (group, items) ->
                    MixText(
                        group,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(start = 10.dp, top = 14.dp, bottom = 5.dp),
                    )
                    items.forEach { item ->
                        SettingsNavRow(
                            label = item.label,
                            icon = iconForCategory(item),
                            selected = category == item,
                            onClick = { onSelect(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsSearchResultRow(
    item: SettingsSearchItem,
    active: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(
                when {
                    hovered -> Tokens.Color.HoverNeutral
                    active -> Tokens.Color.AccentSoft
                    else -> Tokens.Color.HoverNeutral.copy(alpha = 0f)
                },
            )
            .hoverable(interaction)
            .primaryPress(onClick = onClick)
            .semantics(mergeDescendants = true) { }
            .padding(horizontal = 10.dp, vertical = 7.dp),
    ) {
        MixText(
            item.title,
            color = if (active) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
            fontSize = 12.5.sp,
            maxLines = 1,
        )
        Spacer(Modifier.height(1.dp))
        MixText(
            item.category.label,
            color = Tokens.Color.TextTertiary,
            fontSize = 10.5.sp,
            maxLines = 1,
        )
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
            .border(1.dp, if (focused) Tokens.Color.Indicator.copy(alpha = .5f) else Color.Transparent, shape)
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
                cursorBrush = SolidColor(Tokens.Color.Indicator),
                interactionSource = interaction,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            Box(
                Modifier.size(16.dp).clip(CircleShape).background(Tokens.Color.BorderHairline)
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
            .primaryPress(onClick = onClick)
            .semantics(mergeDescendants = true) { this.selected = selected }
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
