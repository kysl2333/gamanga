package app.gamanga.desktop.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import kotlinx.coroutines.CoroutineScope
import java.io.File

@Composable
internal fun BackupSettingsJsonCard(
    localBusy: Boolean,
    fileDialog: AppFileDialogState?,
    scope: CoroutineScope,
    onExport: (File) -> Unit,
    onImport: (File) -> Unit,
) {
    SettingsCollapsibleCard(
        title = "纯配置导出与导入",
        cardKey = "backup.settings_json",
        summary = "仅迁移界面、阅读、快捷键与插件参数",
        help = "导出为 JSON 文件，自动剔除密钥与本机路径。",
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "导出纯配置 JSON",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    pickFileAsync(
                        fileDialog = fileDialog,
                        mode = AppFileDialogMode.SAVE_FILE,
                        title = "导出纯配置 JSON",
                        confirmText = "保存配置",
                        defaultFileName = "gamanga-settings.json",
                        extensions = setOf("json"),
                        scopeKey = "settings-json",
                        scope = scope,
                        onPicked = onExport,
                    )
                },
            ) { MixText("导出 JSON…", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "导入纯配置 JSON",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    pickFileAsync(
                        fileDialog = fileDialog,
                        mode = AppFileDialogMode.OPEN_FILE,
                        title = "选择纯配置 JSON 文件",
                        confirmText = "导入配置",
                        extensions = setOf("json"),
                        scopeKey = "settings-json",
                        scope = scope,
                        onPicked = onImport,
                    )
                },
            ) { MixText("选择 JSON…", fontSize = 12.5.sp) }
        }
    }
}
