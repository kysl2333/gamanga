package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「AI 与扩展」设置页：按启用状态默认展开/收起，统一管理插件根目录、漫画超分、本地 OCR、AI 漫画翻译与 JCEF 内核。
 */
@Composable
internal fun PluginSettingsSection(
    repository: LibraryRepository,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pluginRootPath by remember { mutableStateOf(PluginPaths.cachedRootDirOrNull()?.absolutePath.orEmpty()) }
    var isCustomRoot by remember { mutableStateOf(false) }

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
                val msg = if (dir == null) {
                    "已恢复默认插件目录：$nextPath（已加载的漫画源插件重启后生效）"
                } else {
                    "插件统一目录已更新为：$nextPath（已加载的漫画源插件重启后生效）"
                }
                say(msg, false)
            }
        }
    }

    SettingsPageHeader(
        title = "AI 与扩展",
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsHeaderGap))
    PluginRootDirSettingsCard(
        pluginRootPath = pluginRootPath,
        isCustomRoot = isCustomRoot,
        onApplyRoot = ::applyPluginRoot,
    )

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    key(pluginRootPath) {
        UpscaleSettingsCard(repository = repository, confirm = confirm, say = say)
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    key(pluginRootPath) {
        LocalOcrSettingsCard(repository = repository, confirm = confirm, say = say)
    }

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    AiTranslateSettingsCard(repository = repository, say = say)

    Spacer(Modifier.height(Tokens.Layout.SettingsCardGap))
    CefBrowserSettingsCard(pluginRootPath = pluginRootPath, confirm = confirm, say = say)
}
