package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.data.LibraryRepository

@Composable
internal fun GeneralSettingsSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val traySupported = remember { BossKeyTray.canUseTray() }
    var closeToTray by remember(repository) {
        mutableStateOf(repository.getPref(LibraryRepository.PREF_CLOSE_TO_TRAY) == "1")
    }

    SettingsPageHeader(
        title = "通用与界面",
        help = "配置应用窗口关闭行为、系统托盘驻留等常规界面偏好。",
    )

    Spacer(Modifier.height(16.dp))

    SettingsCollapsibleCard(
        title = "窗口与托盘",
        cardKey = "general.window",
        summary = if (!traySupported) {
            "当前桌面环境不支持托盘"
        } else if (closeToTray) {
            "关闭窗口时隐藏到系统托盘"
        } else {
            "关闭窗口直接退出程序"
        },
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "常驻系统托盘",
            help = if (traySupported) {
                "开启后全程显示系统托盘图标，点击关闭按钮隐藏到托盘；关闭则不显示托盘，点击关闭按钮直接退出程序。"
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
