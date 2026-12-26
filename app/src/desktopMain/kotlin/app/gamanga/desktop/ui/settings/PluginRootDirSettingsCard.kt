package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

@Composable
internal fun PluginRootDirSettingsCard(
    pluginRootPath: String,
    isCustomRoot: Boolean,
    onApplyRoot: (File?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    val asciiOk = PluginPaths.isPureAsciiPath(pluginRootPath)

    SettingsCollapsibleCard(
        title = "统一插件存放目录",
        cardKey = "plugin.root",
        summary = "$pluginRootPath${if (asciiOk) "" else "（含非英文字符）"}",
        help = "集中存放漫画源脚本、浏览器内核、OCR 与超分模型。若系统用户名为中文，默认自动改存到 C:\\ProgramData\\Gamanga\\plugins。",
        statusColor = if (asciiOk) Tokens.Color.Success else Tokens.Color.Warning,
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "纯英文插件根目录",
            desc = buildString {
                append(pluginRootPath)
                if (isCustomRoot) append("（自定义）")
            },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsButton(
                    onClick = {
                        pickDirectoryAsync(
                            fileDialog = fileDialog,
                            title = "选择纯英文插件存放目录",
                            confirmText = "选择此文件夹",
                            initialDir = File(pluginRootPath),
                            scopeKey = "plugin-root",
                            scope = scope,
                            onPicked = onApplyRoot,
                        )
                    },
                ) { MixText("更改…", fontSize = 12.5.sp) }
                if (isCustomRoot) {
                    SettingsTextButton(onClick = { onApplyRoot(null) }) {
                        MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
                    }
                }
                SettingsTextButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            val root = PluginPaths.ensureSubdirs()
                            runCatching { ProcessBuilder("explorer.exe", root.absolutePath).start() }
                        }
                    },
                ) { MixText("打开目录", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
            }
        }
    }
}
