package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.plugin.JsPluginSourceAdapter
import app.gamanga.desktop.plugin.PluginSettingField
import app.gamanga.desktop.plugin.PluginSettingType
import app.gamanga.desktop.plugin.PluginSettingsSnapshot
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PluginSettingsDialog(
    snapshot: PluginSettingsSnapshot,
    onSave: suspend (customBaseUrl: String, values: Map<String, String>) -> Unit,
    onInvokeCallback: (suspend (settingKey: String) -> String?)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var baseUrlInput by remember(snapshot.key) { mutableStateOf(snapshot.customBaseUrl) }
    val fieldStates = remember(snapshot.key) {
        snapshot.schema
            .filter { it.key != JsPluginSourceAdapter.BASE_URL_SETTING_KEY }
            .associate { field ->
                field.key to mutableStateOf(snapshot.values[field.key] ?: field.defaultValue)
            }
    }
    var saving by remember(snapshot.key) { mutableStateOf(false) }
    var runningCallbackKey by remember(snapshot.key) { mutableStateOf<String?>(null) }
    var feedbackMsg by remember(snapshot.key) { mutableStateOf<String?>(null) }
    var errorMsg by remember(snapshot.key) { mutableStateOf<String?>(null) }
    val busy = saving || runningCallbackKey != null

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .widthIn(min = 440.dp, max = 560.dp)
                .heightIn(max = 600.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Dialog))
                .background(Tokens.Color.PanelCanvas)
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
                        text = "插件配置 · ${snapshot.name}",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 15.sp,
                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    )
                    MixText(
                        text = "修改后立即生效，无需重启；留空则自动使用插件内置默认值。",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.5.sp,
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                        .background(Tokens.Color.PanelCard)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MixText(
                            text = "自定义主站地址（可选）",
                            color = Tokens.Color.TextPrimary,
                            fontSize = 13.sp,
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        )
                        if (baseUrlInput.isNotBlank()) {
                            SettingsTextButton(
                                enabled = !busy,
                                onClick = { baseUrlInput = "" },
                            ) {
                                MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
                            }
                        }
                    }
                    SettingsField(
                        value = baseUrlInput,
                        onValueChange = { baseUrlInput = it },
                        placeholder = snapshot.defaultUrl.ifBlank { "https://example.com" },
                        modifier = Modifier.fillMaxWidth().testTag("plugin-setting-baseUrl"),
                    )
                    MixText(
                        text = "默认地址：${snapshot.defaultUrl.ifBlank { "未声明" }}。同步用于插件请求、内嵌浏览器打开与域名白名单放行。",
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                    )
                }

                snapshot.schema
                    .filter { it.key != JsPluginSourceAdapter.BASE_URL_SETTING_KEY }
                    .forEach { field ->
                        val state = fieldStates[field.key] ?: return@forEach
                        PluginSettingFieldCard(
                            field = field,
                            value = state.value,
                            enabled = !busy,
                            callbackRunning = runningCallbackKey == field.key,
                            onValueChange = { state.value = it },
                            onInvokeCallback = if (field.type == PluginSettingType.CALLBACK && onInvokeCallback != null) {
                                {
                                    runningCallbackKey = field.key
                                    errorMsg = null
                                    feedbackMsg = null
                                    scope.launch {
                                        try {
                                            val msg = onInvokeCallback(field.key)
                                            feedbackMsg = msg ?: "已执行「${field.title}」"
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            errorMsg = t.message ?: "执行「${field.title}」失败"
                                        } finally {
                                            runningCallbackKey = null
                                        }
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    }
            }

            if (!feedbackMsg.isNullOrBlank()) {
                MixText(
                    text = feedbackMsg!!,
                    color = Tokens.Color.AccentText,
                    fontSize = 12.sp,
                )
            }

            if (!errorMsg.isNullOrBlank()) {
                MixText(
                    text = errorMsg!!,
                    color = Tokens.Color.Danger,
                    fontSize = 12.sp,
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsTextButton(
                    enabled = !busy,
                    onClick = onDismiss,
                ) {
                    MixText("取消", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
                }
                SettingsButton(
                    enabled = !busy,
                    primary = true,
                    onClick = {
                        val collected = fieldStates.mapValues { it.value.value }
                        val validationErr = snapshot.schema.firstNotNullOfOrNull { field ->
                            val pattern = field.validator ?: return@firstNotNullOfOrNull null
                            val regex = runCatching { Regex(pattern) }.getOrNull() ?: return@firstNotNullOfOrNull null
                            val currentVal = collected[field.key].orEmpty()
                            if (currentVal.isNotEmpty() && !regex.matches(currentVal)) {
                                "「${field.title}」格式不符合要求"
                            } else {
                                null
                            }
                        }
                        if (validationErr != null) {
                            errorMsg = validationErr
                            return@SettingsButton
                        }
                        saving = true
                        errorMsg = null
                        scope.launch {
                            try {
                                onSave(baseUrlInput, collected)
                                onDismiss()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                errorMsg = t.message ?: "保存配置失败"
                            } finally {
                                saving = false
                            }
                        }
                    },
                    modifier = Modifier.testTag("plugin-settings-save"),
                ) {
                    MixText(if (saving) "保存中..." else "保存并生效", fontSize = 12.5.sp)
                }
            }
        }
    }
}

@Composable
private fun PluginSettingFieldCard(
    field: PluginSettingField,
    value: String,
    enabled: Boolean,
    callbackRunning: Boolean = false,
    onValueChange: (String) -> Unit,
    onInvokeCallback: (() -> Unit)? = null,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
            .background(Tokens.Color.PanelCard)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (field.type) {
            PluginSettingType.SWITCH -> {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        MixText(
                            text = field.title,
                            color = Tokens.Color.TextPrimary,
                            fontSize = 13.sp,
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        )
                        if (field.description.isNotBlank()) {
                            MixText(
                                text = field.description,
                                color = Tokens.Color.TextTertiary,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    SettingsSwitch(
                        checked = value.equals("true", ignoreCase = true),
                        enabled = enabled,
                        onCheckedChange = { onValueChange(it.toString()) },
                    )
                }
            }

            PluginSettingType.SELECT -> {
                MixText(
                    text = field.title,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 13.sp,
                    style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                )
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    field.options.forEach { opt ->
                        val selected = value == opt.value
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) Tokens.Color.Accent else Tokens.Color.BgSunken)
                                .primaryPress(enabled = enabled) { onValueChange(opt.value) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            MixText(
                                text = opt.label,
                                color = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
                if (field.description.isNotBlank()) {
                    MixText(
                        text = field.description,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                    )
                }
            }

            PluginSettingType.MULTI_SELECT -> {
                val selectedSet = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                MixText(
                    text = field.title,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 13.sp,
                    style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                )
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    field.options.forEach { opt ->
                        val selected = opt.value in selectedSet
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) Tokens.Color.Accent else Tokens.Color.BgSunken)
                                .primaryPress(enabled = enabled) {
                                    val next = if (selected) selectedSet - opt.value else selectedSet + opt.value
                                    onValueChange(next.joinToString(","))
                                }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            MixText(
                                text = opt.label,
                                color = if (selected) Tokens.Color.OnAccent else Tokens.Color.TextSecondary,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
                if (field.description.isNotBlank()) {
                    MixText(
                        text = field.description,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                    )
                }
            }

            PluginSettingType.CALLBACK -> {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        MixText(
                            text = field.title,
                            color = Tokens.Color.TextPrimary,
                            fontSize = 13.sp,
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        )
                        if (field.description.isNotBlank()) {
                            MixText(
                                text = field.description,
                                color = Tokens.Color.TextTertiary,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    SettingsTextButton(
                        enabled = enabled && onInvokeCallback != null,
                        onClick = { onInvokeCallback?.invoke() },
                        modifier = Modifier.testTag("plugin-setting-callback-${field.key}"),
                    ) {
                        MixText(
                            text = if (callbackRunning) "执行中..." else field.buttonText.ifBlank { "执行" },
                            color = Tokens.Color.AccentText,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            PluginSettingType.INPUT -> {
                MixText(
                    text = field.title,
                    color = Tokens.Color.TextPrimary,
                    fontSize = 13.sp,
                    style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                )
                SettingsField(
                    value = value,
                    onValueChange = onValueChange,
                    placeholder = field.defaultValue.ifBlank { "留空使用默认" },
                    modifier = Modifier.fillMaxWidth().testTag("plugin-setting-${field.key}"),
                )
                if (field.description.isNotBlank()) {
                    MixText(
                        text = field.description,
                        color = Tokens.Color.TextTertiary,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

