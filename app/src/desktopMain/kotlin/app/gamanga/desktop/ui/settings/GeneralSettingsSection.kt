package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppModeStore
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.backup.SettingsSectionDefaults
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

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

    SettingsPageHeader(
        title = "通用与界面",
        help = "配置应用窗口关闭行为、纯本地看书模式以及界面功能模块的显隐开关。",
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
    }
}
