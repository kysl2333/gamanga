package app.gamanga.desktop.core.upscale

import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.translate.LocalOcrClient
import app.gamanga.desktop.core.translate.LocalOcrPackId
import app.gamanga.desktop.core.translate.LocalOcrPluginManager
import app.gamanga.desktop.core.translate.PackDownloadState
import app.gamanga.desktop.core.translate.PluginDownloadMirror
import app.gamanga.desktop.source.Http
import kotlinx.coroutines.CancellationException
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
        return f.isFile && f.length() > 0L
    }

    fun isModelReady(modelId: UpscaleModelId): Boolean =
        isRuntimeReady() && isModelInstalled(modelId)

    fun installedBytes(modelId: UpscaleModelId): Long {
        val f = resolveModelFile(modelId)
        return if (f.isFile) f.length() else 0L
    }

    fun totalInstalledBytes(): Long =
        UpscaleModelId.entries.sumOf(::installedBytes)

    suspend fun uninstallModel(modelId: UpscaleModelId): Long = withContext(Dispatchers.IO) {
        // CONSTRAINT: Windows 下 ONNX Runtime 会内存映射已加载的模型文件，卸载前必须先停止 Worker 释放句柄。
        LocalOcrClient.shutdown()
        MangaUpscaleService.clearCache()
        var freed = 0L
        val file = resolveModelFile(modelId)
        if (file.isFile) {
            val len = file.length()
            if (file.delete()) freed += len
        }
        val part = File(file.parentFile, "${file.name}.part")
        if (part.exists()) runCatching { part.delete() }
        _downloads.update { it - modelId }
        freed
    }

    suspend fun downloadModel(
        modelId: UpscaleModelId,
        mirror: PluginDownloadMirror,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (_downloads.value[modelId]?.running == true) {
            return@withContext Result.failure(IllegalStateException("该模型正在下载中"))
        }
        val spec = MangaUpscalePluginCatalog.specOf(modelId)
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

        val client = buildDownloadClient()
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
                        client = client,
                        url = url,
                        target = target,
                        expectedSha256 = artifact.sha256,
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

    private suspend fun downloadSingleFile(
        client: HttpClient,
        url: String,
        target: File,
        expectedSha256: String,
        onBytes: (Long, Long) -> Unit,
    ) {
        val part = File(target.parentFile, "${target.name}.part")
        if (part.exists()) part.delete()
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(180))
            .header("User-Agent", "Gamanga-Desktop/1.3")
            .GET()
            .build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
        if (resp.statusCode() !in 200..299) {
            resp.body().close()
            throw IllegalStateException("HTTP ${resp.statusCode()}")
        }
        val contentLength = resp.headers().firstValueAsLong("Content-Length").orElse(-1L)
        var readTotal = 0L
        var lastReportMs = 0L
        try {
            resp.body().use { input ->
                val cancelHandle = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) runCatching { input.close() }
                }
                try {
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            readTotal += n
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 120L || (contentLength > 0L && readTotal >= contentLength)) {
                                lastReportMs = now
                                onBytes(readTotal, contentLength)
                            }
                        }
                    }
                    onBytes(readTotal, contentLength)
                } finally {
                    cancelHandle?.dispose()
                }
            }
            if (part.length() <= 0L) {
                throw IllegalStateException("下载文件为空")
            }
            if (expectedSha256.isNotBlank()) {
                val actual = sha256Of(part)
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    throw IllegalStateException("文件校验失败（SHA-256 不匹配）")
                }
            }
            if (target.exists()) {
                LocalOcrClient.shutdown()
                target.delete()
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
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

    private var cachedClientKey: String? = null
    private var cachedClient: HttpClient? = null

    @Synchronized
    private fun buildDownloadClient(): HttpClient {
        val proxy = Http.currentProxy()
        val key = if (proxy.enabled && !proxy.host.isNullOrBlank() && proxy.port in 1..65535) {
            "${proxy.protocol.uppercase()}:${proxy.host}:${proxy.port}"
        } else {
            "DIRECT"
        }
        cachedClient?.takeIf { cachedClientKey == key }?.let { return it }
        val builder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
        if (key != "DIRECT") {
            val type = if (proxy.protocol.equals("SOCKS5", ignoreCase = true)) Proxy.Type.SOCKS else Proxy.Type.HTTP
            val addr = InetSocketAddress(proxy.host, proxy.port)
            builder.proxy(object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> = listOf(Proxy(type, addr))
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) = Unit
            })
        }
        return builder.build().also {
            cachedClientKey = key
            cachedClient = it
        }
    }
}
