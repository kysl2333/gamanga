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

internal data class GpuVramInfo(
    val budgetBytes: Long,
    val currentUsageBytes: Long,
    val dedicatedTotalBytes: Long,
    val sharedSystemBytes: Long = 0L,
    val vendorId: Int = 0,
    val isIntegratedUma: Boolean = false,
    val adapterName: String = "",
    val hasLocalMemoryInfo: Boolean = true,
) {
    val availableBytes: Long
        get() = (budgetBytes - currentUsageBytes).coerceAtLeast(0L)

    val availableBytesOrNull: Long?
        get() = if (hasLocalMemoryInfo) availableBytes else null
}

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

    private val user32Lookup: SymbolLookup by lazy {
        loadSystem32Library("user32.dll")
    }

    private val advapi32Lookup: SymbolLookup? by lazy {
        runCatching { loadSystem32Library("advapi32.dll") }.getOrNull()
    }

    private val shell32Lookup: SymbolLookup? by lazy {
        runCatching { loadSystem32Library("shell32.dll") }.getOrNull()
    }

    private val dwmapiLookup: SymbolLookup? by lazy {
        runCatching { loadSystem32Library("dwmapi.dll") }.getOrNull()
    }

    private val dxgiLookup: SymbolLookup? by lazy {
        runCatching { loadSystem32Library("dxgi.dll") }.getOrNull()
    }

    private val d3d12Lookup: SymbolLookup? by lazy {
        runCatching { loadSystem32Library("d3d12.dll") }.getOrNull()
    }

    private val createDxgiFactory1Handle: MethodHandle? by lazy {
        val lookup = dxgiLookup ?: return@lazy null
        bindOptional(
            lookup,
            "CreateDXGIFactory1",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val d3d12CreateDeviceHandle: MethodHandle? by lazy {
        val lookup = d3d12Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "D3D12CreateDevice",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    // IID_IDXGIFactory1 = {770aae78-f26f-4dba-a829-253c83d1b387}
    private val IID_IDXGIFACTORY1 = byteArrayOf(
        0x78, 0xae.toByte(), 0x0a, 0x77,
        0x6f, 0xf2.toByte(),
        0xba.toByte(), 0x4d,
        0xa8.toByte(), 0x29, 0x25, 0x3c, 0x83.toByte(), 0xd1.toByte(), 0xb3.toByte(), 0x87.toByte(),
    )

    // IID_IDXGIFactory6 = {c1b6694f-ff09-44a9-b03c-77900a0a1d17}
    private val IID_IDXGIFACTORY6 = byteArrayOf(
        0x4f, 0x69, 0xb6.toByte(), 0xc1.toByte(),
        0x09, 0xff.toByte(),
        0xa9.toByte(), 0x44,
        0xb0.toByte(), 0x3c, 0x77, 0x90.toByte(), 0x0a, 0x0a, 0x1d, 0x17,
    )

    // IID_IDXGIAdapter3 = {645967a4-1392-4310-a798-8053ce3e93fd}
    private val IID_IDXGIADAPTER3 = byteArrayOf(
        0xa4.toByte(), 0x67, 0x59, 0x64,
        0x92.toByte(), 0x13,
        0x10, 0x43,
        0xa7.toByte(), 0x98.toByte(), 0x80.toByte(), 0x53, 0xce.toByte(), 0x3e, 0x93.toByte(), 0xfd.toByte(),
    )

    // IID_ID3D12Device = {189819f1-1db6-4b57-be54-1821339b85f7}
    private val IID_ID3D12DEVICE = byteArrayOf(
        0xf1.toByte(), 0x19, 0x98.toByte(), 0x18,
        0xb6.toByte(), 0x1d,
        0x57, 0x4b,
        0xbe.toByte(), 0x54, 0x18, 0x21, 0x33, 0x9b.toByte(), 0x85.toByte(), 0xf7.toByte(),
    )

    private const val DXGI_ADAPTER_FLAG_SOFTWARE = 0x2
    private const val DXGI_MEMORY_SEGMENT_GROUP_LOCAL = 0
    private const val DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE = 2
    private const val D3D_FEATURE_LEVEL_11_0 = 0xB000
    private const val ID3D12DEVICE_CHECK_FEATURE_SUPPORT_SLOT = 13
    private const val D3D12_FEATURE_ARCHITECTURE = 0
    private const val D3D12_FEATURE_ARCHITECTURE1 = 16
    private const val D3D12_ARCH0_SIZE = 16L
    private const val D3D12_ARCH1_SIZE = 20L
    private const val D3D12_ARCH_UMA_OFFSET = 8L
    private const val DXGI_ADAPTER_DESC1_SIZE = 312L
    private const val DXGI_ADAPTER_DESC1_DESC_BYTES = 256L
    private const val DXGI_ADAPTER_DESC1_VENDOR_OFFSET = 256L
    private const val DXGI_ADAPTER_DESC1_DEDICATED_OFFSET = 272L
    private const val DXGI_ADAPTER_DESC1_SHARED_OFFSET = 288L
    private const val DXGI_ADAPTER_DESC1_LUID_OFFSET = 296L
    private const val DXGI_ADAPTER_DESC1_FLAGS_OFFSET = 304L
    private const val DXGI_QUERY_VIDEO_MEMORY_INFO_SIZE = 32L
    private const val MIB_BYTES = 1024L * 1024L
    private const val LOW_DEDICATED_UMA_MAX_BYTES = 512L * MIB_BYTES
    private const val MID_DEDICATED_UMA_MAX_BYTES = 2560L * MIB_BYTES
    // 三态缓存：1 = UMA，0 = 非 UMA，-1 = D3D12 不可用/探测失败（避免每页重复创建设备）。
    private val d3d12UmaByLuid = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /**
     * 判断 DXGI 硬件适配器是否为统一内存架构核显（iGPU/APU）。
     * CONSTRAINT: 优先采用 `D3D12_FEATURE_ARCHITECTURE1.UMA` 硬件真值；仅当 D3D12 不可用时退回纯内存比例兜底，
     * 严禁维护显卡厂商或型号字符串名单；逻辑须与 `sidecar/ocr-worker/src/dxgi.rs::classify_integrated_uma` 保持一致。
     */
    internal fun classifyIntegratedUma(
        d3d12Uma: Boolean?,
        dedicatedBytes: Long,
        sharedBytes: Long,
    ): Boolean {
        if (d3d12Uma != null) return d3d12Uma
        if (dedicatedBytes <= LOW_DEDICATED_UMA_MAX_BYTES) return true
        val twiceDedicated = dedicatedBytes.coerceAtLeast(0L).let { d ->
            if (d > Long.MAX_VALUE / 2L) Long.MAX_VALUE else d * 2L
        }
        return dedicatedBytes <= MID_DEDICATED_UMA_MAX_BYTES && sharedBytes >= twiceDedicated
    }

    @Volatile
    private var ramProbeWarned = false

    fun queryTotalSystemRamBytes(): Long = runCatching {
        val osBean = java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        if (osBean is com.sun.management.OperatingSystemMXBean) {
            osBean.totalMemorySize
        } else {
            if (!ramProbeWarned) {
                ramProbeWarned = true
                AppLog.w("Win32Ffm", "OperatingSystemMXBean 未实现 com.sun.management 扩展，系统内存探测回退为 0")
            }
            0L
        }
    }.getOrElse { e ->
        if (!ramProbeWarned) {
            ramProbeWarned = true
            AppLog.w("Win32Ffm", "系统总内存探测失败（可能缺失 jdk.management 模块）: ${e.message}")
        }
        0L
    }

    private fun decodeDxgiDescription(desc1: MemorySegment): String {
        val bytes = ByteArray(DXGI_ADAPTER_DESC1_DESC_BYTES.toInt())
        MemorySegment.copy(desc1, ValueLayout.JAVA_BYTE, 0L, bytes, 0, bytes.size)
        var end = 0
        while (end + 1 < bytes.size) {
            if (bytes[end] == 0.toByte() && bytes[end + 1] == 0.toByte()) break
            end += 2
        }
        return String(bytes, 0, end, StandardCharsets.UTF_16LE).trim()
    }

    private const val SPI_GETCLIENTAREAANIMATION = 0x1042
    private const val RRF_RT_REG_SZ = 0x00000002
    private const val RRF_RT_REG_DWORD = 0x00000010
    private const val KEY_WRITE = 0x20006
    private const val REG_OPTION_NON_VOLATILE = 0
    private const val REG_SZ = 1
    private const val SHCNE_ASSOCCHANGED = 0x08000000
    private const val SHCNF_IDLIST = 0x0000
    private const val KEY_NOTIFY = 0x0010
    private const val REG_NOTIFY_CHANGE_LAST_SET = 0x00000001
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
    private const val DWMWA_USE_IMMERSIVE_DARK_MODE_LEGACY = 19
    private const val PERSONALIZE_SUBKEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"
    private const val APPS_USE_LIGHT_THEME_VALUE = "AppsUseLightTheme"
    private val HKEY_CURRENT_USER: MemorySegment = MemorySegment.ofAddress(-0x7fffffffL)
    private val themeWatcherStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    private val regGetValueWHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegGetValueW",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val regOpenKeyExWHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegOpenKeyExW",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val regNotifyChangeKeyValueHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegNotifyChangeKeyValue",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
            ),
        )
    }

    private val regCloseKeyHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegCloseKey",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
    }

    private val regCreateKeyExWHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegCreateKeyExW",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val regSetValueExWHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegSetValueExW",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
            ),
        )
    }

    private val regDeleteValueWHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegDeleteValueW",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    private val regDeleteTreeWHandle: MethodHandle? by lazy {
        val lookup = advapi32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "RegDeleteTreeW",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    private val shChangeNotifyHandle: MethodHandle? by lazy {
        val lookup = shell32Lookup ?: return@lazy null
        bindOptional(
            lookup,
            "SHChangeNotify",
            FunctionDescriptor.ofVoid(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val findWindowExWHandle: MethodHandle? by lazy {
        bindOptional(
            user32Lookup,
            "FindWindowExW",
            FunctionDescriptor.of(
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val getWindowThreadProcessIdHandle: MethodHandle? by lazy {
        bindOptional(
            user32Lookup,
            "GetWindowThreadProcessId",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    private val dwmSetWindowAttributeHandle: MethodHandle? by lazy {
        val lookup = dwmapiLookup ?: return@lazy null
        bindOptional(
            lookup,
            "DwmSetWindowAttribute",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
            ),
        )
    }

    private val systemParametersInfoWHandle: MethodHandle? by lazy {
        bindOptional(
            user32Lookup,
            "SystemParametersInfoW",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
            ),
        )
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
    // CONSTRAINT: Use RESOURCETYPE_ANY (0) so IPC$ sessions do not fail with ERROR_BAD_DEV_TYPE (66).
    private const val RESOURCETYPE_ANY = 0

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

    private val wnetCancelConnection2WHandle: MethodHandle? by lazy {
        bindOptional(
            mprLookup,
            "WNetCancelConnection2W",
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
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

    private val getCurrentProcessHandle: MethodHandle by lazy {
        val sym = kernel32Lookup.find("GetCurrentProcess")
            .orElseThrow { UnsatisfiedLinkError("GetCurrentProcess not found in kernel32.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(ValueLayout.ADDRESS),
        )
    }

    private val setProcessWorkingSetSizeExHandle: MethodHandle by lazy {
        val sym = kernel32Lookup.find("SetProcessWorkingSetSizeEx")
            .orElseThrow { UnsatisfiedLinkError("SetProcessWorkingSetSizeEx not found in kernel32.dll") }
        linker.downcallHandle(
            sym,
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_LONG,
                ValueLayout.JAVA_INT,
            ),
        )
    }

    /** 提示 Windows 收缩当前进程不再活跃的物理工作集页（不破坏已提交内存，下次访问按需换入）。 */
    fun trimCurrentProcessWorkingSet(): Boolean {
        if (!isWindows()) return false
        return runCatching {
            val proc = getCurrentProcessHandle.invokeExact() as MemorySegment
            if (proc == MemorySegment.NULL) return false
            (setProcessWorkingSetSizeExHandle.invokeExact(proc, -1L, -1L, 0) as Int) != 0
        }.getOrDefault(false)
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

    private const val VRAM_CACHE_TTL_MS = 2_000L
    @Volatile
    private var cachedVramSample: Pair<Long, GpuVramInfo?>? = null

    /**
     * 通过 Windows DXGI 1.6 (`IDXGIFactory6::EnumAdapterByGpuPreference(HIGH_PERFORMANCE)`) 与
     * DXGI 1.4 (`IDXGIAdapter3::QueryVideoMemoryInfo`) 查询主高性能显卡画像与当前进程可用显存。
     *
     * CONSTRAINT: 优先走 `IDXGIFactory6` slot 29 对齐 DirectML `PerformancePreference::HighPerformance`；
     * 仅过滤软件适配器与零内存设备，保留 Intel 0MB/128MB 及 AMD 2GB UMA 核显并准确标记 `isIntegratedUma`。
     */
    fun queryPrimaryGpuVramInfo(): GpuVramInfo? {
        if (!isWindows() || ValueLayout.ADDRESS.byteSize() != 8L) return null
        val nowMs = System.currentTimeMillis()
        cachedVramSample?.let { (ts, info) ->
            if (nowMs - ts in 0L until VRAM_CACHE_TTL_MS) return info
        }
        val createFactory = createDxgiFactory1Handle ?: return null
        val queried = runCatching {
            Arena.ofConfined().use { arena ->
                val iidFactory1 = allocBytes(arena, IID_IDXGIFACTORY1)
                val iidFactory6 = allocBytes(arena, IID_IDXGIFACTORY6)
                val iidAdapter3 = allocBytes(arena, IID_IDXGIADAPTER3)
                val iidD3d12Device = allocBytes(arena, IID_ID3D12DEVICE)
                val factoryOut = arena.allocate(ValueLayout.ADDRESS)
                factoryOut.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
                val hrFactory = createFactory.invokeExact(iidFactory1, factoryOut) as Int
                if (hrFactory < 0) return@use null
                val factory1 = factoryOut.get(ValueLayout.ADDRESS, 0L)
                if (factory1 == MemorySegment.NULL) return@use null

                val adapter3Out = arena.allocate(ValueLayout.ADDRESS)
                val desc1 = arena.allocate(DXGI_ADAPTER_DESC1_SIZE, 8L)
                val memInfo = arena.allocate(DXGI_QUERY_VIDEO_MEMORY_INFO_SIZE, 8L)

                fun queryD3d12AdapterUma(adapter3: MemorySegment, adapterLuid: Long): Boolean? {
                    d3d12UmaByLuid[adapterLuid]?.let { return if (it < 0) null else it != 0 }
                    val createDev = d3d12CreateDeviceHandle ?: run {
                        d3d12UmaByLuid[adapterLuid] = -1
                        return null
                    }
                    val devOut = arena.allocate(ValueLayout.ADDRESS)
                    devOut.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
                    val hrDev = createDev.invokeExact(
                        adapter3,
                        D3D_FEATURE_LEVEL_11_0,
                        iidD3d12Device,
                        devOut,
                    ) as Int
                    if (hrDev < 0) {
                        d3d12UmaByLuid[adapterLuid] = -1
                        return null
                    }
                    val dev = devOut.get(ValueLayout.ADDRESS, 0L)
                    if (dev == MemorySegment.NULL) {
                        d3d12UmaByLuid[adapterLuid] = -1
                        return null
                    }
                    val uma = try {
                        val checkFn = comVtableFnPtr(dev, ID3D12DEVICE_CHECK_FEATURE_SUPPORT_SLOT)
                        val arch1 = arena.allocate(D3D12_ARCH1_SIZE, 4L).apply { fill(0) }
                        val hr1 = comCheckFeatureSupportHandle.invokeExact(
                            checkFn,
                            dev,
                            D3D12_FEATURE_ARCHITECTURE1,
                            arch1,
                            D3D12_ARCH1_SIZE.toInt(),
                        ) as Int
                        if (hr1 >= 0) {
                            arch1.get(ValueLayout.JAVA_INT, D3D12_ARCH_UMA_OFFSET) != 0
                        } else {
                            val arch0 = arena.allocate(D3D12_ARCH0_SIZE, 4L).apply { fill(0) }
                            val hr0 = comCheckFeatureSupportHandle.invokeExact(
                                checkFn,
                                dev,
                                D3D12_FEATURE_ARCHITECTURE,
                                arch0,
                                D3D12_ARCH0_SIZE.toInt(),
                            ) as Int
                            if (hr0 >= 0) arch0.get(ValueLayout.JAVA_INT, D3D12_ARCH_UMA_OFFSET) != 0 else null
                        }
                    } finally {
                        comRelease(dev)
                    }
                    d3d12UmaByLuid[adapterLuid] = when (uma) {
                        true -> 1
                        false -> 0
                        null -> -1
                    }
                    return uma
                }

                fun inspectAdapter3(adapter3: MemorySegment): GpuVramInfo? {
                    desc1.fill(0)
                    val getDesc1Fn = comVtableFnPtr(adapter3, 10)
                    val hrDesc = comGetDesc1Handle.invokeExact(getDesc1Fn, adapter3, desc1) as Int
                    if (hrDesc < 0) return null
                    val flags = desc1.get(ValueLayout.JAVA_INT, DXGI_ADAPTER_DESC1_FLAGS_OFFSET)
                    if ((flags and DXGI_ADAPTER_FLAG_SOFTWARE) != 0) return null
                    val dedicated = desc1.get(ValueLayout.JAVA_LONG, DXGI_ADAPTER_DESC1_DEDICATED_OFFSET).coerceAtLeast(0L)
                    val shared = desc1.get(ValueLayout.JAVA_LONG, DXGI_ADAPTER_DESC1_SHARED_OFFSET).coerceAtLeast(0L)
                    if (dedicated == 0L && shared == 0L) return null
                    val vendorId = desc1.get(ValueLayout.JAVA_INT, DXGI_ADAPTER_DESC1_VENDOR_OFFSET)
                    val luid = desc1.get(ValueLayout.JAVA_LONG, DXGI_ADAPTER_DESC1_LUID_OFFSET)
                    val name = decodeDxgiDescription(desc1)
                    val d3d12Uma = runCatching { queryD3d12AdapterUma(adapter3, luid) }.getOrNull()
                    val isUma = classifyIntegratedUma(d3d12Uma, dedicated, shared)
                    memInfo.fill(0)
                    val queryMemFn = comVtableFnPtr(adapter3, 14)
                    val hrMem = comQueryVideoMemoryInfoHandle.invokeExact(
                        queryMemFn,
                        adapter3,
                        0,
                        DXGI_MEMORY_SEGMENT_GROUP_LOCAL,
                        memInfo,
                    ) as Int
                    val hasMemInfo = hrMem >= 0
                    val budget = if (hasMemInfo) memInfo.get(ValueLayout.JAVA_LONG, 0L).coerceAtLeast(0L) else 0L
                    val usage = if (hasMemInfo) memInfo.get(ValueLayout.JAVA_LONG, 8L).coerceAtLeast(0L) else 0L
                    return GpuVramInfo(
                        budgetBytes = budget,
                        currentUsageBytes = usage,
                        dedicatedTotalBytes = dedicated,
                        sharedSystemBytes = shared,
                        vendorId = vendorId,
                        isIntegratedUma = isUma,
                        adapterName = name,
                        hasLocalMemoryInfo = hasMemInfo,
                    )
                }

                try {
                    // Prefer IDXGIFactory6::EnumAdapterByGpuPreference (vtable slot 29)
                    val factory6Out = arena.allocate(ValueLayout.ADDRESS)
                    factory6Out.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
                    val qiFactoryFn = comVtableFnPtr(factory1, 0)
                    val hrQi6 = comQueryInterfaceHandle.invokeExact(qiFactoryFn, factory1, iidFactory6, factory6Out) as Int
                    val factory6 = if (hrQi6 >= 0) factory6Out.get(ValueLayout.ADDRESS, 0L) else MemorySegment.NULL
                    if (factory6 != MemorySegment.NULL) {
                        try {
                            val enumPrefFn = comVtableFnPtr(factory6, 29)
                            for (idx in 0 until 16) {
                                adapter3Out.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
                                val hrEnum = comEnumAdapterByGpuPreferenceHandle.invokeExact(
                                    enumPrefFn,
                                    factory6,
                                    idx,
                                    DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
                                    iidAdapter3,
                                    adapter3Out,
                                ) as Int
                                if (hrEnum < 0) break
                                val adapter3 = adapter3Out.get(ValueLayout.ADDRESS, 0L)
                                if (adapter3 == MemorySegment.NULL) break
                                val info = try {
                                    inspectAdapter3(adapter3)
                                } finally {
                                    comRelease(adapter3)
                                }
                                if (info != null) return@use info
                            }
                        } finally {
                            comRelease(factory6)
                        }
                    }

                    // Fallback to IDXGIFactory1::EnumAdapters1 on older Windows builds
                    val enumAdapters1Fn = comVtableFnPtr(factory1, 12)
                    val adapterOut = arena.allocate(ValueLayout.ADDRESS)
                    var bestInfo: GpuVramInfo? = null
                    for (idx in 0 until 16) {
                        adapterOut.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
                        val hrEnum = comEnumAdapters1Handle.invokeExact(enumAdapters1Fn, factory1, idx, adapterOut) as Int
                        if (hrEnum < 0) break
                        val adapter1 = adapterOut.get(ValueLayout.ADDRESS, 0L)
                        if (adapter1 == MemorySegment.NULL) break
                        try {
                            adapter3Out.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
                            val qiFn = comVtableFnPtr(adapter1, 0)
                            val hrQi = comQueryInterfaceHandle.invokeExact(qiFn, adapter1, iidAdapter3, adapter3Out) as Int
                            if (hrQi < 0) continue
                            val adapter3 = adapter3Out.get(ValueLayout.ADDRESS, 0L)
                            if (adapter3 == MemorySegment.NULL) continue
                            val info = try {
                                inspectAdapter3(adapter3)
                            } finally {
                                comRelease(adapter3)
                            }
                            if (info != null && (bestInfo == null || info.dedicatedTotalBytes > bestInfo.dedicatedTotalBytes)) {
                                bestInfo = info
                            }
                        } finally {
                            comRelease(adapter1)
                        }
                    }
                    bestInfo
                } finally {
                    comRelease(factory1)
                }
            }
        }.getOrNull()
        cachedVramSample = nowMs to queried
        return queried
    }

    private val comEnumAdapterByGpuPreferenceHandle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val comEnumAdapters1Handle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val comGetDesc1Handle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        )
    }

    private val comQueryInterfaceHandle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val comQueryVideoMemoryInfoHandle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val comCheckFeatureSupportHandle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
            ),
        )
    }

    private val comReleaseHandle: MethodHandle by lazy {
        linker.downcallHandle(
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
    }

    private fun comVtableFnPtr(comPtr: MemorySegment, slotIndex: Int): MemorySegment {
        val vtable = comPtr.reinterpret(8L).get(ValueLayout.ADDRESS, 0L)
        return vtable.reinterpret((slotIndex + 1).toLong() * 8L)
            .get(ValueLayout.ADDRESS, slotIndex.toLong() * 8L)
    }

    private fun comRelease(comPtr: MemorySegment) {
        if (comPtr == MemorySegment.NULL) return
        runCatching {
            val releaseFn = comVtableFnPtr(comPtr, 2)
            comReleaseHandle.invokeExact(releaseFn, comPtr) as Int
        }
    }

    /**
     * 读取 Windows 系统「动画效果」无障碍设置（SPI_GETCLIENTAREAANIMATION = 0x1042）。
     * 非 Windows 或调用失败时安全返回 true（默认保留动画）。
     */
    fun isWindowsClientAreaAnimationEnabled(): Boolean {
        if (!isWindows()) return true
        return runCatching {
            val handle = systemParametersInfoWHandle ?: return@runCatching true
            Arena.ofConfined().use { arena ->
                val outBool = arena.allocate(ValueLayout.JAVA_INT)
                outBool.set(ValueLayout.JAVA_INT, 0L, 1)
                val ok = handle.invokeExact(SPI_GETCLIENTAREAANIMATION, 0, outBool, 0) as Int
                if (ok == 0) true else outBool.get(ValueLayout.JAVA_INT, 0L) != 0
            }
        }.getOrDefault(true)
    }

    /**
     * 读取 Windows 系统应用主题（HKCU\...\Personalize\AppsUseLightTheme）。
     * 非 Windows 或失败时安全返回 true（亮色）。
     */
    fun isWindowsAppsUseLightTheme(): Boolean {
        if (!isWindows()) return true
        return runCatching {
            val handle = regGetValueWHandle ?: return@runCatching true
            Arena.ofConfined().use { arena ->
                val subKeySeg = allocUtf16CString(arena, PERSONALIZE_SUBKEY)
                val valueSeg = allocUtf16CString(arena, APPS_USE_LIGHT_THEME_VALUE)
                val outVal = arena.allocate(ValueLayout.JAVA_INT)
                val cbData = arena.allocate(ValueLayout.JAVA_INT)
                outVal.set(ValueLayout.JAVA_INT, 0L, 1)
                cbData.set(ValueLayout.JAVA_INT, 0L, 4)
                val rc = handle.invokeExact(
                    HKEY_CURRENT_USER,
                    subKeySeg,
                    valueSeg,
                    RRF_RT_REG_DWORD,
                    MemorySegment.NULL,
                    outVal,
                    cbData,
                ) as Int
                if (rc != 0) true else outVal.get(ValueLayout.JAVA_INT, 0L) != 0
            }
        }.getOrDefault(true)
    }

    /**
     * 启动单实例守护线程监听 Windows 深浅色注册表变化，事件驱动零轮询回调 [onLightThemeChanged]。
     */
    fun startWindowsThemeWatcher(onLightThemeChanged: (Boolean) -> Unit) {
        if (!isWindows()) return
        if (!themeWatcherStarted.compareAndSet(false, true)) return
        val openHandle = regOpenKeyExWHandle ?: return
        val notifyHandle = regNotifyChangeKeyValueHandle ?: return
        val closeHandle = regCloseKeyHandle ?: return

        val t = Thread({
            var lastLight = isWindowsAppsUseLightTheme()
            runCatching {
                Arena.ofConfined().use { arena ->
                    val subKeySeg = allocUtf16CString(arena, PERSONALIZE_SUBKEY)
                    val phKey = arena.allocate(ValueLayout.ADDRESS)
                    val openRc = openHandle.invokeExact(
                        HKEY_CURRENT_USER,
                        subKeySeg,
                        0,
                        KEY_NOTIFY,
                        phKey,
                    ) as Int
                    if (openRc != 0) return@use
                    val keyHandle = phKey.get(ValueLayout.ADDRESS, 0L)
                    if (keyHandle == MemorySegment.NULL) return@use
                    try {
                        while (!Thread.currentThread().isInterrupted) {
                            val waitRc = notifyHandle.invokeExact(
                                keyHandle,
                                0,
                                REG_NOTIFY_CHANGE_LAST_SET,
                                MemorySegment.NULL,
                                0,
                            ) as Int
                            if (waitRc != 0) break
                            val nowLight = isWindowsAppsUseLightTheme()
                            if (nowLight != lastLight) {
                                lastLight = nowLight
                                runCatching { onLightThemeChanged(nowLight) }
                            }
                        }
                    } finally {
                        runCatching { closeHandle.invokeExact(keyHandle) as Int }
                    }
                }
            }
        }, "gamanga-win-theme-watcher")
        t.isDaemon = true
        t.start()
    }

    /**
     * 通过 `dwmapi.dll!DwmSetWindowAttribute` 同步当前进程全部顶层窗口的暗色标题栏/边框帧。
     */
    fun applyWindowsDarkModeToProcessWindows(dark: Boolean) {
        if (!isWindows()) return
        runCatching {
            val findWin = findWindowExWHandle ?: return@runCatching
            val getPid = getWindowThreadProcessIdHandle ?: return@runCatching
            val setAttr = dwmSetWindowAttributeHandle ?: return@runCatching
            val currentPid = ProcessHandle.current().pid().toInt()
            Arena.ofConfined().use { arena ->
                val pidOut = arena.allocate(ValueLayout.JAVA_INT)
                val attrVal = arena.allocate(ValueLayout.JAVA_INT)
                attrVal.set(ValueLayout.JAVA_INT, 0L, if (dark) 1 else 0)
                var child = MemorySegment.NULL
                var guard = 0
                while (guard++ < 4096) {
                    val hwnd = findWin.invokeExact(
                        MemorySegment.NULL,
                        child,
                        MemorySegment.NULL,
                        MemorySegment.NULL,
                    ) as MemorySegment
                    if (hwnd == MemorySegment.NULL || hwnd.address() == 0L) break
                    child = hwnd
                    pidOut.set(ValueLayout.JAVA_INT, 0L, 0)
                    getPid.invokeExact(hwnd, pidOut) as Int
                    if (pidOut.get(ValueLayout.JAVA_INT, 0L) == currentPid) {
                        val hr = setAttr.invokeExact(
                            hwnd,
                            DWMWA_USE_IMMERSIVE_DARK_MODE,
                            attrVal,
                            4,
                        ) as Int
                        if (hr < 0) {
                            setAttr.invokeExact(
                                hwnd,
                                DWMWA_USE_IMMERSIVE_DARK_MODE_LEGACY,
                                attrVal,
                                4,
                            ) as Int
                        }
                    }
                }
            }
        }
    }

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
                res.set(ValueLayout.JAVA_INT, 4L, RESOURCETYPE_ANY)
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

    /**
     * 通过 System32 `mpr.dll!WNetCancelConnection2W` 释放应用创建的临时 SMB 会话。
     *
     * CONSTRAINT: 默认 `force = false`，绝不强制断开仍有打开文件句柄的会话。
     */
    fun wnetDisconnectShare(shareRoot: String, force: Boolean = false): Int {
        if (!isWindows()) return -1
        val handle = wnetCancelConnection2WHandle ?: return -1
        return Arena.ofConfined().use { arena ->
            val remoteSeg = allocUtf16CString(arena, shareRoot)
            handle.invokeExact(remoteSeg, 0, if (force) 1 else 0) as Int
        }
    }

    fun readHkcuString(subKey: String, valueName: String? = null): String? {
        if (!isWindows()) return null
        val handle = regGetValueWHandle ?: return null
        return runCatching {
            Arena.ofConfined().use { arena ->
                val subKeySeg = allocUtf16CString(arena, subKey)
                val valueSeg = valueName?.let { allocUtf16CString(arena, it) } ?: MemorySegment.NULL
                val cbData = arena.allocate(ValueLayout.JAVA_INT)
                cbData.set(ValueLayout.JAVA_INT, 0L, 0)
                val sizeRc = handle.invokeExact(
                    HKEY_CURRENT_USER,
                    subKeySeg,
                    valueSeg,
                    RRF_RT_REG_SZ,
                    MemorySegment.NULL,
                    MemorySegment.NULL,
                    cbData,
                ) as Int
                if (sizeRc != 0) return@use null
                val bytesNeeded = cbData.get(ValueLayout.JAVA_INT, 0L)
                if (bytesNeeded <= 2) return@use ""
                if (bytesNeeded > 64 * 1024) return@use null
                val buf = arena.allocate(bytesNeeded.toLong(), 2L)
                val rc = handle.invokeExact(
                    HKEY_CURRENT_USER,
                    subKeySeg,
                    valueSeg,
                    RRF_RT_REG_SZ,
                    MemorySegment.NULL,
                    buf,
                    cbData,
                ) as Int
                if (rc != 0) return@use null
                val actualBytes = cbData.get(ValueLayout.JAVA_INT, 0L).coerceAtMost(bytesNeeded)
                val raw = readNativeBytes(buf, actualBytes.toLong())
                val decoded = String(raw, StandardCharsets.UTF_16LE)
                decoded.trimEnd('\u0000')
            }
        }.getOrNull()
    }

    fun writeHkcuString(subKey: String, valueName: String?, value: String): Int {
        if (!isWindows()) return -1
        val createHandle = regCreateKeyExWHandle ?: return -1
        val setHandle = regSetValueExWHandle ?: return -1
        val closeHandle = regCloseKeyHandle ?: return -1
        return Arena.ofConfined().use { arena ->
            val subKeySeg = allocUtf16CString(arena, subKey)
            val phKey = arena.allocate(ValueLayout.ADDRESS)
            val createRc = createHandle.invokeExact(
                HKEY_CURRENT_USER,
                subKeySeg,
                0,
                MemorySegment.NULL,
                REG_OPTION_NON_VOLATILE,
                KEY_WRITE,
                MemorySegment.NULL,
                phKey,
                MemorySegment.NULL,
            ) as Int
            if (createRc != 0) return@use createRc
            val keyHandle = phKey.get(ValueLayout.ADDRESS, 0L)
            if (keyHandle == MemorySegment.NULL) return@use -1
            try {
                val valNameSeg = valueName?.let { allocUtf16CString(arena, it) } ?: MemorySegment.NULL
                val dataSeg = allocUtf16CString(arena, value)
                val cbData = dataSeg.byteSize().toInt()
                setHandle.invokeExact(keyHandle, valNameSeg, 0, REG_SZ, dataSeg, cbData) as Int
            } finally {
                runCatching { closeHandle.invokeExact(keyHandle) as Int }
            }
        }
    }

    fun deleteHkcuValue(subKey: String, valueName: String? = null): Int {
        if (!isWindows()) return -1
        val openHandle = regOpenKeyExWHandle ?: return -1
        val deleteValHandle = regDeleteValueWHandle ?: return -1
        val closeHandle = regCloseKeyHandle ?: return -1
        return Arena.ofConfined().use { arena ->
            val subKeySeg = allocUtf16CString(arena, subKey)
            val phKey = arena.allocate(ValueLayout.ADDRESS)
            val openRc = openHandle.invokeExact(
                HKEY_CURRENT_USER,
                subKeySeg,
                0,
                KEY_WRITE,
                phKey,
            ) as Int
            if (openRc != 0) return@use openRc
            val keyHandle = phKey.get(ValueLayout.ADDRESS, 0L)
            if (keyHandle == MemorySegment.NULL) return@use -1
            try {
                val valNameSeg = valueName?.let { allocUtf16CString(arena, it) } ?: MemorySegment.NULL
                deleteValHandle.invokeExact(keyHandle, valNameSeg) as Int
            } finally {
                runCatching { closeHandle.invokeExact(keyHandle) as Int }
            }
        }
    }

    fun deleteHkcuTree(subKey: String): Int {
        if (!isWindows()) return -1
        val deleteHandle = regDeleteTreeWHandle ?: return -1
        return Arena.ofConfined().use { arena ->
            val subKeySeg = allocUtf16CString(arena, subKey)
            deleteHandle.invokeExact(HKEY_CURRENT_USER, subKeySeg) as Int
        }
    }

    internal fun invokeShellChangeNotify(handle: MethodHandle) {
        // CONSTRAINT: SHChangeNotify returns void; invokeExact must be a standalone statement
        // in a Unit-returning function (never a lambda tail expression returning Object).
        handle.invokeExact(SHCNE_ASSOCCHANGED, SHCNF_IDLIST, MemorySegment.NULL, MemorySegment.NULL)
    }

    fun notifyShellAssocChanged() {
        if (!isWindows()) return
        val handle = shChangeNotifyHandle ?: return
        try {
            invokeShellChangeNotify(handle)
        } catch (t: Throwable) {
            AppLog.w("Win32Ffm", "SHChangeNotify failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private const val PAGE_READWRITE = 0x04
    private const val FILE_MAP_ALL_ACCESS = 0x000F_001F
    private const val MAX_SHM_SIZE_BYTES = 192L * 1024L * 1024L
    private val INVALID_HANDLE_VALUE: MemorySegment = MemorySegment.ofAddress(-1L)

    private val createFileMappingWHandle: MethodHandle? by lazy {
        bindOptional(
            kernel32Lookup,
            "CreateFileMappingW",
            FunctionDescriptor.of(
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
            ),
        )
    }

    private val mapViewOfFileHandle: MethodHandle? by lazy {
        bindOptional(
            kernel32Lookup,
            "MapViewOfFile",
            FunctionDescriptor.of(
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
            ),
        )
    }

    private val unmapViewOfFileHandle: MethodHandle? by lazy {
        bindOptional(
            kernel32Lookup,
            "UnmapViewOfFile",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
    }

    private val closeHandleHandle: MethodHandle? by lazy {
        bindOptional(
            kernel32Lookup,
            "CloseHandle",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
        )
    }

    internal class Win32SharedMemory private constructor(
        val name: String,
        val capacityBytes: Long,
        private val mappingHandle: MemorySegment,
        private val mappedView: MemorySegment,
        private val unmapHandle: MethodHandle,
        private val closeHandle: MethodHandle,
    ) : AutoCloseable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun writeBytes(src: ByteArray) {
            check(!closed.get()) { "Shared memory already closed: $name" }
            require(src.size.toLong() <= capacityBytes) {
                "Shared memory write overflow: len=${src.size} cap=$capacityBytes"
            }
            if (src.isNotEmpty()) {
                MemorySegment.copy(src, 0, mappedView, ValueLayout.JAVA_BYTE, 0L, src.size)
            }
        }

        fun readBytes(length: Int): ByteArray {
            check(!closed.get()) { "Shared memory already closed: $name" }
            require(length >= 0 && length.toLong() <= capacityBytes) {
                "Shared memory read out of bounds: len=$length cap=$capacityBytes"
            }
            val out = ByteArray(length)
            if (length > 0) {
                MemorySegment.copy(mappedView, ValueLayout.JAVA_BYTE, 0L, out, 0, length)
            }
            return out
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { unmapHandle.invokeExact(mappedView) as Int }
            runCatching { closeHandle.invokeExact(mappingHandle) as Int }
        }

        companion object {
            internal fun wrap(
                name: String,
                capacityBytes: Long,
                mappingHandle: MemorySegment,
                mappedView: MemorySegment,
                unmapHandle: MethodHandle,
                closeHandle: MethodHandle,
            ): Win32SharedMemory = Win32SharedMemory(
                name = name,
                capacityBytes = capacityBytes,
                mappingHandle = mappingHandle,
                mappedView = mappedView.reinterpret(capacityBytes),
                unmapHandle = unmapHandle,
                closeHandle = closeHandle,
            )
        }
    }

    /** Create a pagefile-backed named shared memory segment for zero-disk IPC with the AI worker. */
    internal fun createSharedMemory(name: String, sizeBytes: Long): Win32SharedMemory? {
        if (!isWindows()) return null
        if (!name.startsWith("Local\\gamanga_ai_") || name.length > 128 || name.contains('\u0000')) {
            return null
        }
        if (sizeBytes !in 1L..MAX_SHM_SIZE_BYTES) return null
        val createFn = createFileMappingWHandle ?: return null
        val mapFn = mapViewOfFileHandle ?: return null
        val unmapFn = unmapViewOfFileHandle ?: return null
        val closeFn = closeHandleHandle ?: return null
        val handle = Arena.ofConfined().use { arena ->
            val wideName = allocUtf16CString(arena, name)
            createFn.invokeExact(
                INVALID_HANDLE_VALUE,
                MemorySegment.NULL,
                PAGE_READWRITE,
                (sizeBytes ushr 32).toInt(),
                (sizeBytes and 0xFFFF_FFFFL).toInt(),
                wideName,
            ) as MemorySegment
        }
        if (handle == MemorySegment.NULL || handle == INVALID_HANDLE_VALUE) return null
        val view = try {
            mapFn.invokeExact(handle, FILE_MAP_ALL_ACCESS, 0, 0, sizeBytes) as MemorySegment
        } catch (t: Throwable) {
            runCatching { closeFn.invokeExact(handle) as Int }
            throw t
        }
        if (view == MemorySegment.NULL) {
            runCatching { closeFn.invokeExact(handle) as Int }
            return null
        }
        return Win32SharedMemory.wrap(name, sizeBytes, handle, view, unmapFn, closeFn)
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
