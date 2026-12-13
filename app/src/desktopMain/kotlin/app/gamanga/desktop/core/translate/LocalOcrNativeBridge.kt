package app.gamanga.desktop.core.translate

import app.gamanga.desktop.core.AppLog
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.File
import java.nio.charset.StandardCharsets

private interface Win32Kernel32 : Library {
    fun SetDllDirectoryW(lpPathName: WString?): Boolean
}

interface GamangaAiCoreLib : Library {
    fun gamanga_ai_abi_version(): Int
    fun gamanga_ai_init(ortDllPath: String): Int
    fun gamanga_ai_call(reqJson: String): Pointer?
    fun gamanga_ai_free_str(ptr: Pointer?)
}

/**
 * GPU 驱动闪退熔断哨兵：在进程内调用 DirectML 前写入轻量标记文件，成功返回后立即清除；
 * 若上次运行在 GPU 推理期间发生原生驱动硬崩溃（JVM 未能执行 finally），下次启动自动切入 CPU 兼容模式，
 * 避免用户在问题驱动（老旧核显/A卡/N卡驱动）上陷入打开即闪退的死循环。
 */
class GpuCrashSentinel(private val baseDir: File) {

    private val lock = Any()
    private val inflightFile = File(baseDir, "gpu_inflight.flag")
    private val safeModeFile = File(baseDir, "gpu_safe_mode.flag")

    @Volatile private var initialized = false
    @Volatile private var safeModeCpuOnly = false
    @Volatile private var gpuVerifiedThisSession = false
    private var activeArmedCalls = 0

    fun checkOnStartup(): Boolean {
        if (initialized) return safeModeCpuOnly
        synchronized(lock) {
            if (initialized) return safeModeCpuOnly
            initialized = true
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
                AppLog.w("LocalOcr", "检测到上次 GPU 推理期间发生异常中断，已自动切换至 CPU 兼容模式以防闪退")
            } else if (safeModeFile.isFile) {
                safeModeCpuOnly = true
                AppLog.i("LocalOcr", "当前处于 GPU 闪退保护模式（仅使用 CPU 推理）")
            }
            return safeModeCpuOnly
        }
    }

    fun isCpuSafeMode(): Boolean = checkOnStartup()

    fun effectiveGpu(requestedGpu: Boolean): Boolean = requestedGpu && !isCpuSafeMode()

    /**
     * 仅在本会话首次执行 GPU 推理时布防哨兵文件，验证 DirectML 稳定通过后免除后续磁盘 I/O。
     */
    fun beginGpuCall(useGpu: Boolean): Boolean {
        if (!useGpu || gpuVerifiedThisSession || isCpuSafeMode()) return false
        return synchronized(lock) {
            if (gpuVerifiedThisSession || safeModeCpuOnly) {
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

    fun endGpuCall(armed: Boolean, usedDirectMl: Boolean) {
        if (!armed && !usedDirectMl) return
        synchronized(lock) {
            if (armed) {
                activeArmedCalls = (activeArmedCalls - 1).coerceAtLeast(0)
            }
            if (usedDirectMl) {
                gpuVerifiedThisSession = true
            }
            if (usedDirectMl || (armed && activeArmedCalls == 0)) {
                runCatching { inflightFile.delete() }
            }
        }
    }

    fun resetSafeMode() {
        synchronized(lock) {
            runCatching { inflightFile.delete() }
            runCatching { safeModeFile.delete() }
            safeModeCpuOnly = false
            gpuVerifiedThisSession = false
            activeArmedCalls = 0
            initialized = true
        }
    }
}

/**
 * 进程内 Rust `gamanga_ai_core.dll` JNA 桥接层（零子进程拉起，规避杀软子进程行为误报）。
 *
 * CONSTRAINT:
 * 1. 加载期间临时调用 `SetDllDirectoryW(binDir)` 并预加载同目录 `DirectML.dll` / `onnxruntime.dll`，
 *    初始化完成后立即恢复 `SetDllDirectoryW(null)`，既防止命中 `System32` 旧版 `DirectML.dll` 又避免污染 JCEF/Skiko 搜索路径。
 * 2. JNA 必须显式指定 `UTF-8` 字符串编码，避免中文 Windows（GBK 默认代码页）传递中文路径乱码。
 */
object LocalOcrNativeBridge {

    private const val EXPECTED_ABI_VERSION = 1

    private val loadLock = Any()
    private val pinnedDeps = mutableListOf<NativeLibrary>()

    @Volatile private var loadedLib: GamangaAiCoreLib? = null
    @Volatile private var loadAttempted = false
    @Volatile private var loadFailureReason: String? = null

    val gpuSentinel: GpuCrashSentinel by lazy { GpuCrashSentinel(LocalOcrPluginManager.translateDir()) }

    fun coreLibraryFile(binDir: File = File(LocalOcrPluginManager.translateDir(), "bin")): File =
        File(binDir, "gamanga_ai_core.dll")

    fun isLibraryAvailable(binDir: File = File(LocalOcrPluginManager.translateDir(), "bin")): Boolean =
        coreLibraryFile(binDir).isFile && File(binDir, "onnxruntime.dll").isFile

    fun isLoaded(): Boolean = loadedLib != null

    fun lastLoadFailure(): String? = loadFailureReason

    /** 允许在用户手动补齐/更新 DLL 后重新尝试加载进程内引擎。 */
    fun resetLoadFailure() {
        synchronized(loadLock) {
            if (loadedLib == null) {
                loadAttempted = false
                loadFailureReason = null
            }
        }
    }

    fun ensureLoaded(binDir: File = File(LocalOcrPluginManager.translateDir(), "bin")): GamangaAiCoreLib? {
        loadedLib?.let { return it }
        if (loadAttempted) return null
        synchronized(loadLock) {
            loadedLib?.let { return it }
            if (loadAttempted) return null

            val coreDll = coreLibraryFile(binDir)
            val ortDll = File(binDir, "onnxruntime.dll")
            if (!coreDll.isFile || !ortDll.isFile) {
                return null
            }

            loadAttempted = true
            return try {
                pinWindowsDllDirectory(binDir)
                try {
                    preloadSidecarDependencies(binDir)

                    val options = mapOf(Library.OPTION_STRING_ENCODING to StandardCharsets.UTF_8.name())
                    val lib = Native.load(coreDll.absolutePath, GamangaAiCoreLib::class.java, options)
                    val abi = lib.gamanga_ai_abi_version()
                    if (abi != EXPECTED_ABI_VERSION) {
                        throw IllegalStateException("gamanga_ai_core.dll ABI 版本不匹配（期望 $EXPECTED_ABI_VERSION，实际 $abi）")
                    }
                    val rc = lib.gamanga_ai_init(ortDll.absolutePath)
                    if (rc != 0) {
                        throw IllegalStateException("gamanga_ai_init 初始化失败（错误码 $rc）")
                    }
                    gpuSentinel.checkOnStartup()
                    loadedLib = lib
                    loadFailureReason = null
                    AppLog.i("LocalOcr", "已启用进程内 AI 引擎（gamanga_ai_core.dll，零子进程模式）")
                    lib
                } finally {
                    restoreWindowsDllDirectory()
                }
            } catch (t: Throwable) {
                loadFailureReason = t.message ?: t.javaClass.simpleName
                AppLog.w("LocalOcr", "进程内 DLL 加载失败，将尝试回退外部 Worker：$loadFailureReason")
                null
            }
        }
    }

    fun callJson(
        reqJson: String,
        binDir: File = File(LocalOcrPluginManager.translateDir(), "bin"),
    ): String {
        val lib = ensureLoaded(binDir)
            ?: throw IllegalStateException("进程内 AI 引擎不可用：${loadFailureReason ?: "缺少 gamanga_ai_core.dll"}")
        val ptr = lib.gamanga_ai_call(reqJson)
            ?: throw IllegalStateException("进程内 AI 引擎返回空指针")
        return try {
            ptr.getString(0, StandardCharsets.UTF_8.name())
        } finally {
            lib.gamanga_ai_free_str(ptr)
        }
    }

    fun unloadAllQuietly() {
        val lib = loadedLib ?: return
        runCatching {
            val ptr = lib.gamanga_ai_call("""{"cmd":"unload","target":"all"}""")
            if (ptr != null) {
                lib.gamanga_ai_free_str(ptr)
            }
        }
    }

    private fun pinWindowsDllDirectory(binDir: File) {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("win")) return
        runCatching {
            val k32 = Native.load("kernel32", Win32Kernel32::class.java)
            k32.SetDllDirectoryW(WString(binDir.absolutePath))
        }
    }

    private fun restoreWindowsDllDirectory() {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("win")) return
        runCatching {
            val k32 = Native.load("kernel32", Win32Kernel32::class.java)
            k32.SetDllDirectoryW(null)
        }
    }

    private fun preloadSidecarDependencies(binDir: File) {
        listOf("DirectML.dll", "onnxruntime_providers_shared.dll", "onnxruntime.dll").forEach { name ->
            val file = File(binDir, name)
            if (file.isFile) {
                runCatching {
                    pinnedDeps.add(NativeLibrary.getInstance(file.absolutePath))
                }
            }
        }
    }
}
