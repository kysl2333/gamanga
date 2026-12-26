package app.gamanga.desktop.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import kotlinx.coroutines.CoroutineScope
import java.io.File

@Composable
internal fun BackupMihonCard(
    localBusy: Boolean,
    mihonBusy: Boolean,
    fileDialog: AppFileDialogState?,
    scope: CoroutineScope,
    onPickFile: (File) -> Unit,
) {
    SettingsCollapsibleCard(
        title = "导入 Mihon / Tachiyomi 备份",
        cardKey = "backup.mihon",
        summary = "支持 .tachibk / .gz / .proto 迁移（含 SY / Komikku 扩展字段）",
        help = "导入前可预览并按别称换源，章节按名称自动对齐并回填进度与书签。",
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "选择 Mihon 备份文件",
        ) {
            SettingsButton(
                enabled = !localBusy && !mihonBusy,
                onClick = {
                    pickFileAsync(
                        fileDialog = fileDialog,
                        mode = AppFileDialogMode.OPEN_FILE,
                        title = "选择 Mihon 备份文件",
                        confirmText = "解析备份",
                        extensions = setOf("tachibk", "gz", "proto"),
                        scopeKey = "mihon-backup",
                        scope = scope,
                        onPicked = onPickFile,
                    )
                },
            ) { MixText(if (mihonBusy) "解析中…" else "选择文件…", fontSize = 12.5.sp) }
        }
    }
}
