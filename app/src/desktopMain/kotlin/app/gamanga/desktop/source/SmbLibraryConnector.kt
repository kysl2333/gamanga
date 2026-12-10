package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class SmbShareEntry(
    val name: String,
    val uncPath: String,
)

internal data class MappedNetworkEntry(
    val localDrive: String?,
    val remoteUnc: String,
)

internal sealed interface SmbConnectOutcome {
    data class DirectDirectory(val path: Path) : SmbConnectOutcome
    data class HostShares(val host: String, val shares: List<SmbShareEntry>) : SmbConnectOutcome
}

/**
 * SMB / CIFS 网络共享连接、主机共享枚举与网络驱动器发现工具。
 *
 * CONSTRAINT: 认证命令参数与异常日志严禁输出用户密码明文。
 */
internal object SmbLibraryConnector {

    private val HOST_VALID_REGEX = Regex("""^[A-Za-z0-9._-]+(?::\d+)?$""")
    private val NET_VIEW_DISK_REGEX = Regex("""^\s*(.+?)\s+(?:Disk|磁盘)(?:\s+.*)?$""", RegexOption.IGNORE_CASE)
    private val NET_USE_ROW_REGEX = Regex("""^\s*(?:\S+\s+)?([A-Za-z]:)?\s*(\\\\[^\r\n]+?)(?:\s{2,}.*|\s+Microsoft Windows Network.*)?$""")

    fun isUncPath(path: Path?): Boolean {
        if (path == null) return false
        return path.toString().startsWith("\\\\")
    }

    fun normalizeSmbHostOnly(raw: String): String? {
        var text = raw.trim().trim('"', '\'')
        if (text.isEmpty()) return null
        if (text.startsWith("smb://", ignoreCase = true)) {
            text = text.substring(6)
        } else if (text.startsWith("\\\\") || text.startsWith("//")) {
            text = text.substring(2)
        }
        text = text.trim('/', '\\')
        if (text.isEmpty() || '/' in text || '\\' in text || ':' in text) return null
        return if (HOST_VALID_REGEX.matches(text)) text else null
    }

    fun normalizeSmbUncPath(raw: String): String? {
        var text = raw.trim().trim('"', '\'')
        if (text.isEmpty()) return null
        if (text.startsWith("smb://", ignoreCase = true)) {
            text = "\\\\" + text.substring(6)
        } else if (text.startsWith("//")) {
            text = "\\\\" + text.substring(2)
        }
        text = text.replace('/', '\\')
        if (!text.startsWith("\\\\")) return null
        val parts = text.substring(2).split('\\').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val host = parts[0]
        if (!HOST_VALID_REGEX.matches(host)) return null
        return "\\\\" + parts.joinToString("\\")
    }

    fun extractSmbShareRoot(uncPath: String): String? {
        val norm = normalizeSmbUncPath(uncPath) ?: return null
        val parts = norm.substring(2).split('\\').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        return "\\\\${parts[0]}\\${parts[1]}"
    }

    fun connectHostOrShare(
        rawAddress: String,
        username: String? = null,
        password: String? = null,
    ): Result<SmbConnectOutcome> {
        val fullUnc = normalizeSmbUncPath(rawAddress)
        if (fullUnc != null) {
            return connectAndVerifySmb(fullUnc, username, password).map {
                SmbConnectOutcome.DirectDirectory(it)
            }
        }
        val host = normalizeSmbHostOnly(rawAddress)
            ?: return Result.failure(IllegalArgumentException("地址格式无效，请填写主机 IP（如 192.168.1.10）或共享路径 \\\\主机\\共享名"))
        return listHostShares(host, username, password).map { shares ->
            SmbConnectOutcome.HostShares(host = host, shares = shares)
        }
    }

    fun listHostShares(
        host: String,
        username: String? = null,
        password: String? = null,
    ): Result<List<SmbShareEntry>> = runCatching {
        val cleanHost = normalizeSmbHostOnly(host) ?: error("主机地址无效：$host")
        authenticateShareIfNeeded("\\\\$cleanHost\\IPC$", username, password)

        val proc = ProcessBuilder("net", "view", "\\\\$cleanHost", "/all")
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(15, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            error("扫描主机 \\\\$cleanHost 共享超时，请检查局域网连接与 445 端口")
        }
        val rawBytes = proc.inputStream.use { it.readBytes() }
        val text = decodeWindowsCommandOutput(rawBytes)
        val code = proc.exitValue()
        if (code != 0) {
            val firstLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            AppLog.w("SmbConnector", "net view failed host=$cleanHost exit=$code")
            error("无法读取主机 \\\\$cleanHost 共享列表：${firstLine ?: "请核对网络或输入凭据，也可以直接填写 \\\\$cleanHost\\共享名"}")
        }
        val shares = parseNetViewSharesOutput(cleanHost, text)
        if (shares.isEmpty()) {
            error("主机 \\\\$cleanHost 下未发现可访问的文件夹共享（可尝试直接输入 \\\\$cleanHost\\共享文件夹名）")
        }
        shares
    }

    internal fun parseNetViewSharesOutput(host: String, output: String): List<SmbShareEntry> {
        val cleanHost = host.trim().trim('\\', '/')
        val seen = LinkedHashMap<String, SmbShareEntry>()
        output.lineSequence().forEach { line ->
            val match = NET_VIEW_DISK_REGEX.matchEntire(line) ?: return@forEach
            val shareName = match.groupValues[1].trim()
            if (shareName.isEmpty() || shareName.endsWith("$")) return@forEach
            val key = shareName.lowercase(Locale.ROOT)
            seen.putIfAbsent(key, SmbShareEntry(name = shareName, uncPath = "\\\\$cleanHost\\$shareName"))
        }
        return seen.values.toList()
    }

    internal fun parseNetUseOutput(output: String): List<MappedNetworkEntry> {
        val seen = LinkedHashMap<String, MappedNetworkEntry>()
        output.lineSequence().forEach { line ->
            val match = NET_USE_ROW_REGEX.matchEntire(line) ?: return@forEach
            val drive = match.groupValues[1].trim().takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
            val remote = match.groupValues[2].trim().trimEnd('\\')
            if (remote.endsWith("\\IPC$", ignoreCase = true)) return@forEach
            val key = "${drive.orEmpty()}|${remote.lowercase(Locale.ROOT)}"
            seen.putIfAbsent(key, MappedNetworkEntry(localDrive = drive, remoteUnc = remote))
        }
        return seen.values.toList()
    }

    fun discoverMappedNetworkEntries(): List<MappedNetworkEntry> = runCatching {
        val proc = ProcessBuilder("net", "use")
            .redirectErrorStream(true)
            .start()
        if (!proc.waitFor(6, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return emptyList()
        }
        val text = decodeWindowsCommandOutput(proc.inputStream.use { it.readBytes() })
        parseNetUseOutput(text)
    }.getOrDefault(emptyList())

    fun connectAndVerifySmb(
        rawAddress: String,
        username: String? = null,
        password: String? = null,
    ): Result<Path> = runCatching {
        val unc = normalizeSmbUncPath(rawAddress)
            ?: error("SMB 共享地址格式无效，请使用 \\\\主机或IP\\共享名 或 smb://主机/共享名")
        val shareRoot = extractSmbShareRoot(unc)
            ?: error("无法解析 SMB 共享根目录")

        authenticateShareIfNeeded(shareRoot, username, password)

        val target = Paths.get(unc).toAbsolutePath().normalize()
        require(Files.exists(target)) { "访问不到路径 $unc，请确认共享已开启且网络畅通" }
        require(Files.isDirectory(target)) { "SMB 目标不是文件夹：$unc" }
        runCatching { Files.list(target).use { it.findFirst() } }.getOrElse { err ->
            error("无法读取共享目录内容：${err.message ?: "权限不足或网络中断"}")
        }
        target
    }

    private fun authenticateShareIfNeeded(shareRoot: String, username: String?, password: String?) {
        val cleanUser = username?.trim()?.takeIf { it.isNotEmpty() }
        val rawPass = password.orEmpty()
        if (cleanUser == null && rawPass.isEmpty()) return

        val cmd = buildList {
            add("net")
            add("use")
            add(shareRoot)
            add(rawPass)
            if (cleanUser != null) add("/user:$cleanUser")
            add("/persistent:no")
        }
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(15, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            error("连接 SMB 共享超时，请检查局域网可达性与端口 445")
        }
        val code = proc.exitValue()
        if (code != 0) {
            val msg = decodeWindowsCommandOutput(proc.inputStream.use { it.readBytes() })
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
            AppLog.w("SmbConnector", "net use failed host=$shareRoot exit=$code")
            error("SMB 认证失败（退出码 $code）：${msg ?: "请核对用户名与密码"}")
        }
    }

    internal fun decodeWindowsCommandOutput(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // CONSTRAINT: JDK 21 下 Charset.defaultCharset() 恒为 UTF-8，直接解码中文 Windows 的 OEM/GBK 字节流会触发替换字符乱码。
        // 必须先按严格 UTF-8 解码检查；失败后若系统编码为单字节西文（如英文 Windows 的 Cp1252/windows-1252，
        // 几乎对任意字节流都“严格”通过导致 GBK 被误判成乱码），需先尝试 GB18030/GBK 再回退到系统编码。
        decodeStrictly(bytes, StandardCharsets.UTF_8)?.let { return it }
        val nativeNames = listOfNotNull(
            System.getProperty("native.encoding"),
            System.getProperty("sun.jnu.encoding"),
        ).map { it.trim() }.filter { it.isNotEmpty() }
        val (multiByteNative, singleByteNative) = nativeNames.partition { !isSingleByteWesternCharset(it) }
        val candidates = linkedSetOf<Charset>()
        (multiByteNative + listOf("GB18030", "GBK") + singleByteNative + listOf(Charset.defaultCharset().name()))
            .forEach { name ->
                runCatching { Charset.forName(name) }.getOrNull()?.let { candidates.add(it) }
            }
        candidates.forEach { charset ->
            decodeStrictly(bytes, charset)?.let { return it }
        }
        return candidates
            .map { String(bytes, it) }
            .minByOrNull { text -> text.count { it == '\uFFFD' } }
            ?: String(bytes, Charset.defaultCharset())
    }

    private fun isSingleByteWesternCharset(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("cp125") ||
            lower.startsWith("windows-125") ||
            lower.startsWith("iso-8859-") ||
            lower == "us-ascii" ||
            lower == "ascii"
    }

    private fun decodeStrictly(bytes: ByteArray, charset: Charset): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()
}
