package app.gamanga.desktop.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

    SettingsPageHeader("通用", "配置窗口关闭行为与基础桌面偏好。")

    SettingsGroup("窗口与托盘") {
        SettingsCard {
            SettingsRow(
                title = "关闭窗口时隐藏到系统托盘",
                desc = if (traySupported) {
                    "开启后点击主窗口关闭按钮将隐藏到系统托盘而非退出，可从托盘图标恢复或选择退出应用。"
                } else {
                    "当前桌面环境不支持系统托盘，点击关闭按钮仍会直接退出。"
                },
            ) {
                SettingsSwitch(
                    checked = closeToTray,
                    enabled = traySupported,
                    onCheckedChange = { checked ->
                        closeToTray = checked
                        BossKeyTray.closeToTray = checked
                        repository.setPrefAsync(
                            LibraryRepository.PREF_CLOSE_TO_TRAY,
                            if (checked) "1" else "0",
                        )
                        say(
                            if (checked) "已开启：关闭窗口时隐藏到系统托盘" else "已关闭：点击关闭按钮将直接退出",
                            false,
                        )
                    },
                )
            }
        }
    }
}
