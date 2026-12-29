package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrNativeBridge
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.model.DECODE_MAX_PIXELS
import app.gamanga.desktop.model.DECODE_MAX_SIDE
import app.gamanga.desktop.source.MediaAccess
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.PageBitmapPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed interface UpscalePageStatus {
    data object Processing : UpscalePageStatus
    data object Applied : UpscalePageStatus
    data class AppliedDownscaled(
        val origWidth: Int,
        val origHeight: Int,
        val targetWidth: Int,
        val targetHeight: Int,
    ) : UpscalePageStatus
    data object Failed : UpscalePageStatus
}

enum class UpscaleNoticeKind {
    VRAM_FALLBACK,
    GPU_THROTTLED,
    IGPU_ON_DEMAND,
    IGPU_TRANSLATE_MUTEX,
    GPU_SAFE_MODE,
}

data class UpscaleVramNotice(
    val model: UpscaleModelId,
    val availableVramMb: Long?,
    val seq: Long,
    val isGpuThrottled: Boolean = false,
    val kind: UpscaleNoticeKind = if (isGpuThrottled) UpscaleNoticeKind.GPU_THROTTLED else UpscaleNoticeKind.VRAM_FALLBACK,
)

/**
 * 漫画页 2× AI 超分辨率调度与有界内存 LRU 缓存。
 *
 * CONSTRAINT: 仅在阅读器前台页稳定显示后异步触发，快滑离开视口即取消排队不占用 GPU；
 * 高分辨率原图自动按安全上限预降采样后再执行 2× 超分，结果存入按本机内存自适应（96/144/192 MiB）的独立 LRU 缓存池，
 * 阅读器关闭或卸载模型时立即释放。
 */
object MangaUpscaleService {

    private const val MIB = 1024L * 1024L
    private const val GIB = 1024L * MIB
    private const val DEFAULT_CACHE_BYTES = 144L * MIB
    private const val NATIVE_RECLAIM_THRESHOLD = 48L * MIB

    internal fun computeAdaptiveUpscaleCacheBytes(totalSystemRamBytes: Long): Long = when {
        totalSystemRamBytes <= 0L -> DEFAULT_CACHE_BYTES
        totalSystemRamBytes <= 8L * GIB -> 96L * MIB
        totalSystemRamBytes <= 16L * GIB -> DEFAULT_CACHE_BYTES
        else -> 192L * MIB
    }

    private val MAX_CACHE_BYTES: Long = computeAdaptiveUpscaleCacheBytes(
        app.gamanga.desktop.core.Win32FfmInterop.queryTotalSystemRamBytes(),
    )
    private const val MAX_INPUT_SHORT_SIDE = 1400
    private const val MAX_NORMAL_PIXELS = 3_200_000L
    private const val MAX_WEBTOON_PIXELS = 6_000_000L
    // 强制超分安全预降采样上限：防止 4096×3200 等高分辨率糊图直接 2× 膨胀至 8192×6400 导致 OOM/TDR
    private const val FORCE_INPUT_MAX_LONG_SIDE = 1920
    private const val FORCE_INPUT_MAX_PIXELS = 2_600_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, PageBitmapPayload>(16, 0.75f, true) {}
    private var cachedBytes = 0L
    private var evictedSinceGc = 0L
    private var lastTempPruneAt = 0L

    private val _pageStatus = MutableStateFlow<Map<String, UpscalePageStatus>>(emptyMap())
    val pageStatus: StateFlow<Map<String, UpscalePageStatus>> = _pageStatus.asStateFlow()

    private val vramNoticeSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val _vramFallbackNotice = MutableStateFlow<UpscaleVramNotice?>(null)
    val vramFallbackNotice: StateFlow<UpscaleVramNotice?> = _vramFallbackNotice.asStateFlow()

    private fun handleUpscaleError(
        err: Throwable,
        model: UpscaleModelId,
        sKey: String,
        startCacheGen: Long,
    ) {
        if (err is app.gamanga.desktop.core.translate.UpscaleGpuThrottledException) {
            clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
            reportVramFallback(model, err.availableVramMb, expectedCacheGen = startCacheGen, isGpuThrottled = true)
            cancelPrefetchJobs()
            return
        }
        AppLog.w("Upscale", "超分推理失败 model=${model.id}: ${err.message}")
        updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
    }

    private fun reportVramFallback(
        model: UpscaleModelId,
        availableVramMb: Long?,
        expectedCacheGen: Long? = null,
        isGpuThrottled: Boolean = false,
    ) {
        synchronized(cacheLock) {
            if (expectedCacheGen != null && cacheGeneration.get() != expectedCacheGen) return
            _vramFallbackNotice.value = UpscaleVramNotice(
                model = model,
                availableVramMb = availableVramMb,
                seq = vramNoticeSeq.incrementAndGet(),
                isGpuThrottled = isGpuThrottled,
            )
        }
    }

    fun reportProtectionNotice(model: UpscaleModelId, kind: UpscaleNoticeKind) {
        synchronized(cacheLock) {
            _vramFallbackNotice.value = UpscaleVramNotice(
                model = model,
                availableVramMb = null,
                seq = vramNoticeSeq.incrementAndGet(),
                isGpuThrottled = kind == UpscaleNoticeKind.GPU_THROTTLED,
                kind = kind,
            )
        }
    }

    internal fun isPrefetchBlocked(model: UpscaleModelId, translateActive: Boolean = false): Boolean =
        LocalOcrClient.isUpscalePrefetchDisabledFor(model.range255, model.isUltraLight, translateActive)

    internal data class UpscalePerfTelemetry(
        val emaElapsedMs: Long,
        val lastUsedGpu: Boolean,
        val sampleCount: Int,
    )

    private val perfTelemetry = java.util.concurrent.ConcurrentHashMap<UpscaleModelId, UpscalePerfTelemetry>()

    internal fun recordUpscalePerformance(
        model: UpscaleModelId,
        elapsedMs: Long,
        usedGpu: Boolean,
    ) {
        if (elapsedMs < 0L) return
        val safeMs = elapsedMs.coerceAtMost(60_000L)
        perfTelemetry.compute(model) { _, prev ->
            when {
                prev == null -> UpscalePerfTelemetry(emaElapsedMs = safeMs, lastUsedGpu = usedGpu, sampleCount = 1)
                // CONSTRAINT: 首帧包含 ONNX 模型读盘与 DirectML 算子编译冷启动耗时，第 2 帧用真实热态重置 EMA 避免连续数页被冷启动毒化。
                prev.sampleCount == 1 -> UpscalePerfTelemetry(emaElapsedMs = safeMs, lastUsedGpu = usedGpu, sampleCount = 2)
                else -> {
                    val ema = kotlin.math.round(prev.emaElapsedMs * 0.65 + safeMs * 0.35).toLong()
                    UpscalePerfTelemetry(emaElapsedMs = ema, lastUsedGpu = usedGpu, sampleCount = prev.sampleCount + 1)
                }
            }
        }
    }

    internal fun resetPerfTelemetryForTest() {
        perfTelemetry.clear()
    }

    /**
     * 基于硬件 UMA 架构真值与实测 EMA 单页耗时动态决策超分预读页数，避免任何显卡型号硬编码名单。
     */
    internal fun resolveAdaptivePrefetchLookahead(
        model: UpscaleModelId,
        isDoublePage: Boolean,
        isIntegratedUma: Boolean,
        translateActive: Boolean,
        activeOcrWaiters: Int,
        vramConstrained: Boolean,
        lowVramPacing: Boolean,
        gpuSafeMode: Boolean,
        telemetry: UpscalePerfTelemetry?,
    ): Int {
        if (model.requiresGpu && (gpuSafeMode || vramConstrained)) return 0
        val heavyModel = !model.isUltraLight && model.range255
        if (heavyModel && isIntegratedUma && (translateActive || activeOcrWaiters > 0)) return 0
        if (telemetry != null && telemetry.sampleCount >= 2 && !telemetry.lastUsedGpu && telemetry.emaElapsedMs > 1200L) return 0
        if (model.isUltraLight) {
            if (telemetry != null && telemetry.sampleCount >= 2 && telemetry.emaElapsedMs > 2500L) return 0
            if (isIntegratedUma || vramConstrained || lowVramPacing || gpuSafeMode) return 1
            return if (isDoublePage) 4 else 2
        }
        if (isIntegratedUma) {
            // CONSTRAINT: 核显高精度首帧完成前绝不并发预读；首帧未极端卡死（<=8s）即放行串行预读 1 页，
            // 热态实测 <= 4500ms（受 Rust 单瓦片硬熔断保护）保持预读 1 页。
            if (telemetry == null || !telemetry.lastUsedGpu) return 0
            val threshold = if (telemetry.sampleCount == 1) 8000L else 4500L
            return if (telemetry.emaElapsedMs <= threshold) 1 else 0
        }
        if (telemetry != null && telemetry.sampleCount >= 2 && telemetry.emaElapsedMs > 2800L) return 0
        if (lowVramPacing || (telemetry != null && telemetry.sampleCount >= 2 && telemetry.emaElapsedMs > 1200L)) return 1
        return if (isDoublePage) 4 else 2
    }

    internal fun resolvePrefetchLookahead(
        model: UpscaleModelId,
        isDoublePage: Boolean,
        translateActive: Boolean,
    ): Int = resolveAdaptivePrefetchLookahead(
        model = model,
        isDoublePage = isDoublePage,
        isIntegratedUma = LocalOcrClient.cachedIntegratedGpuDetected(),
        translateActive = translateActive,
        activeOcrWaiters = LocalOcrClient.activeOcrWaitersCount(),
        vramConstrained = LocalOcrClient.isUpscaleVramConstrained(
            LocalOcrClient.requiredMinVramMb(model.range255, model.isUltraLight),
        ) || _vramFallbackNotice.value?.let {
            it.model == model && (it.kind == UpscaleNoticeKind.VRAM_FALLBACK || it.kind == UpscaleNoticeKind.GPU_THROTTLED)
        } == true,
        lowVramPacing = LocalOcrClient.isUpscaleLowVramPacing(),
        gpuSafeMode = LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
        telemetry = perfTelemetry[model],
    )

    private fun clearVramFallback(model: UpscaleModelId, expectedCacheGen: Long? = null) {
        synchronized(cacheLock) {
            if (expectedCacheGen != null && cacheGeneration.get() != expectedCacheGen) return
            _vramFallbackNotice.update { current ->
                if (current != null &&
                    current.model == model &&
                    (current.kind == UpscaleNoticeKind.VRAM_FALLBACK || current.kind == UpscaleNoticeKind.GPU_THROTTLED)
                ) {
                    null
                } else {
                    current
                }
            }
        }
    }

    private class Flight(
        val model: UpscaleModelId,
        val job: Deferred<PageBitmapPayload?>,
        val promotedToForeground: AtomicBoolean,
        val cacheGen: Long,
        var waiters: Int = 0,
    )
    private val inFlight = HashMap<String, Flight>()
    private val prefetchLock = Any()
    private val prefetchJobs = HashMap<String, Job>()
    private val prefetchPermits = Semaphore(2)
    private val lowVramPrefetchPermits = Semaphore(1)

    /**
     * 纯函数：判断给定原始分辨率是否值得执行 2× AI 超分辨率。
     * 过小图标、已经足够高清的扫描图或超宽超大原图直接跳过，避免浪费算力与显存。
     */
    internal fun shouldUpscaleImage(
        width: Int,
        height: Int,
        maxShortSide: Int = MAX_INPUT_SHORT_SIDE,
    ): Boolean {
        if (width < 64 || height < 64) return false
        val shortSide = minOf(width, height)
        if (shortSide > maxShortSide) return false
        val pixels = width.toLong() * height.toLong()
        val isTallWebtoon = height.toFloat() / width.toFloat() >= 2.2f
        val maxPixels = if (isTallWebtoon) MAX_WEBTOON_PIXELS else MAX_NORMAL_PIXELS
        return pixels <= maxPixels
    }

    private fun isValidUpscaleInputDims(width: Int, height: Int): Boolean =
        width >= 64 && height >= 64 && isWithinAiDecodeBudget(width, height)

    /**
     * 纯函数：计算超分辨率需要立即补齐的后续页面（默认盯住后 1 页，双页可补下一跨页）。
     */
    internal fun computePrefetchPages(
        visiblePages: List<Int>,
        totalPages: Int,
        cachedPages: Set<Int>,
        lookaheadCount: Int = 1,
    ): List<Int> {
        if (totalPages <= 0 || visiblePages.isEmpty() || lookaheadCount <= 0) return emptyList()
        val start = visiblePages.max() + 1
        if (start >= totalPages) return emptyList()
        val end = (start + lookaheadCount).coerceAtMost(totalPages)
        return (start until end).filter { it !in cachedPages }
    }

    /**
     * 纯函数：当用户对高分辨率糊图（如 PDF 切片 4096×3200）强行开启超分时，
     * 计算安全的预降采样尺寸；返回 null 表示无需预降采样。
     */
    internal fun computeForceDownscaleTarget(width: Int, height: Int): Pair<Int, Int>? {
        if (width <= 0 || height <= 0) return null
        val longSide = maxOf(width, height)
        val pixels = width.toLong() * height.toLong()
        if (longSide <= FORCE_INPUT_MAX_LONG_SIDE && pixels <= FORCE_INPUT_MAX_PIXELS) return null
        val scaleBySide = FORCE_INPUT_MAX_LONG_SIDE.toDouble() / longSide.toDouble()
        val scaleByPixels = kotlin.math.sqrt(FORCE_INPUT_MAX_PIXELS.toDouble() / pixels.toDouble())
        val scale = minOf(scaleBySide, scaleByPixels).coerceIn(1e-6, 1.0)
        var tw = kotlin.math.round(width * scale).toInt().coerceIn(1, FORCE_INPUT_MAX_LONG_SIDE)
        var th = kotlin.math.round(height * scale).toInt().coerceIn(1, FORCE_INPUT_MAX_LONG_SIDE)
        if (tw.toLong() * th.toLong() > FORCE_INPUT_MAX_PIXELS) {
            tw = (width * scale).toInt().coerceIn(1, FORCE_INPUT_MAX_LONG_SIDE)
            th = (height * scale).toInt().coerceIn(1, FORCE_INPUT_MAX_LONG_SIDE)
        }
        return tw to th
    }

    private val cacheGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    internal fun currentCacheGeneration(): Long = cacheGeneration.get()

    internal fun registerInFlightForTest(
        key: String,
        model: UpscaleModelId,
        job: Deferred<PageBitmapPayload?>,
        cacheGen: Long = cacheGeneration.get(),
    ) {
        synchronized(inFlight) {
            inFlight[key] = Flight(
                model = model,
                job = job,
                promotedToForeground = AtomicBoolean(true),
                cacheGen = cacheGen,
                waiters = 1,
            )
        }
    }

    internal fun inFlightCountForTest(): Int = synchronized(inFlight) { inFlight.size }

    internal fun cacheKey(
        url: String,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
        headers: Map<String, String> = emptyMap(),
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): String {
        val id = app.gamanga.desktop.data.PageDiskCache.deriveMediaCacheIdentity(url, headers, generation)
        return "$url|s=${id.scopeDigest}|m=${model.id}|t=${if (allowVerticalTiling) 1 else 0}"
    }

    internal fun peek(
        url: String?,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
        headers: Map<String, String> = emptyMap(),
    ): PageBitmapPayload? {
        if (url.isNullOrBlank()) return null
        val key = cacheKey(url, model, allowVerticalTiling, headers)
        return synchronized(cacheLock) { cache[key] }
    }

    internal fun statusKey(
        url: String,
        model: UpscaleModelId,
        headers: Map<String, String> = emptyMap(),
        generation: Long = app.gamanga.desktop.source.Sources.currentGeneration(),
    ): String {
        val id = app.gamanga.desktop.data.PageDiskCache.deriveMediaCacheIdentity(url, headers, generation)
        return "$url|s=${id.scopeDigest}|m=${model.id}"
    }

    private fun clearProcessingStatus(statusKey: String, expectedCacheGen: Long? = null) {
        synchronized(cacheLock) {
            if (expectedCacheGen != null && cacheGeneration.get() != expectedCacheGen) return
            _pageStatus.update { cur ->
                if (cur[statusKey] == UpscalePageStatus.Processing) cur - statusKey else cur
            }
        }
    }

    internal fun updateStatus(
        statusKey: String,
        status: UpscalePageStatus,
        expectedCacheGen: Long? = null,
    ): Boolean = synchronized(cacheLock) {
        if (expectedCacheGen != null && cacheGeneration.get() != expectedCacheGen) {
            return@synchronized false
        }
        _pageStatus.update { cur ->
            val trimmed = if (cur.size >= 128) cur.entries.drop(cur.size - 96).associate { it.toPair() } else cur
            trimmed + (statusKey to status)
        }
        true
    }

    internal fun isInFlight(
        url: String?,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
        headers: Map<String, String> = emptyMap(),
    ): Boolean {
        if (url.isNullOrBlank()) return false
        val key = cacheKey(url, model, allowVerticalTiling, headers)
        return synchronized(inFlight) { inFlight.containsKey(key) }
    }

    internal fun isTerminalSkippedOrFailed(
        url: String?,
        model: UpscaleModelId,
        headers: Map<String, String> = emptyMap(),
    ): Boolean {
        if (url.isNullOrBlank()) return false
        val sKey = statusKey(url, model, headers)
        return _pageStatus.value[sKey] is UpscalePageStatus.Failed
    }

    internal data class PrefetchTarget(
        val url: String,
        val headers: Map<String, String>,
        val mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    )

    /**
     * 维护稳定的后台预超分窗口：仅取消完全滑出 `keepUrls`（当前可见页 + 目标预超分页）的旧任务，
     * 避免条漫轻微滚动或翻页时把算到一半的下一页预超分任务误杀重算。
     */
    internal fun updatePrefetchWindow(
        keepTargets: Set<Pair<String, Map<String, String>>>,
        targets: List<PrefetchTarget>,
        model: UpscaleModelId,
        gpuAcceleration: Boolean,
        allowVerticalTiling: Boolean,
        maxSide: Int,
        maxPixels: Long,
    ) {
        if (!MangaUpscalePluginManager.isModelReady(model)) {
            cancelPrefetchJobs()
            return
        }
        val keepKeys = keepTargets.mapTo(HashSet(keepTargets.size)) { (u, h) ->
            cacheKey(u, model, allowVerticalTiling, h)
        }
        val toCancel = ArrayList<Job>()
        synchronized(prefetchLock) {
            val it = prefetchJobs.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key !in keepKeys || !e.value.isActive) {
                    if (e.key !in keepKeys) toCancel.add(e.value)
                    it.remove()
                }
            }
            targets.forEach { target ->
                val jobKey = cacheKey(target.url, model, allowVerticalTiling, target.headers)
                if (prefetchJobs.containsKey(jobKey)) return@forEach
                if (peek(target.url, model, allowVerticalTiling, target.headers) != null) return@forEach
                if (isTerminalSkippedOrFailed(target.url, model, target.headers)) return@forEach
                var jobRef: Job? = null
                val job = scope.launch {
                    try {
                        val useLowVramQueue = LocalOcrClient.isUpscaleLowVramPacing() ||
                            LocalOcrClient.isUpscaleVramConstrained() ||
                            (!model.isUltraLight && model.range255 && LocalOcrClient.cachedIntegratedGpuDetected())
                        if (useLowVramQueue) {
                            kotlinx.coroutines.delay(80L)
                        }
                        val semaphore = if (useLowVramQueue) lowVramPrefetchPermits else prefetchPermits
                        semaphore.withPermit {
                            upscaleForReader(
                                url = target.url,
                                headers = target.headers,
                                model = model,
                                gpuAcceleration = gpuAcceleration,
                                allowVerticalTiling = allowVerticalTiling,
                                maxSide = maxSide,
                                maxPixels = maxPixels,
                                isPrefetch = true,
                                mediaAccess = target.mediaAccess,
                            )
                        }
                    } finally {
                        synchronized(prefetchLock) {
                            if (prefetchJobs[jobKey] === jobRef) {
                                prefetchJobs.remove(jobKey)
                            }
                        }
                    }
                }
                jobRef = job
                prefetchJobs[jobKey] = job
            }
        }
        toCancel.forEach { it.cancel() }
    }

    fun cancelPrefetchJobs() {
        val toCancel = synchronized(prefetchLock) {
            val list = prefetchJobs.values.toList()
            prefetchJobs.clear()
            list
        }
        toCancel.forEach { it.cancel() }
    }

    /** 切换超分模型或关闭超分时，取消其他模型的排队中任务，确保当前页立即响应新选择。 */
    fun cancelOtherModels(keepModel: UpscaleModelId?) {
        cancelPrefetchJobs()
        val toCancel = synchronized(inFlight) {
            val matches = inFlight.entries.filter { it.value.model != keepModel }
            matches.forEach { inFlight.remove(it.key) }
            matches.map { it.value.job }
        }
        toCancel.forEach { it.cancel() }
        if (keepModel == null) {
            synchronized(cacheLock) {
                _pageStatus.value = emptyMap()
                _vramFallbackNotice.value = null
            }
        } else {
            val suffix = "|m=${keepModel.id}"
            synchronized(cacheLock) {
                _pageStatus.update { cur -> cur.filterKeys { it.endsWith(suffix) } }
                if (_vramFallbackNotice.value?.model != keepModel) {
                    _vramFallbackNotice.value = null
                }
            }
        }
    }

    fun clearCache() {
        val (newGen, hadEntries) = synchronized(cacheLock) {
            val gen = cacheGeneration.incrementAndGet()
            val nonEmpty = cache.isNotEmpty()
            cache.clear()
            cachedBytes = 0L
            evictedSinceGc = 0L
            _pageStatus.value = emptyMap()
            _vramFallbackNotice.value = null
            gen to nonEmpty
        }
        cancelPrefetchJobs()
        val toCancel = synchronized(inFlight) {
            val stale = inFlight.entries.filter { it.value.cacheGen < newGen }
            stale.forEach { inFlight.remove(it.key) }
            stale.map { it.value.job }
        }
        toCancel.forEach { it.cancel() }
        if (hadEntries) {
            ImageCache.requestNativeReclaim()
        }
        scope.launch { pruneStaleTempFiles() }
    }

    private fun pruneStaleTempFiles() {
        val now = System.currentTimeMillis()
        if (now - lastTempPruneAt < 60_000L) return
        lastTempPruneAt = now
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "gamanga-upscale-tmp")
        if (!tmpDir.isDirectory) return
        tmpDir.listFiles()?.forEach { f ->
            if (f.isFile && now - f.lastModified() > 10L * 60_000L) {
                runCatching { f.delete() }
            }
        }
    }

    internal fun putCacheIfFresh(
        key: String,
        payload: PageBitmapPayload,
        expectedCacheGen: Long,
    ): Boolean {
        val incoming = payload.totalBytes
        if (incoming > MAX_CACHE_BYTES) {
            return false
        }
        var written = false
        val shouldReclaim = synchronized(cacheLock) {
            if (cacheGeneration.get() != expectedCacheGen) return@synchronized false
            val target = (MAX_CACHE_BYTES - incoming).coerceAtLeast(0L)
            val it = cache.entries.iterator()
            while (cachedBytes > target && it.hasNext()) {
                val e = it.next()
                if (e.key == key) continue
                cachedBytes -= e.value.totalBytes
                evictedSinceGc += e.value.totalBytes
                it.remove()
            }
            cache.put(key, payload)?.let {
                cachedBytes -= it.totalBytes
                evictedSinceGc += it.totalBytes
            }
            cachedBytes += incoming
            written = true
            if (evictedSinceGc >= NATIVE_RECLAIM_THRESHOLD) {
                evictedSinceGc = 0L
                true
            } else {
                false
            }
        }
        if (shouldReclaim) {
            ImageCache.requestNativeReclaim()
        }
        return written
    }

    /**
     * 异步对指定漫画页执行 2× 超分辨率并解码为可渲染的 [PageBitmapPayload]。
     * 若图片本身已高清、模型未就绪或推理失败，安全返回 null（调用方保持显示原图）。
     */
    internal suspend fun upscaleForReader(
        url: String,
        headers: Map<String, String>,
        model: UpscaleModelId,
        gpuAcceleration: Boolean,
        allowVerticalTiling: Boolean,
        maxSide: Int = DECODE_MAX_SIDE,
        maxPixels: Long = DECODE_MAX_PIXELS,
        isPrefetch: Boolean = false,
        mediaAccess: MediaAccess = MediaAccess.REMOTE_HTTP_ONLY,
    ): PageBitmapPayload? {
        if (!MangaUpscalePluginManager.isModelReady(model)) return null
        val sourceGen = app.gamanga.desktop.source.Sources.currentGeneration()
        val startCacheGen = cacheGeneration.get()
        val key = cacheKey(url, model, allowVerticalTiling, headers, sourceGen)
        val sKey = statusKey(url, model, headers, sourceGen)
        synchronized(cacheLock) { cache[key] }?.let { return it }

        val flight = synchronized(inFlight) {
            val existing = inFlight[key]?.takeIf { it.cacheGen == startCacheGen }
            val active = if (existing != null) {
                if (!isPrefetch) existing.promotedToForeground.set(true)
                existing
            } else {
                val promoted = AtomicBoolean(!isPrefetch)
                Flight(
                    model = model,
                    promotedToForeground = promoted,
                    cacheGen = startCacheGen,
                    job = scope.async(start = CoroutineStart.LAZY) {
                        runUpscalePipeline(
                            url = url,
                            headers = headers,
                            model = model,
                            gpuAcceleration = gpuAcceleration,
                            allowVerticalTiling = allowVerticalTiling,
                            maxSide = maxSide,
                            maxPixels = maxPixels,
                            key = key,
                            sKey = sKey,
                            startCacheGen = startCacheGen,
                            isPrefetch = isPrefetch,
                            promotedToForeground = promoted,
                            mediaAccess = mediaAccess,
                        )
                    },
                ).also { created ->
                    inFlight[key] = created
                    created.job.invokeOnCompletion {
                        synchronized(inFlight) { if (inFlight[key] === created) inFlight.remove(key) }
                    }
                }
            }
            active.waiters++
            active
        }

        return try {
            flight.job.start()
            flight.job.await()
        } finally {
            synchronized(inFlight) {
                flight.waiters--
                if (flight.waiters == 0 && !flight.job.isCompleted) {
                    if (inFlight[key] === flight) inFlight.remove(key)
                    flight.job.cancel()
                }
            }
        }
    }

    private sealed interface PreparedUpscaleInput {
        data class Ready(
            val dims: Pair<Int, Int>,
            val file: File,
            val downscaledFrom: Pair<Int, Int>? = null,
        ) : PreparedUpscaleInput
        data object Unavailable : PreparedUpscaleInput
    }

    /**
     * 读取原图、检测尺寸并写入临时输入文件后立即释放 ByteArray 引用，
     * 避免原图字节数组在 Rust 推理挂起期间常驻 JVM 堆。
     * 高分辨率原图直接按安全上限预降采样后送入 2× 超分，不再跳过或弹框询问。
     */
    private suspend fun prepareInputFile(
        url: String,
        headers: Map<String, String>,
        mediaAccess: MediaAccess,
        tmpDir: File,
        token: String,
    ): PreparedUpscaleInput {
        val rawBytes = ImageCache.fetchRawBytesForUpscale(url, headers, mediaAccess) ?: return PreparedUpscaleInput.Unavailable
        if (rawBytes.size > MAX_AI_INPUT_ENCODED_BYTES) {
            return PreparedUpscaleInput.Unavailable
        }
        val detectedExt = detectWorkerImageExt(rawBytes)
        if (detectedExt != null) {
            val headerDims = readEncodedHeaderDimensions(rawBytes)
            if (headerDims != null && !isValidUpscaleInputDims(headerDims.first, headerDims.second)) {
                return PreparedUpscaleInput.Unavailable
            }
        }
        val (dims, workerBytes, workerExt, downscaledFrom) = runCatching {
            ImageCache.decodeSkiaImage(rawBytes).use { img ->
                val d = img.width to img.height
                if (!isValidUpscaleInputDims(d.first, d.second)) {
                    return@use null
                }
                if (!shouldUpscaleImage(d.first, d.second)) {
                    // 高分辨率原图直接按安全上限做高质量预降采样，再 2× AI 锐化重建，避免 8K 爆内存/TDR
                    val target = computeForceDownscaleTarget(d.first, d.second)
                    if (target != null) {
                        val resized = downscaleImageToPng(img, target.first, target.second)
                            ?: return@use null
                        return@use Quad(target, resized, "png", d)
                    }
                }
                if (detectedExt != null) {
                    Quad(d, rawBytes, detectedExt, null)
                } else {
                    val png = img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                        ?: return@use null
                    Quad(d, png, "png", null)
                }
            }
        }.getOrNull() ?: return PreparedUpscaleInput.Unavailable
        val inFile = File(tmpDir, "in_$token.$workerExt")
        inFile.writeBytes(workerBytes)
        return PreparedUpscaleInput.Ready(dims, inFile, downscaledFrom)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private inline fun <T> withDownscaledImage(
        img: org.jetbrains.skia.Image,
        targetW: Int,
        targetH: Int,
        block: (org.jetbrains.skia.Image) -> T,
    ): T {
        return org.jetbrains.skia.Surface.makeRasterN32Premul(targetW, targetH).use { surface ->
            val srcRect = org.jetbrains.skia.Rect.makeWH(img.width.toFloat(), img.height.toFloat())
            val dstRect = org.jetbrains.skia.Rect.makeWH(targetW.toFloat(), targetH.toFloat())
            surface.canvas.drawImageRect(
                img,
                srcRect,
                dstRect,
                org.jetbrains.skia.SamplingMode.CATMULL_ROM,
                null,
                true,
            )
            surface.makeImageSnapshot().use(block)
        }
    }

    private fun downscaleImageToPng(img: org.jetbrains.skia.Image, targetW: Int, targetH: Int): ByteArray? =
        withDownscaledImage(img, targetW, targetH) { snap ->
            snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
        }

    private suspend fun runUpscalePipeline(
        url: String,
        headers: Map<String, String>,
        model: UpscaleModelId,
        gpuAcceleration: Boolean,
        allowVerticalTiling: Boolean,
        maxSide: Int,
        maxPixels: Long,
        key: String,
        sKey: String,
        startCacheGen: Long,
        isPrefetch: Boolean,
        promotedToForeground: AtomicBoolean,
        mediaAccess: MediaAccess,
    ): PageBitmapPayload? = withContext(Dispatchers.IO) {
        // CONSTRAINT: 高精度（Real-CUGAN）禁止纯 CPU 推理；纯 CPU 环境直接跳过并保持原图。
        if (model.requiresGpu) {
            val gpuUsable = MangaUpscalePluginManager.isHighPrecisionGpuAvailable(
                gpuAcceleration = gpuAcceleration,
                cpuSafeMode = LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode(),
                hasHardwareGpu = LocalOcrClient.probeHardwareGpuAvailable(),
            )
            if (!gpuUsable) {
                clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
                return@withContext null
            }
        }
        updateStatus(sKey, UpscalePageStatus.Processing, expectedCacheGen = startCacheGen)
        val hasDirectMlOnnx = LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME) &&
            MangaUpscalePluginManager.isOnnxModelInstalled(model)
        val canUseVulkanFallback = model == UpscaleModelId.REAL_CUGAN_2X &&
            !LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode() &&
            RealCuganVulkanRunner.isReadyAndAllowed(isIntegratedUma = LocalOcrClient.isIntegratedGpuDetected())
        // CONSTRAINT: 高精度（Real-CUGAN）优先走常驻 DirectML ONNX（~340ms/页、零磁盘 I/O）；
        // 仅在缺少 ONNX/推理底座或 DirectML 执行失败时才启用独立 NCNN-Vulkan 套件（~2900ms/页）。
        if (!hasDirectMlOnnx) {
            if (canUseVulkanFallback) {
                when (
                    val attempt = tryRunRealCuganVulkan(
                        url = url,
                        headers = headers,
                        model = model,
                        allowVerticalTiling = allowVerticalTiling,
                        maxSide = maxSide,
                        maxPixels = maxPixels,
                        key = key,
                        sKey = sKey,
                        startCacheGen = startCacheGen,
                        mediaAccess = mediaAccess,
                    )
                ) {
                    is VulkanAttempt.Done -> return@withContext attempt.payload
                    VulkanAttempt.Abort, VulkanAttempt.Failed -> Unit
                }
            }
            updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
            return@withContext null
        }
        // CONSTRAINT: 进程内 ABI v2+ DLL 走 FFM 内存直传，独立子进程优先走 Windows 匿名共享内存 IPC（均零磁盘写入）；
        // 仅当运行旧版未支持共享内存的 .exe 时回退原有临时文件通道以保持 100% 兼容。
        try {
            val useInProcessMem = LocalOcrNativeBridge.ensureLoaded() != null && LocalOcrNativeBridge.supportsMemoryApi()
            val useWorkerShm = !useInProcessMem && LocalOcrClient.supportsWorkerShm()
            if (useInProcessMem || useWorkerShm) {
                return@withContext when (
                    val dmlAttempt = runUpscalePipelineInMemory(
                        url = url,
                        headers = headers,
                        model = model,
                        gpuAcceleration = gpuAcceleration,
                        allowVerticalTiling = allowVerticalTiling,
                        maxSide = maxSide,
                        maxPixels = maxPixels,
                        key = key,
                        sKey = sKey,
                        startCacheGen = startCacheGen,
                        isPrefetch = isPrefetch,
                        promotedToForeground = promotedToForeground,
                        mediaAccess = mediaAccess,
                        useWorkerShm = useWorkerShm,
                    )
                ) {
                    is DmlMemoryAttempt.Done -> dmlAttempt.payload
                    DmlMemoryAttempt.Abort -> null
                    DmlMemoryAttempt.FallbackToFile -> {
                        runUpscalePipelineFile(
                            url = url,
                            headers = headers,
                            model = model,
                            gpuAcceleration = gpuAcceleration,
                            allowVerticalTiling = allowVerticalTiling,
                            maxSide = maxSide,
                            maxPixels = maxPixels,
                            key = key,
                            sKey = sKey,
                            startCacheGen = startCacheGen,
                            isPrefetch = isPrefetch,
                            promotedToForeground = promotedToForeground,
                            mediaAccess = mediaAccess,
                            canUseVulkanFallback = canUseVulkanFallback,
                        )
                    }
                    DmlMemoryAttempt.ExecutionFailed -> {
                        if (!canUseVulkanFallback || LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode()) {
                            null
                        } else {
                            when (
                                val attempt = tryRunRealCuganVulkan(
                                    url = url,
                                    headers = headers,
                                    model = model,
                                    allowVerticalTiling = allowVerticalTiling,
                                    maxSide = maxSide,
                                    maxPixels = maxPixels,
                                    key = key,
                                    sKey = sKey,
                                    startCacheGen = startCacheGen,
                                    mediaAccess = mediaAccess,
                                )
                            ) {
                                is VulkanAttempt.Done -> attempt.payload
                                VulkanAttempt.Abort, VulkanAttempt.Failed -> null
                            }
                        }
                    }
                }
            }
            return@withContext runUpscalePipelineFile(
                url = url,
                headers = headers,
                model = model,
                gpuAcceleration = gpuAcceleration,
                allowVerticalTiling = allowVerticalTiling,
                maxSide = maxSide,
                maxPixels = maxPixels,
                key = key,
                sKey = sKey,
                startCacheGen = startCacheGen,
                isPrefetch = isPrefetch,
                promotedToForeground = promotedToForeground,
                mediaAccess = mediaAccess,
                canUseVulkanFallback = canUseVulkanFallback,
            )
        } catch (e: CancellationException) {
            clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
            throw e
        } catch (t: Throwable) {
            AppLog.w("Upscale", "超分处理异常 model=${model.id}: ${t.message}")
            updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
            null
        }
    }

    private suspend fun runUpscalePipelineFile(
        url: String,
        headers: Map<String, String>,
        model: UpscaleModelId,
        gpuAcceleration: Boolean,
        allowVerticalTiling: Boolean,
        maxSide: Int,
        maxPixels: Long,
        key: String,
        sKey: String,
        startCacheGen: Long,
        isPrefetch: Boolean,
        promotedToForeground: AtomicBoolean,
        mediaAccess: MediaAccess,
        canUseVulkanFallback: Boolean,
    ): PageBitmapPayload? {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "gamanga-upscale-tmp").apply { mkdirs() }
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val prepared = prepareInputFile(url, headers, mediaAccess, tmpDir, token)
        val ready = when (prepared) {
            is PreparedUpscaleInput.Ready -> prepared
            PreparedUpscaleInput.Unavailable -> {
                updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
                return null
            }
        }
        val dims = ready.dims
        val inFile = ready.file
        val downscaledFrom = ready.downscaledFrom
        // CONSTRAINT: 新版 DLL 按 .grgba 扩展名直写零解码 Raw RGBA，旧版 DLL 会忽略扩展名写 PNG，
        // decodePayloadForUpscaleFile 自动按文件头识别两种格式，保持 100% 向后兼容。
        val outFile = File(tmpDir, "out_$token.grgba")
        return try {
            val modelFile = MangaUpscalePluginManager.resolveModelFile(model)
            val result = LocalOcrClient.upscalePage(
                imageFile = inFile,
                outputFile = outFile,
                modelFile = modelFile,
                range255 = model.range255,
                gpuAcceleration = gpuAcceleration,
                isPrefetch = isPrefetch,
                promotedToForeground = promotedToForeground,
                isUltraLight = model.isUltraLight,
            )
            val report = result.getOrElse { err ->
                handleUpscaleError(err, model, sKey, startCacheGen)
                // CONSTRAINT: 文件通道非限流/非安全模式失败时与内存通道一致尝试 Vulkan 兜底。
                if (canUseVulkanFallback &&
                    err !is app.gamanga.desktop.core.translate.UpscaleGpuThrottledException &&
                    !LocalOcrNativeBridge.gpuSentinel.isCpuSafeMode()
                ) {
                    when (
                        val attempt = tryRunRealCuganVulkan(
                            url = url,
                            headers = headers,
                            model = model,
                            allowVerticalTiling = allowVerticalTiling,
                            maxSide = maxSide,
                            maxPixels = maxPixels,
                            key = key,
                            sKey = sKey,
                            startCacheGen = startCacheGen,
                            mediaAccess = mediaAccess,
                        )
                    ) {
                        is VulkanAttempt.Done -> return attempt.payload
                        VulkanAttempt.Abort, VulkanAttempt.Failed -> Unit
                    }
                }
                return null
            }
            if (!outFile.isFile || outFile.length() <= 0L) {
                updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
                return null
            }
            val decoded = ImageCache.decodePayloadForUpscaleFile(
                file = outFile,
                maxSide = maxOf(maxSide, 4096),
                maxPixels = maxOf(maxPixels, 16_000_000L),
                allowVerticalTiling = allowVerticalTiling,
            )
            if (!putCacheIfFresh(key, decoded, startCacheGen)) {
                clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
                return null
            }
            val finalStatus = if (downscaledFrom != null) {
                UpscalePageStatus.AppliedDownscaled(
                    origWidth = downscaledFrom.first,
                    origHeight = downscaledFrom.second,
                    targetWidth = dims.first,
                    targetHeight = dims.second,
                )
            } else {
                UpscalePageStatus.Applied
            }
            val sizeDesc = if (downscaledFrom != null) {
                "downscale=${downscaledFrom.first}x${downscaledFrom.second}->${dims.first}x${dims.second}->${report.width}x${report.height}"
            } else {
                "${dims.first}x${dims.second}->${report.width}x${report.height}"
            }
            AppLog.i(
                "Upscale",
                "model=${model.id} provider=${report.providerUsed} mode=file $sizeDesc elapsedMs=${report.elapsedMs}",
            )
            // CONSTRAINT: 先写入 perfTelemetry 再发射 pageStatus，确保下游预超分协程唤醒时能立刻读到最新样本。
            recordUpscalePerformance(
                model = model,
                elapsedMs = report.elapsedMs,
                usedGpu = LocalOcrClient.isGpuProviderLabel(report.providerUsed),
            )
            updateStatus(sKey, finalStatus, expectedCacheGen = startCacheGen)
            if (report.vramFallback) {
                reportVramFallback(model, report.availableVramMb, expectedCacheGen = startCacheGen)
            } else {
                clearVramFallback(model, expectedCacheGen = startCacheGen)
            }
            decoded
        } finally {
            runCatching { inFile.delete() }
            runCatching { outFile.delete() }
        }
    }

    private sealed interface VulkanAttempt {
        data class Done(val payload: PageBitmapPayload) : VulkanAttempt
        data object Abort : VulkanAttempt
        data object Failed : VulkanAttempt
    }

    private sealed interface DmlMemoryAttempt {
        data class Done(val payload: PageBitmapPayload) : DmlMemoryAttempt
        data object Abort : DmlMemoryAttempt
        data object FallbackToFile : DmlMemoryAttempt
        data object ExecutionFailed : DmlMemoryAttempt
    }

    private suspend fun prepareProVulkanInputFile(
        url: String,
        headers: Map<String, String>,
        mediaAccess: MediaAccess,
        tmpDir: File,
        token: String,
    ): PreparedUpscaleInput {
        val rawBytes = ImageCache.fetchRawBytesForUpscale(url, headers, mediaAccess) ?: return PreparedUpscaleInput.Unavailable
        if (rawBytes.size > MAX_AI_INPUT_ENCODED_BYTES) {
            return PreparedUpscaleInput.Unavailable
        }
        val headerDims = readEncodedHeaderDimensions(rawBytes)
        if (headerDims != null && !isValidUpscaleInputDims(headerDims.first, headerDims.second)) {
            return PreparedUpscaleInput.Unavailable
        }
        val prepared = runCatching {
            ImageCache.decodeSkiaImage(rawBytes).use { img ->
                val d = img.width to img.height
                if (!isValidUpscaleInputDims(d.first, d.second)) {
                    return@use null
                }
                val target = if (!shouldUpscaleImage(d.first, d.second)) {
                    computeForceDownscaleTarget(d.first, d.second)
                } else {
                    null
                }
                if (target != null) {
                    withDownscaledImage(img, target.first, target.second) { snap ->
                        val png = RealCuganVulkanRunner.encodeProNormalizedPng(snap) ?: return@use null
                        Triple(target, png, d)
                    }
                } else {
                    val png = RealCuganVulkanRunner.encodeProNormalizedPng(img) ?: return@use null
                    Triple(d, png, null)
                }
            }
        }.getOrNull() ?: return PreparedUpscaleInput.Unavailable
        val inFile = File(tmpDir, "vk_in_$token.png")
        try {
            inFile.writeBytes(prepared.second)
        } catch (t: Throwable) {
            runCatching { inFile.delete() }
            throw t
        }
        return PreparedUpscaleInput.Ready(prepared.first, inFile, prepared.third)
    }

    private suspend fun tryRunRealCuganVulkan(
        url: String,
        headers: Map<String, String>,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
        maxSide: Int,
        maxPixels: Long,
        key: String,
        sKey: String,
        startCacheGen: Long,
        mediaAccess: MediaAccess,
    ): VulkanAttempt {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "gamanga-upscale-tmp").apply { mkdirs() }
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val prepared = prepareProVulkanInputFile(url, headers, mediaAccess, tmpDir, token)
        val ready = when (prepared) {
            is PreparedUpscaleInput.Ready -> prepared
            PreparedUpscaleInput.Unavailable -> {
                updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
                return VulkanAttempt.Abort
            }
        }
        val inFile = ready.file
        val outFile = File(tmpDir, "vk_out_$token.png")
        return try {
            val inputMonochrome = ImageCache.peekTiles(
                url = url,
                headers = headers,
                maxSide = maxSide,
                maxPixels = maxPixels,
                allowVerticalTiling = allowVerticalTiling,
                mediaAccess = mediaAccess,
            )?.isMonochrome
            val isUma = LocalOcrClient.isIntegratedGpuDetected()
            val report = RealCuganVulkanRunner.upscaleImage(
                inputFile = inFile,
                outputFile = outFile,
                expectedInputDims = ready.dims,
                isIntegratedUma = isUma,
            ).getOrElse { err ->
                AppLog.w("Upscale", "NCNN-Vulkan 执行失败，终止本页超分：${err.message}")
                updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
                return VulkanAttempt.Failed
            }
            val decoded = RealCuganVulkanRunner.decodeProRestoredPayload(
                file = outFile,
                maxSide = maxOf(maxSide, 4096),
                maxPixels = maxOf(maxPixels, 16_000_000L),
                allowVerticalTiling = allowVerticalTiling,
            ) ?: throw IllegalStateException("Vulkan 输出图像读取失败")
            if (RealCuganVulkanRunner.detectUpscaleArtifactCorruption(inputMonochrome, decoded)) {
                RealCuganVulkanRunner.tripCircuitBreaker("检测到 Vulkan 输出花屏伪影")
                AppLog.w("Upscale", "NCNN-Vulkan 输出疑似花屏伪影，已在本会话熔断并终止本页超分")
                updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
                return VulkanAttempt.Failed
            }
            if (!putCacheIfFresh(key, decoded, startCacheGen)) {
                clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
                return VulkanAttempt.Abort
            }
            val downscaledFrom = ready.downscaledFrom
            val finalStatus = if (downscaledFrom != null) {
                UpscalePageStatus.AppliedDownscaled(
                    origWidth = downscaledFrom.first,
                    origHeight = downscaledFrom.second,
                    targetWidth = ready.dims.first,
                    targetHeight = ready.dims.second,
                )
            } else {
                UpscalePageStatus.Applied
            }
            val sizeDesc = if (downscaledFrom != null) {
                "downscale=${downscaledFrom.first}x${downscaledFrom.second}->${ready.dims.first}x${ready.dims.second}->${report.width}x${report.height}"
            } else {
                "${ready.dims.first}x${ready.dims.second}->${report.width}x${report.height}"
            }
            AppLog.i(
                "Upscale",
                "model=${model.id} provider=${report.providerUsed} $sizeDesc elapsedMs=${report.elapsedMs}",
            )
            // CONSTRAINT: 先写入 perfTelemetry 再发射 pageStatus，确保下游预超分协程唤醒时能立刻读到最新样本。
            recordUpscalePerformance(model = model, elapsedMs = report.elapsedMs, usedGpu = true)
            updateStatus(sKey, finalStatus, expectedCacheGen = startCacheGen)
            clearVramFallback(model, expectedCacheGen = startCacheGen)
            VulkanAttempt.Done(decoded)
        } catch (e: CancellationException) {
            clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
            throw e
        } catch (t: Exception) {
            AppLog.w("Upscale", "NCNN-Vulkan 结果解码失败，终止本页超分：${t.message}")
            updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
            VulkanAttempt.Failed
        } finally {
            runCatching { inFile.delete() }
            runCatching { outFile.delete() }
        }
    }

    private suspend fun runUpscalePipelineInMemory(
        url: String,
        headers: Map<String, String>,
        model: UpscaleModelId,
        gpuAcceleration: Boolean,
        allowVerticalTiling: Boolean,
        maxSide: Int,
        maxPixels: Long,
        key: String,
        sKey: String,
        startCacheGen: Long,
        isPrefetch: Boolean,
        promotedToForeground: AtomicBoolean,
        mediaAccess: MediaAccess,
        useWorkerShm: Boolean = false,
    ): DmlMemoryAttempt {
        val rawBytes = ImageCache.fetchRawBytesForUpscale(url, headers, mediaAccess, allowGrgb = true)
        if (rawBytes == null || rawBytes.isEmpty() || rawBytes.size > MAX_AI_INPUT_ENCODED_BYTES) {
            updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
            return DmlMemoryAttempt.Abort
        }
        val prepared = runCatching {
            val grgbDims = ImageCache.parseGrgbHeader(rawBytes)
            if (grgbDims != null && ImageCache.isCompleteGrgbFrame(rawBytes)) {
                if (!isValidUpscaleInputDims(grgbDims.first, grgbDims.second)) return@runCatching null
                val needsDown = !shouldUpscaleImage(grgbDims.first, grgbDims.second)
                val eff = if (needsDown) computeForceDownscaleTarget(grgbDims.first, grgbDims.second) ?: grgbDims else grgbDims
                Triple(rawBytes, needsDown, eff)
            } else if (detectWorkerImageExt(rawBytes) != null) {
                // CONSTRAINT: Read only the encoded header to check dimensions and safety budgets
                // before copying bytes across FFM/SHM or decoding full pixel buffers in Rust.
                val dims = readEncodedHeaderDimensions(rawBytes) ?: return@runCatching null
                if (!isValidUpscaleInputDims(dims.first, dims.second)) return@runCatching null
                val needsDown = !shouldUpscaleImage(dims.first, dims.second)
                val eff = if (needsDown) computeForceDownscaleTarget(dims.first, dims.second) ?: dims else dims
                Triple(rawBytes, needsDown, eff)
            } else {
                ImageCache.decodeSkiaImage(rawBytes).use { img ->
                    val rawDims = img.width to img.height
                    if (!isValidUpscaleInputDims(rawDims.first, rawDims.second)) return@use null
                    val shouldDownscale = !shouldUpscaleImage(img.width, img.height)
                    // CONSTRAINT: Pre-downscale oversized non-standard inputs (GRGB/JXL/BMP) before
                    // PNG encoding so full-resolution buffers are never re-encoded across FFM/SHM.
                    val (bytes, eff) = if (shouldDownscale) {
                        val target = computeForceDownscaleTarget(img.width, img.height)
                        if (target != null) {
                            (downscaleImageToPng(img, target.first, target.second) ?: return@use null) to target
                        } else {
                            (img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes } ?: return@use null) to rawDims
                        }
                    } else {
                        (img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes } ?: return@use null) to rawDims
                    }
                    Triple(bytes, false, eff)
                }
            }
        }.getOrNull() ?: run {
            updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
            return DmlMemoryAttempt.Abort
        }
        val (workerBytes, needsDownscale, effDims) = prepared
        return try {
            val modelFile = MangaUpscalePluginManager.resolveModelFile(model)
            val result = if (useWorkerShm) {
                // 宽/高各预留 4px 安全冗余防止浮点取整超容，严格限制 <= 192 MiB。
                val outW = (effDims.first.toLong() * 2L + 4L)
                val outH = (effDims.second.toLong() * 2L + 4L)
                val expectedOutBytes = (outW * outH * 4L).coerceIn(1L, 192L * 1024L * 1024L)
                LocalOcrClient.upscalePageShm(
                    imageBytes = workerBytes,
                    expectedOutBytes = expectedOutBytes,
                    modelFile = modelFile,
                    range255 = model.range255,
                    gpuAcceleration = gpuAcceleration,
                    maxInputLongSide = if (needsDownscale) FORCE_INPUT_MAX_LONG_SIDE else 0,
                    maxInputPixels = if (needsDownscale) FORCE_INPUT_MAX_PIXELS else 0L,
                    isPrefetch = isPrefetch,
                    promotedToForeground = promotedToForeground,
                    isUltraLight = model.isUltraLight,
                )
            } else {
                LocalOcrClient.upscalePageMem(
                    imageBytes = workerBytes,
                    modelFile = modelFile,
                    range255 = model.range255,
                    gpuAcceleration = gpuAcceleration,
                    maxInputLongSide = if (needsDownscale) FORCE_INPUT_MAX_LONG_SIDE else 0,
                    maxInputPixels = if (needsDownscale) FORCE_INPUT_MAX_PIXELS else 0L,
                    isPrefetch = isPrefetch,
                    promotedToForeground = promotedToForeground,
                    isUltraLight = model.isUltraLight,
                )
            }
            val report = result.getOrElse { err ->
                if (useWorkerShm && LocalOcrClient.isWorkerShmUnsupported()) {
                    return DmlMemoryAttempt.FallbackToFile
                }
                handleUpscaleError(err, model, sKey, startCacheGen)
                // CONSTRAINT: 显存/GPU 限流保护态严禁再回退拉起更重的外部 Vulkan 子进程，避免加剧 TDR 风险。
                return if (err is app.gamanga.desktop.core.translate.UpscaleGpuThrottledException) {
                    DmlMemoryAttempt.Abort
                } else {
                    DmlMemoryAttempt.ExecutionFailed
                }
            }
            val decoded = ImageCache.decodePayloadFromRawRgba(
                rgbaBytes = report.rgbaBytes,
                width = report.width,
                height = report.height,
                maxSide = maxOf(maxSide, 4096),
                maxPixels = maxOf(maxPixels, 16_000_000L),
                allowVerticalTiling = allowVerticalTiling,
            )
            if (!putCacheIfFresh(key, decoded, startCacheGen)) {
                clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
                return DmlMemoryAttempt.Abort
            }
            val downscaledFrom = report.downscaledFrom
            val finalStatus = if (downscaledFrom != null) {
                UpscalePageStatus.AppliedDownscaled(
                    origWidth = downscaledFrom.first,
                    origHeight = downscaledFrom.second,
                    targetWidth = report.inputWidth,
                    targetHeight = report.inputHeight,
                )
            } else {
                UpscalePageStatus.Applied
            }
            val sizeDesc = if (downscaledFrom != null) {
                "downscale=${downscaledFrom.first}x${downscaledFrom.second}->${report.inputWidth}x${report.inputHeight}->${report.width}x${report.height}"
            } else {
                "${report.inputWidth}x${report.inputHeight}->${report.width}x${report.height}"
            }
            val modeTag = if (useWorkerShm) "shm" else "mem"
            AppLog.i(
                "Upscale",
                "model=${model.id} provider=${report.providerUsed} mode=$modeTag $sizeDesc elapsedMs=${report.elapsedMs}",
            )
            // CONSTRAINT: 先写入 perfTelemetry 再发射 pageStatus，确保下游预超分协程唤醒时能立刻读到最新样本。
            recordUpscalePerformance(
                model = model,
                elapsedMs = report.elapsedMs,
                usedGpu = LocalOcrClient.isGpuProviderLabel(report.providerUsed),
            )
            updateStatus(sKey, finalStatus, expectedCacheGen = startCacheGen)
            if (report.vramFallback) {
                reportVramFallback(model, report.availableVramMb, expectedCacheGen = startCacheGen)
            } else {
                clearVramFallback(model, expectedCacheGen = startCacheGen)
            }
            DmlMemoryAttempt.Done(decoded)
        } catch (e: CancellationException) {
            clearProcessingStatus(sKey, expectedCacheGen = startCacheGen)
            throw e
        } catch (t: Throwable) {
            AppLog.w("Upscale", "超分处理异常 model=${model.id}: ${t.message}")
            updateStatus(sKey, UpscalePageStatus.Failed, expectedCacheGen = startCacheGen)
            DmlMemoryAttempt.ExecutionFailed
        }
    }

    private const val MAX_AI_INPUT_ENCODED_BYTES = 64 * 1024 * 1024
    private const val MAX_AI_INPUT_DECODE_DIM = 16_384
    private const val MAX_AI_INPUT_DECODE_PIXELS = 64_000_000L

    internal fun isWithinAiDecodeBudget(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (width > MAX_AI_INPUT_DECODE_DIM || height > MAX_AI_INPUT_DECODE_DIM) return false
        return width.toLong() * height.toLong() <= MAX_AI_INPUT_DECODE_PIXELS
    }

    private fun readEncodedHeaderDimensions(bytes: ByteArray): Pair<Int, Int>? = runCatching {
        org.jetbrains.skia.Data.makeFromBytes(bytes).use { data ->
            org.jetbrains.skia.Codec.makeFromData(data).use { codec ->
                val info = codec.imageInfo
                info.width to info.height
            }
        }
    }.getOrNull()

    private fun detectWorkerImageExt(bytes: ByteArray): String? {
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) return "jpg"
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) return "png"
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) return "webp"
        return null
    }
}
