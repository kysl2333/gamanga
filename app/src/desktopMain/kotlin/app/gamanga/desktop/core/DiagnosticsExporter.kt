package app.gamanga.desktop.core

import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class DiagnosticPluginSummary(
    val key: String,
    val version: String,
    val minAppVersion: String = "",
    val enabled: Boolean,
    val loaded: Boolean,
    val requiresBrowser: Boolean = false,
    val hasAccount: Boolean = false,
    val isLogged: Boolean = false,
    val hasUpdate: Boolean = false,
    val lastError: String? = null,
)

data class DiagnosticNativeCoreStatus(
    val name: String,
    val loaded: Boolean,
    val abiVersion: Int? = null,
    val detail: String = "",
    val lastError: String? = null,
    val liveAllocs: Long = 0L,
)

data class DiagnosticCefStatus(
    val installed: Boolean,
    val started: Boolean,
    val startupStage: String,
    val pureAsciiPath: Boolean,
    val proxyDrifted: Boolean,
    val runtimeBytes: Long,
    val cacheBytes: Long,
)

data class DiagnosticsContext(
    val version: String,
    val renderBackend: String,
    val proxyEnabled: Boolean,
    val proxyProtocol: String,
    val shelfCount: Long,
    val downloadedChapters: Long,
    val pageCacheCount: Int,
    val pageCacheBytes: Long,
    val coverCount: Int,
    val coverBytes: Long,
    // 以下为 V2 扩展字段（均带默认值，向后兼容旧构造）
    val pureLocalMode: Boolean = false,
    val dbSchemaVersion: Long = 0L,
    val dbJournalMode: String = "",
    val dbSizeBytes: Long = 0L,
    val dbWalSizeBytes: Long = 0L,
    val pluginRootCustom: Boolean = false,
    val pluginRootPureAscii: Boolean = true,
    val pluginRootWritable: Boolean = true,
    val pluginLifecycleState: String = "",
    val plugins: List<DiagnosticPluginSummary> = emptyList(),
    val subscribedRepos: List<String> = emptyList(),
    val perSourceProxyCount: Int = 0,
    val nativeCores: List<DiagnosticNativeCoreStatus> = emptyList(),
    val cefStatus: DiagnosticCefStatus? = null,
    val aiTranslateMode: String = "",
    val aiTranslateProvider: String = "",
    val installedOcrPacks: List<String> = emptyList(),
    val installedUpscaleModels: List<String> = emptyList(),
    val gpuSafeMode: Boolean = false,
    val selfHostedSummary: Map<String, Int> = emptyMap(),
    val webdavMountCount: Int = 0,
    val smbActiveLeaseCount: Int = 0,
)

data class DiagnosticsExportResult(
    val path: Path,
    val sizeBytes: Long,
    val includedFiles: List<String>,
)

/**
 * 脱敏文本：隐去用户目录、用户名、SMB UNC、HTTP 凭据头、JSON 密钥字段与 URL 内联密码。
 */
internal fun sanitizeText(
    text: String,
    userName: String? = System.getProperty("user.name"),
    homeDir: String? = System.getProperty("user.home"),
): String = SensitiveTextRedactor.redact(text, userName = userName, homeDir = homeDir)

/**
 * 读取文本文件尾部最多 [maxBytes] 字节；超限时截断并丢弃不完整首行。
 */
internal fun readTailText(file: Path, maxBytes: Int): String {
    if (!Files.isRegularFile(file) || maxBytes <= 0) return ""
    val total = Files.size(file)
    if (total == 0L) return ""
    val bytes = if (total <= maxBytes.toLong()) {
        Files.readAllBytes(file)
    } else {
        val slice = ByteArray(maxBytes)
        RandomAccessFile(file.toFile(), "r").use { raf ->
            raf.seek(total - maxBytes.toLong())
            raf.readFully(slice)
        }
        slice
    }
    val raw = String(bytes, Charsets.UTF_8)
    if (total <= maxBytes.toLong()) return raw
    val nl = raw.indexOf('\n')
    val body = if (nl >= 0 && nl + 1 < raw.length) raw.substring(nl + 1) else raw
    return "[truncated: showing last $maxBytes of $total bytes]\n$body"
}

/**
 * 导出脱敏诊断包（ZIP）：包含环境摘要、脱敏源配置及近期应用/浏览器日志。
 */
object DiagnosticsExporter {

    private const val GAMANGA_LOG_MAX_BYTES = 2 * 1024 * 1024
    private const val SECONDARY_LOG_MAX_BYTES = 1024 * 1024
    private const val SOURCES_JSON_MAX_BYTES = 512 * 1024
    private const val HS_ERR_MAX_BYTES = 512 * 1024
    private const val HS_ERR_MAX_FILES = 2

    fun defaultDataDir(): Path = AppPaths.defaultDataDir()

    fun defaultLogDir(): Path = AppPaths.defaultLogDir()

    private fun isSafeRegularFile(path: Path): Boolean {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        if (SafeFileOps.isLinkOrJunction(path)) return false
        return true
    }

    fun exportZip(
        destZip: Path,
        context: DiagnosticsContext,
        dataDir: Path = defaultDataDir(),
        logDir: Path = defaultLogDir(),
    ): DiagnosticsExportResult {
        destZip.parent?.let { Files.createDirectories(it) }
        val tempZip = Files.createTempFile(destZip.parent, "gamanga-diag-", ".part")
        val included = mutableListOf<String>()
        try {
            ZipOutputStream(Files.newOutputStream(tempZip), Charsets.UTF_8).use { zos ->
                fun writeEntry(name: String, text: String) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(text.toByteArray(Charsets.UTF_8))
                    zos.closeEntry()
                    included += name
                }

                writeEntry("summary.txt", sanitizeText(buildSummary(context)))
                writeEntry("environment-v2.json", sanitizeText(buildEnvironmentJson(context).toString()))

                val sourcesFile = dataDir.resolve("sources.json")
                val sourcesBody = if (isSafeRegularFile(sourcesFile)) {
                    sanitizeText(readTailText(sourcesFile, SOURCES_JSON_MAX_BYTES))
                } else {
                    """{"note":"no custom self-hosted sources configured (dynamic JS plugin architecture)"}"""
                }
                writeEntry("sources-sanitized.json", sourcesBody)

                val logs = listOf(
                    "gamanga.log" to GAMANGA_LOG_MAX_BYTES,
                    "gamanga.1.log" to SECONDARY_LOG_MAX_BYTES,
                    "cef.log" to SECONDARY_LOG_MAX_BYTES,
                )
                logs.forEach { (name, limit) ->
                    val f = logDir.resolve(name)
                    if (isSafeRegularFile(f)) {
                        writeEntry(name, sanitizeText(readTailText(f, limit)))
                    }
                }

                val safeModeFlag = PluginPaths.translateDir().toPath().resolve("bin/gpu_safe_mode.flag")
                if (isSafeRegularFile(safeModeFlag)) {
                    writeEntry("gpu_safe_mode.flag", sanitizeText(readTailText(safeModeFlag, 16 * 1024)))
                }

                // 收集近期原生崩溃转储（最多 2 份、单份限额 512 KiB、严格脱敏）。
                val hsErrDirs = listOfNotNull(
                    runCatching { java.nio.file.Paths.get(System.getProperty("user.dir") ?: ".") }.getOrNull(),
                    dataDir,
                ).distinct()
                val hsErrFiles = hsErrDirs.flatMap { d ->
                    runCatching {
                        if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) emptyList()
                        else Files.list(d).use { stream ->
                            stream
                                .filter { p ->
                                    val n = p.fileName?.toString().orEmpty()
                                    n.startsWith("hs_err_pid") && n.endsWith(".log") && isSafeRegularFile(p)
                                }
                                .toList()
                        }
                    }.getOrDefault(emptyList())
                }.sortedByDescending { p ->
                    runCatching { Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis() }.getOrDefault(0L)
                }.take(HS_ERR_MAX_FILES)
                hsErrFiles.forEachIndexed { idx, p ->
                    writeEntry("crash-${idx + 1}-${p.fileName}", sanitizeText(readTailText(p, HS_ERR_MAX_BYTES)))
                }
            }
            try {
                Files.move(tempZip, destZip, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tempZip, destZip, StandardCopyOption.REPLACE_EXISTING)
            }
            return DiagnosticsExportResult(
                path = destZip,
                sizeBytes = Files.size(destZip),
                includedFiles = included.toList(),
            )
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tempZip) }
            throw t
        }
    }

    private fun buildEnvironmentJson(context: DiagnosticsContext): JsonObject {
        val rt = Runtime.getRuntime()
        val usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxHeapMb = rt.maxMemory() / (1024L * 1024L)
        return buildJsonObject {
            put("version", context.version)
            put("pureLocalMode", context.pureLocalMode)
            put("os", "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})")
            put("java", "${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
            put("cpuCores", rt.availableProcessors())
            put("heapUsedMb", usedHeapMb)
            put("heapMaxMb", maxHeapMb)
            put("activeThreads", Thread.activeCount())
            put("renderBackend", context.renderBackend)
            put("proxyEnabled", context.proxyEnabled)
            put("proxyProtocol", context.proxyProtocol)
            put("perSourceProxyCount", context.perSourceProxyCount)
            put(
                "database",
                buildJsonObject {
                    put("schemaVersion", context.dbSchemaVersion)
                    put("journalMode", context.dbJournalMode)
                    put("dbSizeBytes", context.dbSizeBytes)
                    put("walSizeBytes", context.dbWalSizeBytes)
                },
            )
            put(
                "library",
                buildJsonObject {
                    put("shelfCount", context.shelfCount)
                    put("downloadedChapters", context.downloadedChapters)
                    put("pageCacheCount", context.pageCacheCount)
                    put("pageCacheBytes", context.pageCacheBytes)
                    put("coverCount", context.coverCount)
                    put("coverBytes", context.coverBytes)
                    put("webdavMountCount", context.webdavMountCount)
                    put("smbActiveLeaseCount", context.smbActiveLeaseCount)
                    put(
                        "selfHostedSummary",
                        buildJsonObject {
                            context.selfHostedSummary.forEach { (k, v) -> put(k, v) }
                        },
                    )
                },
            )
            put(
                "pluginRoot",
                buildJsonObject {
                    put("custom", context.pluginRootCustom)
                    put("pureAscii", context.pluginRootPureAscii)
                    put("writable", context.pluginRootWritable)
                },
            )
            put("pluginLifecycleState", context.pluginLifecycleState)
            put(
                "plugins",
                buildJsonArray {
                    context.plugins.forEach { p ->
                        add(
                            buildJsonObject {
                                put("key", p.key)
                                put("version", p.version)
                                put("minAppVersion", p.minAppVersion)
                                put("enabled", p.enabled)
                                put("loaded", p.loaded)
                                put("requiresBrowser", p.requiresBrowser)
                                put("hasAccount", p.hasAccount)
                                put("isLogged", p.isLogged)
                                put("hasUpdate", p.hasUpdate)
                                if (!p.lastError.isNullOrBlank()) put("lastError", p.lastError)
                            },
                        )
                    }
                },
            )
            put(
                "subscribedRepos",
                buildJsonArray {
                    context.subscribedRepos.forEach { raw ->
                        add(kotlinx.serialization.json.JsonPrimitive(app.gamanga.desktop.source.Http.stripSensitiveQueryParams(raw)))
                    }
                },
            )
            put(
                "nativeCores",
                buildJsonArray {
                    context.nativeCores.forEach { c ->
                        add(
                            buildJsonObject {
                                put("name", c.name)
                                put("loaded", c.loaded)
                                c.abiVersion?.let { put("abiVersion", it) }
                                if (c.detail.isNotBlank()) put("detail", c.detail)
                                if (!c.lastError.isNullOrBlank()) put("lastError", c.lastError)
                                put("liveAllocs", c.liveAllocs)
                            },
                        )
                    }
                },
            )
            context.cefStatus?.let { cef ->
                put(
                    "jcef",
                    buildJsonObject {
                        put("installed", cef.installed)
                        put("started", cef.started)
                        put("startupStage", cef.startupStage)
                        put("pureAsciiPath", cef.pureAsciiPath)
                        put("proxyDrifted", cef.proxyDrifted)
                        put("runtimeBytes", cef.runtimeBytes)
                        put("cacheBytes", cef.cacheBytes)
                    },
                )
            }
            put(
                "ai",
                buildJsonObject {
                    put("translateMode", context.aiTranslateMode)
                    put("translateProvider", context.aiTranslateProvider)
                    put("gpuSafeMode", context.gpuSafeMode)
                    put("installedOcrPacks", buildJsonArray { context.installedOcrPacks.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                    put("installedUpscaleModels", buildJsonArray { context.installedUpscaleModels.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
                },
            )
        }
    }

    private fun buildSummary(context: DiagnosticsContext): String = buildString {
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        val rt = Runtime.getRuntime()
        val usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxHeapMb = rt.maxMemory() / (1024L * 1024L)
        appendLine("Gamanga Diagnostics Summary (V2)")
        appendLine("exportedAt=$now")
        appendLine("version=${context.version}")
        appendLine("pureLocalMode=${context.pureLocalMode}")
        appendLine("os=${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})")
        appendLine("java=${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
        appendLine("jvmHeap=${usedHeapMb}MB/${maxHeapMb}MB threads=${Thread.activeCount()} cores=${rt.availableProcessors()}")
        appendLine("renderBackend=${context.renderBackend}")
        appendLine("proxyEnabled=${context.proxyEnabled} protocol=${context.proxyProtocol} perSourceOverrides=${context.perSourceProxyCount}")
        appendLine("dbSchema=v${context.dbSchemaVersion} journal=${context.dbJournalMode} dbBytes=${context.dbSizeBytes} walBytes=${context.dbWalSizeBytes}")
        appendLine("shelfCount=${context.shelfCount} downloadedChapters=${context.downloadedChapters}")
        appendLine("pageDiskCache=${context.pageCacheCount} files, ${context.pageCacheBytes} bytes")
        appendLine("coverCache=${context.coverCount} files, ${context.coverBytes} bytes")
        appendLine("pluginRoot custom=${context.pluginRootCustom} pureAscii=${context.pluginRootPureAscii} writable=${context.pluginRootWritable}")
        appendLine("plugins state=${context.pluginLifecycleState} count=${context.plugins.size} repos=${context.subscribedRepos.size}")
        context.nativeCores.forEach { c ->
            appendLine("core[${c.name}] loaded=${c.loaded} abi=${c.abiVersion ?: "-"} allocs=${c.liveAllocs} ${c.detail}${c.lastError?.let { " err=$it" }.orEmpty()}")
        }
        context.cefStatus?.let { cef ->
            appendLine("jcef installed=${cef.installed} started=${cef.started} stage=${cef.startupStage} ascii=${cef.pureAsciiPath} proxyDrifted=${cef.proxyDrifted}")
        }
        appendLine("ai mode=${context.aiTranslateMode} provider=${context.aiTranslateProvider} gpuSafeMode=${context.gpuSafeMode} ocrPacks=${context.installedOcrPacks.size} upscaleModels=${context.installedUpscaleModels.size}")
    }
}
