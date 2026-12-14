package app.gamanga.desktop.core

import app.gamanga.desktop.source.NativeArchiveBridge
import app.gamanga.desktop.source.NativeDpapiResult
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * JDK 25 Panama FFM (`java.lang.foreign`) 底层互操作工具与 Windows Win32 原生绑定。
 *
 * 替代 JNA，负责：
 * 1. `SetDllDirectoryW` 与同目录 DLL 预加载（隔离 DirectML / ONNX Runtime / PDFium 搜索路径）；
 * 2. 跨 C-ABI 边界的 UTF-8 字符串、字节缓冲读取与敏感明文零化；
 * 3. `Crypt32.dll` DPAPI 原生回退通道（当 `gamanga_archive_core.dll` 未部署时使用）。
 */
internal object Win32FfmInterop {

    val linker: Linker = Linker.nativeLinker()

    private const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
    private val CAPTURE_LAST_ERROR: Linker.Option = Linker.Option.captureCallState("GetLastError")
    private val CAPTURE_STATE_LAYOUT: MemoryLayout = Linker.Option.captureStateLayout()
    private val GET_LAST_ERROR_HANDLE = CAPTURE_STATE_LAYOUT.varHandle(
        MemoryLayout.PathElement.groupElement("GetLastError"),
    )

    private val DATA_BLOB_LAYOUT = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("cbData"),
        MemoryLayout.paddingLayout(4),
        ValueLayout.ADDRESS.withName("pbData"),
    )
    private const val DATA_BLOB_CB_OFFSET = 0L
    private const val DATA_BLOB_PB_OFFSET = 8L

    private fun loadSystem32Library(dllName: String): SymbolLookup {
        val sysRoot = System.getenv("SystemRoot")?.takeIf { it.isNotBlank() } ?: "C:\\Windows"
        val fullPath = Path.of(sysRoot, "System32", dllName)
        return if (Files.isRegularFile(fullPath)) {
            SymbolLookup.libraryLookup(fullPath, Arena.global())
        } else {
            SymbolLookup.libraryLookup(dllName, Arena.global())
        }
    }

    private val kernel32Lookup: SymbolLookup by lazy {
        loadSystem32Library("kernel32.dll")
    }

    private val crypt32Lookup: SymbolLookup by lazy {
        loadSystem32Library("crypt32.dll")
    }

    private val mprLookup: SymbolLookup by lazy {
        loadSystem32Library("mpr.dll")
    }

    private val NETRESOURCEW_LAYOUT = MemoryLayout.structLayout(
        ValueLayout.JAVA_INT.withName("dwScope"),
        ValueLayout.JAVA_INT.withName("dwType"),
        ValueLayout.JAVA_INT.withName("dwDisplayType"),
        ValueLayout.JAVA_INT.withName("dwUsage"),
        ValueLayout.ADDRESS.withName("lpLocalName"),
        ValueLayout.ADDRESS.withName("lpRemoteName"),
        ValueLayout.ADDRESS.withName("lpComment"),
        ValueLayout.ADDRESS.withName("lpProvider"),
    )
    private const val RESOURCETYPE_DISK = 1

    private val wnetAddConnection2WHandle: MethodHandle by lazy {
        val sym = mprLookup.find("WNetAddConnection2W")
            .orElseThrow { UnsatisfiedLinkError("WNetAddConnection2W not found in mpr.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
            ),
        )
    }

    fun bindRequired(lookup: SymbolLookup, name: String, desc: FunctionDescriptor): MethodHandle {
        val sym = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing native symbol: $name") }
        return linker.downcallHandle(sym, desc)
    }

    fun bindOptional(lookup: SymbolLookup, name: String, desc: FunctionDescriptor): MethodHandle? =
        lookup.find(name).map { linker.downcallHandle(it, desc) }.orElse(null)

    inline fun <T> withDllDirectory(binDir: File, block: () -> T): T =
        synchronized(PluginPaths.nativeDllSearchLock) {
            setDllDirectory(binDir)
            try {
                block()
            } finally {
                setDllDirectory(null)
            }
        }

    private val setDllDirectoryWHandle: MethodHandle by lazy {
        val sym = kernel32Lookup.find("SetDllDirectoryW")
            .orElseThrow { UnsatisfiedLinkError("SetDllDirectoryW not found in kernel32.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
    }

    private val localFreeHandle: MethodHandle by lazy {
        val sym = kernel32Lookup.find("LocalFree")
            .orElseThrow { UnsatisfiedLinkError("LocalFree not found in kernel32.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    private val cryptProtectDataHandle: MethodHandle by lazy {
        val sym = crypt32Lookup.find("CryptProtectData")
            .orElseThrow { UnsatisfiedLinkError("CryptProtectData not found in crypt32.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            ),
            CAPTURE_LAST_ERROR,
        )
    }

    private val cryptUnprotectDataHandle: MethodHandle by lazy {
        val sym = crypt32Lookup.find("CryptUnprotectData")
            .orElseThrow { UnsatisfiedLinkError("CryptUnprotectData not found in crypt32.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            ),
            CAPTURE_LAST_ERROR,
        )
    }

    fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    fun setDllDirectory(binDir: File?) {
        if (!isWindows()) return
        try {
            val ok = if (binDir == null) {
                setDllDirectoryWHandle.invokeExact(MemorySegment.NULL) as Int
            } else {
                Arena.ofConfined().use { arena ->
                    val utf16 = binDir.absolutePath.toByteArray(StandardCharsets.UTF_16LE)
                    val seg = arena.allocate((utf16.size + 2).toLong(), 2L)
                    if (utf16.isNotEmpty()) {
                        MemorySegment.copy(utf16, 0, seg, ValueLayout.JAVA_BYTE, 0L, utf16.size)
                    }
                    seg.set(ValueLayout.JAVA_SHORT, utf16.size.toLong(), 0.toShort())
                    setDllDirectoryWHandle.invokeExact(seg) as Int
                }
            }
            if (ok == 0) {
                AppLog.w("Win32Ffm", "SetDllDirectoryW 返回失败（target=${binDir?.name ?: "null"}）")
            }
        } catch (t: Throwable) {
            AppLog.w("Win32Ffm", "SetDllDirectoryW 调用异常：${t.message}")
        }
    }

    fun preloadDll(file: File): SymbolLookup? {
        if (!file.isFile) return null
        return runCatching {
            SymbolLookup.libraryLookup(file.toPath(), Arena.global())
        }.getOrNull()
    }

    fun allocUtf8CString(arena: Arena, value: String): MemorySegment =
        arena.allocateFrom(value, StandardCharsets.UTF_8)

    fun allocUtf8SecretCString(arena: Arena, value: String): MemorySegment {
        val encoded = value.toByteArray(StandardCharsets.UTF_8)
        return try {
            val seg = arena.allocate((encoded.size + 1).toLong(), 1L)
            if (encoded.isNotEmpty()) {
                MemorySegment.copy(encoded, 0, seg, ValueLayout.JAVA_BYTE, 0L, encoded.size)
            }
            seg.set(ValueLayout.JAVA_BYTE, encoded.size.toLong(), 0.toByte())
            seg
        } finally {
            encoded.fill(0)
        }
    }

    fun allocBytes(arena: Arena, bytes: ByteArray): MemorySegment {
        if (bytes.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(bytes.size.toLong(), 1L)
        MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0L, bytes.size)
        return seg
    }

    fun readCStringUtf8(ptr: MemorySegment): String {
        if (ptr == MemorySegment.NULL) {
            throw IllegalStateException("Null native C string pointer")
        }
        return ptr.reinterpret(Long.MAX_VALUE).getString(0L, StandardCharsets.UTF_8)
    }

    fun readNativeBytes(ptr: MemorySegment, len: Long): ByteArray {
        if (len == 0L) return ByteArray(0)
        if (len < 0L || len > Int.MAX_VALUE.toLong()) {
            throw IllegalStateException("Invalid native buffer length: $len")
        }
        if (ptr == MemorySegment.NULL) {
            throw IllegalStateException("Null native buffer pointer for length $len")
        }
        return ptr.reinterpret(len).toArray(ValueLayout.JAVA_BYTE)
    }

    fun zeroizeNativeBytes(ptr: MemorySegment, len: Long) {
        if (ptr == MemorySegment.NULL || len <= 0L) return
        ptr.reinterpret(len).fill(0)
    }

    fun dpapiProtect(plain: ByteArray): ByteArray =
        callWin32Dpapi(plain, protect = true)

    fun dpapiUnprotect(cipher: ByteArray): ByteArray =
        callWin32Dpapi(cipher, protect = false)

    private fun callWin32Dpapi(input: ByteArray, protect: Boolean): ByteArray {
        check(isWindows()) { "Windows DPAPI is only supported on Windows" }
        Arena.ofConfined().use { arena ->
            val inData = if (input.isNotEmpty()) {
                val seg = arena.allocate(input.size.toLong(), 1L)
                MemorySegment.copy(input, 0, seg, ValueLayout.JAVA_BYTE, 0L, input.size)
                seg
            } else {
                // CONSTRAINT: Win32 CryptProtectData rejects pbData == NULL even when cbData == 0.
                arena.allocate(1L, 1L)
            }
            val inBlob = arena.allocate(DATA_BLOB_LAYOUT)
            inBlob.set(ValueLayout.JAVA_INT, DATA_BLOB_CB_OFFSET, input.size)
            inBlob.set(ValueLayout.ADDRESS, DATA_BLOB_PB_OFFSET, inData)

            val outBlob = arena.allocate(DATA_BLOB_LAYOUT)
            outBlob.set(ValueLayout.JAVA_INT, DATA_BLOB_CB_OFFSET, 0)
            outBlob.set(ValueLayout.ADDRESS, DATA_BLOB_PB_OFFSET, MemorySegment.NULL)
            val captureState = arena.allocate(CAPTURE_STATE_LAYOUT)

            return try {
                val ok = if (protect) {
                    cryptProtectDataHandle.invokeExact(
                        captureState,
                        inBlob,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                        CRYPTPROTECT_UI_FORBIDDEN,
                        outBlob,
                    ) as Int
                } else {
                    cryptUnprotectDataHandle.invokeExact(
                        captureState,
                        inBlob,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                        CRYPTPROTECT_UI_FORBIDDEN,
                        outBlob,
                    ) as Int
                }
                val outLen = Integer.toUnsignedLong(outBlob.get(ValueLayout.JAVA_INT, DATA_BLOB_CB_OFFSET))
                val outPtr = outBlob.get(ValueLayout.ADDRESS, DATA_BLOB_PB_OFFSET)
                try {
                    if (ok == 0) {
                        val lastError = GET_LAST_ERROR_HANDLE.get(captureState, 0L) as Int
                        val op = if (protect) "CryptProtectData" else "CryptUnprotectData"
                        throw IllegalStateException("Windows $op failed (GetLastError=$lastError)")
                    }
                    if (outLen == 0L) {
                        ByteArray(0)
                    } else {
                        readNativeBytes(outPtr, outLen)
                    }
                } finally {
                    if (outPtr != MemorySegment.NULL) {
                        if (!protect && outLen > 0L) {
                            runCatching { zeroizeNativeBytes(outPtr, outLen) }
                        }
                        runCatching { localFreeHandle.invokeExact(outPtr) as MemorySegment }
                    }
                }
            } finally {
                if (protect && inData != MemorySegment.NULL) {
                    inData.fill(0)
                }
            }
        }
    }

    /** 优先通过原生归档引擎执行 DPAPI 加密，不可用或失败时回退至 System32 crypt32.dll（双路均失败则抛异常，严禁明文降级）。 */
    fun dpapiProtectWithFallback(plain: ByteArray): ByteArray =
        when (val native = NativeArchiveBridge.dpapiProtect(plain)) {
            is NativeDpapiResult.Success -> native.bytes
            is NativeDpapiResult.Failed, is NativeDpapiResult.Unavailable -> dpapiProtect(plain)
        }

    /** 优先通过原生归档引擎执行 DPAPI 解密，不可用或失败时回退至 System32 crypt32.dll。 */
    fun dpapiUnprotectWithFallback(encrypted: ByteArray): ByteArray =
        when (val native = NativeArchiveBridge.dpapiUnprotect(encrypted)) {
            is NativeDpapiResult.Success -> native.bytes
            is NativeDpapiResult.Failed, is NativeDpapiResult.Unavailable -> dpapiUnprotect(encrypted)
        }

    /**
     * 通过 System32 `mpr.dll!WNetAddConnection2W` 直接建立 SMB 会话（Panama FFM 原生回退）。
     *
     * CONSTRAINT: 严禁通过 `net use` 命令行参数传递明文密码（会暴露于进程命令行、审计日志并存在开关参数注入）；
     * off-heap UTF-16LE 密码缓冲用完即在 finally 中清零。返回 Win32 错误码（0 = NO_ERROR）。
     */
    fun wnetConnectShare(shareRoot: String, username: String?, password: String): Int {
        check(isWindows()) { "WNetAddConnection2W 仅支持 Windows" }
        return Arena.ofConfined().use { arena ->
            val remoteSeg = allocUtf16CString(arena, shareRoot)
            val userSeg = username?.takeIf { it.isNotEmpty() }?.let { allocUtf16CString(arena, it) } ?: MemorySegment.NULL
            val passSeg = allocUtf16SecretCString(arena, password)
            try {
                val res = arena.allocate(NETRESOURCEW_LAYOUT)
                res.fill(0)
                res.set(ValueLayout.JAVA_INT, 4L, RESOURCETYPE_DISK)
                res.set(ValueLayout.ADDRESS, 16L, MemorySegment.NULL)
                res.set(ValueLayout.ADDRESS, 24L, remoteSeg)
                res.set(ValueLayout.ADDRESS, 32L, MemorySegment.NULL)
                res.set(ValueLayout.ADDRESS, 40L, MemorySegment.NULL)
                wnetAddConnection2WHandle.invokeExact(res, passSeg, userSeg, 0) as Int
            } finally {
                if (passSeg != MemorySegment.NULL) passSeg.fill(0)
                if (userSeg != MemorySegment.NULL) userSeg.fill(0)
            }
        }
    }

    private fun allocUtf16CString(arena: Arena, value: String): MemorySegment {
        val utf16 = value.toByteArray(StandardCharsets.UTF_16LE)
        val seg = arena.allocate((utf16.size + 2).toLong(), 2L)
        if (utf16.isNotEmpty()) {
            MemorySegment.copy(utf16, 0, seg, ValueLayout.JAVA_BYTE, 0L, utf16.size)
        }
        seg.set(ValueLayout.JAVA_SHORT, utf16.size.toLong(), 0.toShort())
        return seg
    }

    private fun allocUtf16SecretCString(arena: Arena, value: String): MemorySegment {
        val utf16 = value.toByteArray(StandardCharsets.UTF_16LE)
        return try {
            val seg = arena.allocate((utf16.size + 2).toLong(), 2L)
            if (utf16.isNotEmpty()) {
                MemorySegment.copy(utf16, 0, seg, ValueLayout.JAVA_BYTE, 0L, utf16.size)
            }
            seg.set(ValueLayout.JAVA_SHORT, utf16.size.toLong(), 0.toShort())
            seg
        } finally {
            utf16.fill(0)
        }
    }
}
