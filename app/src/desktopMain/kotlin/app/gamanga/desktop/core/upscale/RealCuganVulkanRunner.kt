package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.Win32FfmInterop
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
 * - 20220728 版 `realcugan-ncnn-vulkan.exe` 在 NVIDIA RTX 50 系（Blackwell）上缺少
 *   `VK_EXT_robustness2` 处理，可能退出码 0 却输出坏帧，检测到 50 系时直接跳过并走 DirectML。
 * - 任一环节失败或输出尺寸校验不通过即熔断本会话 Vulkan 通道，交由调用方无缝回退 DirectML。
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

    // CONSTRAINT: 匹配 RTX 5050–5090 消费级 Blackwell 型号与 Blackwell 标识，避免误伤 RTX 5000 Ada 工作站卡。
    private val BLACKWELL_50_REGEX = Regex("""\brtx\s*50[5-9]0\b|\bblackwell\b""", RegexOption.IGNORE_CASE)
    // CONSTRAINT: 20220728 版 realcugan-ncnn-vulkan.exe 在现代 AMD 核显 Vulkan 驱动下会触发
    // 0xC0000005 访问违例，跳过后直走进程内零拷贝 DirectML 独立 Async Compute 队列。
    private val AMD_DISCRETE_RX_REGEX = Regex("""\brx\s*(?:\d{3,4}|vega)\b""", RegexOption.IGNORE_CASE)
    private val AMD_APU_TOKEN_REGEX = Regex(
        """\b(?:610m|660m|680m|740m|760m|780m|820m|840m|860m|880m|890m|8040s|8050s|8060s|vega)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val vulkanMutex = Mutex()
    private val disabledReason = AtomicReference<String?>(null)
    @Volatile private var cachedAdapterName: String? = null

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

    internal fun isNvidiaBlackwell50Series(adapterName: String?): Boolean {
        val name = adapterName?.trim().orEmpty()
        if (name.isEmpty()) return false
        return BLACKWELL_50_REGEX.containsMatchIn(name)
    }

    internal fun isAmdIntegratedApu(adapterName: String?): Boolean {
        val lower = adapterName?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty() || !lower.contains("radeon")) return false
        if (AMD_DISCRETE_RX_REGEX.containsMatchIn(lower)) return false
        return lower.contains("radeon(tm) graphics") ||
            lower.contains("radeon graphics") ||
            AMD_APU_TOKEN_REGEX.containsMatchIn(lower)
    }

    internal fun resolveTileSize(isIntegratedUma: Boolean): Int =
        if (isIntegratedUma) UMA_TILE_SIZE else 0

    internal fun isCircuitBroken(): Boolean = disabledReason.get() != null

    internal fun tripCircuitBreaker(reason: String) {
        if (disabledReason.compareAndSet(null, reason)) {
            AppLog.w("Upscale", "NCNN-Vulkan 已熔断，后续高精度超分自动回退 DirectML：$reason")
        }
    }

    internal fun resetCircuitBreakerForTest() {
        disabledReason.set(null)
        cachedAdapterName = null
    }

    internal fun recordPrimaryAdapterName(name: String?) {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            cachedAdapterName = trimmed
        }
    }

    // CONSTRAINT: 仅在 IO 线程探测 DXGI 主适配器并只缓存非空成功结果，避免冷启动瞬态失败永久锁死。
    internal fun probePrimaryAdapterName(): String? {
        cachedAdapterName?.let { return it }
        val queried = runCatching { Win32FfmInterop.queryPrimaryGpuVramInfo()?.adapterName }.getOrNull()
        recordPrimaryAdapterName(queried)
        return cachedAdapterName
    }

    // CONSTRAINT: 仅读取已完成探测的适配器缓存，绝不在 Compose UI 线程发起同步 DXGI COM 调用。
    private fun cachedPrimaryAdapterName(): String? = cachedAdapterName

    fun isReadyAndAllowed(
        upscaleDir: File = PluginPaths.upscaleDir(),
        adapterName: String? = cachedPrimaryAdapterName(),
    ): Boolean {
        if (disabledReason.get() != null) return false
        if (!isInstalled(upscaleDir)) return false
        if (isNvidiaBlackwell50Series(adapterName)) return false
        if (isAmdIntegratedApu(adapterName)) return false
        return true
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
        if (!isInstalled(upscaleDir)) {
            return@withContext Result.failure(IllegalStateException("NCNN-Vulkan 组件未安装"))
        }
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
            "-j", "1:1:1",
            "-f", "png",
        )
        vulkanMutex.withLock {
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
                if (proc.isAlive) proc.destroyForcibly()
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
