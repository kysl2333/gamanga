package app.gamanga.desktop.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.core.translate.LocalOcrPackCategory
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.LocalOcrSettings
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.core.translate.OcrDetectorTier
import app.gamanga.desktop.core.translate.OcrRecognizerTier
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.AppCompactDropdown
import app.gamanga.desktop.ui.AppDropdownOption
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.launch

/**
 * 本地 OCR 与智能擦除（进程内 ONNX 引擎）可折叠设置与扩展包管理卡片。
 *
 * CONSTRAINT: 仅在 AI 翻译 API 已配置就绪且阅读器打开 AI 翻译时按需加载推理；
 * 重新开启 GPU 加速时必须同步调用 [LocalOcrNativeBridge.gpuSentinel.resetSafeMode]，避免滞留在 CPU 安全模式。
 */
@Composable
internal fun LocalOcrSettingsCard(
    repository: LibraryRepository,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ocrSettings by LocalOcrStore.settings.collectAsState()
    val aiSettings by AiTranslateStore.settings.collectAsState()
    val downloadStates by LocalOcrPluginManager.downloads.collectAsState()
    var refreshTick by remember { mutableIntStateOf(0) }
    var modelsExpanded by remember { mutableStateOf(false) }

    val downloadStateKey = remember(downloadStates) {
        downloadStates.mapValues { it.value.running to it.value.error }
    }
    val baseReady = remember(refreshTick, downloadStateKey) { LocalOcrPluginManager.isBaseReady() }
    val baseInstalledCount = remember(refreshTick, downloadStateKey) {
        LocalOcrPluginCatalog.packs.count { it.requiredForBase && LocalOcrPluginManager.isPackInstalled(it.id) }
    }
    val baseTotalCount = remember { LocalOcrPluginCatalog.packs.count { it.requiredForBase } }
    val balancedDetectorInstalled = remember(refreshTick, downloadStateKey) {
        LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.DETECTOR_BALANCED)
    }
    val fastDetectorInstalled = remember(refreshTick, downloadStateKey) {
        LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.DETECTOR_FAST)
    }
    val inpaintInstalled = remember(refreshTick, downloadStateKey) {
        LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8)
    }
    val cpuSafeMode = remember(refreshTick, ocrSettings.gpuAcceleration) {
        LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode()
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
        !aiSettings.isReady -> "未启用（需先配置 AI 翻译）"
        !baseReady -> "未启用（基础包 $baseInstalledCount/$baseTotalCount）"
        else -> "未启用"
    }

    SettingsCollapsibleCard(
        title = "本地 OCR",
        cardKey = "plugin.local_ocr",
        summary = summaryText,
        help = "完整版首次安装默认开启（轻量版未装扩展包时默认关闭）。使用进程内 Rust ONNX 引擎本地识别气泡文字，仅将文字发送给翻译模型；阅读器打开 AI 工具时按需热加载，关闭即释放。",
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
        SettingsRow(
            title = "智能背景擦除（LaMa FP16 GPU）",
            desc = if (!inpaintInstalled) {
                "高内存消耗 · 需在下方下载约 107 MB DirectML GPU 扩展包"
            } else {
                "高内存消耗：约额外占用 400–700 MB 内存（DirectML GPU 加速）"
            },
            help = "默认关闭。纯白气泡保持 0ms 纯色填充；遇到网点底或彩漫压图字时调用 LaMa FP16 模型在显卡上修复背景。注意：该模型较吃内存，低配或内存紧张设备建议关闭。",
        ) {
            SettingsSwitch(
                checked = ocrSettings.inpaintEnabled && inpaintInstalled,
                enabled = inpaintInstalled,
                onCheckedChange = { checked ->
                    updateOcr(ocrSettings.copy(inpaintEnabled = checked))
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "硬件加速（DirectML GPU）",
            desc = if (cpuSafeMode) "已触发闪退保护，当前处于 CPU 兼容模式" else null,
            help = if (cpuSafeMode) {
                "默认开启。上次 GPU 推理异常中断，已自动切入 CPU 兼容模式；更新显卡驱动后重新开关此项即可清除保护并恢复 GPU 加速。"
            } else {
                "默认开启。可用时使用 Windows DirectML GPU 加速（支持 N/A/I 显卡）；不可用时自动回退 CPU。"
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
        SettingsDivider()
        SettingsRow(
            title = "气泡检测模型",
            help = "GPU 推荐版（43.8 MB）原生支持 DirectML 全显卡加速；CPU 轻量版（11.1 MB）仅在关闭 GPU 加速或未下载 GPU 版时使用。",
        ) {
            AppCompactDropdown(
                selectedLabel = ocrSettings.detectorTier.shortLabel,
                options = OcrDetectorTier.entries.map { tier ->
                    val available = when (tier) {
                        OcrDetectorTier.BALANCED_INT8 -> balancedDetectorInstalled
                        OcrDetectorTier.FAST_INT8 -> fastDetectorInstalled
                    }
                    AppDropdownOption(
                        label = if (available) tier.label else "${tier.label}（未下载）",
                        selected = ocrSettings.detectorTier == tier,
                        onSelect = {
                            if (!available) {
                                val packTitle = LocalOcrPluginCatalog.specOf(tier.packId).title
                                say("请先展开下方「模型与扩展包管理」下载「$packTitle」", true)
                            } else {
                                updateOcr(ocrSettings.copy(detectorTier = tier))
                            }
                        },
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "文字识别引擎",
            help = "当前使用 PP-OCRv6 小型（中英日 50 语，魔搭直连）。",
        ) {
            AppCompactDropdown(
                selectedLabel = effectiveRecognizerTier.shortLabel,
                options = OcrRecognizerTier.selectableEntries.map { tier ->
                    AppDropdownOption(
                        label = tier.label,
                        selected = effectiveRecognizerTier == tier,
                        onSelect = { updateOcr(ocrSettings.copy(recognizerTier = tier)) },
                    )
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "模型下载",
            help = "默认优先魔搭 ModelScope / hf-mirror 国内免费高速镜像，失败自动回退官方源。",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppCompactDropdown(
                    selectedLabel = ocrSettings.mirrorMode.shortLabel,
                    options = PluginDownloadMirror.entries.map { m ->
                        AppDropdownOption(
                            label = m.label,
                            selected = ocrSettings.mirrorMode == m,
                            onSelect = { updateOcr(ocrSettings.copy(mirrorMode = m)) },
                        )
                    },
                )
                SettingsTextButton(onClick = { refreshTick++ }) {
                    MixText("刷新状态", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "模型与扩展包管理",
            desc = "基础包 $baseInstalledCount/$baseTotalCount · 扩展包按需下载或卸载",
            help = "展开后按「推理底座 / OCR / 漫画气泡检测 / 智能背景擦除」分类管理全部本地组件与扩展包。",
        ) {
            SettingsButton(
                primary = !baseReady && !modelsExpanded,
                onClick = { modelsExpanded = !modelsExpanded },
            ) {
                MixText(
                    if (modelsExpanded) "收起管理 ▴" else "展开管理 ▾",
                    color = if (!baseReady && !modelsExpanded) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
                    fontSize = 12.sp,
                )
            }
        }

        AnimatedVisibility(visible = modelsExpanded) {
            Column(Modifier.fillMaxWidth()) {
                val grouped = remember {
                    LocalOcrPackCategory.entries.mapNotNull { cat ->
                        val items = LocalOcrPluginCatalog.packs.filter { it.category == cat }
                        if (items.isEmpty()) null else cat to items
                    }
                }
                grouped.forEachIndexed { groupIdx, (category, specs) ->
                    // 类别之间使用粗分段条 + 分组标头清晰区隔
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(if (groupIdx == 0) 2.dp else 4.dp)
                            .background(Tokens.Color.BgSunken),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(Tokens.Color.BgSunken.copy(alpha = 0.45f))
                            .padding(horizontal = 18.dp, vertical = 6.dp),
                    ) {
                        MixText(
                            category.label,
                            color = Tokens.Color.TextSecondary,
                            fontSize = 11.sp,
                            style = TextStyle(fontWeight = FontWeight.SemiBold),
                        )
                    }
                    specs.forEachIndexed { itemIdx, spec ->
                        if (itemIdx > 0) SettingsDivider()
                        val installed = remember(refreshTick, downloadStateKey) {
                            LocalOcrPluginManager.isPackInstalled(spec.id)
                        }
                        val installedBytes = remember(refreshTick, downloadStateKey) {
                            LocalOcrPluginManager.installedBytes(spec.id)
                        }
                        val dl = downloadStates[spec.id]
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        MixText(spec.title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
                                        SettingsHelpTip(spec.description)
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
                                                "已就绪 (${DownloadManager.formatBytes(installedBytes)})",
                                                color = Tokens.Color.AccentText,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                    val statusLine = dl?.error?.let { "下载失败：$it" }
                                        ?: dl?.statusText?.takeIf { dl.running && it.isNotBlank() }
                                    if (statusLine != null) {
                                        MixText(
                                            statusLine,
                                            color = if (dl?.error != null) Tokens.Color.Danger else Tokens.Color.TextSecondary,
                                            fontSize = 11.5.sp,
                                        )
                                    }
                                }
                                if (installed) {
                                    SettingsButton(
                                        danger = true,
                                        enabled = dl?.running != true,
                                        onClick = {
                                            confirm("确认移除「${spec.title}」（约 ${DownloadManager.formatBytes(installedBytes)}）？") {
                                                scope.launch {
                                                    val res = LocalOcrPluginManager.uninstallPack(spec.id)
                                                    refreshTick++
                                                    res.fold(
                                                        onSuccess = { freed ->
                                                            say("已移除 ${spec.title}（释放 ${DownloadManager.formatBytes(freed)}）", false)
                                                        },
                                                        onFailure = { err ->
                                                            say("移除失败：${err.message}", true)
                                                        },
                                                    )
                                                }
                                            }
                                        },
                                    ) {
                                        MixText("卸载", color = Tokens.Color.Danger, fontSize = 12.sp)
                                    }
                                } else if (spec.localBuildOnly) {
                                    SettingsButton(
                                        onClick = {
                                            val binDir = LocalOcrPluginManager.workerExecutable().parentFile
                                            runCatching {
                                                binDir?.mkdirs()
                                                if (binDir != null) ProcessBuilder("explorer.exe", binDir.absolutePath).start()
                                            }
                                            say("已打开引擎目录，放入核心库后点「刷新状态」", false)
                                        },
                                    ) {
                                        MixText("打开引擎目录", fontSize = 12.sp)
                                    }
                                } else {
                                    SettingsButton(
                                        primary = spec.requiredForBase,
                                        enabled = dl?.running != true,
                                        onClick = {
                                            scope.launch {
                                                val res = LocalOcrPluginManager.downloadPack(spec.id, ocrSettings.mirrorMode)
                                                refreshTick++
                                                res.fold(
                                                    onSuccess = { say("「${spec.title}」下载完成", false) },
                                                    onFailure = { err -> say("下载失败：${err.message}", true) },
                                                )
                                            }
                                        },
                                    ) {
                                        MixText(
                                            if (dl?.running == true) "下载中…" else "下载",
                                            color = if (spec.requiredForBase) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
                                            fontSize = 12.sp,
                                        )
                                    }
                                }
                            }
                            if (dl?.running == true) {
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
                        }
                    }
                }
            }
        }
    }
}
