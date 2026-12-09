package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.reader.resolveScreenshotDir
import app.gamanga.desktop.ui.theme.MixText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

@Composable
internal fun GeneralSettingsSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val traySupported = remember { BossKeyTray.canUseTray() }
    var closeToTray by remember(repository) {
        mutableStateOf(repository.getPref(LibraryRepository.PREF_CLOSE_TO_TRAY) == "1")
    }
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current
    var localRootText by remember(repository) {
        mutableStateOf(LocalLibraryTransfer.localLibraryRoot(repository).toString())
    }
    var ignoredCount by remember(repository) {
        mutableStateOf(repository.ignoredLocalPaths().size)
    }
    var screenshotDirText by remember(repository) {
        mutableStateOf(resolveScreenshotDir(repository).toString())
    }
    var relocating by remember { mutableStateOf(false) }

    SettingsPageHeader("通用", "配置窗口关闭行为、本地书库存储位置、截图保存目录与基础桌面偏好。")

    SettingsGroup("窗口与托盘") {
        SettingsCard {
            SettingsRow(
                title = "常驻系统托盘",
                desc = if (traySupported) {
                    "开启后全程显示系统托盘图标，点击关闭按钮隐藏到托盘；关闭则不显示托盘，点击关闭按钮直接退出程序。"
                } else {
                    "当前桌面环境不支持系统托盘，点击关闭按钮仍会直接退出。"
                },
            ) {
                SettingsSwitch(
                    checked = closeToTray,
                    enabled = traySupported,
                    onCheckedChange = { checked ->
                        closeToTray = checked
                        BossKeyTray.setTrayEnabled(checked)
                        repository.setPrefAsync(
                            LibraryRepository.PREF_CLOSE_TO_TRAY,
                            if (checked) "1" else "0",
                        )
                        say(
                            if (checked) "已开启常驻系统托盘（关闭窗口时隐藏到托盘）"
                            else "已关闭系统托盘（关闭窗口直接退出）",
                            false,
                        )
                    },
                )
            }
        }
    }

    SettingsGroup("本地书库") {
        SettingsCard {
            fun applyRelocate(target: File) {
                relocating = true
                scope.launch {
                    try {
                        val res = withContext(Dispatchers.IO) {
                            LocalLibraryTransfer.relocateLocalLibraryRoot(repository, target.toPath())
                        }
                        res.fold(
                            onSuccess = { count ->
                                localRootText = LocalLibraryTransfer.localLibraryRoot(repository).toString()
                                say(
                                    if (count > 0) "已更改本地书库文件夹，并迁移 $count 部本地漫画"
                                    else "本地书库文件夹已设为 $localRootText",
                                    false,
                                )
                            },
                            onFailure = { err ->
                                say(err.message ?: "更改本地书库位置失败", true)
                            },
                        )
                    } finally {
                        relocating = false
                    }
                }
            }

            SettingsRow(
                title = "本地书库文件夹",
                desc = "放入此文件夹的漫画目录或 CBZ / ZIP 在本地书库点击刷新即可自动收录，下载转存也默认存放在这里。\n当前位置：$localRootText",
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsButton(
                        enabled = !relocating,
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    val dir = LocalLibraryTransfer.localLibraryRoot(repository)
                                    Files.createDirectories(dir)
                                    ProcessBuilder("explorer.exe", dir.toAbsolutePath().toString()).start()
                                }
                            }
                        },
                    ) { MixText("打开文件夹", fontSize = 12.5.sp) }

                    SettingsButton(
                        enabled = !relocating,
                        onClick = {
                            val dlg = fileDialog
                            if (dlg != null) {
                                dlg.open(
                                    AppFileDialogRequest(
                                        mode = AppFileDialogMode.OPEN_DIRECTORY,
                                        title = "选择本地书库文件夹",
                                        confirmText = "更改并迁移",
                                        initialDir = File(localRootText),
                                        scopeKey = "local-library-root",
                                        onPickFiles = { files -> files.firstOrNull()?.let(::applyRelocate) },
                                    )
                                )
                            } else {
                                showDirectoryDialog("选择本地书库文件夹")?.let(::applyRelocate)
                            }
                        },
                    ) { MixText(if (relocating) "迁移中…" else "更改位置…", fontSize = 12.5.sp) }
                }
            }

            if (ignoredCount > 0) {
                SettingsDivider()
                SettingsRow(
                    title = "已忽略的本地项目",
                    desc = "从托管本地书库或刷新目录中移出的 $ignoredCount 项路径会在刷新时跳过；也可在本地书库的「导入 ▾ → 忽略清单」多选还原。",
                ) {
                    SettingsButton(
                        onClick = {
                            repository.clearIgnoredLocalPaths()
                            ignoredCount = 0
                            say("已恢复忽略清单，后续刷新将重新扫描这些路径", false)
                        },
                    ) { MixText("恢复全部忽略", fontSize = 12.5.sp) }
                }
            }
        }
    }

    SettingsGroup("截图") {
        SettingsCard {
            fun applyScreenshotDir(target: File) {
                val norm = target.toPath().toAbsolutePath().normalize()
                runCatching { Files.createDirectories(norm) }
                repository.setPrefAsync(LibraryRepository.PREF_SCREENSHOT_DIR, norm.toString())
                screenshotDirText = norm.toString()
                say("截图保存位置已设为 $screenshotDirText", false)
            }

            SettingsRow(
                title = "截图保存位置",
                desc = "阅读器按一键截图（默认快捷键 S）保存原图的文件夹。\n当前位置：$screenshotDirText",
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsButton(
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                runCatching {
                                    val dir = resolveScreenshotDir(repository)
                                    Files.createDirectories(dir)
                                    ProcessBuilder("explorer.exe", dir.toAbsolutePath().toString()).start()
                                }
                            }
                        },
                    ) { MixText("打开文件夹", fontSize = 12.5.sp) }

                    SettingsButton(
                        onClick = {
                            val dlg = fileDialog
                            if (dlg != null) {
                                dlg.open(
                                    AppFileDialogRequest(
                                        mode = AppFileDialogMode.OPEN_DIRECTORY,
                                        title = "选择截图保存位置",
                                        confirmText = "设为保存目录",
                                        initialDir = File(screenshotDirText),
                                        scopeKey = "reader-screenshot-dir",
                                        onPickFiles = { files -> files.firstOrNull()?.let(::applyScreenshotDir) },
                                    )
                                )
                            } else {
                                showDirectoryDialog("选择截图保存位置")?.let(::applyScreenshotDir)
                            }
                        },
                    ) { MixText("更改位置…", fontSize = 12.5.sp) }
                }
            }
        }
    }
}
