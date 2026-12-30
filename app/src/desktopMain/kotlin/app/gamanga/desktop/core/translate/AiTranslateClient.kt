package app.gamanga.desktop.core.translate

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import app.gamanga.desktop.core.AppLog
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

data class AiSuggestedName(
    val original: String,
    val translated: String = "",
)

data class AiTranslateResult(
    val items: List<AiTranslateItem>,
    val rawText: String,
    val thinking: String = "",
    val finishReason: String = "",
    val elapsedMs: Long,
    val model: String,
    /** 是否为流式增量渲染的半成品（未完成全页解析与像素精修，不写入缓存、不视作已完成）。 */
    val isPartial: Boolean = false,
    /** 是否通过自动回退到更轻量模型完成（回退结果不写入原高配模型缓存槽位）。 */
    val usedFallbackModel: Boolean = false,
    /** 本页翻译顺带提取的疑似人名/专有名词候选（会话级展示，关闭阅读器清空）。 */
    val suggestedNames: List<AiSuggestedName> = emptyList(),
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

    // CONSTRAINT: B站免费翻译公共接口对单 IP 并发敏感；串行化请求并让前台可见页优先于后台预译。
    // 付费 API 模式下前台当前页直接并发（零信号量阻塞），后台预译限并发 2 且主动避让前台。
    private val freeModeSemaphore = Semaphore(1)
    private val freeModeForegroundWaiters = java.util.concurrent.atomic.AtomicInteger(0)
    private val paidPrefetchSemaphore = Semaphore(2)
    private val paidForegroundWaiters = java.util.concurrent.atomic.AtomicInteger(0)

    private suspend fun <T> withTranslateChannelGate(
        settings: AiTranslateSettings,
        isPrefetch: Boolean,
        promotedToForeground: AtomicBoolean? = null,
        block: suspend () -> T,
    ): T {
        val foregroundWaiters = if (settings.isFreeMode) freeModeForegroundWaiters else paidForegroundWaiters
        var isFg = !isPrefetch || promotedToForeground?.get() == true
        if (!isFg) {
            while (promotedToForeground?.get() != true && foregroundWaiters.get() > 0) {
                delay(40L)
            }
            if (promotedToForeground?.get() == true) {
                isFg = true
            }
        }
        if (isFg) {
            foregroundWaiters.incrementAndGet()
            return try {
                if (settings.isFreeMode) {
                    // CONSTRAINT: 必须保持前台计数贯穿整个免费信号量持有期，防止后台预译提前挤入 FIFO 队首插队。
                    freeModeSemaphore.withPermit { block() }
                } else {
                    block()
                }
            } finally {
                foregroundWaiters.decrementAndGet()
            }
        }
        return if (settings.isFreeMode) {
            freeModeSemaphore.withPermit { block() }
        } else {
            paidPrefetchSemaphore.withPermit { block() }
        }
    }

    internal fun activeFreeForegroundWaitersForTest(): Int = freeModeForegroundWaiters.get()

    /**
     * 在 JDK 25 上包装 SSE 阻塞流读取：
     * 1) 协程取消时立即关闭底层 InputStream 唤醒阻塞中的 readLine()，避免泄露 IO 线程与死锁免费翻译信号量；
     * 2) 独立看门狗在首包/空闲或总时长超限时主动关闭流，补齐 JDK-8208693 响应头到达后无流读超时的缺口。
     */
    private suspend fun withCancellableStream(
        stream: InputStream,
        idleTimeoutMs: Long = SSE_IDLE_TIMEOUT_MS,
        firstContentTimeoutMs: Long = idleTimeoutMs,
        totalTimeoutMs: Long = REQUEST_TIMEOUT_SEC * 1000L,
        block: suspend (touchActivity: () -> Unit, markFirstContent: () -> Unit) -> Unit,
    ) = coroutineScope {
        val lastActivityMs = AtomicLong(System.currentTimeMillis())
        val startedMs = lastActivityMs.get()
        val firstContentReceived = AtomicBoolean(false)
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
                delay(250L)
                val now = System.currentTimeMillis()
                val effectiveIdleMs = if (firstContentReceived.get()) idleTimeoutMs else firstContentTimeoutMs
                if (now - lastActivityMs.get() >= effectiveIdleMs || now - startedMs >= totalTimeoutMs) {
                    timedOut.set(true)
                    runCatching { stream.close() }
                    break
                }
            }
        }
        try {
            stream.use {
                block(
                    { lastActivityMs.set(System.currentTimeMillis()) },
                    {
                        firstContentReceived.set(true)
                        lastActivityMs.set(System.currentTimeMillis())
                    },
                )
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
    internal const val BILIBILI_MAX_OUTPUT_TOKENS = 4_096
    internal const val BILIBILI_9B_FIRST_BYTE_TIMEOUT_MS = 18_000L
    internal const val BILIBILI_9B_COOLDOWN_MS = 5L * 60_000L
    private const val SSE_PROGRESS_INTERVAL_MS = 120L
    private const val STREAM_PREVIEW_MAX_CHARS = 4_000
    private const val SSE_MAX_LINE_BYTES = 256 * 1024
    private const val LOOP_CHECK_STEP_CHARS = 16

    @Volatile private var bilibili9bCooldownUntilMs: Long = 0L
    @Volatile internal var bilibili9bFirstByteTimeoutMsForTest: Long = BILIBILI_9B_FIRST_BYTE_TIMEOUT_MS

    internal fun resetBilibili9bCooldownForTest() {
        bilibili9bCooldownUntilMs = 0L
        bilibili9bFirstByteTimeoutMsForTest = BILIBILI_9B_FIRST_BYTE_TIMEOUT_MS
    }

    internal fun isBilibili9bInCooldown(nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < bilibili9bCooldownUntilMs

    private fun readLineBoundedUtf8(stream: InputStream, maxLineBytes: Int = SSE_MAX_LINE_BYTES): String? {
        val baos = java.io.ByteArrayOutputStream(256)
        var sawAny = false
        while (true) {
            val b = stream.read()
            if (b < 0) {
                return if (!sawAny) null else baos.toString(Charsets.UTF_8)
            }
            sawAny = true
            if (b == '\n'.code) {
                return baos.toString(Charsets.UTF_8)
            }
            if (b != '\r'.code) {
                if (baos.size() >= maxLineBytes) {
                    throw IOException("SSE 单行长度超过允许上限（>$maxLineBytes 字节）")
                }
                baos.write(b)
            }
        }
    }

    private suspend fun consumeOpenAiSseOrJsonStream(
        stream: InputStream,
        contentType: String,
        firstContentTimeoutMs: Long = SSE_IDLE_TIMEOUT_MS,
        onProgress: (thinking: String, rawAnswer: String) -> Unit,
        onIncrementalContent: (cleanContent: String) -> Unit,
    ): AssistantResponseParts {
        val rawReasoning = StringBuilder()
        val rawContent = StringBuilder()
        var finishReason = ""
        var lastEmitMs = 0L
        var lastContentCheckLen = 0
        var lastReasonCheckLen = 0

        withCancellableStream(
            stream = stream,
            idleTimeoutMs = SSE_IDLE_TIMEOUT_MS,
            firstContentTimeoutMs = firstContentTimeoutMs,
            totalTimeoutMs = REQUEST_TIMEOUT_SEC * 1000L,
        ) { touchActivity, markFirstContent ->
            if (!contentType.contains("event-stream") && contentType.contains("json")) {
                val fullBody = Http.readStreamBoundedUtf8(
                    stream = stream,
                    maxBytes = JSON_BODY_MAX_BYTES,
                    idleTimeoutMs = firstContentTimeoutMs,
                    totalTimeoutMs = REQUEST_TIMEOUT_SEC * 1000L,
                )
                touchActivity()
                markFirstContent()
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
                val bufferedStream = java.io.BufferedInputStream(stream, 8192)
                val nonSseBuf = StringBuilder()
                var sawSseLine = false
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = readLineBoundedUtf8(bufferedStream) ?: break
                    touchActivity()
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    if (trimmed.startsWith("data:")) {
                        sawSseLine = true
                        val data = trimmed.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        val delta = parseSseDelta(data) ?: continue
                        val contentAdded = delta.content.isNotEmpty()
                        val reasonAdded = delta.reasoning.isNotEmpty()
                        if (contentAdded || reasonAdded) markFirstContent()
                        if (reasonAdded) rawReasoning.append(delta.reasoning)
                        if (contentAdded) rawContent.append(delta.content)
                        if (delta.finishReason.isNotEmpty()) finishReason = delta.finishReason
                        if (rawContent.length.toLong() + rawReasoning.length.toLong() > JSON_BODY_MAX_BYTES.toLong()) {
                            throw IOException("SSE 累积响应超过允许上限（>${JSON_BODY_MAX_BYTES} 字符）")
                        }
                        if (contentAdded && rawContent.length - lastContentCheckLen >= LOOP_CHECK_STEP_CHARS) {
                            lastContentCheckLen = rawContent.length
                            val loopAt = detectRepetitionLoop(rawContent)
                            if (loopAt != null) {
                                // CONSTRAINT: 模型陷入周期性重复输出（如 〜る〜る...）时立即切断 SSE，防止无休止拉流卡死。
                                rawContent.setLength(loopAt)
                                finishReason = "repetition_abort"
                                break
                            }
                        }
                        if (reasonAdded && rawReasoning.length - lastReasonCheckLen >= LOOP_CHECK_STEP_CHARS) {
                            lastReasonCheckLen = rawReasoning.length
                            val thinkLoopAt = detectRepetitionLoop(rawReasoning)
                            if (thinkLoopAt != null) {
                                rawReasoning.setLength(thinkLoopAt)
                                finishReason = "repetition_abort"
                                break
                            }
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= SSE_PROGRESS_INTERVAL_MS) {
                            lastEmitMs = now
                            val (inlineT, cleanC) = splitThinkTags(rawContent.toString())
                            val rPreview = clipStreamPreview(rawReasoning).trim()
                            val mergedThink = if (inlineT.isEmpty()) rPreview else if (rPreview.isEmpty()) inlineT else "$rPreview\n\n$inlineT"
                            onProgress(clipStreamPreview(mergedThink), clipStreamPreview(cleanC))
                            if (cleanC.isNotEmpty()) {
                                onIncrementalContent(cleanC)
                            }
                        }
                    } else if (!sawSseLine) {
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
        return AssistantResponseParts(
            content = rawContent.toString(),
            reasoning = rawReasoning.toString(),
            finishReason = finishReason,
        )
    }

    private fun computeCropPixelBounds(srcW: Int, srcH: Int, cropNormalized: CropRect?): IntArray {
        if (cropNormalized == null) return intArrayOf(0, 0, srcW, srcH)
        val l = minOf(cropNormalized.left, cropNormalized.right).coerceIn(0f, 1f)
        val t = minOf(cropNormalized.top, cropNormalized.bottom).coerceIn(0f, 1f)
        val r = maxOf(cropNormalized.left, cropNormalized.right).coerceIn(0f, 1f)
        val b = maxOf(cropNormalized.top, cropNormalized.bottom).coerceIn(0f, 1f)
        val sx = floor(l * srcW).toInt().coerceIn(0, srcW - 1)
        val sy = floor(t * srcH).toInt().coerceIn(0, srcH - 1)
        val ex = ceil(r * srcW).toInt().coerceIn(sx + 1, srcW)
        val ey = ceil(b * srcH).toInt().coerceIn(sy + 1, srcH)
        return intArrayOf(sx, sy, (ex - sx).coerceAtLeast(1), (ey - sy).coerceAtLeast(1))
    }

    internal fun resolveBilibiliOcrMaxTokens(regions: List<LocalOcrDetectedRegion>): Int {
        val totalChars = regions.sumOf { it.text.length }
        return (totalChars * 4 + 512).coerceIn(1024, BILIBILI_MAX_OUTPUT_TOKENS)
    }

    // CONSTRAINT: B 站免费端点 9B 拥堵期容易长排队触发 504，仅在纯文本 OCR 路径允许自动回退到高速 2B；
    // 视觉直译路径仅 35B-A3B 支持图像输入，不得回退到纯文本模型。
    internal fun resolveBilibiliFallbackModel(currentModel: String, allowTextOnlyFallback: Boolean): String? {
        if (!allowTextOnlyFallback) return null
        val trimmed = currentModel.trim()
        if (trimmed.equals(AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL, ignoreCase = true) ||
            trimmed.contains("2B", ignoreCase = true)
        ) {
            return null
        }
        return AiProviderPreset.BILIBILI_ULTRA_FAST_MODEL
    }

    internal fun isRetryableGatewayStatus(status: Int): Boolean =
        status == 502 || status == 503 || status == 504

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

    private fun clipStreamPreview(text: CharSequence): String =
        if (text.length <= STREAM_PREVIEW_MAX_CHARS) text.toString()
        else text.substring(text.length - STREAM_PREVIEW_MAX_CHARS, text.length)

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

    // CONSTRAINT: B 站免费接口的 Index-Translate-9B / 2B 仅支持纯文本（vision=false），
    // 只有 Index-Translate-35B-A3B 支持图像输入；视觉直译路径必须自动路由至 35B-A3B，防止返回 HTTP 400。
    internal fun resolveVisionModel(settings: AiTranslateSettings): String {
        val raw = settings.model.trim()
        if (settings.provider == AiProviderPreset.BILIBILI_INDEX_TRANSLATE &&
            !raw.contains("35B", ignoreCase = true)
        ) {
            return AiProviderPreset.BILIBILI_VISION_MODEL
        }
        return raw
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
        put("model", resolveVisionModel(settings))
        put("stream", stream)
        if (includeMaxTokens) {
            val budget = if (settings.provider == AiProviderPreset.BILIBILI_INDEX_TRANSLATE) {
                BILIBILI_MAX_OUTPUT_TOKENS
            } else {
                MAX_OUTPUT_TOKENS
            }
            put("max_tokens", budget)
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
        promotedToForeground: AtomicBoolean? = null,
        onPartialItems: (List<AiTranslateItem>) -> Unit = {},
        onProgress: (thinking: String, rawAnswer: String) -> Unit = { _, _ -> },
    ): Result<AiTranslateResult> = withContext(Dispatchers.IO) {
        withTranslateChannelGate(settings, isPrefetch, promotedToForeground) {
            translateImageStreamInternal(settings, jpegBytes, mode, readingOrderRtl, cropRect, onPartialItems, onProgress)
        }
    }

    private suspend fun translateImageStreamInternal(
        settings: AiTranslateSettings,
        jpegBytes: ByteArray,
        mode: AiTranslateMode,
        readingOrderRtl: Boolean,
        cropRect: CropRect? = null,
        onPartialItems: (List<AiTranslateItem>) -> Unit = {},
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
            customRules = AiTranslateRules.buildVisionGlossaryText(settings),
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
                    var lastPartialCount = 0
                    val parts = consumeOpenAiSseOrJsonStream(
                        stream = resp.body,
                        contentType = contentType,
                        onProgress = onProgress,
                        onIncrementalContent = { cleanC ->
                            val partial = extractIncrementalVisionItems(cleanC, cropRect, alreadySplitThink = true)
                            if (partial.size > lastPartialCount) {
                                lastPartialCount = partial.size
                                onPartialItems(partial)
                            }
                        },
                    )
                    val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
                    val (inlineThink, cleanContent) = splitThinkTags(parts.content)
                    val combinedThinking = listOf(parts.reasoning.trim(), inlineThink)
                        .filter { it.isNotEmpty() }
                        .joinToString("\n\n")
                    onProgress(combinedThinking, cleanContent)
                    val items = parseTranslationItems(cleanContent, cropRect)
                    val suggested = parseSuggestedNames(cleanContent).ifEmpty { extractHeuristicSuggestedNames(items) }
                    Result.success(
                        AiTranslateResult(
                            items = items,
                            rawText = if (cleanContent.isNotBlank()) cleanContent else if (combinedThinking.isNotEmpty()) "" else parts.content,
                            thinking = combinedThinking,
                            finishReason = parts.finishReason,
                            elapsedMs = elapsed,
                            model = resolveVisionModel(settings),
                            suggestedNames = suggested,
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

    /**
     * 将已解码的漫画页（或局部框选区域）直接读取为 `GRGB` 无压缩 RGBA8888 帧字节，
     * 供进程内 Rust OCR 引擎零编解码直通（跳过整页 PNG 压缩与二次解码）。
     */
    fun encodeBitmapToGrgbBytes(bitmap: ImageBitmap, cropNormalized: CropRect? = null): ByteArray {
        val skia = bitmap.asSkiaBitmap()
        val (sx, sy, cropW, cropH) = computeCropPixelBounds(bitmap.width.coerceAtLeast(1), bitmap.height.coerceAtLeast(1), cropNormalized)
        val rowBytes = cropW * 4
        val dstInfo = org.jetbrains.skia.ImageInfo(
            cropW,
            cropH,
            org.jetbrains.skia.ColorType.RGBA_8888,
            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
        )
        val rgba = skia.readPixels(dstInfo, rowBytes, sx, sy)
            ?: org.jetbrains.skia.Surface.makeRasterN32Premul(cropW, cropH).use { surface ->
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
                    org.jetbrains.skia.Bitmap().use { dstBmp ->
                        dstBmp.allocPixels(dstInfo)
                        if (!snap.readPixels(dstBmp, 0, 0)) {
                            throw IllegalStateException("GRGB 像素读取失败")
                        }
                        dstBmp.readPixels(dstInfo, rowBytes, 0, 0)
                            ?: throw IllegalStateException("GRGB 像素读取失败")
                    }
                }
            }
        val frame = ByteArray(16 + rgba.size)
        frame[0] = 'G'.code.toByte()
        frame[1] = 'R'.code.toByte()
        frame[2] = 'G'.code.toByte()
        frame[3] = 'B'.code.toByte()
        val buf = java.nio.ByteBuffer.wrap(frame).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putInt(4, cropW)
        buf.putInt(8, cropH)
        buf.putInt(12, 1)
        System.arraycopy(rgba, 0, frame, 16, rgba.size)
        return frame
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
        val (sx, sy, cropW, cropH) = computeCropPixelBounds(bitmap.width.coerceAtLeast(1), bitmap.height.coerceAtLeast(1), cropNormalized)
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
        promotedToForeground: AtomicBoolean? = null,
        onPartialItems: (List<AiTranslateItem>) -> Unit = {},
        onProgress: (thinking: String, rawAnswer: String) -> Unit = { _, _ -> },
    ): Result<AiTranslateResult> = withContext(Dispatchers.IO) {
        withTranslateChannelGate(settings, isPrefetch, promotedToForeground) {
            translateOcrRegionsStreamInternal(settings, regions, readingOrderRtl, ocrElapsedMs, providerLabel, onPartialItems, onProgress)
        }
    }

    private suspend fun translateOcrRegionsStreamInternal(
        settings: AiTranslateSettings,
        regions: List<LocalOcrDetectedRegion>,
        readingOrderRtl: Boolean,
        ocrElapsedMs: Long = 0L,
        providerLabel: String = "local-ocr",
        onPartialItems: (List<AiTranslateItem>) -> Unit = {},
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
        val matchedGlossary = AiTranslateRules.matchGlossaryForTexts(settings.customRules, regions.map { it.text })
        val glossary = AiTranslateRules.formatGlossaryPrompt(matchedGlossary, english = false)
            .takeIf { it.isNotEmpty() }?.let { "\n$it" }.orEmpty()
        val isBilibiliIndex = settings.provider == AiProviderPreset.BILIBILI_INDEX_TRANSLATE

        fun buildOcrRequestBody(
            modelName: String,
            temperature: Double,
            includeMaxTokens: Boolean,
            includeEffort: Boolean,
            includeEnableThinking: Boolean,
        ): String = if (isBilibiliIndex) {
            // CONSTRAINT: Bilibili Index-Translate 官方接口规范要求单条 user 消息 + {"1":"..."} 扁平键值 JSON 原位翻译 + 英文目标语言名。
            val flatJson = buildJsonObject {
                regions.forEach { r -> put(r.index.toString(), r.text) }
            }.toString()
            val glossaryEn = AiTranslateRules.formatGlossaryPrompt(matchedGlossary, english = true)
            val prompt = "Translate each numbered value in the JSON object into natural, colloquial ${settings.targetLang.englishName} (${settings.targetLang.promptName}) manga dialogue. Rules: keep every numeric key strictly 1:1 with the input (never merge multiple bubbles into one key, never omit or add keys), wrap EVERY string value in ASCII double quotes \"...\" without escaping key/value separator quotes (use 「」 for quotes inside dialogue), and output ONLY valid JSON.$glossaryEn\n\n$flatJson"
            buildJsonObject {
                put("model", modelName)
                put("stream", true)
                if (includeMaxTokens) put("max_tokens", resolveBilibiliOcrMaxTokens(regions))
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
                append("你是专业漫画对白翻译助手。用户输入为本页按").append(orderHint).append("编号的扁平 JSON 对象，每个数字键对应一个独立气泡。\n")
                append("【目标语言绝对锁定】：必须将每个键对应的原文准确、自然、口语化地翻译为「").append(settings.targetLang.promptName).append("（").append(settings.targetLang.englishName).append("）」，严禁保留原语言或混杂其他语种。\n")
                append("【严格一一对应】：仅输出与输入键名完全一致的扁平 JSON 对象，例如 {\"1\":\"译文1\",\"2\":\"译文2\"}；每个键只放该气泡自己的译文，严禁把多条气泡合并塞进同一个键，严禁增删键名或输出任何额外解释，对白内引号请使用「」。")
                append(glossary)
            }
            val userPayload = buildJsonObject {
                regions.forEach { r -> put(r.index.toString(), r.text) }
            }.toString()
            buildJsonObject {
                put("model", modelName)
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
            var activeModel = settings.model.trim()
            var fallbackFromModel: String? = null
            if (isBilibiliIndex && activeModel.contains("9B", ignoreCase = true) && isBilibili9bInCooldown()) {
                val fallback = resolveBilibiliFallbackModel(activeModel, allowTextOnlyFallback = true)
                if (fallback != null) {
                    fallbackFromModel = activeModel
                    activeModel = fallback
                }
            }
            var includeMaxTokens = true
            var includeEffort = !settings.isFreeMode
            var includeEnableThinking = !settings.isFreeMode && supportsEnableThinkingParam(settings.provider)
            var temperature = if (isBilibiliIndex) 0.0 else 0.2
            data class OcrAttemptFallback(
                val matchedCount: Int,
                val cleanContent: String,
                val parsedOcr: ParsedOcrTranslation,
                val finishReason: String,
                val thinking: String,
            )
            var repetitionRetried = false
            var malformedRetried = false
            var bestFallback: OcrAttemptFallback? = null
            var attempt = 0
            while (attempt < 3) {
                attempt++
                val requestBody = buildOcrRequestBody(activeModel, temperature, includeMaxTokens, includeEffort, includeEnableThinking)
                val extraHeaders = buildMap {
                    put("Content-Type", "application/json")
                    put("Accept", "text/event-stream")
                    if (isBilibiliIndex) put("User-Agent", "Index-Translate-Client/1.0")
                }
                val headers = buildOutboundHeaders(settings, endpoint, extraHeaders)
                val isBilibili9b = isBilibiliIndex && activeModel.contains("9B", ignoreCase = true)
                val readTimeoutMs = if (isBilibili9b) {
                    bilibili9bFirstByteTimeoutMsForTest
                } else {
                    REQUEST_TIMEOUT_SEC * 1000L
                }

                val attemptResult: Result<AiTranslateResult>? = try {
                    Http.openStream(
                        method = "POST",
                        url = endpoint,
                        headers = headers,
                        body = requestBody,
                        connectTimeoutMillis = CONNECT_TIMEOUT_SEC * 1000L,
                        readTimeoutMillis = readTimeoutMs,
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
                            if (isBilibiliIndex && isRetryableGatewayStatus(status) && fallbackFromModel == null) {
                                val fallback = resolveBilibiliFallbackModel(activeModel, allowTextOnlyFallback = true)
                                if (fallback != null) {
                                    AppLog.w("AiTranslate", "B站模型 $activeModel 返回 HTTP $status，自动回退至 $fallback")
                                    if (isBilibili9b) {
                                        bilibili9bCooldownUntilMs = System.currentTimeMillis() + BILIBILI_9B_COOLDOWN_MS
                                    }
                                    fallbackFromModel = activeModel
                                    activeModel = fallback
                                    temperature = 0.0
                                    includeMaxTokens = true
                                    repetitionRetried = false
                                    malformedRetried = false
                                    bestFallback = null
                                    attempt = 0
                                    return@openStream null
                                }
                            }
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
                        val validRegionIndices = regions.mapTo(HashSet(regions.size)) { it.index }
                        var lastPartialCount = 0
                        val parts = consumeOpenAiSseOrJsonStream(
                            stream = resp.body,
                            contentType = contentType,
                            firstContentTimeoutMs = if (isBilibili9b) bilibili9bFirstByteTimeoutMsForTest else SSE_IDLE_TIMEOUT_MS,
                            onProgress = onProgress,
                            onIncrementalContent = { cleanC ->
                                val partialMap = extractIncrementalOcrMap(
                                    raw = cleanC,
                                    alreadySplitThink = true,
                                    validIndices = validRegionIndices,
                                )
                                if (partialMap.size > lastPartialCount) {
                                    lastPartialCount = partialMap.size
                                    val partialItems = regions.mapNotNull { r ->
                                        val text = partialMap[r.index]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                                        AiTranslateItem(
                                            index = r.index,
                                            kind = r.kind,
                                            original = r.text,
                                            translated = text,
                                            box = r.box,
                                            inkColorArgb = r.inkColorArgb ?: AiTranslateItem.DEFAULT_BUBBLE_INK,
                                            isOval = r.isWhiteBubble && r.inpaintPatchPath == null,
                                            inpaintPatchPath = r.inpaintPatchPath,
                                            inkColorFromNative = r.inkColorArgb != null,
                                        )
                                    }
                                    if (partialItems.isNotEmpty()) onPartialItems(partialItems)
                                }
                            },
                        )

                        val (inlineThink, cleanContent) = splitThinkTags(parts.content)
                        val combinedThinking = listOf(parts.reasoning.trim(), inlineThink)
                            .filter { it.isNotEmpty() }
                            .joinToString("\n\n")
                        val parsedOcr = parseOcrTranslationOnce(
                            raw = cleanContent,
                            alreadySplitThink = true,
                            validIndices = validRegionIndices,
                        )
                        val matchedCount = if (parsedOcr.flatMap.isNotEmpty()) {
                            parsedOcr.flatMap.keys.count { it in validRegionIndices }
                        } else {
                            parsedOcr.items.asSequence().map { it.index }.filter { it in validRegionIndices }.distinct().count()
                        }
                        val hasStructured = parsedOcr.hasUsableMatch
                        val isIncompleteTruncation = !parsedOcr.hasClosedObject && parsedOcr.flatMap.size < regions.size
                        val isSevereUndercoverage = regions.size >= 4 && matchedCount * 2 < regions.size
                        if (parts.finishReason == "repetition_abort" && !hasStructured && !repetitionRetried && attempt < 3) {
                            // CONSTRAINT: 触发重复循环熔断且未截得有效 JSON 时，关闭思考参数并提高采样温度重试一次跳出贪心死循环。
                            repetitionRetried = true
                            includeEffort = false
                            includeEnableThinking = false
                            temperature = 0.55
                            return@openStream null
                        }
                        val attemptFinishReason = if (isIncompleteTruncation && !parts.finishReason.equals("length", ignoreCase = true)) {
                            "length"
                        } else {
                            parts.finishReason
                        }
                        if ((!hasStructured || isIncompleteTruncation || isSevereUndercoverage) &&
                            parts.finishReason != "repetition_abort" &&
                            !malformedRetried &&
                            attempt < 3
                        ) {
                            val prevFallback = bestFallback
                            if (prevFallback == null || matchedCount > prevFallback.matchedCount) {
                                bestFallback = OcrAttemptFallback(
                                    matchedCount = matchedCount,
                                    cleanContent = cleanContent,
                                    parsedOcr = parsedOcr,
                                    finishReason = attemptFinishReason,
                                    thinking = combinedThinking,
                                )
                            }
                            // CONSTRAINT: temperature=0.0 时损坏/截断/严重漏翻重试仍可能原样复现，需适度升温打破确定性输出。
                            AppLog.w("AiTranslate", "本地 OCR 协同翻译未解析出完整结构化译文（命中 $matchedCount/${regions.size}），升温重试一次 model=$activeModel")
                            malformedRetried = true
                            includeEffort = false
                            includeEnableThinking = false
                            temperature = maxOf(temperature, 0.35)
                            return@openStream null
                        }
                        val fallback = bestFallback
                        val useFallback = fallback != null && matchedCount < fallback.matchedCount
                        val finalCleanContent = if (useFallback) fallback.cleanContent else cleanContent
                        val finalParsedOcr = if (useFallback) fallback.parsedOcr else parsedOcr
                        val finalThinking = if (useFallback) fallback.thinking else combinedThinking
                        val effectiveFinishReason = if (useFallback) fallback.finishReason else attemptFinishReason
                        val finalHasStructured = finalParsedOcr.hasUsableMatch
                        if (!finalHasStructured && (finalParsedOcr.looksMalformed || finalCleanContent.isBlank())) {
                            val errMsg = if (finalCleanContent.isBlank()) {
                                "模型返回空译文，请重试或切换模型"
                            } else {
                                "模型返回格式异常，未能解析出有效译文，请重试或切换模型"
                            }
                            return@openStream Result.failure(IllegalStateException(errMsg))
                        }
                        onProgress(finalThinking, clipStreamPreview(finalCleanContent))
                        val mergedItems = mergeOcrTranslationsFromParsed(regions, finalCleanContent, finalParsedOcr)
                        val suggested = parseSuggestedNames(finalCleanContent).ifEmpty { extractHeuristicSuggestedNames(mergedItems) }
                        val elapsed = (System.currentTimeMillis() - started + ocrElapsedMs).coerceAtLeast(1L)
                        val modelLabel = if (fallbackFromModel != null) {
                            "$activeModel (自动回退) + OCR($providerLabel)"
                        } else {
                            "$activeModel + OCR($providerLabel)"
                        }
                        Result.success(
                            AiTranslateResult(
                                items = mergedItems,
                                rawText = if (finalCleanContent.isNotBlank()) finalCleanContent else if (finalThinking.isNotEmpty() || useFallback) "" else parts.content,
                                thinking = finalThinking,
                                finishReason = effectiveFinishReason,
                                elapsedMs = elapsed,
                                model = modelLabel,
                                usedFallbackModel = fallbackFromModel != null,
                                suggestedNames = suggested,
                            ),
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    val isConnectTimeout = t is java.net.http.HttpConnectTimeoutException ||
                        t.cause is java.net.http.HttpConnectTimeoutException
                    val isReadTimeout = !isConnectTimeout && (
                        t is HttpTimeoutException ||
                            t is java.net.SocketTimeoutException ||
                            t.cause is HttpTimeoutException ||
                            t.cause is java.net.SocketTimeoutException
                        )
                    if (isBilibiliIndex && isReadTimeout && fallbackFromModel == null) {
                        val fallback = resolveBilibiliFallbackModel(activeModel, allowTextOnlyFallback = true)
                        if (fallback != null) {
                            AppLog.w("AiTranslate", "B站模型 $activeModel 响应超时，自动回退至 $fallback")
                            if (isBilibili9b) {
                                bilibili9bCooldownUntilMs = System.currentTimeMillis() + BILIBILI_9B_COOLDOWN_MS
                            }
                            fallbackFromModel = activeModel
                            activeModel = fallback
                            temperature = 0.0
                            includeMaxTokens = true
                            repetitionRetried = false
                            malformedRetried = false
                            bestFallback = null
                            attempt = 0
                            null
                        } else {
                            throw t
                        }
                    } else {
                        throw t
                    }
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

    private val HONORIFIC_NAME_REGEX = Regex("""([\p{IsHan}\p{InKatakana}ー]{1,8})(?:さん|くん|ちゃん|様|さま|先生|先輩|殿|氏|っち)""")
    private val KATAKANA_NAME_REGEX = Regex("""[\p{InKatakana}ー]{2,8}""")
    private val ENGLISH_NAME_REGEX = Regex("""(?<![A-Za-z])(?:[A-Z][a-z]{1,12}(?:\s+[A-Z][a-z]{1,12})?)(?![A-Za-z])""")
    private val KATAKANA_STOPWORDS = setOf(
        "ダメ", "ヤバ", "マジ", "キモ", "ウザ", "ホラ", "ヤダ", "イヤ", "ソレ", "コレ", "アレ", "ナニ",
        "ホント", "バイト", "スマホ", "テレビ", "ゲーム", "クラス", "テスト", "ドア", "ベッド", "バス",
        "カフェ", "パン", "コーヒー", "ラーメン", "ケーキ", "ジュース", "ノート", "ペン", "バッグ",
        "スカート", "シャツ", "ドレス", "マンション", "アパート", "コンビニ", "スーパー", "デート",
        "チャンス", "ピンチ", "ショック", "ストレス", "テンション", "リズム", "イメージ", "レベル",
        "スタート", "ストップ", "カット", "クリア", "アウト", "セーフ", "トップ", "ラスト", "ファースト",
        "ゴゴゴ", "ドキドキ", "ワクワク", "キラキラ", "バンバン", "パンパン", "ザワザワ", "ニコニコ",
        "オマエ", "オレ", "ボク", "ワタシ", "キミ", "アナタ", "アイツ", "コイツ", "ソイツ",
        "スゴイ", "カワイイ", "カッコイイ", "ヤバイ", "オッケー", "オーケー", "サンキュー", "ハロー",
    )
    private val ENGLISH_NAME_STOPWORDS = setOf(
        "The", "This", "That", "What", "When", "Where", "Why", "How", "Who", "Wait", "Stop",
        "Look", "Hey", "Yeah", "Yes", "No", "Okay", "Well", "Just", "Now", "Here", "There",
        "Come", "Let", "Don", "Can", "Will", "Are", "You", "She", "Her", "Him", "His", "Our",
        "They", "Them", "Please", "Sorry", "Thanks", "Thank", "Hello", "Good", "Great", "Really",
    )
    private const val MAX_SUGGESTED_NAMES_PER_PAGE = 8
    private const val MAX_SUGGESTED_NAME_LEN = 32

    private fun cleanSuggestedName(raw: String): String {
        val cleaned = AiTranslateRules.cleanToken(raw, MAX_SUGGESTED_NAME_LEN)
            .trim('"', '\'', '「', '」', '『', '』', '（', '）', '(', ')', '、', '，', ',', '。', '.', '！', '!', '？', '?', '・', '…', ' ')
        if (cleaned.isEmpty() || cleaned.length > MAX_SUGGESTED_NAME_LEN) return ""
        if (cleaned.all { it.isDigit() || it.isWhitespace() || !it.isLetterOrDigit() }) return ""
        return cleaned
    }

    /**
     * 静默解析模型顶层可选 `"names"` 字段，任何异常或格式不符均返回空列表，绝不影响主译文解析。
     */
    internal fun parseSuggestedNames(raw: String): List<AiSuggestedName> = runCatching {
        if (raw.isBlank() || !raw.contains("\"names\"")) return@runCatching emptyList()
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return@runCatching emptyList()
        val root = json.parseToJsonElement(raw.substring(start, end + 1)) as? JsonObject ?: return@runCatching emptyList()
        val arr = root["names"] as? JsonArray ?: return@runCatching emptyList()
        val seen = LinkedHashMap<String, AiSuggestedName>()
        for (el in arr) {
            if (seen.size >= MAX_SUGGESTED_NAMES_PER_PAGE) break
            val candidate = when (el) {
                is JsonPrimitive -> {
                    val o = cleanSuggestedName(el.contentOrNull.orEmpty())
                    if (o.isNotEmpty()) AiSuggestedName(original = o) else null
                }
                is JsonObject -> {
                    val orig = cleanSuggestedName(
                        (el["original"] as? JsonPrimitive)?.contentOrNull
                            ?: (el["s"] as? JsonPrimitive)?.contentOrNull
                            ?: (el["name"] as? JsonPrimitive)?.contentOrNull
                            .orEmpty(),
                    )
                    val trans = cleanSuggestedName(
                        (el["translated"] as? JsonPrimitive)?.contentOrNull
                            ?: (el["t"] as? JsonPrimitive)?.contentOrNull
                            .orEmpty(),
                    )
                    if (orig.isNotEmpty()) AiSuggestedName(original = orig, translated = trans) else null
                }
                else -> null
            } ?: continue
            val key = AiTranslateRules.normalizeGlossaryText(candidate.original)
            val prev = seen[key]
            if (prev == null || (prev.translated.isEmpty() && candidate.translated.isNotEmpty())) {
                seen[key] = candidate
            }
        }
        seen.values.toList()
    }.getOrDefault(emptyList())

    /**
     * 免费 OCR 路径（保持扁平 JSON 不变）与未返回 `names` 时的轻量本地专名提取兜底。
     */
    internal fun extractHeuristicSuggestedNames(items: List<AiTranslateItem>): List<AiSuggestedName> {
        if (items.isEmpty()) return emptyList()
        val seen = LinkedHashMap<String, AiSuggestedName>()
        fun addCandidate(raw: String) {
            if (seen.size >= MAX_SUGGESTED_NAMES_PER_PAGE) return
            val cleaned = cleanSuggestedName(raw)
            if (cleaned.length < 2) return
            if (cleaned in KATAKANA_STOPWORDS || cleaned in ENGLISH_NAME_STOPWORDS) return
            val key = AiTranslateRules.normalizeGlossaryText(cleaned)
            if (key !in seen) {
                seen[key] = AiSuggestedName(original = cleaned)
            }
        }
        for (item in items) {
            val orig = item.original
            if (orig.isBlank()) continue
            HONORIFIC_NAME_REGEX.findAll(orig).forEach { m ->
                addCandidate(m.groupValues[1])
            }
            KATAKANA_NAME_REGEX.findAll(orig).forEach { m ->
                val tok = m.value
                if (tok.length in 2..8 && tok !in KATAKANA_STOPWORDS) {
                    addCandidate(tok)
                }
            }
            // 仅抽取非句首的英文大写专名，降低普通句首动词/代词误报
            ENGLISH_NAME_REGEX.findAll(orig).forEach { m ->
                val tok = m.value.trim()
                val firstWord = tok.substringBefore(' ')
                if (m.range.first > 0 && tok !in ENGLISH_NAME_STOPWORDS && firstWord !in ENGLISH_NAME_STOPWORDS) {
                    val prev = orig.getOrNull(m.range.first - 1)
                    if (prev != null && prev !in setOf('.', '!', '?')) {
                        addCandidate(tok)
                    }
                }
            }
            if (seen.size >= MAX_SUGGESTED_NAMES_PER_PAGE) break
        }
        return seen.values.toList()
    }

    internal fun mergeOcrTranslations(
        regions: List<LocalOcrDetectedRegion>,
        rawLlmText: String,
    ): List<AiTranslateItem> {
        val validIndices = regions.mapTo(HashSet(regions.size)) { it.index }
        val parsed = parseOcrTranslationOnce(rawLlmText, alreadySplitThink = false, validIndices = validIndices)
        return mergeOcrTranslationsFromParsed(regions, rawLlmText, parsed)
    }

    private fun mergeOcrTranslationsFromParsed(
        regions: List<LocalOcrDetectedRegion>,
        rawLlmText: String,
        parsedOcr: ParsedOcrTranslation,
    ): List<AiTranslateItem> {
        if (parsedOcr.flatMap.isNotEmpty()) {
            return regions.map { r ->
                val translated = parsedOcr.flatMap[r.index]?.takeIf { it.isNotBlank() } ?: r.text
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
        val parsed = if (parsedOcr.items.isNotEmpty() || parsedOcr.looksMalformed) {
            parsedOcr.items
        } else {
            // CONSTRAINT: 多气泡页禁用纯文本整段兜底，避免未分段的整坨译文被全部塞进 #1 气泡。
            parseTranslationItems(rawLlmText, preserveExplicitIndex = true, allowPlainLineFallback = regions.size == 1)
        }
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

    /** 增量扫描 SSE 文本中已完整闭合的 OCR 译文键值（兼容扁平 `{"1":"..."}` 与 `{"items":[{"index":1,"translated":"..."}]}`）。 */
    internal fun extractIncrementalOcrMap(
        raw: String,
        alreadySplitThink: Boolean = false,
        validIndices: Set<Int>? = null,
    ): Map<Int, String> {
        val withoutThink = if (alreadySplitThink) raw else splitThinkTags(raw).second
        val candidate = stripCodeFence(withoutThink.trim())
        if (candidate.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, String>()

        if (candidate.contains("\"items\"")) {
            val objs = scanClosedJsonObjectsInArray(candidate, "items")
            objs.forEach { rawObj ->
                val obj = runCatching { json.parseToJsonElement(rawObj).jsonObject }.getOrNull() ?: return@forEach
                val idx = obj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: return@forEach
                val translated = obj["translated"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (idx > 0 && translated.isNotEmpty()) {
                    out[idx] = translated
                }
            }
            return out
        }

        val objStart = candidate.indexOf('{')
        if (objStart < 0) return emptyMap()
        var i = objStart + 1
        val n = candidate.length
        while (i < n) {
            while (i < n && (candidate[i].isWhitespace() || candidate[i] == ',')) i++
            if (i >= n || candidate[i] == '}') break
            if (candidate[i] != '"') {
                i++
                continue
            }
            val keyParsed = parseJsonStringToken(candidate, i) ?: break
            val keyText = keyParsed.first.trim()
            i = keyParsed.second
            while (i < n && candidate[i].isWhitespace()) i++
            if (i >= n || candidate[i] != ':') continue
            i++
            while (i < n && candidate[i].isWhitespace()) i++
            if (i >= n) break
            val idx = keyText.toIntOrNull()
            if (candidate[i] == '"') {
                val valParsed = parseJsonStringToken(candidate, i) ?: break
                val valText = valParsed.first.trim()
                i = valParsed.second
                if (idx != null && idx > 0 && valText.isNotEmpty()) {
                    out[idx] = valText
                }
            } else if (candidate[i] == '{' || candidate[i] == '[') {
                var depth = 0
                var inStr = false
                while (i < n) {
                    val ch = candidate[i]
                    if (inStr) {
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (ch == '"') inStr = false
                    } else when (ch) {
                        '"' -> inStr = true
                        '{', '[' -> depth++
                        '}', ']' -> {
                            depth--
                            if (depth == 0) {
                                i++
                                break
                            }
                        }
                    }
                    i++
                }
                if (depth > 0) break
            } else {
                while (i < n && candidate[i] != ',' && candidate[i] != '}') i++
            }
        }
        return recoverEmbeddedNumberedPairs(out, validIndices)
    }

    /** 增量扫描视觉直译 SSE 文本中 `"items"` 数组内已完整闭合的单个气泡对象。 */
    internal fun extractIncrementalVisionItems(
        raw: String,
        cropRect: CropRect? = null,
        alreadySplitThink: Boolean = false,
    ): List<AiTranslateItem> {
        val withoutThink = if (alreadySplitThink) raw else splitThinkTags(raw).second
        val candidate = stripCodeFence(withoutThink.trim())
        if (candidate.isEmpty()) return emptyList()
        val rawObjects = scanClosedJsonObjectsInArray(candidate, "items")
        if (rawObjects.isEmpty()) return emptyList()
        val out = ArrayList<AiTranslateItem>(rawObjects.size)
        rawObjects.forEach { rawObj ->
            val itemObj = runCatching { json.parseToJsonElement(rawObj).jsonObject }.getOrNull() ?: return@forEach
            val translated = itemObj["translated"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (translated.isEmpty()) return@forEach
            val original = itemObj["original"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val kind = itemObj["kind"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifEmpty { "dialogue" }
            val kindLower = kind.lowercase()
            if (kindLower == "sfx" || kindLower == "sound_effect" || kindLower == "onomatopoeia") {
                return@forEach
            }
            val rawBox = parseBoxRect((itemObj["box_2d"] as? JsonArray) ?: (itemObj["box"] as? JsonArray))
            val fullBox = if (rawBox != null && cropRect != null) rawBox.remapFromCrop(cropRect) else rawBox
            val explicitIdx = itemObj["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: (out.size + 1)
            out.add(AiTranslateItem(index = explicitIdx, kind = kind, original = original, translated = translated, box = fullBox))
        }
        return out
    }

    private fun decodeJsonStringLiteral(rawLit: String): String =
        runCatching { json.parseToJsonElement(rawLit).jsonPrimitive.contentOrNull }.getOrNull()
            ?: unescapeTolerantJsonString(rawLit.substring(1, rawLit.length - 1))

    private fun parseJsonStringToken(text: String, startQuote: Int): Pair<String, Int>? {
        val n = text.length
        if (startQuote >= n || text[startQuote] != '"') return null
        var i = startQuote + 1
        while (i < n) {
            val ch = text[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (ch == '"') {
                val rawLit = text.substring(startQuote, i + 1)
                return decodeJsonStringLiteral(rawLit) to (i + 1)
            }
            i++
        }
        return null
    }

    private fun scanClosedJsonObjectsInArray(candidate: String, arrayKey: String): List<String> {
        val keyIdx = candidate.indexOf("\"$arrayKey\"")
        val arrStart = if (keyIdx >= 0) candidate.indexOf('[', keyIdx) else candidate.indexOf('[')
        if (arrStart < 0) return emptyList()
        val objects = ArrayList<String>()
        var i = arrStart + 1
        val n = candidate.length
        var depth = 0
        var objStart = -1
        var inString = false
        var escaped = false
        while (i < n) {
            val ch = candidate[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> {
                        if (depth == 0) objStart = i
                        depth++
                    }
                    '}' -> {
                        if (depth > 0) {
                            depth--
                            if (depth == 0 && objStart >= 0) {
                                objects.add(candidate.substring(objStart, i + 1))
                                objStart = -1
                            }
                        }
                    }
                    ']' -> if (depth == 0) break
                }
            }
            i++
        }
        return objects
    }

    private val TOP_LEVEL_ITEMS_KEY_REGEX = Regex("""^\{\s*"items"\s*:""")
    private val QUOTED_NUMBER_KEY_REGEX = Regex("""\{\s*"\d+"\s*:""")

    internal data class ParsedOcrTranslation(
        val flatMap: Map<Int, String>,
        val items: List<AiTranslateItem>,
        val looksMalformed: Boolean,
        val hasClosedObject: Boolean,
        val hasUsableMatch: Boolean,
    )

    private fun stripFirstCodeFence(text: String): String {
        val trimmed = text.trim()
        val stripped = stripCodeFence(trimmed)
        if (stripped != trimmed) return stripped
        val startFence = trimmed.indexOf("```")
        if (startFence >= 0) {
            val bodyStart = trimmed.indexOf('\n', startFence).takeIf { it >= 0 }?.plus(1) ?: (startFence + 3)
            val endFence = trimmed.indexOf("```", bodyStart)
            return if (endFence > bodyStart) {
                trimmed.substring(bodyStart, endFence).trim()
            } else {
                trimmed.substring(bodyStart).trim()
            }
        }
        return trimmed
    }

    private fun isLikelyMalformedJsonCandidate(candidate: String): Boolean {
        if (candidate.isEmpty()) return false
        if (candidate.startsWith('{') && ':' in candidate) return true
        if (candidate.startsWith('[') && '{' in candidate) return true
        val braceIdx = candidate.indexOf('{')
        if (braceIdx >= 0) {
            val tail = candidate.substring(braceIdx)
            if (QUOTED_NUMBER_KEY_REGEX.containsMatchIn(tail) ||
                "\"items\"" in tail ||
                "\"translated\"" in tail
            ) {
                return true
            }
        }
        return false
    }

    /** 单次解析 OCR 协同翻译响应，避免重复剥离思考标签/代码围栏与重复触发 JSON 异常解析。 */
    internal fun parseOcrTranslationOnce(
        raw: String,
        alreadySplitThink: Boolean = false,
        validIndices: Set<Int>? = null,
    ): ParsedOcrTranslation {
        val withoutThink = if (alreadySplitThink) raw else splitThinkTags(raw).second
        val candidate = stripFirstCodeFence(withoutThink)
        val flatResult = parseFlatNumberedJsonCandidate(candidate, validIndices)
        val recoveredFlat = recoverCollapsedSingleBubble(flatResult.map, validIndices)
        val items = if (recoveredFlat.isEmpty()) {
            parseJsonItemsArray(candidate, cropRect = null, preserveExplicitIndex = true).orEmpty()
        } else {
            emptyList()
        }
        val collapsedSingle = isCollapsedSingleBubbleMap(recoveredFlat, validIndices)
        val flatMatched = !collapsedSingle && recoveredFlat.isNotEmpty() && (validIndices == null || recoveredFlat.keys.any { it in validIndices })
        val itemsMatched = items.isNotEmpty() && (validIndices == null || items.any { it.index in validIndices })
        val hasUsable = flatMatched || itemsMatched
        val looksMalformed = !hasUsable && (collapsedSingle || isLikelyMalformedJsonCandidate(candidate))
        val hasClosedObject = if (recoveredFlat.isNotEmpty()) flatResult.hasClosedObject else (items.isNotEmpty())
        return ParsedOcrTranslation(
            flatMap = if (collapsedSingle) emptyMap() else recoveredFlat,
            items = items,
            looksMalformed = looksMalformed,
            hasClosedObject = hasClosedObject,
            hasUsableMatch = hasUsable,
        )
    }

    /** 判断文本是否已包含可安全贴回气泡的结构化 OCR 译文（严格/容错编号 JSON 或 items 数组）。 */
    internal fun hasUsableOcrTranslation(rawLlmText: String, validIndices: Set<Int>? = null): Boolean =
        parseOcrTranslationOnce(rawLlmText, alreadySplitThink = false, validIndices = validIndices).hasUsableMatch

    /** 判断剥离思考标签与代码围栏后是否为疑似损坏的 JSON 对象/数组，防止按行兜底误将其整坨塞入 #1 气泡。 */
    internal fun looksLikeMalformedJsonObject(raw: String): Boolean {
        val (_, withoutThink) = splitThinkTags(raw)
        val candidate = stripFirstCodeFence(withoutThink)
        return isLikelyMalformedJsonCandidate(candidate)
    }

    private data class FlatParseResult(val map: Map<Int, String>, val hasClosedObject: Boolean)

    /** 解析 B 站 Index-Translate 等翻译模型返回的扁平数字键值 JSON（`{"1":"译文1","2":"译文2"}`），严格失败时自动容错恢复。 */
    internal fun parseFlatNumberedJsonMap(raw: String): Map<Int, String> {
        val (_, withoutThink) = splitThinkTags(raw)
        val candidate = stripFirstCodeFence(withoutThink)
        return parseFlatNumberedJsonCandidate(candidate).map
    }

    private fun parseFlatNumberedJsonCandidate(candidate: String, validIndices: Set<Int>? = null): FlatParseResult {
        val objStart = candidate.indexOf('{')
        val objEnd = candidate.lastIndexOf('}')
        if (objStart >= 0 && objEnd > objStart) {
            val obj = runCatching {
                json.parseToJsonElement(candidate.substring(objStart, objEnd + 1)).jsonObject
            }.getOrNull()
            if (obj != null) {
                if ("items" in obj) return FlatParseResult(emptyMap(), hasClosedObject = true)
                val out = LinkedHashMap<Int, String>()
                obj.forEach { (k, v) ->
                    val idx = k.trim().toIntOrNull() ?: return@forEach
                    val prim = v as? JsonPrimitive ?: return@forEach
                    if (!prim.isString) return@forEach
                    val text = prim.contentOrNull?.trim().orEmpty()
                    if (idx > 0 && text.isNotEmpty()) out[idx] = text
                }
                return FlatParseResult(recoverEmbeddedNumberedPairs(out, validIndices), hasClosedObject = true)
            }
        }
        val tolerant = parseTolerantNumberedJsonMap(candidate)
        val hasClose = objStart >= 0 && objEnd > objStart
        if (tolerant.isNotEmpty()) {
            return FlatParseResult(recoverEmbeddedNumberedPairs(tolerant, validIndices), hasClosedObject = hasClose)
        }
        val numberedLines = parseNumberedLinesMap(candidate, validIndices)
        return FlatParseResult(
            numberedLines,
            hasClosedObject = numberedLines.isNotEmpty() && (validIndices == null || numberedLines.size >= validIndices.size),
        )
    }

    /** 线性解析 `1. ...` / `1: ...` / `[1] ...` / `【1】...` 编号行，供模型忽略 JSON 时按气泡精准还原。 */
    internal fun parseNumberedLinesMap(text: String, validIndices: Set<Int>? = null): Map<Int, String> {
        if (text.isBlank()) return emptyMap()
        val out = LinkedHashMap<Int, String>()
        var currentKey: Int? = null
        val currentBuf = StringBuilder()
        fun flush() {
            val k = currentKey ?: return
            val value = currentBuf.toString().trim()
            if (k > 0 && value.isNotEmpty() && k !in out && (validIndices == null || k in validIndices)) {
                out[k] = value
            }
            currentKey = null
            currentBuf.setLength(0)
        }
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val parsed = parseNumberedLinePrefix(line)
            if (parsed != null && (validIndices == null || parsed.first in validIndices)) {
                flush()
                currentKey = parsed.first
                currentBuf.append(parsed.second)
            } else if (currentKey != null) {
                if (currentBuf.isNotEmpty()) currentBuf.append('\n')
                currentBuf.append(line)
            }
        }
        flush()
        return out
    }

    private fun parseNumberedLinePrefix(line: String): Pair<Int, String>? {
        val n = line.length
        var i = 0
        val bracketClose = when {
            i < n && line[i] == '[' -> { i++; ']' }
            i < n && line[i] == '【' -> { i++; '】' }
            i < n && line[i] == '(' -> { i++; ')' }
            i < n && line[i] == '（' -> { i++; '）' }
            else -> null
        }
        val numStart = i
        var acc = 0L
        while (i < n && line[i] in '0'..'9') {
            acc = acc * 10L + (line[i] - '0')
            if (acc > Int.MAX_VALUE) return null
            i++
        }
        if (i == numStart || acc <= 0L) return null
        if (bracketClose != null) {
            if (i >= n || line[i] != bracketClose) return null
            i++
            if (i < n && isNumberedPrefixSep(line[i])) i++
        } else {
            if (i >= n || !isNumberedPrefixSep(line[i])) return null
            i++
        }
        val rest = line.substring(i).trim()
        if (rest.isEmpty()) return null
        return acc.toInt() to rest
    }

    private fun isNumberedPrefixSep(c: Char): Boolean =
        c == '.' || c == '、' || c == ':' || c == '：' || c == ')' || c == '）'

    /** 若多气泡请求被模型合并塞进单一键，先尝试按内嵌编号行或等量换行无损拆回各气泡。 */
    private fun recoverCollapsedSingleBubble(map: Map<Int, String>, validIndices: Set<Int>?): Map<Int, String> {
        if (validIndices == null || validIndices.size < 2 || map.size != 1) return map
        val (onlyKey, rawValue) = map.entries.first()
        if (onlyKey !in validIndices || !rawValue.contains('\n')) return map
        val byNumbers = parseNumberedLinesMap(rawValue, validIndices)
        if (byNumbers.size >= 2) return byNumbers
        val lines = rawValue.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size == validIndices.size) {
            val ordered = validIndices.sorted()
            val out = LinkedHashMap<Int, String>(ordered.size)
            ordered.forEachIndexed { idx, key -> out[key] = lines[idx] }
            return out
        }
        return map
    }

    private fun isCollapsedSingleBubbleMap(map: Map<Int, String>, validIndices: Set<Int>?): Boolean {
        if (validIndices == null || validIndices.size < 2 || map.size != 1) return false
        val value = map.values.first()
        val nonEmptyLines = value.lineSequence().count { it.isNotBlank() }
        return nonEmptyLines >= 2
    }

    /**
     * 线性 O(N) 拆解单条译文中被小模型误转义或漏闭合后吞入的 `", "N": "` 键值边界。
     * CONSTRAINT: 严禁使用含嵌套量词的正则以防回溯卡死；仅拆解命中有效编号集合且不与既有键冲突的边界。
     */
    internal fun recoverEmbeddedNumberedPairs(
        map: Map<Int, String>,
        validIndices: Set<Int>? = null,
    ): Map<Int, String> {
        if (map.isEmpty()) return map
        val out = LinkedHashMap<Int, String>(map.size)
        map.forEach { (key, rawValue) ->
            if (key <= 0) return@forEach
            val n = rawValue.length
            fun consumeQuote(pos: Int): Int = when {
                pos < n && rawValue[pos] == '"' -> pos + 1
                pos + 1 < n && rawValue[pos] == '\\' && rawValue[pos + 1] == '"' -> pos + 2
                else -> -1
            }
            var curKey = key
            var segStart = 0
            var foundAny = false
            var i = 0
            while (i < n) {
                var p = consumeQuote(i)
                if (p < 0) {
                    i++
                    continue
                }
                while (p < n && rawValue[p].isWhitespace()) p++
                if (p >= n || rawValue[p] != ',') {
                    i++
                    continue
                }
                p++
                while (p < n && rawValue[p].isWhitespace()) p++
                p = consumeQuote(p)
                if (p < 0) {
                    i++
                    continue
                }
                val numStart = p
                var acc = 0L
                while (p < n && rawValue[p] in '0'..'9') {
                    acc = acc * 10L + (rawValue[p] - '0')
                    if (acc > Int.MAX_VALUE) break
                    p++
                }
                if (p == numStart || acc <= 0L || acc > Int.MAX_VALUE) {
                    i++
                    continue
                }
                val nextKey = acc.toInt()
                p = consumeQuote(p)
                if (p < 0) {
                    i++
                    continue
                }
                while (p < n && rawValue[p].isWhitespace()) p++
                if (p >= n || rawValue[p] != ':') {
                    i++
                    continue
                }
                p++
                while (p < n && rawValue[p].isWhitespace()) p++
                val valStart = consumeQuote(p)
                if (valStart < 0) {
                    i++
                    continue
                }
                val validNext = nextKey != curKey &&
                    nextKey !in out &&
                    nextKey !in map &&
                    (validIndices == null || nextKey in validIndices)
                if (!validNext) {
                    i++
                    continue
                }
                foundAny = true
                val piece = cleanEmbeddedSegment(rawValue.substring(segStart, i))
                if (piece.isNotEmpty() && curKey !in out) {
                    out[curKey] = piece
                }
                curKey = nextKey
                segStart = valStart
                i = valStart
            }
            if (!foundAny) {
                if (key !in out) out[key] = rawValue
            } else {
                val tail = cleanEmbeddedSegment(rawValue.substring(segStart))
                if (tail.isNotEmpty() && curKey !in out) {
                    out[curKey] = tail
                }
            }
        }
        return out
    }

    private fun cleanEmbeddedSegment(fragment: String): String {
        var s = fragment.trim()
        if (s.endsWith("\\\"") && s.count { it == '"' } % 2 == 1) {
            s = s.substring(0, s.length - 2).trim()
        } else if (s.endsWith('"') && s.count { it == '"' } % 2 == 1) {
            s = s.substring(0, s.length - 1).trim()
        }
        return s
    }

    /**
     * 线性 O(N) 容错解析扁平数字键值 JSON（如模型遇到 `「」` 漏写英文双引号或末尾多出孤立 `"`）。
     * CONSTRAINT: 仅匹配位于 `{` 或 `,` 之后的编号键；禁止使用带嵌套量词的正则以防回溯卡死。
     */
    internal fun parseTolerantNumberedJsonMap(candidate: String): Map<Int, String> {
        val objStart = candidate.indexOf('{')
        if (objStart < 0) return emptyMap()
        val lastBrace = candidate.lastIndexOf('}')
        val endExclusive = if (lastBrace > objStart) lastBrace else candidate.length
        val slice = candidate.substring(objStart, endExclusive)
        if (TOP_LEVEL_ITEMS_KEY_REGEX.containsMatchIn(slice)) return emptyMap()

        val n = slice.length
        var i = 1
        while (i < n && slice[i].isWhitespace()) i++
        val firstKeyProbe = readNumberedKeyAt(slice, i, n, requireQuotedKey = false) ?: return emptyMap()
        val requireQuoted = firstKeyProbe.quoted
        val out = LinkedHashMap<Int, String>()
        while (i < n) {
            val curKey = readNumberedKeyAt(slice, i, n, requireQuotedKey = requireQuoted) ?: break
            val keyNum = curKey.keyNum
            var valStart = curKey.afterColon
            while (valStart < n && slice[valStart].isWhitespace()) valStart++
            if (valStart >= n) break

            var decodedValue: String? = null
            var nextPos = -1
            var closeObject = false
            if (slice[valStart] == '"') {
                val strictStr = parseJsonStringToken(slice, valStart)
                if (strictStr != null) {
                    var after = strictStr.second
                    while (after < n && slice[after].isWhitespace()) after++
                    if (after >= n) {
                        decodedValue = strictStr.first.trim()
                        nextPos = n
                    } else if (slice[after] == '}') {
                        decodedValue = strictStr.first.trim()
                        nextPos = n
                        closeObject = true
                    } else if (slice[after] == ',') {
                        var afterComma = after + 1
                        while (afterComma < n && slice[afterComma].isWhitespace()) afterComma++
                        if (afterComma >= n || slice[afterComma] == '}') {
                            decodedValue = strictStr.first.trim()
                            nextPos = n
                            closeObject = afterComma < n && slice[afterComma] == '}'
                        } else {
                            val peekNext = readNumberedKeyAt(slice, afterComma, n, requireQuotedKey = requireQuoted)
                            if (peekNext != null && peekNext.keyNum !in out && peekNext.keyNum != keyNum) {
                                decodedValue = strictStr.first.trim()
                                nextPos = afterComma
                            }
                        }
                    }
                }
            }

            if (decodedValue == null) {
                var scan = valStart
                var valEnd = n
                var foundNext = n
                while (scan < n) {
                    val ch = slice[scan]
                    if (ch == ',') {
                        var afterComma = scan + 1
                        while (afterComma < n && slice[afterComma].isWhitespace()) afterComma++
                        if (afterComma >= n || slice[afterComma] == '}') {
                            valEnd = scan
                            foundNext = n
                            closeObject = afterComma < n && slice[afterComma] == '}'
                            break
                        }
                        val peekNext = readNumberedKeyAt(slice, afterComma, n, requireQuotedKey = requireQuoted)
                        if (peekNext != null && peekNext.keyNum !in out && peekNext.keyNum != keyNum) {
                            valEnd = scan
                            foundNext = afterComma
                            break
                        }
                    }
                    scan++
                }
                decodedValue = cleanTolerantJsonValue(slice.substring(valStart, valEnd))
                nextPos = foundNext
            }

            if (keyNum > 0 && decodedValue.isNotEmpty() && keyNum !in out) {
                out[keyNum] = decodedValue
            }
            if (closeObject || nextPos <= i) break
            i = nextPos
        }
        return out
    }

    private data class NumberedKeyToken(val keyNum: Int, val afterColon: Int, val quoted: Boolean)

    private fun readNumberedKeyAt(
        s: String,
        start: Int,
        end: Int,
        requireQuotedKey: Boolean,
    ): NumberedKeyToken? {
        var i = start
        if (i >= end) return null
        val quoted = s[i] == '"'
        if (requireQuotedKey && !quoted) return null
        if (quoted) i++
        val numStart = i
        var acc = 0L
        while (i < end && s[i] in '0'..'9') {
            acc = acc * 10L + (s[i] - '0')
            if (acc > Int.MAX_VALUE) return null
            i++
        }
        if (i == numStart) return null
        if (quoted) {
            if (i >= end || s[i] != '"') return null
            i++
        }
        while (i < end && s[i].isWhitespace()) i++
        if (i >= end || s[i] != ':') return null
        return NumberedKeyToken(keyNum = acc.toInt(), afterColon = i + 1, quoted = quoted)
    }

    private fun cleanTolerantJsonValue(rawFragment: String): String {
        val trimmed = rawFragment.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
            return decodeJsonStringLiteral(trimmed).trim()
        }
        if (!trimmed.startsWith('"') && trimmed.endsWith('"') && trimmed.count { it == '"' } % 2 == 1) {
            return trimmed.substring(0, trimmed.length - 1).trim()
        }
        return trimmed
    }

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun unescapeTolerantJsonString(body: String): String {
        if ('\\' !in body) return body
        val sb = StringBuilder(body.length)
        var i = 0
        val n = body.length
        while (i < n) {
            val ch = body[i]
            if (ch == '\\' && i + 1 < n) {
                when (val next = body[i + 1]) {
                    '"', '\\', '/' -> { sb.append(next); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 6 <= n &&
                            isHexDigit(body[i + 2]) &&
                            isHexDigit(body[i + 3]) &&
                            isHexDigit(body[i + 4]) &&
                            isHexDigit(body[i + 5])
                        ) {
                            sb.append(body.substring(i + 2, i + 6).toInt(16).toChar())
                            i += 6
                        } else {
                            sb.append(ch).append(next)
                            i += 2
                        }
                    }
                    else -> { sb.append(ch).append(next); i += 2 }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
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
        if ('<' !in trimmed) return "" to trimmed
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
        allowPlainLineFallback: Boolean = true,
    ): List<AiTranslateItem> {
        val (_, withoutThink) = splitThinkTags(raw)
        val trimmed = withoutThink.trim()
        if (trimmed.isEmpty()) return emptyList()

        val jsonCandidate = stripCodeFence(trimmed)
        val parsed = parseJsonItemsArray(jsonCandidate, cropRect, preserveExplicitIndex)
        if (parsed != null) return ensureRegionFallbackBoxes(parsed, cropRect)
        if (!allowPlainLineFallback) return emptyList()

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

        // CONSTRAINT: 一次性批量 readPixels 拷贝到内存数组，消除气泡泛洪与采样阶段数万次跨 JNI getColor 往返。
        val rgbaPixels = runCatching {
            val info = org.jetbrains.skia.ImageInfo(
                w,
                h,
                org.jetbrains.skia.ColorType.RGBA_8888,
                org.jetbrains.skia.ColorAlphaType.UNPREMUL,
            )
            skia.readPixels(info, w * 4, 0, 0)
        }.getOrNull()

        fun pixelArgb(px: Int, py: Int): Int {
            val cx = px.coerceIn(0, w - 1)
            val cy = py.coerceIn(0, h - 1)
            if (rgbaPixels != null) {
                val off = (cy * w + cx) * 4
                val r = rgbaPixels[off].toInt() and 0xFF
                val g = rgbaPixels[off + 1].toInt() and 0xFF
                val bl = rgbaPixels[off + 2].toInt() and 0xFF
                return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or bl
            }
            return skia.getColor(cx, cy)
        }

        fun pixelLum(px: Int, py: Int): Int {
            val argb = pixelArgb(px, py)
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
                    val argb = pixelArgb(px, py)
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
        val (sx, sy, cropW, cropH) = computeCropPixelBounds(bitmap.width.coerceAtLeast(1), bitmap.height.coerceAtLeast(1), cropNormalized)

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
        glossaryHash: Int = 0,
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
            glossaryHash.toString(),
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
        app.gamanga.desktop.ui.reader.InpaintPatchBitmapCache.clear()
    }
}
