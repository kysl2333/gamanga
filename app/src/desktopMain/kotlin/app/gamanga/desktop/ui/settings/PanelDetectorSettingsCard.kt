package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「AI 分镜导览（实验性）」独立功能卡片，托管 RF-DETR 漫画分格检测模型的按需下载与卸载。
 */
@Composable
internal fun PanelDetectorSettingsCard(
    storageVersion: Int,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
    onStorageChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ocrSettings by LocalOcrStore.settings.collectAsState()
    val downloadStates by LocalOcrPluginManager.downloads.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var uninstalling by remember { mutableStateOf(false) }

    val spec = remember { LocalOcrPluginCatalog.specOf(LocalOcrPackId.PANEL_DETECTOR) }
    val dl = downloadStates[LocalOcrPackId.PANEL_DETECTOR]
    val dlKey = dl?.running to dl?.error

    data class PanelFsState(
        val installed: Boolean = false,
        val installedBytes: Long = 0L,
        val runtimeReady: Boolean = false,
    )

    val fsState by produceState(
        initialValue = PanelFsState(),
        refreshTick,
        storageVersion,
        dlKey,
    ) {
        value = withContext(Dispatchers.IO) {
            PanelFsState(
                installed = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.PANEL_DETECTOR),
                installedBytes = LocalOcrPluginManager.installedBytes(LocalOcrPackId.PANEL_DETECTOR),
                runtimeReady = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME),
            )
        }
    }

    val summaryText = when {
        fsState.installed && fsState.runtimeReady ->
            "已就绪 · ${DownloadManager.formatBytes(fsState.installedBytes)}"
        fsState.installed ->
            "模型已下载 · 缺少推理底座，暂用内置轮廓切分"
        else ->
            "未安装 · 自动使用内置轮廓切分"
    }

    SettingsCollapsibleCard(
        title = "AI 分镜导览",
        cardKey = "plugin.panel_detector",
        summary = summaryText,
        help = "实验性功能。识别无框、斜切、跨页异形分格与阅读顺序；未下载时阅读器自动使用轻量级内置轮廓切分。",
        statusColor = if (fsState.installed && fsState.runtimeReady) {
            Tokens.Color.Success
        } else {
            Tokens.Color.TextTertiary
        },
        defaultExpanded = false,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = Tokens.Layout.SettingsCardPaddingH,
                    vertical = Tokens.Layout.SettingsRowPaddingV,
                ),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MixText("漫画分格模型", color = Tokens.Color.TextPrimary, fontSize = 13.sp)
                        if (fsState.installed) {
                            MixText(
                                "已安装 · ${DownloadManager.formatBytes(fsState.installedBytes)}",
                                color = Tokens.Color.AccentText,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    MixText(
                        "RF-DETR · 按需下载 ${spec.approxSizeLabel} · 识别无框、斜切与异形分格，未安装时自动回退内置轮廓切分",
                        color = Tokens.Color.TextSecondary,
                        fontSize = 11.5.sp,
                    )
                }
                if (fsState.installed) {
                    SettingsButton(
                        danger = true,
                        enabled = dl?.running != true && !uninstalling,
                        onClick = {
                            confirm("确认卸载「漫画分格模型」并释放 ${DownloadManager.formatBytes(fsState.installedBytes)}？") {
                                uninstalling = true
                                scope.launch {
                                    try {
                                        val res = LocalOcrPluginManager.uninstallPack(LocalOcrPackId.PANEL_DETECTOR)
                                        refreshTick++
                                        onStorageChanged()
                                        res.fold(
                                            onSuccess = { freed ->
                                                say("已卸载分镜模型（释放 ${DownloadManager.formatBytes(freed)}）", false)
                                            },
                                            onFailure = { err ->
                                                say("卸载失败：${err.message}", true)
                                            },
                                        )
                                    } finally {
                                        uninstalling = false
                                    }
                                }
                            }
                        },
                    ) {
                        MixText(
                            if (uninstalling) "卸载中…" else "卸载",
                            fontSize = 12.sp,
                        )
                    }
                } else {
                    if (dl?.running == true) {
                        SettingsButton(
                            danger = true,
                            onClick = { LocalOcrPluginManager.cancelDownloadPack(LocalOcrPackId.PANEL_DETECTOR) },
                        ) {
                            MixText("取消", fontSize = 12.sp)
                        }
                    } else {
                        SettingsButton(
                            primary = true,
                            onClick = {
                                LocalOcrPluginManager.startDownloadPack(
                                    packId = LocalOcrPackId.PANEL_DETECTOR,
                                    mirror = ocrSettings.mirrorMode,
                                    onFinished = { res ->
                                        refreshTick++
                                        onStorageChanged()
                                        res.fold(
                                            onSuccess = { say("AI 分镜模型下载完成", false) },
                                            onFailure = { err ->
                                                if (err !is kotlinx.coroutines.CancellationException) {
                                                    say("下载失败：${err.message}", true)
                                                }
                                            },
                                        )
                                    },
                                )
                            },
                        ) {
                            MixText("下载", fontSize = 12.sp)
                        }
                    }
                }
            }
            if (dl != null && (dl.running || dl.error != null)) {
                if (dl.running) {
                    val p = dl.progress
                    if (p != null) {
                        LinearProgressIndicator(
                            progress = { p },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                            color = Tokens.Color.Indicator,
                            trackColor = Tokens.Color.BgSunken,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(999.dp)),
                            color = Tokens.Color.Indicator,
                            trackColor = Tokens.Color.BgSunken,
                        )
                    }
                }
                val statusLine = dl.error?.let { "下载失败：$it" }
                    ?: dl.statusText.takeIf { it.isNotBlank() }
                if (statusLine != null) {
                    MixText(
                        statusLine,
                        color = if (dl.error != null) Tokens.Color.Danger else Tokens.Color.TextSecondary,
                        fontSize = 11.5.sp,
                    )
                }
            }
        }
    }
}
