package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class LocalOcrDetectedRegion(
    val index: Int,
    val kind: String,
    val box: TextBoxRect,
    val text: String,
    val confidence: Float = 1f,
    val isWhiteBubble: Boolean = true,
    val inpaintPatchPath: String? = null,
)

data class LocalOcrPageReport(
    val regions: List<LocalOcrDetectedRegion>,
    val providerUsed: String,
    val elapsedMs: Long,
)

data class LocalUpscaleReport(
    val outputFile: File,
    val width: Int,
    val height: Int,
    val providerUsed: String,
    val elapsedMs: Long,
)

/**
 * Rust 本地 OCR / 智能擦除 Sidecar 客户端（stdin/stdout 行级 JSON-RPC）。
 *
 * CONSTRAINT: 仅在「AI 翻译 API 已配置就绪 + 本地 OCR 已启用 + 基础包已就绪」且用户在阅读器打开 AI 翻译或触发翻译时按需拉起；
 * 平时浏览书架/详情绝不驻留进程；阅读器全部关闭或空闲超时后立即退出释放内存与显存。
 */
object LocalOcrClient {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rpcMutex = Mutex()
    /**
     * 进程内 DLL 模式允许最多 2 路调用重叠（1 路在 Rust 锁内跑 GPU 推理，1 路在锁外完成读图解码/写盘），
     * 实现 CPU 编解码与 GPU 推理流水线并行；传统子进程管道模式仍由 rpcMutex 严格串行。
     */
    private val nativePipelinePermits = Semaphore(2)
    private val activeOcrWaiters = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeForegroundUpscaleWaiters = java.util.concurrent.atomic.AtomicInteger(0)
    private val lifecycleGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val lifecycleLock = Any()
    private val processLock = Any()
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gamanga-ocr-idle-reaper").apply { isDaemon = true }
    }

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var reader: BufferedReader? = null
    @Volatile private var idleFuture: ScheduledFuture<*>? = null

    /** 判断当前是否满足按需拉起本地 OCR 常驻进程的全部前置条件。 */
    fun canActivate(
        aiSettings: AiTranslateSettings = AiTranslateStore.settings.value,
        ocrSettings: LocalOcrSettings = LocalOcrStore.settings.value,
        baseReady: Boolean = LocalOcrPluginManager.isBaseReady(),
    ): Boolean = aiSettings.enabled && aiSettings.isReady && ocrSettings.enabled && baseReady

    fun isRunning(): Boolean = LocalOcrNativeBridge.isLoaded() || process?.isAlive == true

    /**
     * 当用户在阅读器点击「AI 翻译」按钮打开面板时调用：
     * 仅在满足前置条件且开启了常驻进程时才拉起 Worker（若开启模型热启动则发送 warmup 预加载）。
     */
    suspend fun onReaderTranslateOpened(
        aiSettings: AiTranslateSettings = AiTranslateStore.settings.value,
        ocrSettings: LocalOcrSettings = LocalOcrStore.settings.value,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!canActivate(aiSettings, ocrSettings) || !ocrSettings.residentProcess) {
            return@withContext false
        }
        rpcMutex.withLock {
            cancelIdleShutdownLocked()
            runCatching {
                ensureWorkerReadyLocked()
                scheduleIdleShutdownLocked(ocrSettings.idleShutdownMinutes)
                if (ocrSettings.effectiveWarmup) {
                    val effectiveGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(ocrSettings.gpuAcceleration)
                    val armed = if (LocalOcrNativeBridge.isLoaded()) {
                        LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu)
                    } else {
                        false
                    }
                    var usedDirectMl = false
                    try {
                        val resp = sendCommandLocked(buildWarmupCommand(ocrSettings, effectiveGpu))
                        usedDirectMl = resp.contains("\"directml\"")
                    } finally {
                        LocalOcrNativeBridge.gpuSentinel.endGpuCall(armed, usedDirectMl)
                    }
                }
                true
            }.onFailure { err ->
                AppLog.w("LocalOcr", "预热本地 OCR 引擎失败：${err.message}")
            }.getOrDefault(false)
        }
    }

    /** 对单页漫画图片执行本地气泡检测 + OCR 识别 + 可选 LaMa 擦除。 */
    suspend fun analyzePage(
        imageFile: File,
        ocrSettings: LocalOcrSettings = LocalOcrStore.settings.value,
        isPrefetch: Boolean = false,
    ): Result<LocalOcrPageReport> = withContext(Dispatchers.IO) {
        if (!LocalOcrPluginManager.isBaseReady()) {
            return@withContext Result.failure(IllegalStateException("本地 OCR 基础包尚未就绪"))
        }
        // CONSTRAINT: 后台预译 OCR 避让前台交互式超分辨率，防止双页翻译时手动切换超分被长队列饿死。
        while (isPrefetch && activeForegroundUpscaleWaiters.get() > 0) {
            kotlinx.coroutines.delay(50L)
        }
        activeOcrWaiters.incrementAndGet()
        try {
            rpcMutex.withLock {
                cancelIdleShutdownLocked()
                try {
                    ensureWorkerReadyLocked()
                    val effectiveGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(ocrSettings.gpuAcceleration)
                    val req = buildJsonObject {
                        put("cmd", "analyze_page")
                        put("image_path", imageFile.absolutePath)
                        put("detector_model", resolveDetectorPath(ocrSettings).absolutePath)
                        put("recognizer_tier", ocrSettings.recognizerTier.id)
                        put("models_dir", LocalOcrPluginManager.translateDir().absolutePath)
                        put("max_side", ocrSettings.detectPriority.maxSidePx)
                        put("gpu", effectiveGpu)
                        put("inpaint", ocrSettings.inpaintEnabled && LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8))
                        put("exclude_external_sfx", true)
                    }.toString()
                    val armed = if (LocalOcrNativeBridge.isLoaded()) {
                        LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu)
                    } else {
                        false
                    }
                    var usedDirectMl = false
                    val report = try {
                        val respLine = sendCommandLocked(req)
                        val parsed = parseAnalyzeResponse(respLine)
                        usedDirectMl = parsed.providerUsed.equals("directml", ignoreCase = true)
                        parsed
                    } finally {
                        LocalOcrNativeBridge.gpuSentinel.endGpuCall(armed, usedDirectMl)
                    }
                    if (ocrSettings.residentProcess) {
                        scheduleIdleShutdownLocked(ocrSettings.idleShutdownMinutes)
                    } else {
                        shutdownLocked()
                    }
                    Result.success(report)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    shutdownLocked()
                    Result.failure(e)
                }
            }
        } finally {
            activeOcrWaiters.decrementAndGet()
        }
    }

    internal fun resolveUpscaleTileSize(effectiveGpu: Boolean, requestedTileSize: Int): Int =
        if (requestedTileSize > 0) requestedTileSize else if (effectiveGpu) 512 else 256

    private suspend inline fun <T> withWorkerAccess(crossinline block: () -> T): T {
        if (LocalOcrNativeBridge.ensureLoaded() != null) {
            return nativePipelinePermits.withPermit { block() }
        }
        return rpcMutex.withLock {
            ensureWorkerReadyLocked()
            block()
        }
    }

    /** 对单页漫画图片执行本地 2× AI 超分辨率（优先进程内 DLL，缺失时回退外部 Worker）。 */
    suspend fun upscalePage(
        imageFile: File,
        outputFile: File,
        modelFile: File,
        range255: Boolean,
        gpuAcceleration: Boolean = true,
        tileSize: Int = 0,
        tilePad: Int = 16,
        isPrefetch: Boolean = false,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): Result<LocalUpscaleReport> = withContext(Dispatchers.IO) {
        if (!LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME)) {
            return@withContext Result.failure(IllegalStateException("本地 ONNX 推理底座尚未就绪"))
        }
        if (!modelFile.isFile) {
            return@withContext Result.failure(IllegalStateException("超分辨率模型文件不存在"))
        }
        // CONSTRAINT: 后台预超分主动避让正在排队的本地 OCR 与前台可见页超分，
        // 若用户翻到该页触发 promotedToForeground，则立即解除避让接管执行。
        while (
            isPrefetch &&
            promotedToForeground?.get() != true &&
            (activeOcrWaiters.get() > 0 || activeForegroundUpscaleWaiters.get() > 0)
        ) {
            kotlinx.coroutines.delay(40L)
        }
        if (!isPrefetch) activeForegroundUpscaleWaiters.incrementAndGet()
        try {
            withWorkerAccess {
                cancelIdleShutdownLocked()
                try {
                    lifecycleGeneration.incrementAndGet()
                    val effectiveGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(gpuAcceleration)
                    val resolvedTileSize = resolveUpscaleTileSize(effectiveGpu, tileSize)
                    val req = buildJsonObject {
                        put("cmd", "upscale_page")
                        put("image_path", imageFile.absolutePath)
                        put("output_path", outputFile.absolutePath)
                        put("model_path", modelFile.absolutePath)
                        put("range_255", range255)
                        put("tile_size", resolvedTileSize)
                        put("tile_pad", tilePad)
                        put("gpu", effectiveGpu)
                    }.toString()
                    val armed = if (LocalOcrNativeBridge.isLoaded()) {
                        LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu)
                    } else {
                        false
                    }
                    var usedDirectMl = false
                    val report = try {
                        val respLine = sendCommandLocked(req)
                        val parsed = parseUpscaleResponse(respLine, outputFile)
                        usedDirectMl = parsed.providerUsed.equals("directml", ignoreCase = true)
                        parsed
                    } finally {
                        LocalOcrNativeBridge.gpuSentinel.endGpuCall(armed, usedDirectMl)
                    }
                    scheduleIdleShutdownLocked(2)
                    Result.success(report)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    shutdownLocked()
                    Result.failure(e)
                }
            }
        } finally {
            if (!isPrefetch) activeForegroundUpscaleWaiters.decrementAndGet()
        }
    }

    /** 按模块卸载常驻 Worker 内的 ONNX 会话（"upscale" / "ocr" / "all"），立即释放内存与显存。 */
    suspend fun unload(target: String) = withContext(Dispatchers.IO) {
        if (!isRunning()) return@withContext
        rpcMutex.withLock {
            if (!isRunning()) return@withContext
            runCatching {
                val req = buildJsonObject {
                    put("cmd", "unload")
                    put("target", target)
                }.toString()
                sendCommandLocked(req)
            }
        }
    }

    /** 阅读器关闭或应用退出时异步卸载进程内模型并停止外部回退进程，避免阻塞 UI 线程。 */
    fun shutdown() {
        val gen = lifecycleGeneration.incrementAndGet()
        idleFuture?.cancel(false)
        idleFuture = null
        synchronized(processLock) {
            shutdownLegacyProcessLocked()
        }
        if (LocalOcrNativeBridge.isLoaded()) {
            // CONSTRAINT: unloadAllQuietly 会获取 Rust 全局推理互斥锁，必须投递至后台线程防止阻塞 Compose UI；
            // 校验 lifecycleGeneration 防止前一个阅读器关闭的异步卸载误杀紧接着打开的新阅读器会话。
            runCatching {
                idleScheduler.execute {
                    if (lifecycleGeneration.get() == gen) {
                        LocalOcrNativeBridge.unloadAllQuietly()
                    }
                }
            }
        }
    }

    private fun resolveDetectorPath(settings: LocalOcrSettings): File {
        val balancedReady = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.DETECTOR_BALANCED)
        val fastReady = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.DETECTOR_FAST)
        // CONSTRAINT: detector-v4-s_int8.onnx 在 DirectML 下会初始化失败并回退 CPU；
        // 开启 GPU 加速且 GPU 兼容版（detector_int8.onnx）已就绪时优先走 GPU 版。
        val preferredPack = when {
            settings.gpuAcceleration && balancedReady -> LocalOcrPackId.DETECTOR_BALANCED
            settings.detectorTier == OcrDetectorTier.BALANCED_INT8 && balancedReady -> LocalOcrPackId.DETECTOR_BALANCED
            fastReady -> LocalOcrPackId.DETECTOR_FAST
            else -> LocalOcrPackId.DETECTOR_BALANCED
        }
        return LocalOcrPluginManager.resolveArtifactFile(LocalOcrPluginCatalog.specOf(preferredPack).files.first())
    }

    private fun buildWarmupCommand(settings: LocalOcrSettings, effectiveGpu: Boolean): String = buildJsonObject {
        put("cmd", "warmup")
        put("detector_model", resolveDetectorPath(settings).absolutePath)
        put("recognizer_tier", settings.recognizerTier.id)
        put("models_dir", LocalOcrPluginManager.translateDir().absolutePath)
        put("gpu", effectiveGpu)
        put("inpaint", settings.inpaintEnabled && LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8))
    }.toString()

    private fun ensureWorkerReadyLocked() {
        lifecycleGeneration.incrementAndGet()
        // CONSTRAINT: 优先使用进程内 gamanga_ai_core.dll，零子进程拉起以避免杀软行为拦截；
        // 仅当 DLL 缺失或加载失败时平滑回退到传统 gamanga-ocr-worker.exe。
        if (LocalOcrNativeBridge.ensureLoaded() != null) {
            return
        }
        synchronized(processLock) {
            if (process?.isAlive == true && writer != null && reader != null) return
            shutdownLegacyProcessLocked()
            val exe = LocalOcrPluginManager.workerExecutable()
            if (!exe.isFile) {
                val dllHint = LocalOcrNativeBridge.lastLoadFailure()?.let { "（DLL 加载失败：$it）" }.orEmpty()
                throw IllegalStateException("未找到本地 AI 引擎（gamanga_ai_core.dll 或 ${exe.name}）$dllHint")
            }
            // CONSTRAINT: 必须丢弃子进程 stderr，防止 ORT / DirectML 日志写满 Windows 4KB 管道缓冲区导致进程死锁。
            val pb = ProcessBuilder(exe.absolutePath)
                .directory(exe.parentFile)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
            val p = pb.start()
            process = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
        }
    }

    private fun sendCommandLocked(payloadJson: String): String {
        if (LocalOcrNativeBridge.isLoaded()) {
            return LocalOcrNativeBridge.callJson(payloadJson)
        }
        val w = writer ?: throw IllegalStateException("OCR Worker 写入通道未就绪")
        val r = reader ?: throw IllegalStateException("OCR Worker 读取通道未就绪")
        w.write(payloadJson)
        w.newLine()
        w.flush()
        return r.readLine() ?: throw IllegalStateException("OCR Worker 已意外退出")
    }

    private fun cancelIdleShutdownLocked() {
        synchronized(lifecycleLock) {
            idleFuture?.cancel(false)
            idleFuture = null
        }
    }

    private fun scheduleIdleShutdownLocked(minutes: Int) {
        synchronized(lifecycleLock) {
            idleFuture?.cancel(false)
            idleFuture = idleScheduler.schedule(
                {
                    AppLog.i("LocalOcr", "本地 AI 引擎空闲超过 ${minutes} 分钟，自动释放模型与显存")
                    shutdown()
                },
                minutes.coerceIn(1, 60).toLong(),
                TimeUnit.MINUTES,
            )
        }
    }

    private fun shutdownLocked() {
        LocalOcrNativeBridge.unloadAllQuietly()
        shutdownLegacyProcessLocked()
    }

    private fun shutdownLegacyProcessLocked() {
        runCatching {
            writer?.apply {
                write("""{"cmd":"shutdown"}""")
                newLine()
                flush()
            }
        }
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching {
            val p = process
            if (p != null && p.isAlive) {
                if (!p.waitFor(800, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        }
        writer = null
        reader = null
        process = null
    }

    internal fun parseAnalyzeResponse(rawLine: String): LocalOcrPageReport {
        val root = json.parseToJsonElement(rawLine).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "本地 OCR 推理失败"
            throw IllegalStateException(err)
        }
        val provider = root["provider"]?.jsonPrimitive?.contentOrNull ?: "cpu"
        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        val arr = (root["regions"] as? JsonArray) ?: JsonArray(emptyList())
        val regions = arr.mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val text = obj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val b = (obj["box"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull } ?: return@mapIndexedNotNull null
            if (b.size != 4) return@mapIndexedNotNull null
            LocalOcrDetectedRegion(
                index = obj["index"]?.jsonPrimitive?.intOrNull ?: (idx + 1),
                kind = obj["kind"]?.jsonPrimitive?.contentOrNull ?: "dialogue",
                box = TextBoxRect(
                    left = b[0].coerceIn(0f, 1f),
                    top = b[1].coerceIn(0f, 1f),
                    right = b[2].coerceIn(0f, 1f),
                    bottom = b[3].coerceIn(0f, 1f),
                ),
                text = text,
                confidence = obj["confidence"]?.jsonPrimitive?.floatOrNull ?: 1f,
                isWhiteBubble = obj["is_white_bubble"]?.jsonPrimitive?.booleanOrNull ?: true,
                inpaintPatchPath = sanitizeInpaintPatchPath(obj["inpaint_patch"]?.jsonPrimitive?.contentOrNull),
            )
        }
        return LocalOcrPageReport(regions = regions, providerUsed = provider, elapsedMs = elapsedMs)
    }

    internal fun parseUpscaleResponse(rawLine: String, outputFile: File): LocalUpscaleReport {
        val root = json.parseToJsonElement(rawLine).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "本地超分辨率推理失败"
            throw IllegalStateException(err)
        }
        val provider = root["provider"]?.jsonPrimitive?.contentOrNull ?: "cpu"
        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        val width = root["output_width"]?.jsonPrimitive?.intOrNull ?: 0
        val height = root["output_height"]?.jsonPrimitive?.intOrNull ?: 0
        return LocalUpscaleReport(
            outputFile = outputFile,
            width = width,
            height = height,
            providerUsed = provider,
            elapsedMs = elapsedMs,
        )
    }

    /** 仅接受落在系统临时目录 `gamanga-ocr-inpaint` 下的贴图路径，防止异常输出越权读文件。 */
    private fun sanitizeInpaintPatchPath(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val allowedRoot = runCatching {
            File(System.getProperty("java.io.tmpdir"), "gamanga-ocr-inpaint").canonicalPath
        }.getOrNull() ?: return null
        val candidate = runCatching { File(trimmed).canonicalPath }.getOrNull() ?: return null
        return if (candidate.startsWith(allowedRoot + File.separator, ignoreCase = true)) candidate else null
    }
}
