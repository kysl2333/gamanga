package app.gamanga.desktop.core.translate

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.gamanga.desktop.core.sanitizeText
import app.gamanga.desktop.model.CropRect
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.isSameOriginUrl
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URI
import java.net.http.HttpTimeoutException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 归一化文字气泡外接框（相对整页图片 0..1 坐标系）。
 */
data class TextBoxRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    /** 将局部框选图内的归一化坐标还原回整页图片 0..1 坐标系。 */
    fun remapFromCrop(crop: CropRect): TextBoxRect = TextBoxRect(
        left = (crop.left + left * crop.width).coerceIn(0f, 1f),
        top = (crop.top + top * crop.height).coerceIn(0f, 1f),
        right = (crop.left + right * crop.width).coerceIn(0f, 1f),
        bottom = (crop.top + bottom * crop.height).coerceIn(0f, 1f),
    )
}

data class AiTranslateItem(
    val index: Int,
    val kind: String,
    val original: String,
    val translated: String,
    val box: TextBoxRect? = null,
    /** 从漫画原图该气泡区域采样得到的真实底色（用于无边框自然抹除原文）。 */
    val bgColorArgb: Int = DEFAULT_BUBBLE_BG,
    /** 与底色自动匹配的文字前景色（浅底深墨、黑底白字）。 */
    val inkColorArgb: Int = DEFAULT_BUBBLE_INK,
    /** 是否为椭圆对白气泡（true 用内切椭圆抹除避免矩形四角遮挡漫画线稿，false 用紧致小圆角矩形）。 */
    val isOval: Boolean = false,
    /** 可选 LaMa 智能擦除生成的背景修补图本地路径（非白底气泡优先贴图抹除原文）。 */
    val inpaintPatchPath: String? = null,
    /** 是否已由原生 OCR/LaMa 侧直接计算好文字前景色，避免 Kotlin 侧二次解码贴图。 */
    val inkColorFromNative: Boolean = false,
) {
    companion object {
        const val DEFAULT_BUBBLE_BG: Int = 0xFFFCFCFD.toInt()
        const val DEFAULT_BUBBLE_INK: Int = 0xFF14171F.toInt()
        const val DARK_BUBBLE_INK: Int = 0xFFF8FAFC.toInt()
    }
}

data class AiTranslateResult(
    val items: List<AiTranslateItem>,
    val rawText: String,
    val thinking: String = "",
    val finishReason: String = "",
    val elapsedMs: Long,
    val model: String,
)

data class AiTestResult(
    val ok: Boolean,
    val message: String,
    val elapsedMs: Long,
)

/**
 * OpenAI 兼容接口视觉翻译客户端：
 * 支持流式 SSE（实时输出思考与正文）、思考强度控制、15,000 Token 预算、重复退化循环熔断、自动模型列表拉取，
 * 以及基于原图采样的气泡底色抹除与原位融入精修。
 */
object AiTranslateClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // CONSTRAINT: B站免费翻译公共接口对单 IP 并发敏感；串行化请求并让前台可见页优先于后台预译，避免并发排队拖慢首屏响应。
    private val freeModeSemaphore = Semaphore(1)
    private val freeModeForegroundWaiters = java.util.concurrent.atomic.AtomicInteger(0)

    private suspend fun <T> withFreeModeGate(
        settings: AiTranslateSettings,
        isPrefetch: Boolean,
        block: suspend () -> T,
    ): T {
        if (!settings.isFreeMode) return block()
        if (!isPrefetch) {
            freeModeForegroundWaiters.incrementAndGet()
            var acquired = false
            try {
                return freeModeSemaphore.withPermit {
                    acquired = true
                    freeModeForegroundWaiters.decrementAndGet()
                    block()
                }
            } finally {
                if (!acquired) {
                    freeModeForegroundWaiters.decrementAndGet()
                }
            }
        }
        while (freeModeForegroundWaiters.get() > 0) {
            delay(80L)
        }
        return freeModeSemaphore.withPermit { block() }
    }

    /**
     * 在 JDK 25 上包装 SSE 阻塞流读取：
     * 1) 协程取消时立即关闭底层 InputStream 唤醒阻塞中的 readLine()，避免泄露 IO 线程与死锁免费翻译信号量；
     * 2) 独立看门狗在空闲或总时长超限时主动关闭流，补齐 JDK-8208693 响应头到达后无流读超时的缺口。
     */
    private suspend fun withCancellableStream(
        stream: InputStream,
        idleTimeoutMs: Long = SSE_IDLE_TIMEOUT_MS,
        totalTimeoutMs: Long = REQUEST_TIMEOUT_SEC * 1000L,
        block: suspend (touchActivity: () -> Unit) -> Unit,
    ) = coroutineScope {
        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val startedMs = lastActivityMs.get()
        val timedOut = AtomicBoolean(false)
        // CONSTRAINT: 必须通过独立子协程的 awaitCancellation() finally 在 Cancelling 阶段立刻关闭流，
        // 若用默认的 Job.invokeOnCompletion(onCancelling=false)，阻塞在 readLine() 的线程永远无法完成，形成死锁。
        val cancelCloser = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                runCatching { stream.close() }
            }
        }
        val watchdog = launch(Dispatchers.Default) {
            while (true) {
                delay(1_000L)
                val now = System.currentTimeMillis()
                if (now - lastActivityMs.get() >= idleTimeoutMs || now - startedMs >= totalTimeoutMs) {
                    timedOut.set(true)
                    runCatching { stream.close() }
                    break
                }
            }
        }
        try {
            stream.use {
                block { lastActivityMs.set(System.currentTimeMillis()) }
            }
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            if (timedOut.get()) {
                throw HttpTimeoutException("SSE 流式读取超时（无响应或总耗时超限）")
            }
            throw t
        } finally {
            watchdog.cancel()
            cancelCloser.cancel()
        }
    }

    private fun validateHttpUri(endpoint: String): URI? {
        val uri = runCatching { URI.create(endpoint) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val REQUEST_TIMEOUT_SEC = 180L
    private const val SSE_IDLE_TIMEOUT_MS = 90_000L
    private const val ERROR_BODY_MAX_BYTES = 64 * 1024
    private const val ERROR_BODY_IDLE_TIMEOUT_MS = 10_000L
    private const val ERROR_BODY_TOTAL_TIMEOUT_MS = 15_000L
    private const val JSON_BODY_MAX_BYTES = 8 * 1024 * 1024
    private const val TEST_TIMEOUT_SEC = 20L
    private const val MODELS_TIMEOUT_SEC = 20L
    internal const val MAX_OUTPUT_TOKENS = 15_000
    private const val SSE_PROGRESS_INTERVAL_MS = 120L
    private const val STREAM_PREVIEW_MAX_CHARS = 4_000

    /**
     * 检测流式输出末尾是否陷入周期性重复退化循环（例如 `〜る〜る〜る...`）。
     * 若末尾连续重复 1..32 字符片段达到 ≥14 次且总长度 ≥80 字符，返回循环起始下标；否则返回 null。
     */
    internal fun detectRepetitionLoop(text: CharSequence): Int? {
        val len = text.length
        if (len < 160) return null
        val scanStart = (len - 640).coerceAtLeast(0)
        for (period in 1..32) {
            if (period * 14 > len - scanStart) break
            var cursor = len - period
            var repeats = 1
            while (cursor - period >= scanStart) {
                var matched = true
                for (i in 0 until period) {
                    if (text[cursor - period + i] != text[len - period + i]) {
                        matched = false
                        break
                    }
                }
                if (!matched) break
                repeats++
                cursor -= period
            }
            val totalSpan = repeats * period
            if (repeats >= 14 && totalSpan >= 80) {
                return cursor
            }
        }
        return null
    }

    private fun clipStreamPreview(text: String): String =
        if (text.length <= STREAM_PREVIEW_MAX_CHARS) text else text.takeLast(STREAM_PREVIEW_MAX_CHARS)

    /** 规范化用户输入的基础链接，统一拼接 `/chat/completions`。 */
    internal fun resolveChatCompletionsUrl(rawBaseUrl: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed/chat/completions"
        }
    }

    /** 规范化模型列表接口地址 `/models`（自动剥离末尾 `/chat/completions`）。 */
    internal fun resolveModelsUrl(rawBaseUrl: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val root = if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
            trimmed.dropLast("/chat/completions".length).trimEnd('/')
        } else if (trimmed.endsWith("/models", ignoreCase = true)) {
            return trimmed
        } else {
            trimmed
        }
        return "$root/models"
    }

    internal fun outboundAuthPolicy(settings: AiTranslateSettings): AuthHeaderPolicy {
        val origin = settings.authorizedAuthOrigin.trim()
        return AuthHeaderPolicy.ExplicitOnly(if (origin.isNotEmpty()) setOf(origin) else emptySet())
    }

    internal fun buildOutboundHeaders(
        settings: AiTranslateSettings,
        targetUrl: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Map<String, String> = buildMap {
        putAll(extraHeaders)
        val authKey = settings.effectiveApiKey
        val authOrigin = settings.authorizedAuthOrigin.trim()
        if (authKey.isNotBlank() && authOrigin.isNotBlank() && isSameOriginUrl(targetUrl, authOrigin)) {
            put("Authorization", "Bearer $authKey")
        }
    }

    /** 拉取 OpenAI 兼容服务商当前账号可用模型列表（GET /models）。 */
    suspend fun fetchModels(settings: AiTranslateSettings): Result<List<String>> = withContext(Dispatchers.IO) {
        val endpoint = resolveModelsUrl(settings.baseUrl)
        if (endpoint.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写 API Base URL"))
        }
        val authKey = settings.effectiveApiKey
        if (settings.provider.requiresApiKey && authKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写 API Key"))
        }
        if (validateHttpUri(endpoint) == null) {
            return@withContext Result.failure(IllegalArgumentException("API 链接格式无效（仅支持 http/https）：$endpoint"))
        }
        try {
            val headers = buildOutboundHeaders(
                settings = settings,
                targetUrl = endpoint,
                extraHeaders = mapOf("Accept" to "application/json"),
            )
            val resp = Http.executeRaw(
                method = "GET",
                url = endpoint,
                headers = headers,
                timeoutMillis = MODELS_TIMEOUT_SEC * 1000L,
                authPolicy = outboundAuthPolicy(settings),
                maxBodyBytes = 4L * 1024L * 1024L,
            )
            val bodyText = resp.body.toString(Charsets.UTF_8)
            if (resp.status !in 200..299) {
                val errDetail = extractApiError(bodyText)
                return@withContext Result.failure(IllegalStateException("HTTP ${resp.status}：$errDetail"))
            }
            val models = parseModelIds(bodyText)
            if (models.isEmpty()) {
                Result.failure(IllegalStateException("接口未返回可用模型列表，请手动填写模型名称"))
            } else {
                Result.success(models)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("获取模型失败：${e.message ?: e::class.simpleName}", e))
        }
    }

    internal fun parseModelIds(responseBody: String): List<String> {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull() ?: return emptyList()
        val arr = (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                is JsonObject -> (el["id"]?.jsonPrimitive?.contentOrNull
                    ?: el["name"]?.jsonPrimitive?.contentOrNull)
                    ?.trim()
                    ?.removePrefix("models/")
                    ?.takeIf { it.isNotEmpty() }
                else -> null
            }
        }.distinct().sorted()
    }

    /** 发送极小文本探活请求，同时校验端点可达性、API Key 有效性与模型名称可用性。 */
    suspend fun testConnection(settings: AiTranslateSettings): AiTestResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val endpoint = resolveChatCompletionsUrl(settings.baseUrl)
        if (endpoint.isBlank()) {
            return@withContext AiTestResult(false, "请先填写 API Base URL", 0L)
        }
        val authKey = settings.effectiveApiKey
        if (settings.provider.requiresApiKey && authKey.isBlank()) {
            return@withContext AiTestResult(false, "请先填写 API Key", 0L)
        }
        if (settings.model.isBlank()) {
            return@withContext AiTestResult(false, "请先填写模型名称", 0L)
        }
        if (validateHttpUri(endpoint) == null) {
            return@withContext AiTestResult(false, "API 链接格式无效（仅支持 http/https）：$endpoint", 0L)
        }

        val payload = buildJsonObject {
            put("model", settings.model.trim())
            put("max_tokens", 16)
            put("temperature", 0)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Reply OK")
                })
            })
        }.toString()

        try {
            val headers = buildOutboundHeaders(
                settings = settings,
                targetUrl = endpoint,
                extraHeaders = mapOf("Content-Type" to "application/json"),
            )
            val resp = Http.executeRaw(
                method = "POST",
                url = endpoint,
                headers = headers,
                body = payload,
                timeoutMillis = TEST_TIMEOUT_SEC * 1000L,
                authPolicy = outboundAuthPolicy(settings),
                maxBodyBytes = 4L * 1024L * 1024L,
            )
            val bodyText = resp.body.toString(Charsets.UTF_8)
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            if (resp.status in 200..299) {
                val reply = extractAssistantContent(bodyText).orEmpty().trim().take(32)
                val suffix = if (reply.isNotEmpty()) " · 返回「$reply」" else ""
                AiTestResult(true, "连接成功（${elapsed}ms$suffix）", elapsed)
            } else {
                val errDetail = extractApiError(bodyText)
                AiTestResult(false, "HTTP ${resp.status}：$errDetail", elapsed)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
            AiTestResult(false, "连接失败：${e.message ?: e::class.simpleName}", elapsed)
        }
    }

    private fun supportsEnableThinkingParam(provider: AiProviderPreset): Boolean =
        provider == AiProviderPreset.QWEN || provider == AiProviderPreset.SILICONFLOW

    private fun isUnknownParamError(errLower: String): Boolean =
        "unknown parameter" in errLower ||
            "unknown field" in errLower ||
            "unrecognized" in errLower ||
            "extra inputs" in errLower

    private fun kotlinx.serialization.json.JsonObjectBuilder.appendReasoningParams(
        settings: AiTranslateSettings,
        includeReasoningEffort: Boolean,
        includeEnableThinking: Boolean,
        temperature: Double = 0.2,
    ) {
        if (settings.isFreeMode) {
            put("temperature", temperature)
            return
        }
        val effectiveEffort = settings.effectiveReasoningEffort
        val thinkingOn = effectiveEffort != AiReasoningEffort.OFF
        if (includeReasoningEffort) {
            put("reasoning_effort", effectiveEffort.apiValue)
        }
        if (includeEnableThinking && supportsEnableThinkingParam(settings.provider)) {
            put("enable_thinking", thinkingOn)
        }
        if (!thinkingOn || !includeReasoningEffort) {
            put("temperature", temperature)
        }
    }

    internal fun buildTranslatePayload(
        settings: AiTranslateSettings,
        dataUrl: String,
        systemPrompt: String,
        userPrompt: String,
        stream: Boolean,
        includeReasoningEffort: Boolean,
        includeMaxTokens: Boolean,
        includeEnableThinking: Boolean = true,
    ): String = buildJsonObject {
        put("model", settings.model.trim())
        put("stream", stream)
        if (includeMaxTokens) {
            put("max_tokens", MAX_OUTPUT_TOKENS)
        }
        appendReasoningParams(
            settings = settings,
            includeReasoningEffort = includeReasoningEffort,
            includeEnableThinking = includeEnableThinking,
            temperature = 0.2,
        )
        put("messages", buildJsonArray {
            add(buildJsonObject {
                put("role", "system")
                put("content", systemPrompt)
            })
            add(buildJsonObject {
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", userPrompt)
                    })
                    add(buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject {
                            put("url", dataUrl)
                        })
                    })
                })
            })
        })
    }.toString()

    /**
     * 流式视觉翻译（SSE `stream: true`）：实时回调 [onProgress] 输出思考过程与回答正文；
     * 若目标中转站不支持 `reasoning_effort` 或高 `max_tokens`（HTTP 400），自动降级参数重试一次。
     */
    suspend fun translateImageStream(
        settings: AiTranslateSettings,
        jpegBytes: ByteArray,
        mode: AiTranslateMode,
        readingOrderRtl: Boolean,
        cropRect: CropRect? = null,
        isPrefetch: Boolean = false,
        onProgress: (thinking: String, rawAnswer: String) -> Unit = { _, _ -> },
    ): Result<AiTranslateResult> = withContext(Dispatchers.IO) {
        withFreeModeGate(settings, isPrefetch) {
            translateImageStreamInternal(settings, jpegBytes, mode, readingOrderRtl, cropRect, onProgress)
        }
    }

    private suspend fun translateImageStreamInternal(
        settings: AiTranslateSettings,
        jpegBytes: ByteArray,
        mode: AiTranslateMode,
        readingOrderRtl: Boolean,
        cropRect: CropRect? = null,
        onProgress: (thinking: String, rawAnswer: String) -> Unit = { _, _ -> },
    ): Result<AiTranslateResult> = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val endpoint = resolveChatCompletionsUrl(settings.baseUrl)
        val authKey = settings.effectiveApiKey
        if (endpoint.isBlank() || (settings.provider.requiresApiKey && authKey.isBlank()) || settings.model.isBlank()) {
            return@withContext Result.failure(IllegalStateException("请先在「设置 → 插件」填写 API 链接、密钥与模型名称"))
        }
        if (validateHttpUri(endpoint) == null) {
            return@withContext Result.failure(IllegalArgumentException("API 链接格式无效（仅支持 http/https）：$endpoint"))
        }

        val base64 = Base64.getEncoder().encodeToString(jpegBytes)
        val dataUrl = "data:image/jpeg;base64,$base64"
        val systemPrompt = AiTranslateRules.buildSystemPrompt(
            targetLang = settings.targetLang,
            mode = mode,
            readingOrderRtl = readingOrderRtl,
            customRules = settings.customRules,
        )
        val userPrompt = AiTranslateRules.buildUserInstruction(mode, settings.targetLang)

        try {
            var includeEffort = !settings.isFreeMode
            var includeEnableThinking = !settings.isFreeMode && supportsEnableThinkingParam(settings.provider)
            var includeMaxTokens = true
            var attempt = 0

            while (attempt < 3) {
                attempt++
                val payload = buildTranslatePayload(
                    settings = settings,
                    dataUrl = dataUrl,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    stream = true,
                    includeReasoningEffort = includeEffort,
                    includeMaxTokens = includeMaxTokens,
                    includeEnableThinking = includeEnableThinking,
                )
                val extraHeaders = buildMap {
                    put("Content-Type", "application/json")
                    put("Accept", "text/event-stream")
                    if (settings.provider == AiProviderPreset.BILIBILI_INDEX_TRANSLATE) {
                        put("User-Agent", "Index-Translate-Client/1.0")
                    }
                }
                val headers = buildOutboundHeaders(settings, endpoint, extraHeaders)

                val attemptResult: Result<AiTranslateResult>? = Http.openStream(
                    method = "POST",
                    url = endpoint,
                    headers = headers,
                    body = payload,
                    connectTimeoutMillis = CONNECT_TIMEOUT_SEC * 1000L,
                    readTimeoutMillis = REQUEST_TIMEOUT_SEC * 1000L,
                    authPolicy = outboundAuthPolicy(settings),
                ) { resp ->
                    val status = resp.status
                    if (status !in 200..299) {
                        // CONSTRAINT: 非 2xx 错误正文必须绑定取消关流、耗时看门狗与字节上限，
                        // 避免慢响应或异常错误页滞留免费翻译许可与 IO 线程。
                        val errBody = Http.readStreamBoundedUtf8(
                            stream = resp.body,
                            maxBytes = ERROR_BODY_MAX_BYTES,
                            idleTimeoutMs = ERROR_BODY_IDLE_TIMEOUT_MS,
                            totalTimeoutMs = ERROR_BODY_TOTAL_TIMEOUT_MS,
                        )
                        val errLower = errBody.lowercase()
                        if (status == 400 && attempt < 3) {
                            val unknownParam = isUnknownParamError(errLower)
                            val dropEffort = includeEffort && ("reasoning_effort" in errLower || "reasoning" in errLower || unknownParam)
                            val dropEnableThinking = includeEnableThinking && ("enable_thinking" in errLower || "thinking" in errLower || unknownParam)
                            val dropMaxTokens = includeMaxTokens && "max_tokens" in errLower
                            if (dropEffort || dropEnableThinking || dropMaxTokens) {
                                if (dropEffort) includeEffort = false
                                if (dropEnableThinking) includeEnableThinking = false
                                if (dropMaxTokens) includeMaxTokens = false
                                return@openStream null
                            }
                        }
                        val errDetail = extractApiError(errBody)
                        return@openStream Result.failure(IllegalStateException("HTTP $status：$errDetail"))
                    }

                    val contentType = resp.firstHeader("Content-Type").orEmpty().lowercase()
                    val rawReasoning = StringBuilder()
                    val rawContent = StringBuilder()
                    var finishReason = ""
                    var lastEmitMs = 0L

                    withCancellableStream(resp.body) { touchActivity ->
                        if (!contentType.contains("event-stream") && contentType.contains("json")) {
                            // 某些代理忽略 stream=true 直接返回整包 JSON（施加字节上限防止异常响应撑爆内存）
                            val fullBody = Http.readStreamBoundedUtf8(
                                stream = resp.body,
                                maxBytes = JSON_BODY_MAX_BYTES,
                                idleTimeoutMs = SSE_IDLE_TIMEOUT_MS,
                                totalTimeoutMs = REQUEST_TIMEOUT_SEC * 1000L,
                            )
                            touchActivity()
                            val parts = extractAssistantResponse(fullBody)
                            rawReasoning.append(parts.reasoning)
                            rawContent.append(parts.content)
                            finishReason = parts.finishReason
                            val (inlineT, cleanC) = splitThinkTags(rawContent.toString())
                            val mergedThink = listOf(rawReasoning.toString().trim(), inlineT).filter { it.isNotEmpty() }.joinToString("\n\n")
                            onProgress(mergedThink, cleanC)
                        } else {
                            val reader = BufferedReader(InputStreamReader(resp.body, Charsets.UTF_8))
                            val nonSseBuf = StringBuilder()
                            var sawSseLine = false
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val line = reader.readLine() ?: break
                                touchActivity()
                                val trimmed = line.trim()
                                if (trimmed.isEmpty()) continue
                                if (trimmed.startsWith("data:")) {
                                    sawSseLine = true
                                    val data = trimmed.removePrefix("data:").trim()
                                    if (data == "[DONE]") break
                                    val delta = parseSseDelta(data) ?: continue
                                    if (delta.reasoning.isNotEmpty()) rawReasoning.append(delta.reasoning)
                                    if (delta.content.isNotEmpty()) rawContent.append(delta.content)
                                    if (delta.finishReason.isNotEmpty()) finishReason = delta.finishReason
                                    val loopAt = detectRepetitionLoop(rawContent)
                                    if (loopAt != null) {
                                        rawContent.setLength(loopAt)
                                        finishReason = "repetition_abort"
                                        break
                                    }
                                    val thinkLoopAt = detectRepetitionLoop(rawReasoning)
                                    if (thinkLoopAt != null) {
                                        rawReasoning.setLength(thinkLoopAt)
                                        finishReason = "repetition_abort"
                                        break
                                    }
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmitMs >= SSE_PROGRESS_INTERVAL_MS) {
                                        lastEmitMs = now
                                        val (inlineT, cleanC) = splitThinkTags(rawContent.toString())
                                        val mergedThink = listOf(rawReasoning.toString().trim(), inlineT)
                                            .filter { it.isNotEmpty() }
                                            .joinToString("\n\n")
                                        onProgress(clipStreamPreview(mergedThink), clipStreamPreview(cleanC))
                                    }
                                } else if (!sawSseLine) {
                                    // CONSTRAINT: 非 SSE 回退缓冲必须施加硬上限，防止异常响应无界增长触发 OOM。
                                    val projected = nonSseBuf.length.toLong() + line.length.toLong() + 1L
                                    if (projected > JSON_BODY_MAX_BYTES.toLong()) {
                                        throw IOException("响应正文超过允许上限（>${JSON_BODY_MAX_BYTES} 字节）")
                                    }
                                    nonSseBuf.append(line).append('\n')
                                }
                            }
                            if (!sawSseLine && nonSseBuf.isNotEmpty()) {
                                val parts = extractAssistantResponse(nonSseBuf.toString())
                                rawReasoning.append(parts.reasoning)
                                rawContent.append(parts.content)
                                finishReason = parts.finishReason
                            }
                        }
                    }

                    val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                    val (inlineThink, cleanContent) = splitThinkTags(rawContent.toString())
                    val combinedThinking = listOf(rawReasoning.toString().trim(), inlineThink)
                        .filter { it.isNotEmpty() }
                        .joinToString("\n\n")
                    onProgress(combinedThinking, cleanContent)
                    val items = parseTranslationItems(cleanContent, cropRect)
                    Result.success(
                        AiTranslateResult(
                            items = items,
                            rawText = if (cleanContent.isNotBlank()) cleanContent else if (combinedThinking.isNotEmpty()) "" else rawContent.toString(),
                            thinking = combinedThinking,
                            finishReason = finishReason,
                            elapsedMs = elapsed,
                            model = settings.model.trim(),
                        )
                    )
                }
                if (attemptResult != null) {
                    return@withContext attemptResult
                }
            }
            Result.failure(IllegalStateException("翻译请求重试后仍未成功"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("翻译请求失败：${e.message ?: e::class.simpleName}", e))
        }
    }

    /** 将已解码的漫画页（或局部框选区域）编码为内存 PNG 字节，供零磁盘本地 OCR 通道直接传递。 */
    fun encodeBitmapToPngBytes(bitmap: ImageBitmap, cropNormalized: CropRect? = null): ByteArray {
        val skia = bitmap.asSkiaBitmap()
        if (cropNormalized == null) {
            return org.jetbrains.skia.Image.makeFromBitmap(skia).use { img ->
                val encoded = img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)
                    ?: throw IllegalStateException("PNG 编码失败")
                encoded.use { it.bytes }
            }
        }
        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val sx = floor(cropNormalized.left * srcW).toInt().coerceIn(0, srcW - 1)
        val sy = floor(cropNormalized.top * srcH).toInt().coerceIn(0, srcH - 1)
        val ex = ceil(cropNormalized.right * srcW).toInt().coerceIn(sx + 1, srcW)
        val ey = ceil(cropNormalized.bottom * srcH).toInt().coerceIn(sy + 1, srcH)
        val cropW = (ex - sx).coerceAtLeast(1)
        val cropH = (ey - sy).coerceAtLeast(1)
        return org.jetbrains.skia.Surface.makeRasterN32Premul(cropW, cropH).use { surface ->
            val canvas = surface.canvas
            canvas.clear(0xFFFFFFFF.toInt())
            org.jetbrains.skia.Image.makeFromBitmap(skia).use { img ->
                canvas.drawImageRect(
                    image = img,
                    src = org.jetbrains.skia.Rect.makeXYWH(sx.toFloat(), sy.toFloat(), cropW.toFloat(), cropH.toFloat()),
                    dst = org.jetbrains.skia.Rect.makeXYWH(0f, 0f, cropW.toFloat(), cropH.toFloat()),
                )
            }
            surface.makeImageSnapshot().use { snap ->
                snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                    ?: throw IllegalStateException("PNG 编码失败")
            }
        }
    }

    /** 将已解码的漫画页（或局部框选区域）写出为临时 PNG，供传统文件接口 OCR Sidecar 读取。 */
    fun writeBitmapToTempPng(bitmap: ImageBitmap, cropNormalized: CropRect? = null): File {
        val bytes = encodeBitmapToPngBytes(bitmap, cropNormalized = cropNormalized)
        val tmp = File.createTempFile("gamanga-ocr-page-", ".png")
        tmp.writeBytes(bytes)
        return tmp
    }

    /** 根据 LaMa 擦除贴图的平均亮度选择高对比度文字色（深色背景用白字，浅色背景用黑字）。 */
    fun estimatePatchInkColor(patchPath: String): Int {
        val file = File(patchPath)
        val darkInk = 0xFF14161A.toInt()
        val lightInk = 0xFFF8FAFC.toInt()
        if (!file.isFile) return darkInk
        return runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(file.readBytes()).use { img ->
                org.jetbrains.skia.Bitmap().use { bmp ->
                    bmp.allocN32Pixels(img.width.coerceAtLeast(1), img.height.coerceAtLeast(1))
                    img.readPixels(bmp)
                    val stepX = (bmp.width / 8).coerceAtLeast(1)
                    val stepY = (bmp.height / 8).coerceAtLeast(1)
                    var lumaSum = 0.0
                    var count = 0
                    var y = stepY / 2
                    while (y < bmp.height) {
                        var x = stepX / 2
                        while (x < bmp.width) {
                            val c = bmp.getColor(x, y)
                            val r = (c ushr 16) and 0xFF
                            val g = (c ushr 8) and 0xFF
                            val b = c and 0xFF
                            lumaSum += 0.299 * r + 0.587 * g + 0.114 * b
                            count++
                            x += stepX
                        }
                        y += stepY
                    }
                    if (count > 0 && (lumaSum / count) < 128.0) lightInk else darkInk
                }
            }
        }.getOrDefault(darkInk)
    }

    /**
     * 纯文本流式翻译（配合本地 Rust OCR Sidecar）：
     * 仅向 LLM 发送已识别的编号原文 JSON，不上传图片，默认关闭思考以最低延迟返回译文，
     * 并将译文按编号精确映射回本地 OCR 检出的坐标与 LaMa 擦除贴图。
     */
    suspend fun translateOcrRegionsStream(
        settings: AiTranslateSettings,
        regions: List<LocalOcrDetectedRegion>,
        readingOrderRtl: Boolean,
        ocrElapsedMs: Long = 0L,
        providerLabel: String = "local-ocr",
        isPrefetch: Boolean = false,
        onProgress: (thinking: String, rawAnswer: String) -> Unit = { _, _ -> },
    ): Result<AiTranslateResult> = withContext(Dispatchers.IO) {
        withFreeModeGate(settings, isPrefetch) {
            translateOcrRegionsStreamInternal(settings, regions, readingOrderRtl, ocrElapsedMs, providerLabel, onProgress)
        }
    }

    private suspend fun translateOcrRegionsStreamInternal(
        settings: AiTranslateSettings,
        regions: List<LocalOcrDetectedRegion>,
        readingOrderRtl: Boolean,
        ocrElapsedMs: Long = 0L,
        providerLabel: String = "local-ocr",
        onProgress: (thinking: String, rawAnswer: String) -> Unit = { _, _ -> },
    ): Result<AiTranslateResult> = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val endpoint = resolveChatCompletionsUrl(settings.baseUrl)
        val authKey = settings.effectiveApiKey
        if (endpoint.isBlank() || (settings.provider.requiresApiKey && authKey.isBlank()) || settings.model.isBlank()) {
            return@withContext Result.failure(IllegalStateException("请先在「设置 → 插件」填写 API 链接、密钥与模型名称"))
        }
        if (validateHttpUri(endpoint) == null) {
            return@withContext Result.failure(IllegalArgumentException("API 链接格式无效（仅支持 http/https）：$endpoint"))
        }

        val orderHint = if (readingOrderRtl) "从右到左、从上到下" else "从左到右、从上到下"
        val glossary = settings.customRules.trim().takeIf { it.isNotEmpty() }?.let { "\n额外术语/风格约束：$it" }.orEmpty()
        val isBilibiliIndex = settings.provider == AiProviderPreset.BILIBILI_INDEX_TRANSLATE

        fun buildOcrRequestBody(
            temperature: Double,
            includeMaxTokens: Boolean,
            includeEffort: Boolean,
            includeEnableThinking: Boolean,
        ): String = if (isBilibiliIndex) {
            // CONSTRAINT: Bilibili Index-Translate 官方接口规范要求单条 user 消息 + {"1":"..."} 扁平键值 JSON 原位翻译 + 英文目标语言名。
            val flatJson = buildJsonObject {
                regions.forEach { r -> put(r.index.toString(), r.text) }
            }.toString()
            val glossaryEn = settings.customRules.trim().takeIf { it.isNotEmpty() }
                ?.let { " Terminology/style notes: $it." }.orEmpty()
            val prompt = "Translate every value in the following JSON object into natural, colloquial ${settings.targetLang.englishName} (${settings.targetLang.promptName}) manga dialogue. Keep all numeric keys strictly unchanged and output ONLY the translated JSON object.$glossaryEn\n\n$flatJson"
            buildJsonObject {
                put("model", settings.model.trim())
                put("stream", true)
                if (includeMaxTokens) put("max_tokens", MAX_OUTPUT_TOKENS)
                appendReasoningParams(
                    settings = settings,
                    includeReasoningEffort = includeEffort,
                    includeEnableThinking = includeEnableThinking,
                    temperature = temperature,
                )
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", prompt)
                    })
                })
            }.toString()
        } else {
            val systemPrompt = buildString {
                append("你是专业漫画对白翻译助手。用户已通过本地 OCR 提取了本页漫画的对白文本（按").append(orderHint).append("编号）。\n")
                append("【目标语言绝对锁定】：必须将每一条原文准确、自然、口语化地翻译为「").append(settings.targetLang.promptName).append("（").append(settings.targetLang.englishName).append("）」，严禁保留原语言或混杂其他语种。\n")
                append("请严格输出 JSON 对象，格式为：{\"items\":[{\"index\":1,\"translated\":\"译文\"}]}，保持 index 与输入一一对应，不要输出任何额外解释。")
                append(glossary)
            }
            val userPayload = buildJsonObject {
                put("target_lang", "${settings.targetLang.englishName} (${settings.targetLang.promptName})")
                put("items", buildJsonArray {
                    regions.forEach { r ->
                        add(buildJsonObject {
                            put("index", r.index)
                            put("kind", r.kind)
                            put("original", r.text)
                        })
                    }
                })
            }.toString()
            buildJsonObject {
                put("model", settings.model.trim())
                put("stream", true)
                if (includeMaxTokens) put("max_tokens", MAX_OUTPUT_TOKENS)
                appendReasoningParams(
                    settings = settings,
                    includeReasoningEffort = includeEffort,
                    includeEnableThinking = includeEnableThinking,
                    temperature = temperature,
                )
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", userPayload)
                    })
                })
            }.toString()
        }

        try {
            var includeMaxTokens = true
            var includeEffort = !settings.isFreeMode
            var includeEnableThinking = !settings.isFreeMode && supportsEnableThinkingParam(settings.provider)
            var temperature = 0.2
            var repetitionRetried = false
            var attempt = 0
            while (attempt < 3) {
                attempt++
                val requestBody = buildOcrRequestBody(temperature, includeMaxTokens, includeEffort, includeEnableThinking)
                val extraHeaders = buildMap {
                    put("Content-Type", "application/json")
                    put("Accept", "text/event-stream")
                    if (isBilibiliIndex) put("User-Agent", "Index-Translate-Client/1.0")
                }
                val headers = buildOutboundHeaders(settings, endpoint, extraHeaders)

                val attemptResult: Result<AiTranslateResult>? = Http.openStream(
                    method = "POST",
                    url = endpoint,
                    headers = headers,
                    body = requestBody,
                    connectTimeoutMillis = CONNECT_TIMEOUT_SEC * 1000L,
                    readTimeoutMillis = REQUEST_TIMEOUT_SEC * 1000L,
                    authPolicy = outboundAuthPolicy(settings),
                ) { resp ->
                    val status = resp.status
                    if (status !in 200..299) {
                        // CONSTRAINT: 非 2xx 错误正文必须绑定取消关流、耗时看门狗与字节上限，
                        // 避免慢响应或异常错误页滞留免费翻译许可与 IO 线程。
                        val errBody = Http.readStreamBoundedUtf8(
                            stream = resp.body,
                            maxBytes = ERROR_BODY_MAX_BYTES,
                            idleTimeoutMs = ERROR_BODY_IDLE_TIMEOUT_MS,
                            totalTimeoutMs = ERROR_BODY_TOTAL_TIMEOUT_MS,
                        )
                        val errLower = errBody.lowercase()
                        if (status == 400 && attempt < 3) {
                            val unknownParam = isUnknownParamError(errLower)
                            val dropEffort = includeEffort && ("reasoning_effort" in errLower || "reasoning" in errLower || unknownParam)
                            val dropEnableThinking = includeEnableThinking && ("enable_thinking" in errLower || "thinking" in errLower || unknownParam)
                            val dropMaxTokens = includeMaxTokens && "max_tokens" in errLower
                            if (dropEffort || dropEnableThinking || dropMaxTokens) {
                                if (dropEffort) includeEffort = false
                                if (dropEnableThinking) includeEnableThinking = false
                                if (dropMaxTokens) includeMaxTokens = false
                                return@openStream null
                            }
                        }
                        return@openStream Result.failure(IllegalStateException("HTTP $status：${extractApiError(errBody)}"))
                    }

                    val contentType = resp.firstHeader("Content-Type").orEmpty().lowercase()
                    val rawReasoning = StringBuilder()
                    val rawContent = StringBuilder()
                    var finishReason = ""
                    var lastEmitMs = 0L

                    withCancellableStream(resp.body) { touchActivity ->
                        if (!contentType.contains("event-stream") && contentType.contains("json")) {
                            val fullBody = Http.readStreamBoundedUtf8(
                                stream = resp.body,
                                maxBytes = JSON_BODY_MAX_BYTES,
                                idleTimeoutMs = SSE_IDLE_TIMEOUT_MS,
                                totalTimeoutMs = REQUEST_TIMEOUT_SEC * 1000L,
                            )
                            touchActivity()
                            val parts = extractAssistantResponse(fullBody)
                            rawReasoning.append(parts.reasoning)
                            rawContent.append(parts.content)
                            finishReason = parts.finishReason
                            detectRepetitionLoop(rawContent)?.let { loopAt ->
                                rawContent.setLength(loopAt)
                                finishReason = "repetition_abort"
                            }
                            val (inlineT, cleanC) = splitThinkTags(rawContent.toString())
                            val mergedThink = listOf(rawReasoning.toString().trim(), inlineT).filter { it.isNotEmpty() }.joinToString("\n\n")
                            onProgress(clipStreamPreview(mergedThink), clipStreamPreview(cleanC))
                        } else {
                            val reader = BufferedReader(InputStreamReader(resp.body, Charsets.UTF_8))
                            val nonSseBuf = StringBuilder()
                            var sawSseLine = false
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val line = reader.readLine() ?: break
                                touchActivity()
                                val trimmed = line.trim()
                                if (trimmed.isEmpty()) continue
                                if (trimmed.startsWith("data:")) {
                                    sawSseLine = true
                                    val data = trimmed.removePrefix("data:").trim()
                                    if (data == "[DONE]") break
                                    val delta = parseSseDelta(data) ?: continue
                                    if (delta.reasoning.isNotEmpty()) rawReasoning.append(delta.reasoning)
                                    if (delta.content.isNotEmpty()) rawContent.append(delta.content)
                                    if (delta.finishReason.isNotEmpty()) finishReason = delta.finishReason
                                    val loopAt = detectRepetitionLoop(rawContent)
                                    if (loopAt != null) {
                                        // CONSTRAINT: 模型陷入周期性重复输出（如 〜る〜る...）时立即切断 SSE，防止无休止拉流卡死。
                                        rawContent.setLength(loopAt)
                                        finishReason = "repetition_abort"
                                        break
                                    }
                                    val thinkLoopAt = detectRepetitionLoop(rawReasoning)
                                    if (thinkLoopAt != null) {
                                        rawReasoning.setLength(thinkLoopAt)
                                        finishReason = "repetition_abort"
                                        break
                                    }
                                    val now = System.currentTimeMillis()
                                    if (now - lastEmitMs >= SSE_PROGRESS_INTERVAL_MS) {
                                        lastEmitMs = now
                                        val (inlineT, cleanC) = splitThinkTags(rawContent.toString())
                                        val mergedThink = listOf(rawReasoning.toString().trim(), inlineT)
                                            .filter { it.isNotEmpty() }
                                            .joinToString("\n\n")
                                        onProgress(clipStreamPreview(mergedThink), clipStreamPreview(cleanC))
                                    }
                                } else if (!sawSseLine) {
                                    // CONSTRAINT: 非 SSE 回退缓冲必须施加硬上限，防止异常响应无界增长触发 OOM。
                                    val projected = nonSseBuf.length.toLong() + line.length.toLong() + 1L
                                    if (projected > JSON_BODY_MAX_BYTES.toLong()) {
                                        throw IOException("响应正文超过允许上限（>${JSON_BODY_MAX_BYTES} 字节）")
                                    }
                                    nonSseBuf.append(line).append('\n')
                                }
                            }
                            if (!sawSseLine && nonSseBuf.isNotEmpty()) {
                                val parts = extractAssistantResponse(nonSseBuf.toString())
                                rawReasoning.append(parts.reasoning)
                                rawContent.append(parts.content)
                                finishReason = parts.finishReason
                            }
                        }
                    }

                    val (inlineThink, cleanContent) = splitThinkTags(rawContent.toString())
                    val combinedThinking = listOf(rawReasoning.toString().trim(), inlineThink)
                        .filter { it.isNotEmpty() }
                        .joinToString("\n\n")
                    val hasStructured = parseFlatNumberedJsonMap(cleanContent).isNotEmpty() ||
                        parseTranslationItems(cleanContent, preserveExplicitIndex = true).isNotEmpty()
                    if (finishReason == "repetition_abort" && !hasStructured && !repetitionRetried && attempt < 3) {
                        // CONSTRAINT: 触发重复循环熔断且未截得有效 JSON 时，关闭思考参数并提高采样温度重试一次跳出贪心死循环。
                        repetitionRetried = true
                        includeEffort = false
                        includeEnableThinking = false
                        temperature = 0.55
                        return@openStream null
                    }
                    onProgress(combinedThinking, clipStreamPreview(cleanContent))
                    val mergedItems = mergeOcrTranslations(regions, cleanContent)
                    val elapsed = (System.currentTimeMillis() - started + ocrElapsedMs).coerceAtLeast(1L)
                    Result.success(
                        AiTranslateResult(
                            items = mergedItems,
                            rawText = if (cleanContent.isNotBlank()) cleanContent else if (combinedThinking.isNotEmpty()) "" else rawContent.toString(),
                            thinking = combinedThinking,
                            finishReason = finishReason,
                            elapsedMs = elapsed,
                            model = "${settings.model.trim()} + OCR($providerLabel)",
                        ),
                    )
                }
                if (attemptResult != null) {
                    return@withContext attemptResult
                }
            }
            Result.failure(IllegalStateException("本地 OCR 协同翻译重试后仍未成功"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(IllegalStateException("本地 OCR 协同翻译失败：${e.message ?: e::class.simpleName}", e))
        }
    }

    internal fun mergeOcrTranslations(
        regions: List<LocalOcrDetectedRegion>,
        rawLlmText: String,
    ): List<AiTranslateItem> {
        val flatMap = parseFlatNumberedJsonMap(rawLlmText)
        if (flatMap.isNotEmpty()) {
            return regions.map { r ->
                val translated = flatMap[r.index]?.takeIf { it.isNotBlank() } ?: r.text
                AiTranslateItem(
                    index = r.index,
                    kind = r.kind,
                    original = r.text,
                    translated = translated,
                    box = r.box,
                    inkColorArgb = r.inkColorArgb ?: AiTranslateItem.DEFAULT_BUBBLE_INK,
                    isOval = r.isWhiteBubble && r.inpaintPatchPath == null,
                    inpaintPatchPath = r.inpaintPatchPath,
                    inkColorFromNative = r.inkColorArgb != null,
                )
            }
        }
        val parsed = parseTranslationItems(rawLlmText, preserveExplicitIndex = true)
        val byIndex = parsed.associateBy { it.index }
        val allowPositionalFallback = parsed.size == regions.size
        return regions.mapIndexed { pos, r ->
            val translated = byIndex[r.index]?.translated?.takeIf { it.isNotBlank() }
                ?: (if (allowPositionalFallback) parsed.getOrNull(pos)?.translated?.takeIf { it.isNotBlank() } else null)
                ?: r.text
            AiTranslateItem(
                index = r.index,
                kind = r.kind,
                original = r.text,
                translated = translated,
                box = r.box,
                inkColorArgb = r.inkColorArgb ?: AiTranslateItem.DEFAULT_BUBBLE_INK,
                isOval = r.isWhiteBubble && r.inpaintPatchPath == null,
                inpaintPatchPath = r.inpaintPatchPath,
                inkColorFromNative = r.inkColorArgb != null,
            )
        }
    }

    /** 解析 B 站 Index-Translate 等翻译模型返回的扁平数字键值 JSON（`{"1":"译文1","2":"译文2"}`）。 */
    private fun parseFlatNumberedJsonMap(raw: String): Map<Int, String> {
        val (_, withoutThink) = splitThinkTags(raw)
        val candidate = stripCodeFence(withoutThink.trim())
        val objStart = candidate.indexOf('{')
        val objEnd = candidate.lastIndexOf('}')
        if (objStart < 0 || objEnd <= objStart) return emptyMap()
        val obj = runCatching {
            json.parseToJsonElement(candidate.substring(objStart, objEnd + 1)).jsonObject
        }.getOrNull() ?: return emptyMap()
        if ("items" in obj) return emptyMap()
        val out = LinkedHashMap<Int, String>()
        obj.forEach { (k, v) ->
            val idx = k.trim().toIntOrNull() ?: return@forEach
            val text = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (text.isNotEmpty()) out[idx] = text
        }
        return out
    }

    internal data class AssistantResponseParts(
        val content: String,
        val reasoning: String,
        val finishReason: String,
    )

    internal fun parseSseDelta(dataJson: String): AssistantResponseParts? {
        val root = runCatching { json.parseToJsonElement(dataJson).jsonObject }.getOrNull() ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val finishReason = first["finish_reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val delta = (first["delta"] as? JsonObject) ?: (first["message"] as? JsonObject)
            ?: return AssistantResponseParts("", "", finishReason)
        val content = when (val contentEl = delta["content"]) {
            is JsonPrimitive -> contentEl.contentOrNull.orEmpty()
            is JsonArray -> contentEl.mapNotNull { part ->
                (part as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
            }.joinToString("")
            else -> ""
        }
        val reasoning = (delta["reasoning_content"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: (delta["reasoning"] as? JsonPrimitive)?.contentOrNull
            ?: ""
        return AssistantResponseParts(content = content, reasoning = reasoning, finishReason = finishReason)
    }

    internal fun extractAssistantResponse(responseBody: String): AssistantResponseParts {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
            ?: return AssistantResponseParts("", "", "")
        val choices = root["choices"] as? JsonArray ?: return AssistantResponseParts("", "", "")
        val first = choices.firstOrNull() as? JsonObject ?: return AssistantResponseParts("", "", "")
        val finishReason = first["finish_reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val message = first["message"] as? JsonObject ?: return AssistantResponseParts("", "", finishReason)
        val content = when (val contentEl = message["content"]) {
            is JsonPrimitive -> contentEl.contentOrNull.orEmpty()
            is JsonArray -> contentEl.mapNotNull { part ->
                (part as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull
            }.joinToString("\n")
            else -> ""
        }
        val reasoning = ((message["reasoning_content"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            ?: (message["reasoning"] as? JsonPrimitive)?.contentOrNull
            ?: "").trim()
        return AssistantResponseParts(content = content.trim(), reasoning = reasoning, finishReason = finishReason)
    }

    internal fun extractAssistantContent(responseBody: String): String? =
        extractAssistantResponse(responseBody).content.takeIf { it.isNotEmpty() }

    private val THINK_TAG_REGEX = Regex("(?is)<think>(.*?)</think>")

    /** 拆分模型内联 `<think>...</think>` 思考块，避免思考内容干扰 JSON 解析。 */
    internal fun splitThinkTags(raw: String): Pair<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "" to ""
        val thinks = mutableListOf<String>()
        var remainder = THINK_TAG_REGEX.replace(trimmed) { m ->
            val t = m.groupValues[1].trim()
            if (t.isNotEmpty()) thinks += t
            ""
        }.trim()
        // 兼容部分推理模型省略起始 <think> 标签、直接以 </think> 结束思考的输出格式
        val closeIdx = remainder.indexOf("</think>", ignoreCase = true)
        if (closeIdx >= 0) {
            val head = remainder.substring(0, closeIdx).trim()
            if (head.isNotEmpty()) thinks += head
            remainder = remainder.substring(closeIdx + "</think>".length).trim()
        }
        // 兼容流式进行中或被截断、尚未闭合的 <think> 标签
        val openIdx = remainder.indexOf("<think>", ignoreCase = true)
        if (openIdx >= 0) {
            val tail = remainder.substring(openIdx + "<think>".length).trim()
            if (tail.isNotEmpty()) thinks += tail
            remainder = remainder.substring(0, openIdx).trim()
        }
        return thinks.joinToString("\n\n") to remainder
    }

    internal fun extractApiError(responseBody: String): String {
        val root = runCatching { json.parseToJsonElement(responseBody).jsonObject }.getOrNull()
        val msg = (root?.get("error") as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
            ?: root?.get("message")?.jsonPrimitive?.contentOrNull
        val raw = msg?.take(200) ?: responseBody.trim().take(200).ifEmpty { "服务返回空错误" }
        return sanitizeText(raw)
    }

    /**
     * 解析统一 JSON 译文（兼容 `box_2d` 与 `box`）；支持 `{"items":[...]}`、顶层数组 `[...]`，并自动剥离代码块围栏；
     * 若传入局部框选 [cropRect]，自动将气泡坐标还原至整页 0..1 坐标系。
     */
    internal fun parseTranslationItems(
        raw: String,
        cropRect: CropRect? = null,
        preserveExplicitIndex: Boolean = false,
    ): List<AiTranslateItem> {
        val (_, withoutThink) = splitThinkTags(raw)
        val trimmed = withoutThink.trim()
        if (trimmed.isEmpty()) return emptyList()

        val jsonCandidate = stripCodeFence(trimmed)
        val parsed = parseJsonItemsArray(jsonCandidate, cropRect, preserveExplicitIndex)
        if (parsed != null) return ensureRegionFallbackBoxes(parsed, cropRect)

        // 兜底：模型返回纯文本行时按非空行拆成可读译文条
        val fallbackLines = trimmed.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("```") }
            .mapIndexed { idx, line ->
                AiTranslateItem(
                    index = idx + 1,
                    kind = "dialogue",
                    original = "",
                    translated = line,
                    box = null,
                )
            }
        return ensureRegionFallbackBoxes(fallbackLines, cropRect)
    }

    /**
     * 局部框选兜底：当模型未返回有效坐标导致译文无法贴回原图时，按选区范围补齐可视化定位框。
     * - 单条译文直接回落至用户框选矩形；
     * - 多条全部缺坐标时按选区宽高比等分排布，避免译文在画面上完全消失。
     */
    private fun ensureRegionFallbackBoxes(
        items: List<AiTranslateItem>,
        cropRect: CropRect?,
    ): List<AiTranslateItem> {
        if (cropRect == null || items.isEmpty()) return items
        if (items.size == 1 && items[0].box == null) {
            val fallback = TextBoxRect(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom)
            return listOf(items[0].copy(box = fallback))
        }
        val missingCount = items.count { it.box == null }
        if (missingCount > 0) {
            val n = items.size
            val horizontalSplit = cropRect.width >= cropRect.height * 1.15f
            return items.mapIndexed { idx, item ->
                if (item.box != null) return@mapIndexed item
                val box = if (horizontalSplit) {
                    val colW = cropRect.width / n
                    val right = (cropRect.right - idx * colW).coerceIn(cropRect.left, cropRect.right)
                    val left = (right - colW).coerceIn(cropRect.left, right)
                    TextBoxRect(left = left, top = cropRect.top, right = right, bottom = cropRect.bottom)
                } else {
                    val rowH = cropRect.height / n
                    val top = (cropRect.top + idx * rowH).coerceIn(cropRect.top, cropRect.bottom)
                    val bottom = (top + rowH).coerceIn(top, cropRect.bottom)
                    TextBoxRect(left = cropRect.left, top = top, right = cropRect.right, bottom = bottom)
                }
                item.copy(box = box)
            }
        }
        return items
    }

    private fun parseJsonItemsArray(
        candidate: String,
        cropRect: CropRect?,
        preserveExplicitIndex: Boolean = false,
    ): List<AiTranslateItem>? {
        val objStart = candidate.indexOf('{')
        val objEnd = candidate.lastIndexOf('}')
        val arrStart = candidate.indexOf('[')
        val arrEnd = candidate.lastIndexOf(']')

        val arr: JsonArray = when {
            objStart >= 0 && objEnd > objStart -> {
                val obj = runCatching { json.parseToJsonElement(candidate.substring(objStart, objEnd + 1)).jsonObject }.getOrNull()
                obj?.get("items")?.let { it as? JsonArray } ?: return null
            }
            arrStart >= 0 && arrEnd > arrStart -> {
                runCatching { json.parseToJsonElement(candidate.substring(arrStart, arrEnd + 1)).jsonArray }.getOrNull()
                    ?: return null
            }
            else -> return null
        }

        val filtered = arr.mapNotNull { el ->
            val itemObj = el as? JsonObject ?: return@mapNotNull null
            val translated = itemObj["translated"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (translated.isEmpty()) return@mapNotNull null
            val original = itemObj["original"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val kind = itemObj["kind"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "dialogue" }
            val kindLower = kind.lowercase()
            if (kindLower == "sfx" || kindLower == "sound_effect" || kindLower == "onomatopoeia") {
                return@mapNotNull null
            }
            val rawBox = parseBoxRect((itemObj["box_2d"] as? JsonArray) ?: (itemObj["box"] as? JsonArray))
            val fullBox = if (rawBox != null && cropRect != null) rawBox.remapFromCrop(cropRect) else rawBox
            val explicitIdx = itemObj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            AiTranslateItem(index = explicitIdx, kind = kind, original = original, translated = translated, box = fullBox)
        }
        return filtered.mapIndexed { idx, item ->
            val resolvedIdx = if (preserveExplicitIndex && item.index > 0) item.index else (idx + 1)
            item.copy(index = resolvedIdx)
        }
    }

    /** 解析 [ymin, xmin, ymax, xmax]（兼容 0..1000 与 0..1 两种量纲）。 */
    internal fun parseBoxRect(arr: JsonArray?): TextBoxRect? {
        if (arr == null || arr.size < 4) return null
        val nums = (0 until 4).map { arr[it].jsonPrimitive.floatOrNull ?: return null }
        val scale = if (nums.any { it > 1.5f }) 1000f else 1f
        val top = (nums[0] / scale).coerceIn(0f, 1f)
        val left = (nums[1] / scale).coerceIn(0f, 1f)
        val bottom = (nums[2] / scale).coerceIn(0f, 1f)
        val right = (nums[3] / scale).coerceIn(0f, 1f)
        if (right - left < 0.01f || bottom - top < 0.01f) return null
        return TextBoxRect(left = left, top = top, right = right, bottom = bottom)
    }

    /**
     * 基于原图执行 OCR 级气泡精准定位与底色匹配：
     * 1. 对白底封闭气泡执行受限连通域泛洪（遇黑框即停），将覆盖范围严格锁死在气泡内壁、不遮挡人物与线稿；
     * 2. 无封闭黑框的开放文字/拟声词保持紧致外框不盲目膨胀；
     * 3. 判定椭圆/方形形态，避免矩形四角切掉漫画画面；
     * 4. 对重叠气泡执行非重叠切分，避免两段译文叠字无法阅读。
     */
    fun refineItemsWithBitmap(
        items: List<AiTranslateItem>,
        bitmap: ImageBitmap,
        cropBounds: CropRect? = null,
    ): List<AiTranslateItem> {
        val skia = bitmap.asSkiaBitmap()
        val w = skia.width
        val h = skia.height
        if (w <= 4 || h <= 4) return items

        val boundMinX = if (cropBounds != null) floor(cropBounds.left * w).toInt().coerceIn(0, w - 1) else 0
        val boundMinY = if (cropBounds != null) floor(cropBounds.top * h).toInt().coerceIn(0, h - 1) else 0
        val boundMaxX = if (cropBounds != null) ceil(cropBounds.right * w).toInt().coerceIn(boundMinX + 1, w) else w
        val boundMaxY = if (cropBounds != null) ceil(cropBounds.bottom * h).toInt().coerceIn(boundMinY + 1, h) else h

        fun pixelLum(px: Int, py: Int): Int {
            val argb = skia.getColor(px.coerceIn(0, w - 1), py.coerceIn(0, h - 1))
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val bl = argb and 0xFF
            return (r * 299 + g * 587 + bl * 114) / 1000
        }

        fun scanRowStats(py: Int, lx: Int, rx: Int): Triple<Int, Float, Float> {
            val step = ((rx - lx) / 20).coerceAtLeast(1)
            var sum = 0
            var bright = 0
            var dark = 0
            var cnt = 0
            var px = lx
            while (px < rx) {
                val lum = pixelLum(px, py)
                sum += lum
                if (lum >= 220) bright++
                if (lum < 145) dark++
                cnt++
                px += step
            }
            if (cnt == 0) return Triple(255, 1f, 0f)
            return Triple(sum / cnt, bright.toFloat() / cnt, dark.toFloat() / cnt)
        }

        fun scanColStats(px: Int, ty: Int, by: Int): Triple<Int, Float, Float> {
            val step = ((by - ty) / 20).coerceAtLeast(1)
            var sum = 0
            var bright = 0
            var dark = 0
            var cnt = 0
            var py = ty
            while (py < by) {
                val lum = pixelLum(px, py)
                sum += lum
                if (lum >= 220) bright++
                if (lum < 145) dark++
                cnt++
                py += step
            }
            if (cnt == 0) return Triple(255, 1f, 0f)
            return Triple(sum / cnt, bright.toFloat() / cnt, dark.toFloat() / cnt)
        }

        fun isNonBubbleDarkBand(stats: Triple<Int, Float, Float>): Boolean {
            val (avgLum, brightRatio, darkRatio) = stats
            return (brightRatio < 0.25f && avgLum < 150) || darkRatio > 0.72f
        }

        fun isBubbleTextInkBand(stats: Triple<Int, Float, Float>): Boolean {
            val (_, brightRatio, darkRatio) = stats
            return brightRatio >= 0.42f && darkRatio in 0.04f..0.52f
        }

        fun collectSamples(lx: Int, ty: Int, rx: Int, by: Int): ArrayList<Pair<Int, Int>> {
            val stepX = ((rx - lx) / 16).coerceAtLeast(1)
            val stepY = ((by - ty) / 16).coerceAtLeast(1)
            val out = ArrayList<Pair<Int, Int>>(256)
            var py = ty
            while (py < by) {
                var px = lx
                while (px < rx) {
                    val argb = skia.getColor(px, py)
                    val r = (argb shr 16) and 0xFF
                    val g = (argb shr 8) and 0xFF
                    val bl = argb and 0xFF
                    val lum = (r * 299 + g * 587 + bl * 114) / 1000
                    out += (lum to (0xFF000000.toInt() or (r shl 16) or (g shl 8) or bl))
                    px += stepX
                }
                py += stepY
            }
            return out
        }

        /**
         * 受限气泡内白底连通域泛洪（步长 2~3px）：
         * 仅在封闭黑框气泡内部生效；若泛洪大规模触碰外扩限制边界（说明无封闭框），则返回 null 走保守路径。
         */
        val isMultiBubbleCrop = cropBounds != null && items.size > 1
        fun detectClosedWhiteBubbleInterior(lx: Int, ty: Int, rx: Int, by: Int): IntArray? {
            val bw = (rx - lx).coerceAtLeast(1)
            val bh = (by - ty).coerceAtLeast(1)
            val step = (maxOf(w, h) / 420).coerceIn(2, 4)
            val padLimX = if (isMultiBubbleCrop) {
                (bw * 0.35f).roundToInt().coerceIn(step * 3, (w * 0.05f).roundToInt().coerceAtLeast(step * 4))
            } else {
                maxOf((bw * 0.55f).roundToInt(), (w * 0.08f).roundToInt())
                    .coerceIn(step * 4, (w * 0.14f).roundToInt().coerceAtLeast(step * 6))
            }
            val padLimY = if (isMultiBubbleCrop) {
                (bh * 0.35f).roundToInt().coerceIn(step * 3, (h * 0.05f).roundToInt().coerceAtLeast(step * 4))
            } else {
                maxOf((bh * 0.55f).roundToInt(), (h * 0.08f).roundToInt())
                    .coerceIn(step * 4, (h * 0.14f).roundToInt().coerceAtLeast(step * 6))
            }
            val limL = (lx - padLimX).coerceAtLeast(boundMinX)
            val limT = (ty - padLimY).coerceAtLeast(boundMinY)
            val limR = (rx + padLimX).coerceAtMost(boundMaxX)
            val limB = (by + padLimY).coerceAtMost(boundMaxY)
            val gw = ((limR - limL) / step).coerceAtLeast(1)
            val gh = ((limB - limT) / step).coerceAtLeast(1)
            if (gw * gh > 36_000) return null

            val visited = BooleanArray(gw * gh)
            val queue = IntArray(gw * gh)
            var head = 0
            var tail = 0

            // 在原始框内部中心区域（20%~80%）播种亮底像素
            val seedL = ((lx + bw * 0.2f - limL) / step).toInt().coerceIn(0, gw - 1)
            val seedR = ((rx - bw * 0.2f - limL) / step).toInt().coerceIn(seedL, gw - 1)
            val seedT = ((ty + bh * 0.2f - limT) / step).toInt().coerceIn(0, gh - 1)
            val seedB = ((by - bh * 0.2f - limT) / step).toInt().coerceIn(seedT, gh - 1)
            val sStepX = ((seedR - seedL) / 5).coerceAtLeast(1)
            val sStepY = ((seedB - seedT) / 5).coerceAtLeast(1)
            var sy = seedT
            while (sy <= seedB) {
                var sx = seedL
                while (sx <= seedR) {
                    val px = limL + sx * step
                    val py = limT + sy * step
                    if (pixelLum(px, py) >= 225) {
                        val idx = sy * gw + sx
                        if (!visited[idx]) {
                            visited[idx] = true
                            queue[tail++] = idx
                        }
                    }
                    sx += sStepX
                }
                sy += sStepY
            }
            if (tail == 0) return null

            var minGx = gw
            var minGy = gh
            var maxGx = 0
            var maxGy = 0
            var borderHits = 0
            var area = 0

            while (head < tail) {
                val cur = queue[head++]
                val gx = cur % gw
                val gy = cur / gw
                area++
                if (gx < minGx) minGx = gx
                if (gy < minGy) minGy = gy
                if (gx > maxGx) maxGx = gx
                if (gy > maxGy) maxGy = gy
                if (gx == 0 || gy == 0 || gx == gw - 1 || gy == gh - 1) {
                    borderHits++
                }
                val neighbors = intArrayOf(
                    if (gx > 0) cur - 1 else -1,
                    if (gx + 1 < gw) cur + 1 else -1,
                    if (gy > 0) cur - gw else -1,
                    if (gy + 1 < gh) cur + gw else -1,
                )
                for (n in neighbors) {
                    if (n < 0 || visited[n]) continue
                    val nx = n % gw
                    val ny = n / gw
                    val lum = pixelLum(limL + nx * step, limT + ny * step)
                    if (lum >= 210) {
                        visited[n] = true
                        queue[tail++] = n
                    }
                }
            }

            // 若大面积碰触限制框边缘，说明气泡没有封闭黑框（开放区域），不采纳泛洪结果
            if (area < 12 || borderHits > (gw + gh) / 3) return null
            val fx0 = (limL + minGx * step).coerceIn(boundMinX, boundMaxX - 1)
            val fy0 = (limT + minGy * step).coerceIn(boundMinY, boundMaxY - 1)
            val fx1 = (limL + (maxGx + 1) * step).coerceIn(fx0 + 1, boundMaxX)
            val fy1 = (limT + (maxGy + 1) * step).coerceIn(fy0 + 1, boundMaxY)
            // 防止异常萎缩成极小点
            if ((fx1 - fx0) < bw * 0.42f || (fy1 - fy0) < bh * 0.42f) return null
            return intArrayOf(fx0, fy0, fx1, fy1)
        }

        val refinedList = items.map { item ->
            val b = item.box ?: return@map item
            var x0 = floor(b.left * w).toInt().coerceIn(boundMinX, boundMaxX - 1)
            var y0 = floor(b.top * h).toInt().coerceIn(boundMinY, boundMaxY - 1)
            var x1 = ceil(b.right * w).toInt().coerceIn(x0 + 1, boundMaxX)
            var y1 = ceil(b.bottom * h).toInt().coerceIn(y0 + 1, boundMaxY)

            val initialSamples = collectSamples(x0, y0, x1, y1)
            if (initialSamples.isEmpty()) return@map item
            val brightRatio = initialSamples.count { it.first >= 220 }.toFloat() / initialSamples.size
            val isWhiteBubble = brightRatio >= 0.35f
            var closedBubbleMatched = false

            if (isWhiteBubble && (x1 - x0) >= 14 && (y1 - y0) >= 14) {
                // 1) 轻柔收缩：仅剔除明显进入人物网点/实心黑线的边缘
                val maxTrimY = ((y1 - y0) * 0.25f).toInt()
                val maxTrimX = ((x1 - x0) * 0.25f).toInt()
                val trimStepY = ((y1 - y0) / 24).coerceAtLeast(1)
                val trimStepX = ((x1 - x0) / 24).coerceAtLeast(1)
                val origY0 = y0
                val origY1 = y1
                val origX0 = x0
                val origX1 = x1
                while (y0 - origY0 < maxTrimY && y1 - y0 > 18 && isNonBubbleDarkBand(scanRowStats(y0, x0, x1))) y0 += trimStepY
                while (origY1 - y1 < maxTrimY && y1 - y0 > 18 && isNonBubbleDarkBand(scanRowStats(y1 - 1, x0, x1))) y1 -= trimStepY
                while (x0 - origX0 < maxTrimX && x1 - x0 > 18 && isNonBubbleDarkBand(scanColStats(x0, y0, y1))) x0 += trimStepX
                while (origX1 - x1 < maxTrimX && x1 - x0 > 18 && isNonBubbleDarkBand(scanColStats(x1 - 1, y0, y1))) x1 -= trimStepX

                // 2) 优先用封闭气泡连通域精确贴合气泡内壁（全页与局部框选均启用，泛洪已严格限制在 boundMinX..boundMaxX / boundMinY..boundMaxY 内）
                val interior = if (item.kind.lowercase() != "sfx") {
                    detectClosedWhiteBubbleInterior(x0, y0, x1, y1)
                } else {
                    null
                }
                if (interior != null) {
                    // 仅向气泡内壁收紧或微幅补齐漏字，严格停留在内壁以内
                    x0 = interior[0]
                    y0 = interior[1]
                    x1 = interior[2]
                    y1 = interior[3]
                    closedBubbleMatched = true
                } else if (cropBounds != null && items.size == 1) {
                    // CONSTRAINT: 仅单气泡局部框选启用受限墨迹补齐，严禁在多气泡框选时跨气泡/跨分镜水平外扩导致横向长条重叠。
                    val scanStep = (minOf(w, h) / 400).coerceIn(1, 3)
                    val origW = (x1 - x0).coerceAtLeast(1)
                    val capMinX = (x0 - (origW * 0.30f).roundToInt()).coerceAtLeast(boundMinX)
                    val capMaxX = (x1 + (origW * 0.30f).roundToInt()).coerceAtMost(boundMaxX)
                    val capMinY = boundMinY
                    val capMaxY = boundMaxY
                    fun expandVerticalBounds() {
                        var lastInkY1 = y1
                        var whiteRun = 0
                        var py = y1
                        while (py < capMaxY) {
                            val st = scanRowStats(py, x0, x1)
                            if (isNonBubbleDarkBand(st)) break
                            if (isBubbleTextInkBand(st)) {
                                lastInkY1 = py + scanStep
                                whiteRun = 0
                            } else {
                                whiteRun += scanStep
                                if (whiteRun >= 16) break
                            }
                            py += scanStep
                        }
                        y1 = lastInkY1.coerceAtMost(capMaxY)

                        var firstInkY0 = y0
                        whiteRun = 0
                        py = y0 - scanStep
                        while (py >= capMinY) {
                            val st = scanRowStats(py, x0, x1)
                            if (isNonBubbleDarkBand(st)) break
                            if (isBubbleTextInkBand(st)) {
                                firstInkY0 = py
                                whiteRun = 0
                            } else {
                                whiteRun += scanStep
                                if (whiteRun >= 16) break
                            }
                            py -= scanStep
                        }
                        y0 = firstInkY0.coerceAtLeast(capMinY)
                    }
                    expandVerticalBounds()

                    var firstInkX0 = x0
                    var whiteRun = 0
                    var px = x0 - scanStep
                    while (px >= capMinX) {
                        val st = scanColStats(px, y0, y1)
                        if (isNonBubbleDarkBand(st)) break
                        if (isBubbleTextInkBand(st)) {
                            firstInkX0 = px
                            whiteRun = 0
                        } else {
                            whiteRun += scanStep
                            if (whiteRun >= 16) break
                        }
                        px -= scanStep
                    }
                    x0 = firstInkX0.coerceAtLeast(capMinX)

                    var lastInkX1 = x1
                    whiteRun = 0
                    px = x1
                    while (px < capMaxX) {
                        val st = scanColStats(px, y0, y1)
                        if (isNonBubbleDarkBand(st)) break
                        if (isBubbleTextInkBand(st)) {
                            lastInkX1 = px + scanStep
                            whiteRun = 0
                        } else {
                            whiteRun += scanStep
                            if (whiteRun >= 16) break
                        }
                        px += scanStep
                    }
                    x1 = lastInkX1.coerceAtMost(capMaxX)
                }
            }

            val samples = collectSamples(x0, y0, x1, y1).ifEmpty { initialSamples }
            samples.sortBy { it.first }
            val medianLum = samples[samples.size / 2].first
            val isDarkBubble = !isWhiteBubble && medianLum < 96
            val pickIdx = when {
                isWhiteBubble -> (samples.size * 92 / 100).coerceIn(0, samples.lastIndex)
                isDarkBubble -> (samples.size * 18 / 100).coerceIn(0, samples.lastIndex)
                else -> (samples.size * 85 / 100).coerceIn(0, samples.lastIndex)
            }
            val bgColor = samples[pickIdx].second
            val inkColor = if (isDarkBubble) AiTranslateItem.DARK_BUBBLE_INK else AiTranslateItem.DEFAULT_BUBBLE_INK

            // 3) 椭圆形态判定：检测四角内缩 8% 处是否位于气泡外（非白底），避免矩形四角切掉人物线稿
            val bwPx = (x1 - x0).coerceAtLeast(1)
            val bhPx = (y1 - y0).coerceAtLeast(1)
            val cornerInsetX = (bwPx * 0.08f).roundToInt().coerceAtLeast(1)
            val cornerInsetY = (bhPx * 0.08f).roundToInt().coerceAtLeast(1)
            val darkCorners = listOf(
                pixelLum(x0 + cornerInsetX, y0 + cornerInsetY),
                pixelLum(x1 - cornerInsetX, y0 + cornerInsetY),
                pixelLum(x0 + cornerInsetX, y1 - cornerInsetY),
                pixelLum(x1 - cornerInsetX, y1 - cornerInsetY),
            ).count { it < 205 }
            val isOval = isWhiteBubble && item.kind.lowercase() == "dialogue" && (closedBubbleMatched || darkCorners >= 2)

            // 4) 文字墨迹紧凑收边：在已锁定的气泡内腔中定位真实文字笔画边界，避免大空泡涂出偏大的白块
            if (isWhiteBubble && (x1 - x0) >= 18 && (y1 - y0) >= 18) {
                val borderGuardX = if (closedBubbleMatched) ((x1 - x0) * 0.05f).roundToInt().coerceIn(2, 6) else 1
                val borderGuardY = if (closedBubbleMatched) ((y1 - y0) * 0.05f).roundToInt().coerceIn(2, 6) else 1
                val scanL = (x0 + borderGuardX).coerceAtMost(x1 - 1)
                val scanT = (y0 + borderGuardY).coerceAtMost(y1 - 1)
                val scanR = (x1 - borderGuardX).coerceAtLeast(scanL + 1)
                val scanB = (y1 - borderGuardY).coerceAtLeast(scanT + 1)
                val sStep = (maxOf(scanR - scanL, scanB - scanT) / 48).coerceIn(1, 3)
                var inkL = scanR
                var inkT = scanB
                var inkR = scanL
                var inkB = scanT
                var inkHits = 0
                var py = scanT
                while (py < scanB) {
                    var px = scanL
                    while (px < scanR) {
                        if (pixelLum(px, py) < 185) {
                            inkHits++
                            if (px < inkL) inkL = px
                            if (py < inkT) inkT = py
                            if (px + sStep > inkR) inkR = px + sStep
                            if (py + sStep > inkB) inkB = py + sStep
                        }
                        px += sStep
                    }
                    py += sStep
                }
                if (inkHits >= 4 && inkR - inkL >= 6 && inkB - inkT >= 6) {
                    val inkW = inkR - inkL
                    val inkH = inkB - inkT
                    val padInkX = if (isOval) {
                        (inkW * 0.16f).roundToInt().coerceIn(5, 16)
                    } else {
                        (inkW * 0.06f).roundToInt().coerceIn(3, 8)
                    }
                    val padInkY = if (isOval) {
                        (inkH * 0.12f).roundToInt().coerceIn(5, 14)
                    } else {
                        (inkH * 0.05f).roundToInt().coerceIn(3, 8)
                    }
                    val innerL = (x0 + if (closedBubbleMatched) 2 else 0).coerceAtMost(x1 - 1)
                    val innerT = (y0 + if (closedBubbleMatched) 2 else 0).coerceAtMost(y1 - 1)
                    val innerR = (x1 - if (closedBubbleMatched) 2 else 0).coerceAtLeast(innerL + 1)
                    val innerB = (y1 - if (closedBubbleMatched) 2 else 0).coerceAtLeast(innerT + 1)
                    x0 = (inkL - padInkX).coerceIn(innerL, innerR - 1)
                    y0 = (inkT - padInkY).coerceIn(innerT, innerB - 1)
                    x1 = (inkR + padInkX).coerceIn(x0 + 1, innerR)
                    y1 = (inkB + padInkY).coerceIn(y0 + 1, innerB)
                }
            }

            val normLeft = x0.toFloat() / w
            val normTop = y0.toFloat() / h
            val normRight = x1.toFloat() / w
            val normBottom = y1.toFloat() / h
            val padX = if (closedBubbleMatched) 0.0008f else 0.0015f
            val padY = if (closedBubbleMatched) 0.0008f else 0.0015f
            val refinedBox = TextBoxRect(
                left = (normLeft - padX).coerceIn(0f, 1f),
                top = (normTop - padY).coerceIn(0f, 1f),
                right = (normRight + padX).coerceIn(0f, 1f),
                bottom = (normBottom + padY).coerceIn(0f, 1f),
            )
            item.copy(
                box = refinedBox,
                bgColorArgb = bgColor,
                inkColorArgb = inkColor,
                isOval = isOval,
            )
        }

        return resolveOverlappingBoxes(refinedList)
    }

    /**
     * 对严重重叠的相邻翻译气泡沿最小重叠轴切分边界，防止两段译文直接叠在一起无法阅读。
     */
    internal fun resolveOverlappingBoxes(items: List<AiTranslateItem>): List<AiTranslateItem> {
        if (items.size < 2) return items
        val boxes = items.map { it.box }.toMutableList()
        val gap = 0.004f
        val minSize = 0.028f

        repeat(3) {
            var changed = false
            for (i in boxes.indices) {
                val a = boxes[i] ?: continue
                for (j in i + 1 until boxes.size) {
                    val b = boxes[j] ?: continue
                    val ix = minOf(a.right, b.right) - maxOf(a.left, b.left)
                    val iy = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
                    if (ix <= 0f || iy <= 0f) continue
                    val interArea = ix * iy
                    val minArea = minOf(a.width * a.height, b.width * b.height).coerceAtLeast(1e-6f)
                    if (interArea / minArea < 0.16f) continue

                    // 沿重叠较小的轴在交界中线切分，尽量保持气泡停留在原中心侧
                    val aCx = (a.left + a.right) * 0.5f
                    val bCx = (b.left + b.right) * 0.5f
                    val aCy = (a.top + a.bottom) * 0.5f
                    val bCy = (b.top + b.bottom) * 0.5f
                    if (ix <= iy) {
                        val mid = (maxOf(a.left, b.left) + minOf(a.right, b.right)) * 0.5f
                        if (aCx <= bCx) {
                            val newARight = (mid - gap * 0.5f).coerceAtLeast(a.left + minSize)
                            val newBLeft = (mid + gap * 0.5f).coerceAtMost(b.right - minSize)
                            boxes[i] = a.copy(right = newARight)
                            boxes[j] = b.copy(left = newBLeft)
                        } else {
                            val newBRight = (mid - gap * 0.5f).coerceAtLeast(b.left + minSize)
                            val newALeft = (mid + gap * 0.5f).coerceAtMost(a.right - minSize)
                            boxes[j] = b.copy(right = newBRight)
                            boxes[i] = a.copy(left = newALeft)
                        }
                    } else {
                        val mid = (maxOf(a.top, b.top) + minOf(a.bottom, b.bottom)) * 0.5f
                        if (aCy <= bCy) {
                            val newABottom = (mid - gap * 0.5f).coerceAtLeast(a.top + minSize)
                            val newBTop = (mid + gap * 0.5f).coerceAtMost(b.bottom - minSize)
                            boxes[i] = a.copy(bottom = newABottom)
                            boxes[j] = b.copy(top = newBTop)
                        } else {
                            val newBBottom = (mid - gap * 0.5f).coerceAtLeast(b.top + minSize)
                            val newATop = (mid + gap * 0.5f).coerceAtMost(a.bottom - minSize)
                            boxes[j] = b.copy(bottom = newBBottom)
                            boxes[i] = a.copy(top = newATop)
                        }
                    }
                    changed = true
                }
            }
            if (!changed) return@repeat
        }

        return items.mapIndexed { idx, item ->
            val nb = boxes[idx]
            if (nb != null && nb != item.box) item.copy(box = nb) else item
        }
    }

    private fun stripCodeFence(text: String): String {
        val t = text.trim()
        if (!t.startsWith("```")) return t
        val firstNewline = t.indexOf('\n')
        if (firstNewline < 0) return t
        val withoutOpen = t.substring(firstNewline + 1)
        val closeIdx = withoutOpen.lastIndexOf("```")
        return if (closeIdx >= 0) withoutOpen.substring(0, closeIdx).trim() else withoutOpen.trim()
    }

    /**
     * 将漫画页（或局部框选区域）按长边上限缩放并编码为紧凑 JPEG，兼顾识别清晰度与视觉 Token 速度。
     */
    fun encodeBitmapForTranslation(
        bitmap: ImageBitmap,
        cropNormalized: CropRect? = null,
        maxSide: Int = 1280,
        jpegQuality: Int = 82,
    ): ByteArray {
        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val normalizedCrop = cropNormalized?.let { raw ->
            val l = minOf(raw.left, raw.right).coerceIn(0f, 1f)
            val t = minOf(raw.top, raw.bottom).coerceIn(0f, 1f)
            val r = maxOf(raw.left, raw.right).coerceIn(0f, 1f)
            val b = maxOf(raw.top, raw.bottom).coerceIn(0f, 1f)
            CropRect(l, t, r, b)
        }
        val sx = if (normalizedCrop != null) floor(normalizedCrop.left * srcW).toInt().coerceIn(0, srcW - 1) else 0
        val sy = if (normalizedCrop != null) floor(normalizedCrop.top * srcH).toInt().coerceIn(0, srcH - 1) else 0
        val ex = if (normalizedCrop != null) ceil(normalizedCrop.right * srcW).toInt().coerceIn(sx + 1, srcW) else srcW
        val ey = if (normalizedCrop != null) ceil(normalizedCrop.bottom * srcH).toInt().coerceIn(sy + 1, srcH) else srcH
        val cropW = (ex - sx).coerceAtLeast(1)
        val cropH = (ey - sy).coerceAtLeast(1)

        val longest = maxOf(cropW, cropH)
        val scale = if (longest > maxSide) maxSide.toFloat() / longest else 1f
        val dstW = (cropW * scale).roundToInt().coerceAtLeast(1)
        val dstH = (cropH * scale).roundToInt().coerceAtLeast(1)

        return org.jetbrains.skia.Surface.makeRasterN32Premul(dstW, dstH).use { surface ->
            val canvas = surface.canvas
            canvas.clear(0xFFFFFFFF.toInt())
            org.jetbrains.skia.Image.makeFromBitmap(bitmap.asSkiaBitmap()).use { img ->
                canvas.drawImageRect(
                    image = img,
                    src = org.jetbrains.skia.Rect.makeXYWH(sx.toFloat(), sy.toFloat(), cropW.toFloat(), cropH.toFloat()),
                    dst = org.jetbrains.skia.Rect.makeXYWH(0f, 0f, dstW.toFloat(), dstH.toFloat()),
                )
            }
            surface.makeImageSnapshot().use { snap ->
                snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.JPEG, jpegQuality.coerceIn(55, 95))?.use { it.bytes }
                    ?: error("JPEG encode returned null")
            }
        }
    }
}

/**
 * 会话级内存翻译缓存（避免同一页 / 同一选区重复调用接口扣费）。
 */
object AiTranslateCache {
    private const val MAX_ENTRIES = 64
    private val map = object : LinkedHashMap<String, AiTranslateResult>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, AiTranslateResult>?): Boolean =
            size > MAX_ENTRIES
    }

    private const val KEY_SEP = '\u0000'

    fun key(
        pageUrl: String,
        mode: AiTranslateMode,
        crop: CropRect?,
        targetLang: TranslateTargetLang,
        model: String,
        effort: AiReasoningEffort = AiReasoningEffort.LOW,
        provider: String = "",
        textDirection: TranslateTextDirection = TranslateTextDirection.AUTO,
    ): String {
        val cropKey = if (crop == null) "full" else "%.2f,%.2f,%.2f,%.2f".format(crop.left, crop.top, crop.right, crop.bottom)
        return listOf(
            pageUrl,
            mode.name,
            cropKey,
            targetLang.code,
            provider,
            model,
            effort.apiValue,
            textDirection.id,
        ).joinToString(KEY_SEP.toString())
    }

    @Synchronized
    fun get(key: String): AiTranslateResult? = map[key]

    @Synchronized
    fun put(key: String, value: AiTranslateResult) {
        map[key] = value
    }

    @Synchronized
    fun removeByPageUrls(pageUrls: Set<String>) {
        if (pageUrls.isEmpty()) return
        val iter = map.keys.iterator()
        while (iter.hasNext()) {
            val url = iter.next().substringBefore(KEY_SEP)
            if (url in pageUrls) {
                iter.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        map.clear()
    }
}
