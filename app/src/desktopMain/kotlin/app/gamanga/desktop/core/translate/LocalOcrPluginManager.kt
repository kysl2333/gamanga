package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.source.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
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
        isPackInstalled(LocalOcrPackId.BASE_RUNTIME) &&
            (isPackInstalled(LocalOcrPackId.DETECTOR_BALANCED) || isPackInstalled(LocalOcrPackId.DETECTOR_FAST)) &&
            isPackInstalled(LocalOcrPackId.PPOCR_V6_SMALL)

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

    /** 卸载指定插件包并清理空目录。 */
    suspend fun uninstallPack(packId: LocalOcrPackId): Long = withContext(Dispatchers.IO) {
        // CONSTRAINT: Windows 下 ONNX Runtime 会内存映射已加载的模型文件，卸载任意模型包前必须先停止 Worker 进程释放句柄。
        LocalOcrClient.shutdown()
        var freed = 0L
        val spec = LocalOcrPluginCatalog.specOf(packId)
        spec.files.forEach { artifact ->
            val file = resolveArtifactFile(artifact)
            if (file.isFile) {
                val len = file.length()
                if (file.delete()) freed += len
            }
            val part = File(file.parentFile, "${file.name}.part")
            if (part.exists()) runCatching { part.delete() }
        }
        _downloads.update { it - packId }
        freed
    }

    /** 按所选下载线路下载指定插件包（支持国内镜像优先与失败自动回退）。 */
    suspend fun downloadPack(
        packId: LocalOcrPackId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val spec = LocalOcrPluginCatalog.specOf(packId)
        if (spec.localBuildOnly) {
            return@withContext Result.failure(
                IllegalStateException("Rust 引擎请按仓库 sidecar/ocr-worker/BUILD.md 本地编译后放入 ${workerExecutable().absolutePath}"),
            )
        }
        if (_downloads.value[packId]?.running == true) {
            return@withContext Result.failure(IllegalStateException("该扩展包正在下载中"))
        }

        val client = buildDownloadClient()
        val totalApprox = spec.files.sumOf { it.approxBytes.coerceAtLeast(1L) }
        var completedPrefixBytes = 0L

        _downloads.update {
            it + (packId to PackDownloadState(running = true, downloadedBytes = 0L, totalBytes = totalApprox, statusText = "准备下载…"))
        }

        try {
            spec.files.forEachIndexed { idx, artifact ->
                coroutineContext.ensureActive()
                val target = resolveArtifactFile(artifact)
                target.parentFile?.mkdirs()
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
                        downloadSingleFile(
                            client = client,
                            url = url,
                            target = target,
                            expectedSha256 = artifact.sha256,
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
                        completedPrefixBytes += target.length()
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

            _downloads.update {
                it + (packId to PackDownloadState(running = false, downloadedBytes = completedPrefixBytes, totalBytes = completedPrefixBytes, statusText = "已完成"))
            }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            _downloads.update { it - packId }
            throw e
        } catch (e: Throwable) {
            _downloads.update {
                it + (packId to PackDownloadState(running = false, error = e.message ?: "下载失败"))
            }
            Result.failure(e)
        }
    }

    private const val RANGE_CHUNK_THRESHOLD_BYTES = 4L * 1024L * 1024L
    private const val RANGE_PARALLEL_CHUNKS = 4

    private suspend fun downloadSingleFile(
        client: HttpClient,
        url: String,
        target: File,
        expectedSha256: String,
        onBytes: (read: Long, total: Long) -> Unit,
    ) {
        val part = File(target.parentFile, "${target.name}.part")
        try {
            val rangedOk = try {
                tryMultiThreadRangeDownload(client, url, part, onBytes)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }

            if (!rangedOk) {
                downloadSingleStream(client, url, part, onBytes)
            }
            if (part.length() <= 0L) {
                throw IllegalStateException("下载文件为空")
            }
            if (expectedSha256.isNotBlank()) {
                val actual = sha256OfFile(part)
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                    throw IllegalStateException("SHA-256 校验不通过，已丢弃文件")
                }
            }
            if (target.exists()) {
                LocalOcrClient.shutdown()
                if (!target.delete()) {
                    throw IllegalStateException("无法覆盖旧文件：${target.name}")
                }
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
        } catch (t: Throwable) {
            runCatching { if (part.exists()) part.delete() }
            throw t
        }
    }

    /** 若远端支持 HTTP Range 且文件 ≥ 4 MB，则启用 4 线程分片并发下载加速；否则返回 false 回退单流。 */
    private suspend fun tryMultiThreadRangeDownload(
        client: HttpClient,
        url: String,
        part: File,
        onBytes: (read: Long, total: Long) -> Unit,
    ): Boolean {
        val headReq = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", "Gamanga-PluginDownloader/1.0")
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .build()
        val headResp = client.send(headReq, HttpResponse.BodyHandlers.discarding())
        if (headResp.statusCode() !in 200..299) return false
        val acceptRanges = headResp.headers().firstValue("Accept-Ranges").orElse("")
        val totalLen = headResp.headers().firstValueAsLong("Content-Length").orElse(-1L)
        if (!acceptRanges.contains("bytes", ignoreCase = true) || totalLen < RANGE_CHUNK_THRESHOLD_BYTES) {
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
                async(Dispatchers.IO) {
                    val req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMinutes(10))
                        .header("User-Agent", "Gamanga-PluginDownloader/1.0")
                        .header("Range", "bytes=$start-$end")
                        .GET()
                        .build()
                    val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
                    if (resp.statusCode() != 206) {
                        resp.body().close()
                        throw IllegalStateException("Range HTTP ${resp.statusCode()}")
                    }
                    resp.body().use { input ->
                        RandomAccessFile(part, "rw").use { raf ->
                            raf.seek(start)
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                raf.write(buf, 0, n)
                                val current = readTotal.addAndGet(n.toLong())
                                val now = System.currentTimeMillis()
                                val prev = lastEmit.get()
                                if (now - prev >= 120L && lastEmit.compareAndSet(prev, now)) {
                                    onBytes(current, totalLen)
                                }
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

    private suspend fun downloadSingleStream(
        client: HttpClient,
        url: String,
        part: File,
        onBytes: (read: Long, total: Long) -> Unit,
    ) {
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMinutes(10))
            .header("User-Agent", "Gamanga-PluginDownloader/1.0")
            .GET()
            .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
        if (resp.statusCode() !in 200..299) {
            resp.body().close()
            throw IllegalStateException("HTTP ${resp.statusCode()}")
        }
        val contentLength = resp.headers().firstValueAsLong("Content-Length").orElse(-1L)
        resp.body().use { input ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(64 * 1024)
                var readTotal = 0L
                var lastEmit = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    readTotal += n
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

    private val downloadClientLock = Any()
    @Volatile private var cachedDownloadProxyKey: String? = null
    @Volatile private var cachedDownloadClient: HttpClient? = null

    private fun buildDownloadClient(): HttpClient {
        val proxy = Http.currentProxy()
        val key = if (proxy.enabled && !proxy.host.isNullOrBlank() && proxy.port in 1..65535) {
            "${proxy.protocol.uppercase()}:${proxy.host}:${proxy.port}"
        } else {
            "DIRECT"
        }
        val existing = cachedDownloadClient
        if (existing != null && cachedDownloadProxyKey == key) return existing
        return synchronized(downloadClientLock) {
            val recheck = cachedDownloadClient
            if (recheck != null && cachedDownloadProxyKey == key) return@synchronized recheck
            val builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
            if (key != "DIRECT") {
                val type = if (proxy.protocol.equals("SOCKS5", ignoreCase = true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
                val addr = InetSocketAddress(proxy.host, proxy.port)
                builder.proxy(object : ProxySelector() {
                    override fun select(uri: URI?): List<Proxy> = listOf(Proxy(type, addr))
                    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {}
                })
            }
            val created = builder.build()
            cachedDownloadProxyKey = key
            cachedDownloadClient = created
            created
        }
    }
}
