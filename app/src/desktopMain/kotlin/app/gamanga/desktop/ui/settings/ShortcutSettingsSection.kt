package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.model.KeyStrokeSpec
import app.gamanga.desktop.model.ReaderHudStore
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.model.keyStrokeFromAwtEvent
import app.gamanga.desktop.model.keyStrokeFromComposeEvent
import app.gamanga.desktop.ui.reader.ReaderToolbarCustomizer
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import java.awt.event.KeyEvent as AwtKeyEvent
import javax.swing.SwingUtilities

@Composable
internal fun ShortcutSettingsSection(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val bindings by ShortcutStore.bindings.collectAsState()
    val hudSettings by ReaderHudStore.settings.collectAsState()
    var capturingAction by remember { mutableStateOf<ShortcutAction?>(null) }
    val captureFocus = remember { FocusRequester() }

    fun finishCapture(target: ShortcutAction, spec: KeyStrokeSpec) {
        val conflict = ShortcutStore.update(target, spec, repository)
        if (conflict != null) {
            say("该快捷键已被「${conflict.label}」占用", true)
        } else {
            capturingAction = null
            say("已更新「${target.label}」为 ${spec.displayLabel()}", false)
        }
    }

    LaunchedEffect(capturingAction) {
        if (capturingAction != null) captureFocus.requestFocus()
    }

    DisposableEffect(capturingAction) {
        val target = capturingAction
        if (target == null) {
            ShortcutStore.captureCallback = null
            onDispose { }
        } else {
            ShortcutStore.captureCallback = callback@{ awtEvent ->
                if (awtEvent.keyCode == AwtKeyEvent.VK_ESCAPE) {
                    SwingUtilities.invokeLater {
                        capturingAction = null
                        say("已取消快捷键录制", false)
                    }
                    return@callback true
                }
                if (awtEvent.keyCode == AwtKeyEvent.VK_CONTROL ||
                    awtEvent.keyCode == AwtKeyEvent.VK_SHIFT ||
                    awtEvent.keyCode == AwtKeyEvent.VK_ALT ||
                    awtEvent.keyCode == AwtKeyEvent.VK_META
                ) {
                    return@callback true
                }
                val spec = keyStrokeFromAwtEvent(awtEvent) ?: return@callback true
                SwingUtilities.invokeLater { finishCapture(target, spec) }
                true
            }
            onDispose {
                ShortcutStore.captureCallback = null
            }
        }
    }

    val captureModifier = if (capturingAction != null) {
        Modifier
            .focusRequester(captureFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val target = capturingAction ?: return@onPreviewKeyEvent false
                if (event.key == Key.Escape) {
                    capturingAction = null
                    say("已取消快捷键录制", false)
                    return@onPreviewKeyEvent true
                }
                val spec = keyStrokeFromComposeEvent(event) ?: return@onPreviewKeyEvent true
                finishCapture(target, spec)
                true
            }
    } else {
        Modifier
    }

    Row(
        Modifier.fillMaxWidth().then(captureModifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            SettingsPageHeader(
                title = "阅读与快捷键",
                help = "自定义阅读器操作与隐藏到托盘快捷键；点击右侧按键按钮后直接按下目标组合键即可录制，按 Esc 取消。",
            )
        }
    }

    val readerActions = remember {
        ShortcutAction.entries.filter { it != ShortcutAction.BOSS_KEY }
    }
    val bossLabel = (bindings[ShortcutAction.BOSS_KEY] ?: ShortcutAction.BOSS_KEY.defaultStroke).displayLabel()

    Spacer(Modifier.height(16.dp))

    SettingsCollapsibleCard(
        title = "阅读器快捷键",
        cardKey = "reading.shortcuts",
        summary = "${readerActions.size} 项阅读操作绑定",
        defaultExpanded = true,
    ) {
        readerActions.forEachIndexed { idx, action ->
            if (idx > 0) SettingsDivider()
            ShortcutBindingRow(
                action = action,
                label = (bindings[action] ?: action.defaultStroke).displayLabel(),
                capturing = capturingAction == action,
                onClickCapture = {
                    capturingAction = if (capturingAction == action) null else action
                },
            )
        }
    }

    Spacer(Modifier.height(12.dp))

    SettingsCollapsibleCard(
        title = "托盘与恢复",
        cardKey = "reading.boss_key",
        summary = "老板键：$bossLabel",
        defaultExpanded = true,
    ) {
        ShortcutBindingRow(
            action = ShortcutAction.BOSS_KEY,
            label = bossLabel,
            capturing = capturingAction == ShortcutAction.BOSS_KEY,
            onClickCapture = {
                capturingAction = if (capturingAction == ShortcutAction.BOSS_KEY) null else ShortcutAction.BOSS_KEY
            },
        )
        SettingsDivider()
        SettingsRow(
            title = "恢复默认快捷键",
            help = "将所有自定义按键还原为出厂默认组合。",
        ) {
            SettingsButton(
                onClick = {
                    capturingAction = null
                    ShortcutStore.resetDefaults(repository)
                    say("已恢复默认快捷键", false)
                },
            ) {
                MixText("恢复默认", fontSize = 12.sp, color = Tokens.Color.TextPrimary)
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    val visibleToolbarCount = hudSettings.visibleCount()
    SettingsCollapsibleCard(
        title = "阅读器工具栏与界面",
        cardKey = "reading.toolbar",
        summary = "${visibleToolbarCount}/5 图标 · 缩略图${if (hudSettings.showSeekThumbnail) "开" else "关"}",
        help = "定制阅读器底部控制栏显示的图标按钮与排列顺序，以及拖动进度条时是否显示页面缩略图；隐藏图标不影响对应快捷键。",
        defaultExpanded = true,
    ) {
        SettingsRow(
            title = "进度条缩略图预览",
            help = "默认开启。关闭后悬停或拖动阅读器底部进度条时仅显示紧凑页码气泡，不显示缩略图。",
        ) {
            SettingsSwitch(
                checked = hudSettings.showSeekThumbnail,
                onCheckedChange = { checked ->
                    ReaderHudStore.update(repository) { it.copy(showSeekThumbnail = checked) }
                    say(
                        if (checked) "已开启阅读器进度条缩略图预览"
                        else "已关闭阅读器进度条缩略图预览",
                        false,
                    )
                },
            )
        }
        SettingsDivider()
        SettingsStackRow(
            title = "底部菜单栏按钮定制",
            help = "点击图标切换显示或隐藏（目录为常驻按钮），左右拖动图标调整在阅读器底栏中的顺序；已打开的阅读器窗口实时生效。",
        ) {
            ReaderToolbarCustomizer(
                hudSettings = hudSettings,
                onHudSettings = { next -> ReaderHudStore.update(repository) { next } },
                onReset = {
                    ReaderHudStore.resetToolbar(repository)
                    say("已恢复阅读器底部菜单栏默认顺序", false)
                },
            )
        }
    }
}

@Composable
private fun ShortcutBindingRow(
    action: ShortcutAction,
    label: String,
    capturing: Boolean,
    onClickCapture: () -> Unit,
) {
    SettingsRow(title = action.label, help = action.description) {
        SettingsButton(
            onClick = onClickCapture,
            primary = capturing,
        ) {
            MixText(
                text = if (capturing) "请按键… (Esc取消)" else label,
                fontSize = 12.sp,
                color = if (capturing) Tokens.Color.OnAccent else Tokens.Color.TextPrimary,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}
