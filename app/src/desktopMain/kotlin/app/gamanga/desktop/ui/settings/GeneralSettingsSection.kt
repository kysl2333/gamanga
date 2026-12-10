package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.BossKeyTray
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.LocalLibraryTransfer
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.model.SourceType
import app.gamanga.desktop.source.KOMIIC_DEFAULT_ANON_LIMIT
import app.gamanga.desktop.source.KOMIIC_DEFAULT_LOGIN_LIMIT
import app.gamanga.desktop.source.KomiicQuotaLevel
import app.gamanga.desktop.source.KomiicQuotaTracker
import app.gamanga.desktop.source.KomiicSource
import app.gamanga.desktop.source.RateLimiterRegistry
import app.gamanga.desktop.source.Sources
import app.gamanga.desktop.source.defaultKomiicDailyLimit
import app.gamanga.desktop.source.formatKomiicQuotaBanner
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.reader.resolveScreenshotDir
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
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
    var rateLimitOn by remember { mutableStateOf(repository.isRateLimitEnabled()) }
    val quota by KomiicQuotaTracker.state.collectAsState()
    var limitDraft by remember(quota.customLimit) {
        mutableStateOf(quota.customLimit?.takeIf { it > 0 }?.toString().orEmpty())
    }
    LaunchedEffect(Unit) {
        val loggedIn = !repository.getPref(
            LibraryRepository.cookiePrefKey(SourceConfig.domain(SourceType.KOMIIC))
        ).isNullOrBlank()
        KomiicQuotaTracker.refreshDayAndLogin(loggedIn)
        withContext(Dispatchers.IO) {
            val adapter = Sources.of(SourceType.KOMIIC)
            val komiic = (adapter as? KomiicSource)
                ?: (adapter as? app.gamanga.desktop.source.CachedPages)?.let { null }
            if (komiic != null) {
                komiic.fetchDailyQuota()
            } else {
                KomiicSource(
                    siteBases = SourceConfig.bases(SourceType.KOMIIC),
                    cookies = { repository.getPref(LibraryRepository.cookiePrefKey(SourceConfig.domain(SourceType.KOMIIC))) },
                ).fetchDailyQuota()
            }
        }
    }

    SettingsPageHeader("通用", "配置窗口关闭行为、书库浏览器存储位置、截图保存目录、安全请求限制与 Komiic 配额。")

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

    SettingsGroup("书库浏览器") {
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
                                    if (count > 0) "已更改书库浏览器文件夹，并迁移 $count 部本地漫画"
                                    else "书库浏览器文件夹已设为 $localRootText",
                                    false,
                                )
                            },
                            onFailure = { err ->
                                say(err.message ?: "更改书库浏览器位置失败", true)
                            },
                        )
                    } finally {
                        relocating = false
                    }
                }
            }

            SettingsRow(
                title = "书库浏览器文件夹",
                desc = "放入此文件夹的漫画目录或 CBZ / ZIP 在书库浏览器点击刷新即可自动收录，下载转存也默认存放在这里。\n当前位置：$localRootText",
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
                                        title = "选择书库浏览器文件夹",
                                        confirmText = "更改并迁移",
                                        initialDir = File(localRootText),
                                        scopeKey = "local-library-root",
                                        onPickFiles = { files -> files.firstOrNull()?.let(::applyRelocate) },
                                    )
                                )
                            } else {
                                showDirectoryDialog("选择书库浏览器文件夹")?.let(::applyRelocate)
                            }
                        },
                    ) { MixText(if (relocating) "迁移中…" else "更改位置…", fontSize = 12.5.sp) }
                }
            }

            if (ignoredCount > 0) {
                SettingsDivider()
                SettingsRow(
                    title = "已忽略的本地项目",
                    desc = "从托管书库浏览器或刷新目录中移出的 $ignoredCount 项路径会在刷新时跳过；也可在书库浏览器的「导入 ▾ → 忽略清单」多选还原。",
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

    SettingsGroup("访问与限额") {
        SettingsCard {
            SettingsRow(
                "安全请求限制",
                "对拷贝漫画、MangaBZ、Komiic 等启用分源令牌桶限速与随机 Jitter，防止并发突刺触发风控。",
            ) {
                SettingsSwitch(
                    checked = rateLimitOn,
                    onCheckedChange = { checked ->
                        rateLimitOn = checked
                        repository.setRateLimitEnabled(checked)
                        RateLimiterRegistry.enabled = checked
                        say(
                            if (checked) "已开启安全请求限制"
                            else "已关闭安全请求限制",
                            false,
                        )
                    },
                )
            }
            SettingsDivider()
            val quotaBanner = formatKomiicQuotaBanner(quota)
            val statusColor = when (quota.level) {
                KomiicQuotaLevel.NORMAL -> Tokens.Color.Accent
                KomiicQuotaLevel.WARNING -> Tokens.Color.Warning
                KomiicQuotaLevel.EXHAUSTED -> Tokens.Color.Danger
            }
            val statusLabel = when (quota.level) {
                KomiicQuotaLevel.NORMAL -> "充裕"
                KomiicQuotaLevel.WARNING -> "接近上限"
                KomiicQuotaLevel.EXHAUSTED -> "已触顶"
            }
            SettingsStackRow(
                "Komiic 今日票据消耗",
                "已取 ${quota.usedPages} / ${quota.effectiveLimit} 页（${quota.usedChapters} 章）· " +
                    (if (quota.loggedIn) "已登录账号" else "匿名模式（额度较小）") +
                    if (quota.serverSynced) " · 已同步站方额度" else " · 本地估算",
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(7.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Tokens.Color.BgSunken),
                    ) {
                        val barFraction = quota.ratio.coerceIn(0f, 1f)
                        if (barFraction > 0f) {
                            Box(
                                Modifier
                                    .fillMaxWidth(barFraction)
                                    .height(7.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(statusColor),
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(7.dp).background(statusColor, CircleShape))
                        MixText(statusLabel, color = statusColor, fontSize = 12.sp)
                    }
                }
                if (quotaBanner != null) {
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Tokens.Color.BgSunken)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                    ) {
                        MixText(quotaBanner, color = statusColor, fontSize = 11.5.sp)
                    }
                }
            }
            SettingsDivider()
            SettingsRow(
                "Komiic 每日预警上限（页）",
                "留空按默认（匿名 $KOMIIC_DEFAULT_ANON_LIMIT / 登录 $KOMIIC_DEFAULT_LOGIN_LIMIT 页），达 80% 触发预警。",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SettingsField(
                        value = limitDraft,
                        onValueChange = { limitDraft = it.filter { c -> c.isDigit() }.take(5) },
                        placeholder = defaultKomiicDailyLimit(quota.loggedIn).toString(),
                        modifier = Modifier.width(86.dp),
                    )
                    SettingsButton(
                        onClick = {
                            val parsed = limitDraft.trim().toIntOrNull()?.takeIf { it > 0 }
                            KomiicQuotaTracker.setCustomDailyLimit(parsed)
                            say(
                                if (parsed != null) "已设 Komiic 日预警上限为 $parsed 页"
                                else "已恢复默认日预警上限",
                                false,
                            )
                        },
                    ) { MixText("应用", fontSize = 12.5.sp) }
                    SettingsTextButton(
                        onClick = {
                            KomiicQuotaTracker.resetToday()
                            say("已清零 Komiic 今日配额计数", false)
                        },
                    ) { MixText("清零今日", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                }
            }
        }
    }
}
