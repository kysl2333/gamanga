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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.AppMotionStore
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.core.MotionMode
import app.gamanga.desktop.core.WindowsFileAssociation
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.SettingsSectionDefaults
import app.gamanga.desktop.model.ReaderHudStore
import app.gamanga.desktop.ui.reader.ReaderToolbarCustomizer
import app.gamanga.desktop.ui.theme.AppAccentPalette
import app.gamanga.desktop.ui.theme.AppThemeMode
import app.gamanga.desktop.ui.theme.AppThemeStore
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.rememberPacedColorState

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
    val hudSettings by ReaderHudStore.settings.collectAsState()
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

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))

    SettingsCard(cardKey = "general.appearance") {
        SettingsRow(
            title = "主题模式",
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
            title = "亮色主题色",
            help = if (themeColors.isDark) "当前为深色模式，预选后切回亮色模式生效。" else null,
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

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    SettingsCard(cardKey = "general.modules") {
        SettingsRow(
            title = "纯本地看书模式",
            help = "开启后隐藏在线源、更新流和推荐，只保留本地与局域网书库，且不启动后台联网探测；切回后数据无缝恢复。",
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
            title = "显示书架顶部快捷分类胶囊",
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
            title = "搜索和发现作为二级页返回上一页",
            help = "开启后，在搜索或发现页点右上角返回会回到来源页，不再关闭窗口或缩入托盘（仅正常模式生效）。",
        ) {
            SettingsSwitch(
                checked = appMode.searchAsSecondaryPage,
                onCheckedChange = { checked ->
                    AppModeStore.update(repository) { it.copy(searchAsSecondaryPage = checked) }
                    say(
                        if (checked) "已开启搜索和发现二级页模式（点右上角返回上一页）"
                        else "已恢复默认行为（点右上角 × 正常关闭/缩入托盘）",
                        false,
                    )
                },
            )
        }
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    DockCustomizationCard(
        appMode = appMode,
        repository = repository,
        say = say,
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    val visibleToolbarCount = hudSettings.visibleCount()
    SettingsCollapsibleCard(
        title = "阅读器工具栏与界面",
        cardKey = "reading.toolbar",
        summary = "${visibleToolbarCount}/5 图标 · 缩略图${if (hudSettings.showSeekThumbnail) "开" else "关"}",
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "进度条缩略图预览",
        ) {
            SettingsSwitch(
                checked = hudSettings.showSeekThumbnail,
                onCheckedChange = { checked ->
                    ReaderHudStore.update(repository) { it.copy(showSeekThumbnail = checked) }
                    say(
                        if (checked) "已开启阅读器进度条缩略图预览"
                        else "已关闭阅读器进度条缩略图预览",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsStackRow(
            title = "底部菜单栏按钮定制",
            help = "点击图标切换显隐（目录常驻），左右拖动调顺序；隐藏不影响对应快捷键。",
        ) {
            ReaderToolbarCustomizer(
                hudSettings = hudSettings,
                onHudSettings = { next -> ReaderHudStore.update(repository) { next } },
                onReset = {
                    ReaderHudStore.resetToolbar(repository)
                    say("已恢复阅读器底部菜单栏默认顺序", false)
                },
            )
        }
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))

    SettingsCard(cardKey = "general.window") {
        SettingsRow(
            title = "常驻系统托盘",
            help = if (traySupported) {
                "开启后点关闭按钮会最小化到托盘；关闭则直接退出程序。"
            } else {
                "当前桌面环境不支持系统托盘，点关闭按钮将直接退出。"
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
            help = "将 .cbz / .cbr / .cb7 关联到本程序，双击即可直接快看，不会改动 .pdf 关联。",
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
                        fileAssocRegistered -> "取消关联"
                        fileAssocSupported -> "设为默认打开"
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
    var pressed by remember { mutableStateOf(false) }
    val reduced = LocalReduceMotion.current
    val shape = RoundedCornerShape(8.dp)
    val swatchColor = if (palette == AppAccentPalette.PURE_WHITE) Color(0xFFFFFFFF) else palette.previewColor
    val bgState = rememberPacedColorState(
        targetValue = when {
            selected && (hovered || pressed) -> Tokens.Color.AccentHover
            selected -> Tokens.Color.Accent
            pressed -> Tokens.Color.BgSunken
            hovered -> Tokens.Color.HoverNeutral.compositeOver(Tokens.Color.BgElevatedSolid)
            else -> Tokens.Color.BgElevatedSolid
        },
        durationMs = Tokens.Motion.HoverMs,
        reduced = reduced,
    )
    Row(
        Modifier.height(28.dp)
            .graphicsLayer {
                scaleX = if (pressed && !reduced) .97f else 1f
                scaleY = if (pressed && !reduced) .97f else 1f
            }
            .clip(shape)
            .drawBehind { drawRect(bgState.value) }
            .border(
                1.dp,
                if (selected) Color.Transparent else Tokens.Color.BorderHairline,
                shape,
            )
            .hoverable(interaction)
            .primaryPress(onPressedChange = { pressed = it }, onClick = onClick)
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
