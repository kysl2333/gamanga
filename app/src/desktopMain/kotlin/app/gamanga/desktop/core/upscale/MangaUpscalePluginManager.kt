package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.PackDownloadState
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * 统一管理 `plugins/upscale/` 下的漫画超分辨率 ONNX 模型下载、镜像回退、SHA-256 校验与卸载清理。
 */
object MangaUpscalePluginManager {

    private val _downloads = MutableStateFlow<Map<UpscaleModelId, PackDownloadState>>(emptyMap())
    val downloads: StateFlow<Map<UpscaleModelId, PackDownloadState>> = _downloads.asStateFlow()

    fun upscaleDir(): File = PluginPaths.upscaleDir()

    fun resolveModelFile(modelId: UpscaleModelId): File =
        File(upscaleDir(), MangaUpscalePluginCatalog.specOf(modelId).artifact.relativePath)

    /** 复用本地 OCR 的 Rust ONNX Runtime（DirectML/CPU）引擎底座。 */
    fun isRuntimeReady(): Boolean =
        LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME)

    fun isModelInstalled(modelId: UpscaleModelId): Boolean {
        val f = resolveModelFile(modelId)
        val onnxReady = f.isFile && f.length() > 0L
        return if (modelId == UpscaleModelId.REAL_CUGAN_2X) {
            RealCuganVulkanRunner.isInstalled(upscaleDir()) || onnxReady
        } else {
            onnxReady
        }
    }

    fun isModelReady(modelId: UpscaleModelId): Boolean {
        if (modelId == UpscaleModelId.REAL_CUGAN_2X && RealCuganVulkanRunner.isReadyAndAllowed(upscaleDir())) {
            return true
        }
        val onnxFile = resolveModelFile(modelId)
        return isRuntimeReady() && onnxFile.isFile && onnxFile.length() > 0L
    }

    /** 高精度超分仅支持 GPU 加速（Vulkan 主力 / DirectML 兜底），纯 CPU 环境下直接禁用。 */
    fun isHighPrecisionGpuAvailable(
        gpuAcceleration: Boolean,
        cpuSafeMode: Boolean,
        hasHardwareGpu: Boolean = LocalOcrClient.cachedHardwareGpuAvailable(),
    ): Boolean = gpuAcceleration && !cpuSafeMode && hasHardwareGpu

    fun installedBytes(modelId: UpscaleModelId): Long {
        val f = resolveModelFile(modelId)
        val onnxBytes = if (f.isFile) f.length() else 0L
        return if (modelId == UpscaleModelId.REAL_CUGAN_2X) {
            onnxBytes + RealCuganVulkanRunner.installedBytes(upscaleDir())
        } else {
            onnxBytes
        }
    }

    fun totalInstalledBytes(): Long =
        UpscaleModelId.entries.sumOf(::installedBytes)

    suspend fun uninstallModel(modelId: UpscaleModelId): Result<Long> = withContext(Dispatchers.IO) {
        // CONSTRAINT: Windows 下 ONNX Runtime 会内存映射已加载的模型文件，卸载前必须在维护门禁内等待原生超分会话释放完成。
        LocalOcrClient.withMaintenanceGate(target = "upscale") { unloaded ->
            if (!unloaded) {
                return@withMaintenanceGate Result.failure(
                    IllegalStateException("超分引擎未能释放模型占用，请稍后重试"),
                )
            }
            MangaUpscaleService.clearCache()
            var freed = 0L
            val file = resolveModelFile(modelId)
            if (file.isFile) {
                val len = file.length()
                if (file.delete()) {
                    freed += len
                } else if (file.exists()) {
                    kotlinx.coroutines.delay(50L)
                    if (file.delete()) freed += len
                }
            }
            val part = File(file.parentFile, "${file.name}.part")
            if (part.exists()) runCatching { part.delete() }
            _downloads.update { it - modelId }
            if (file.exists()) {
                Result.failure(IllegalStateException("模型文件仍被占用，未能移除：${file.name}"))
            } else {
                Result.success(freed)
            }
        }
    }

    suspend fun downloadModel(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloads.value[modelId]?.running == true) {
            return@withContext Result.failure(IllegalStateException("该模型正在下载中"))
        }
        val spec = MangaUpscalePluginCatalog.specOf(modelId)
        if (!MangaUpscalePluginCatalog.isSpecAutoDownloadable(spec)) {
            return@withContext Result.failure(
                IllegalStateException("该超分模型缺少已验证的 SHA-256 完整性摘要，禁止自动下载；请手动投放本地文件至 ${upscaleDir().absolutePath}"),
            )
        }
        val artifact = spec.artifact
        val target = resolveModelFile(modelId)
        target.parentFile?.mkdirs()

        val urls = MangaUpscalePluginCatalog.resolveDownloadUrls(artifact, mirror)
        if (urls.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("未配置可用下载地址"))
        }

        val totalApprox = artifact.approxBytes.coerceAtLeast(1L)
        _downloads.update {
            it + (modelId to PackDownloadState(running = true, downloadedBytes = 0L, totalBytes = totalApprox, statusText = "准备下载…"))
        }

        try {
            var lastErr: Throwable? = null
            var downloadedOk = false
            for ((idx, url) in urls.withIndex()) {
                coroutineContext.ensureActive()
                val hostLabel = runCatching { URI.create(url).host.orEmpty() }.getOrDefault("")
                _downloads.update {
                    it + (modelId to PackDownloadState(
                        running = true,
                        downloadedBytes = 0L,
                        totalBytes = totalApprox,
                        statusText = "正在从 $hostLabel 下载…",
                    ))
                }
                val attempt = runCatching {
                    downloadSingleFile(
                        url = url,
                        target = target,
                        expectedSha256 = artifact.sha256,
                        expectedApproxBytes = artifact.approxBytes,
                        onBytes = { read, total ->
                            _downloads.update {
                                it + (modelId to PackDownloadState(
                                    running = true,
                                    downloadedBytes = read,
                                    totalBytes = if (total > 0L) total else totalApprox,
                                    statusText = "正在从 $hostLabel 下载…",
                                ))
                            }
                        },
                    )
                }
                if (attempt.isSuccess) {
                    downloadedOk = true
                    break
                } else {
                    lastErr = attempt.exceptionOrNull()
                    if (lastErr is kotlinx.coroutines.CancellationException) throw lastErr
                    if (idx < urls.lastIndex) {
                        _downloads.update {
                            it + (modelId to PackDownloadState(
                                running = true,
                                downloadedBytes = 0L,
                                totalBytes = totalApprox,
                                statusText = "$hostLabel 连接失败，切换备用线路…",
                            ))
                        }
                    }
                }
            }
            if (!downloadedOk) {
                throw lastErr ?: IllegalStateException("下载失败：${spec.title}")
            }
            _downloads.update {
                it + (modelId to PackDownloadState(
                    running = false,
                    downloadedBytes = target.length(),
                    totalBytes = target.length(),
                    statusText = "已完成",
                ))
            }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            _downloads.update { it - modelId }
            throw e
        } catch (e: Throwable) {
            _downloads.update {
                it + (modelId to PackDownloadState(running = false, error = e.message ?: "下载失败"))
            }
            Result.failure(e)
        }
    }

    private const val STREAM_IDLE_TIMEOUT_MS = 30_000L
    private const val STREAM_TOTAL_TIMEOUT_MS = 180_000L
    private const val SIZE_TOLERANCE_PADDING_BYTES = 16L * 1024L * 1024L
    private const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L

    internal suspend fun downloadSingleFile(
        url: String,
        target: File,
        expectedSha256: String,
        expectedApproxBytes: Long = 0L,
        onBytes: (Long, Long) -> Unit,
        idleTimeoutMs: Long = STREAM_IDLE_TIMEOUT_MS,
        totalTimeoutMs: Long = STREAM_TOTAL_TIMEOUT_MS,
    ) {
        val normalizedExpectedSha256 = LocalOcrPluginManager.requireValidExpectedSha256(expectedSha256)
        val part = File(target.parentFile, "${target.name}.part")
        if (part.exists()) part.delete()
        val maxAllowed = if (expectedApproxBytes > 0L) {
            maxOf(expectedApproxBytes * 2L, expectedApproxBytes + SIZE_TOLERANCE_PADDING_BYTES)
        } else {
            DEFAULT_MAX_FILE_BYTES
        }
        var readTotal = 0L
        var lastReportMs = 0L
        try {
            Http.openStream(
                method = "GET",
                url = url,
                headers = mapOf("User-Agent" to app.gamanga.desktop.core.AppVersion.UA_PRODUCT),
                connectTimeoutMillis = 15_000L,
                readTimeoutMillis = totalTimeoutMs,
                authPolicy = AuthHeaderPolicy.None,
            ) { resp ->
                if (resp.status !in 200..299) {
                    throw IllegalStateException("HTTP ${resp.status}")
                }
                val contentLength = resp.firstHeader("Content-Length")?.toLongOrNull() ?: -1L
                if (contentLength > maxAllowed) {
                    throw IllegalStateException("远端声明模型文件过大（$contentLength 字节，超过上限 $maxAllowed）")
                }
                FileOutputStream(part).use { out ->
                    // CONSTRAINT: 使用可取消流式复制并施加空闲/总耗时与最大字节预算，
                    // 确保取消下载时在 Cancelling 阶段立刻关闭流并释放下载状态与 IO 线程。
                    Http.copyStreamCancellable(
                        stream = resp.body,
                        maxBytes = maxAllowed,
                        idleTimeoutMs = idleTimeoutMs,
                        totalTimeoutMs = totalTimeoutMs,
                    ) { buf, n ->
                        out.write(buf, 0, n)
                        readTotal += n.toLong()
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 120L || (contentLength > 0L && readTotal >= contentLength)) {
                            lastReportMs = now
                            onBytes(readTotal, contentLength)
                        }
                    }
                }
                onBytes(readTotal, contentLength)
            }
            if (part.length() <= 0L) {
                throw IllegalStateException("下载文件为空")
            }
            val actual = sha256Of(part)
            if (!actual.equals(normalizedExpectedSha256, ignoreCase = true)) {
                throw IllegalStateException("文件校验失败（SHA-256 不匹配）")
            }
            if (target.exists()) {
                LocalOcrClient.withMaintenanceGate(target = "upscale") { unloaded ->
                    if (!unloaded) {
                        throw IllegalStateException("无法释放正在使用的旧超分模型会话：${target.name}")
                    }
                    if (!target.delete() && target.exists()) {
                        kotlinx.coroutines.delay(50L)
                        if (!target.delete() && target.exists()) {
                            throw IllegalStateException("无法覆盖旧模型文件：${target.name}")
                        }
                    }
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                }
            } else {
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
            }
        } catch (t: Throwable) {
            runCatching { part.delete() }
            throw t
        }
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
