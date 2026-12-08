package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import app.gamanga.desktop.model.ShortcutAction
import app.gamanga.desktop.model.ShortcutStore
import app.gamanga.desktop.model.keyStrokeFromAwtEvent
import app.gamanga.desktop.model.keyStrokeFromComposeEvent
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
        androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
            SettingsPageHeader("快捷键", "自定义阅读器操作与隐藏到托盘；点击右侧按键按钮后直接按下目标组合键即可。")
        }
    }

    val readerActions = remember {
        ShortcutAction.entries.filter { it != ShortcutAction.BOSS_KEY }
    }
    SettingsGroup("阅读器快捷键") {
        SettingsCard {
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
    }

    SettingsGroup("托盘与恢复") {
        SettingsCard {
            ShortcutBindingRow(
                action = ShortcutAction.BOSS_KEY,
                label = (bindings[ShortcutAction.BOSS_KEY] ?: ShortcutAction.BOSS_KEY.defaultStroke).displayLabel(),
                capturing = capturingAction == ShortcutAction.BOSS_KEY,
                onClickCapture = {
                    capturingAction = if (capturingAction == ShortcutAction.BOSS_KEY) null else ShortcutAction.BOSS_KEY
                },
            )
            SettingsDivider()
            SettingsRow(
                "恢复默认快捷键",
                "将所有自定义按键还原为出厂默认组合。",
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
    }
}

@Composable
private fun ShortcutBindingRow(
    action: ShortcutAction,
    label: String,
    capturing: Boolean,
    onClickCapture: () -> Unit,
) {
    SettingsRow(action.label, action.description) {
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
