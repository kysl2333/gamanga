package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.SafeFileOps
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.PackDownloadState
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext

/**
 * 统一管理 `plugins/upscale/` 下的漫画超分辨率 ONNX 模型下载、镜像回退、SHA-256 校验与卸载清理。
 */
object MangaUpscalePluginManager {

    private val _downloads = MutableStateFlow<Map<UpscaleModelId, PackDownloadState>>(emptyMap())
    val downloads: StateFlow<Map<UpscaleModelId, PackDownloadState>> = _downloads.asStateFlow()
    private val activeDownloads = ConcurrentHashMap.newKeySet<UpscaleModelId>()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<UpscaleModelId, Job>()
    private val orphanCleanupMutex = Mutex()

    private suspend fun dispatchFinishedOnMain(
        onFinished: ((Result<Unit>) -> Unit)?,
        res: Result<Unit>,
    ) {
        if (onFinished == null) return
        try {
            withContext(Dispatchers.Main) { onFinished(res) }
        } catch (_: Throwable) {
            // 无 UI 主线程调度器（如纯单测环境）时静默跳过 UI 回调
        }
    }

    private fun launchTrackedDownload(
        modelId: UpscaleModelId,
        block: suspend () -> Result<Unit>,
        onFinished: ((Result<Unit>) -> Unit)?,
    ): Boolean {
        if (modelId in activeDownloads) return false
        lateinit var jobRef: Job
        jobRef = downloadScope.launch(start = CoroutineStart.LAZY) {
            try {
                val res = block()
                dispatchFinishedOnMain(onFinished, res)
            } finally {
                activeJobs.remove(modelId, jobRef)
            }
        }
        var acquired = false
        activeJobs.compute(modelId) { _, prev ->
            if (prev != null && prev.isActive) {
                prev
            } else {
                acquired = true
                jobRef
            }
        }
        if (!acquired) {
            jobRef.cancel()
            return false
        }
        jobRef.start()
        return true
    }

    fun startDownloadModel(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
        onFinished: ((Result<Unit>) -> Unit)? = null,
    ): Boolean = launchTrackedDownload(modelId, { downloadModel(modelId, mirror) }, onFinished)

    fun startDownloadVulkanBundle(
        mirror: PluginDownloadMirror,
        onFinished: ((Result<Unit>) -> Unit)? = null,
    ): Boolean = launchTrackedDownload(UpscaleModelId.REAL_CUGAN_2X, { downloadVulkanBundle(mirror) }, onFinished)

    fun startDownloadOnnxModel(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
        onFinished: ((Result<Unit>) -> Unit)? = null,
    ): Boolean = launchTrackedDownload(modelId, { downloadOnnxModel(modelId, mirror) }, onFinished)

    fun cancelDownload(modelId: UpscaleModelId) {
        activeJobs.remove(modelId)?.cancel()
    }

    /** 清理非活跃下载残留的 `.part` / `.old` / Vulkan 临时包与暂存目录（持互斥锁并跳过在途白名单）。 */
    suspend fun cleanupOrphanTempFiles() = withContext(Dispatchers.IO) {
        orphanCleanupMutex.withLock {
            val baseDir = upscaleDir()
            if (!baseDir.isDirectory) return@withLock
            val activePaths = activeDownloads.flatMapTo(HashSet()) { id ->
                val f = resolveModelFile(id, baseDir)
                buildList {
                    add(File(f.parentFile, "${f.name}.part").toPath().toAbsolutePath().normalize())
                    add(File(f.parentFile, "${f.name}.old").toPath().toAbsolutePath().normalize())
                    if (id == UpscaleModelId.REAL_CUGAN_2X) {
                        add(File(baseDir, "ncnn-vulkan-download.zip").toPath().toAbsolutePath().normalize())
                        add(File(baseDir, "ncnn-vulkan-download.zip.part").toPath().toAbsolutePath().normalize())
                    }
                }
            }
            listOf(
                "ncnn-vulkan-download.zip",
                "ncnn-vulkan-download.zip.part",
            ).forEach { name ->
                val f = File(baseDir, name)
                if (f.toPath().toAbsolutePath().normalize() !in activePaths) {
                    SafeFileOps.deleteQuietlyWithRetry(f, attempts = 2, delayMs = 30L)
                }
            }
            if (UpscaleModelId.REAL_CUGAN_2X !in activeDownloads) {
                listOf("ncnn-vulkan.staging", "ncnn-vulkan.old").forEach { name ->
                    SafeFileOps.deleteDirQuietlyWithRetry(File(baseDir, name), attempts = 2, delayMs = 30L)
                }
            }
            val basePath = baseDir.toPath().toAbsolutePath().normalize()
            SafeFileOps.listRegularRelativePathsNoFollow(basePath).forEach { rel ->
                if (!rel.endsWith(".part") && !rel.endsWith(".old")) return@forEach
                val full = basePath.resolve(rel).toAbsolutePath().normalize()
                if (full in activePaths) return@forEach
                SafeFileOps.deleteQuietlyWithRetry(full.toFile(), attempts = 2, delayMs = 30L)
            }
        }
    }

    fun upscaleDir(): File = PluginPaths.upscaleDir()

    fun resolveModelFile(modelId: UpscaleModelId, upscaleDir: File = upscaleDir()): File =
        File(upscaleDir, MangaUpscalePluginCatalog.specOf(modelId).artifact.relativePath)

    /** 复用本地 OCR 的 Rust ONNX Runtime（DirectML/CPU）引擎底座。 */
    fun isRuntimeReady(): Boolean =
        LocalOcrPluginManager.isPackInstalled(LocalOcrPackId.BASE_RUNTIME)

    fun isOnnxModelInstalled(modelId: UpscaleModelId, upscaleDir: File = upscaleDir()): Boolean {
        val f = resolveModelFile(modelId, upscaleDir)
        return f.isFile && f.length() > 0L
    }

    fun isModelInstalled(
        modelId: UpscaleModelId,
        isIntegratedUma: Boolean = LocalOcrClient.cachedIntegratedGpuDetected(),
        upscaleDir: File = upscaleDir(),
    ): Boolean = when (modelId) {
        UpscaleModelId.REAL_CUGAN_2X -> isOnnxModelInstalled(modelId, upscaleDir) ||
            (RealCuganVulkanRunner.isAdapterVulkanEligible(isIntegratedUma) && RealCuganVulkanRunner.isInstalled(upscaleDir))
        else -> isOnnxModelInstalled(modelId, upscaleDir)
    }

    // CONSTRAINT: 绝不在 UI 线程发起同步 DXGI COM 探测，Vulkan 分支仅读已缓存适配器名。
    fun isModelReady(
        modelId: UpscaleModelId,
        isIntegratedUma: Boolean = LocalOcrClient.cachedIntegratedGpuDetected(),
        upscaleDir: File = upscaleDir(),
    ): Boolean {
        val onnxReady = isRuntimeReady() && isOnnxModelInstalled(modelId, upscaleDir)
        if (onnxReady) return true
        return modelId == UpscaleModelId.REAL_CUGAN_2X &&
            RealCuganVulkanRunner.isReadyAndAllowed(upscaleDir, isIntegratedUma = isIntegratedUma)
    }

    /** 高精度超分支持 DirectML 与 Vulkan GPU 加速，纯 CPU 环境下禁用。 */
    fun isHighPrecisionGpuAvailable(
        gpuAcceleration: Boolean,
        cpuSafeMode: Boolean,
        hasHardwareGpu: Boolean = LocalOcrClient.cachedHardwareGpuAvailable(),
    ): Boolean = gpuAcceleration && !cpuSafeMode && hasHardwareGpu

    /** 仅精简版（缺少 ONNX 推理底座）且当前显卡非 UMA 核显、未熔断时，下载高精度默认拉取独立 Vulkan 套件。 */
    fun shouldDownloadVulkanForHighPrecision(
        isIntegratedUma: Boolean = LocalOcrClient.cachedIntegratedGpuDetected(),
    ): Boolean = !isRuntimeReady() && RealCuganVulkanRunner.isAdapterVulkanEligible(isIntegratedUma)

    fun installedOnnxBytes(modelId: UpscaleModelId): Long {
        val f = resolveModelFile(modelId)
        return if (f.isFile) f.length() else 0L
    }

    fun installedBytes(modelId: UpscaleModelId): Long {
        val onnxBytes = installedOnnxBytes(modelId)
        return if (modelId == UpscaleModelId.REAL_CUGAN_2X) {
            onnxBytes + RealCuganVulkanRunner.installedBytes(upscaleDir())
        } else {
            onnxBytes
        }
    }

    fun totalInstalledBytes(): Long =
        UpscaleModelId.entries.sumOf(::installedBytes)

    /** 仅卸载 NCNN-Vulkan 套件目录（保留 ONNX 模型），供组件管理器独立清理。 */
    suspend fun uninstallVulkanBundle(): Result<Long> = withContext(Dispatchers.IO) {
        if (!activeDownloads.add(UpscaleModelId.REAL_CUGAN_2X)) {
            return@withContext Result.failure(IllegalStateException("高精度超分正在下载或卸载中，请稍候再试"))
        }
        try {
            MangaUpscaleService.clearCache()
            val res = RealCuganVulkanRunner.uninstall(upscaleDir())
            if (res.isSuccess && !isModelInstalled(UpscaleModelId.REAL_CUGAN_2X)) {
                _downloads.update { it - UpscaleModelId.REAL_CUGAN_2X }
            }
            res
        } finally {
            activeDownloads.remove(UpscaleModelId.REAL_CUGAN_2X)
        }
    }

    /** 仅卸载指定模型的 ONNX 文件（不删 Vulkan 套件），供组件管理器独立清理。 */
    suspend fun uninstallOnnxModel(modelId: UpscaleModelId): Result<Long> = withContext(Dispatchers.IO) {
        if (!activeDownloads.add(modelId)) {
            return@withContext Result.failure(IllegalStateException("该模型正在下载或卸载中，请稍候再试"))
        }
        try {
            uninstallOnnxModelLocked(modelId)
        } finally {
            activeDownloads.remove(modelId)
        }
    }

    private suspend fun uninstallOnnxModelLocked(modelId: UpscaleModelId): Result<Long> {
        // CONSTRAINT: Windows 下 ONNX Runtime 会内存映射已加载的模型文件，卸载前必须在维护门禁内等待原生超分会话释放完成。
        return LocalOcrClient.withMaintenanceGate(target = "upscale") { unloaded ->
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
            SafeFileOps.deleteQuietlyWithRetry(part, attempts = 3, delayMs = 40L)
            val oldFile = File(file.parentFile, "${file.name}.old")
            SafeFileOps.deleteQuietlyWithRetry(oldFile, attempts = 3, delayMs = 40L)
            if (!isModelInstalled(modelId)) {
                _downloads.update { it - modelId }
            }
            if (file.exists()) {
                Result.failure(IllegalStateException("模型文件仍被占用，未能移除：${file.name}"))
            } else {
                Result.success(freed)
            }
        }
    }

    suspend fun uninstallModel(modelId: UpscaleModelId): Result<Long> = withContext(Dispatchers.IO) {
        if (!activeDownloads.add(modelId)) {
            return@withContext Result.failure(IllegalStateException("该模型正在下载或卸载中，请稍候再试"))
        }
        try {
            var freed = 0L
            if (modelId == UpscaleModelId.REAL_CUGAN_2X && RealCuganVulkanRunner.bundleDir(upscaleDir()).exists()) {
                val vkResult = RealCuganVulkanRunner.uninstall(upscaleDir())
                if (vkResult.isFailure) return@withContext vkResult
                freed += vkResult.getOrDefault(0L)
            }
            val onnxResult = uninstallOnnxModelLocked(modelId)
            if (onnxResult.isFailure) return@withContext onnxResult
            freed += onnxResult.getOrDefault(0L)
            _downloads.update { it - modelId }
            Result.success(freed)
        } finally {
            activeDownloads.remove(modelId)
        }
    }

    suspend fun downloadModel(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!activeDownloads.add(modelId)) {
            return@withContext Result.failure(IllegalStateException("该模型正在下载中"))
        }
        try {
            if (modelId == UpscaleModelId.REAL_CUGAN_2X && shouldDownloadVulkanForHighPrecision(LocalOcrClient.isIntegratedGpuDetected())) {
                return@withContext downloadRealCuganVulkanBundleInternal(mirror)
            }
            downloadOnnxModelInternal(modelId, mirror)
        } finally {
            activeDownloads.remove(modelId)
        }
    }

    /** 显式下载并校验 Real-CUGAN 2× NCNN-Vulkan 加速套件，供组件管理弹窗按需安装。 */
    suspend fun downloadVulkanBundle(
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!activeDownloads.add(UpscaleModelId.REAL_CUGAN_2X)) {
            return@withContext Result.failure(IllegalStateException("高精度超分正在下载中"))
        }
        try {
            downloadRealCuganVulkanBundleInternal(mirror)
        } finally {
            activeDownloads.remove(UpscaleModelId.REAL_CUGAN_2X)
        }
    }

    /** 显式下载指定超分模型的 ONNX 文件，供组件管理弹窗按需安装（不走 Vulkan 隐式路由）。 */
    suspend fun downloadOnnxModel(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!activeDownloads.add(modelId)) {
            return@withContext Result.failure(IllegalStateException("该模型正在下载中"))
        }
        try {
            downloadOnnxModelInternal(modelId, mirror)
        } finally {
            activeDownloads.remove(modelId)
        }
    }

    private suspend fun downloadRealCuganVulkanBundleInternal(
        mirror: PluginDownloadMirror,
    ): Result<Unit> {
        val bundle = MangaUpscalePluginCatalog.realCuganVulkanBundle
        if (!MangaUpscalePluginCatalog.isVulkanBundleAutoDownloadable()) {
            return Result.failure(
                IllegalStateException("Real-CUGAN Vulkan 套件缺少已验证的 SHA-256 摘要，禁止自动下载"),
            )
        }
        val urls = MangaUpscalePluginCatalog.resolveDownloadUrls(bundle.artifact, mirror)
        if (urls.isEmpty()) {
            return Result.failure(IllegalStateException("未配置可用下载地址"))
        }
        val baseDir = upscaleDir()
        baseDir.mkdirs()
        val tempZip = File(baseDir, "ncnn-vulkan-download.zip")
        val stagingDir = File(baseDir, "ncnn-vulkan.staging")
        val totalApprox = bundle.artifact.approxBytes.coerceAtLeast(1L)
        _downloads.update {
            it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(
                running = true,
                downloadedBytes = 0L,
                totalBytes = totalApprox,
                statusText = "正在匹配当前显卡，准备下载 Vulkan 加速套件…",
            ))
        }
        try {
            var lastErr: Throwable? = null
            var downloadedOk = false
            for ((idx, url) in urls.withIndex()) {
                coroutineContext.ensureActive()
                val hostLabel = runCatching { URI.create(url).host.orEmpty() }.getOrDefault("")
                _downloads.update {
                    it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(
                        running = true,
                        downloadedBytes = 0L,
                        totalBytes = totalApprox,
                        statusText = "正在从 $hostLabel 下载 Vulkan 加速套件…",
                    ))
                }
                val attempt = runCatching {
                    downloadSingleFile(
                        url = url,
                        target = tempZip,
                        expectedSha256 = bundle.artifact.sha256,
                        expectedApproxBytes = bundle.artifact.approxBytes,
                        onBytes = { read, total ->
                            _downloads.update {
                                it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(
                                    running = true,
                                    downloadedBytes = read,
                                    totalBytes = if (total > 0L) total else totalApprox,
                                    statusText = "正在从 $hostLabel 下载 Vulkan 加速套件…",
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
                            it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(
                                running = true,
                                downloadedBytes = 0L,
                                totalBytes = totalApprox,
                                statusText = "$hostLabel 连接失败，切换 Vulkan 备用线路…",
                            ))
                        }
                    }
                }
            }
            if (!downloadedOk) {
                throw lastErr ?: IllegalStateException("下载失败：${bundle.title}")
            }
            _downloads.update {
                it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(
                    running = true,
                    downloadedBytes = totalApprox,
                    totalBytes = totalApprox,
                    statusText = "正在校验并解压 Vulkan 套件…",
                ))
            }
            val activeCtx = coroutineContext
            extractRealCuganVulkanZip(
                zipFile = tempZip,
                stagingDir = stagingDir,
                entryWhitelist = bundle.entryWhitelist,
                checkActive = { activeCtx },
            )
            RealCuganVulkanRunner.installExtractedFiles(
                upscaleDir = baseDir,
                stagingDir = stagingDir,
            )
            val finalBytes = RealCuganVulkanRunner.installedBytes(baseDir)
            _downloads.update {
                it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(
                    running = false,
                    downloadedBytes = finalBytes,
                    totalBytes = finalBytes,
                    statusText = "已完成",
                ))
            }
            return Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            _downloads.update { it - UpscaleModelId.REAL_CUGAN_2X }
            throw e
        } catch (e: Throwable) {
            _downloads.update {
                it + (UpscaleModelId.REAL_CUGAN_2X to PackDownloadState(running = false, error = e.message ?: "下载失败"))
            }
            return Result.failure(e)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                SafeFileOps.deleteQuietlyWithRetry(tempZip)
                SafeFileOps.deleteQuietlyWithRetry(File(baseDir, "${tempZip.name}.part"))
                SafeFileOps.deleteDirQuietlyWithRetry(stagingDir)
            }
        }
    }

    private const val MAX_VULKAN_EXTRACTED_BYTES = 64L * 1024L * 1024L

    /**
     * 仅按精确白名单提取 Real-CUGAN Vulkan 套件核心文件，校验规范路径防 Zip Slip 并施加解压体积上限。
     */
    internal fun extractRealCuganVulkanZip(
        zipFile: File,
        stagingDir: File,
        entryWhitelist: Map<String, String> = MangaUpscalePluginCatalog.realCuganVulkanBundle.entryWhitelist,
        checkActive: (() -> kotlin.coroutines.CoroutineContext)? = null,
    ) {
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        stagingDir.mkdirs()
        val stagingCanonical = stagingDir.canonicalFile.toPath()
        val extractedKeys = mutableSetOf<String>()
        var extractedTotal = 0L
        val buf = ByteArray(64 * 1024)
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                checkActive?.invoke()?.ensureActive()
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val relTarget = entryWhitelist[entry.name] ?: continue
                val outFile = File(stagingDir, relTarget)
                val outCanonical = outFile.canonicalFile.toPath()
                if (!outCanonical.startsWith(stagingCanonical)) {
                    throw IllegalStateException("压缩包路径越界：$relTarget")
                }
                outFile.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            checkActive?.invoke()?.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            extractedTotal += n.toLong()
                            if (extractedTotal > MAX_VULKAN_EXTRACTED_BYTES) {
                                throw IllegalStateException("压缩包解压体积超过安全上限")
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
                if (outFile.length() <= 0L) {
                    throw IllegalStateException("解压后的文件为空：$relTarget")
                }
                extractedKeys += entry.name
            }
        }
        val missing = entryWhitelist.keys - extractedKeys
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Vulkan 套件压缩包缺少必需文件：${missing.joinToString(", ")}")
        }
    }

    private suspend fun downloadOnnxModelInternal(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> {
        val spec = MangaUpscalePluginCatalog.specOf(modelId)
        if (!MangaUpscalePluginCatalog.isSpecAutoDownloadable(spec)) {
            return Result.failure(
                IllegalStateException("该超分模型缺少已验证的 SHA-256 完整性摘要，禁止自动下载；请手动投放本地文件至 ${upscaleDir().absolutePath}"),
            )
        }
        val artifact = spec.artifact
        val target = resolveModelFile(modelId)
        target.parentFile?.mkdirs()

        val urls = MangaUpscalePluginCatalog.resolveDownloadUrls(artifact, mirror)
        if (urls.isEmpty()) {
            return Result.failure(IllegalStateException("未配置可用下载地址"))
        }

        val totalApprox = artifact.approxBytes.coerceAtLeast(1L)
        _downloads.update {
            it + (modelId to PackDownloadState(running = true, downloadedBytes = 0L, totalBytes = totalApprox, statusText = "准备下载…"))
        }

        return try {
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
                    val backup = File(target.parentFile, "${target.name}.old")
                    if (backup.exists()) runCatching { backup.delete() }
                    val backedUp = target.renameTo(backup)
                    if (!backedUp) {
                        if (!target.delete() && target.exists()) {
                            kotlinx.coroutines.delay(50L)
                            if (!target.delete() && target.exists()) {
                                throw IllegalStateException("无法覆盖旧模型文件：${target.name}")
                            }
                        }
                    }
                    try {
                        if (!part.renameTo(target)) {
                            part.copyTo(target, overwrite = true)
                            part.delete()
                        }
                        if (backup.exists()) SafeFileOps.deleteQuietlyWithRetry(backup)
                    } catch (replaceErr: Throwable) {
                        runCatching { if (target.exists()) target.delete() }
                        if (backedUp && backup.exists()) runCatching { backup.renameTo(target) }
                        throw replaceErr
                    }
                }
            } else {
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    SafeFileOps.deleteQuietlyWithRetry(part)
                }
            }
        } catch (t: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                SafeFileOps.deleteQuietlyWithRetry(part)
            }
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
