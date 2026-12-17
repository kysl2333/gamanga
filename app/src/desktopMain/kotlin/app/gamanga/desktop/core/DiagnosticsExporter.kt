package app.gamanga.desktop.core

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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
)

data class DiagnosticsExportResult(
    val path: Path,
    val sizeBytes: Long,
    val includedFiles: List<String>,
)

/**
 * 脱敏文本：隐去用户目录、用户名、HTTP 凭据头、JSON 密钥字段与 URL 内联密码。
 */
internal fun sanitizeText(
    text: String,
    userName: String? = System.getProperty("user.name"),
    homeDir: String? = System.getProperty("user.home"),
): String {
    var out = text
    if (!homeDir.isNullOrBlank()) {
        val slash = homeDir.replace('\\', '/')
        val backslash = homeDir.replace('/', '\\')
        val escaped = backslash.replace("\\", "\\\\")
        listOf(escaped, backslash, slash).distinct().forEach { variant ->
            out = out.replace(variant, "%USERPROFILE%", ignoreCase = true)
        }
    }
    out = out.replace(SANITIZE_WIN_USERS_REGEX) { "%USERPROFILE%" }
    out = out.replace(SANITIZE_HOME_REGEX) { "%USERPROFILE%" }
    if (!userName.isNullOrBlank() && userName.length >= 3) {
        out = out.replace(Regex("""\b${Regex.escape(userName)}\b""", RegexOption.IGNORE_CASE), "<user>")
    }
    out = out.replace(SANITIZE_JSON_SECRET_REGEX, "$1***$3")
    out = out.replace(SANITIZE_HEADER_SECRET_REGEX, "$1$2***")
    out = out.replace(SANITIZE_QUERY_SECRET_REGEX, "$1=***")
    out = out.replace(SANITIZE_URL_AUTH_REGEX, "$1***@")
    out = out.replace(SANITIZE_BEARER_REGEX, "$1 ***")
    out = out.replace(SANITIZE_TOKEN_PREFIX_REGEX, "***")
    out = out.replace(SANITIZE_DPAPI_REGEX, "dpapi:v1:***")
    return out
}

private val SANITIZE_WIN_USERS_REGEX =
    Regex("""([A-Za-z]:)?[\\/]{1,2}Users[\\/]{1,2}[^\\/\s"']+""", RegexOption.IGNORE_CASE)
private val SANITIZE_HOME_REGEX = Regex("""/home/[^/\s"']+""")
private val SANITIZE_JSON_SECRET_REGEX =
    Regex("""(?im)("(?:cookie|set-cookie|authorization|token|password|passwd|secret|api_key|apiKey)"\s*:\s*")([^"]*)(")""")
private val SANITIZE_HEADER_SECRET_REGEX =
    Regex("""(?im)\b(Cookie|Set-Cookie|Authorization|Proxy-Authorization|X-API-Key|X-Image-Ticket)\b(\s*[:=]\s*)([^\r\n"']+)""")
private val SANITIZE_QUERY_SECRET_REGEX =
    Regex("""(?i)\b(token|access_token|password|passwd|secret|api_key|apiKey|auth_key|authKey)=([^&\s"']+)""")
private val SANITIZE_URL_AUTH_REGEX =
    Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\s:@]+:[^/\s@]+@)""")
private val SANITIZE_BEARER_REGEX =
    Regex("""(?i)\b(Bearer)\s+[A-Za-z0-9._~+/=-]{8,}""")
private val SANITIZE_TOKEN_PREFIX_REGEX =
    Regex("""\b(?:sk-[A-Za-z0-9_-]{12,}|ttp-[A-Za-z0-9_-]{12,}|tp-[A-Za-z0-9_-]{12,}|AIza[0-9A-Za-z_-]{20,})\b""")
private val SANITIZE_DPAPI_REGEX = Regex("""dpapi:v1:[A-Za-z0-9+/=]+""")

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

    fun defaultDataDir(): Path = Paths.get(
        System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"),
        "Gamanga",
    )

    fun defaultLogDir(): Path = defaultDataDir().resolve("logs")

    fun exportZip(
        destZip: Path,
        context: DiagnosticsContext,
        dataDir: Path = defaultDataDir(),
        logDir: Path = defaultLogDir(),
    ): DiagnosticsExportResult {
        destZip.parent?.let { Files.createDirectories(it) }
        val tempZip = destZip.resolveSibling("${destZip.fileName}.part")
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

                val sourcesFile = dataDir.resolve("sources.json")
                val sourcesBody = if (Files.isRegularFile(sourcesFile)) {
                    sanitizeText(Files.readString(sourcesFile, Charsets.UTF_8))
                } else {
                    """{"note":"using built-in default source endpoints"}"""
                }
                writeEntry("sources-sanitized.json", sourcesBody)

                val logs = listOf(
                    "gamanga.log" to GAMANGA_LOG_MAX_BYTES,
                    "gamanga.1.log" to SECONDARY_LOG_MAX_BYTES,
                    "cef.log" to SECONDARY_LOG_MAX_BYTES,
                )
                logs.forEach { (name, limit) ->
                    val f = logDir.resolve(name)
                    if (Files.isRegularFile(f)) {
                        val content = sanitizeText(readTailText(f, limit))
                        writeEntry(name, content)
                    }
                }
            }
            Files.move(tempZip, destZip, StandardCopyOption.REPLACE_EXISTING)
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

    private fun buildSummary(context: DiagnosticsContext): String = buildString {
        val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
        appendLine("Gamanga Diagnostics Summary")
        appendLine("exportedAt=$now")
        appendLine("version=${context.version}")
        appendLine("os=${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})")
        appendLine("java=${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
        appendLine("renderBackend=${context.renderBackend}")
        appendLine("proxyEnabled=${context.proxyEnabled} protocol=${context.proxyProtocol}")
        appendLine("shelfCount=${context.shelfCount} downloadedChapters=${context.downloadedChapters}")
        appendLine("pageDiskCache=${context.pageCacheCount} files, ${context.pageCacheBytes} bytes")
        appendLine("coverCache=${context.coverCount} files, ${context.coverBytes} bytes")
    }
}
