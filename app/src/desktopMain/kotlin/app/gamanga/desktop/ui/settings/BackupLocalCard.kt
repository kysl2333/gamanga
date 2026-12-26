package app.gamanga.desktop.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import kotlinx.coroutines.CoroutineScope
import java.io.File

@Composable
internal fun BackupLocalCard(
    localBusy: Boolean,
    fileDialog: AppFileDialogState?,
    scope: CoroutineScope,
    onExport: (File) -> Unit,
    onPickRestore: (File) -> Unit,
) {
    SettingsCollapsibleCard(
        title = "本地备份与恢复",
        cardKey = "backup.local",
        summary = "导出或恢复 .zip 备份包",
        help = "备份书架、进度、历史与设置；恢复时会与现有数据合并，进度以较新的为准。",
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "导出备份",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    pickFileAsync(
                        fileDialog = fileDialog,
                        mode = AppFileDialogMode.SAVE_FILE,
                        title = "导出应用备份",
                        confirmText = "保存备份",
                        defaultFileName = "gamanga-backup.zip",
                        extensions = setOf("zip"),
                        scopeKey = "backup",
                        scope = scope,
                        onPicked = onExport,
                    )
                },
            ) { MixText("导出到文件…", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "从文件恢复",
        ) {
            SettingsButton(
                enabled = !localBusy,
                onClick = {
                    pickFileAsync(
                        fileDialog = fileDialog,
                        mode = AppFileDialogMode.OPEN_FILE,
                        title = "选择本地备份文件",
                        confirmText = "导入并恢复",
                        extensions = setOf("zip"),
                        scopeKey = "backup",
                        scope = scope,
                        onPicked = onPickRestore,
                    )
                },
            ) { MixText("选择备份文件…", fontSize = 12.5.sp) }
        }
    }
}
