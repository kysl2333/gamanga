package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class SmbShareEntry(
    val name: String,
    val uncPath: String,
)

internal data class MappedNetworkEntry(
    val localDrive: String?,
    val remoteUnc: String,
)

internal class SmbSessionLease internal constructor(
    val shareRoot: String,
    val appOwned: Boolean,
    internal val leaseKey: String,
    internal val tokenId: Long,
    val ownerLabel: String,
) : AutoCloseable {
    private val released = AtomicBoolean(false)

    val isReleased: Boolean get() = released.get()

    fun handOff(newOwnerLabel: String): SmbSessionLease =
        SmbLibraryConnector.handOffLease(this, newOwnerLabel)

    internal fun markTransferred(): Boolean = released.compareAndSet(false, true)

    override fun close() {
        if (released.compareAndSet(false, true)) {
            SmbLibraryConnector.releaseLeaseToken(leaseKey, tokenId)
        }
    }
}

internal data class SmbVerifiedDirectory(
    val path: Path,
    val lease: SmbSessionLease,
)

internal sealed interface SmbConnectOutcome {
    data class DirectDirectory(val path: Path, val lease: SmbSessionLease? = null) : SmbConnectOutcome
    data class HostShares(val host: String, val shares: List<SmbShareEntry>) : SmbConnectOutcome
}

internal interface SmbTransport {
    fun probePortReachable(host: String, timeoutMs: Int = 3_000): Boolean
    fun listExistingConnections(): List<MappedNetworkEntry>?
    fun connectShare(shareRoot: String, username: String?, password: String): Int
    fun disconnectShare(shareRoot: String): Int
    fun listHostShares(host: String): Result<List<SmbShareEntry>>
    fun verifyDirectoryAccessible(uncPath: String): Result<Path>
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

    private const val WIN32_ERROR_SESSION_CREDENTIAL_CONFLICT = 1219
    private const val WIN32_ERROR_NOT_CONNECTED = 2250

    private data class ShareLeaseBucket(
        val canonicalShareRoot: String,
        val appOwned: Boolean,
        val borrowers: MutableMap<Long, String>,
    )

    private val leaseLock = Any()
    private val connectLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val nextLeaseTokenId = AtomicLong(0L)
    private val activeLeases = HashMap<String, ShareLeaseBucket>()
    private val retainedWatchRootLeases = HashMap<String, SmbSessionLease>()

    @Volatile
    internal var transport: SmbTransport = DefaultSmbTransport

    internal fun resetForTesting(customTransport: SmbTransport = DefaultSmbTransport) {
        synchronized(leaseLock) {
            activeLeases.clear()
            retainedWatchRootLeases.clear()
        }
        connectLocks.clear()
        transport = customTransport
    }

    internal fun activeBorrowerCount(shareRoot: String): Int {
        val key = shareRootLeaseKey(shareRoot) ?: return 0
        return synchronized(leaseLock) { activeLeases[key]?.borrowers?.size ?: 0 }
    }

    internal fun isAppOwnedSessionActive(shareRoot: String): Boolean {
        val key = shareRootLeaseKey(shareRoot) ?: return false
        return synchronized(leaseLock) {
            val bucket = activeLeases[key]
            bucket != null && bucket.appOwned && bucket.borrowers.isNotEmpty()
        }
    }

    fun retainLeaseForWatchRoot(shareRoot: String, lease: SmbSessionLease) {
        val key = shareRootLeaseKey(shareRoot) ?: return
        val retained = lease.handOff("watch-root:$shareRoot")
        val previous = synchronized(leaseLock) {
            retainedWatchRootLeases.put(key, retained)
        }
        previous?.close()
    }

    fun releaseWatchRootLease(shareRoot: String) {
        val key = shareRootLeaseKey(shareRoot) ?: return
        val existing = synchronized(leaseLock) {
            retainedWatchRootLeases.remove(key)
        }
        existing?.close()
    }

    fun activeWatchRootLeaseCount(): Int = synchronized(leaseLock) { retainedWatchRootLeases.size }

    fun releaseAllWatchRootLeases() {
        val toClose = synchronized(leaseLock) {
            val copy = retainedWatchRootLeases.values.toList()
            retainedWatchRootLeases.clear()
            copy
        }
        toClose.forEach { lease ->
            runCatching { lease.close() }
        }
    }

    private fun shareRootLeaseKey(shareRoot: String): String? {
        val trimmed = shareRoot.trim().trimEnd('\\', '/')
        if (trimmed.isEmpty()) return null
        val normalized = normalizeSmbUncPath(trimmed) ?: return null
        val parts = normalized.substring(2).split('\\').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        return "\\\\${parts[0]}\\${parts[1]}".lowercase(Locale.ROOT)
    }

    private object DefaultSmbTransport : SmbTransport {
        override fun probePortReachable(host: String, timeoutMs: Int): Boolean =
            probeSmbPortReachable(host, timeoutMs)

        override fun listExistingConnections(): List<MappedNetworkEntry>? = runCatching {
            val nativeMapped = runCatching { NativeArchiveBridge.smbListMapped() }.getOrNull()
            val netUseResult = runCatching { runProcessWithDrain(listOf("net", "use"), 6L) }.getOrNull()
            val netUseEntries = netUseResult?.takeIf { (code, _) -> code == 0 }?.let { (_, rawBytes) ->
                parseNetUseOutput(decodeWindowsCommandOutput(rawBytes), includeIpc = true)
            }
            if (nativeMapped == null && netUseEntries == null) {
                return@runCatching null
            }
            val combined = LinkedHashMap<String, MappedNetworkEntry>()
            (nativeMapped.orEmpty() + netUseEntries.orEmpty()).forEach { entry ->
                val key = "${entry.localDrive.orEmpty()}|${entry.remoteUnc.trim().trimEnd('\\').lowercase(Locale.ROOT)}"
                combined.putIfAbsent(key, entry)
            }
            combined.values.toList()
        }.getOrNull()

        override fun connectShare(shareRoot: String, username: String?, password: String): Int {
            when (val native = NativeArchiveBridge.smbConnectShare(shareRoot, username, password)) {
                is NativeSmbConnectResult.Connected -> return 0
                is NativeSmbConnectResult.Failed -> {
                    AppLog.w("SmbConnector", "native WNetAddConnection2W failed host=$shareRoot win32=${native.win32Error}")
                    return native.win32Error ?: -1
                }
                is NativeSmbConnectResult.Unavailable -> Unit
            }
            // CONSTRAINT: 当原生归档引擎不可用时走 Panama FFM 直接调用 System32 mpr.dll!WNetAddConnection2W，
            // 严禁把用户明文密码拼接进 `net use` 命令行（防命令行明文泄露与 `/` / `*` 开关注入）。
            val win32Err = app.gamanga.desktop.core.Win32FfmInterop.wnetConnectShare(shareRoot, username, password)
            if (win32Err != 0) {
                AppLog.w("SmbConnector", "ffm WNetAddConnection2W failed host=$shareRoot win32=$win32Err")
            }
            return win32Err
        }

        override fun disconnectShare(shareRoot: String): Int =
            app.gamanga.desktop.core.Win32FfmInterop.wnetDisconnectShare(shareRoot, force = false)

        override fun listHostShares(host: String): Result<List<SmbShareEntry>> = runCatching {
            when (val native = NativeArchiveBridge.smbListShares(host)) {
                is NativeSmbSharesResult.Shares -> {
                    if (native.shares.isEmpty()) {
                        error("主机 \\\\$host 下未发现可访问的文件夹共享（可尝试直接输入 \\\\$host\\共享文件夹名）")
                    }
                    return@runCatching native.shares
                }
                is NativeSmbSharesResult.Failed -> {
                    AppLog.w("SmbConnector", "native NetShareEnum failed host=$host win32=${native.win32Error}")
                    error("无法读取主机 \\\\$host 共享列表（Win32 错误 ${native.win32Error ?: "未知"}）：请核对网络或输入凭据，也可以直接填写 \\\\$host\\共享名")
                }
                is NativeSmbSharesResult.Unavailable -> Unit
            }

            val (code, rawBytes) = runProcessWithDrain(listOf("net", "view", "\\\\$host", "/all"), 15L)
                ?: error("扫描主机 \\\\$host 共享超时，请检查局域网连接与 445 端口")
            val text = decodeWindowsCommandOutput(rawBytes)
            if (code != 0) {
                val firstLine = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                AppLog.w("SmbConnector", "net view failed host=$host exit=$code")
                error("无法读取主机 \\\\$host 共享列表：${firstLine ?: "请核对网络或输入凭据，也可以直接填写 \\\\$host\\共享名"}")
            }
            val shares = parseNetViewSharesOutput(host, text)
            if (shares.isEmpty()) {
                error("主机 \\\\$host 下未发现可访问的文件夹共享（可尝试直接输入 \\\\$host\\共享文件夹名）")
            }
            shares
        }

        override fun verifyDirectoryAccessible(uncPath: String): Result<Path> = runCatching {
            val target = Paths.get(uncPath).toAbsolutePath().normalize()
            require(Files.exists(target)) { "访问不到路径 $uncPath，请确认共享已开启且网络畅通" }
            require(Files.isDirectory(target)) { "SMB 目标不是文件夹：$uncPath" }
            runCatching { Files.list(target).use { it.findFirst() } }.getOrElse { err ->
                error("无法读取共享目录内容：${err.message ?: "权限不足或网络中断"}")
            }
            target
        }
    }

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
            return connectAndVerifySmbWithLease(fullUnc, username, password).map { verified ->
                SmbConnectOutcome.DirectDirectory(path = verified.path, lease = verified.lease)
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
        // CONSTRAINT: Win32 NetShareEnum/WNetAddConnection2W are non-interruptible blocking calls;
        // fail fast on unreachable SMB hosts via a 3s TCP 445 probe.
        if (!transport.probePortReachable(cleanHost)) {
            error("连接主机 \\\\$cleanHost 超时，请检查局域网连接与 445 端口")
        }
        val ipcLease = acquireShareLease(
            shareRoot = "\\\\$cleanHost\\IPC$",
            username = username,
            password = password,
            ownerLabel = "probe-ipc",
        )
        try {
            transport.listHostShares(cleanHost).getOrThrow()
        } finally {
            ipcLease.close()
        }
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

    internal fun parseNetUseOutput(output: String, includeIpc: Boolean = false): List<MappedNetworkEntry> {
        val seen = LinkedHashMap<String, MappedNetworkEntry>()
        output.lineSequence().forEach { line ->
            val match = NET_USE_ROW_REGEX.matchEntire(line) ?: return@forEach
            val drive = match.groupValues[1].trim().takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
            val remote = match.groupValues[2].trim().trimEnd('\\')
            if (!includeIpc && remote.endsWith("\\IPC$", ignoreCase = true)) return@forEach
            val key = "${drive.orEmpty()}|${remote.lowercase(Locale.ROOT)}"
            seen.putIfAbsent(key, MappedNetworkEntry(localDrive = drive, remoteUnc = remote))
        }
        return seen.values.toList()
    }

    fun discoverMappedNetworkEntries(): List<MappedNetworkEntry> = runCatching {
        NativeArchiveBridge.smbListMapped()?.let { return@runCatching it }
        val (_, rawBytes) = runProcessWithDrain(listOf("net", "use"), 6L) ?: return emptyList()
        val text = decodeWindowsCommandOutput(rawBytes)
        parseNetUseOutput(text)
    }.getOrDefault(emptyList())

    /**
     * 启动只读子进程并并发排空输出流（上限 1 MiB），防止 Windows 4 KiB 匿名管道写满导致 waitFor 死锁。
     */
    private fun runProcessWithDrain(cmd: List<String>, timeoutSec: Long): Pair<Int, ByteArray>? {
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        val outBuf = java.io.ByteArrayOutputStream()
        val drainThread = Thread({
            runCatching {
                proc.inputStream.use { input ->
                    val chunk = ByteArray(4096)
                    var total = 0
                    val maxBytes = 1024 * 1024
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        val keep = (maxBytes - total).coerceAtMost(n)
                        if (keep > 0) {
                            outBuf.write(chunk, 0, keep)
                            total += keep
                        }
                    }
                }
            }
        }, "smb-proc-drain").apply { isDaemon = true; start() }
        val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            drainThread.join(500)
            return null
        }
        drainThread.join(1_000)
        return proc.exitValue() to outBuf.toByteArray()
    }

    fun connectAndVerifySmbWithLease(
        rawAddress: String,
        username: String? = null,
        password: String? = null,
    ): Result<SmbVerifiedDirectory> = runCatching {
        val unc = normalizeSmbUncPath(rawAddress)
            ?: error("SMB 共享地址格式无效，请使用 \\\\主机或IP\\共享名 或 smb://主机/共享名")
        val shareRoot = extractSmbShareRoot(unc)
            ?: error("无法解析 SMB 共享根目录")

        val lease = acquireShareLease(
            shareRoot = shareRoot,
            username = username,
            password = password,
            ownerLabel = "verify-share",
        )
        try {
            val target = transport.verifyDirectoryAccessible(unc).getOrThrow()
            SmbVerifiedDirectory(path = target, lease = lease)
        } catch (t: Throwable) {
            lease.close()
            throw t
        }
    }

    fun connectAndVerifySmb(
        rawAddress: String,
        username: String? = null,
        password: String? = null,
    ): Result<Path> = connectAndVerifySmbWithLease(rawAddress, username, password).map { verified ->
        verified.lease.use { verified.path }
    }

    private fun acquireShareLease(
        shareRoot: String,
        username: String?,
        password: String?,
        ownerLabel: String,
    ): SmbSessionLease {
        val canonicalRoot = shareRoot.trim().trimEnd('\\', '/')
        val key = shareRootLeaseKey(canonicalRoot) ?: canonicalRoot.lowercase(Locale.ROOT)
        val cleanUser = username?.trim()?.takeIf { it.isNotEmpty() }
        val rawPass = password.orEmpty()

        synchronized(leaseLock) {
            val existing = activeLeases[key]
            if (existing != null) {
                val tokenId = nextLeaseTokenId.incrementAndGet()
                existing.borrowers[tokenId] = ownerLabel
                return SmbSessionLease(
                    shareRoot = existing.canonicalShareRoot,
                    appOwned = existing.appOwned,
                    leaseKey = key,
                    tokenId = tokenId,
                    ownerLabel = ownerLabel,
                )
            }
        }

        if (cleanUser == null && rawPass.isEmpty()) {
            return SmbSessionLease(
                shareRoot = canonicalRoot,
                appOwned = false,
                leaseKey = key,
                tokenId = 0L,
                ownerLabel = ownerLabel,
            )
        }

        val keyConnectLock = connectLocks.computeIfAbsent(key) { Any() }
        synchronized(keyConnectLock) {
            synchronized(leaseLock) {
                val existing = activeLeases[key]
                if (existing != null) {
                    val tokenId = nextLeaseTokenId.incrementAndGet()
                    existing.borrowers[tokenId] = ownerLabel
                    return SmbSessionLease(
                        shareRoot = existing.canonicalShareRoot,
                        appOwned = existing.appOwned,
                        leaseKey = key,
                        tokenId = tokenId,
                        ownerLabel = ownerLabel,
                    )
                }
            }

            val host = extractHostFromShareRoot(canonicalRoot)
            if (host != null && !transport.probePortReachable(host)) {
                error("SMB 连接超时：无法访问主机 \\\\$host 的 445 端口")
            }

            // CONSTRAINT: 在建立会话前先探测系统已有连接/映射盘；对非应用创建的既有会话或枚举失败归属不明的会话
            // 保守标记为非应用独占，避免探测结束或取消导入时误断开用户工作盘符。
            val existingConnections = transport.listExistingConnections()
            val ownershipKnown = existingConnections != null
            val preExisting = existingConnections?.any { entry ->
                val entryKey = shareRootLeaseKey(entry.remoteUnc)
                entryKey != null && entryKey == key
            } == true
            if (preExisting) {
                val tokenId = nextLeaseTokenId.incrementAndGet()
                synchronized(leaseLock) {
                    val bucket = activeLeases.getOrPut(key) {
                        ShareLeaseBucket(
                            canonicalShareRoot = canonicalRoot,
                            appOwned = false,
                            borrowers = LinkedHashMap(),
                        )
                    }
                    bucket.borrowers[tokenId] = ownerLabel
                    return SmbSessionLease(
                        shareRoot = bucket.canonicalShareRoot,
                        appOwned = bucket.appOwned,
                        leaseKey = key,
                        tokenId = tokenId,
                        ownerLabel = ownerLabel,
                    )
                }
            }

            val win32Err = transport.connectShare(canonicalRoot, cleanUser, rawPass)
            if (win32Err != 0) {
                if (win32Err == WIN32_ERROR_SESSION_CREDENTIAL_CONFLICT) {
                    error("该主机已存在其他 SMB 会话（Win32 错误 1219），请先在系统中断开旧连接后重试")
                }
                error("SMB 认证失败（Win32 错误 $win32Err）：请核对用户名与密码")
            }

            val tokenId = nextLeaseTokenId.incrementAndGet()
            synchronized(leaseLock) {
                val bucket = activeLeases.getOrPut(key) {
                    ShareLeaseBucket(
                        canonicalShareRoot = canonicalRoot,
                        appOwned = ownershipKnown,
                        borrowers = LinkedHashMap(),
                    )
                }
                bucket.borrowers[tokenId] = ownerLabel
                return SmbSessionLease(
                    shareRoot = bucket.canonicalShareRoot,
                    appOwned = bucket.appOwned,
                    leaseKey = key,
                    tokenId = tokenId,
                    ownerLabel = ownerLabel,
                )
            }
        }
    }

    internal fun handOffLease(lease: SmbSessionLease, newOwnerLabel: String): SmbSessionLease {
        synchronized(leaseLock) {
            check(lease.markTransferred()) { "SMB session lease already released or transferred" }
            if (lease.tokenId == 0L) {
                return SmbSessionLease(
                    shareRoot = lease.shareRoot,
                    appOwned = false,
                    leaseKey = lease.leaseKey,
                    tokenId = 0L,
                    ownerLabel = newOwnerLabel,
                )
            }
            val bucket = activeLeases[lease.leaseKey]
                ?: error("SMB session lease bucket no longer active for ${lease.shareRoot}")
            val newTokenId = nextLeaseTokenId.incrementAndGet()
            bucket.borrowers[newTokenId] = newOwnerLabel
            bucket.borrowers.remove(lease.tokenId)
            return SmbSessionLease(
                shareRoot = bucket.canonicalShareRoot,
                appOwned = bucket.appOwned,
                leaseKey = lease.leaseKey,
                tokenId = newTokenId,
                ownerLabel = newOwnerLabel,
            )
        }
    }

    internal fun releaseLeaseToken(leaseKey: String, tokenId: Long) {
        if (tokenId == 0L) return
        val shareToDisconnect: String? = synchronized(leaseLock) {
            val bucket = activeLeases[leaseKey] ?: return@synchronized null
            bucket.borrowers.remove(tokenId)
            if (bucket.borrowers.isEmpty()) {
                activeLeases.remove(leaseKey)
                if (bucket.appOwned) bucket.canonicalShareRoot else null
            } else {
                null
            }
        }
        if (shareToDisconnect != null) {
            val rc = runCatching { transport.disconnectShare(shareToDisconnect) }.getOrDefault(-1)
            if (rc != 0 && rc != WIN32_ERROR_NOT_CONNECTED) {
                AppLog.w("SmbConnector", "disconnect SMB session returned win32=$rc share=$shareToDisconnect")
            }
        }
    }

    private fun probeSmbPortReachable(host: String, timeoutMs: Int = 3_000): Boolean {
        val addrs = try {
            InetAddress.getAllByName(host)
        } catch (_: UnknownHostException) {
            // CONSTRAINT: Defer NetBIOS/LLMNR short-name resolution to Windows native SMB.
            return true
        } catch (_: Throwable) {
            return false
        }
        val ordered = addrs.sortedBy { if (it is Inet4Address) 0 else 1 }
        val deadlineNs = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        for (addr in ordered) {
            val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) break
            val connected = runCatching {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress(addr, 445), remainingMs.coerceAtLeast(200))
                    true
                }
            }.getOrDefault(false)
            if (connected) return true
        }
        return false
    }

    private fun extractHostFromShareRoot(shareRoot: String): String? {
        val trimmed = shareRoot.trim().removePrefix("\\\\")
        val sep = trimmed.indexOf('\\')
        return (if (sep > 0) trimmed.substring(0, sep) else trimmed).takeIf { it.isNotBlank() }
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
