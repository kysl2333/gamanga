package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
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
import app.gamanga.desktop.core.translate.LocalOcrClient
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
    storageVersion: Int = 0,
    downloadMirror: PluginDownloadMirror = MangaUpscaleStore.settings.value.downloadMirror,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
    onOpenComponents: () -> Unit = {},
    onStorageChanged: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val settings by MangaUpscaleStore.settings.collectAsState()
    val downloadStates by MangaUpscalePluginManager.downloads.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var uninstallingModel by remember { mutableStateOf<UpscaleModelId?>(null) }

    val downloadStateKey = remember(downloadStates) {
        downloadStates.mapValues { it.value.running to it.value.error }
    }
    data class UpscaleFsState(
        val runtimeReady: Boolean = false,
        val installedByModel: Map<UpscaleModelId, Boolean> = emptyMap(),
        val readyByModel: Map<UpscaleModelId, Boolean> = emptyMap(),
        val installedBytesByModel: Map<UpscaleModelId, Long> = emptyMap(),
        val anyModelReady: Boolean = false,
        val canDownloadVulkanStandalone: Boolean = false,
        val cpuSafeMode: Boolean = false,
        val hasHardwareGpu: Boolean = true,
    )
    val fsState by produceState(
        initialValue = UpscaleFsState(),
        refreshTick,
        storageVersion,
        downloadStateKey,
        settings.gpuAcceleration,
    ) {
        value = withContext(Dispatchers.IO) {
            val isUma = LocalOcrClient.isIntegratedGpuDetected()
            val bytesMap = UpscaleModelId.entries.associateWith { MangaUpscalePluginManager.installedBytes(it) }
            val readyMap = UpscaleModelId.entries.associateWith {
                MangaUpscalePluginManager.isModelReady(it, isIntegratedUma = isUma)
            }
            UpscaleFsState(
                runtimeReady = MangaUpscalePluginManager.isRuntimeReady(),
                installedByModel = UpscaleModelId.entries.associateWith {
                    MangaUpscalePluginManager.isModelInstalled(it, isIntegratedUma = isUma)
                },
                readyByModel = readyMap,
                installedBytesByModel = bytesMap,
                anyModelReady = readyMap.values.any { it },
                canDownloadVulkanStandalone = MangaUpscalePluginManager.shouldDownloadVulkanForHighPrecision(isIntegratedUma = isUma),
                cpuSafeMode = LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
                hasHardwareGpu = LocalOcrClient.probeHardwareGpuAvailable(),
            )
        }
    }
    val runtimeReady = fsState.runtimeReady
    val installedByModel = fsState.installedByModel
    val readyByModel = fsState.readyByModel
    val anyModelInstalled = installedByModel.values.any { it }
    val anyModelReady = fsState.anyModelReady
    val cpuSafeMode = fsState.cpuSafeMode
    val highPrecisionGpuAvailable = MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
        gpuAcceleration = settings.gpuAcceleration,
        cpuSafeMode = cpuSafeMode,
        hasHardwareGpu = fsState.hasHardwareGpu,
    )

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
            "阅读器已开启 · ${settings.model.shortLabel} · ${if (highPrecisionGpuAvailable) "GPU 加速" else "CPU 模式"}"
        settings.pluginEnabled ->
            "总开关已开启 · 阅读器内按需启用"
        !runtimeReady && !anyModelReady -> "未启用 · 需先就绪本地 AI 推理底座"
        !anyModelInstalled -> "未启用 · 请展开下载超分模型"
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
                enabled = anyModelReady || settings.pluginEnabled,
                onCheckedChange = { checked ->
                    val activeModel = when {
                        readyByModel[settings.model] == true -> settings.model
                        else -> UpscaleModelId.entries.firstOrNull { readyByModel[it] == true } ?: settings.model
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
            help = "轻量（ArtCNN 2×）适合核显与 CPU；高精度（Real-CUGAN 2×）仅在 GPU 加速下启用，应用会自动根据显卡架构与实测速度调度加速通道与预读策略，纯 CPU 模式禁用。",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                UpscaleModelId.entries.forEach { model ->
                    val installed = installedByModel[model] == true
                    val ready = readyByModel[model] == true
                    val gpuBlocked = model.requiresGpu && !highPrecisionGpuAvailable
                    SettingsSegmented(
                        label = model.shortLabel,
                        selected = settings.model == model && !gpuBlocked,
                        onClick = {
                            if (!installed) {
                                say("请先在下方下载「${model.shortLabel}」模型", true)
                            } else if (!ready) {
                                say("请先就绪本地 AI 推理底座", true)
                            } else if (gpuBlocked) {
                                say("高精度超分仅支持 GPU 加速，纯 CPU 模式请使用「轻量」", true)
                            } else {
                                updateSettings(settings.copy(model = model), "已切换超分模型：${model.shortLabel}")
                            }
                        },
                    )
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "硬件加速",
            desc = when {
                !fsState.hasHardwareGpu -> "未检测到可用硬件显卡，高精度超分已禁用"
                cpuSafeMode -> "已触发闪退保护，当前处于 CPU 兼容模式，高精度已禁用"
                else -> "自动匹配最优 GPU 加速通道并启用独立进程防崩溃保护"
            },
            help = if (cpuSafeMode) {
                "上次 GPU 推理异常中断，已自动回退 CPU 安全模式；更新显卡驱动后重新开关即可恢复。"
            } else {
                "无需手动选择底层引擎：应用会在独立子进程内自动匹配最优 GPU 加速通道，隔离界面渲染防闪退；核显自动启用 FP16、按实测速度动态预读，并与本地翻译错峰调度防驱动重置。"
            },
        ) {
            SettingsSwitch(
                checked = settings.gpuAcceleration,
                onCheckedChange = { checked ->
                    if (checked) {
                        LocalOcrNativeBridge.gpuSentinel.resetSafeMode()
                        refreshTick++
                    }
                    val (nextSettings, toast) = if (!checked && settings.model.requiresGpu) {
                        if (installedByModel[UpscaleModelId.ARTCNN_C4F32_2X] == true) {
                            settings.copy(gpuAcceleration = false, model = UpscaleModelId.ARTCNN_C4F32_2X) to
                                "已关闭硬件加速，高精度超分不可用，已自动切换为「轻量」"
                        } else {
                            settings.copy(gpuAcceleration = false, enabled = false) to
                                "已关闭硬件加速，高精度超分不可用，已自动关闭阅读器超分"
                        }
                    } else {
                        settings.copy(gpuAcceleration = checked) to null
                    }
                    updateSettings(nextSettings, toast)
                },
            )
        }
        MangaUpscalePluginCatalog.specs.forEach { spec ->
            val installed = installedByModel[spec.id] == true
            val installedBytes = fsState.installedBytesByModel[spec.id] ?: 0L
            val hasFiles = installed || installedBytes > 0L
            val dl = downloadStates[spec.id]
            val busy = dl?.running == true
            val installedTag = when {
                installed -> "已安装 · ${DownloadManager.formatBytes(installedBytes)}"
                hasFiles -> "当前不可用 · ${DownloadManager.formatBytes(installedBytes)}"
                else -> null
            }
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
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MixText(spec.title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
                            if (installedTag != null) {
                                MixText(
                                    installedTag,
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
                        val modelBusy = busy || uninstallingModel == spec.id
                        if (hasFiles) {
                            SettingsButton(
                                danger = true,
                                enabled = !modelBusy,
                                onClick = {
                                    confirm("卸载「${spec.title}」模型文件？") {
                                        uninstallingModel = spec.id
                                        scope.launch {
                                            try {
                                                val res = MangaUpscalePluginManager.uninstallModel(spec.id)
                                                refreshTick++
                                                onStorageChanged()
                                                res.onSuccess { freed ->
                                                    val latest = MangaUpscaleStore.settings.value
                                                    if (latest.model == spec.id) {
                                                        val fallback = withContext(Dispatchers.IO) {
                                                            UpscaleModelId.entries.firstOrNull {
                                                                it != spec.id && MangaUpscalePluginManager.isModelReady(it)
                                                            }
                                                        }
                                                        updateSettings(
                                                            if (fallback != null) latest.copy(model = fallback)
                                                            else latest.copy(enabled = false),
                                                        )
                                                    }
                                                    say("已卸载 ${spec.title}（释放 ${DownloadManager.formatBytes(freed)}）", false)
                                                }.onFailure { err ->
                                                    say("卸载失败：${err.message}", true)
                                                }
                                            } finally {
                                                if (uninstallingModel == spec.id) uninstallingModel = null
                                            }
                                        }
                                    }
                                },
                            ) {
                                MixText(
                                    if (uninstallingModel == spec.id) "卸载中…" else "卸载",
                                    fontSize = 12.sp,
                                )
                            }
                        } else if (!runtimeReady && !(spec.id == UpscaleModelId.REAL_CUGAN_2X && fsState.canDownloadVulkanStandalone)) {
                            SettingsButton(
                                onClick = onOpenComponents,
                            ) {
                                MixText("需推理底座", fontSize = 12.sp)
                            }
                        } else {
                            if (busy) {
                                SettingsButton(
                                    danger = true,
                                    onClick = { MangaUpscalePluginManager.cancelDownload(spec.id) },
                                ) {
                                    MixText("取消", fontSize = 12.sp)
                                }
                            } else {
                                SettingsButton(
                                    primary = true,
                                    enabled = !modelBusy,
                                    onClick = {
                                        MangaUpscalePluginManager.startDownloadModel(
                                            modelId = spec.id,
                                            mirror = downloadMirror,
                                            onFinished = { res ->
                                                refreshTick++
                                                onStorageChanged()
                                                res.onSuccess {
                                                    say("已下载 ${spec.title}", false)
                                                }.onFailure { err ->
                                                    if (err !is kotlinx.coroutines.CancellationException) {
                                                        say("下载失败：${err.message}", true)
                                                    }
                                                }
                                            },
                                        )
                                    },
                                ) {
                                    MixText("下载", fontSize = 12.sp)
                                }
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
