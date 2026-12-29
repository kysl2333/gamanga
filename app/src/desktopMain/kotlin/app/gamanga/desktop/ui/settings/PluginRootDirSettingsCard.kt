package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginRootDirSettingsCard(
    pluginRootPath: String,
    isCustomRoot: Boolean,
    storageVersion: Int,
    downloadMirror: PluginDownloadMirror,
    onApplyRoot: (File?) -> Unit,
    onApplyMirror: (PluginDownloadMirror) -> Unit,
    onOpenComponents: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    val asciiOk = PluginPaths.isPureAsciiPath(pluginRootPath)

    // CONSTRAINT: 模型与推理底座为 O(1) 文件元数据读取，与耗时数秒的 JCEF 目录树遍历解耦，确保卸载/下载后总占用即时刷新。
    val fastAiBytes by produceState(
        initialValue = 0L,
        pluginRootPath,
        storageVersion,
    ) {
        value = withContext(Dispatchers.IO) {
            LocalOcrPluginManager.totalInstalledBytes() + MangaUpscalePluginManager.totalInstalledBytes()
        }
    }
    val cefBytes by produceState(
        initialValue = CefRuntime.cachedTotalBytesOrNull() ?: -1L,
        pluginRootPath,
        storageVersion,
    ) {
        value = withContext(Dispatchers.IO) {
            CefRuntime.runtimeBytes() + CefRuntime.cacheBytes()
        }
    }
    val sizePart = if (cefBytes >= 0L) {
        "已占 ${DownloadManager.formatBytes(fastAiBytes + cefBytes)} · "
    } else {
        ""
    }

    SettingsCollapsibleCard(
        title = "扩展组件与存储",
        cardKey = "plugin.root",
        summary = "${sizePart}${downloadMirror.shortLabel} · $pluginRootPath${if (asciiOk) "" else " · 含非英文字符"}",
        help = "集中存放漫画源脚本、浏览器内核、OCR、分镜与超分模型，并统一配置下载线路；点击右侧按钮可按组件查看占用、下载或卸载。",
        statusColor = if (asciiOk) Tokens.Color.Success else Tokens.Color.Warning,
        defaultExpanded = false,
        headerTrailing = {
            SettingsButton(onClick = onOpenComponents) {
                MixText("管理扩展组件", fontSize = 12.sp)
            }
        },
    ) {
        SettingsRow(
            title = "纯英文插件根目录",
            desc = buildString {
                append(pluginRootPath)
                if (isCustomRoot) append(" · 自定义")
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
                            initialDir = pluginRootPath.takeIf { it.isNotBlank() }?.let(::File),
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
        SettingsDivider()
        SettingsRow(
            title = "统一模型下载线路",
            desc = "同时作用于超分、本地 OCR、擦除与 AI 分镜模型下载，主线路失败自动回退备用源",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PluginDownloadMirror.entries.forEach { mirror ->
                    SettingsSegmented(
                        label = mirror.label,
                        selected = downloadMirror == mirror,
                        onClick = { onApplyMirror(mirror) },
                    )
                }
            }
        }
    }
}
