package app.gamanga.desktop.source

import app.gamanga.desktop.core.AppLog
import app.gamanga.desktop.core.PluginPaths
import app.gamanga.desktop.core.Win32FfmInterop
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * `gamanga_archive_core.dll` 的 JDK 25 Panama FFM 原生方法句柄集合。
 *
 * CONSTRAINT: ABI v2/v3/v4 符号全部通过 `SymbolLookup.find` 按需绑定，
 * 保证旧版 v1–v3 DLL 加载时不抛 `UnsatisfiedLinkError` 且自动平滑降级。
 */
internal class GamangaArchiveCoreFfm(
    private val lookup: SymbolLookup,
) {
    private fun required(name: String, desc: FunctionDescriptor): MethodHandle =
        Win32FfmInterop.bindRequired(lookup, name, desc)

    private fun optional(name: String, desc: FunctionDescriptor): MethodHandle? =
        Win32FfmInterop.bindOptional(lookup, name, desc)

    private val descStrToPtr = FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)
    private val descStrToInt = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
    private val descVoidToInt = FunctionDescriptor.of(ValueLayout.JAVA_INT)
    private val descVoidToPtr = FunctionDescriptor.of(ValueLayout.ADDRESS)
    private val descArchiveRead = FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
    )
    private val descBytesOut = FunctionDescriptor.of(
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.JAVA_LONG,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
        ValueLayout.ADDRESS,
    )

    // ABI v1
    private val abiVersionH = required("gamanga_archive_abi_version", descVoidToInt)
    private val initPdfiumH = required("gamanga_archive_init_pdfium", descStrToInt)
    private val pdfiumReadyH = required("gamanga_archive_pdfium_ready", descVoidToInt)
    private val pdfInspectH = required("gamanga_archive_pdf_inspect", descStrToPtr)
    private val pdfRenderRgbaH = required(
        "gamanga_archive_pdf_render_rgba",
        FunctionDescriptor.of(
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT,
            ValueLayout.JAVA_INT,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
            ValueLayout.ADDRESS,
        ),
    )
    private val pdfEvictH = required("gamanga_archive_pdf_evict", descStrToInt)
    private val pdfClearAllH = required("gamanga_archive_pdf_clear_all", descVoidToInt)
    private val freeStrH = required(
        "gamanga_archive_free_str",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS),
    )
    private val freeBufH = required(
        "gamanga_archive_free_buf",
        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG),
    )

    // ABI v2 (optional)
    private val zipListH = optional("gamanga_archive_zip_list", descStrToPtr)
    private val zipReadH = optional("gamanga_archive_zip_read", descArchiveRead)
    private val zipReadOptionalH = optional("gamanga_archive_zip_read_optional", descArchiveRead)
    private val sevenZListH = optional("gamanga_archive_sevenz_list", descStrToPtr)
    private val sevenZReadH = optional("gamanga_archive_sevenz_read", descArchiveRead)
    private val sevenZReadOptionalH = optional("gamanga_archive_sevenz_read_optional", descArchiveRead)
    private val evictH = optional("gamanga_archive_evict", descStrToInt)
    private val clearAllH = optional("gamanga_archive_clear_all", descVoidToInt)

    // ABI v3 (optional)
    private val smbListSharesH = optional("gamanga_archive_smb_list_shares", descStrToPtr)
    private val smbConnectH = optional(
        "gamanga_archive_smb_connect",
        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
    )
    private val smbListMappedH = optional("gamanga_archive_smb_list_mapped", descVoidToPtr)
    private val dpapiProtectH = optional("gamanga_archive_dpapi_protect", descBytesOut)
    private val dpapiUnprotectH = optional("gamanga_archive_dpapi_unprotect", descBytesOut)

    // ABI v4 (optional)
    private val zipPackH = optional("gamanga_archive_zip_pack", descStrToPtr)
    private val imageDecodeRgbaH = optional("gamanga_archive_image_decode_rgba", descBytesOut)

    val hasArchiveSymbols: Boolean
        get() = zipListH != null &&
            zipReadH != null &&
            zipReadOptionalH != null &&
            sevenZListH != null &&
            sevenZReadH != null &&
            sevenZReadOptionalH != null &&
            evictH != null &&
            clearAllH != null

    val hasWinInteropSymbols: Boolean
        get() = smbListSharesH != null &&
            smbConnectH != null &&
            smbListMappedH != null &&
            dpapiProtectH != null &&
            dpapiUnprotectH != null

    val hasPackAndImageSymbols: Boolean
        get() = zipPackH != null && imageDecodeRgbaH != null

    fun abiVersion(): Int = abiVersionH.invokeExact() as Int

    fun initPdfium(pdfiumDllPath: String): Int =
        Arena.ofConfined().use { arena ->
            initPdfiumH.invokeExact(Win32FfmInterop.allocUtf8CString(arena, pdfiumDllPath)) as Int
        }

    fun pdfiumReady(): Int = pdfiumReadyH.invokeExact() as Int

    fun pdfInspect(pdfPath: String): MemorySegment =
        Arena.ofConfined().use { arena ->
            pdfInspectH.invokeExact(Win32FfmInterop.allocUtf8CString(arena, pdfPath)) as MemorySegment
        }

    fun pdfRenderRgba(
        arena: Arena,
        pdfPath: String,
        pageIndex: Int,
        maxSidePx: Int,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = pdfRenderRgbaH.invokeExact(
        Win32FfmInterop.allocUtf8CString(arena, pdfPath),
        pageIndex,
        maxSidePx,
        outPtrCell,
        outLenCell,
        outCapCell,
    ) as MemorySegment

    fun pdfEvict(pdfPath: String): Int =
        Arena.ofConfined().use { arena ->
            pdfEvictH.invokeExact(Win32FfmInterop.allocUtf8CString(arena, pdfPath)) as Int
        }

    fun pdfClearAll(): Int = pdfClearAllH.invokeExact() as Int

    fun evict(archivePath: String): Int {
        val h = evictH ?: return -1
        return Arena.ofConfined().use { arena ->
            h.invokeExact(Win32FfmInterop.allocUtf8CString(arena, archivePath)) as Int
        }
    }

    fun clearAll(): Int {
        val h = clearAllH ?: return -1
        return h.invokeExact() as Int
    }

    fun zipList(archivePath: String): MemorySegment =
        callStrToPtr(zipListH, archivePath)

    fun sevenZList(archivePath: String): MemorySegment =
        callStrToPtr(sevenZListH, archivePath)

    fun zipRead(
        arena: Arena,
        archivePath: String,
        entryName: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callArchiveRead(zipReadH, arena, archivePath, entryName, outPtrCell, outLenCell, outCapCell)

    fun zipReadOptional(
        arena: Arena,
        archivePath: String,
        exactOrSuffix: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callArchiveRead(zipReadOptionalH, arena, archivePath, exactOrSuffix, outPtrCell, outLenCell, outCapCell)

    fun sevenZRead(
        arena: Arena,
        archivePath: String,
        entryName: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callArchiveRead(sevenZReadH, arena, archivePath, entryName, outPtrCell, outLenCell, outCapCell)

    fun sevenZReadOptional(
        arena: Arena,
        archivePath: String,
        exactOrSuffix: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callArchiveRead(sevenZReadOptionalH, arena, archivePath, exactOrSuffix, outPtrCell, outLenCell, outCapCell)

    fun smbListShares(host: String): MemorySegment =
        callStrToPtr(smbListSharesH, host)

    fun smbConnect(
        arena: Arena,
        remoteUnc: String,
        username: String?,
        passwordSeg: MemorySegment,
    ): MemorySegment {
        val h = smbConnectH ?: return MemorySegment.NULL
        val uncSeg = Win32FfmInterop.allocUtf8CString(arena, remoteUnc)
        val userSeg = if (username != null) Win32FfmInterop.allocUtf8CString(arena, username) else MemorySegment.NULL
        return h.invokeExact(uncSeg, userSeg, passwordSeg) as MemorySegment
    }

    fun smbListMapped(): MemorySegment {
        val h = smbListMappedH ?: return MemorySegment.NULL
        return h.invokeExact() as MemorySegment
    }

    fun dpapiProtect(
        inSeg: MemorySegment,
        inLen: Long,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callBytesOut(dpapiProtectH, inSeg, inLen, outPtrCell, outLenCell, outCapCell)

    fun dpapiUnprotect(
        inSeg: MemorySegment,
        inLen: Long,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callBytesOut(dpapiUnprotectH, inSeg, inLen, outPtrCell, outLenCell, outCapCell)

    fun zipPack(specJson: String): MemorySegment =
        callStrToPtr(zipPackH, specJson)

    fun imageDecodeRgba(
        inSeg: MemorySegment,
        inLen: Long,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment = callBytesOut(imageDecodeRgbaH, inSeg, inLen, outPtrCell, outLenCell, outCapCell)

    fun freeStr(ptr: MemorySegment) {
        if (ptr != MemorySegment.NULL) {
            freeStrH.invokeExact(ptr)
        }
    }

    fun freeBuf(ptr: MemorySegment, len: Long, cap: Long) {
        if (ptr != MemorySegment.NULL && cap > 0L) {
            freeBufH.invokeExact(ptr, len, cap)
        }
    }

    private fun callStrToPtr(handle: MethodHandle?, arg: String): MemorySegment {
        val h = handle ?: return MemorySegment.NULL
        return Arena.ofConfined().use { arena ->
            h.invokeExact(Win32FfmInterop.allocUtf8CString(arena, arg)) as MemorySegment
        }
    }

    private fun callArchiveRead(
        handle: MethodHandle?,
        arena: Arena,
        archivePath: String,
        key: String,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = handle ?: return MemorySegment.NULL
        val pathSeg = Win32FfmInterop.allocUtf8CString(arena, archivePath)
        val keySeg = Win32FfmInterop.allocUtf8CString(arena, key)
        return h.invokeExact(pathSeg, keySeg, outPtrCell, outLenCell, outCapCell) as MemorySegment
    }

    private fun callBytesOut(
        handle: MethodHandle?,
        inSeg: MemorySegment,
        inLen: Long,
        outPtrCell: MemorySegment,
        outLenCell: MemorySegment,
        outCapCell: MemorySegment,
    ): MemorySegment {
        val h = handle ?: return MemorySegment.NULL
        return h.invokeExact(inSeg, inLen, outPtrCell, outLenCell, outCapCell) as MemorySegment
    }
}

internal data class NativePdfInspectResult(
    val pageCount: Int,
    val title: String?,
    val author: String?,
    val subject: String?,
)

internal class NativePdfRenderResult(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val elapsedMs: Long,
)

internal data class NativeCbzPackEntry(
    val name: String,
    val sourcePath: Path? = null,
    val inlineUtf8: String? = null,
    val deflate: Boolean = false,
)

internal class NativeImageDecodeResult(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val elapsedMs: Long,
)

internal sealed interface NativeOptionalReadResult {
    class Found(val bytes: ByteArray) : NativeOptionalReadResult
    data object NotFound : NativeOptionalReadResult
    data object RejectedLimit : NativeOptionalReadResult
    data object Unavailable : NativeOptionalReadResult
}

internal sealed interface NativeSmbSharesResult {
    data class Shares(val shares: List<SmbShareEntry>) : NativeSmbSharesResult
    data class Failed(val win32Error: Int?, val message: String?) : NativeSmbSharesResult
    data object Unavailable : NativeSmbSharesResult
}

internal sealed interface NativeSmbConnectResult {
    data object Connected : NativeSmbConnectResult
    data class Failed(val win32Error: Int?, val message: String?) : NativeSmbConnectResult
    data object Unavailable : NativeSmbConnectResult
}

internal sealed interface NativeDpapiResult {
    class Success(val bytes: ByteArray) : NativeDpapiResult
    data class Failed(val message: String?) : NativeDpapiResult
    data object Unavailable : NativeDpapiResult
}

internal enum class NativePdfBackendStatus {
    /** 尚未触发原生归档引擎加载。 */
    UNLOADED,

    /** 已加载 gamanga_archive_core.dll 且按需部署的 pdfium.dll 初始化成功，PDF 走原生渲染。 */
    NATIVE_PDFIUM,

    /** 未找到或无法加载 gamanga_archive_core.dll，PDF 回退至 Apache PDFBox 3.x。 */
    PDFBOX_CORE_MISSING,

    /** 已加载 gamanga_archive_core.dll，但同目录未按需部署 pdfium.dll，PDF 回退至 Apache PDFBox 3.x（放入后需重启生效）。 */
    PDFBOX_PDFIUM_MISSING,

    /** 检测到 pdfium.dll 但初始化失败，PDF 回退至 Apache PDFBox 3.x。 */
    PDFBOX_PDFIUM_INIT_FAILED,
}

/**
 * 进程内 Rust `gamanga_archive_core.dll`（PDFium 光栅化与原生归档引擎）JDK 25 Panama FFM 桥接层。
 *
 * CONSTRAINT:
 * 1. `pdfium.dll` 采用按需部署契约（不随默认完整版打包）：`gamanga_archive_core.dll` 存在并不等同于 PDFium 可用。
 *    当 `gamanga_archive_core.dll` 或 `pdfium.dll` 尚未部署时静默回退至 JVM 后端（PDFBox / ZipFile / SevenZFile）。
 * 2. 进程内仅在首次加载时探测一次 `pdfium.dll`，运行期不重复探测；补放或替换 `pdfium.dll` 后需重启应用生效。
 * 3. 所有 FFI 调用均显式锁定 UTF-8 编码并在 `Arena.ofConfined()` + `try/finally` 中隔离释放字符串与原生缓冲。
 */
internal object NativeArchiveBridge {

    private const val MIN_SUPPORTED_ABI_VERSION = 1
    private const val MAX_SUPPORTED_ABI_VERSION = 4
    private const val MAX_RENDER_DIM = 16384
    private const val MAX_NATIVE_ENTRY_BYTES = 128L * 1024L * 1024L
    private const val MAX_NATIVE_RGBA_BYTES = 512L * 1024L * 1024L
    private const val NATIVE_ARCHIVE_IDLE_TTL_MS = 15_000L

    private data class LoadedArchiveState(
        val lib: GamangaArchiveCoreFfm,
        val abiVersion: Int,
        val pdfiumReady: Boolean,
        val pdfBackendStatus: NativePdfBackendStatus,
        val archiveReady: Boolean,
        val winInteropReady: Boolean,
        val packAndImageReady: Boolean,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val loadLock = Any()
    private val idleReaperLock = Any()
    private val idleReaperExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gamanga-native-archive-reaper").apply { isDaemon = true }
    }
    private var pendingIdleClear: ScheduledFuture<*>? = null

    @Volatile private var loadedState: LoadedArchiveState? = null
    @Volatile private var loadAttempted = false

    fun pdfBackendStatus(): NativePdfBackendStatus {
        val state = loadedState
        if (state != null) return state.pdfBackendStatus
        return if (loadAttempted) NativePdfBackendStatus.PDFBOX_CORE_MISSING else NativePdfBackendStatus.UNLOADED
    }

    fun isPdfiumReady(): Boolean = loadedState?.pdfiumReady == true

    fun candidateBinDirs(): List<File> = listOf(
        File(PluginPaths.rootDir(), "archive/bin"),
        File(PluginPaths.rootDir(), "translate/bin"),
    )

    private fun ensureLoaded(binDirs: List<File> = candidateBinDirs()): LoadedArchiveState? {
        loadedState?.let { return it }
        if (loadAttempted) return null
        synchronized(loadLock) {
            loadedState?.let { return it }
            if (loadAttempted) return null

            val resolvedDir = binDirs.firstOrNull { dir ->
                File(dir, "gamanga_archive_core.dll").isFile
            }
            if (resolvedDir == null) {
                loadAttempted = true
                return null
            }

            val coreDll = File(resolvedDir, "gamanga_archive_core.dll")
            val pdfiumDll = File(resolvedDir, "pdfium.dll")

            return try {
                Win32FfmInterop.withDllDirectory(resolvedDir) {
                    val lookup = SymbolLookup.libraryLookup(coreDll.toPath(), Arena.global())
                    val lib = GamangaArchiveCoreFfm(lookup)
                    val abi = lib.abiVersion()
                    if (abi !in MIN_SUPPORTED_ABI_VERSION..MAX_SUPPORTED_ABI_VERSION) {
                        throw IllegalStateException("gamanga_archive_core.dll ABI 不兼容（支持 $MIN_SUPPORTED_ABI_VERSION..$MAX_SUPPORTED_ABI_VERSION，实际 $abi）")
                    }
                    var pdfiumReady = false
                    val pdfBackendStatus = if (pdfiumDll.isFile) {
                        val rc = lib.initPdfium(pdfiumDll.absolutePath)
                        pdfiumReady = rc == 0 && lib.pdfiumReady() == 1
                        if (pdfiumReady) {
                            NativePdfBackendStatus.NATIVE_PDFIUM
                        } else {
                            AppLog.w("ArchiveCore", "pdfium.dll 初始化失败（错误码 $rc），PDF 将自动回退至 PDFBox")
                            NativePdfBackendStatus.PDFBOX_PDFIUM_INIT_FAILED
                        }
                    } else {
                        AppLog.i(
                            "ArchiveCore",
                            "未检测到按需部署的 pdfium.dll，PDF 当前回退至 Apache PDFBox 后端（补放 pdfium.dll 后需重启应用生效）",
                        )
                        NativePdfBackendStatus.PDFBOX_PDFIUM_MISSING
                    }
                    val archiveReady = abi >= 2 && lib.hasArchiveSymbols
                    val winInteropReady = abi >= 3 && lib.hasWinInteropSymbols
                    val packAndImageReady = abi >= 4 && lib.hasPackAndImageSymbols
                    val state = LoadedArchiveState(
                        lib = lib,
                        abiVersion = abi,
                        pdfiumReady = pdfiumReady,
                        pdfBackendStatus = pdfBackendStatus,
                        archiveReady = archiveReady,
                        winInteropReady = winInteropReady,
                        packAndImageReady = packAndImageReady,
                    )
                    loadedState = state
                    AppLog.i("ArchiveCore", "已加载原生归档引擎（Panama FFM，ABI v$abi，pdfBackend=$pdfBackendStatus，archive=$archiveReady，winInterop=$winInteropReady，packAndImage=$packAndImageReady）")
                    state
                }
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生归档引擎加载失败，将自动回退至 JVM 后端：${t.message ?: t.javaClass.simpleName}")
                null
            } finally {
                // CONSTRAINT: Publish loadAttempted only after loadedState is committed inside loadLock
                // so concurrent callers wait on loadLock rather than falsely observing null.
                loadAttempted = true
            }
        }
    }

    fun inspectPdf(path: Path): NativePdfInspectResult? {
        val state = ensureLoaded() ?: return null
        if (!state.pdfiumReady) return null
        val lib = state.lib
        val norm = path.toAbsolutePath().normalize().toString()
        val respPtr = runCatching { lib.pdfInspect(norm) }.getOrNull() ?: return null
        if (respPtr == MemorySegment.NULL) return null
        val rawJson = try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
        val parsed = runCatching { parsePdfInspectJson(rawJson) }.getOrNull()
        if (parsed != null) touchNativeZipIdleTimer(path)
        return parsed
    }

    /** 使用原生 PDFium 渲染 PDF 单页并封装为零解码 GRGB Raw RGBA 字节载荷。 */
    fun renderPdfPageGrgb(path: Path, pageIndex: Int, maxSidePx: Int): ByteArray? {
        if (pageIndex < 0) return null
        val state = ensureLoaded() ?: return null
        if (!state.pdfiumReady) return null
        val lib = state.lib
        val norm = path.toAbsolutePath().normalize().toString()
        val parsed = Arena.ofConfined().use { arena ->
            val outPtrCell = arena.allocate(ValueLayout.ADDRESS)
            val outLenCell = arena.allocate(ValueLayout.JAVA_LONG)
            val outCapCell = arena.allocate(ValueLayout.JAVA_LONG)
            outPtrCell.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
            outLenCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
            outCapCell.set(ValueLayout.JAVA_LONG, 0L, 0L)

            val respPtr = try {
                lib.pdfRenderRgba(
                    arena = arena,
                    pdfPath = norm,
                    pageIndex = pageIndex,
                    maxSidePx = maxSidePx.coerceIn(64, 4096),
                    outPtrCell = outPtrCell,
                    outLenCell = outLenCell,
                    outCapCell = outCapCell,
                )
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "PDFium 原生调用异常，自动回退 PDFBox：${t.message}")
                MemorySegment.NULL
            }
            val outPtr = outPtrCell.get(ValueLayout.ADDRESS, 0L)
            val outLen = outLenCell.get(ValueLayout.JAVA_LONG, 0L)
            val outCap = outCapCell.get(ValueLayout.JAVA_LONG, 0L)
            try {
                if (respPtr == MemorySegment.NULL) return@use null
                val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                if (outPtr == MemorySegment.NULL || outLen <= 0L) return@use null
                if (outLen > Int.MAX_VALUE.toLong() - 16L) {
                    throw IllegalStateException("原生 PDF 渲染返回异常缓冲长度：$outLen")
                }
                val root = json.parseToJsonElement(rawJson).jsonObject
                if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@use null
                val width = root["width"]?.jsonPrimitive?.intOrNull ?: 0
                val height = root["height"]?.jsonPrimitive?.intOrNull ?: 0
                if (width !in 1..MAX_RENDER_DIM || height !in 1..MAX_RENDER_DIM) return@use null
                val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
                if (outLen != expectedBytes || outLen > outCap || outLen > MAX_NATIVE_RGBA_BYTES) return@use null
                val lenInt = outLen.toInt()
                val out = ByteArray(16 + lenInt)
                out[0] = 'G'.code.toByte()
                out[1] = 'R'.code.toByte()
                out[2] = 'G'.code.toByte()
                out[3] = 'B'.code.toByte()
                writeLe32(out, 4, width)
                writeLe32(out, 8, height)
                writeLe32(out, 12, 1)
                MemorySegment.copy(outPtr.reinterpret(outLen), ValueLayout.JAVA_BYTE, 0L, out, 16, lenInt)
                out
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "PDFium 渲染失败，自动回退 PDFBox：${t.message}")
                null
            } finally {
                if (outPtr != MemorySegment.NULL && outCap > 0L) {
                    runCatching { lib.freeBuf(outPtr, outLen, outCap) }
                }
                if (respPtr != MemorySegment.NULL) {
                    runCatching { lib.freeStr(respPtr) }
                }
            }
        }
        if (parsed != null) touchNativeZipIdleTimer(path)
        return parsed
    }

    fun clearAllPdfs() {
        clearAllArchives()
    }

    fun evictArchive(path: Path) {
        val state = loadedState ?: return
        val norm = path.toAbsolutePath().normalize().toString()
        if (state.archiveReady) {
            runCatching { state.lib.evict(norm) }
        } else if (state.pdfiumReady) {
            runCatching { state.lib.pdfEvict(norm) }
        }
    }

    private val touchedZipPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<Path>()

    fun clearAllArchives() {
        cancelNativeZipIdleTimer()
        touchedZipPaths.clear()
        val state = loadedState ?: return
        if (state.archiveReady) {
            runCatching { state.lib.clearAll() }
        } else if (state.pdfiumReady) {
            runCatching { state.lib.pdfClearAll() }
        }
    }

    private fun releaseIdleZipHandlesOnly() {
        val snapshot = touchedZipPaths.toList()
        touchedZipPaths.clear()
        snapshot.forEach { evictArchive(it) }
    }

    private fun touchNativeZipIdleTimer(path: Path) {
        touchedZipPaths.add(path.toAbsolutePath().normalize())
        synchronized(idleReaperLock) {
            pendingIdleClear?.cancel(false)
            // CONSTRAINT: 15 秒空闲回收仅逐个驱逐 ZIP 句柄以释放 Windows 文件锁，绝不调 clearAllArchives() 误杀 48 MiB 原生 7z 固实缓存。
            pendingIdleClear = idleReaperExecutor.schedule(
                { releaseIdleZipHandlesOnly() },
                NATIVE_ARCHIVE_IDLE_TTL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun cancelNativeZipIdleTimer() {
        synchronized(idleReaperLock) {
            pendingIdleClear?.cancel(false)
            pendingIdleClear = null
        }
    }

    fun listZipEntries(path: Path): List<String>? =
        callArchiveList(path, touchIdleTimer = true) { lib, norm ->
            lib.zipList(norm)
        }

    fun readZipEntryBytes(path: Path, entryName: String): ByteArray? =
        when (val r = callArchiveRead(path, entryName, touchIdleTimer = true) { lib, arena, norm, key, p, l, c ->
            lib.zipRead(arena, norm, key, p, l, c)
        }) {
            is NativeOptionalReadResult.Found -> r.bytes
            is NativeOptionalReadResult.RejectedLimit ->
                throw IllegalStateException("压缩包条目超过安全大小上限：$entryName")
            else -> null
        }

    fun readOptionalZipEntry(path: Path, exactOrSuffix: String): NativeOptionalReadResult =
        callArchiveRead(path, exactOrSuffix, touchIdleTimer = true) { lib, arena, norm, key, p, l, c ->
            lib.zipReadOptional(arena, norm, key, p, l, c)
        }

    fun listSevenZEntries(path: Path): List<String>? =
        callArchiveList(path, touchIdleTimer = false) { lib, norm ->
            lib.sevenZList(norm)
        }

    /** ABI v4+ 才启用原生 7z 正文读取（带 48 MiB 固实前瞻 LRU），旧版 v2/v3 DLL 返回 Unavailable 回退至 JVM 固实缓存。 */
    fun readSevenZEntry(path: Path, entryName: String): NativeOptionalReadResult {
        val state = ensureLoaded() ?: return NativeOptionalReadResult.Unavailable
        if (!state.packAndImageReady) return NativeOptionalReadResult.Unavailable
        return callArchiveRead(path, entryName, touchIdleTimer = false) { lib, arena, norm, key, p, l, c ->
            lib.sevenZRead(arena, norm, key, p, l, c)
        }
    }

    fun readOptionalSevenZEntry(path: Path, exactOrSuffix: String): NativeOptionalReadResult =
        callArchiveRead(path, exactOrSuffix) { lib, arena, norm, key, p, l, c ->
            lib.sevenZReadOptional(arena, norm, key, p, l, c)
        }

    internal class ArchiveBudgetExceededException(message: String) : IllegalStateException(message)

    private inline fun callArchiveList(
        path: Path,
        touchIdleTimer: Boolean = false,
        invoke: (GamangaArchiveCoreFfm, String) -> MemorySegment,
    ): List<String>? {
        val state = ensureLoaded() ?: return null
        if (!state.archiveReady) return null
        val lib = state.lib
        val norm = path.toAbsolutePath().normalize().toString()
        val respPtr = try {
            invoke(lib, norm)
        } catch (t: Throwable) {
            AppLog.w("ArchiveCore", "原生归档列表调用异常，自动回退 JVM：${t.message}")
            MemorySegment.NULL
        }
        if (respPtr == MemorySegment.NULL) return null
        if (touchIdleTimer) touchNativeZipIdleTimer(path)
        val rawJson = try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } catch (t: Throwable) {
            AppLog.w("ArchiveCore", "原生归档列表响应解码异常：${t.message}")
            return null
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
        return try {
            parseArchiveListJson(rawJson)
        } catch (e: ArchiveBudgetExceededException) {
            // CONSTRAINT: Never fall back to JVM archive re-parsing when native rejected the
            // archive for exceeding entry or memory budgets.
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    private inline fun callArchiveRead(
        path: Path,
        key: String,
        touchIdleTimer: Boolean = false,
        invoke: (GamangaArchiveCoreFfm, Arena, String, String, MemorySegment, MemorySegment, MemorySegment) -> MemorySegment,
    ): NativeOptionalReadResult {
        val state = ensureLoaded() ?: return NativeOptionalReadResult.Unavailable
        if (!state.archiveReady) return NativeOptionalReadResult.Unavailable
        val lib = state.lib
        val norm = path.toAbsolutePath().normalize().toString()
        return Arena.ofConfined().use { arena ->
            val outPtrCell = arena.allocate(ValueLayout.ADDRESS)
            val outLenCell = arena.allocate(ValueLayout.JAVA_LONG)
            val outCapCell = arena.allocate(ValueLayout.JAVA_LONG)
            outPtrCell.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
            outLenCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
            outCapCell.set(ValueLayout.JAVA_LONG, 0L, 0L)

            val respPtr = try {
                invoke(lib, arena, norm, key, outPtrCell, outLenCell, outCapCell)
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生归档读取调用异常，自动回退 JVM：${t.message}")
                MemorySegment.NULL
            }
            if (touchIdleTimer && respPtr != MemorySegment.NULL) touchNativeZipIdleTimer(path)
            val outPtr = outPtrCell.get(ValueLayout.ADDRESS, 0L)
            val outLen = outLenCell.get(ValueLayout.JAVA_LONG, 0L)
            val outCap = outCapCell.get(ValueLayout.JAVA_LONG, 0L)
            try {
                if (respPtr == MemorySegment.NULL) return@use NativeOptionalReadResult.Unavailable
                val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                // CONSTRAINT: Validate JSON status and buffer bounds (outLen <= outCap <= budget)
                // BEFORE copying native bytes into JVM heap.
                val root = json.parseToJsonElement(rawJson).jsonObject
                val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
                if (!ok) {
                    val rejectedLimit = root["rejected_limit"]?.jsonPrimitive?.booleanOrNull ?: false
                    return@use if (rejectedLimit) {
                        NativeOptionalReadResult.RejectedLimit
                    } else {
                        NativeOptionalReadResult.Unavailable
                    }
                }
                val found = root["found"]?.jsonPrimitive?.booleanOrNull ?: false
                if (!found) return@use NativeOptionalReadResult.NotFound
                val expectedLen = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                if (expectedLen < 0L || expectedLen > MAX_NATIVE_ENTRY_BYTES || expectedLen > Int.MAX_VALUE.toLong()) {
                    return@use NativeOptionalReadResult.Unavailable
                }
                if (expectedLen == 0L) {
                    return@use NativeOptionalReadResult.Found(ByteArray(0))
                }
                if (outPtr == MemorySegment.NULL || outLen != expectedLen || outLen > outCap) {
                    return@use NativeOptionalReadResult.Unavailable
                }
                NativeOptionalReadResult.Found(Win32FfmInterop.readNativeBytes(outPtr, outLen))
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生归档读取响应解析异常，自动回退 JVM：${t.message}")
                NativeOptionalReadResult.Unavailable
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

    fun smbListShares(host: String): NativeSmbSharesResult {
        val state = ensureLoaded() ?: return NativeSmbSharesResult.Unavailable
        if (!state.winInteropReady) return NativeSmbSharesResult.Unavailable
        val lib = state.lib
        val respPtr = try {
            lib.smbListShares(host)
        } catch (t: Throwable) {
            AppLog.w("ArchiveCore", "原生 SMB 共享枚举异常，回退 net view：${t.message}")
            MemorySegment.NULL
        }
        if (respPtr == MemorySegment.NULL) return NativeSmbSharesResult.Unavailable
        val rawJson = try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } catch (_: Throwable) {
            return NativeSmbSharesResult.Unavailable
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
        return runCatching { parseSmbSharesJson(rawJson) }.getOrDefault(NativeSmbSharesResult.Unavailable)
    }

    fun smbConnectShare(remoteUnc: String, username: String?, password: String?): NativeSmbConnectResult {
        val state = ensureLoaded() ?: return NativeSmbConnectResult.Unavailable
        if (!state.winInteropReady) return NativeSmbConnectResult.Unavailable
        val lib = state.lib
        // CONSTRAINT: Pass password via explicit NUL-terminated UTF-8 confined MemorySegment
        // and zeroize in finally before closing the Arena so plaintext never lingers off-heap.
        val respPtr = Arena.ofConfined().use { arena ->
            val passSeg = if (password != null) {
                Win32FfmInterop.allocUtf8SecretCString(arena, password)
            } else {
                MemorySegment.NULL
            }
            try {
                try {
                    lib.smbConnect(arena, remoteUnc, username, passSeg)
                } catch (t: Throwable) {
                    AppLog.w("ArchiveCore", "原生 SMB 认证调用异常，回退 net use：${t.javaClass.simpleName}")
                    MemorySegment.NULL
                }
            } finally {
                if (passSeg != MemorySegment.NULL) {
                    passSeg.fill(0)
                }
            }
        }
        if (respPtr == MemorySegment.NULL) return NativeSmbConnectResult.Unavailable
        val rawJson = try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } catch (_: Throwable) {
            return NativeSmbConnectResult.Unavailable
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
        return runCatching { parseSmbConnectJson(rawJson) }.getOrDefault(NativeSmbConnectResult.Unavailable)
    }

    fun smbListMapped(): List<MappedNetworkEntry>? {
        val state = ensureLoaded() ?: return null
        if (!state.winInteropReady) return null
        val lib = state.lib
        val respPtr = try {
            lib.smbListMapped()
        } catch (t: Throwable) {
            AppLog.w("ArchiveCore", "原生 SMB 映射枚举异常，回退 net use：${t.message}")
            MemorySegment.NULL
        }
        if (respPtr == MemorySegment.NULL) return null
        val rawJson = try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
        return runCatching { parseSmbMappedJson(rawJson) }.getOrNull()
    }

    fun dpapiProtect(plain: ByteArray): NativeDpapiResult =
        callDpapi(plain, zeroizeInput = true, zeroizeOutput = false) { lib, inSeg, inLen, p, l, c ->
            lib.dpapiProtect(inSeg, inLen, p, l, c)
        }

    fun dpapiUnprotect(cipher: ByteArray): NativeDpapiResult =
        callDpapi(cipher, zeroizeInput = false, zeroizeOutput = true) { lib, inSeg, inLen, p, l, c ->
            lib.dpapiUnprotect(inSeg, inLen, p, l, c)
        }

    private inline fun callDpapi(
        input: ByteArray,
        zeroizeInput: Boolean,
        zeroizeOutput: Boolean,
        invoke: (GamangaArchiveCoreFfm, MemorySegment, Long, MemorySegment, MemorySegment, MemorySegment) -> MemorySegment,
    ): NativeDpapiResult {
        val state = ensureLoaded() ?: return NativeDpapiResult.Unavailable
        if (!state.winInteropReady) return NativeDpapiResult.Unavailable
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, input)
            val outPtrCell = arena.allocate(ValueLayout.ADDRESS)
            val outLenCell = arena.allocate(ValueLayout.JAVA_LONG)
            val outCapCell = arena.allocate(ValueLayout.JAVA_LONG)
            outPtrCell.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
            outLenCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
            outCapCell.set(ValueLayout.JAVA_LONG, 0L, 0L)

            try {
                val respPtr = try {
                    invoke(lib, inSeg, input.size.toLong(), outPtrCell, outLenCell, outCapCell)
                } catch (_: Throwable) {
                    MemorySegment.NULL
                }
                val outPtr = outPtrCell.get(ValueLayout.ADDRESS, 0L)
                val outLen = outLenCell.get(ValueLayout.JAVA_LONG, 0L)
                val outCap = outCapCell.get(ValueLayout.JAVA_LONG, 0L)
                try {
                    if (respPtr == MemorySegment.NULL) return@use NativeDpapiResult.Unavailable
                    val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                    val root = json.parseToJsonElement(rawJson).jsonObject
                    val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
                    if (!ok) {
                        return@use NativeDpapiResult.Failed(root["error"]?.jsonPrimitive?.contentOrNull)
                    }
                    val expectedLen = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
                    if (expectedLen < 0L || expectedLen > MAX_NATIVE_ENTRY_BYTES || expectedLen > Int.MAX_VALUE.toLong()) {
                        return@use NativeDpapiResult.Failed("Invalid DPAPI output length")
                    }
                    val bytes = when {
                        expectedLen == 0L -> ByteArray(0)
                        outPtr == MemorySegment.NULL || outLen != expectedLen || outLen > outCap ->
                            return@use NativeDpapiResult.Failed("Invalid DPAPI output buffer bounds")
                        else -> Win32FfmInterop.readNativeBytes(outPtr, outLen)
                    }
                    NativeDpapiResult.Success(bytes)
                } catch (t: Throwable) {
                    AppLog.w("ArchiveCore", "原生 DPAPI 桥接异常，自动回退 FFM Crypt32：${t.message}")
                    NativeDpapiResult.Unavailable
                } finally {
                    if (outPtr != MemorySegment.NULL && outCap > 0L) {
                        if (zeroizeOutput && outLen > 0L) {
                            val clearLen = outLen.coerceAtMost(outCap)
                            runCatching { Win32FfmInterop.zeroizeNativeBytes(outPtr, clearLen) }
                        }
                        runCatching { lib.freeBuf(outPtr, outLen, outCap) }
                    }
                    if (respPtr != MemorySegment.NULL) {
                        runCatching { lib.freeStr(respPtr) }
                    }
                }
            } finally {
                if (zeroizeInput && inSeg != MemorySegment.NULL) {
                    inSeg.fill(0)
                }
            }
        }
    }

    internal fun parseSmbSharesJson(rawJson: String): NativeSmbSharesResult {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            return NativeSmbSharesResult.Failed(
                win32Error = root["win32_error"]?.jsonPrimitive?.intOrNull,
                message = root["error"]?.jsonPrimitive?.contentOrNull,
            )
        }
        val arr = root["shares"]?.jsonArray ?: return NativeSmbSharesResult.Unavailable
        val list = arr.mapNotNull { elem ->
            val obj = elem.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val unc = obj["unc_path"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty() || unc.isEmpty()) null else SmbShareEntry(name = name, uncPath = unc)
        }
        return NativeSmbSharesResult.Shares(list)
    }

    internal fun parseSmbConnectJson(rawJson: String): NativeSmbConnectResult {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        return if (ok) {
            NativeSmbConnectResult.Connected
        } else {
            NativeSmbConnectResult.Failed(
                win32Error = root["win32_error"]?.jsonPrimitive?.intOrNull,
                message = root["error"]?.jsonPrimitive?.contentOrNull,
            )
        }
    }

    internal fun parseSmbMappedJson(rawJson: String): List<MappedNetworkEntry>? {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) return null
        val arr = root["entries"]?.jsonArray ?: return null
        return arr.mapNotNull { elem ->
            val obj = elem.jsonObject
            val remote = obj["remote_unc"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (remote.isEmpty()) return@mapNotNull null
            val drive = obj["local_drive"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            MappedNetworkEntry(localDrive = drive, remoteUnc = remote)
        }
    }

    internal fun parseDpapiJson(rawJson: String, bytes: ByteArray?): NativeDpapiResult {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            return NativeDpapiResult.Failed(root["error"]?.jsonPrimitive?.contentOrNull)
        }
        val expectedLen = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
        if (expectedLen < 0L) return NativeDpapiResult.Failed("Missing DPAPI byte_len")
        val actual = bytes ?: if (expectedLen == 0L) ByteArray(0) else return NativeDpapiResult.Failed("Missing DPAPI payload")
        if (actual.size.toLong() != expectedLen) return NativeDpapiResult.Failed("DPAPI byte_len mismatch")
        return NativeDpapiResult.Success(actual)
    }

    internal fun parseArchiveListJson(rawJson: String): List<String>? {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val rejectedLimit = root["rejected_limit"]?.jsonPrimitive?.booleanOrNull ?: false
            if (rejectedLimit) {
                val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "Archive exceeds safety budget"
                throw ArchiveBudgetExceededException(err)
            }
            return null
        }
        val arr = root["entries"]?.jsonArray ?: return null
        return arr.mapNotNull { it.jsonPrimitive.contentOrNull }
    }

    internal fun parseArchiveReadJson(rawJson: String, bytes: ByteArray?): NativeOptionalReadResult {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val rejectedLimit = root["rejected_limit"]?.jsonPrimitive?.booleanOrNull ?: false
            return if (rejectedLimit) {
                NativeOptionalReadResult.RejectedLimit
            } else {
                NativeOptionalReadResult.Unavailable
            }
        }
        val found = root["found"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!found) return NativeOptionalReadResult.NotFound
        val expectedLen = root["byte_len"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: -1L
        if (expectedLen < 0L) return NativeOptionalReadResult.Unavailable
        val actual = bytes ?: if (expectedLen == 0L) ByteArray(0) else return NativeOptionalReadResult.Unavailable
        if (actual.size.toLong() != expectedLen) {
            return NativeOptionalReadResult.Unavailable
        }
        return NativeOptionalReadResult.Found(actual)
    }

    internal fun parsePdfInspectJson(rawJson: String): NativePdfInspectResult? {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) return null
        val pageCount = root["page_count"]?.jsonPrimitive?.intOrNull ?: 0
        if (pageCount <= 0) return null
        return NativePdfInspectResult(
            pageCount = pageCount,
            title = root["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
            author = root["author"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
            subject = root["subject"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    internal fun parsePdfRenderJson(rawJson: String, rgbaBytes: ByteArray?): NativePdfRenderResult {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "PDFium 渲染失败"
            throw IllegalStateException(err)
        }
        val width = root["width"]?.jsonPrimitive?.intOrNull ?: 0
        val height = root["height"]?.jsonPrimitive?.intOrNull ?: 0
        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        if (width !in 1..MAX_RENDER_DIM || height !in 1..MAX_RENDER_DIM) {
            throw IllegalStateException("PDFium 输出尺寸异常：${width}x$height")
        }
        val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
        if (rgbaBytes == null || rgbaBytes.size.toLong() != expectedBytes) {
            throw IllegalStateException("PDFium 像素缓冲长度异常（期望 $expectedBytes，实际 ${rgbaBytes?.size ?: 0}）")
        }
        return NativePdfRenderResult(
            rgbaBytes = rgbaBytes,
            width = width,
            height = height,
            elapsedMs = elapsedMs,
        )
    }

    /** 使用原生 Rust 归档引擎将本地图片流式打包为 `.cbz`（Stored 图片 + Deflated 元数据，临时文件原子落盘）。 */
    fun packCbz(outputPath: Path, entries: List<NativeCbzPackEntry>): Boolean {
        if (entries.isEmpty()) return false
        val state = ensureLoaded() ?: return false
        if (!state.packAndImageReady) return false
        val lib = state.lib
        val normOut = outputPath.toAbsolutePath().normalize().toString()
        val payload = buildJsonObject {
            put("output_path", normOut)
            putJsonArray("entries") {
                entries.forEach { e ->
                    addJsonObject {
                        put("name", e.name)
                        e.sourcePath?.let { put("source_path", it.toAbsolutePath().normalize().toString()) }
                        e.inlineUtf8?.let { put("inline_utf8", it) }
                        put("deflate", e.deflate)
                    }
                }
            }
        }.toString()
        val respPtr = runCatching { lib.zipPack(payload) }.getOrNull() ?: return false
        if (respPtr == MemorySegment.NULL) return false
        val rawJson = try {
            Win32FfmInterop.readCStringUtf8(respPtr)
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { lib.freeStr(respPtr) }
        }
        return runCatching {
            val root = json.parseToJsonElement(rawJson).jsonObject
            val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
            if (!ok) {
                val err = root["error"]?.jsonPrimitive?.contentOrNull
                AppLog.w("ArchiveCore", "原生 CBZ 打包失败，回退至 JVM：$err")
            }
            ok
        }.getOrDefault(false)
    }

    /** 检测字节流是否为 JPEG XL（裸码流 `FF 0A` 或 ISOBMFF 容器 `00 00 00 0C 4A 58 4C 20 0D 0A 87 0A`）。 */
    internal fun isJxlBytes(bytes: ByteArray): Boolean {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0x0A.toByte()) {
            return true
        }
        return bytes.size >= 12 &&
            bytes[0] == 0x00.toByte() &&
            bytes[1] == 0x00.toByte() &&
            bytes[2] == 0x00.toByte() &&
            bytes[3] == 0x0C.toByte() &&
            bytes[4] == 0x4A.toByte() &&
            bytes[5] == 0x58.toByte() &&
            bytes[6] == 0x4C.toByte() &&
            bytes[7] == 0x20.toByte() &&
            bytes[8] == 0x0D.toByte() &&
            bytes[9] == 0x0A.toByte() &&
            bytes[10] == 0x87.toByte() &&
            bytes[11] == 0x0A.toByte()
    }

    /** 使用原生纯 Rust `jxl-oxide` 解码 JPEG XL 字节流为紧致 RGBA8888 像素。 */
    fun decodeJxlRgba(bytes: ByteArray): NativeImageDecodeResult? {
        if (bytes.isEmpty()) return null
        val state = ensureLoaded() ?: return null
        if (!state.packAndImageReady) return null
        val lib = state.lib
        return Arena.ofConfined().use { arena ->
            val inSeg = Win32FfmInterop.allocBytes(arena, bytes)
            val outPtrCell = arena.allocate(ValueLayout.ADDRESS)
            val outLenCell = arena.allocate(ValueLayout.JAVA_LONG)
            val outCapCell = arena.allocate(ValueLayout.JAVA_LONG)
            outPtrCell.set(ValueLayout.ADDRESS, 0L, MemorySegment.NULL)
            outLenCell.set(ValueLayout.JAVA_LONG, 0L, 0L)
            outCapCell.set(ValueLayout.JAVA_LONG, 0L, 0L)

            val respPtr = try {
                lib.imageDecodeRgba(inSeg, bytes.size.toLong(), outPtrCell, outLenCell, outCapCell)
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生 JXL 解码调用异常：${t.message}")
                MemorySegment.NULL
            }
            val outPtr = outPtrCell.get(ValueLayout.ADDRESS, 0L)
            val outLen = outLenCell.get(ValueLayout.JAVA_LONG, 0L)
            val outCap = outCapCell.get(ValueLayout.JAVA_LONG, 0L)
            try {
                if (respPtr == MemorySegment.NULL) return@use null
                val rawJson = Win32FfmInterop.readCStringUtf8(respPtr)
                // CONSTRAINT: Validate JSON status, dimensions, and outLen <= outCap <= budget
                // BEFORE copying native pixels into JVM heap.
                val root = json.parseToJsonElement(rawJson).jsonObject
                if (root["ok"]?.jsonPrimitive?.booleanOrNull != true) return@use null
                val width = root["width"]?.jsonPrimitive?.intOrNull ?: 0
                val height = root["height"]?.jsonPrimitive?.intOrNull ?: 0
                val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
                if (width !in 1..MAX_RENDER_DIM || height !in 1..MAX_RENDER_DIM) return@use null
                val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
                if (outPtr == MemorySegment.NULL ||
                    outLen != expectedBytes ||
                    outLen > outCap ||
                    outLen > MAX_NATIVE_RGBA_BYTES ||
                    outLen > Int.MAX_VALUE.toLong()
                ) {
                    return@use null
                }
                NativeImageDecodeResult(
                    rgbaBytes = Win32FfmInterop.readNativeBytes(outPtr, outLen),
                    width = width,
                    height = height,
                    elapsedMs = elapsedMs,
                )
            } catch (t: Throwable) {
                AppLog.w("ArchiveCore", "原生 JXL 解码失败：${t.message}")
                null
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

    internal fun parseImageDecodeJson(rawJson: String, rgbaBytes: ByteArray?): NativeImageDecodeResult? {
        val root = json.parseToJsonElement(rawJson).jsonObject
        val ok = root["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) return null
        val width = root["width"]?.jsonPrimitive?.intOrNull ?: 0
        val height = root["height"]?.jsonPrimitive?.intOrNull ?: 0
        val elapsedMs = root["elapsed_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
        if (width !in 1..MAX_RENDER_DIM || height !in 1..MAX_RENDER_DIM) return null
        val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
        if (rgbaBytes == null || rgbaBytes.size.toLong() != expectedBytes) return null
        return NativeImageDecodeResult(
            rgbaBytes = rgbaBytes,
            width = width,
            height = height,
            elapsedMs = elapsedMs,
        )
    }

    /** 将连续 RGBA8888 像素封装为 Gamanga 零解码 GRGB 容器字节（16 字节头 + RGBA8888）。 */
    internal fun encodeGrgbRawRgba(rgbaBytes: ByteArray, width: Int, height: Int): ByteArray {
        require(width in 1..MAX_RENDER_DIM && height in 1..MAX_RENDER_DIM) {
            "Invalid GRGB dimensions: ${width}x$height"
        }
        val expectedBytes = Math.multiplyExact(Math.multiplyExact(width.toLong(), height.toLong()), 4L)
        require(rgbaBytes.size.toLong() == expectedBytes) {
            "Invalid GRGB payload size: expected=$expectedBytes actual=${rgbaBytes.size}"
        }
        val out = ByteArray(Math.addExact(16, rgbaBytes.size))
        out[0] = 'G'.code.toByte()
        out[1] = 'R'.code.toByte()
        out[2] = 'G'.code.toByte()
        out[3] = 'B'.code.toByte()
        writeLe32(out, 4, width)
        writeLe32(out, 8, height)
        writeLe32(out, 12, 1)
        System.arraycopy(rgbaBytes, 0, out, 16, rgbaBytes.size)
        return out
    }

    internal fun ensureLoadedForTest(): GamangaArchiveCoreFfm? = ensureLoaded()?.lib

    private fun writeLe32(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
