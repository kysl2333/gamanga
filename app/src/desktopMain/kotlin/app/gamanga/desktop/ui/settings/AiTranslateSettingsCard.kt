package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import app.gamanga.desktop.core.translate.AiProviderPreset
import app.gamanga.desktop.core.translate.AiReasoningEffort
import app.gamanga.desktop.core.translate.AiTestResult
import app.gamanga.desktop.core.translate.AiTranslateCache
import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AiTranslateSettingsCard(
    repository: LibraryRepository,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val storedAi by AiTranslateStore.settings.collectAsState()
    var aiEnabled by remember(storedAi) { mutableStateOf(storedAi.enabled) }
    var aiProvider by remember(storedAi) { mutableStateOf(storedAi.provider) }
    var aiBaseUrl by remember(storedAi) { mutableStateOf(storedAi.baseUrl) }
    var aiApiKey by remember(storedAi) { mutableStateOf(storedAi.apiKey) }
    var aiModel by remember(storedAi) { mutableStateOf(storedAi.model) }
    var savedApiProvider by remember(storedAi) { mutableStateOf(storedAi.savedApiProvider) }
    var savedApiBaseUrl by remember(storedAi) { mutableStateOf(storedAi.savedApiBaseUrl) }
    var savedApiModel by remember(storedAi) { mutableStateOf(storedAi.savedApiModel) }
    var customBaseUrl by remember(storedAi) { mutableStateOf(storedAi.customBaseUrl) }
    var customModel by remember(storedAi) { mutableStateOf(storedAi.customModel) }
    val isFreeTranslateMode = !aiProvider.requiresApiKey
    var aiTargetLang by remember(storedAi) { mutableStateOf(storedAi.targetLang) }
    var aiThinkingEnabled by remember(storedAi) { mutableStateOf(storedAi.thinkingEnabled) }
    var aiReasoningEffort by remember(storedAi) { mutableStateOf(storedAi.effectiveReasoningEffort) }
    var aiContinuousTranslate by remember(storedAi) { mutableStateOf(storedAi.continuousTranslate) }
    var aiTranslateTwoPages by remember(storedAi) { mutableStateOf(storedAi.translateTwoPages) }
    var providerMenuOpen by remember { mutableStateOf(false) }
    var fetchedModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var fetchingModels by remember { mutableStateOf(false) }
    var modelMenuOpen by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<AiTestResult?>(null) }

    fun currentDraft(): AiTranslateSettings = AiTranslateSettings(
        enabled = aiEnabled,
        provider = aiProvider,
        baseUrl = aiBaseUrl,
        apiKey = aiApiKey,
        model = aiModel,
        targetLang = aiTargetLang,
        textDirection = storedAi.textDirection,
        thinkingEnabled = aiThinkingEnabled,
        reasoningEffort = aiReasoningEffort,
        continuousTranslate = aiContinuousTranslate,
        translateTwoPages = aiTranslateTwoPages,
        // CONSTRAINT: 术语词表在阅读器内维护，设置页保存其他选项时必须原样透传防止误清。
        customRules = storedAi.customRules,
        glossaryInVision = storedAi.glossaryInVision,
        savedApiProvider = if (aiProvider.requiresApiKey) aiProvider else savedApiProvider,
        savedApiBaseUrl = if (aiProvider.requiresApiKey) aiBaseUrl else savedApiBaseUrl,
        savedApiModel = if (aiProvider.requiresApiKey) aiModel else savedApiModel,
        customBaseUrl = if (aiProvider == AiProviderPreset.CUSTOM) aiBaseUrl else customBaseUrl,
        customModel = if (aiProvider == AiProviderPreset.CUSTOM) aiModel else customModel,
    )

    fun saveDraft(showToast: Boolean = true) {
        val draft = currentDraft()
        AiTranslateStore.save(draft, repository)
        AiTranslateCache.clear()
        if (showToast) say("AI 翻译配置已保存（密钥已通过 Windows DPAPI 加密）", false)
    }

    val apiModelLabel = (if (!isFreeTranslateMode) aiModel else savedApiModel)
        .trim()
        .ifBlank { savedApiProvider.defaultModel }
        .ifBlank { "AI API 接口" }

    val aiSummary = if (aiEnabled) {
        val modeName = if (isFreeTranslateMode) "免费翻译（B站）" else apiModelLabel
        "$modeName · 目标：${aiTargetLang.label}"
    } else {
        "未启用"
    }

    SettingsCollapsibleCard(
        title = "AI 漫画翻译",
        cardKey = "plugin.ai_translate",
        summary = aiSummary,
        help = "在阅读器底栏「AI」面板或按 T 使用，支持免费翻译（B站）和自定义 OpenAI 兼容接口。",
        statusColor = if (aiEnabled) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = aiEnabled,
        headerTrailing = {
            SettingsSwitch(
                checked = aiEnabled,
                onCheckedChange = { checked ->
                    aiEnabled = checked
                    AiTranslateStore.save(currentDraft().copy(enabled = checked), repository)
                    say(if (checked) "已启用 AI 漫画翻译" else "已关闭 AI 漫画翻译", false)
                },
            )
        },
    ) {
        SettingsRow(
            title = "翻译服务模式",
            help = if (isFreeTranslateMode) {
                "免费翻译使用 B 站 Index-Translate，国内直连无需 API Key。"
            } else {
                "使用自定义 OpenAI 兼容接口，支持视觉大模型或配合本地 OCR 翻译。"
            },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsSegmented(
                    label = "免费翻译（B站）",
                    selected = isFreeTranslateMode,
                    onClick = {
                        if (!isFreeTranslateMode) {
                            val next = currentDraft().switchMode(useFree = true)
                            AiTranslateStore.save(next, repository)
                            AiTranslateCache.clear()
                            fetchedModels = emptyList()
                            testResult = null
                            say("已切换为免费翻译（B站），阅读器实时生效", false)
                        }
                    },
                )
                SettingsSegmented(
                    label = apiModelLabel,
                    selected = !isFreeTranslateMode,
                    onClick = {
                        if (isFreeTranslateMode) {
                            val next = currentDraft().switchMode(useFree = false)
                            AiTranslateStore.save(next, repository)
                            AiTranslateCache.clear()
                            fetchedModels = emptyList()
                            testResult = null
                            say("已切换为 $apiModelLabel，阅读器实时生效", false)
                        }
                    },
                )
            }
        }
        if (isFreeTranslateMode) {
            SettingsDivider()
            val isUltraFast2B = aiModel.contains("2B", ignoreCase = true)
            val isVision35B = aiModel.contains("35B", ignoreCase = true)
            val is9B = !isUltraFast2B && !isVision35B
            SettingsRow(
                title = "B站免费模型",
                help = "搭配本地 OCR 推荐 2B，速度最快；未开 OCR 走视觉直译或框选识图时会自动使用 35B-A3B；9B 超时会自动回退 2B。",
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsSegmented(
                        label = "2B（极速·配OCR）",
                        selected = isUltraFast2B,
                        onClick = {
                            if (!isUltraFast2B) {
                                aiModel = AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL
                                saveDraft(showToast = false)
                                say("已切换为 Index-Translate-2B，阅读器实时生效", false)
                            }
                        },
                    )
                    SettingsSegmented(
                        label = "9B",
                        selected = is9B,
                        onClick = {
                            if (!is9B) {
                                aiModel = AiProviderPreset.BILIBILI_FAST_TEXT_MODEL
                                saveDraft(showToast = false)
                                say("已切换为 Index-Translate-9B，阅读器实时生效", false)
                            }
                        },
                    )
                    SettingsSegmented(
                        label = "35B-A3B",
                        selected = isVision35B,
                        onClick = {
                            if (!isVision35B) {
                                aiModel = AiProviderPreset.BILIBILI_VISION_MODEL
                                saveDraft(showToast = false)
                                say("已切换为 Index-Translate-35B-A3B，阅读器实时生效", false)
                            }
                        },
                    )
                }
            }
        }
        if (!isFreeTranslateMode) {
            SettingsDivider()
            SettingsRow(
                title = "API 服务商预设",
                help = aiProvider.hint,
            ) {
                Box {
                    val shape = RoundedCornerShape(9.dp)
                    Row(
                        Modifier
                            .clip(shape)
                            .background(Tokens.Color.BgBase)
                            .border(1.dp, Tokens.Color.BorderHairline, shape)
                            .clickable { providerMenuOpen = true }
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                            .testTag("plugin-ai-provider-select"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MixText(aiProvider.label, color = Tokens.Color.TextPrimary, fontSize = 12.5.sp)
                        MixText("▾", color = Tokens.Color.TextSecondary, fontSize = 11.sp)
                    }
                    DropdownMenu(
                        expanded = providerMenuOpen,
                        onDismissRequest = { providerMenuOpen = false },
                        modifier = Modifier.background(Tokens.Color.BgElevatedSolid),
                    ) {
                        AiProviderPreset.entries.filter { it.requiresApiKey }.forEach { preset ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        MixText(
                                            preset.label,
                                            color = if (preset == aiProvider) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
                                            fontSize = 12.5.sp,
                                            style = Tokens.Type.Body.toTextStyle().copy(
                                                fontWeight = if (preset == aiProvider) FontWeight.Medium else FontWeight.Normal,
                                            ),
                                        )
                                        if (preset.baseUrl.isNotEmpty()) {
                                            MixText(
                                                preset.baseUrl,
                                                color = Tokens.Color.TextTertiary,
                                                fontSize = 11.sp,
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    providerMenuOpen = false
                                    if (aiProvider == AiProviderPreset.CUSTOM) {
                                        customBaseUrl = aiBaseUrl
                                        customModel = aiModel
                                    }
                                    aiProvider = preset
                                    savedApiProvider = preset
                                    if (preset == AiProviderPreset.CUSTOM) {
                                        aiBaseUrl = customBaseUrl
                                        aiModel = customModel
                                        savedApiBaseUrl = customBaseUrl
                                        savedApiModel = customModel
                                    } else {
                                        aiBaseUrl = preset.baseUrl
                                        aiModel = preset.defaultModel
                                        savedApiBaseUrl = preset.baseUrl
                                        savedApiModel = preset.defaultModel
                                    }
                                    AiTranslateStore.save(currentDraft(), repository)
                                    AiTranslateCache.clear()
                                    fetchedModels = emptyList()
                                    testResult = null
                                },
                            )
                        }
                    }
                }
            }
            SettingsDivider()
            SettingsStackRow(
                title = "API Base URL",
                help = "自动拼接 /chat/completions，切换上方预设会自动填充。",
            ) {
                SettingsField(
                    value = aiBaseUrl,
                    onValueChange = {
                        aiBaseUrl = it
                        savedApiBaseUrl = it
                        if (aiProvider == AiProviderPreset.CUSTOM) customBaseUrl = it
                        testResult = null
                    },
                    placeholder = "例如 https://api.xiaomimimo.com/v1",
                )
            }
            SettingsDivider()
            SettingsStackRow(
                title = "API Key",
                help = "仅加密保存在本机，不会上传第三方，也不会写入日志或诊断包。",
            ) {
                SettingsField(
                    value = aiApiKey,
                    onValueChange = { aiApiKey = it; testResult = null },
                    placeholder = "输入 sk-... 或 tp-... 密钥",
                    password = true,
                    passwordToggle = true,
                )
            }
            SettingsDivider()
            SettingsStackRow(
                title = "视觉模型名称",
                desc = if (fetchedModels.isNotEmpty()) "已拉取 ${fetchedModels.size} 个可用模型" else null,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        SettingsField(
                            value = aiModel,
                            onValueChange = {
                                aiModel = it
                                savedApiModel = it
                                if (aiProvider == AiProviderPreset.CUSTOM) customModel = it
                                testResult = null
                            },
                            placeholder = "例如 mimo-v2.6-pro / gpt-4o-mini / gemini-2.5-flash",
                        )
                    }
                    if (fetchedModels.isNotEmpty()) {
                        Box {
                            SettingsButton(
                                modifier = Modifier.testTag("plugin-ai-model-dropdown-btn"),
                                onClick = { modelMenuOpen = true },
                            ) { MixText("选择模型 ▾", fontSize = 12.5.sp) }
                            DropdownMenu(
                                expanded = modelMenuOpen,
                                onDismissRequest = { modelMenuOpen = false },
                                modifier = Modifier
                                    .widthIn(min = 240.dp, max = 380.dp)
                                    .heightIn(max = 320.dp)
                                    .background(Tokens.Color.BgElevatedSolid),
                            ) {
                                fetchedModels.forEach { modelId ->
                                    val selected = modelId == aiModel.trim()
                                    DropdownMenuItem(
                                        text = {
                                            MixText(
                                                modelId,
                                                color = if (selected) Tokens.Color.AccentText else Tokens.Color.TextPrimary,
                                                fontSize = 12.5.sp,
                                                style = Tokens.Type.Body.toTextStyle().copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                            )
                                        },
                                        onClick = {
                                            aiModel = modelId
                                            savedApiModel = modelId
                                            testResult = null
                                            modelMenuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    SettingsButton(
                        enabled = !fetchingModels && !testing,
                        modifier = Modifier.testTag("plugin-ai-fetch-models-btn"),
                        onClick = {
                            val draft = currentDraft()
                            fetchingModels = true
                            scope.launch {
                                try {
                                    val res = AiTranslateClient.fetchModels(draft)
                                    res.fold(
                                        onSuccess = { list ->
                                            fetchedModels = list
                                            modelMenuOpen = true
                                            say("已获取 ${list.size} 个模型，请在下拉列表中选择", false)
                                        },
                                        onFailure = { err ->
                                            say(err.message ?: "获取模型失败", true)
                                        },
                                    )
                                } finally {
                                    fetchingModels = false
                                }
                            }
                        },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (fetchingModels) {
                                CircularProgressIndicator(
                                    Modifier.size(12.dp),
                                    strokeWidth = 1.6.dp,
                                    color = Tokens.Color.Indicator,
                                )
                            }
                            MixText(if (fetchingModels) "获取中…" else "获取模型", fontSize = 12.5.sp)
                        }
                    }
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "目标语言",
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TranslateTargetLang.entries.forEach { lang ->
                    SettingsSegmented(
                        label = lang.label,
                        selected = aiTargetLang == lang,
                        onClick = {
                            aiTargetLang = lang
                            AiTranslateStore.save(currentDraft().copy(targetLang = lang), repository)
                        },
                    )
                }
            }
        }
        if (!isFreeTranslateMode) {
            SettingsDivider()
            SettingsRow(
                title = "思考强度",
                help = "默认关闭；开启后会提升复杂语句理解但耗时增加，阅读器内也可随时切换。",
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AiReasoningEffort.entries.forEach { effort ->
                        SettingsSegmented(
                            label = effort.label,
                            selected = aiReasoningEffort == effort,
                            onClick = {
                                aiReasoningEffort = effort
                                val thinking = effort != AiReasoningEffort.OFF
                                aiThinkingEnabled = thinking
                                AiTranslateStore.save(
                                    currentDraft().copy(reasoningEffort = effort, thinkingEnabled = thinking),
                                    repository,
                                )
                            },
                        )
                    }
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "持续翻译",
            help = "开启后，点一次整页翻译，往后翻页都会自动翻译。",
        ) {
            SettingsSwitch(
                checked = aiContinuousTranslate,
                onCheckedChange = { checked ->
                    aiContinuousTranslate = checked
                    AiTranslateStore.save(currentDraft().copy(continuousTranslate = checked), repository)
                    say(if (checked) "已开启持续翻译" else "已关闭持续翻译", false)
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "提前预译下一屏",
            help = "需开启「持续翻译」；会在看当前页时提前译好下一页（双页模式下预译后两页）。",
        ) {
            SettingsSwitch(
                checked = aiContinuousTranslate && aiTranslateTwoPages,
                enabled = aiContinuousTranslate,
                onCheckedChange = { checked ->
                    aiTranslateTwoPages = checked
                    AiTranslateStore.save(currentDraft().copy(translateTwoPages = checked), repository)
                    say(if (checked) "已开启提前预译下一屏" else "已关闭提前预译下一屏", false)
                },
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "连接测试与保存",
            desc = testResult?.message,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (testing) {
                    CircularProgressIndicator(
                        Modifier.size(15.dp),
                        strokeWidth = 1.8.dp,
                        color = Tokens.Color.Indicator,
                    )
                }
                SettingsButton(
                    enabled = !testing,
                    modifier = Modifier.testTag("plugin-ai-test-btn"),
                    onClick = {
                        val draft = currentDraft()
                        testing = true
                        testResult = null
                        scope.launch {
                            try {
                                val res = AiTranslateClient.testConnection(draft)
                                testResult = res
                                say(res.message, !res.ok)
                            } finally {
                                testing = false
                            }
                        }
                    },
                ) { MixText(if (testing) "测试中…" else "测试连接", fontSize = 12.5.sp) }
                SettingsButton(
                    primary = true,
                    enabled = !testing,
                    modifier = Modifier.testTag("plugin-ai-save-btn"),
                    onClick = { saveDraft(showToast = true) },
                ) { MixText("保存配置", fontSize = 12.5.sp) }
            }
        }
    }
}
