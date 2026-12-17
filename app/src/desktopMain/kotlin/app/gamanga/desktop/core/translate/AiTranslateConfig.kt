package app.gamanga.desktop.core.translate

import app.gamanga.desktop.data.LibraryRepository
import app.gamanga.desktop.data.SourceConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 兼容 OpenAI API 协议的常用服务商预设。
 */
enum class AiProviderPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val defaultModel: String,
    val hint: String,
    val requiresApiKey: Boolean = true,
    val defaultApiKey: String = "",
) {
    BILIBILI_INDEX_TRANSLATE(
        id = "bilibili_index",
        label = "B站 Index-Translate（免费免翻墙）",
        baseUrl = "https://index-translate.bilibili.com/v1",
        defaultModel = "Index-Translate-35B-A3B",
        hint = "哔哩哔哩官方免费多模态/文本翻译接口，国内直连免翻墙、免 Key，支持 35B-A3B / 9B / 2B",
        requiresApiKey = false,
        defaultApiKey = "index",
    ),
    OPENAI(
        id = "openai",
        label = "OpenAI",
        baseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini",
        hint = "官方接口，支持视觉识图与漫画翻译",
    ),
    XIAOMI_MIMO(
        id = "xiaomi_mimo",
        label = "小米 MiMo（按量付费）",
        baseUrl = "https://api.xiaomimimo.com/v1",
        defaultModel = "mimo-v2.6-pro",
        hint = "小米 MiMo 开放平台，原生多模态视觉理解（sk- 开头密钥）",
    ),
    XIAOMI_MIMO_TOKEN_PLAN(
        id = "xiaomi_mimo_tp",
        label = "小米 MiMo（Token Plan）",
        baseUrl = "https://token-plan-cn.xiaomimimo.com/v1",
        defaultModel = "mimo-v2.6-pro",
        hint = "小米 MiMo 套餐订阅通道（tp- / ttp- 开头密钥）",
    ),
    GEMINI(
        id = "gemini",
        label = "Google Gemini",
        baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        defaultModel = "gemini-2.5-flash",
        hint = "Gemini OpenAI 兼容端点，多语言漫画识图速度快",
    ),
    DEEPSEEK(
        id = "deepseek",
        label = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        defaultModel = "deepseek-chat",
        hint = "DeepSeek OpenAI 兼容接口（需所选模型支持视觉输入）",
    ),
    QWEN(
        id = "qwen",
        label = "通义千问 (Qwen)",
        baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        defaultModel = "qwen-vl-max",
        hint = "阿里云百炼 OpenAI 兼容端点，推荐 qwen-vl-max / qwen-vl-plus",
    ),
    SILICONFLOW(
        id = "siliconflow",
        label = "硅基流动 (SiliconFlow)",
        baseUrl = "https://api.siliconflow.cn/v1",
        defaultModel = "Qwen/Qwen2.5-VL-72B-Instruct",
        hint = "多模型聚合平台，可选 Qwen2.5-VL 等视觉模型",
    ),
    CUSTOM(
        id = "custom",
        label = "自定义 (OpenAI 兼容)",
        baseUrl = "",
        defaultModel = "",
        hint = "任意兼容 /v1/chat/completions 的中转站或本地服务（如 Ollama / vLLM）",
    );

    companion object {
        fun of(id: String?): AiProviderPreset =
            entries.firstOrNull { it.id == id } ?: OPENAI
    }
}

enum class TranslateTargetLang(
    val code: String,
    val label: String,
    val promptName: String,
    val englishName: String,
) {
    ZH_CN("zh-CN", "简体中文", "简体中文", "Simplified Chinese"),
    ZH_TW("zh-TW", "繁體中文", "繁體中文", "Traditional Chinese"),
    EN("en", "English", "English", "English"),
    JA("ja", "日本語", "日本語", "Japanese");

    companion object {
        fun of(code: String?): TranslateTargetLang =
            entries.firstOrNull { it.code == code || it.name == code } ?: ZH_CN
    }
}

enum class AiTranslateMode(val label: String) {
    FULL_PAGE("整页翻译"),
    REGION("框选区域"),
}

/**
 * 译文气泡排版方向：
 * - [AUTO]：中日文按气泡宽高比自动切换竖排/横排，英文等拉丁语系保持横排；
 * - [VERTICAL]：强制竖排（右到左列）；
 * - [HORIZONTAL]：强制横排。
 */
enum class TranslateTextDirection(val id: String, val label: String) {
    AUTO("auto", "自动"),
    VERTICAL("vertical", "竖排"),
    HORIZONTAL("horizontal", "横排");

    companion object {
        fun of(raw: String?): TranslateTextDirection =
            entries.firstOrNull {
                it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true)
            } ?: AUTO
    }
}

/**
 * 思考强度（OpenAI 兼容 `reasoning_effort` 参数；默认关闭）。
 */
enum class AiReasoningEffort(val apiValue: String, val label: String) {
    OFF("none", "关"),
    LOW("low", "低"),
    MEDIUM("medium", "中"),
    HIGH("high", "高");

    companion object {
        fun of(raw: String?): AiReasoningEffort =
            entries.firstOrNull { it.apiValue.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: OFF
    }
}

data class AiTranslateSettings(
    val enabled: Boolean = false,
    val provider: AiProviderPreset = AiProviderPreset.OPENAI,
    val baseUrl: String = AiProviderPreset.OPENAI.baseUrl,
    val apiKey: String = "",
    val model: String = AiProviderPreset.OPENAI.defaultModel,
    val targetLang: TranslateTargetLang = TranslateTargetLang.ZH_CN,
    val textDirection: TranslateTextDirection = TranslateTextDirection.AUTO,
    val thinkingEnabled: Boolean = false,
    val reasoningEffort: AiReasoningEffort = AiReasoningEffort.OFF,
    val continuousTranslate: Boolean = false,
    val translateTwoPages: Boolean = false,
    val customRules: String = "",
    val savedApiProvider: AiProviderPreset = AiProviderPreset.OPENAI,
    val savedApiBaseUrl: String = AiProviderPreset.OPENAI.baseUrl,
    val savedApiModel: String = AiProviderPreset.OPENAI.defaultModel,
    val customBaseUrl: String = "",
    val customModel: String = "",
) {
    /** 当前是否处于免费翻译模式（如 B 站 Index-Translate）。 */
    val isFreeMode: Boolean
        get() = !provider.requiresApiKey

    /**
     * 实际发送给接口的 Bearer Token。
     *
     * CONSTRAINT: 免费模式与自定义 API 凭据严格隔离——免 Key 预设固定使用内置占位凭据，
     * 绝不读取用户保存的自定义付费 API Key，避免切换免费模式时跨服务泄露凭据。
     */
    val effectiveApiKey: String
        get() = if (!provider.requiresApiKey) provider.defaultApiKey else apiKey.trim()

    /** 允许附带当前认证凭据的目标来源（免费模式强制锁定官方内置端点）。 */
    val authorizedAuthOrigin: String
        get() = if (!provider.requiresApiKey) provider.baseUrl else baseUrl.trim()

    val isReady: Boolean
        get() = baseUrl.isNotBlank() &&
            (!provider.requiresApiKey || effectiveApiKey.isNotBlank()) &&
            model.isNotBlank()

    /** 无损切换「免费翻译（B站）」与「AI API 接口翻译」，保留用户的 API 服务商、自定义地址与模型。 */
    fun switchMode(useFree: Boolean): AiTranslateSettings {
        if (useFree == isFreeMode) return this
        return if (useFree) {
            val free = AiProviderPreset.BILIBILI_INDEX_TRANSLATE
            copy(
                provider = free,
                baseUrl = free.baseUrl,
                model = free.defaultModel,
                savedApiProvider = provider,
                savedApiBaseUrl = baseUrl,
                savedApiModel = model,
                customBaseUrl = if (provider == AiProviderPreset.CUSTOM) baseUrl else customBaseUrl,
                customModel = if (provider == AiProviderPreset.CUSTOM) model else customModel,
            )
        } else {
            val restoredProvider = if (savedApiProvider.requiresApiKey) savedApiProvider else AiProviderPreset.OPENAI
            val restoredUrl = when (restoredProvider) {
                AiProviderPreset.CUSTOM -> customBaseUrl.ifBlank { savedApiBaseUrl }
                else -> savedApiBaseUrl.ifBlank { restoredProvider.baseUrl }
            }
            val restoredModel = when (restoredProvider) {
                AiProviderPreset.CUSTOM -> customModel.ifBlank { savedApiModel }
                else -> savedApiModel.ifBlank { restoredProvider.defaultModel }
            }
            copy(
                provider = restoredProvider,
                baseUrl = restoredUrl,
                model = restoredModel,
            )
        }
    }

    /** 实际发送给接口的思考强度：未开启思考或强度为关时返回 OFF。 */
    val effectiveReasoningEffort: AiReasoningEffort
        get() = if (!thinkingEnabled || reasoningEffort == AiReasoningEffort.OFF) {
            AiReasoningEffort.OFF
        } else {
            reasoningEffort
        }

    /** 仅在开启持续翻译时允许提前预译下一屏（单页为下一页，双页为下一跨页）。 */
    val effectivePrefetchNext: Boolean
        get() = continuousTranslate && translateTwoPages

    companion object {
        const val KEY_ENABLED = "plugin.aiTranslate.enabled"
        const val KEY_PROVIDER = "plugin.aiTranslate.provider"
        const val KEY_BASE_URL = "plugin.aiTranslate.baseUrl"
        const val PREF_CREDENTIAL = "plugin.aiTranslate.credential"
        const val KEY_MODEL = "plugin.aiTranslate.model"
        const val KEY_TARGET_LANG = "plugin.aiTranslate.targetLang"
        const val KEY_TEXT_DIRECTION = "plugin.aiTranslate.textDirection"
        const val KEY_THINKING_ENABLED = "plugin.aiTranslate.thinkingEnabled"
        const val KEY_REASONING_EFFORT = "plugin.aiTranslate.reasoningEffort"
        const val KEY_CONTINUOUS_TRANSLATE = "plugin.aiTranslate.continuousTranslate"
        const val KEY_TRANSLATE_TWO_PAGES = "plugin.aiTranslate.translateTwoPages"
        const val KEY_CUSTOM_RULES = "plugin.aiTranslate.customRules"
        const val KEY_SAVED_API_PROVIDER = "plugin.aiTranslate.savedApiProvider"
        const val KEY_SAVED_API_BASE_URL = "plugin.aiTranslate.savedApiBaseUrl"
        const val KEY_SAVED_API_MODEL = "plugin.aiTranslate.savedApiModel"
        const val KEY_CUSTOM_BASE_URL = "plugin.aiTranslate.customBaseUrl"
        const val KEY_CUSTOM_MODEL = "plugin.aiTranslate.customModel"
    }
}

/**
 * 持续翻译前瞻缓冲调度：统计当前可见页之后连续已就绪（已译或正在译）的页数，
 * 若留存不足 [minAheadBuffer] 页，则并发补齐接下来最多 [replenishBatch] 页待译页面。
 */
fun computeContinuousPrefetchPages(
    visiblePages: List<Int>,
    totalPages: Int,
    translatedPages: Set<Int>,
    translatingPages: Set<Int>,
    failedPages: Set<Int>,
    minAheadBuffer: Int = 2,
    replenishBatch: Int = 2,
): List<Int> {
    if (totalPages <= 0 || visiblePages.isEmpty() || minAheadBuffer <= 0 || replenishBatch <= 0) {
        return emptyList()
    }
    val anchor = visiblePages.max()
    val start = anchor + 1
    if (start >= totalPages) return emptyList()

    var readyAhead = 0
    var cursor = start
    while (cursor < totalPages && (cursor in translatedPages || cursor in translatingPages)) {
        readyAhead++
        cursor++
    }
    if (readyAhead >= minAheadBuffer) return emptyList()

    val result = ArrayList<Int>(replenishBatch)
    var p = start
    while (p < totalPages && result.size < replenishBatch) {
        if (p !in translatedPages && p !in translatingPages && p !in failedPages) {
            result.add(p)
        }
        p++
    }
    return result
}

data class PrefetchBudget(
    val minAheadBuffer: Int,
    val replenishBatch: Int,
)

/**
 * 计算持续翻译前瞻缓冲预算（按阅读模式、免费/API 引擎与「提前预译」开关自适应）：
 * - 双页模式下下一屏为 2 页跨页，因此无论免费还是 API 引擎，
 *   最小缓冲与单批补齐数均至少为 2 页，确保翻到下一跨页时两页均已预译完成、不会漏译其中一页；
 * - 单页/条漫模式保持轻量节奏，开启「提前预译」时单批补齐 2 页避免停留在 1 页不再补齐。
 */
fun computePrefetchBudget(
    isDoubleMode: Boolean,
    isFreeMode: Boolean,
    prefetchNext: Boolean,
): PrefetchBudget = when {
    isDoubleMode && isFreeMode -> PrefetchBudget(
        minAheadBuffer = if (prefetchNext) 3 else 2,
        replenishBatch = 2,
    )
    isDoubleMode -> PrefetchBudget(
        minAheadBuffer = if (prefetchNext) 4 else 2,
        replenishBatch = 2,
    )
    isFreeMode -> PrefetchBudget(
        minAheadBuffer = if (prefetchNext) 2 else 1,
        replenishBatch = if (prefetchNext) 2 else 1,
    )
    else -> PrefetchBudget(
        minAheadBuffer = if (prefetchNext) 3 else 2,
        replenishBatch = 2,
    )
}

/**
 * 切换「译为 / 排版 / 引擎」任一选项后，判断是否应立即自动重新翻译本页及后续页：
 * - 新配置未启用或未就绪（例如切到未填 Key 的 AI API）：绝不触发翻译；
 * - 开启持续翻译时：仅当持续翻译会话处于运行中（未暂停、非未启动）才触发重译；
 *   暂停持续翻译后切换选项仅清理失效缓存，绝不自动恢复翻译；
 * - 未开启持续翻译时：仅当当前可见页已有译文或正在翻译中才重译，当前无翻译时不触发。
 */
fun shouldAutoRetranslateOnOptionChange(
    nextSettings: AiTranslateSettings,
    continuousSessionActive: Boolean,
    visiblePages: List<Int>,
    translatedPages: Set<Int>,
    translatingPages: Set<Int>,
): Boolean {
    if (!nextSettings.enabled || !nextSettings.isReady || visiblePages.isEmpty()) return false
    if (nextSettings.continuousTranslate) {
        return continuousSessionActive
    }
    return visiblePages.any { it in translatedPages || it in translatingPages }
}

/**
 * 统一漫画翻译规则（所有 OpenAI 兼容服务商共用同一套高质量提示词与结构化输出规范）。
 */
object AiTranslateRules {

    const val RULES_SUMMARY =
        "统一规则：仅提取对白气泡与旁白/注释框及坐标（忽略气泡外手绘拟声词与背景音效字）→ " +
            "自然口语化直译（禁用机翻腔与多余解释）→ 保留语气标点 → 强制结构化 JSON 返回（含原位覆盖坐标）。"

    fun buildSystemPrompt(
        targetLang: TranslateTargetLang,
        mode: AiTranslateMode,
        readingOrderRtl: Boolean,
        customRules: String = "",
    ): String {
        val orderRule = when {
            mode == AiTranslateMode.REGION -> "按框选区域内从右到左、从上到下的自然阅读顺序逐一提取所有气泡，切勿遗漏相邻或跨分镜的任意气泡。"
            readingOrderRtl -> "这是漫画页面，请严格按从右到左、从上到下的分镜与气泡阅读顺序编号，完整覆盖整页所有气泡与旁白框。"
            else -> "请按从上到下、从左到右的分镜与气泡阅读顺序编号，完整覆盖整页所有气泡与旁白框。"
        }
        val extra = customRules.trim()
        return buildString {
            appendLine("你是一名专业的多语言漫画翻译与文字定位专家。请识别图片中的全部漫画文字，并严格翻译为目标语言：${targetLang.promptName}（${targetLang.code}）。")
            appendLine("请严格遵守以下统一翻译规则：")
            appendLine("1. 目标语言绝对锁定（最高优先级）：无论原图是什么语言，也无论同一张图内是否混杂了多种语言（例如中文对白与日文拟声词并存、中英混排或日英混排），所有条目的 \"translated\" 字段都必须 100% 全部使用【${targetLang.promptName}（${targetLang.code}）】输出！严禁受画面中局部拟声词或本系统提示词语言干扰而输出其他语言；若原文不是${targetLang.promptName}，必须完整翻译为${targetLang.promptName}，绝不可原样照抄原文。")
            appendLine("2. 完整提取与顺序：$orderRule 图中只要存在多个气泡或文本框，必须全部逐条列出，绝不可只翻译其中一个。")
            appendLine("3. 翻译风格：对白必须自然口语化、贴合漫画角色语气与上下文情绪，保留省略号、感叹号等停顿语气，避免生硬机翻腔。")
            appendLine("4. 分类提取与忽略外部拟声词：仅提取并翻译对白气泡（dialogue）与旁白/注释框（narration）；严禁提取或翻译气泡外的手绘拟声词、音效字与背景装饰字（如「ケケケ」「ゴゴゴ」「ドーン」「ザッ」等），直接忽略不要输出任何 sfx 条目。")
            appendLine("5. 精准坐标定位（官方标准 box_2d 约束）：每条文字必须返回完整包裹该气泡内全部文字笔画的外接矩形 box_2d: [ymin, xmin, ymax, xmax]（0~1000 整数，原点在图片左上角，ymin < ymax 表示纵向顶部到底部，xmin < xmax 表示横向左侧到右侧）。特别注意：竖排文字为上下纵长形态，ymin 须对齐最顶端笔画、ymax 须完整延伸至最底端最后一个字的底部，严禁只框住顶部一小截或漏掉首尾笔画；同时矩形应停留在气泡内部，严禁向外延伸遮挡人物面部、头发或相邻分镜，严禁将两个气泡合并为一个 box_2d。")
            appendLine("6. 严禁脑补：看不清的字可合理推断或标注「[?]」，不要编造画面中不存在的剧情，不要输出任何寒暄或解释。")
            appendLine("7. 严格紧凑 JSON 输出：仅输出一个合法 JSON 对象，字段名固定如下：")
            appendLine("""{"items":[{"index":1,"kind":"dialogue","box_2d":[120,580,310,740],"original":"<source text>","translated":"<text strictly in ${targetLang.promptName}>"}]}""")
            appendLine("其中 kind 仅允许 dialogue / narration（严禁输出 sfx）；若图中确实没有任何对白或旁白文字，返回 {\"items\":[]}。")
            if (extra.isNotEmpty()) {
                appendLine("8. 用户附加术语与规则：")
                appendLine(extra)
            }
        }.trim()
    }

    fun buildUserInstruction(mode: AiTranslateMode, targetLang: TranslateTargetLang): String {
        val langReinforce = when (targetLang) {
            TranslateTargetLang.JA ->
                "重要：原画に中国語・日本語・英語などが混在していても、すべての \"translated\" は必ず自然な日本語のみで出力してください（中国語をそのまま残さないこと）。"
            TranslateTargetLang.EN ->
                "IMPORTANT: Output every \"translated\" field strictly in natural English only, regardless of mixed languages in the image."
            TranslateTargetLang.ZH_TW ->
                "重要：無論原圖包含哪種語言或混合語言，所有 \"translated\" 欄位必須 100% 輸出自然繁體中文。"
            TranslateTargetLang.ZH_CN ->
                "重要：无论原图包含哪种语言或混合语言，所有 \"translated\" 字段必须 100% 输出自然简体中文。"
        }
        return when (mode) {
            AiTranslateMode.FULL_PAGE ->
                "请识别并按阅读顺序完整翻译整页漫画中的所有对白气泡与旁白为${targetLang.promptName}（忽略气泡外的手绘拟声词与背景音效字），为每个独立气泡标注完整覆盖全部文字笔画的 box_2d [ymin,xmin,ymax,xmax]（0~1000），直接输出紧凑 JSON。$langReinforce"
            AiTranslateMode.REGION ->
                "请识别并翻译这张局部截图中的对白气泡与旁白文字（注意检查左右两侧及跨格的所有气泡，不可合并或漏译，忽略气泡外手绘拟声词与背景音效字）为${targetLang.promptName}。若气泡内有多列竖排或换行文字，box_2d [ymin,xmin,ymax,xmax]（0~1000，相对本裁剪图）必须完整包住整个气泡内的全部文字（从最右列到最左列、最顶字到最底字），严禁只框住其中一列或顶部一小截，直接输出紧凑 JSON。$langReinforce"
        }
    }
}

/**
 * 运行期 AI 翻译配置存储（API Key 经 Windows DPAPI 加密落盘，设置页与所有阅读器窗口共享）。
 */
object AiTranslateStore {
    private val _settings = MutableStateFlow(AiTranslateSettings())
    val settings: StateFlow<AiTranslateSettings> = _settings.asStateFlow()

    fun loadFrom(repository: LibraryRepository): AiTranslateSettings {
        val storedEnabled = repository.getPref(AiTranslateSettings.KEY_ENABLED)
        val storedProvider = repository.getPref(AiTranslateSettings.KEY_PROVIDER)
        val provider = if (storedProvider == null) {
            AiProviderPreset.BILIBILI_INDEX_TRANSLATE
        } else {
            AiProviderPreset.of(storedProvider)
        }
        val storedBaseUrl = repository.getPref(AiTranslateSettings.KEY_BASE_URL)?.trim().orEmpty()
        val storedModel = repository.getPref(AiTranslateSettings.KEY_MODEL)?.trim().orEmpty()
        val rawKey = repository.getPref(AiTranslateSettings.PREF_CREDENTIAL).orEmpty()
        val effort = AiReasoningEffort.of(repository.getPref(AiTranslateSettings.KEY_REASONING_EFFORT))
        val thinkingEnabled = repository.getPref(AiTranslateSettings.KEY_THINKING_ENABLED) == "1"
        val storedContinuous = repository.getPref(AiTranslateSettings.KEY_CONTINUOUS_TRANSLATE)
        val storedTwoPages = repository.getPref(AiTranslateSettings.KEY_TRANSLATE_TWO_PAGES)
        val savedApiProviderRaw = AiProviderPreset.of(repository.getPref(AiTranslateSettings.KEY_SAVED_API_PROVIDER))
        val savedApiProvider = when {
            provider.requiresApiKey -> provider
            savedApiProviderRaw.requiresApiKey -> savedApiProviderRaw
            else -> AiProviderPreset.OPENAI
        }
        val storedSavedApiBaseUrl = repository.getPref(AiTranslateSettings.KEY_SAVED_API_BASE_URL)?.trim().orEmpty()
        val storedSavedApiModel = repository.getPref(AiTranslateSettings.KEY_SAVED_API_MODEL)?.trim().orEmpty()
        val storedCustomBaseUrl = repository.getPref(AiTranslateSettings.KEY_CUSTOM_BASE_URL)?.trim().orEmpty()
        val storedCustomModel = repository.getPref(AiTranslateSettings.KEY_CUSTOM_MODEL)?.trim().orEmpty()
        val resolvedBaseUrl = storedBaseUrl.ifEmpty {
            if (provider == AiProviderPreset.CUSTOM) storedCustomBaseUrl else provider.baseUrl
        }
        val resolvedModel = storedModel.ifEmpty {
            if (provider == AiProviderPreset.CUSTOM) storedCustomModel else provider.defaultModel
        }
        val loaded = AiTranslateSettings(
            enabled = storedEnabled?.let { it == "1" } ?: true,
            provider = provider,
            baseUrl = resolvedBaseUrl,
            apiKey = SourceConfig.unprotectSecret(rawKey),
            model = resolvedModel,
            targetLang = TranslateTargetLang.of(repository.getPref(AiTranslateSettings.KEY_TARGET_LANG)),
            textDirection = TranslateTextDirection.of(repository.getPref(AiTranslateSettings.KEY_TEXT_DIRECTION)),
            thinkingEnabled = thinkingEnabled,
            reasoningEffort = effort,
            continuousTranslate = storedContinuous?.let { it == "1" } ?: true,
            translateTwoPages = storedTwoPages?.let { it == "1" } ?: true,
            customRules = repository.getPref(AiTranslateSettings.KEY_CUSTOM_RULES).orEmpty(),
            savedApiProvider = savedApiProvider,
            savedApiBaseUrl = if (provider.requiresApiKey) resolvedBaseUrl else storedSavedApiBaseUrl.ifEmpty { savedApiProvider.baseUrl },
            savedApiModel = if (provider.requiresApiKey) resolvedModel else storedSavedApiModel.ifEmpty { savedApiProvider.defaultModel },
            customBaseUrl = if (provider == AiProviderPreset.CUSTOM && resolvedBaseUrl.isNotBlank()) resolvedBaseUrl else storedCustomBaseUrl,
            customModel = if (provider == AiProviderPreset.CUSTOM && resolvedModel.isNotBlank()) resolvedModel else storedCustomModel,
        )
        _settings.value = loaded
        return loaded
    }

    fun save(next: AiTranslateSettings, repository: LibraryRepository) {
        val trimmedBase = next.baseUrl.trim()
        val trimmedModel = next.model.trim()
        val savedApiProvider = if (next.provider.requiresApiKey) next.provider else next.savedApiProvider
        val savedApiBaseUrl = if (next.provider.requiresApiKey) trimmedBase else next.savedApiBaseUrl.trim()
        val savedApiModel = if (next.provider.requiresApiKey) trimmedModel else next.savedApiModel.trim()
        val customBaseUrl = if (next.provider == AiProviderPreset.CUSTOM) trimmedBase else next.customBaseUrl.trim()
        val customModel = if (next.provider == AiProviderPreset.CUSTOM) trimmedModel else next.customModel.trim()
        val normalized = next.copy(
            baseUrl = trimmedBase,
            apiKey = next.apiKey.trim(),
            model = trimmedModel,
            customRules = next.customRules.trim(),
            savedApiProvider = savedApiProvider,
            savedApiBaseUrl = savedApiBaseUrl,
            savedApiModel = savedApiModel,
            customBaseUrl = customBaseUrl,
            customModel = customModel,
        )
        _settings.value = normalized
        repository.setPrefAsync(AiTranslateSettings.KEY_ENABLED, if (normalized.enabled) "1" else "0")
        repository.setPrefAsync(AiTranslateSettings.KEY_PROVIDER, normalized.provider.id)
        repository.setPrefAsync(AiTranslateSettings.KEY_BASE_URL, normalized.baseUrl)
        val protectedKey = if (normalized.apiKey.isBlank()) "" else SourceConfig.protectSecret(normalized.apiKey)
        repository.setPrefAsync(AiTranslateSettings.PREF_CREDENTIAL, protectedKey)
        repository.setPrefAsync(AiTranslateSettings.KEY_MODEL, normalized.model)
        repository.setPrefAsync(AiTranslateSettings.KEY_TARGET_LANG, normalized.targetLang.code)
        repository.setPrefAsync(AiTranslateSettings.KEY_TEXT_DIRECTION, normalized.textDirection.id)
        repository.setPrefAsync(AiTranslateSettings.KEY_THINKING_ENABLED, if (normalized.thinkingEnabled) "1" else "0")
        repository.setPrefAsync(AiTranslateSettings.KEY_REASONING_EFFORT, normalized.reasoningEffort.apiValue)
        repository.setPrefAsync(AiTranslateSettings.KEY_CONTINUOUS_TRANSLATE, if (normalized.continuousTranslate) "1" else "0")
        repository.setPrefAsync(AiTranslateSettings.KEY_TRANSLATE_TWO_PAGES, if (normalized.translateTwoPages) "1" else "0")
        repository.setPrefAsync(AiTranslateSettings.KEY_CUSTOM_RULES, normalized.customRules)
        repository.setPrefAsync(AiTranslateSettings.KEY_SAVED_API_PROVIDER, normalized.savedApiProvider.id)
        repository.setPrefAsync(AiTranslateSettings.KEY_SAVED_API_BASE_URL, normalized.savedApiBaseUrl)
        repository.setPrefAsync(AiTranslateSettings.KEY_SAVED_API_MODEL, normalized.savedApiModel)
        repository.setPrefAsync(AiTranslateSettings.KEY_CUSTOM_BASE_URL, normalized.customBaseUrl)
        repository.setPrefAsync(AiTranslateSettings.KEY_CUSTOM_MODEL, normalized.customModel)
    }
}
