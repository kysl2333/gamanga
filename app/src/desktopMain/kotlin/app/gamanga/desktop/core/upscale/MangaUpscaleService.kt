package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.model.DECODE_MAX_PIXELS
import app.gamanga.desktop.model.DECODE_MAX_SIDE
import app.gamanga.desktop.ui.ImageCache
import app.gamanga.desktop.ui.PageBitmapPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

sealed interface UpscalePageStatus {
    data object Processing : UpscalePageStatus
    data object Applied : UpscalePageStatus
    data class SkippedHd(val width: Int, val height: Int) : UpscalePageStatus
    data object Failed : UpscalePageStatus
}

/**
 * 漫画页 2× AI 超分辨率调度与有界内存 LRU 缓存。
 *
 * CONSTRAINT: 仅在阅读器前台页稳定显示后异步触发，快滑离开视口即取消排队不占用 GPU；
 * 已高清的大图自动跳过，结果存入独立 96 MB LRU 缓存池，阅读器关闭或卸载模型时立即释放。
 */
object MangaUpscaleService {

    private const val MAX_CACHE_BYTES = 96L * 1024 * 1024
    private const val NATIVE_RECLAIM_THRESHOLD = 48L * 1024 * 1024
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

    private class Flight(val model: UpscaleModelId, val job: Deferred<PageBitmapPayload?>, var waiters: Int = 0)
    private val inFlight = HashMap<String, Flight>()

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
        val scale = minOf(scaleBySide, scaleByPixels).coerceIn(0.1, 1.0)
        val tw = (width * scale).toInt().coerceAtLeast(64)
        val th = (height * scale).toInt().coerceAtLeast(64)
        return tw to th
    }

    private fun cacheKey(
        url: String,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
        forceUpscale: Boolean = false,
    ): String = "$url|m=${model.id}|t=${if (allowVerticalTiling) 1 else 0}|f=${if (forceUpscale) 1 else 0}"

    internal fun peek(
        url: String?,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
        forceUpscale: Boolean = false,
    ): PageBitmapPayload? {
        if (url.isNullOrBlank()) return null
        val key = cacheKey(url, model, allowVerticalTiling, forceUpscale)
        return synchronized(cacheLock) { cache[key] }
    }

    internal fun statusKey(url: String, model: UpscaleModelId): String = "$url|m=${model.id}"

    private fun updateStatus(url: String, model: UpscaleModelId, status: UpscalePageStatus) {
        val k = statusKey(url, model)
        _pageStatus.update { cur ->
            val trimmed = if (cur.size >= 128) cur.entries.drop(cur.size - 96).associate { it.toPair() } else cur
            trimmed + (k to status)
        }
    }

    /** 切换超分模型或关闭超分时，取消其他模型的排队中任务，确保当前页立即响应新选择。 */
    fun cancelOtherModels(keepModel: UpscaleModelId?) {
        val toCancel = synchronized(inFlight) {
            val matches = inFlight.entries.filter { it.value.model != keepModel }
            matches.forEach { inFlight.remove(it.key) }
            matches.map { it.value.job }
        }
        toCancel.forEach { it.cancel() }
        if (keepModel == null) {
            _pageStatus.value = emptyMap()
        } else {
            val suffix = "|m=${keepModel.id}"
            _pageStatus.update { cur -> cur.filterKeys { it.endsWith(suffix) } }
        }
    }

    fun clearCache() {
        val hadEntries = synchronized(cacheLock) {
            val nonEmpty = cache.isNotEmpty()
            cache.clear()
            cachedBytes = 0L
            evictedSinceGc = 0L
            nonEmpty
        }
        _pageStatus.value = emptyMap()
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

    private fun putCache(key: String, payload: PageBitmapPayload) {
        val incoming = payload.totalBytes
        if (incoming > MAX_CACHE_BYTES) return
        val shouldReclaim = synchronized(cacheLock) {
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
        forceUpscale: Boolean = false,
    ): PageBitmapPayload? {
        if (!MangaUpscalePluginManager.isModelReady(model)) return null
        val key = cacheKey(url, model, allowVerticalTiling, forceUpscale)
        synchronized(cacheLock) { cache[key] }?.let { return it }

        val flight = synchronized(inFlight) {
            val active = inFlight[key] ?: Flight(
                model = model,
                job = scope.async(start = CoroutineStart.LAZY) {
                    runUpscalePipeline(
                        url = url,
                        headers = headers,
                        model = model,
                        gpuAcceleration = gpuAcceleration && model.directMlCompatible,
                        allowVerticalTiling = allowVerticalTiling,
                        maxSide = maxSide,
                        maxPixels = maxPixels,
                        key = key,
                        isPrefetch = isPrefetch,
                        forceUpscale = forceUpscale,
                    )
                },
            ).also { created ->
                inFlight[key] = created
                created.job.invokeOnCompletion {
                    synchronized(inFlight) { if (inFlight[key] === created) inFlight.remove(key) }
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
        data class Ready(val dims: Pair<Int, Int>, val file: File) : PreparedUpscaleInput
        data class SkippedHd(val width: Int, val height: Int) : PreparedUpscaleInput
        data object Unavailable : PreparedUpscaleInput
    }

    /**
     * 读取原图、检测尺寸并写入临时输入文件后立即释放 ByteArray 引用，
     * 避免原图字节数组在 Rust 推理挂起期间常驻 JVM 堆。
     */
    private suspend fun prepareInputFile(
        url: String,
        headers: Map<String, String>,
        tmpDir: File,
        token: String,
        forceUpscale: Boolean,
    ): PreparedUpscaleInput {
        val rawBytes = ImageCache.fetchRawBytesForUpscale(url, headers) ?: return PreparedUpscaleInput.Unavailable
        val (dims, workerBytes, workerExt, skippedHd) = runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(rawBytes).use { img ->
                val d = img.width to img.height
                if (!shouldUpscaleImage(d.first, d.second)) {
                    if (!forceUpscale) {
                        return@use Quad(d, ByteArray(0), "", true)
                    }
                    // 强行超分高分辨率糊图：先按安全上限做高质量降采样，再 2× AI 锐化重建，避免 8K 爆内存/TDR
                    val target = computeForceDownscaleTarget(d.first, d.second)
                    if (target != null) {
                        val resized = downscaleImageToPng(img, target.first, target.second)
                            ?: return@use null
                        return@use Quad(target, resized, "png", false)
                    }
                }
                val detected = detectWorkerImageExt(rawBytes)
                if (detected != null) {
                    Quad(d, rawBytes, detected, false)
                } else {
                    val png = img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                        ?: return@use null
                    Quad(d, png, "png", false)
                }
            }
        }.getOrNull() ?: return PreparedUpscaleInput.Unavailable
        if (skippedHd) {
            return PreparedUpscaleInput.SkippedHd(dims.first, dims.second)
        }
        val inFile = File(tmpDir, "in_$token.$workerExt")
        inFile.writeBytes(workerBytes)
        return PreparedUpscaleInput.Ready(dims, inFile)
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun downscaleImageToPng(img: org.jetbrains.skia.Image, targetW: Int, targetH: Int): ByteArray? {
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
            surface.makeImageSnapshot().use { snap ->
                snap.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
            }
        }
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
        isPrefetch: Boolean,
        forceUpscale: Boolean,
    ): PageBitmapPayload? = withContext(Dispatchers.IO) {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "gamanga-upscale-tmp").apply { mkdirs() }
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        updateStatus(url, model, UpscalePageStatus.Processing)
        val prepared = prepareInputFile(url, headers, tmpDir, token, forceUpscale)
        val (dims, inFile) = when (prepared) {
            is PreparedUpscaleInput.Ready -> prepared.dims to prepared.file
            is PreparedUpscaleInput.SkippedHd -> {
                updateStatus(url, model, UpscalePageStatus.SkippedHd(prepared.width, prepared.height))
                AppLog.i("Upscale", "已高清自动跳过 model=${model.id} ${prepared.width}x${prepared.height}")
                return@withContext null
            }
            PreparedUpscaleInput.Unavailable -> {
                updateStatus(url, model, UpscalePageStatus.Failed)
                return@withContext null
            }
        }
        val outFile = File(tmpDir, "out_$token.png")
        try {
            val modelFile = MangaUpscalePluginManager.resolveModelFile(model)
            val result = LocalOcrClient.upscalePage(
                imageFile = inFile,
                outputFile = outFile,
                modelFile = modelFile,
                range255 = model.range255,
                gpuAcceleration = gpuAcceleration,
                isPrefetch = isPrefetch,
            )
            val report = result.getOrElse { err ->
                AppLog.w("Upscale", "超分推理失败 model=${model.id}: ${err.message}")
                updateStatus(url, model, UpscalePageStatus.Failed)
                return@withContext null
            }
            if (!outFile.isFile || outFile.length() <= 0L) {
                updateStatus(url, model, UpscalePageStatus.Failed)
                return@withContext null
            }
            val outBytes = outFile.readBytes()
            val decoded = ImageCache.decodePayloadForUpscale(
                bytes = outBytes,
                maxSide = maxOf(maxSide, 4096),
                maxPixels = maxOf(maxPixels, 16_000_000L),
                allowVerticalTiling = allowVerticalTiling,
            )
            putCache(key, decoded)
            updateStatus(url, model, UpscalePageStatus.Applied)
            AppLog.i(
                "Upscale",
                "model=${model.id} provider=${report.providerUsed} ${dims.first}x${dims.second}->${report.width}x${report.height} elapsedMs=${report.elapsedMs}",
            )
            decoded
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w("Upscale", "超分处理异常 model=${model.id}: ${t.message}")
            updateStatus(url, model, UpscalePageStatus.Failed)
            null
        } finally {
            runCatching { inFile.delete() }
            runCatching { outFile.delete() }
        }
    }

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
