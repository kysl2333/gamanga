package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginCatalog
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.core.translate.PackDownloadState
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.upscale.MangaUpscalePluginCatalog
import app.gamanga.desktop.core.upscale.MangaUpscalePluginManager
import app.gamanga.desktop.core.upscale.MangaUpscaleService
import app.gamanga.desktop.core.upscale.MangaUpscaleStore
import app.gamanga.desktop.core.upscale.RealCuganVulkanRunner
import app.gamanga.desktop.core.upscale.UpscaleModelId
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.theme.LocalReduceMotion
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import app.gamanga.desktop.ui.theme.popoverEnterMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class FastExtensionSnapshot(
    val runtimeInstalled: Boolean = false,
    val runtimeBytes: Long = 0L,
    val vulkanInstalled: Boolean = false,
    val vulkanBytes: Long = 0L,
    val isIntegratedUma: Boolean = false,
    val upscaleOnnxBytes: Map<UpscaleModelId, Long> = emptyMap(),
    val ocrPackInstalled: Map<LocalOcrPackId, Boolean> = emptyMap(),
    val ocrPackBytes: Map<LocalOcrPackId, Long> = emptyMap(),
) {
    val fastBytes: Long = runtimeBytes + vulkanBytes +
        upscaleOnnxBytes.values.sum() +
        ocrPackBytes.filterKeys { it != LocalOcrPackId.BASE_RUNTIME }.values.sum()
}

private fun readFastExtensionSnapshot(): FastExtensionSnapshot {
    val upscaleDir = MangaUpscalePluginManager.upscaleDir()
    val ocrPacks = LocalOcrPluginCatalog.packs.map { it.id }
    return FastExtensionSnapshot(
        runtimeInstalled = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME),
        runtimeBytes = LocalOcrPluginManager.installedBytes(LocalOcrPackId.BASE_RUNTIME),
        vulkanInstalled = RealCuganVulkanRunner.isInstalled(upscaleDir),
        vulkanBytes = RealCuganVulkanRunner.installedBytes(upscaleDir),
        isIntegratedUma = LocalOcrClient.isIntegratedGpuDetected(),
        upscaleOnnxBytes = UpscaleModelId.entries.associateWith {
            MangaUpscalePluginManager.installedOnnxBytes(it)
        },
        ocrPackInstalled = ocrPacks.associateWith { LocalOcrPluginManager.isPackInstalled(it) },
        ocrPackBytes = ocrPacks.associateWith { LocalOcrPluginManager.installedBytes(it) },
    )
}

/**
 * 「管理扩展组件」弹窗：集中查看、按需下载与卸载底层推理底座、超分/OCR/擦除/分镜模型与 JCEF 内核，
 * 让主设置页保持“功能优先、依赖自动托管”的简洁结构。
 */
@Composable
internal fun ExtensionComponentsDialog(
    repository: LibraryRepository,
    downloadMirror: PluginDownloadMirror = LocalOcrStore.settings.value.mirrorMode,
    confirm: (String, () -> Unit) -> Unit,
    onMutated: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val upscaleDownloads by MangaUpscalePluginManager.downloads.collectAsState()
    val ocrDownloads by LocalOcrPluginManager.downloads.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var dialogNotice by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var dialogNoticeSeq by remember { mutableIntStateOf(0) }

    // CONSTRAINT: 模态 Dialog 位于主窗口遮罩之上，弹窗内操作反馈必须渲染在弹窗内部最顶层，避免被父窗口灰色遮罩挡住。
    fun notifyInDialog(msg: String, isError: Boolean) {
        dialogNotice = msg to isError
        dialogNoticeSeq++
    }

    LaunchedEffect(dialogNoticeSeq) {
        if (dialogNotice != null) {
            delay(2600L)
            dialogNotice = null
        }
    }

    val ocrBundleRunning by LocalOcrPluginManager.baseBundleRunning.collectAsState()
    val anyDownloading = ocrBundleRunning ||
        upscaleDownloads.values.any { it.running } ||
        ocrDownloads.values.any { it.running }
    val anyBusy = busy || anyDownloading
    val downloadSnapshotKey = remember(upscaleDownloads, ocrDownloads, ocrBundleRunning) {
        Triple(
            upscaleDownloads.mapValues { it.value.running to it.value.error },
            ocrDownloads.mapValues { it.value.running to it.value.error },
            ocrBundleRunning,
        )
    }

    // CONSTRAINT: 模型、底座与 JCEF 目录统计全部在 IO 线程读取，避免弹窗首帧或重组阻塞 UI 线程；每个下载项结束均立即刷新快照。
    var fastSnapshot by remember { mutableStateOf(FastExtensionSnapshot()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            LocalOcrPluginManager.cleanupOrphanTempFiles()
            MangaUpscalePluginManager.cleanupOrphanTempFiles()
        }
    }
    LaunchedEffect(downloadSnapshotKey) {
        fastSnapshot = withContext(Dispatchers.IO) { readFastExtensionSnapshot() }
    }
    val cefInfo by produceState(
        initialValue = CefRuntime.isStarted to (CefRuntime.cachedTotalBytesOrNull() ?: 0L),
    ) {
        value = withContext(Dispatchers.IO) {
            val dir = CefRuntime.cefRootDir()
            val ready = CefRuntime.isStarted || CefRuntime.hasNativeLib(dir)
            val bytes = CefRuntime.runtimeBytes() + CefRuntime.cacheBytes()
            ready to bytes
        }
    }
    val cefInstalled = cefInfo.first
    val cefBytes = cefInfo.second
    val totalBytes = fastSnapshot.fastBytes + cefBytes

    suspend fun syncStoresAfterUninstall() {
        val (baseReady, inpaintReady, upscaleReadyMap) = withContext(Dispatchers.IO) {
            Triple(
                LocalOcrPluginManager.isBaseReady(),
                LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8),
                UpscaleModelId.entries.associateWith { MangaUpscalePluginManager.isModelReady(it) },
            )
        }
        val latestOcr = LocalOcrStore.settings.value
        val nextOcr = latestOcr.copy(
            enabled = if (!baseReady) false else latestOcr.enabled,
            inpaintEnabled = if (!inpaintReady) false else latestOcr.inpaintEnabled,
        )
        if (nextOcr != latestOcr) {
            LocalOcrStore.save(nextOcr, repository)
            if (!nextOcr.enabled) LocalOcrClient.shutdown()
        }
        val latestUpscale = MangaUpscaleStore.settings.value
        if (upscaleReadyMap[latestUpscale.model] != true) {
            val fallback = UpscaleModelId.entries.firstOrNull { upscaleReadyMap[it] == true }
            val nextUpscale = if (fallback != null) {
                latestUpscale.copy(model = fallback)
            } else {
                latestUpscale.copy(enabled = false)
            }
            if (nextUpscale != latestUpscale) {
                MangaUpscaleStore.save(nextUpscale, repository)
                if (!nextUpscale.enabled) {
                    MangaUpscaleService.cancelOtherModels(null)
                    MangaUpscaleService.clearCache()
                }
            }
        }
    }

    fun startBackgroundDownload(label: String, started: Boolean) {
        if (!started) {
            notifyInDialog("该组件已在下载中", false)
            return
        }
        notifyInDialog("已开始下载：$label（关闭弹窗不中断）", false)
    }

    val latestAnyBusy by rememberUpdatedState(anyBusy)

    fun runUninstall(label: String, action: suspend () -> Result<Long>) {
        if (anyBusy) return
        confirm("确认卸载「$label」并释放磁盘空间？") {
            if (latestAnyBusy) return@confirm
            busy = true
            scope.launch {
                try {
                    val res = action()
                    if (res.isSuccess) {
                        syncStoresAfterUninstall()
                    }
                    fastSnapshot = withContext(Dispatchers.IO) { readFastExtensionSnapshot() }
                    onMutated()
                    res.fold(
                        onSuccess = { freed ->
                            notifyInDialog("已卸载 $label · 释放 ${DownloadManager.formatBytes(freed)}", false)
                        },
                        onFailure = { err ->
                            notifyInDialog("卸载失败：${err.message}", true)
                        },
                    )
                } finally {
                    busy = false
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .widthIn(min = 540.dp, max = 660.dp)
                .heightIn(max = 700.dp)
                .popoverEnterMotion(reduced = LocalReduceMotion.current, offsetYDp = 8f)
                .clip(RoundedCornerShape(Tokens.Radius.Dialog))
                .background(Tokens.Color.PanelCanvas),
        ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MixText(
                        text = "管理扩展组件",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 15.sp,
                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    )
                    MixText(
                        text = "当前扩展总占用 ${DownloadManager.formatBytes(totalBytes)} · ${downloadMirror.shortLabel} · 关闭窗口不中断后台下载",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.5.sp,
                    )
                }
                SettingsTextButton(
                    enabled = !anyBusy,
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            val root = PluginPaths.ensureSubdirs()
                            runCatching { ProcessBuilder("explorer.exe", root.absolutePath).start() }
                        }
                    },
                ) {
                    MixText("打开目录", color = Tokens.Color.TextSecondary, fontSize = 12.sp)
                }
            }

            val listScrollState = rememberScrollState()
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(end = 10.dp)
                        .verticalScroll(listScrollState),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                ComponentGroupCard(title = "底层引擎与运行环境") {
                    ComponentItemRow(
                        title = "本地 AI 推理底座",
                        status = if (fastSnapshot.runtimeInstalled) {
                            "已就绪 · ${DownloadManager.formatBytes(fastSnapshot.runtimeBytes)} · 应用内置引擎，无需卸载"
                        } else {
                            "未安装 · 完整版自带，精简版可手动放入核心库"
                        },
                        installed = fastSnapshot.runtimeInstalled,
                        busy = anyBusy,
                        onUninstall = null,
                        secondaryLabel = if (!fastSnapshot.runtimeInstalled) "打开引擎目录" else null,
                        onSecondary = if (!fastSnapshot.runtimeInstalled) {
                            {
                                scope.launch(Dispatchers.IO) {
                                    val binDir = LocalOcrPluginManager.workerExecutable().parentFile
                                    runCatching {
                                        binDir?.mkdirs()
                                        if (binDir != null) ProcessBuilder("explorer.exe", binDir.absolutePath).start()
                                    }
                                }
                                notifyInDialog("已打开引擎目录，放入核心库后重新打开即可识别", false)
                            }
                        } else null,
                    )
                    if (fastSnapshot.vulkanInstalled || (!fastSnapshot.runtimeInstalled && !fastSnapshot.isIntegratedUma)) {
                        SettingsDivider()
                        ComponentItemRow(
                            title = "Real-CUGAN 2× Vulkan 加速套件",
                            status = if (fastSnapshot.vulkanInstalled) {
                                "已安装 · ${DownloadManager.formatBytes(fastSnapshot.vulkanBytes)} · 备用加速组件，可按需卸载"
                            } else {
                                "未安装 · 约 44 MB · 精简版无底座独显应急套件"
                            },
                            installed = fastSnapshot.vulkanInstalled,
                            busy = anyBusy,
                            secondaryLabel = if (fastSnapshot.vulkanInstalled) null else "下载",
                            secondaryPrimary = !fastSnapshot.vulkanInstalled,
                            onSecondary = if (!fastSnapshot.vulkanInstalled) {
                                {
                                    val started = MangaUpscalePluginManager.startDownloadVulkanBundle(downloadMirror) { res ->
                                        onMutated()
                                        res.fold(
                                            onSuccess = { notifyInDialog("已下载并就绪：Real-CUGAN 2× Vulkan 加速套件", false) },
                                            onFailure = { err ->
                                                if (err !is CancellationException) {
                                                    notifyInDialog("下载失败 · Vulkan 套件：${err.message}", true)
                                                }
                                            },
                                        )
                                    }
                                    startBackgroundDownload("Real-CUGAN 2× Vulkan 加速套件", started)
                                }
                            } else null,
                            onUninstall = if (fastSnapshot.vulkanInstalled) {
                                { runUninstall("Real-CUGAN 2× Vulkan 加速套件") { MangaUpscalePluginManager.uninstallVulkanBundle() } }
                            } else null,
                        )
                    }
                    SettingsDivider()
                    ComponentItemRow(
                        title = "内嵌浏览器内核 JCEF",
                        status = if (cefInstalled) {
                            "已安装 · ${DownloadManager.formatBytes(cefBytes)} · 含浏览器缓存"
                        } else {
                            "未安装 · 可在下方 JCEF 卡片按需下载"
                        },
                        installed = cefInstalled,
                        busy = anyBusy,
                        onUninstall = null,
                    )
                }

                ComponentGroupCard(title = "超分辨率模型") {
                    MangaUpscalePluginCatalog.specs.forEachIndexed { idx, spec ->
                        if (idx > 0) SettingsDivider()
                        val bytes = fastSnapshot.upscaleOnnxBytes[spec.id] ?: 0L
                        val onnxInstalled = bytes > 0L
                        val isHighPrecision = spec.id == UpscaleModelId.REAL_CUGAN_2X
                        val rowTitle = "${spec.title}（${if (isHighPrecision) "Real-CUGAN 2×" else "ArtCNN 2×"} ONNX）"
                        val statusText = if (onnxInstalled) {
                            "已安装 · ${DownloadManager.formatBytes(bytes)}"
                        } else {
                            "未安装 · 约 ${spec.approxSizeLabel}"
                        }
                        ComponentItemRow(
                            title = rowTitle,
                            status = statusText,
                            installed = onnxInstalled,
                            busy = anyBusy,
                            downloadState = upscaleDownloads[spec.id],
                            secondaryLabel = if (onnxInstalled) null else "下载",
                            secondaryPrimary = !onnxInstalled,
                            onSecondary = if (!onnxInstalled) {
                                {
                                    if (!fastSnapshot.runtimeInstalled) {
                                        notifyInDialog("请先就绪本地 AI 推理底座后再下载 ${spec.title}", true)
                                    } else {
                                        val started = MangaUpscalePluginManager.startDownloadOnnxModel(spec.id, downloadMirror) { res ->
                                            onMutated()
                                            res.fold(
                                                onSuccess = { notifyInDialog("已下载并就绪：$rowTitle", false) },
                                                onFailure = { err ->
                                                    if (err !is CancellationException) {
                                                        notifyInDialog("下载失败 · $rowTitle：${err.message}", true)
                                                    }
                                                },
                                            )
                                        }
                                        startBackgroundDownload(rowTitle, started)
                                    }
                                }
                            } else null,
                            onUninstall = if (onnxInstalled) {
                                { runUninstall(rowTitle) { MangaUpscalePluginManager.uninstallOnnxModel(spec.id) } }
                            } else null,
                        )
                    }
                }

                ComponentGroupCard(title = "本地 OCR、擦除与分镜模型") {
                    val modelSpecs = remember {
                        LocalOcrPluginCatalog.packs.filterNot { it.id == LocalOcrPackId.BASE_RUNTIME }
                    }
                    modelSpecs.forEachIndexed { idx, spec ->
                        if (idx > 0) SettingsDivider()
                        val installed = fastSnapshot.ocrPackInstalled[spec.id] == true
                        val bytes = fastSnapshot.ocrPackBytes[spec.id] ?: 0L
                        ComponentItemRow(
                            title = spec.title,
                            status = if (installed) {
                                "已安装 · ${DownloadManager.formatBytes(bytes)}"
                            } else {
                                "未安装 · ${spec.approxSizeLabel}"
                            },
                            installed = installed,
                            busy = anyBusy,
                            downloadState = ocrDownloads[spec.id],
                            secondaryLabel = if (!installed) "下载" else null,
                            secondaryPrimary = !installed,
                            onSecondary = if (!installed) {
                                {
                                    if (!fastSnapshot.runtimeInstalled) {
                                        notifyInDialog("请先就绪本地 AI 推理底座后再下载「${spec.title}」", true)
                                    } else {
                                        val started = LocalOcrPluginManager.startDownloadPack(spec.id, downloadMirror) { res ->
                                            onMutated()
                                            res.fold(
                                                onSuccess = { notifyInDialog("已下载并就绪：${spec.title}", false) },
                                                onFailure = { err ->
                                                    if (err !is CancellationException) {
                                                        notifyInDialog("下载失败 · ${spec.title}：${err.message}", true)
                                                    }
                                                },
                                            )
                                        }
                                        startBackgroundDownload(spec.title, started)
                                    }
                                }
                            } else null,
                            onUninstall = if (installed) {
                                { runUninstall(spec.title) { LocalOcrPluginManager.uninstallPack(spec.id) } }
                            } else null,
                        )
                    }
                }
                }
                if (listScrollState.maxValue > 0) {
                    VerticalScrollbar(
                        adapter = rememberScrollbarAdapter(listScrollState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        style = ScrollbarStyle(
                            minimalHeight = 32.dp,
                            thickness = 6.dp,
                            shape = RoundedCornerShape(3.dp),
                            hoverDurationMillis = 200,
                            unhoverColor = Tokens.Color.TextTertiary.copy(alpha = 0.28f),
                            hoverColor = Tokens.Color.TextSecondary.copy(alpha = 0.55f),
                        ),
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (anyDownloading) {
                    SettingsButton(
                        danger = true,
                        onClick = {
                            if (ocrBundleRunning) LocalOcrPluginManager.cancelBaseBundleDownload()
                            upscaleDownloads.filterValues { it.running }.keys.forEach(MangaUpscalePluginManager::cancelDownload)
                            ocrDownloads.filterValues { it.running }.keys.forEach(LocalOcrPluginManager::cancelDownloadPack)
                            notifyInDialog("已取消下载", false)
                        },
                    ) {
                        MixText("取消下载", fontSize = 12.5.sp)
                    }
                }
                SettingsButton(
                    onClick = onDismiss,
                ) {
                    MixText(if (anyDownloading) "后台继续并关闭" else "关闭", fontSize = 12.5.sp)
                }
            }
        }
        dialogNotice?.let { (text, isErr) ->
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp),
            ) {
                SettingsToast(text = text, error = isErr)
            }
        }
        }
    }
}

@Composable
private fun ComponentGroupCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
            .background(Tokens.Color.PanelCard),
    ) {
        MixText(
            text = title,
            color = Tokens.Color.TextSecondary,
            fontSize = 11.5.sp,
            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
        SettingsDivider()
        content()
    }
}

@Composable
private fun ComponentItemRow(
    title: String,
    status: String,
    installed: Boolean,
    busy: Boolean,
    downloadState: PackDownloadState? = null,
    onUninstall: (() -> Unit)?,
    uninstallLabel: String = "卸载",
    secondaryLabel: String? = null,
    secondaryPrimary: Boolean = false,
    onSecondary: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                MixText(title, color = Tokens.Color.TextPrimary, fontSize = 12.5.sp)
                MixText(
                    status,
                    color = if (installed) Tokens.Color.AccentText else Tokens.Color.TextTertiary,
                    fontSize = 11.sp,
                )
            }
            if (onSecondary != null && secondaryLabel != null) {
                SettingsButton(primary = secondaryPrimary, enabled = !busy, onClick = onSecondary) {
                    MixText(
                        secondaryLabel,
                        fontSize = 11.5.sp,
                    )
                }
            }
            if (onUninstall != null) {
                SettingsButton(danger = true, enabled = !busy, onClick = onUninstall) {
                    MixText(uninstallLabel, fontSize = 11.5.sp)
                }
            }
        }
        if (downloadState != null && downloadState.running) {
            val total = downloadState.totalBytes.coerceAtLeast(1L)
            val progress = (downloadState.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = Tokens.Color.Accent,
                trackColor = Tokens.Color.BgSunken,
            )
            val progressHint = buildString {
                append(downloadState.statusText.ifBlank { "下载中…" })
                if (downloadState.totalBytes > 0L) {
                    append(" · ")
                    append(DownloadManager.formatBytes(downloadState.downloadedBytes))
                    append(" / ")
                    append(DownloadManager.formatBytes(downloadState.totalBytes))
                }
            }
            MixText(progressHint, color = Tokens.Color.TextSecondary, fontSize = 11.sp)
        } else if (downloadState?.error != null) {
            MixText(downloadState.error, color = Tokens.Color.Danger, fontSize = 11.sp)
        }
    }
}
