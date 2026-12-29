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
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.LocalOcrSettings
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.core.translate.OcrDetectorTier
import app.gamanga.desktop.core.translate.OcrRecognizerTier
import app.gamanga.desktop.core.translate.PackDownloadState
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.AppCompactDropdown
import app.gamanga.desktop.ui.AppDropdownOption
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 本地 OCR 与智能擦除卡片：
 * 一键安装基础识别包，一级展示气泡检测模型、文字识别引擎、智能背景擦除与硬件加速。
 *
 * CONSTRAINT: 仅在 AI 翻译 API 已配置就绪且阅读器打开 AI 翻译时按需加载推理；
 * 重新开启 GPU 加速时必须同步调用 [LocalOcrNativeBridge.gpuSentinel.resetSafeMode]，避免滞留在 CPU 安全模式。
 */
@Composable
internal fun LocalOcrSettingsCard(
    repository: LibraryRepository,
    storageVersion: Int = 0,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
    onOpenComponents: () -> Unit = {},
    onStorageChanged: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val ocrSettings by LocalOcrStore.settings.collectAsState()
    val aiSettings by AiTranslateStore.settings.collectAsState()
    val downloadStates by LocalOcrPluginManager.downloads.collectAsState()
    val baseBundleRunning by LocalOcrPluginManager.baseBundleRunning.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var uninstallingInpaint by remember { mutableStateOf(false) }

    val downloadStateKey = remember(downloadStates) {
        downloadStates.mapValues { it.value.running to it.value.error }
    }
    data class OcrFsState(
        val runtimeReady: Boolean = false,
        val baseReady: Boolean = false,
        val missingBaseBytes: Long = 0L,
        val balancedDetectorInstalled: Boolean = false,
        val fastDetectorInstalled: Boolean = false,
        val inpaintInstalled: Boolean = false,
        val inpaintBytes: Long = 0L,
        val cpuSafeMode: Boolean = false,
    )
    val fsState by produceState(
        initialValue = OcrFsState(),
        refreshTick,
        storageVersion,
        downloadStateKey,
        ocrSettings.gpuAcceleration,
    ) {
        value = withContext(Dispatchers.IO) {
            val missingPacks = LocalOcrPluginManager.missingDownloadableBasePacks()
            val missingBytes = missingPacks.sumOf { id ->
                LocalOcrPluginCatalog.specOf(id).files.sumOf { it.approxBytes }
            }
            OcrFsState(
                runtimeReady = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME),
                baseReady = LocalOcrPluginManager.isBaseReady(),
                missingBaseBytes = missingBytes,
                balancedDetectorInstalled = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.DETECTOR_BALANCED),
                fastDetectorInstalled = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.DETECTOR_FAST),
                inpaintInstalled = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8),
                inpaintBytes = LocalOcrPluginManager.installedBytes(LocalOcrPackId.INPAINT_LAMA_INT8),
                cpuSafeMode = LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
            )
        }
    }
    val runtimeReady = fsState.runtimeReady
    val baseReady = fsState.baseReady
    val balancedDetectorInstalled = fsState.balancedDetectorInstalled
    val fastDetectorInstalled = fsState.fastDetectorInstalled
    val inpaintInstalled = fsState.inpaintInstalled
    val cpuSafeMode = fsState.cpuSafeMode

    val ppocrDl = downloadStates[LocalOcrPackId.PPOCR_V6_SMALL]?.takeIf { it.running || it.error != null }
    val balancedDetectorDl: PackDownloadState? = downloadStates[LocalOcrPackId.DETECTOR_BALANCED]
    val activeBaseDl: PackDownloadState? =
        if (baseBundleRunning || ppocrDl != null) {
            balancedDetectorDl?.takeIf { it.running || it.error != null } ?: ppocrDl
        } else {
            null
        }
    val inpaintDl: PackDownloadState? = downloadStates[LocalOcrPackId.INPAINT_LAMA_INT8]
    val fastDetectorDl: PackDownloadState? = downloadStates[LocalOcrPackId.DETECTOR_FAST]

    fun downloadDetector(packId: LocalOcrPackId, successMsg: String) {
        LocalOcrPluginManager.startDownloadPack(
            packId = packId,
            mirror = ocrSettings.mirrorMode,
            onFinished = { res ->
                refreshTick++
                onStorageChanged()
                res.fold(
                    onSuccess = { say(successMsg, false) },
                    onFailure = { err ->
                        if (err !is kotlinx.coroutines.CancellationException) {
                            say("下载失败：${err.message}", true)
                        }
                    },
                )
            },
        )
    }

    fun updateOcr(next: LocalOcrSettings, toast: String? = null) {
        LocalOcrStore.save(next, repository)
        if (!next.enabled) {
            LocalOcrClient.shutdown()
        }
        if (toast != null) say(toast, false)
    }

    val effectiveRecognizerTier = OcrRecognizerTier.normalizeImplemented(ocrSettings.recognizerTier)

    val summaryText = when {
        ocrSettings.enabled -> "${ocrSettings.detectorTier.shortLabel} · ${effectiveRecognizerTier.shortLabel}"
        !aiSettings.isReady -> "未启用 · 需先配置 AI 翻译"
        !runtimeReady -> "未启用 · 缺少推理底座"
        !baseReady -> "未启用 · 请一键安装基础识别包"
        else -> "未启用"
    }

    SettingsCollapsibleCard(
        title = "本地 OCR",
        cardKey = "plugin.local_ocr",
        summary = summaryText,
        help = "本地识别气泡文字再发给翻译模型，阅读器打开 AI 工具时按需加载，关闭即释放。",
        statusColor = when {
            ocrSettings.enabled && cpuSafeMode -> Tokens.Color.Warning
            ocrSettings.enabled -> Tokens.Color.Success
            else -> Tokens.Color.TextTertiary
        },
        defaultExpanded = ocrSettings.enabled,
        headerTrailing = {
            SettingsSwitch(
                checked = ocrSettings.enabled,
                enabled = aiSettings.isReady && (baseReady || ocrSettings.enabled),
                onCheckedChange = { checked ->
                    updateOcr(
                        ocrSettings.copy(enabled = checked),
                        if (checked) "已启用本地 OCR 协同翻译" else "已关闭本地 OCR（恢复云端直连识图）",
                    )
                },
            )
        },
    ) {
        Column(Modifier.fillMaxWidth()) {
            SettingsRow(
                title = "基础识别包",
                desc = when {
                    baseReady -> "漫画气泡检测 + PP-OCRv6 多语识别"
                    !runtimeReady -> "缺少本地 AI 推理底座，完整版自带或可在管理扩展组件中投放核心库"
                    else -> "漫画气泡检测 + PP-OCRv6 多语识别 · 约 ${DownloadManager.formatBytes(fsState.missingBaseBytes.coerceAtLeast(74L * 1024 * 1024))}"
                },
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    when {
                        baseReady -> {
                            MixText("已就绪", color = Tokens.Color.AccentText, fontSize = 12.sp)
                        }
                        !runtimeReady -> {
                            SettingsButton(onClick = onOpenComponents) {
                                MixText("管理组件", fontSize = 12.sp)
                            }
                        }
                        else -> {
                            if (baseBundleRunning || activeBaseDl?.running == true) {
                                SettingsButton(
                                    danger = true,
                                    onClick = { LocalOcrPluginManager.cancelBaseBundleDownload() },
                                ) {
                                    MixText("取消", fontSize = 12.sp)
                                }
                            } else {
                                SettingsButton(
                                    primary = true,
                                    onClick = {
                                        LocalOcrPluginManager.startDownloadBaseBundle(
                                            mirror = ocrSettings.mirrorMode,
                                            onFinished = { res ->
                                                refreshTick++
                                                onStorageChanged()
                                                res.fold(
                                                    onSuccess = { say("本地 OCR 基础包安装完成", false) },
                                                    onFailure = { err ->
                                                        if (err !is kotlinx.coroutines.CancellationException) {
                                                            say("安装失败：${err.message}", true)
                                                        }
                                                    },
                                                )
                                            },
                                        )
                                    },
                                ) {
                                    MixText("一键安装基础包", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
            if (activeBaseDl != null && (activeBaseDl.running || activeBaseDl.error != null)) {
                DownloadProgressBlock(activeBaseDl)
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "气泡检测模型",
            desc = when (ocrSettings.detectorTier) {
                OcrDetectorTier.BALANCED_INT8 -> "RT-DETR v2 · 约 43.8 MB · 支持全显卡加速"
                OcrDetectorTier.FAST_INT8 -> "RT-DETR v2 精简版 · 约 11.1 MB · 仅 CPU 推理"
            },
            help = "GPU 推荐版支持全显卡加速；CPU 轻量版仅 11.1 MB，适合未开启硬件加速时使用。",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!balancedDetectorInstalled && runtimeReady) {
                    if (balancedDetectorDl?.running == true) {
                        SettingsButton(
                            danger = true,
                            onClick = { LocalOcrPluginManager.cancelDownloadPack(LocalOcrPackId.DETECTOR_BALANCED) },
                        ) {
                            MixText("取消", fontSize = 12.sp)
                        }
                    } else {
                        SettingsButton(
                            primary = true,
                            enabled = !baseBundleRunning,
                            onClick = { downloadDetector(LocalOcrPackId.DETECTOR_BALANCED, "GPU 推荐检测模型下载完成") },
                        ) {
                            MixText("下载 GPU 推荐版", fontSize = 12.sp)
                        }
                    }
                }
                if (!fastDetectorInstalled && runtimeReady) {
                    if (fastDetectorDl?.running == true) {
                        SettingsButton(
                            danger = true,
                            onClick = { LocalOcrPluginManager.cancelDownloadPack(LocalOcrPackId.DETECTOR_FAST) },
                        ) {
                            MixText("取消", fontSize = 12.sp)
                        }
                    } else {
                        SettingsButton(
                            enabled = !baseBundleRunning,
                            onClick = { downloadDetector(LocalOcrPackId.DETECTOR_FAST, "CPU 轻量检测模型下载完成") },
                        ) {
                            MixText("下载 CPU 轻量版", fontSize = 12.sp)
                        }
                    }
                }
                AppCompactDropdown(
                    selectedLabel = ocrSettings.detectorTier.shortLabel,
                    options = OcrDetectorTier.entries.map { tier ->
                        val available = when (tier) {
                            OcrDetectorTier.BALANCED_INT8 -> balancedDetectorInstalled
                            OcrDetectorTier.FAST_INT8 -> fastDetectorInstalled
                        }
                        AppDropdownOption(
                            label = if (available) tier.shortLabel else "${tier.shortLabel} · 未下载",
                            selected = ocrSettings.detectorTier == tier,
                            onSelect = {
                                if (!available) {
                                    say("请先下载「${tier.shortLabel}」后再切换", true)
                                } else {
                                    updateOcr(ocrSettings.copy(detectorTier = tier))
                                }
                            },
                        )
                    },
                )
            }
        }
        if (!baseBundleRunning && ppocrDl == null && balancedDetectorDl != null && (balancedDetectorDl.running || balancedDetectorDl.error != null)) {
            DownloadProgressBlock(balancedDetectorDl)
        }
        if (fastDetectorDl != null && (fastDetectorDl.running || fastDetectorDl.error != null)) {
            DownloadProgressBlock(fastDetectorDl)
        }

        SettingsDivider()
        SettingsRow(
            title = "文字识别引擎",
            desc = "PP-OCRv6 小型 · 约 30 MB · 支持中、日、英等多语识别",
        ) {
            AppCompactDropdown(
                selectedLabel = effectiveRecognizerTier.shortLabel,
                options = OcrRecognizerTier.selectableEntries.map { tier ->
                    AppDropdownOption(
                        label = tier.shortLabel,
                        selected = effectiveRecognizerTier == tier,
                        onSelect = { updateOcr(ocrSettings.copy(recognizerTier = tier)) },
                    )
                },
            )
        }

        SettingsDivider()
        Column(Modifier.fillMaxWidth()) {
            SettingsRow(
                title = "智能背景擦除",
                desc = if (!inpaintInstalled) {
                    "LaMa FP16 · 约 107 MB · 显卡修复网点与彩漫压字背景，内存占用较高"
                } else {
                    "LaMa FP16 · 已安装 ${DownloadManager.formatBytes(fsState.inpaintBytes)} · 约额外占用 400–700 MB 内存"
                },
                help = "纯白气泡默认直接填色；开启后遇到网点底或彩漫压字会用显卡修复背景，内存紧张设备建议关闭。",
            ) {
                if (inpaintInstalled) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        SettingsButton(
                            danger = true,
                            enabled = !uninstallingInpaint && inpaintDl?.running != true,
                            onClick = {
                                confirm("确认卸载「智能背景擦除」模型并释放磁盘空间？") {
                                    if (uninstallingInpaint) return@confirm
                                    uninstallingInpaint = true
                                    scope.launch {
                                        try {
                                            val res = withContext(NonCancellable) {
                                                val uninstallRes = LocalOcrPluginManager.uninstallPack(LocalOcrPackId.INPAINT_LAMA_INT8)
                                                if (uninstallRes.isSuccess) {
                                                    val latest = LocalOcrStore.settings.value
                                                    if (latest.inpaintEnabled) {
                                                        LocalOcrStore.save(latest.copy(inpaintEnabled = false), repository)
                                                    }
                                                }
                                                uninstallRes
                                            }
                                            refreshTick++
                                            onStorageChanged()
                                            res.fold(
                                                onSuccess = { freed ->
                                                    say("已卸载智能背景擦除模型，释放 ${DownloadManager.formatBytes(freed)}", false)
                                                },
                                                onFailure = { err -> say("卸载失败：${err.message}", true) },
                                            )
                                        } finally {
                                            uninstallingInpaint = false
                                        }
                                    }
                                }
                            },
                        ) {
                            MixText(
                                if (uninstallingInpaint) "卸载中…" else "卸载",
                                fontSize = 12.sp,
                            )
                        }
                        SettingsSwitch(
                            checked = ocrSettings.inpaintEnabled,
                            enabled = !uninstallingInpaint,
                            onCheckedChange = { checked ->
                                updateOcr(ocrSettings.copy(inpaintEnabled = checked))
                            },
                        )
                    }
                } else if (!runtimeReady) {
                    SettingsButton(onClick = onOpenComponents) {
                        MixText("需推理底座", fontSize = 12.sp)
                    }
                } else {
                    if (inpaintDl?.running == true) {
                        SettingsButton(
                            danger = true,
                            onClick = { LocalOcrPluginManager.cancelDownloadPack(LocalOcrPackId.INPAINT_LAMA_INT8) },
                        ) {
                            MixText("取消", fontSize = 12.sp)
                        }
                    } else {
                        SettingsButton(
                            primary = true,
                            onClick = {
                                LocalOcrPluginManager.startDownloadPack(
                                    packId = LocalOcrPackId.INPAINT_LAMA_INT8,
                                    mirror = ocrSettings.mirrorMode,
                                    onFinished = { res ->
                                        refreshTick++
                                        onStorageChanged()
                                        res.fold(
                                            onSuccess = { say("智能背景擦除模型下载完成", false) },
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
            if (inpaintDl != null && (inpaintDl.running || inpaintDl.error != null)) {
                DownloadProgressBlock(inpaintDl)
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "硬件加速",
            desc = if (cpuSafeMode) "已触发闪退保护，当前处于 CPU 兼容模式" else "DirectML GPU 加速",
            help = if (cpuSafeMode) {
                "上次 GPU 推理异常中断，已自动回退 CPU；更新显卡驱动后重新开关即可恢复。"
            } else {
                "优先使用 DirectML 显卡加速，不可用时自动回退 CPU。"
            },
        ) {
            SettingsSwitch(
                checked = ocrSettings.gpuAcceleration,
                onCheckedChange = { checked ->
                    if (checked) {
                        LocalOcrNativeBridge.gpuSentinel.resetSafeMode()
                        refreshTick++
                    }
                    updateOcr(
                        ocrSettings.copy(gpuAcceleration = checked),
                        if (checked && cpuSafeMode) "已清除 GPU 保护模式，下次推理将重新尝试 DirectML" else null,
                    )
                },
            )
        }
    }
}

@Composable
private fun DownloadProgressBlock(dl: PackDownloadState) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(
                start = Tokens.Layout.SettingsCardPaddingH,
                end = Tokens.Layout.SettingsCardPaddingH,
                bottom = 10.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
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
            ?: dl.statusText.takeIf { dl.running && it.isNotBlank() }
        if (statusLine != null) {
            MixText(
                statusLine,
                color = if (dl.error != null) Tokens.Color.Danger else Tokens.Color.TextSecondary,
                fontSize = 11.5.sp,
            )
        }
    }
}
