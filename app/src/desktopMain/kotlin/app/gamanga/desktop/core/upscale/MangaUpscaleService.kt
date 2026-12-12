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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 漫画页 2× AI 超分辨率调度与有界内存 LRU 缓存。
 *
 * CONSTRAINT: 仅在阅读器前台页稳定显示后异步触发，快滑离开视口即取消排队不占用 GPU；
 * 已高清的大图自动跳过，结果存入独立 96 MB LRU 缓存池，阅读器关闭或卸载模型时立即释放。
 */
object MangaUpscaleService {

    private const val MAX_CACHE_BYTES = 48L * 1024 * 1024
    private const val NATIVE_RECLAIM_THRESHOLD = 48L * 1024 * 1024
    private const val MAX_INPUT_SHORT_SIDE = 1400
    private const val MAX_NORMAL_PIXELS = 3_200_000L
    private const val MAX_WEBTOON_PIXELS = 6_000_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, PageBitmapPayload>(16, 0.75f, true) {}
    private var cachedBytes = 0L
    private var evictedSinceGc = 0L
    private var lastTempPruneAt = 0L

    private class Flight(val job: Deferred<PageBitmapPayload?>, var waiters: Int = 0)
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

    private fun cacheKey(url: String, model: UpscaleModelId, allowVerticalTiling: Boolean): String =
        "$url|m=${model.id}|t=${if (allowVerticalTiling) 1 else 0}"

    internal fun peek(
        url: String?,
        model: UpscaleModelId,
        allowVerticalTiling: Boolean,
    ): PageBitmapPayload? {
        if (url.isNullOrBlank()) return null
        val key = cacheKey(url, model, allowVerticalTiling)
        return synchronized(cacheLock) { cache[key] }
    }

    fun clearCache() {
        val hadEntries = synchronized(cacheLock) {
            val nonEmpty = cache.isNotEmpty()
            cache.clear()
            cachedBytes = 0L
            evictedSinceGc = 0L
            nonEmpty
        }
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
    ): PageBitmapPayload? {
        if (!MangaUpscalePluginManager.isModelReady(model)) return null
        val key = cacheKey(url, model, allowVerticalTiling)
        synchronized(cacheLock) { cache[key] }?.let { return it }

        val flight = synchronized(inFlight) {
            val active = inFlight[key] ?: Flight(
                scope.async(start = CoroutineStart.LAZY) {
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

    /**
     * 读取原图、检测尺寸并写入临时输入文件后立即释放 ByteArray 引用，
     * 避免原图字节数组在 Rust 推理挂起期间常驻 JVM 堆。
     */
    private suspend fun prepareInputFile(
        url: String,
        headers: Map<String, String>,
        tmpDir: File,
        token: String,
    ): Pair<Pair<Int, Int>, File>? {
        val rawBytes = ImageCache.fetchRawBytesForUpscale(url, headers) ?: return null
        val (dims, workerBytes, workerExt) = runCatching {
            org.jetbrains.skia.Image.makeFromEncoded(rawBytes).use { img ->
                val d = img.width to img.height
                val detected = detectWorkerImageExt(rawBytes)
                if (detected != null) {
                    Triple(d, rawBytes, detected)
                } else {
                    val png = img.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
                        ?: return@use null
                    Triple(d, png, "png")
                }
            }
        }.getOrNull() ?: return null
        if (!shouldUpscaleImage(dims.first, dims.second)) {
            return null
        }
        val inFile = File(tmpDir, "in_$token.$workerExt")
        inFile.writeBytes(workerBytes)
        return dims to inFile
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
    ): PageBitmapPayload? = withContext(Dispatchers.IO) {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "gamanga-upscale-tmp").apply { mkdirs() }
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val (dims, inFile) = prepareInputFile(url, headers, tmpDir, token) ?: return@withContext null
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
                return@withContext null
            }
            if (!outFile.isFile || outFile.length() <= 0L) return@withContext null
            val outBytes = outFile.readBytes()
            val decoded = ImageCache.decodePayloadForUpscale(
                bytes = outBytes,
                maxSide = maxOf(maxSide, 4096),
                maxPixels = maxOf(maxPixels, 16_000_000L),
                allowVerticalTiling = allowVerticalTiling,
            )
            putCache(key, decoded)
            AppLog.i(
                "Upscale",
                "model=${model.id} provider=${report.providerUsed} ${dims.first}x${dims.second}->${report.width}x${report.height} elapsedMs=${report.elapsedMs}",
            )
            decoded
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            AppLog.w("Upscale", "超分处理异常 model=${model.id}: ${t.message}")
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
