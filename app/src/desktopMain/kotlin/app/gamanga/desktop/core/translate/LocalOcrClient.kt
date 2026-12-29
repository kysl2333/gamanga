package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.Win32FfmInterop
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
    val inkColorArgb: Int? = null,
)

data class LocalPanelBox(
    val index: Int,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val confidence: Float = 1f,
)

data class LocalPanelDetectReport(
    val panels: List<LocalPanelBox>,
    val providerUsed: String,
    val elapsedMs: Long,
    val suggestedRtl: Boolean? = null,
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
    val vramFallback: Boolean = false,
    val availableVramMb: Long? = null,
)

class LocalUpscaleMemReport(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val inputWidth: Int,
    val inputHeight: Int,
    val downscaledFrom: Pair<Int, Int>? = null,
    val providerUsed: String,
    val elapsedMs: Long,
    val vramFallback: Boolean = false,
    val availableVramMb: Long? = null,
)

internal class UpscaleGpuThrottledException(
    message: String,
    val availableVramMb: Long? = null,
) : IllegalStateException(message)

internal data class UpscaleVramDecision(
    val useGpu: Boolean,
    val tileSize: Int,
    val vramFallback: Boolean,
    val availableVramMb: Long?,
    val lowVramPacing: Boolean = false,
    val isIntegratedUma: Boolean = false,
    val allowCpuFallback: Boolean = true,
    val serialOnly: Boolean = false,
    val disablePrefetch: Boolean = false,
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
    private val activeForegroundOcrWaiters = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeForegroundUpscaleWaiters = java.util.concurrent.atomic.AtomicInteger(0)
    private val inFlightNativeCalls = java.util.concurrent.atomic.AtomicInteger(0)
    private val maintenanceDepth = java.util.concurrent.atomic.AtomicInteger(0)
    private val lifecycleGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private val lifecycleLock = Any()
    private val processLock = Any()
    private val writerLock = Any()
    private val consecutiveWorkerGpuCrashes = java.util.concurrent.atomic.AtomicInteger(0)
    private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gamanga-ocr-idle-reaper").apply { isDaemon = true }
    }

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var reader: BufferedReader? = null
    @Volatile private var idleFuture: ScheduledFuture<*>? = null
    private val upscaleVramCooldowns = java.util.concurrent.atomic.AtomicReference<Map<Long, Long>>(emptyMap())
    private val heavyUpscaleSerialMutex = Mutex()
    private val nextUpscaleTaskId = java.util.concurrent.atomic.AtomicLong(1L)
    private val nextShmNonce = java.util.concurrent.atomic.AtomicLong(1L)
    @Volatile private var workerShmUnsupported: Boolean = false
    @Volatile private var lastVramWarnAtMs: Long = 0L
    @Volatile private var lastUpscaleLowVramPacing: Boolean = false
    @Volatile private var lastIntegratedGpuDetected: Boolean? = null
    @Volatile private var lastHardwareGpuAvailable: Boolean? = null

    private const val UPSCALE_VRAM_PRECHECK_COOLDOWN_MS = 30_000L
    private const val UPSCALE_VRAM_COOLDOWN_MS = 60_000L
    private const val MIB = 1024L * 1024L
    private const val REAL_CUGAN_MIN_VRAM_MIB = 1024L
    private const val REAL_CUGAN_UMA_MIN_SHARED_MIB = 1536L
    private const val REAL_CUGAN_COMFORT_VRAM_MIB = 1792L
    private const val STANDARD_LIGHT_MIN_VRAM_MIB = 640L
    private const val STANDARD_LIGHT_COMFORT_VRAM_MIB = 1152L
    private const val ULTRA_LIGHT_MIN_VRAM_MIB = 256L
    private const val ULTRA_LIGHT_UMA_MIN_SHARED_MIB = 768L
    private const val ULTRA_LIGHT_COMFORT_VRAM_MIB = 768L
    private const val ULTRA_LIGHT_GPU_TILE = 640
    private const val LOW_DEDICATED_VRAM_MIB = 3072L
    private const val VERY_LOW_DEDICATED_VRAM_MIB = 2304L
    private const val LOW_VRAM_REAL_CUGAN_TILE = 192
    private const val UMA_HEAVY_REAL_CUGAN_TILE = 192
    private const val UMA_HEAVY_INTER_PAGE_COOLDOWN_MS = 150L
    private const val UMA_HEAVY_POST_OCR_BREATHER_MS = 220L
    private const val UMA_HEAVY_OCR_WAIT_MAX_MS = 10_000L
    private const val WORKER_GPU_CRASH_SAFE_MODE_THRESHOLD = 2
    private var lastUmaHeavyUpscaleDoneMs = 0L
    private const val MID_VRAM_REAL_CUGAN_TILE = 256
    private const val LOW_VRAM_STANDARD_TILE = 384

    internal fun requiredMinVramMb(range255: Boolean, isUltraLight: Boolean): Long = when {
        isUltraLight -> ULTRA_LIGHT_MIN_VRAM_MIB
        range255 -> REAL_CUGAN_MIN_VRAM_MIB
        else -> STANDARD_LIGHT_MIN_VRAM_MIB
    }

    internal fun isUpscaleVramConstrained(
        requiredMinMb: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val current = upscaleVramCooldowns.get()
        if (current.isEmpty()) return false
        return current.entries.any { (cooledMinMb, untilMs) ->
            nowMs < untilMs && (requiredMinMb <= 0L || cooledMinMb <= requiredMinMb)
        }
    }

    internal fun isUpscaleLowVramPacing(): Boolean = lastUpscaleLowVramPacing

    /** 仅读取已完成探测的硬件 GPU 缓存（未探测前默认 true，避免冷启动误锁 UI）。 */
    internal fun cachedHardwareGpuAvailable(): Boolean = lastHardwareGpuAvailable != false

    internal fun activeOcrWaitersCount(): Int = activeOcrWaiters.get()

    internal fun recordWorkerGpuCrashForTest(): Boolean = handleWorkerGpuCrash("test_crash")

    internal fun consecutiveWorkerGpuCrashesForTest(): Int = consecutiveWorkerGpuCrashes.get()

    private fun isWorkerProcessCrashError(err: Throwable): Boolean {
        if (LocalOcrNativeBridge.isLoaded()) return false
        if (err is java.io.IOException) return true
        val msg = err.message.orEmpty()
        if (msg.contains("已意外退出") || msg.contains("写入通道未就绪") || msg.contains("读取通道未就绪")) return true
        return synchronized(processLock) { process?.isAlive == false }
    }

    private fun handleWorkerGpuCrash(reason: String): Boolean {
        val count = consecutiveWorkerGpuCrashes.incrementAndGet()
        if (count >= WORKER_GPU_CRASH_SAFE_MODE_THRESHOLD) {
            LocalOcrNativeBridge.gpuSentinel.tripSafeMode(reason)
            return true
        }
        return false
    }

    private fun sendCancelUpscaleToWorker(taskId: Long) {
        if (taskId <= 0L || LocalOcrNativeBridge.isLoaded()) return
        val w = synchronized(processLock) {
            if (process?.isAlive == true) writer else null
        } ?: return
        runCatching {
            synchronized(writerLock) {
                w.write("""{"cmd":"cancel_upscale","task_id":$taskId}""")
                w.newLine()
                w.flush()
            }
        }
    }

    /** 在 IO 线程探测是否存在非软件渲染的硬件 GPU，命中会话缓存后直接返回避免逐页重复枚举 DXGI。 */
    internal fun probeHardwareGpuAvailable(): Boolean {
        lastHardwareGpuAvailable?.let { return it }
        val info = runCatching { Win32FfmInterop.queryPrimaryGpuVramInfo() }.getOrNull()
        val hasGpu = if (Win32FfmInterop.isWindows()) info != null else true
        lastHardwareGpuAvailable = hasGpu
        if (info != null) {
            lastIntegratedGpuDetected = info.isIntegratedUma
        }
        return hasGpu
    }

    /** 仅读取已完成探测的核显缓存，绝不在 Compose UI 线程发起同步 DXGI COM 调用。 */
    internal fun cachedIntegratedGpuDetected(): Boolean = lastIntegratedGpuDetected == true

    @Volatile
    private var lastIntegratedGpuProbeFailAtMs: Long = 0L

    internal fun isIntegratedGpuDetected(): Boolean {
        lastIntegratedGpuDetected?.let { return it }
        val now = System.currentTimeMillis()
        if (now - lastIntegratedGpuProbeFailAtMs < 30_000L) return false
        val info = runCatching { Win32FfmInterop.queryPrimaryGpuVramInfo() }.getOrNull()
        if (info != null) {
            lastIntegratedGpuDetected = info.isIntegratedUma
            return info.isIntegratedUma
        }
        lastIntegratedGpuProbeFailAtMs = now
        return false
    }

    /**
     * 核显跑高精度重模型（Real-CUGAN FP16）在非翻译态允许严格串行 1 页温和预读（等当前页落稳），
     * 一旦开启本地翻译或存在在途 OCR 则立即停用预读并错峰调度，防止 WDDM 2s TDR 重置驱动。
     */
    internal fun isUpscalePrefetchDisabledFor(
        range255: Boolean,
        isUltraLight: Boolean,
        translateActive: Boolean = false,
    ): Boolean =
        !isUltraLight && range255 && cachedIntegratedGpuDetected() &&
            (translateActive || activeOcrWaiters.get() > 0)

    internal fun setIntegratedGpuDetectedForTest(value: Boolean?) {
        lastIntegratedGpuDetected = value
    }

    internal fun resetUpscaleVramCooldownForTest() {
        upscaleVramCooldowns.set(emptyMap())
        lastVramWarnAtMs = 0L
        lastUpscaleLowVramPacing = false
        lastIntegratedGpuDetected = null
        lastHardwareGpuAvailable = null
        lastIntegratedGpuProbeFailAtMs = 0L
        consecutiveWorkerGpuCrashes.set(0)
    }

    internal fun recordUpscaleVramFallbackForTest(
        cooldownMs: Long,
        requiredMinMb: Long,
        availableVramMb: Long? = null,
    ) {
        recordUpscaleVramFallback(cooldownMs, availableVramMb, requiredMinMb)
    }

    @Volatile internal var nativeUnloadHookForTest: ((String) -> Boolean)? = null
    @Volatile internal var nativeLoadedHookForTest: (() -> Boolean)? = null

    internal fun isMaintenanceGateActive(): Boolean = maintenanceDepth.get() > 0

    internal fun tryEnterNativeCall(): Boolean {
        if (maintenanceDepth.get() > 0) return false
        inFlightNativeCalls.incrementAndGet()
        if (maintenanceDepth.get() > 0) {
            inFlightNativeCalls.decrementAndGet()
            return false
        }
        return true
    }

    internal fun leaveNativeCallForTest() {
        inFlightNativeCalls.decrementAndGet()
    }

    private fun isNativeEngineLoaded(): Boolean =
        nativeLoadedHookForTest?.invoke() ?: LocalOcrNativeBridge.isLoaded()

    private fun invokeNativeUnloadSync(target: String): Boolean =
        nativeUnloadHookForTest?.invoke(target) ?: LocalOcrNativeBridge.unloadSync(target)

    private fun recordUpscaleVramFallback(
        cooldownMs: Long,
        availableVramMb: Long?,
        requiredMinMb: Long = REAL_CUGAN_MIN_VRAM_MIB,
        gpuThrottled: Boolean = false,
    ) {
        val nowMs = System.currentTimeMillis()
        val newUntil = nowMs + cooldownMs
        upscaleVramCooldowns.updateAndGet { prev ->
            val next = HashMap<Long, Long>(prev.size + 1)
            prev.forEach { (k, v) -> if (nowMs < v) next[k] = v }
            next[requiredMinMb] = maxOf(next[requiredMinMb] ?: 0L, newUntil)
            next
        }
        if (nowMs - lastVramWarnAtMs >= UPSCALE_VRAM_COOLDOWN_MS) {
            lastVramWarnAtMs = nowMs
            if (gpuThrottled) {
                AppLog.w("LocalOcr", "GPU 负载过高，已暂停高精度超分以防驱动超时（建议切换轻量 ArtCNN）")
            } else {
                val safeAvail = availableVramMb?.takeIf { it < requiredMinMb }
                val detail = safeAvail?.let { "（约 $it MB）" }.orEmpty()
                AppLog.w("LocalOcr", "可用显存不足$detail，超分已自动切换 CPU 兼容模式以防卡顿")
            }
        }
    }

    private suspend fun <T> withForegroundOcrSlot(
        isPrefetch: Boolean,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean?,
        block: suspend () -> Result<T>,
    ): Result<T> {
        // CONSTRAINT: 后台预译 OCR 避让当前显示页前台 OCR 与前台超分辨率；若当前页由预译无损晋升，立刻结束避让接管优先权。
        var countedAsForeground = !isPrefetch || promotedToForeground?.get() == true
        if (countedAsForeground) {
            activeForegroundOcrWaiters.incrementAndGet()
        } else {
            while (
                promotedToForeground?.get() != true &&
                (activeForegroundOcrWaiters.get() > 0 || activeForegroundUpscaleWaiters.get() > 0)
            ) {
                kotlinx.coroutines.delay(35L)
            }
            if (promotedToForeground?.get() == true) {
                countedAsForeground = true
                activeForegroundOcrWaiters.incrementAndGet()
            }
        }
        if (!tryEnterNativeCall()) {
            if (countedAsForeground) activeForegroundOcrWaiters.decrementAndGet()
            return Result.failure(IllegalStateException("本地 AI 模型正在卸载或更新，请稍后重试"))
        }
        activeOcrWaiters.incrementAndGet()
        return try {
            block()
        } finally {
            activeOcrWaiters.decrementAndGet()
            if (countedAsForeground) activeForegroundOcrWaiters.decrementAndGet()
        }
    }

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
        if (!tryEnterNativeCall()) {
            return@withContext false
        }
        var warmupSucceeded = false
        try {
            return@withContext rpcMutex.withLock {
                cancelIdleShutdownLocked()
                try {
                    ensureWorkerReadyLocked()
                    if (ocrSettings.effectiveWarmup) {
                        val effectiveGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(ocrSettings.gpuAcceleration)
                        val armed = if (LocalOcrNativeBridge.isLoaded()) {
                            LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu, scope = "ocr")
                        } else {
                            false
                        }
                        var usedGpu = false
                        var warmupOk = false
                        try {
                            val resp = sendCommandLocked(buildWarmupCommand(ocrSettings, effectiveGpu))
                            val root = runCatching { json.parseToJsonElement(resp).jsonObject }.getOrNull()
                            warmupOk = root?.get("ok")?.jsonPrimitive?.booleanOrNull == true
                            val provider = root?.get("provider")?.jsonPrimitive?.contentOrNull
                            usedGpu = warmupOk && isGpuProviderLabel(provider)
                            if (!warmupOk) {
                                val err = root?.get("error")?.jsonPrimitive?.contentOrNull ?: resp
                                AppLog.w("LocalOcr", "预热本地 OCR 引擎返回失败：$err")
                            }
                        } finally {
                            // CONSTRAINT: Warmup only creates sessions without executing GPU inference kernels;
                            // keep the crash sentinel armed until a real inference completes.
                            LocalOcrNativeBridge.gpuSentinel.endGpuCall(
                                armed = armed,
                                usedGpu = usedGpu,
                                scope = "ocr",
                                verifyOnSuccess = false,
                            )
                        }
                        warmupSucceeded = warmupOk
                        warmupOk
                    } else {
                        warmupSucceeded = true
                        true
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (err: Throwable) {
                    AppLog.w("LocalOcr", "预热本地 OCR 引擎失败：${err.message}")
                    false
                }
            }
        } finally {
            if (inFlightNativeCalls.decrementAndGet() == 0 && warmupSucceeded) {
                scheduleIdleShutdownLocked(ocrSettings.idleShutdownMinutes)
            }
        }
    }

    private fun buildAnalyzeRequestJson(
        ocrSettings: LocalOcrSettings,
        effectiveGpu: Boolean,
        imagePath: String? = null,
    ): String = buildJsonObject {
        if (imagePath != null) {
            put("cmd", "analyze_page")
            put("image_path", imagePath)
        }
        put("detector_model", resolveDetectorPath(ocrSettings).absolutePath)
        put("recognizer_tier", resolveEffectiveRecognizerTier(ocrSettings).id)
        put("models_dir", LocalOcrPluginManager.translateDir().absolutePath)
        put("max_side", ocrSettings.detectPriority.maxSidePx)
        put("gpu", effectiveGpu)
        put("inpaint", ocrSettings.inpaintEnabled && LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8))
        put("exclude_external_sfx", true)
    }.toString()

    /** 对单页漫画图片执行本地气泡检测 + OCR 识别 + 可选 LaMa 擦除。 */
    suspend fun analyzePage(
        imageFile: File,
        ocrSettings: LocalOcrSettings = LocalOcrStore.settings.value,
        isPrefetch: Boolean = false,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): Result<LocalOcrPageReport> = withContext(Dispatchers.IO) {
        if (!LocalOcrPluginManager.isBaseReady()) {
            return@withContext Result.failure(IllegalStateException("本地 OCR 基础包尚未就绪"))
        }
        var scheduleIdle = false
        withForegroundOcrSlot(isPrefetch, promotedToForeground) {
            try {
                rpcMutex.withLock {
                    cancelIdleShutdownLocked()
                    var effectiveGpu = false
                    try {
                        ensureWorkerReadyLocked()
                        effectiveGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(ocrSettings.gpuAcceleration)
                        val req = buildAnalyzeRequestJson(ocrSettings, effectiveGpu, imageFile.absolutePath)
                        val armed = if (LocalOcrNativeBridge.isLoaded()) {
                            LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu, scope = "ocr")
                        } else {
                            false
                        }
                        var usedGpu = false
                        val report = try {
                            val respLine = sendCommandLocked(req)
                            val parsed = parseAnalyzeResponse(respLine)
                            usedGpu = isGpuProviderLabel(parsed.providerUsed)
                            if (!LocalOcrNativeBridge.isLoaded() && effectiveGpu && usedGpu) {
                                consecutiveWorkerGpuCrashes.set(0)
                            }
                            parsed
                        } finally {
                            LocalOcrNativeBridge.gpuSentinel.endGpuCall(
                                armed = armed,
                                usedGpu = usedGpu,
                                scope = "ocr",
                                verifyOnSuccess = true,
                            )
                        }
                        if (ocrSettings.residentProcess) {
                            scheduleIdle = true
                        } else if (LocalOcrNativeBridge.isLoaded()) {
                            runCatching { LocalOcrNativeBridge.callJson("""{"cmd":"unload","target":"ocr"}""") }
                        } else {
                            shutdownLocked()
                        }
                        Result.success(report)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (!LocalOcrNativeBridge.isLoaded()) {
                            if (effectiveGpu && isWorkerProcessCrashError(e)) {
                                handleWorkerGpuCrash("isolated_worker_ocr_gpu_crash")
                            }
                            shutdownLocked()
                        }
                        Result.failure(e)
                    }
                }
            } finally {
                if (inFlightNativeCalls.decrementAndGet() == 0 && scheduleIdle) {
                    scheduleIdleShutdownLocked(ocrSettings.idleShutdownMinutes)
                }
            }
        }
    }

    /** 零磁盘内存缓冲本地 OCR 分析（仅在进程内 DLL ABI v2+ 可用时调用，支持 GRGB 与编码字节）。 */
    suspend fun analyzePageMem(
        imageBytes: ByteArray,
        ocrSettings: LocalOcrSettings = LocalOcrStore.settings.value,
        isPrefetch: Boolean = false,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): Result<LocalOcrPageReport> = withContext(Dispatchers.IO) {
        if (!LocalOcrPluginManager.isBaseReady()) {
            return@withContext Result.failure(IllegalStateException("本地 OCR 基础包尚未就绪"))
        }
        if (LocalOcrNativeBridge.ensureLoaded() == null || !LocalOcrNativeBridge.supportsMemoryApi()) {
            return@withContext Result.failure(UnsupportedOperationException("当前本地引擎不支持内存缓冲 OCR"))
        }
        var scheduleIdle = false
        withForegroundOcrSlot(isPrefetch, promotedToForeground) {
            try {
                // CONSTRAINT: 进程内 Rust OCR 解包在 state_mutex 锁外执行，复用 nativePipelinePermits 允许 CPU 解码与 GPU 推理重叠。
                nativePipelinePermits.withPermit {
                    cancelIdleShutdownLocked()
                    try {
                        lifecycleGeneration.incrementAndGet()
                        val effectiveGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(ocrSettings.gpuAcceleration)
                        val req = buildAnalyzeRequestJson(ocrSettings, effectiveGpu)
                        val armed = LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu, scope = "ocr")
                        var usedGpu = false
                        val report = try {
                            val respLine = LocalOcrNativeBridge.analyzeMem(req, imageBytes)
                            val parsed = parseAnalyzeResponse(respLine)
                            usedGpu = isGpuProviderLabel(parsed.providerUsed)
                            parsed
                        } finally {
                            LocalOcrNativeBridge.gpuSentinel.endGpuCall(
                                armed = armed,
                                usedGpu = usedGpu,
                                scope = "ocr",
                                verifyOnSuccess = true,
                            )
                        }
                        if (ocrSettings.residentProcess) {
                            scheduleIdle = true
                        } else {
                            runCatching { LocalOcrNativeBridge.callJson("""{"cmd":"unload","target":"ocr"}""") }
                        }
                        Result.success(report)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
            } finally {
                if (inFlightNativeCalls.decrementAndGet() == 0 && scheduleIdle) {
                    scheduleIdleShutdownLocked(ocrSettings.idleShutdownMinutes)
                }
            }
        }
    }

    // CONSTRAINT: GPU tile size balances throughput against DirectML VRAM footprint:
    // Real-CUGAN (range255=true) has wide UNet feature maps where 768x768 peaks >6 GiB VRAM,
    // while 384 (416x416 padded) keeps it ~1.6 GiB; ultra-light single-channel models comfortably
    // run at 640 when VRAM is abundant, cutting DirectML dispatch count vs 512 (up to 2x on typical manga sizes).
    internal fun resolveUpscaleTileSize(
        effectiveGpu: Boolean,
        requestedTileSize: Int,
        range255: Boolean = false,
        isUltraLight: Boolean = false,
    ): Int = when {
        requestedTileSize > 0 -> requestedTileSize
        !effectiveGpu -> 256
        isUltraLight -> ULTRA_LIGHT_GPU_TILE
        range255 -> 384
        else -> 512
    }

    /**
     * 纯函数：根据当前进程实时可用显存与冷却状态，决定超分是否启用 GPU 以及安全分块尺寸。
     * 当其他程序已占满系统显存导致可用余量低于阈值时，主动切回 CPU 兼容模式，避免 WDDM 共享内存换页卡死界面。
     */
    internal fun decideUpscaleExecution(
        requestedGpu: Boolean,
        requestedTileSize: Int,
        range255: Boolean,
        availableVramBytes: Long?,
        vramCooldownActive: Boolean = false,
        dedicatedTotalBytes: Long? = null,
        isUltraLight: Boolean = false,
        isIntegratedUma: Boolean = false,
    ): UpscaleVramDecision {
        val availMb = availableVramBytes?.let { (it / MIB).coerceAtLeast(0L) }
        val heavyModel = range255 && !isUltraLight
        val allowCpuFallback = !heavyModel
        if (!requestedGpu) {
            return UpscaleVramDecision(
                useGpu = false,
                tileSize = resolveUpscaleTileSize(false, requestedTileSize, range255),
                vramFallback = false,
                availableVramMb = availMb,
                isIntegratedUma = isIntegratedUma,
                allowCpuFallback = true,
            )
        }
        val minMb = requiredMinVramMb(range255, isUltraLight)
        val umaMinSharedMb = if (isUltraLight) ULTRA_LIGHT_UMA_MIN_SHARED_MIB else REAL_CUGAN_UMA_MIN_SHARED_MIB
        val comfortMb = when {
            isUltraLight -> ULTRA_LIGHT_COMFORT_VRAM_MIB
            range255 -> REAL_CUGAN_COMFORT_VRAM_MIB
            else -> STANDARD_LIGHT_COMFORT_VRAM_MIB
        }
        if (vramCooldownActive) {
            return UpscaleVramDecision(
                useGpu = false,
                tileSize = resolveUpscaleTileSize(false, requestedTileSize, range255),
                vramFallback = true,
                availableVramMb = availMb?.takeIf { it < minMb },
                isIntegratedUma = isIntegratedUma,
                allowCpuFallback = allowCpuFallback,
                serialOnly = heavyModel && isIntegratedUma,
                disablePrefetch = heavyModel && isIntegratedUma,
            )
        }
        val dedicatedMb = dedicatedTotalBytes?.let { (it / MIB).coerceAtLeast(0L) }
        val isUmaCarveout = isIntegratedUma || (dedicatedMb != null && dedicatedMb in 1L until minMb)
        if (isUmaCarveout) {
            if (availMb != null && availMb < umaMinSharedMb) {
                return UpscaleVramDecision(
                    useGpu = false,
                    tileSize = resolveUpscaleTileSize(false, requestedTileSize, range255),
                    vramFallback = true,
                    availableVramMb = availMb,
                    isIntegratedUma = true,
                    allowCpuFallback = allowCpuFallback,
                    serialOnly = heavyModel,
                    disablePrefetch = heavyModel,
                )
            }
            val safeTile = when {
                isUltraLight -> 512
                heavyModel -> UMA_HEAVY_REAL_CUGAN_TILE
                else -> LOW_VRAM_STANDARD_TILE
            }
            val resolved = if (requestedTileSize > 0) minOf(requestedTileSize, safeTile) else safeTile
            return UpscaleVramDecision(
                useGpu = true,
                tileSize = resolved,
                vramFallback = false,
                availableVramMb = null,
                lowVramPacing = !isUltraLight,
                isIntegratedUma = true,
                allowCpuFallback = allowCpuFallback,
                serialOnly = heavyModel,
                disablePrefetch = heavyModel,
            )
        }
        if (availMb == null) {
            val safeTile = resolveUpscaleTileSize(true, requestedTileSize, range255, isUltraLight)
            return UpscaleVramDecision(
                useGpu = true,
                tileSize = safeTile,
                vramFallback = false,
                availableVramMb = null,
                allowCpuFallback = allowCpuFallback,
            )
        }
        if (availMb < minMb) {
            return UpscaleVramDecision(
                useGpu = false,
                tileSize = resolveUpscaleTileSize(false, requestedTileSize, range255),
                vramFallback = true,
                availableVramMb = availMb,
                allowCpuFallback = allowCpuFallback,
            )
        }
        if (isUltraLight) {
            val cap = when {
                availMb < 512L -> LOW_VRAM_STANDARD_TILE
                availMb < comfortMb -> 512
                else -> ULTRA_LIGHT_GPU_TILE
            }
            val resolved = if (requestedTileSize > 0) minOf(requestedTileSize, cap) else cap
            return UpscaleVramDecision(
                useGpu = true,
                tileSize = resolved,
                vramFallback = false,
                availableVramMb = availMb,
                lowVramPacing = false,
            )
        }
        val safeTileCap = when {
            dedicatedMb != null && dedicatedMb <= VERY_LOW_DEDICATED_VRAM_MIB ->
                if (range255) LOW_VRAM_REAL_CUGAN_TILE else LOW_VRAM_STANDARD_TILE
            (dedicatedMb != null && dedicatedMb <= LOW_DEDICATED_VRAM_MIB) || availMb < comfortMb ->
                if (range255) MID_VRAM_REAL_CUGAN_TILE else LOW_VRAM_STANDARD_TILE
            else -> return UpscaleVramDecision(
                useGpu = true,
                tileSize = resolveUpscaleTileSize(true, requestedTileSize, range255),
                vramFallback = false,
                availableVramMb = availMb,
                lowVramPacing = false,
                allowCpuFallback = allowCpuFallback,
            )
        }
        val resolved = if (requestedTileSize > 0) minOf(requestedTileSize, safeTileCap) else safeTileCap
        return UpscaleVramDecision(
            useGpu = true,
            tileSize = resolved,
            vramFallback = false,
            availableVramMb = availMb,
            lowVramPacing = true,
            allowCpuFallback = allowCpuFallback,
        )
    }

    private suspend fun <T> withWorkerAccess(block: suspend () -> T): T {
        if (LocalOcrNativeBridge.ensureLoaded() != null) {
            return nativePipelinePermits.withPermit { block() }
        }
        return rpcMutex.withLock {
            ensureWorkerReadyLocked()
            block()
        }
    }

    private suspend fun <T> executeUpscaleGuarded(
        modelFile: File,
        range255: Boolean,
        gpuAcceleration: Boolean,
        requestedTileSize: Int,
        isUltraLight: Boolean,
        isPrefetch: Boolean,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean?,
        withSlotLock: suspend (suspend () -> Result<T>) -> Result<T>,
        invokeNative: (
            taskId: Long,
            decision: UpscaleVramDecision,
            onEnterNative: () -> Unit,
        ) -> T,
        providerOf: (T) -> String,
        withFallbackMeta: (T, Boolean, Long?) -> T,
        onNonNativeFailure: (() -> Unit)? = null,
    ): Result<T> = withContext(Dispatchers.IO) {
        if (!LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME)) {
            return@withContext Result.failure(IllegalStateException("本地 ONNX 推理底座尚未就绪"))
        }
        if (!modelFile.isFile) {
            return@withContext Result.failure(IllegalStateException("超分辨率模型文件不存在"))
        }
        while (
            isPrefetch &&
            promotedToForeground?.get() != true &&
            (activeOcrWaiters.get() > 0 || activeForegroundUpscaleWaiters.get() > 0)
        ) {
            kotlinx.coroutines.delay(40L)
        }
        val countedAsForeground = !isPrefetch || promotedToForeground?.get() == true
        if (!tryEnterNativeCall()) {
            return@withContext Result.failure(IllegalStateException("本地 AI 模型正在卸载或更新，请稍后重试"))
        }
        val modelMinVramMb = requiredMinVramMb(range255, isUltraLight)
        val modelScope = "upscale:${modelFile.name.lowercase()}"
        val taskId = nextUpscaleTaskId.getAndIncrement()
        val enteredNative = java.util.concurrent.atomic.AtomicBoolean(false)
        if (countedAsForeground) activeForegroundUpscaleWaiters.incrementAndGet()
        val cancelHandle = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause is kotlinx.coroutines.CancellationException && enteredNative.get()) {
                if (LocalOcrNativeBridge.isLoaded()) {
                    LocalOcrNativeBridge.cancelUpscale(taskId)
                } else {
                    idleScheduler.execute { sendCancelUpscaleToWorker(taskId) }
                }
            }
        }
        try {
            val runBody: suspend () -> Result<T> = {
                withSlotLock {
                    cancelIdleShutdownLocked()
                    var lastAvailMb: Long? = null
                    var executedGpu = false
                    try {
                        lifecycleGeneration.incrementAndGet()
                        val sentinelGpu = LocalOcrNativeBridge.gpuSentinel.effectiveGpu(gpuAcceleration)
                        if (!sentinelGpu && !isUltraLight && range255) {
                            return@withSlotLock Result.failure(
                                UpscaleGpuThrottledException(
                                    "高精度超分仅支持 GPU 加速，当前处于纯 CPU 模式",
                                    null,
                                ),
                            )
                        }
                        val vramInfo = if (sentinelGpu) Win32FfmInterop.queryPrimaryGpuVramInfo() else null
                        if (Win32FfmInterop.isWindows() && sentinelGpu) {
                            lastHardwareGpuAvailable = vramInfo != null
                            if (vramInfo == null && !isUltraLight && range255) {
                                return@withSlotLock Result.failure(
                                    UpscaleGpuThrottledException(
                                        "未检测到可用硬件显卡，高精度超分仅支持 GPU 加速",
                                        null,
                                    ),
                                )
                            }
                        }
                        if (vramInfo != null) lastIntegratedGpuDetected = vramInfo.isIntegratedUma
                        val alreadyCooling = isUpscaleVramConstrained(modelMinVramMb)
                        val decision = decideUpscaleExecution(
                            requestedGpu = sentinelGpu,
                            requestedTileSize = requestedTileSize,
                            range255 = range255,
                            availableVramBytes = vramInfo?.availableBytesOrNull,
                            vramCooldownActive = alreadyCooling,
                            dedicatedTotalBytes = vramInfo?.dedicatedTotalBytes,
                            isUltraLight = isUltraLight,
                            isIntegratedUma = vramInfo?.isIntegratedUma == true,
                        )
                        lastAvailMb = decision.availableVramMb
                        lastUpscaleLowVramPacing = decision.lowVramPacing
                        if (decision.vramFallback && !decision.allowCpuFallback) {
                            if (!alreadyCooling) {
                                recordUpscaleVramFallback(
                                    UPSCALE_VRAM_PRECHECK_COOLDOWN_MS,
                                    decision.availableVramMb,
                                    modelMinVramMb,
                                    gpuThrottled = true,
                                )
                            }
                            return@withSlotLock Result.failure(
                                UpscaleGpuThrottledException(
                                    "GPU 负载过高，已暂停高精度超分以防驱动超时",
                                    decision.availableVramMb,
                                ),
                            )
                        }
                        if (decision.vramFallback && !alreadyCooling) {
                            recordUpscaleVramFallback(
                                UPSCALE_VRAM_PRECHECK_COOLDOWN_MS,
                                decision.availableVramMb,
                                modelMinVramMb,
                            )
                        }
                        val effectiveGpu = decision.useGpu
                        executedGpu = effectiveGpu
                        val armed = if (LocalOcrNativeBridge.isLoaded()) {
                            LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu, scope = modelScope)
                        } else {
                            false
                        }
                        var usedGpu = false
                        val report = try {
                            val parsed = invokeNative(taskId, decision) {
                                enteredNative.set(true)
                            }
                            usedGpu = isGpuProviderLabel(providerOf(parsed))
                            if (!LocalOcrNativeBridge.isLoaded() && effectiveGpu && usedGpu) {
                                consecutiveWorkerGpuCrashes.set(0)
                            }
                            val runtimeFallback = effectiveGpu && !usedGpu
                            if (runtimeFallback) {
                                recordUpscaleVramFallback(
                                    UPSCALE_VRAM_COOLDOWN_MS,
                                    decision.availableVramMb,
                                    modelMinVramMb,
                                )
                            }
                            withFallbackMeta(parsed, decision.vramFallback || runtimeFallback, decision.availableVramMb)
                        } finally {
                            enteredNative.set(false)
                            LocalOcrNativeBridge.gpuSentinel.endGpuCall(
                                armed = armed,
                                usedGpu = usedGpu,
                                scope = modelScope,
                                verifyOnSuccess = true,
                            )
                        }
                        Result.success(report)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: UpscaleGpuThrottledException) {
                        val avail = e.availableVramMb ?: lastAvailMb
                        recordUpscaleVramFallback(UPSCALE_VRAM_COOLDOWN_MS, avail, modelMinVramMb, gpuThrottled = true)
                        Result.failure(UpscaleGpuThrottledException(e.message ?: "GPU 负载过高", avail))
                    } catch (e: Throwable) {
                        if (!LocalOcrNativeBridge.isLoaded() && executedGpu && isWorkerProcessCrashError(e)) {
                            val tripped = handleWorkerGpuCrash("isolated_worker_upscale_gpu_crash")
                            if (tripped) {
                                val modelId = if (!isUltraLight && range255) {
                                    app.gamanga.desktop.core.upscale.UpscaleModelId.REAL_CUGAN_2X
                                } else {
                                    app.gamanga.desktop.core.upscale.UpscaleModelId.ARTCNN_C4F32_2X
                                }
                                app.gamanga.desktop.core.upscale.MangaUpscaleService.reportProtectionNotice(
                                    modelId,
                                    app.gamanga.desktop.core.upscale.UpscaleNoticeKind.GPU_SAFE_MODE,
                                )
                            }
                        }
                        onNonNativeFailure?.invoke()
                        Result.failure(e)
                    }
                }
            }
            if (!isUltraLight && range255 && isIntegratedGpuDetected()) {
                heavyUpscaleSerialMutex.withLock {
                    // CONSTRAINT: On UMA iGPUs, wait (bounded) for any active OCR/LaMa pass to
                    // finish and drain WDDM queues before running heavy Real-CUGAN so both never
                    // contend for the 2s WDDM TDR window.
                    var waitedForOcr = false
                    val ocrWaitDeadline = System.currentTimeMillis() + UMA_HEAVY_OCR_WAIT_MAX_MS
                    while (activeOcrWaiters.get() > 0 && System.currentTimeMillis() < ocrWaitDeadline) {
                        waitedForOcr = true
                        kotlinx.coroutines.delay(50L)
                    }
                    if (waitedForOcr) {
                        kotlinx.coroutines.delay(UMA_HEAVY_POST_OCR_BREATHER_MS)
                    }
                    // CONSTRAINT: Enforce inter-page breather on entry to the next page rather than
                    // after runBody() so the finished page renders immediately without +150ms latency.
                    val remainingCooldown =
                        UMA_HEAVY_INTER_PAGE_COOLDOWN_MS - (System.currentTimeMillis() - lastUmaHeavyUpscaleDoneMs)
                    if (remainingCooldown > 0L) {
                        kotlinx.coroutines.delay(remainingCooldown)
                    }
                    val res = runBody()
                    if (res.isSuccess) {
                        lastUmaHeavyUpscaleDoneMs = System.currentTimeMillis()
                    }
                    res
                }
            } else {
                runBody()
            }
        } finally {
            enteredNative.set(false)
            cancelHandle?.dispose()
            if (countedAsForeground) activeForegroundUpscaleWaiters.decrementAndGet()
            if (inFlightNativeCalls.decrementAndGet() == 0) {
                scheduleIdleShutdownLocked(2)
            }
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
        isUltraLight: Boolean = false,
    ): Result<LocalUpscaleReport> = executeUpscaleGuarded(
        modelFile = modelFile,
        range255 = range255,
        gpuAcceleration = gpuAcceleration,
        requestedTileSize = tileSize,
        isUltraLight = isUltraLight,
        isPrefetch = isPrefetch,
        promotedToForeground = promotedToForeground,
        withSlotLock = { block -> withWorkerAccess { block() } },
        invokeNative = { taskId, decision, onEnterNative ->
            val req = buildJsonObject {
                put("cmd", "upscale_page")
                put("image_path", imageFile.absolutePath)
                put("output_path", outputFile.absolutePath)
                put("model_path", modelFile.absolutePath)
                put("range_255", range255)
                put("tile_size", decision.tileSize)
                put("tile_pad", tilePad)
                put("gpu", decision.useGpu)
                put("ultra_light", isUltraLight)
                put("task_id", taskId)
                put("allow_cpu_fallback", decision.allowCpuFallback)
            }.toString()
            onEnterNative()
            parseUpscaleResponse(sendCommandLocked(req), outputFile)
        },
        providerOf = { it.providerUsed },
        withFallbackMeta = { parsed, vramFallback, availMb ->
            parsed.copy(vramFallback = vramFallback, availableVramMb = availMb)
        },
        onNonNativeFailure = { if (!LocalOcrNativeBridge.isLoaded()) shutdownLocked() },
    )

    /** 零磁盘内存缓冲 2× AI 超分辨率（ABI v2+ 专用，Rust 侧内置 SIMD 预降采样并直出 RGBA8888）。 */
    suspend fun upscalePageMem(
        imageBytes: ByteArray,
        modelFile: File,
        range255: Boolean,
        gpuAcceleration: Boolean = true,
        tileSize: Int = 0,
        tilePad: Int = 16,
        maxInputLongSide: Int = 0,
        maxInputPixels: Long = 0L,
        isPrefetch: Boolean = false,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean? = null,
        isUltraLight: Boolean = false,
    ): Result<LocalUpscaleMemReport> {
        if (LocalOcrNativeBridge.ensureLoaded() == null || !LocalOcrNativeBridge.supportsMemoryApi()) {
            return Result.failure(UnsupportedOperationException("当前本地引擎不支持内存缓冲超分"))
        }
        return executeUpscaleGuarded(
            modelFile = modelFile,
            range255 = range255,
            gpuAcceleration = gpuAcceleration,
            requestedTileSize = tileSize,
            isUltraLight = isUltraLight,
            isPrefetch = isPrefetch,
            promotedToForeground = promotedToForeground,
            withSlotLock = { block -> nativePipelinePermits.withPermit { block() } },
            invokeNative = { taskId, decision, onEnterNative ->
                val req = buildJsonObject {
                    put("model_path", modelFile.absolutePath)
                    put("range_255", range255)
                    put("tile_size", decision.tileSize)
                    put("tile_pad", tilePad)
                    put("gpu", decision.useGpu)
                    put("ultra_light", isUltraLight)
                    put("task_id", taskId)
                    put("allow_cpu_fallback", decision.allowCpuFallback)
                    if (maxInputLongSide > 0) put("max_input_long_side", maxInputLongSide)
                    if (maxInputPixels > 0L) put("max_input_pixels", maxInputPixels)
                }.toString()
                onEnterNative()
                val (respLine, rgbaBytes) = LocalOcrNativeBridge.upscaleMem(req, imageBytes)
                parseUpscaleMemResponse(respLine, rgbaBytes)
            },
            providerOf = { it.providerUsed },
            withFallbackMeta = { parsed, vramFallback, availMb ->
                LocalUpscaleMemReport(
                    rgbaBytes = parsed.rgbaBytes,
                    width = parsed.width,
                    height = parsed.height,
                    inputWidth = parsed.inputWidth,
                    inputHeight = parsed.inputHeight,
                    downscaledFrom = parsed.downscaledFrom,
                    providerUsed = parsed.providerUsed,
                    elapsedMs = parsed.elapsedMs,
                    vramFallback = vramFallback,
                    availableVramMb = availMb,
                )
            },
        )
    }

    internal fun supportsWorkerShm(): Boolean =
        Win32FfmInterop.isWindows() && !LocalOcrNativeBridge.isLoaded() && !workerShmUnsupported

    internal fun isWorkerShmUnsupported(): Boolean = workerShmUnsupported

    /**
     * 独立子进程零磁盘共享内存 2× AI 超分辨率（Windows 匿名页文件映射，零磁盘 I/O）。
     * 若运行的是尚未包含 `upscale_page_shm` 命令的旧版子进程，则置位降级标志供调用方无缝回退临时文件通道。
     */
    suspend fun upscalePageShm(
        imageBytes: ByteArray,
        expectedOutBytes: Long,
        modelFile: File,
        range255: Boolean,
        gpuAcceleration: Boolean = true,
        tileSize: Int = 0,
        tilePad: Int = 16,
        maxInputLongSide: Int = 0,
        maxInputPixels: Long = 0L,
        isPrefetch: Boolean = false,
        promotedToForeground: java.util.concurrent.atomic.AtomicBoolean? = null,
        isUltraLight: Boolean = false,
    ): Result<LocalUpscaleMemReport> {
        if (!supportsWorkerShm()) {
            return Result.failure(UnsupportedOperationException("当前运行环境不支持共享内存通道"))
        }
        val safeOutCap = expectedOutBytes.coerceIn(1L, 192L * 1024L * 1024L)
        return executeUpscaleGuarded(
            modelFile = modelFile,
            range255 = range255,
            gpuAcceleration = gpuAcceleration,
            requestedTileSize = tileSize,
            isUltraLight = isUltraLight,
            isPrefetch = isPrefetch,
            promotedToForeground = promotedToForeground,
            withSlotLock = { block -> withWorkerAccess { block() } },
            invokeNative = { taskId, decision, onEnterNative ->
                val pid = runCatching { ProcessHandle.current().pid() }.getOrDefault(0L)
                val nonce = nextShmNonce.getAndIncrement()
                val inName = "Local\\gamanga_ai_${pid}_in_$nonce"
                val outName = "Local\\gamanga_ai_${pid}_out_$nonce"
                val inShm = Win32FfmInterop.createSharedMemory(inName, imageBytes.size.toLong())
                    ?: run {
                        workerShmUnsupported = true
                        throw UnsupportedOperationException("创建共享内存输入缓冲失败，已回退文件通道")
                    }
                inShm.use { input ->
                    val outShm = Win32FfmInterop.createSharedMemory(outName, safeOutCap)
                        ?: run {
                            workerShmUnsupported = true
                            throw UnsupportedOperationException("创建共享内存输出缓冲失败，已回退文件通道")
                        }
                    outShm.use { output ->
                        input.writeBytes(imageBytes)
                        val req = buildJsonObject {
                            put("cmd", "upscale_page_shm")
                            put("in_shm_name", inName)
                            put("in_len", imageBytes.size)
                            put("out_shm_name", outName)
                            put("out_cap", safeOutCap)
                            put("model_path", modelFile.absolutePath)
                            put("range_255", range255)
                            put("tile_size", decision.tileSize)
                            put("tile_pad", tilePad)
                            put("gpu", decision.useGpu)
                            put("ultra_light", isUltraLight)
                            put("task_id", taskId)
                            put("allow_cpu_fallback", decision.allowCpuFallback)
                            if (maxInputLongSide > 0) put("max_input_long_side", maxInputLongSide)
                            if (maxInputPixels > 0L) put("max_input_pixels", maxInputPixels)
                        }.toString()
                        onEnterNative()
                        val rawLine = sendCommandLocked(req)
                        if (rawLine.contains("unknown variant `upscale_page_shm`") ||
                            rawLine.contains("OpenFileMappingW failed") ||
                            rawLine.contains("MapViewOfFile failed")
                        ) {
                            workerShmUnsupported = true
                            throw UnsupportedOperationException("共享内存通道不可用，已回退文件通道")
                        }
                        val header = parseUpscaleHeader(rawLine)
                        if (header.width !in 1..65536 || header.height !in 1..65536) {
                            throw IllegalStateException("本地超分辨率输出尺寸异常：${header.width}x${header.height}")
                        }
                        val actualBytes = Math.multiplyExact(
                            Math.multiplyExact(header.width.toLong(), header.height.toLong()),
                            4L,
                        )
                        if (actualBytes > safeOutCap || actualBytes > Int.MAX_VALUE.toLong()) {
                            throw IllegalStateException("共享内存输出容量不足（需要 $actualBytes 字节，容量 $safeOutCap）")
                        }
                        val rgbaBytes = output.readBytes(actualBytes.toInt())
                        parseUpscaleMemResponse(rawLine, rgbaBytes)
                    }
                }
            },
            providerOf = { it.providerUsed },
            withFallbackMeta = { parsed, vramFallback, availMb ->
                LocalUpscaleMemReport(
                    rgbaBytes = parsed.rgbaBytes,
                    width = parsed.width,
                    height = parsed.height,
                    inputWidth = parsed.inputWidth,
                    inputHeight = parsed.inputHeight,
                    downscaledFrom = parsed.downscaledFrom,
                    providerUsed = parsed.providerUsed,
                    elapsedMs = parsed.elapsedMs,
                    vramFallback = vramFallback,
                    availableVramMb = availMb,
                )
            },
            onNonNativeFailure = { if (!LocalOcrNativeBridge.isLoaded() && !workerShmUnsupported) shutdownLocked() },
        )
    }

    /** 按模块卸载常驻 Worker 内的 ONNX 会话（"upscale" / "ocr" / "all"），立即释放内存与显存。 */
    suspend fun unload(target: String) = withContext(Dispatchers.IO) {
        if (!isRunning()) return@withContext
        rpcMutex.withLock {
            if (!isRunning()) return@withContext
            try {
                val req = buildJsonObject {
                    put("cmd", "unload")
                    put("target", target)
                }.toString()
                sendCommandLocked(req)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                Unit
            }
        }
    }

    /**
     * 在维护门禁内同步排空并卸载原生模型会话后执行文件删除或覆盖操作，
     * 防止排空完成至文件操作结束之间有新推理重入重新映射 `.onnx` 文件。
     */
    suspend fun <T> withMaintenanceGate(
        target: String = "all",
        timeoutMs: Long = 10_000L,
        block: suspend (unloaded: Boolean) -> T,
    ): T = withContext(Dispatchers.IO) {
        maintenanceDepth.incrementAndGet()
        try {
            val unloaded = shutdownAndWaitInternal(target = target, timeoutMs = timeoutMs)
            block(unloaded)
        } finally {
            maintenanceDepth.decrementAndGet()
        }
    }

    /**
     * 同步等待在途推理排空并确认原生模型会话完成卸载后再返回，供模型包卸载删除文件前调用。
     * 仅在排空且原生侧确认卸载成功时返回 true，绝不在异步卸载仍在执行时伪报成功。
     */
    suspend fun shutdownAndWait(
        target: String = "all",
        timeoutMs: Long = 10_000L,
    ): Boolean = withMaintenanceGate(target = target, timeoutMs = timeoutMs) { it }

    private suspend fun shutdownAndWaitInternal(
        target: String,
        timeoutMs: Long,
    ): Boolean {
        lifecycleGeneration.incrementAndGet()
        synchronized(lifecycleLock) {
            idleFuture?.cancel(false)
            idleFuture = null
        }
        synchronized(processLock) {
            shutdownLegacyProcessLocked()
        }
        if (!isNativeEngineLoaded()) {
            return true
        }
        val boundedTimeout = timeoutMs.coerceAtLeast(100L)
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedTimeout)
        while (inFlightNativeCalls.get() > 0) {
            if (System.nanoTime() >= deadlineNanos) {
                AppLog.w("LocalOcr", "等待在途原生推理排空超时（${boundedTimeout}ms）")
                return false
            }
            kotlinx.coroutines.delay(25L)
        }
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()).coerceAtLeast(50L)
        val future = java.util.concurrent.CompletableFuture<Boolean>()
        try {
            idleScheduler.execute {
                val ok = runCatching { invokeNativeUnloadSync(target) }.getOrDefault(false)
                future.complete(ok)
            }
        } catch (t: Throwable) {
            AppLog.w("LocalOcr", "投递原生卸载任务失败：${t.message}")
            return false
        }
        return try {
            future.get(remainingMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            AppLog.w("LocalOcr", "等待原生模型卸载完成超时（${boundedTimeout}ms）")
            false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (t: Throwable) {
            AppLog.w("LocalOcr", "等待原生模型卸载异常：${t.message}")
            false
        }
    }

    /** 阅读器关闭或应用退出时异步卸载进程内模型并停止外部回退进程，避免阻塞 UI 线程。 */
    fun shutdown() {
        val gen = lifecycleGeneration.incrementAndGet()
        synchronized(lifecycleLock) {
            idleFuture?.cancel(false)
            idleFuture = null
        }
        synchronized(processLock) {
            shutdownLegacyProcessLocked()
        }
        if (isNativeEngineLoaded()) {
            // CONSTRAINT: unloadSync 会获取 Rust 全局推理互斥锁，必须投递至后台线程防止阻塞 Compose UI；
            // 校验 lifecycleGeneration 防止前一个阅读器关闭的异步卸载误杀紧接着打开的新阅读器会话。
            runCatching {
                idleScheduler.execute {
                    if (lifecycleGeneration.get() == gen) {
                        invokeNativeUnloadSync("all")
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

    internal fun resolveEffectiveRecognizerTier(settings: LocalOcrSettings): OcrRecognizerTier =
        OcrRecognizerTier.normalizeImplemented(settings.recognizerTier)

    private fun buildWarmupCommand(settings: LocalOcrSettings, effectiveGpu: Boolean): String = buildJsonObject {
        put("cmd", "warmup")
        put("detector_model", resolveDetectorPath(settings).absolutePath)
        put("recognizer_tier", resolveEffectiveRecognizerTier(settings).id)
        put("models_dir", LocalOcrPluginManager.translateDir().absolutePath)
        put("gpu", effectiveGpu)
        put("inpaint", settings.inpaintEnabled && LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.INPAINT_LAMA_INT8))
    }.toString()

    private fun ensureWorkerReadyLocked() {
        lifecycleGeneration.incrementAndGet()
        // CONSTRAINT: Windows 下默认走独立子进程 gamanga-ocr-worker.exe 隔离 DirectML 与 Skiko D3D12
        // 的同进程 ID3D12Device 单例；仅在显式开启 -Dgamanga.ai.inProcess=true 或独立可执行文件缺失时
        // 加载进程内 gamanga_ai_core.dll。
        if (LocalOcrNativeBridge.ensureLoaded() != null) {
            return
        }
        synchronized(processLock) {
            if (process?.isAlive == true && writer != null && reader != null) return
            shutdownLegacyProcessLocked()
            val pluginExe = LocalOcrPluginManager.workerExecutable()
            val devExe = if (System.getProperty("gamanga.devMode") == "true") {
                val userDir = File(System.getProperty("user.dir") ?: ".")
                listOf("sidecar/target/release/gamanga-ocr-worker.exe", "../sidecar/target/release/gamanga-ocr-worker.exe")
                    .map { File(userDir, it) }
                    .firstOrNull { it.isFile }
            } else {
                null
            }
            val exe = devExe ?: pluginExe
            if (!exe.isFile) {
                val dllHint = LocalOcrNativeBridge.lastLoadFailure()?.let { "（DLL 加载失败：$it）" }.orEmpty()
                throw IllegalStateException("未找到本地 AI 引擎（gamanga_ai_core.dll 或 ${exe.name}）$dllHint")
            }
            val dllDir = pluginExe.parentFile?.takeIf { it.isDirectory } ?: exe.parentFile
            // CONSTRAINT: 必须丢弃子进程 stderr，防止 ORT / DirectML 日志写满 Windows 4KB 管道缓冲区导致进程死锁。
            val pb = ProcessBuilder(exe.absolutePath)
                .directory(dllDir)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
            if (devExe != null) {
                val ortDll = File(dllDir, "onnxruntime.dll")
                if (ortDll.isFile) {
                    pb.environment()["ORT_DYLIB_PATH"] = ortDll.absolutePath
                }
            }
            val p = pb.start()
            process = p
            writer = BufferedWriter(OutputStreamWriter(p.outputStream, Charsets.UTF_8))
            reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
            AppLog.i("LocalOcr", "已启动独立 AI 推理子进程（${exe.name}，PID=${p.pid()}）")
        }
    }

    private fun sendCommandLocked(payloadJson: String): String {
        if (LocalOcrNativeBridge.isLoaded()) {
            return LocalOcrNativeBridge.callJson(payloadJson)
        }
        val w = writer ?: throw IllegalStateException("OCR Worker 写入通道未就绪")
        val r = reader ?: throw IllegalStateException("OCR Worker 读取通道未就绪")
        synchronized(writerLock) {
            w.write(payloadJson)
            w.newLine()
            w.flush()
        }
        return r.readLine() ?: throw IllegalStateException("OCR Worker 已意外退出")
    }

    private fun cancelIdleShutdownLocked() {
        synchronized(lifecycleLock) {
            idleFuture?.cancel(false)
            idleFuture = null
        }
    }

    private fun scheduleIdleShutdownLocked(minutes: Int) {
        if (inFlightNativeCalls.get() > 0 || maintenanceDepth.get() > 0) return
        synchronized(lifecycleLock) {
            if (inFlightNativeCalls.get() > 0 || maintenanceDepth.get() > 0) return
            idleFuture?.cancel(false)
            idleFuture = idleScheduler.schedule(
                {
                    if (inFlightNativeCalls.get() > 0) return@schedule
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
        synchronized(processLock) {
            shutdownLegacyProcessLocked()
        }
    }

    private fun shutdownLegacyProcessLocked() {
        runCatching {
            val w = writer
            if (w != null) {
                synchronized(writerLock) {
                    w.write("""{"cmd":"shutdown"}""")
                    w.newLine()
                    w.flush()
                }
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

    /**
     * 检测漫画分格：进程内 ABI v3 可用时走零磁盘 `gamanga_ai_detect_panels_mem`，
     * 独立子进程模式下走 `detect_panels` JSON-RPC，均不可用时返回 null 供调用方回退纯 Kotlin 检测。
     */
    suspend fun detectPanelsFromBytes(
        imageBytes: ByteArray,
        rtl: Boolean,
        useGpu: Boolean = LocalOcrStore.settings.value.gpuAcceleration,
        confidenceThreshold: Float = 0.40f,
        maxSide: Int = 1024,
    ): LocalPanelDetectReport? = withContext(Dispatchers.IO) {
        if (imageBytes.isEmpty()) return@withContext null
        val loaded = LocalOcrNativeBridge.ensureLoaded()
        val useNativeMem = loaded != null &&
            loaded.hasDetectPanelsMem &&
            LocalOcrNativeBridge.supportsDetectPanelsMemoryApi()
        if (!useNativeMem && !LocalOcrPluginManager.workerExecutable().isFile) {
            return@withContext null
        }
        if (!tryEnterNativeCall()) return@withContext null
        var scheduleIdle = false
        try {
            val panelModelFile = File(LocalOcrPluginManager.translateDir(), "models/panel/panel_detector.onnx")
            val modelPath = if (panelModelFile.isFile) panelModelFile.absolutePath else ""
            val effectiveGpu = modelPath.isNotEmpty() && LocalOcrNativeBridge.gpuSentinel.effectiveGpu(useGpu)
            fun buildPanelReqJson(imagePath: String? = null): String = buildJsonObject {
                if (imagePath != null) {
                    put("cmd", "detect_panels")
                    put("image_path", imagePath)
                }
                put("model_path", modelPath)
                put("gpu", effectiveGpu)
                put("rtl", rtl)
                put("confidence_threshold", confidenceThreshold)
                put("max_side", maxSide)
            }.toString()

            val report = if (useNativeMem) {
                val reqJson = buildPanelReqJson()
                nativePipelinePermits.withPermit {
                    cancelIdleShutdownLocked()
                    lifecycleGeneration.incrementAndGet()
                    val armed = LocalOcrNativeBridge.gpuSentinel.beginGpuCall(effectiveGpu, scope = "panel")
                    var usedGpu = false
                    try {
                        val rawLine = LocalOcrNativeBridge.detectPanelsMem(reqJson, imageBytes)
                        val parsed = parseDetectPanelsResponse(rawLine)
                        usedGpu = effectiveGpu && isGpuProviderLabel(parsed.providerUsed)
                        parsed
                    } finally {
                        LocalOcrNativeBridge.gpuSentinel.endGpuCall(
                            armed = armed,
                            usedGpu = usedGpu,
                            scope = "panel",
                            verifyOnSuccess = usedGpu,
                        )
                    }
                }
            } else {
                val tmpFile = File.createTempFile("gamanga-panel-", ".img")
                try {
                    tmpFile.writeBytes(imageBytes)
                    val reqJson = buildPanelReqJson(tmpFile.absolutePath)
                    val rawLine = rpcMutex.withLock {
                        ensureWorkerReadyLocked()
                        cancelIdleShutdownLocked()
                        try {
                            sendCommandLocked(reqJson)
                        } catch (t: Throwable) {
                            if (!LocalOcrNativeBridge.isLoaded()) shutdownLocked()
                            throw t
                        }
                    }
                    parseDetectPanelsResponse(rawLine)
                } finally {
                    runCatching { tmpFile.delete() }
                }
            }
            scheduleIdle = modelPath.isNotEmpty()
            report
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w("LocalOcr", "原生分格检测失败，回退内置切分：${t.message}")
            null
        } finally {
            if (inFlightNativeCalls.decrementAndGet() == 0 && scheduleIdle) {
                scheduleIdleShutdownLocked(LocalOcrStore.settings.value.idleShutdownMinutes)
            }
        }
    }

    internal fun parseDetectPanelsResponse(rawLine: String): LocalPanelDetectReport {
        val root = json.parseToJsonElement(rawLine).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "本地分格检测失败"
            throw IllegalStateException(err)
        }
        val provider = root["provider"]?.jsonPrimitive?.contentOrNull ?: "classic"
        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        val arr = (root["panels"] as? JsonArray) ?: JsonArray(emptyList())
        val panels = arr.mapIndexedNotNull { idx, el ->
            val obj = el as? JsonObject ?: return@mapIndexedNotNull null
            val b = (obj["box"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }
                ?: return@mapIndexedNotNull null
            if (b.size != 4) return@mapIndexedNotNull null
            val l = b[0].coerceIn(0f, 1f)
            val t = b[1].coerceIn(0f, 1f)
            val r = b[2].coerceIn(0f, 1f)
            val bt = b[3].coerceIn(0f, 1f)
            if (r <= l || bt <= t) return@mapIndexedNotNull null
            LocalPanelBox(
                index = obj["index"]?.jsonPrimitive?.intOrNull ?: idx,
                left = l,
                top = t,
                right = r,
                bottom = bt,
                confidence = obj["confidence"]?.jsonPrimitive?.floatOrNull ?: 1f,
            )
        }
        val suggestedRtl = root["suggested_rtl"]?.jsonPrimitive?.booleanOrNull
        return LocalPanelDetectReport(
            panels = panels,
            providerUsed = provider,
            elapsedMs = elapsedMs,
            suggestedRtl = suggestedRtl,
        )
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
                inkColorArgb = obj["ink_color_argb"]?.jsonPrimitive?.intOrNull,
            )
        }
        return LocalOcrPageReport(regions = regions, providerUsed = provider, elapsedMs = elapsedMs)
    }

    private data class ParsedUpscaleHeader(
        val root: JsonObject,
        val provider: String,
        val elapsedMs: Long,
        val width: Int,
        val height: Int,
    )

    private fun parseUpscaleHeader(rawLine: String): ParsedUpscaleHeader {
        val root = json.parseToJsonElement(rawLine).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            if (root["cancelled"]?.jsonPrimitive?.booleanOrNull == true) {
                throw kotlinx.coroutines.CancellationException("Upscale task cancelled")
            }
            val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "本地超分辨率推理失败"
            if (root["gpu_throttled"]?.jsonPrimitive?.booleanOrNull == true) {
                throw UpscaleGpuThrottledException(err)
            }
            throw IllegalStateException(err)
        }
        return ParsedUpscaleHeader(
            root = root,
            provider = root["provider"]?.jsonPrimitive?.contentOrNull ?: "cpu",
            elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            width = root["output_width"]?.jsonPrimitive?.intOrNull ?: 0,
            height = root["output_height"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }

    internal fun parseUpscaleMemResponse(
        rawLine: String,
        rgbaBytes: ByteArray?,
    ): LocalUpscaleMemReport {
        val header = parseUpscaleHeader(rawLine)
        val inputWidth = header.root["input_width"]?.jsonPrimitive?.intOrNull ?: 0
        val inputHeight = header.root["input_height"]?.jsonPrimitive?.intOrNull ?: 0
        val downW = header.root["downscaled_from_width"]?.jsonPrimitive?.intOrNull
        val downH = header.root["downscaled_from_height"]?.jsonPrimitive?.intOrNull
        val downscaledFrom = if (downW != null && downH != null && downW > 0 && downH > 0) downW to downH else null
        if (header.width !in 1..65536 || header.height !in 1..65536) {
            throw IllegalStateException("本地超分辨率输出尺寸异常：${header.width}x${header.height}")
        }
        val expectedBytes = Math.multiplyExact(Math.multiplyExact(header.width.toLong(), header.height.toLong()), 4L)
        if (rgbaBytes == null || rgbaBytes.size.toLong() != expectedBytes) {
            throw IllegalStateException("本地超分辨率内存缓冲尺寸异常（期望 $expectedBytes 字节，实际 ${rgbaBytes?.size ?: 0}）")
        }
        return LocalUpscaleMemReport(
            rgbaBytes = rgbaBytes,
            width = header.width,
            height = header.height,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            downscaledFrom = downscaledFrom,
            providerUsed = header.provider,
            elapsedMs = header.elapsedMs,
        )
    }

    internal fun parseUpscaleResponse(rawLine: String, outputFile: File): LocalUpscaleReport {
        val header = parseUpscaleHeader(rawLine)
        return LocalUpscaleReport(
            outputFile = outputFile,
            width = header.width,
            height = header.height,
            providerUsed = header.provider,
            elapsedMs = header.elapsedMs,
        )
    }

    /** 识别后端返回的 provider 标签是否命中任意 GPU 执行提供程序（DirectML / WebGPU / NVRTX，含混合 `+cpu`）。 */
    internal fun isGpuProviderLabel(provider: String?): Boolean {
        val norm = provider?.trim()?.lowercase().orEmpty()
        if (norm.isEmpty()) return false
        return norm.split('+').any { seg ->
            val t = seg.trim()
            t == "directml" || t == "webgpu" || t == "nvrtx"
        }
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
