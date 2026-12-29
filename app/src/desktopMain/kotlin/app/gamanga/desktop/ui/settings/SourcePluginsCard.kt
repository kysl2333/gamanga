package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import app.gamanga.desktop.ui.SmoothLoadingArc
import app.gamanga.desktop.ui.theme.softDropShadow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.plugin.InstalledPluginRecord
import app.gamanga.desktop.plugin.JsPluginSourceAdapter
import app.gamanga.desktop.plugin.PluginAccountSnapshot
import app.gamanga.desktop.plugin.PluginManager
import app.gamanga.desktop.plugin.PluginManagerEngine
import app.gamanga.desktop.plugin.PluginRepositoryEntry
import app.gamanga.desktop.plugin.PluginSandboxPolicy
import app.gamanga.desktop.plugin.PluginSettingField
import app.gamanga.desktop.plugin.PluginSettingType
import app.gamanga.desktop.plugin.PluginSettingsSnapshot
import app.gamanga.desktop.source.SourceGuardRegistry
import app.gamanga.desktop.source.SourceRestrictionKind
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.shell.DockIcons
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.FileDialog
import java.io.File

/**
 * 设置页「扩展 → 插件源」中的第三方 JS 漫画源插件管理卡片。
 * 遵循 Style D：卡片与弹窗内层卡片无描边、状态标签无描边、卸载前强制二次确认。
 */
@Composable
internal fun SourcePluginsCard(
    repository: app.gamanga.desktop.data.LibraryRepository,
    resetVersion: Int = 0,
    say: (String, Boolean) -> Unit,
    onOpenWebviewLogin: ((
        url: String,
        domain: String,
        allowedCookieHosts: Set<String>,
        checkStatus: (suspend (url: String, title: String) -> Boolean)?,
        onComplete: suspend (finalUrl: String, cookiesByHost: Map<String, Map<String, String>>) -> Unit,
    ) -> Unit)? = null,
) {
    val plugins by PluginManager.plugins.collectAsState()
    val savedRepositories by PluginManager.savedRepositories.collectAsState()
    val availableUpdates by PluginManager.availableUpdates.collectAsState()
    val updatingPluginIds by PluginManager.updatingPluginIds.collectAsState()
    val scope = rememberCoroutineScope()
    val fileDialogState = LocalFileDialogState.current
    var busyKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var importing by remember { mutableStateOf(false) }
    var checkingUpdates by remember { mutableStateOf(false) }
    var autoCheckUpdates by remember(resetVersion) { mutableStateOf(true) }
    LaunchedEffect(resetVersion) {
        autoCheckUpdates = withContext(Dispatchers.IO) {
            repository.getPref(PluginManager.PREF_AUTO_CHECK_UPDATES) != "0"
        }
    }

    fun importFile(file: File) {
        importing = true
        scope.launch {
            try {
                val installed = PluginManager.installFromLocalFile(file.toPath())
                say("已导入并启用插件「${installed.name}」（v${installed.version}）", false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                say("导入插件失败：${t.message ?: "脚本校验未通过"}", true)
            } finally {
                importing = false
            }
        }
    }

    SourcePluginsCardContent(
        plugins = plugins,
        busyKeys = busyKeys + updatingPluginIds,
        importing = importing,
        checkingUpdates = checkingUpdates,
        autoCheckUpdates = autoCheckUpdates,
        onAutoCheckUpdatesChange = { checked ->
            autoCheckUpdates = checked
            repository.setPrefAsync(PluginManager.PREF_AUTO_CHECK_UPDATES, if (checked) "1" else "0")
            say(
                if (checked) "已开启启动时自动检查脚本更新" else "已关闭启动时自动检查脚本更新",
                false,
            )
        },
        availableUpdates = availableUpdates,
        onCheckUpdates = {
            if (importing || checkingUpdates) return@SourcePluginsCardContent
            if (savedRepositories.isEmpty()) {
                say("请先在「从仓库安装」中拉取至少一个仓库索引后再检测更新", false)
                return@SourcePluginsCardContent
            }
            checkingUpdates = true
            scope.launch {
                try {
                    val updates = PluginManager.checkForUpdates()
                    if (updates.isEmpty()) {
                        say("所有已安装插件均为最新版本", false)
                    } else {
                        say("检测到 ${updates.size} 个插件有可用更新", false)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    say("检测插件更新失败：${t.message ?: "未知错误"}", true)
                } finally {
                    checkingUpdates = false
                }
            }
        },
        onUpdatePlugin = { plugin, remote ->
            if (importing || checkingUpdates || plugin.key in busyKeys || plugin.key in updatingPluginIds) return@SourcePluginsCardContent
            PluginManager.startUpdatePlugin(
                key = plugin.key,
                action = { PluginManager.installFromRepository(remote) },
                onFinished = { res ->
                    res.onSuccess { updated ->
                        say("已更新插件「${updated.name}」（v${updated.version}）", false)
                    }.onFailure { t ->
                        if (t !is CancellationException) {
                            say("更新插件「${plugin.name}」失败：${t.message ?: "未知错误"}", true)
                        }
                    }
                },
            )
        },
        onImportLocal = {
            if (importing || checkingUpdates) return@SourcePluginsCardContent
            pickFileAsync(
                fileDialog = fileDialogState,
                mode = AppFileDialogMode.OPEN_FILE,
                title = "选择漫画源 JS 插件脚本",
                confirmText = "导入插件",
                extensions = setOf("js"),
                scopeKey = "source_plugin_js",
                scope = scope,
                onPicked = ::importFile,
            )
        },
        onToggleEnabled = { plugin, enabled ->
            if (importing || checkingUpdates || plugin.key in busyKeys) return@SourcePluginsCardContent
            busyKeys = busyKeys + plugin.key
            scope.launch {
                try {
                    PluginManager.setEnabled(plugin.key, enabled)
                    say(
                        if (enabled) "已启用插件「${plugin.name}」" else "已停用插件「${plugin.name}」",
                        false,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    say("切换插件状态失败：${t.message ?: "未知错误"}", true)
                } finally {
                    busyKeys = busyKeys - plugin.key
                }
            }
        },
        onUninstall = { plugin ->
            if (importing || checkingUpdates || plugin.key in busyKeys) return@SourcePluginsCardContent
            busyKeys = busyKeys + plugin.key
            scope.launch {
                try {
                    PluginManager.uninstall(plugin.key, clearData = true)
                    say("已卸载插件「${plugin.name}」并清理隔离数据", false)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    say("卸载插件失败：${t.message ?: "未知错误"}", true)
                } finally {
                    busyKeys = busyKeys - plugin.key
                }
            }
        },
        onFetchRepository = { indexUrl -> PluginManager.fetchRepositoryIndex(indexUrl) },
        savedRepositories = savedRepositories,
        onRemoveRepository = { repoUrl ->
            scope.launch {
                runCatching { PluginManager.removeRepositoryUrl(repoUrl) }
            }
        },
        onInstallFromRepository = { entry ->
            val installed = PluginManager.installFromRepository(entry)
            say("已安装插件「${installed.name}」（v${installed.version}）", false)
        },
        onLoadSettings = { plugin -> PluginManager.getPluginSettings(plugin.key) },
        onSaveSettings = { key, customBaseUrl, values ->
            val updated = PluginManager.updatePluginSettings(key, customBaseUrl, values)
            say("已保存插件「${updated.name}」配置并立即生效", false)
        },
        onInvokeSettingCallback = { key, settingKey ->
            PluginManager.invokePluginSettingCallback(key, settingKey)
        },
        onLoadAccount = { plugin -> PluginManager.getPluginAccount(plugin.key) },
        onLoginPassword = { key, account, password ->
            val updated = PluginManager.loginWithPassword(key, account, password)
            say("插件「${updated.name}」登录成功", false)
        },
        onLoginCookies = { key, values ->
            val updated = PluginManager.loginWithCookies(key, values)
            say("插件「${updated.name}」Cookie 登录成功", false)
        },
        onStartWebviewLogin = if (onOpenWebviewLogin != null) {
            { snapshot ->
                val (validatedUrl, validatedHost) = PluginManager.resolveValidatedWebviewLoginTarget(snapshot.key)
                val checker: (suspend (String, String) -> Boolean)? =
                    if (snapshot.schema.loginWithWebview?.hasCheckStatus == true) {
                        { curUrl, curTitle ->
                            PluginManager.checkWebviewLoginStatus(snapshot.key, curUrl, curTitle)
                        }
                    } else {
                        null
                    }
                val allowedHosts = snapshot.allowedCookieHosts + validatedHost
                onOpenWebviewLogin(validatedUrl, validatedHost, allowedHosts, checker) { finalUrl, cookiesByHost ->
                    try {
                        val updated = PluginManager.completeWebviewLoginByHost(snapshot.key, finalUrl, cookiesByHost)
                        say("插件「${updated.name}」网页登录成功", false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        say("完成网页登录失败：${t.message ?: "未知错误"}", true)
                        throw t
                    }
                }
            }
        } else {
            null
        },
        onOpenRegisterWebsite = { key ->
            val validated = PluginManager.validateRegisterWebsiteUrl(key)
            withContext(Dispatchers.IO) {
                if (java.awt.Desktop.isDesktopSupported()) {
                    java.awt.Desktop.getDesktop().browse(java.net.URI(validated))
                } else {
                    throw IllegalStateException("当前环境不支持打开系统浏览器")
                }
            }
        },
        onLogout = { key ->
            val updated = PluginManager.logout(key)
            say("已退出插件「${updated.name}」账号登录", false)
        },
    )
}

@Composable
internal fun SourcePluginsCardContent(
    plugins: List<InstalledPluginRecord>,
    busyKey: String? = null,
    busyKeys: Set<String> = emptySet(),
    importing: Boolean = false,
    checkingUpdates: Boolean = false,
    autoCheckUpdates: Boolean = true,
    onAutoCheckUpdatesChange: ((Boolean) -> Unit)? = null,
    availableUpdates: Map<String, PluginRepositoryEntry> = emptyMap(),
    onCheckUpdates: (() -> Unit)? = null,
    onUpdatePlugin: ((InstalledPluginRecord, PluginRepositoryEntry) -> Unit)? = null,
    onImportLocal: () -> Unit,
    onToggleEnabled: (InstalledPluginRecord, Boolean) -> Unit,
    onUninstall: (InstalledPluginRecord) -> Unit,
    onFetchRepository: suspend (String) -> List<PluginRepositoryEntry>,
    onInstallFromRepository: suspend (PluginRepositoryEntry) -> Unit,
    savedRepositories: List<String> = emptyList(),
    onRemoveRepository: ((String) -> Unit)? = null,
    onLoadSettings: ((InstalledPluginRecord) -> PluginSettingsSnapshot?)? = null,
    onSaveSettings: (suspend (key: String, customBaseUrl: String, values: Map<String, String>) -> Unit)? = null,
    onInvokeSettingCallback: (suspend (key: String, settingKey: String) -> String?)? = null,
    onLoadAccount: ((InstalledPluginRecord) -> PluginAccountSnapshot?)? = null,
    onLoginPassword: (suspend (key: String, account: String, password: String) -> Unit)? = null,
    onLoginCookies: (suspend (key: String, values: List<String>) -> Unit)? = null,
    onStartWebviewLogin: (suspend (PluginAccountSnapshot) -> Unit)? = null,
    onOpenRegisterWebsite: (suspend (key: String) -> Unit)? = null,
    onLogout: (suspend (key: String) -> Unit)? = null,
) {
    var showRepoDialog by remember { mutableStateOf(false) }
    var pendingUninstall by remember { mutableStateOf<InstalledPluginRecord?>(null) }
    var activeSettings by remember { mutableStateOf<PluginSettingsSnapshot?>(null) }
    var activeAccount by remember { mutableStateOf<PluginAccountSnapshot?>(null) }

    val effectiveBusyKeys = if (busyKey != null) busyKeys + busyKey else busyKeys
    val globalBusy = importing || checkingUpdates
    val enabledCount = plugins.count { it.enabled && it.loaded }
    val errorCount = plugins.count { !it.loadError.isNullOrBlank() }
    val summary = when {
        plugins.isEmpty() -> "未安装插件 · 支持导入本地 .js 或从仓库安装"
        errorCount > 0 -> "已安装 ${plugins.size} 个 · $enabledCount 个运行中 · $errorCount 个加载异常"
        else -> "已安装 ${plugins.size} 个 · $enabledCount 个运行中"
    }
    val statusColor = when {
        errorCount > 0 -> Tokens.Color.Danger
        enabledCount > 0 -> Tokens.Color.Success
        else -> Tokens.Color.TextTertiary
    }

    SettingsCollapsibleCard(
        title = "漫画源插件",
        cardKey = "source.plugins",
        summary = summary,
        help = "支持导入 Venera 规范 JS 插件或从仓库安装，所有脚本均在独立沙箱内运行。",
        statusColor = statusColor,
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "获取与管理插件",
            desc = "脚本会校验后存入纯英文插件目录 plugins/sources/，可在扩展组件与存储中调整，启用后立即挂载到全局搜索。",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (importing) {
                    SmoothLoadingArc(
                        Modifier.size(15.dp),
                        strokeWidth = 1.8.dp,
                        color = Tokens.Color.Indicator,
                    )
                }
                SettingsButton(
                    enabled = !globalBusy,
                    onClick = { showRepoDialog = true },
                    modifier = Modifier.testTag("plugin-open-repo"),
                ) {
                    MixText("从仓库安装", fontSize = 12.5.sp)
                }
                SettingsButton(
                    enabled = !globalBusy,
                    onClick = onImportLocal,
                    modifier = Modifier.testTag("plugin-import-local"),
                ) {
                    MixText("导入本地 .js", fontSize = 12.5.sp)
                }
                if (onCheckUpdates != null) {
                    PluginActionIconButton(
                        icon = DockIcons.Refresh,
                        tooltip = if (checkingUpdates) "检测中..." else "刷新更新",
                        tint = Tokens.Color.TextSecondary,
                        enabled = !globalBusy,
                        loading = checkingUpdates,
                        onClick = onCheckUpdates,
                        modifier = Modifier.testTag("plugin-check-updates"),
                    )
                }
            }
        }

        if (onAutoCheckUpdatesChange != null) {
            SettingsDivider()
            SettingsRow(
                title = "启动时自动检查脚本更新",
            ) {
                Box(Modifier.testTag("plugin-auto-check-updates")) {
                    SettingsSwitch(
                        checked = autoCheckUpdates,
                        onCheckedChange = onAutoCheckUpdatesChange,
                    )
                }
            }
        }

        if (plugins.isEmpty()) {
            SettingsDivider()
            Box(
                Modifier
                    .fillMaxWidth()
                    .testTag("plugin-empty-state")
                    .padding(
                        horizontal = Tokens.Layout.SettingsCardPaddingH,
                        vertical = Tokens.Layout.SettingsStackRowPaddingV,
                    ),
            ) {
                MixText(
                    text = "尚未安装任何漫画源插件。可点击上方「导入本地 .js」或「从仓库安装」添加。",
                    color = Tokens.Color.TextTertiary,
                    fontSize = 12.sp,
                )
            }
        } else {
            val guardRevision by SourceGuardRegistry.revision.collectAsState()
            plugins.forEach { plugin ->
                key(plugin.key) {
                    SettingsDivider()
                    val pendingUpdate = availableUpdates[plugin.key]
                    val isRowBusy = plugin.key in effectiveBusyKeys
                    PluginItemRow(
                        plugin = plugin,
                        availableUpdate = pendingUpdate,
                        onUpdatePlugin = if (pendingUpdate != null && onUpdatePlugin != null) {
                            { onUpdatePlugin(plugin, pendingUpdate) }
                        } else {
                            null
                        },
                        rowBusy = isRowBusy,
                        controlsEnabled = !globalBusy && !isRowBusy,
                        canConfigure = plugin.loaded && onLoadSettings != null && onSaveSettings != null,
                        onConfigure = {
                            activeSettings = onLoadSettings?.invoke(plugin)
                        },
                        canManageAccount = plugin.loaded && (plugin.hasAccount || plugin.isLogged) && onLoadAccount != null,
                        onManageAccount = {
                            activeAccount = onLoadAccount?.invoke(plugin)
                        },
                        guardRevision = guardRevision,
                        onToggleEnabled = { checked -> onToggleEnabled(plugin, checked) },
                        onRequestUninstall = { pendingUninstall = plugin },
                    )
                }
            }
        }
    }

    pendingUninstall?.let { target ->
        SettingsConfirm(
            title = "卸载插件「${target.name}」？",
            message = "卸载后将立即从搜索与浏览源中移除，并清理该插件的隔离脚本与本地 KV 数据（不影响已加入书架的本地记录）。",
            confirmLabel = "卸载插件",
            onConfirm = {
                pendingUninstall = null
                onUninstall(target)
            },
            onDismiss = { pendingUninstall = null },
        )
    }

    if (showRepoDialog) {
        PluginRepositoryDialog(
            installedVersions = plugins.associate { it.key to it.version },
            savedRepositories = savedRepositories,
            onRemoveRepository = onRemoveRepository,
            onFetchIndex = onFetchRepository,
            onInstallEntry = onInstallFromRepository,
            onDismiss = { showRepoDialog = false },
        )
    }

    activeSettings?.let { snapshot ->
        if (onSaveSettings != null) {
            PluginSettingsDialog(
                snapshot = snapshot,
                onSave = { customBaseUrl, values ->
                    onSaveSettings(snapshot.key, customBaseUrl, values)
                },
                onInvokeCallback = if (onInvokeSettingCallback != null) {
                    { settingKey -> onInvokeSettingCallback(snapshot.key, settingKey) }
                } else {
                    null
                },
                onDismiss = { activeSettings = null },
            )
        }
    }

    activeAccount?.let { snapshot ->
        PluginAccountDialog(
            snapshot = snapshot,
            onLoginPassword = if (onLoginPassword != null) {
                { account, pwd -> onLoginPassword(snapshot.key, account, pwd) }
            } else {
                null
            },
            onLoginCookies = if (onLoginCookies != null) {
                { values -> onLoginCookies(snapshot.key, values) }
            } else {
                null
            },
            onStartWebviewLogin = if (onStartWebviewLogin != null) {
                {
                    onStartWebviewLogin(snapshot)
                    activeAccount = null
                }
            } else {
                null
            },
            onOpenRegisterWebsite = if (onOpenRegisterWebsite != null) {
                { onOpenRegisterWebsite(snapshot.key) }
            } else {
                null
            },
            onLogout = if (onLogout != null) {
                { onLogout(snapshot.key) }
            } else {
                null
            },
            onDismiss = { activeAccount = null },
        )
    }
}

@Composable
private fun PluginItemRow(
    plugin: InstalledPluginRecord,
    availableUpdate: PluginRepositoryEntry? = null,
    onUpdatePlugin: (() -> Unit)? = null,
    rowBusy: Boolean,
    controlsEnabled: Boolean,
    canConfigure: Boolean,
    onConfigure: () -> Unit,
    canManageAccount: Boolean = false,
    onManageAccount: () -> Unit = {},
    guardRevision: Long = 0L,
    onToggleEnabled: (Boolean) -> Unit,
    onRequestUninstall: () -> Unit,
) {
    val guard = remember(plugin.key, plugin.enabled, guardRevision) {
        if (plugin.enabled && SourceId.isValidPluginKey(plugin.key)) {
            SourceGuardRegistry.existingGuardOrNull(SourceId.plugin(plugin.key))
        } else {
            null
        }
    }
    val restriction = if (guard != null) guard.state.collectAsState().value else null
    val activeRestriction = restriction?.takeIf { it.until > System.currentTimeMillis() }
    LaunchedEffect(guard, restriction?.until) {
        val current = restriction ?: return@LaunchedEffect
        val remainMs = current.until - System.currentTimeMillis()
        if (remainMs <= 0L) {
            guard?.current()
            return@LaunchedEffect
        }
        val waitMs = remainMs.coerceAtMost(Long.MAX_VALUE - 100L) + 100L
        delay(waitMs)
        guard?.current()
    }
    Row(
        Modifier
            .fillMaxWidth()
            .testTag("plugin-row-${plugin.key}")
            .padding(
                horizontal = Tokens.Layout.SettingsCardPaddingH,
                vertical = Tokens.Layout.SettingsRowPaddingV,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MixText(
                    text = plugin.name,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 13.5.sp,
                    style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (canManageAccount) {
                    PluginActionIconButton(
                        icon = DockIcons.Account,
                        tooltip = if (plugin.isLogged) "账号（已登录）" else "登录账号",
                        tint = if (plugin.isLogged) Tokens.Color.Success else Tokens.Color.TextTertiary,
                        enabled = controlsEnabled,
                        compact = true,
                        onClick = onManageAccount,
                        modifier = Modifier.testTag("plugin-account-${plugin.key}"),
                    )
                }
                PluginPillBadge(
                    label = "v${plugin.version}",
                    bg = Tokens.Color.BgSunken,
                    fg = Tokens.Color.TextSecondary,
                )
                if (availableUpdate != null) {
                    // CONSTRAINT: 「点击更新」提示保持无边框纯文字样式，统一使用粉色更新令牌。
                    MixText(
                        text = "点击更新",
                        color = Tokens.Color.UpdatePink,
                        fontSize = 11.5.sp,
                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier
                            .testTag("plugin-update-hint-${plugin.key}")
                            .then(
                                if (controlsEnabled && onUpdatePlugin != null) {
                                    Modifier
                                        .pointerHoverIcon(PointerIcon.Hand)
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            role = Role.Button,
                                            onClick = onUpdatePlugin,
                                        )
                                } else {
                                    Modifier
                                },
                            ),
                    )
                }
                if (plugin.requiresBrowser) {
                    MixText(
                        text = "需浏览器",
                        color = Tokens.Color.AccentText,
                        fontSize = 11.5.sp,
                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                    )
                }
                if (activeRestriction != null) {
                    val cooldownLabel = if (activeRestriction.kind == SourceRestrictionKind.LONG) {
                        "站点限流冷却中"
                    } else {
                        "短时限流冷却中"
                    }
                    PluginPillBadge(
                        label = cooldownLabel,
                        bg = Tokens.Color.DangerSoft,
                        fg = Tokens.Color.Danger,
                    )
                }
                if (!plugin.loadError.isNullOrBlank()) {
                    PluginPillBadge(
                        label = "加载异常",
                        bg = Tokens.Color.DangerSoft,
                        fg = Tokens.Color.Danger,
                    )
                }
            }
            val metaLine = buildString {
                append("标识：${plugin.key}")
                if (plugin.url.isNotBlank()) {
                    append(" · ")
                    append(plugin.url)
                }
            }
            MixText(
                text = metaLine,
                color = Tokens.Color.TextTertiary,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!plugin.loadError.isNullOrBlank()) {
                MixText(
                    text = "错误：${plugin.loadError}",
                    color = Tokens.Color.Danger,
                    fontSize = 11.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (rowBusy) {
                SmoothLoadingArc(
                    Modifier.size(15.dp),
                    strokeWidth = 1.8.dp,
                    color = Tokens.Color.Indicator,
                )
            }
            if (canConfigure) {
                PluginActionIconButton(
                    icon = DockIcons.Sliders,
                    tooltip = "插件配置",
                    tint = Tokens.Color.AccentText,
                    enabled = controlsEnabled,
                    onClick = onConfigure,
                    showTooltip = false,
                    modifier = Modifier.testTag("plugin-configure-${plugin.key}"),
                )
            }
            SettingsSwitch(
                checked = plugin.enabled,
                enabled = controlsEnabled,
                onCheckedChange = onToggleEnabled,
            )
            SettingsTextButton(
                enabled = controlsEnabled,
                onClick = onRequestUninstall,
                modifier = Modifier.testTag("plugin-uninstall-${plugin.key}"),
            ) {
                MixText("卸载", color = Tokens.Color.Danger, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun PluginActionIconButton(
    icon: ImageVector,
    tooltip: String,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    showTooltip: Boolean = true,
    compact: Boolean = false,
    loading: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val density = LocalDensity.current
    val idleBg = Tokens.Color.BgElevatedSolid
    val hoverBg = Tokens.Color.HoverNeutral.compositeOver(idleBg)
    val buttonShape = RoundedCornerShape(7.dp)
    val boxSize = if (compact) 24.dp else 28.dp
    val iconSize = if (compact) 14.dp else 15.dp

    Box(contentAlignment = Alignment.Center) {
        if (showTooltip && hovered && enabled) {
            val bubbleShape = RoundedCornerShape(6.dp)
            val bubbleBg = if (Tokens.Color.IsDark) Tokens.Color.BgSunken else Tokens.Color.TextPrimary
            val bubbleFg = if (Tokens.Color.IsDark) Tokens.Color.TextPrimary else Color.White
            Popup(
                alignment = Alignment.TopCenter,
                offset = IntOffset(0, with(density) { (-34).dp.roundToPx() }),
                properties = PopupProperties(focusable = false),
            ) {
                Box(
                    Modifier
                        .softDropShadow(elevation = 8.dp, cornerRadius = 6.dp, offsetY = 2.dp, color = Color(0x20000000))
                        .clip(bubbleShape)
                        .background(bubbleBg)
                        .border(1.dp, Tokens.Color.BorderHairline, bubbleShape)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                ) {
                    MixText(
                        text = tooltip,
                        color = bubbleFg,
                        fontSize = Tokens.Type.Micro.size,
                        style = Tokens.Type.Micro.toTextStyle(),
                    )
                }
            }
        }
        Box(
            modifier = modifier
                .size(boxSize)
                .clip(buttonShape)
                .background(if (hovered && enabled) hoverBg else idleBg)
                .then(
                    if (focused && enabled) Modifier.border(1.dp, Tokens.Color.Indicator, buttonShape)
                    else Modifier,
                )
                .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
                .hoverable(interaction, enabled = enabled)
                .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (loading) {
                SmoothLoadingArc(
                    Modifier.size(iconSize),
                    strokeWidth = 1.8.dp,
                    color = Tokens.Color.Indicator,
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = tooltip,
                    tint = tint,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
    }
}

@Composable
internal fun PluginPillBadge(
    label: String,
    bg: androidx.compose.ui.graphics.Color,
    fg: androidx.compose.ui.graphics.Color,
) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        MixText(text = label, color = fg, fontSize = 10.5.sp)
    }
}

