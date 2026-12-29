package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.LocalOcrStore
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.core.upscale.MangaUpscaleStore
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「AI 与扩展」设置页：顶部收口存储目录、下载线路与已装组件管理，主体按功能卡片呈现超分、本地 OCR、AI 分镜、AI 翻译与 JCEF 内核。
 */
@Composable
internal fun PluginSettingsSection(
    repository: LibraryRepository,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ocrSettings by LocalOcrStore.settings.collectAsState()
    var pluginRootPath by remember { mutableStateOf(PluginPaths.cachedRootDirOrNull()?.absolutePath.orEmpty()) }
    var isCustomRoot by remember { mutableStateOf(false) }
    var storageVersion by remember { mutableIntStateOf(0) }
    var showComponentsDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val (path, custom) = withContext(Dispatchers.IO) {
            PluginPaths.rootDir().absolutePath to (PluginPaths.currentCustomRoot() != null)
        }
        pluginRootPath = path
        isCustomRoot = custom
    }

    fun applyPluginRoot(dir: File?) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val err = PluginPaths.updateCustomRoot(dir?.absolutePath, repository)
                if (err != null) Triple(err, pluginRootPath, isCustomRoot)
                else Triple(
                    null,
                    PluginPaths.rootDir().absolutePath,
                    PluginPaths.currentCustomRoot() != null,
                )
            }
            val (err, nextPath, nextCustom) = result
            if (err != null) {
                say(err, true)
            } else {
                pluginRootPath = nextPath
                isCustomRoot = nextCustom
                storageVersion++
                val msg = if (dir == null) {
                    "已恢复默认插件目录：$nextPath（已加载的漫画源插件重启后生效）"
                } else {
                    "插件统一目录已更新为：$nextPath（已加载的漫画源插件重启后生效）"
                }
                say(msg, false)
            }
        }
    }

    fun applyDownloadMirror(mirror: PluginDownloadMirror) {
        LocalOcrStore.save(LocalOcrStore.settings.value.copy(mirrorMode = mirror), repository)
        MangaUpscaleStore.save(MangaUpscaleStore.settings.value.copy(downloadMirror = mirror), repository)
        say("已切换扩展模型下载线路：${mirror.label}", false)
    }

    SettingsPageHeader(
        title = "AI 与扩展",
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))
    PluginRootDirSettingsCard(
        pluginRootPath = pluginRootPath,
        isCustomRoot = isCustomRoot,
        storageVersion = storageVersion,
        downloadMirror = ocrSettings.mirrorMode,
        onApplyRoot = ::applyPluginRoot,
        onApplyMirror = ::applyDownloadMirror,
        onOpenComponents = { showComponentsDialog = true },
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    key(pluginRootPath) {
        UpscaleSettingsCard(
            repository = repository,
            storageVersion = storageVersion,
            downloadMirror = ocrSettings.mirrorMode,
            confirm = confirm,
            say = say,
            onOpenComponents = { showComponentsDialog = true },
            onStorageChanged = { storageVersion++ },
        )
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    key(pluginRootPath) {
        LocalOcrSettingsCard(
            repository = repository,
            storageVersion = storageVersion,
            confirm = confirm,
            say = say,
            onOpenComponents = { showComponentsDialog = true },
            onStorageChanged = { storageVersion++ },
        )
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    key(pluginRootPath) {
        PanelDetectorSettingsCard(
            storageVersion = storageVersion,
            confirm = confirm,
            say = say,
            onStorageChanged = { storageVersion++ },
        )
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    AiTranslateSettingsCard(repository = repository, say = say)

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    CefBrowserSettingsCard(pluginRootPath = pluginRootPath, confirm = confirm, say = say)

    if (showComponentsDialog) {
        ExtensionComponentsDialog(
            repository = repository,
            downloadMirror = ocrSettings.mirrorMode,
            confirm = confirm,
            onMutated = { storageVersion++ },
            onDismiss = { showComponentsDialog = false },
        )
    }
}
