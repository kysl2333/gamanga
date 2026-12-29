package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.SafeFileOps
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

data class PackDownloadState(
    val running: Boolean = false,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val statusText: String = "",
    val error: String? = null,
) {
    val progress: Float?
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
}

/**
 * 统一管理 `plugins/translate/` 下的本地 OCR / 擦除模型包下载、镜像回退、SHA-256 校验与卸载清理。
 */
object LocalOcrPluginManager {

    private val _downloads = MutableStateFlow<Map<LocalOcrPackId, PackDownloadState>>(emptyMap())
    val downloads: StateFlow<Map<LocalOcrPackId, PackDownloadState>> = _downloads.asStateFlow()
    private val _baseBundleRunning = MutableStateFlow(false)
    val baseBundleRunning: StateFlow<Boolean> = _baseBundleRunning.asStateFlow()
    private val activeDownloads = ConcurrentHashMap.newKeySet<LocalOcrPackId>()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<LocalOcrPackId, Job>()
    private val orphanCleanupMutex = Mutex()
    private val bundleLock = Any()
    private var baseBundleJob: Job? = null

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

    fun startDownloadPack(
        packId: LocalOcrPackId,
        mirror: PluginDownloadMirror,
        onFinished: ((Result<Unit>) -> Unit)? = null,
    ): Boolean {
        if (packId in activeDownloads) return false
        lateinit var jobRef: Job
        jobRef = downloadScope.launch(start = CoroutineStart.LAZY) {
            try {
                val res = downloadPack(packId, mirror)
                dispatchFinishedOnMain(onFinished, res)
            } finally {
                activeJobs.remove(packId, jobRef)
            }
        }
        var acquired = false
        activeJobs.compute(packId) { _, prev ->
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

    fun cancelDownloadPack(packId: LocalOcrPackId) {
        activeJobs.remove(packId)?.cancel()
    }

    fun startDownloadBaseBundle(
        mirror: PluginDownloadMirror,
        onFinished: ((Result<Unit>) -> Unit)? = null,
    ): Boolean {
        synchronized(bundleLock) {
            if (baseBundleJob?.isActive == true) return false
            _baseBundleRunning.value = true
            lateinit var jobRef: Job
            jobRef = downloadScope.launch {
                try {
                    val res = downloadBaseBundle(mirror)
                    dispatchFinishedOnMain(onFinished, res)
                } finally {
                    synchronized(bundleLock) {
                        if (baseBundleJob === jobRef) {
                            baseBundleJob = null
                            _baseBundleRunning.value = false
                        }
                    }
                }
            }
            baseBundleJob = jobRef
            return true
        }
    }

    fun cancelBaseBundleDownload() {
        val job = synchronized(bundleLock) { baseBundleJob }
        job?.cancel()
        missingDownloadableBasePacks().forEach { cancelDownloadPack(it) }
    }

    /** 清理非活跃下载残留的 `*.part` 与 `*.old` 孤儿临时文件（持互斥锁并跳过在途白名单）。 */
    suspend fun cleanupOrphanTempFiles() = withContext(Dispatchers.IO) {
        orphanCleanupMutex.withLock {
            val activePaths = activeDownloads.flatMapTo(HashSet()) { id ->
                LocalOcrPluginCatalog.specOf(id).files.flatMap { artifact ->
                    val target = resolveArtifactFile(artifact)
                    listOf(
                        File(target.parentFile, "${target.name}.part").toPath().toAbsolutePath().normalize(),
                        File(target.parentFile, "${target.name}.old").toPath().toAbsolutePath().normalize(),
                    )
                }
            }
            val roots = listOf(File(translateDir(), "models"), File(translateDir(), "bin"))
            roots.filter { it.isDirectory }.forEach { root ->
                val rootPath = root.toPath().toAbsolutePath().normalize()
                SafeFileOps.listRegularRelativePathsNoFollow(rootPath).forEach { rel ->
                    if (!rel.endsWith(".part") && !rel.endsWith(".old")) return@forEach
                    val full = rootPath.resolve(rel).toAbsolutePath().normalize()
                    if (full in activePaths) return@forEach
                    SafeFileOps.deleteQuietlyWithRetry(full.toFile(), attempts = 2, delayMs = 30L)
                }
            }
        }
    }

    fun translateDir(): File = PluginPaths.translateDir()

    fun workerLibrary(): File = File(translateDir(), "bin/gamanga_ai_core.dll")

    fun onnxRuntimeLibrary(): File = File(translateDir(), "bin/onnxruntime.dll")

    fun workerExecutable(): File = File(translateDir(), "bin/gamanga-ocr-worker.exe")

    fun resolveArtifactFile(artifact: PluginFileArtifact): File =
        File(translateDir(), artifact.relativePath)

    fun isPackInstalled(packId: LocalOcrPackId): Boolean {
        if (packId == LocalOcrPackId.BASE_RUNTIME) {
            val dllReady = workerLibrary().let { it.isFile && it.length() > 0L } &&
                onnxRuntimeLibrary().let { it.isFile && it.length() > 0L }
            val exeReady = workerExecutable().let { it.isFile && it.length() > 0L }
            return dllReady || exeReady
        }
        val spec = LocalOcrPluginCatalog.specOf(packId)
        return spec.files.isNotEmpty() && spec.files.all { f ->
            val target = resolveArtifactFile(f)
            target.isFile && target.length() > 0L
        }
    }

    /** 基础运行底座（Rust 引擎 + 气泡检测 + PP-OCRv6 小型包）是否全部就绪。 */
    fun isBaseReady(): Boolean =
        isPackInstalled(LocalOcrPackId.BASE_RUNTIME) && isBaseModelsInstalled()

    /** 基础模型（任一气泡检测 + PP-OCRv6 识别）是否已安装。 */
    fun isBaseModelsInstalled(): Boolean =
        (isPackInstalled(LocalOcrPackId.DETECTOR_BALANCED) || isPackInstalled(LocalOcrPackId.DETECTOR_FAST)) &&
            isPackInstalled(LocalOcrPackId.PPOCR_V6_SMALL)

    /** 缺失的可在线下载基础模型列表（按顺序下载）。 */
    fun missingDownloadableBasePacks(): List<LocalOcrPackId> = buildList {
        if (!isPackInstalled(LocalOcrPackId.DETECTOR_BALANCED) && !isPackInstalled(LocalOcrPackId.DETECTOR_FAST)) {
            add(LocalOcrPackId.DETECTOR_BALANCED)
        }
        if (!isPackInstalled(LocalOcrPackId.PPOCR_V6_SMALL)) {
            add(LocalOcrPackId.PPOCR_V6_SMALL)
        }
    }

    /** 一键按序安装缺失的本地 OCR 基础模型包（气泡检测 + 文字识别）。 */
    suspend fun downloadBaseBundle(mirror: PluginDownloadMirror): Result<Unit> = withContext(Dispatchers.IO) {
        if (!isPackInstalled(LocalOcrPackId.BASE_RUNTIME)) {
            return@withContext Result.failure(
                IllegalStateException("缺少本地 AI 推理底座（请使用完整安装包，或在顶部「管理已装组件」中投放引擎核心库）"),
            )
        }
        val missing = missingDownloadableBasePacks()
        for (packId in missing) {
            coroutineContext.ensureActive()
            val res = downloadPack(packId, mirror)
            if (res.isFailure) return@withContext res
        }
        Result.success(Unit)
    }

    fun installedBytes(packId: LocalOcrPackId): Long {
        if (packId == LocalOcrPackId.BASE_RUNTIME) {
            return listOf(workerLibrary(), workerExecutable(), onnxRuntimeLibrary())
                .distinctBy { it.absolutePath }
                .sumOf { if (it.isFile) it.length() else 0L }
        }
        return LocalOcrPluginCatalog.specOf(packId).files.sumOf { f ->
            val target = resolveArtifactFile(f)
            if (target.isFile) target.length() else 0L
        }
    }

    fun totalInstalledBytes(): Long =
        LocalOcrPackId.entries.sumOf(::installedBytes)

    internal fun unloadTargetForPack(packId: LocalOcrPackId): String = when (packId) {
        LocalOcrPackId.BASE_RUNTIME -> "all"
        LocalOcrPackId.PANEL_DETECTOR -> "panel"
        else -> "ocr"
    }

    internal fun unloadTargetForArtifactFile(target: File): String {
        if (target.name.endsWith(".dll", ignoreCase = true)) return "all"
        val normalized = "/${target.path.replace('\\', '/')}"
        return if (
            normalized.contains("/models/panel/", ignoreCase = true) ||
            target.name.equals("panel_detector.onnx", ignoreCase = true)
        ) {
            "panel"
        } else {
            "ocr"
        }
    }

    /** 卸载指定插件包并清理空目录。 */
    suspend fun uninstallPack(packId: LocalOcrPackId): Result<Long> = withContext(Dispatchers.IO) {
        if (packId in activeDownloads) {
            return@withContext Result.failure(IllegalStateException("该扩展包正在下载中，请等待完成后再卸载"))
        }
        // CONSTRAINT: Windows 下 ONNX Runtime 会内存映射已加载的模型文件，卸载前必须在维护门禁内等待原生会话释放完成。
        val unloadTarget = unloadTargetForPack(packId)
        LocalOcrClient.withMaintenanceGate(target = unloadTarget) { unloaded ->
            if (!unloaded) {
                return@withMaintenanceGate Result.failure(
                    IllegalStateException("引擎未能释放模型占用，请稍后重试"),
                )
            }
            var freed = 0L
            val failedFiles = mutableListOf<String>()
            val spec = LocalOcrPluginCatalog.specOf(packId)
            spec.files.forEach { artifact ->
                val file = resolveArtifactFile(artifact)
                if (file.isFile) {
                    val len = file.length()
                    var deleted = file.delete()
                    if (!deleted && file.exists()) {
                        kotlinx.coroutines.delay(50L)
                        deleted = file.delete()
                    }
                    if (deleted) {
                        freed += len
                    } else if (file.exists()) {
                        if (file.name.endsWith(".dll", ignoreCase = true)) {
                            runCatching { file.deleteOnExit() }
                        }
                        failedFiles += file.name
                    }
                }
                val part = File(file.parentFile, "${file.name}.part")
                SafeFileOps.deleteQuietlyWithRetry(part, attempts = 3, delayMs = 40L)
                val oldFile = File(file.parentFile, "${file.name}.old")
                SafeFileOps.deleteQuietlyWithRetry(oldFile, attempts = 3, delayMs = 40L)
            }
            _downloads.update { it - packId }
            if (failedFiles.isNotEmpty()) {
                Result.failure(
                    IllegalStateException("文件仍被占用，未能移除：${failedFiles.joinToString("、")}"),
                )
            } else {
                Result.success(freed)
            }
        }
    }

    /** 按所选下载线路下载指定插件包（支持国内镜像优先与失败自动回退）。 */
    suspend fun downloadPack(
        packId: LocalOcrPackId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val spec = LocalOcrPluginCatalog.specOf(packId)
        if (spec.localBuildOnly) {
            return@withContext Result.failure(
                IllegalStateException("本地 AI 推理引擎组件缺失，请重新安装包含完整组件的版本或检查 ${workerExecutable().name}"),
            )
        }
        if (!LocalOcrPluginCatalog.isPackAutoDownloadable(spec)) {
            return@withContext Result.failure(
                IllegalStateException("该模型包缺少已验证的 SHA-256 完整性摘要，禁止自动下载；请手动投放本地文件至 ${translateDir().absolutePath}"),
            )
        }
        if (!activeDownloads.add(packId)) {
            return@withContext Result.failure(IllegalStateException("该扩展包正在下载中"))
        }
        cleanupOrphanTempFiles()

        val totalApprox = spec.files.sumOf { it.approxBytes.coerceAtLeast(1L) }
        var completedPrefixBytes = 0L
        val stagedPairs = mutableListOf<Pair<PluginFileArtifact, File>>()

        _downloads.update {
            it + (packId to PackDownloadState(running = true, downloadedBytes = 0L, totalBytes = totalApprox, statusText = "准备下载…"))
        }

        try {
            // CONSTRAINT: 多文件包须全部下载并校验到各自 .part 后再统一提交，
            // 避免第 2 个文件取消/失败时前序已落盘文件成为无入口孤立残留。
            spec.files.forEachIndexed { idx, artifact ->
                coroutineContext.ensureActive()
                val target = resolveArtifactFile(artifact)
                target.parentFile?.mkdirs()
                val part = File(target.parentFile, "${target.name}.part")
                val urls = LocalOcrPluginCatalog.resolveDownloadUrls(artifact, mirror)
                if (urls.isEmpty()) {
                    throw IllegalStateException("未配置可用下载地址：${artifact.relativePath}")
                }
                var lastErr: Throwable? = null
                var downloadedOk = false
                for ((urlIdx, url) in urls.withIndex()) {
                    coroutineContext.ensureActive()
                    val hostLabel = runCatching { URI.create(url).host.orEmpty() }.getOrDefault("")
                    _downloads.update {
                        it + (packId to PackDownloadState(
                            running = true,
                            downloadedBytes = completedPrefixBytes,
                            totalBytes = totalApprox,
                            statusText = "正在从 $hostLabel 下载（${idx + 1}/${spec.files.size}）…",
                        ))
                    }
                    val attempt = runCatching {
                        downloadSingleFileToPart(
                            url = url,
                            part = part,
                            expectedSha256 = artifact.sha256,
                            expectedApproxBytes = artifact.approxBytes,
                            onBytes = { fileRead, fileTotal ->
                                val grandTotal = if (spec.files.size == 1 && fileTotal > 0L) fileTotal else totalApprox
                                _downloads.update {
                                    it + (packId to PackDownloadState(
                                        running = true,
                                        downloadedBytes = completedPrefixBytes + fileRead,
                                        totalBytes = grandTotal,
                                        statusText = "正在从 $hostLabel 下载（${idx + 1}/${spec.files.size}）…",
                                    ))
                                }
                            },
                        )
                    }
                    if (attempt.isSuccess) {
                        stagedPairs += artifact to part
                        completedPrefixBytes += part.length()
                        downloadedOk = true
                        break
                    } else {
                        lastErr = attempt.exceptionOrNull()
                        if (lastErr is kotlinx.coroutines.CancellationException) throw lastErr
                        if (urlIdx < urls.lastIndex) {
                            _downloads.update {
                                it + (packId to PackDownloadState(
                                    running = true,
                                    downloadedBytes = completedPrefixBytes,
                                    totalBytes = totalApprox,
                                    statusText = "$hostLabel 连接失败，切换备用线路…",
                                ))
                            }
                        }
                    }
                }
                if (!downloadedOk) {
                    throw lastErr ?: IllegalStateException("下载失败：${artifact.relativePath}")
                }
            }

            // CONSTRAINT: 多文件包提交采用两阶段备份，确保任意一步取消或文件占用失败时全部回滚，杜绝半新半旧损坏包。
            val newlyCreatedTargets = mutableListOf<File>()
            val backedUpPairs = mutableListOf<Pair<File, File>>()
            val replacedTargets = mutableListOf<File>()
            try {
                for ((artifact, part) in stagedPairs) {
                    coroutineContext.ensureActive()
                    val target = resolveArtifactFile(artifact)
                    verifyDownloadedArtifact(part, artifact.sha256, artifact.approxBytes)
                    if (target.exists()) {
                        val backup = File(target.parentFile, "${target.name}.old")
                        SafeFileOps.deleteQuietlyWithRetry(backup, attempts = 2, delayMs = 30L)
                        val unloadTarget = unloadTargetForArtifactFile(target)
                        LocalOcrClient.withMaintenanceGate(target = unloadTarget) { unloaded ->
                            if (!unloaded) throw IllegalStateException("无法释放正在使用的旧模型会话：${target.name}")
                            if (!target.renameTo(backup)) {
                                throw IllegalStateException("无法备份旧文件：${target.name}")
                            }
                            backedUpPairs += target to backup
                        }
                    }
                }
                for ((artifact, part) in stagedPairs) {
                    coroutineContext.ensureActive()
                    val target = resolveArtifactFile(artifact)
                    val hadBackup = backedUpPairs.any { it.first == target }
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        SafeFileOps.deleteQuietlyWithRetry(part)
                    }
                    if (hadBackup) replacedTargets += target else newlyCreatedTargets += target
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    backedUpPairs.forEach { (_, backup) -> SafeFileOps.deleteQuietlyWithRetry(backup) }
                }
            } catch (commitErr: Throwable) {
                withContext(NonCancellable + Dispatchers.IO) {
                    newlyCreatedTargets.forEach { SafeFileOps.deleteQuietlyWithRetry(it) }
                    replacedTargets.forEach { SafeFileOps.deleteQuietlyWithRetry(it) }
                    backedUpPairs.forEach { (dst, backup) ->
                        if (backup.exists() && !dst.exists()) runCatching { backup.renameTo(dst) }
                    }
                }
                throw commitErr
            }

            _downloads.update {
                it + (packId to PackDownloadState(running = false, downloadedBytes = completedPrefixBytes, totalBytes = completedPrefixBytes, statusText = "已完成"))
            }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                spec.files.forEach { artifact ->
                    val target = resolveArtifactFile(artifact)
                    SafeFileOps.deleteQuietlyWithRetry(File(target.parentFile, "${target.name}.part"))
                }
            }
            _downloads.update { it - packId }
            throw e
        } catch (e: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                spec.files.forEach { artifact ->
                    val target = resolveArtifactFile(artifact)
                    SafeFileOps.deleteQuietlyWithRetry(File(target.parentFile, "${target.name}.part"))
                }
            }
            _downloads.update {
                it + (packId to PackDownloadState(running = false, error = e.message ?: "下载失败"))
            }
            Result.failure(e)
        } finally {
            activeDownloads.remove(packId)
        }
    }

    private const val RANGE_CHUNK_THRESHOLD_BYTES = 4L * 1024L * 1024L
    private const val RANGE_PARALLEL_CHUNKS = 4
    private const val SIZE_TOLERANCE_PADDING_BYTES = 16L * 1024L * 1024L
    private const val STREAM_IDLE_TIMEOUT_MS = 30_000L
    private const val STREAM_TOTAL_TIMEOUT_MS = 10L * 60_000L
    private const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L

    private fun maxAllowedBytesFor(expectedApproxBytes: Long): Long =
        if (expectedApproxBytes > 0L) {
            maxOf(expectedApproxBytes * 2L, expectedApproxBytes + SIZE_TOLERANCE_PADDING_BYTES)
        } else {
            DEFAULT_MAX_FILE_BYTES
        }

    /**
     * CONSTRAINT: 自动下载产物必须提供非空 64 位十六进制 SHA-256 与合理文件大小，
     * 绝不在摘要为空时静默跳过校验，避免镜像漂移或损坏文件覆盖已有模型。
     */
    internal fun requireValidExpectedSha256(expectedSha256: String): String {
        val normalized = expectedSha256.trim()
        if (!PluginFileArtifact.SHA256_HEX_REGEX.matches(normalized)) {
            throw IllegalStateException("缺少有效的 64 位 SHA-256 校验摘要，拒绝自动下载安装")
        }
        return normalized.lowercase()
    }

    internal fun verifyDownloadedArtifact(
        part: File,
        expectedSha256: String,
        expectedApproxBytes: Long = 0L,
    ) {
        val normalizedSha = requireValidExpectedSha256(expectedSha256)
        if (!part.isFile) {
            throw IllegalStateException("下载临时文件不存在")
        }
        val actualLength = part.length()
        if (actualLength <= 0L) {
            throw IllegalStateException("下载文件为空")
        }
        if (expectedApproxBytes > 0L) {
            val minBytes = (expectedApproxBytes / 2L).coerceAtLeast(1L)
            val maxBytes = maxOf(expectedApproxBytes * 2L, expectedApproxBytes + SIZE_TOLERANCE_PADDING_BYTES)
            if (actualLength !in minBytes..maxBytes) {
                throw IllegalStateException(
                    "下载文件大小异常（实际 $actualLength 字节，预期约 $expectedApproxBytes 字节），已丢弃文件",
                )
            }
        }
        val actual = sha256OfFile(part)
        if (!actual.equals(normalizedSha, ignoreCase = true)) {
            throw IllegalStateException("SHA-256 校验不通过，已丢弃文件")
        }
    }

    internal suspend fun commitVerifiedPartFile(
        part: File,
        target: File,
        expectedSha256: String,
        expectedApproxBytes: Long = 0L,
        replaceExisting: suspend (partFile: File, targetFile: File) -> Unit = { staged, dst ->
            val unloadTarget = unloadTargetForArtifactFile(dst)
            LocalOcrClient.withMaintenanceGate(target = unloadTarget) { unloaded ->
                if (!unloaded) {
                    throw IllegalStateException("无法释放正在使用的旧模型会话：${dst.name}")
                }
                val backup = File(dst.parentFile, "${dst.name}.old")
                if (backup.exists()) runCatching { backup.delete() }
                val backedUp = dst.renameTo(backup)
                if (!backedUp) {
                    if (!dst.delete() && dst.exists()) {
                        kotlinx.coroutines.delay(50L)
                        if (!dst.delete() && dst.exists()) {
                            throw IllegalStateException("无法覆盖旧文件：${dst.name}")
                        }
                    }
                }
                try {
                    if (!staged.renameTo(dst)) {
                        staged.copyTo(dst, overwrite = true)
                        staged.delete()
                    }
                    if (backup.exists()) SafeFileOps.deleteQuietlyWithRetry(backup)
                } catch (replaceErr: Throwable) {
                    runCatching { if (dst.exists()) dst.delete() }
                    if (backedUp && backup.exists()) runCatching { backup.renameTo(dst) }
                    throw replaceErr
                }
            }
        },
    ) {
        try {
            verifyDownloadedArtifact(part, expectedSha256, expectedApproxBytes)
            if (target.exists()) {
                replaceExisting(part, target)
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

    private suspend fun downloadSingleFileToPart(
        url: String,
        part: File,
        expectedSha256: String,
        expectedApproxBytes: Long = 0L,
        onBytes: (read: Long, total: Long) -> Unit,
    ) {
        requireValidExpectedSha256(expectedSha256)
        SafeFileOps.deleteQuietlyWithRetry(part, attempts = 2, delayMs = 30L)
        try {
            val rangedOk = try {
                tryMultiThreadRangeDownload(url, part, expectedApproxBytes, onBytes)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }

            if (!rangedOk) {
                downloadSingleStream(url, part, expectedApproxBytes, onBytes)
            }
            verifyDownloadedArtifact(part, expectedSha256, expectedApproxBytes)
        } catch (t: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                SafeFileOps.deleteQuietlyWithRetry(part)
            }
            throw t
        }
    }

    /** 若远端支持 HTTP Range 且文件 ≥ 4 MB，则启用 4 线程分片并发下载加速；否则返回 false 回退单流。 */
    internal suspend fun tryMultiThreadRangeDownload(
        url: String,
        part: File,
        expectedApproxBytes: Long = 0L,
        onBytes: (read: Long, total: Long) -> Unit,
        rangeThresholdBytes: Long = RANGE_CHUNK_THRESHOLD_BYTES,
        idleTimeoutMs: Long = STREAM_IDLE_TIMEOUT_MS,
        totalTimeoutMs: Long = STREAM_TOTAL_TIMEOUT_MS,
    ): Boolean {
        val headResp = Http.executeRaw(
            method = "HEAD",
            url = url,
            headers = mapOf("User-Agent" to app.gamanga.desktop.core.AppVersion.UA_PRODUCT),
            timeoutMillis = 15_000L,
            authPolicy = AuthHeaderPolicy.None,
            discardBody = true,
        )
        if (headResp.status !in 200..299) return false
        val acceptRanges = headResp.acceptRanges
        val totalLen = headResp.contentLength
        val maxAllowed = maxAllowedBytesFor(expectedApproxBytes)
        if (!acceptRanges.contains("bytes", ignoreCase = true) ||
            totalLen < rangeThresholdBytes ||
            totalLen > maxAllowed
        ) {
            return false
        }

        RandomAccessFile(part, "rw").use { it.setLength(totalLen) }
        val chunkCount = RANGE_PARALLEL_CHUNKS
        val chunkSize = (totalLen + chunkCount - 1L) / chunkCount
        val readTotal = AtomicLong(0L)
        val lastEmit = AtomicLong(0L)

        coroutineScope {
            val jobs = (0 until chunkCount).mapNotNull { idx ->
                val start = idx * chunkSize
                if (start >= totalLen) return@mapNotNull null
                val end = ((idx + 1) * chunkSize - 1L).coerceAtMost(totalLen - 1L)
                val expectedSegmentBytes = end - start + 1L
                async(Dispatchers.IO) {
                    Http.openStream(
                        method = "GET",
                        url = url,
                        headers = mapOf(
                            "User-Agent" to app.gamanga.desktop.core.AppVersion.UA_PRODUCT,
                            "Range" to "bytes=$start-$end",
                        ),
                        connectTimeoutMillis = 15_000L,
                        readTimeoutMillis = totalTimeoutMs,
                        authPolicy = AuthHeaderPolicy.None,
                    ) { resp ->
                        if (resp.status != 206) {
                            throw IllegalStateException("Range HTTP ${resp.status}")
                        }
                        RandomAccessFile(part, "rw").use { raf ->
                            raf.seek(start)
                            // CONSTRAINT: 每个 Range 分段必须严格限定最大字节数与空闲超时，
                            // 防止远端超发覆盖相邻分片或在慢响应/取消时滞留 IO 线程。
                            val segmentRead = Http.copyStreamCancellable(
                                stream = resp.body,
                                maxBytes = expectedSegmentBytes,
                                idleTimeoutMs = idleTimeoutMs,
                                totalTimeoutMs = totalTimeoutMs,
                            ) { buf, n ->
                                raf.write(buf, 0, n)
                                val current = readTotal.addAndGet(n.toLong())
                                val now = System.currentTimeMillis()
                                val prev = lastEmit.get()
                                if (now - prev >= 120L && lastEmit.compareAndSet(prev, now)) {
                                    onBytes(current, totalLen)
                                }
                            }
                            if (segmentRead != expectedSegmentBytes) {
                                throw IllegalStateException("Range 分片长度不完整（预期 $expectedSegmentBytes，实际 $segmentRead）")
                            }
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
        onBytes(readTotal.get(), totalLen)
        return readTotal.get() == totalLen
    }

    internal suspend fun downloadSingleStream(
        url: String,
        part: File,
        expectedApproxBytes: Long = 0L,
        onBytes: (read: Long, total: Long) -> Unit,
        idleTimeoutMs: Long = STREAM_IDLE_TIMEOUT_MS,
        totalTimeoutMs: Long = STREAM_TOTAL_TIMEOUT_MS,
    ) {
        val maxAllowed = maxAllowedBytesFor(expectedApproxBytes)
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
                throw IllegalStateException("远端声明文件过大（$contentLength 字节，超过上限 $maxAllowed）")
            }
            FileOutputStream(part).use { out ->
                var readTotal = 0L
                var lastEmit = 0L
                Http.copyStreamCancellable(
                    stream = resp.body,
                    maxBytes = maxAllowed,
                    idleTimeoutMs = idleTimeoutMs,
                    totalTimeoutMs = totalTimeoutMs,
                ) { buf, n ->
                    out.write(buf, 0, n)
                    readTotal += n.toLong()
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 120L) {
                        lastEmit = now
                        onBytes(readTotal, contentLength)
                    }
                }
                onBytes(readTotal, contentLength)
            }
        }
    }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
