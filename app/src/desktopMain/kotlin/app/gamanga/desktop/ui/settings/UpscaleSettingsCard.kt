package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.upscale.MangaUpscalePluginCatalog
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.core.upscale.MangaUpscaleService
import app.gamanga.desktop.core.upscale.MangaUpscaleStore
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.core.upscale.UpscaleSettings
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 漫画超分辨率（2 档 2× ONNX DirectML/CPU 模型）可折叠设置与模型管理卡片。
 * 复用进程内 Rust ONNX Runtime 底座，提供轻量（ArtCNN）与高精度（Real-CUGAN）自由切换。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UpscaleSettingsCard(
    repository: LibraryRepository,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val settings by MangaUpscaleStore.settings.collectAsState()
    val downloadStates by MangaUpscalePluginManager.downloads.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }

    val downloadStateKey = remember(downloadStates) {
        downloadStates.mapValues { it.value.running to it.value.error }
    }
    data class UpscaleFsState(
        val runtimeReady: Boolean = false,
        val installedByModel: Map<UpscaleModelId, Boolean> = emptyMap(),
        val installedBytesByModel: Map<UpscaleModelId, Long> = emptyMap(),
        val cpuSafeMode: Boolean = false,
    )
    val fsState by produceState(
        initialValue = UpscaleFsState(),
        refreshTick,
        downloadStateKey,
        settings.gpuAcceleration,
    ) {
        value = withContext(Dispatchers.IO) {
            val bytesMap = UpscaleModelId.entries.associateWith { MangaUpscalePluginManager.installedBytes(it) }
            UpscaleFsState(
                runtimeReady = MangaUpscalePluginManager.isRuntimeReady(),
                installedByModel = bytesMap.mapValues { it.value > 0L },
                installedBytesByModel = bytesMap,
                cpuSafeMode = LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
            )
        }
    }
    val runtimeReady = fsState.runtimeReady
    val installedByModel = fsState.installedByModel
    val anyModelInstalled = installedByModel.values.any { it }
    val cpuSafeMode = fsState.cpuSafeMode

    fun updateSettings(next: UpscaleSettings, toast: String? = null) {
        MangaUpscaleStore.save(next, repository)
        if (!next.pluginEnabled || !next.enabled) {
            MangaUpscaleService.cancelOtherModels(null)
            MangaUpscaleService.clearCache()
        }
        if (toast != null) say(toast, false)
    }

    val summaryText = when {
        settings.pluginEnabled && settings.enabled ->
            "阅读器已开启 · ${settings.model.shortLabel} · ${if (settings.gpuAcceleration && !cpuSafeMode) "DirectML GPU" else "CPU 模式"}"
        settings.pluginEnabled ->
            "总开关已开启（阅读器默认关闭，按需在 AI 面板启用）"
        !runtimeReady -> "未启用（需先就绪 ONNX 推理底座）"
        !anyModelInstalled -> "未启用（请展开下载超分模型）"
        else -> "未启用"
    }

    SettingsCollapsibleCard(
        title = "超分辨率",
        cardKey = "plugin.upscale",
        summary = summaryText,
        statusColor = when {
            settings.pluginEnabled && cpuSafeMode -> Tokens.Color.Warning
            settings.pluginEnabled -> Tokens.Color.Success
            else -> Tokens.Color.TextTertiary
        },
        defaultExpanded = settings.pluginEnabled,
        headerTrailing = {
            SettingsSwitch(
                checked = settings.pluginEnabled,
                enabled = (runtimeReady && anyModelInstalled) || settings.pluginEnabled,
                onCheckedChange = { checked ->
                    val activeModel = when {
                        installedByModel[settings.model] == true -> settings.model
                        else -> UpscaleModelId.entries.firstOrNull { installedByModel[it] == true } ?: settings.model
                    }
                    updateSettings(
                        settings.copy(
                            pluginEnabled = checked,
                            enabled = if (checked) settings.enabled else false,
                            model = activeModel,
                        ),
                        if (checked) "已开启超分辨率总开关（可在阅读器 AI 面板按需启用）" else "已关闭超分辨率总开关",
                    )
                },
            )
        },
    ) {
        SettingsRow(
            title = "当前使用模型",
            help = "ArtCNN 2× 极轻适合核显；Real-CUGAN 2× 精度更高适合独显。阅读器 AI 面板也能随时切换。",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                UpscaleModelId.entries.forEach { model ->
                    val installed = installedByModel[model] == true
                    SettingsSegmented(
                        label = if (installed) model.label else "${model.label}（未下载）",
                        selected = settings.model == model,
                        onClick = {
                            if (!installed) {
                                say("请先在下方下载「${model.label}」模型", true)
                            } else {
                                updateSettings(settings.copy(model = model), "已切换超分模型：${model.label}")
                            }
                        },
                    )
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "硬件加速（DirectML GPU）",
            desc = if (cpuSafeMode) "已触发闪退保护，当前处于 CPU 兼容模式" else null,
            help = if (cpuSafeMode) {
                "上次 GPU 推理异常中断，已自动回退 CPU；更新显卡驱动后重新开关即可恢复。"
            } else {
                "优先用显卡加速，不可用时自动回退 CPU。"
            },
        ) {
            SettingsSwitch(
                checked = settings.gpuAcceleration,
                onCheckedChange = { checked ->
                    if (checked) {
                        LocalOcrNativeBridge.gpuSentinel.resetSafeMode()
                        refreshTick++
                    }
                    updateSettings(settings.copy(gpuAcceleration = checked))
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "模型下载",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PluginDownloadMirror.entries.forEach { mirror ->
                    SettingsSegmented(
                        label = mirror.label,
                        selected = settings.downloadMirror == mirror,
                        onClick = { updateSettings(settings.copy(downloadMirror = mirror)) },
                    )
                }
            }
        }

        MangaUpscalePluginCatalog.specs.forEach { spec ->
            val installed = installedByModel[spec.id] == true
            val dl = downloadStates[spec.id]
            val busy = dl?.running == true
            SettingsDivider()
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
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        Modifier.weight(1f).padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MixText(spec.title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Tokens.Color.BgSunken)
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                MixText(
                                    "${spec.badge} · ${spec.approxSizeLabel}",
                                    color = Tokens.Color.TextSecondary,
                                    fontSize = 10.5.sp,
                                )
                            }
                            if (installed) {
                                MixText(
                                    "已安装 (${DownloadManager.formatBytes(fsState.installedBytesByModel[spec.id] ?: 0L)})",
                                    color = Tokens.Color.AccentText,
                                    fontSize = 11.sp,
                                )
                            }
                        }
                        MixText(spec.description, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (installed) {
                            SettingsButton(
                                danger = true,
                                enabled = !busy,
                                onClick = {
                                    confirm("卸载「${spec.title}」模型文件？") {
                                        scope.launch {
                                            val res = MangaUpscalePluginManager.uninstallModel(spec.id)
                                            refreshTick++
                                            res.onSuccess { freed ->
                                                if (settings.model == spec.id) {
                                                    val fallback = UpscaleModelId.entries.firstOrNull {
                                                        it != spec.id && MangaUpscalePluginManager.isModelInstalled(it)
                                                    }
                                                    updateSettings(
                                                        if (fallback != null) settings.copy(model = fallback)
                                                        else settings.copy(enabled = false),
                                                    )
                                                }
                                                say("已卸载 ${spec.title}（释放 ${DownloadManager.formatBytes(freed)}）", false)
                                            }.onFailure { err ->
                                                say("卸载失败：${err.message}", true)
                                            }
                                        }
                                    }
                                },
                            ) {
                                MixText("卸载", color = Tokens.Color.Danger, fontSize = 12.sp)
                            }
                        } else {
                            SettingsButton(
                                primary = true,
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        val res = MangaUpscalePluginManager.downloadModel(
                                            modelId = spec.id,
                                            mirror = settings.downloadMirror,
                                        )
                                        refreshTick++
                                        res.onSuccess {
                                            say("已下载 ${spec.title}", false)
                                        }.onFailure { err ->
                                            say("下载失败：${err.message}", true)
                                        }
                                    }
                                },
                            ) {
                                MixText(
                                    if (busy) "下载中…" else "下载",
                                    color = Tokens.Color.OnAccent,
                                    fontSize = 12.sp,
                                )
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
                        MixText(dl.statusText, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
                    } else if (dl.error != null) {
                        MixText("错误：${dl.error}", color = Tokens.Color.Danger, fontSize = 11.5.sp)
                    }
                }
            }
        }
    }
}
