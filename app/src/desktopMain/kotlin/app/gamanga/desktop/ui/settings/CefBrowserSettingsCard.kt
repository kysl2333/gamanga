package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CefBrowserSettingsCard(
    pluginRootPath: String,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var cefLoaded by remember { mutableStateOf(false) }
    var cefPath by remember { mutableStateOf("") }
    var cefInstalled by remember { mutableStateOf(false) }
    var cefLinked by remember { mutableStateOf(false) }
    var cefBytes by remember { mutableStateOf(0L) }
    var cefCacheBytes by remember { mutableStateOf(0L) }
    var cefBusy by remember { mutableStateOf(false) }
    var cefDownloadStage by remember { mutableStateOf<String?>(null) }

    suspend fun loadCef() {
        val (path, installed, linked, rt, cache) = withContext(Dispatchers.IO) {
            val dir = CefRuntime.cefRootDir()
            val rtBytes = CefRuntime.runtimeBytes()
            val cBytes = CefRuntime.cacheBytes()
            val isLinked = CefRuntime.isLinkOrJunction(dir)
            val hasRt = CefRuntime.isStarted || CefRuntime.hasNativeLib(dir)
            CefTuple(dir.absolutePath, hasRt, isLinked, rtBytes, cBytes)
        }
        cefPath = path
        cefInstalled = installed
        cefLinked = linked
        cefBytes = rt
        cefCacheBytes = cache
        cefLoaded = true
    }

    LaunchedEffect(pluginRootPath) { loadCef() }

    val cefSummary = when {
        !cefLoaded -> "检测中…"
        cefDownloadStage != null -> "正在下载/初始化内核（$cefDownloadStage）…"
        cefInstalled && cefLinked -> "已安装（共享联结）· ${DownloadManager.formatBytes(cefBytes)} 内核 / ${DownloadManager.formatBytes(cefCacheBytes)} 缓存"
        cefInstalled -> "已安装 · ${DownloadManager.formatBytes(cefBytes)} 内核 / ${DownloadManager.formatBytes(cefCacheBytes)} 缓存"
        else -> "未安装（点击「下载内核」安装，用于需要浏览器的漫画源）"
    }

    SettingsCollapsibleCard(
        title = "内嵌浏览器内核（JCEF）",
        cardKey = "plugin.browser",
        summary = cefSummary,
        help = "供需要登录或过安全校验的漫画源使用。",
        statusColor = if (cefInstalled) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "Chromium 浏览器插件",
            desc = when {
                cefDownloadStage != null -> "下载/初始化进度：$cefDownloadStage"
                cefInstalled -> cefPath
                else -> "未安装（将下载到 ${cefPath.ifBlank { PluginPaths.browserDir().absolutePath }}）"
            },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!cefInstalled) {
                    SettingsButton(
                        primary = true,
                        enabled = !cefBusy && cefLoaded,
                        modifier = Modifier.testTag("plugin-cef-download-btn"),
                        onClick = {
                            cefBusy = true
                            cefDownloadStage = "准备下载"
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        CefRuntime.ensureStarted { stage ->
                                            scope.launch { cefDownloadStage = stage }
                                        }
                                    }
                                    loadCef()
                                    say("内嵌浏览器内核已下载并就绪", false)
                                } catch (e: Throwable) {
                                    if (e is CancellationException) throw e
                                    AppLog.w("Cef", "手动下载 JCEF 内核失败", e)
                                    loadCef()
                                    say("浏览器内核下载失败：${e.message ?: e::class.simpleName}", true)
                                } finally {
                                    cefDownloadStage = null
                                    cefBusy = false
                                }
                            }
                        },
                    ) {
                        MixText(
                            if (cefDownloadStage != null) "下载中…" else "下载内核",
                            fontSize = 12.5.sp,
                        )
                    }
                }
                if (cefInstalled && cefPath.isNotBlank()) {
                    SettingsTextButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                runCatching { ProcessBuilder("explorer.exe", cefPath).start() }
                            }
                        },
                    ) { MixText("打开目录", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                }
                SettingsTextButton(
                    enabled = !cefBusy,
                    onClick = {
                        cefBusy = true
                        scope.launch {
                            try { loadCef() } finally { cefBusy = false }
                        }
                    },
                ) { MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                val canRemove = !cefBusy && cefLoaded && if (cefLinked) cefCacheBytes > 0 else (cefBytes > 0 || cefCacheBytes > 0)
                SettingsButton(
                    danger = true,
                    enabled = canRemove,
                    onClick = {
                        val confirmMsg = if (cefLinked) {
                            "清理当前工作区的浏览器缓存（约 ${DownloadManager.formatBytes(cefCacheBytes)}）。" +
                                "共享联结指向的外部内核目录不会被删除。"
                        } else {
                            "删除内嵌浏览器内核与缓存（约 ${DownloadManager.formatBytes(cefBytes + cefCacheBytes)}）。" +
                                "删除后需要登录的源将暂停使用，直到再次自动下载。"
                        }
                        confirm(confirmMsg) {
                            cefBusy = true
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) { CefRuntime.removeRuntime() }
                                    loadCef()
                                    val (msg, isErr) = if (cefLinked && result.runtimeSkipped && !result.cacheSkipped) {
                                        "已清理浏览器缓存（释放 ${DownloadManager.formatBytes(result.freedBytes)}），共享联结内核保留。" to false
                                    } else {
                                        CefRuntime.formatRemoveFeedback(result, DownloadManager::formatBytes)
                                    }
                                    say(msg, isErr)
                                } finally {
                                    cefBusy = false
                                }
                            }
                        }
                    },
                ) {
                    MixText(
                        if (cefLinked) "清理缓存" else "移除内核",
                        color = if (canRemove) Tokens.Color.Danger else Tokens.Color.TextTertiary,
                        fontSize = 12.5.sp,
                    )
                }
            }
        }
    }
}

private data class CefTuple(
    val path: String,
    val installed: Boolean,
    val linked: Boolean,
    val runtimeBytes: Long,
    val cacheBytes: Long,
)
