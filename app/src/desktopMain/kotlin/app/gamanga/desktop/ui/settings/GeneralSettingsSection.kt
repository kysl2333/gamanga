package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.AppMotionStore
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.core.MotionMode
import app.gamanga.desktop.core.WindowsFileAssociation
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.SettingsSectionDefaults
import app.gamanga.desktop.ui.recommend.primaryPress
import app.gamanga.desktop.ui.theme.AppAccentPalette
import app.gamanga.desktop.ui.theme.AppThemeMode
import app.gamanga.desktop.ui.theme.AppThemeStore
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GeneralSettingsSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val traySupported = remember { BossKeyTray.canUseTray() }
    var closeToTray by remember(repository) {
        mutableStateOf(repository.getPref(LibraryRepository.PREF_CLOSE_TO_TRAY) == "1")
    }
    val appMode by AppModeStore.settings.collectAsState()
    val motionMode by AppMotionStore.mode.collectAsState()
    val themeMode by AppThemeStore.mode.collectAsState()
    val accentPalette by AppThemeStore.palette.collectAsState()
    val themeColors by AppThemeStore.colors.collectAsState()
    val fileAssocSupported = remember { WindowsFileAssociation.isSupported() }
    var fileAssocRegistered by remember { mutableStateOf(false) }
    var fileAssocBusy by remember { mutableStateOf(false) }
    val settingsScope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        fileAssocRegistered = withContext(Dispatchers.IO) { WindowsFileAssociation.isRegistered() }
    }

    SettingsPageHeader(
        title = "通用与界面",
        help = "配置应用外观主题、窗口关闭行为、纯本地看书模式以及界面功能模块的显隐开关。",
        action = {
            SettingsTextButton(
                onClick = {
                    SettingsSectionDefaults.resetGeneral(repository)
                    closeToTray = false
                    say("已恢复「通用与界面」默认设置", false)
                },
            ) {
                MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
            }
        },
    )

    Spacer(Modifier.height(16.dp))

    SettingsCard(cardKey = "general.appearance") {
        SettingsRow(
            title = "主题模式",
            help = "选择跟随 Windows 系统深浅色、固定亮色或标准深色（推荐页保持固定亮色外观不变）。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                AppThemeMode.entries.forEach { mode ->
                    SettingsSegmented(
                        label = mode.label,
                        selected = themeMode == mode,
                        onClick = {
                            AppThemeStore.setMode(mode, repository)
                            say("主题模式已切换为「${mode.label}」", false)
                        },
                    )
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = if (themeColors.isDark) "亮色主题色（亮色下生效）" else "亮色主题色",
            help = "选择亮色模式下的界面主强调色与纯白极简外观；标准深色模式采用独立石墨灰方案。",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppAccentPalette.entries.forEach { palette ->
                    AppearancePaletteChip(
                        palette = palette,
                        selected = accentPalette == palette,
                        onClick = {
                            AppThemeStore.setPalette(palette, repository)
                            val tip = if (themeColors.isDark) {
                                "已预选亮色主题色「${palette.label}」（切回亮色生效）"
                            } else {
                                "主题色已切换为「${palette.label}」"
                            }
                            say(tip, false)
                        },
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCard(cardKey = "general.modules") {
        SettingsRow(
            title = "纯本地看书模式",
            help = "开启后底部 Dock 瘦身为「书架 / 本地书库 / 下载 / 设置」，主页隐藏更新流与在线源漫画，下载页仅展示局域网书库下载，右上角提供快速阅读历史下拉（点击进入详情页），且不启动隐藏浏览器、跳过线上源后台探测与自动刷新；本地书库与局域网自建书库（Komga / Kavita / OPDS）始终可用，切回正常模式后所有阅读历史与书架内容无缝融合展示。",
        ) {
            SettingsSwitch(
                checked = appMode.pureLocalMode,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { it.copy(pureLocalMode = checked) }
                    say(
                        if (checked) "已切换至纯本地看书模式（保留本地与局域网自建书库）"
                        else "已恢复完整模式（显示全部线上源导航）",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "显示收藏夹入口",
            help = "关闭后隐藏底部 Dock 中书架右侧的爱心「收藏」图标（已收藏的数据仍会保留）。",
        ) {
            SettingsSwitch(
                checked = appMode.showFavorites && app.gamanga.desktop.ui.shell.NavItem.FAVORITES.name !in appMode.dockHiddenItems,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { current ->
                        val nextHidden = if (checked) {
                            current.dockHiddenItems - app.gamanga.desktop.ui.shell.NavItem.FAVORITES.name
                        } else {
                            current.dockHiddenItems + app.gamanga.desktop.ui.shell.NavItem.FAVORITES.name
                        }
                        current.copy(showFavorites = checked, dockHiddenItems = nextHidden)
                    }
                    say(
                        if (checked) "已显示收藏夹入口"
                        else "已隐藏收藏夹入口",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "显示 Bangumi 推荐页",
            help = "关闭后隐藏底部左侧推荐圆钮及详情面板里的 Bangumi 检索按钮，不主动请求番剧推荐数据。",
        ) {
            SettingsSwitch(
                checked = appMode.showRecommend,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { it.copy(showRecommend = checked) }
                    say(
                        if (checked) "已显示 Bangumi 推荐页入口"
                        else "已隐藏 Bangumi 推荐页入口",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "显示书架顶部快捷分类胶囊",
            help = "关闭后隐藏书架顶部的「全部 / 未读 / 已更新 / 自定义分类」胶囊栏，保留纯净封面网格。",
        ) {
            SettingsSwitch(
                checked = appMode.showShelfCategories,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { it.copy(showShelfCategories = checked) }
                    say(
                        if (checked) "已显示书架顶部快捷分类胶囊"
                        else "已隐藏书架顶部快捷分类胶囊",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "搜索页作为二级页返回主页",
            help = "默认关闭（维持现有行为）。开启后，搜索页虽仍在底部 Dock 保留一级入口，但交互上视为二级页：在搜索页点击右上角关闭 × 按钮将直接返回主页并完整保留主页此前状态，不关闭程序也不缩入托盘（仅正常模式生效）。",
        ) {
            SettingsSwitch(
                checked = appMode.searchAsSecondaryPage,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { it.copy(searchAsSecondaryPage = checked) }
                    say(
                        if (checked) "已开启搜索页二级页模式（搜索页点右上角 × 返回主页）"
                        else "已恢复默认行为（搜索页点右上角 × 正常关闭/缩入托盘）",
                        false,
                    )
                },
            )
        }
    }

    Spacer(Modifier.height(12.dp))

    DockCustomizationCard(
        appMode = appMode,
        repository = repository,
        say = say,
    )

    Spacer(Modifier.height(12.dp))

    SettingsCard(cardKey = "general.window") {
        SettingsRow(
            title = "常驻系统托盘",
            help = if (traySupported) {
                "默认关闭。开启后全程显示系统托盘图标，点击关闭按钮隐藏到托盘；关闭则不显示托盘，点击关闭按钮直接退出程序。"
            } else {
                "当前桌面环境不支持系统托盘，点击关闭按钮仍会直接退出。"
            },
        ) {
            SettingsSwitch(
                checked = closeToTray,
                enabled = traySupported,
                onCheckedChange = { checked ->
                    closeToTray = checked
                    BossKeyTray.setTrayEnabled(checked)
                    repository.setPrefAsync(
                        LibraryRepository.PREF_CLOSE_TO_TRAY,
                        if (checked) "1" else "0",
                    )
                    say(
                        if (checked) "已开启常驻系统托盘（关闭窗口时隐藏到托盘）"
                        else "已关闭系统托盘（关闭窗口直接退出）",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "减弱动效",
            help = "减少界面弹性位移动画与波浪装饰，改用极短淡入淡出或瞬态切换（不影响阅读器正常翻页与条漫平滑滚动）。默认「跟随系统」读取 Windows 动画效果设置。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                MotionMode.entries.forEach { mode ->
                    SettingsSegmented(
                        label = mode.label,
                        selected = motionMode == mode,
                        onClick = {
                            AppMotionStore.setMode(mode, repository)
                            say("减弱动效已设为「${mode.label}」", false)
                        },
                    )
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "漫画压缩包文件关联",
            help = "将 Windows 资源管理器中的 .cbz / .cbr / .cb7 漫画包默认关联到 Gaaa漫画，双击即可直接打开临时快看窗口（绝不触碰或修改 .pdf 关联）。",
        ) {
            SettingsButton(
                onClick = {
                    if (fileAssocBusy) return@SettingsButton
                    fileAssocBusy = true
                    settingsScope.launch {
                        try {
                            val (res, registeredNow) = withContext(Dispatchers.IO) {
                                val r = if (fileAssocRegistered) {
                                    WindowsFileAssociation.unregister()
                                } else {
                                    WindowsFileAssociation.registerCurrentExecutable()
                                }
                                val now = if (r.isSuccess) {
                                    WindowsFileAssociation.isRegistered()
                                } else {
                                    fileAssocRegistered
                                }
                                r to now
                            }
                            res.fold(
                                onSuccess = {
                                    fileAssocRegistered = registeredNow
                                    say(
                                        if (registeredNow) "已关联 .cbz / .cbr / .cb7 漫画文件（未改动 .pdf）"
                                        else "已取消 .cbz / .cbr / .cb7 文件关联",
                                        false,
                                    )
                                },
                                onFailure = { err ->
                                    say(err.message ?: "更新文件关联失败", true)
                                },
                            )
                        } finally {
                            fileAssocBusy = false
                        }
                    }
                },
                enabled = !fileAssocBusy && (fileAssocSupported || fileAssocRegistered),
                primary = !fileAssocRegistered && fileAssocSupported,
            ) {
                MixText(
                    text = when {
                        fileAssocRegistered -> "取消关联 (.cbz/.cbr/.cb7)"
                        fileAssocSupported -> "设为默认打开 (.cbz/.cbr/.cb7)"
                        else -> "仅打包桌面版可用"
                    },
                    color = if (!fileAssocRegistered && fileAssocSupported) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun AppearancePaletteChip(
    palette: AppAccentPalette,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)
    val swatchColor = if (palette == AppAccentPalette.PURE_WHITE) Color(0xFFFFFFFF) else palette.previewColor
    Row(
        Modifier.height(28.dp)
            .clip(shape)
            .background(
                when {
                    selected -> Tokens.Color.Accent
                    hovered -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.BgBase
                },
            )
            .border(
                1.dp,
                if (selected) Color.Transparent else Tokens.Color.BorderHairline,
                shape,
            )
            .hoverable(interaction)
            .primaryPress(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(10.dp)
                .clip(CircleShape)
                .background(swatchColor)
                .border(
                    1.dp,
                    if (selected) Tokens.Color.OnAccent.copy(alpha = 0.55f) else Tokens.Color.BorderHairline,
                    CircleShape,
                ),
        )
        MixText(
            palette.label,
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = 11.5.sp,
        )
    }
}
