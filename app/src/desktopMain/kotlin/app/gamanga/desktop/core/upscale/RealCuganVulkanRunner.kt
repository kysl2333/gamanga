package app.gamanga.desktop.core.upscale

import androidx.compose.ui.graphics.asSkiaBitmap
import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.ui.PageBitmapPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class VulkanUpscaleReport(
    val width: Int,
    val height: Int,
    val elapsedMs: Long,
    val providerUsed: String = "NCNN-Vulkan",
)

/**
 * Real-CUGAN 2× 高精度超分 NCNN + Vulkan 引擎调度器。
 *
 * CONSTRAINT:
 * - 启动子进程时注入 `VK_LOADER_LAYERS_DISABLE=all`，隔离系统内损坏的第三方覆层
 *   （如 Overwolf / 旧版录屏工具的无效 JSON），防止 Vulkan Loader 初始化失败。
 * - 20220728 版 `realcugan-ncnn-vulkan.exe` 未实现官方 `models-pro` 的 `[0.15, 0.85]` 动态范围映射，
 *   直接输入高对比黑白二值漫画会触发 GPU FP16 溢出花屏；调用前后必须经 `PRO_FORWARD_LUT` / `PRO_INVERSE_LUT`
 *   执行精确线性映射并统一输出标准 RGBA PNG（同时规避 WIC 对 1-bit/索引色/16-bit PNG 的解码异常）。
 * - 任一环节失败或输出尺寸校验不通过即熔断本会话 Vulkan 通道，终止本页超分并保持原图显示。
 */
object RealCuganVulkanRunner {

    private const val DIR_NAME = "ncnn-vulkan"
    private const val EXE_NAME = "realcugan-ncnn-vulkan.exe"
    private const val MODEL_SUBDIR = "models-pro"
    private const val MODEL_PARAM = "up2x-conservative.param"
    private const val MODEL_BIN = "up2x-conservative.bin"
    private const val UMA_TILE_SIZE = 200
    private const val PROCESS_TIMEOUT_SECS = 45L
    private const val MAX_STDERR_CHARS = 2048

    // 官方 Real-CUGAN Pro 模型输入/输出范围 [0.15, 0.85] × 255 = [38.25, 216.75]
    internal const val PRO_RANGE_MIN = 38
    internal const val PRO_RANGE_SPAN = 179
    internal val PRO_FORWARD_LUT = ByteArray(256) { v ->
        (PRO_RANGE_MIN + (v * PRO_RANGE_SPAN + 127) / 255).toByte()
    }
    internal val PRO_INVERSE_LUT = ByteArray(256) { v ->
        (((v - PRO_RANGE_MIN) * 255 + PRO_RANGE_SPAN / 2) / PRO_RANGE_SPAN).coerceIn(0, 255).toByte()
    }

    private val vulkanMutex = Mutex()
    private val disabledReason = AtomicReference<String?>(null)

    fun bundleDir(upscaleDir: File = PluginPaths.upscaleDir()): File = File(upscaleDir, DIR_NAME)

    fun executableFile(upscaleDir: File = PluginPaths.upscaleDir()): File = File(bundleDir(upscaleDir), EXE_NAME)

    fun modelDir(upscaleDir: File = PluginPaths.upscaleDir()): File = File(bundleDir(upscaleDir), MODEL_SUBDIR)

    fun isInstalled(upscaleDir: File = PluginPaths.upscaleDir()): Boolean {
        val exe = executableFile(upscaleDir)
        val mDir = modelDir(upscaleDir)
        val param = File(mDir, MODEL_PARAM)
        val bin = File(mDir, MODEL_BIN)
        return exe.isFile && exe.length() > 0L &&
            param.isFile && param.length() > 0L &&
            bin.isFile && bin.length() > 0L
    }

    fun installedBytes(upscaleDir: File = PluginPaths.upscaleDir()): Long {
        val dir = bundleDir(upscaleDir)
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    internal fun remapRgbaBytesInPlace(rgba: ByteArray, lut: ByteArray) {
        var i = 0
        val end = rgba.size - 3
        while (i <= end) {
            rgba[i] = lut[rgba[i].toInt() and 0xFF]
            rgba[i + 1] = lut[rgba[i + 1].toInt() and 0xFF]
            rgba[i + 2] = lut[rgba[i + 2].toInt() and 0xFF]
            i += 4
        }
    }

    private fun readRgbaUnpremul(img: org.jetbrains.skia.Image): Triple<org.jetbrains.skia.ImageInfo, ByteArray, Int>? {
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0) return null
        val rowBytes = Math.multiplyExact(w, 4)
        val info = org.jetbrains.skia.ImageInfo(
            w,
            h,
            org.jetbrains.skia.ColorType.RGBA_8888,
            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
        )
        val rgba = org.jetbrains.skia.Bitmap().use { bmp ->
            bmp.allocPixels(info)
            if (!img.readPixels(bmp, 0, 0)) return null
            bmp.readPixels(info, rowBytes, 0, 0)
        } ?: return null
        return Triple(info, rgba, rowBytes)
    }

    /** 将任意 Skia Image 转为标准 RGBA_8888 并执行 Real-CUGAN Pro `[0.15, 0.85]` 正向范围映射后编码为 PNG。 */
    internal fun encodeProNormalizedPng(img: org.jetbrains.skia.Image): ByteArray? = runCatching {
        val (info, rgba, rowBytes) = readRgbaUnpremul(img) ?: return@runCatching null
        remapRgbaBytesInPlace(rgba, PRO_FORWARD_LUT)
        org.jetbrains.skia.Image.makeRaster(info, rgba, rowBytes).use { normalized ->
            normalized.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.use { it.bytes }
        }
    }.getOrNull()

    /** 读取 Vulkan 输出 PNG 并按 `[0.15, 0.85]` 反向映射还原至完整 `[0, 255]` 动态范围，直接构造不可变 Skia 载荷。 */
    internal fun decodeProRestoredPayload(
        file: File,
        maxSide: Int,
        maxPixels: Long,
        allowVerticalTiling: Boolean,
    ): PageBitmapPayload? = runCatching {
        val encoded = file.readBytes()
        org.jetbrains.skia.Image.makeFromEncoded(encoded).use { img ->
            val (info, rgba, rowBytes) = readRgbaUnpremul(img) ?: return@use null
            remapRgbaBytesInPlace(rgba, PRO_INVERSE_LUT)
            org.jetbrains.skia.Bitmap().use { bmp ->
                bmp.allocPixels(info)
                bmp.installPixels(info, rgba, rowBytes)
                bmp.setImmutable()
                org.jetbrains.skia.Image.makeFromBitmap(bmp).use { restored ->
                    app.gamanga.desktop.ui.ImageCache.decodeSkiaImageToPayload(
                        restored,
                        maxSide = maxSide,
                        maxPixels = maxPixels,
                        allowVerticalTiling = allowVerticalTiling,
                    )
                }
            }
        }
    }.getOrNull()

    internal fun resolveTileSize(isIntegratedUma: Boolean): Int =
        if (isIntegratedUma) UMA_TILE_SIZE else 0

    internal fun isCircuitBroken(): Boolean = disabledReason.get() != null

    internal fun tripCircuitBreaker(reason: String) {
        if (disabledReason.compareAndSet(null, reason)) {
            AppLog.w("Upscale", "NCNN-Vulkan 已在本会话熔断：$reason")
        }
    }

    internal fun resetCircuitBreakerForTest() {
        disabledReason.set(null)
    }

    // CONSTRAINT: 基于 D3D12_FEATURE_ARCHITECTURE1.UMA 硬件真值与运行期熔断状态决策，
    // 严禁维护显卡型号正则名单；UMA 核显统一走 DirectML 异步计算队列 FP16 防 Vulkan 异常。
    fun isAdapterVulkanEligible(
        isIntegratedUma: Boolean = LocalOcrClient.cachedIntegratedGpuDetected(),
    ): Boolean = disabledReason.get() == null && !isIntegratedUma

    /**
     * 低开销（< 0.05ms）8×8 网格伪影检测：捕获 Vulkan FP16/subgroup 溢出导致的
     * 黑白页高饱和洋红/青绿爆发或全图 2×2 棋盘花屏，防止坏帧落入缓存与屏幕。
     */
    internal fun detectUpscaleArtifactCorruption(
        inputMonochrome: Boolean?,
        output: app.gamanga.desktop.ui.PageBitmapPayload,
    ): Boolean {
        val tiles = output.tiles
        if (tiles.isEmpty()) return false
        val sampleIndices = when (tiles.size) {
            1 -> intArrayOf(0)
            2 -> intArrayOf(0, 1)
            else -> intArrayOf(0, tiles.size / 2, tiles.lastIndex)
        }
        var sampled = 0
        var extremeChroma = 0
        var checkerboard = 0
        fun channelDiff(r0: Int, g0: Int, b0: Int, argb: Int): Int = maxOf(
            kotlin.math.abs(r0 - ((argb ushr 16) and 0xFF)),
            maxOf(
                kotlin.math.abs(g0 - ((argb ushr 8) and 0xFF)),
                kotlin.math.abs(b0 - (argb and 0xFF)),
            ),
        )
        for (ti in sampleIndices) {
            val bmp = tiles[ti].asSkiaBitmap()
            val w = bmp.width
            val h = bmp.height
            if (w < 6 || h < 6) continue
            val cols = minOf(8, w - 2)
            val rows = minOf(8, h - 2)
            for (ry in 0 until rows) {
                val y = ((ry + 0.5f) * (h - 2) / rows).toInt().coerceIn(0, h - 3)
                for (rx in 0 until cols) {
                    val x = ((rx + 0.5f) * (w - 2) / cols).toInt().coerceIn(0, w - 3)
                    val c00 = bmp.getColor(x, y)
                    val r00 = (c00 ushr 16) and 0xFF
                    val g00 = (c00 ushr 8) and 0xFF
                    val b00 = c00 and 0xFF
                    val chroma = maxOf(r00, maxOf(g00, b00)) - minOf(r00, minOf(g00, b00))
                    val magentaOrGreenSpike = chroma > 95 && ((r00 > 180 && b00 > 180 && g00 < 90) || (g00 > 180 && r00 < 100))
                    if (magentaOrGreenSpike) extremeChroma++
                    if (chroma > 80) {
                        val d1 = maxOf(
                            channelDiff(r00, g00, b00, bmp.getColor(x + 1, y)),
                            channelDiff(r00, g00, b00, bmp.getColor(x, y + 1)),
                        )
                        val d2 = minOf(
                            channelDiff(r00, g00, b00, bmp.getColor(x + 2, y)),
                            channelDiff(r00, g00, b00, bmp.getColor(x, y + 2)),
                        )
                        // CONSTRAINT: 校验 1px 邻点大反差且 2px 邻点近似复原的真实 2×2 棋盘交替特征，避免误熔断高饱和彩漫。
                        if (d1 > 110 && d2 < 70) checkerboard++
                    }
                    sampled++
                }
            }
        }
        if (sampled == 0) return false
        if (checkerboard * 100 >= sampled * 25) return true
        return inputMonochrome == true &&
            (extremeChroma * 100 >= sampled * 25 || checkerboard * 100 >= sampled * 12)
    }

    fun isReadyAndAllowed(
        upscaleDir: File = PluginPaths.upscaleDir(),
        isIntegratedUma: Boolean = LocalOcrClient.cachedIntegratedGpuDetected(),
    ): Boolean = isAdapterVulkanEligible(isIntegratedUma) && isInstalled(upscaleDir)

    /**
     * 在 Vulkan 进程互斥锁内将已完成校验与解压的暂存目录原子替换到 `ncnn-vulkan/`。
     */
    internal suspend fun installExtractedFiles(
        upscaleDir: File = PluginPaths.upscaleDir(),
        stagingDir: File,
    ) = withContext(Dispatchers.IO) {
        vulkanMutex.withLock {
            val targetDir = bundleDir(upscaleDir)
            val backupDir = File(upscaleDir, "${DIR_NAME}.old")
            if (backupDir.exists() && !backupDir.deleteRecursively() && backupDir.exists()) {
                throw IllegalStateException("残留的旧版 Vulkan 备份目录仍被占用，无法安全替换")
            }
            val hadExisting = targetDir.exists()
            if (hadExisting) {
                if (!targetDir.renameTo(backupDir)) {
                    if (!targetDir.deleteRecursively() && targetDir.exists()) {
                        throw IllegalStateException("旧版 Vulkan 套件文件仍被占用，无法替换")
                    }
                }
            }
            val moved = stagingDir.renameTo(targetDir)
            if (!moved) {
                try {
                    stagingDir.copyRecursively(targetDir, overwrite = true)
                    stagingDir.deleteRecursively()
                } catch (t: Throwable) {
                    runCatching { targetDir.deleteRecursively() }
                    if (backupDir.exists()) runCatching { backupDir.renameTo(targetDir) }
                    throw t
                }
            }
            if (backupDir.exists()) app.gamanga.desktop.core.SafeFileOps.deleteDirQuietlyWithRetry(backupDir)
        }
    }

    /** 卸载 `plugins/upscale/ncnn-vulkan/` 套件并释放磁盘空间。 */
    suspend fun uninstall(upscaleDir: File = PluginPaths.upscaleDir()): Result<Long> = withContext(Dispatchers.IO) {
        vulkanMutex.withLock {
            val dir = bundleDir(upscaleDir)
            val oldDir = File(upscaleDir, "${DIR_NAME}.old")
            if (!dir.exists() && !oldDir.exists()) return@withLock Result.success(0L)
            val freed = installedBytes(upscaleDir)
            val oldOk = app.gamanga.desktop.core.SafeFileOps.deleteDirQuietlyWithRetry(oldDir)
            val deleted = app.gamanga.desktop.core.SafeFileOps.deleteDirQuietlyWithRetry(dir)
            if (!deleted && dir.exists()) {
                Result.failure(IllegalStateException("Vulkan 套件文件仍被占用，未能完全移除"))
            } else if (!oldOk && oldDir.exists()) {
                Result.failure(IllegalStateException("旧版 Vulkan 备份目录仍被占用，未能完全移除"))
            } else {
                Result.success(freed)
            }
        }
    }

    internal suspend fun upscaleImage(
        inputFile: File,
        outputFile: File,
        expectedInputDims: Pair<Int, Int>,
        isIntegratedUma: Boolean,
        upscaleDir: File = PluginPaths.upscaleDir(),
    ): Result<VulkanUpscaleReport> = withContext(Dispatchers.IO) {
        val exe = executableFile(upscaleDir)
        val mDir = modelDir(upscaleDir)
        val tileSize = resolveTileSize(isIntegratedUma)
        val cmd = listOf(
            exe.absolutePath,
            "-i", inputFile.absolutePath,
            "-o", outputFile.absolutePath,
            "-s", "2",
            "-n", "-1",
            "-m", mDir.absolutePath,
            "-c", "3",
            "-t", tileSize.toString(),
            "-j", "1:2:2",
            "-f", "png",
        )
        vulkanMutex.withLock {
            // CONSTRAINT: 在互斥锁内复核安装状态，避免与并发卸载竞态误触发会话级熔断。
            if (!isInstalled(upscaleDir)) {
                return@withLock Result.failure(IllegalStateException("NCNN-Vulkan 组件未安装"))
            }
            val startNs = System.nanoTime()
            val pb = ProcessBuilder(cmd)
                .directory(exe.parentFile)
                .redirectErrorStream(true)
            pb.environment()["VK_LOADER_LAYERS_DISABLE"] = "all"
            val proc = try {
                pb.start()
            } catch (e: Throwable) {
                tripCircuitBreaker("启动失败: ${e.message}")
                return@withLock Result.failure(e)
            }
            val outputTail = StringBuffer()
            val readerThread = Thread({
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val buf = CharArray(512)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            outputTail.append(buf, 0, n)
                            if (outputTail.length > MAX_STDERR_CHARS) {
                                outputTail.delete(0, outputTail.length - MAX_STDERR_CHARS)
                            }
                        }
                    }
                }
            }, "gamanga-vulkan-drain").apply { isDaemon = true; start() }

            try {
                // CONSTRAINT: runInterruptible 让协程取消（如快速翻页）立即中断 waitFor 并强杀子进程释放锁与 GPU。
                val finished = runInterruptible(Dispatchers.IO) {
                    proc.waitFor(PROCESS_TIMEOUT_SECS, TimeUnit.SECONDS)
                }
                if (!finished) {
                    proc.destroyForcibly()
                    tripCircuitBreaker("执行超时（>${PROCESS_TIMEOUT_SECS}s）")
                    return@withLock Result.failure(IllegalStateException("NCNN-Vulkan 超分超时"))
                }
                readerThread.join(500L)
                val exitCode = proc.exitValue()
                if (exitCode != 0) {
                    val tail = outputTail.toString().trim().takeLast(240)
                    tripCircuitBreaker("退出码 $exitCode: $tail")
                    return@withLock Result.failure(IllegalStateException("NCNN-Vulkan 退出码 $exitCode"))
                }
                if (!outputFile.isFile || outputFile.length() <= 0L) {
                    tripCircuitBreaker("输出文件缺失或为空")
                    return@withLock Result.failure(IllegalStateException("NCNN-Vulkan 未生成有效输出"))
                }
                val outDims = readPngDimensions(outputFile)
                val expectedW = expectedInputDims.first * 2
                val expectedH = expectedInputDims.second * 2
                if (outDims == null || outDims.first != expectedW || outDims.second != expectedH) {
                    tripCircuitBreaker("输出尺寸异常 expected=${expectedW}x${expectedH}, actual=$outDims")
                    return@withLock Result.failure(IllegalStateException("NCNN-Vulkan 输出尺寸校验失败"))
                }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                Result.success(
                    VulkanUpscaleReport(
                        width = outDims.first,
                        height = outDims.second,
                        elapsedMs = elapsedMs,
                    ),
                )
            } catch (e: CancellationException) {
                if (proc.isAlive) proc.destroyForcibly()
                throw e
            } catch (e: Throwable) {
                if (proc.isAlive) proc.destroyForcibly()
                tripCircuitBreaker("执行异常: ${e.message}")
                Result.failure(e)
            } finally {
                if (proc.isAlive) {
                    proc.destroyForcibly()
                    runCatching { proc.waitFor(2, TimeUnit.SECONDS) }
                }
            }
        }
    }

    // CONSTRAINT: 仅读 PNG 文件头前 24 字节解析 IHDR 宽高，避免把 8-25 MB 的 2× PNG 整张读入堆内存。
    private fun readPngDimensions(file: File): Pair<Int, Int>? = runCatching {
        val header = ByteArray(24)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 24) return@runCatching null
        val pngSig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in pngSig.indices) {
            if (header[i] != pngSig[i]) return@runCatching null
        }
        if (header[12] != 'I'.code.toByte() || header[13] != 'H'.code.toByte() ||
            header[14] != 'D'.code.toByte() || header[15] != 'R'.code.toByte()
        ) {
            return@runCatching null
        }
        fun u32be(off: Int): Int =
            ((header[off].toInt() and 0xFF) shl 24) or
                ((header[off + 1].toInt() and 0xFF) shl 16) or
                ((header[off + 2].toInt() and 0xFF) shl 8) or
                (header[off + 3].toInt() and 0xFF)
        val w = u32be(16)
        val h = u32be(20)
        if (w > 0 && h > 0) w to h else null
    }.getOrNull()
}
