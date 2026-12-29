package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.Win32FfmInterop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.charset.StandardCharsets

/**
 * `gamanga_ai_core.dll` 的 JDK 25 Panama FFM 原生方法句柄集合。
 *
 * ABI v1 符号在加载时立即绑定；ABI v2 零拷贝内存接口按需延迟解析，确保旧版 v1 DLL 平滑降级。
 */
class GamangaAiCoreFfm internal constructor(
    private val lookup: SymbolLookup,
) {
    private fun required(name: String, desc: FunctionDescriptor): MethodHandle =
        Win32FfmInterop.bindRequired(lookup, name, desc)

    private fun optional(name: String, desc: FunctionDescriptor): MethodHandle? =
        Win32FfmInterop.bindOptional(lookup, name, desc)

    private val abiVersionHandle = required(
        "gamanga_ai_abi_version",
        FunctionDescriptor.of(ValueLayout.JAVA_INT),
    )
    private val initHandle = required(
        "gamanga_ai_init",
        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
    )
    private val callHandle = required(
        "gamanga_ai_call",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
    )
    private val freeStrHandle = required(
        "gamanga_ai_free_str",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS),
    )
    private val upscaleMemHandle = optional(
        "gamanga_ai_upscale_mem",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val analyzeMemHandle = optional(
        "gamanga_ai_analyze_mem",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
        ),
    )
    private val detectPanelsMemHandle = optional(
        "gamanga_ai_detect_panels_mem",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_LONG,
        ),
    )
    private val freeBufHandle = optional(
        "gamanga_ai_free_buf",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
    )
    private val cancelUpscaleHandle = optional(
        "gamanga_ai_cancel_upscale",
        FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG),
    )

    val hasUpscaleMemPair: Boolean
        get() = upscaleMemHandle != null && freeBufHandle != null

    val hasAnalyzeMem: Boolean
        get() = analyzeMemHandle != null

    val hasDetectPanelsMem: Boolean
        get() = detectPanelsMemHandle != null

    val hasCancelUpscale: Boolean
        get() = cancelUpscaleHandle != null

    fun cancelUpscale(taskId: Long) {
        if (taskId <= 0L) return
        val handle = cancelUpscaleHandle ?: return
        handle.invokeExact(taskId)
    }

    fun abiVersion(): Int = abiVersionHandle.invokeExact() as Int

    fun init(ortDllPath: String): Int =
        Arena.ofConfined().use { arena ->
            val pathSeg = Win32FfmInterop.allocUtf8CString(arena, ortDllPath)
            initHandle.invokeExact(pathSeg) as Int
        }

    fun call(reqJson: String): MemorySegment =
        Arena.ofConfined().use { arena ->
            val reqSeg = Win32FfmInterop.allocUtf8CString(arena, reqJson)
            callHandle.invokeExact(reqSeg) as MemorySegment
        }

    fun freeStr(ptr: MemorySegment) {
        if (ptr != MemorySegment.NULL) {
            freeStrHandle.invokeExact(ptr)
        }
    }

    fun upscaleMem(
        arena: Arena,
        reqJson: String,
        imageBytes: ByteArray,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val handle = upscaleMemHandle
            ?: throw UnsupportedOperationException("gamanga_ai_upscale_mem symbol unavailable")
        val reqSeg = Win32FfmInterop.allocUtf8CString(arena, reqJson)
        val imgSeg = Win32FfmInterop.allocBytes(arena, imageBytes)
        return handle.invokeExact(
            reqSeg,
            imgSeg,
            imageBytes.size.toLong(),
            outPtrCell,
            outLenCell,
            outCapCell,
        ) as MemorySegment
    }

    fun analyzeMem(reqJson: String, imageBytes: ByteArray): MemorySegment {
        val handle = analyzeMemHandle
            ?: throw UnsupportedOperationException("gamanga_ai_analyze_mem symbol unavailable")
        return Arena.ofConfined().use { arena ->
            val reqSeg = Win32FfmInterop.allocUtf8CString(arena, reqJson)
            val imgSeg = Win32FfmInterop.allocBytes(arena, imageBytes)
            handle.invokeExact(reqSeg, imgSeg, imageBytes.size.toLong()) as MemorySegment
        }
    }

    fun detectPanelsMem(reqJson: String, imageBytes: ByteArray): MemorySegment {
        val handle = detectPanelsMemHandle
            ?: throw UnsupportedOperationException("gamanga_ai_detect_panels_mem symbol unavailable")
        return Arena.ofConfined().use { arena ->
            val reqSeg = Win32FfmInterop.allocUtf8CString(arena, reqJson)
            val imgSeg = Win32FfmInterop.allocBytes(arena, imageBytes)
            handle.invokeExact(reqSeg, imgSeg, imageBytes.size.toLong()) as MemorySegment
        }
    }

    fun freeBuf(ptr: MemorySegment, len: Long, cap: Long) {
        val handle = freeBufHandle ?: return
        if (ptr != MemorySegment.NULL && cap > 0L) {
            handle.invokeExact(ptr, len, cap)
        }
    }
}

/**
 * GPU 驱动闪退熔断哨兵：在进程内调用 GPU 执行提供程序（DirectML / WebGPU / NVRTX）前写入轻量标记文件，成功返回后立即清除；
 * 若上次运行在 GPU 推理期间发生原生驱动硬崩溃（JVM 未能执行 finally），下次启动自动切入 CPU 兼容模式，
 * 避免用户在问题驱动（老旧核显/A卡/N卡驱动）上陷入打开即闪退的死循环。
 */
class GpuCrashSentinel(private val baseDir: File) {

    private val lock = Any()
    private val inflightFile = File(baseDir, "gpu_inflight.flag")
    private val safeModeFile = File(baseDir, "gpu_safe_mode.flag")

    @Volatile private var initialized = false
    @Volatile private var safeModeCpuOnly = false
    @Volatile private var trippedOnThisStartup = false
    private val verifiedScopes = HashSet<String>()
    private var activeArmedCalls = 0

    fun checkOnStartup(): Boolean {
        if (initialized) return safeModeCpuOnly
        synchronized(lock) {
            if (initialized) return safeModeCpuOnly
            if (inflightFile.isFile) {
                runCatching { inflightFile.delete() }
                runCatching {
                    baseDir.mkdirs()
                    safeModeFile.writeText(
                        "triggered_at=${System.currentTimeMillis()}\nreason=previous_gpu_call_crashed_host\n",
                        StandardCharsets.UTF_8,
                    )
                }
                safeModeCpuOnly = true
                trippedOnThisStartup = true
                AppLog.w("LocalOcr", "检测到上次 GPU 推理期间发生异常中断，已自动切换至 CPU 兼容模式以防闪退")
            } else if (safeModeFile.isFile) {
                safeModeCpuOnly = true
                AppLog.i("LocalOcr", "当前处于 GPU 闪退保护模式（仅使用 CPU 推理）")
            }
            // CONSTRAINT: 必须在 safeModeCpuOnly 完成赋值后再发布 initialized=true，避免无锁快路径读到半初始化状态击穿熔断保护。
            initialized = true
            return safeModeCpuOnly
        }
    }

    fun isCpuSafeMode(): Boolean = checkOnStartup()

    fun wasTrippedOnThisStartup(): Boolean {
        checkOnStartup()
        return trippedOnThisStartup
    }

    fun effectiveGpu(requestedGpu: Boolean): Boolean = requestedGpu && !isCpuSafeMode()

    /**
     * 每次执行 GPU 推理前均布防轻量哨兵文件并在安全退出后清除。
     *
     * CONSTRAINT: 不可在首帧成功后永久撤防，否则中途翻页或混用翻译触发 WDDM TDR 驱动重置时
     * 下次启动无法自动进入 CPU 安全模式。
     */
    fun beginGpuCall(useGpu: Boolean, scope: String = "default"): Boolean {
        if (!useGpu || isCpuSafeMode()) return false
        return synchronized(lock) {
            if (safeModeCpuOnly) {
                false
            } else {
                val written = if (activeArmedCalls > 0) {
                    true
                } else {
                    runCatching {
                        baseDir.mkdirs()
                        inflightFile.writeText("ts=${System.currentTimeMillis()}\n", StandardCharsets.UTF_8)
                        true
                    }.getOrDefault(false)
                }
                if (written) activeArmedCalls++
                written
            }
        }
    }

    fun endGpuCall(
        armed: Boolean,
        usedGpu: Boolean,
        scope: String = "default",
        verifyOnSuccess: Boolean = true,
    ) {
        if (!armed && !(usedGpu && verifyOnSuccess)) return
        synchronized(lock) {
            if (armed) {
                activeArmedCalls = (activeArmedCalls - 1).coerceAtLeast(0)
            }
            if (usedGpu && verifyOnSuccess) {
                verifiedScopes.add(scope)
            }
            // CONSTRAINT: 仅当所有并发布防的 GPU 调用全部安全退出后才移除哨兵文件，避免一个成功调用提前撤防正在崩溃的并行调用。
            if (activeArmedCalls == 0) {
                runCatching { inflightFile.delete() }
            }
        }
    }

    fun isScopeVerified(scope: String): Boolean = synchronized(lock) { scope in verifiedScopes }

    fun tripSafeMode(reason: String) {
        synchronized(lock) {
            if (safeModeCpuOnly) return
            runCatching { inflightFile.delete() }
            runCatching {
                baseDir.mkdirs()
                safeModeFile.writeText(
                    "triggered_at=${System.currentTimeMillis()}\nreason=$reason\n",
                    StandardCharsets.UTF_8,
                )
            }
            safeModeCpuOnly = true
            trippedOnThisStartup = true
            initialized = true
            AppLog.w("LocalOcr", "AI 子进程连续 GPU 异常（$reason），已自动切换至 CPU 安全模式防死循环崩溃")
        }
    }

    fun resetSafeMode() {
        synchronized(lock) {
            runCatching { inflightFile.delete() }
            runCatching { safeModeFile.delete() }
            safeModeCpuOnly = false
            trippedOnThisStartup = false
            verifiedScopes.clear()
            activeArmedCalls = 0
            initialized = true
        }
    }
}

/**
 * 进程内 Rust `gamanga_ai_core.dll` JDK 25 Panama FFM 桥接层（零子进程拉起，零 JNA 依赖）。
 *
 * CONSTRAINT:
 * 1. 加载期间临时调用 `SetDllDirectoryW(binDir)` 并预加载同目录 `DirectML.dll` / `onnxruntime.dll`，
 *    初始化完成后立即恢复 `SetDllDirectoryW(null)`，既防止命中 `System32` 旧版 `DirectML.dll` 又避免污染 JCEF/Skiko 搜索路径。
 * 2. 所有 FFI 字符串统一使用显式 UTF-8 编解码，避免中文 Windows（GBK 默认代码页）传递中文路径乱码。
 */
object LocalOcrNativeBridge {

    private const val MIN_ABI_VERSION = 1
    private const val MAX_ABI_VERSION = 4
    private const val MAX_NATIVE_RGBA_BYTES = 512L * 1024L * 1024L
    private const val MAX_UPSCALE_OUTPUT_DIM = 32768
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class LoadedNativeState(
        val lib: GamangaAiCoreFfm,
        val abiVersion: Int,
    )

    private val loadLock = Any()
    private val pinnedDeps = mutableMapOf<String, SymbolLookup>()

    @Volatile private var loadedState: LoadedNativeState? = null
    @Volatile private var loadAttempted = false
    @Volatile private var loadFailureReason: String? = null

    val gpuSentinel: GpuCrashSentinel by lazy { GpuCrashSentinel(LocalOcrPluginManager.translateDir()) }

    fun coreLibraryFile(binDir: File = File(LocalOcrPluginManager.translateDir(), "bin")): File =
        File(binDir, "gamanga_ai_core.dll")

    private val windowsLocalDriveRootRegex = Regex("^[A-Za-z]:\\\\")

    private fun isSafeLocalRegularPath(rawDir: String, candidateFile: File): Boolean {
        if (rawDir.startsWith("\\\\") || rawDir.startsWith("//") || rawDir.startsWith("\\/") || rawDir.startsWith("/\\")) {
            return false
        }
        val dirPath = runCatching { File(rawDir).toPath() }.getOrNull() ?: return false
        val dllPath = runCatching { candidateFile.toPath() }.getOrNull() ?: return false
        if (!dirPath.isAbsolute || java.nio.file.Files.isSymbolicLink(dirPath) || java.nio.file.Files.isSymbolicLink(dllPath)) {
            return false
        }
        val realDirPath = runCatching { dirPath.toRealPath() }.getOrNull() ?: return false
        val realDllPath = runCatching { dllPath.toRealPath() }.getOrNull() ?: return false
        if (!windowsLocalDriveRootRegex.containsMatchIn(realDirPath.toString()) ||
            !windowsLocalDriveRootRegex.containsMatchIn(realDllPath.toString())
        ) {
            return false
        }
        return realDllPath.startsWith(realDirPath)
    }

    internal fun resolveCoreLibraryFile(binDir: File = File(LocalOcrPluginManager.translateDir(), "bin")): File {
        System.getProperty("gamanga.aiCoreDir")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw ->
                val dir = File(raw)
                if (dir.isAbsolute && dir.isDirectory) {
                    val candidate = File(dir, "gamanga_ai_core.dll")
                    if (candidate.isFile && isSafeLocalRegularPath(raw, candidate)) {
                        return candidate
                    }
                }
            }
        // CONSTRAINT: 仅在显式开发模式下探测仓库 sidecar 输出目录，避免发行版从任意 CWD 启动被 DLL 劫持。
        if (System.getProperty("gamanga.devMode") == "true") {
            val userDir = File(System.getProperty("user.dir") ?: ".")
            if (listOf("gradlew.bat", "gradlew", "../gradlew.bat", "../gradlew").any { File(userDir, it).isFile }) {
                for (rel in listOf("sidecar/target/release/gamanga_ai_core.dll", "../sidecar/target/release/gamanga_ai_core.dll")) {
                    val candidate = File(userDir, rel)
                    if (candidate.isFile) return candidate
                }
            }
        }
        return coreLibraryFile(binDir)
    }

    fun isLoaded(): Boolean = loadedState != null

    fun supportsMemoryApi(): Boolean {
        val state = loadedState ?: return false
        return state.abiVersion >= 2 && state.lib.hasUpscaleMemPair && state.lib.hasAnalyzeMem
    }

    internal fun supportsUpscaleMemoryApi(): Boolean {
        val state = loadedState ?: return false
        return state.abiVersion >= 2 && state.lib.hasUpscaleMemPair
    }

    internal fun supportsAnalyzeMemoryApi(): Boolean {
        val state = loadedState ?: return false
        return state.abiVersion >= 2 && state.lib.hasAnalyzeMem
    }

    internal fun supportsDetectPanelsMemoryApi(): Boolean {
        val state = loadedState ?: return false
        return state.abiVersion >= 3 && state.lib.hasDetectPanelsMem
    }

    internal fun validateNativeBufferBounds(
        outLen: Long,
        outCap: Long,
        expectedBytes: Long,
        maxBytes: Long = MAX_NATIVE_RGBA_BYTES,
    ): Boolean {
        if (outLen < 0L || outCap < 0L || expectedBytes < 0L) return false
        if (outLen > outCap || outLen > maxBytes || outLen > Int.MAX_VALUE.toLong()) return false
        return outLen == expectedBytes
    }

    @Volatile private var loadedDllPath: String? = null
    @Volatile private var isolatedModeLogged: Boolean = false

    internal const val PROP_IN_PROCESS_AI = "gamanga.ai.inProcess"

    /**
     * CONSTRAINT: On Windows, `D3D12CreateDevice` returns a process-wide singleton `ID3D12Device`
     * per adapter. Running DirectML in-process via `gamanga_ai_core.dll` shares that exact
     * `ID3D12Device` with Skiko's `Direct3DRedrawer`; any DirectML OOM/hang/device-removal on
     * iGPUs immediately kills Skiko's device and crashes the JVM (`0xc0000005` in
     * `skiko-windows-x64.dll`). Preferring the isolated `gamanga-ocr-worker.exe` child process
     * gives DirectML its own OS process and `ID3D12Device` so UI rendering never crashes.
     */
    internal fun shouldPreferIsolatedWorkerProcess(
        binDir: File = File(LocalOcrPluginManager.translateDir(), "bin"),
        isWindowsHost: Boolean = Win32FfmInterop.isWindows(),
        inProcessOverride: String? = System.getProperty(PROP_IN_PROCESS_AI),
    ): Boolean {
        if (!isWindowsHost) return false
        if (inProcessOverride?.trim()?.equals("true", ignoreCase = true) == true) return false
        return File(binDir, "gamanga-ocr-worker.exe").isFile && File(binDir, "onnxruntime.dll").isFile
    }

    data class DiagnosticSnapshot(
        val loaded: Boolean,
        val loadAttempted: Boolean,
        val abiVersion: Int?,
        val dllPath: String?,
        val lastFailure: String?,
        val gpuSafeMode: Boolean,
    )

    /** 零副作用只读状态快照（不触发 native DLL 加载）。 */
    fun diagnosticStatus(): DiagnosticSnapshot {
        val state = loadedState
        return DiagnosticSnapshot(
            loaded = state != null,
            loadAttempted = loadAttempted,
            abiVersion = state?.abiVersion,
            dllPath = loadedDllPath,
            lastFailure = loadFailureReason,
            gpuSafeMode = gpuSentinel.isCpuSafeMode(),
        )
    }

    fun lastLoadFailure(): String? = loadFailureReason

    fun ensureLoaded(binDir: File = File(LocalOcrPluginManager.translateDir(), "bin")): GamangaAiCoreFfm? {
        loadedState?.let { return it.lib }
        if (loadAttempted) return null
        PluginPaths.awaitBundledSeedReady(timeoutMs = 2000L)
        synchronized(loadLock) {
            loadedState?.let { return it.lib }
            if (loadAttempted) return null

            if (shouldPreferIsolatedWorkerProcess(binDir)) {
                gpuSentinel.checkOnStartup()
                if (!isolatedModeLogged) {
                    isolatedModeLogged = true
                    AppLog.i(
                        "LocalOcr",
                        "已启用独立子进程 AI 引擎隔离模式（${File(binDir, "gamanga-ocr-worker.exe").absolutePath}，与 Skiko D3D12 设备隔离）",
                    )
                }
                if (PluginPaths.isBundledSeedComplete()) {
                    loadAttempted = true
                }
                return null
            }

            val coreDll = resolveCoreLibraryFile(binDir)
            val ortDll = File(binDir, "onnxruntime.dll")
            if (!coreDll.isFile || !ortDll.isFile) {
                return null
            }

            return try {
                Win32FfmInterop.withDllDirectory(binDir) {
                    preloadSidecarDependencies(binDir)

                    val lookup = SymbolLookup.libraryLookup(coreDll.toPath(), Arena.global())
                    val lib = GamangaAiCoreFfm(lookup)
                    val abi = lib.abiVersion()
                    if (abi !in MIN_ABI_VERSION..MAX_ABI_VERSION) {
                        throw IllegalStateException("gamanga_ai_core.dll ABI 版本不兼容（支持 $MIN_ABI_VERSION..$MAX_ABI_VERSION，实际 $abi）")
                    }
                    val rc = lib.init(ortDll.absolutePath)
                    if (rc != 0) {
                        throw IllegalStateException("gamanga_ai_init 初始化失败（错误码 $rc）")
                    }
                    gpuSentinel.checkOnStartup()
                    loadedState = LoadedNativeState(lib = lib, abiVersion = abi)
                    loadedDllPath = coreDll.absolutePath
                    loadFailureReason = null
                    AppLog.i("LocalOcr", "已启用进程内 AI 引擎（${coreDll.absolutePath}，ABI v$abi，Panama FFM 零子进程模式）")
                    lib
                }
            } catch (t: Throwable) {
                loadFailureReason = t.message ?: t.javaClass.simpleName
                AppLog.w("LocalOcr", "进程内 DLL 加载失败，将尝试回退外部 Worker：$loadFailureReason")
                null
            } finally {
                if (PluginPaths.isBundledSeedComplete()) {
                    loadAttempted = true
                }
            }
        }
    }

    fun callJson(
        reqJson: String,
        binDir: File = File(LocalOcrPluginManager.translateDir(), "bin"),
    ): String {
        val lib = ensureLoaded(binDir)
            ?: throw IllegalStateException("进程内 AI 引擎不可用：${loadFailureReason ?: "缺少 gamanga_ai_core.dll"}")
        val ptr = lib.call(reqJson)
        if (ptr == MemorySegment.NULL) {
            throw IllegalStateException("进程内 AI 引擎返回空指针")
        }
        return try {
            Win32FfmInterop.readCStringUtf8(ptr)
        } finally {
            runCatching { lib.freeStr(ptr) }
        }
    }

    /**
     * 零磁盘内存缓冲超分（ABI v2+）：直接传递编码后原图字节并取回连续 RGBA8888 字节数组，
     * 严格在 finally 中释放 Rust 侧返回的 JSON 字符串与像素缓冲区。
     */
    fun upscaleMem(
        reqJson: String,
        imageBytes: ByteArray,
        binDir: File = File(LocalOcrPluginManager.translateDir(), "bin"),
    ): Pair<String, ByteArray?> {
        ensureLoaded(binDir)
        val state = loadedState
            ?: throw IllegalStateException("进程内 AI 引擎不可用：${loadFailureReason ?: "缺少 gamanga_ai_core.dll"}")
        if (state.abiVersion < 2 || !state.lib.hasUpscaleMemPair) {
            throw UnsupportedOperationException("当前 gamanga_ai_core.dll 为 ABI v${state.abiVersion}，不支持内存缓冲超分")
        }
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val outPtrCell = arena.allocate(ValueLayout.ADDRESS)
            val outLenCell = arena.allocate(ValueLayout.JAVA_LONG)
            val outCapCell = arena.allocate(ValueLayout.JAVA_LONG)
            outPtrCell.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
            outLenCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
            outCapCell.set(ValueLayout.JAVA_LONG, 0L, 0L)

            val respPtr = lib.upscaleMem(arena, reqJson, imageBytes, outPtrCell, outLenCell, outCapCell)
            val outPtr = outPtrCell.get(ValueLayout.ADDRESS, 0L)
            val outLen = outLenCell.get(ValueLayout.JAVA_LONG, 0L)
            val outCap = outCapCell.get(ValueLayout.JAVA_LONG, 0L)
            try {
                if (respPtr == MemorySegment.NULL) {
                    throw IllegalStateException("进程内 AI 引擎 upscale_mem 返回空指针")
                }
                val respJson = Win32FfmInterop.readCStringUtf8(respPtr)
                // CONSTRAINT: Validate JSON status, dimensions, and outLen <= outCap BEFORE
                // copying native memory into JVM heap.
                val root = runCatching { json.parseToJsonElement(respJson).jsonObject }.getOrNull()
                val ok = root?.get("ok")?.jsonPrimitive?.booleanOrNull == true
                val rgba = if (!ok) {
                    null
                } else {
                    val width = (root["output_width"] ?: root["width"])?.jsonPrimitive?.intOrNull ?: 0
                    val height = (root["output_height"] ?: root["height"])?.jsonPrimitive?.intOrNull ?: 0
                    if (width !in 1..MAX_UPSCALE_OUTPUT_DIM || height !in 1..MAX_UPSCALE_OUTPUT_DIM) {
                        throw IllegalStateException("进程内 AI 引擎返回异常输出尺寸：${width}x$height")
                    }
                    val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
                    if (outPtr == MemorySegment.NULL || !validateNativeBufferBounds(outLen, outCap, expectedBytes)) {
                        throw IllegalStateException(
                            "进程内 AI 引擎返回异常像素缓冲长度：len=$outLen cap=$outCap expected=$expectedBytes",
                        )
                    }
                    Win32FfmInterop.readNativeBytes(outPtr, outLen)
                }
                respJson to rgba
            } finally {
                if (outPtr != MemorySegment.NULL && outCap > 0L) {
                    runCatching { lib.freeBuf(outPtr, outLen, outCap) }
                }
                if (respPtr != MemorySegment.NULL) {
                    runCatching { lib.freeStr(respPtr) }
                }
            }
        }
    }

    /** 零磁盘内存缓冲本地 OCR 分析（ABI v2+）。 */
    fun analyzeMem(
        reqJson: String,
        imageBytes: ByteArray,
        binDir: File = File(LocalOcrPluginManager.translateDir(), "bin"),
    ): String {
        ensureLoaded(binDir)
        val state = loadedState
            ?: throw IllegalStateException("进程内 AI 引擎不可用：${loadFailureReason ?: "缺少 gamanga_ai_core.dll"}")
        if (state.abiVersion < 2 || !state.lib.hasAnalyzeMem) {
            throw UnsupportedOperationException("当前 gamanga_ai_core.dll 为 ABI v${state.abiVersion}，不支持内存缓冲 OCR")
        }
        val lib = state.lib
        val respPtr = lib.analyzeMem(reqJson, imageBytes)
        if (respPtr == MemorySegment.NULL) {
            throw IllegalStateException("进程内 AI 引擎 analyze_mem 返回空指针")
        }
        return try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
    }

    /** 零磁盘内存缓冲漫画分格检测（ABI v3+）。 */
    fun detectPanelsMem(
        reqJson: String,
        imageBytes: ByteArray,
        binDir: File = File(LocalOcrPluginManager.translateDir(), "bin"),
    ): String {
        ensureLoaded(binDir)
        val state = loadedState
            ?: throw IllegalStateException("进程内 AI 引擎不可用：${loadFailureReason ?: "缺少 gamanga_ai_core.dll"}")
        if (state.abiVersion < 3 || !state.lib.hasDetectPanelsMem) {
            throw UnsupportedOperationException("当前 gamanga_ai_core.dll 为 ABI v${state.abiVersion}，不支持内存缓冲分格检测")
        }
        val lib = state.lib
        val respPtr = lib.detectPanelsMem(reqJson, imageBytes)
        if (respPtr == MemorySegment.NULL) {
            throw IllegalStateException("进程内 AI 引擎 detect_panels_mem 返回空指针")
        }
        return try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
    }

    fun cancelUpscale(taskId: Long) {
        if (taskId <= 0L) return
        val state = loadedState ?: return
        if (state.abiVersion < 4 || !state.lib.hasCancelUpscale) return
        runCatching { state.lib.cancelUpscale(taskId) }
    }

    fun unloadSync(target: String = "all"): Boolean {
        val lib = loadedState?.lib ?: return true
        val safeTarget = when (target) {
            "ocr", "upscale", "panel", "all" -> target
            else -> "all"
        }
        val ptr = try {
            lib.call("""{"cmd":"unload","target":"$safeTarget"}""")
        } catch (t: Throwable) {
            AppLog.w("LocalOcr", "原生模型卸载调用异常：${t.message}")
            return false
        }
        if (ptr == MemorySegment.NULL) return false
        val raw = try {
            Win32FfmInterop.readCStringUtf8(ptr)
        } catch (t: Throwable) {
            AppLog.w("LocalOcr", "原生模型卸载响应解码异常：${t.message}")
            return false
        } finally {
            runCatching { lib.freeStr(ptr) }
        }
        return runCatching {
            json.parseToJsonElement(raw).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
    }

    fun unloadAllQuietly() {
        unloadSync("all")
    }

    private fun preloadSidecarDependencies(binDir: File) {
        listOf(
            "DirectML.dll",
            "onnxruntime_providers_shared.dll",
            "onnxruntime_providers_nv_tensorrt_rtx.dll",
            "onnxruntime.dll",
        ).forEach { name ->
            val file = File(binDir, name)
            val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (!pinnedDeps.containsKey(key)) {
                Win32FfmInterop.preloadDll(file)?.let { pinnedDeps[key] = it }
            }
        }
    }
}
