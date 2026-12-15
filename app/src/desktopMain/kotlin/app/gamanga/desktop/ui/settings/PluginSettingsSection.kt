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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.AiProviderPreset
import app.gamanga.desktop.core.translate.AiReasoningEffort
import app.gamanga.desktop.core.translate.AiTestResult
import app.gamanga.desktop.core.translate.AiTranslateCache
import app.gamanga.desktop.core.translate.AiTranslateClient
import app.gamanga.desktop.core.translate.AiTranslateRules
import app.gamanga.desktop.core.translate.AiTranslateSettings
import app.gamanga.desktop.core.translate.AiTranslateStore
import app.gamanga.desktop.core.translate.TranslateTargetLang
import app.gamanga.desktop.core.webview.CefRuntime
import app.gamanga.desktop.data.DownloadManager
import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.ui.common.AppFileDialogMode
import app.gamanga.desktop.ui.common.AppFileDialogRequest
import app.gamanga.desktop.ui.common.LocalFileDialogState
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「AI 与插件」设置页：按启用状态默认展开/收起，统一管理 AI 漫画翻译、本地 OCR、漫画超分、JCEF 内核与纯英文插件根目录。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PluginSettingsSection(
    repository: LibraryRepository,
    confirm: (String, () -> Unit) -> Unit,
    say: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val fileDialog = LocalFileDialogState.current

    var pluginRootPath by remember { mutableStateOf(PluginPaths.rootDir().absolutePath) }
    var isCustomRoot by remember { mutableStateOf(PluginPaths.currentCustomRoot() != null) }

    fun refreshPluginRoot() {
        pluginRootPath = PluginPaths.rootDir().absolutePath
        isCustomRoot = PluginPaths.currentCustomRoot() != null
    }

    fun applyPluginRoot(dir: File?) {
        val err = PluginPaths.updateCustomRoot(dir?.absolutePath, repository)
        if (err != null) {
            say(err, true)
        } else {
            refreshPluginRoot()
            val msg = if (dir == null) {
                "已恢复默认插件目录：$pluginRootPath"
            } else {
                "插件统一目录已更新为：$pluginRootPath"
            }
            say(msg, false)
        }
    }

    SettingsPageHeader(
        title = "AI 与插件",
        help = "统一管理可按需启用或下载的扩展模块。所有原生插件自动集中存放在单个纯英文目录中，避免中文路径导致崩溃。",
    )

    Spacer(Modifier.height(16.dp))

    // 1. AI 漫画翻译（已启用默认展开，未启用默认收起）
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
    var aiCustomRules by remember(storedAi) { mutableStateOf(storedAi.customRules) }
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
        thinkingEnabled = aiThinkingEnabled,
        reasoningEffort = aiReasoningEffort,
        continuousTranslate = aiContinuousTranslate,
        translateTwoPages = aiTranslateTwoPages,
        customRules = aiCustomRules,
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
        help = "首次安装默认开启（简体中文、思考关、持续翻译与提前预译开启）。在阅读器底栏「AI」面板中可使用整页/双页与框选气泡翻译（快捷键 T），支持在免费翻译（B站）与自定义 API 间切换。",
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
                "免费翻译使用哔哩哔哩官方 Index-Translate-35B-A3B，国内直连免翻墙、无需 API Key。"
            } else {
                "使用自定义 OpenAI 兼容 AI API 接口（支持多模态视觉大模型或配合本地 OCR 纯文本翻译）。"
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
                help = "OpenAI 兼容接口根地址（自动拼接 /chat/completions；切换上方预设会自动填充，也可手动修改）。",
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
                help = "仅保存在本机并经 Windows DPAPI 加密，不会上传至任何第三方服务器，也不会出现在日志或诊断包中。",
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
                help = "点击「获取模型」自动从接口拉取可用列表并下拉选择，也可手动输入支持图片输入（Vision / 多模态）的模型 ID。",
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
            help = "所有翻译服务商统一输出为所选目标语言。",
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
                help = "默认关闭。选择「低 / 中 / 高」将启用深度思考推理（内置 15,000 tokens 安全上限与复读熔断）；阅读器内也可随时快捷开关。",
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
            help = "默认开启。点击一次「整页翻译」即进入持续翻译，翻到新页时自动翻译当前画面。",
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
            help = "默认开启。需配合「持续翻译」生效；单页时同步预译下一页，双页时同步预译下一跨页（后两页）。",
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
        SettingsStackRow(
            title = "附加翻译术语",
            help = AiTranslateRules.RULES_SUMMARY,
        ) {
            SettingsField(
                value = aiCustomRules,
                onValueChange = { aiCustomRules = it },
                placeholder = "可选：补充角色译名、敬语风格或专有名词（留空用内置统一规则）",
            )
        }
        SettingsDivider()
        SettingsRow(
            title = "连接测试与保存",
            desc = testResult?.message,
            help = "建议先点击「测试连接」验证接口地址、密钥与模型名称是否可用，再保存配置。",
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
                ) { MixText("保存配置", color = Tokens.Color.OnAccent, fontSize = 12.5.sp) }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    // 2. 本地 OCR 与智能擦除
    LocalOcrSettingsCard(
        repository = repository,
        confirm = confirm,
        say = say,
    )

    Spacer(Modifier.height(12.dp))

    // 3. 漫画超分辨率（2× ONNX DirectML/CPU）
    UpscaleSettingsCard(
        repository = repository,
        confirm = confirm,
        say = say,
    )

    Spacer(Modifier.height(12.dp))

    // 4. 内嵌浏览器内核（JCEF）
    var cefLoaded by remember { mutableStateOf(false) }
    var cefPath by remember { mutableStateOf("") }
    var cefInstalled by remember { mutableStateOf(false) }
    var cefBytes by remember { mutableStateOf(0L) }
    var cefCacheBytes by remember { mutableStateOf(0L) }
    var cefBusy by remember { mutableStateOf(false) }

    suspend fun loadCef() {
        val (path, installed, rt, cache) = withContext(Dispatchers.IO) {
            val dir = CefRuntime.cefRootDir()
            val rtBytes = CefRuntime.runtimeBytes()
            val cBytes = CefRuntime.cacheBytes()
            val hasRt = rtBytes > 0L || CefRuntime.hasNativeLib(dir)
            CefTuple(dir.absolutePath, hasRt, rtBytes, cBytes)
        }
        cefPath = path
        cefInstalled = installed
        cefBytes = rt
        cefCacheBytes = cache
        cefLoaded = true
    }

    LaunchedEffect(pluginRootPath) { loadCef() }

    val cefSummary = when {
        !cefLoaded -> "检测中…"
        cefInstalled -> "已安装 · ${DownloadManager.formatBytes(cefBytes)} 内核 / ${DownloadManager.formatBytes(cefCacheBytes)} 缓存"
        else -> "未安装（首次打开需登录或浏览器源时自动下载）"
    }

    SettingsCollapsibleCard(
        title = "内嵌浏览器内核（JCEF）",
        cardKey = "plugin.browser",
        summary = cefSummary,
        help = "用于登录源站与通过 Cloudflare 校验。首次需要时自动下载到 ${PluginPaths.browserDir().absolutePath}。",
        statusColor = if (cefInstalled) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "Chromium 浏览器插件",
            desc = if (cefInstalled) cefPath else "未安装",
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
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
                SettingsButton(
                    danger = true,
                    enabled = !cefBusy && cefLoaded && (cefBytes > 0 || cefCacheBytes > 0),
                    onClick = {
                        confirm(
                            "删除内嵌浏览器内核与缓存（约 ${DownloadManager.formatBytes(cefBytes + cefCacheBytes)}）。" +
                                "删除后需要登录的源将暂停使用，直到再次自动下载。",
                        ) {
                            cefBusy = true
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) { CefRuntime.removeRuntime() }
                                    loadCef()
                                    val msg = if (result.remainingBytes > 0L) {
                                        "已释放 ${DownloadManager.formatBytes(result.freedBytes)}，部分文件正被占用，请重启后再试。"
                                    } else {
                                        "已移除浏览器内核与缓存（释放 ${DownloadManager.formatBytes(result.freedBytes)}）。"
                                    }
                                    say(msg, result.remainingBytes > 0L)
                                } finally {
                                    cefBusy = false
                                }
                            }
                        }
                    },
                ) {
                    val active = !cefBusy && cefLoaded && (cefBytes > 0 || cefCacheBytes > 0)
                    MixText(
                        "移除内核",
                        color = if (active) Tokens.Color.Danger else Tokens.Color.TextTertiary,
                        fontSize = 12.5.sp,
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(12.dp))

    // 5. 统一插件存放根目录（默认收起）
    val asciiOk = PluginPaths.isPureAsciiPath(pluginRootPath)
    SettingsCollapsibleCard(
        title = "统一插件存放根目录",
        cardKey = "plugin.root",
        summary = "$pluginRootPath${if (asciiOk) "" else "（含非英文字符）"}",
        help = "子目录自动归类：browser/（内嵌浏览器内核）· translate/（翻译与 OCR）· upscale/（超分模型）。若系统用户名为中文，默认自动回退到 C:\\ProgramData\\Gamanga\\plugins。",
        statusColor = if (asciiOk) Tokens.Color.Success else Tokens.Color.Warning,
        defaultExpanded = false,
    ) {
        SettingsRow(
            title = "纯英文插件目录",
            desc = buildString {
                append(pluginRootPath)
                if (isCustomRoot) append("（自定义）")
            },
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SettingsButton(
                    onClick = {
                        val dlg = fileDialog
                        if (dlg != null) {
                            dlg.open(
                                AppFileDialogRequest(
                                    mode = AppFileDialogMode.OPEN_DIRECTORY,
                                    title = "选择纯英文插件存放目录",
                                    confirmText = "选择此文件夹",
                                    initialDir = File(pluginRootPath),
                                    scopeKey = "plugin-root",
                                    onPickFiles = { files -> files.firstOrNull()?.let(::applyPluginRoot) },
                                )
                            )
                        } else {
                            showDirectoryDialog("选择纯英文插件存放目录")?.let(::applyPluginRoot)
                        }
                    },
                ) { MixText("更改…", fontSize = 12.5.sp) }
                if (isCustomRoot) {
                    SettingsTextButton(onClick = { applyPluginRoot(null) }) {
                        MixText("恢复默认", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
                    }
                }
                SettingsTextButton(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            val root = PluginPaths.ensureSubdirs()
                            runCatching { ProcessBuilder("explorer.exe", root.absolutePath).start() }
                        }
                    },
                ) { MixText("打开目录", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
            }
        }
    }
}

private data class CefTuple(
    val path: String,
    val installed: Boolean,
    val runtimeBytes: Long,
    val cacheBytes: Long,
)
